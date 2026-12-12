package com.nodeseek.app.ui.telegram

import com.nodeseek.app.domain.alerts.AlertForwarder
import com.nodeseek.app.domain.alerts.AlertForwardingChannel
import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.alerts.AlertForwardingDiagnostics
import com.nodeseek.app.domain.alerts.BarkForwardConfig
import com.nodeseek.app.domain.alerts.ChannelDeliveryDiagnostic
import com.nodeseek.app.domain.alerts.ChannelDeliveryResult
import com.nodeseek.app.domain.alerts.ForwardableAlertEvent
import com.nodeseek.app.domain.alerts.TelegramBotProfile
import com.nodeseek.app.domain.alerts.TelegramDetectedChat
import com.nodeseek.app.domain.alerts.TelegramForwardConfig
import com.nodeseek.app.domain.alerts.TelegramNotificationGroup
import com.nodeseek.app.domain.alerts.TelegramNotificationType
import com.nodeseek.app.domain.alerts.WebhookForwardConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TelegramBotViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `initial state reflects persisted config and async hydration does not overwrite dirty draft`() =
        runTest(testDispatcher) {
            val fake = FakeAlertForwarder(AlertForwardingConfig())
            val viewModel = TelegramBotViewModel(fake)
            assertEquals("待接入", viewModel.uiState.value.statusBadgeText)
            assertEquals(TelegramNotificationType.DEFAULT_ENABLED, viewModel.uiState.value.effectiveSelectedTypes)

            // Simulate async store hydration before user edits anything
            fake.emitConfig(
                AlertForwardingConfig(
                    enabled = false,
                    telegram = TelegramForwardConfig(
                        enabled = false,
                        botToken = "111222:SAVED_TOKEN",
                        chatId = "987654",
                        botUsername = "anode_saved_bot",
                        chatTitle = "Saved Private Chat",
                        apiBaseUrl = "https://tg-proxy.example.com",
                        messageThreadId = 77L,
                        disableNotification = true,
                    ),
                ),
            )
            advanceUntilIdle()

            assertEquals("111222:SAVED_TOKEN", viewModel.uiState.value.botTokenInput)
            assertEquals("987654", viewModel.uiState.value.chatIdInput)
            assertEquals("https://tg-proxy.example.com", viewModel.uiState.value.apiBaseUrlInput)
            assertEquals("77", viewModel.uiState.value.messageThreadIdInput)
            assertTrue(viewModel.uiState.value.disableNotification)
            assertEquals("已配置未开启", viewModel.uiState.value.statusBadgeText)
            assertFalse(viewModel.uiState.value.hasUnsavedConnectionChanges)

            // Dirty draft token, then toggle a notification type — draft must remain intact
            viewModel.onBotTokenChange("999888:DRAFT_TOKEN")
            assertTrue(viewModel.uiState.value.hasUnsavedConnectionChanges)
            viewModel.toggleNotificationType(TelegramNotificationType.SEEK_MAIL_OTP)
            advanceUntilIdle()

            assertEquals("999888:DRAFT_TOKEN", viewModel.uiState.value.botTokenInput)
            assertTrue(TelegramNotificationType.SEEK_MAIL_OTP in viewModel.uiState.value.effectiveSelectedTypes)
        }

    @Test
    fun `verifyBotToken validates input, calls forwarder with custom apiBaseUrl, and populates start deep link`() =
        runTest(testDispatcher) {
            val fake = FakeAlertForwarder()
            fake.verifyResult = Result.success(
                TelegramBotProfile(
                    botId = 5550001L,
                    username = "anode_pulse_bot",
                    displayName = "Anode Pulse",
                ),
            )
            val viewModel = TelegramBotViewModel(fake)

            // Invalid token rejected locally without network call
            viewModel.onBotTokenChange("invalid-token-no-colon")
            viewModel.verifyBotToken()
            advanceUntilIdle()
            assertEquals(0, fake.verifyCalls.size)
            assertNotNull(viewModel.uiState.value.verifyError)

            // Invalid proxy URL rejected locally
            viewModel.onBotTokenChange("123456:Valid_Token-01")
            viewModel.onApiBaseUrlChange("ftp://bad-proxy.example.com")
            viewModel.verifyBotToken()
            advanceUntilIdle()
            assertEquals(0, fake.verifyCalls.size)
            assertNotNull(viewModel.uiState.value.verifyError)

            // Valid token + valid reverse proxy succeeds
            viewModel.onApiBaseUrlChange("https://tg.my-proxy.dev/")
            viewModel.verifyBotToken()
            advanceUntilIdle()

            assertEquals(1, fake.verifyCalls.size)
            assertEquals("123456:Valid_Token-01" to "https://tg.my-proxy.dev", fake.verifyCalls.single())
            assertNull(viewModel.uiState.value.verifyError)
            assertEquals("anode_pulse_bot", viewModel.uiState.value.effectiveBotUsername)
            assertEquals("https://t.me/anode_pulse_bot?start=anode", viewModel.uiState.value.startBotDeepLinkUrl)
            assertEquals("Anode Pulse", viewModel.uiState.value.botDisplayName)

            // Changing token clears previously verified profile
            viewModel.onBotTokenChange("123456:Another_Token-02")
            assertNull(viewModel.uiState.value.verifiedProfile)
            assertEquals("", viewModel.uiState.value.effectiveBotUsername)
            assertNull(viewModel.uiState.value.startBotDeepLinkUrl)
        }

    @Test
    fun `detectChats surfaces detected chats and selectDetectedChat auto-fills chatId, title, and threadId`() =
        runTest(testDispatcher) {
            val fake = FakeAlertForwarder()
            val forumChat = TelegramDetectedChat(
                chatId = "-1002026000001",
                title = "Anode Alerts Forum",
                chatType = "supergroup",
                username = "anode_ops",
                messageThreadId = 42L,
                lastMessagePreview = "/start anode",
            )
            val privateChat = TelegramDetectedChat(
                chatId = "88881234",
                title = "Alice",
                chatType = "private",
                username = "alice_dev",
                messageThreadId = null,
                lastMessagePreview = "hi bot",
            )
            fake.detectChatsResult = Result.success(listOf(forumChat, privateChat))

            val viewModel = TelegramBotViewModel(fake)
            viewModel.onBotTokenChange("123456:Valid_Token-01")
            viewModel.detectChats()
            advanceUntilIdle()

            assertEquals(1, fake.detectChatsCalls.size)
            assertTrue(viewModel.uiState.value.hasAttemptedChatDetection)
            assertEquals(listOf(forumChat, privateChat), viewModel.uiState.value.detectedChats)
            assertNull(viewModel.uiState.value.detectChatsError)

            viewModel.selectDetectedChat(forumChat)
            assertEquals("-1002026000001", viewModel.uiState.value.chatIdInput)
            assertEquals("Anode Alerts Forum", viewModel.uiState.value.chatTitle)
            assertEquals("42", viewModel.uiState.value.messageThreadIdInput)

            viewModel.selectDetectedChat(privateChat)
            assertEquals("88881234", viewModel.uiState.value.chatIdInput)
            assertEquals("Alice", viewModel.uiState.value.chatTitle)
            assertEquals("", viewModel.uiState.value.messageThreadIdInput)
        }

    @Test
    fun `setTelegramEnabled ON validates missing fields and enables master plus custom types when valid`() =
        runTest(testDispatcher) {
            val fake = FakeAlertForwarder(
                AlertForwardingConfig(
                    enabled = false,
                    bark = BarkForwardConfig(enabled = true, deviceKey = "bark-key-1"),
                    webhook = WebhookForwardConfig(enabled = true, url = "https://hooks.example.com/anode"),
                ),
            )
            val viewModel = TelegramBotViewModel(fake)

            // Missing token blocks enabling and exposes inline error
            viewModel.setTelegramEnabled(true)
            advanceUntilIdle()
            assertFalse(fake.configFlow.value.telegram.enabled)
            assertFalse(fake.configFlow.value.enabled)
            assertNotNull(viewModel.uiState.value.connectionValidationError)

            // Fill valid fields including advanced options and toggle ON
            viewModel.onBotTokenChange(" 123456:Valid_Token-01 ")
            viewModel.onChatIdChange(" -1001234567890 ")
            viewModel.onMessageThreadIdChange("18")
            viewModel.onApiBaseUrlChange("https://tg-relay.example.com/")
            viewModel.onDisableNotificationChange(true)

            viewModel.setTelegramEnabled(true)
            advanceUntilIdle()

            val enabledConfig = fake.configFlow.value
            assertTrue(enabledConfig.enabled)
            assertTrue(enabledConfig.telegram.enabled)
            assertTrue(enabledConfig.telegram.useCustomNotificationTypes)
            assertEquals("123456:Valid_Token-01", enabledConfig.telegram.botToken)
            assertEquals("-1001234567890", enabledConfig.telegram.chatId)
            assertEquals(18L, enabledConfig.telegram.messageThreadId)
            assertEquals("https://tg-relay.example.com", enabledConfig.telegram.apiBaseUrl)
            assertTrue(enabledConfig.telegram.disableNotification)
            assertFalse(viewModel.uiState.value.hasUnsavedConnectionChanges)
            assertEquals("已启用", viewModel.uiState.value.statusBadgeText)

            // Toggling OFF disables ONLY Telegram without breaking master/Bark/Webhook
            viewModel.setTelegramEnabled(false)
            advanceUntilIdle()

            val disabledConfig = fake.configFlow.value
            assertTrue(disabledConfig.enabled)
            assertFalse(disabledConfig.telegram.enabled)
            assertTrue(disabledConfig.bark.enabled)
            assertTrue(disabledConfig.webhook.enabled)
            assertEquals("已配置未开启", viewModel.uiState.value.statusBadgeText)
        }

    @Test
    fun `saveConnectionConfig validates threadId and persists clean config without flipping enabled flag`() =
        runTest(testDispatcher) {
            val fake = FakeAlertForwarder(AlertForwardingConfig(enabled = false))
            val viewModel = TelegramBotViewModel(fake)

            viewModel.onBotTokenChange("123456:Valid_Token-01")
            viewModel.onChatIdChange("123456789")
            viewModel.onMessageThreadIdChange("abc")
            viewModel.saveConnectionConfig()
            advanceUntilIdle()
            assertEquals("群组话题 Thread ID 必须为正整数", viewModel.uiState.value.connectionValidationError)
            assertEquals("", fake.configFlow.value.telegram.botToken)

            viewModel.onMessageThreadIdChange("0")
            viewModel.saveConnectionConfig()
            advanceUntilIdle()
            assertEquals("群组话题 Thread ID 必须为正整数", viewModel.uiState.value.connectionValidationError)

            viewModel.onMessageThreadIdChange("99")
            viewModel.saveConnectionConfig()
            advanceUntilIdle()

            assertNull(viewModel.uiState.value.connectionValidationError)
            assertEquals("123456:Valid_Token-01", fake.configFlow.value.telegram.botToken)
            assertEquals("123456789", fake.configFlow.value.telegram.chatId)
            assertEquals(99L, fake.configFlow.value.telegram.messageThreadId)
            assertTrue(fake.configFlow.value.telegram.useCustomNotificationTypes)
            assertFalse(fake.configFlow.value.telegram.enabled)
            assertFalse(fake.configFlow.value.enabled)
        }

    @Test
    fun `custom apiBaseUrl rejects loopback, query, fragment, and userinfo upfront across verify, save, and enable`() =
        runTest(testDispatcher) {
            val fake = FakeAlertForwarder(AlertForwardingConfig(enabled = false))
            val viewModel = TelegramBotViewModel(fake)
            viewModel.onBotTokenChange("123456:Valid_Token-01")
            viewModel.onChatIdChange("123456789")

            val invalidBaseUrls = listOf(
                "http://127.0.0.1:8080",
                "http://localhost:8080",
                "https://proxy.example.com?key=1",
                "https://proxy.example.com#section",
                "https://user:pass@proxy.example.com",
            )

            for (badUrl in invalidBaseUrls) {
                viewModel.onApiBaseUrlChange(badUrl)

                viewModel.verifyBotToken()
                advanceUntilIdle()
                assertNotNull("Expected verifyError for $badUrl", viewModel.uiState.value.verifyError)
                assertTrue(
                    "Expected API 地址 hint for $badUrl",
                    viewModel.uiState.value.verifyError.orEmpty().contains("API 地址"),
                )

                viewModel.detectChats()
                advanceUntilIdle()
                assertNotNull("Expected detectChatsError for $badUrl", viewModel.uiState.value.detectChatsError)

                viewModel.saveConnectionConfig()
                advanceUntilIdle()
                assertNotNull("Expected save validation error for $badUrl", viewModel.uiState.value.connectionValidationError)

                viewModel.setTelegramEnabled(true)
                advanceUntilIdle()
                assertNotNull("Expected enable validation error for $badUrl", viewModel.uiState.value.connectionValidationError)
                assertFalse("Should not enable for $badUrl", fake.configFlow.value.telegram.enabled)
                assertEquals("Should not persist token for $badUrl", "", fake.configFlow.value.telegram.botToken)
            }

            assertEquals(0, fake.verifyCalls.size)
            assertEquals(0, fake.detectChatsCalls.size)
        }

    @Test
    fun `notification type toggle, group select, and presets persist immediately with useCustomNotificationTypes true`() =
        runTest(testDispatcher) {
            val fake = FakeAlertForwarder(AlertForwardingConfig())
            val viewModel = TelegramBotViewModel(fake)

            // Toggle sensitive OTP type ON
            assertFalse(TelegramNotificationType.SEEK_MAIL_OTP in viewModel.uiState.value.effectiveSelectedTypes)
            viewModel.toggleNotificationType(TelegramNotificationType.SEEK_MAIL_OTP)
            advanceUntilIdle()

            assertTrue(fake.configFlow.value.telegram.useCustomNotificationTypes)
            assertTrue(TelegramNotificationType.SEEK_MAIL_OTP in fake.configFlow.value.telegram.selectedNotificationTypes)
            assertEquals(14, fake.configFlow.value.telegram.selectedNotificationTypes.size)

            // Apply CORE_SELECTED preset (8 types)
            viewModel.applyNotificationPreset(TelegramNotificationPreset.CORE_SELECTED)
            advanceUntilIdle()
            assertEquals(
                TelegramNotificationType.CORE_RECOMMENDED,
                fake.configFlow.value.telegram.selectedNotificationTypes,
            )

            // Clear COMMUNITY group
            viewModel.setGroupNotificationSelected(TelegramNotificationGroup.COMMUNITY, selectAll = false)
            advanceUntilIdle()
            val afterCommunityClear = fake.configFlow.value.telegram.selectedNotificationTypes
            assertFalse(TelegramNotificationType.FORUM_REPLY in afterCommunityClear)
            assertFalse(TelegramNotificationType.FORUM_MENTION in afterCommunityClear)
            assertFalse(TelegramNotificationType.DIRECT_MESSAGE in afterCommunityClear)
            assertTrue(TelegramNotificationType.PROBE_OFFLINE in afterCommunityClear)

            // Re-select COMMUNITY group
            viewModel.setGroupNotificationSelected(TelegramNotificationGroup.COMMUNITY, selectAll = true)
            advanceUntilIdle()
            val afterCommunitySelect = fake.configFlow.value.telegram.selectedNotificationTypes
            assertTrue(TelegramNotificationType.FORUM_REPLY in afterCommunitySelect)
            assertTrue(TelegramNotificationType.FORUM_MENTION in afterCommunitySelect)
            assertTrue(TelegramNotificationType.DIRECT_MESSAGE in afterCommunitySelect)

            // Clear all preset
            viewModel.applyNotificationPreset(TelegramNotificationPreset.CLEAR_ALL)
            advanceUntilIdle()
            assertTrue(fake.configFlow.value.telegram.selectedNotificationTypes.isEmpty())

            // All enabled preset
            viewModel.applyNotificationPreset(TelegramNotificationPreset.ALL_ENABLED)
            advanceUntilIdle()
            assertEquals(14, fake.configFlow.value.telegram.selectedNotificationTypes.size)

            // Recommended default preset (13, OTP off)
            viewModel.applyNotificationPreset(TelegramNotificationPreset.DEFAULT_RECOMMENDED)
            advanceUntilIdle()
            assertEquals(
                TelegramNotificationType.DEFAULT_ENABLED,
                fake.configFlow.value.telegram.selectedNotificationTypes,
            )
            assertFalse(TelegramNotificationType.SEEK_MAIL_OTP in fake.configFlow.value.telegram.selectedNotificationTypes)
        }

    @Test
    fun `sendTestNotification tests unsaved draft config with chosen sample type`() =
        runTest(testDispatcher) {
            val fake = FakeAlertForwarder(AlertForwardingConfig(enabled = false))
            fake.testNotificationResult = ChannelDeliveryResult(
                channelName = "Telegram Bot",
                success = true,
                httpStatus = 200,
            )
            val viewModel = TelegramBotViewModel(fake)
            viewModel.onBotTokenChange("777777:Draft_Secret")
            viewModel.onChatIdChange("@anode_alerts")
            viewModel.onMessageThreadIdChange("12")
            viewModel.selectTestNotificationType(TelegramNotificationType.RESTOCK_AVAILABLE)

            viewModel.sendTestNotification()
            advanceUntilIdle()

            assertEquals(1, fake.testNotificationCalls.size)
            val (passedConfig, passedType) = fake.testNotificationCalls.single()
            assertNotNull(passedConfig)
            assertTrue(passedConfig!!.enabled)
            assertEquals("777777:Draft_Secret", passedConfig.botToken)
            assertEquals("@anode_alerts", passedConfig.chatId)
            assertEquals(12L, passedConfig.messageThreadId)
            assertEquals(TelegramNotificationType.RESTOCK_AVAILABLE, passedType)

            assertEquals(true, viewModel.uiState.value.lastTestResult?.success)
            assertEquals(TelegramNotificationType.RESTOCK_AVAILABLE, viewModel.uiState.value.lastTestType)
        }

    @Test
    fun `formatTelegramChatTypeLabel maps all Telegram chat types cleanly`() {
        assertEquals("私聊", formatTelegramChatTypeLabel("private"))
        assertEquals("群组", formatTelegramChatTypeLabel("group"))
        assertEquals("超级群组", formatTelegramChatTypeLabel("supergroup"))
        assertEquals("频道", formatTelegramChatTypeLabel("channel"))
        assertEquals("会话", formatTelegramChatTypeLabel(""))
    }

    @Test
    fun `delivery diagnostics banner reflects hidden, idle, healthy, failure, clear alert, and one-tap retest`() =
        runTest(testDispatcher) {
            val fake = FakeAlertForwarder(AlertForwardingConfig())
            val viewModel = TelegramBotViewModel(fake)
            advanceUntilIdle()

            // 1. Unconfigured + no diagnostic records -> hidden
            val initialModel = viewModel.uiState.value.deliveryDiagnosticsCardModel
            assertFalse(initialModel.visible)
            assertEquals(AlertDeliveryDiagnosticsTone.HIDDEN, initialModel.tone)

            // 2. Configured Telegram Bot with no records yet -> visible IDLE strip
            fake.emitConfig(
                AlertForwardingConfig(
                    enabled = true,
                    telegram = TelegramForwardConfig(
                        enabled = true,
                        botToken = "123456:SuperSecretBotToken99",
                        chatId = "10086",
                    ),
                ),
            )
            advanceUntilIdle()
            val idleModel = viewModel.uiState.value.deliveryDiagnosticsCardModel
            assertTrue(idleModel.visible)
            assertEquals(AlertDeliveryDiagnosticsTone.IDLE_NO_RECORDS, idleModel.tone)
            assertTrue(idleModel.canRetest)

            // 3. Background delivery failure (lastFailureAt > lastSuccessAt) -> FAILURE card with redacted summary
            fake.emitDiagnostics(
                AlertForwardingDiagnostics(
                    telegram = ChannelDeliveryDiagnostic(
                        lastSuccessAtEpochMillis = 1_765_000_000_000L,
                        lastFailureAtEpochMillis = 1_765_000_120_000L,
                        lastErrorSummary = "HTTP 401 https://api.telegram.org/bot123456:SuperSecretBotToken99/sendMessage",
                        lastEventTitleOrType = "帖子回复",
                    ),
                ),
            )
            advanceUntilIdle()
            val failModel = viewModel.uiState.value.deliveryDiagnosticsCardModel
            assertTrue(failModel.visible)
            assertEquals(AlertDeliveryDiagnosticsTone.FAILURE, failModel.tone)
            assertEquals(1, failModel.failingItems.size)
            assertFalse(
                "UI diagnostic summary must never expose raw bot token",
                failModel.failingItems.single().sanitizedErrorSummary.orEmpty().contains("SuperSecretBotToken99"),
            )

            // 4. One-tap clear diagnostics resets failure alert and falls back to HEALTHY (preserving prior success)
            viewModel.clearDeliveryDiagnostics()
            advanceUntilIdle()
            val clearedModel = viewModel.uiState.value.deliveryDiagnosticsCardModel
            assertEquals(AlertDeliveryDiagnosticsTone.HEALTHY, clearedModel.tone)
            assertTrue(clearedModel.failingItems.isEmpty())
            assertEquals(1, clearedModel.healthyItems.size)

            // 5. Retest from Telegram failure invokes sendTelegramTestNotification
            fake.emitDiagnostics(
                AlertForwardingDiagnostics(
                    telegram = ChannelDeliveryDiagnostic(
                        lastFailureAtEpochMillis = 1_765_000_200_000L,
                        lastErrorSummary = "Timeout",
                    ),
                ),
            )
            advanceUntilIdle()
            viewModel.retestDeliveryFromDiagnostics()
            advanceUntilIdle()
            assertEquals(1, fake.testNotificationCalls.size)

            // 6. Bark failure with Bark enabled triggers sendTestAlert() instead of Telegram-only test
            fake.emitConfig(
                fake.configFlow.value.copy(
                    bark = BarkForwardConfig(enabled = true, deviceKey = "bark-key-1"),
                ),
            )
            fake.emitDiagnostics(
                AlertForwardingDiagnostics(
                    bark = ChannelDeliveryDiagnostic(
                        lastFailureAtEpochMillis = 1_765_000_300_000L,
                        lastErrorSummary = "HTTP 502",
                    ),
                ),
            )
            advanceUntilIdle()
            viewModel.retestDeliveryFromDiagnostics()
            advanceUntilIdle()
            assertEquals(1, fake.sendTestAlertCallCount)
        }

    private class FakeAlertForwarder(
        initialConfig: AlertForwardingConfig = AlertForwardingConfig(),
    ) : AlertForwarder {
        private val _configFlow = MutableStateFlow(initialConfig)
        override val configFlow: StateFlow<AlertForwardingConfig> = _configFlow.asStateFlow()

        private val _diagnosticsFlow = MutableStateFlow(AlertForwardingDiagnostics())
        override val diagnosticsFlow: StateFlow<AlertForwardingDiagnostics> = _diagnosticsFlow.asStateFlow()

        var verifyResult: Result<TelegramBotProfile> = Result.failure(IllegalStateException("not stubbed"))
        var detectChatsResult: Result<List<TelegramDetectedChat>> = Result.success(emptyList())
        var testNotificationResult: ChannelDeliveryResult = ChannelDeliveryResult(
            channelName = "Telegram Bot",
            success = true,
            httpStatus = 200,
        )
        var sendTestAlertCallCount: Int = 0

        val verifyCalls = mutableListOf<Pair<String, String>>()
        val detectChatsCalls = mutableListOf<Pair<String, String>>()
        val testNotificationCalls = mutableListOf<Pair<TelegramForwardConfig?, TelegramNotificationType?>>()

        fun emitConfig(config: AlertForwardingConfig) {
            _configFlow.value = config
        }

        fun emitDiagnostics(diagnostics: AlertForwardingDiagnostics) {
            _diagnosticsFlow.value = diagnostics
        }

        override suspend fun updateConfig(transform: (AlertForwardingConfig) -> AlertForwardingConfig) {
            _configFlow.update(transform)
        }

        override suspend fun clearDeliveryDiagnostics(channel: AlertForwardingChannel?) {
            _diagnosticsFlow.update { current ->
                if (channel == null) {
                    AlertForwardingDiagnostics(
                        telegram = current.telegram.clearedFailure(),
                        bark = current.bark.clearedFailure(),
                        webhook = current.webhook.clearedFailure(),
                    )
                } else {
                    current.withChannel(channel, current.forChannel(channel).clearedFailure())
                }
            }
        }

        override suspend fun forward(event: ForwardableAlertEvent): List<ChannelDeliveryResult> = emptyList()

        override suspend fun sendTestAlert(): List<ChannelDeliveryResult> {
            sendTestAlertCallCount += 1
            return listOf(
                ChannelDeliveryResult(channelName = "Bark", success = true, httpStatus = 200),
            )
        }

        override suspend fun verifyTelegramBot(
            botToken: String,
            apiBaseUrl: String,
        ): Result<TelegramBotProfile> {
            verifyCalls += botToken to apiBaseUrl
            return verifyResult
        }

        override suspend fun detectTelegramChats(
            botToken: String,
            apiBaseUrl: String,
        ): Result<List<TelegramDetectedChat>> {
            detectChatsCalls += botToken to apiBaseUrl
            return detectChatsResult
        }

        override suspend fun sendTelegramTestNotification(
            telegramConfig: TelegramForwardConfig?,
            sampleType: TelegramNotificationType?,
        ): ChannelDeliveryResult {
            testNotificationCalls += telegramConfig to sampleType
            return testNotificationResult
        }
    }
}
