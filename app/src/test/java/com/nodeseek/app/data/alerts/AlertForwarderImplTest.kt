package com.nodeseek.app.data.alerts

import com.nodeseek.app.data.local.SoftwareSettingsSecretCipher
import com.nodeseek.app.domain.alerts.AlertErrorSanitizer
import com.nodeseek.app.domain.alerts.AlertEventCategory
import com.nodeseek.app.domain.alerts.AlertForwardingChannel
import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.alerts.BarkForwardConfig
import com.nodeseek.app.domain.alerts.ChannelDeliveryDiagnostic
import com.nodeseek.app.domain.alerts.ForwardableAlertEvent
import com.nodeseek.app.domain.alerts.TelegramForwardConfig
import com.nodeseek.app.domain.alerts.TelegramNotificationType
import com.nodeseek.app.domain.alerts.WebhookForwardConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
class AlertForwarderImplTest {

    private lateinit var tempDir: File
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("alert_forwarder_test").toFile()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
        tempDir.deleteRecursively()
    }

    @Test
    fun `AlertForwardingStore encrypts secrets on disk and round-trips cleanly`() = runTest {
        val storeFile = File(tempDir, "alert_forwarding_config.json")
        val cipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey())
        val store = AlertForwardingStore(
            storeFile = storeFile,
            secretCipher = cipher,
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        store.updateConfig {
            AlertForwardingConfig(
                enabled = true,
                enabledEvents = setOf(AlertEventCategory.PROBE_OFFLINE, AlertEventCategory.RESTOCK_AVAILABLE),
                telegram = TelegramForwardConfig(
                    enabled = true,
                    botToken = "999999:SuperSecretBotToken",
                    chatId = "-100112233",
                ),
                bark = BarkForwardConfig(
                    enabled = true,
                    serverUrl = "https://bark.example.com",
                    deviceKey = "SuperSecretBarkKey",
                ),
                webhook = WebhookForwardConfig(
                    enabled = true,
                    url = "https://webhook.example.com/secret-path",
                    secretValue = "SuperSecretWebhookHmac",
                ),
            )
        }

        val rawJson = storeFile.readText(Charsets.UTF_8)
        assertFalse(rawJson.contains("SuperSecretBotToken"))
        assertFalse(rawJson.contains("SuperSecretBarkKey"))
        assertFalse(rawJson.contains("https://webhook.example.com/secret-path"))
        assertFalse(rawJson.contains("SuperSecretWebhookHmac"))
        assertTrue(rawJson.contains("v1:sw:"))

        val reloadedStore = AlertForwardingStore(
            storeFile = storeFile,
            secretCipher = cipher,
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val loaded = reloadedStore.ensureLoaded()
        assertTrue(loaded.enabled)
        assertEquals("999999:SuperSecretBotToken", loaded.telegram.botToken)
        assertEquals("SuperSecretBarkKey", loaded.bark.deviceKey)
        assertEquals("https://webhook.example.com/secret-path", loaded.webhook.url)
        assertEquals("SuperSecretWebhookHmac", loaded.webhook.secretValue)
        assertEquals(setOf(AlertEventCategory.PROBE_OFFLINE, AlertEventCategory.RESTOCK_AVAILABLE), loaded.enabledEvents)
    }

    @Test
    fun `AlertForwarderImpl strips cookies, interceptors, and redirects while isolating partial failures`() = runTest {
        val store = AlertForwardingStore(
            storeFile = File(tempDir, "fwd_http.json"),
            secretCipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey()),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        val poisonedBaseClient = OkHttpClient.Builder()
            .cookieJar(object : CookieJar {
                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
                override fun loadForRequest(url: HttpUrl): List<Cookie> = listOf(
                    Cookie.Builder()
                        .name("session")
                        .value("nodeseek_secret_cookie")
                        .domain(url.host)
                        .build(),
                )
            })
            .followRedirects(true)
            .followSslRedirects(true)
            .addInterceptor(Interceptor { chain ->
                chain.proceed(
                    chain.request().newBuilder()
                        .header("x-csrf-token", "leaked_csrf")
                        .build(),
                )
            })
            .build()

        val recorded = mutableListOf<RecordedRequest>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                recorded += request
                return when (request.path) {
                    "/push" -> MockResponse().setResponseCode(500).setBody("""{"message":"bark down"}""")
                    "/hook-ok" -> MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                    "/hook-redirect" -> MockResponse().setResponseCode(302).addHeader("Location", "/should-not-follow")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val forwarder = AlertForwarderImpl(
            store = store,
            baseHttpClient = poisonedBaseClient,
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        assertEquals(CookieJar.NO_COOKIES, forwarder.httpClient.cookieJar)
        assertFalse(forwarder.httpClient.followRedirects)
        assertFalse(forwarder.httpClient.followSslRedirects)
        assertTrue(forwarder.httpClient.interceptors.isEmpty())
        assertTrue(forwarder.httpClient.networkInterceptors.isEmpty())

        // Master switch disabled -> forward returns emptyList without network calls
        val probeEvent = ForwardableAlertEvent.ProbeOffline("Panel", "SG-1", "p1:1")
        assertTrue(forwarder.forward(probeEvent).isEmpty())
        assertEquals(0, recorded.size)

        // Enable master switch with PROBE_OFFLINE only, Bark (500) + Webhook (200)
        forwarder.updateConfig {
            AlertForwardingConfig(
                enabled = true,
                enabledEvents = setOf(AlertEventCategory.PROBE_OFFLINE),
                bark = BarkForwardConfig(
                    enabled = true,
                    serverUrl = server.url("").toString().trimEnd('/'),
                    deviceKey = "dk_1",
                ),
                webhook = WebhookForwardConfig(
                    enabled = true,
                    url = server.url("/hook-ok").toString(),
                    secretValue = "wh_sec",
                ),
            )
        }

        // Disabled event category -> skipped
        assertTrue(forwarder.forward(ForwardableAlertEvent.ProbeRecovered("Panel", "SG-1", "p1:1")).isEmpty())
        assertEquals(0, recorded.size)

        // Enabled event -> dispatches Bark (fails 500) and Webhook (succeeds 200) in parallel
        val results = forwarder.forward(probeEvent)
        assertEquals(2, results.size)
        val barkRes = results.first { it.channelName == AlertForwarderImpl.CHANNEL_BARK }
        val hookRes = results.first { it.channelName == AlertForwarderImpl.CHANNEL_WEBHOOK }
        assertFalse(barkRes.success)
        assertEquals(500, barkRes.httpStatus)
        assertEquals("bark down", barkRes.errorMessage)
        assertTrue(hookRes.success)
        assertEquals(200, hookRes.httpStatus)

        // Verify zero cookies and zero NodeSeek CSRF headers leaked
        assertEquals(2, recorded.size)
        recorded.forEach { req ->
            assertNull(req.getHeader("Cookie"))
            assertNull(req.getHeader("x-csrf-token"))
        }

        // Redirect (302) must NOT be followed
        forwarder.updateConfig {
            it.copy(
                bark = it.bark.copy(enabled = false),
                webhook = it.webhook.copy(url = server.url("/hook-redirect").toString()),
            )
        }
        val redirectResults = forwarder.sendTestAlert()
        assertEquals(1, redirectResults.size)
        assertFalse(redirectResults.single().success)
        assertEquals(302, redirectResults.single().httpStatus)
        assertFalse(recorded.any { it.path == "/should-not-follow" })
    }

    @Test
    fun `AlertForwardingStore encrypts webhook customHeaders on disk and blocks loopback SSRF in production mode`() = runTest {
        val storeFile = File(tempDir, "alerts_encrypted_headers.json")
        val cipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey())
        val store = AlertForwardingStore(
            storeFile = storeFile,
            secretCipher = cipher,
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        store.updateConfig {
            AlertForwardingConfig(
                enabled = true,
                webhook = WebhookForwardConfig(
                    enabled = true,
                    url = "https://hooks.example.com/notify",
                    secretValue = "top-secret-hmac",
                    customHeaders = mapOf(
                        "X-Api-Key" to "super-secret-custom-header-value",
                    ),
                ),
            )
        }
        val rawDiskJson = storeFile.readText(Charsets.UTF_8)
        assertFalse("Disk JSON must not leak plaintext custom header secret", rawDiskJson.contains("super-secret-custom-header-value"))
        assertTrue(rawDiskJson.contains("webhookCustomHeadersEncrypted"))

        val reloadedStore = AlertForwardingStore(
            storeFile = storeFile,
            secretCipher = cipher,
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val loaded = reloadedStore.ensureLoaded()
        assertEquals("super-secret-custom-header-value", loaded.webhook.customHeaders["X-Api-Key"])

        // Legacy plaintext migration on load
        val legacyFile = File(tempDir, "alerts_legacy_plaintext.json")
        legacyFile.writeText(
            """{"enabled":true,"webhookEnabled":true,"webhookCustomHeaders":{"Authorization":"Bearer legacy-secret"}}""",
            Charsets.UTF_8,
        )
        val legacyStore = AlertForwardingStore(
            storeFile = legacyFile,
            secretCipher = cipher,
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val migrated = legacyStore.ensureLoaded()
        assertEquals("Bearer legacy-secret", migrated.webhook.customHeaders["Authorization"])
        assertFalse("Migrated file must scrub legacy plaintext secret", legacyFile.readText(Charsets.UTF_8).contains("Bearer legacy-secret"))

        // Production AlertForwarderImpl (allowLoopbackTargets = false) rejects loopback Webhook URLs without hitting MockWebServer
        val prodForwarder = AlertForwarderImpl(
            store = store,
            baseHttpClient = OkHttpClient(),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
            allowLoopbackTargets = false,
        )
        prodForwarder.updateConfig {
            it.copy(
                webhook = it.webhook.copy(url = server.url("/ssrf-probe").toString()),
            )
        }
        val res = prodForwarder.sendTestAlert()
        assertEquals(1, res.size)
        assertFalse(res.single().success)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `AlertForwarderImpl DNS SSRF guard blocks NAT64 metadata IPv6 answers`() = runTest {
        val store = AlertForwardingStore(
            storeFile = File(tempDir, "alerts_nat64_dns.json"),
            secretCipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey()),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        // 64:ff9b::169.254.169.254 -> 0064:ff9b:0000:0000:0000:0000:a9fe:a9fe
        val nat64MetadataAddress = InetAddress.getByAddress(
            byteArrayOf(
                0x00, 0x64, 0xFF.toByte(), 0x9B.toByte(),
                0x00, 0x00, 0x00, 0x00,
                0x00, 0x00, 0x00, 0x00,
                169.toByte(), 254.toByte(), 169.toByte(), 254.toByte(),
            ),
        )
        val rebindingDns = Dns { hostname ->
            assertEquals("evil-rebind.example", hostname)
            listOf(nat64MetadataAddress)
        }
        val forwarder = AlertForwarderImpl(
            store = store,
            baseHttpClient = OkHttpClient.Builder()
                .proxy(java.net.Proxy.NO_PROXY)
                .build(),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
            allowLoopbackTargets = false,
            allowPrivateNetworkTargets = false,
            dnsResolver = rebindingDns,
        )
        forwarder.updateConfig {
            AlertForwardingConfig(
                enabled = true,
                webhook = WebhookForwardConfig(
                    enabled = true,
                    url = "https://evil-rebind.example/hook",
                ),
            )
        }

        val results = forwarder.sendTestAlert()
        assertEquals(1, results.size)
        val result = results.single()
        assertFalse("DNS answer returning 64:ff9b::169.254.169.254 must be blocked", result.success)
        assertTrue(
            "Expected SSRF DNS block error, got: ${result.errorMessage}",
            result.errorMessage?.contains("Blocked non-public alert target host") == true,
        )
    }

    @Test
    fun `AlertForwarderImpl DNS SSRF guard blocks NAT64 64_ff9b_1 slash-56 and slash-64 answers under production flags`() = runTest {
        val store = AlertForwardingStore(
            storeFile = File(tempDir, "alerts_nat64_local_dns.json"),
            secretCipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey()),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        // /64 IMDS: 64:ff9b:1:aaaa:00a9:fea9:fe00::
        val nat64Slash64Imds = InetAddress.getByAddress(
            byteArrayOf(
                0x00, 0x64, 0xFF.toByte(), 0x9B.toByte(),
                0x00, 0x01, 0xAA.toByte(), 0xAA.toByte(),
                0x00, 169.toByte(), 254.toByte(), 169.toByte(),
                254.toByte(), 0x00, 0x00, 0x00,
            ),
        )
        // /56 Loopback: 64:ff9b:1:aa7f:0000:0100::
        val nat64Slash56Loopback = InetAddress.getByAddress(
            byteArrayOf(
                0x00, 0x64, 0xFF.toByte(), 0x9B.toByte(),
                0x00, 0x01, 0xAA.toByte(), 0x7F,
                0x00, 0x00, 0x00, 0x01,
                0x00, 0x00, 0x00, 0x00,
            ),
        )

        var currentAnswer = nat64Slash64Imds
        val forwarder = AlertForwarderImpl(
            store = store,
            baseHttpClient = OkHttpClient.Builder()
                .proxy(java.net.Proxy.NO_PROXY)
                .build(),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
            allowLoopbackTargets = false,
            allowPrivateNetworkTargets = true,
            dnsResolver = Dns { listOf(currentAnswer) },
        )
        forwarder.updateConfig {
            AlertForwardingConfig(
                enabled = true,
                webhook = WebhookForwardConfig(
                    enabled = true,
                    url = "https://rebind.example/hook",
                ),
            )
        }

        val imdsResult = forwarder.sendTestAlert().single()
        assertFalse("DNS answer returning 64:ff9b:1:aaaa:00a9:fea9:fe00:: must be blocked", imdsResult.success)
        assertTrue(
            "Expected SSRF DNS block error, got: ${imdsResult.errorMessage}",
            imdsResult.errorMessage?.contains("Blocked non-public alert target host") == true,
        )

        currentAnswer = nat64Slash56Loopback
        val loopResult = forwarder.sendTestAlert().single()
        assertFalse("DNS answer returning 64:ff9b:1:aa7f:0000:0100:: must be blocked", loopResult.success)
        assertTrue(
            "Expected SSRF DNS block error, got: ${loopResult.errorMessage}",
            loopResult.errorMessage?.contains("Blocked non-public alert target host") == true,
        )

        // Non-zero-prefix /96 under 64:ff9b:1::/48 -> 64:ff9b:1:0:dead::169.254.169.254
        currentAnswer = InetAddress.getByAddress(
            byteArrayOf(
                0x00, 0x64, 0xFF.toByte(), 0x9B.toByte(),
                0x00, 0x01, 0x00, 0x00,
                0xDE.toByte(), 0xAD.toByte(), 0x00, 0x00,
                169.toByte(), 254.toByte(), 169.toByte(), 254.toByte(),
            ),
        )
        val nonZeroB8ImdsResult = forwarder.sendTestAlert().single()
        assertFalse("DNS answer returning 64:ff9b:1:0:dead::169.254.169.254 must be blocked", nonZeroB8ImdsResult.success)
        assertTrue(
            "Expected SSRF DNS block error, got: ${nonZeroB8ImdsResult.errorMessage}",
            nonZeroB8ImdsResult.errorMessage?.contains("Blocked non-public alert target host") == true,
        )

        // Zero b[8] with non-zero 6..11 /96 -> 64:ff9b:1:101:1::127.0.0.1
        currentAnswer = InetAddress.getByAddress(
            byteArrayOf(
                0x00, 0x64, 0xFF.toByte(), 0x9B.toByte(),
                0x00, 0x01, 0x01, 0x01,
                0x00, 0x01, 0x00, 0x00,
                127, 0, 0, 1,
            ),
        )
        val zeroB8NonZeroPrefixLoopResult = forwarder.sendTestAlert().single()
        assertFalse("DNS answer returning 64:ff9b:1:101:1::127.0.0.1 must be blocked", zeroB8NonZeroPrefixLoopResult.success)
        assertTrue(
            "Expected SSRF DNS block error, got: ${zeroB8NonZeroPrefixLoopResult.errorMessage}",
            zeroB8NonZeroPrefixLoopResult.errorMessage?.contains("Blocked non-public alert target host") == true,
        )
    }

    @Test
    fun `AlertForwarderImpl detects Bark HTTP 200 JSON business error codes cleanly`() = runTest {
        val store = AlertForwardingStore(
            storeFile = File(tempDir, "bark_err.json"),
            secretCipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey()),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/push" -> MockResponse().setResponseCode(200)
                    .setBody("""{"code":400,"message":"failed to get device token"}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        val forwarder = AlertForwarderImpl(
            store = store,
            baseHttpClient = OkHttpClient(),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        forwarder.updateConfig {
            AlertForwardingConfig(
                enabled = true,
                bark = BarkForwardConfig(
                    enabled = true,
                    serverUrl = server.url("/push").toString(),
                    deviceKey = "invalid_key",
                ),
            )
        }
        val result = forwarder.sendTestAlert().single()
        assertFalse("Bark code=400 on HTTP 200 must report failure", result.success)
        assertEquals(200, result.httpStatus)
        assertEquals("failed to get device token", result.errorMessage)
    }

    @Test
    fun `AlertForwarderImpl dispatches Telegram custom types independently from Bark and Webhook global categories`() = runTest {
        val store = AlertForwardingStore(
            storeFile = File(tempDir, "per_channel_filter.json"),
            secretCipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey()),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val paths = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                paths += request.path.orEmpty()
                return MockResponse().setResponseCode(200).setBody("""{"ok":true,"code":200}""")
            }
        }
        val forwarder = AlertForwarderImpl(
            store = store,
            baseHttpClient = OkHttpClient(),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val baseUrl = server.url("").toString().trimEnd('/')
        forwarder.updateConfig {
            AlertForwardingConfig(
                enabled = true,
                enabledEvents = setOf(AlertEventCategory.PROBE_OFFLINE),
                telegram = TelegramForwardConfig(
                    enabled = true,
                    botToken = "123456:CustomFilterToken",
                    chatId = "777",
                    apiBaseUrl = baseUrl,
                    useCustomNotificationTypes = true,
                    selectedNotificationTypes = setOf(TelegramNotificationType.FORUM_REPLY),
                ),
                bark = BarkForwardConfig(
                    enabled = true,
                    serverUrl = baseUrl,
                    deviceKey = "dk_filter",
                ),
            )
        }

        // ForumReply: Telegram accepts via custom type; Bark skips because FORUM_INTERACTION !in enabledEvents
        val replyResults = forwarder.forward(
            ForwardableAlertEvent.ForumReply(
                notificationId = 1L,
                senderName = "alice",
                topicId = 100L,
                topicTitle = "Hello",
            ),
        )
        assertEquals(1, replyResults.size)
        assertEquals(AlertForwarderImpl.CHANNEL_TELEGRAM, replyResults.single().channelName)
        assertTrue(replyResults.single().success)

        // ProbeOffline: Bark accepts via enabledEvents; Telegram skips because PROBE_OFFLINE !in selectedNotificationTypes
        val offlineResults = forwarder.forward(
            ForwardableAlertEvent.ProbeOffline("Panel", "HK-1", "p1:1"),
        )
        assertEquals(1, offlineResults.size)
        assertEquals(AlertForwarderImpl.CHANNEL_BARK, offlineResults.single().channelName)
        assertTrue(offlineResults.single().success)

        assertEquals(listOf("/bot123456:CustomFilterToken/sendMessage", "/push"), paths)
    }

    @Test
    fun `AlertForwarderImpl records diagnostics per channel, persists across restart, hides OTP codes, and clears alerts`() = runTest {
        val storeFile = File(tempDir, "diag_persist.json")
        val cipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey())
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val store = AlertForwardingStore(
            storeFile = storeFile,
            secretCipher = cipher,
            ioDispatcher = dispatcher,
        )

        var tgShouldFail = true
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path?.contains("/sendMessage") == true -> if (tgShouldFail) {
                    MockResponse().setResponseCode(502).setBody("""{"ok":false,"description":"Bad Gateway upstream"}""")
                } else {
                    MockResponse().setResponseCode(200).setBody("""{"ok":true,"result":{"message_id":99}}""")
                }
                request.path == "/push" -> MockResponse().setResponseCode(500).setBody("""{"code":500,"message":"bark outage"}""")
                request.path == "/hook" -> MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                else -> MockResponse().setResponseCode(404)
            }
        }

        var fakeClock = 1_765_000_010_000L
        val forwarder = AlertForwarderImpl(
            store = store,
            baseHttpClient = OkHttpClient(),
            ioDispatcher = dispatcher,
            clockMillis = { fakeClock },
        )
        val baseUrl = server.url("").toString().trimEnd('/')
        forwarder.updateConfig {
            AlertForwardingConfig(
                enabled = true,
                enabledEvents = AlertEventCategory.entries.toSet(),
                telegram = TelegramForwardConfig(
                    enabled = true,
                    botToken = "123456:DiagTokenSecret",
                    chatId = "10086",
                    apiBaseUrl = baseUrl,
                    useCustomNotificationTypes = true,
                    selectedNotificationTypes = TelegramNotificationType.entries.toSet(),
                ),
                bark = BarkForwardConfig(
                    enabled = true,
                    serverUrl = baseUrl,
                    deviceKey = "BarkDiagDeviceKey",
                ),
                webhook = WebhookForwardConfig(
                    enabled = true,
                    url = "$baseUrl/hook",
                    secretValue = "WebhookDiagSecret",
                ),
            )
        }

        // Dispatch an OTP event -> Telegram fails, Bark fails, Webhook succeeds; OTP code must NEVER hit disk
        val results = forwarder.forward(
            ForwardableAlertEvent.SeekMailOtpFound(
                code = "948271",
                sender = "security@example.com",
                subject = "Your login code 948271",
            ),
        )
        assertEquals(3, results.size)

        val diagAfterFail = forwarder.diagnosticsFlow.value
        assertTrue(diagAfterFail.telegram.hasActiveFailure)
        assertEquals(fakeClock, diagAfterFail.telegram.lastFailureAtEpochMillis)
        assertEquals(0L, diagAfterFail.telegram.lastSuccessAtEpochMillis)
        assertEquals("Bad Gateway upstream", diagAfterFail.telegram.lastErrorSummary)
        assertEquals("Seek 邮箱验证码", diagAfterFail.telegram.lastEventTitleOrType)

        assertTrue(diagAfterFail.bark.hasActiveFailure)
        assertEquals("bark outage", diagAfterFail.bark.lastErrorSummary)

        assertFalse(diagAfterFail.webhook.hasActiveFailure)
        assertEquals(fakeClock, diagAfterFail.webhook.lastSuccessAtEpochMillis)
        assertNull(diagAfterFail.webhook.lastErrorSummary)

        val rawDisk = storeFile.readText(Charsets.UTF_8)
        assertFalse("OTP code must never be persisted inside diagnostics", rawDisk.contains("948271"))

        // Cold restart: reload from disk into a fresh AlertForwardingStore instance
        val reloadedStore = AlertForwardingStore(
            storeFile = storeFile,
            secretCipher = cipher,
            ioDispatcher = dispatcher,
        )
        val reloadedDiag = reloadedStore.ensureDiagnosticsLoaded()
        assertTrue(reloadedDiag.telegram.hasActiveFailure)
        assertEquals("Bad Gateway upstream", reloadedDiag.telegram.lastErrorSummary)
        assertTrue(reloadedDiag.bark.hasActiveFailure)
        assertEquals(fakeClock, reloadedDiag.webhook.lastSuccessAtEpochMillis)

        // Telegram recovers via test notification at a later timestamp -> clears Telegram active failure
        tgShouldFail = false
        fakeClock += 60_000L
        val retestRes = forwarder.sendTelegramTestNotification(sampleType = TelegramNotificationType.FORUM_REPLY)
        assertTrue(retestRes.success)
        val diagAfterRecover = forwarder.diagnosticsFlow.value
        assertFalse(diagAfterRecover.telegram.hasActiveFailure)
        assertEquals(fakeClock, diagAfterRecover.telegram.lastSuccessAtEpochMillis)
        assertNull(diagAfterRecover.telegram.lastErrorSummary)
        assertTrue(diagAfterRecover.telegram.lastEventTitleOrType.contains("帖子回复"))
        assertTrue("Bark failure must remain until cleared or recovered", diagAfterRecover.bark.hasActiveFailure)

        // Clear Bark alert -> active failure cleared while webhook success stays intact
        forwarder.clearDeliveryDiagnostics(AlertForwardingChannel.BARK)
        val diagAfterClear = forwarder.diagnosticsFlow.value
        assertFalse(diagAfterClear.bark.hasActiveFailure)
        assertEquals(0L, diagAfterClear.bark.lastFailureAtEpochMillis)
        assertNull(diagAfterClear.bark.lastErrorSummary)
        assertEquals(1_765_000_010_000L, diagAfterClear.webhook.lastSuccessAtEpochMillis)
    }

    @Test
    fun `AlertForwarderImpl and AlertForwardingStore strictly redact Bot Token, Bark key, Webhook query secrets, and truncate errors`() = runTest {
        val storeFile = File(tempDir, "diag_redact.json")
        val cipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey())
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val store = AlertForwardingStore(
            storeFile = storeFile,
            secretCipher = cipher,
            ioDispatcher = dispatcher,
        )

        val tgSecretHalf = "AAH_VerySecretBotPart99"
        val tgToken = "888777666:$tgSecretHalf"
        val barkKey = "SuperSecretBarkDeviceKey42"
        val webhookQueryToken = "DingTalkAccessTokenSecret88"
        val webhookSigSecret = "QuerySigSecret77"
        val webhookPathToken = "DiscordSecretPathToken9988"
        val webhookHmacSecret = "TopSecretWebhookHmac55"
        val customBearerSecret = "CustomHeaderBearerToken66"
        val baseUrl = server.url("").toString().trimEnd('/')
        val webhookUrl = "$baseUrl/api/webhooks/12345/$webhookPathToken?access_token=$webhookQueryToken&sig=$webhookSigSecret"

        val noisyPadding = "x".repeat(260)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path?.contains("/sendMessage") == true || request.path?.contains("/getMe") == true ->
                    MockResponse().setResponseCode(500).setBody(
                        "Proxy error for $baseUrl/bot$tgToken/sendMessage raw=$tgToken $noisyPadding",
                    )
                request.path == "/push" ->
                    MockResponse().setResponseCode(500).setBody(
                        """{"code":500,"message":"Failed https://api.day.app/$barkKey/title device_key=$barkKey"}""",
                    )
                request.path?.startsWith("/api/webhooks/") == true ->
                    MockResponse().setResponseCode(500).setBody(
                        "Failed $webhookUrl X-Anode-Secret: $webhookHmacSecret Authorization: Bearer $customBearerSecret",
                    )
                else -> MockResponse().setResponseCode(404)
            }
        }

        val forwarder = AlertForwarderImpl(
            store = store,
            baseHttpClient = OkHttpClient(),
            ioDispatcher = dispatcher,
            clockMillis = { 1_765_000_500_000L },
        )
        forwarder.updateConfig {
            AlertForwardingConfig(
                enabled = true,
                enabledEvents = setOf(AlertEventCategory.PROBE_OFFLINE),
                telegram = TelegramForwardConfig(
                    enabled = true,
                    botToken = tgToken,
                    chatId = "-100123",
                    apiBaseUrl = baseUrl,
                ),
                bark = BarkForwardConfig(
                    enabled = true,
                    serverUrl = baseUrl,
                    deviceKey = barkKey,
                ),
                webhook = WebhookForwardConfig(
                    enabled = true,
                    url = webhookUrl,
                    secretValue = webhookHmacSecret,
                    customHeaders = mapOf("Authorization" to "Bearer $customBearerSecret"),
                ),
            )
        }

        val results = forwarder.forward(ForwardableAlertEvent.ProbeOffline("Panel", "HK-1", "p1:1"))
        assertEquals(3, results.size)
        assertTrue(results.all { !it.success })

        val verifyFail = forwarder.verifyTelegramBot(botToken = tgToken, apiBaseUrl = baseUrl)
        assertTrue(verifyFail.isFailure)

        val sensitiveNeedles = listOf(
            tgToken,
            tgSecretHalf,
            barkKey,
            webhookQueryToken,
            webhookSigSecret,
            webhookPathToken,
            webhookHmacSecret,
            customBearerSecret,
        )

        val rawDiskJson = storeFile.readText(Charsets.UTF_8)
        val diag = forwarder.diagnosticsFlow.value
        val allSurfacedTexts = buildList {
            add(rawDiskJson)
            addAll(results.mapNotNull { it.errorMessage })
            add(verifyFail.exceptionOrNull()?.message.orEmpty())
            add(diag.telegram.lastErrorSummary.orEmpty())
            add(diag.bark.lastErrorSummary.orEmpty())
            add(diag.webhook.lastErrorSummary.orEmpty())
        }

        for (needle in sensitiveNeedles) {
            for (text in allSurfacedTexts) {
                assertFalse("Sensitive token '$needle' leaked in: $text", text.contains(needle))
            }
        }

        assertTrue(
            "Telegram error summary must be length-bounded, got ${diag.telegram.lastErrorSummary?.length}",
            (diag.telegram.lastErrorSummary?.length ?: 0) <= AlertErrorSanitizer.MAX_ERROR_SUMMARY_LENGTH,
        )
        assertTrue(diag.telegram.lastErrorSummary.orEmpty().contains("***"))
        assertTrue(diag.bark.lastErrorSummary.orEmpty().contains("***"))
        assertTrue(diag.webhook.lastErrorSummary.orEmpty().contains("***"))

        // Defense-in-depth: even if direct updateDiagnostics passes a raw secret, store scrubs before writing
        store.updateDiagnostics {
            it.withChannel(
                AlertForwardingChannel.WEBHOOK,
                ChannelDeliveryDiagnostic(
                    lastFailureAtEpochMillis = 1_765_000_600_000L,
                    lastErrorSummary = "POST https://hooks.other.example/hook?token=DirectQueryLeak99 failed",
                    lastEventTitleOrType = "测试",
                ),
            )
        }
        val scrubbedDisk = storeFile.readText(Charsets.UTF_8)
        assertFalse(scrubbedDisk.contains("DirectQueryLeak99"))
        assertTrue(store.diagnosticsFlow.value.webhook.lastErrorSummary.orEmpty().contains("token=***"))
    }
}
