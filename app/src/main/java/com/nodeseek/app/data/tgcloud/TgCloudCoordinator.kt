package com.nodeseek.app.data.tgcloud

import com.nodeseek.app.data.activity.ActivityPreferencesStore
import com.nodeseek.app.data.local.RadarWatermarkStore
import com.nodeseek.app.data.network.SessionCookieStore
import com.nodeseek.app.data.network.UserAgentProvider
import com.nodeseek.app.data.network.WebViewCookieBridge
import com.nodeseek.app.data.overseas.OverseasPromoPreferencesStore
import com.nodeseek.app.domain.activity.ActivityMonitorController
import com.nodeseek.app.domain.activity.ActivityMonitorSettings
import com.nodeseek.app.domain.alerts.AlertEventCategory
import com.nodeseek.app.domain.alerts.AlertForwarder
import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.alerts.TelegramNotificationType
import com.nodeseek.app.domain.fleet.FleetMonitorSettings
import com.nodeseek.app.domain.fleet.FleetRepository
import com.nodeseek.app.domain.fleet.ProbePanelConfig
import com.nodeseek.app.domain.fleet.ProbeServerSnapshot
import com.nodeseek.app.domain.fleet.VpsAssetRecord
import com.nodeseek.app.domain.model.CookieHostScope
import com.nodeseek.app.domain.model.StoredCookieRecord
import com.nodeseek.app.domain.model.TopicDetailPage
import com.nodeseek.app.domain.overseas.OverseasIntelRepository
import com.nodeseek.app.domain.overseas.OverseasOfferFilterConfig
import com.nodeseek.app.domain.overseas.OverseasPromoMonitorController
import com.nodeseek.app.domain.overseas.OverseasPromoMonitorSettings
import com.nodeseek.app.domain.radar.KeywordWatchRule
import com.nodeseek.app.domain.radar.LocalAlertKind
import com.nodeseek.app.domain.radar.LocalAlertRecord
import com.nodeseek.app.domain.radar.RadarMonitorSyncSupport
import com.nodeseek.app.domain.radar.RadarPollingSettings
import com.nodeseek.app.domain.radar.RadarRepository
import com.nodeseek.app.domain.radar.TrackedTopic
import com.nodeseek.app.domain.repository.AccountCookieVault
import com.nodeseek.app.domain.repository.SessionRepository
import com.nodeseek.app.domain.repository.SettingsRepository
import com.nodeseek.app.domain.ssh.SshServerProfile
import com.nodeseek.app.domain.ssh.SshVaultRepository
import com.nodeseek.app.domain.tgcloud.NoOpTgCloudExecutionPort
import com.nodeseek.app.domain.tgcloud.TgCloudCoordinatorContract
import com.nodeseek.app.domain.tgcloud.TgCloudCoordinatorState
import com.nodeseek.app.domain.tgcloud.TgCloudEnvProbe
import com.nodeseek.app.domain.tgcloud.TgCloudExecutionPort
import com.nodeseek.app.domain.tgcloud.TgCloudHealthCheckResult
import com.nodeseek.app.domain.tgcloud.TgCloudHealthState
import com.nodeseek.app.domain.tgcloud.TgCloudHostSettings
import com.nodeseek.app.domain.tgcloud.TgCloudKeywordRulePayload
import com.nodeseek.app.domain.tgcloud.TgCloudModuleId
import com.nodeseek.app.domain.tgcloud.TgCloudModuleRuntimeSnapshot
import com.nodeseek.app.domain.tgcloud.TgCloudModuleStatus
import com.nodeseek.app.domain.tgcloud.TgCloudNodeSeekAuthPayload
import com.nodeseek.app.domain.tgcloud.TgCloudOverseasFilterPayload
import com.nodeseek.app.domain.tgcloud.TgCloudPollingTier
import com.nodeseek.app.domain.tgcloud.TgCloudProbePanelPayload
import com.nodeseek.app.domain.tgcloud.TgCloudPulledSnapshot
import com.nodeseek.app.domain.tgcloud.TgCloudRenewalTargetPayload
import com.nodeseek.app.domain.tgcloud.TgCloudSecrets
import com.nodeseek.app.domain.tgcloud.TgCloudSeekMailOtpPayload
import com.nodeseek.app.domain.tgcloud.TgCloudSyncPayload
import com.nodeseek.app.domain.tgcloud.TgCloudTrackedTopicPayload
import com.nodeseek.app.domain.tgcloud.TgCloudWatermarksSnapshot
import com.nodeseek.app.domain.tgcloud.tgCloudModuleIdOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Coordinates the 24/7 VPS Telegram Cloud Monitor lifecycle:
 * - Serializes all remote VPS SSH / Panel Terminal operations via a non-reentrant [Mutex]
 * - Multi-account safe session binding (`boundAccountUid`): reads live cookies only when the active
 *   session matches `boundAccountUid`, otherwise decrypts the bound account slot from [AccountCookieVault]
 * - Debounced (~2.5s) automatic config push on alert, radar, fleet, overseas, activity, SeekMail,
 *   or bound-account cookie mutations
 * - Nezha/Komari probe-linked offline detection + throttled foreground health checks
 * - Silent history and watermark backfill into [RadarRepository], [RadarWatermarkStore],
 *   [OverseasPromoPreferencesStore], and [ActivityPreferencesStore]
 * - Per-type active cloud hosting query (`isTypeActivelyCloudHosted`) and dual-end WorkManager
 *   pause / offline-fallback evaluation
 */
class TgCloudCoordinator(
    private val settingsStore: TgCloudSettingsStore,
    private val alertForwarder: AlertForwarder,
    private val sshVaultRepository: SshVaultRepository,
    private val sessionRepository: SessionRepository,
    private val sessionCookieStore: SessionCookieStore,
    private val accountCookieVault: AccountCookieVault,
    private val userAgentProvider: UserAgentProvider,
    private val radarRepository: RadarRepository,
    private val radarWatermarkStore: RadarWatermarkStore,
    private val fleetRepository: FleetRepository? = null,
    private val overseasIntelRepository: OverseasIntelRepository? = null,
    private val overseasPromoMonitorController: OverseasPromoMonitorController? = null,
    private val overseasPromoPreferencesStore: OverseasPromoPreferencesStore? = null,
    private val activityMonitorController: ActivityMonitorController? = null,
    private val activityPreferencesStore: ActivityPreferencesStore? = null,
    private val settingsRepository: SettingsRepository? = null,
    private val executionPort: TgCloudExecutionPort = NoOpTgCloudExecutionPort,
    private val scope: CoroutineScope,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val syncDebounceMillis: Long = DEFAULT_SYNC_DEBOUNCE_MILLIS,
    private val healthCheckThrottleMillis: Long = DEFAULT_HEALTH_CHECK_THROTTLE_MILLIS,
    private val expectedScriptVersion: Int? = null,
) : TgCloudCoordinatorContract {

    private val _stateFlow = MutableStateFlow(
        TgCloudCoordinatorState(
            settings = settingsStore.settingsFlow.value,
            secrets = settingsStore.secretsFlow.value,
            moduleSnapshots = settingsStore.moduleSnapshotsFlow.value,
            isExecutionPortAvailable = executionPort.isAvailable,
        ),
    )
    override val stateFlow: StateFlow<TgCloudCoordinatorState> = _stateFlow.asStateFlow()

    private val lifecycleLock = Any()

    /**
     * Serializes all remote VPS operations so wizard actions (`probeEnvironment`,
     * `sendRemoteTestPush`, `deployAndEnable`, `migrateHost`, `uninstallAndDisable`),
     * foreground health checks, probe recovery checks, and background debounced syncs never
     * collide concurrently against the same VPS.
     *
     * Invariant: Kotlin [Mutex] is non-reentrant; every `*Locked` helper assumes this mutex is
     * already held by its caller and MUST NOT re-acquire it.
     */
    private val remoteOpMutex = Mutex()
    private val loadingFlagLock = Any()
    private var activeProbeOps: Int = 0
    private var activeTestPushOps: Int = 0

    private var storeObserverJob: Job? = null
    private var mutationObserverJob: Job? = null
    private var debounceSyncJob: Job? = null
    private var probeObserverJob: Job? = null

    @Volatile
    private var lastHealthCheckAttemptEpochMillis: Long = 0L

    @Volatile
    private var pendingRemoteSync: Boolean = false

    @Volatile
    private var lastSyncedFingerprint: SyncFingerprint? = null

    @Volatile
    private var lastSyncedAuthAndProxyFingerprint: AuthAndProxyFingerprint? = null

    private data class AuthAndProxyFingerprint(
        val useManualCookieOverride: Boolean,
        val boundAccountUid: Long?,
        val cookieHeader: String,
        val userAgent: String,
        val outboundProxyUrl: String,
    )

    private data class KeywordRuleFingerprint(
        val id: Long,
        val keyword: String,
        val excludeWords: String,
        val categorySlug: String,
        val matchMode: String,
        val isEnabled: Boolean,
    )

    private data class TrackedTopicConfigFingerprint(
        val topicId: Long,
        val title: String,
        val categoryName: String,
        val isActive: Boolean,
    )

    private data class SyncFingerprint(
        val hostedServerId: String?,
        val pollingTier: TgCloudPollingTier,
        val interactiveStatusCommandEnabled: Boolean,
        val seekMailCloudOtpEnabled: Boolean,
        val seekMailApiKey: String,
        val authAndProxy: AuthAndProxyFingerprint,
        val pushChannels: AlertForwardingConfig,
        val selectedCloudTypes: Set<TelegramNotificationType>,
        val keywordRules: List<KeywordRuleFingerprint>,
        val trackedTopics: List<TrackedTopicConfigFingerprint>,
        val probePanels: List<TgCloudProbePanelPayload>,
        val renewalTargets: List<TgCloudRenewalTargetPayload>,
        val overseasFilterConfig: TgCloudOverseasFilterPayload,
        val overseasNotificationsEnabled: Boolean,
        val activityNotificationsEnabled: Boolean,
    )

    private data class CoreMutationSnapshot(
        val persisted: TgCloudPersistedState,
        val pushConfig: AlertForwardingConfig,
        val keywordRules: List<KeywordWatchRule>,
        val trackedTopics: List<TrackedTopic>,
        val seekMailApiKey: String,
    )

    private data class FeatureMutationSnapshot(
        val panels: List<ProbePanelConfig>,
        val assets: List<VpsAssetRecord>,
        val overseasFilter: OverseasOfferFilterConfig?,
        val overseasNotificationsEnabled: Boolean,
        val activityNotificationsEnabled: Boolean,
    )

    private data class SessionMutationSnapshot(
        val activeUid: Long?,
        val activeUsername: String,
        val authVerifiedEpoch: Long,
        val boundVaultSlotLastUsed: Map<Long, Long>,
    )

    private data class ObservedMutationState(
        val enabled: Boolean,
        val hostedServerId: String?,
        val healthState: TgCloudHealthState,
        val fingerprint: SyncFingerprint,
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
            if (storeObserverJob?.isActive != true) {
                storeObserverJob = scope.launch {
                    val hydrated = settingsStore.ensureLoaded()
                    if (hydrated.settings.pendingRemoteSync) {
                        pendingRemoteSync = true
                    }
                    syncPersistedStateToUi(hydrated)
                    settingsStore.stateFlow.collect { persisted ->
                        syncPersistedStateToUi(persisted)
                    }
                }
            }
            if (mutationObserverJob?.isActive != true) {
                mutationObserverJob = scope.launch {
                    observeConfigMutations()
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
            storeObserverJob?.cancel()
            storeObserverJob = null
            mutationObserverJob?.cancel()
            mutationObserverJob = null
            debounceSyncJob?.cancel()
            debounceSyncJob = null
            probeObserverJob?.cancel()
            probeObserverJob = null
        }
    }

    override fun isTypeActivelyCloudHosted(type: TelegramNotificationType): Boolean {
        val moduleId = type.tgCloudModuleIdOrNull() ?: return false
        val state = _stateFlow.value
        val settings = state.settings
        if (!settings.enabled || settings.hostedServerId.isNullOrBlank()) {
            return false
        }
        if (settings.healthState != TgCloudHealthState.HEALTHY &&
            settings.healthState != TgCloudHealthState.PARTIAL_DEGRADED
        ) {
            return false
        }

        val seekMailKey = settingsRepository?.settings?.value?.seekMailApiKey.orEmpty()
        val selectedCloudTypes = resolveSelectedCloudTypes(
            pushConfig = alertForwarder.configFlow.value,
            settings = settings,
            seekMailApiKey = seekMailKey,
        )
        if (type !in selectedCloudTypes) {
            return false
        }

        val moduleSnapshot = state.moduleSnapshots[moduleId]
        return moduleSnapshot == null || moduleSnapshot.status == TgCloudModuleStatus.HEALTHY
    }

    override suspend fun probeEnvironment(serverId: String): Result<TgCloudEnvProbe> {
        val cleanId = serverId.trim()
        if (cleanId.isEmpty()) {
            return Result.failure(IllegalArgumentException("请选择有效的托管 VPS 主机"))
        }
        synchronized(loadingFlagLock) {
            activeProbeOps++
            _stateFlow.update { it.copy(isProbing = true) }
        }
        return try {
            remoteOpMutex.withLock {
                probeEnvironmentLocked(cleanId)
            }
        } finally {
            synchronized(loadingFlagLock) {
                activeProbeOps = (activeProbeOps - 1).coerceAtLeast(0)
                val stillActive = activeProbeOps > 0
                _stateFlow.update { it.copy(isProbing = stillActive) }
            }
        }
    }

    private suspend fun probeEnvironmentLocked(cleanId: String): Result<TgCloudEnvProbe> =
        executionPort.probeEnvironment(cleanId).onSuccess { probe ->
            _stateFlow.update { it.copy(lastEnvProbe = probe) }
        }

    override suspend fun updateSettings(
        transform: (TgCloudHostSettings) -> TgCloudHostSettings,
    ): TgCloudHostSettings {
        val updated = settingsStore.updateSettings(transform)
        syncPersistedStateToUi(settingsStore.stateFlow.value)
        return updated
    }

    override suspend fun updateSecrets(
        transform: (TgCloudSecrets) -> TgCloudSecrets,
    ): TgCloudSecrets {
        val updated = settingsStore.updateSecrets(transform)
        syncPersistedStateToUi(settingsStore.stateFlow.value)
        return updated
    }

    override suspend fun sendRemoteTestPush(
        serverId: String?,
        outboundProxyUrlOverride: String?,
    ): Result<Unit> {
        val persisted = settingsStore.ensureLoaded()
        val cleanId = serverId?.trim()?.takeIf { it.isNotEmpty() }
            ?: persisted.settings.hostedServerId?.trim()?.takeIf { it.isNotEmpty() }
            ?: return Result.failure(IllegalArgumentException("请选择托管 VPS 主机"))
        val effectiveProxyUrl = (outboundProxyUrlOverride ?: persisted.secrets.outboundProxyUrl).trim()
        if (!TgCloudSettingsStore.isValidOutboundProxyUrl(effectiveProxyUrl)) {
            return Result.failure(IllegalArgumentException("云端出口代理地址格式无效，请使用 http(s):// 或 socks5(h)://"))
        }

        synchronized(loadingFlagLock) {
            activeTestPushOps++
            _stateFlow.update { it.copy(isTestingPush = true) }
        }
        return try {
            remoteOpMutex.withLock {
                sendRemoteTestPushLocked(
                    cleanId = cleanId,
                    effectiveProxyUrl = effectiveProxyUrl,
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
        effectiveProxyUrl: String,
    ): Result<Unit> {
        val persisted = settingsStore.ensureLoaded()
        val currentSettings = persisted.settings
        val resolvedAlias = resolveServerAlias(cleanId, currentSettings.hostedServerAlias)
        val pushConfig = alertForwarder.configFlow.value
        val selectedTypes = resolveSelectedCloudTypes(
            pushConfig = pushConfig,
            settings = currentSettings,
            seekMailApiKey = "",
        )
        // Defense-in-depth: never attach NodeSeek cookies, probe tokens, or SeekMail API keys
        // to a remote test-push payload.
        val testPayload = TgCloudSyncPayload(
            serverAlias = resolvedAlias,
            pollingTier = currentSettings.pollingTier,
            interactiveStatusCommandEnabled = currentSettings.interactiveStatusCommandEnabled,
            outboundProxyUrl = effectiveProxyUrl,
            pushChannels = pushConfig,
            selectedTelegramTypes = selectedTypes,
        )
        return executionPort.sendRemoteTestPush(serverId = cleanId, payload = testPayload)
    }

    override suspend fun deployAndEnable(
        serverId: String,
        pollingTier: TgCloudPollingTier?,
        useManualCookieOverride: Boolean?,
        seekMailCloudOtpEnabled: Boolean?,
        interactiveStatusCommandEnabled: Boolean?,
        credentialUploadConsented: Boolean,
    ): Result<TgCloudEnvProbe> = remoteOpMutex.withLock {
        val cleanServerId = serverId.trim()
        if (cleanServerId.isEmpty()) {
            return@withLock Result.failure(IllegalArgumentException("请选择托管 VPS 主机"))
        }
        if (!credentialUploadConsented) {
            return@withLock Result.failure(IllegalArgumentException("请先确认同意将推送与会话凭据以 0600 权限写入所选 VPS"))
        }

        cancelPendingDebouncedSync()

        val previousPersisted = settingsStore.ensureLoaded()
        val previousSettings = previousPersisted.settings
        val secrets = previousPersisted.secrets
        if (!TgCloudSettingsStore.isValidOutboundProxyUrl(secrets.outboundProxyUrl)) {
            return@withLock Result.failure(IllegalArgumentException("云端出口代理地址格式无效，请使用 http(s):// 或 socks5(h)://"))
        }

        val previousServerId = previousSettings.hostedServerId
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val isSwitchingHost = previousSettings.enabled &&
            previousServerId != null &&
            previousServerId != cleanServerId

        val serverAlias = resolveServerAlias(
            serverId = cleanServerId,
            fallbackSnapshot = if (isSwitchingHost) "" else previousSettings.hostedServerAlias,
        )
        val (resolvedBoundUid, resolvedBoundUsername) = resolveBoundAccountForDeployLocked(previousSettings)

        val candidateSettings = previousSettings.copy(
            enabled = true,
            hostedServerId = cleanServerId,
            hostedServerAlias = serverAlias,
            pollingTier = pollingTier ?: previousSettings.pollingTier,
            boundAccountUid = resolvedBoundUid,
            boundAccountUsername = resolvedBoundUsername,
            useManualCookieOverride = useManualCookieOverride ?: previousSettings.useManualCookieOverride,
            seekMailCloudOtpEnabled = seekMailCloudOtpEnabled ?: previousSettings.seekMailCloudOtpEnabled,
            interactiveStatusCommandEnabled = interactiveStatusCommandEnabled
                ?: previousSettings.interactiveStatusCommandEnabled,
            healthState = TgCloudHealthState.DEPLOYING,
            lastErrorSummary = null,
            statusCommandConflictDisabled = false,
            credentialUploadConsented = true,
        ).normalized()

        val (payload, fingerprint) = buildSyncPayloadLocked(
            settings = candidateSettings,
            secrets = secrets,
            serverAlias = serverAlias,
        )

        _stateFlow.update { it.copy(isDeploying = true) }
        return@withLock try {
            settingsStore.updateSettings { current ->
                current.copy(
                    healthState = TgCloudHealthState.DEPLOYING,
                    lastErrorSummary = null,
                )
            }
            syncPersistedStateToUi(settingsStore.stateFlow.value)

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
                        val reason = "云端守护进程部署后未能保持运行状态（keepAlive=${envProbe.keepAliveModeLabel.ifBlank { "未知" }}），请检查远端日志 ~/.anode/tg_monitor/daemon.log"
                        val reverted = settingsStore.updateSettings {
                            previousSettings.copy(lastErrorSummary = reason)
                        }
                        syncPersistedStateToUi(settingsStore.stateFlow.value.copy(settings = reverted))
                        Result.failure(IllegalStateException(reason))
                    } else {
                        val now = clockMillis()
                        cancelPendingDebouncedSync()
                        lastSyncedFingerprint = fingerprint
                        lastSyncedAuthAndProxyFingerprint = fingerprint.authAndProxy
                        pendingRemoteSync = false
                        lastHealthCheckAttemptEpochMillis = now

                        val resolvedKeepAlive = envProbe.keepAliveModeLabel
                            .trim()
                            .ifBlank { envProbe.recommendedKeepAliveModeLabel }
                            .ifBlank { candidateSettings.keepAliveModeLabel }

                        val finalPersisted = settingsStore.updateState { current ->
                            current.copy(
                                settings = candidateSettings.copy(
                                    keepAliveModeLabel = resolvedKeepAlive,
                                    lastSyncedEpochMillis = now,
                                    lastHeartbeatEpochMillis = now,
                                    healthState = TgCloudHealthState.HEALTHY,
                                    lastErrorSummary = null,
                                    statusCommandConflictDisabled = false,
                                    pendingRemoteSync = false,
                                ),
                                moduleSnapshots = emptyMap(),
                            )
                        }
                        syncPersistedStateToUi(finalPersisted)
                        _stateFlow.update {
                            it.copy(
                                lastEnvProbe = envProbe,
                                lastCheckedHealthAtEpochMillis = now,
                            )
                        }
                        checkAndScheduleIfMutatedDuringDeployLocked(
                            settings = finalPersisted.settings,
                            secrets = finalPersisted.secrets,
                            deployedFingerprint = fingerprint,
                        )
                        Result.success(envProbe)
                    }
                },
                onFailure = { error ->
                    val reason = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "远端部署失败"
                    val reverted = settingsStore.updateSettings {
                        previousSettings.copy(lastErrorSummary = reason)
                    }
                    syncPersistedStateToUi(settingsStore.stateFlow.value.copy(settings = reverted))
                    Result.failure(error)
                },
            )
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                val restored = settingsStore.updateSettings { previousSettings }
                syncPersistedStateToUi(settingsStore.stateFlow.value.copy(settings = restored))
            }
            throw ce
        } finally {
            _stateFlow.update { it.copy(isDeploying = false) }
        }
    }

    override suspend fun syncNow(): Result<Unit> = remoteOpMutex.withLock {
        syncConfigLocked(resetPausedModulesOnSuccess = true)
    }

    /**
     * Hydrates persisted Telegram Cloud Monitor settings/secrets/snapshots from disk and
     * synchronizes [stateFlow]. Safe to call from cold-start background workers.
     */
    suspend fun ensureLoadedSettings(): TgCloudHostSettings {
        val hydrated = settingsStore.ensureLoaded()
        if (hydrated.settings.pendingRemoteSync) {
            pendingRemoteSync = true
        }
        syncPersistedStateToUi(hydrated)
        return hydrated.settings
    }

    override suspend fun checkHealthNow(force: Boolean): Result<TgCloudHealthCheckResult> {
        if (!executionPort.isAvailable) {
            return Result.failure(UnsupportedOperationException("Telegram 云托管执行端口未接入"))
        }
        val persisted = settingsStore.ensureLoaded()
        val settings = persisted.settings
        if (!settings.enabled || settings.hostedServerId.isNullOrBlank()) {
            return Result.failure(IllegalStateException("当前未启用 Telegram 云端托管"))
        }
        if (settings.healthState == TgCloudHealthState.DEPLOYING) {
            return Result.failure(IllegalStateException("云端守护正在部署中"))
        }
        val now = clockMillis()
        if (!force &&
            !pendingRemoteSync &&
            !settings.pendingRemoteSync &&
            lastHealthCheckAttemptEpochMillis > 0L &&
            (now - lastHealthCheckAttemptEpochMillis) < healthCheckThrottleMillis
        ) {
            return Result.success(buildCachedHealthCheckResult(settings))
        }
        return remoteOpMutex.withLock {
            checkHealthLocked(force = force)
        }
    }

    override suspend fun migrateHost(toServerId: String): Result<TgCloudEnvProbe> = remoteOpMutex.withLock {
        val cleanTargetId = toServerId.trim()
        if (cleanTargetId.isEmpty()) {
            return@withLock Result.failure(IllegalArgumentException("请选择目标 VPS 主机"))
        }
        val persisted = settingsStore.ensureLoaded()
        val currentSettings = persisted.settings
        val fromServerId = currentSettings.hostedServerId?.trim()?.takeIf { it.isNotEmpty() }
        if (currentSettings.enabled && fromServerId == cleanTargetId) {
            return@withLock Result.failure(IllegalArgumentException("目标主机与当前托管主机相同"))
        }
        if (!TgCloudSettingsStore.isValidOutboundProxyUrl(persisted.secrets.outboundProxyUrl)) {
            return@withLock Result.failure(IllegalArgumentException("云端出口代理地址格式无效，请使用 http(s):// 或 socks5(h)://"))
        }

        cancelPendingDebouncedSync()

        val targetAlias = resolveServerAlias(cleanTargetId, "")
        val (boundUid, boundUsername) = resolveBoundAccountForDeployLocked(currentSettings)
        val targetSettings = currentSettings.copy(
            enabled = true,
            hostedServerId = cleanTargetId,
            hostedServerAlias = targetAlias,
            boundAccountUid = boundUid,
            boundAccountUsername = boundUsername,
            credentialUploadConsented = true,
        ).normalized()

        val (payload, fingerprint) = buildSyncPayloadLocked(
            settings = targetSettings,
            secrets = persisted.secrets,
            serverAlias = targetAlias,
        )

        _stateFlow.update { it.copy(isMigrating = true) }
        return@withLock try {
            val migrateResult = executionPort.migrateHost(
                fromServerId = fromServerId,
                toServerId = cleanTargetId,
                payload = payload,
            )
            migrateResult.fold(
                onSuccess = { envProbe ->
                    if (!envProbe.isDaemonRunning) {
                        Result.failure(
                            IllegalStateException(
                                "新主机部署后守护进程未能保持运行状态（keepAlive=${envProbe.keepAliveModeLabel.ifBlank { "未知" }}），已保留原托管配置",
                            ),
                        )
                    } else {
                        val now = clockMillis()
                        cancelPendingDebouncedSync()
                        lastSyncedFingerprint = fingerprint
                        lastSyncedAuthAndProxyFingerprint = fingerprint.authAndProxy
                        pendingRemoteSync = false
                        lastHealthCheckAttemptEpochMillis = now

                        val resolvedKeepAlive = envProbe.keepAliveModeLabel
                            .trim()
                            .ifBlank { envProbe.recommendedKeepAliveModeLabel }
                            .ifBlank { currentSettings.keepAliveModeLabel }

                        val finalPersisted = settingsStore.updateState { current ->
                            current.copy(
                                settings = targetSettings.copy(
                                    keepAliveModeLabel = resolvedKeepAlive,
                                    lastSyncedEpochMillis = now,
                                    lastHeartbeatEpochMillis = now,
                                    healthState = TgCloudHealthState.HEALTHY,
                                    lastErrorSummary = envProbe.warningSummary?.trim()?.takeIf { it.isNotEmpty() },
                                    statusCommandConflictDisabled = false,
                                    pendingRemoteSync = false,
                                ),
                                moduleSnapshots = emptyMap(),
                            )
                        }
                        syncPersistedStateToUi(finalPersisted)
                        _stateFlow.update {
                            it.copy(
                                lastEnvProbe = envProbe,
                                lastCheckedHealthAtEpochMillis = now,
                            )
                        }
                        checkAndScheduleIfMutatedDuringDeployLocked(
                            settings = finalPersisted.settings,
                            secrets = finalPersisted.secrets,
                            deployedFingerprint = fingerprint,
                        )
                        Result.success(envProbe)
                    }
                },
                onFailure = { Result.failure(it) },
            )
        } finally {
            _stateFlow.update { it.copy(isMigrating = false) }
        }
    }

    override suspend fun uninstallAndDisable(
        forceLocalUnbindOnRemoteError: Boolean,
    ): Result<Unit> = remoteOpMutex.withLock {
        cancelPendingDebouncedSync()
        val persisted = settingsStore.ensureLoaded()
        val serverId = persisted.settings.hostedServerId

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
                lastSyncedAuthAndProxyFingerprint = null
                pendingRemoteSync = false
                lastHealthCheckAttemptEpochMillis = 0L

                val cleared = settingsStore.updateState { current ->
                    current.copy(
                        settings = current.settings.copy(
                            enabled = false,
                            hostedServerId = null,
                            hostedServerAlias = "",
                            keepAliveModeLabel = "",
                            healthState = TgCloudHealthState.UNCONFIGURED,
                            lastErrorSummary = null,
                            statusCommandConflictDisabled = false,
                            pendingRemoteSync = false,
                        ),
                        moduleSnapshots = emptyMap(),
                    )
                }
                syncPersistedStateToUi(cleared)
                _stateFlow.update {
                    it.copy(
                        lastPulledSnapshot = null,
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

    override fun onAppForegrounded() {
        scope.launch {
            runCatching {
                val persisted = settingsStore.ensureLoaded()
                syncPersistedStateToUi(persisted)
                val settings = persisted.settings
                if (!executionPort.isAvailable ||
                    !settings.enabled ||
                    settings.hostedServerId.isNullOrBlank() ||
                    settings.healthState == TgCloudHealthState.DEPLOYING
                ) {
                    return@runCatching
                }
                checkHealthNow(force = false)
            }
        }
    }

    // ────────────────────────────────────────────────────────────────────────
    // Dual-End WorkManager Pause & Offline Fallback Policies
    // ────────────────────────────────────────────────────────────────────────

    fun shouldPauseRadarWorkManager(settings: RadarPollingSettings): Boolean {
        if (!settings.isEnabled) return false
        val anySubEnabled = settings.keywordAlertsEnabled ||
            settings.replyTrackingEnabled ||
            settings.inboxPushEnabled
        if (!anySubEnabled) return false

        val keywordOk = !settings.keywordAlertsEnabled ||
            isTypeActivelyCloudHosted(TelegramNotificationType.RADAR_KEYWORD_HIT)
        val trackedOk = !settings.replyTrackingEnabled ||
            isTypeActivelyCloudHosted(TelegramNotificationType.RADAR_TRACKED_REPLY)
        val inboxOk = !settings.inboxPushEnabled || (
            isTypeActivelyCloudHosted(TelegramNotificationType.FORUM_REPLY) &&
                isTypeActivelyCloudHosted(TelegramNotificationType.FORUM_MENTION) &&
                isTypeActivelyCloudHosted(TelegramNotificationType.DIRECT_MESSAGE)
            )
        return keywordOk && trackedOk && inboxOk
    }

    fun effectiveRadarPollingSettingsForWorkManager(
        settings: RadarPollingSettings,
    ): RadarPollingSettings =
        if (shouldPauseRadarWorkManager(settings)) {
            settings.copy(isEnabled = false)
        } else {
            settings
        }

    fun shouldPauseFleetWorkManager(
        settings: FleetMonitorSettings,
        panels: List<ProbePanelConfig>,
        assets: List<VpsAssetRecord>,
    ): Boolean {
        if (!settings.backgroundMonitorEnabled) return false
        val enabledPanels = panels.filter { it.enabled }
        val hasEnabledPanels = enabledPanels.isNotEmpty()
        val hasRenewalTargets = assets.any {
            it.remindDaysBeforeExpiry > 0 || it.autoRenew || !it.effectiveTlsHost.isNullOrBlank()
        }
        if (!hasEnabledPanels && !hasRenewalTargets) return false

        val needsOffline = enabledPanels.any { it.notifyOnOffline }
        val needsRecovery = enabledPanels.any { it.notifyOnRecovery || settings.notifyOnRecovery }
        val needsTraffic = hasEnabledPanels && assets.any { asset ->
            !asset.linkedProbeKey.isNullOrBlank() && (asset.monthlyTrafficQuotaGb ?: 0.0) > 0.0
        }

        val offlineOk = if (needsOffline || (hasEnabledPanels && !needsRecovery && !needsTraffic)) {
            isTypeActivelyCloudHosted(TelegramNotificationType.PROBE_OFFLINE)
        } else {
            true
        }
        val recoveryOk = !needsRecovery || isTypeActivelyCloudHosted(TelegramNotificationType.PROBE_RECOVERED)
        val trafficOk = !needsTraffic || isTypeActivelyCloudHosted(TelegramNotificationType.TRAFFIC_THRESHOLD)
        val renewalOk = !hasRenewalTargets || isTypeActivelyCloudHosted(TelegramNotificationType.ASSET_RENEWAL)
        return offlineOk && recoveryOk && trafficOk && renewalOk
    }

    fun effectiveFleetMonitorSettingsForWorkManager(
        settings: FleetMonitorSettings,
        panels: List<ProbePanelConfig>,
        assets: List<VpsAssetRecord>,
    ): FleetMonitorSettings =
        if (shouldPauseFleetWorkManager(settings, panels, assets)) {
            settings.copy(backgroundMonitorEnabled = false)
        } else {
            settings
        }

    fun shouldPauseOverseasPromoWorkManager(settings: OverseasPromoMonitorSettings): Boolean =
        settings.notificationsEnabled &&
            isTypeActivelyCloudHosted(TelegramNotificationType.OVERSEAS_PROMO)

    fun effectiveOverseasPromoSettingsForWorkManager(
        settings: OverseasPromoMonitorSettings,
    ): OverseasPromoMonitorSettings =
        if (shouldPauseOverseasPromoWorkManager(settings)) {
            settings.copy(notificationsEnabled = false)
        } else {
            settings
        }

    fun shouldPauseActivityWorkManager(settings: ActivityMonitorSettings): Boolean =
        settings.notificationsEnabled &&
            isTypeActivelyCloudHosted(TelegramNotificationType.COMMUNITY_ACTIVITY)

    fun effectiveActivitySettingsForWorkManager(
        settings: ActivityMonitorSettings,
    ): ActivityMonitorSettings =
        if (shouldPauseActivityWorkManager(settings)) {
            settings.copy(notificationsEnabled = false)
        } else {
            settings
        }

    // ────────────────────────────────────────────────────────────────────────
    // Background Observers (Debounced Auto-Sync & Probe-Linked Offline Fallback)
    // ────────────────────────────────────────────────────────────────────────

    private suspend fun observeConfigMutations() {
        // Hydrate disk-backed stores before capturing the baseline fingerprint so cold start never
        // triggers a spurious SSH config push.
        settingsStore.ensureLoaded()
        runCatching { sshVaultRepository.ensureLoaded() }
        runCatching { accountCookieVault.ensureLoaded() }
        runCatching { fleetRepository?.loadPersistedState() }
        runCatching { overseasPromoPreferencesStore?.ensureLoaded() }
        runCatching { activityPreferencesStore?.ensureLoaded() }
        runCatching { settingsRepository?.awaitLoadedSettings() }

        val seekMailKeyFlow: Flow<String> = settingsRepository?.settings
            ?.map { it.seekMailApiKey.trim() }
            ?.distinctUntilChanged()
            ?: flowOf("")

        val coreFlow: Flow<CoreMutationSnapshot> = combine(
            settingsStore.stateFlow,
            alertForwarder.configFlow,
            radarRepository.keywordRulesFlow,
            radarRepository.trackedTopicsFlow,
            seekMailKeyFlow,
        ) { persisted, pushConfig, rules, topics, seekKey ->
            CoreMutationSnapshot(
                persisted = persisted,
                pushConfig = pushConfig,
                keywordRules = rules,
                trackedTopics = topics,
                seekMailApiKey = seekKey,
            )
        }

        val panelsFlow: Flow<List<ProbePanelConfig>> = fleetRepository?.panelsFlow ?: flowOf(emptyList())
        val assetsFlow: Flow<List<VpsAssetRecord>> = fleetRepository?.assetsFlow ?: flowOf(emptyList())
        val overseasFilterFlow: Flow<OverseasOfferFilterConfig?> = overseasIntelRepository?.snapshot
            ?.map { it.filterConfig }
            ?.distinctUntilChanged()
            ?: flowOf(null)
        val overseasNotifFlow: Flow<Boolean> = overseasPromoMonitorController?.settingsFlow
            ?.map { it.notificationsEnabled }
            ?.distinctUntilChanged()
            ?: flowOf(false)
        val activityNotifFlow: Flow<Boolean> = activityMonitorController?.settingsFlow
            ?.map { it.notificationsEnabled }
            ?.distinctUntilChanged()
            ?: flowOf(false)

        val featureFlow: Flow<FeatureMutationSnapshot> = combine(
            panelsFlow,
            assetsFlow,
            overseasFilterFlow,
            overseasNotifFlow,
            activityNotifFlow,
        ) { panels, assets, filterConfig, overseasEnabled, activityEnabled ->
            FeatureMutationSnapshot(
                panels = panels,
                assets = assets,
                overseasFilter = filterConfig,
                overseasNotificationsEnabled = overseasEnabled,
                activityNotificationsEnabled = activityEnabled,
            )
        }

        val sessionFlow: Flow<SessionMutationSnapshot> = combine(
            sessionRepository.sessionState,
            sessionRepository.authVerifiedEpoch,
            accountCookieVault.slotsFlow,
        ) { session, verifiedEpoch, slots ->
            SessionMutationSnapshot(
                activeUid = session?.uid?.takeIf { it > 0L },
                activeUsername = session?.username.orEmpty(),
                authVerifiedEpoch = verifiedEpoch,
                boundVaultSlotLastUsed = slots.associate { it.session.uid to it.lastUsedAtEpochMillis },
            )
        }

        var baselineCaptured = false
        var lastObservedFingerprint: SyncFingerprint? = null

        combine(coreFlow, featureFlow, sessionFlow) { core, feature, _ ->
            val settings = core.persisted.settings
            val authPayload = resolveNodeSeekAuth(
                settings = settings,
                secrets = core.persisted.secrets,
            )
            val fingerprint = buildFingerprint(
                settings = settings,
                secrets = core.persisted.secrets,
                pushConfig = core.pushConfig,
                keywordRules = core.keywordRules,
                trackedTopics = core.trackedTopics,
                panels = feature.panels,
                assets = feature.assets,
                overseasFilter = feature.overseasFilter,
                overseasNotificationsEnabled = feature.overseasNotificationsEnabled,
                activityNotificationsEnabled = feature.activityNotificationsEnabled,
                seekMailApiKey = core.seekMailApiKey,
                nodeSeekAuth = authPayload,
            )
            ObservedMutationState(
                enabled = settings.enabled,
                hostedServerId = settings.hostedServerId,
                healthState = settings.healthState,
                fingerprint = fingerprint,
            )
        }
            .distinctUntilChanged()
            .collect { observed ->
                if (!baselineCaptured) {
                    baselineCaptured = true
                    lastObservedFingerprint = observed.fingerprint
                    if (lastSyncedAuthAndProxyFingerprint == null) {
                        lastSyncedAuthAndProxyFingerprint = observed.fingerprint.authAndProxy
                    }
                    return@collect
                }
                if (observed.healthState == TgCloudHealthState.DEPLOYING) {
                    // Never advance lastObservedFingerprint while DEPLOYING so mutations occurring
                    // mid-deploy are NOT swallowed once deployment finishes.
                    return@collect
                }
                if (!observed.enabled || observed.hostedServerId.isNullOrBlank()) {
                    lastObservedFingerprint = observed.fingerprint
                    return@collect
                }
                if (observed.fingerprint == lastObservedFingerprint) {
                    return@collect
                }
                lastObservedFingerprint = observed.fingerprint
                if (observed.fingerprint == lastSyncedFingerprint) {
                    return@collect
                }
                val authOrProxyChanged =
                    observed.fingerprint.authAndProxy != lastSyncedAuthAndProxyFingerprint
                scheduleDebouncedSync(resetPausedModulesOnSuccess = authOrProxyChanged)
            }
    }

    private fun cancelPendingDebouncedSync() {
        synchronized(lifecycleLock) {
            debounceSyncJob?.cancel()
            debounceSyncJob = null
        }
    }

    private fun scheduleDebouncedSync(resetPausedModulesOnSuccess: Boolean) {
        synchronized(lifecycleLock) {
            debounceSyncJob?.cancel()
            debounceSyncJob = scope.launch {
                if (syncDebounceMillis > 0L) {
                    delay(syncDebounceMillis)
                }
                remoteOpMutex.withLock {
                    syncConfigLocked(resetPausedModulesOnSuccess = resetPausedModulesOnSuccess)
                }
            }
        }
    }

    private suspend fun checkAndScheduleIfMutatedDuringDeployLocked(
        settings: TgCloudHostSettings,
        secrets: TgCloudSecrets,
        deployedFingerprint: SyncFingerprint,
    ) {
        val serverId = settings.hostedServerId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val serverAlias = resolveServerAlias(serverId, settings.hostedServerAlias)
        val (_, latestFingerprint) = buildSyncPayloadLocked(
            settings = settings,
            secrets = secrets,
            serverAlias = serverAlias,
        )
        if (latestFingerprint != deployedFingerprint) {
            val authOrProxyChanged = latestFingerprint.authAndProxy != deployedFingerprint.authAndProxy
            scheduleDebouncedSync(resetPausedModulesOnSuccess = authOrProxyChanged)
        }
    }

    private suspend fun observeLinkedFleetProbes(fleet: FleetRepository) {
        settingsStore.ensureLoaded()
        runCatching { sshVaultRepository.ensureLoaded() }

        var previousOnline: Boolean? = null

        combine(
            settingsStore.settingsFlow,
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
                val isOnline = observation.isOnline ?: return@collect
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
                    val currentHealth = settingsStore.ensureLoaded().settings.healthState
                    if (currentHealth == TgCloudHealthState.OFFLINE_FALLBACK || previousOnline == false) {
                        remoteOpMutex.withLock {
                            checkHealthLocked(force = true)
                        }
                    }
                }
                previousOnline = isOnline
            }
    }

    private fun buildProbeLinkObservation(
        settings: TgCloudHostSettings,
        servers: List<SshServerProfile>,
        snapshots: List<ProbeServerSnapshot>,
    ): ProbeLinkObservation {
        val serverId = settings.hostedServerId
        if (!settings.enabled ||
            serverId.isNullOrBlank() ||
            settings.healthState == TgCloudHealthState.DEPLOYING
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
        val alias = profile?.displayName?.takeIf { it.isNotBlank() } ?: settings.hostedServerAlias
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

    // ────────────────────────────────────────────────────────────────────────
    // Serialized Remote Operation Helpers (*Locked — Caller Holds remoteOpMutex)
    // ────────────────────────────────────────────────────────────────────────

    private suspend fun syncConfigLocked(
        resetPausedModulesOnSuccess: Boolean,
    ): Result<Unit> {
        val persisted = settingsStore.ensureLoaded()
        val settings = persisted.settings
        val serverId = settings.hostedServerId
        if (!settings.enabled || serverId.isNullOrBlank()) {
            return Result.failure(IllegalStateException("当前未启用 Telegram 云端托管"))
        }
        if (!executionPort.isAvailable) {
            return Result.failure(UnsupportedOperationException("Telegram 云托管执行端口未接入"))
        }
        if (!TgCloudSettingsStore.isValidOutboundProxyUrl(persisted.secrets.outboundProxyUrl)) {
            return Result.failure(IllegalArgumentException("云端出口代理地址格式无效，请使用 http(s):// 或 socks5(h)://"))
        }

        val serverAlias = resolveServerAlias(serverId, settings.hostedServerAlias)
        val (payload, fingerprint) = buildSyncPayloadLocked(
            settings = settings,
            secrets = persisted.secrets,
            serverAlias = serverAlias,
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
                    lastSyncedAuthAndProxyFingerprint = fingerprint.authAndProxy
                    pendingRemoteSync = false

                    val nextPersisted = settingsStore.updateState { current ->
                        val nextSnapshots = if (resetPausedModulesOnSuccess) {
                            current.moduleSnapshots.mapValues { (_, snap) ->
                                if (snap.status.isDegraded) {
                                    snap.copy(
                                        status = TgCloudModuleStatus.HEALTHY,
                                        consecutiveErrors = 0,
                                        lastErrorMessage = null,
                                    )
                                } else {
                                    snap
                                }
                            }
                        } else {
                            current.moduleSnapshots
                        }
                        val remainingDegraded = nextSnapshots.values.filter { it.status.isDegraded }
                        val nextHealth = if (remainingDegraded.isNotEmpty()) {
                            TgCloudHealthState.PARTIAL_DEGRADED
                        } else {
                            TgCloudHealthState.HEALTHY
                        }
                        val nextError = if (remainingDegraded.isNotEmpty()) {
                            formatDegradedSummary(remainingDegraded)
                        } else {
                            null
                        }
                        current.copy(
                            settings = current.settings.copy(
                                hostedServerAlias = serverAlias,
                                lastSyncedEpochMillis = now,
                                healthState = nextHealth,
                                lastErrorSummary = nextError,
                                pendingRemoteSync = false,
                            ),
                            moduleSnapshots = nextSnapshots,
                        )
                    }
                    syncPersistedStateToUi(nextPersisted)
                    Result.success(Unit)
                },
                onFailure = { error ->
                    pendingRemoteSync = true
                    val reason = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "远端配置同步失败"
                    val updated = settingsStore.updateSettings { current ->
                        current.copy(
                            lastErrorSummary = reason,
                            pendingRemoteSync = true,
                        )
                    }
                    syncPersistedStateToUi(settingsStore.stateFlow.value.copy(settings = updated))
                    Result.failure(error)
                },
            )
        } finally {
            _stateFlow.update { it.copy(isSyncing = false) }
        }
    }

    private suspend fun checkHealthLocked(
        force: Boolean,
    ): Result<TgCloudHealthCheckResult> {
        val persisted = settingsStore.ensureLoaded()
        val settings = persisted.settings
        val serverId = settings.hostedServerId
        if (!settings.enabled || serverId.isNullOrBlank()) {
            return Result.failure(IllegalStateException("当前未启用 Telegram 云端托管"))
        }
        if (settings.healthState == TgCloudHealthState.DEPLOYING) {
            return Result.failure(IllegalStateException("云端守护正在部署中"))
        }
        if (!executionPort.isAvailable) {
            return Result.failure(UnsupportedOperationException("Telegram 云托管执行端口未接入"))
        }

        val now = clockMillis()
        val hasPendingSync = pendingRemoteSync || settings.pendingRemoteSync
        if (!force &&
            !hasPendingSync &&
            lastHealthCheckAttemptEpochMillis > 0L &&
            (now - lastHealthCheckAttemptEpochMillis) < healthCheckThrottleMillis
        ) {
            return Result.success(buildCachedHealthCheckResult(settings))
        }
        lastHealthCheckAttemptEpochMillis = now

        runCatching { sshVaultRepository.ensureLoaded() }
        val serverAlias = resolveServerAlias(serverId, settings.hostedServerAlias)

        _stateFlow.update { it.copy(isCheckingHealth = true) }
        return try {
            val checkResult = executionPort.checkHealth(
                serverId = serverId,
                afterEpochMillis = settings.lastPulledEventEpochMillis,
            )
            _stateFlow.update { it.copy(lastCheckedHealthAtEpochMillis = clockMillis()) }

            checkResult.fold(
                onSuccess = { health ->
                    if (!health.isHealthy) {
                        // Before switching to local fallback, backfill any pre-crash watermarks and
                        // hit events returned in pulledSnapshot so local WorkManager does NOT
                        // re-push notifications the remote daemon already delivered before stopping.
                        val preCrashPulled = health.pulledSnapshot
                        if (preCrashPulled != null) {
                            backfillFromPulledSnapshotLocked(
                                pulled = preCrashPulled,
                                boundAccountUid = settings.boundAccountUid,
                            )
                            val maxPreCrashEventAt = preCrashPulled.events
                                .maxOfOrNull { it.occurredAtEpochMillis }
                                ?: 0L
                            val remoteHb = maxOf(
                                health.lastHeartbeatEpochMillis,
                                preCrashPulled.lastHeartbeatEpochMillis,
                            )
                            if (maxPreCrashEventAt > settings.lastPulledEventEpochMillis ||
                                remoteHb > settings.lastHeartbeatEpochMillis
                            ) {
                                settingsStore.updateSettings { cur ->
                                    cur.copy(
                                        lastHeartbeatEpochMillis = maxOf(cur.lastHeartbeatEpochMillis, remoteHb),
                                        lastPulledEventEpochMillis = maxOf(cur.lastPulledEventEpochMillis, maxPreCrashEventAt),
                                    )
                                }
                            }
                            _stateFlow.update { it.copy(lastPulledSnapshot = preCrashPulled) }
                        }
                        val reason = health.errorSummary?.trim()?.takeIf { it.isNotEmpty() }
                            ?: if (!health.reachable) {
                                "托管 VPS 连接失败"
                            } else {
                                "远端 Telegram 云托管守护进程未运行"
                            }
                        markOfflineFallbackLocked(
                            serverAlias = serverAlias,
                            reason = reason,
                        )
                        Result.success(health)
                    } else {
                        val pulled = health.pulledSnapshot
                        if (pulled != null) {
                            backfillFromPulledSnapshotLocked(
                                pulled = pulled,
                                boundAccountUid = settings.boundAccountUid,
                            )
                        }

                        val checkedAt = clockMillis()
                        val remoteHeartbeat = maxOf(
                            health.lastHeartbeatEpochMillis,
                            pulled?.lastHeartbeatEpochMillis ?: 0L,
                        ).takeIf { it > 0L } ?: checkedAt

                        val maxPulledEventAt = pulled?.events
                            ?.maxOfOrNull { it.occurredAtEpochMillis }
                            ?: 0L

                        var latestSnapshots = pulled?.moduleSnapshots ?: persisted.moduleSnapshots

                        val needsScriptUpgrade = expectedScriptVersion != null &&
                            pulled != null &&
                            pulled.scriptVersion in 1 until expectedScriptVersion

                        var syncError: String? = null
                        if (hasPendingSync || needsScriptUpgrade) {
                            val currentAuth = resolveNodeSeekAuth(
                                settings = settings,
                                secrets = persisted.secrets,
                            )
                            val currentAuthAndProxy = AuthAndProxyFingerprint(
                                useManualCookieOverride = settings.useManualCookieOverride,
                                boundAccountUid = settings.boundAccountUid,
                                cookieHeader = currentAuth.resolvedCookieHeader(),
                                userAgent = currentAuth.userAgent,
                                outboundProxyUrl = persisted.secrets.outboundProxyUrl.trim(),
                            )
                            val authOrProxyChanged = currentAuthAndProxy != lastSyncedAuthAndProxyFingerprint
                            val retryResult = syncConfigLocked(
                                resetPausedModulesOnSuccess = authOrProxyChanged,
                            )
                            if (retryResult.isSuccess && authOrProxyChanged) {
                                latestSnapshots = latestSnapshots.mapValues { (_, snap) ->
                                    if (snap.status.isDegraded) {
                                        snap.copy(
                                            status = TgCloudModuleStatus.HEALTHY,
                                            consecutiveErrors = 0,
                                            lastErrorMessage = null,
                                        )
                                    } else {
                                        snap
                                    }
                                }
                            } else if (retryResult.isFailure) {
                                syncError = retryResult.exceptionOrNull()?.message?.trim()
                                    ?.takeIf { it.isNotEmpty() }
                                    ?: "远端配置同步失败"
                            }
                        }

                        val degradedModules = latestSnapshots.values.filter { it.status.isDegraded }

                        val nextHealthState = if (degradedModules.isNotEmpty()) {
                            TgCloudHealthState.PARTIAL_DEGRADED
                        } else {
                            TgCloudHealthState.HEALTHY
                        }
                        val nextErrorSummary = syncError ?: if (degradedModules.isNotEmpty()) {
                            formatDegradedSummary(degradedModules)
                        } else {
                            null
                        }

                        val nextPersisted = settingsStore.updateState { current ->
                            current.copy(
                                settings = current.settings.copy(
                                    hostedServerAlias = serverAlias,
                                    keepAliveModeLabel = health.keepAliveModeLabel
                                        .trim()
                                        .ifBlank { pulled?.keepAliveModeLabel?.trim().orEmpty() }
                                        .ifBlank { current.settings.keepAliveModeLabel },
                                    lastHeartbeatEpochMillis = maxOf(
                                        current.settings.lastHeartbeatEpochMillis,
                                        remoteHeartbeat,
                                    ),
                                    lastPulledEventEpochMillis = maxOf(
                                        current.settings.lastPulledEventEpochMillis,
                                        maxPulledEventAt,
                                    ),
                                    statusCommandConflictDisabled = pulled?.statusCommandConflictDisabled
                                        ?: current.settings.statusCommandConflictDisabled,
                                    healthState = nextHealthState,
                                    lastErrorSummary = nextErrorSummary,
                                ),
                                moduleSnapshots = latestSnapshots,
                            )
                        }
                        syncPersistedStateToUi(nextPersisted)
                        if (pulled != null) {
                            _stateFlow.update { it.copy(lastPulledSnapshot = pulled) }
                        }
                        Result.success(health)
                    }
                },
                onFailure = { error ->
                    val reason = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "托管 VPS 探活连接失败"
                    markOfflineFallbackLocked(
                        serverAlias = serverAlias,
                        reason = reason,
                    )
                    Result.failure(error)
                },
            )
        } finally {
            _stateFlow.update { it.copy(isCheckingHealth = false) }
        }
    }

    private suspend fun markOfflineFallbackLocked(
        serverAlias: String,
        reason: String,
    ) {
        val current = settingsStore.ensureLoaded().settings
        if (!current.enabled) return
        val cleanAlias = serverAlias.trim().ifBlank { current.hostedServerAlias.ifBlank { "托管 VPS" } }
        val cleanReason = reason.trim().ifBlank { "托管主机不可达" }
        val updated = settingsStore.updateSettings { settings ->
            settings.copy(
                hostedServerAlias = cleanAlias,
                healthState = TgCloudHealthState.OFFLINE_FALLBACK,
                lastErrorSummary = cleanReason,
            )
        }
        syncPersistedStateToUi(settingsStore.stateFlow.value.copy(settings = updated))
    }

    // ────────────────────────────────────────────────────────────────────────
    // Silent History & Watermark Backfill
    // ────────────────────────────────────────────────────────────────────────

    private suspend fun backfillFromPulledSnapshotLocked(
        pulled: TgCloudPulledSnapshot,
        boundAccountUid: Long?,
    ) {
        val now = clockMillis()

        // 1. Backfill RADAR_KEYWORD_HIT and RADAR_TRACKED_REPLY records silently into RadarRepository
        val trackedMaxFloorByTopic = LinkedHashMap<Long, Int>()
        val trackedUnreadDeltaByTopic = LinkedHashMap<Long, Int>()
        val trackedTitleByTopic = LinkedHashMap<Long, String>()
        val trackedCategoryByTopic = LinkedHashMap<Long, String>()

        var maxKeywordTopicIdFromEvents = 0L
        val overseasIdsFromEvents = LinkedHashSet<String>()
        val activityIdsFromEvents = LinkedHashSet<String>()

        for (event in pulled.events) {
            val occurredAt = event.occurredAtEpochMillis.takeIf { it > 0L } ?: now
            when (event.telegramType) {
                TelegramNotificationType.RADAR_KEYWORD_HIT -> {
                    if (event.topicId > 0L) {
                        maxKeywordTopicIdFromEvents = maxOf(maxKeywordTopicIdFromEvents, event.topicId)
                        val dedupKey = "kw:${event.topicId}"
                        val record = LocalAlertRecord(
                            dedupKey = dedupKey,
                            kind = LocalAlertKind.KEYWORD_HIT,
                            topicId = event.topicId,
                            topicTitle = event.title.trim().ifBlank { "主题 #${event.topicId}" },
                            targetFloor = 0,
                            matchedKeyword = event.matchedKeyword.trim(),
                            actorName = event.actorName.trim(),
                            summarySnippet = event.summary.trim().take(140),
                            categoryName = event.categoryName.trim(),
                            isRead = false,
                            createdAtEpochMillis = occurredAt,
                        )
                        runCatching { radarRepository.recordAlertIfAbsent(record) }
                    }
                }

                TelegramNotificationType.RADAR_TRACKED_REPLY -> {
                    if (event.topicId > 0L) {
                        val floor = event.targetFloor.coerceAtLeast(0)
                        val dedupKey = if (floor > 0) {
                            "reply:${event.topicId}:$floor"
                        } else {
                            event.dedupKey.trim().ifBlank { "reply:${event.topicId}:${event.id}" }
                        }
                        val cleanTitle = event.title.trim().ifBlank { "主题 #${event.topicId}" }
                        val record = LocalAlertRecord(
                            dedupKey = dedupKey,
                            kind = LocalAlertKind.TRACKED_REPLY,
                            topicId = event.topicId,
                            topicTitle = cleanTitle,
                            targetFloor = floor,
                            matchedKeyword = "",
                            actorName = event.actorName.trim(),
                            summarySnippet = event.summary.trim().take(140),
                            categoryName = event.categoryName.trim(),
                            isRead = false,
                            createdAtEpochMillis = occurredAt,
                        )
                        val inserted = runCatching { radarRepository.recordAlertIfAbsent(record) }
                            .getOrDefault(false)
                        if (floor > 0) {
                            val prevFloor = trackedMaxFloorByTopic[event.topicId] ?: 0
                            if (floor > prevFloor) {
                                trackedMaxFloorByTopic[event.topicId] = floor
                            }
                        }
                        if (inserted) {
                            trackedUnreadDeltaByTopic[event.topicId] =
                                (trackedUnreadDeltaByTopic[event.topicId] ?: 0) + 1
                        }
                        if (cleanTitle.isNotBlank()) {
                            trackedTitleByTopic[event.topicId] = cleanTitle
                        }
                        if (event.categoryName.isNotBlank()) {
                            trackedCategoryByTopic[event.topicId] = event.categoryName.trim()
                        }
                    }
                }

                TelegramNotificationType.OVERSEAS_PROMO -> {
                    event.metadata["offerId"]?.trim()?.takeIf { it.isNotEmpty() }?.let(overseasIdsFromEvents::add)
                    LOWENDTALK_DISCUSSION_ID_REGEX.find(event.targetUrl)
                        ?.groupValues
                        ?.getOrNull(1)
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let(overseasIdsFromEvents::add)
                    event.dedupKey.trim().takeIf { it.isNotEmpty() }?.let(overseasIdsFromEvents::add)
                    event.id.trim().takeIf { it.isNotEmpty() }?.let(overseasIdsFromEvents::add)
                }

                TelegramNotificationType.COMMUNITY_ACTIVITY -> {
                    event.metadata["activityId"]?.trim()?.takeIf { it.isNotEmpty() }?.let(activityIdsFromEvents::add)
                    event.metadata["canonicalKey"]?.trim()?.takeIf { it.isNotEmpty() }?.let(activityIdsFromEvents::add)
                    event.dedupKey.trim().takeIf { it.isNotEmpty() }?.let(activityIdsFromEvents::add)
                    event.id.trim().takeIf { it.isNotEmpty() }?.let(activityIdsFromEvents::add)
                    if (event.topicId > 0L) {
                        activityIdsFromEvents.add("ns_topic:${event.topicId}")
                    }
                    val normalizedUrl = event.targetUrl.trim()
                        .substringBefore('#')
                        .trimEnd('/')
                        .lowercase(Locale.ROOT)
                    if (normalizedUrl.isNotEmpty()) {
                        activityIdsFromEvents.add("url:$normalizedUrl")
                    }
                }

                else -> Unit
            }
        }

        // 2. Monotonically advance tracked topic floor progress via RadarMonitorSyncSupport
        for ((topicId, remoteFloor) in pulled.watermarks.trackedTopicMaxFloors) {
            if (topicId > 0L && remoteFloor > 0) {
                val prev = trackedMaxFloorByTopic[topicId] ?: 0
                if (remoteFloor > prev) {
                    trackedMaxFloorByTopic[topicId] = remoteFloor
                }
            }
        }
        val syncSupport = radarRepository as? RadarMonitorSyncSupport
        for ((topicId, maxFloor) in trackedMaxFloorByTopic) {
            if (topicId <= 0L || maxFloor <= 0) continue
            val totalPages = TopicDetailPage.pageForFloor(maxFloor)
            val unreadDelta = trackedUnreadDeltaByTopic[topicId] ?: 0
            if (syncSupport != null) {
                runCatching {
                    syncSupport.recordMonitorTopicProgress(
                        topicId = topicId,
                        title = trackedTitleByTopic[topicId],
                        categorySlug = null,
                        categoryName = trackedCategoryByTopic[topicId],
                        authorName = null,
                        newMaxFloor = maxFloor,
                        newTotalPages = totalPages,
                        unreadDelta = unreadDelta,
                        checkedAtEpochMillis = now,
                    )
                }
            } else {
                runCatching {
                    radarRepository.onTopicFloorSeen(
                        topicId = topicId,
                        maxSeenFloor = maxFloor,
                        totalPages = totalPages,
                    )
                }
            }
        }

        // 3. Monotonically advance RadarWatermarkStore (keyword + reply/mention/DM)
        val watermarks = pulled.watermarks
        val remoteMaxKeywordTopicId = maxOf(watermarks.lastKeywordRssPostId, maxKeywordTopicIdFromEvents)
        val hasInboxAdvance = watermarks.lastNotifiedReplyId > 0L ||
            watermarks.lastNotifiedMentionId > 0L ||
            watermarks.lastNotifiedDmIdByPeer.isNotEmpty()
        if (remoteMaxKeywordTopicId > 0L || hasInboxAdvance) {
            runCatching {
                radarWatermarkStore.updateWatermarks { current ->
                    val nextKeywordTopicId = maxOf(current.lastSeenMaxTopicId, remoteMaxKeywordTopicId)
                    val inboxMatchesBoundAccount = boundAccountUid == null ||
                        boundAccountUid <= 0L ||
                        current.inboxAccountUid == 0L ||
                        current.inboxAccountUid == boundAccountUid

                    if (!inboxMatchesBoundAccount || !hasInboxAdvance) {
                        current.copy(lastSeenMaxTopicId = nextKeywordTopicId)
                    } else {
                        val nextInboxUid = if (current.inboxAccountUid == 0L &&
                            boundAccountUid != null &&
                            boundAccountUid > 0L
                        ) {
                            boundAccountUid
                        } else {
                            current.inboxAccountUid
                        }
                        val nextReplyId = if (watermarks.lastNotifiedReplyId > 0L) {
                            maxOf(current.lastNotifiedReplyId, watermarks.lastNotifiedReplyId)
                        } else {
                            current.lastNotifiedReplyId
                        }
                        val nextMentionId = if (watermarks.lastNotifiedMentionId > 0L) {
                            maxOf(current.lastNotifiedMentionId, watermarks.lastNotifiedMentionId)
                        } else {
                            current.lastNotifiedMentionId
                        }
                        val mergedDmMap = LinkedHashMap<Long, Long>(current.lastNotifiedDmMap)
                        for ((peerUid, remoteMsgId) in watermarks.lastNotifiedDmIdByPeer) {
                            if (peerUid <= 0L || remoteMsgId <= 0L) continue
                            val prev = mergedDmMap[peerUid]
                            if (prev == null || prev <= 0L || remoteMsgId > prev) {
                                mergedDmMap[peerUid] = remoteMsgId
                            }
                        }
                        current.copy(
                            lastSeenMaxTopicId = nextKeywordTopicId,
                            inboxAccountUid = nextInboxUid,
                            lastNotifiedReplyId = nextReplyId,
                            lastNotifiedMentionId = nextMentionId,
                            dmInitialized = current.dmInitialized || watermarks.lastNotifiedDmIdByPeer.isNotEmpty(),
                            lastNotifiedDmMap = mergedDmMap,
                        )
                    }
                }
            }
        }

        // 4. Monotonically advance OverseasPromoPreferencesStore seenOfferIds
        val allOverseasIds = LinkedHashSet<String>(
            watermarks.seenOverseasOfferIds.size + overseasIdsFromEvents.size,
        ).apply {
            addAll(watermarks.seenOverseasOfferIds)
            addAll(overseasIdsFromEvents)
        }
        val overseasStore = overseasPromoPreferencesStore
        if (allOverseasIds.isNotEmpty() && overseasStore != null) {
            runCatching {
                overseasStore.initializeBaseline(
                    offerIds = allOverseasIds,
                    checkedAtEpochMillis = maxOf(
                        overseasStore.currentLastCheckedEpochMillis,
                        now,
                    ),
                )
            }
        }

        // 5. Monotonically advance ActivityPreferencesStore seenActivityIds
        val allActivityIds = LinkedHashSet<String>(
            watermarks.seenActivityIds.size + activityIdsFromEvents.size,
        ).apply {
            addAll(watermarks.seenActivityIds)
            addAll(activityIdsFromEvents)
        }
        val activityStore = activityPreferencesStore
        if (allActivityIds.isNotEmpty() && activityStore != null) {
            runCatching {
                activityStore.initializeBaseline(
                    activityIds = allActivityIds,
                    checkedAtEpochMillis = maxOf(
                        activityStore.currentLastCheckedEpochMillis,
                        now,
                    ),
                )
            }
        }
    }

    // ────────────────────────────────────────────────────────────────────────
    // Multi-Account Safe Cookie Resolution & Payload Building
    // ────────────────────────────────────────────────────────────────────────

    private suspend fun resolveBoundAccountForDeployLocked(
        settings: TgCloudHostSettings,
    ): Pair<Long?, String> {
        val existingUid = settings.boundAccountUid?.takeIf { it > 0L }
        val activeSession = sessionRepository.sessionState.value?.takeIf { it.uid > 0L }
        if (existingUid != null) {
            val resolvedName = when {
                activeSession != null && activeSession.uid == existingUid && activeSession.username.isNotBlank() ->
                    activeSession.username
                else -> runCatching {
                    accountCookieVault.ensureLoaded()
                    accountCookieVault.getSlot(existingUid)?.session?.username
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: settings.boundAccountUsername
            }
            return existingUid to resolvedName.trim()
        }
        return if (activeSession != null) {
            activeSession.uid to activeSession.username.trim()
        } else {
            null to ""
        }
    }

    internal suspend fun resolveNodeSeekAuth(
        settings: TgCloudHostSettings,
        secrets: TgCloudSecrets,
    ): TgCloudNodeSeekAuthPayload {
        if (settings.useManualCookieOverride) {
            val manualHeader = secrets.manualCookieHeader.trim()
            val manualUa = secrets.manualUserAgent.trim().ifBlank { userAgentProvider.getUserAgent() }
            return TgCloudNodeSeekAuthPayload(
                cookies = parseCookieHeaderToMap(manualHeader),
                cookieHeader = manualHeader,
                userAgent = manualUa,
                boundUid = settings.boundAccountUid?.takeIf { it > 0L },
                boundUsername = settings.boundAccountUsername.trim(),
            )
        }

        val boundUid = settings.boundAccountUid?.takeIf { it > 0L }
        val ua = userAgentProvider.getUserAgent()
        if (boundUid == null) {
            return TgCloudNodeSeekAuthPayload(userAgent = ua)
        }

        val activeSession = sessionRepository.sessionState.value
        val (records, resolvedUsername) = if (activeSession != null && activeSession.uid == boundUid) {
            val liveRecords = runCatching { sessionCookieStore.exportAccountCookies() }
                .getOrDefault(emptyList())
            val effectiveRecords = if (liveRecords.isNotEmpty()) {
                liveRecords
            } else {
                runCatching {
                    accountCookieVault.ensureLoaded()
                    accountCookieVault.decryptCookies(boundUid)
                }.getOrNull().orEmpty()
            }
            effectiveRecords to activeSession.username.trim().ifBlank { settings.boundAccountUsername.trim() }
        } else {
            // Active phone session belongs to a different account (or guest). NEVER touch live
            // SessionCookieStore — strictly decrypt the bound account's isolated vault slot!
            val vaultRecords = runCatching {
                accountCookieVault.ensureLoaded()
                accountCookieVault.decryptCookies(boundUid)
            }.getOrNull().orEmpty()
            val vaultUsername = runCatching {
                accountCookieVault.getSlot(boundUid)?.session?.username
            }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                ?: settings.boundAccountUsername.trim()
            vaultRecords to vaultUsername
        }

        val cookieMap = storedCookiesToMap(records)
        val header = cookieMap.entries.joinToString("; ") { (k, v) -> "$k=$v" }
        return TgCloudNodeSeekAuthPayload(
            cookies = cookieMap,
            cookieHeader = header,
            userAgent = ua,
            boundUid = boundUid,
            boundUsername = resolvedUsername,
        )
    }

    private suspend fun buildSyncPayloadLocked(
        settings: TgCloudHostSettings,
        secrets: TgCloudSecrets,
        serverAlias: String,
    ): Pair<TgCloudSyncPayload, SyncFingerprint> {
        val pushConfig = alertForwarder.configFlow.value
        val keywordRules = runCatching { radarRepository.keywordRulesFlow.first() }.getOrDefault(emptyList())
        val trackedTopics = runCatching { radarRepository.trackedTopicsFlow.first() }.getOrDefault(emptyList())
        val panels = fleetRepository?.panelsFlow?.value.orEmpty()
        val assets = fleetRepository?.assetsFlow?.value.orEmpty()
        val overseasFilter = overseasIntelRepository?.snapshot?.value?.filterConfig
        val overseasNotifEnabled = overseasPromoMonitorController?.settingsFlow?.value?.notificationsEnabled ?: false
        val activityNotifEnabled = activityMonitorController?.settingsFlow?.value?.notificationsEnabled ?: false
        val rawSeekMailApiKey = settingsRepository?.settings?.value?.seekMailApiKey?.trim().orEmpty()
        val effectiveSeekMailApiKey = if (settings.seekMailCloudOtpEnabled) rawSeekMailApiKey else ""

        val nodeSeekAuth = resolveNodeSeekAuth(settings = settings, secrets = secrets)
        val selectedCloudTypes = resolveSelectedCloudTypes(
            pushConfig = pushConfig,
            settings = settings,
            seekMailApiKey = effectiveSeekMailApiKey,
        )

        val keywordPayloads = keywordRules.map { rule ->
            TgCloudKeywordRulePayload(
                id = rule.id,
                keyword = rule.keyword,
                excludeWords = rule.excludeWords,
                categorySlug = rule.categorySlug,
                matchMode = rule.matchMode.name,
                isEnabled = rule.isEnabled,
            )
        }
        val trackedTopicPayloads = trackedTopics.map { topic ->
            TgCloudTrackedTopicPayload(
                topicId = topic.topicId,
                title = topic.title,
                categoryName = topic.categoryName,
                lastKnownFloor = topic.lastKnownFloor,
                isActive = topic.isActive,
            )
        }
        val panelPayloads = panels.map { panel ->
            TgCloudProbePanelPayload(
                id = panel.id,
                name = panel.name,
                baseUrl = panel.baseUrl,
                panelType = panel.effectivePanelType.name,
                apiToken = if (panel.enabled) panel.apiToken.orEmpty() else "",
                notifyOnOffline = panel.notifyOnOffline,
                notifyOnRecovery = panel.notifyOnRecovery,
                enabled = panel.enabled,
            )
        }
        val renewalPayloads = assets.map { asset -> toSanitizedRenewalTarget(asset) }
        val overseasFilterPayload = toOverseasFilterPayload(overseasFilter)
        val seekMailOtpPayload = TgCloudSeekMailOtpPayload(
            enabled = settings.seekMailCloudOtpEnabled && effectiveSeekMailApiKey.isNotEmpty(),
            apiKey = effectiveSeekMailApiKey,
        )
        val initialWatermarks = buildInitialWatermarksLocked(
            boundAccountUid = settings.boundAccountUid,
            trackedTopics = trackedTopics,
        )

        val payload = TgCloudSyncPayload(
            serverAlias = serverAlias,
            pollingTier = settings.pollingTier,
            interactiveStatusCommandEnabled = settings.interactiveStatusCommandEnabled,
            outboundProxyUrl = secrets.outboundProxyUrl.trim(),
            pushChannels = pushConfig,
            selectedTelegramTypes = selectedCloudTypes,
            nodeSeekAuth = nodeSeekAuth,
            keywordRules = keywordPayloads,
            trackedTopics = trackedTopicPayloads,
            probePanels = panelPayloads,
            renewalTargets = renewalPayloads,
            overseasFilterConfig = overseasFilterPayload,
            seekMailOtpConfig = seekMailOtpPayload,
            initialWatermarks = initialWatermarks,
        )
        val fingerprint = buildFingerprint(
            settings = settings,
            secrets = secrets,
            pushConfig = pushConfig,
            keywordRules = keywordRules,
            trackedTopics = trackedTopics,
            panels = panels,
            assets = assets,
            overseasFilter = overseasFilter,
            overseasNotificationsEnabled = overseasNotifEnabled,
            activityNotificationsEnabled = activityNotifEnabled,
            seekMailApiKey = rawSeekMailApiKey,
            nodeSeekAuth = nodeSeekAuth,
        )
        return payload to fingerprint
    }

    private suspend fun buildInitialWatermarksLocked(
        boundAccountUid: Long?,
        trackedTopics: List<TrackedTopic>,
    ): TgCloudWatermarksSnapshot {
        val radarWatermarks = runCatching { radarWatermarkStore.getWatermarks() }.getOrNull()
        val inboxMatchesBound = radarWatermarks != null && (
            boundAccountUid == null ||
                boundAccountUid <= 0L ||
                radarWatermarks.inboxAccountUid == 0L ||
                radarWatermarks.inboxAccountUid == boundAccountUid
            )
        val trackedFloors = trackedTopics
            .filter { it.isActive && it.topicId > 0L && it.lastKnownFloor >= 0 }
            .associate { it.topicId to it.lastKnownFloor }
        val seenOverseasIds = runCatching { overseasPromoPreferencesStore?.getSeenOfferIds() }
            .getOrNull()
            .orEmpty()
        val seenActivityIds = runCatching { activityPreferencesStore?.getSeenActivityIds() }
            .getOrNull()
            .orEmpty()

        return TgCloudWatermarksSnapshot(
            lastNotifiedReplyId = if (inboxMatchesBound) {
                radarWatermarks.lastNotifiedReplyId.coerceAtLeast(0L)
            } else {
                0L
            },
            lastNotifiedMentionId = if (inboxMatchesBound) {
                radarWatermarks.lastNotifiedMentionId.coerceAtLeast(0L)
            } else {
                0L
            },
            lastNotifiedDmIdByPeer = if (inboxMatchesBound) {
                radarWatermarks.lastNotifiedDmMap.filterValues { it > 0L }
            } else {
                emptyMap()
            },
            lastKeywordRssPostId = radarWatermarks?.lastSeenMaxTopicId?.coerceAtLeast(0L) ?: 0L,
            trackedTopicMaxFloors = trackedFloors,
            seenOverseasOfferIds = seenOverseasIds,
            seenActivityIds = seenActivityIds,
            lastSeekMailId = 0L,
        )
    }

    private fun buildFingerprint(
        settings: TgCloudHostSettings,
        secrets: TgCloudSecrets,
        pushConfig: AlertForwardingConfig,
        keywordRules: List<KeywordWatchRule>,
        trackedTopics: List<TrackedTopic>,
        panels: List<ProbePanelConfig>,
        assets: List<VpsAssetRecord>,
        overseasFilter: OverseasOfferFilterConfig?,
        overseasNotificationsEnabled: Boolean,
        activityNotificationsEnabled: Boolean,
        seekMailApiKey: String,
        nodeSeekAuth: TgCloudNodeSeekAuthPayload,
    ): SyncFingerprint {
        val effectiveSeekKey = if (settings.seekMailCloudOtpEnabled) seekMailApiKey.trim() else ""
        val selectedCloudTypes = resolveSelectedCloudTypes(
            pushConfig = pushConfig,
            settings = settings,
            seekMailApiKey = effectiveSeekKey,
        )
        return SyncFingerprint(
            hostedServerId = settings.hostedServerId,
            pollingTier = settings.pollingTier,
            interactiveStatusCommandEnabled = settings.interactiveStatusCommandEnabled,
            seekMailCloudOtpEnabled = settings.seekMailCloudOtpEnabled,
            seekMailApiKey = effectiveSeekKey,
            authAndProxy = AuthAndProxyFingerprint(
                useManualCookieOverride = settings.useManualCookieOverride,
                boundAccountUid = settings.boundAccountUid,
                cookieHeader = nodeSeekAuth.resolvedCookieHeader(),
                userAgent = nodeSeekAuth.userAgent,
                outboundProxyUrl = secrets.outboundProxyUrl.trim(),
            ),
            pushChannels = pushConfig,
            selectedCloudTypes = selectedCloudTypes,
            keywordRules = keywordRules.map { rule ->
                KeywordRuleFingerprint(
                    id = rule.id,
                    keyword = rule.keyword,
                    excludeWords = rule.excludeWords,
                    categorySlug = rule.categorySlug,
                    matchMode = rule.matchMode.name,
                    isEnabled = rule.isEnabled,
                )
            },
            trackedTopics = trackedTopics.map { topic ->
                TrackedTopicConfigFingerprint(
                    topicId = topic.topicId,
                    title = topic.title,
                    categoryName = topic.categoryName,
                    isActive = topic.isActive,
                )
            },
            probePanels = panels.map { panel ->
                TgCloudProbePanelPayload(
                    id = panel.id,
                    name = panel.name,
                    baseUrl = panel.baseUrl,
                    panelType = panel.effectivePanelType.name,
                    apiToken = if (panel.enabled) panel.apiToken.orEmpty() else "",
                    notifyOnOffline = panel.notifyOnOffline,
                    notifyOnRecovery = panel.notifyOnRecovery,
                    enabled = panel.enabled,
                )
            },
            renewalTargets = assets.map { asset -> toSanitizedRenewalTarget(asset) },
            overseasFilterConfig = toOverseasFilterPayload(overseasFilter),
            overseasNotificationsEnabled = overseasNotificationsEnabled,
            activityNotificationsEnabled = activityNotificationsEnabled,
        )
    }

    private fun toSanitizedRenewalTarget(asset: VpsAssetRecord): TgCloudRenewalTargetPayload {
        val cleanAmount = asset.renewalAmount.trim()
        val renewalAmountText = if (cleanAmount.isNotEmpty()) {
            "${asset.currency.symbol}$cleanAmount"
        } else {
            ""
        }
        return TgCloudRenewalTargetPayload(
            assetId = asset.id,
            assetName = asset.nickname.trim()
                .ifBlank { asset.domainName?.trim().orEmpty() }
                .ifBlank { asset.providerName.trim() }
                .ifBlank { asset.id },
            assetKind = asset.assetType.name,
            providerName = asset.providerName.trim(),
            expiryDateIso = asset.expiryDateIso.trim(),
            remindDaysBeforeExpiry = asset.remindDaysBeforeExpiry,
            renewalAmountText = renewalAmountText,
            renewalCnyText = "",
            autoRenew = asset.autoRenew,
            domainName = asset.domainName,
            tlsHost = asset.effectiveTlsHost,
            tlsPort = asset.tlsPort,
            linkedProbeKey = asset.linkedProbeKey,
            monthlyTrafficQuotaGb = asset.monthlyTrafficQuotaGb,
            trafficResetDay = asset.trafficResetDay,
        )
    }

    private fun toOverseasFilterPayload(config: OverseasOfferFilterConfig?): TgCloudOverseasFilterPayload {
        if (config == null) return TgCloudOverseasFilterPayload()
        return TgCloudOverseasFilterPayload(
            enabled = config.enabled,
            excludeGenericMarketingBuzz = config.excludeGenericMarketingBuzz,
            excludeNonServerServices = config.excludeNonServerServices,
            requireMinimumHostingSignal = config.requireMinimumHostingSignal,
            blockedMerchants = config.blockedMerchants,
            extraBlockedKeywords = config.extraBlockedKeywords,
        )
    }

    private fun resolveServerAlias(serverId: String, fallbackSnapshot: String): String {
        val fromVault = sshVaultRepository.serversFlow.value
            .firstOrNull { it.id == serverId }
            ?.displayName
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        return fromVault ?: fallbackSnapshot.trim().ifBlank { "托管 VPS" }
    }

    private fun buildCachedHealthCheckResult(settings: TgCloudHostSettings): TgCloudHealthCheckResult {
        val currentState = _stateFlow.value
        val reachable = settings.healthState != TgCloudHealthState.OFFLINE_FALLBACK
        val running = settings.healthState == TgCloudHealthState.HEALTHY ||
            settings.healthState == TgCloudHealthState.PARTIAL_DEGRADED
        return TgCloudHealthCheckResult(
            reachable = reachable,
            daemonRunning = running,
            keepAliveModeLabel = settings.keepAliveModeLabel,
            lastHeartbeatEpochMillis = settings.lastHeartbeatEpochMillis,
            pulledSnapshot = currentState.lastPulledSnapshot,
            errorSummary = settings.lastErrorSummary,
        )
    }

    private fun syncPersistedStateToUi(persisted: TgCloudPersistedState) {
        _stateFlow.update { current ->
            current.copy(
                settings = persisted.settings,
                secrets = persisted.secrets,
                moduleSnapshots = persisted.moduleSnapshots,
                isExecutionPortAvailable = executionPort.isAvailable,
            )
        }
    }

    private fun formatDegradedSummary(degradedModules: List<TgCloudModuleRuntimeSnapshot>): String =
        degradedModules.joinToString("；") { snap ->
            val detail = snap.lastErrorMessage?.trim()?.takeIf { it.isNotEmpty() } ?: snap.status.displayName
            "${snap.moduleId.displayName}：$detail"
        }

    companion object {
        const val DEFAULT_SYNC_DEBOUNCE_MILLIS: Long = 2_500L
        const val DEFAULT_HEALTH_CHECK_THROTTLE_MILLIS: Long = 20L * 60_000L
        private val LOWENDTALK_DISCUSSION_ID_REGEX = Regex("""/discussion/(\d+)""", RegexOption.IGNORE_CASE)

        internal fun resolveSelectedCloudTypes(
            pushConfig: AlertForwardingConfig,
            settings: TgCloudHostSettings,
            seekMailApiKey: String,
        ): Set<TelegramNotificationType> {
            if (!pushConfig.enabled) return emptySet()
            val telegramReady = pushConfig.telegram.enabled &&
                pushConfig.telegram.botToken.isNotBlank() &&
                pushConfig.telegram.chatId.isNotBlank()
            val barkReady = pushConfig.bark.enabled && pushConfig.bark.deviceKey.isNotBlank()
            val webhookReady = pushConfig.webhook.enabled && pushConfig.webhook.url.isNotBlank()
            if (!telegramReady && !barkReady && !webhookReady) return emptySet()

            val baseTypes: Set<TelegramNotificationType> = if (
                telegramReady && pushConfig.telegram.useCustomNotificationTypes
            ) {
                pushConfig.telegram.selectedNotificationTypes
            } else {
                telegramTypesForCategories(pushConfig.enabledEvents)
            }

            val seekMailReady = settings.seekMailCloudOtpEnabled && seekMailApiKey.trim().isNotEmpty()
            return baseTypes
                .asSequence()
                .filter { it.tgCloudModuleIdOrNull() != null }
                .filter { type -> type != TelegramNotificationType.SEEK_MAIL_OTP || seekMailReady }
                .toSet()
        }

        internal fun telegramTypesForCategories(
            categories: Set<AlertEventCategory>,
        ): Set<TelegramNotificationType> =
            TelegramNotificationType.entries
                .filter { it.toAlertEventCategory() in categories }
                .toSet()

        private fun TelegramNotificationType.toAlertEventCategory(): AlertEventCategory = when (this) {
            TelegramNotificationType.FORUM_REPLY,
            TelegramNotificationType.FORUM_MENTION,
            -> AlertEventCategory.FORUM_INTERACTION

            TelegramNotificationType.DIRECT_MESSAGE -> AlertEventCategory.DIRECT_MESSAGE
            TelegramNotificationType.RADAR_KEYWORD_HIT,
            TelegramNotificationType.RADAR_TRACKED_REPLY,
            -> AlertEventCategory.RADAR_HIT

            TelegramNotificationType.PROBE_OFFLINE -> AlertEventCategory.PROBE_OFFLINE
            TelegramNotificationType.PROBE_RECOVERED -> AlertEventCategory.PROBE_RECOVERED
            TelegramNotificationType.TRAFFIC_THRESHOLD -> AlertEventCategory.TRAFFIC_THRESHOLD
            TelegramNotificationType.ASSET_RENEWAL -> AlertEventCategory.ASSET_RENEWAL
            TelegramNotificationType.RESTOCK_AVAILABLE -> AlertEventCategory.RESTOCK_AVAILABLE
            TelegramNotificationType.OVERSEAS_PROMO -> AlertEventCategory.OVERSEAS_PROMO
            TelegramNotificationType.COMMUNITY_ACTIVITY -> AlertEventCategory.COMMUNITY_ACTIVITY
            TelegramNotificationType.SEEK_MAIL_OTP -> AlertEventCategory.SEEK_MAIL_OTP
            TelegramNotificationType.SSH_BENCHMARK_COMPLETED -> AlertEventCategory.SSH_BENCHMARK
        }

        internal fun storedCookiesToMap(records: List<StoredCookieRecord>): Map<String, String> {
            if (records.isEmpty()) return emptyMap()
            val ordered = LinkedHashMap<String, String>(records.size)
            // Prefer www.nodeseek.com and shared .nodeseek.com cookies over bare-only cookies
            val prioritized = records.sortedBy { record ->
                when (record.scope) {
                    CookieHostScope.WWW_ONLY -> 0
                    CookieHostScope.SHARED_DOT_DOMAIN -> 1
                    CookieHostScope.BARE_ONLY -> 2
                }
            }
            for (record in prioritized) {
                val name = record.name.trim()
                val value = record.value.trim()
                if (name.isEmpty() || value.isEmpty()) continue
                if (WebViewCookieBridge.isUnreplayableCookie(name)) continue
                if (!ordered.containsKey(name)) {
                    ordered[name] = value
                }
            }
            return ordered
        }

        internal fun parseCookieHeaderToMap(rawHeader: String): Map<String, String> {
            val trimmed = rawHeader.trim()
            if (trimmed.isEmpty()) return emptyMap()
            val map = LinkedHashMap<String, String>()
            for (segment in trimmed.split(';')) {
                val part = segment.trim()
                val eq = part.indexOf('=')
                if (eq <= 0) continue
                val name = part.substring(0, eq).trim()
                val value = part.substring(eq + 1).trim()
                if (name.isNotEmpty() && value.isNotEmpty() && !WebViewCookieBridge.isUnreplayableCookie(name)) {
                    map[name] = value
                }
            }
            return map
        }
    }
}
