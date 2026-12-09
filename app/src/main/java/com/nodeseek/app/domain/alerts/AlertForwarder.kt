package com.nodeseek.app.domain.alerts

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

interface AlertForwarder {
    val configFlow: StateFlow<AlertForwardingConfig>

    suspend fun updateConfig(transform: (AlertForwardingConfig) -> AlertForwardingConfig)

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
