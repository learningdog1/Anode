package com.nodeseek.app.domain.alerts

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private val EMPTY_DIAGNOSTICS_FLOW: StateFlow<AlertForwardingDiagnostics> =
    MutableStateFlow(AlertForwardingDiagnostics()).asStateFlow()

interface AlertForwarder {
    val configFlow: StateFlow<AlertForwardingConfig>

    /**
     * Observable persisted delivery diagnostics for Telegram Bot, Bark, and Webhook channels.
     */
    val diagnosticsFlow: StateFlow<AlertForwardingDiagnostics>
        get() = EMPTY_DIAGNOSTICS_FLOW

    /**
     * Ensures persisted configuration and delivery diagnostics are hydrated from disk.
     */
    suspend fun ensureLoaded(): AlertForwardingConfig = configFlow.value

    suspend fun updateConfig(transform: (AlertForwardingConfig) -> AlertForwardingConfig)

    /**
     * Clears persisted failure diagnostic alerts for [channel], or for all channels when `null`.
     */
    suspend fun clearDeliveryDiagnostics(channel: AlertForwardingChannel? = null) = Unit

    /**
     * Forwards a live [event] to configured external channels (Telegram Bot, Bark, Webhook).
     *
     * Implementations may skip local dispatch when the event's [ForwardableAlertEvent.telegramType]
     * is currently hosted and healthy on the 24/7 VPS Telegram Cloud Monitor to avoid duplicate pushes.
     */
    suspend fun forward(event: ForwardableAlertEvent): List<ChannelDeliveryResult>

    /**
     * Dispatches a manual test alert to enabled channels; never suppressed by cloud hosting.
     */
    suspend fun sendTestAlert(): List<ChannelDeliveryResult>

    suspend fun verifyTelegramBot(
        botToken: String,
        apiBaseUrl: String = TelegramForwardConfig.DEFAULT_API_BASE_URL,
    ): Result<TelegramBotProfile> =
        Result.failure(UnsupportedOperationException("Telegram Bot 验证未实现"))

    suspend fun detectTelegramChats(
        botToken: String,
        apiBaseUrl: String = TelegramForwardConfig.DEFAULT_API_BASE_URL,
    ): Result<List<TelegramDetectedChat>> =
        Result.failure(UnsupportedOperationException("Telegram 会话检测未实现"))

    suspend fun sendTelegramTestNotification(
        telegramConfig: TelegramForwardConfig? = null,
        sampleType: TelegramNotificationType? = null,
    ): ChannelDeliveryResult = ChannelDeliveryResult(
        channelName = "Telegram Bot",
        success = false,
        errorMessage = "Telegram 测试通知未实现",
    )
}

object NoOpAlertForwarder : AlertForwarder {
    private val _configFlow = MutableStateFlow(AlertForwardingConfig())
    override val configFlow: StateFlow<AlertForwardingConfig> = _configFlow.asStateFlow()

    override suspend fun updateConfig(transform: (AlertForwardingConfig) -> AlertForwardingConfig) = Unit

    override suspend fun forward(event: ForwardableAlertEvent): List<ChannelDeliveryResult> = emptyList()

    override suspend fun sendTestAlert(): List<ChannelDeliveryResult> = emptyList()
}
