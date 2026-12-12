package com.nodeseek.app.restock.remote

import com.nodeseek.app.data.restock.remote.RemoteRestockDaemonScriptBuilder
import com.nodeseek.app.domain.alerts.WebhookFormatter
import com.nodeseek.app.domain.restock.MerchantPanelType
import com.nodeseek.app.domain.restock.RestockStockStatus
import com.nodeseek.app.domain.restock.remote.RemoteBarkPushDto
import com.nodeseek.app.domain.restock.remote.RemoteDaemonConfigDto
import com.nodeseek.app.domain.restock.remote.RemoteDaemonStateDto
import com.nodeseek.app.domain.restock.remote.RemoteFlareSolverrDto
import com.nodeseek.app.domain.restock.remote.RemotePushChannelsDto
import com.nodeseek.app.domain.restock.remote.RemoteRestockWaveEventDto
import com.nodeseek.app.domain.restock.remote.RemoteTelegramPushDto
import com.nodeseek.app.domain.restock.remote.RemoteWatchRuleDto
import com.nodeseek.app.domain.restock.remote.RemoteWebhookPushDto
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class RemoteRestockDaemonScriptBuilderTest {

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    private lateinit var tempDir: File
    private lateinit var scriptFile: File
    private lateinit var server: HttpServer
    private var baseUrl: String = ""

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("anode-restockd-test").toFile()
        scriptFile = File(tempDir, "anode_restockd.py").apply {
            writeText(RemoteRestockDaemonScriptBuilder.buildPythonDaemonScript(), StandardCharsets.UTF_8)
        }
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @After
    fun tearDown() {
        runCatching { server.stop(0) }
        runCatching { tempDir.deleteRecursively() }
    }

    private fun assumePython3Available() {
        val available = runCatching {
            val proc = ProcessBuilder("python3", "--version").start()
            proc.waitFor(5, TimeUnit.SECONDS) && proc.exitValue() == 0
        }.getOrDefault(false)
        Assume.assumeTrue("python3 binary is required to run live daemon script tests", available)
    }

    private fun runPythonDaemon(vararg args: String): Pair<Int, String> {
        val cmd = listOf("python3", scriptFile.absolutePath, "--dir", tempDir.absolutePath) + args.toList()
        val proc = ProcessBuilder(cmd)
            .redirectErrorStream(true)
            .start()
        val output = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
        assertTrue("Python process timed out: $output", proc.waitFor(20, TimeUnit.SECONDS))
        return proc.exitValue() to output
    }

    @Test
    fun `generated python script compiles cleanly with zero external deps and zero inbound sockets`() {
        assumePython3Available()
        val source = RemoteRestockDaemonScriptBuilder.buildPythonDaemonScript()
        assertFalse(source.contains("HTTPServer"))
        assertFalse(source.contains(".bind("))
        assertFalse(source.contains(".listen("))
        assertFalse(source.contains("import requests"))
        assertFalse(source.contains("from bs4"))

        val compileProc = ProcessBuilder("python3", "-m", "py_compile", scriptFile.absolutePath)
            .redirectErrorStream(true)
            .start()
        val compileOut = compileProc.inputStream.bufferedReader().readText()
        assertTrue(compileProc.waitFor(10, TimeUnit.SECONDS))
        assertEquals("py_compile failed: $compileOut", 0, compileProc.exitValue())

        val (verExit, verOut) = runPythonDaemon("--version")
        assertEquals(0, verExit)
        assertEquals(RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION.toString(), verOut.trim())
    }

    @Test
    fun `whmcs out-of-stock to in-stock triggers TG Bark Webhook push once and deduplicates repeat polls`() {
        assumePython3Available()

        val whmcsOosHtml = """
            <!doctype html>
            <html>
            <head><title>DMIT LAX.Pro.WEE - Shopping Cart</title></head>
            <body>
              <header><nav><a class="btn" href="/order">Order Now</a></nav></header>
              <div id="order-standard_cart">
                <h1>Out of Stock</h1>
                <div class="alert alert-danger">We are currently out of stock on this item.</div>
                <a href="cart.php" class="btn btn-default">Continue Shopping</a>
              </div>
            </body>
            </html>
        """.trimIndent()

        val whmcsInStockHtml = """
            <!doctype html>
            <html>
            <head><title>Shopping Cart - DMIT</title></head>
            <body>
              <div id="order-standard_cart">
                <form id="frmConfigureProduct" action="cart.php?a=confproduct&i=0" method="post">
                  <div class="product-info">
                    <p class="product-title">DMIT LAX.Pro.WEE</p>
                  </div>
                  <select name="billingcycle" id="inputBillingcycle">
                    <option value="annually" selected="selected">${'$'}36.90 USD Annually</option>
                  </select>
                  <button type="submit" id="btnCompleteProductConfig" class="btn btn-primary">Continue</button>
                </form>
              </div>
            </body>
            </html>
        """.trimIndent()

        val currentStatus = AtomicInteger(200)
        val currentHtml = AtomicReference(whmcsOosHtml)
        val tgBodies = CopyOnWriteArrayList<String>()
        val barkBodies = CopyOnWriteArrayList<String>()
        val webhookRecords = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()

        server.createContext("/cart.php") { ex ->
            respondText(ex, currentStatus.get(), currentHtml.get(), "text/html; charset=utf-8")
        }
        server.createContext("/tg/bot123456:TOKEN/sendMessage") { ex ->
            tgBodies += ex.requestBody.bufferedReader(StandardCharsets.UTF_8).readText()
            respondText(ex, 200, """{"ok":true,"result":{"message_id":1}}""", "application/json")
        }
        server.createContext("/bark/push") { ex ->
            barkBodies += ex.requestBody.bufferedReader(StandardCharsets.UTF_8).readText()
            respondText(ex, 200, """{"code":200,"message":"success"}""", "application/json")
        }
        server.createContext("/hook") { ex ->
            val body = ex.requestBody.bufferedReader(StandardCharsets.UTF_8).readText()
            val hdrs = ex.requestHeaders.entries.associate { (k, v) -> k.lowercase() to v.firstOrNull().orEmpty() }
            webhookRecords += body to hdrs
            respondText(ex, 200, """{"received":true}""", "application/json")
        }

        val orderUrl = "$baseUrl/cart.php?a=add&pid=183"
        val config = RemoteDaemonConfigDto(
            serverAlias = "Tokyo-Node",
            pushChannels = RemotePushChannelsDto(
                telegram = RemoteTelegramPushDto(
                    enabled = true,
                    botToken = "123456:TOKEN",
                    chatId = "-100999",
                    messageThreadId = 42L,
                    apiBaseUrl = "$baseUrl/tg",
                ),
                bark = RemoteBarkPushDto(
                    enabled = true,
                    serverUrl = "$baseUrl/bark",
                    deviceKey = "my-device-key",
                    sound = "alarm",
                    group = "AnodeRestock",
                ),
                webhook = RemoteWebhookPushDto(
                    enabled = true,
                    url = "$baseUrl/hook",
                    secretHeaderName = "X-Anode-Secret",
                    secretValue = "super-secret-42",
                    customHeaders = mapOf("X-Custom-Tag" to "vps-hunter"),
                ),
            ),
            watches = listOf(
                RemoteWatchRuleDto(
                    id = "watch-dmit",
                    title = "DMIT LAX.Pro.WEE",
                    rawUrl = orderUrl,
                    resolvedOrderUrl = orderUrl,
                    panelType = MerchantPanelType.WHMCS,
                    pollIntervalSeconds = 30,
                    isEnabled = true,
                    sourceTopicId = 777L,
                ),
            ),
        )
        File(tempDir, "config.json").writeText(json.encodeToString(config), StandardCharsets.UTF_8)

        // Pass 1: OUT_OF_STOCK -> arms wave, zero pushes
        val (rc1, out1) = runPythonDaemon("--once")
        assertEquals("Pass 1 failed: $out1", 0, rc1)
        val state1 = json.decodeFromString<RemoteDaemonStateDto>(File(tempDir, "state.json").readText())
        assertEquals(RestockStockStatus.OUT_OF_STOCK, state1.watches["watch-dmit"]?.stockStatus)
        assertEquals(true, state1.watches["watch-dmit"]?.alertWaveArmed)
        assertTrue(tgBodies.isEmpty())
        assertTrue(barkBodies.isEmpty())
        assertTrue(webhookRecords.isEmpty())
        assertFalse(File(tempDir, "events.jsonl").exists())

        // Verify strict 0600 permissions on state.json on POSIX filesystems
        runCatching {
            val perms = Files.getPosixFilePermissions(File(tempDir, "state.json").toPath())
            assertEquals("rw-------", PosixFilePermissions.toString(perms))
        }

        // Pass 2: Transition OUT_OF_STOCK -> IN_STOCK triggers wave push & events.jsonl!
        currentHtml.set(whmcsInStockHtml)
        val (rc2, out2) = runPythonDaemon("--once")
        assertEquals("Pass 2 failed: $out2", 0, rc2)
        val state2 = json.decodeFromString<RemoteDaemonStateDto>(File(tempDir, "state.json").readText())
        assertEquals(RestockStockStatus.IN_STOCK, state2.watches["watch-dmit"]?.stockStatus)
        assertEquals(false, state2.watches["watch-dmit"]?.alertWaveArmed)
        assertTrue((state2.watches["watch-dmit"]?.lastRestockedEpochMillis ?: 0L) > 0L)

        // Verify events.jsonl content
        val eventLines = File(tempDir, "events.jsonl").readLines().filter { it.isNotBlank() }
        assertEquals(1, eventLines.size)
        val waveEvent = json.decodeFromString<RemoteRestockWaveEventDto>(eventLines.single())
        assertEquals("watch-dmit", waveEvent.watchItemId)
        assertEquals(MerchantPanelType.WHMCS, waveEvent.panelType)
        assertEquals("$36.90/年", waveEvent.priceHint)
        assertEquals(777L, waveEvent.sourceTopicId)

        // Verify Telegram inline checkout button & message_thread_id
        assertEquals(1, tgBodies.size)
        val tgJson = json.parseToJsonElement(tgBodies.single()).jsonObject
        assertEquals("-100999", tgJson["chat_id"]?.jsonPrimitive?.content)
        assertEquals(42, tgJson["message_thread_id"]?.jsonPrimitive?.content?.toInt())
        val inlineBtnUrl = tgJson["reply_markup"]?.jsonObject
            ?.get("inline_keyboard")?.jsonArray?.get(0)?.jsonArray?.get(0)?.jsonObject
            ?.get("url")?.jsonPrimitive?.content
        assertEquals(orderUrl, inlineBtnUrl)

        // Verify Bark click-to-checkout URL
        assertEquals(1, barkBodies.size)
        val barkJson = json.parseToJsonElement(barkBodies.single()).jsonObject
        assertEquals("my-device-key", barkJson["device_key"]?.jsonPrimitive?.content)
        assertEquals(orderUrl, barkJson["url"]?.jsonPrimitive?.content)
        assertEquals("alarm", barkJson["sound"]?.jsonPrimitive?.content)

        // Verify Webhook custom headers + HMAC-SHA256 signature parity with WebhookFormatter
        assertEquals(1, webhookRecords.size)
        val (whBody, whHeaders) = webhookRecords.single()
        assertEquals("super-secret-42", whHeaders["x-anode-secret"])
        assertEquals("vps-hunter", whHeaders["x-custom-tag"])
        val expectedSig = "sha256=${WebhookFormatter.hmacSha256Hex("super-secret-42", whBody)}"
        assertEquals(expectedSig, whHeaders["x-anode-signature"])

        // Pass 3: Still IN_STOCK -> MUST deduplicate (no duplicate event or push!)
        val (rc3, out3) = runPythonDaemon("--once")
        assertEquals("Pass 3 failed: $out3", 0, rc3)
        assertEquals(1, tgBodies.size)
        assertEquals(1, barkBodies.size)
        assertEquals(1, webhookRecords.size)
        assertEquals(1, File(tempDir, "events.jsonl").readLines().count { it.isNotBlank() })

        // Pass 4 (HTTP 500) + Pass 5 (IN_STOCK): IN_STOCK -> CHECK_ERROR -> IN_STOCK stays disarmed!
        currentStatus.set(503)
        currentHtml.set("Service Unavailable")
        assertEquals(0, runPythonDaemon("--once").first)
        currentStatus.set(200)
        currentHtml.set(whmcsInStockHtml)
        assertEquals(0, runPythonDaemon("--once").first)
        assertEquals(1, tgBodies.size)
    }

    @Test
    fun `cloudflare challenge routes to FlareSolverr v1 and caches CF-protected host`() {
        assumePython3Available()

        val directHits = AtomicInteger(0)
        val flareHits = AtomicInteger(0)
        val flarePayloads = CopyOnWriteArrayList<String>()

        val cfChallengeHtml = """
            <html><head><title>Just a moment...</title></head>
            <body><div id="challenge-running">Checking if the site connection is secure</div>
            <script src="/cdn-cgi/challenge-platform/h/b/orchestrate/chl_page/v1"></script></body></html>
        """.trimIndent()
        val solvedWhmcsHtml = """
            <html><body>
              <div id="order-boxes">
                <div class="product">
                  <span class="product-title">BWH THE PLAN</span>
                  <span class="qty">5 Available</span>
                  <div class="price">${'$'}92.00 USD Annually</div>
                  <a href="cart.php?a=add&pid=131" class="btn btn-order-now">Order Now</a>
                </div>
              </div>
            </body></html>
        """.trimIndent()

        server.createContext("/cf-shop/cart.php") { ex ->
            directHits.incrementAndGet()
            ex.responseHeaders.add("cf-mitigated", "challenge")
            respondText(ex, 403, cfChallengeHtml, "text/html; charset=utf-8")
        }
        server.createContext("/v1") { ex ->
            flareHits.incrementAndGet()
            val reqBody = ex.requestBody.bufferedReader(StandardCharsets.UTF_8).readText()
            flarePayloads += reqBody
            val solvedResp = buildString {
                append("""{"status":"ok","message":"Challenge solved!","solution":{""")
                append(""""url":"$baseUrl/cf-shop/cart.php?a=add&pid=131","status":200,"userAgent":"Mozilla/5.0","response":""")
                append(json.encodeToString(solvedWhmcsHtml))
                append("}}")
            }
            respondText(ex, 200, solvedResp, "application/json")
        }

        val url = "$baseUrl/cf-shop/cart.php?a=add&pid=131"
        val config = RemoteDaemonConfigDto(
            serverAlias = "CF-Host",
            flareSolverr = RemoteFlareSolverrDto(
                enabled = true,
                baseUrl = baseUrl,
                maxTimeoutMillis = 30_000,
            ),
            watches = listOf(
                RemoteWatchRuleDto(
                    id = "w-cf",
                    title = "BWH THE PLAN",
                    rawUrl = url,
                    resolvedOrderUrl = url,
                    panelType = MerchantPanelType.WHMCS,
                    pollIntervalSeconds = 60,
                    isEnabled = true,
                ),
            ),
        )
        File(tempDir, "config.json").writeText(json.encodeToString(config), StandardCharsets.UTF_8)

        // First run: 1 direct fetch -> hits CF -> 1 FlareSolverr /v1 solve
        val (rc1, out1) = runPythonDaemon("--once")
        assertEquals("CF pass 1 failed: $out1", 0, rc1)
        assertEquals(1, directHits.get())
        assertEquals(1, flareHits.get())
        val reqJson = json.parseToJsonElement(flarePayloads.single()).jsonObject
        assertEquals("request.get", reqJson["cmd"]?.jsonPrimitive?.content)
        assertEquals(url, reqJson["url"]?.jsonPrimitive?.content)

        val state1 = json.decodeFromString<RemoteDaemonStateDto>(File(tempDir, "state.json").readText())
        assertEquals(RestockStockStatus.IN_STOCK, state1.watches["w-cf"]?.stockStatus)
        assertTrue(state1.watches["w-cf"]?.lastEvidenceSummary.orEmpty().contains("FlareSolverr"))

        // Second run: host cached in _cfProtectedHosts -> skips direct fetch and goes straight to FlareSolverr!
        val (rc2, out2) = runPythonDaemon("--once")
        assertEquals("CF pass 2 failed: $out2", 0, rc2)
        assertEquals(1, directHits.get())
        assertEquals(2, flareHits.get())
    }

    @Test
    fun `http 429 triggers exponential backoff up to maxBackoffMultiplier and deduplicated block alert`() {
        assumePython3Available()

        val statusCode = AtomicInteger(429)
        val webhookAlerts = CopyOnWriteArrayList<String>()

        server.createContext("/limited") { ex ->
            if (statusCode.get() == 429) {
                respondText(ex, 429, "Too Many Requests", "text/plain")
            } else {
                respondText(ex, 200, "<html><body><div class='out-of-stock'>Sold Out</div></body></html>", "text/html")
            }
        }
        server.createContext("/alert-hook") { ex ->
            webhookAlerts += ex.requestBody.bufferedReader(StandardCharsets.UTF_8).readText()
            respondText(ex, 200, """{"ok":true}""", "application/json")
        }

        val url = "$baseUrl/limited"
        val config = RemoteDaemonConfigDto(
            serverAlias = "Backoff-VPS",
            maxBackoffMultiplier = 16,
            consecutiveBlockAlertThreshold = 3,
            pushChannels = RemotePushChannelsDto(
                webhook = RemoteWebhookPushDto(enabled = true, url = "$baseUrl/alert-hook"),
            ),
            watches = listOf(
                RemoteWatchRuleDto(
                    id = "w-429",
                    title = "RateLimited Plan",
                    rawUrl = url,
                    resolvedOrderUrl = url,
                    pollIntervalSeconds = 60,
                    isEnabled = true,
                ),
            ),
        )
        File(tempDir, "config.json").writeText(json.encodeToString(config), StandardCharsets.UTF_8)

        val expectedMultipliers = listOf(2, 4, 8, 16, 16)
        expectedMultipliers.forEachIndexed { idx, expectedMult ->
            val (rc, out) = runPythonDaemon("--once")
            assertEquals("Run ${idx + 1} failed: $out", 0, rc)
            val st = json.decodeFromString<RemoteDaemonStateDto>(File(tempDir, "state.json").readText())
            val w = st.watches["w-429"]!!
            assertEquals(RestockStockStatus.CHECK_ERROR, w.stockStatus)
            assertEquals(idx + 1, w.consecutiveBlocks)
            assertEquals(expectedMult, w.currentBackoffMultiplier)
            if (idx < 2) {
                assertEquals(0, webhookAlerts.size)
            } else {
                // Fired once at consecutiveBlocks == 3 and deduplicated for 4 & 5
                assertEquals(1, webhookAlerts.size)
            }
        }
        assertTrue(webhookAlerts.single().contains("restock_block_alert"))

        // Recovery resets consecutiveBlocks & backoff multiplier back to 1
        statusCode.set(200)
        assertEquals(0, runPythonDaemon("--once").first)
        val recovered = json.decodeFromString<RemoteDaemonStateDto>(File(tempDir, "state.json").readText())
        assertEquals(RestockStockStatus.OUT_OF_STOCK, recovered.watches["w-429"]?.stockStatus)
        assertEquals(0, recovered.watches["w-429"]?.consecutiveBlocks)
        assertEquals(1, recovered.watches["w-429"]?.currentBackoffMultiplier)
    }

    @Test
    fun `probe-url mode returns structured StockAnalysisResult JSON including FlareSolverr and custom keywords`() {
        assumePython3Available()

        val customHtml = """
            <html>
            <head><title>VirtFusion Tokyo KVM</title></head>
            <body>
              <main class="vf-order">
                <div class="package-name">JP-NVMe-4G</div>
                <div class="price">€12.50 EUR Monthly</div>
                <span>MAGIC_AVAILABLE_TOKEN</span>
              </main>
            </body>
            </html>
        """.trimIndent()
        server.createContext("/order/package/jp-4g") { ex ->
            respondText(ex, 200, customHtml, "text/html; charset=utf-8")
        }

        val payloadJson = """
            {
              "rawUrl": "$baseUrl/order/package/jp-4g",
              "customInStockKeyword": "MAGIC_AVAILABLE_TOKEN",
              "customOutOfStockKeyword": "",
              "flareSolverr": {"enabled": false, "baseUrl": "", "maxTimeoutMillis": 30000}
            }
        """.trimIndent()
        val b64 = Base64.getEncoder().encodeToString(payloadJson.toByteArray(StandardCharsets.UTF_8))

        val (rc, out) = runPythonDaemon("--probe-url", b64)
        assertEquals("--probe-url failed: $out", 0, rc)

        val parsed = json.parseToJsonElement(out.trim()).jsonObject
        assertEquals("VIRTFUSION", parsed["panelType"]?.jsonPrimitive?.content)
        assertEquals("IN_STOCK", parsed["stockStatus"]?.jsonPrimitive?.content)
        assertEquals("JP-NVMe-4G", parsed["detectedTitle"]?.jsonPrimitive?.content)
        assertEquals("€12.50/月", parsed["detectedPriceHint"]?.jsonPrimitive?.content)
        assertTrue(parsed["matchedSignal"]?.jsonPrimitive?.content.orEmpty().contains("MAGIC_AVAILABLE_TOKEN"))
        assertEquals(false, parsed["usedFlareSolverr"]?.jsonPrimitive?.content?.toBoolean())
    }

    @Test
    fun `test-push succeeds when enabled channels return 200 and watchdog starts single daemon instance`() {
        assumePython3Available()

        val testHits = AtomicInteger(0)
        server.createContext("/test-hook") { ex ->
            testHits.incrementAndGet()
            respondText(ex, 200, """{"ok":true}""", "application/json")
        }
        val config = RemoteDaemonConfigDto(
            serverAlias = "Watchdog-Test",
            pushChannels = RemotePushChannelsDto(
                webhook = RemoteWebhookPushDto(enabled = true, url = "$baseUrl/test-hook"),
            ),
            watches = emptyList(),
        )
        File(tempDir, "config.json").writeText(json.encodeToString(config), StandardCharsets.UTF_8)

        // 1. Test push succeeds
        val (pushRc, pushOut) = runPythonDaemon("--test-push")
        assertEquals("test-push failed: $pushOut", 0, pushRc)
        assertEquals(1, testHits.get())

        // 2. Watchdog starts detached daemon, writes PID + heartbeat, and is idempotent on 2nd call
        val (wd1Rc, wd1Out) = runPythonDaemon("--watchdog")
        assertEquals("watchdog 1 failed: $wd1Out", 0, wd1Rc)

        val pidFile = File(tempDir, "daemon.pid")
        var pid: Long? = null
        repeat(20) {
            if (pidFile.isFile) {
                pid = pidFile.readText().trim().toLongOrNull()
                if (pid != null) return@repeat
            }
            Thread.sleep(100)
        }
        assertNotNull("Expected daemon.pid to be created by --watchdog", pid)

        try {
            // 2nd watchdog invocation must keep the exact same PID (no duplicate daemon)
            val (wd2Rc, wd2Out) = runPythonDaemon("--watchdog")
            assertEquals("watchdog 2 failed: $wd2Out", 0, wd2Rc)
            assertEquals(pid, pidFile.readText().trim().toLongOrNull())

            val state = json.decodeFromString<RemoteDaemonStateDto>(File(tempDir, "state.json").readText())
            assertEquals(pid, state.daemonPid)
            assertTrue(state.lastHeartbeatEpochMillis > 0L)
        } finally {
            pid?.let { targetPid ->
                runCatching {
                    ProcessBuilder("kill", "-TERM", targetPid.toString()).start().waitFor(5, TimeUnit.SECONDS)
                }
            }
        }
    }

    @Test
    fun `shell script builders enforce loopback Docker binding and safe marker parsing`() {
        val dockerScript = RemoteRestockDaemonScriptBuilder.buildDeployLoopbackFlareSolverrScript()
        assertTrue(dockerScript.contains("pull ghcr.io/flaresolverr/flaresolverr:latest"))
        assertTrue(dockerScript.contains("--shm-size=512m"))
        assertTrue(dockerScript.contains("--log-opt max-size=10m --log-opt max-file=2"))
        assertTrue(dockerScript.contains("-e LANG=en_US"))
        assertTrue(dockerScript.contains("-e TZ=UTC"))
        assertTrue(dockerScript.contains("-e LOG_LEVEL=info"))
        assertFalse(dockerScript.contains("BROWSER_WAIT_TIMEOUT"))
        assertTrue(dockerScript.contains("-p 127.0.0.1:8191:8191"))
        assertTrue(dockerScript.contains("ghcr.io/flaresolverr/flaresolverr:latest"))
        assertTrue(dockerScript.contains("ProxyHandler({})"))
        assertTrue(dockerScript.contains("--noproxy '*'"))
        assertTrue(dockerScript.contains("DOCKER_CMD inspect -f"))
        assertTrue(dockerScript.contains("exit 12"))
        assertTrue(dockerScript.contains("exit 13"))
        assertFalse(dockerScript.contains("0.0.0.0:8191"))
        assertFalse(dockerScript.contains("-p 8191:8191"))

        val uninstallScript = RemoteRestockDaemonScriptBuilder.buildUninstallAndWipeScript()
        assertTrue(uninstallScript.contains("DBUS_SESSION_BUS_ADDRESS"))
        assertTrue(uninstallScript.contains("grep -v 'anode-restock-watchdog'"))
        assertTrue(uninstallScript.contains("*anode_restockd.py*"))
        assertTrue(uninstallScript.contains("rm -rf"))

        val extracted = RemoteRestockDaemonScriptBuilder.extractMarkedJsonPayload(
            "\u001B[1;32mBanner\u001B[0m\n__ANODE_RESTOCK_JSON_BEGIN__\n{\"ok\":true}\n__ANODE_RESTOCK_JSON_END__\n",
        )
        assertEquals("""{"ok":true}""", extracted)

        // Probe URL script splits JSON markers across printf args & uses newlines so PTY echo cannot hijack markers
        val probeUrlCmd = RemoteRestockDaemonScriptBuilder.buildProbeUrlCommand("e30=")
        assertFalse(probeUrlCmd.contains(RemoteRestockDaemonScriptBuilder.JSON_BEGIN_MARKER))
        assertFalse(probeUrlCmd.contains(RemoteRestockDaemonScriptBuilder.JSON_END_MARKER))
        assertTrue(probeUrlCmd.contains("\n"))

        // Even if echoed begin/end markers appear earlier in PTY output, extractMarkedJsonPayload picks the real trailing JSON
        val echoedThenRealJson = """
            root@vps:~# printf '%s\n' '__ANODE_RESTOCK_JSON_BEGIN__'
            > python3 anode_restockd.py --probe-url 'e30='
            > printf '%s\n' '__ANODE_RESTOCK_JSON_END__'
            __ANODE_RESTOCK_JSON_BEGIN__
            {"stockStatus":"IN_STOCK","ok":true}
            __ANODE_RESTOCK_JSON_END__
        """.trimIndent()
        assertEquals(
            """{"stockStatus":"IN_STOCK","ok":true}""",
            RemoteRestockDaemonScriptBuilder.extractMarkedJsonPayload(echoedThenRealJson),
        )

        // Echoed key-value printf lines alone (e.g. command failed before emitting real marker) must NOT match
        val echoedOnlyProbe = """
            root@vps:~# ${RemoteRestockDaemonScriptBuilder.buildEnvironmentProbeScript()}
            sh: syntax error
        """.trimIndent()
        assertNull(RemoteRestockDaemonScriptBuilder.parseEnvironmentProbeOutput(echoedOnlyProbe))

        val echoedOnlyPull = """
            > printf '%s\n' "__ANODE_RESTOCK_PULL__|running=${'$'}RUNNING|keep_alive=${'$'}KEEP_ALIVE|fs_local=${'$'}FS_LOCAL|script_ver=${'$'}SCRIPT_VER"
            connection lost
        """.trimIndent()
        assertNull(RemoteRestockDaemonScriptBuilder.parsePullStatusOutput(echoedOnlyPull))

        val echoedOnlyPrep = """
            > printf '%s\n' "__ANODE_RESTOCK_PREP__|script_ver=${'$'}_sv"
        """.trimIndent()
        assertNull(RemoteRestockDaemonScriptBuilder.parsePrepareScriptVersion(echoedOnlyPrep))

        val echoedOnlyTestPush = """
            > printf '%s\n' "__ANODE_RESTOCK_TEST_PUSH__|ok=1|detail=${'$'}_clean"
        """.trimIndent()
        assertNull(RemoteRestockDaemonScriptBuilder.parseTestPushOutput(echoedOnlyTestPush))

        // Echoed command lines followed by real output at column 0 parse the real values accurately
        val echoedPlusRealProbe = echoedOnlyProbe +
            "\n\u001B[0m__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.11.8|is_root=1|sudo_np=0|systemd=1|user_systemd=0|crontab=1|docker=0|docker_ready=0|mem_total=1024|mem_avail=800|fs_local=0|script_ver=1|running=1|keep_alive=SYSTEMD_SYSTEM\n"
        val parsedProbe = RemoteRestockDaemonScriptBuilder.parseEnvironmentProbeOutput(echoedPlusRealProbe)
        assertNotNull(parsedProbe)
        assertTrue(parsedProbe!!.python3Available)
        assertEquals("3.11.8", parsedProbe.pythonVersion)
        assertEquals(1024L, parsedProbe.totalMemoryMb)

        // Pull status parses server_now_ms accurately for hung-daemon detection
        val parsedPull = RemoteRestockDaemonScriptBuilder.parsePullStatusOutput(
            "__ANODE_RESTOCK_PULL__|running=1|keep_alive=SYSTEMD_SYSTEM|fs_local=1|script_ver=4|server_now_ms=1760000900000\n",
        )
        assertNotNull(parsedPull)
        assertTrue(parsedPull!!.daemonRunning)
        assertEquals(4, parsedPull.installedScriptVersion)
        assertEquals(1_760_000_900_000L, parsedPull.serverNowEpochMillis)
    }

    @Test
    fun `shell builders guard standalone restart against PID race and trap-clean temp push config on early exit`() {
        val installScript = RemoteRestockDaemonScriptBuilder.buildInstallAndStartDaemonScript(
            promoteScriptTmp = true,
            promoteConfigTmp = true,
            promoteStateTmp = false,
        )
        assertTrue(installScript.contains("""kill -0 "${'$'}_pid""""))
        assertTrue(installScript.contains("""kill -KILL "${'$'}_pid""""))
        assertTrue(installScript.contains("DBUS_SESSION_BUS_ADDRESS"))
        assertTrue(installScript.contains("/var/lib/systemd/linger/"))
        assertTrue(installScript.contains("exit 12"))

        val upgradeReloadScript = RemoteRestockDaemonScriptBuilder.buildPromoteConfigAndReloadScript(
            promoteScriptTmp = true,
        )
        assertTrue(upgradeReloadScript.contains("""kill -0 "${'$'}_pid""""))
        assertTrue(upgradeReloadScript.contains("""kill -KILL "${'$'}_pid""""))
        assertTrue(upgradeReloadScript.contains("""[ -f "${'$'}BASE/${RemoteRestockDaemonScriptBuilder.REMOTE_SCRIPT_NAME}" ] || { echo "missing ${RemoteRestockDaemonScriptBuilder.REMOTE_SCRIPT_NAME}" >&2; exit 2; }"""))
        assertTrue(upgradeReloadScript.contains("exit 13"))

        val testPushCmd = RemoteRestockDaemonScriptBuilder.buildTestPushCommand(
            promoteScriptTmp = false,
            useTempConfig = true,
        )
        val trapIdx = testPushCmd.indexOf("trap 'rm -f ")
        val pythonIdx = testPushCmd.indexOf("python3 ")
        assertTrue("Expected trap cleanup in test-push command", trapIdx >= 0)
        assertTrue("Expected EXIT HUP INT TERM trap signals", testPushCmd.contains("EXIT HUP INT TERM"))
        assertTrue("Trap must be registered before invoking python3", trapIdx < pythonIdx)

        // Live POSIX sh check: even when script is missing (early exit 4 before explicit rm),
        // the EXIT trap deletes .test_push_config.json so credentials never linger on disk.
        val fakeHome = Files.createTempDirectory("anode-trap-home").toFile()
        try {
            val restockDir = File(fakeHome, RemoteRestockDaemonScriptBuilder.REMOTE_BASE_DIR_REL).apply { mkdirs() }
            val tempCfg = File(restockDir, RemoteRestockDaemonScriptBuilder.REMOTE_TEST_CONFIG_NAME)
            tempCfg.writeText("""{"pushChannels":{"telegram":{"botToken":"secret"}}}""", StandardCharsets.UTF_8)
            assertTrue(tempCfg.exists())

            val proc = ProcessBuilder("/bin/sh", "-c", testPushCmd).apply {
                environment()["HOME"] = fakeHome.absolutePath
                redirectErrorStream(true)
            }.start()
            val finished = proc.waitFor(10, TimeUnit.SECONDS)
            assertTrue("Shell trap test timed out", finished)
            assertEquals("Expected missing-script early exit code 4", 4, proc.exitValue())
            assertFalse("EXIT trap must delete .test_push_config.json on early failure", tempCfg.exists())
        } finally {
            fakeHome.deleteRecursively()
        }
    }

    @Test
    fun `live python daemon exits promptly on SIGTERM and restarts cleanly via watchdog without race`() {
        assumePython3Available()

        val config = RemoteDaemonConfigDto(
            serverAlias = "Sigterm-Race-Test",
            watches = emptyList(),
        )
        File(tempDir, "config.json").writeText(json.encodeToString(config), StandardCharsets.UTF_8)

        val (wd1Rc, wd1Out) = runPythonDaemon("--watchdog")
        assertEquals("watchdog start failed: $wd1Out", 0, wd1Rc)

        val pidFile = File(tempDir, "daemon.pid")
        var oldPid: Long? = null
        repeat(20) {
            if (pidFile.isFile) {
                oldPid = pidFile.readText().trim().toLongOrNull()
                if (oldPid != null) return@repeat
            }
            Thread.sleep(100)
        }
        val firstPid = requireNotNull(oldPid) { "Expected initial daemon PID" }

        var newPid: Long? = null
        try {
            // Send SIGTERM and confirm daemon exits promptly (< 1.5s thanks to 0.2s sliced sleep)
            val stopStart = System.currentTimeMillis()
            ProcessBuilder("kill", "-TERM", firstPid.toString()).start().waitFor(5, TimeUnit.SECONDS)
            var exited = false
            repeat(30) {
                val alive = ProcessBuilder("kill", "-0", firstPid.toString()).start()
                    .also { it.waitFor(2, TimeUnit.SECONDS) }.exitValue() == 0
                if (!alive) {
                    exited = true
                    return@repeat
                }
                Thread.sleep(50)
            }
            val elapsedMs = System.currentTimeMillis() - stopStart
            assertTrue("Expected daemon to exit cleanly on SIGTERM (elapsed=${elapsedMs}ms)", exited)
            assertTrue("Expected sliced sleep SIGTERM shutdown < 1500ms, got ${elapsedMs}ms", elapsedMs < 1500L)

            // Immediately run --watchdog -> must spawn a fresh daemon with a new PID
            val (wd2Rc, wd2Out) = runPythonDaemon("--watchdog")
            assertEquals("watchdog restart failed: $wd2Out", 0, wd2Rc)
            repeat(20) {
                if (pidFile.isFile) {
                    val candidate = pidFile.readText().trim().toLongOrNull()
                    if (candidate != null && candidate != firstPid) {
                        newPid = candidate
                        return@repeat
                    }
                }
                Thread.sleep(100)
            }
            assertNotNull("Expected watchdog to start fresh daemon PID after stop", newPid)
        } finally {
            listOfNotNull(firstPid, newPid).forEach { targetPid ->
                runCatching {
                    ProcessBuilder("kill", "-TERM", targetPid.toString()).start().waitFor(5, TimeUnit.SECONDS)
                }
            }
        }
    }

    @Test
    fun `live python3 probe-url does not false-positive on HTTP 200 passive CF JSD or login Turnstile and reports SPA shells honestly`() {
        assumePython3Available()

        val flareHits = AtomicInteger(0)

        val whmcsWithPassiveJsd = """
            <!doctype html>
            <html>
            <head><title>Shopping Cart - ZGO</title></head>
            <body>
              <div id="order-standard_cart">
                <form id="frmConfigureProduct" action="cart.php?a=confproduct" method="post">
                  <div class="product-info"><p class="product-title">ZGO 9929 Plan</p></div>
                  <select name="billingcycle" id="inputBillingcycle">
                    <option value="annually" selected>${'$'}39.90 USD Annually</option>
                  </select>
                  <button type="submit" id="btnCompleteProductConfig">Continue</button>
                </form>
              </div>
              <script src="/cdn-cgi/challenge-platform/scripts/jsd/main.js"></script>
              <script src="/cdn-cgi/challenge-platform/h/b/scripts/jsd/main.js"></script>
              <script defer src="https://static.cloudflareinsights.com/beacon.min.js"></script>
            </body>
            </html>
        """.trimIndent()

        val vueSpaWithPassiveJsd = """
            <!doctype html>
            <html lang="zh-CN">
            <head>
              <meta charset="UTF-8" />
              <title>AkileCloud</title>
              <script type="module" crossorigin src="/assets/index-C7x81k2.js"></script>
              <script src="https://challenges.cloudflare.com/turnstile/v0/api.js" async defer></script>
            </head>
            <body>
              <div id="app"></div>
              <script src="/cdn-cgi/challenge-platform/h/g/scripts/jsd/main.js"></script>
              <script>window.__i18n={sec:"安全验证",ray:"Ray ID"};</script>
            </body>
            </html>
        """.trimIndent()

        val nonWhmcsWithLoginTurnstile = """
            <!doctype html>
            <html>
            <head>
              <title>极光云 - 香港 BGP</title>
              <script src="https://challenges.cloudflare.com/turnstile/v0/api.js"></script>
            </head>
            <body>
              <nav><a href="/login">登录</a></nav>
              <main>
                <h1>香港 BGP 2G</h1>
                <p>库存：9台</p>
                <button type="button">立即购买</button>
              </main>
              <div class="login-box"><div class="cf-turnstile"></div><span>安全验证</span></div>
              <footer>Ray ID: 12345abc</footer>
            </body>
            </html>
        """.trimIndent()

        val realCf200Interstitial = """
            <!doctype html>
            <html>
            <head><title>Just a moment...</title></head>
            <body>
              <script>window._cf_chl_opt = {cvId: '3'};</script>
              <script src="/cdn-cgi/challenge-platform/h/b/orchestrate/chl_page/v1"></script>
            </body>
            </html>
        """.trimIndent()

        server.createContext("/whmcs-jsd") { ex ->
            respondText(ex, 200, whmcsWithPassiveJsd, "text/html; charset=utf-8")
        }
        server.createContext("/shop/server") { ex ->
            respondText(ex, 200, vueSpaWithPassiveJsd, "text/html; charset=utf-8")
        }
        server.createContext("/nonwhmcs-turnstile") { ex ->
            respondText(ex, 200, nonWhmcsWithLoginTurnstile, "text/html; charset=utf-8")
        }
        server.createContext("/real-cf-200") { ex ->
            respondText(ex, 200, realCf200Interstitial, "text/html; charset=utf-8")
        }
        server.createContext("/real-cf-403") { ex ->
            ex.responseHeaders.add("cf-mitigated", "challenge")
            respondText(ex, 403, realCf200Interstitial, "text/html; charset=utf-8")
        }
        server.createContext("/v1") { ex ->
            flareHits.incrementAndGet()
            val reqBody = ex.requestBody.bufferedReader(StandardCharsets.UTF_8).readText()
            val solvedHtml = if (reqBody.contains("real-cf-403")) vueSpaWithPassiveJsd else realCf200Interstitial
            val solvedUrl = if (reqBody.contains("real-cf-403")) {
                "$baseUrl/real-cf-403?productId=21&planId=236&cycle=1"
            } else {
                "$baseUrl/real-cf-200"
            }
            val respJson = buildString {
                append("""{"status":"ok","message":"Challenge solved!","solution":{""")
                append(""""url":${json.encodeToString(solvedUrl)},"status":200,"userAgent":"Mozilla/5.0","response":""")
                append(json.encodeToString(solvedHtml))
                append("}}")
            }
            respondText(ex, 200, respJson, "application/json")
        }

        fun probe(url: String, fsEnabled: Boolean = true): Map<String, String?> {
            val payloadJson = """
                {
                  "rawUrl": "$url",
                  "customInStockKeyword": "",
                  "customOutOfStockKeyword": "",
                  "flareSolverr": {"enabled": $fsEnabled, "baseUrl": "$baseUrl", "maxTimeoutMillis": 30000}
                }
            """.trimIndent()
            val b64 = Base64.getEncoder().encodeToString(payloadJson.toByteArray(StandardCharsets.UTF_8))
            val (rc, out) = runPythonDaemon("--probe-url", b64)
            assertEquals("--probe-url failed for $url: $out", 0, rc)
            val obj = json.parseToJsonElement(out.trim()).jsonObject
            return obj.mapValues { (_, v) ->
                val p = v.jsonPrimitive
                if (p.isString) p.content else if (p.content == "null") null else p.content
            }
        }

        // 1. WHMCS HTTP 200 + passive JSD -> IN_STOCK directly without FlareSolverr
        val whmcsRes = probe("$baseUrl/whmcs-jsd")
        assertEquals("IN_STOCK", whmcsRes["stockStatus"])
        assertEquals("false", whmcsRes["usedFlareSolverr"])
        assertEquals("ZGO 9929 Plan", whmcsRes["detectedTitle"])
        assertEquals(0, flareHits.get())

        // 2. Vue SPA HTTP 200 + passive JSD + Turnstile script -> UNKNOWN with honest SPA diagnostic, zero FlareSolverr calls!
        val spaRes = probe("$baseUrl/shop/server?areaId=1&nodeId=2&productId=21&planId=236&cycle=1")
        assertEquals("UNKNOWN", spaRes["stockStatus"])
        assertEquals("false", spaRes["usedFlareSolverr"])
        assertNull(spaRes["errorMessage"])
        assertTrue(
            "Expected SPA signal, got: ${spaRes["matchedSignal"]}",
            spaRes["matchedSignal"].orEmpty().contains("SPA"),
        )
        assertEquals(0, flareHits.get())

        // 3. Non-WHMCS HTTP 200 storefront with login Turnstile + 安全验证 + Ray ID -> IN_STOCK
        val storefrontRes = probe("$baseUrl/nonwhmcs-turnstile")
        assertEquals("IN_STOCK", storefrontRes["stockStatus"])
        assertEquals("false", storefrontRes["usedFlareSolverr"])
        assertEquals(0, flareHits.get())

        // 4. Real CF 403 -> FlareSolverr returns HTTP 200 Vue SPA that still has passive JSD script
        //    -> MUST NOT fail with "解盾后页面仍停留在 Cloudflare 安全验证 (HTTP 200)"!
        val solvedSpaRes = probe("$baseUrl/real-cf-403?productId=21&planId=236&cycle=1", fsEnabled = true)
        assertEquals("UNKNOWN", solvedSpaRes["stockStatus"])
        assertEquals("true", solvedSpaRes["usedFlareSolverr"])
        assertNull(solvedSpaRes["errorMessage"])
        assertTrue(solvedSpaRes["matchedSignal"].orEmpty().contains("SPA"))
        assertEquals(1, flareHits.get())

        // 5. Real CF HTTP 200 interstitial (_cf_chl_opt + Just a moment... + orchestrate/chl_page) IS detected!
        val realCfDirect = probe("$baseUrl/real-cf-200", fsEnabled = false)
        assertEquals("CHECK_ERROR", realCfDirect["stockStatus"])
        assertTrue(realCfDirect["matchedSignal"].orEmpty().contains("Cloudflare"))

        // 6. Real CF HTTP 200 interstitial returned by FlareSolverr still fails as CHECK_ERROR!
        val stillBlocked = probe("$baseUrl/real-cf-200", fsEnabled = true)
        assertEquals("CHECK_ERROR", stillBlocked["stockStatus"])
        assertTrue(stillBlocked["errorMessage"].orEmpty().contains("解盾后页面仍停留在 Cloudflare"))
        assertEquals(2, flareHits.get())
    }

    @Test
    fun `buildProbeUrlCommand with promoteScriptTmp atomically promotes staged v2 script with 0600 permissions`() {
        assumePython3Available()
        val fakeHome = Files.createTempDirectory("anode-probe-promote-test").toFile()
        try {
            val restockDir = File(fakeHome, RemoteRestockDaemonScriptBuilder.REMOTE_BASE_DIR_REL).apply { mkdirs() }
            val liveScript = File(restockDir, RemoteRestockDaemonScriptBuilder.REMOTE_SCRIPT_NAME)
            liveScript.writeText("#!/usr/bin/env python3\nSCRIPT_VERSION = 1\n", StandardCharsets.UTF_8)

            val uniqueTmpName = ".${RemoteRestockDaemonScriptBuilder.REMOTE_SCRIPT_NAME}.probe.abcdef123456.tmp"
            val stagedScript = File(restockDir, uniqueTmpName)
            val latestSource = RemoteRestockDaemonScriptBuilder.buildPythonDaemonScript()
            stagedScript.writeText(latestSource, StandardCharsets.UTF_8)

            // Verify version is bumped to 5 and payload is delivered via stdin heredoc (not CLI arg)
            assertEquals(5, RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION)
            assertTrue(latestSource.contains("SCRIPT_VERSION = 5"))

            // Unsafe stagedScriptTmpName must be rejected
            val badNameRejected = runCatching {
                RemoteRestockDaemonScriptBuilder.buildProbeUrlCommand(
                    base64Payload = "e30=",
                    promoteScriptTmp = true,
                    stagedScriptTmpName = "../evil.tmp",
                )
            }.isFailure
            assertTrue("Expected path traversal stagedScriptTmpName to be rejected", badNameRejected)

            val probeUrl = "$baseUrl/probe-promote-check"
            server.createContext("/probe-promote-check") { ex ->
                respondText(ex, 200, "<html><head><title>Shop</title><script type=\"module\" src=\"/assets/app.js\"></script></head><body><div id=\"app\"></div></body></html>", "text/html; charset=utf-8")
            }
            val payloadB64 = Base64.getEncoder().encodeToString(
                """{"rawUrl":"$probeUrl"}""".toByteArray(StandardCharsets.UTF_8),
            )
            val cmd = RemoteRestockDaemonScriptBuilder.buildProbeUrlCommand(
                base64Payload = payloadB64,
                promoteScriptTmp = true,
                stagedScriptTmpName = uniqueTmpName,
            )
            assertTrue(cmd.contains("""trap 'rm -f "${'$'}BASE/$uniqueTmpName" 2>/dev/null || true' EXIT HUP INT TERM"""))
            assertTrue(cmd.contains("--probe-url - <<'${RemoteRestockDaemonScriptBuilder.PROBE_PAYLOAD_HEREDOC_DELIMITER}'"))
            assertFalse("Probe payload must not be placed on python3 CLI line", cmd.lineSequence().any { it.contains("--probe-url") && it.contains(payloadB64) })
            val proc = ProcessBuilder("/bin/sh", "-c", cmd).apply {
                environment()["HOME"] = fakeHome.absolutePath
                redirectErrorStream(true)
            }.start()
            val out = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            assertTrue("Probe promote shell timed out: $out", proc.waitFor(20, TimeUnit.SECONDS))
            assertEquals("Probe promote failed: $out", 0, proc.exitValue())

            assertFalse(stagedScript.exists())
            assertTrue(liveScript.readText(StandardCharsets.UTF_8).contains("SCRIPT_VERSION = 5"))
            runCatching {
                val perms = Files.getPosixFilePermissions(liveScript.toPath())
                assertEquals("rw-------", PosixFilePermissions.toString(perms))
            }

            // Missing staged tmp file must fail fast with exit 5 rather than running stale script
            val missingProc = ProcessBuilder("/bin/sh", "-c", cmd).apply {
                environment()["HOME"] = fakeHome.absolutePath
                redirectErrorStream(true)
            }.start()
            assertTrue(missingProc.waitFor(10, TimeUnit.SECONDS))
            assertEquals("Expected missing staged tmp file to exit 5", 5, missingProc.exitValue())

            val jsonOut = RemoteRestockDaemonScriptBuilder.extractMarkedJsonPayload(out)
            assertNotNull(jsonOut)
            val parsed = json.parseToJsonElement(jsonOut!!).jsonObject
            assertEquals("UNKNOWN", parsed["stockStatus"]?.jsonPrimitive?.content)
            assertTrue(parsed["matchedSignal"]?.jsonPrimitive?.content.orEmpty().contains("SPA"))
        } finally {
            fakeHome.deleteRecursively()
        }
    }

    @Test
    fun `live python daemon parses FlareSolverr HTTP 500 JSON errors, bypasses loopback proxy, and handles WHMCS friendly OOS redirects cleanly`() {
        assumePython3Available()

        val cfChallengeHtml = """
            <html><head><title>Just a moment...</title></head>
            <body><div id="challenge-running">Checking if the site connection is secure</div>
            <script src="/cdn-cgi/challenge-platform/h/b/orchestrate/chl_page/v1"></script></body></html>
        """.trimIndent()
        val greenCloudFriendlyOosHtml = """
            <!doctype html>
            <html>
            <head><title>Shopping Cart - GreenCloud</title></head>
            <body>
              <header><nav><a href="/billing/store/10gbps-windows-vps">10Gbps Windows VPS</a></nav></header>
              <div id="order-standard_cart">
                <h1>Shopping Cart</h1>
                <h1 class="font-size-36">Oops, there's a problem...</h1>
                <div class="alert alert-danger error-heading">Out of Stock</div>
                <p>We are currently out of stock on this item so orders for it have been suspended until more stock is available.</p>
                <a href="javascript:history.go(-1)" class="btn btn-default">Go back &amp; try again</a>
              </div>
            </body>
            </html>
        """.trimIndent()
        val catalogRedirectHtml = """
            <html><head><title>Shopping Cart - GreenCloud</title></head>
            <body>
              <div id="products">
                <div class="product"><a href="/billing/store/budget-kvm-sale/p1" class="btn btn-order-now">Order Now</a></div>
                <div class="product"><a href="/billing/store/budget-kvm-sale/p2" class="btn btn-order-now">Order Now</a></div>
              </div>
            </body></html>
        """.trimIndent()

        var flareStatusCode = 500
        var flareResponseBody = """{"status":"error","message":"Error: Error solving the challenge. Timeout after 60.0 seconds.","version":"3.5.2"}"""

        server.createContext("/billing/aff.php") { ex ->
            ex.responseHeaders.add("cf-mitigated", "challenge")
            respondText(ex, 403, cfChallengeHtml, "text/html; charset=utf-8")
        }
        server.createContext("/billing/catalog-aff.php") { ex ->
            ex.responseHeaders.add("Location", "/billing/store/budget-kvm-sale")
            respondText(ex, 302, "", "text/html; charset=utf-8")
        }
        server.createContext("/billing/store/budget-kvm-sale") { ex ->
            respondText(ex, 200, catalogRedirectHtml, "text/html; charset=utf-8")
        }
        server.createContext("/v1") { ex ->
            ex.requestBody.readBytes()
            respondText(ex, flareStatusCode, flareResponseBody, "application/json")
        }

        fun probeWithEnv(targetUrl: String, extraEnv: Map<String, String> = emptyMap()): Map<String, String?> {
            val payloadJson = """
                {
                  "rawUrl": "$targetUrl",
                  "customInStockKeyword": "",
                  "customOutOfStockKeyword": "",
                  "flareSolverr": {"enabled": true, "baseUrl": "$baseUrl", "maxTimeoutMillis": 30000}
                }
            """.trimIndent()
            val b64 = Base64.getEncoder().encodeToString(payloadJson.toByteArray(StandardCharsets.UTF_8))
            val proc = ProcessBuilder(
                "python3",
                scriptFile.absolutePath,
                "--dir",
                tempDir.absolutePath,
                "--probe-url",
                b64,
            ).apply {
                environment().putAll(extraEnv)
                redirectErrorStream(true)
            }.start()
            val out = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            assertTrue("python probe timed out: $out", proc.waitFor(20, TimeUnit.SECONDS))
            assertEquals("python probe failed: $out", 0, proc.exitValue())
            val obj = json.parseToJsonElement(out.trim()).jsonObject
            return obj.mapValues { (_, v) ->
                runCatching { v.jsonPrimitive.content }.getOrNull()?.takeUnless { it == "null" }
            }
        }

        // 1. FlareSolverr HTTP 500 JSON timeout -> clear Chinese timeout diagnostic + transient=true (NOT generic HTTP 500!)
        val timeoutRes = probeWithEnv("$baseUrl/billing/aff.php?pid=1563")
        assertEquals("CHECK_ERROR", timeoutRes["stockStatus"])
        assertEquals("true", timeoutRes["isTransientNetworkError"])
        assertTrue("Expected timeout diagnostic, got: ${timeoutRes["errorMessage"]}", timeoutRes["errorMessage"].orEmpty().contains("解盾超时"))
        assertTrue(timeoutRes["errorMessage"].orEmpty().contains("Timeout after 60.0 seconds."))

        // 2. FlareSolverr HTTP 500 IP blocked -> clear Chinese IP-blocked diagnostic + transient=false
        flareStatusCode = 500
        flareResponseBody = """{"status":"error","message":"Error: Error solving the challenge. Cloudflare has blocked this request. Probably your IP is banned for this site."}"""
        val ipBlockedRes = probeWithEnv("$baseUrl/billing/aff.php?pid=1563")
        assertEquals("CHECK_ERROR", ipBlockedRes["stockStatus"])
        assertEquals("false", ipBlockedRes["isTransientNetworkError"])
        assertTrue(ipBlockedRes["errorMessage"].orEmpty().contains("出口 IP 被 Cloudflare 拦截"))

        // 3. FlareSolverr HTTP 500 Chromium crash -> clear browser crash diagnostic + transient=true
        flareStatusCode = 500
        flareResponseBody = """{"status":"error","message":"Error: Error solving the challenge. Message: unknown error: session deleted because of page crash"}"""
        val crashRes = probeWithEnv("$baseUrl/billing/aff.php?pid=1563")
        assertEquals("CHECK_ERROR", crashRes["stockStatus"])
        assertEquals("true", crashRes["isTransientNetworkError"])
        assertTrue(crashRes["errorMessage"].orEmpty().contains("浏览器崩溃或内存不足"))

        // 4. FlareSolverr succeeds and resolves to WHMCS friendly product OOS page (must be OUT_OF_STOCK, NOT catalog error / NOT "£10")
        flareStatusCode = 200
        flareResponseBody = buildString {
            append("""{"status":"ok","message":"Challenge solved!","solution":{""")
            append(""""url":"$baseUrl/billing/store/storage-kvm-sale/jp10gbpsstorage-05tb-iij","status":200,"userAgent":"Mozilla/5.0","response":""")
            append(json.encodeToString(greenCloudFriendlyOosHtml))
            append("}}")
        }
        val solvedFriendlyOos = probeWithEnv("$baseUrl/billing/aff.php?pid=1563")
        assertEquals("OUT_OF_STOCK", solvedFriendlyOos["stockStatus"])
        assertEquals("true", solvedFriendlyOos["usedFlareSolverr"])
        assertEquals("", solvedFriendlyOos["detectedPriceHint"])
        assertNull(solvedFriendlyOos["errorMessage"])

        // 4b. Loopback FlareSolverr call bypasses system http_proxy / HTTP_PROXY env vars
        val cachedState = """{"scriptVersion":3,"_cfProtectedHosts":{"127.0.0.1":${System.currentTimeMillis()}},"watches":{}}"""
        File(tempDir, "state.json").writeText(cachedState, StandardCharsets.UTF_8)
        val proxyCfg = RemoteDaemonConfigDto(
            serverAlias = "Proxy-Bypass-VPS",
            flareSolverr = RemoteFlareSolverrDto(enabled = true, baseUrl = baseUrl, maxTimeoutMillis = 30_000),
            watches = listOf(
                RemoteWatchRuleDto(
                    id = "w-proxy-bypass",
                    title = "GreenCloud JP",
                    rawUrl = "$baseUrl/billing/aff.php?pid=1563",
                    resolvedOrderUrl = "$baseUrl/billing/aff.php?pid=1563",
                    panelType = MerchantPanelType.WHMCS,
                    pollIntervalSeconds = 60,
                    isEnabled = true,
                ),
            ),
        )
        File(tempDir, "config.json").writeText(json.encodeToString(proxyCfg), StandardCharsets.UTF_8)
        val proxyProc = ProcessBuilder(
            "python3",
            scriptFile.absolutePath,
            "--dir",
            tempDir.absolutePath,
            "--once",
        ).apply {
            environment()["http_proxy"] = "http://127.0.0.1:1"
            environment()["HTTP_PROXY"] = "http://127.0.0.1:1"
            redirectErrorStream(true)
        }.start()
        val proxyOut = proxyProc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
        assertTrue("proxy bypass --once timed out: $proxyOut", proxyProc.waitFor(20, TimeUnit.SECONDS))
        assertEquals("proxy bypass --once failed: $proxyOut", 0, proxyProc.exitValue())
        val proxyState = json.decodeFromString<RemoteDaemonStateDto>(File(tempDir, "state.json").readText())
        assertEquals(RestockStockStatus.OUT_OF_STOCK, proxyState.watches["w-proxy-bypass"]?.stockStatus)
        assertNull(proxyState.watches["w-proxy-bypass"]?.lastErrorMessage)

        // 5. WHMCS redirect to 1-segment category catalog page `/billing/store/budget-kvm-sale` is still blocked as CHECK_ERROR
        val catalogRes = probeWithEnv("$baseUrl/billing/catalog-aff.php?pid=999")
        assertEquals("CHECK_ERROR", catalogRes["stockStatus"])
        assertTrue(catalogRes["errorMessage"].orEmpty().contains("目录页"))
    }

    @Test
    fun `live python v4 enforces 8 parity rules HTTP 308 CookieJar IRI secret redaction push retries and edit-reset`() {
        assumePython3Available()

        val tgCalls = AtomicInteger(0)
        val tgHadMarkupFirst = java.util.concurrent.atomic.AtomicBoolean(false)
        val tgHadMarkupSecond = java.util.concurrent.atomic.AtomicBoolean(true)
        val whCalls = AtomicInteger(0)

        server.createContext("/p-10-avail") { ex ->
            respondText(ex, 200, "<html><body><main><div>10 available</div><p>仅10 USD/月</p></main></body></html>", "text/html; charset=utf-8")
        }
        server.createContext("/p-inline-span-qty") { ex ->
            respondText(
                ex,
                200,
                """<html><body><main><span class="product-title">BWH Plan</span><span class="qty">10 Available</span></main></body></html>""",
                "text/html; charset=utf-8",
            )
        }
        server.createContext("/p-1000-avail") { ex ->
            respondText(ex, 200, "<html><body><main><div>1,000 available</div><div class='price'>$1,299.00/yr</div></main></body></html>", "text/html; charset=utf-8")
        }
        server.createContext("/p-not-in-stock") { ex ->
            respondText(ex, 200, "<html><body><main><p>Currently not in stock</p></main></body></html>", "text/html; charset=utf-8")
        }
        server.createContext("/p-no-cn") { ex ->
            respondText(ex, 200, "<html><body><main><p>没有货，暂无现货</p></main></body></html>", "text/html; charset=utf-8")
        }
        server.createContext("/p-hidden-select") { ex ->
            val html = """
                <html><body><main>
                  <div style="display: none">Out of stock</div>
                  <div class="price"><span class="price__badge-sold-out">Sold out</span><span>$9.99/mo</span></div>
                  <form id="frmConfigureProduct" action="cart.php?a=confproduct">
                    <select name="configoption[1]"><option>Tokyo (In Stock)<option>LA (Out of Stock)</select>
                    <select name="billingcycle"><option selected>Monthly - $9.99</option></select>
                    <button id="btnCompleteProductConfig" type="submit">Continue</button>
                  </form>
                  <section class="related products"><div>Other Plan - Sold Out</div></section>
                </main></body></html>
            """.trimIndent()
            respondText(ex, 200, html, "text/html; charset=utf-8")
        }
        server.createContext("/p-qty-1") { ex ->
            respondText(ex, 200, "<html><body><main><p>Quantity: 1</p></main></body></html>", "text/html; charset=utf-8")
        }
        server.createContext("/p-back-in-stock-cta") { ex ->
            respondText(
                ex,
                200,
                "<html><body><main><h1>Back in stock!</h1><p>Previously waitlist only, now available!</p><a class='btn' href='/checkout'>Order Now</a></main></body></html>",
                "text/html; charset=utf-8",
            )
        }
        server.createContext("/p-notify-back-in-stock") { ex ->
            respondText(
                ex,
                200,
                "<html><body><main><p>Notify me when back in stock</p></main></body></html>",
                "text/html; charset=utf-8",
            )
        }
        server.createContext("/p-select-with-cta") { ex ->
            val html = """
                <html><body><main>
                  <h1>Tokyo KVM</h1>
                  <select name="region">
                    <option value="tyo">Tokyo (In Stock)</option>
                    <option value="lax">Los Angeles (Out of Stock)</option>
                  </select>
                  <a class="btn btn-primary" href="/order/tyo">Order Now</a>
                </main></body></html>
            """.trimIndent()
            respondText(ex, 200, html, "text/html; charset=utf-8")
        }
        server.createContext("/whmcs-home-redir") { ex ->
            ex.responseHeaders.set("Location", "/index.php")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        server.createContext("/index.php") { ex ->
            respondText(
                ex,
                200,
                "<html><body><main><h1>Welcome to Host</h1><a class='btn' href='/cart.php'>Order Now</a></main></body></html>",
                "text/html; charset=utf-8",
            )
        }
        server.createContext("/p-308") { ex ->
            ex.responseHeaders.set("Location", "/p-10-avail")
            ex.sendResponseHeaders(308, -1)
            ex.close()
        }
        server.createContext("/cart.php") { ex ->
            val q = ex.requestURI.rawQuery.orEmpty()
            if (q.contains("a=add")) {
                ex.responseHeaders.set("Set-Cookie", "WHMCSsess=tok42; Path=/")
                ex.responseHeaders.set("Location", "/cart.php?a=confproduct&i=0")
                ex.sendResponseHeaders(302, -1)
                ex.close()
            } else {
                val cookie = ex.requestHeaders.getFirst("Cookie").orEmpty()
                val body = if (cookie.contains("WHMCSsess=tok42")) {
                    """<html><body><div id="order-standard_cart"><form id="frmConfigureProduct" action="cart.php?a=confproduct"><select name="billingcycle"><option>$19.99/yr</option></select><button id="btnCompleteProductConfig" type="submit">Continue</button></form></div></body></html>"""
                } else {
                    """<html><body><p>Your Shopping Cart is Empty</p></body></html>"""
                }
                respondText(ex, 200, body, "text/html; charset=utf-8")
            }
        }
        val cnVpsHandler: (HttpExchange) -> Unit = { ex ->
            respondText(ex, 200, "<html><body><main><h1>CN VPS</h1><button>Order Now</button></main></body></html>", "text/html; charset=utf-8")
        }
        server.createContext("/产品/vps", cnVpsHandler)
        server.createContext("/%E4%BA%A7%E5%93%81/vps", cnVpsHandler)
        server.createContext("/tg/bot123456:SECRET_TG_TOKEN_XYZ/sendMessage") { ex ->
            val body = ex.requestBody.bufferedReader(StandardCharsets.UTF_8).readText()
            val call = tgCalls.incrementAndGet()
            if (call == 1) {
                tgHadMarkupFirst.set(body.contains("reply_markup"))
                respondText(ex, 400, """{"ok":false,"description":"Bad Request: BUTTON_URL_INVALID"}""", "application/json")
            } else {
                tgHadMarkupSecond.set(body.contains("reply_markup"))
                respondText(ex, 200, """{"ok":true}""", "application/json")
            }
        }
        server.createContext("/wh-retry") { ex ->
            if (whCalls.incrementAndGet() == 1) {
                respondText(ex, 503, "busy", "text/plain")
            } else {
                respondText(ex, 200, """{"ok":true}""", "application/json")
            }
        }
        server.createContext("/wh-leak-test") { ex ->
            respondText(ex, 401, "rejected secret MY_WEBHOOK_SECRET_999", "text/plain")
        }

        fun probe(targetUrl: String): Map<String, String?> {
            val payloadJson = """{"rawUrl":"$targetUrl","customInStockKeyword":"","customOutOfStockKeyword":"","flareSolverr":{"enabled":false,"baseUrl":"","maxTimeoutMillis":30000}}"""
            val b64 = Base64.getEncoder().encodeToString(payloadJson.toByteArray(StandardCharsets.UTF_8))
            val (rc, out) = runPythonDaemon("--probe-url", b64)
            assertEquals("--probe-url failed for $targetUrl: $out", 0, rc)
            return json.parseToJsonElement(out.trim()).jsonObject.mapValues { (_, v) ->
                runCatching { v.jsonPrimitive.content }.getOrNull()?.takeUnless { it == "null" }
            }
        }

        val r10 = probe("$baseUrl/p-10-avail")
        assertEquals("IN_STOCK", r10["stockStatus"])
        assertEquals("$10/月", r10["detectedPriceHint"])
        assertEquals("IN_STOCK", probe("$baseUrl/p-inline-span-qty")["stockStatus"])

        val r1000 = probe("$baseUrl/p-1000-avail")
        assertEquals("IN_STOCK", r1000["stockStatus"])
        assertEquals("$1,299.00/年", r1000["detectedPriceHint"])

        assertEquals("OUT_OF_STOCK", probe("$baseUrl/p-not-in-stock")["stockStatus"])
        assertEquals("OUT_OF_STOCK", probe("$baseUrl/p-no-cn")["stockStatus"])
        assertEquals("IN_STOCK", probe("$baseUrl/p-hidden-select")["stockStatus"])
        assertEquals("UNKNOWN", probe("$baseUrl/p-qty-1")["stockStatus"])
        assertEquals("IN_STOCK", probe("$baseUrl/p-back-in-stock-cta")["stockStatus"])
        assertEquals("OUT_OF_STOCK", probe("$baseUrl/p-notify-back-in-stock")["stockStatus"])
        assertEquals("IN_STOCK", probe("$baseUrl/p-select-with-cta")["stockStatus"])
        val whmcsHomeRedir = probe("$baseUrl/whmcs-home-redir?cart.php&pid=99")
        assertEquals("CHECK_ERROR", whmcsHomeRedir["stockStatus"])
        assertTrue(whmcsHomeRedir["errorMessage"].orEmpty().contains("目录页"))
        assertEquals("IN_STOCK", probe("$baseUrl/p-308")["stockStatus"])
        assertEquals("IN_STOCK", probe("$baseUrl/cart.php?a=add&pid=42")["stockStatus"])
        assertEquals("IN_STOCK", probe("$baseUrl/产品/vps")["stockStatus"])

        // Telegram 400 BUTTON_URL_INVALID fallback + Webhook 503 retry succeed in --test-push
        val retryCfg = RemoteDaemonConfigDto(
            serverAlias = "Retry-Test",
            pushChannels = RemotePushChannelsDto(
                telegram = RemoteTelegramPushDto(
                    enabled = true,
                    botToken = "123456:SECRET_TG_TOKEN_XYZ",
                    chatId = "777",
                    apiBaseUrl = "$baseUrl/tg",
                ),
                webhook = RemoteWebhookPushDto(
                    enabled = true,
                    url = "$baseUrl/wh-retry",
                ),
            ),
            watches = emptyList(),
        )
        File(tempDir, "config.json").writeText(json.encodeToString(retryCfg), StandardCharsets.UTF_8)
        val testPushProc = ProcessBuilder(
            "python3", scriptFile.absolutePath, "--dir", tempDir.absolutePath, "--test-push",
        ).apply {
            environment()["ANODE_PUSH_RETRY_BASE_SEC"] = "0.02"
            redirectErrorStream(true)
        }.start()
        val testPushOut = testPushProc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
        assertTrue(testPushProc.waitFor(15, TimeUnit.SECONDS))
        assertEquals("Expected retry test-push to succeed: $testPushOut", 0, testPushProc.exitValue())
        assertEquals(2, tgCalls.get())
        assertTrue(tgHadMarkupFirst.get())
        assertFalse(tgHadMarkupSecond.get())
        assertEquals(2, whCalls.get())

        // Secret redaction in --test-push failure output
        val leakCfg = RemoteDaemonConfigDto(
            serverAlias = "Redact-Test",
            pushChannels = RemotePushChannelsDto(
                webhook = RemoteWebhookPushDto(
                    enabled = true,
                    url = "$baseUrl/wh-leak-test",
                    secretValue = "MY_WEBHOOK_SECRET_999",
                ),
            ),
            watches = emptyList(),
        )
        File(tempDir, "config.json").writeText(json.encodeToString(leakCfg), StandardCharsets.UTF_8)
        val (leakRc, leakOut) = runPythonDaemon("--test-push")
        assertEquals(1, leakRc)
        assertFalse("Secret must be redacted from test-push output: $leakOut", leakOut.contains("MY_WEBHOOK_SECRET_999"))
        assertTrue("Expected [REDACTED] marker in output: $leakOut", leakOut.contains("[REDACTED]"))

        // Edit-reset: changing rawUrl resets armed OOS state so watch doesn't false-alert on a new product
        val w1OosCfg = RemoteDaemonConfigDto(
            serverAlias = "EditReset-Test",
            watches = listOf(
                RemoteWatchRuleDto(
                    id = "w-edit",
                    title = "",
                    rawUrl = "$baseUrl/p-not-in-stock",
                    resolvedOrderUrl = "$baseUrl/p-not-in-stock",
                    pollIntervalSeconds = 60,
                    isEnabled = true,
                ),
            ),
        )
        File(tempDir, "config.json").writeText(json.encodeToString(w1OosCfg), StandardCharsets.UTF_8)
        assertEquals(0, runPythonDaemon("--once").first)
        val armedState = json.decodeFromString<RemoteDaemonStateDto>(File(tempDir, "state.json").readText())
        assertTrue(armedState.watches["w-edit"]!!.alertWaveArmed)

        // Now change rawUrl to an IN_STOCK endpoint -> edit-reset disarms before checking, so NO wave event fires
        val w1EditedCfg = w1OosCfg.copy(
            watches = listOf(
                w1OosCfg.watches.first().copy(
                    rawUrl = "$baseUrl/p-1000-avail",
                    resolvedOrderUrl = "$baseUrl/p-1000-avail",
                ),
            ),
        )
        File(tempDir, "config.json").writeText(json.encodeToString(w1EditedCfg), StandardCharsets.UTF_8)
        assertEquals(0, runPythonDaemon("--once").first)
        val editedState = json.decodeFromString<RemoteDaemonStateDto>(File(tempDir, "state.json").readText())
        val editedWatch = editedState.watches["w-edit"]!!
        assertEquals(RestockStockStatus.IN_STOCK, editedWatch.stockStatus)
        assertEquals("$1,299.00/年", editedWatch.detectedPriceHint)
        assertFalse(File(tempDir, "events.jsonl").exists())
    }

    @Test
    fun `live python daemon caches redirected finalHost for FlareSolverr, evicts CF cache on transient error, and accepts stdin probe-url`() {
        assumePython3Available()

        val redirectHits = AtomicInteger(0)
        val finalDirectHits = AtomicInteger(0)
        val flareHits = AtomicInteger(0)
        val flareFailMode = AtomicBoolean(false)

        val localServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = localServer.address.port
        val redirectorBase = "http://localhost:$port"
        val finalBase = "http://127.0.0.1:$port"

        localServer.createContext("/redir") { ex ->
            redirectHits.incrementAndGet()
            ex.responseHeaders.set("Location", "$finalBase/final-product")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        localServer.createContext("/final-product") { ex ->
            finalDirectHits.incrementAndGet()
            respondText(
                ex,
                403,
                "<html><title>Just a moment...</title><body>Checking your browser before accessing</body></html>",
                "text/html",
            )
        }
        localServer.createContext("/flaresolverr/v1") { ex ->
            val callNum = flareHits.incrementAndGet()
            val body = ex.requestBody.bufferedReader(StandardCharsets.UTF_8).readText()
            if (flareFailMode.get()) {
                respondText(ex, 500, """{"status":"error","message":"challenge solver timeout"}""", "application/json")
            } else {
                val respJson = """
                    {
                      "status": "ok",
                      "solution": {
                        "url": "$finalBase/final-product",
                        "status": 200,
                        "response": "<html><body><div id=\"order-standard_cart\"><form id=\"frmConfigureProduct\" action=\"cart.php?a=confproduct\"><button type=\"submit\" id=\"btnCompleteProductConfig\">Continue</button></form></div><!-- call=$callNum --></body></html>"
                      }
                    }
                """.trimIndent()
                respondText(ex, 200, respJson, "application/json")
            }
        }
        localServer.start()

        try {
            // 1. Stdin probe-url ("--probe-url -") works cleanly without exposing payload in argv
            val probeJson = """
                {
                  "rawUrl": "$redirectorBase/redir",
                  "flareSolverr": {
                    "enabled": true,
                    "baseUrl": "$finalBase/flaresolverr/v1",
                    "timeoutMillis": 10000
                  }
                }
            """.trimIndent()
            val probeB64 = Base64.getEncoder().encodeToString(probeJson.toByteArray(StandardCharsets.UTF_8))
            val probeProc = ProcessBuilder(
                "python3", scriptFile.absolutePath, "--dir", tempDir.absolutePath, "--probe-url", "-",
            ).apply {
                redirectErrorStream(true)
            }.start()
            probeProc.outputStream.bufferedWriter(StandardCharsets.UTF_8).use {
                it.write(probeB64)
                it.newLine()
            }
            val probeOut = probeProc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            assertTrue("stdin probe timed out", probeProc.waitFor(15, TimeUnit.SECONDS))
            assertEquals("stdin probe failed: $probeOut", 0, probeProc.exitValue())
            assertTrue("Expected IN_STOCK from stdin probe: $probeOut", probeOut.contains("\"stockStatus\":\"IN_STOCK\"") || probeOut.contains("\"stockStatus\": \"IN_STOCK\""))

            // 2. Verify analyze_url caches finalHost ("127.0.0.1") rather than redirector host ("localhost")
            val pyCheck = """
                import importlib.util, sys
                spec = importlib.util.spec_from_file_location("rd", sys.argv[1])
                rd = importlib.util.module_from_spec(spec)
                spec.loader.exec_module(rd)
                fs = {"enabled": True, "baseUrl": "$finalBase/flaresolverr/v1", "timeoutMillis": 10000}
                cache = {}
                r1 = rd.analyze_url("$redirectorBase/redir", fs_cfg=fs, cf_cache=cache)
                assert r1["stockStatus"] == "IN_STOCK", r1
                assert "127.0.0.1" in cache, list(cache.keys())
                assert "localhost" not in cache, list(cache.keys())
                print("PHASE1_OK")
            """.trimIndent()
            val p1 = ProcessBuilder("python3", "-c", pyCheck, scriptFile.absolutePath)
                .apply { redirectErrorStream(true) }.start()
            val out1 = p1.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            assertTrue(p1.waitFor(15, TimeUnit.SECONDS))
            assertEquals("Phase 1 failed: $out1", 0, p1.exitValue())
            assertTrue(out1.contains("PHASE1_OK"))

            // 3. Verify transient FlareSolverr failure evicts the cached host from cf_cache
            flareFailMode.set(true)
            val pyEvict = """
                import importlib.util, sys
                spec = importlib.util.spec_from_file_location("rd", sys.argv[1])
                rd = importlib.util.module_from_spec(spec)
                spec.loader.exec_module(rd)
                fs = {"enabled": True, "baseUrl": "$finalBase/flaresolverr/v1", "timeoutMillis": 10000}
                cache = {"127.0.0.1": rd.now_millis()}
                r2 = rd.analyze_url("$finalBase/final-product", fs_cfg=fs, cf_cache=cache)
                assert r2["stockStatus"] == "CHECK_ERROR", r2
                assert "127.0.0.1" not in cache, f"Expected CF cache eviction on transient FlareSolverr error, cache={cache}"
                print("PHASE2_OK")
            """.trimIndent()
            val p2 = ProcessBuilder("python3", "-c", pyEvict, scriptFile.absolutePath)
                .apply { redirectErrorStream(true) }.start()
            val out2 = p2.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            assertTrue(p2.waitFor(15, TimeUnit.SECONDS))
            assertEquals("Phase 2 failed: $out2", 0, p2.exitValue())
            assertTrue(out2.contains("PHASE2_OK"))
        } finally {
            localServer.stop(0)
        }
    }

    private fun respondText(exchange: HttpExchange, code: Int, body: String, contentType: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", contentType)
        exchange.sendResponseHeaders(code, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
}
