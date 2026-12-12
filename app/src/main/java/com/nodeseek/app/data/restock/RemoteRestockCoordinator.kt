package com.nodeseek.app.data.restock

import androidx.compose.runtime.Immutable
import com.nodeseek.app.data.restock.remote.RemoteRestockDaemonScriptBuilder
import com.nodeseek.app.domain.alerts.AlertForwarder
import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.fleet.FleetRepository
import com.nodeseek.app.domain.fleet.ProbeServerSnapshot
import com.nodeseek.app.domain.restock.CloudFlareSolverrMode
import com.nodeseek.app.domain.restock.CloudHeartbeatDigestMode
import com.nodeseek.app.domain.restock.CloudHostHealthState
import com.nodeseek.app.domain.restock.CloudRestockHostSettings
import com.nodeseek.app.domain.restock.FlareSolverrConfig
import com.nodeseek.app.domain.restock.MerchantPanelType
import com.nodeseek.app.domain.restock.NoOpRemoteRestockExecutionPort
import com.nodeseek.app.domain.restock.RemoteHostEnvProbe
import com.nodeseek.app.domain.restock.RemoteHostHealthCheckResult
import com.nodeseek.app.domain.restock.RemotePulledSnapshot
import com.nodeseek.app.domain.restock.RemoteRestockExecutionPort
import com.nodeseek.app.domain.restock.RemoteRestockSyncPayload
import com.nodeseek.app.domain.restock.RestockMonitorSettings
import com.nodeseek.app.domain.restock.RestockRepository
import com.nodeseek.app.domain.restock.RestockWatchItem
import com.nodeseek.app.domain.ssh.SshServerProfile
import com.nodeseek.app.domain.ssh.SshVaultRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Live observable runtime state for [RemoteRestockCoordinator] (loading flags, latest environment
 * probe result, and linked Nezha/Komari probe telemetry).
 */
@Immutable
data class RemoteRestockCoordinatorState(
    val isSyncing: Boolean = false,
    val isDeploying: Boolean = false,
    val isCheckingHealth: Boolean = false,
    val isTestingPush: Boolean = false,
    val isInstallingFlareSolverr: Boolean = false,
    val isMigrating: Boolean = false,
    val isUninstalling: Boolean = false,
    val lastEnvProbe: RemoteHostEnvProbe? = null,
    val lastEnvProbeServerId: String? = null,
    val lastCheckedHealthAtEpochMillis: Long = 0L,
    val linkedProbeKey: String? = null,
    val linkedProbeOnline: Boolean? = null,
)

/**
 * Coordinates VPS cloud-hosted restock monitoring lifecycle, debounced auto-sync on rule or
 * push-channel mutations, silent 3-hour throttled health checks, and Nezha/Komari probe-linked
 * automatic fallback to local [RestockWorkScheduler] (`WorkManager`).
 */
class RemoteRestockCoordinator(
    private val restockRepository: RestockRepository,
    private val remotePushOverrideStore: RemotePushOverrideStore,
    private val alertForwarder: AlertForwarder,
    private val sshVaultRepository: SshVaultRepository,
    private val fleetRepository: FleetRepository? = null,
    private val executionPort: RemoteRestockExecutionPort = NoOpRemoteRestockExecutionPort,
    private val notificationHelper: RestockNotificationHelper? = null,
    private val scope: CoroutineScope,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val syncDebounceMillis: Long = DEFAULT_SYNC_DEBOUNCE_MILLIS,
    private val healthCheckThrottleMillis: Long = DEFAULT_HEALTH_CHECK_THROTTLE_MILLIS,
) {
    private val _stateFlow = MutableStateFlow(RemoteRestockCoordinatorState())
    val stateFlow: StateFlow<RemoteRestockCoordinatorState> = _stateFlow.asStateFlow()

    private val lifecycleLock = Any()
    /**
     * Serializes all remote SSH / Panel Terminal operations so wizard actions (`probeEnvironment`,
     * `sendRemoteTestPush`, `deployLoopbackFlareSolverr`, `deployAndEnable`, `migrateHost`,
     * `uninstallAndDisable`) never collide concurrently with `pullLatestNow()`, foreground health
     * checks, or background debounced syncs against the same VPS.
     *
     * Invariant: Kotlin [Mutex] is non-reentrant; every `*Locked` helper assumes this mutex is
     * already held by its caller and MUST NOT re-acquire it.
     */
    private val remoteOpMutex = Mutex()
    private val loadingFlagLock = Any()
    private var activeFlareSolverrOps: Int = 0
    private var activeTestPushOps: Int = 0

    private var mutationObserverJob: Job? = null
    private var debounceSyncJob: Job? = null
    private var probeObserverJob: Job? = null

    @Volatile
    private var lastHealthCheckAttemptEpochMillis: Long = 0L

    @Volatile
    private var lastSyncedFingerprint: CloudSyncFingerprint? = null

    private data class WatchConfigFingerprint(
        val id: String,
        val title: String,
        val rawUrl: String,
        val resolvedOrderUrl: String,
        val panelType: MerchantPanelType,
        val priceHint: String,
        val customInStockKeyword: String,
        val customOutOfStockKeyword: String,
        val pollIntervalSeconds: Int,
        val isEnabled: Boolean,
        val sourceTopicId: Long?,
    )

    private data class CloudSyncFingerprint(
        val hostedServerId: String?,
        val flareSolverrMode: CloudFlareSolverrMode,
        val customFlareSolverrUrl: String,
        val flareSolverrTimeoutMillis: Int,
        val usePushChannelOverride: Boolean,
        val heartbeatDigestMode: CloudHeartbeatDigestMode,
        val watches: List<WatchConfigFingerprint>,
        val effectivePushConfig: AlertForwardingConfig,
    )

    private data class ObservedMutationState(
        val enabled: Boolean,
        val hostedServerId: String?,
        val healthState: CloudHostHealthState,
        val fingerprint: CloudSyncFingerprint,
    )

    private data class ProbeLinkObservation(
        val enabled: Boolean,
        val serverId: String?,
        val serverAlias: String,
        val probeKey: String?,
        val isOnline: Boolean?,
        val probeServerName: String,
    )

    fun start() {
        synchronized(lifecycleLock) {
            if (mutationObserverJob?.isActive != true) {
                mutationObserverJob = scope.launch {
                    observeRuleAndConfigMutations()
                }
            }
            if (fleetRepository != null && probeObserverJob?.isActive != true) {
                probeObserverJob = scope.launch {
                    observeLinkedFleetProbes(fleetRepository)
                }
            }
        }
    }

    fun stop() {
        synchronized(lifecycleLock) {
            mutationObserverJob?.cancel()
            mutationObserverJob = null
            debounceSyncJob?.cancel()
            debounceSyncJob = null
            probeObserverJob?.cancel()
            probeObserverJob = null
        }
    }

    suspend fun probeEnvironment(serverId: String): Result<RemoteHostEnvProbe> {
        val cleanId = serverId.trim()
        if (cleanId.isEmpty()) {
            return Result.failure(IllegalArgumentException("请选择有效的托管 VPS 主机"))
        }
        return remoteOpMutex.withLock {
            probeEnvironmentLocked(cleanId)
        }
    }

    private suspend fun probeEnvironmentLocked(cleanId: String): Result<RemoteHostEnvProbe> =
        executionPort.probeEnvironment(cleanId).onSuccess { probe ->
            _stateFlow.update {
                it.copy(
                    lastEnvProbe = probe,
                    lastEnvProbeServerId = cleanId,
                )
            }
        }

    suspend fun deployAndEnable(
        serverId: String,
        flareSolverrMode: CloudFlareSolverrMode = CloudFlareSolverrMode.LOOPBACK_127_0_0_1,
        customFlareSolverrUrl: String = "",
        flareSolverrTimeoutMillis: Int = FlareSolverrConfig.DEFAULT_MAX_TIMEOUT_MILLIS,
        usePushChannelOverride: Boolean = false,
        pushCredentialUploadConsented: Boolean = true,
        heartbeatDigestMode: CloudHeartbeatDigestMode = CloudHeartbeatDigestMode.OFF,
        pushOverrideDraft: AlertForwardingConfig? = null,
    ): Result<RemoteHostEnvProbe> = remoteOpMutex.withLock {
        val cleanServerId = serverId.trim()
        if (cleanServerId.isEmpty()) {
            return@withLock Result.failure(IllegalArgumentException("请选择托管 VPS 主机"))
        }
        if (!pushCredentialUploadConsented) {
            return@withLock Result.failure(IllegalArgumentException("请先确认同意将推送凭据以 0600 权限写入所选 VPS"))
        }

        cancelPendingDebouncedSync()

        val previousSettings = restockRepository.getSettingsSnapshot()
        val previousServerId = previousSettings.cloudHost.hostedServerId
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val isSwitchingHost = previousSettings.cloudHost.enabled &&
            previousServerId != null &&
            previousServerId != cleanServerId
        val watches = restockRepository.getWatchItemsSnapshot()
        val storedOverrideConfig = remotePushOverrideStore.ensureLoaded()
        val effectiveOverrideConfig = if (usePushChannelOverride && pushOverrideDraft != null) {
            RemotePushOverrideStore.normalizeConfig(pushOverrideDraft)
        } else {
            storedOverrideConfig
        }
        val globalPushConfig = alertForwarder.configFlow.value
        val serverAlias = resolveServerAlias(
            serverId = cleanServerId,
            fallbackSnapshot = if (isSwitchingHost) "" else previousSettings.cloudHost.hostedServerAliasSnapshot,
        )

        val candidateCloudSettings = previousSettings.cloudHost.copy(
            enabled = true,
            hostedServerId = cleanServerId,
            hostedServerAliasSnapshot = serverAlias,
            flareSolverrMode = flareSolverrMode,
            customFlareSolverrUrl = customFlareSolverrUrl,
            flareSolverrTimeoutMillis = flareSolverrTimeoutMillis,
            usePushChannelOverride = usePushChannelOverride,
            pushCredentialUploadConsented = true,
            heartbeatDigestMode = heartbeatDigestMode,
            healthState = CloudHostHealthState.DEPLOYING,
            lastErrorSummary = null,
        ).normalized()

        val payload = buildSyncPayload(
            cloudSettings = candidateCloudSettings,
            serverAlias = serverAlias,
            watches = watches,
            globalPushConfig = globalPushConfig,
            overridePushConfig = effectiveOverrideConfig,
        )
        val fingerprint = buildFingerprint(
            cloudSettings = candidateCloudSettings,
            watches = watches,
            globalPushConfig = globalPushConfig,
            overridePushConfig = effectiveOverrideConfig,
        )

        _stateFlow.update { it.copy(isDeploying = true) }
        return@withLock try {
            restockRepository.updateSettings { current ->
                current.copy(
                    cloudHost = current.cloudHost.copy(
                        healthState = CloudHostHealthState.DEPLOYING,
                        lastErrorSummary = null,
                    ),
                )
            }
            val deployResult = if (isSwitchingHost) {
                executionPort.migrateHost(
                    fromServerId = previousServerId,
                    toServerId = cleanServerId,
                    payload = payload,
                )
            } else {
                executionPort.deployOrUpgrade(
                    serverId = cleanServerId,
                    payload = payload,
                )
            }
            deployResult.fold(
                onSuccess = { envProbe ->
                    if (!envProbe.isDaemonRunning) {
                        val reason = "远端守护进程部署完成后未处于运行状态，请检查目标主机日志 ~/.anode/restock/daemon.log"
                        restockRepository.updateSettings { current ->
                            current.copy(
                                cloudHost = previousSettings.cloudHost.copy(
                                    lastErrorSummary = reason,
                                ),
                            )
                        }
                        return@fold Result.failure(IllegalStateException(reason))
                    }
                    val now = clockMillis()
                    cancelPendingDebouncedSync()
                    lastSyncedFingerprint = fingerprint
                    lastHealthCheckAttemptEpochMillis = now
                    if (usePushChannelOverride && pushOverrideDraft != null) {
                        remotePushOverrideStore.replaceConfig(pushOverrideDraft)
                    }
                    val resolvedKeepAlive = if (isSwitchingHost) {
                        envProbe.keepAliveModeLabel
                    } else {
                        envProbe.keepAliveModeLabel.ifBlank { candidateCloudSettings.keepAliveModeLabel }
                    }
                    restockRepository.updateSettings { current ->
                        current.copy(
                            cloudHost = candidateCloudSettings.copy(
                                keepAliveModeLabel = resolvedKeepAlive,
                                pendingRemoteSync = false,
                                lastSyncedEpochMillis = now,
                                lastRemoteHeartbeatEpochMillis = now,
                                healthState = CloudHostHealthState.HEALTHY,
                                lastErrorSummary = null,
                                lastPulledEventEpochMillis = if (isSwitchingHost) {
                                    0L
                                } else {
                                    current.cloudHost.lastPulledEventEpochMillis
                                },
                            ),
                        )
                    }
                    notificationHelper?.cancelCloudHostOfflineFallbackNotification()
                    _stateFlow.update {
                        it.copy(
                            lastEnvProbe = envProbe,
                            lastEnvProbeServerId = cleanServerId,
                            lastCheckedHealthAtEpochMillis = now,
                        )
                    }
                    checkAndScheduleIfMutatedDuringDeploy(deployedFingerprint = fingerprint)
                    Result.success(envProbe)
                },
                onFailure = { error ->
                    val reason = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "远端部署失败"
                    restockRepository.updateSettings { current ->
                        current.copy(
                            cloudHost = previousSettings.cloudHost.copy(
                                lastErrorSummary = reason,
                            ),
                        )
                    }
                    Result.failure(error)
                },
            )
        } catch (c: CancellationException) {
            withContext(NonCancellable) {
                restockRepository.updateSettings { current ->
                    current.copy(cloudHost = previousSettings.cloudHost)
                }
            }
            throw c
        } finally {
            _stateFlow.update { it.copy(isDeploying = false) }
        }
    }

    suspend fun deployLoopbackFlareSolverr(serverId: String): Result<Unit> {
        val cleanId = serverId.trim()
        if (cleanId.isEmpty()) {
            return Result.failure(IllegalArgumentException("请选择托管 VPS 主机"))
        }
        synchronized(loadingFlagLock) {
            activeFlareSolverrOps++
            _stateFlow.update { it.copy(isInstallingFlareSolverr = true) }
        }
        return try {
            remoteOpMutex.withLock {
                deployLoopbackFlareSolverrLocked(cleanId)
            }
        } finally {
            synchronized(loadingFlagLock) {
                activeFlareSolverrOps = (activeFlareSolverrOps - 1).coerceAtLeast(0)
                val stillActive = activeFlareSolverrOps > 0
                _stateFlow.update { it.copy(isInstallingFlareSolverr = stillActive) }
            }
        }
    }

    private suspend fun deployLoopbackFlareSolverrLocked(cleanId: String): Result<Unit> {
        val result = executionPort.deployLoopbackFlareSolverr(cleanId)
        if (result.isSuccess) {
            _stateFlow.update { state ->
                if (state.lastEnvProbe != null && state.lastEnvProbeServerId == cleanId) {
                    state.copy(
                        lastEnvProbe = state.lastEnvProbe.copy(localFlareSolverrReachable = true),
                        lastEnvProbeServerId = cleanId,
                    )
                } else {
                    state
                }
            }
        }
        return result
    }

    suspend fun sendRemoteTestPush(
        serverId: String,
        usePushChannelOverride: Boolean,
        overrideConfigDraft: AlertForwardingConfig? = null,
    ): Result<Unit> {
        val cleanId = serverId.trim()
        if (cleanId.isEmpty()) {
            return Result.failure(IllegalArgumentException("请选择托管 VPS 主机"))
        }
        synchronized(loadingFlagLock) {
            activeTestPushOps++
            _stateFlow.update { it.copy(isTestingPush = true) }
        }
        return try {
            remoteOpMutex.withLock {
                sendRemoteTestPushLocked(
                    cleanId = cleanId,
                    usePushChannelOverride = usePushChannelOverride,
                    overrideConfigDraft = overrideConfigDraft,
                )
            }
        } finally {
            synchronized(loadingFlagLock) {
                activeTestPushOps = (activeTestPushOps - 1).coerceAtLeast(0)
                val stillActive = activeTestPushOps > 0
                _stateFlow.update { it.copy(isTestingPush = stillActive) }
            }
        }
    }

    private suspend fun sendRemoteTestPushLocked(
        cleanId: String,
        usePushChannelOverride: Boolean,
        overrideConfigDraft: AlertForwardingConfig?,
    ): Result<Unit> {
        val settings = restockRepository.getSettingsSnapshot()
        val watches = restockRepository.getWatchItemsSnapshot()
        val overrideConfig = overrideConfigDraft ?: remotePushOverrideStore.ensureLoaded()
        val globalPushConfig = alertForwarder.configFlow.value
        val serverAlias = resolveServerAlias(cleanId, settings.cloudHost.hostedServerAliasSnapshot)
        val cloudSettings = settings.cloudHost.copy(
            hostedServerId = cleanId,
            hostedServerAliasSnapshot = serverAlias,
            usePushChannelOverride = usePushChannelOverride,
        )
        val payload = buildSyncPayload(
            cloudSettings = cloudSettings,
            serverAlias = serverAlias,
            watches = watches,
            globalPushConfig = globalPushConfig,
            overridePushConfig = overrideConfig,
        )
        return executionPort.sendRemoteTestPush(serverId = cleanId, payload = payload)
    }

    /**
     * Immediately pushes current rules, cloud settings, and resolved push channels to the hosted VPS.
     * On failure, marks `pendingRemoteSync = true` and `healthState = SYNC_PENDING` (preserving
     * `OFFLINE_FALLBACK` if already in fallback) so the next refresh/foreground check auto-retries.
     */
    suspend fun syncConfigNow(): Result<Unit> = remoteOpMutex.withLock {
        syncConfigLocked()
    }

    /**
     * Explicitly pulls the latest runtime status and incremental restock wave events from the hosted
     * VPS, merges them into [RestockRepository], and flushes any pending config sync.
     */
    suspend fun pullLatestNow(): Result<RemotePulledSnapshot> {
        val healthResult = onAppLaunchOrForegroundCheck(force = true)
            ?: return Result.failure(IllegalStateException("当前未启用 VPS 云端托管"))
        return healthResult.mapCatching { health ->
            health.pulledSnapshot ?: throw IllegalStateException(
                health.errorSummary ?: "远端守护进程未返回状态快照",
            )
        }
    }

    /**
     * Silent startup / foreground health check and pending-sync retry entry point.
     *
     * - Returns `null` without SSH I/O when cloud hosting is disabled, no host is bound, or
     *   [executionPort] is unavailable.
     * - When [force] is `false` and `pendingRemoteSync` is `false`, throttled to at most once every
     *   [healthCheckThrottleMillis] (default 3 hours).
     * - When `pendingRemoteSync` is `true`, bypasses the throttle so failed rule pushes auto-retry.
     * - On unreachable host or stopped daemon, transitions `healthState` to
     *   [CloudHostHealthState.OFFLINE_FALLBACK] and posts a deduplicated local fallback notification.
     * - On recovery from [CloudHostHealthState.OFFLINE_FALLBACK], pushes any pending config,
     *   restores [CloudHostHealthState.HEALTHY], and dismisses the fallback notification.
     */
    suspend fun onAppLaunchOrForegroundCheck(
        force: Boolean = false,
        notifyOfflineFallback: Boolean = true,
    ): Result<RemoteHostHealthCheckResult>? {
        if (!executionPort.isAvailable) return null
        val initialSettings = restockRepository.getSettingsSnapshot()
        val initialCloud = initialSettings.cloudHost
        if (!initialCloud.enabled ||
            initialCloud.hostedServerId.isNullOrBlank() ||
            initialCloud.healthState == CloudHostHealthState.DEPLOYING
        ) {
            return null
        }

        val now = clockMillis()
        val effectiveThrottle = effectiveHealthCheckThrottleMillis(initialCloud)
        if (!force &&
            !initialCloud.pendingRemoteSync &&
            lastHealthCheckAttemptEpochMillis > 0L &&
            (now - lastHealthCheckAttemptEpochMillis) < effectiveThrottle
        ) {
            return null
        }

        return remoteOpMutex.withLock {
            performHealthCheckLocked(
                force = force,
                notifyOfflineFallback = notifyOfflineFallback,
            )
        }
    }

    /**
     * Convenience callback suitable for wiring into [RestockMonitorControllerImpl]'s
     * `onCloudManualRefresh`: forces a remote pull + pending sync retry and returns `true` iff the
     * hosted VPS is healthy after the refresh.
     */
    suspend fun refreshFromCloudForManualCheck(): Boolean {
        val result = onAppLaunchOrForegroundCheck(force = true) ?: return false
        return result.getOrNull()?.isHealthy == true
    }

    suspend fun migrateHost(
        toServerId: String,
        flareSolverrMode: CloudFlareSolverrMode? = null,
        customFlareSolverrUrl: String? = null,
        flareSolverrTimeoutMillis: Int? = null,
        usePushChannelOverride: Boolean? = null,
        heartbeatDigestMode: CloudHeartbeatDigestMode? = null,
        pushOverrideDraft: AlertForwardingConfig? = null,
    ): Result<RemoteHostEnvProbe> = remoteOpMutex.withLock {
        val cleanTargetId = toServerId.trim()
        if (cleanTargetId.isEmpty()) {
            return@withLock Result.failure(IllegalArgumentException("请选择目标 VPS 主机"))
        }
        val previousSettings = restockRepository.getSettingsSnapshot()
        val fromServerId = previousSettings.cloudHost.hostedServerId
        if (fromServerId == cleanTargetId && previousSettings.cloudHost.enabled) {
            return@withLock Result.failure(IllegalArgumentException("目标主机与当前托管主机相同"))
        }

        cancelPendingDebouncedSync()

        val watches = restockRepository.getWatchItemsSnapshot()
        val effectiveUseOverride = usePushChannelOverride ?: previousSettings.cloudHost.usePushChannelOverride
        val storedOverrideConfig = remotePushOverrideStore.ensureLoaded()
        val effectiveOverrideConfig = if (effectiveUseOverride && pushOverrideDraft != null) {
            RemotePushOverrideStore.normalizeConfig(pushOverrideDraft)
        } else {
            storedOverrideConfig
        }
        val globalPushConfig = alertForwarder.configFlow.value
        val targetAlias = resolveServerAlias(cleanTargetId, "")

        val targetCloudSettings = previousSettings.cloudHost.copy(
            enabled = true,
            hostedServerId = cleanTargetId,
            hostedServerAliasSnapshot = targetAlias,
            flareSolverrMode = flareSolverrMode ?: previousSettings.cloudHost.flareSolverrMode,
            customFlareSolverrUrl = customFlareSolverrUrl ?: previousSettings.cloudHost.customFlareSolverrUrl,
            flareSolverrTimeoutMillis = flareSolverrTimeoutMillis ?: previousSettings.cloudHost.flareSolverrTimeoutMillis,
            usePushChannelOverride = effectiveUseOverride,
            pushCredentialUploadConsented = true,
            heartbeatDigestMode = heartbeatDigestMode ?: previousSettings.cloudHost.heartbeatDigestMode,
            healthState = CloudHostHealthState.DEPLOYING,
            lastErrorSummary = null,
        ).normalized()
        val payload = buildSyncPayload(
            cloudSettings = targetCloudSettings,
            serverAlias = targetAlias,
            watches = watches,
            globalPushConfig = globalPushConfig,
            overridePushConfig = effectiveOverrideConfig,
        )
        val fingerprint = buildFingerprint(
            cloudSettings = targetCloudSettings,
            watches = watches,
            globalPushConfig = globalPushConfig,
            overridePushConfig = effectiveOverrideConfig,
        )

        _stateFlow.update { it.copy(isMigrating = true) }
        return@withLock try {
            restockRepository.updateSettings { current ->
                current.copy(
                    cloudHost = current.cloudHost.copy(
                        healthState = CloudHostHealthState.DEPLOYING,
                        lastErrorSummary = null,
                    ),
                )
            }
            executionPort.migrateHost(
                fromServerId = fromServerId,
                toServerId = cleanTargetId,
                payload = payload,
            ).fold(
                onSuccess = { envProbe ->
                    if (!envProbe.isDaemonRunning) {
                        val reason = "迁移后目标主机守护进程未处于运行状态，请检查目标主机日志 ~/.anode/restock/daemon.log"
                        restockRepository.updateSettings { current ->
                            current.copy(
                                cloudHost = previousSettings.cloudHost.copy(
                                    lastErrorSummary = reason,
                                ),
                            )
                        }
                        return@fold Result.failure(IllegalStateException(reason))
                    }
                    val now = clockMillis()
                    cancelPendingDebouncedSync()
                    lastSyncedFingerprint = fingerprint
                    lastHealthCheckAttemptEpochMillis = now
                    if (effectiveUseOverride && pushOverrideDraft != null) {
                        remotePushOverrideStore.replaceConfig(pushOverrideDraft)
                    }
                    restockRepository.updateSettings { current ->
                        current.copy(
                            cloudHost = targetCloudSettings.copy(
                                keepAliveModeLabel = envProbe.keepAliveModeLabel,
                                pendingRemoteSync = false,
                                lastSyncedEpochMillis = now,
                                lastRemoteHeartbeatEpochMillis = now,
                                healthState = CloudHostHealthState.HEALTHY,
                                lastErrorSummary = null,
                                lastPulledEventEpochMillis = 0L,
                            ),
                        )
                    }
                    notificationHelper?.cancelCloudHostOfflineFallbackNotification()
                    _stateFlow.update {
                        it.copy(
                            lastEnvProbe = envProbe,
                            lastEnvProbeServerId = cleanTargetId,
                            lastCheckedHealthAtEpochMillis = now,
                        )
                    }
                    checkAndScheduleIfMutatedDuringDeploy(deployedFingerprint = fingerprint)
                    Result.success(envProbe)
                },
                onFailure = { error ->
                    val reason = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "托管主机迁移失败"
                    restockRepository.updateSettings { current ->
                        current.copy(
                            cloudHost = previousSettings.cloudHost.copy(
                                lastErrorSummary = reason,
                            ),
                        )
                    }
                    Result.failure(error)
                },
            )
        } catch (c: CancellationException) {
            withContext(NonCancellable) {
                restockRepository.updateSettings { current ->
                    current.copy(cloudHost = previousSettings.cloudHost)
                }
            }
            throw c
        } finally {
            _stateFlow.update { it.copy(isMigrating = false) }
        }
    }

    suspend fun uninstallAndDisable(
        forceLocalUnbindOnRemoteError: Boolean = false,
    ): Result<Unit> = remoteOpMutex.withLock {
        cancelPendingDebouncedSync()
        val settings = restockRepository.getSettingsSnapshot()
        val serverId = settings.cloudHost.hostedServerId

        _stateFlow.update { it.copy(isUninstalling = true) }
        return@withLock try {
            val remoteResult = if (!serverId.isNullOrBlank() && executionPort.isAvailable) {
                executionPort.uninstallAndWipe(serverId)
            } else {
                Result.success(Unit)
            }

            if (remoteResult.isSuccess || forceLocalUnbindOnRemoteError) {
                cancelPendingDebouncedSync()
                lastSyncedFingerprint = null
                lastHealthCheckAttemptEpochMillis = 0L
                restockRepository.updateSettings { current ->
                    current.copy(
                        cloudHost = current.cloudHost.copy(
                            enabled = false,
                            hostedServerId = null,
                            hostedServerAliasSnapshot = "",
                            keepAliveModeLabel = "",
                            pendingRemoteSync = false,
                            healthState = CloudHostHealthState.UNCONFIGURED,
                            lastErrorSummary = null,
                            lastPulledEventEpochMillis = 0L,
                        ),
                    )
                }
                notificationHelper?.cancelCloudHostOfflineFallbackNotification()
                _stateFlow.update {
                    it.copy(
                        linkedProbeKey = null,
                        linkedProbeOnline = null,
                    )
                }
                Result.success(Unit)
            } else {
                remoteResult
            }
        } finally {
            _stateFlow.update { it.copy(isUninstalling = false) }
        }
    }

    private suspend fun observeRuleAndConfigMutations() {
        // Wait until disk-backed stores are hydrated before recording the baseline fingerprint
        // so cold startup never triggers a spurious SSH push.
        restockRepository.getWatchItemsSnapshot()
        restockRepository.getSettingsSnapshot()
        remotePushOverrideStore.ensureLoaded()

        var baselineCaptured = false
        var lastObservedFingerprint: CloudSyncFingerprint? = null

        combine(
            restockRepository.watchItemsFlow,
            restockRepository.settingsFlow,
            alertForwarder.configFlow,
            remotePushOverrideStore.configFlow,
        ) { watches, settings, globalPush, overridePush ->
            val cloud = settings.cloudHost
            ObservedMutationState(
                enabled = cloud.enabled,
                hostedServerId = cloud.hostedServerId,
                healthState = cloud.healthState,
                fingerprint = buildFingerprint(
                    cloudSettings = cloud,
                    watches = watches,
                    globalPushConfig = globalPush,
                    overridePushConfig = overridePush,
                ),
            )
        }
            .distinctUntilChanged()
            .collect { observed ->
                if (!baselineCaptured) {
                    baselineCaptured = true
                    lastObservedFingerprint = observed.fingerprint
                    return@collect
                }
                if (!observed.enabled || observed.hostedServerId.isNullOrBlank()) {
                    lastObservedFingerprint = observed.fingerprint
                    return@collect
                }
                if (observed.healthState == CloudHostHealthState.DEPLOYING) {
                    // Do NOT advance lastObservedFingerprint while deploying or migrating;
                    // otherwise mutations made during SSH deploy would be silently swallowed.
                    return@collect
                }
                if (observed.fingerprint == lastObservedFingerprint) {
                    return@collect
                }
                lastObservedFingerprint = observed.fingerprint
                if (observed.fingerprint == lastSyncedFingerprint) {
                    return@collect
                }
                scheduleDebouncedSync()
            }
    }

    private fun cancelPendingDebouncedSync() {
        synchronized(lifecycleLock) {
            debounceSyncJob?.cancel()
            debounceSyncJob = null
        }
    }

    private fun scheduleDebouncedSync() {
        synchronized(lifecycleLock) {
            debounceSyncJob?.cancel()
            debounceSyncJob = scope.launch {
                if (syncDebounceMillis > 0L) {
                    delay(syncDebounceMillis)
                }
                remoteOpMutex.withLock {
                    syncConfigLocked()
                }
            }
        }
    }

    private suspend fun observeLinkedFleetProbes(fleet: FleetRepository) {
        restockRepository.getSettingsSnapshot()
        sshVaultRepository.ensureLoaded()

        var previousOnline: Boolean? = null

        combine(
            restockRepository.settingsFlow,
            sshVaultRepository.serversFlow,
            fleet.snapshotsFlow,
        ) { settings, servers, snapshots ->
            buildProbeLinkObservation(
                settings = settings,
                servers = servers,
                snapshots = snapshots,
            )
        }
            .distinctUntilChanged()
            .collect { observation ->
                _stateFlow.update {
                    it.copy(
                        linkedProbeKey = observation.probeKey,
                        linkedProbeOnline = observation.isOnline,
                    )
                }
                if (!observation.enabled || observation.serverId.isNullOrBlank()) {
                    previousOnline = null
                    return@collect
                }
                val isOnline = observation.isOnline
                if (isOnline == null) {
                    return@collect
                }
                if (!isOnline) {
                    val reason = if (observation.probeServerName.isNotBlank()) {
                        "关联探针「${observation.probeServerName}」上报主机离线"
                    } else {
                        "关联探针上报托管主机离线"
                    }
                    remoteOpMutex.withLock {
                        markOfflineFallbackLocked(
                            serverAlias = observation.serverAlias,
                            reason = reason,
                        )
                    }
                } else {
                    val currentHealth = restockRepository.getSettingsSnapshot().cloudHost.healthState
                    if (currentHealth == CloudHostHealthState.OFFLINE_FALLBACK || previousOnline == false) {
                        onAppLaunchOrForegroundCheck(force = true)
                    }
                }
                previousOnline = isOnline
            }
    }

    private fun buildProbeLinkObservation(
        settings: RestockMonitorSettings,
        servers: List<SshServerProfile>,
        snapshots: List<ProbeServerSnapshot>,
    ): ProbeLinkObservation {
        val cloud = settings.cloudHost
        val serverId = cloud.hostedServerId
        if (!cloud.enabled ||
            serverId.isNullOrBlank() ||
            cloud.healthState == CloudHostHealthState.DEPLOYING
        ) {
            return ProbeLinkObservation(
                enabled = false,
                serverId = null,
                serverAlias = "",
                probeKey = null,
                isOnline = null,
                probeServerName = "",
            )
        }
        val profile = servers.firstOrNull { it.id == serverId }
        val alias = profile?.displayName?.takeIf { it.isNotBlank() }
            ?: cloud.hostedServerAliasSnapshot
        val probeKey = profile?.probeKey
        val matchingSnapshot = probeKey?.let { key ->
            snapshots.firstOrNull { it.probeKey == key }
        }
        return ProbeLinkObservation(
            enabled = true,
            serverId = serverId,
            serverAlias = alias,
            probeKey = probeKey,
            isOnline = matchingSnapshot?.isOnline,
            probeServerName = matchingSnapshot?.name.orEmpty(),
        )
    }

    private suspend fun syncConfigLocked(): Result<Unit> {
        val settings = restockRepository.getSettingsSnapshot()
        val cloud = settings.cloudHost
        val serverId = cloud.hostedServerId
        if (!cloud.enabled || serverId.isNullOrBlank()) {
            return Result.failure(IllegalStateException("当前未启用 VPS 云端托管"))
        }
        if (!executionPort.isAvailable) {
            return Result.failure(UnsupportedOperationException("远端 VPS 云端托管执行端口未接入"))
        }

        val watches = restockRepository.getWatchItemsSnapshot()
        val overrideConfig = remotePushOverrideStore.ensureLoaded()
        val globalPushConfig = alertForwarder.configFlow.value
        val serverAlias = resolveServerAlias(serverId, cloud.hostedServerAliasSnapshot)

        val payload = buildSyncPayload(
            cloudSettings = cloud,
            serverAlias = serverAlias,
            watches = watches,
            globalPushConfig = globalPushConfig,
            overridePushConfig = overrideConfig,
        )
        val fingerprint = buildFingerprint(
            cloudSettings = cloud,
            watches = watches,
            globalPushConfig = globalPushConfig,
            overridePushConfig = overrideConfig,
        )

        _stateFlow.update { it.copy(isSyncing = true) }
        return try {
            val result = executionPort.pushConfigAndReload(
                serverId = serverId,
                payload = payload,
            )
            result.fold(
                onSuccess = {
                    val now = clockMillis()
                    lastSyncedFingerprint = fingerprint
                    val wasFallback = cloud.healthState == CloudHostHealthState.OFFLINE_FALLBACK
                    restockRepository.updateSettings { current ->
                        current.copy(
                            cloudHost = current.cloudHost.copy(
                                hostedServerAliasSnapshot = serverAlias,
                                pendingRemoteSync = false,
                                lastSyncedEpochMillis = now,
                                healthState = CloudHostHealthState.HEALTHY,
                                lastErrorSummary = null,
                            ),
                        )
                    }
                    if (wasFallback) {
                        notificationHelper?.cancelCloudHostOfflineFallbackNotification()
                    }
                    Result.success(Unit)
                },
                onFailure = { error ->
                    val reason = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "远端规则同步失败"
                    restockRepository.updateSettings { current ->
                        val nextHealth = if (current.cloudHost.healthState == CloudHostHealthState.OFFLINE_FALLBACK) {
                            CloudHostHealthState.OFFLINE_FALLBACK
                        } else {
                            CloudHostHealthState.SYNC_PENDING
                        }
                        current.copy(
                            cloudHost = current.cloudHost.copy(
                                pendingRemoteSync = true,
                                healthState = nextHealth,
                                lastErrorSummary = reason,
                            ),
                        )
                    }
                    Result.failure(error)
                },
            )
        } finally {
            _stateFlow.update { it.copy(isSyncing = false) }
        }
    }

    private suspend fun performHealthCheckLocked(
        force: Boolean,
        notifyOfflineFallback: Boolean = true,
    ): Result<RemoteHostHealthCheckResult>? {
        val settings = restockRepository.getSettingsSnapshot()
        val cloud = settings.cloudHost
        val serverId = cloud.hostedServerId
        if (!cloud.enabled ||
            serverId.isNullOrBlank() ||
            cloud.healthState == CloudHostHealthState.DEPLOYING ||
            !executionPort.isAvailable
        ) {
            return null
        }

        val now = clockMillis()
        val effectiveThrottle = effectiveHealthCheckThrottleMillis(cloud)
        if (!force &&
            !cloud.pendingRemoteSync &&
            lastHealthCheckAttemptEpochMillis > 0L &&
            (now - lastHealthCheckAttemptEpochMillis) < effectiveThrottle
        ) {
            return null
        }
        lastHealthCheckAttemptEpochMillis = now

        val serverAlias = resolveServerAlias(serverId, cloud.hostedServerAliasSnapshot)
        val afterEpochMillis = cloud.lastPulledEventEpochMillis.coerceAtLeast(0L)

        _stateFlow.update { it.copy(isCheckingHealth = true) }
        return try {
            val checkResult = executionPort.checkHealth(
                serverId = serverId,
                afterEpochMillis = afterEpochMillis,
            )
            _stateFlow.update { it.copy(lastCheckedHealthAtEpochMillis = clockMillis()) }

            checkResult.fold(
                onSuccess = { health ->
                    // Always merge pulled runtime snapshot & incremental events when available
                    // (even if the daemon later died or hung) so pre-crash restock events are not lost.
                    val pulledMaxEventAt = health.pulledSnapshot?.let { snapshot ->
                        restockRepository.mergeRemoteSnapshot(
                            watchStatuses = snapshot.watchStatuses,
                            remoteEvents = snapshot.events,
                            serverNowEpochMillis = snapshot.serverNowEpochMillis,
                        )
                        snapshot.events.maxOfOrNull { it.detectedAtEpochMillis } ?: 0L
                    } ?: 0L

                    if (!health.isHealthy) {
                        val heartbeatAt = health.lastHeartbeatEpochMillis.takeIf { it > 0L } ?: 0L
                        if (pulledMaxEventAt > 0L || heartbeatAt > 0L) {
                            restockRepository.updateSettings { current ->
                                current.copy(
                                    cloudHost = current.cloudHost.copy(
                                        lastRemoteHeartbeatEpochMillis = maxOf(
                                            current.cloudHost.lastRemoteHeartbeatEpochMillis,
                                            heartbeatAt,
                                        ),
                                        lastPulledEventEpochMillis = maxOf(
                                            current.cloudHost.lastPulledEventEpochMillis,
                                            pulledMaxEventAt,
                                        ),
                                    ),
                                )
                            }
                        }
                        val reason = health.errorSummary?.trim()?.takeIf { it.isNotEmpty() }
                            ?: if (!health.reachable) "托管 VPS SSH 无法连接" else "远端补货守护进程已停止"
                        markOfflineFallbackLocked(
                            serverAlias = serverAlias,
                            reason = reason,
                            notifyOfflineFallback = notifyOfflineFallback,
                        )
                        Result.success(health)
                    } else {
                        val heartbeatAt = health.lastHeartbeatEpochMillis.takeIf { it > 0L } ?: clockMillis()
                        val previousHealth = restockRepository.getSettingsSnapshot().cloudHost.healthState
                        var stillPendingSync = restockRepository.getSettingsSnapshot().cloudHost.pendingRemoteSync
                        var syncError: String? = null
                        val remoteScriptVersion = health.pulledSnapshot?.scriptVersion ?: 0
                        val needsScriptUpgrade =
                            remoteScriptVersion in 1 until RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION

                        if (stillPendingSync || needsScriptUpgrade) {
                            val retryResult = syncConfigLocked()
                            if (retryResult.isSuccess) {
                                stillPendingSync = false
                            } else {
                                stillPendingSync = true
                                syncError = retryResult.exceptionOrNull()?.message?.trim()
                                    ?.takeIf { it.isNotEmpty() }
                                    ?: "远端规则同步失败"
                            }
                        }

                        val nextHealthState = if (stillPendingSync) {
                            CloudHostHealthState.SYNC_PENDING
                        } else {
                            CloudHostHealthState.HEALTHY
                        }

                        restockRepository.updateSettings { current ->
                            current.copy(
                                cloudHost = current.cloudHost.copy(
                                    hostedServerAliasSnapshot = serverAlias,
                                    keepAliveModeLabel = health.keepAliveModeLabel.ifBlank {
                                        current.cloudHost.keepAliveModeLabel
                                    },
                                    lastRemoteHeartbeatEpochMillis = maxOf(
                                        current.cloudHost.lastRemoteHeartbeatEpochMillis,
                                        heartbeatAt,
                                    ),
                                    lastPulledEventEpochMillis = maxOf(
                                        current.cloudHost.lastPulledEventEpochMillis,
                                        pulledMaxEventAt,
                                    ),
                                    pendingRemoteSync = stillPendingSync,
                                    healthState = nextHealthState,
                                    lastErrorSummary = syncError,
                                ),
                            )
                        }

                        if (previousHealth == CloudHostHealthState.OFFLINE_FALLBACK &&
                            nextHealthState != CloudHostHealthState.OFFLINE_FALLBACK
                        ) {
                            notificationHelper?.cancelCloudHostOfflineFallbackNotification()
                        }

                        Result.success(health)
                    }
                },
                onFailure = { error ->
                    val reason = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "托管 VPS 探活连接失败"
                    markOfflineFallbackLocked(
                        serverAlias = serverAlias,
                        reason = reason,
                        notifyOfflineFallback = notifyOfflineFallback,
                    )
                    Result.failure(error)
                },
            )
        } finally {
            _stateFlow.update { it.copy(isCheckingHealth = false) }
        }
    }

    private fun effectiveHealthCheckThrottleMillis(cloud: CloudRestockHostSettings): Long =
        if (cloud.healthState == CloudHostHealthState.OFFLINE_FALLBACK ||
            cloud.healthState == CloudHostHealthState.SYNC_PENDING
        ) {
            minOf(healthCheckThrottleMillis, RECOVERY_HEALTH_CHECK_THROTTLE_MILLIS)
        } else {
            healthCheckThrottleMillis
        }

    private suspend fun checkAndScheduleIfMutatedDuringDeploy(
        deployedFingerprint: CloudSyncFingerprint,
    ) {
        val liveSettings = restockRepository.getSettingsSnapshot()
        val liveWatches = restockRepository.getWatchItemsSnapshot()
        val liveOverride = remotePushOverrideStore.ensureLoaded()
        val liveGlobalPush = alertForwarder.configFlow.value
        val liveFingerprint = buildFingerprint(
            cloudSettings = liveSettings.cloudHost,
            watches = liveWatches,
            globalPushConfig = liveGlobalPush,
            overridePushConfig = liveOverride,
        )
        if (liveFingerprint != deployedFingerprint) {
            restockRepository.updateSettings { current ->
                current.copy(
                    cloudHost = current.cloudHost.copy(
                        pendingRemoteSync = true,
                        healthState = CloudHostHealthState.SYNC_PENDING,
                    ),
                )
            }
            scheduleDebouncedSync()
        }
    }

    private suspend fun markOfflineFallbackLocked(
        serverAlias: String,
        reason: String,
        notifyOfflineFallback: Boolean = true,
    ) {
        val currentSettings = restockRepository.getSettingsSnapshot()
        val cloud = currentSettings.cloudHost
        if (!cloud.enabled) return
        val wasAlreadyFallback = cloud.healthState == CloudHostHealthState.OFFLINE_FALLBACK
        val cleanAlias = serverAlias.trim().ifBlank { cloud.hostedServerAliasSnapshot.ifBlank { "托管 VPS" } }
        val cleanReason = reason.trim().ifBlank { "托管主机不可达" }

        restockRepository.updateSettings { current ->
            current.copy(
                cloudHost = current.cloudHost.copy(
                    hostedServerAliasSnapshot = cleanAlias,
                    healthState = CloudHostHealthState.OFFLINE_FALLBACK,
                    lastErrorSummary = cleanReason,
                ),
            )
        }

        if (notifyOfflineFallback && !wasAlreadyFallback) {
            notificationHelper?.postCloudHostOfflineFallbackNotification(
                serverAlias = cleanAlias,
                reason = cleanReason,
            )
        }
    }

    private suspend fun resolveServerAlias(serverId: String, fallbackSnapshot: String): String {
        runCatching { sshVaultRepository.ensureLoaded() }
        val fromVault = sshVaultRepository.serversFlow.value
            .firstOrNull { it.id == serverId }
            ?.displayName
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        return fromVault ?: fallbackSnapshot.trim().ifBlank { "托管 VPS" }
    }

    private fun buildSyncPayload(
        cloudSettings: CloudRestockHostSettings,
        serverAlias: String,
        watches: List<RestockWatchItem>,
        globalPushConfig: AlertForwardingConfig,
        overridePushConfig: AlertForwardingConfig,
    ): RemoteRestockSyncPayload {
        val effectivePush = if (cloudSettings.usePushChannelOverride) {
            overridePushConfig
        } else {
            globalPushConfig
        }
        return RemoteRestockSyncPayload(
            serverAlias = serverAlias,
            watches = watches,
            flareSolverrMode = cloudSettings.flareSolverrMode,
            flareSolverrUrl = cloudSettings.effectiveFlareSolverrUrl,
            flareSolverrTimeoutMillis = cloudSettings.flareSolverrTimeoutMillis,
            heartbeatDigestMode = cloudSettings.heartbeatDigestMode,
            pushChannels = effectivePush,
            usesPushOverride = cloudSettings.usePushChannelOverride,
        )
    }

    private fun buildFingerprint(
        cloudSettings: CloudRestockHostSettings,
        watches: List<RestockWatchItem>,
        globalPushConfig: AlertForwardingConfig,
        overridePushConfig: AlertForwardingConfig,
    ): CloudSyncFingerprint {
        val effectivePush = if (cloudSettings.usePushChannelOverride) {
            overridePushConfig
        } else {
            globalPushConfig
        }
        return CloudSyncFingerprint(
            hostedServerId = cloudSettings.hostedServerId,
            flareSolverrMode = cloudSettings.flareSolverrMode,
            customFlareSolverrUrl = cloudSettings.effectiveFlareSolverrUrl,
            flareSolverrTimeoutMillis = cloudSettings.flareSolverrTimeoutMillis,
            usePushChannelOverride = cloudSettings.usePushChannelOverride,
            heartbeatDigestMode = cloudSettings.heartbeatDigestMode,
            watches = watches.map { item ->
                WatchConfigFingerprint(
                    id = item.id,
                    title = item.title,
                    rawUrl = item.rawUrl,
                    resolvedOrderUrl = item.resolvedOrderUrl,
                    panelType = item.panelType,
                    priceHint = item.priceHint,
                    customInStockKeyword = item.customInStockKeyword,
                    customOutOfStockKeyword = item.customOutOfStockKeyword,
                    pollIntervalSeconds = item.effectivePollIntervalSeconds,
                    isEnabled = item.isEnabled,
                    sourceTopicId = item.sourceTopicId,
                )
            },
            effectivePushConfig = effectivePush,
        )
    }

    companion object {
        const val DEFAULT_SYNC_DEBOUNCE_MILLIS: Long = 1_500L
        const val DEFAULT_HEALTH_CHECK_THROTTLE_MILLIS: Long = 3L * 3_600_000L
        const val RECOVERY_HEALTH_CHECK_THROTTLE_MILLIS: Long = 5L * 60_000L
    }
}
