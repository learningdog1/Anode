package com.nodeseek.app.data.restock.remote

import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.restock.CloudFlareSolverrMode
import com.nodeseek.app.domain.restock.CloudHeartbeatDigestMode
import com.nodeseek.app.domain.restock.RemoteHostEnvProbe
import com.nodeseek.app.domain.restock.RemoteHostHealthCheckResult
import com.nodeseek.app.domain.restock.RemotePulledSnapshot
import com.nodeseek.app.domain.restock.RemoteRestockExecutionPort
import com.nodeseek.app.domain.restock.RemoteRestockSyncPayload
import com.nodeseek.app.domain.restock.RemoteWatchStatusSnapshot
import com.nodeseek.app.domain.restock.RestockEventRecord
import com.nodeseek.app.domain.restock.RestockStockStatus
import com.nodeseek.app.domain.restock.RestockWatchItem
import com.nodeseek.app.domain.restock.StockAnalysisResult
import com.nodeseek.app.domain.restock.remote.RemoteBarkPushDto
import com.nodeseek.app.domain.restock.remote.RemoteDaemonConfigDto
import com.nodeseek.app.domain.restock.remote.RemoteEnvProbeResult
import com.nodeseek.app.domain.restock.remote.RemoteFlareSolverrDto
import com.nodeseek.app.domain.restock.remote.RemoteHeartbeatDigestMode
import com.nodeseek.app.domain.restock.remote.RemoteKeepAliveMode
import com.nodeseek.app.domain.restock.remote.RemotePullResult
import com.nodeseek.app.domain.restock.remote.RemotePushChannelsDto
import com.nodeseek.app.domain.restock.remote.RemoteRestockGateway
import com.nodeseek.app.domain.restock.remote.RemoteRestockWaveEventDto
import com.nodeseek.app.domain.restock.remote.RemoteTelegramPushDto
import com.nodeseek.app.domain.restock.remote.RemoteWatchRuleDto
import com.nodeseek.app.domain.restock.remote.RemoteWatchRuntimeStateDto
import com.nodeseek.app.domain.restock.remote.RemoteWebhookPushDto

/**
 * Production adapter bridging the SSH/SFTP [RemoteRestockGateway] layer onto the domain
 * [RemoteRestockExecutionPort] consumed by `RemoteRestockCoordinator` and
 * `RestockMonitorControllerImpl`.
 */
class RemoteRestockGatewayExecutionAdapter(
    private val gateway: RemoteRestockGateway,
) : RemoteRestockExecutionPort {

    override val isAvailable: Boolean = true

    override suspend fun probeEnvironment(serverId: String): Result<RemoteHostEnvProbe> =
        gateway.probeEnvironment(serverId).map { it.toDomainProbe() }

    override suspend fun deployOrUpgrade(
        serverId: String,
        payload: RemoteRestockSyncPayload,
    ): Result<RemoteHostEnvProbe> =
        gateway.deployOrUpgradeDaemon(
            serverId = serverId,
            config = payload.toRemoteDaemonConfigDto(),
            initialState = null,
        ).map { it.toDomainProbe() }

    override suspend fun deployLoopbackFlareSolverr(serverId: String): Result<Unit> =
        gateway.deployLoopbackFlareSolverr(serverId)

    override suspend fun pushConfigAndReload(
        serverId: String,
        payload: RemoteRestockSyncPayload,
    ): Result<Unit> =
        gateway.pushConfigAndReload(
            serverId = serverId,
            config = payload.toRemoteDaemonConfigDto(),
        )

    override suspend fun pullStateAndEvents(
        serverId: String,
        afterEpochMillis: Long,
    ): Result<RemotePulledSnapshot> =
        gateway.pullStateAndEvents(
            serverId = serverId,
            afterEpochMillis = afterEpochMillis,
        ).map { it.toDomainSnapshot() }

    override suspend fun checkHealth(
        serverId: String,
        afterEpochMillis: Long,
    ): Result<RemoteHostHealthCheckResult> =
        pullStateAndEvents(
            serverId = serverId,
            afterEpochMillis = afterEpochMillis,
        ).map { pulled ->
            val heartbeatStale = pulled.daemonRunning &&
                pulled.serverNowEpochMillis > 0L &&
                pulled.lastHeartbeatEpochMillis > 0L &&
                (pulled.serverNowEpochMillis - pulled.lastHeartbeatEpochMillis) >
                RemoteRestockExecutionPort.HUNG_DAEMON_HEARTBEAT_STALE_MILLIS
            val effectiveRunning = pulled.daemonRunning && !heartbeatStale
            val errorMsg = when {
                !pulled.daemonRunning -> "远端补货守护进程未在运行"
                heartbeatStale -> "远端补货守护进程心跳已停滞超过 10 分钟，疑似卡死"
                else -> null
            }
            RemoteHostHealthCheckResult(
                reachable = true,
                daemonRunning = effectiveRunning,
                keepAliveModeLabel = pulled.keepAliveModeLabel,
                lastHeartbeatEpochMillis = pulled.lastHeartbeatEpochMillis,
                localFlareSolverrReachable = pulled.localFlareSolverrReachable,
                pulledSnapshot = pulled,
                errorSummary = errorMsg,
            )
        }

    override suspend fun probeUrlViaRemote(
        serverId: String,
        rawUrl: String,
        customInStockKeyword: String,
        customOutOfStockKeyword: String,
        flareSolverrEnabled: Boolean,
        flareSolverrUrl: String,
        flareSolverrTimeoutMillis: Int,
    ): Result<StockAnalysisResult> {
        val flareDto = RemoteFlareSolverrDto(
            enabled = flareSolverrEnabled && flareSolverrUrl.isNotBlank(),
            baseUrl = if (flareSolverrEnabled) flareSolverrUrl else "",
            maxTimeoutMillis = flareSolverrTimeoutMillis,
        ).normalized()
        return gateway.probeUrlViaRemote(
            serverId = serverId,
            rawUrl = rawUrl,
            customInStockKeyword = customInStockKeyword,
            customOutOfStockKeyword = customOutOfStockKeyword,
            flareSolverr = flareDto,
        )
    }

    override suspend fun sendRemoteTestPush(
        serverId: String,
        payload: RemoteRestockSyncPayload,
    ): Result<Unit> =
        gateway.sendRemoteTestPush(
            serverId = serverId,
            config = payload.toRemoteDaemonConfigDto(),
        )

    override suspend fun migrateHost(
        fromServerId: String?,
        toServerId: String,
        payload: RemoteRestockSyncPayload,
    ): Result<RemoteHostEnvProbe> =
        gateway.migrateHost(
            fromServerId = fromServerId,
            toServerId = toServerId,
            config = payload.toRemoteDaemonConfigDto(),
        ).map { it.toDomainProbe() }

    override suspend fun uninstallAndWipe(serverId: String): Result<Unit> =
        gateway.uninstallAndWipe(serverId)

    companion object {
        internal fun RemoteRestockSyncPayload.toRemoteDaemonConfigDto(): RemoteDaemonConfigDto {
            val mappedFlare = toRemoteFlareSolverrDto(
                mode = flareSolverrMode,
                url = flareSolverrUrl,
                timeoutMillis = flareSolverrTimeoutMillis,
            )
            val mappedPush = toRemotePushChannelsDto(
                config = pushChannels,
                usesPushOverride = usesPushOverride,
            )
            return RemoteDaemonConfigDto(
                schemaVersion = RemoteDaemonConfigDto.CURRENT_SCHEMA_VERSION,
                serverAlias = serverAlias.trim(),
                heartbeatMode = heartbeatDigestMode.toRemoteHeartbeatDigestMode(),
                flareSolverr = mappedFlare,
                pushChannels = mappedPush,
                watches = watches.map { it.toRemoteWatchRuleDto() },
            ).normalized()
        }

        internal fun RestockWatchItem.toRemoteWatchRuleDto(): RemoteWatchRuleDto =
            RemoteWatchRuleDto(
                id = id,
                title = title,
                rawUrl = rawUrl,
                resolvedOrderUrl = resolvedOrderUrl,
                panelType = panelType,
                priceHint = priceHint,
                customInStockKeyword = customInStockKeyword,
                customOutOfStockKeyword = customOutOfStockKeyword,
                pollIntervalSeconds = effectivePollIntervalSeconds,
                isEnabled = isEnabled,
                sourceTopicId = sourceTopicId,
            ).normalized()

        internal fun CloudHeartbeatDigestMode.toRemoteHeartbeatDigestMode(): RemoteHeartbeatDigestMode =
            when (this) {
                CloudHeartbeatDigestMode.OFF -> RemoteHeartbeatDigestMode.OFF
                CloudHeartbeatDigestMode.DAILY -> RemoteHeartbeatDigestMode.DAILY
                CloudHeartbeatDigestMode.WEEKLY -> RemoteHeartbeatDigestMode.WEEKLY
            }

        internal fun toRemoteFlareSolverrDto(
            mode: CloudFlareSolverrMode,
            url: String,
            timeoutMillis: Int,
        ): RemoteFlareSolverrDto = when (mode) {
            CloudFlareSolverrMode.DISABLED -> RemoteFlareSolverrDto(
                enabled = false,
                baseUrl = "",
                maxTimeoutMillis = timeoutMillis,
            ).normalized()

            CloudFlareSolverrMode.LOOPBACK_127_0_0_1 -> RemoteFlareSolverrDto(
                enabled = true,
                baseUrl = RemoteFlareSolverrDto.LOOPBACK_BASE_URL,
                maxTimeoutMillis = timeoutMillis,
            ).normalized()

            CloudFlareSolverrMode.CUSTOM_URL -> {
                val trimmed = url.trim()
                RemoteFlareSolverrDto(
                    enabled = trimmed.isNotEmpty(),
                    baseUrl = trimmed,
                    maxTimeoutMillis = timeoutMillis,
                ).normalized()
            }
        }

        internal fun toRemotePushChannelsDto(
            config: AlertForwardingConfig,
            usesPushOverride: Boolean,
        ): RemotePushChannelsDto {
            // Isolated push overrides apply directly per enabled channel; global push channels
            // honor the global forwarding master switch (`config.enabled`). Disabled channels
            // never upload secrets to the remote VPS.
            val channelsAllowed = usesPushOverride || config.enabled

            val tgToken = config.telegram.botToken.trim()
            val tgChatId = config.telegram.chatId.trim()
            val tgEnabled = channelsAllowed && config.telegram.enabled &&
                tgToken.isNotEmpty() && tgChatId.isNotEmpty()
            val telegramDto = if (tgEnabled) {
                RemoteTelegramPushDto(
                    enabled = true,
                    botToken = tgToken,
                    chatId = tgChatId,
                    messageThreadId = config.telegram.messageThreadId?.takeIf { it > 0L },
                    apiBaseUrl = config.telegram.apiBaseUrl
                        .trim()
                        .trimEnd('/')
                        .ifBlank { RemoteTelegramPushDto.DEFAULT_API_BASE_URL },
                    disableNotification = config.telegram.disableNotification,
                )
            } else {
                RemoteTelegramPushDto(enabled = false)
            }

            val barkServerUrl = config.bark.serverUrl
                .trim()
                .ifBlank { RemoteBarkPushDto.DEFAULT_SERVER_URL }
            val barkDeviceKey = config.bark.deviceKey.trim()
            val barkEnabled = channelsAllowed && config.bark.enabled &&
                barkServerUrl.isNotEmpty() && barkDeviceKey.isNotEmpty()
            val barkDto = if (barkEnabled) {
                RemoteBarkPushDto(
                    enabled = true,
                    serverUrl = barkServerUrl,
                    deviceKey = barkDeviceKey,
                    sound = config.bark.sound.trim(),
                    group = config.bark.group.trim().ifBlank { "Anode" },
                    isArchive = config.bark.isArchive,
                )
            } else {
                RemoteBarkPushDto(enabled = false)
            }

            val webhookUrl = config.webhook.url.trim()
            val webhookEnabled = channelsAllowed && config.webhook.enabled && webhookUrl.isNotEmpty()
            val webhookDto = if (webhookEnabled) {
                RemoteWebhookPushDto(
                    enabled = true,
                    url = webhookUrl,
                    secretHeaderName = config.webhook.secretHeaderName
                        .trim()
                        .ifBlank { RemoteWebhookPushDto.DEFAULT_SECRET_HEADER_NAME },
                    secretValue = config.webhook.secretValue.trim(),
                    customHeaders = config.webhook.customHeaders.entries
                        .mapNotNull { (key, value) ->
                            val cleanKey = key.trim()
                            if (cleanKey.isEmpty() || value.isEmpty()) null else cleanKey to value
                        }
                        .toMap(),
                )
            } else {
                RemoteWebhookPushDto(enabled = false)
            }

            return RemotePushChannelsDto(
                telegram = telegramDto,
                bark = barkDto,
                webhook = webhookDto,
            )
        }

        internal fun RemoteEnvProbeResult.toDomainProbe(): RemoteHostEnvProbe =
            RemoteHostEnvProbe(
                python3Available = python3Available,
                pythonVersion = pythonVersion.trim(),
                isRoot = isRoot,
                hasSudoNoPasswd = hasSudoNoPasswd,
                hasSystemd = hasSystemd,
                hasUserSystemd = hasUserSystemd,
                hasCrontab = hasCrontab,
                hasDocker = hasDocker,
                dockerDaemonReady = dockerDaemonReady,
                totalMemoryMb = totalMemoryMb.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                availableMemoryMb = availableMemoryMb.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                localFlareSolverrReachable = localFlareSolverrReachable,
                installedScriptVersion = installedScriptVersion,
                isDaemonRunning = isDaemonRunning,
                keepAliveModeLabel = keepAliveMode.toKeepAliveBadgeLabel(),
                warningSummary = warningSummary?.trim()?.takeIf { it.isNotEmpty() },
            )

        internal fun RemotePullResult.toDomainSnapshot(): RemotePulledSnapshot {
            val daemonState = state
            val mappedWatchStatuses = daemonState?.watches.orEmpty().mapValues { (key, dto) ->
                dto.toDomainWatchStatus(fallbackWatchId = key)
            }
            val stateVersion = daemonState?.scriptVersion?.takeIf { it > 0 }
            val diskVersion = installedScriptVersion?.takeIf { it > 0 }
            val resolvedScriptVersion = when {
                stateVersion != null && diskVersion != null -> minOf(stateVersion, diskVersion)
                stateVersion != null -> stateVersion
                diskVersion != null -> diskVersion
                else -> 0
            }
            return RemotePulledSnapshot(
                daemonRunning = daemonRunning,
                keepAliveModeLabel = keepAliveMode.toKeepAliveBadgeLabel(),
                scriptVersion = resolvedScriptVersion,
                daemonPid = daemonState?.daemonPid,
                startedAtEpochMillis = daemonState?.startedAtEpochMillis ?: 0L,
                lastHeartbeatEpochMillis = daemonState?.lastHeartbeatEpochMillis ?: 0L,
                totalChecksCount = daemonState?.totalChecksCount ?: 0L,
                localFlareSolverrReachable = localFlareSolverrReachable,
                watchStatuses = mappedWatchStatuses,
                events = events.map { it.toDomainEvent() },
                serverNowEpochMillis = serverNowEpochMillis.coerceAtLeast(0L),
            )
        }

        private fun RemoteKeepAliveMode.toKeepAliveBadgeLabel(): String =
            if (this == RemoteKeepAliveMode.NONE) "" else badgeLabel

        private fun RemoteWatchRuntimeStateDto.toDomainWatchStatus(
            fallbackWatchId: String,
        ): RemoteWatchStatusSnapshot = RemoteWatchStatusSnapshot(
            watchId = watchId.trim().ifBlank { fallbackWatchId },
            stockStatus = stockStatus,
            alertWaveArmed = alertWaveArmed,
            lastCheckedEpochMillis = lastCheckedEpochMillis.coerceAtLeast(0L),
            lastRestockedEpochMillis = lastRestockedEpochMillis.coerceAtLeast(0L),
            consecutiveErrors = consecutiveErrors.coerceAtLeast(0),
            lastErrorMessage = lastErrorMessage?.trim()?.takeIf { it.isNotEmpty() },
            lastEvidenceSummary = lastEvidenceSummary.trim(),
            detectedTitle = detectedTitle?.trim()?.takeIf { it.isNotEmpty() },
            detectedPriceHint = detectedPriceHint?.trim()?.takeIf { it.isNotEmpty() },
            panelType = panelType,
        )

        private fun RemoteRestockWaveEventDto.toDomainEvent(): RestockEventRecord =
            RestockEventRecord(
                id = id,
                watchItemId = watchItemId,
                watchTitle = watchTitle,
                resolvedOrderUrl = resolvedOrderUrl,
                panelType = panelType,
                priceHint = priceHint,
                previousStatus = RestockStockStatus.OUT_OF_STOCK,
                detectedStatus = RestockStockStatus.IN_STOCK,
                evidenceSummary = evidenceSummary,
                detectedAtEpochMillis = detectedAtEpochMillis.coerceAtLeast(0L),
                isRead = false,
                sourceTopicId = sourceTopicId,
            )
    }
}
