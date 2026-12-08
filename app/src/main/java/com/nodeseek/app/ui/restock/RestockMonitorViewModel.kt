package com.nodeseek.app.ui.restock

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.nodeseek.app.data.restock.FlareSolverrClient
import com.nodeseek.app.data.restock.MerchantLinkDetector
import com.nodeseek.app.data.restock.RemotePushOverrideStore
import com.nodeseek.app.data.restock.RemoteRestockCoordinator
import com.nodeseek.app.data.restock.RemoteRestockCoordinatorState
import com.nodeseek.app.data.restock.RestockNotificationHelper
import com.nodeseek.app.domain.alerts.AlertEventCategory
import com.nodeseek.app.domain.alerts.AlertForwarder
import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.alerts.NoOpAlertForwarder
import com.nodeseek.app.domain.alerts.TelegramForwardConfig
import com.nodeseek.app.domain.restock.CloudFlareSolverrMode
import com.nodeseek.app.domain.restock.CloudHeartbeatDigestMode
import com.nodeseek.app.domain.restock.CloudHostHealthState
import com.nodeseek.app.domain.restock.CloudRestockHostSettings
import com.nodeseek.app.domain.restock.MerchantPanelType
import com.nodeseek.app.domain.restock.RemoteHostEnvProbe
import com.nodeseek.app.domain.restock.RestockEventRecord
import com.nodeseek.app.domain.restock.RestockMonitorController
import com.nodeseek.app.domain.restock.RestockMonitorSettings
import com.nodeseek.app.domain.restock.RestockRepository
import com.nodeseek.app.domain.restock.RestockRuntimeStatus
import com.nodeseek.app.domain.restock.RestockStockStatus
import com.nodeseek.app.domain.restock.RestockWatchDraft
import com.nodeseek.app.domain.restock.RestockWatchItem
import com.nodeseek.app.domain.restock.StockAnalysisResult
import com.nodeseek.app.domain.ssh.SshConnectionMode
import com.nodeseek.app.domain.ssh.SshServerProfile
import com.nodeseek.app.domain.ssh.SshVaultRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.net.URI
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

@Immutable
data class RestockMonitorUiState(
    val watchItems: List<RestockWatchItem> = emptyList(),
    val eventHistory: List<RestockEventRecord> = emptyList(),
    val settings: RestockMonitorSettings = RestockMonitorSettings(),
    val runtimeStatus: RestockRuntimeStatus = RestockRuntimeStatus(),
    val hasNotificationPermission: Boolean = true,
    val inStockCount: Int = 0,
    val outOfStockCount: Int = 0,
    val errorCount: Int = 0,
    val unreadEventCount: Int = 0,
    val quickUrlInput: String = "",
    val isProbingQuickUrl: Boolean = false,
    val quickProbeResult: StockAnalysisResult? = null,
)

class RestockMonitorViewModel(
    private val repository: RestockRepository,
    private val monitorController: RestockMonitorController,
    private val notificationHelper: RestockNotificationHelper,
    private val flareSolverrClient: FlareSolverrClient,
    private val remoteCoordinator: RemoteRestockCoordinator? = null,
    private val remotePushOverrideStore: RemotePushOverrideStore? = null,
    private val sshVaultRepository: SshVaultRepository? = null,
    private val alertForwarder: AlertForwarder = NoOpAlertForwarder,
    private val clockMillis: () -> Long = System::currentTimeMillis,
) : ViewModel() {

    private val _quickUrlInput = MutableStateFlow("")
    private val _isProbingQuickUrl = MutableStateFlow(false)
    private val _quickProbeResult = MutableStateFlow<StockAnalysisResult?>(null)
    private val _hasNotificationPermission = MutableStateFlow(
        runCatching { notificationHelper.hasPostNotificationsPermission() }.getOrDefault(true),
    )
    private val _isTestingFlareSolverr = MutableStateFlow(false)
    private val _snackbarChannel = Channel<String>(Channel.BUFFERED)

    private val _isWizardOpen = MutableStateFlow(false)
    val isWizardOpen: StateFlow<Boolean> = _isWizardOpen.asStateFlow()

    private data class WizardDraftState(
        val selectedServerId: String? = null,
        val isProbingServer: Boolean = false,
        val envProbesByServerId: Map<String, RemoteEnvProbeUiModel> = emptyMap(),
        val useIsolatedPushOverride: Boolean = false,
        val isolatedPushDraft: RemotePushOverrideDraft = RemotePushOverrideDraft(),
        val hasCredentialUploadConsent: Boolean = false,
        val remoteTestPushFeedback: String? = null,
        val remoteTestPushSuccess: Boolean? = null,
        val flareSolverrMode: RemoteFlareSolverrMode = RemoteFlareSolverrMode.LOOPBACK_LOCAL,
        val externalFlareSolverrUrl: String = "",
        val flareSolverrTimeoutSeconds: Int = 60,
        val flareSolverrDeployMessage: String? = null,
        val heartbeatSchedule: RemoteHeartbeatSchedule = RemoteHeartbeatSchedule.OFF,
        val operationError: String? = null,
        val unbindFailedServerId: String? = null,
    )

    private val _wizardDraft = MutableStateFlow(WizardDraftState())
    private val probeGeneration = AtomicLong(0L)
    private var activeProbeJob: Job? = null

    private val fallbackCoordinatorStateFlow = MutableStateFlow(RemoteRestockCoordinatorState())
    private val fallbackSshServersFlow = MutableStateFlow<List<SshServerProfile>>(emptyList())
    private val fallbackPushOverrideFlow = MutableStateFlow(RemotePushOverrideStore.defaultEmptyConfig())

    private val coordinatorStateFlow: StateFlow<RemoteRestockCoordinatorState>
        get() = remoteCoordinator?.stateFlow ?: fallbackCoordinatorStateFlow

    private val sshServersFlow: StateFlow<List<SshServerProfile>>
        get() = sshVaultRepository?.serversFlow ?: fallbackSshServersFlow

    private val pushOverrideFlow: StateFlow<AlertForwardingConfig>
        get() = remotePushOverrideStore?.configFlow ?: fallbackPushOverrideFlow

    /** Kept outside [uiState] (its `combine` is already at the 5-flow limit). */
    val isTestingFlareSolverr: StateFlow<Boolean> = _isTestingFlareSolverr.asStateFlow()

    val snackbarMessages: Flow<String> = _snackbarChannel.receiveAsFlow()

    private data class QuickBarState(
        val urlInput: String,
        val isProbing: Boolean,
        val probeResult: StockAnalysisResult?,
        val hasNotificationPermission: Boolean,
    )

    private val quickBarFlow = combine(
        _quickUrlInput,
        _isProbingQuickUrl,
        _quickProbeResult,
        _hasNotificationPermission,
    ) { url, probing, probeResult, hasPermission ->
        QuickBarState(
            urlInput = url,
            isProbing = probing,
            probeResult = probeResult,
            hasNotificationPermission = hasPermission,
        )
    }

    val uiState: StateFlow<RestockMonitorUiState> = combine(
        repository.watchItemsFlow,
        repository.eventHistoryFlow,
        repository.settingsFlow,
        monitorController.runtimeStatus,
        quickBarFlow,
    ) { items, events, settings, runtime, quick ->
        RestockMonitorUiState(
            watchItems = items,
            eventHistory = events,
            settings = settings,
            runtimeStatus = runtime,
            hasNotificationPermission = quick.hasNotificationPermission,
            inStockCount = items.count { it.stockStatus == RestockStockStatus.IN_STOCK },
            outOfStockCount = items.count { it.stockStatus == RestockStockStatus.OUT_OF_STOCK },
            errorCount = items.count { it.stockStatus == RestockStockStatus.CHECK_ERROR },
            unreadEventCount = events.count { !it.isRead },
            quickUrlInput = quick.urlInput,
            isProbingQuickUrl = quick.isProbing,
            quickProbeResult = quick.probeResult,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = RestockMonitorUiState(
            hasNotificationPermission = _hasNotificationPermission.value,
        ),
    )

    val cloudBannerUiModel: StateFlow<RemoteRestockBannerUiModel> = combine(
        repository.settingsFlow,
        coordinatorStateFlow,
        sshServersFlow,
        alertForwarder.configFlow,
        pushOverrideFlow,
    ) { settings, coordState, servers, globalPush, overridePush ->
        buildRemoteRestockBannerUiModel(
            cloud = settings.cloudHost,
            coordState = coordState,
            servers = servers,
            globalPush = globalPush,
            overridePush = overridePush,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = buildRemoteRestockBannerUiModel(
            cloud = repository.settingsFlow.value.cloudHost,
            coordState = coordinatorStateFlow.value,
            servers = sshServersFlow.value,
            globalPush = alertForwarder.configFlow.value,
            overridePush = pushOverrideFlow.value,
        ),
    )

    val wizardUiState: StateFlow<RemoteRestockWizardUiState> = combine(
        repository.settingsFlow,
        sshServersFlow,
        alertForwarder.configFlow,
        coordinatorStateFlow,
        _wizardDraft,
    ) { settings, servers, globalPush, coordState, draft ->
        buildWizardUiState(
            settings = settings,
            servers = servers,
            globalPush = globalPush,
            coordState = coordState,
            draft = draft,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = RemoteRestockWizardUiState(),
    )

    private fun currentWizardUiStateSnapshot(): RemoteRestockWizardUiState = buildWizardUiState(
        settings = repository.settingsFlow.value,
        servers = sshServersFlow.value,
        globalPush = alertForwarder.configFlow.value,
        coordState = coordinatorStateFlow.value,
        draft = _wizardDraft.value,
    )

    private fun buildWizardUiState(
        settings: RestockMonitorSettings,
        servers: List<SshServerProfile>,
        globalPush: AlertForwardingConfig,
        coordState: RemoteRestockCoordinatorState,
        draft: WizardDraftState,
    ): RemoteRestockWizardUiState {
        val cloud = settings.cloudHost
        val resolvedSelectedId = draft.selectedServerId
            ?.takeIf { id -> servers.any { it.id == id } }
            ?: cloud.hostedServerId?.takeIf { id -> servers.any { it.id == id } }
            ?: servers.firstOrNull { it.canRemoteExecute }?.id
            ?: servers.firstOrNull()?.id

        val globalSummary = summarizeGlobalPushChannels(globalPush)
        val cachedProbe = resolvedSelectedId?.let { draft.envProbesByServerId[it] }

        return RemoteRestockWizardUiState(
            isAlreadyHosted = cloud.enabled,
            hostedServerId = cloud.hostedServerId,
            availableServers = servers,
            selectedServerId = resolvedSelectedId,
            isProbingServer = draft.isProbingServer,
            envProbe = cachedProbe,
            hasGlobalTelegram = globalSummary.hasTelegram,
            hasGlobalBark = globalSummary.hasBark,
            hasGlobalWebhook = globalSummary.hasWebhook,
            globalPushSummaryText = globalSummary.summaryText,
            useIsolatedPushOverride = draft.useIsolatedPushOverride,
            isolatedPushDraft = draft.isolatedPushDraft,
            hasCredentialUploadConsent = draft.hasCredentialUploadConsent,
            isSendingRemoteTestPush = coordState.isTestingPush,
            remoteTestPushFeedback = draft.remoteTestPushFeedback,
            remoteTestPushSuccess = draft.remoteTestPushSuccess,
            flareSolverrMode = draft.flareSolverrMode,
            externalFlareSolverrUrl = draft.externalFlareSolverrUrl,
            flareSolverrTimeoutSeconds = draft.flareSolverrTimeoutSeconds,
            isDeployingFlareSolverr = coordState.isInstallingFlareSolverr,
            flareSolverrDeployMessage = draft.flareSolverrDeployMessage,
            heartbeatSchedule = draft.heartbeatSchedule,
            isSubmittingDeploy = coordState.isDeploying,
            isMigrating = coordState.isMigrating,
            isUnbinding = coordState.isUninstalling,
            operationError = draft.operationError,
        )
    }

    fun onScreenEntered() {
        val coordinator = remoteCoordinator ?: return
        viewModelScope.launch {
            val settings = repository.getSettingsSnapshot()
            if (settings.cloudHost.enabled && !settings.cloudHost.hostedServerId.isNullOrBlank()) {
                coordinator.pullLatestNow()
            }
        }
    }

    fun openCloudWizard() {
        _isWizardOpen.value = true
        viewModelScope.launch {
            runCatching { sshVaultRepository?.ensureLoaded() }
            val overrideConfig = runCatching {
                remotePushOverrideStore?.ensureLoaded()
            }.getOrNull() ?: RemotePushOverrideStore.defaultEmptyConfig()
            val settings = repository.getSettingsSnapshot()
            val cloud = settings.cloudHost
            val servers = sshServersFlow.value
            val selectedId = cloud.hostedServerId?.takeIf { id -> servers.any { it.id == id } }
                ?: servers.firstOrNull { it.canRemoteExecute }?.id
                ?: servers.firstOrNull()?.id

            val coordProbe = remoteCoordinator?.stateFlow?.value?.lastEnvProbe
            val initialProbes = buildMap {
                putAll(_wizardDraft.value.envProbesByServerId)
                if (coordProbe != null && !cloud.hostedServerId.isNullOrBlank()) {
                    put(
                        cloud.hostedServerId,
                        coordProbe.toUiModel(
                            probedAtEpochMillis = remoteCoordinator.stateFlow.value
                                .lastCheckedHealthAtEpochMillis
                                .takeIf { it > 0L }
                                ?: clockMillis(),
                        ),
                    )
                }
            }

            _wizardDraft.value = WizardDraftState(
                selectedServerId = selectedId,
                isProbingServer = false,
                envProbesByServerId = initialProbes,
                useIsolatedPushOverride = cloud.usePushChannelOverride,
                isolatedPushDraft = overrideConfig.toRemotePushOverrideDraft(),
                hasCredentialUploadConsent = cloud.pushCredentialUploadConsented,
                remoteTestPushFeedback = null,
                remoteTestPushSuccess = null,
                flareSolverrMode = cloud.flareSolverrMode.toWizardMode(),
                externalFlareSolverrUrl = cloud.customFlareSolverrUrl.ifBlank {
                    settings.flareSolverr.baseUrl
                },
                flareSolverrTimeoutSeconds = (cloud.flareSolverrTimeoutMillis / 1000).coerceIn(15, 120),
                flareSolverrDeployMessage = null,
                heartbeatSchedule = cloud.heartbeatDigestMode.toWizardSchedule(),
                operationError = null,
                unbindFailedServerId = null,
            )
        }
    }

    fun dismissCloudWizard() {
        _isWizardOpen.value = false
    }

    fun selectCloudServer(serverId: String) {
        _wizardDraft.update { current ->
            if (current.selectedServerId == serverId) {
                current
            } else {
                current.copy(
                    selectedServerId = serverId,
                    remoteTestPushFeedback = null,
                    remoteTestPushSuccess = null,
                    flareSolverrDeployMessage = null,
                    operationError = null,
                    unbindFailedServerId = null,
                )
            }
        }
    }

    fun setCloudServerConnectionMode(
        serverId: String,
        mode: SshConnectionMode,
    ) {
        val vault = sshVaultRepository
        if (vault == null) {
            _snackbarChannel.trySend("SSH 保险库尚未就绪")
            return
        }
        val targetServer = sshServersFlow.value.firstOrNull { it.id == serverId } ?: return
        if (!targetServer.canDirectSsh || !targetServer.supportsPanelTerminalProtocol) return
        if (targetServer.resolvedRemoteExecutionMode == mode) return

        viewModelScope.launch {
            try {
                vault.updateServerConnectionMode(serverId = serverId, mode = mode)
                _wizardDraft.update { draft ->
                    draft.copy(
                        selectedServerId = serverId,
                        envProbesByServerId = draft.envProbesByServerId - serverId,
                        remoteTestPushFeedback = null,
                        remoteTestPushSuccess = null,
                        operationError = null,
                    )
                }
                if (remoteCoordinator != null) {
                    launchCloudServerProbe(serverId)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (error: Throwable) {
                val detail = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "切换连接方式失败"
                _wizardDraft.update { it.copy(operationError = detail) }
                _snackbarChannel.trySend("切换连接方式失败：$detail")
            }
        }
    }

    fun probeSelectedCloudServer() {
        val coordinator = remoteCoordinator
        if (coordinator == null) {
            _snackbarChannel.trySend("云端托管服务尚未就绪")
            return
        }
        val serverId = currentWizardUiStateSnapshot().selectedServerId
        if (serverId.isNullOrBlank()) {
            _wizardDraft.update { it.copy(operationError = "请先选择一台托管 VPS") }
            return
        }
        launchCloudServerProbe(serverId)
    }

    private fun launchCloudServerProbe(serverId: String) {
        val coordinator = remoteCoordinator ?: return
        val generation = probeGeneration.incrementAndGet()
        activeProbeJob?.cancel()
        activeProbeJob = viewModelScope.launch {
            _wizardDraft.update {
                it.copy(
                    isProbingServer = true,
                    operationError = null,
                )
            }
            try {
                val result = coordinator.probeEnvironment(serverId)
                if (probeGeneration.get() != generation) return@launch
                result.fold(
                    onSuccess = { probe ->
                        val uiModel = probe.toUiModel(probedAtEpochMillis = clockMillis())
                        _wizardDraft.update { draft ->
                            draft.copy(
                                envProbesByServerId = draft.envProbesByServerId + (serverId to uiModel),
                            )
                        }
                    },
                    onFailure = { error ->
                        val message = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "远端环境预检失败"
                        val failedModel = RemoteEnvProbeUiModel(
                            probedAtEpochMillis = clockMillis(),
                            probeError = message,
                        )
                        _wizardDraft.update { draft ->
                            draft.copy(
                                envProbesByServerId = draft.envProbesByServerId + (serverId to failedModel),
                            )
                        }
                    },
                )
            } finally {
                if (probeGeneration.get() == generation) {
                    _wizardDraft.update { it.copy(isProbingServer = false) }
                }
            }
        }
    }

    fun setWizardUseIsolatedPushOverride(enabled: Boolean) {
        _wizardDraft.update {
            it.copy(
                useIsolatedPushOverride = enabled,
                remoteTestPushFeedback = null,
                remoteTestPushSuccess = null,
                operationError = null,
            )
        }
    }

    fun updateWizardIsolatedPushDraft(draft: RemotePushOverrideDraft) {
        _wizardDraft.update {
            it.copy(
                isolatedPushDraft = draft,
                remoteTestPushFeedback = null,
                remoteTestPushSuccess = null,
                operationError = null,
            )
        }
    }

    fun setWizardCredentialUploadConsent(consented: Boolean) {
        _wizardDraft.update {
            it.copy(
                hasCredentialUploadConsent = consented,
                operationError = null,
            )
        }
    }

    fun sendRemoteTestPushFromWizard() {
        val coordinator = remoteCoordinator
        if (coordinator == null) {
            _snackbarChannel.trySend("云端托管服务尚未就绪")
            return
        }
        val state = currentWizardUiStateSnapshot()
        val serverId = state.selectedServerId
        if (serverId.isNullOrBlank()) {
            _wizardDraft.update {
                it.copy(
                    remoteTestPushSuccess = false,
                    remoteTestPushFeedback = "请先选择一台可用于云端托管的 VPS",
                )
            }
            return
        }
        viewModelScope.launch {
            _wizardDraft.update {
                it.copy(
                    remoteTestPushFeedback = null,
                    remoteTestPushSuccess = null,
                    operationError = null,
                )
            }
            val overrideDraftConfig = if (state.useIsolatedPushOverride) {
                val existing = runCatching { remotePushOverrideStore?.ensureLoaded() }
                    .getOrNull() ?: RemotePushOverrideStore.defaultEmptyConfig()
                state.isolatedPushDraft.toAlertForwardingConfig(existing)
            } else {
                null
            }
            val result = coordinator.sendRemoteTestPush(
                serverId = serverId,
                usePushChannelOverride = state.useIsolatedPushOverride,
                overrideConfigDraft = overrideDraftConfig,
            )
            result.fold(
                onSuccess = {
                    val msg = "VPS 远端测试推送发送成功，请检查目标推送通道"
                    _wizardDraft.update {
                        it.copy(
                            remoteTestPushSuccess = true,
                            remoteTestPushFeedback = msg,
                        )
                    }
                    _snackbarChannel.trySend(msg)
                },
                onFailure = { error ->
                    val detail = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "远端测试推送失败"
                    _wizardDraft.update {
                        it.copy(
                            remoteTestPushSuccess = false,
                            remoteTestPushFeedback = detail,
                        )
                    }
                    _snackbarChannel.trySend("远端测试推送失败：$detail")
                },
            )
        }
    }

    fun setWizardFlareSolverrMode(mode: RemoteFlareSolverrMode) {
        _wizardDraft.update {
            it.copy(
                flareSolverrMode = mode,
                operationError = null,
            )
        }
    }

    fun setWizardExternalFlareSolverrUrl(url: String) {
        _wizardDraft.update {
            it.copy(
                externalFlareSolverrUrl = url,
                operationError = null,
            )
        }
    }

    fun setWizardFlareSolverrTimeoutSeconds(seconds: Int) {
        _wizardDraft.update {
            it.copy(
                flareSolverrTimeoutSeconds = seconds.coerceIn(15, 120),
                operationError = null,
            )
        }
    }

    fun deployLoopbackFlareSolverrFromWizard() {
        val coordinator = remoteCoordinator
        if (coordinator == null) {
            _snackbarChannel.trySend("云端托管服务尚未就绪")
            return
        }
        val serverId = currentWizardUiStateSnapshot().selectedServerId
        if (serverId.isNullOrBlank()) {
            _wizardDraft.update { it.copy(operationError = "请先选择托管 VPS 主机") }
            return
        }
        viewModelScope.launch {
            _wizardDraft.update {
                it.copy(
                    flareSolverrDeployMessage = null,
                    operationError = null,
                )
            }
            val result = coordinator.deployLoopbackFlareSolverr(serverId)
            result.fold(
                onSuccess = {
                    val msg = "已在 VPS 本机回环 127.0.0.1:8191 启动 FlareSolverr 容器"
                    _wizardDraft.update { draft ->
                        val existingProbe = draft.envProbesByServerId[serverId]
                        val updatedProbes = if (existingProbe != null) {
                            draft.envProbesByServerId + (serverId to existingProbe.copy(loopbackFlareSolverrRunning = true))
                        } else {
                            draft.envProbesByServerId
                        }
                        draft.copy(
                            envProbesByServerId = updatedProbes,
                            flareSolverrDeployMessage = msg,
                        )
                    }
                    _snackbarChannel.trySend(msg)
                },
                onFailure = { error ->
                    val detail = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "部署本机回环 FlareSolverr 失败"
                    _wizardDraft.update {
                        it.copy(
                            flareSolverrDeployMessage = "部署失败：$detail",
                            operationError = detail,
                        )
                    }
                    _snackbarChannel.trySend("部署回环 FlareSolverr 失败：$detail")
                },
            )
        }
    }

    fun setWizardHeartbeatSchedule(schedule: RemoteHeartbeatSchedule) {
        _wizardDraft.update {
            it.copy(
                heartbeatSchedule = schedule,
                operationError = null,
            )
        }
    }

    fun confirmDeployOrUpdateCloudHost() {
        val coordinator = remoteCoordinator
        if (coordinator == null) {
            _snackbarChannel.trySend("云端托管服务尚未就绪")
            return
        }
        val state = currentWizardUiStateSnapshot()
        val readiness = validateRemoteDeployReadiness(state)
        if (!readiness.isReady) {
            _wizardDraft.update {
                it.copy(operationError = readiness.primaryBlockingMessage ?: "请先补全云端托管必填项")
            }
            return
        }
        val serverId = state.selectedServerId ?: return

        viewModelScope.launch {
            _wizardDraft.update { it.copy(operationError = null) }
            if (state.useIsolatedPushOverride && remotePushOverrideStore != null) {
                val existing = remotePushOverrideStore.ensureLoaded()
                remotePushOverrideStore.replaceConfig(
                    state.isolatedPushDraft.toAlertForwardingConfig(existing),
                )
            }
            val result = coordinator.deployAndEnable(
                serverId = serverId,
                flareSolverrMode = state.flareSolverrMode.toDomainMode(),
                customFlareSolverrUrl = if (state.flareSolverrMode == RemoteFlareSolverrMode.EXTERNAL_URL) {
                    state.externalFlareSolverrUrl.trim()
                } else {
                    ""
                },
                flareSolverrTimeoutMillis = state.flareSolverrTimeoutSeconds * 1000,
                usePushChannelOverride = state.useIsolatedPushOverride,
                pushCredentialUploadConsented = state.hasCredentialUploadConsent,
                heartbeatDigestMode = state.heartbeatSchedule.toDomainMode(),
            )
            result.fold(
                onSuccess = { probe ->
                    val uiProbe = probe.toUiModel(probedAtEpochMillis = clockMillis())
                    _wizardDraft.update { draft ->
                        draft.copy(
                            envProbesByServerId = draft.envProbesByServerId + (serverId to uiProbe),
                            operationError = null,
                            unbindFailedServerId = null,
                        )
                    }
                    _isWizardOpen.value = false
                    _snackbarChannel.trySend(
                        if (state.isAlreadyHosted) {
                            "已更新并热加载 VPS 云端补货守护进程"
                        } else {
                            "已部署并启用 VPS 云端托管，30s 高频蹲守已解锁"
                        },
                    )
                },
                onFailure = { error ->
                    val detail = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "远端部署失败"
                    _wizardDraft.update { it.copy(operationError = detail) }
                    _snackbarChannel.trySend("云端部署失败：$detail")
                },
            )
        }
    }

    fun migrateCloudHost(targetServerId: String) {
        val coordinator = remoteCoordinator
        if (coordinator == null) {
            _snackbarChannel.trySend("云端托管服务尚未就绪")
            return
        }
        val state = currentWizardUiStateSnapshot()
        viewModelScope.launch {
            _wizardDraft.update { it.copy(operationError = null) }
            if (state.useIsolatedPushOverride && remotePushOverrideStore != null) {
                val existing = remotePushOverrideStore.ensureLoaded()
                remotePushOverrideStore.replaceConfig(
                    state.isolatedPushDraft.toAlertForwardingConfig(existing),
                )
            }
            val result = coordinator.migrateHost(targetServerId)
            result.fold(
                onSuccess = { probe ->
                    val uiProbe = probe.toUiModel(probedAtEpochMillis = clockMillis())
                    _wizardDraft.update { draft ->
                        draft.copy(
                            selectedServerId = targetServerId,
                            envProbesByServerId = draft.envProbesByServerId + (targetServerId to uiProbe),
                            operationError = null,
                            unbindFailedServerId = null,
                        )
                    }
                    _isWizardOpen.value = false
                    _snackbarChannel.trySend("已无损热迁移至新托管 VPS，旧主机凭据已清理")
                },
                onFailure = { error ->
                    val detail = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "主机迁移失败"
                    _wizardDraft.update { it.copy(operationError = detail) }
                    _snackbarChannel.trySend("迁移失败：$detail")
                },
            )
        }
    }

    fun unbindAndWipeCloudHost() {
        val coordinator = remoteCoordinator
        if (coordinator == null) {
            _snackbarChannel.trySend("云端托管服务尚未就绪")
            return
        }
        viewModelScope.launch {
            _wizardDraft.update { it.copy(operationError = null) }
            val currentServerId = repository.getSettingsSnapshot().cloudHost.hostedServerId
            val forceLocal = currentServerId != null &&
                _wizardDraft.value.unbindFailedServerId == currentServerId
            val result = coordinator.uninstallAndDisable(
                forceLocalUnbindOnRemoteError = forceLocal,
            )
            result.fold(
                onSuccess = {
                    _wizardDraft.update {
                        it.copy(
                            operationError = null,
                            unbindFailedServerId = null,
                        )
                    }
                    _isWizardOpen.value = false
                    _snackbarChannel.trySend(
                        if (forceLocal) {
                            "已强制解除本机云端托管并恢复本机巡检"
                        } else {
                            "已解绑并擦除远端守护文件，本机巡检已自动恢复"
                        },
                    )
                },
                onFailure = { error ->
                    val detail = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "远端擦除失败"
                    _wizardDraft.update {
                        it.copy(
                            operationError = "远端擦除失败（$detail）；若该 VPS 已销毁，请再次确认解绑以仅解除本机托管",
                            unbindFailedServerId = currentServerId,
                        )
                    }
                    _snackbarChannel.trySend("远端解绑失败：$detail")
                },
            )
        }
    }

    fun syncCloudConfigNow() {
        val coordinator = remoteCoordinator
        if (coordinator == null) {
            _snackbarChannel.trySend("云端托管服务尚未就绪")
            return
        }
        viewModelScope.launch {
            val result = coordinator.syncConfigNow()
            result.fold(
                onSuccess = {
                    _snackbarChannel.trySend("已将最新监控规则与推送配置热同步至 VPS")
                },
                onFailure = { error ->
                    val detail = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "同步失败"
                    _snackbarChannel.trySend("云端规则同步失败：$detail")
                },
            )
        }
    }

    fun reconnectAndProbeCloudHost() {
        val coordinator = remoteCoordinator
        if (coordinator == null) {
            _snackbarChannel.trySend("云端托管服务尚未就绪")
            return
        }
        viewModelScope.launch {
            val result = coordinator.pullLatestNow()
            result.fold(
                onSuccess = { snapshot ->
                    val msg = if (snapshot.daemonRunning) {
                        if (snapshot.events.isNotEmpty()) {
                            "云端主机已恢复在线，并同步了 ${snapshot.events.size} 条补货记录"
                        } else {
                            "云端主机探活正常，已接管 7×24 补货巡检"
                        }
                    } else {
                        "已连上 VPS，但远端守护进程未在运行，请打开配置向导重新部署"
                    }
                    _snackbarChannel.trySend(msg)
                },
                onFailure = { error ->
                    val detail = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "连接失败"
                    _snackbarChannel.trySend("探活失败，仍由本机兜底：$detail")
                },
            )
        }
    }

    fun refreshNotificationPermission() {
        _hasNotificationPermission.value = runCatching {
            notificationHelper.hasPostNotificationsPermission()
        }.getOrDefault(true)
    }

    fun onQuickUrlChange(value: String) {
        _quickUrlInput.value = value
        val currentProbe = _quickProbeResult.value
        if (currentProbe != null && currentProbe.rawUrl.trim() != value.trim()) {
            _quickProbeResult.value = null
        }
    }

    fun clearQuickUrl() {
        _quickUrlInput.value = ""
        _quickProbeResult.value = null
    }

    fun probeQuickUrl() {
        val raw = _quickUrlInput.value.trim()
        if (raw.isEmpty()) {
            _snackbarChannel.trySend("请先粘贴商品或抢购链接")
            return
        }
        viewModelScope.launch {
            _isProbingQuickUrl.value = true
            try {
                val result = monitorController.probeUrl(rawUrl = raw)
                _quickProbeResult.value = result
            } finally {
                _isProbingQuickUrl.value = false
            }
        }
    }

    fun quickAddCurrentUrl() {
        val raw = _quickUrlInput.value.trim()
        if (raw.isEmpty()) {
            _snackbarChannel.trySend("请先粘贴商品链接")
            return
        }
        val resolved = MerchantLinkDetector.resolveOrderUrl(raw)
        if (!resolved.startsWith("http://", ignoreCase = true) &&
            !resolved.startsWith("https://", ignoreCase = true)
        ) {
            _snackbarChannel.trySend("请输入有效的 http:// 或 https:// 链接")
            return
        }

        val probe = _quickProbeResult.value?.takeIf { it.rawUrl.trim() == raw }
        val defaultInterval = repository.settingsFlow.value.defaultPollIntervalMinutes
        val defaultIntervalSeconds = RestockWatchItem.clampPollInterval(defaultInterval) * 60
        val inferredPanel = probe?.panelType ?: MerchantLinkDetector.inferPanelTypeFromUrl(resolved)
        val derivedTitle = probe?.detectedTitle?.takeIf { it.isNotBlank() }
            ?: deriveFallbackTitle(resolved)

        val draft = RestockWatchDraft(
            rawUrl = raw,
            title = derivedTitle,
            panelType = inferredPanel,
            priceHint = probe?.detectedPriceHint.orEmpty(),
            pollIntervalMinutes = defaultInterval,
            pollIntervalSeconds = defaultIntervalSeconds,
            initialStockStatus = probe?.stockStatus ?: RestockStockStatus.UNKNOWN,
            initialEvidenceSummary = probe?.matchedSignal.orEmpty(),
        )

        viewModelScope.launch {
            val saved = saveWatchDraftInternal(draft)
            _quickUrlInput.value = ""
            _quickProbeResult.value = null
            _snackbarChannel.trySend("已加入补货蹲守：${saved.title}")
            if (probe == null) {
                monitorController.triggerCheckSingle(saved.id)
            }
        }
    }

    suspend fun probeUrl(
        rawUrl: String,
        customInStockKeyword: String = "",
        customOutOfStockKeyword: String = "",
    ): StockAnalysisResult = monitorController.probeUrl(
        rawUrl = rawUrl,
        customInStockKeyword = customInStockKeyword,
        customOutOfStockKeyword = customOutOfStockKeyword,
    )

    fun saveWatchDraft(draft: RestockWatchDraft) {
        viewModelScope.launch {
            val isEdit = !draft.editingId.isNullOrBlank()
            val saved = saveWatchDraftInternal(draft)
            _snackbarChannel.trySend(
                if (isEdit) "已更新监控：${saved.title}" else "已加入补货蹲守：${saved.title}",
            )
            if (saved.stockStatus == RestockStockStatus.UNKNOWN) {
                monitorController.triggerCheckSingle(saved.id)
            }
        }
    }

    private suspend fun saveWatchDraftInternal(draft: RestockWatchDraft): RestockWatchItem {
        val existing = draft.editingId?.let { id ->
            repository.getWatchItemsSnapshot().firstOrNull { it.id == id }
        }
        val allowSubMinute = repository.getSettingsSnapshot().cloudHost.enabled
        val clampedSeconds = RestockWatchItem.clampPollIntervalSeconds(
            seconds = draft.effectivePollIntervalSeconds,
            allowSubMinute = allowSubMinute,
        )
        val clampedMinutes = RestockWatchItem.minutesFromSeconds(clampedSeconds)
        val resolvedUrl = MerchantLinkDetector.resolveOrderUrl(draft.rawUrl)
        val panelType = draft.panelType ?: MerchantLinkDetector.inferPanelTypeFromUrl(resolvedUrl)
        val title = draft.title.trim().ifBlank { deriveFallbackTitle(resolvedUrl) }

        val item = if (existing != null) {
            val now = clockMillis()
            val urlChanged = !resolvedUrl.equals(existing.resolvedOrderUrl, ignoreCase = true)
            val keywordsChanged = draft.customInStockKeyword.trim() != existing.customInStockKeyword ||
                draft.customOutOfStockKeyword.trim() != existing.customOutOfStockKeyword
            val targetChanged = urlChanged || keywordsChanged
            val hasFreshProbe = draft.initialStockStatus != RestockStockStatus.UNKNOWN &&
                (draft.initialStockStatus != existing.stockStatus ||
                    draft.initialEvidenceSummary != existing.lastEvidenceSummary)
            val shouldResetState = targetChanged && !hasFreshProbe
            val nextStatus = when {
                shouldResetState -> RestockStockStatus.UNKNOWN
                draft.initialStockStatus != RestockStockStatus.UNKNOWN -> draft.initialStockStatus
                else -> existing.stockStatus
            }
            val nextArmed = when {
                shouldResetState -> false
                nextStatus == RestockStockStatus.OUT_OF_STOCK -> true
                nextStatus == RestockStockStatus.IN_STOCK -> false
                else -> existing.alertWaveArmed
            }
            existing.copy(
                title = title,
                rawUrl = draft.rawUrl.trim(),
                resolvedOrderUrl = resolvedUrl,
                panelType = panelType,
                priceHint = draft.priceHint.trim(),
                customInStockKeyword = draft.customInStockKeyword.trim(),
                customOutOfStockKeyword = draft.customOutOfStockKeyword.trim(),
                pollIntervalMinutes = clampedMinutes,
                pollIntervalSeconds = clampedSeconds,
                isEnabled = draft.isEnabled,
                stockStatus = nextStatus,
                lastCheckedEpochMillis = when {
                    shouldResetState -> 0L
                    hasFreshProbe -> now
                    else -> existing.lastCheckedEpochMillis
                },
                consecutiveErrors = if (shouldResetState || hasFreshProbe) 0 else existing.consecutiveErrors,
                lastErrorMessage = if (shouldResetState || hasFreshProbe) null else existing.lastErrorMessage,
                lastEvidenceSummary = when {
                    shouldResetState -> ""
                    draft.initialEvidenceSummary.isNotBlank() -> draft.initialEvidenceSummary
                    else -> existing.lastEvidenceSummary
                },
                sourceTopicId = draft.sourceTopicId ?: existing.sourceTopicId,
                alertWaveArmed = nextArmed,
                targetModifiedAtEpochMillis = if (targetChanged) now else existing.targetModifiedAtEpochMillis,
            )
        } else {
            val now = clockMillis()
            RestockWatchItem(
                id = UUID.randomUUID().toString(),
                title = title,
                rawUrl = draft.rawUrl.trim(),
                resolvedOrderUrl = resolvedUrl,
                panelType = panelType,
                priceHint = draft.priceHint.trim(),
                customInStockKeyword = draft.customInStockKeyword.trim(),
                customOutOfStockKeyword = draft.customOutOfStockKeyword.trim(),
                pollIntervalMinutes = clampedMinutes,
                pollIntervalSeconds = clampedSeconds,
                isEnabled = draft.isEnabled,
                stockStatus = draft.initialStockStatus,
                lastCheckedEpochMillis = if (draft.initialStockStatus != RestockStockStatus.UNKNOWN) now else 0L,
                lastEvidenceSummary = draft.initialEvidenceSummary,
                sourceTopicId = draft.sourceTopicId,
                createdAtEpochMillis = now,
                alertWaveArmed = draft.initialStockStatus == RestockStockStatus.OUT_OF_STOCK,
                targetModifiedAtEpochMillis = now,
            )
        }
        return repository.addOrUpdateWatch(item)
    }

    fun removeWatch(id: String) {
        viewModelScope.launch {
            repository.removeWatch(id)
            _snackbarChannel.trySend("已移除该监控项")
        }
    }

    fun setWatchEnabled(id: String, enabled: Boolean) {
        viewModelScope.launch {
            repository.setWatchEnabled(id, enabled)
        }
    }

    fun updateWatchPollInterval(id: String, intervalMinutes: Int) {
        val clampedSeconds = RestockWatchItem.clampPollInterval(intervalMinutes) * 60
        updateWatchPollIntervalSeconds(id, clampedSeconds)
    }

    fun updateWatchPollIntervalSeconds(id: String, intervalSeconds: Int) {
        viewModelScope.launch {
            val allowSubMinute = repository.getSettingsSnapshot().cloudHost.enabled
            val clampedSeconds = RestockWatchItem.clampPollIntervalSeconds(
                seconds = intervalSeconds,
                allowSubMinute = allowSubMinute,
            )
            repository.updateWatchPollIntervalSeconds(id, clampedSeconds)
            _snackbarChannel.trySend("已调整巡检频率为${formatRestockIntervalChinese(clampedSeconds)}")
        }
    }

    fun checkSingleWatch(id: String) {
        viewModelScope.launch {
            val result = monitorController.checkWatchNow(id)
            if (result != null) {
                val summary = when (result.stockStatus) {
                    RestockStockStatus.IN_STOCK -> "检测完成：有货可抢！"
                    RestockStockStatus.OUT_OF_STOCK -> "检测完成：当前仍缺货"
                    RestockStockStatus.CHECK_ERROR -> "检测异常：${result.errorMessage ?: result.matchedSignal}"
                    RestockStockStatus.UNKNOWN -> "检测完成：状态未明，建议配置关键词"
                }
                _snackbarChannel.trySend(summary)
            }
        }
    }

    fun checkAllNow() {
        viewModelScope.launch {
            val items = repository.getWatchItemsSnapshot().filter { it.isEnabled }
            if (items.isEmpty()) {
                _snackbarChannel.trySend("暂无已启用的监控项")
                return@launch
            }
            val results = monitorController.checkAllNow(onlyEnabled = true)
            val inStock = results.count { it.stockStatus == RestockStockStatus.IN_STOCK }
            val errors = results.count { it.stockStatus == RestockStockStatus.CHECK_ERROR }
            val isCloudActive = repository.getSettingsSnapshot().cloudHost.shouldPauseLocalPolling
            val msg = buildString {
                if (isCloudActive) {
                    append("已刷新 ${results.size} 项云端状态")
                } else {
                    append("已完成 ${results.size} 项巡检")
                }
                if (inStock > 0) append(" · $inStock 项有货可抢")
                if (errors > 0) append(" · $errors 项异常")
            }
            _snackbarChannel.trySend(msg)
        }
    }

    fun markEventRead(eventId: String) {
        viewModelScope.launch {
            repository.markEventRead(eventId)
        }
    }

    fun markAllEventsRead() {
        viewModelScope.launch {
            repository.markAllEventsRead()
            _snackbarChannel.trySend("已将所有补货记录标为已读")
        }
    }

    fun deleteEvent(eventId: String) {
        viewModelScope.launch {
            repository.deleteEvent(eventId)
        }
    }

    fun clearEventHistory() {
        viewModelScope.launch {
            repository.clearEventHistory()
            _snackbarChannel.trySend("已清空补货提醒历史")
        }
    }

    fun setMonitorEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(isMonitorEnabled = enabled) }
        }
    }

    fun setDefaultPollInterval(minutes: Int) {
        viewModelScope.launch {
            repository.updateSettings {
                it.copy(defaultPollIntervalMinutes = RestockWatchItem.clampPollInterval(minutes))
            }
        }
    }

    fun setBackgroundInterval(minutes: Int) {
        viewModelScope.launch {
            repository.updateSettings {
                it.copy(
                    backgroundIntervalMinutes = minutes.coerceIn(
                        RestockMonitorSettings.MIN_BACKGROUND_INTERVAL_MINUTES,
                        RestockMonitorSettings.MAX_BACKGROUND_INTERVAL_MINUTES,
                    ),
                )
            }
        }
    }

    fun setWifiOnlyInBackground(wifiOnly: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(wifiOnlyInBackground = wifiOnly) }
        }
    }

    fun setRequireBatteryNotLow(require: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(requireBatteryNotLowInBackground = require) }
        }
    }

    fun setUrgentNotificationsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(urgentNotificationsEnabled = enabled) }
        }
    }

    fun setFlareSolverrEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(flareSolverr = it.flareSolverr.copy(enabled = enabled)) }
        }
    }

    fun setFlareSolverrBaseUrl(baseUrl: String) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(flareSolverr = it.flareSolverr.copy(baseUrl = baseUrl.trim())) }
        }
    }

    fun setFlareSolverrMaxTimeout(timeoutMillis: Int) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(flareSolverr = it.flareSolverr.copy(maxTimeoutMillis = timeoutMillis)) }
        }
    }

    fun testFlareSolverrConnection(draftBaseUrl: String? = null) {
        if (_isTestingFlareSolverr.value) return
        viewModelScope.launch {
            val config = if (draftBaseUrl != null) {
                repository.updateSettings {
                    it.copy(flareSolverr = it.flareSolverr.copy(baseUrl = draftBaseUrl.trim()))
                }.flareSolverr
            } else {
                repository.getSettingsSnapshot().flareSolverr
            }
            if (config.baseUrl.isBlank()) {
                _snackbarChannel.trySend("请先填写 FlareSolverr 服务地址")
                return@launch
            }
            _isTestingFlareSolverr.value = true
            try {
                val reachable = flareSolverrClient.ping(config)
                _snackbarChannel.trySend(
                    if (reachable) {
                        "FlareSolverr 连接成功，CF 盾自动突破已就绪"
                    } else {
                        "FlareSolverr 连接失败，请检查服务地址与运行状态"
                    },
                )
            } finally {
                _isTestingFlareSolverr.value = false
            }
        }
    }

    private fun deriveFallbackTitle(url: String): String {
        val host = runCatching { URI(url).host }.getOrNull()?.removePrefix("www.").orEmpty()
        return if (host.isNotBlank()) "$host VPS" else "VPS 商品监控"
    }

    companion object {
        fun factory(
            repository: RestockRepository,
            monitorController: RestockMonitorController,
            notificationHelper: RestockNotificationHelper,
            flareSolverrClient: FlareSolverrClient,
            remoteCoordinator: RemoteRestockCoordinator? = null,
            remotePushOverrideStore: RemotePushOverrideStore? = null,
            sshVaultRepository: SshVaultRepository? = null,
            alertForwarder: AlertForwarder = NoOpAlertForwarder,
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return RestockMonitorViewModel(
                    repository = repository,
                    monitorController = monitorController,
                    notificationHelper = notificationHelper,
                    flareSolverrClient = flareSolverrClient,
                    remoteCoordinator = remoteCoordinator,
                    remotePushOverrideStore = remotePushOverrideStore,
                    sshVaultRepository = sshVaultRepository,
                    alertForwarder = alertForwarder,
                ) as T
            }
        }
    }
}

private data class GlobalPushChannelSummary(
    val hasTelegram: Boolean,
    val hasBark: Boolean,
    val hasWebhook: Boolean,
    val summaryText: String,
)

private fun summarizeGlobalPushChannels(config: AlertForwardingConfig): GlobalPushChannelSummary {
    val hasTelegram = config.enabled &&
        config.telegram.enabled &&
        config.telegram.botToken.isNotBlank() &&
        config.telegram.chatId.isNotBlank()
    val hasBark = config.enabled &&
        config.bark.enabled &&
        config.bark.serverUrl.isNotBlank() &&
        config.bark.deviceKey.isNotBlank()
    val hasWebhook = config.enabled &&
        config.webhook.enabled &&
        config.webhook.url.isNotBlank()

    val activeNames = buildList {
        if (hasTelegram) add("Telegram")
        if (hasBark) add("Bark")
        if (hasWebhook) add("Webhook")
    }
    val hasDisabledMasterWithConfiguredChannel = !config.enabled && (
        (config.telegram.enabled && config.telegram.botToken.isNotBlank() && config.telegram.chatId.isNotBlank()) ||
            (config.bark.enabled && config.bark.deviceKey.isNotBlank()) ||
            (config.webhook.enabled && config.webhook.url.isNotBlank())
        )
    val summaryText = when {
        activeNames.isNotEmpty() -> "已复用全局通道：${activeNames.joinToString(" · ")}"
        hasDisabledMasterWithConfiguredChannel -> "全局外部推送总开关未开启，可前往开启或启用下方独立凭据覆盖"
        else -> "尚未配置全局推送通道，请前往通知中心配置或改用独立凭据覆盖"
    }
    return GlobalPushChannelSummary(
        hasTelegram = hasTelegram,
        hasBark = hasBark,
        hasWebhook = hasWebhook,
        summaryText = summaryText,
    )
}

internal fun buildRemoteRestockBannerUiModel(
    cloud: CloudRestockHostSettings,
    coordState: RemoteRestockCoordinatorState = RemoteRestockCoordinatorState(),
    servers: List<SshServerProfile> = emptyList(),
    globalPush: AlertForwardingConfig = AlertForwardingConfig(),
    overridePush: AlertForwardingConfig = RemotePushOverrideStore.defaultEmptyConfig(),
): RemoteRestockBannerUiModel {
    val mode = when {
        coordState.isDeploying || cloud.healthState == CloudHostHealthState.DEPLOYING ->
            RemoteRestockBannerMode.CLOUD_DEPLOYING
        !cloud.enabled ->
            RemoteRestockBannerMode.LOCAL_ONLY
        cloud.healthState == CloudHostHealthState.OFFLINE_FALLBACK ->
            RemoteRestockBannerMode.CLOUD_OFFLINE_FALLBACK
        cloud.healthState == CloudHostHealthState.SYNC_PENDING || cloud.pendingRemoteSync ->
            RemoteRestockBannerMode.CLOUD_SYNC_PENDING
        else ->
            RemoteRestockBannerMode.CLOUD_HEALTHY
    }

    val server = cloud.hostedServerId?.let { id -> servers.firstOrNull { it.id == id } }
    val serverAlias = server?.displayName?.takeIf { it.isNotBlank() }
        ?: cloud.hostedServerAliasSnapshot
    val serverHostHint = server?.host?.takeIf { it.isNotBlank() }?.let { host ->
        if (server.port != 22) "$host:${server.port}" else host
    } ?: server?.takeIf { it.resolvedRemoteExecutionMode == SshConnectionMode.PANEL_TERMINAL }?.let {
        it.probePanelName?.trim()?.takeIf { name -> name.isNotEmpty() }
            ?: it.probePanelShortLabel
            ?: "探针终端"
    }.orEmpty()

    val flareBadge = when (cloud.flareSolverrMode) {
        CloudFlareSolverrMode.LOOPBACK_127_0_0_1 -> "CF 解盾 · 本机回环"
        CloudFlareSolverrMode.CUSTOM_URL ->
            if (cloud.customFlareSolverrUrl.isNotBlank()) "CF 解盾 · 外部" else null
        CloudFlareSolverrMode.DISABLED -> null
    }

    val effectivePush = if (cloud.usePushChannelOverride) overridePush else globalPush
    val channelsAllowed = cloud.usePushChannelOverride || effectivePush.enabled
    val activePushNames = buildList {
        if (channelsAllowed &&
            effectivePush.telegram.enabled &&
            effectivePush.telegram.botToken.isNotBlank() &&
            effectivePush.telegram.chatId.isNotBlank()
        ) {
            add("TG")
        }
        if (channelsAllowed &&
            effectivePush.bark.enabled &&
            effectivePush.bark.deviceKey.isNotBlank()
        ) {
            add("Bark")
        }
        if (channelsAllowed &&
            effectivePush.webhook.enabled &&
            effectivePush.webhook.url.isNotBlank()
        ) {
            add("Webhook")
        }
    }
    val pushSummary = when {
        activePushNames.isEmpty() -> "未配置推送通道"
        cloud.usePushChannelOverride -> "独立推送 · ${activePushNames.joinToString("/")}"
        else -> "全局推送 · ${activePushNames.joinToString("/")}"
    }

    return RemoteRestockBannerUiModel(
        mode = mode,
        serverAlias = serverAlias,
        serverHostHint = serverHostHint,
        keepAliveBadge = cloud.keepAliveModeLabel,
        flareSolverrBadge = flareBadge,
        pushSummaryLabel = pushSummary,
        lastHeartbeatEpochMillis = cloud.lastRemoteHeartbeatEpochMillis,
        lastSyncedEpochMillis = cloud.lastSyncedEpochMillis,
        errorMessage = cloud.lastErrorSummary,
        isSyncingNow = coordState.isSyncing || coordState.isCheckingHealth || coordState.isMigrating,
    )
}

private fun RemoteHostEnvProbe.toUiModel(probedAtEpochMillis: Long): RemoteEnvProbeUiModel =
    RemoteEnvProbeUiModel(
        python3Available = python3Available,
        python3Version = pythonVersion,
        keepAliveMethod = keepAliveModeLabel,
        systemdAvailable = ((isRoot || hasSudoNoPasswd) && hasSystemd) || hasUserSystemd,
        cronAvailable = hasCrontab,
        totalMemoryMb = totalMemoryMb,
        availableMemoryMb = availableMemoryMb,
        dockerAvailable = hasDocker && dockerDaemonReady,
        dockerVersion = when {
            hasDocker && dockerDaemonReady -> "Docker 就绪"
            hasDocker -> "守护进程未启动"
            else -> ""
        },
        loopbackFlareSolverrRunning = localFlareSolverrReachable,
        probedAtEpochMillis = probedAtEpochMillis,
        probeError = null,
    )

private fun AlertForwardingConfig.toRemotePushOverrideDraft(): RemotePushOverrideDraft =
    RemotePushOverrideDraft(
        telegramEnabled = telegram.enabled,
        telegramBotToken = telegram.botToken,
        telegramChatId = telegram.chatId,
        telegramThreadId = telegram.messageThreadId?.takeIf { it > 0L }?.toString().orEmpty(),
        telegramApiBaseUrl = telegram.apiBaseUrl
            .trim()
            .trimEnd('/')
            .takeIf { it.isNotEmpty() && it != TelegramForwardConfig.DEFAULT_API_BASE_URL }
            .orEmpty(),
        barkEnabled = bark.enabled,
        barkServerUrl = bark.serverUrl.ifBlank { DEFAULT_REMOTE_BARK_SERVER_URL },
        barkDeviceKey = bark.deviceKey,
        webhookEnabled = webhook.enabled,
        webhookUrl = webhook.url,
        webhookSecretHeaderValue = webhook.secretValue,
    )

private fun RemotePushOverrideDraft.toAlertForwardingConfig(
    existing: AlertForwardingConfig,
): AlertForwardingConfig = AlertForwardingConfig(
    enabled = hasAnyEnabledToggle,
    enabledEvents = setOf(AlertEventCategory.RESTOCK_AVAILABLE),
    telegram = existing.telegram.copy(
        enabled = telegramEnabled,
        botToken = telegramBotToken.trim(),
        chatId = telegramChatId.trim(),
        messageThreadId = telegramThreadId.trim().toLongOrNull()?.takeIf { it > 0L },
        apiBaseUrl = telegramApiBaseUrl
            .trim()
            .trimEnd('/')
            .ifBlank { TelegramForwardConfig.DEFAULT_API_BASE_URL },
    ),
    bark = existing.bark.copy(
        enabled = barkEnabled,
        serverUrl = barkServerUrl.trim().ifBlank { DEFAULT_REMOTE_BARK_SERVER_URL },
        deviceKey = barkDeviceKey.trim(),
    ),
    webhook = existing.webhook.copy(
        enabled = webhookEnabled,
        url = webhookUrl.trim(),
        secretValue = webhookSecretHeaderValue.trim(),
    ),
)

private fun CloudFlareSolverrMode.toWizardMode(): RemoteFlareSolverrMode = when (this) {
    CloudFlareSolverrMode.LOOPBACK_127_0_0_1 -> RemoteFlareSolverrMode.LOOPBACK_LOCAL
    CloudFlareSolverrMode.CUSTOM_URL -> RemoteFlareSolverrMode.EXTERNAL_URL
    CloudFlareSolverrMode.DISABLED -> RemoteFlareSolverrMode.DISABLED
}

private fun RemoteFlareSolverrMode.toDomainMode(): CloudFlareSolverrMode = when (this) {
    RemoteFlareSolverrMode.LOOPBACK_LOCAL -> CloudFlareSolverrMode.LOOPBACK_127_0_0_1
    RemoteFlareSolverrMode.EXTERNAL_URL -> CloudFlareSolverrMode.CUSTOM_URL
    RemoteFlareSolverrMode.DISABLED -> CloudFlareSolverrMode.DISABLED
}

private fun CloudHeartbeatDigestMode.toWizardSchedule(): RemoteHeartbeatSchedule = when (this) {
    CloudHeartbeatDigestMode.OFF -> RemoteHeartbeatSchedule.OFF
    CloudHeartbeatDigestMode.DAILY -> RemoteHeartbeatSchedule.DAILY
    CloudHeartbeatDigestMode.WEEKLY -> RemoteHeartbeatSchedule.WEEKLY
}

private fun RemoteHeartbeatSchedule.toDomainMode(): CloudHeartbeatDigestMode = when (this) {
    RemoteHeartbeatSchedule.OFF -> CloudHeartbeatDigestMode.OFF
    RemoteHeartbeatSchedule.DAILY -> CloudHeartbeatDigestMode.DAILY
    RemoteHeartbeatSchedule.WEEKLY -> CloudHeartbeatDigestMode.WEEKLY
}
