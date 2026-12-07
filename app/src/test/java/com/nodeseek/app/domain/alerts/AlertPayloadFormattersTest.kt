package com.nodeseek.app.domain.alerts

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertPayloadFormattersTest {

    private val offlineEvent = ForwardableAlertEvent.ProbeOffline(
        panelName = "主控探针",
        serverName = "DMIT-LAX",
        probeKey = "p1:10",
        flagEmoji = "🇺🇸",
        occurredAtEpochMillis = 1_760_000_000_000L,
    )
    private val recoveredEvent = ForwardableAlertEvent.ProbeRecovered(
        panelName = "主控探针",
        serverName = "DMIT-LAX",
        probeKey = "p1:10",
        flagEmoji = "🇺🇸",
        occurredAtEpochMillis = 1_760_000_060_000L,
    )
    private val trafficEvent = ForwardableAlertEvent.TrafficThreshold(
        panelName = "主控探针",
        serverName = "JP-Edge",
        probeKey = "p1:11",
        flagEmoji = "🇯🇵",
        usedBytes = 850L * 1024L * 1024L * 1024L,
        limitBytes = 1000L * 1024L * 1024L * 1024L,
        usageRatio = 0.85,
        nextResetDateIso = "2026-12-01",
        exhaustionForecastText = "约 3 天后耗尽",
        occurredAtEpochMillis = 1_760_000_120_000L,
    )
    private val restockEvent = ForwardableAlertEvent.RestockAvailable(
        watchId = "w1",
        watchTitle = "RackNerd 2C2G",
        resolvedOrderUrl = "https://my.racknerd.com/cart.php?a=add&pid=99",
        priceHint = "$10.99/yr",
        panelTypeLabel = "WHMCS",
        evidenceSummary = "Add to Cart visible",
        occurredAtEpochMillis = 1_760_000_180_000L,
    )
    private val radarKeywordEvent = ForwardableAlertEvent.RadarKeywordHit(
        topicId = 99881L,
        topicTitle = "[出] DMIT LAX.Pro.Tiny",
        matchedKeyword = "DMIT",
        authorName = "seller01",
        categoryName = "交易",
        summarySnippet = "带原油出",
        occurredAtEpochMillis = 1_760_000_240_000L,
    )
    private val radarReplyEvent = ForwardableAlertEvent.RadarTrackedReply(
        topicId = 99881L,
        topicTitle = "[出] DMIT LAX.Pro.Tiny",
        targetFloor = 12,
        newReplyCount = 2,
        actorName = "buyer02",
        categoryName = "交易",
        summarySnippet = "PM 了",
        occurredAtEpochMillis = 1_760_000_300_000L,
    )

    @Test
    fun `URL and Telegram token validation rejects non-http schemes, whitespace, and path traversal`() {
        assertTrue(AlertUrlValidator.isValidHttpUrl("https://api.day.app"))
        assertTrue(AlertUrlValidator.isValidHttpUrl("http://192.168.1.5:8080/hook"))
        assertFalse(AlertUrlValidator.isValidHttpUrl(""))
        assertFalse(AlertUrlValidator.isValidHttpUrl("ftp://example.com/file"))
        assertFalse(AlertUrlValidator.isValidHttpUrl("javascript:alert(1)"))
        assertFalse(AlertUrlValidator.isValidHttpUrl("https://example.com/bad url"))
        assertFalse(AlertUrlValidator.isValidHttpUrl("https://"))

        assertTrue(AlertUrlValidator.isValidTelegramBotToken("123456:ABC-DEF_xyz"))
        assertFalse(AlertUrlValidator.isValidTelegramBotToken("123456:bad/path"))
        assertFalse(AlertUrlValidator.isValidTelegramBotToken("123456:bad?q=1"))
        assertFalse(AlertUrlValidator.isValidTelegramBotToken("123456:bad\\path"))
        assertFalse(AlertUrlValidator.isValidTelegramBotToken("123456:bad%2fpath"))
        assertFalse(AlertUrlValidator.isValidTelegramBotToken(":missing_id"))
        assertFalse(AlertUrlValidator.isValidTelegramBotToken("123456:"))
        assertFalse(AlertUrlValidator.isValidTelegramBotToken("123456:extra:colon"))
        assertFalse(AlertUrlValidator.isValidTelegramBotToken("notoken_no_colon"))
    }

    @Test
    fun `TelegramBotFormatter builds valid Bot API URL, clamps long text, and encodes JSON cleanly`() {
        val cfg = TelegramForwardConfig(
            enabled = true,
            botToken = "123456:ABC_DEF",
            chatId = "-100998877",
            disableNotification = true,
        )
        val req = TelegramBotFormatter.buildRequest(cfg, trafficEvent)
        assertNotNull(req)
        assertEquals("https://api.telegram.org/bot123456:ABC_DEF/sendMessage", req!!.url)
        val obj = Json.parseToJsonElement(req.jsonBody).jsonObject
        assertEquals("-100998877", obj["chat_id"]?.jsonPrimitive?.content)
        assertEquals(true, obj["disable_web_page_preview"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(true, obj["disable_notification"]?.jsonPrimitive?.booleanOrNull)
        val text = obj["text"]!!.jsonPrimitive.content
        assertTrue(text.contains("85%"))
        assertTrue(text.contains("JP-Edge"))

        val hugeEvent = radarKeywordEvent.copy(summarySnippet = "X".repeat(6_000))
        val clampedReq = TelegramBotFormatter.buildRequest(cfg, hugeEvent)!!
        val clampedText = Json.parseToJsonElement(clampedReq.jsonBody).jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(clampedText.length <= 4096)

        assertNull(TelegramBotFormatter.buildRequest(cfg.copy(enabled = false), offlineEvent))
        assertNull(TelegramBotFormatter.buildRequest(cfg.copy(botToken = "bad/token"), offlineEvent))
    }

    @Test
    fun `BarkFormatter builds POST push JSON with optional target URL and archive flag`() {
        val cfg = BarkForwardConfig(
            enabled = true,
            serverUrl = "https://bark.example.com/",
            deviceKey = "my_device_key",
            sound = "bell",
            group = "NodeSeek",
            isArchive = true,
        )
        val req = BarkFormatter.buildRequest(cfg, restockEvent)
        assertNotNull(req)
        assertEquals("https://bark.example.com/push", req!!.url)
        val obj = Json.parseToJsonElement(req.jsonBody).jsonObject
        assertEquals("my_device_key", obj["device_key"]?.jsonPrimitive?.content)
        assertEquals("NodeSeek", obj["group"]?.jsonPrimitive?.content)
        assertEquals(1, obj["isArchive"]?.jsonPrimitive?.intOrNull)
        assertEquals("bell", obj["sound"]?.jsonPrimitive?.content)
        assertEquals("https://my.racknerd.com/cart.php?a=add&pid=99", obj["url"]?.jsonPrimitive?.content)
        assertTrue(obj["title"]!!.jsonPrimitive.content.contains("RackNerd 2C2G"))
    }

    @Test
    fun `WebhookFormatter builds structured JSON, sanitizes headers, and computes HMAC-SHA256 signature`() {
        val cfg = WebhookForwardConfig(
            enabled = true,
            url = "https://hooks.example.com/alerts",
            secretHeaderName = "X-Custom-Token",
            secretValue = "s3cr3t\r\nInjected",
            customHeaders = mapOf("X-Env" to "prod"),
        )
        val allEvents = listOf(
            offlineEvent,
            recoveredEvent,
            trafficEvent,
            restockEvent,
            radarKeywordEvent,
            radarReplyEvent,
        )
        allEvents.forEach { event ->
            val req = WebhookFormatter.buildRequest(cfg, event)
            assertNotNull("Expected request for ${event.category}", req)
            assertEquals("https://hooks.example.com/alerts", req!!.url)
            assertEquals("prod", req.headers["X-Env"])
            assertEquals("s3cr3tInjected", req.headers["X-Custom-Token"])
            val expectedSig = "sha256=" + WebhookFormatter.hmacSha256Hex("s3cr3tInjected", req.jsonBody)
            assertEquals(expectedSig, req.headers[WebhookFormatter.HEADER_SIGNATURE])

            val obj = Json.parseToJsonElement(req.jsonBody).jsonObject
            assertEquals(event.category.name, obj["category"]?.jsonPrimitive?.content)
            assertEquals(event.occurredAtEpochMillis, obj["timestamp"]?.jsonPrimitive?.longOrNull)
            assertTrue(obj["details"]?.jsonObject?.isNotEmpty() == true)
        }

        assertNull(WebhookFormatter.buildRequest(cfg.copy(url = "file:///etc/passwd"), offlineEvent))
    }

    @Test
    fun `AlertUrlValidator and WebhookFormatter enforce RFC 7230 header names against CRLF colon and space injection`() {
        assertTrue(AlertUrlValidator.isValidHeaderName("X-Custom-Token_1"))
        assertFalse(AlertUrlValidator.isValidHeaderName(""))
        assertFalse(AlertUrlValidator.isValidHeaderName("X-Bad: header"))
        assertFalse(AlertUrlValidator.isValidHeaderName("X-Space Name"))
        assertFalse(AlertUrlValidator.isValidHeaderName("X-Line\nBreak"))

        assertEquals("X-SigEvil", AlertUrlValidator.sanitizeHeaderName("X-Sig\r\nEvil"))
        assertEquals("X-AB", AlertUrlValidator.sanitizeHeaderName("X-A\nB"))
        assertNull(AlertUrlValidator.sanitizeHeaderName("X-A\r\nEvilKey: foo"))
        assertNull(AlertUrlValidator.sanitizeHeaderName("X-Sig\r\nEvil: 1"))

        val cfg = WebhookForwardConfig(
            enabled = true,
            url = "https://hooks.example.com/alerts",
            secretHeaderName = "X-Sig\r\nEvil: 1",
            secretValue = "sec\r\nInjected: 2",
            customHeaders = mapOf(
                "X-A\r\nEvilKey: foo" to "bar",
                "X-A\nB" to "val\r\nX: y",
            ),
        )
        val req = WebhookFormatter.buildRequest(cfg, offlineEvent)!!
        assertFalse("Injected colon/space custom header must be rejected", req.headers.keys.any { it.contains("EvilKey") || it.contains(":") || it.contains(" ") })
        assertEquals("valX: y", req.headers["X-AB"])
        assertEquals("secInjected: 2", req.headers[WebhookForwardConfig.DEFAULT_SECRET_HEADER])
        assertNull(req.headers["X-SigEvil: 1"])
    }

    @Test
    fun `AlertUrlValidator blocks cloud metadata always and blocks loopback private hosts when SSRF strict`() {
        // Cloud metadata & unspecified ALWAYS blocked (even with defaults)
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://169.254.169.254/latest/meta-data/"))
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://metadata.google.internal/computeMetadata/v1/"))
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://100.100.100.200/latest/meta-data/"))
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://0.0.0.0:8080/hook"))
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://[::ffff:169.254.169.254]/latest"))

        // Production mode (allowLoopback = false) blocks localhost / 127.0.0.1 / [::1] / obfuscated loopback
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://127.0.0.1:8080/hook", allowLoopback = false))
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://localhost:8080/hook", allowLoopback = false))
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://[::1]:8080/hook", allowLoopback = false))
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://0x7f000001/hook", allowLoopback = false))
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://2130706433/hook", allowLoopback = false))

        // Private network guard blocks RFC1918 & IPv6 ULA when allowPrivateNetwork = false
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://192.168.1.5:8080/hook", allowLoopback = false, allowPrivateNetwork = false))
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://10.0.0.1/hook", allowLoopback = false, allowPrivateNetwork = false))
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://[fc00::1]/hook", allowLoopback = false, allowPrivateNetwork = false))

        // Public HTTPS remains valid under strictest settings, and Telegram path-traversal token rejected
        assertTrue(AlertUrlValidator.isValidHttpUrl("https://hooks.example.com/alerts", allowLoopback = false, allowPrivateNetwork = false))
        assertFalse(AlertUrlValidator.isValidTelegramBotToken("12345:abc/../../sendMessage"))
    }

    @Test
    fun `AlertUrlValidator blocks IPv4-translated NAT64 6to4 and Teredo embedded loopback metadata and private targets without breaking public IPv6`() {
        // IPv4-translated (::ffff:0:0/96)
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://[::ffff:0:127.0.0.1]/hook", allowLoopback = false, allowPrivateNetwork = false))
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://[::ffff:0:127.0.0.1]/hook", allowLoopback = false, allowPrivateNetwork = true))
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://[::ffff:0:169.254.169.254]/latest"))

        // NAT64 Well-Known Prefix (64:ff9b::/96)
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://[64:ff9b::127.0.0.1]/hook", allowLoopback = false, allowPrivateNetwork = false))
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://[64:ff9b::127.0.0.1]/hook", allowLoopback = false, allowPrivateNetwork = true))
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://[64:ff9b::169.254.169.254]/latest"))
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://[64:ff9b::a9fe:a9fe]/latest"))

        // NAT64 Local-Use Prefix (64:ff9b:1::/48)
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://[64:ff9b:1::127.0.0.1]/hook", allowLoopback = false, allowPrivateNetwork = true))
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://[64:ff9b:1::169.254.169.254]/latest"))
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://[64:ff9b:1::1]/hook", allowLoopback = false, allowPrivateNetwork = false))

        // 6to4 (2002::/16)
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://[2002:7f00:1::]/hook", allowLoopback = false, allowPrivateNetwork = false))
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://[2002:7f00:1::]/hook", allowLoopback = false, allowPrivateNetwork = true))
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://[2002:a9fe:a9fe::]/latest"))
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://[2002:0a00:0001::]/hook", allowLoopback = false, allowPrivateNetwork = false))

        // Teredo (2001:0000::/32): server=127.0.0.1
        assertFalse(AlertUrlValidator.isValidHttpUrl("http://[2001:0:7f00:1::]/hook", allowLoopback = false, allowPrivateNetwork = false))

        // Valid public IPv6 & public transition addresses MUST remain allowed under strictest settings
        assertTrue(AlertUrlValidator.isValidHttpUrl("http://[2001:4860:4860::8888]/hook", allowLoopback = false, allowPrivateNetwork = false))
        assertTrue(AlertUrlValidator.isValidHttpUrl("http://[2606:4700:4700::1111]/hook", allowLoopback = false, allowPrivateNetwork = false))
        assertTrue(AlertUrlValidator.isValidHttpUrl("http://[2002:0101:0101::]/hook", allowLoopback = false, allowPrivateNetwork = false))
        assertTrue(AlertUrlValidator.isValidHttpUrl("http://[64:ff9b::8.8.8.8]/hook", allowLoopback = false, allowPrivateNetwork = false))
    }

    @Test
    fun `AlertUrlValidator blocks NAT64 64_ff9b_1 slash-56 and slash-64 loopback and IMDS under production flags while allowing public IPv4`() {
        // Production DefaultAppContainer flags: allowLoopback = false, allowPrivateNetwork = true
        // /64 -> 169.254.169.254 (Cloud IMDS)
        assertFalse(
            AlertUrlValidator.isValidHttpUrl(
                "http://[64:ff9b:1:aaaa:00a9:fea9:fe00::]/latest",
                allowLoopback = false,
                allowPrivateNetwork = true,
            ),
        )
        // /56 -> 127.0.0.1 (Loopback)
        assertFalse(
            AlertUrlValidator.isValidHttpUrl(
                "http://[64:ff9b:1:aa7f:0000:0100::]/hook",
                allowLoopback = false,
                allowPrivateNetwork = true,
            ),
        )
        // /64 -> 127.0.0.1 (Loopback)
        assertFalse(
            AlertUrlValidator.isValidHttpUrl(
                "http://[64:ff9b:1:aaaa:007f:0000:0100::]/hook",
                allowLoopback = false,
                allowPrivateNetwork = true,
            ),
        )
        // /48 -> 127.0.0.1 (Loopback)
        assertFalse(
            AlertUrlValidator.isValidHttpUrl(
                "http://[64:ff9b:1:7f00:0000:0001::]/hook",
                allowLoopback = false,
                allowPrivateNetwork = true,
            ),
        )
        // Public IPv4 inside 64:ff9b:1::/48 remains allowed when allowPrivateNetwork = true
        assertTrue(
            AlertUrlValidator.isValidHttpUrl(
                "http://[64:ff9b:1::8.8.8.8]/hook",
                allowLoopback = false,
                allowPrivateNetwork = true,
            ),
        )
        assertTrue(
            AlertUrlValidator.isValidHttpUrl(
                "http://[64:ff9b:1:aaaa:0008:0808:0800::]/hook",
                allowLoopback = false,
                allowPrivateNetwork = true,
            ),
        )
    }

    @Test
    fun `AlertUrlValidator blocks non-zero-prefix slash-96 NAT64 under 64_ff9b_1 while allowing public slash-96 and zero-padded slash-64`() {
        // Production DefaultAppContainer flags: allowLoopback = false, allowPrivateNetwork = true
        // Non-zero byte[8] (/96 subnet with dead in hextet 4): 64:ff9b:1:0:dead::169.254.169.254
        assertFalse(
            AlertUrlValidator.isValidHttpUrl(
                "http://[64:ff9b:1:0:dead::169.254.169.254]/latest",
                allowLoopback = false,
                allowPrivateNetwork = true,
            ),
        )
        // Zero byte[8] with non-zero bytes in 6..11 (/96 subnet): 64:ff9b:1:101:1::127.0.0.1
        assertFalse(
            AlertUrlValidator.isValidHttpUrl(
                "http://[64:ff9b:1:101:1::127.0.0.1]/hook",
                allowLoopback = false,
                allowPrivateNetwork = true,
            ),
        )
        // Public IPv4 in non-zero-prefix /96 remains allowed
        assertTrue(
            AlertUrlValidator.isValidHttpUrl(
                "http://[64:ff9b:1:0:dead::8.8.8.8]/hook",
                allowLoopback = false,
                allowPrivateNetwork = true,
            ),
        )
        // Zero-padded /64 public IPv4 ending in .0 or .127 must NOT trigger 0.0.0.0/8 or 127.0.0.0/8 false positives
        assertTrue(
            AlertUrlValidator.isValidHttpUrl(
                "http://[64:ff9b:1:aaaa:0001:0203:0000::]/hook",
                allowLoopback = false,
                allowPrivateNetwork = true,
            ),
        )
        assertTrue(
            AlertUrlValidator.isValidHttpUrl(
                "http://[64:ff9b:1:aaaa:0001:0203:7f00::]/hook",
                allowLoopback = false,
                allowPrivateNetwork = true,
            ),
        )
    }

    @Test
    fun `AlertPayloadFormatters handles tracked reply floor page URL, Bark trailing push, special chars, surrogate-safe clamp, port bounds, and case-insensitive webhook headers`() {
        // Tracked reply default URL uses pageForFloor(targetFloor)#targetFloor
        assertEquals("https://www.nodeseek.com/post-99881-2#12", radarReplyEvent.topicUrl)
        val floor2Event = ForwardableAlertEvent.RadarTrackedReply(
            topicId = 601L,
            topicTitle = "Test",
            targetFloor = 2,
            newReplyCount = 1,
            actorName = "u",
        )
        assertEquals("https://www.nodeseek.com/post-601-1#2", floor2Event.topicUrl)

        // Port bounds guard
        assertFalse(AlertUrlValidator.isValidHttpUrl("https://hooks.example.com:99999/hook"))
        assertFalse(AlertUrlValidator.isValidHttpUrl("https://hooks.example.com:0/hook"))
        assertTrue(AlertUrlValidator.isValidHttpUrl("https://hooks.example.com:8443/hook"))

        // Bark trailing /push normalization + special characters (/, %, #) safely JSON-encoded + surrogate-safe emoji truncation
        val trickyTitle = "[出] 50% OFF / DMIT #1 & BWH? " + "🚀".repeat(160)
        val trickyEvent = radarKeywordEvent.copy(topicTitle = trickyTitle)
        val barkCfg = BarkForwardConfig(
            enabled = true,
            serverUrl = "https://api.day.app/push/",
            deviceKey = "dk_key_1",
        )
        val barkReq = BarkFormatter.buildRequest(barkCfg, trickyEvent)
        assertNotNull(barkReq)
        assertEquals("https://api.day.app/push", barkReq!!.url)
        val barkJson = Json.parseToJsonElement(barkReq.jsonBody).jsonObject
        val barkTitle = barkJson["title"]!!.jsonPrimitive.content
        assertTrue(barkTitle.contains("50% OFF / DMIT #1"))
        assertTrue(barkTitle.length <= 256)
        assertFalse("Bark title truncation must not leave dangling high surrogate", Character.isHighSurrogate(barkTitle.last()))

        // Telegram rejects whitespace in chatId and truncates emojis surrogate-safely
        val tgCfg = TelegramForwardConfig(
            enabled = true,
            botToken = "123456:ABC_DEF",
            chatId = "-100123456",
        )
        assertNull(TelegramBotFormatter.buildRequest(tgCfg.copy(chatId = "bad chat id"), offlineEvent))
        val tgHugeReq = TelegramBotFormatter.buildRequest(tgCfg, radarKeywordEvent.copy(summarySnippet = "🔥".repeat(2500)))!!
        val tgText = Json.parseToJsonElement(tgHugeReq.jsonBody).jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(tgText.length <= 4096)
        assertFalse("Telegram text truncation must not leave dangling high surrogate", Character.isHighSurrogate(tgText.last()))

        // Webhook guards case-insensitive Content-Type & X-Anode-Signature header collisions
        val whCfg = WebhookForwardConfig(
            enabled = true,
            url = "https://hooks.example.com/alerts",
            secretHeaderName = "X-Anode-Secret",
            secretValue = "top-secret",
            customHeaders = mapOf(
                "content-type" to "text/plain",
                "x-anode-signature" to "sha256=spoofed",
                "x-anode-secret" to "spoofed-secret",
                "X-Custom" to "ok",
            ),
        )
        val whReq = WebhookFormatter.buildRequest(whCfg, offlineEvent)!!
        assertFalse(whReq.headers.keys.any { it.equals("content-type", ignoreCase = true) })
        assertEquals(1, whReq.headers.keys.count { it.equals(WebhookFormatter.HEADER_SIGNATURE, ignoreCase = true) })
        assertEquals(1, whReq.headers.keys.count { it.equals("X-Anode-Secret", ignoreCase = true) })
        assertEquals("top-secret", whReq.headers["X-Anode-Secret"])
        assertEquals("sha256=" + WebhookFormatter.hmacSha256Hex("top-secret", whReq.jsonBody), whReq.headers[WebhookFormatter.HEADER_SIGNATURE])
        assertEquals("ok", whReq.headers["X-Custom"])
    }

    @Test
    fun `TelegramBotFormatter supports custom apiBaseUrl, message_thread_id, and SSRF URL enforcement`() {
        val cfg = TelegramForwardConfig(
            enabled = true,
            botToken = "123456:ABC_DEF",
            chatId = "-100998877",
            apiBaseUrl = "https://tg-proxy.example.com/custom/",
            messageThreadId = 42L,
        )
        val req = TelegramBotFormatter.buildRequest(
            config = cfg,
            event = offlineEvent,
            allowLoopback = false,
            allowPrivateNetwork = false,
        )
        assertNotNull(req)
        assertEquals("https://tg-proxy.example.com/custom/bot123456:ABC_DEF/sendMessage", req!!.url)
        val obj = Json.parseToJsonElement(req.jsonBody).jsonObject
        assertEquals(42L, obj["message_thread_id"]?.jsonPrimitive?.longOrNull)

        // Blank apiBaseUrl falls back to official Telegram Bot API host; non-positive threadId omitted
        val fallbackReq = TelegramBotFormatter.buildRequest(
            config = cfg.copy(apiBaseUrl = "   ", messageThreadId = 0L),
            event = offlineEvent,
            allowLoopback = false,
            allowPrivateNetwork = false,
        )!!
        assertEquals("https://api.telegram.org/bot123456:ABC_DEF/sendMessage", fallbackReq.url)
        assertNull(Json.parseToJsonElement(fallbackReq.jsonBody).jsonObject["message_thread_id"])

        // SSRF & malformed base URLs blocked
        assertNull(
            TelegramBotFormatter.buildRequest(
                config = cfg.copy(apiBaseUrl = "http://127.0.0.1:8081"),
                event = offlineEvent,
                allowLoopback = false,
            ),
        )
        assertNull(
            TelegramBotFormatter.buildRequest(
                config = cfg.copy(apiBaseUrl = "http://169.254.169.254"),
                event = offlineEvent,
            ),
        )
        assertNull(
            TelegramBotFormatter.buildRequest(
                config = cfg.copy(apiBaseUrl = "https://tg-proxy.example.com?evil=1"),
                event = offlineEvent,
            ),
        )
    }

    @Test
    fun `AlertEventTextFormatter formats all 8 new event types cleanly with structured details and URLs`() {
        val forumReply = ForwardableAlertEvent.ForumReply(
            notificationId = 11L,
            senderName = "alice",
            topicId = 777L,
            topicTitle = "求推荐东京优化机",
            floorNumber = 15,
            excerpt = "看看 DMIT Pro",
            occurredAtEpochMillis = 1_760_001_000_000L,
        )
        assertEquals("https://www.nodeseek.com/post-777-2#15", forumReply.topicUrl)
        val replyFormatted = AlertEventTextFormatter.format(forumReply)
        assertEquals("forum_reply", replyFormatted.eventKey)
        assertTrue(replyFormatted.title.contains("求推荐东京优化机"))
        assertTrue(replyFormatted.message.contains("alice"))
        assertTrue(replyFormatted.message.contains("#15"))
        assertEquals(forumReply.topicUrl, replyFormatted.targetUrl)

        val forumMention = ForwardableAlertEvent.ForumMention(
            notificationId = 12L,
            senderName = "bob",
            topicId = 778L,
            topicTitle = "测评汇总",
            floorNumber = 0,
            excerpt = "@you 来看看",
            occurredAtEpochMillis = 1_760_001_010_000L,
        )
        assertEquals("https://www.nodeseek.com/post-778-1", forumMention.topicUrl)
        val mentionFormatted = AlertEventTextFormatter.format(forumMention)
        assertEquals("forum_mention", mentionFormatted.eventKey)
        assertTrue(mentionFormatted.title.contains("@提及"))
        assertTrue(mentionFormatted.message.contains("bob"))

        val dm = ForwardableAlertEvent.DirectMessageReceived(
            peerUid = 505L,
            peerName = "charlie",
            messageId = 909L,
            previewText = "明盘 120 出吗",
            occurredAtEpochMillis = 1_760_001_020_000L,
        )
        val dmFormatted = AlertEventTextFormatter.format(dm)
        assertEquals("direct_message", dmFormatted.eventKey)
        assertTrue(dmFormatted.title.contains("charlie"))
        assertTrue(dmFormatted.message.contains("明盘 120 出吗"))
        assertNull(dmFormatted.targetUrl)

        val renewal = ForwardableAlertEvent.AssetRenewalReminder(
            assetId = "a-1",
            assetName = "DMIT LAX",
            assetKindLabel = "域名",
            providerName = "Cloudflare",
            expiryDateIso = "2026-12-20",
            daysRemaining = 3L,
            renewalAmountText = "$10.44",
            renewalCnyText = "≈ ¥76",
            occurredAtEpochMillis = 1_760_001_030_000L,
        )
        val renewalFormatted = AlertEventTextFormatter.format(renewal)
        assertEquals("asset_renewal", renewalFormatted.eventKey)
        assertTrue(renewalFormatted.title.contains("域名"))
        assertTrue(renewalFormatted.title.contains("剩余 3 天"))
        assertTrue(renewalFormatted.message.contains("$10.44"))
        assertTrue(renewalFormatted.message.contains("≈ ¥76"))

        val overdueFormatted = AlertEventTextFormatter.format(renewal.copy(daysRemaining = -2L))
        assertTrue(overdueFormatted.title.contains("已逾期 2 天"))

        val promo = ForwardableAlertEvent.OverseasPromoAvailable(
            offerId = "let-1",
            title = "GreenCloud JP 2C4G",
            providerName = "GreenCloud",
            priceSummary = "$25/yr",
            specsSummary = "2C / 4G / 40G NVMe",
            sourceUrl = "https://lowendtalk.com/discussion/12345",
            occurredAtEpochMillis = 1_760_001_040_000L,
        )
        val promoFormatted = AlertEventTextFormatter.format(promo)
        assertEquals("overseas_promo", promoFormatted.eventKey)
        assertEquals("https://lowendtalk.com/discussion/12345", promoFormatted.targetUrl)
        assertTrue(promoFormatted.message.contains("$25/yr"))

        val activity = ForwardableAlertEvent.CommunityActivityPublished(
            activityId = "act-1",
            title = "周年庆抽鸡腿",
            categoryLabel = "抽奖",
            authorName = "admin",
            statusLabel = "进行中",
            topicUrl = "https://www.nodeseek.com/post-1000-1",
            occurredAtEpochMillis = 1_760_001_050_000L,
        )
        val actFormatted = AlertEventTextFormatter.format(activity)
        assertEquals("community_activity", actFormatted.eventKey)
        assertEquals("https://www.nodeseek.com/post-1000-1", actFormatted.targetUrl)
        assertTrue(actFormatted.message.contains("抽奖"))

        val otp = ForwardableAlertEvent.SeekMailOtpFound(
            code = "654321",
            sender = "security@github.com",
            recipientAlias = "dev@seek.li",
            subject = "Your verification code",
            occurredAtEpochMillis = 1_760_001_060_000L,
        )
        val otpFormatted = AlertEventTextFormatter.format(otp)
        assertEquals("seek_mail_otp", otpFormatted.eventKey)
        assertTrue(otpFormatted.title.contains("654321"))
        assertTrue(otpFormatted.message.contains("dev@seek.li"))

        val benchFail = ForwardableAlertEvent.SshBenchmarkCompleted(
            hostLabel = "JP-Node",
            presetTitle = "YABS 测速",
            succeeded = false,
            durationSeconds = 95L,
            summaryText = "连接超时",
            occurredAtEpochMillis = 1_760_001_070_000L,
        )
        val benchFormatted = AlertEventTextFormatter.format(benchFail)
        assertEquals("ssh_benchmark_completed", benchFormatted.eventKey)
        assertTrue(benchFormatted.title.contains("失败"))
        assertTrue(benchFormatted.message.contains("95s"))
        assertTrue(benchFormatted.message.contains("连接超时"))

        // All 14 TelegramNotificationType sample events produce valid Telegram + Webhook requests
        val tgCfg = TelegramForwardConfig(
            enabled = true,
            botToken = "123456:ABC_DEF",
            chatId = "10001",
        )
        val whCfg = WebhookForwardConfig(
            enabled = true,
            url = "https://hooks.example.com/alerts",
        )
        TelegramNotificationType.entries.forEach { type ->
            val sample = type.sampleEvent(1_760_002_000_000L)
            assertEquals(type, sample.telegramType)
            assertNotNull("Expected Telegram request for $type", TelegramBotFormatter.buildRequest(tgCfg, sample))
            assertNotNull("Expected Webhook request for $type", WebhookFormatter.buildRequest(whCfg, sample))
        }
    }
}
