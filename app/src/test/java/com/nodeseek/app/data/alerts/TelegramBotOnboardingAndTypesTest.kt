package com.nodeseek.app.data.alerts

import com.nodeseek.app.data.local.SoftwareSettingsSecretCipher
import com.nodeseek.app.domain.alerts.AlertEventCategory
import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.alerts.ForwardableAlertEvent
import com.nodeseek.app.domain.alerts.TelegramForwardConfig
import com.nodeseek.app.domain.alerts.TelegramNotificationGroup
import com.nodeseek.app.domain.alerts.TelegramNotificationType
import com.nodeseek.app.domain.backup.AlertForwardingBackupDto
import com.nodeseek.app.domain.backup.toBackupDto
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
class TelegramBotOnboardingAndTypesTest {

    private lateinit var tempDir: File
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("tg_bot_onboarding_test").toFile()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
        tempDir.deleteRecursively()
    }

    private fun createPoisonedClient(): OkHttpClient = OkHttpClient.Builder()
        .cookieJar(
            object : CookieJar {
                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
                override fun loadForRequest(url: HttpUrl): List<Cookie> = listOf(
                    Cookie.Builder()
                        .name("session")
                        .value("nodeseek_secret_session")
                        .domain(url.host)
                        .build(),
                )
            },
        )
        .followRedirects(true)
        .followSslRedirects(true)
        .addInterceptor(
            Interceptor { chain ->
                chain.proceed(
                    chain.request().newBuilder()
                        .header("x-csrf-token", "nodeseek_secret_csrf")
                        .build(),
                )
            },
        )
        .build()

    @Test
    fun `TelegramNotificationType catalog defines 14 types across 4 groups with SEEK_MAIL_OTP opt-in by default`() {
        assertEquals(4, TelegramNotificationGroup.entries.size)
        assertEquals(14, TelegramNotificationType.entries.size)
        assertEquals(13, TelegramNotificationType.DEFAULT_ENABLED.size)
        assertEquals(8, TelegramNotificationType.CORE_RECOMMENDED.size)

        assertFalse(TelegramNotificationType.SEEK_MAIL_OTP.defaultSelected)
        assertFalse(TelegramNotificationType.SEEK_MAIL_OTP in TelegramNotificationType.DEFAULT_ENABLED)
        assertNotNull(TelegramNotificationType.SEEK_MAIL_OTP.sensitiveHint)
        assertTrue(TelegramNotificationType.SEEK_MAIL_OTP.sensitiveHint!!.isNotBlank())

        // Backward compatibility: RadarTrackedReply keeps AlertEventCategory.RADAR_HIT while using its dedicated telegramType
        val trackedReply = TelegramNotificationType.RADAR_TRACKED_REPLY.sampleEvent(1_765_000_000_000L)
        assertEquals(AlertEventCategory.RADAR_HIT, trackedReply.category)
        assertEquals(TelegramNotificationType.RADAR_TRACKED_REPLY, trackedReply.telegramType)

        // Every notification type produces a matching sample event
        val fixedTs = 1_765_123_456_789L
        TelegramNotificationType.entries.forEach { type ->
            val sample = type.sampleEvent(fixedTs)
            assertEquals(type, sample.telegramType)
            assertEquals(fixedTs, sample.occurredAtEpochMillis)
        }
    }

    @Test
    fun `verifyTelegramBot parses getMe profile over custom apiBaseUrl with zero cookie or CSRF leak`() = runTest {
        val recorded = mutableListOf<RecordedRequest>()
        val token = "987654:Valid_Token-123"
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                recorded += request
                return when (request.path) {
                    "/proxy/bot$token/getMe" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(
                            """
                            {
                              "ok": true,
                              "result": {
                                "id": 987654321,
                                "is_bot": true,
                                "first_name": "Anode",
                                "last_name": "Notifier",
                                "username": "anode_notify_bot"
                              }
                            }
                            """.trimIndent(),
                        )

                    "/redirect/bot$token/getMe" -> MockResponse()
                        .setResponseCode(302)
                        .addHeader("Location", "/proxy/bot$token/getMe")

                    "/fail/bot$token/getMe" -> MockResponse()
                        .setResponseCode(401)
                        .setBody("""{"ok":false,"error_code":401,"description":"Unauthorized"}""")

                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val store = AlertForwardingStore(
            storeFile = File(tempDir, "getme_store.json"),
            secretCipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey()),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val forwarder = AlertForwarderImpl(
            store = store,
            baseHttpClient = createPoisonedClient(),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        val okResult = forwarder.verifyTelegramBot(
            botToken = token,
            apiBaseUrl = server.url("/proxy/").toString(),
        )
        assertTrue(okResult.isSuccess)
        val profile = okResult.getOrThrow()
        assertEquals(987654321L, profile.botId)
        assertEquals("anode_notify_bot", profile.username)
        assertEquals("Anode Notifier", profile.displayName)

        // Verify GET request carried zero cookies and zero CSRF headers
        val firstReq = recorded.single()
        assertEquals("GET", firstReq.method)
        assertNull(firstReq.getHeader("Cookie"))
        assertNull(firstReq.getHeader("x-csrf-token"))

        // 302 redirect must NOT be followed
        val redirectResult = forwarder.verifyTelegramBot(
            botToken = token,
            apiBaseUrl = server.url("/redirect").toString(),
        )
        assertTrue(redirectResult.isFailure)
        assertEquals(2, recorded.size)

        // HTTP 401 preserves Telegram error description
        val unauthorizedResult = forwarder.verifyTelegramBot(
            botToken = token,
            apiBaseUrl = server.url("/fail").toString(),
        )
        assertTrue(unauthorizedResult.isFailure)
        assertEquals("Unauthorized", unauthorizedResult.exceptionOrNull()?.message)

        // Invalid token fails upfront with zero HTTP traffic
        val badTokenResult = forwarder.verifyTelegramBot(
            botToken = "123:bad/path",
            apiBaseUrl = server.url("/proxy").toString(),
        )
        assertTrue(badTokenResult.isFailure)
        assertEquals(3, recorded.size)
    }

    @Test
    fun `detectTelegramChats parses private, group, forum topics, edited_message, channel_post, and my_chat_member newest-first`() = runTest {
        val token = "112233:Updates_Token"
        var capturedRequest: RecordedRequest? = null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                capturedRequest = request
                return when (request.path) {
                    "/bot$token/getUpdates" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(
                            """
                            {
                              "ok": true,
                              "result": [
                                {
                                  "update_id": 100,
                                  "message": {
                                    "message_id": 1,
                                    "chat": {
                                      "id": 10001,
                                      "type": "private",
                                      "first_name": "Alice",
                                      "last_name": "Chen",
                                      "username": "alice_c"
                                    },
                                    "text": "older private message"
                                  }
                                },
                                {
                                  "update_id": 101,
                                  "edited_message": {
                                    "message_id": 2,
                                    "chat": {
                                      "id": 10001,
                                      "type": "private",
                                      "first_name": "Alice",
                                      "last_name": "Chen",
                                      "username": "alice_c"
                                    },
                                    "text": "latest edited private message"
                                  }
                                },
                                {
                                  "update_id": 102,
                                  "message": {
                                    "message_id": 10,
                                    "message_thread_id": 42,
                                    "is_topic_message": true,
                                    "chat": {
                                      "id": -1001234567890,
                                      "type": "supergroup",
                                      "title": "Anode 运维群",
                                      "username": "anode_ops"
                                    },
                                    "text": "探针告警频道话题"
                                  }
                                },
                                {
                                  "update_id": 103,
                                  "message": {
                                    "message_id": 11,
                                    "message_thread_id": 88,
                                    "chat": {
                                      "id": -1001234567890,
                                      "type": "supergroup",
                                      "title": "Anode 运维群",
                                      "username": "anode_ops"
                                    },
                                    "text": "补货情报话题"
                                  }
                                },
                                {
                                  "update_id": 104,
                                  "message": {
                                    "message_id": 12,
                                    "message_thread_id": 999,
                                    "is_topic_message": false,
                                    "chat": {
                                      "id": -1001234567890,
                                      "type": "supergroup",
                                      "title": "Anode 运维群"
                                    },
                                    "text": "General topic reply"
                                  }
                                },
                                {
                                  "update_id": 105,
                                  "channel_post": {
                                    "message_id": 20,
                                    "chat": {
                                      "id": -100999888777,
                                      "type": "channel",
                                      "username": "vps_radar_channel"
                                    },
                                    "caption": "新补货播报"
                                  }
                                },
                                {
                                  "update_id": 106,
                                  "my_chat_member": {
                                    "chat": {
                                      "id": -400555666,
                                      "type": "group",
                                      "title": "监控小群"
                                    },
                                    "new_chat_member": {
                                      "status": "member"
                                    }
                                  }
                                }
                              ]
                            }
                            """.trimIndent(),
                        )

                    "/conflict/bot$token/getUpdates" -> MockResponse()
                        .setResponseCode(409)
                        .setBody("""{"ok":false,"error_code":409,"description":"Conflict: can't use getUpdates method while webhook is active"}""")

                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val store = AlertForwardingStore(
            storeFile = File(tempDir, "updates_store.json"),
            secretCipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey()),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val forwarder = AlertForwarderImpl(
            store = store,
            baseHttpClient = createPoisonedClient(),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        val baseUrl = server.url("").toString().trimEnd('/')
        val chats = forwarder.detectTelegramChats(botToken = token, apiBaseUrl = baseUrl).getOrThrow()

        // Verify POST JSON payload and cookie isolation
        val req = capturedRequest!!
        assertEquals("POST", req.method)
        assertNull(req.getHeader("Cookie"))
        assertNull(req.getHeader("x-csrf-token"))
        val reqJson = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
        assertEquals(30, reqJson["limit"]?.jsonPrimitive?.intOrNull)
        assertEquals(0, reqJson["timeout"]?.jsonPrimitive?.intOrNull)
        assertEquals(
            listOf("message", "edited_message", "channel_post", "my_chat_member"),
            reqJson["allowed_updates"]?.jsonArray?.map { it.jsonPrimitive.content },
        )

        // Expected 6 unique entries sorted newest-first:
        // 106: group (-400555666)
        // 105: channel (-100999888777) with @username title fallback
        // 104: supergroup general (-1001234567890, threadId=null because is_topic_message=false)
        // 103: supergroup topic 88 (-1001234567890, threadId=88)
        // 102: supergroup topic 42 (-1001234567890, threadId=42)
        // 101: private Alice Chen (10001, deduplicated over update 100 keeping latest preview)
        assertEquals(6, chats.size)

        assertEquals("-400555666", chats[0].chatId)
        assertEquals("监控小群", chats[0].title)
        assertEquals("group", chats[0].chatType)
        assertTrue(chats[0].lastMessagePreview.contains("member"))

        assertEquals("-100999888777", chats[1].chatId)
        assertEquals("@vps_radar_channel", chats[1].title)
        assertEquals("channel", chats[1].chatType)
        assertEquals("vps_radar_channel", chats[1].username)
        assertEquals("新补货播报", chats[1].lastMessagePreview)

        assertEquals("-1001234567890", chats[2].chatId)
        assertNull(chats[2].messageThreadId)
        assertEquals("General topic reply", chats[2].lastMessagePreview)

        assertEquals("-1001234567890", chats[3].chatId)
        assertEquals(88L, chats[3].messageThreadId)
        assertEquals("补货情报话题", chats[3].lastMessagePreview)

        assertEquals("-1001234567890", chats[4].chatId)
        assertEquals(42L, chats[4].messageThreadId)
        assertEquals("探针告警频道话题", chats[4].lastMessagePreview)

        assertEquals("10001", chats[5].chatId)
        assertEquals("Alice Chen", chats[5].title)
        assertEquals("private", chats[5].chatType)
        assertEquals("alice_c", chats[5].username)
        assertNull(chats[5].messageThreadId)
        assertEquals("latest edited private message", chats[5].lastMessagePreview)

        // Webhook conflict returns descriptive failure
        val conflict = forwarder.detectTelegramChats(
            botToken = token,
            apiBaseUrl = server.url("/conflict").toString(),
        )
        assertTrue(conflict.isFailure)
        assertTrue(conflict.exceptionOrNull()?.message?.contains("webhook is active") == true)
    }

    @Test
    fun `onboarding and test notification enforce SSRF protection on custom apiBaseUrl and DNS rebinding`() = runTest {
        val store = AlertForwardingStore(
            storeFile = File(tempDir, "ssrf_store.json"),
            secretCipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey()),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val prodForwarder = AlertForwarderImpl(
            store = store,
            baseHttpClient = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build(),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
            allowLoopbackTargets = false,
            allowPrivateNetworkTargets = false,
        )
        val token = "123456:SsrfTestToken"
        val loopbackUrl = server.url("").toString().trimEnd('/')

        assertTrue(prodForwarder.verifyTelegramBot(token, loopbackUrl).isFailure)
        assertTrue(prodForwarder.detectTelegramChats(token, loopbackUrl).isFailure)
        val testRes = prodForwarder.sendTelegramTestNotification(
            telegramConfig = TelegramForwardConfig(
                enabled = false,
                botToken = token,
                chatId = "12345",
                apiBaseUrl = loopbackUrl,
            ),
        )
        assertFalse(testRes.success)
        assertEquals(0, server.requestCount)

        // DNS rebinding to 169.254.169.254 metadata address blocked by isolated client DNS guard
        val imdsAddress = InetAddress.getByAddress(byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte()))
        val rebindForwarder = AlertForwarderImpl(
            store = store,
            baseHttpClient = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build(),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
            allowLoopbackTargets = false,
            allowPrivateNetworkTargets = false,
            dnsResolver = Dns { listOf(imdsAddress) },
        )
        val rebindVerify = rebindForwarder.verifyTelegramBot(token, "https://tg-rebind.example")
        assertTrue(rebindVerify.isFailure)
        assertTrue(rebindVerify.exceptionOrNull()?.message?.contains("Blocked non-public alert target host") == true)
    }

    @Test
    fun `sendTelegramTestNotification tests unsaved draft config with sampleType and messageThreadId without mutating store`() = runTest {
        val token = "555666:TestNotifyToken"
        var recordedReq: RecordedRequest? = null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                recordedReq = request
                return MockResponse().setResponseCode(200).setBody("""{"ok":true,"result":{"message_id":77}}""")
            }
        }
        val store = AlertForwardingStore(
            storeFile = File(tempDir, "test_notify_store.json"),
            secretCipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey()),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val forwarder = AlertForwarderImpl(
            store = store,
            baseHttpClient = createPoisonedClient(),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
            clockMillis = { 1_765_000_000_000L },
        )

        val draftConfig = TelegramForwardConfig(
            enabled = false, // unsaved / not yet toggled on
            botToken = token,
            chatId = "-1004242",
            disableNotification = true,
            apiBaseUrl = server.url("/custom").toString(),
            messageThreadId = 19L,
        )
        val delivery = forwarder.sendTelegramTestNotification(
            telegramConfig = draftConfig,
            sampleType = TelegramNotificationType.SEEK_MAIL_OTP,
        )
        assertTrue(delivery.success)
        assertEquals(200, delivery.httpStatus)
        assertEquals(AlertForwarderImpl.CHANNEL_TELEGRAM, delivery.channelName)

        val req = recordedReq!!
        assertEquals("/custom/bot$token/sendMessage", req.path)
        assertNull(req.getHeader("Cookie"))
        val body = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
        assertEquals("-1004242", body["chat_id"]?.jsonPrimitive?.content)
        assertEquals(19L, body["message_thread_id"]?.jsonPrimitive?.longOrNull)
        assertTrue(body["text"]!!.jsonPrimitive.content.contains("482916"))

        // Store must remain untouched (still disabled)
        assertFalse(store.ensureLoaded().telegram.enabled)

        // Fallback to stored config + default ProbeRecovered when arguments are null
        store.updateConfig {
            it.copy(
                telegram = draftConfig.copy(messageThreadId = null),
            )
        }
        val fallbackDelivery = forwarder.sendTelegramTestNotification()
        assertTrue(fallbackDelivery.success)
        val fallbackBody = Json.parseToJsonElement(recordedReq.body.readUtf8()).jsonObject
        assertTrue(fallbackBody["text"]!!.jsonPrimitive.content.contains("Anode 测试通知"))
        assertNull(fallbackBody["message_thread_id"])
    }

    @Test
    fun `Telegram per-type filtering isolates SEEK_MAIL_OTP default off and splits RADAR and FORUM subtypes`() = runTest {
        val token = "333444:FilterToken"
        val sentTexts = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val text = Json.parseToJsonElement(request.body.readUtf8()).jsonObject["text"]!!.jsonPrimitive.content
                sentTexts += text
                return MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
            }
        }
        val store = AlertForwardingStore(
            storeFile = File(tempDir, "type_filter_store.json"),
            secretCipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey()),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val forwarder = AlertForwarderImpl(
            store = store,
            baseHttpClient = OkHttpClient(),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val baseUrl = server.url("").toString().trimEnd('/')

        // 1. Default custom types: SEEK_MAIL_OTP must be blocked by default, while FORUM_REPLY succeeds
        forwarder.updateConfig {
            AlertForwardingConfig(
                enabled = true,
                telegram = TelegramForwardConfig(
                    enabled = true,
                    botToken = token,
                    chatId = "1001",
                    apiBaseUrl = baseUrl,
                    useCustomNotificationTypes = true,
                ),
            )
        }
        assertTrue(forwarder.forward(TelegramNotificationType.SEEK_MAIL_OTP.sampleEvent()).isEmpty())
        assertEquals(1, forwarder.forward(TelegramNotificationType.FORUM_REPLY.sampleEvent()).size)

        // 2. Legacy mode with default enabledEvents also blocks SEEK_MAIL_OTP by default
        forwarder.updateConfig {
            AlertForwardingConfig(
                enabled = true,
                telegram = TelegramForwardConfig(
                    enabled = true,
                    botToken = token,
                    chatId = "1001",
                    apiBaseUrl = baseUrl,
                    useCustomNotificationTypes = false,
                ),
            )
        }
        assertTrue(forwarder.forward(TelegramNotificationType.SEEK_MAIL_OTP.sampleEvent()).isEmpty())

        // 3. Split subtypes within shared categories (RADAR_HIT -> keyword vs tracked reply; FORUM_INTERACTION -> reply vs mention)
        forwarder.updateConfig {
            AlertForwardingConfig(
                enabled = true,
                enabledEvents = emptySet(),
                telegram = TelegramForwardConfig(
                    enabled = true,
                    botToken = token,
                    chatId = "1001",
                    apiBaseUrl = baseUrl,
                    useCustomNotificationTypes = true,
                    selectedNotificationTypes = setOf(
                        TelegramNotificationType.RADAR_KEYWORD_HIT,
                        TelegramNotificationType.FORUM_MENTION,
                        TelegramNotificationType.SEEK_MAIL_OTP,
                    ),
                ),
            )
        }
        assertEquals(1, forwarder.forward(TelegramNotificationType.RADAR_KEYWORD_HIT.sampleEvent()).size)
        assertTrue(forwarder.forward(TelegramNotificationType.RADAR_TRACKED_REPLY.sampleEvent()).isEmpty())
        assertEquals(1, forwarder.forward(TelegramNotificationType.FORUM_MENTION.sampleEvent()).size)
        assertTrue(forwarder.forward(TelegramNotificationType.FORUM_REPLY.sampleEvent()).isEmpty())
        assertEquals(1, forwarder.forward(TelegramNotificationType.SEEK_MAIL_OTP.sampleEvent()).size)

        assertEquals(4, sentTexts.size)
        assertTrue(sentTexts.last().contains("482916"))
    }

    @Test
    fun `AlertForwardingStore encrypts custom apiBaseUrl and botToken, persists empty type selection, and loads legacy JSON`() = runTest {
        val storeFile = File(tempDir, "tg_store_v2.json")
        val cipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey())
        val store = AlertForwardingStore(
            storeFile = storeFile,
            secretCipher = cipher,
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        store.updateConfig {
            AlertForwardingConfig(
                enabled = true,
                telegram = TelegramForwardConfig(
                    enabled = true,
                    botToken = "777888:Secret_Tg_Token",
                    chatId = "-100777888",
                    disableNotification = true,
                    apiBaseUrl = "https://secret-tg-proxy.workers.dev/private-path/",
                    messageThreadId = 55L,
                    botUsername = "@anode_ops_bot",
                    chatTitle = "Anode Ops",
                    useCustomNotificationTypes = true,
                    selectedNotificationTypes = emptySet(),
                ),
            )
        }

        val rawDisk = storeFile.readText(Charsets.UTF_8)
        assertFalse("botToken must be encrypted on disk", rawDisk.contains("Secret_Tg_Token"))
        assertFalse("custom apiBaseUrl must be encrypted on disk", rawDisk.contains("secret-tg-proxy.workers.dev"))
        assertTrue(rawDisk.contains("v1:sw:"))

        val reloaded = AlertForwardingStore(
            storeFile = storeFile,
            secretCipher = cipher,
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        ).ensureLoaded()
        assertEquals("777888:Secret_Tg_Token", reloaded.telegram.botToken)
        assertEquals("https://secret-tg-proxy.workers.dev/private-path", reloaded.telegram.apiBaseUrl)
        assertEquals(55L, reloaded.telegram.messageThreadId)
        assertEquals("anode_ops_bot", reloaded.telegram.botUsername)
        assertEquals("Anode Ops", reloaded.telegram.chatTitle)
        assertTrue(reloaded.telegram.useCustomNotificationTypes)
        assertEquals(emptySet<TelegramNotificationType>(), reloaded.telegram.selectedNotificationTypes)

        // Legacy v1 JSON (missing all new Telegram fields) loads cleanly with safe defaults
        val legacyFile = File(tempDir, "legacy_v1_alert.json")
        legacyFile.writeText(
            """
            {
              "schemaVersion": 1,
              "enabled": true,
              "enabledEvents": ["PROBE_OFFLINE", "RADAR_HIT", "UNKNOWN_FUTURE_CAT"],
              "telegramEnabled": true,
              "telegramBotTokenEncrypted": "${cipher.encrypt("123:LegacyToken")}",
              "telegramChatId": "9090",
              "telegramDisableNotification": true
            }
            """.trimIndent(),
            Charsets.UTF_8,
        )
        val legacyLoaded = AlertForwardingStore(
            storeFile = legacyFile,
            secretCipher = cipher,
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        ).ensureLoaded()
        assertEquals(setOf(AlertEventCategory.PROBE_OFFLINE, AlertEventCategory.RADAR_HIT), legacyLoaded.enabledEvents)
        assertEquals("123:LegacyToken", legacyLoaded.telegram.botToken)
        assertEquals(TelegramForwardConfig.DEFAULT_API_BASE_URL, legacyLoaded.telegram.apiBaseUrl)
        assertNull(legacyLoaded.telegram.messageThreadId)
        assertFalse(legacyLoaded.telegram.useCustomNotificationTypes)
        assertEquals(TelegramNotificationType.DEFAULT_ENABLED, legacyLoaded.telegram.selectedNotificationTypes)
    }

    @Test
    fun `EncryptedBackupModels AlertForwardingBackupDto round-trips all Telegram fields and stays legacy-compatible`() {
        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
        val original = AlertForwardingConfig(
            enabled = true,
            enabledEvents = setOf(AlertEventCategory.PROBE_OFFLINE, AlertEventCategory.FORUM_INTERACTION),
            telegram = TelegramForwardConfig(
                enabled = true,
                botToken = "123456:Backup_Token",
                chatId = "-100888999",
                disableNotification = true,
                apiBaseUrl = "https://tg-relay.example.com/v1/",
                messageThreadId = 73L,
                botUsername = "@anode_backup_bot",
                chatTitle = "Ops Topic",
                useCustomNotificationTypes = true,
                selectedNotificationTypes = setOf(
                    TelegramNotificationType.FORUM_REPLY,
                    TelegramNotificationType.SEEK_MAIL_OTP,
                ),
            ),
        )

        val encoded = json.encodeToString(original.toBackupDto())
        val restored = json.decodeFromString<AlertForwardingBackupDto>(encoded).toDomain()

        assertTrue(restored.enabled)
        assertEquals(original.enabledEvents, restored.enabledEvents)
        assertEquals("123456:Backup_Token", restored.telegram.botToken)
        assertEquals("-100888999", restored.telegram.chatId)
        assertTrue(restored.telegram.disableNotification)
        assertEquals("https://tg-relay.example.com/v1", restored.telegram.apiBaseUrl)
        assertEquals(73L, restored.telegram.messageThreadId)
        assertEquals("anode_backup_bot", restored.telegram.botUsername)
        assertEquals("Ops Topic", restored.telegram.chatTitle)
        assertTrue(restored.telegram.useCustomNotificationTypes)
        assertEquals(
            setOf(TelegramNotificationType.FORUM_REPLY, TelegramNotificationType.SEEK_MAIL_OTP),
            restored.telegram.selectedNotificationTypes,
        )

        // Explicitly empty selectedNotificationTypes round-trips as emptySet (not reset to defaults)
        val emptySelectedEncoded = json.encodeToString(
            original.copy(telegram = original.telegram.copy(selectedNotificationTypes = emptySet())).toBackupDto(),
        )
        val emptySelectedRestored = json.decodeFromString<AlertForwardingBackupDto>(emptySelectedEncoded).toDomain()
        assertEquals(emptySet<TelegramNotificationType>(), emptySelectedRestored.telegram.selectedNotificationTypes)

        // Legacy v2 backup JSON (without new Telegram fields) decodes cleanly with defaults
        val legacyBackupJson = """
            {
              "enabled": true,
              "enabledEvents": ["PROBE_OFFLINE"],
              "telegram": {
                "enabled": true,
                "botToken": "111:LegacyV2Token",
                "chatId": "555",
                "disableNotification": false
              }
            }
        """.trimIndent()
        val legacyRestored = json.decodeFromString<AlertForwardingBackupDto>(legacyBackupJson).toDomain()
        assertEquals(TelegramForwardConfig.DEFAULT_API_BASE_URL, legacyRestored.telegram.apiBaseUrl)
        assertNull(legacyRestored.telegram.messageThreadId)
        assertFalse(legacyRestored.telegram.useCustomNotificationTypes)
        assertEquals(TelegramNotificationType.DEFAULT_ENABLED, legacyRestored.telegram.selectedNotificationTypes)

        // Invalid apiBaseUrl inside backup DTO is safely sanitized back to default
        val badUrlBackupJson = """
            {
              "enabled": true,
              "telegram": {
                "enabled": true,
                "botToken": "111:Token",
                "chatId": "555",
                "apiBaseUrl": "javascript:alert(1)"
              }
            }
        """.trimIndent()
        val badUrlRestored = json.decodeFromString<AlertForwardingBackupDto>(badUrlBackupJson).toDomain()
        assertEquals(TelegramForwardConfig.DEFAULT_API_BASE_URL, badUrlRestored.telegram.apiBaseUrl)
    }
}
