package com.nodeseek.app.data.tgcloud.remote

import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.alerts.TelegramNotificationType
import com.nodeseek.app.domain.tgcloud.TgCloudEnvProbe
import com.nodeseek.app.domain.tgcloud.TgCloudExecutionPort
import com.nodeseek.app.domain.tgcloud.TgCloudHealthCheckResult
import com.nodeseek.app.domain.tgcloud.TgCloudModuleId
import com.nodeseek.app.domain.tgcloud.TgCloudModuleRuntimeSnapshot
import com.nodeseek.app.domain.tgcloud.TgCloudModuleStatus
import com.nodeseek.app.domain.tgcloud.TgCloudNodeSeekAuthPayload
import com.nodeseek.app.domain.tgcloud.TgCloudPulledSnapshot
import com.nodeseek.app.domain.tgcloud.TgCloudSeekMailOtpPayload
import com.nodeseek.app.domain.tgcloud.TgCloudSyncPayload
import com.nodeseek.app.domain.tgcloud.TgCloudWatermarksSnapshot
import com.nodeseek.app.domain.tgcloud.tgCloudModuleIdOrNull

/**
 * Production adapter bridging [TgCloudGateway] ([TgCloudSshManager]) onto the domain
 * [TgCloudExecutionPort] consumed by `TgCloudCoordinator`.
 *
 * Security invariants enforced at the serialization boundary:
 * - Disabled push channels never upload secrets (`botToken`, `deviceKey`, `secretValue`) to the VPS.
 * - `RESTOCK_AVAILABLE` and `SSH_BENCHMARK_COMPLETED` are strictly excluded from the cloud payload.
 * - `SeekMail` API key is NEVER uploaded unless both `seekMailOtpConfig.enabled` and
 *   `TelegramNotificationType.SEEK_MAIL_OTP` are explicitly enabled.
 * - NodeSeek session cookies are only uploaded when at least one cookie-requiring module
 *   (`INBOX` or `RADAR_TRACKED`) is selected.
 */
class TgCloudGatewayExecutionAdapter(
    private val gateway: TgCloudGateway,
) : TgCloudExecutionPort {

    override val isAvailable: Boolean = true

    override suspend fun probeEnvironment(serverId: String): Result<TgCloudEnvProbe> =
        gateway.probeEnvironment(serverId)

    override suspend fun deployOrUpgrade(
        serverId: String,
        payload: TgCloudSyncPayload,
    ): Result<TgCloudEnvProbe> =
        gateway.deployOrUpgradeDaemon(
            serverId = serverId,
            config = payload.toRemoteConfigDto(),
            initialStateJson = null,
        )

    override suspend fun pushConfigAndReload(
        serverId: String,
        payload: TgCloudSyncPayload,
    ): Result<Unit> =
        gateway.pushConfigAndReload(
            serverId = serverId,
            config = payload.toRemoteConfigDto(),
        )

    override suspend fun pullStateAndEvents(
        serverId: String,
        afterEpochMillis: Long,
    ): Result<TgCloudPulledSnapshot> =
        gateway.pullStateAndEvents(
            serverId = serverId,
            afterEpochMillis = afterEpochMillis,
        ).map { it.toDomainSnapshot() }

    override suspend fun checkHealth(
        serverId: String,
        afterEpochMillis: Long,
    ): Result<TgCloudHealthCheckResult> =
        pullStateAndEvents(
            serverId = serverId,
            afterEpochMillis = afterEpochMillis,
        ).map { pulled ->
            val heartbeatAgeMs = if (
                pulled.daemonRunning &&
                pulled.serverNowEpochMillis > 0L &&
                pulled.lastHeartbeatEpochMillis > 0L
            ) {
                pulled.serverNowEpochMillis - pulled.lastHeartbeatEpochMillis
            } else {
                0L
            }
            val heartbeatStale = heartbeatAgeMs > TgCloudExecutionPort.HUNG_DAEMON_HEARTBEAT_STALE_MILLIS
            val effectiveRunning = pulled.daemonRunning && !heartbeatStale
            val errorMsg = when {
                !pulled.daemonRunning -> "远端 Telegram 云托管守护进程未在运行"
                heartbeatStale -> {
                    val staleMinutes = (heartbeatAgeMs / 60_000L).coerceAtLeast(1L)
                    "远端 Telegram 云托管守护进程心跳已停滞约 $staleMinutes 分钟（疑似假死或卡死），建议在云端同步或重启守护"
                }
                else -> null
            }
            TgCloudHealthCheckResult(
                reachable = true,
                daemonRunning = effectiveRunning,
                keepAliveModeLabel = pulled.keepAliveModeLabel,
                lastHeartbeatEpochMillis = pulled.lastHeartbeatEpochMillis,
                pulledSnapshot = pulled,
                errorSummary = errorMsg,
            )
        }

    override suspend fun sendRemoteTestPush(
        serverId: String,
        payload: TgCloudSyncPayload,
    ): Result<Unit> =
        gateway.sendRemoteTestPush(
            serverId = serverId,
            config = payload.toRemoteTestPushConfigDto(),
        )

    override suspend fun migrateHost(
        fromServerId: String?,
        toServerId: String,
        payload: TgCloudSyncPayload,
    ): Result<TgCloudEnvProbe> =
        gateway.migrateHost(
            fromServerId = fromServerId,
            toServerId = toServerId,
            config = payload.toRemoteConfigDto(),
        )

    override suspend fun uninstallAndWipe(serverId: String): Result<Unit> =
        gateway.uninstallAndWipe(serverId)

    companion object {
        internal fun TgCloudSyncPayload.toRemoteTestPushConfigDto(): TgCloudRemoteConfigDto =
            TgCloudRemoteConfigDto(
                schemaVersion = TgCloudRemoteConfigDto.CURRENT_SCHEMA_VERSION,
                serverAlias = serverAlias.trim(),
                pollingTier = pollingTier.wireName,
                interactiveStatusCommandEnabled = false,
                outboundProxyUrl = outboundProxyUrl.trim(),
                selectedTelegramTypes = effectiveCloudTelegramTypes.map { it.name }.sorted(),
                pushChannels = toRemotePushChannelsDto(pushChannels),
            )

        internal fun TgCloudSyncPayload.toRemoteConfigDto(): TgCloudRemoteConfigDto {
            val cloudTypes = effectiveCloudTelegramTypes
            val activeModules = cloudTypes.mapNotNull { it.tgCloudModuleIdOrNull() }.toSet()
            val needsNodeSeekCookies = TgCloudModuleId.INBOX in activeModules ||
                TgCloudModuleId.RADAR_TRACKED in activeModules

            val sanitizedAuth = if (needsNodeSeekCookies) {
                val cleanedCookies = nodeSeekAuth.cookies.entries
                    .mapNotNull { (k, v) ->
                        val ck = k.trim()
                        val cv = v.trim()
                        if (ck.isEmpty() || cv.isEmpty()) null else ck to cv
                    }
                    .toMap()
                TgCloudNodeSeekAuthPayload(
                    cookies = cleanedCookies,
                    cookieHeader = nodeSeekAuth.cookieHeader.trim(),
                    userAgent = nodeSeekAuth.userAgent.trim(),
                    boundUid = nodeSeekAuth.boundUid,
                    boundUsername = nodeSeekAuth.boundUsername.trim(),
                )
            } else {
                TgCloudNodeSeekAuthPayload(
                    boundUid = nodeSeekAuth.boundUid,
                    boundUsername = nodeSeekAuth.boundUsername.trim(),
                )
            }

            val sanitizedSeekMail = if (
                TelegramNotificationType.SEEK_MAIL_OTP in cloudTypes &&
                seekMailOtpConfig.isConfigured
            ) {
                TgCloudSeekMailOtpPayload(
                    enabled = true,
                    apiKey = seekMailOtpConfig.apiKey.trim(),
                    baseUrl = seekMailOtpConfig.baseUrl
                        .trim()
                        .trimEnd('/')
                        .ifBlank { TgCloudSeekMailOtpPayload.DEFAULT_BASE_URL },
                )
            } else {
                TgCloudSeekMailOtpPayload(enabled = false, apiKey = "")
            }

            return TgCloudRemoteConfigDto(
                schemaVersion = TgCloudRemoteConfigDto.CURRENT_SCHEMA_VERSION,
                serverAlias = serverAlias.trim(),
                pollingTier = pollingTier.wireName,
                interactiveStatusCommandEnabled = interactiveStatusCommandEnabled,
                outboundProxyUrl = outboundProxyUrl.trim(),
                selectedTelegramTypes = cloudTypes.map { it.name }.sorted(),
                pushChannels = toRemotePushChannelsDto(pushChannels),
                nodeSeekAuth = sanitizedAuth,
                keywordRules = keywordRules.map { rule ->
                    rule.copy(
                        keyword = rule.keyword.trim(),
                        excludeWords = rule.excludeWords.trim(),
                        categorySlug = rule.categorySlug.trim().lowercase(),
                        matchMode = rule.matchMode.trim().uppercase().ifBlank { "CONTAINS" },
                    )
                },
                trackedTopics = trackedTopics.map { t ->
                    TgCloudTrackedTopicPayloadWire(
                        topicId = t.topicId,
                        title = t.title.trim(),
                        categoryName = t.categoryName.trim(),
                        lastKnownFloor = t.lastKnownFloor,
                        isActive = t.isActive,
                    )
                },
                probePanels = probePanels.map { p ->
                    p.copy(
                        id = p.id.trim(),
                        name = p.name.trim(),
                        baseUrl = p.baseUrl.trim().trimEnd('/'),
                        panelType = p.panelType.trim().uppercase().ifBlank { "AUTO" },
                        apiToken = if (p.enabled) p.apiToken.trim() else "",
                    )
                },
                renewalTargets = renewalTargets.map { r ->
                    r.copy(
                        assetId = r.assetId.trim(),
                        assetName = r.assetName.trim(),
                        assetKind = r.assetKind.trim().uppercase().ifBlank { "VPS" },
                        providerName = r.providerName.trim(),
                        expiryDateIso = r.expiryDateIso.trim(),
                        remindDaysBeforeExpiry = r.remindDaysBeforeExpiry.coerceIn(1, 365),
                        renewalAmountText = r.renewalAmountText.trim(),
                        renewalCnyText = r.renewalCnyText.trim(),
                        domainName = r.domainName?.trim()?.takeIf { it.isNotEmpty() },
                        tlsHost = r.tlsHost?.trim()?.takeIf { it.isNotEmpty() },
                        tlsPort = r.tlsPort.coerceIn(1, 65535),
                        linkedProbeKey = r.linkedProbeKey?.trim()?.takeIf { it.isNotEmpty() },
                    )
                },
                overseasFilterConfig = overseasFilterConfig,
                seekMailOtpConfig = sanitizedSeekMail,
                initialWatermarks = initialWatermarks,
            )
        }

        internal fun toRemotePushChannelsDto(
            config: AlertForwardingConfig,
        ): TgCloudRemotePushChannelsDto {
            val tgToken = config.telegram.botToken.trim()
            val tgChatId = config.telegram.chatId.trim()
            val tgEnabled = config.telegram.enabled && tgToken.isNotEmpty() && tgChatId.isNotEmpty()
            val telegramDto = if (tgEnabled) {
                TgCloudRemoteTelegramPushDto(
                    enabled = true,
                    botToken = tgToken,
                    chatId = tgChatId,
                    messageThreadId = config.telegram.messageThreadId?.takeIf { it > 0L },
                    apiBaseUrl = config.telegram.apiBaseUrl
                        .trim()
                        .trimEnd('/')
                        .ifBlank { TgCloudRemoteTelegramPushDto.DEFAULT_API_BASE_URL },
                    disableNotification = config.telegram.disableNotification,
                    botUsername = config.telegram.botUsername.trim().removePrefix("@"),
                )
            } else {
                TgCloudRemoteTelegramPushDto(enabled = false)
            }

            val mirrorAllowed = config.enabled

            val barkServerUrl = config.bark.serverUrl
                .trim()
                .ifBlank { TgCloudRemoteBarkPushDto.DEFAULT_SERVER_URL }
            val barkDeviceKey = config.bark.deviceKey.trim()
            val barkEnabled = mirrorAllowed && config.bark.enabled &&
                barkServerUrl.isNotEmpty() && barkDeviceKey.isNotEmpty()
            val barkDto = if (barkEnabled) {
                TgCloudRemoteBarkPushDto(
                    enabled = true,
                    serverUrl = barkServerUrl,
                    deviceKey = barkDeviceKey,
                    sound = config.bark.sound.trim(),
                    group = config.bark.group.trim().ifBlank { "Anode" },
                    isArchive = config.bark.isArchive,
                )
            } else {
                TgCloudRemoteBarkPushDto(enabled = false)
            }

            val webhookUrl = config.webhook.url.trim()
            val webhookEnabled = mirrorAllowed && config.webhook.enabled && webhookUrl.isNotEmpty()
            val webhookDto = if (webhookEnabled) {
                TgCloudRemoteWebhookPushDto(
                    enabled = true,
                    url = webhookUrl,
                    secretHeaderName = config.webhook.secretHeaderName
                        .trim()
                        .ifBlank { TgCloudRemoteWebhookPushDto.DEFAULT_SECRET_HEADER_NAME },
                    secretValue = config.webhook.secretValue.trim(),
                    customHeaders = config.webhook.customHeaders.entries
                        .mapNotNull { (key, value) ->
                            val cleanKey = key.trim()
                            if (cleanKey.isEmpty() || value.isEmpty()) null else cleanKey to value
                        }
                        .toMap(),
                )
            } else {
                TgCloudRemoteWebhookPushDto(enabled = false)
            }

            return TgCloudRemotePushChannelsDto(
                telegram = telegramDto,
                bark = barkDto,
                webhook = webhookDto,
            )
        }

        internal fun TgCloudPullResult.toDomainSnapshot(): TgCloudPulledSnapshot {
            val st = state
            val mappedModules = LinkedHashMap<TgCloudModuleId, TgCloudModuleRuntimeSnapshot>()
            st?.modules.orEmpty().forEach { (rawKey, dto) ->
                val moduleId = TgCloudModuleId.fromWireName(dto.moduleId.ifBlank { rawKey })
                    ?: return@forEach
                mappedModules[moduleId] = TgCloudModuleRuntimeSnapshot(
                    moduleId = moduleId,
                    status = TgCloudModuleStatus.fromWireName(dto.status),
                    lastCheckedEpochMillis = dto.lastCheckedEpochMillis.coerceAtLeast(0L),
                    lastHitEpochMillis = dto.lastHitEpochMillis.coerceAtLeast(0L),
                    totalHitsCount = dto.totalHitsCount.coerceAtLeast(0L),
                    consecutiveErrors = dto.consecutiveErrors.coerceAtLeast(0),
                    lastErrorMessage = dto.lastErrorMessage?.trim()?.takeIf { it.isNotEmpty() },
                    totalChecksCount = dto.totalChecksCount.coerceAtLeast(0L),
                )
            }

            val stateVersion = st?.scriptVersion?.takeIf { it > 0 }
            val diskVersion = installedScriptVersion?.takeIf { it > 0 }
            val resolvedVersion = when {
                stateVersion != null && diskVersion != null -> minOf(stateVersion, diskVersion)
                stateVersion != null -> stateVersion
                diskVersion != null -> diskVersion
                else -> 0
            }

            return TgCloudPulledSnapshot(
                daemonRunning = daemonRunning,
                keepAliveModeLabel = keepAliveModeLabel,
                scriptVersion = resolvedVersion,
                daemonPid = st?.daemonPid,
                startedAtEpochMillis = st?.startedAtEpochMillis?.coerceAtLeast(0L) ?: 0L,
                lastHeartbeatEpochMillis = st?.lastHeartbeatEpochMillis?.coerceAtLeast(0L) ?: 0L,
                statusCommandConflictDisabled = st?.statusCommandConflictDisabled ?: false,
                moduleSnapshots = mappedModules,
                watermarks = st?.watermarks ?: TgCloudWatermarksSnapshot(),
                events = events,
                serverNowEpochMillis = serverNowEpochMillis.coerceAtLeast(0L),
            )
        }
    }
}
