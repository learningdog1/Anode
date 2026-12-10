package com.nodeseek.app.restock

import com.nodeseek.app.data.restock.FlareSolverrClient
import com.nodeseek.app.data.restock.FlareSolverrOutcome
import com.nodeseek.app.domain.restock.FlareSolverrConfig
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FlareSolverrClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: FlareSolverrClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = FlareSolverrClient(
            httpClient = OkHttpClient(),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun config(baseUrl: String = server.url("/").toString().trimEnd('/')): FlareSolverrConfig =
        FlareSolverrConfig(
            enabled = true,
            baseUrl = baseUrl,
            maxTimeoutMillis = 15_000,
        )

    @Test
    fun `requestGet parses solved challenge response and posts request dot get command`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                    {"status":"ok","message":"Challenge solved!","solution":{
                      "url":"https://cf-shop.example.com/cart.php?a=add&pid=118",
                      "status":200,
                      "userAgent":"Mozilla/5.0 (X11; Linux x86_64) Chrome/131.0.0.0",
                      "response":"<html><body>CF shop page</body></html>"
                    }}
                """.trimIndent(),
            ),
        )

        val outcome = client.requestGet(
            config = config(),
            targetUrl = "https://cf-shop.example.com/cart.php?a=add&pid=118",
        )

        val solved = outcome as FlareSolverrOutcome.Solved
        assertEquals("<html><body>CF shop page</body></html>", solved.html)
        assertEquals("https://cf-shop.example.com/cart.php?a=add&pid=118", solved.finalUrl)
        assertTrue(solved.userAgent.contains("Chrome/131"))

        val recorded = server.takeRequest()
        assertEquals("/v1", recorded.path)
        assertEquals("POST", recorded.method)
        val body = recorded.body.readUtf8()
        assertTrue(body.contains("\"cmd\":\"request.get\""))
        assertTrue(body.contains("\"url\":\"https://cf-shop.example.com/cart.php?a=add&pid=118\""))
        assertTrue(body.contains("\"maxTimeout\":15000"))
    }

    @Test
    fun `requestGet maps error status to non-transient failure`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"status":"error","message":"Captcha detected"}""",
            ),
        )

        val outcome = client.requestGet(config(), "https://cf-shop.example.com/")

        val failure = outcome as FlareSolverrOutcome.Failure
        assertTrue(failure.reason.contains("Captcha detected"))
        assertFalse(failure.isTransient)
    }

    @Test
    fun `requestGet maps server errors and unreachable endpoints to transient failures`() = runTest {
        server.enqueue(MockResponse().setResponseCode(502).setBody("Bad Gateway"))
        val httpFailure = client.requestGet(config(), "https://cf-shop.example.com/") as FlareSolverrOutcome.Failure
        assertTrue(httpFailure.isTransient)
        assertTrue(httpFailure.reason.contains("502"))

        server.enqueue(MockResponse().setResponseCode(500).setBody("<html><body>500 Internal Server Error</body></html>"))
        val html500 = client.requestGet(config(), "https://cf-shop.example.com/") as FlareSolverrOutcome.Failure
        assertTrue(html500.isTransient)
        assertTrue(html500.reason.contains("HTTP 500"))

        server.shutdown()
        val unreachable = client.requestGet(config(), "https://cf-shop.example.com/") as FlareSolverrOutcome.Failure
        assertTrue(unreachable.isTransient)
        assertTrue(unreachable.reason.contains("不可达"))
    }

    @Test
    fun `requestGet parses FlareSolverr HTTP 500 and 429 JSON error bodies into actionable diagnostics`() = runTest {
        // 1. Standard FlareSolverr HTTP 500 challenge timeout
        server.enqueue(
            MockResponse().setResponseCode(500).setBody(
                """{"status":"error","message":"Error: Error solving the challenge. Timeout after 60.0 seconds.","version":"3.5.2"}""",
            ),
        )
        val timeoutErr = client.requestGet(config(), "https://greencloudvps.com/billing/cart.php?a=add&pid=1563") as FlareSolverrOutcome.Failure
        assertTrue(timeoutErr.isTransient)
        assertTrue("Expected timeout diagnosis, got: ${timeoutErr.reason}", timeoutErr.reason.contains("解盾超时"))
        assertTrue(timeoutErr.reason.contains("Timeout after 60.0 seconds."))

        // 2. Standard FlareSolverr HTTP 500 Cloudflare IP block
        server.enqueue(
            MockResponse().setResponseCode(500).setBody(
                """{"status":"error","message":"Error: Error solving the challenge. Cloudflare has blocked this request. Probably your IP is banned for this site, check in your web browser."}""",
            ),
        )
        val ipBlocked = client.requestGet(config(), "https://greencloudvps.com/billing/cart.php?a=add&pid=1563") as FlareSolverrOutcome.Failure
        assertFalse(ipBlocked.isTransient)
        assertTrue("Expected IP block diagnosis, got: ${ipBlocked.reason}", ipBlocked.reason.contains("出口 IP 被 Cloudflare 拦截"))

        // 3. Standard FlareSolverr HTTP 500 Chromium page crash / OOM
        server.enqueue(
            MockResponse().setResponseCode(500).setBody(
                """{"status":"error","message":"Error: Error solving the challenge. Message: unknown error: session deleted because of page crash"}""",
            ),
        )
        val crashErr = client.requestGet(config(), "https://greencloudvps.com/billing/cart.php?a=add&pid=1563") as FlareSolverrOutcome.Failure
        assertTrue(crashErr.isTransient)
        assertTrue("Expected browser crash diagnosis, got: ${crashErr.reason}", crashErr.reason.contains("浏览器崩溃或内存不足"))

        // 4. Standard FlareSolverr HTTP 500 DNS error inside container
        server.enqueue(
            MockResponse().setResponseCode(500).setBody(
                """{"status":"error","message":"Error: Error solving the challenge. Message: unknown error: net::ERR_NAME_NOT_RESOLVED"}""",
            ),
        )
        val dnsErr = client.requestGet(config(), "https://greencloudvps.com/billing/cart.php?a=add&pid=1563") as FlareSolverrOutcome.Failure
        assertTrue(dnsErr.isTransient)
        assertTrue("Expected DNS/network diagnosis, got: ${dnsErr.reason}", dnsErr.reason.contains("网络异常"))

        // 5. Compatible solver (Byparr) HTTP 500 {"detail": "..."}
        server.enqueue(
            MockResponse().setResponseCode(500).setBody(
                """{"detail":"Could not bypass challenge"}""",
            ),
        )
        val byparrErr = client.requestGet(config(), "https://greencloudvps.com/billing/cart.php?a=add&pid=1563") as FlareSolverrOutcome.Failure
        assertFalse(byparrErr.isTransient)
        assertTrue(byparrErr.reason.contains("Could not bypass challenge"))

        // 6. Pool saturated HTTP 429
        server.enqueue(
            MockResponse().setResponseCode(429).setBody(
                """{"status":"error","message":"Browser pool saturated, retry shortly"}""",
            ),
        )
        val poolErr = client.requestGet(config(), "https://greencloudvps.com/billing/cart.php?a=add&pid=1563") as FlareSolverrOutcome.Failure
        assertTrue(poolErr.isTransient)
        assertTrue(poolErr.reason.contains("队列繁忙"))
    }

    @Test
    fun `requestGet rejects blank endpoint configuration`() = runTest {
        val outcome = client.requestGet(
            config = FlareSolverrConfig(enabled = true, baseUrl = "  "),
            targetUrl = "https://cf-shop.example.com/",
        )
        val failure = outcome as FlareSolverrOutcome.Failure
        assertTrue(failure.reason.contains("未配置"))
        assertFalse(failure.isTransient)
    }

    @Test
    fun `ping succeeds on ok sessions list and fails on error replies`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"ok","sessions":[]}"""))
        assertTrue(client.ping(config()))

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"error","message":"Unknown command"}"""))
        assertFalse(client.ping(config()))

        server.enqueue(MockResponse().setResponseCode(404).setBody("Not Found"))
        assertFalse(client.ping(config()))

        assertFalse(client.ping(FlareSolverrConfig(enabled = true, baseUrl = "")))
    }

    @Test
    fun `requestGet propagates upstream HTTP status code from FlareSolverr solution`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                    {"status":"ok","message":"Challenge solved!","solution":{
                      "url":"https://cf-shop.example.com/cart.php?a=add&pid=404",
                      "status":404,
                      "userAgent":"Mozilla/5.0 CF",
                      "response":"<html><body>Not Found</body></html>"
                    }}
                """.trimIndent(),
            ),
        )

        val solved = client.requestGet(
            config = config(),
            targetUrl = "https://cf-shop.example.com/cart.php?a=add&pid=404",
        ) as FlareSolverrOutcome.Solved
        assertEquals(404, solved.httpStatusCode)
    }

    @Test
    fun `normalizedBaseUrl strips trailing v1 segment and rejects invalid schemes`() = runTest {
        val baseWithV1 = server.url("/v1/").toString()
        assertEquals(server.url("/").toString().trimEnd('/'), config(baseWithV1).normalizedBaseUrl)
        assertEquals("", FlareSolverrConfig(enabled = true, baseUrl = "ftp://example.com:8191").normalizedBaseUrl)
        assertEquals("", FlareSolverrConfig(enabled = true, baseUrl = "javascript:alert(1)").normalizedBaseUrl)
        assertEquals("http://127.0.0.1:8191", FlareSolverrConfig(enabled = true, baseUrl = "127.0.0.1:8191/V1/").normalizedBaseUrl)
        assertEquals("http://v1", FlareSolverrConfig(enabled = true, baseUrl = "http://v1").normalizedBaseUrl)

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"ok","sessions":[]}"""))
        val pingRes = client.pingDetailed(config(baseWithV1))
        assertTrue(pingRes.ok)
        val req = server.takeRequest()
        assertEquals("/v1", req.path)
    }

    @Test
    fun `requestGet handles null JSON fields, basic auth credentials, redirect hints, and response truncation`() = runTest {
        // 1. Null optional fields (`message: null`, `userAgent: null`) succeed via coerceInputValues = true
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"status":"ok","message":null,"solution":{"url":"https://shop.example/p","status":200,"userAgent":null,"response":"<html><body>OK</body></html>"}}""",
            ),
        )
        val solved = client.requestGet(config(), "https://shop.example/p") as FlareSolverrOutcome.Solved
        assertEquals("<html><body>OK</body></html>", solved.html)
        assertEquals("", solved.userAgent)
        server.takeRequest() // drain step 1 request before verifying step 2 headers

        // 2. Basic auth credentials in baseUrl are forwarded via Authorization header
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"ok","sessions":[]}"""))
        val rawUrl = server.url("/").toString().trimEnd('/')
        val authUrl = rawUrl.replaceFirst("http://", "http://admin:secret@")
        assertTrue(client.pingDetailed(config(authUrl)).ok)
        val authReq = server.takeRequest()
        assertTrue(authReq.getHeader("Authorization").orEmpty().startsWith("Basic "))

        // 3. HTTP 301 redirect surfaces actionable HTTPS hint in pingDetailed
        server.enqueue(MockResponse().setResponseCode(301).addHeader("Location", "https://solver.example/v1"))
        val redirectPing = client.pingDetailed(config())
        assertFalse(redirectPing.ok)
        assertTrue("Expected redirect hint, got: ${redirectPing.detail}", redirectPing.detail.contains("重定向"))
        assertTrue(redirectPing.detail.contains("https://"))

        // 4. Oversized >2.5MB truncated JSON response produces explicit truncation failure
        val hugePayload = """{"status":"ok","solution":{"url":"https://shop.example/big","status":200,"response":"${"a".repeat(2_600_000)}"}}"""
        server.enqueue(MockResponse().setResponseCode(200).setBody(hugePayload))
        val truncatedFailure = client.requestGet(config(), "https://shop.example/big") as FlareSolverrOutcome.Failure
        assertFalse(truncatedFailure.isTransient)
        assertTrue("Expected truncation reason, got: ${truncatedFailure.reason}", truncatedFailure.reason.contains("截断"))
    }

    @Test
    fun `formatFlareSolverrError strips chained prefixes, classifies beyond 160 chars, and uses word boundary for oom`() {
        // 1. 4-prefix chain strips "unknown error:" cleanly
        val (stripped, transientCrash) = FlareSolverrClient.formatFlareSolverrError(
            "Error: Error solving the challenge. Message: unknown error: session deleted because of page crash",
            500,
        )
        assertTrue(transientCrash)
        assertFalse("Should strip unknown error prefix: $stripped", stripped.contains("unknown error:", ignoreCase = true))

        // 2. Root cause past char 160 is still classified accurately
        val longPreamble = "Error: " + "x".repeat(180) + " Timeout after 60.0 seconds."
        val (longClassified, longTransient) = FlareSolverrClient.formatFlareSolverrError(longPreamble, 500)
        assertTrue(longTransient)
        assertTrue("Expected timeout diagnosis beyond 160 chars: $longClassified", longClassified.contains("解盾超时"))

        // 3. Substring "oom" inside "zoom"/"showroom" must NOT be classified as browser OOM
        val (nonOom, nonOomTransient) = FlareSolverrClient.formatFlareSolverrError(
            "Failed to load https://showroom.zoom.example/plan",
            200,
        )
        assertFalse(nonOomTransient)
        assertFalse("Must not misclassify showroom/zoom as OOM: $nonOom", nonOom.contains("内存不足"))

        // 4. Standalone word "OOM" IS classified as OOM
        val (realOom, realOomTransient) = FlareSolverrClient.formatFlareSolverrError("Chrome killed by OOM killer", 500)
        assertTrue(realOomTransient)
        assertTrue(realOom.contains("内存不足"))
    }

    @Test
    fun `requestGet serializes concurrent solves through default single-permit semaphore`() = runTest {
        val activeCount = java.util.concurrent.atomic.AtomicInteger(0)
        val peakActive = java.util.concurrent.atomic.AtomicInteger(0)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val nowActive = activeCount.incrementAndGet()
                peakActive.accumulateAndGet(nowActive) { prev, cur -> maxOf(prev, cur) }
                Thread.sleep(60L)
                activeCount.decrementAndGet()
                return MockResponse().setResponseCode(200).setBody(
                    """{"status":"ok","solution":{"url":"https://shop.example/a","status":200,"response":"<html><body>OK</body></html>"}}""",
                )
            }
        }

        val results = coroutineScope {
            listOf(
                async { client.requestGet(config(), "https://shop.example/1") },
                async { client.requestGet(config(), "https://shop.example/2") },
                async { client.requestGet(config(), "https://shop.example/3") },
            ).map { it.await() }
        }
        assertTrue(results.all { it is FlareSolverrOutcome.Solved })
        assertEquals(1, peakActive.get())
    }
}
