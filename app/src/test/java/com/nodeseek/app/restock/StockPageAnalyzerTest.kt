package com.nodeseek.app.restock

import com.nodeseek.app.data.restock.FlareSolverrClient
import com.nodeseek.app.data.restock.StockPageAnalyzer
import com.nodeseek.app.domain.restock.FlareSolverrConfig
import com.nodeseek.app.domain.restock.MerchantPanelType
import com.nodeseek.app.domain.restock.RestockMonitorSettings
import com.nodeseek.app.domain.restock.RestockStockStatus
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class StockPageAnalyzerTest {

    private lateinit var server: MockWebServer
    private lateinit var analyzer: StockPageAnalyzer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        analyzer = StockPageAnalyzer(
            httpClient = OkHttpClient.Builder()
                .followRedirects(true)
                .followSslRedirects(true)
                .build(),
            clockMillis = { 1_760_000_000_000L },
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `analyzes WHMCS in-stock configuration page and extracts title and price hint`() {
        val html = """
            <!doctype html>
            <html>
            <head><title>Shopping Cart - RackNerd</title></head>
            <body>
              <div id="order-standard_cart">
                <form id="frmConfigureProduct" action="cart.php?a=confproduct&i=0" method="post">
                  <div class="product-info">
                    <p class="product-title">2 GB KVM VPS - Black Friday Special</p>
                    <p>2 vCPU Cores · 2 GB RAM · 35 GB SSD</p>
                  </div>
                  <select name="billingcycle" id="inputBillingcycle">
                    <option value="annually" selected="selected">$10.98 USD Annually</option>
                  </select>
                  <button type="submit" id="btnCompleteProductConfig" class="btn btn-primary">
                    Continue
                  </button>
                </form>
              </div>
            </body>
            </html>
        """.trimIndent()

        val result = analyzer.analyzeHtml(
            rawUrl = "https://my.racknerd.com/cart.php?a=add&pid=801",
            html = html,
        )

        assertEquals(MerchantPanelType.WHMCS, result.panelType)
        assertEquals(RestockStockStatus.IN_STOCK, result.stockStatus)
        assertEquals("2 GB KVM VPS - Black Friday Special", result.detectedTitle)
        assertEquals("$10.98/年", result.detectedPriceHint)
    }

    @Test
    fun `analyzes WHMCS out-of-stock page without false positive on Continue Shopping button`() {
        val html = """
            <!doctype html>
            <html>
            <head><title>DMIT LAX.Pro.WEE - Shopping Cart</title></head>
            <body>
              <header><nav><a class="btn" href="/order">Order Now</a></nav></header>
              <div id="order-standard_cart">
                <div class="header-lined"><h1>Out of Stock</h1></div>
                <div class="alert alert-danger">
                  We are currently out of stock on this item so orders for it have been suspended until more stock is available.
                </div>
                <a href="cart.php" class="btn btn-default">Continue Shopping</a>
              </div>
            </body>
            </html>
        """.trimIndent()

        val result = analyzer.analyzeHtml(
            rawUrl = "https://www.dmit.io/cart.php?a=add&pid=183",
            html = html,
        )

        assertEquals(MerchantPanelType.WHMCS, result.panelType)
        assertEquals(RestockStockStatus.OUT_OF_STOCK, result.stockStatus)
        assertEquals("DMIT LAX.Pro.WEE", result.detectedTitle)
    }

    @Test
    fun `analyzes WHMCS order-boxes numeric availability 0 Available vs 7 Available`() {
        val zeroStockHtml = """
            <html><body>
              <div id="order-boxes">
                <div class="product">
                  <span class="product-title">BWH THE PLAN</span>
                  <span class="qty">0 Available</span>
                  <div class="price">$92.00 USD Annually</div>
                  <a class="btn btn-order-now disabled">Order Now</a>
                </div>
              </div>
            </body></html>
        """.trimIndent()

        val zeroResult = analyzer.analyzeHtml(
            rawUrl = "https://bwh81.net/cart.php?a=add&pid=131",
            html = zeroStockHtml,
        )
        assertEquals(MerchantPanelType.WHMCS, zeroResult.panelType)
        assertEquals(RestockStockStatus.OUT_OF_STOCK, zeroResult.stockStatus)
        assertEquals("BWH THE PLAN", zeroResult.detectedTitle)
        assertEquals("$92.00/年", zeroResult.detectedPriceHint)

        val positiveStockHtml = """
            <html><body>
              <div id="order-boxes">
                <div class="product">
                  <span class="product-title">BWH THE PLAN</span>
                  <span class="qty">7 Available</span>
                  <div class="price">$92.00 USD Annually</div>
                  <a href="cart.php?a=add&pid=131" class="btn btn-order-now">Order Now</a>
                </div>
              </div>
            </body></html>
        """.trimIndent()

        val positiveResult = analyzer.analyzeHtml(
            rawUrl = "https://bwh81.net/cart.php?a=add&pid=131",
            html = positiveStockHtml,
        )
        assertEquals(MerchantPanelType.WHMCS, positiveResult.panelType)
        assertEquals(RestockStockStatus.IN_STOCK, positiveResult.stockStatus)
    }

    @Test
    fun `analyzes SolusVM HostBill and VirtFusion panels accurately`() {
        val solusOosHtml = """
            <html>
            <head><title>SolusVM 2 Cloud Plan</title></head>
            <body>
              <main class="solus-order">
                <h1>Tokyo KVM 1G</h1>
                <div class="alert alert-warning">No nodes available in this region.</div>
                <button type="submit" disabled>Deploy Server</button>
              </main>
            </body>
            </html>
        """.trimIndent()
        val solusOos = analyzer.analyzeHtml(
            rawUrl = "https://panel.example.com/solusvm/order/tokyo-1g",
            html = solusOosHtml,
        )
        assertEquals(MerchantPanelType.SOLUSVM, solusOos.panelType)
        assertEquals(RestockStockStatus.OUT_OF_STOCK, solusOos.stockStatus)

        val solusInStockHtml = """
            <html>
            <head><title>SolusVM 2 Cloud Plan</title></head>
            <body>
              <main class="solus-order">
                <h1>Tokyo KVM 1G</h1>
                <span class="price">$3.50/mo</span>
                <form action="/order/deploy" method="post">
                  <button type="submit">Deploy Server</button>
                </form>
              </main>
            </body>
            </html>
        """.trimIndent()
        val solusInStock = analyzer.analyzeHtml(
            rawUrl = "https://panel.example.com/solusvm/order/tokyo-1g",
            html = solusInStockHtml,
        )
        assertEquals(MerchantPanelType.SOLUSVM, solusInStock.panelType)
        assertEquals(RestockStockStatus.IN_STOCK, solusInStock.stockStatus)
        assertEquals("$3.50/月", solusInStock.detectedPriceHint)

        val hostBillHtml = """
            <html><body>
              <div class="hb-order">
                <h1>HostBill NVMe VPS</h1>
                <div class="price">€4.99/mo</div>
                <form action="/index.php?/cart/add" method="post">
                  <button type="submit">Add to Cart</button>
                </form>
              </div>
            </body></html>
        """.trimIndent()
        val hostBillResult = analyzer.analyzeHtml(
            rawUrl = "https://billing.euhost.net/index.php?/cart/nvme/",
            html = hostBillHtml,
        )
        assertEquals(MerchantPanelType.HOSTBILL, hostBillResult.panelType)
        assertEquals(RestockStockStatus.IN_STOCK, hostBillResult.stockStatus)
        assertEquals("€4.99/月", hostBillResult.detectedPriceHint)

        val virtFusionHtml = """
            <html><body>
              <div class="vf-order">
                <h1>VirtFusion Ryzen 2G</h1>
                <div class="out-of-stock">Sold Out</div>
              </div>
            </body></html>
        """.trimIndent()
        val virtFusionResult = analyzer.analyzeHtml(
            rawUrl = "https://cp.ryzenvps.io/order/package/42",
            html = virtFusionHtml,
        )
        assertEquals(MerchantPanelType.VIRTFUSION, virtFusionResult.panelType)
        assertEquals(RestockStockStatus.OUT_OF_STOCK, virtFusionResult.stockStatus)
    }

    @Test
    fun `analyzes Chinese and English storefronts and ignores script noise and negated phrases`() {
        val cnOosHtml = """
            <html><body>
              <main>
                <h1>香港 CMI 迷你鸡</h1>
                <div class="price">¥99/年</div>
                <span class="badge">暂时缺货</span>
                <button disabled>已售罄</button>
              </main>
            </body></html>
        """.trimIndent()
        val cnOos = analyzer.analyzeHtml(
            rawUrl = "https://shop.cnvps.example/goods/101",
            html = cnOosHtml,
        )
        assertEquals(RestockStockStatus.OUT_OF_STOCK, cnOos.stockStatus)
        assertEquals("香港 CMI 迷你鸡", cnOos.detectedTitle)
        assertEquals("¥99/年", cnOos.detectedPriceHint)

        val cnInStockWithScriptNoise = """
            <html><body>
              <script>
                window.i18n = { oos: "Out of Stock", cnOos: "已售罄" };
              </script>
              <main>
                <h1>香港 CMI 迷你鸡</h1>
                <p>官方承诺常年现货不缺货，库存：15台</p>
                <div class="price">￥19.9/月</div>
                <button type="submit">立即购买</button>
              </main>
            </body></html>
        """.trimIndent()
        val cnInStock = analyzer.analyzeHtml(
            rawUrl = "https://shop.cnvps.example/goods/101",
            html = cnInStockWithScriptNoise,
        )
        assertEquals(RestockStockStatus.IN_STOCK, cnInStock.stockStatus)
        assertEquals("¥19.9/月", cnInStock.detectedPriceHint)

        val disabledCtaHtml = """
            <html><body>
              <main>
                <h1>Promo VPS</h1>
                <button type="submit" disabled>Order Now</button>
              </main>
            </body></html>
        """.trimIndent()
        val disabledCta = analyzer.analyzeHtml(
            rawUrl = "https://store.example.com/product/promo",
            html = disabledCtaHtml,
        )
        assertEquals(RestockStockStatus.OUT_OF_STOCK, disabledCta.stockStatus)

        val cnZeroAvailable = analyzer.analyzeHtml(
            rawUrl = "https://my.host.example/cart.php?a=add&pid=77",
            html = """<html><body><div id="order-boxes"><span class="qty">0 可用</span><div class="price">39.90 USD Annually</div></div></body></html>""",
        )
        assertEquals(RestockStockStatus.OUT_OF_STOCK, cnZeroAvailable.stockStatus)
        assertEquals("$39.90/年", cnZeroAvailable.detectedPriceHint)

        val cnPositiveAvailable = analyzer.analyzeHtml(
            rawUrl = "https://my.host.example/cart.php?a=add&pid=77",
            html = """<html><body><div id="order-boxes"><span class="qty">8 可用</span><div class="price">39.90 USD Annually</div></div></body></html>""",
        )
        assertEquals(RestockStockStatus.IN_STOCK, cnPositiveAvailable.stockStatus)
    }

    @Test
    fun `custom keywords override default heuristics accurately`() {
        val htmlWithFooterOos = """
            <html><body>
              <main>
                <h1>Special Flash VPS</h1>
                <p>Some other item is Out of Stock</p>
                <div>限量放货中-立即抢</div>
              </main>
            </body></html>
        """.trimIndent()

        // Without custom keyword, standard heuristic catches "Out of Stock"
        val defaultResult = analyzer.analyzeHtml(
            rawUrl = "https://shop.example.com/flash",
            html = htmlWithFooterOos,
        )
        assertEquals(RestockStockStatus.OUT_OF_STOCK, defaultResult.stockStatus)

        // Custom in-stock keyword overrides
        val customInResult = analyzer.analyzeHtml(
            rawUrl = "https://shop.example.com/flash",
            html = htmlWithFooterOos,
            customInStockKeyword = "限量放货中-立即抢",
        )
        assertEquals(RestockStockStatus.IN_STOCK, customInResult.stockStatus)
        assertTrue(customInResult.matchedSignal.contains("限量放货中-立即抢"))

        // Custom in-stock keyword NOT present -> OUT_OF_STOCK
        val customInMissing = analyzer.analyzeHtml(
            rawUrl = "https://shop.example.com/flash",
            html = htmlWithFooterOos,
            customInStockKeyword = "本批次已补货",
        )
        assertEquals(RestockStockStatus.OUT_OF_STOCK, customInMissing.stockStatus)

        // Custom out-of-stock keyword overrides an active Order Now page
        val activePageHtml = """
            <html><body>
              <main>
                <h1>Flash Deal</h1>
                <p>当前批次暂停发放</p>
                <button>Order Now</button>
              </main>
            </body></html>
        """.trimIndent()
        val customOosResult = analyzer.analyzeHtml(
            rawUrl = "https://shop.example.com/flash",
            html = activePageHtml,
            customOutOfStockKeyword = "暂停发放, 已下架",
        )
        assertEquals(RestockStockStatus.OUT_OF_STOCK, customOosResult.stockStatus)
        assertTrue(customOosResult.matchedSignal.contains("暂停发放"))
    }

    @Test
    fun `analyzeUrl handles redirects, Cloudflare challenge, rate limits, and network errors via MockWebServer`() = runTest {
        // 1. WHMCS 302 redirect to /cart.php?a=outofstock
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", "/cart.php?a=outofstock&pid=99"),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("<html><body><h1>Notice</h1><p>Please check back later.</p></body></html>"),
        )
        val redirected = analyzer.analyzeUrl(server.url("/cart.php?a=add&pid=99").toString())
        assertEquals(MerchantPanelType.WHMCS, redirected.panelType)
        assertEquals(RestockStockStatus.OUT_OF_STOCK, redirected.stockStatus)
        assertTrue(redirected.finalUrl.contains("outofstock"))

        // 2. Cloudflare challenge -> CHECK_ERROR (non-transient, with FlareSolverr setup hint)
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .addHeader("cf-mitigated", "challenge")
                .setBody("<html><title>Just a moment...</title></html>"),
        )
        val cf = analyzer.analyzeUrl(server.url("/cart.php?a=add&pid=100").toString())
        assertEquals(RestockStockStatus.CHECK_ERROR, cf.stockStatus)
        assertFalse(cf.isTransientNetworkError)
        assertNotNull(cf.errorMessage)
        assertTrue(cf.errorMessage!!.contains("FlareSolverr"))

        // 3. HTTP 503 -> CHECK_ERROR (transient)
        server.enqueue(MockResponse().setResponseCode(503).setBody("Service Unavailable"))
        val http503 = analyzer.analyzeUrl(server.url("/cart.php?a=add&pid=101").toString())
        assertEquals(RestockStockStatus.CHECK_ERROR, http503.stockStatus)
        assertTrue(http503.isTransientNetworkError)

        // 4. Socket disconnect -> CHECK_ERROR (transient)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        val disconnected = analyzer.analyzeUrl(server.url("/cart.php?a=add&pid=102").toString())
        assertEquals(RestockStockStatus.CHECK_ERROR, disconnected.stockStatus)
        assertTrue(disconnected.isTransientNetworkError)
    }

    private fun flareSolverrAnalyzer(flareServer: MockWebServer): StockPageAnalyzer =
        StockPageAnalyzer(
            httpClient = OkHttpClient.Builder()
                .followRedirects(true)
                .followSslRedirects(true)
                .build(),
            clockMillis = { 1_760_000_000_000L },
            flareSolverrClient = FlareSolverrClient(),
            settingsProvider = {
                RestockMonitorSettings(
                    flareSolverr = FlareSolverrConfig(
                        enabled = true,
                        baseUrl = flareServer.url("/").toString().trimEnd('/'),
                    ),
                )
            },
        )

    private fun flareSolverrOkBody(html: String, finalUrl: String): String =
        """{"status":"ok","message":"Challenge solved!","solution":{"url":"$finalUrl","status":200,"userAgent":"Mozilla/5.0 CF","response":"$html"}}"""

    private val solvedInStockHtml = """
        <html><head><title>CF Shop</title></head><body>
          <div id=order-standard_cart>
            <form id=frmConfigureProduct action=cart.php?a=confproduct method=post>
              <div class=product-info><p class=product-title>2 GB KVM VPS CF Special</p></div>
              <select name=billingcycle id=inputBillingcycle>
                <option value=annually selected>9.99 USD Annually</option>
              </select>
              <button type=submit id=btnCompleteProductConfig class=btn-primary>Continue</button>
            </form>
          </div>
        </body></html>
    """.trimIndent()

    @Test
    fun `analyzeUrl solves Cloudflare challenge via FlareSolverr and analyzes the solved html`() = runTest {
        val flareServer = MockWebServer()
        flareServer.start()
        val fsAnalyzer = flareSolverrAnalyzer(flareServer)

        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .addHeader("cf-mitigated", "challenge")
                .setBody("<html><title>Just a moment...</title></html>"),
        )
        flareServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                flareSolverrOkBody(solvedInStockHtml, server.url("/cart.php?a=add&pid=118").toString()),
            ),
        )

        val result = fsAnalyzer.analyzeUrl(server.url("/cart.php?a=add&pid=118").toString())

        assertEquals(RestockStockStatus.IN_STOCK, result.stockStatus)
        assertTrue(result.usedFlareSolverr)
        assertTrue(result.matchedSignal.startsWith("CF 盾已突破（FlareSolverr）"))
        assertEquals("2 GB KVM VPS CF Special", result.detectedTitle)

        val flareRequest = flareServer.takeRequest()
        assertEquals("/v1", flareRequest.path)
        assertTrue(flareRequest.body.readUtf8().contains("\"cmd\":\"request.get\""))
        flareServer.shutdown()
    }

    @Test
    fun `analyzeUrl learns Cloudflare hosts and routes subsequent checks straight to FlareSolverr`() = runTest {
        val flareServer = MockWebServer()
        flareServer.start()
        val fsAnalyzer = flareSolverrAnalyzer(flareServer)
        val watchedUrl = server.url("/cart.php?a=add&pid=201").toString()

        // 1st check: direct fetch eats the challenge, FlareSolverr solves it (OOS page)
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .addHeader("cf-mitigated", "challenge")
                .setBody("<html><title>Just a moment...</title></html>"),
        )
        flareServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                flareSolverrOkBody(
                    "<html><body><main><h1>Flash Deal</h1><p>Out of Stock - please check back later</p></main></body></html>",
                    watchedUrl,
                ),
            ),
        )
        val first = fsAnalyzer.analyzeUrl(watchedUrl)
        assertEquals(RestockStockStatus.OUT_OF_STOCK, first.stockStatus)
        assertTrue(first.usedFlareSolverr)

        // 2nd check on the same host: merchant server must NOT be hit again
        flareServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                flareSolverrOkBody(solvedInStockHtml, watchedUrl),
            ),
        )
        val second = fsAnalyzer.analyzeUrl(watchedUrl)
        assertTrue(second.usedFlareSolverr)
        assertEquals(RestockStockStatus.IN_STOCK, second.stockStatus)

        assertEquals(1, server.requestCount)
        assertEquals(2, flareServer.requestCount)
        flareServer.shutdown()
    }

    @Test
    fun `analyzeUrl surfaces FlareSolverr failure reason when the challenge stays unsolved`() = runTest {
        val flareServer = MockWebServer()
        flareServer.start()
        val fsAnalyzer = flareSolverrAnalyzer(flareServer)

        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .addHeader("cf-mitigated", "challenge")
                .setBody("<html><title>Just a moment...</title></html>"),
        )
        flareServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"status":"error","message":"Captcha detected"}""",
            ),
        )

        val result = fsAnalyzer.analyzeUrl(server.url("/cart.php?a=add&pid=300").toString())

        assertEquals(RestockStockStatus.CHECK_ERROR, result.stockStatus)
        assertFalse(result.usedFlareSolverr)
        assertNotNull(result.errorMessage)
        assertTrue(result.errorMessage!!.contains("Captcha detected"))
        assertFalse(result.isTransientNetworkError)

        // FlareSolverr HTTP 500 JSON timeout must surface clear timeout diagnosis instead of generic HTTP 500
        flareServer.enqueue(
            MockResponse().setResponseCode(500).setBody(
                """{"status":"error","message":"Error: Error solving the challenge. Timeout after 60.0 seconds."}""",
            ),
        )
        val timeoutResult = fsAnalyzer.analyzeUrl(server.url("/cart.php?a=add&pid=301").toString())
        assertEquals(RestockStockStatus.CHECK_ERROR, timeoutResult.stockStatus)
        assertFalse(timeoutResult.usedFlareSolverr)
        assertTrue(timeoutResult.isTransientNetworkError)
        assertTrue(timeoutResult.errorMessage.orEmpty().contains("解盾超时"))
        assertTrue(timeoutResult.errorMessage.orEmpty().contains("Timeout after 60.0 seconds."))
        flareServer.shutdown()
    }

    @Test
    fun `analyzeUrl rejects non-200 or unresolved Cloudflare responses returned by FlareSolverr`() = runTest {
        val flareServer = MockWebServer()
        flareServer.start()
        try {
            val fsAnalyzer = flareSolverrAnalyzer(flareServer)
            val watchedUrl = server.url("/cart.php?a=add&pid=404").toString()

            // 1. FlareSolverr returns HTTP 503 inside solution -> CHECK_ERROR (transient), not OUT_OF_STOCK
            server.enqueue(
                MockResponse()
                    .setResponseCode(403)
                    .addHeader("cf-mitigated", "challenge")
                    .setBody("<html><title>Just a moment...</title></html>"),
            )
            flareServer.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"status":"ok","message":"Challenge solved!","solution":{"url":"$watchedUrl","status":503,"userAgent":"Mozilla/5.0","response":"<html><body>503 Service Temporarily Unavailable</body></html>"}}""",
                ),
            )
            val err503 = fsAnalyzer.analyzeUrl(
                rawUrl = watchedUrl,
                customInStockKeyword = "Order Now",
            )
            assertEquals(RestockStockStatus.CHECK_ERROR, err503.stockStatus)
            assertTrue(err503.isTransientNetworkError)
            assertTrue(err503.errorMessage.orEmpty().contains("503"))

            // 2. FlareSolverr returns 200 but HTML is still a Cloudflare challenge page -> CHECK_ERROR
            flareServer.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    flareSolverrOkBody(
                        "<html><head><title>Just a moment...</title></head><body>/cdn-cgi/challenge-platform/</body></html>",
                        watchedUrl,
                    ),
                ),
            )
            val stillCf = fsAnalyzer.analyzeUrl(
                rawUrl = watchedUrl,
                customInStockKeyword = "Order Now",
            )
            assertEquals(RestockStockStatus.CHECK_ERROR, stillCf.stockStatus)
            assertTrue(stillCf.usedFlareSolverr)
            assertFalse(stillCf.isTransientNetworkError)
        } finally {
            flareServer.shutdown()
        }
    }

    @Test
    fun `Chinese stock count heuristic ignores non-inventory countdowns, traffic, prices, and coupons`() {
        val promoCountdown = analyzer.analyzeHtml(
            rawUrl = "https://shop.example.com/promo",
            html = """<html><body><main><h1>年度促销 VPS</h1><p>活动剩余 3 天 · 流量剩余 500GB · 余额剩余 0 元 · 优惠券剩余 0 张</p></main></body></html>""",
        )
        assertEquals(RestockStockStatus.UNKNOWN, promoCountdown.stockStatus)

        val realInventoryZero = analyzer.analyzeHtml(
            rawUrl = "https://shop.example.com/promo",
            html = """<html><body><main><h1>年度促销 VPS</h1><p>活动剩余 3 天，当前仅剩 0 台</p></main></body></html>""",
        )
        assertEquals(RestockStockStatus.OUT_OF_STOCK, realInventoryZero.stockStatus)

        val realInventoryPositive = analyzer.analyzeHtml(
            rawUrl = "https://shop.example.com/promo",
            html = """<html><body><main><h1>年度促销 VPS</h1><p>剩余 5 台 · $19.99/yr</p></main></body></html>""",
        )
        assertEquals(RestockStockStatus.IN_STOCK, realInventoryPositive.stockStatus)
    }

    @Test
    fun `Cloudflare host cache expires after TTL and resumes direct fetch`() = runTest {
        val flareServer = MockWebServer()
        flareServer.start()
        try {
            var nowMillis = 1_760_000_000_000L
            val ttlAnalyzer = StockPageAnalyzer(
                httpClient = OkHttpClient.Builder().followRedirects(true).build(),
                clockMillis = { nowMillis },
                flareSolverrClient = FlareSolverrClient(),
                settingsProvider = {
                    RestockMonitorSettings(
                        flareSolverr = FlareSolverrConfig(
                            enabled = true,
                            baseUrl = flareServer.url("/").toString().trimEnd('/'),
                        ),
                    )
                },
            )
            val watchedUrl = server.url("/cart.php?a=add&pid=888").toString()

            // First check learns CF host
            server.enqueue(
                MockResponse()
                    .setResponseCode(403)
                    .addHeader("cf-mitigated", "challenge")
                    .setBody("<html><title>Just a moment...</title></html>"),
            )
            flareServer.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    flareSolverrOkBody(solvedInStockHtml, watchedUrl),
                ),
            )
            val first = ttlAnalyzer.analyzeUrl(watchedUrl)
            assertTrue(first.usedFlareSolverr)
            assertEquals(1, server.requestCount)

            // Advance past 6-hour TTL -> direct fetch is attempted again and succeeds without FlareSolverr
            nowMillis += 6L * 60L * 60L * 1000L + 1_000L
            server.enqueue(MockResponse().setResponseCode(200).setBody(solvedInStockHtml))
            val afterExpiry = ttlAnalyzer.analyzeUrl(watchedUrl)
            assertFalse(afterExpiry.usedFlareSolverr)
            assertEquals(RestockStockStatus.IN_STOCK, afterExpiry.stockStatus)
            assertEquals(2, server.requestCount)
            assertEquals(1, flareServer.requestCount)
        } finally {
            flareServer.shutdown()
        }
    }

    @Test
    fun `blocks false In-Stock alerts on Chinese CF challenge, Turnstile, login walls, soft-404, empty-cart redirect, 24x7 support, IP counts, and hidden ancestors`() {
        // 1. Chinese Cloudflare interstitial & standalone HTTP 200 Turnstile
        val cnCf = analyzer.analyzeHtml(
            rawUrl = "https://shop.example.com/cart.php?a=add&pid=1",
            html = "<html><head><title>请稍候…</title></head><body><div id=\"challenge-running\">正在进行安全验证</div></body></html>",
        )
        assertEquals(RestockStockStatus.CHECK_ERROR, cnCf.stockStatus)

        val turnstile200 = analyzer.analyzeHtml(
            rawUrl = "https://shop.example.com/cart.php?a=add&pid=2",
            html = """<html><head><title>Security Check</title></head><body><p>Verify you are human</p><div class="cf-turnstile"></div></body></html>""",
            httpStatusCode = 200,
        )
        assertEquals(RestockStockStatus.CHECK_ERROR, turnstile200.stockStatus)

        // 2. Login wall with password input must NEVER return IN_STOCK
        val loginWall = analyzer.analyzeHtml(
            rawUrl = "https://shop.example.com/cart.php?a=add&pid=3",
            finalUrl = "https://shop.example.com/login",
            html = """<html><head><title>Client Login</title></head><body><main><h1>Sign In</h1><form action="/dologin.php"><input type="password" name="pw"/><button type="submit">Order Now</button></form></main></body></html>""",
        )
        assertEquals(RestockStockStatus.CHECK_ERROR, loginWall.stockStatus)

        // 3. Soft 404 product not found
        val soft404 = analyzer.analyzeHtml(
            rawUrl = "https://shop.example.com/cart.php?a=add&pid=404",
            html = """<html><head><title>Product Not Found</title></head><body><main><h1>404 Not Found</h1><p>Product does not exist.</p></main></body></html>""",
        )
        assertEquals(RestockStockStatus.CHECK_ERROR, soft404.stockStatus)

        // 4. WHMCS empty-cart redirect from ?a=add&pid=55 -> /cart.php?a=view
        val emptyCart = analyzer.analyzeHtml(
            rawUrl = "https://my.host.example/cart.php?a=add&pid=55",
            finalUrl = "https://my.host.example/cart.php?a=view",
            html = """<html><body><div id="order-standard_cart"><p>Your Shopping Cart is Empty</p><a class="btn" href="/cart.php">Order Now</a></div></body></html>""",
        )
        assertEquals(RestockStockStatus.OUT_OF_STOCK, emptyCart.stockStatus)

        // 5. "24/7 Available" and "1 个可用 IP" / "3 个可用区" must NOT trigger IN_STOCK
        val supportAndIp = analyzer.analyzeHtml(
            rawUrl = "https://shop.example.com/vps/detail",
            html = """<html><body><main><h1>KVM-2G</h1><p>24/7 Available Support · 1 个可用 IP · 3 个可用区</p></main></body></html>""",
        )
        assertEquals(RestockStockStatus.UNKNOWN, supportAndIp.stockStatus)

        // 6. Hidden ancestor wrapping an Order Now button must be ignored
        val hiddenBtn = analyzer.analyzeHtml(
            rawUrl = "https://shop.example.com/vps/detail",
            html = """<html><body><main><h1>KVM-2G</h1><div style="display: none"><button type="submit">Order Now</button></div></main></body></html>""",
        )
        assertEquals(RestockStockStatus.UNKNOWN, hiddenBtn.stockStatus)

        // 7. WHMCS 8+ friendly product redirect `aff.php?pid=1563` -> `/billing/store/<group>/<product-slug>`
        //    with OOS alert and navbar "10Gbps Windows VPS" must return OUT_OF_STOCK (NOT catalog CHECK_ERROR and NOT "£10"!)
        val whmcsFriendlyOosHtml = """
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
        val friendlyOos = analyzer.analyzeHtml(
            rawUrl = "https://greencloudvps.com/billing/aff.php?pid=1563",
            finalUrl = "https://greencloudvps.com/billing/store/storage-kvm-sale/jp10gbpsstorage-05tb-iij",
            html = whmcsFriendlyOosHtml,
        )
        assertEquals(MerchantPanelType.WHMCS, friendlyOos.panelType)
        assertEquals(RestockStockStatus.OUT_OF_STOCK, friendlyOos.stockStatus)
        assertEquals("", friendlyOos.detectedPriceHint)
        assertEquals(null, friendlyOos.errorMessage)

        // 8. WHMCS redirect to 1-segment category catalog page `/billing/store/budget-kvm-sale` with other products
        //    MUST still be blocked as CHECK_ERROR to prevent false IN_STOCK alerts
        val catalogRedirectHtml = """
            <html><head><title>Shopping Cart - GreenCloud</title></head>
            <body>
              <div id="products">
                <div class="product"><a href="/billing/store/budget-kvm-sale/p1" class="btn btn-order-now">Order Now</a></div>
                <div class="product"><a href="/billing/store/budget-kvm-sale/p2" class="btn btn-order-now">Order Now</a></div>
              </div>
            </body></html>
        """.trimIndent()
        val catalogRedirect = analyzer.analyzeHtml(
            rawUrl = "https://greencloudvps.com/billing/aff.php?pid=99999",
            finalUrl = "https://greencloudvps.com/billing/store/budget-kvm-sale",
            html = catalogRedirectHtml,
        )
        assertEquals(RestockStockStatus.CHECK_ERROR, catalogRedirect.stockStatus)
        assertTrue(catalogRedirect.errorMessage.orEmpty().contains("目录页"))
    }

    @Test
    fun `HTTP 200 passive Cloudflare JSD scripts and login Turnstile are NOT misclassified as CF challenges, and SPA shells report honest UNKNOWN diagnostics`() = runTest {
        val flareServer = MockWebServer()
        flareServer.start()
        try {
            val fsAnalyzer = flareSolverrAnalyzer(flareServer)

            // 1. Direct HTTP 200 WHMCS storefront with passive Cloudflare JSD beacon scripts -> IN_STOCK (no FlareSolverr hit!)
            val whmcsWithPassiveJsd = """
                <!doctype html>
                <html>
                <head><title>Shopping Cart - ZGOCloud</title></head>
                <body>
                  <div id="order-standard_cart">
                    <form id="frmConfigureProduct" action="cart.php?a=confproduct" method="post">
                      <div class="product-info"><p class="product-title">ZGO LAX 9929 Special</p></div>
                      <select name="billingcycle" id="inputBillingcycle">
                        <option value="annually" selected>${'$'}39.90 USD Annually</option>
                      </select>
                      <button type="submit" id="btnCompleteProductConfig">Continue</button>
                    </form>
                  </div>
                  <script defer src="https://static.cloudflareinsights.com/beacon.min.js/vcd15cbe7772f49c399c6a5babf22c1241717689176015"></script>
                  <script src="/cdn-cgi/challenge-platform/scripts/jsd/main.js"></script>
                  <script src="/cdn-cgi/challenge-platform/h/b/scripts/jsd/main.js"></script>
                </body>
                </html>
            """.trimIndent()
            server.enqueue(MockResponse().setResponseCode(200).setBody(whmcsWithPassiveJsd))
            val whmcsRes = fsAnalyzer.analyzeUrl(server.url("/cart.php?a=add&pid=21").toString())
            assertEquals(RestockStockStatus.IN_STOCK, whmcsRes.stockStatus)
            assertFalse(whmcsRes.usedFlareSolverr)
            assertEquals("ZGO LAX 9929 Special", whmcsRes.detectedTitle)
            assertEquals(0, flareServer.requestCount)

            // 2. Direct HTTP 200 Vue SPA shell (e.g. akile.io/shop/server?...&productId=21&planId=236&cycle=1)
            //    with passive Cloudflare JSD script & Turnstile script for login modal -> UNKNOWN with honest SPA signal!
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
                  <script>
                    window.__CF${'$'}cv${'$'}params={r:'9123456',t:'MTc2MDAw'};
                    var s=document.createElement('script');
                    s.src='/cdn-cgi/challenge-platform/h/g/scripts/jsd/main.js';
                    // login modal labels: 安全验证 Ray ID
                  </script>
                </body>
                </html>
            """.trimIndent()
            val spaUrl = server.url("/shop/server?areaId=1&nodeId=2&productId=21&planId=236&cycle=1").toString()
            server.enqueue(MockResponse().setResponseCode(200).setBody(vueSpaWithPassiveJsd))
            val directSpaRes = fsAnalyzer.analyzeUrl(spaUrl)
            assertEquals(RestockStockStatus.UNKNOWN, directSpaRes.stockStatus)
            assertFalse(directSpaRes.usedFlareSolverr)
            assertEquals(null, directSpaRes.errorMessage)
            assertTrue(
                "Expected honest SPA signal, got: ${directSpaRes.matchedSignal}",
                directSpaRes.matchedSignal.contains("SPA"),
            )
            assertEquals(0, flareServer.requestCount)

            // 3. After real CF 403 -> FlareSolverr returns HTTP 200 page that STILL carries passive JSD script
            //    (must NOT fail with "解盾后页面仍停留在 Cloudflare 安全验证 (HTTP 200)"!)
            val cfBlockedSpaUrl = server.url("/cf-spa/shop/server?productId=21&planId=236&cycle=1").toString()
            server.enqueue(
                MockResponse()
                    .setResponseCode(403)
                    .addHeader("cf-mitigated", "challenge")
                    .setBody("<html><head><title>Just a moment...</title></head><body><div id=\"challenge-running\"></div></body></html>"),
            )
            val solvedSpaHtmlEscaped = vueSpaWithPassiveJsd
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
            flareServer.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    flareSolverrOkBody(solvedSpaHtmlEscaped, cfBlockedSpaUrl),
                ),
            )
            val solvedSpaRes = fsAnalyzer.analyzeUrl(cfBlockedSpaUrl)
            assertEquals(RestockStockStatus.UNKNOWN, solvedSpaRes.stockStatus)
            assertTrue(solvedSpaRes.usedFlareSolverr)
            assertEquals(null, solvedSpaRes.errorMessage)
            assertTrue(solvedSpaRes.matchedSignal.contains("SPA"))
            assertEquals(1, flareServer.requestCount)

            // 4. Non-WHMCS HTTP 200 storefront with real title + login/footer Turnstile script + "安全验证"/"Ray ID"
            val nonWhmcsWithLoginTurnstile = """
                <!doctype html>
                <html>
                <head>
                  <title>极光云 - 日本 BGP KVM</title>
                  <script src="https://challenges.cloudflare.com/turnstile/v0/api.js" async defer></script>
                </head>
                <body>
                  <nav><a href="/login">登录</a></nav>
                  <main>
                    <h1>日本东京 BGP 1G</h1>
                    <p>库存充足 · 现货</p>
                    <button type="button">立即购买</button>
                  </main>
                  <div class="login-modal">
                    <div class="cf-turnstile" data-sitekey="0x4AAA"></div>
                    <span>登录需完成安全验证</span>
                  </div>
                  <footer>Ray ID: 8a9b0c1d2e</footer>
                </body>
                </html>
            """.trimIndent()
            val storefrontRes = analyzer.analyzeHtml(
                rawUrl = "https://jpcloud.example/product/tokyo-1g",
                html = nonWhmcsWithLoginTurnstile,
                httpStatusCode = 200,
            )
            assertEquals(RestockStockStatus.IN_STOCK, storefrontRes.stockStatus)
            assertEquals(null, storefrontRes.errorMessage)

            // 5. React/Nuxt/Next unrendered shells also emit SPA UNKNOWN diagnostics
            val nuxtShell = """
                <html><head><title>CloudShop</title><script type="module" src="/_nuxt/entry.abc123.js"></script></head>
                <body><div id="__nuxt"></div></body></html>
            """.trimIndent()
            val nuxtRes = analyzer.analyzeHtml(rawUrl = "https://nuxt.example/plan/9", html = nuxtShell)
            assertEquals(RestockStockStatus.UNKNOWN, nuxtRes.stockStatus)
            assertTrue(nuxtRes.matchedSignal.contains("SPA"))
        } finally {
            flareServer.shutdown()
        }
    }

    @Test
    fun `real Cloudflare 403 503 and HTTP 200 challenge interstitials remain accurately detected`() {
        val cfOpt200 = analyzer.analyzeHtml(
            rawUrl = "https://merchant.example/cart.php?a=add&pid=1",
            html = """<html><head><title>Store</title></head><body><script>window._cf_chl_opt={cvId:'3'};</script></body></html>""",
            httpStatusCode = 200,
        )
        assertEquals(RestockStockStatus.CHECK_ERROR, cfOpt200.stockStatus)
        assertTrue(cfOpt200.matchedSignal.contains("Cloudflare"))

        val orchestrate200 = analyzer.analyzeHtml(
            rawUrl = "https://merchant.example/cart.php?a=add&pid=2",
            html = """<html><head><title>Checking...</title></head><body><script src="/cdn-cgi/challenge-platform/h/b/orchestrate/chl_page/v1"></script></body></html>""",
            httpStatusCode = 200,
        )
        assertEquals(RestockStockStatus.CHECK_ERROR, orchestrate200.stockStatus)

        val cfChallengeRunning200 = analyzer.analyzeHtml(
            rawUrl = "https://merchant.example/cart.php?a=add&pid=3",
            html = """<html><head><title>Please wait</title></head><body><div id="cf-challenge-running">Checking</div></body></html>""",
            httpStatusCode = 200,
        )
        assertEquals(RestockStockStatus.CHECK_ERROR, cfChallengeRunning200.stockStatus)

        val cf403 = analyzer.analyzeHtml(
            rawUrl = "https://merchant.example/cart.php?a=add&pid=4",
            html = """<html><head><title>Just a moment...</title></head><body><div id="challenge-error-title">Blocked</div></body></html>""",
            httpStatusCode = 403,
        )
        assertEquals(RestockStockStatus.CHECK_ERROR, cf403.stockStatus)

        val cf503 = analyzer.analyzeHtml(
            rawUrl = "https://merchant.example/cart.php?a=add&pid=5",
            html = """<html><head><title>请稍候…</title></head><body>正在检查您的浏览器</body></html>""",
            httpStatusCode = 503,
        )
        assertEquals(RestockStockStatus.CHECK_ERROR, cf503.stockStatus)

        val tradCnCf = analyzer.analyzeHtml(
            rawUrl = "https://merchant.example/cart.php?a=add&pid=6",
            html = """<html><head><title>請稍候…</title></head><body><div id="challenge-form">安全驗證</div></body></html>""",
            httpStatusCode = 403,
        )
        assertEquals(RestockStockStatus.CHECK_ERROR, tradCnCf.stockStatus)
    }

    @Test
    fun `round-number and comma-formatted stock counts do not false-trigger OUT_OF_STOCK`() {
        for (phrase in listOf("10 Available", "20 available", "50 in stock", "100 Available", "1,000 Available", "1,250 in stock")) {
            val res = analyzer.analyzeHtml(
                rawUrl = "https://bwh81.net/cart.php?a=add&pid=131",
                html = """<html><body><div id="order-boxes"><div class="product"><span class="product-title">BWH Plan</span><span class="qty">$phrase</span></div></div></body></html>""",
            )
            assertEquals("Expected IN_STOCK for '$phrase' (signal=${res.matchedSignal})", RestockStockStatus.IN_STOCK, res.stockStatus)
        }

        for (zeroPhrase in listOf("0 Available", "0 in stock", "Stock: 0", "Qty: 0")) {
            val res = analyzer.analyzeHtml(
                rawUrl = "https://bwh81.net/cart.php?a=add&pid=131",
                html = """<html><body><div id="order-boxes"><div class="product"><span class="product-title">BWH Plan</span><span class="qty">$zeroPhrase</span></div></div></body></html>""",
            )
            assertEquals("Expected OUT_OF_STOCK for '$zeroPhrase'", RestockStockStatus.OUT_OF_STOCK, res.stockStatus)
        }

        // Order-form "Quantity: 1" label must NOT false-trigger IN_STOCK
        val qtyLabel = analyzer.analyzeHtml(
            rawUrl = "https://shop.example.com/product/1",
            html = """<html><body><main><h1>KVM-1G</h1><label>Quantity: 1</label></main></body></html>""",
        )
        assertEquals(RestockStockStatus.UNKNOWN, qtyLabel.stockStatus)
    }

    @Test
    fun `negated in-stock phrases never false-trigger IN_STOCK`() {
        val cases = listOf(
            "Not in stock",
            "Currently not in stock",
            "Notify me when back in stock",
            "Email me when in stock",
            "当前没有货，请稍后再来",
            "目前无现货",
            "暂无现货",
            "暂无库存",
            "已售空",
            "已卖完",
        )
        for (phrase in cases) {
            val res = analyzer.analyzeHtml(
                rawUrl = "https://shop.example.com/item/1",
                html = """<html><body><main><h1>Flash VPS</h1><p>$phrase</p></main></body></html>""",
            )
            assertEquals("Expected OUT_OF_STOCK for '$phrase' (signal=${res.matchedSignal})", RestockStockStatus.OUT_OF_STOCK, res.stockStatus)
        }
    }

    @Test
    fun `hidden DOM elements, Shopify Dawn hidden badge, unselected select OOS options, and related products do not cause false OOS`() {
        // 1. Hidden OOS templates inside active product container
        val hiddenOosTemplate = analyzer.analyzeHtml(
            rawUrl = "https://my.host.example/cart.php?a=add&pid=7",
            html = """
                <html><body>
                  <div id="order-standard_cart">
                    <div class="alert alert-danger d-none">Out of Stock</div>
                    <div style="display: none;">Sold out · 已售罄</div>
                    <div aria-hidden="true">0 Available</div>
                    <form id="frmConfigureProduct" action="cart.php?a=confproduct">
                      <select name="billingcycle"><option selected>$12.00 USD Annually</option></select>
                      <button type="submit" id="btnCompleteProductConfig">Continue</button>
                    </form>
                  </div>
                </body></html>
            """.trimIndent(),
        )
        assertEquals(RestockStockStatus.IN_STOCK, hiddenOosTemplate.stockStatus)

        // 2. Shopify Dawn renders `.price__badge-sold-out` in DOM even when IN_STOCK (hidden via CSS unless `.price--sold-out`)
        val shopifyDawnInStock = analyzer.analyzeHtml(
            rawUrl = "https://shop.example.com/products/kvm-box",
            html = """
                <html><body>
                  <main>
                    <div class="product-single">
                      <h1>Mini KVM Box</h1>
                      <div class="price">
                        <span class="price-item">$29.00 USD</span>
                        <span class="badge price__badge-sold-out">Sold out</span>
                      </div>
                      <form action="/cart/add" method="post">
                        <button type="submit" name="add">Add to cart</button>
                      </form>
                    </div>
                  </main>
                </body></html>
            """.trimIndent(),
        )
        assertEquals(RestockStockStatus.IN_STOCK, shopifyDawnInStock.stockStatus)

        // 3. WHMCS configurable option dropdown with one sold-out datacenter option while plan is IN_STOCK
        val whmcsConfigOptionOos = analyzer.analyzeHtml(
            rawUrl = "https://my.host.example/cart.php?a=add&pid=9",
            html = """
                <html><body>
                  <div id="order-standard_cart">
                    <form id="frmConfigureProduct" action="cart.php?a=confproduct">
                      <div class="product-info"><p class="product-title">Global KVM 2G</p></div>
                      <select name="billingcycle"><option selected>$24.00 USD Annually</option></select>
                      <select name="configoption[1]">
                        <option value="1" selected>Los Angeles</option>
                        <option value="2" disabled>Tokyo (Out of Stock)</option>
                        <option value="3">Hong Kong (已售罄)</option>
                      </select>
                      <button type="submit" id="btnCompleteProductConfig">Continue</button>
                    </form>
                  </div>
                </body></html>
            """.trimIndent(),
        )
        assertEquals(RestockStockStatus.IN_STOCK, whmcsConfigOptionOos.stockStatus)

        // 4. WooCommerce related products OOS card inside <main> must not poison in-stock primary product
        val wooWithRelatedOos = analyzer.analyzeHtml(
            rawUrl = "https://store.example.com/product/nvme-vps",
            html = """
                <html><body>
                  <main>
                    <div class="product-page">
                      <h1>NVMe VPS Pro</h1>
                      <div class="price">$19.99/mo</div>
                      <button type="submit" name="add-to-cart">Add to cart</button>
                      <section class="related products">
                        <div class="product"><h2>Other Plan</h2><span class="out-of-stock">Out of stock</span></div>
                      </section>
                    </div>
                  </main>
                </body></html>
            """.trimIndent(),
        )
        assertEquals(RestockStockStatus.IN_STOCK, wooWithRelatedOos.stockStatus)
    }

    @Test
    fun `ephemeral CookieJar preserves WHMCS session across 302 add-to-confproduct redirect without leaking across polls`() = runTest {
        val observedCookies = mutableListOf<String?>()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val cookie = request.getHeader("Cookie")
                observedCookies.add(cookie)
                return when {
                    request.path.orEmpty().contains("a=add") -> MockResponse()
                        .setResponseCode(302)
                        .addHeader("Set-Cookie", "WHMCSsess=tok123; Path=/")
                        .addHeader("Location", "/cart.php?a=confproduct&i=0")
                    request.path.orEmpty().contains("a=confproduct") -> {
                        if (cookie?.contains("WHMCSsess=tok123") == true) {
                            MockResponse().setResponseCode(200).setBody(solvedInStockHtml)
                        } else {
                            MockResponse().setResponseCode(302).addHeader("Location", "/cart.php?a=view")
                        }
                    }
                    else -> MockResponse().setResponseCode(200).setBody(
                        "<html><body><div id='order-standard_cart'><p>Your Shopping Cart is Empty</p></div></body></html>",
                    )
                }
            }
        }

        val url = server.url("/cart.php?a=add&pid=501").toString()
        val first = analyzer.analyzeUrl(url)
        assertEquals(RestockStockStatus.IN_STOCK, first.stockStatus)
        assertEquals(2, observedCookies.size)
        assertEquals(null, observedCookies[0])
        assertTrue(observedCookies[1].orEmpty().contains("WHMCSsess=tok123"))

        // Second poll starts with a fresh ephemeral jar (no stale cookie carried over to initial request)
        val second = analyzer.analyzeUrl(url)
        assertEquals(RestockStockStatus.IN_STOCK, second.stockStatus)
        assertEquals(null, observedCookies[2])
    }

    @Test
    fun `WHMCS rp store route, single-product OOS card counting, login wall guards, utility forms, and GBK meta charset`() = runTest {
        // 1. WHMCS non-rewrite friendly route `/index.php?rp=/store/<group>/<product>`
        val rpFriendly = analyzer.analyzeHtml(
            rawUrl = "https://merchant.example/cart.php?a=add&pid=88",
            finalUrl = "https://merchant.example/index.php?rp=/store/storage-kvm/plan-88",
            html = """<html><body><div id="order-standard_cart"><div class="alert alert-danger">Out of Stock</div></div></body></html>""",
        )
        assertEquals(RestockStockStatus.OUT_OF_STOCK, rpFriendly.stockStatus)

        // 2. Non-product `/store/cart/view` must still be blocked as catalog redirect
        val storeCartView = analyzer.analyzeHtml(
            rawUrl = "https://merchant.example/cart.php?a=add&pid=88",
            finalUrl = "https://merchant.example/store/cart/view",
            html = """<html><body><div id="products"><div class="product"><a class="btn btn-order-now">Order Now</a></div><div class="product"><a class="btn btn-order-now">Order Now</a></div></div></body></html>""",
        )
        assertEquals(RestockStockStatus.CHECK_ERROR, storeCartView.stockStatus)

        // 3. Single-product OOS page on /cart.php where 1 .product wraps 1 .btn-order-now must NOT double-count as 2
        val singleProductOos = analyzer.analyzeHtml(
            rawUrl = "https://merchant.example/cart.php?a=add&pid=88",
            finalUrl = "https://merchant.example/cart.php",
            html = """
                <html><body>
                  <div id="products">
                    <div class="message-danger">Out of Stock</div>
                    <div class="product"><a class="btn btn-order-now disabled">Order Now</a></div>
                  </div>
                </body></html>
            """.trimIndent(),
        )
        assertEquals(RestockStockStatus.OUT_OF_STOCK, singleProductOos.stockStatus)

        // 4. Hidden login modal + VPS rootpw password input must NOT trigger login wall CHECK_ERROR
        val vpsRootPwPage = analyzer.analyzeHtml(
            rawUrl = "https://custom.vps.example/deploy/plan-1",
            html = """
                <html><body>
                  <div class="modal d-none"><h2>Client Login</h2><input type="password" name="login_pw"/></div>
                  <main>
                    <h1>Tokyo KVM</h1>
                    <form action="/order/create" method="post">
                      <input type="text" name="hostname" />
                      <input type="password" name="rootpw" />
                      <button type="submit">Deploy Server</button>
                    </form>
                  </main>
                </body></html>
            """.trimIndent(),
        )
        assertEquals(RestockStockStatus.IN_STOCK, vpsRootPwPage.stockStatus)

        // 5. Promo code / waitlist forms inside cart must NOT trigger hasActiveOrderForm IN_STOCK
        val promoOnlyForm = analyzer.analyzeHtml(
            rawUrl = "https://shop.example.com/item/2a",
            html = """
                <html><body>
                  <main>
                    <h1>Mystery Plan</h1>
                    <form id="promoForm" action="/cart/promo"><input name="promocode" /><button type="submit">Apply</button></form>
                  </main>
                </body></html>
            """.trimIndent(),
        )
        assertEquals(RestockStockStatus.UNKNOWN, promoOnlyForm.stockStatus)

        val waitlistUtilityForm = analyzer.analyzeHtml(
            rawUrl = "https://shop.example.com/item/2",
            html = """
                <html><body>
                  <main>
                    <h1>Mystery Plan</h1>
                    <form id="promoForm" action="/cart/promo"><input name="promocode" /><button type="submit">Apply</button></form>
                    <form id="waitlistForm" action="/order/notify"><input name="email" /><button type="submit">Notify Me</button></form>
                  </main>
                </body></html>
            """.trimIndent(),
        )
        assertEquals(RestockStockStatus.OUT_OF_STOCK, waitlistUtilityForm.stockStatus)

        // 6. Comma-formatted prices, CJK-prefixed prices, and skipping $0.00 cart noise
        val priceHtml = """
            <html><body>
              <header><span class="price">$0.00</span></header>
              <main><h1>Enterprise Dedicated</h1><p>仅1,299.00 USD/年</p><button>Order Now</button></main>
            </body></html>
        """.trimIndent()
        val priceRes = analyzer.analyzeHtml(rawUrl = "https://shop.example.com/dedi", html = priceHtml)
        assertEquals("$1,299.00/年", priceRes.detectedPriceHint)

        val cjkPrefixPrice = analyzer.analyzeHtml(
            rawUrl = "https://shop.example.com/cn",
            html = """<html><body><main><h1>特惠鸡</h1><p>价格99 CNY/年</p><button>立即购买</button></main></body></html>""",
        )
        assertEquals("¥99/年", cjkPrefixPrice.detectedPriceHint)

        // 7. GBK HTML page without charset in Content-Type header decodes Chinese OOS text cleanly
        val gbkHtml = """<html><head><meta charset="gbk"><title>香港特惠</title></head><body><main><h1>香港特惠 VPS</h1><p>暂时缺货</p></main></body></html>"""
        val gbkBytes = gbkHtml.toByteArray(java.nio.charset.Charset.forName("GB18030"))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/html")
                .setBody(okio.Buffer().write(gbkBytes)),
        )
        val gbkResult = analyzer.analyzeUrl(server.url("/gbk-plan").toString())
        assertEquals(RestockStockStatus.OUT_OF_STOCK, gbkResult.stockStatus)
        assertEquals("香港特惠 VPS", gbkResult.detectedTitle)
    }

    @Test
    fun `cached Cloudflare host self-heals via direct fetch when FlareSolverr is unreachable and CF was lifted`() = runTest {
        val flareServer = MockWebServer()
        flareServer.start()
        val fsAnalyzer = flareSolverrAnalyzer(flareServer)
        val watchedUrl = server.url("/cart.php?a=add&pid=777").toString()

        // First call caches host after CF 403 -> solved via FlareSolverr
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .addHeader("cf-mitigated", "challenge")
                .setBody("<html><title>Just a moment...</title></html>"),
        )
        flareServer.enqueue(
            MockResponse().setResponseCode(200).setBody(flareSolverrOkBody(solvedInStockHtml, watchedUrl)),
        )
        val first = fsAnalyzer.analyzeUrl(watchedUrl)
        assertTrue(first.usedFlareSolverr)
        assertEquals(RestockStockStatus.IN_STOCK, first.stockStatus)

        // Shutdown FlareSolverr while merchant lifted CF UAM -> cached bypass self-heals via direct fetch!
        flareServer.shutdown()
        server.enqueue(MockResponse().setResponseCode(200).setBody(solvedInStockHtml))
        val healed = fsAnalyzer.analyzeUrl(watchedUrl)
        assertFalse(healed.usedFlareSolverr)
        assertEquals(RestockStockStatus.IN_STOCK, healed.stockStatus)
    }
}
