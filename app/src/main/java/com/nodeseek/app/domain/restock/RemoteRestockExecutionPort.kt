package com.nodeseek.app.domain.restock

import androidx.compose.runtime.Immutable
import com.nodeseek.app.domain.alerts.AlertForwardingConfig

/**
 * Snapshot of watch rules, FlareSolverr settings, heartbeat mode, and resolved push channel
 * credentials to synchronize onto a hosted VPS restock daemon.
 */
@Immutable
data class RemoteRestockSyncPayload(
    val serverAlias: String,
    val watches: List<RestockWatchItem>,
    val flareSolverrMode: CloudFlareSolverrMode,
    val flareSolverrUrl: String,
    val flareSolverrTimeoutMillis: Int = FlareSolverrConfig.DEFAULT_MAX_TIMEOUT_MILLIS,
    val heartbeatDigestMode: CloudHeartbeatDigestMode = CloudHeartbeatDigestMode.OFF,
    val pushChannels: AlertForwardingConfig = AlertForwardingConfig(),
    val usesPushOverride: Boolean = false,
) {
    val flareSolverrEnabled: Boolean
        get() = flareSolverrMode != CloudFlareSolverrMode.DISABLED && flareSolverrUrl.isNotBlank()
}

/**
 * Remote VPS environment capability probe returned prior to deploying or upgrading the daemon.
 */
@Immutable
data class RemoteHostEnvProbe(
    val python3Available: Boolean = false,
    val pythonVersion: String = "",
    val isRoot: Boolean = false,
    val hasSudoNoPasswd: Boolean = false,
    val hasSystemd: Boolean = false,
    val hasUserSystemd: Boolean = false,
    val hasCrontab: Boolean = false,
    val hasDocker: Boolean = false,
    val dockerDaemonReady: Boolean = false,
    val totalMemoryMb: Int = 0,
    val availableMemoryMb: Int = 0,
    val localFlareSolverrReachable: Boolean = false,
    val installedScriptVersion: Int? = null,
    val isDaemonRunning: Boolean = false,
    val keepAliveModeLabel: String = "",
    val warningSummary: String? = null,
)

/**
 * Incremental runtime state and restock wave events pulled from the remote VPS daemon.
 */
@Immutable
data class RemotePulledSnapshot(
    val daemonRunning: Boolean = false,
    val keepAliveModeLabel: String = "",
    val scriptVersion: Int = 0,
    val daemonPid: Long? = null,
    val startedAtEpochMillis: Long = 0L,
    val lastHeartbeatEpochMillis: Long = 0L,
    val totalChecksCount: Long = 0L,
    val localFlareSolverrReachable: Boolean = false,
    val watchStatuses: Map<String, RemoteWatchStatusSnapshot> = emptyMap(),
    val events: List<RestockEventRecord> = emptyList(),
    val serverNowEpochMillis: Long = 0L,
)

/**
 * Result of a remote host reachability and daemon liveness check.
 */
@Immutable
data class RemoteHostHealthCheckResult(
    val reachable: Boolean,
    val daemonRunning: Boolean,
    val keepAliveModeLabel: String = "",
    val lastHeartbeatEpochMillis: Long = 0L,
    val localFlareSolverrReachable: Boolean = false,
    val pulledSnapshot: RemotePulledSnapshot? = null,
    val errorSummary: String? = null,
) {
    val isHealthy: Boolean
        get() = reachable && daemonRunning
}

/**
 * Domain execution port abstracting all SSH/SFTP operations against a hosted VPS restock daemon.
 *
 * Wired in production to `RemoteRestockSshManager` / `RemoteRestockGateway`, while defaulting to
 * [NoOpRemoteRestockExecutionPort] when cloud hosting transport is not attached.
 */
interface RemoteRestockExecutionPort {
    /**
     * Returns `true` when backed by a live SSH transport adapter (`false` for [NoOpRemoteRestockExecutionPort]).
     */
    val isAvailable: Boolean
        get() = true

    /**
     * Probes Python 3, keep-alive mechanisms (`systemd` / `cron`), RAM, Docker, and loopback
     * FlareSolverr availability on [serverId].
     */
    suspend fun probeEnvironment(serverId: String): Result<RemoteHostEnvProbe>

    /**
     * Installs or upgrades the remote restock daemon script, writes `config.json` with `0600`
     * permissions, and ensures the service/watchdog is active.
     */
    suspend fun deployOrUpgrade(
        serverId: String,
        payload: RemoteRestockSyncPayload,
    ): Result<RemoteHostEnvProbe>

    /**
     * Starts a loopback-only (`127.0.0.1:8191`) FlareSolverr container on [serverId].
     */
    suspend fun deployLoopbackFlareSolverr(serverId: String): Result<Unit>

    /**
     * Atomically writes updated rules/channels/settings to [serverId] and signals the running daemon
     * to hot-reload.
     */
    suspend fun pushConfigAndReload(
        serverId: String,
        payload: RemoteRestockSyncPayload,
    ): Result<Unit>

    /**
     * Pulls per-watch runtime status and incremental restock wave events newer than [afterEpochMillis].
     */
    suspend fun pullStateAndEvents(
        serverId: String,
        afterEpochMillis: Long = 0L,
    ): Result<RemotePulledSnapshot>

    /**
     * Checks SSH reachability and daemon liveness (by default piggybacking on [pullStateAndEvents]
     * so status and events refresh in a single SSH round-trip).
     */
    suspend fun checkHealth(
        serverId: String,
        afterEpochMillis: Long = 0L,
    ): Result<RemoteHostHealthCheckResult> =
        pullStateAndEvents(serverId = serverId, afterEpochMillis = afterEpochMillis).map { pulled ->
            val heartbeatStale = pulled.daemonRunning &&
                pulled.serverNowEpochMillis > 0L &&
                pulled.lastHeartbeatEpochMillis > 0L &&
                (pulled.serverNowEpochMillis - pulled.lastHeartbeatEpochMillis) > HUNG_DAEMON_HEARTBEAT_STALE_MILLIS
            val effectiveRunning = pulled.daemonRunning && !heartbeatStale
            RemoteHostHealthCheckResult(
                reachable = true,
                daemonRunning = effectiveRunning,
                keepAliveModeLabel = pulled.keepAliveModeLabel,
                lastHeartbeatEpochMillis = pulled.lastHeartbeatEpochMillis,
                localFlareSolverrReachable = pulled.localFlareSolverrReachable,
                pulledSnapshot = pulled,
                errorSummary = when {
                    heartbeatStale -> "远端补货守护进程心跳已停滞超过 10 分钟，可能已卡死"
                    !pulled.daemonRunning -> "远端补货守护进程未在运行"
                    else -> null
                },
            )
        }

    /**
     * Executes a live one-shot stock probe of [rawUrl] from [serverId], optionally routing through
     * its configured loopback/external FlareSolverr instance.
     */
    suspend fun probeUrlViaRemote(
        serverId: String,
        rawUrl: String,
        customInStockKeyword: String = "",
        customOutOfStockKeyword: String = "",
        flareSolverrEnabled: Boolean = false,
        flareSolverrUrl: String = "",
        flareSolverrTimeoutMillis: Int = FlareSolverrConfig.DEFAULT_MAX_TIMEOUT_MILLIS,
    ): Result<StockAnalysisResult>

    /**
     * Runs a remote outbound push test (`--test-push`) on [serverId] using [payload]'s channels.
     */
    suspend fun sendRemoteTestPush(
        serverId: String,
        payload: RemoteRestockSyncPayload,
    ): Result<Unit>

    /**
     * Hot-migrates daemon state/config from [fromServerId] to [toServerId] and wipes [fromServerId].
     */
    suspend fun migrateHost(
        fromServerId: String?,
        toServerId: String,
        payload: RemoteRestockSyncPayload,
    ): Result<RemoteHostEnvProbe>

    /**
     * Stops the remote daemon, removes systemd/cron persistence, and wipes `~/.anode/restock`.
     */
    suspend fun uninstallAndWipe(serverId: String): Result<Unit>

    companion object {
        const val HUNG_DAEMON_HEARTBEAT_STALE_MILLIS: Long = 10L * 60_000L
    }
}

/**
 * Safe no-op default used when no remote VPS SSH execution adapter is wired.
 */
object NoOpRemoteRestockExecutionPort : RemoteRestockExecutionPort {
    override val isAvailable: Boolean = false

    private fun unsupported(): Result<Nothing> =
        Result.failure(UnsupportedOperationException("远端 VPS 云端托管执行端口未接入"))

    override suspend fun probeEnvironment(serverId: String): Result<RemoteHostEnvProbe> = unsupported()

    override suspend fun deployOrUpgrade(
        serverId: String,
        payload: RemoteRestockSyncPayload,
    ): Result<RemoteHostEnvProbe> = unsupported()

    override suspend fun deployLoopbackFlareSolverr(serverId: String): Result<Unit> = unsupported()

    override suspend fun pushConfigAndReload(
        serverId: String,
        payload: RemoteRestockSyncPayload,
    ): Result<Unit> = unsupported()

    override suspend fun pullStateAndEvents(
        serverId: String,
        afterEpochMillis: Long,
    ): Result<RemotePulledSnapshot> = unsupported()

    override suspend fun probeUrlViaRemote(
        serverId: String,
        rawUrl: String,
        customInStockKeyword: String,
        customOutOfStockKeyword: String,
        flareSolverrEnabled: Boolean,
        flareSolverrUrl: String,
        flareSolverrTimeoutMillis: Int,
    ): Result<StockAnalysisResult> = unsupported()

    override suspend fun sendRemoteTestPush(
        serverId: String,
        payload: RemoteRestockSyncPayload,
    ): Result<Unit> = unsupported()

    override suspend fun migrateHost(
        fromServerId: String?,
        toServerId: String,
        payload: RemoteRestockSyncPayload,
    ): Result<RemoteHostEnvProbe> = unsupported()

    override suspend fun uninstallAndWipe(serverId: String): Result<Unit> = unsupported()
}
