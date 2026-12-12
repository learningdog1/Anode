package com.nodeseek.app.ui.telegram

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.nodeseek.app.di.AppContainer
import com.nodeseek.app.domain.alerts.AlertForwarder
import com.nodeseek.app.domain.alerts.AlertForwardingChannel
import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.alerts.AlertForwardingDiagnostics
import com.nodeseek.app.domain.alerts.AlertUrlValidator
import com.nodeseek.app.domain.alerts.ChannelDeliveryResult
import com.nodeseek.app.domain.alerts.TelegramBotFormatter
import com.nodeseek.app.domain.alerts.TelegramBotProfile
import com.nodeseek.app.domain.alerts.TelegramDetectedChat
import com.nodeseek.app.domain.alerts.TelegramForwardConfig
import com.nodeseek.app.domain.alerts.TelegramNotificationGroup
import com.nodeseek.app.domain.alerts.TelegramNotificationType
import com.nodeseek.app.domain.repository.SessionRepository
import com.nodeseek.app.domain.repository.SettingsRepository
import com.nodeseek.app.domain.restock.CloudHostHealthState
import com.nodeseek.app.domain.restock.CloudRestockHostSettings
import com.nodeseek.app.domain.restock.RestockRepository
import com.nodeseek.app.domain.ssh.SshConnectionMode
import com.nodeseek.app.domain.ssh.SshServerProfile
import com.nodeseek.app.domain.ssh.SshVaultRepository
import com.nodeseek.app.domain.tgcloud.NoOpTgCloudCoordinator
import com.nodeseek.app.domain.tgcloud.TgCloudCoordinatorContract
import com.nodeseek.app.domain.tgcloud.TgCloudCoordinatorState
import com.nodeseek.app.domain.tgcloud.TgCloudHealthState
import com.nodeseek.app.domain.tgcloud.TgCloudPollingTier
import com.nodeseek.app.domain.tgcloud.tgCloudModuleIdOrNull
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class TelegramNotificationPreset(
    val label: String,
    val types: Set<TelegramNotificationType>,
) {
    DEFAULT_RECOMMENDED(
        label = "推荐默认",
        types = TelegramNotificationType.DEFAULT_ENABLED,
    ),
    CORE_SELECTED(
        label = "核心精选",
        types = TelegramNotificationType.CORE_RECOMMENDED,
    ),
    ALL_ENABLED(
        label = "全部开启",
        types = TelegramNotificationType.entries.toSet(),
    ),
    CLEAR_ALL(
        label = "全部清空",
        types = emptySet(),
    ),
}

enum class TelegramTypeExecutionBadgeTone {
    CLOUD_ACTIVE,
    CLOUD_DEGRADED,
    INDEPENDENT_CLOUD,
    LOCAL_DIRECT,
    LOCAL_ONLY,
}

@Immutable
data class TelegramTypeExecutionBadge(
    val label: String,
    val tone: TelegramTypeExecutionBadgeTone,
)

/**
 * Resolves the crisp micro execution-mode badge displayed on each of the 14
 * [TelegramNotificationType] rows inside `TelegramBotSettingsScreen`.
 */
fun resolveTelegramTypeExecutionBadge(
    type: TelegramNotificationType,
    cloudState: TgCloudCoordinatorState,
    restockCloudSettings: CloudRestockHostSettings = CloudRestockHostSettings(),
    isSeekMailApiKeyConfigured: Boolean = false,
): TelegramTypeExecutionBadge {
    if (type == TelegramNotificationType.RESTOCK_AVAILABLE) {
        val restockHosted = restockCloudSettings.enabled && !restockCloudSettings.hostedServerId.isNullOrBlank()
        return when {
            !restockHosted -> TelegramTypeExecutionBadge(
                label = "本机补货",
                tone = TelegramTypeExecutionBadgeTone.LOCAL_ONLY,
            )

            restockCloudSettings.healthState == CloudHostHealthState.OFFLINE_FALLBACK -> TelegramTypeExecutionBadge(
                label = "补货离线·本机",
                tone = TelegramTypeExecutionBadgeTone.CLOUD_DEGRADED,
            )

            restockCloudSettings.healthState == CloudHostHealthState.DEPLOYING -> TelegramTypeExecutionBadge(
                label = "补货云端部署中",
                tone = TelegramTypeExecutionBadgeTone.INDEPENDENT_CLOUD,
            )

            else -> TelegramTypeExecutionBadge(
                label = "独立补货云端",
                tone = TelegramTypeExecutionBadgeTone.INDEPENDENT_CLOUD,
            )
        }
    }

    if (type == TelegramNotificationType.SSH_BENCHMARK_COMPLETED) {
        return TelegramTypeExecutionBadge(
            label = "手机即时直推",
            tone = TelegramTypeExecutionBadgeTone.LOCAL_DIRECT,
        )
    }

    val moduleId = type.tgCloudModuleIdOrNull()
        ?: return TelegramTypeExecutionBadge(
            label = "仅本机轮询",
            tone = TelegramTypeExecutionBadgeTone.LOCAL_ONLY,
        )

    val effectiveHealth = resolveEffectiveTgCloudHealthState(cloudState)
    val settings = cloudState.settings

    if (effectiveHealth == TgCloudHealthState.UNCONFIGURED) {
        return TelegramTypeExecutionBadge(
            label = "仅本机轮询",
            tone = TelegramTypeExecutionBadgeTone.LOCAL_ONLY,
        )
    }

    if (type == TelegramNotificationType.SEEK_MAIL_OTP && !settings.seekMailCloudOtpEnabled) {
        return TelegramTypeExecutionBadge(
            label = "仅本机轮询",
            tone = TelegramTypeExecutionBadgeTone.LOCAL_ONLY,
        )
    }

    return when (effectiveHealth) {
        TgCloudHealthState.DEPLOYING -> TelegramTypeExecutionBadge(
            label = "云端部署中",
            tone = TelegramTypeExecutionBadgeTone.INDEPENDENT_CLOUD,
        )

        TgCloudHealthState.OFFLINE_FALLBACK -> TelegramTypeExecutionBadge(
            label = "云端暂停·本机兜底",
            tone = TelegramTypeExecutionBadgeTone.CLOUD_DEGRADED,
        )

        TgCloudHealthState.HEALTHY,
        TgCloudHealthState.PARTIAL_DEGRADED,
        -> {
            if (type == TelegramNotificationType.SEEK_MAIL_OTP && !isSeekMailApiKeyConfigured) {
                TelegramTypeExecutionBadge(
                    label = "云端暂停·本机兜底",
                    tone = TelegramTypeExecutionBadgeTone.CLOUD_DEGRADED,
                )
            } else {
                val snapshot = cloudState.moduleSnapshots[moduleId]
                if (snapshot != null && snapshot.status.isDegraded) {
                    TelegramTypeExecutionBadge(
                        label = "云端暂停·本机兜底",
                        tone = TelegramTypeExecutionBadgeTone.CLOUD_DEGRADED,
                    )
                } else {
                    TelegramTypeExecutionBadge(
                        label = "云端 7×24",
                        tone = TelegramTypeExecutionBadgeTone.CLOUD_ACTIVE,
                    )
                }
            }
        }

        TgCloudHealthState.UNCONFIGURED -> TelegramTypeExecutionBadge(
            label = "仅本机轮询",
            tone = TelegramTypeExecutionBadgeTone.LOCAL_ONLY,
        )
    }
}

fun resolveEffectiveTelegramNotificationTypes(
    config: AlertForwardingConfig,
): Set<TelegramNotificationType> {
    return if (config.telegram.useCustomNotificationTypes) {
        config.telegram.selectedNotificationTypes
    } else {
        TelegramNotificationType.entries.filterTo(LinkedHashSet()) { type ->
            type.sampleEvent(0L).category in config.enabledEvents
        }
    }
}

fun normalizeTelegramApiBaseUrl(rawUrl: String): String {
    val trimmed = rawUrl.trim().trimEnd('/')
    return trimmed.ifBlank { TelegramForwardConfig.DEFAULT_API_BASE_URL }
}

private fun formatApiBaseUrlForInput(savedUrl: String): String {
    val normalized = normalizeTelegramApiBaseUrl(savedUrl)
    return if (normalized.equals(TelegramForwardConfig.DEFAULT_API_BASE_URL, ignoreCase = true)) {
        ""
    } else {
        normalized
    }
}

@Immutable
data class TelegramBotUiState(
    val config: AlertForwardingConfig = AlertForwardingConfig(),
    val botTokenInput: String = "",
    val chatIdInput: String = "",
    val apiBaseUrlInput: String = "",
    val messageThreadIdInput: String = "",
    val disableNotification: Boolean = false,
    val botUsername: String = "",
    val botDisplayName: String = "",
    val chatTitle: String = "",
    val isVerifyingBot: Boolean = false,
    val verifiedProfile: TelegramBotProfile? = null,
    val verifyError: String? = null,
    val isDetectingChats: Boolean = false,
    val detectedChats: List<TelegramDetectedChat> = emptyList(),
    val hasAttemptedChatDetection: Boolean = false,
    val detectChatsError: String? = null,
    val isSavingConnection: Boolean = false,
    val connectionValidationError: String? = null,
    val selectedTestType: TelegramNotificationType = TelegramNotificationType.FORUM_REPLY,
    val isSendingTest: Boolean = false,
    val lastTestResult: ChannelDeliveryResult? = null,
    val lastTestType: TelegramNotificationType? = null,
    val deliveryDiagnostics: AlertForwardingDiagnostics = AlertForwardingDiagnostics(),
    val cloudState: TgCloudCoordinatorState = TgCloudCoordinatorState(),
    val availableSshServers: List<SshServerProfile> = emptyList(),
    val restockCloudSettings: CloudRestockHostSettings = CloudRestockHostSettings(),
    val isSeekMailApiKeyConfigured: Boolean = false,
    val currentSessionUid: Long? = null,
    val currentSessionUsername: String = "",
) {
    val telegramConfig: TelegramForwardConfig
        get() = config.telegram

    val isEffectivelyEnabled: Boolean
        get() = config.enabled && config.telegram.enabled

    val isConfigured: Boolean
        get() = config.telegram.botToken.isNotBlank() && config.telegram.chatId.isNotBlank()

    val effectiveBotUsername: String
        get() = (
            verifiedProfile?.username?.takeIf { it.isNotBlank() }
                ?: botUsername.takeIf { it.isNotBlank() }
                ?: config.telegram.botUsername
            ).removePrefix("@").trim()

    val startBotDeepLinkUrl: String?
        get() = effectiveBotUsername.takeIf { it.isNotBlank() }?.let { "https://t.me/$it?start=anode" }

    val effectiveSelectedTypes: Set<TelegramNotificationType>
        get() = resolveEffectiveTelegramNotificationTypes(config)

    val statusBadgeText: String
        get() = when {
            isEffectivelyEnabled -> {
                val user = effectiveBotUsername
                if (user.isNotBlank()) "已启用 · @$user" else "已启用"
            }
            isConfigured -> "已配置未开启"
            else -> "待接入"
        }

    val hasAdvancedOptionsConfigured: Boolean
        get() = disableNotification ||
            messageThreadIdInput.isNotBlank() ||
            apiBaseUrlInput.isNotBlank()

    val hasUnsavedConnectionChanges: Boolean
        get() {
            val saved = config.telegram
            val draftApi = normalizeTelegramApiBaseUrl(apiBaseUrlInput)
            val savedApi = normalizeTelegramApiBaseUrl(saved.apiBaseUrl)
            val draftThread = messageThreadIdInput.trim()
            val savedThread = saved.messageThreadId?.takeIf { it > 0L }?.toString().orEmpty()
            return botTokenInput.trim() != saved.botToken.trim() ||
                chatIdInput.trim() != saved.chatId.trim() ||
                draftApi != savedApi ||
                draftThread != savedThread ||
                disableNotification != saved.disableNotification ||
                botUsername.trim().removePrefix("@") != saved.botUsername.trim().removePrefix("@") ||
                chatTitle.trim() != saved.chatTitle.trim()
        }

    val cloudStatusCardModel: TgCloudStatusCardUiModel
        get() = buildTgCloudStatusCardUiModel(
            cloudState = cloudState,
            servers = availableSshServers,
            restockCloudSettings = restockCloudSettings,
            isRestockTypeSelected = TelegramNotificationType.RESTOCK_AVAILABLE in effectiveSelectedTypes,
            isTelegramBotConfigured = isConfigured,
        )

    val deliveryDiagnosticsCardModel: AlertDeliveryDiagnosticsUiModel
        get() = buildAlertDeliveryDiagnosticsUiModel(
            config = config,
            diagnostics = deliveryDiagnostics,
            isTelegramReadyForTest = botTokenInput.isNotBlank() && chatIdInput.isNotBlank(),
            isRetesting = isSendingTest,
        )

    fun executionBadgeFor(type: TelegramNotificationType): TelegramTypeExecutionBadge =
        resolveTelegramTypeExecutionBadge(
            type = type,
            cloudState = cloudState,
            restockCloudSettings = restockCloudSettings,
            isSeekMailApiKeyConfigured = isSeekMailApiKeyConfigured,
        )
}

private data class ValidatedConnectionInput(
    val botToken: String,
    val chatId: String,
    val apiBaseUrl: String,
    val messageThreadId: Long?,
    val disableNotification: Boolean,
    val botUsername: String,
    val chatTitle: String,
)

private data class TgCloudWizardDraft(
    val selectedServerId: String? = null,
    val isProbingServer: Boolean = false,
    val envProbesByServerId: Map<String, TgCloudEnvProbeUiModel> = emptyMap(),
    val pollingTier: TgCloudPollingTier = TgCloudPollingTier.STANDARD,
    val seekMailCloudOtpEnabled: Boolean = false,
    val interactiveStatusCommandEnabled: Boolean = true,
    val useManualCookieOverride: Boolean = false,
    val manualCookieInput: String = "",
    val manualUserAgentInput: String = "",
    val outboundProxyInput: String = "",
    val hasCredentialUploadConsent: Boolean = false,
    val isSendingRemoteTestPushLocal: Boolean = false,
    val remoteTestPushFeedback: String? = null,
    val remoteTestPushSuccess: Boolean? = null,
    val isSubmittingDeployLocal: Boolean = false,
    val isMigratingLocal: Boolean = false,
    val isUninstallingLocal: Boolean = false,
    val forceLocalUnbindServerId: String? = null,
    val operationError: String? = null,
)

class TelegramBotViewModel(
    private val alertForwarder: AlertForwarder,
    private val tgCloudCoordinator: TgCloudCoordinatorContract = NoOpTgCloudCoordinator,
    private val sshVaultRepository: SshVaultRepository? = null,
    private val sessionRepository: SessionRepository? = null,
    private val settingsRepository: SettingsRepository? = null,
    private val restockRepository: RestockRepository? = null,
    private val clockMillis: () -> Long = System::currentTimeMillis,
) : ViewModel() {

    private var lastSyncedTelegram: TelegramForwardConfig = alertForwarder.configFlow.value.telegram
    private var verifiedTokenSnapshot: String? = null

    private val _uiState = MutableStateFlow(
        createInitialState(
            config = alertForwarder.configFlow.value,
            deliveryDiagnostics = alertForwarder.diagnosticsFlow.value,
            cloudState = tgCloudCoordinator.stateFlow.value,
            servers = sshVaultRepository?.serversFlow?.value.orEmpty(),
            restockCloudSettings = restockRepository?.settingsFlow?.value?.cloudHost ?: CloudRestockHostSettings(),
            isSeekMailApiKeyConfigured = settingsRepository?.settings?.value?.seekMailApiKey?.isNotBlank() == true,
            currentSessionUid = sessionRepository?.sessionState?.value?.uid,
            currentSessionUsername = sessionRepository?.sessionState?.value?.username.orEmpty(),
        ),
    )
    val uiState: StateFlow<TelegramBotUiState> = _uiState.asStateFlow()

    private val _isCloudWizardOpen = MutableStateFlow(false)
    val isCloudWizardOpen: StateFlow<Boolean> = _isCloudWizardOpen.asStateFlow()

    private val _cloudWizardDraft = MutableStateFlow(TgCloudWizardDraft())
    private val probeGeneration = AtomicLong(0L)
    private var activeProbeJob: Job? = null

    val cloudWizardUiState: StateFlow<TgCloudWizardUiState> = combine(
        _uiState,
        _cloudWizardDraft,
    ) { ui, draft ->
        buildCloudWizardUiState(ui = ui, draft = draft)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = buildCloudWizardUiState(ui = _uiState.value, draft = _cloudWizardDraft.value),
    )

    private val _events = Channel<String>(Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    init {
        viewModelScope.launch {
            runCatching { alertForwarder.ensureLoaded() }
        }
        viewModelScope.launch {
            alertForwarder.configFlow.collect { latestConfig ->
                syncConfigFromStore(latestConfig)
            }
        }
        viewModelScope.launch {
            alertForwarder.diagnosticsFlow.collect { latestDiagnostics ->
                _uiState.update { it.copy(deliveryDiagnostics = latestDiagnostics) }
            }
        }
        viewModelScope.launch {
            tgCloudCoordinator.stateFlow.collect { latestCloudState ->
                _uiState.update { it.copy(cloudState = latestCloudState) }
            }
        }
        sshVaultRepository?.let { vault ->
            viewModelScope.launch {
                runCatching { vault.ensureLoaded() }
            }
            viewModelScope.launch {
                vault.serversFlow.collect { servers ->
                    _uiState.update { it.copy(availableSshServers = servers) }
                }
            }
        }
        sessionRepository?.let { repo ->
            viewModelScope.launch {
                repo.sessionState.collect { session ->
                    _uiState.update {
                        it.copy(
                            currentSessionUid = session?.uid,
                            currentSessionUsername = session?.username.orEmpty(),
                        )
                    }
                }
            }
        }
        settingsRepository?.let { repo ->
            viewModelScope.launch {
                repo.settings.collect { settings ->
                    _uiState.update {
                        it.copy(isSeekMailApiKeyConfigured = settings.seekMailApiKey.isNotBlank())
                    }
                }
            }
        }
        restockRepository?.let { repo ->
            viewModelScope.launch {
                repo.settingsFlow.collect { settings ->
                    _uiState.update { it.copy(restockCloudSettings = settings.cloudHost) }
                }
            }
        }
    }

    fun onBotTokenChange(value: String) {
        val trimmed = value.trim()
        _uiState.update { state ->
            val tokenChangedSinceVerify = verifiedTokenSnapshot != null && verifiedTokenSnapshot != trimmed
            if (tokenChangedSinceVerify) {
                verifiedTokenSnapshot = null
            }
            state.copy(
                botTokenInput = value,
                verifiedProfile = if (tokenChangedSinceVerify) null else state.verifiedProfile,
                botDisplayName = if (tokenChangedSinceVerify) "" else state.botDisplayName,
                botUsername = if (tokenChangedSinceVerify) "" else state.botUsername,
                verifyError = null,
                detectChatsError = null,
                connectionValidationError = null,
            )
        }
    }

    fun onChatIdChange(value: String) {
        _uiState.update { state ->
            val trimmed = value.trim()
            val shouldClearTitle = state.chatTitle.isNotBlank() && trimmed != state.chatIdInput.trim()
            state.copy(
                chatIdInput = value,
                chatTitle = if (shouldClearTitle) "" else state.chatTitle,
                connectionValidationError = null,
            )
        }
    }

    fun onApiBaseUrlChange(value: String) {
        _uiState.update {
            it.copy(
                apiBaseUrlInput = value,
                verifyError = null,
                detectChatsError = null,
                connectionValidationError = null,
            )
        }
    }

    fun onMessageThreadIdChange(value: String) {
        _uiState.update {
            it.copy(
                messageThreadIdInput = value,
                connectionValidationError = null,
            )
        }
    }

    fun onDisableNotificationChange(enabled: Boolean) {
        _uiState.update { it.copy(disableNotification = enabled) }
    }

    fun selectTestNotificationType(type: TelegramNotificationType) {
        _uiState.update { it.copy(selectedTestType = type) }
    }

    fun verifyBotToken() {
        val current = _uiState.value
        if (current.isVerifyingBot) return

        val (token, apiBaseUrl, error) = validateTokenAndApiBaseUrl(
            rawToken = current.botTokenInput,
            rawApiBaseUrl = current.apiBaseUrlInput,
        )
        if (error != null) {
            _uiState.update { it.copy(verifyError = error, verifiedProfile = null) }
            return
        }

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isVerifyingBot = true,
                    verifyError = null,
                )
            }
            val result = try {
                alertForwarder.verifyTelegramBot(
                    botToken = token,
                    apiBaseUrl = apiBaseUrl,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }

            result
                .onSuccess { profile ->
                    verifiedTokenSnapshot = token
                    val cleanUsername = profile.username.removePrefix("@").trim()
                    _uiState.update { state ->
                        state.copy(
                            isVerifyingBot = false,
                            verifiedProfile = profile,
                            botUsername = cleanUsername,
                            botDisplayName = profile.displayName,
                            verifyError = null,
                        )
                    }
                    val label = if (cleanUsername.isNotBlank()) {
                        "@$cleanUsername (${profile.displayName})"
                    } else {
                        profile.displayName
                    }
                    _events.trySend("Token 验证成功：$label")
                }
                .onFailure { failure ->
                    val message = failure.message?.takeIf { it.isNotBlank() }
                        ?: "验证 Bot Token 失败，请检查 Token、网络或反代地址"
                    _uiState.update {
                        it.copy(
                            isVerifyingBot = false,
                            verifiedProfile = null,
                            verifyError = message,
                        )
                    }
                }
        }
    }

    fun detectChats() {
        val current = _uiState.value
        if (current.isDetectingChats) return

        val (token, apiBaseUrl, error) = validateTokenAndApiBaseUrl(
            rawToken = current.botTokenInput,
            rawApiBaseUrl = current.apiBaseUrlInput,
        )
        if (error != null) {
            _uiState.update { it.copy(detectChatsError = error) }
            return
        }

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isDetectingChats = true,
                    detectChatsError = null,
                )
            }
            val result = try {
                alertForwarder.detectTelegramChats(
                    botToken = token,
                    apiBaseUrl = apiBaseUrl,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }

            result
                .onSuccess { chats ->
                    _uiState.update {
                        it.copy(
                            isDetectingChats = false,
                            detectedChats = chats,
                            hasAttemptedChatDetection = true,
                            detectChatsError = null,
                        )
                    }
                    if (chats.isEmpty()) {
                        _events.trySend("暂未获取到会话，请先向 Bot 发送 /start 或将其加入群组后重试")
                    } else {
                        _events.trySend("已发现 ${chats.size} 个可用会话，点击卡片即可一键填入")
                    }
                }
                .onFailure { failure ->
                    val message = failure.message?.takeIf { it.isNotBlank() }
                        ?: "获取会话列表失败，请检查 Token、网络或反代地址"
                    _uiState.update {
                        it.copy(
                            isDetectingChats = false,
                            hasAttemptedChatDetection = true,
                            detectChatsError = message,
                        )
                    }
                }
        }
    }

    fun selectDetectedChat(chat: TelegramDetectedChat) {
        val threadText = chat.messageThreadId?.takeIf { it > 0L }?.toString().orEmpty()
        _uiState.update { state ->
            state.copy(
                chatIdInput = chat.chatId,
                chatTitle = chat.title,
                messageThreadIdInput = threadText,
                connectionValidationError = null,
            )
        }
        val threadHint = chat.messageThreadId?.takeIf { it > 0L }?.let { " · 话题 #$it" }.orEmpty()
        _events.trySend("已填入目标会话：${chat.title} (${chat.chatId}$threadHint)")
    }

    fun setTelegramEnabled(enabled: Boolean) {
        if (!enabled) {
            viewModelScope.launch {
                alertForwarder.updateConfig { current ->
                    current.copy(
                        telegram = current.telegram.copy(enabled = false),
                    )
                }
                _uiState.update { it.copy(connectionValidationError = null) }
                _events.trySend("已关闭 Telegram Bot 通知推送")
            }
            return
        }

        val validated = validateFullConnection(_uiState.value)
        if (validated.error != null || validated.value == null) {
            val err = validated.error ?: "请先填写有效的 Bot Token 与 Chat ID"
            _uiState.update { it.copy(connectionValidationError = err) }
            _events.trySend(err)
            return
        }

        val input = validated.value
        viewModelScope.launch {
            _uiState.update { it.copy(isSavingConnection = true, connectionValidationError = null) }
            try {
                alertForwarder.updateConfig { current ->
                    val selectedTypes = resolveEffectiveTelegramNotificationTypes(current)
                    val updatedTelegram = current.telegram.copy(
                        enabled = true,
                        botToken = input.botToken,
                        chatId = input.chatId,
                        disableNotification = input.disableNotification,
                        apiBaseUrl = input.apiBaseUrl,
                        messageThreadId = input.messageThreadId,
                        botUsername = input.botUsername,
                        chatTitle = input.chatTitle,
                        useCustomNotificationTypes = true,
                        selectedNotificationTypes = selectedTypes,
                    )
                    current.copy(
                        enabled = true,
                        telegram = updatedTelegram,
                    )
                }
                _uiState.update { state ->
                    state.copy(
                        botTokenInput = input.botToken,
                        chatIdInput = input.chatId,
                        apiBaseUrlInput = formatApiBaseUrlForInput(input.apiBaseUrl),
                        messageThreadIdInput = input.messageThreadId?.toString().orEmpty(),
                        disableNotification = input.disableNotification,
                        botUsername = input.botUsername,
                        chatTitle = input.chatTitle,
                    )
                }
                _events.trySend("已启用 Telegram Bot 通知推送")
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val msg = t.message?.takeIf { it.isNotBlank() } ?: "启用失败，请稍后重试"
                _uiState.update { it.copy(connectionValidationError = msg) }
                _events.trySend(msg)
            } finally {
                _uiState.update { it.copy(isSavingConnection = false) }
            }
        }
    }

    fun saveConnectionConfig() {
        val current = _uiState.value
        if (current.isSavingConnection) return

        val validated = validateFullConnection(current)
        if (validated.error != null || validated.value == null) {
            val err = validated.error ?: "请检查 Telegram 连接配置"
            _uiState.update { it.copy(connectionValidationError = err) }
            return
        }

        val input = validated.value
        viewModelScope.launch {
            _uiState.update { it.copy(isSavingConnection = true, connectionValidationError = null) }
            try {
                var savedEnabled = false
                alertForwarder.updateConfig { existing ->
                    val selectedTypes = resolveEffectiveTelegramNotificationTypes(existing)
                    val keepTelegramEnabled = existing.telegram.enabled
                    savedEnabled = existing.enabled && keepTelegramEnabled
                    val updatedTelegram = existing.telegram.copy(
                        enabled = keepTelegramEnabled,
                        botToken = input.botToken,
                        chatId = input.chatId,
                        disableNotification = input.disableNotification,
                        apiBaseUrl = input.apiBaseUrl,
                        messageThreadId = input.messageThreadId,
                        botUsername = input.botUsername,
                        chatTitle = input.chatTitle,
                        useCustomNotificationTypes = true,
                        selectedNotificationTypes = selectedTypes,
                    )
                    existing.copy(telegram = updatedTelegram)
                }
                _uiState.update { state ->
                    state.copy(
                        botTokenInput = input.botToken,
                        chatIdInput = input.chatId,
                        apiBaseUrlInput = formatApiBaseUrlForInput(input.apiBaseUrl),
                        messageThreadIdInput = input.messageThreadId?.toString().orEmpty(),
                        disableNotification = input.disableNotification,
                        botUsername = input.botUsername,
                        chatTitle = input.chatTitle,
                    )
                }
                val suffix = if (savedEnabled) "" else "（可在顶部开关启用推送）"
                _events.trySend("已保存 Telegram 连接配置$suffix")
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val msg = t.message?.takeIf { it.isNotBlank() } ?: "保存配置失败"
                _uiState.update { it.copy(connectionValidationError = msg) }
                _events.trySend(msg)
            } finally {
                _uiState.update { it.copy(isSavingConnection = false) }
            }
        }
    }

    fun sendTestNotification(
        sampleType: TelegramNotificationType = _uiState.value.selectedTestType,
    ) {
        val current = _uiState.value
        if (current.isSendingTest) return

        val validated = validateFullConnection(current)
        if (validated.error != null || validated.value == null) {
            val err = validated.error ?: "请先填写有效的 Bot Token 与 Chat ID 再发送测试通知"
            _uiState.update { it.copy(connectionValidationError = err) }
            _events.trySend(err)
            return
        }

        val input = validated.value
        val previewConfig = current.config.telegram.copy(
            enabled = true,
            botToken = input.botToken,
            chatId = input.chatId,
            disableNotification = input.disableNotification,
            apiBaseUrl = input.apiBaseUrl,
            messageThreadId = input.messageThreadId,
            botUsername = input.botUsername,
            chatTitle = input.chatTitle,
        )

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isSendingTest = true,
                    connectionValidationError = null,
                    lastTestResult = null,
                    lastTestType = sampleType,
                )
            }
            val result = try {
                alertForwarder.sendTelegramTestNotification(
                    telegramConfig = previewConfig,
                    sampleType = sampleType,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                ChannelDeliveryResult(
                    channelName = "Telegram Bot",
                    success = false,
                    errorMessage = t.message?.takeIf { it.isNotBlank() } ?: "发送测试通知失败",
                )
            }

            _uiState.update {
                it.copy(
                    isSendingTest = false,
                    lastTestResult = result,
                    lastTestType = sampleType,
                )
            }
            if (result.success) {
                _events.trySend("测试通知「${sampleType.displayName}」发送成功")
            } else {
                _events.trySend("测试发送失败：${result.errorMessage ?: "请检查配置与网络"}")
            }
        }
    }

    fun clearDeliveryDiagnostics(channel: AlertForwardingChannel? = null) {
        viewModelScope.launch {
            try {
                alertForwarder.clearDeliveryDiagnostics(channel)
                _events.trySend("已清除推送异常诊断记录")
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val msg = t.message?.takeIf { it.isNotBlank() } ?: "清除诊断记录失败"
                _events.trySend(msg)
            }
        }
    }

    /**
     * One-tap verification invoked from the top delivery diagnostics strip:
     * re-tests Bark/Webhook channels via [AlertForwarder.sendTestAlert] when non-Telegram
     * channels are actively failing, otherwise runs the Telegram test notification flow.
     */
    fun retestDeliveryFromDiagnostics() {
        val current = _uiState.value
        if (current.isSendingTest) return
        val diag = current.deliveryDiagnostics
        val hasNonTelegramFailure = diag.bark.hasActiveFailure || diag.webhook.hasActiveFailure
        val hasEnabledNonTelegram = current.config.bark.enabled || current.config.webhook.enabled
        val telegramDraftReady = current.botTokenInput.isNotBlank() && current.chatIdInput.isNotBlank()

        if ((hasNonTelegramFailure && hasEnabledNonTelegram) || (!telegramDraftReady && hasEnabledNonTelegram)) {
            viewModelScope.launch {
                _uiState.update { it.copy(isSendingTest = true) }
                try {
                    val results = alertForwarder.sendTestAlert()
                    when {
                        results.isEmpty() -> _events.trySend("当前无已启用的外部转发通道")
                        results.all { it.success } -> _events.trySend("外部转发通道测试重验成功")
                        else -> {
                            val failed = results.filter { !it.success }
                            val detail = failed.joinToString("；") { ch ->
                                "${ch.channelName}: ${ch.errorMessage ?: "发送失败"}"
                            }
                            _events.trySend("部分通道测试失败：$detail")
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    _events.trySend(t.message?.takeIf { it.isNotBlank() } ?: "测试重验失败")
                } finally {
                    _uiState.update { it.copy(isSendingTest = false) }
                }
            }
            return
        }
        sendTestNotification()
    }

    fun toggleNotificationType(type: TelegramNotificationType) {
        viewModelScope.launch {
            alertForwarder.updateConfig { current ->
                val activeTypes = resolveEffectiveTelegramNotificationTypes(current)
                val updatedTypes = if (type in activeTypes) {
                    activeTypes - type
                } else {
                    activeTypes + type
                }
                current.copy(
                    telegram = current.telegram.copy(
                        useCustomNotificationTypes = true,
                        selectedNotificationTypes = updatedTypes,
                    ),
                )
            }
        }
    }

    fun setGroupNotificationSelected(
        group: TelegramNotificationGroup,
        selectAll: Boolean,
    ) {
        val groupTypes = TelegramNotificationType.entries.filter { it.group == group }
        viewModelScope.launch {
            alertForwarder.updateConfig { current ->
                val activeTypes = resolveEffectiveTelegramNotificationTypes(current)
                val updatedTypes = if (selectAll) {
                    activeTypes + groupTypes
                } else {
                    activeTypes - groupTypes.toSet()
                }
                current.copy(
                    telegram = current.telegram.copy(
                        useCustomNotificationTypes = true,
                        selectedNotificationTypes = updatedTypes,
                    ),
                )
            }
        }
    }

    fun applyNotificationPreset(preset: TelegramNotificationPreset) {
        viewModelScope.launch {
            alertForwarder.updateConfig { current ->
                current.copy(
                    telegram = current.telegram.copy(
                        useCustomNotificationTypes = true,
                        selectedNotificationTypes = preset.types,
                    ),
                )
            }
            _events.trySend(
                "已应用「${preset.label}」（${preset.types.size}/${TelegramNotificationType.entries.size} 类通知）",
            )
        }
    }

    // ── 24/7 VPS Telegram Cloud Monitor Actions ──

    fun openCloudWizard() {
        val ui = _uiState.value
        val cloud = ui.cloudState
        val settings = cloud.settings
        val secrets = cloud.secrets
        val servers = ui.availableSshServers
        val initialServerId = settings.hostedServerId
            ?.takeIf { id -> servers.any { it.id == id } }
            ?: servers.firstOrNull { it.canRemoteExecute }?.id
            ?: servers.firstOrNull()?.id

        val seededProbes = buildMap {
            putAll(_cloudWizardDraft.value.envProbesByServerId)
            val hostedId = settings.hostedServerId
            val lastProbe = cloud.lastEnvProbe
            if (!hostedId.isNullOrBlank() && lastProbe != null && hostedId !in this) {
                put(hostedId, lastProbe.toUiModel(probedAtEpochMillis = clockMillis()))
            }
        }

        _cloudWizardDraft.value = TgCloudWizardDraft(
            selectedServerId = initialServerId,
            envProbesByServerId = seededProbes,
            pollingTier = settings.pollingTier,
            seekMailCloudOtpEnabled = settings.seekMailCloudOtpEnabled,
            interactiveStatusCommandEnabled = settings.interactiveStatusCommandEnabled,
            useManualCookieOverride = settings.useManualCookieOverride,
            manualCookieInput = secrets.manualCookieHeader,
            manualUserAgentInput = secrets.manualUserAgent,
            outboundProxyInput = secrets.outboundProxyUrl,
            hasCredentialUploadConsent = settings.credentialUploadConsented ||
                (settings.enabled && !settings.hostedServerId.isNullOrBlank()),
        )
        _isCloudWizardOpen.value = true

        sshVaultRepository?.let { vault ->
            viewModelScope.launch {
                runCatching { vault.ensureLoaded() }
            }
        }
    }

    fun dismissCloudWizard() {
        activeProbeJob?.cancel()
        activeProbeJob = null
        _cloudWizardDraft.update {
            it.copy(
                isProbingServer = false,
                forceLocalUnbindServerId = null,
            )
        }
        _isCloudWizardOpen.value = false
    }

    fun selectCloudServer(serverId: String) {
        val changed = _cloudWizardDraft.value.selectedServerId != serverId
        if (changed) {
            probeGeneration.incrementAndGet()
            activeProbeJob?.cancel()
            activeProbeJob = null
        }
        _cloudWizardDraft.update {
            it.copy(
                selectedServerId = serverId,
                isProbingServer = if (changed) false else it.isProbingServer,
                remoteTestPushFeedback = null,
                remoteTestPushSuccess = null,
                operationError = null,
            )
        }
    }

    fun switchCloudServerConnectionMode(
        serverId: String,
        mode: SshConnectionMode,
        reprobeIfSelected: Boolean = true,
    ) {
        val vault = sshVaultRepository ?: return
        viewModelScope.launch {
            runCatching {
                vault.updateServerConnectionMode(serverId = serverId, mode = mode)
            }.onSuccess {
                _cloudWizardDraft.update { draft ->
                    draft.copy(
                        envProbesByServerId = draft.envProbesByServerId - serverId,
                        operationError = null,
                    )
                }
                _events.trySend("已将连接方式切换为「${mode.label}」")
                if (reprobeIfSelected && currentCloudWizardUiStateSnapshot().selectedServerId == serverId) {
                    probeSelectedCloudServer()
                }
            }.onFailure { err ->
                val detail = err.message?.takeIf { it.isNotBlank() } ?: "切换连接方式失败"
                _cloudWizardDraft.update { it.copy(operationError = detail) }
            }
        }
    }

    fun probeSelectedCloudServer() {
        val state = currentCloudWizardUiStateSnapshot()
        val server = state.selectedServer
        if (server == null) {
            _cloudWizardDraft.update { it.copy(operationError = TgCloudDeployBlockingIssue.MISSING_SSH_HOST.message) }
            return
        }
        if (!server.canRemoteExecute) {
            _cloudWizardDraft.update {
                it.copy(operationError = TgCloudDeployBlockingIssue.SELECTED_HOST_MISSING_CREDENTIALS.message)
            }
            return
        }

        val serverId = server.id
        val generation = probeGeneration.incrementAndGet()
        activeProbeJob?.cancel()
        activeProbeJob = viewModelScope.launch {
            _cloudWizardDraft.update {
                it.copy(
                    isProbingServer = true,
                    operationError = null,
                )
            }
            try {
                val result = try {
                    tgCloudCoordinator.probeEnvironment(serverId)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Result.failure(t)
                }

                if (probeGeneration.get() != generation) return@launch

                result.fold(
                    onSuccess = { probe ->
                        val uiProbe = probe.toUiModel(probedAtEpochMillis = clockMillis())
                        _cloudWizardDraft.update { draft ->
                            draft.copy(
                                envProbesByServerId = draft.envProbesByServerId + (serverId to uiProbe),
                            )
                        }
                        if (uiProbe.isPython38OrNewer && uiProbe.hasSupportedKeepAlive) {
                            _events.trySend("环境检测通过：${uiProbe.pythonVersion.ifBlank { "Python 3" }} · ${uiProbe.resolvedKeepAliveDisplay}")
                        } else {
                            _events.trySend("环境检测完成，请留意不满足条件的检查项")
                        }
                    },
                    onFailure = { error ->
                        val detail = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "无法连接到目标主机，请检查网络或凭据"
                        val failedProbe = TgCloudEnvProbeUiModel(
                            probedAtEpochMillis = clockMillis(),
                            probeError = detail,
                        )
                        _cloudWizardDraft.update { draft ->
                            draft.copy(
                                envProbesByServerId = draft.envProbesByServerId + (serverId to failedProbe),
                            )
                        }
                    },
                )
            } finally {
                if (probeGeneration.get() == generation) {
                    _cloudWizardDraft.update { it.copy(isProbingServer = false) }
                }
            }
        }
    }

    fun selectCloudPollingTier(tier: TgCloudPollingTier) {
        _cloudWizardDraft.update {
            it.copy(
                pollingTier = tier,
                operationError = null,
            )
        }
    }

    fun setCloudSeekMailOtpEnabled(enabled: Boolean) {
        _cloudWizardDraft.update {
            it.copy(
                seekMailCloudOtpEnabled = enabled,
                operationError = null,
            )
        }
    }

    fun setCloudInteractiveStatusEnabled(enabled: Boolean) {
        _cloudWizardDraft.update {
            it.copy(
                interactiveStatusCommandEnabled = enabled,
                operationError = null,
            )
        }
    }

    fun setCloudUseManualCookieOverride(enabled: Boolean) {
        _cloudWizardDraft.update {
            it.copy(
                useManualCookieOverride = enabled,
                operationError = null,
            )
        }
    }

    fun onCloudManualCookieChange(value: String) {
        _cloudWizardDraft.update {
            it.copy(
                manualCookieInput = value,
                operationError = null,
            )
        }
    }

    fun onCloudManualUserAgentChange(value: String) {
        _cloudWizardDraft.update {
            it.copy(
                manualUserAgentInput = value,
                operationError = null,
            )
        }
    }

    fun onCloudOutboundProxyChange(value: String) {
        _cloudWizardDraft.update {
            it.copy(
                outboundProxyInput = value,
                remoteTestPushFeedback = null,
                remoteTestPushSuccess = null,
                operationError = null,
            )
        }
    }

    fun setCloudCredentialUploadConsent(consented: Boolean) {
        _cloudWizardDraft.update {
            it.copy(
                hasCredentialUploadConsent = consented,
                operationError = null,
            )
        }
    }

    fun sendCloudRemoteTestPush() {
        val state = currentCloudWizardUiStateSnapshot()
        if (state.isSendingRemoteTestPush) return

        val server = state.selectedServer
        if (server == null || !server.canRemoteExecute) {
            _cloudWizardDraft.update {
                it.copy(
                    remoteTestPushSuccess = false,
                    remoteTestPushFeedback = "请先选择一台具备 SSH 或探针终端权限的 VPS",
                )
            }
            return
        }
        if (!state.isTelegramBotConfigured) {
            _cloudWizardDraft.update {
                it.copy(
                    remoteTestPushSuccess = false,
                    remoteTestPushFeedback = TgCloudDeployBlockingIssue.MISSING_TELEGRAM_BOT_CONFIG.message,
                )
            }
            return
        }
        val proxyTrimmed = state.outboundProxyInput.trim()
        if (proxyTrimmed.isNotEmpty() && !isValidOutboundProxyUrl(proxyTrimmed)) {
            _cloudWizardDraft.update {
                it.copy(
                    remoteTestPushSuccess = false,
                    remoteTestPushFeedback = TgCloudDeployBlockingIssue.INVALID_OUTBOUND_PROXY.message,
                )
            }
            return
        }

        viewModelScope.launch {
            _cloudWizardDraft.update {
                it.copy(
                    isSendingRemoteTestPushLocal = true,
                    remoteTestPushFeedback = null,
                    remoteTestPushSuccess = null,
                    operationError = null,
                )
            }
            try {
                val result = try {
                    // Never persist an untested draft outboundProxyUrl before remote test push;
                    // pass it strictly as a transient override so broken proxies never pollute the
                    // live daemon via debounced auto-sync.
                    tgCloudCoordinator.sendRemoteTestPush(
                        serverId = server.id,
                        outboundProxyUrlOverride = proxyTrimmed,
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Result.failure(t)
                }
                result.fold(
                    onSuccess = {
                        val msg = "云端直推测试发送成功，请在 Telegram 会话中查收"
                        _cloudWizardDraft.update {
                            it.copy(
                                remoteTestPushSuccess = true,
                                remoteTestPushFeedback = msg,
                            )
                        }
                        _events.trySend(msg)
                    },
                    onFailure = { error ->
                        val detail = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "云端直推测试失败"
                        _cloudWizardDraft.update {
                            it.copy(
                                remoteTestPushSuccess = false,
                                remoteTestPushFeedback = detail,
                            )
                        }
                        _events.trySend("云端直推测试失败：$detail")
                    },
                )
            } finally {
                _cloudWizardDraft.update { it.copy(isSendingRemoteTestPushLocal = false) }
            }
        }
    }

    fun confirmDeployOrSyncCloudHost() {
        val state = currentCloudWizardUiStateSnapshot()
        if (state.isBusy) return

        val readiness = validateTgCloudWizardReadiness(state)
        if (!readiness.isReady) {
            _cloudWizardDraft.update {
                it.copy(operationError = readiness.primaryBlockingMessage ?: "请先补全 7×24 云端托管必填项")
            }
            return
        }
        val serverId = state.selectedServerId ?: return

        viewModelScope.launch {
            _cloudWizardDraft.update {
                it.copy(
                    isSubmittingDeployLocal = true,
                    operationError = null,
                )
            }
            try {
                val result = try {
                    tgCloudCoordinator.updateSecrets { existing ->
                        existing.copy(
                            manualCookieHeader = state.manualCookieInput.trim(),
                            manualUserAgent = state.manualUserAgentInput.trim(),
                            outboundProxyUrl = state.outboundProxyInput.trim(),
                        )
                    }
                    tgCloudCoordinator.deployAndEnable(
                        serverId = serverId,
                        pollingTier = state.pollingTier,
                        useManualCookieOverride = state.useManualCookieOverride,
                        seekMailCloudOtpEnabled = state.seekMailCloudOtpEnabled,
                        interactiveStatusCommandEnabled = state.interactiveStatusCommandEnabled,
                        credentialUploadConsented = state.hasCredentialUploadConsent,
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Result.failure(t)
                }

                result.fold(
                    onSuccess = { probe ->
                        val uiProbe = probe.toUiModel(probedAtEpochMillis = clockMillis())
                        _cloudWizardDraft.update { draft ->
                            draft.copy(
                                envProbesByServerId = draft.envProbesByServerId + (serverId to uiProbe),
                                forceLocalUnbindServerId = null,
                                operationError = null,
                            )
                        }
                        _isCloudWizardOpen.value = false
                        val warning = probe.warningSummary?.trim()?.takeIf { it.isNotEmpty() }
                        _events.trySend(
                            warning ?: if (state.isAlreadyHosted) {
                                "已保存并热同步 VPS 7×24 云端守护配置"
                            } else {
                                "已部署并启用 VPS 7×24 Telegram 云端守护"
                            },
                        )
                    },
                    onFailure = { error ->
                        val detail = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "远端部署或同步失败"
                        _cloudWizardDraft.update { it.copy(operationError = detail) }
                        _events.trySend("云端部署失败：$detail")
                    },
                )
            } finally {
                _cloudWizardDraft.update { it.copy(isSubmittingDeployLocal = false) }
            }
        }
    }

    fun syncCloudNow() {
        val currentCloud = _uiState.value.cloudState
        if (currentCloud.isSyncing || currentCloud.isDeploying) return
        viewModelScope.launch {
            val result = try {
                tgCloudCoordinator.syncNow()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
            result.fold(
                onSuccess = {
                    _events.trySend("已将最新订阅规则与主站会话同步至云端守护")
                },
                onFailure = { error ->
                    val detail = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "立即同步失败"
                    _events.trySend("同步失败：$detail")
                },
            )
        }
    }

    fun checkCloudHealthNow(force: Boolean = true) {
        val currentCloud = _uiState.value.cloudState
        if (currentCloud.isCheckingHealth || currentCloud.isDeploying) return
        viewModelScope.launch {
            val result = try {
                tgCloudCoordinator.checkHealthNow(force = force)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
            result.fold(
                onSuccess = { health ->
                    when {
                        health.isHealthy -> _events.trySend("云端守护健康检查通过，进程运行正常")
                        health.reachable -> _events.trySend(
                            health.errorSummary?.takeIf { it.isNotBlank() } ?: "目标主机可达，但守护进程未运行",
                        )
                        else -> _events.trySend(
                            health.errorSummary?.takeIf { it.isNotBlank() } ?: "目标主机暂时不可达，已保持本机兜底",
                        )
                    }
                },
                onFailure = { error ->
                    val detail = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "健康检查失败"
                    _events.trySend("健康检查失败：$detail")
                },
            )
        }
    }

    fun migrateCloudHost(targetServerId: String) {
        val state = currentCloudWizardUiStateSnapshot()
        if (state.isBusy) return
        viewModelScope.launch {
            _cloudWizardDraft.update {
                it.copy(
                    isMigratingLocal = true,
                    operationError = null,
                )
            }
            try {
                val result = try {
                    tgCloudCoordinator.migrateHost(toServerId = targetServerId)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Result.failure(t)
                }
                result.fold(
                    onSuccess = { probe ->
                        val uiProbe = probe.toUiModel(probedAtEpochMillis = clockMillis())
                        _cloudWizardDraft.update { draft ->
                            draft.copy(
                                selectedServerId = targetServerId,
                                envProbesByServerId = draft.envProbesByServerId + (targetServerId to uiProbe),
                                forceLocalUnbindServerId = null,
                                operationError = null,
                            )
                        }
                        _isCloudWizardOpen.value = false
                        val warning = probe.warningSummary?.trim()?.takeIf { it.isNotEmpty() }
                        _events.trySend(warning ?: "已热迁移至新托管 VPS，旧主机凭据已清理")
                    },
                    onFailure = { error ->
                        val detail = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "热迁移失败"
                        _cloudWizardDraft.update { it.copy(operationError = detail) }
                        _events.trySend("迁移失败：$detail")
                    },
                )
            } finally {
                _cloudWizardDraft.update { it.copy(isMigratingLocal = false) }
            }
        }
    }

    fun uninstallAndDisableCloudHost(forceLocalUnbindOnRemoteError: Boolean = false) {
        val state = currentCloudWizardUiStateSnapshot()
        if (state.isBusy) return
        val hostedServerId = state.hostedServerId?.trim()?.takeIf { it.isNotEmpty() }
        val shouldForceLocal = forceLocalUnbindOnRemoteError ||
            (hostedServerId != null && _cloudWizardDraft.value.forceLocalUnbindServerId == hostedServerId)
        viewModelScope.launch {
            _cloudWizardDraft.update {
                it.copy(
                    isUninstallingLocal = true,
                    operationError = null,
                )
            }
            try {
                val result = try {
                    tgCloudCoordinator.uninstallAndDisable(
                        forceLocalUnbindOnRemoteError = shouldForceLocal,
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Result.failure(t)
                }
                result.fold(
                    onSuccess = {
                        _cloudWizardDraft.update {
                            it.copy(
                                forceLocalUnbindServerId = null,
                                operationError = null,
                            )
                        }
                        _isCloudWizardOpen.value = false
                        _events.trySend(
                            if (shouldForceLocal) {
                                "已强制在本地解除云端托管绑定，并恢复本机轮询兜底"
                            } else {
                                "已卸载云端守护并清除远端凭据，已恢复本机轮询兜底"
                            },
                        )
                    },
                    onFailure = { error ->
                        val detail = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "卸载远端守护失败"
                        val errMsg = if (!shouldForceLocal && hostedServerId != null) {
                            "远端卸载失败：$detail。若该 VPS 已销毁或永久不可达，可再次点击下方按钮强制在本地解绑。"
                        } else {
                            detail
                        }
                        _cloudWizardDraft.update {
                            it.copy(
                                forceLocalUnbindServerId = hostedServerId,
                                operationError = errMsg,
                            )
                        }
                        _events.trySend("卸载失败：$detail")
                    },
                )
            } finally {
                _cloudWizardDraft.update { it.copy(isUninstallingLocal = false) }
            }
        }
    }

    private fun currentCloudWizardUiStateSnapshot(): TgCloudWizardUiState =
        buildCloudWizardUiState(ui = _uiState.value, draft = _cloudWizardDraft.value)

    private fun buildCloudWizardUiState(
        ui: TelegramBotUiState,
        draft: TgCloudWizardDraft,
    ): TgCloudWizardUiState {
        val cloud = ui.cloudState
        val settings = cloud.settings
        val servers = ui.availableSshServers
        val resolvedSelectedId = draft.selectedServerId
            ?.takeIf { id -> servers.any { it.id == id } }
            ?: settings.hostedServerId?.takeIf { id -> servers.any { it.id == id } }
            ?: servers.firstOrNull { it.canRemoteExecute }?.id
            ?: servers.firstOrNull()?.id

        val isAlreadyHosted = settings.enabled && !settings.hostedServerId.isNullOrBlank()
        val probeForSelected = resolvedSelectedId?.let { id ->
            draft.envProbesByServerId[id]
                ?: if (id == settings.hostedServerId) {
                    cloud.lastEnvProbe?.toUiModel(probedAtEpochMillis = 0L)
                } else {
                    null
                }
        }

        return TgCloudWizardUiState(
            isAlreadyHosted = isAlreadyHosted,
            hostedServerId = settings.hostedServerId,
            availableServers = servers,
            selectedServerId = resolvedSelectedId,
            isProbingServer = draft.isProbingServer || cloud.isProbing,
            envProbe = probeForSelected,
            pollingTier = draft.pollingTier,
            boundAccountUid = settings.boundAccountUid,
            boundAccountUsername = settings.boundAccountUsername,
            currentSessionUid = ui.currentSessionUid,
            currentSessionUsername = ui.currentSessionUsername,
            seekMailCloudOtpEnabled = draft.seekMailCloudOtpEnabled,
            isSeekMailApiKeyConfigured = ui.isSeekMailApiKeyConfigured,
            interactiveStatusCommandEnabled = draft.interactiveStatusCommandEnabled,
            statusCommandConflictDisabled = settings.statusCommandConflictDisabled ||
                cloud.lastPulledSnapshot?.statusCommandConflictDisabled == true,
            useManualCookieOverride = draft.useManualCookieOverride,
            manualCookieInput = draft.manualCookieInput,
            manualUserAgentInput = draft.manualUserAgentInput,
            outboundProxyInput = draft.outboundProxyInput,
            hasCredentialUploadConsent = draft.hasCredentialUploadConsent,
            isTelegramBotConfigured = ui.isConfigured,
            hasUnsavedTelegramChanges = ui.hasUnsavedConnectionChanges,
            isSendingRemoteTestPush = draft.isSendingRemoteTestPushLocal || cloud.isTestingPush,
            remoteTestPushFeedback = draft.remoteTestPushFeedback,
            remoteTestPushSuccess = draft.remoteTestPushSuccess,
            isSubmittingDeploy = draft.isSubmittingDeployLocal || cloud.isDeploying,
            isMigrating = draft.isMigratingLocal || cloud.isMigrating,
            isUninstalling = draft.isUninstallingLocal || cloud.isUninstalling,
            canForceLocalUnbind = isAlreadyHosted &&
                !settings.hostedServerId.isNullOrBlank() &&
                draft.forceLocalUnbindServerId == settings.hostedServerId,
            operationError = draft.operationError,
        )
    }

    private fun syncConfigFromStore(latestConfig: AlertForwardingConfig) {
        val previous = lastSyncedTelegram
        val next = latestConfig.telegram
        lastSyncedTelegram = next

        _uiState.update { state ->
            val syncToken = state.botTokenInput == previous.botToken
            val syncChatId = state.chatIdInput == previous.chatId
            val syncApiBaseUrl = state.apiBaseUrlInput == formatApiBaseUrlForInput(previous.apiBaseUrl)
            val prevThreadText = previous.messageThreadId?.takeIf { it > 0L }?.toString().orEmpty()
            val syncThread = state.messageThreadIdInput == prevThreadText
            val syncSilent = state.disableNotification == previous.disableNotification
            val syncBotUsername = state.botUsername == previous.botUsername.removePrefix("@").trim()
            val syncChatTitle = state.chatTitle == previous.chatTitle

            state.copy(
                config = latestConfig,
                botTokenInput = if (syncToken) next.botToken else state.botTokenInput,
                chatIdInput = if (syncChatId) next.chatId else state.chatIdInput,
                apiBaseUrlInput = if (syncApiBaseUrl) formatApiBaseUrlForInput(next.apiBaseUrl) else state.apiBaseUrlInput,
                messageThreadIdInput = if (syncThread) {
                    next.messageThreadId?.takeIf { it > 0L }?.toString().orEmpty()
                } else {
                    state.messageThreadIdInput
                },
                disableNotification = if (syncSilent) next.disableNotification else state.disableNotification,
                botUsername = if (syncBotUsername) next.botUsername.removePrefix("@").trim() else state.botUsername,
                chatTitle = if (syncChatTitle) next.chatTitle else state.chatTitle,
            )
        }
    }

    private fun validateTokenAndApiBaseUrl(
        rawToken: String,
        rawApiBaseUrl: String,
    ): Triple<String, String, String?> {
        val token = rawToken.trim()
        if (token.isEmpty()) {
            return Triple("", TelegramForwardConfig.DEFAULT_API_BASE_URL, "请先填写 Telegram Bot Token")
        }
        if (!AlertUrlValidator.isValidTelegramBotToken(token)) {
            return Triple("", TelegramForwardConfig.DEFAULT_API_BASE_URL, "Bot Token 格式不正确（应为 数字:密钥）")
        }
        val effectiveUrl = TelegramBotFormatter.normalizeApiBaseUrl(
            rawBaseUrl = rawApiBaseUrl,
            allowLoopback = false,
        ) ?: return Triple(
            token,
            TelegramForwardConfig.DEFAULT_API_BASE_URL,
            "自定义 Bot API 地址无效（需为合法 http(s):// 地址，不支持本地回环、查询参数、片段或内嵌认证信息）",
        )
        return Triple(token, effectiveUrl, null)
    }

    private data class ValidationResult(
        val value: ValidatedConnectionInput? = null,
        val error: String? = null,
    )

    private fun validateFullConnection(state: TelegramBotUiState): ValidationResult {
        val (token, effectiveUrl, tokenOrUrlError) = validateTokenAndApiBaseUrl(
            rawToken = state.botTokenInput,
            rawApiBaseUrl = state.apiBaseUrlInput,
        )
        if (tokenOrUrlError != null) {
            return ValidationResult(error = tokenOrUrlError)
        }

        val chatId = state.chatIdInput.trim()
        if (chatId.isEmpty()) {
            return ValidationResult(error = "请填写目标 Chat ID / @频道，或点击「自动获取会话」一键填入")
        }
        if (chatId.any { it.isWhitespace() || it.isISOControl() }) {
            return ValidationResult(error = "Chat ID 不能包含空格或控制字符")
        }

        val rawThread = state.messageThreadIdInput.trim()
        val parsedThreadId: Long? = if (rawThread.isEmpty()) {
            null
        } else {
            val numeric = rawThread.toLongOrNull()
            if (numeric == null || numeric <= 0L) {
                return ValidationResult(error = "群组话题 Thread ID 必须为正整数")
            }
            numeric
        }

        return ValidationResult(
            value = ValidatedConnectionInput(
                botToken = token,
                chatId = chatId,
                apiBaseUrl = effectiveUrl,
                messageThreadId = parsedThreadId,
                disableNotification = state.disableNotification,
                botUsername = state.effectiveBotUsername,
                chatTitle = state.chatTitle.trim(),
            ),
        )
    }

    companion object {
        private fun createInitialState(
            config: AlertForwardingConfig,
            deliveryDiagnostics: AlertForwardingDiagnostics = AlertForwardingDiagnostics(),
            cloudState: TgCloudCoordinatorState = TgCloudCoordinatorState(),
            servers: List<SshServerProfile> = emptyList(),
            restockCloudSettings: CloudRestockHostSettings = CloudRestockHostSettings(),
            isSeekMailApiKeyConfigured: Boolean = false,
            currentSessionUid: Long? = null,
            currentSessionUsername: String = "",
        ): TelegramBotUiState {
            val tg = config.telegram
            return TelegramBotUiState(
                config = config,
                botTokenInput = tg.botToken,
                chatIdInput = tg.chatId,
                apiBaseUrlInput = formatApiBaseUrlForInput(tg.apiBaseUrl),
                messageThreadIdInput = tg.messageThreadId?.takeIf { it > 0L }?.toString().orEmpty(),
                disableNotification = tg.disableNotification,
                botUsername = tg.botUsername.removePrefix("@").trim(),
                chatTitle = tg.chatTitle,
                deliveryDiagnostics = deliveryDiagnostics,
                cloudState = cloudState,
                availableSshServers = servers,
                restockCloudSettings = restockCloudSettings,
                isSeekMailApiKeyConfigured = isSeekMailApiKeyConfigured,
                currentSessionUid = currentSessionUid,
                currentSessionUsername = currentSessionUsername,
            )
        }

        fun factory(alertForwarder: AlertForwarder): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return TelegramBotViewModel(alertForwarder = alertForwarder) as T
                }
            }

        fun factory(container: AppContainer): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return TelegramBotViewModel(
                        alertForwarder = container.alertForwarder,
                        tgCloudCoordinator = container.tgCloudCoordinator,
                        sshVaultRepository = container.sshVaultRepository,
                        sessionRepository = container.sessionRepository,
                        settingsRepository = container.settingsRepository,
                        restockRepository = container.restockRepository,
                    ) as T
                }
            }
    }
}
