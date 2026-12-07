package com.nodeseek.app.ui.telegram

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.nodeseek.app.domain.alerts.AlertForwarder
import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.alerts.AlertUrlValidator
import com.nodeseek.app.domain.alerts.ChannelDeliveryResult
import com.nodeseek.app.domain.alerts.TelegramBotFormatter
import com.nodeseek.app.domain.alerts.TelegramBotProfile
import com.nodeseek.app.domain.alerts.TelegramDetectedChat
import com.nodeseek.app.domain.alerts.TelegramForwardConfig
import com.nodeseek.app.domain.alerts.TelegramNotificationGroup
import com.nodeseek.app.domain.alerts.TelegramNotificationType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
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

class TelegramBotViewModel(
    private val alertForwarder: AlertForwarder,
) : ViewModel() {

    private var lastSyncedTelegram: TelegramForwardConfig = alertForwarder.configFlow.value.telegram
    private var verifiedTokenSnapshot: String? = null

    private val _uiState = MutableStateFlow(createInitialState(alertForwarder.configFlow.value))
    val uiState: StateFlow<TelegramBotUiState> = _uiState.asStateFlow()

    private val _events = Channel<String>(Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    init {
        viewModelScope.launch {
            alertForwarder.configFlow.collect { latestConfig ->
                syncConfigFromStore(latestConfig)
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
        private fun createInitialState(config: AlertForwardingConfig): TelegramBotUiState {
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
            )
        }

        fun factory(alertForwarder: AlertForwarder): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return TelegramBotViewModel(alertForwarder = alertForwarder) as T
                }
            }
    }
}
