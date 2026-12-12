package com.nodeseek.app.fleet

import androidx.lifecycle.viewModelScope
import com.nodeseek.app.data.fleet.DomainRdapClient
import com.nodeseek.app.data.fleet.FleetAlertNotifier
import com.nodeseek.app.data.fleet.FleetAlertSink
import com.nodeseek.app.data.fleet.FleetMonitorRunner
import com.nodeseek.app.data.fleet.FleetRepositoryImpl
import com.nodeseek.app.data.fleet.JvmTlsCertificateInspector
import com.nodeseek.app.data.fleet.JvmTlsSocketOps
import com.nodeseek.app.data.fleet.ProbePanelClient
import com.nodeseek.app.data.fleet.ProbePanelTerminalTransport
import com.nodeseek.app.data.valuation.ExchangeRateRepository
import com.nodeseek.app.domain.alerts.AlertForwarder
import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.alerts.ChannelDeliveryResult
import com.nodeseek.app.domain.alerts.ForwardableAlertEvent
import com.nodeseek.app.domain.fleet.DomainRdapResult
import com.nodeseek.app.domain.fleet.FleetAlertEvaluator
import com.nodeseek.app.domain.fleet.FleetAlertTrackerState
import com.nodeseek.app.domain.fleet.FleetAlertTransition
import com.nodeseek.app.domain.fleet.FleetAssetType
import com.nodeseek.app.domain.fleet.FleetMonitorSettings
import com.nodeseek.app.domain.fleet.FleetRefreshSummary
import com.nodeseek.app.domain.fleet.FleetRepository
import com.nodeseek.app.domain.fleet.ProbePanelConfig
import com.nodeseek.app.domain.fleet.ProbePanelType
import com.nodeseek.app.domain.fleet.ProbeServerSnapshot
import com.nodeseek.app.domain.fleet.TlsCertificateInspectionResult
import com.nodeseek.app.domain.fleet.TlsCertificateInspector
import com.nodeseek.app.domain.fleet.VpsAssetRecord
import com.nodeseek.app.domain.ssh.SshConnectionMode
import com.nodeseek.app.domain.ssh.SshConnectionRequest
import com.nodeseek.app.domain.ssh.SshStreamEvent
import com.nodeseek.app.domain.valuation.VALUATION_ZONE_ID
import com.nodeseek.app.ui.fleet.DomainAssetsViewModel
import com.nodeseek.app.ui.fleet.MyServersViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalCoroutinesApi::class)
class OpsFleetStabilizationRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `ProbePanelClient caches raw cookie auth mode for Nezha v1 and Komari eliminating repeated 401s`() = runBlocking {
        val server = MockWebServer()
        val nezhaBearerHits = AtomicInteger(0)
        val nezhaCookieHits = AtomicInteger(0)
        val komariBearerHits = AtomicInteger(0)
        val komariCookieHits = AtomicInteger(0)
        val komariNodesHits = AtomicInteger(0)
        val komariRpc2Hits = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val cookie = request.getHeader("Cookie").orEmpty()
                return when (request.path) {
                    "/api/v1/server" -> {
                        if (cookie.contains("nz-jwt=raw-nz-cookie")) {
                            nezhaCookieHits.incrementAndGet()
                            MockResponse().setResponseCode(200).setBody(
                                """{"success":true,"data":[{"id":1,"name":"HK-NZ","host":{"platform":"debian","mem_total":1073741824,"disk_total":10737418240},"state":{"cpu":5.0,"mem_used":104857600,"disk_used":1048576000,"uptime":3600},"last_active":"2026-01-01T00:00:00Z"}]}""",
                            )
                        } else {
                            nezhaBearerHits.incrementAndGet()
                            MockResponse().setResponseCode(401)
                        }
                    }

                    "/api/nodes" -> {
                        komariNodesHits.incrementAndGet()
                        MockResponse().setResponseCode(404)
                    }

                    "/api/rpc2" -> {
                        val body = request.body.readUtf8()
                        if (!cookie.contains("session_token=raw-km-cookie")) {
                            komariBearerHits.incrementAndGet()
                            return MockResponse().setResponseCode(401)
                        }
                        komariCookieHits.incrementAndGet()
                        if (body.contains("getNodesLatestStatus")) {
                            MockResponse().setResponseCode(200).setBody(
                                """{"jsonrpc":"2.0","id":1,"result":{"u1":{"online":true,"cpu":11.0,"ram":100000,"ram_total":1000000,"uptime":100}}}""",
                            )
                        } else {
                            komariRpc2Hits.incrementAndGet()
                            MockResponse().setResponseCode(200).setBody(
                                """{"jsonrpc":"2.0","id":1,"result":{"u1":{"uuid":"u1","name":"JP-KM","cpu_cores":2,"mem_total":1000000,"disk_total":10000000}}}""",
                            )
                        }
                    }

                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val client = ProbePanelClient(allowLoopbackHttpWithCredentials = true)
            val nzPanel = ProbePanelConfig(
                id = "nz-cookie",
                name = "NZ",
                baseUrl = server.url("/").toString(),
                panelType = ProbePanelType.NEZHA_V1,
                apiToken = "raw-nz-cookie",
            )
            val kmPanel = ProbePanelConfig(
                id = "km-rpc",
                name = "KM",
                baseUrl = server.url("/").toString(),
                panelType = ProbePanelType.KOMARI,
                apiToken = "raw-km-cookie",
            )

            // 3 consecutive polls on Nezha v1: only the very first poll hits 401 before caching Cookie mode
            repeat(3) {
                assertEquals(1, client.fetchPanelServers(nzPanel).snapshots.size)
            }
            assertEquals("Nezha v1 must hit Bearer 401 only once", 1, nezhaBearerHits.get())
            assertEquals(3, nezhaCookieHits.get())

            // 3 consecutive polls on RPC2-only Komari: /api/nodes 404 and Bearer 401 happen only once
            repeat(3) {
                assertEquals(1, client.fetchPanelServers(kmPanel).snapshots.size)
            }
            assertEquals("Komari RPC2-only panel must probe /api/nodes only once", 1, komariNodesHits.get())
            assertEquals("Komari cookie auth must hit Bearer 401 only once", 1, komariBearerHits.get())
            assertEquals(3, komariRpc2Hits.get())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `ProbePanelClient tolerates transient Komari telemetry failures before evicting cached mode`() = runBlocking {
        val server = MockWebServer()
        val failRpcLatest = AtomicInteger(0)
        val fallbackRecentHits = AtomicInteger(0)
        val fallbackClientHits = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/nodes" -> MockResponse().setResponseCode(200).setBody(
                    """{"status":"success","data":[{"uuid":"u1","name":"SG-KM","cpu_cores":2,"mem_total":2048,"disk_total":8192}]}""",
                )

                "/api/rpc2" -> {
                    val failMode = failRpcLatest.get()
                    if (failMode > 0) {
                        MockResponse().setResponseCode(502)
                    } else {
                        MockResponse().setResponseCode(200).setBody(
                            """{"jsonrpc":"2.0","id":1,"result":{"u1":{"online":true,"cpu":18.0,"ram":512,"ram_total":2048,"uptime":999}}}""",
                        )
                    }
                }

                "/api/recent" -> {
                    fallbackRecentHits.incrementAndGet()
                    MockResponse().setResponseCode(200).setBody(
                        """{"status":"success","data":[{"uuid":"u1","online":true,"cpu":22.0,"ram":{"used":512,"total":2048},"uptime":999}]}""",
                    )
                }

                "/api/client" -> {
                    fallbackClientHits.incrementAndGet()
                    MockResponse().setResponseCode(404)
                }

                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            val client = ProbePanelClient()
            val panel = ProbePanelConfig(
                id = "km-flaky",
                name = "Komari Flaky",
                baseUrl = server.url("/").toString(),
                panelType = ProbePanelType.KOMARI,
            )

            // Warm cache on RPC_LATEST_STATUS
            assertEquals(1, client.fetchPanelServers(panel).snapshots.size)
            assertEquals(0, fallbackRecentHits.get())

            // Failures 1 & 2 (transient 502): MUST NOT evict cached mode or trigger fallback discovery
            failRpcLatest.set(1)
            client.fetchPanelServers(panel)
            client.fetchPanelServers(panel)
            assertEquals("Transient failures 1-2 must not trigger /api/recent fallback storm", 0, fallbackRecentHits.get())
            assertEquals(0, fallbackClientHits.get())

            // Failure 3: threshold reached -> evict & rediscover /api/recent cleanly
            val third = client.fetchPanelServers(panel)
            assertEquals(1, fallbackRecentHits.get())
            assertEquals(22.0, third.snapshots.single().cpuPercent, 0.1)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `MyServersViewModel backs off failing panel exponentially while keeping healthy panel polling and resets on manual refresh`() = runBlocking {
        val nowMillis = AtomicLong(1_750_000_000_000L)
        val panelAHits = AtomicInteger(0)
        val panelBHits = AtomicInteger(0)
        val healthyServer = MockWebServer()
        healthyServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                panelAHits.incrementAndGet()
                return MockResponse().setResponseCode(200).setBody(
                    """{"success":true,"data":[{"id":1,"name":"OK-Node","host":{"platform":"ubuntu","mem_total":1000,"disk_total":10000},"state":{"cpu":10.0,"mem_used":100,"disk_used":1000,"uptime":600},"last_active":"2026-01-01T00:00:00Z"}]}""",
                )
            }
        }
        val brokenServer = MockWebServer()
        brokenServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                panelBHits.incrementAndGet()
                return MockResponse().setResponseCode(502).setBody("Bad Gateway")
            }
        }
        healthyServer.start()
        brokenServer.start()
        val fxHttpClient = OkHttpClient.Builder()
            .addInterceptor { throw IOException("offline test") }
            .build()
        var vm: MyServersViewModel? = null
        try {
            val storeFile = File(tempFolder.root, "backoff_fleet_store.json")
            val repo = FleetRepositoryImpl(
                storeFile = storeFile,
                probeClient = ProbePanelClient(
                    ioDispatcher = testDispatcher,
                    allowLoopbackHttpWithCredentials = true,
                ),
                ioDispatcher = testDispatcher,
                nowMillisProvider = nowMillis::get,
            )
            val fxRepo = ExchangeRateRepository(
                cacheFile = File(tempFolder.root, "fx.json"),
                httpClient = fxHttpClient,
                endpointUrl = "http://127.0.0.1:1/fx",
                ioDispatcher = testDispatcher,
            )
            // Construct ViewModel while panels are empty so init loads persisted state cleanly
            // without kicking off an uncounted initial refresh before tick 1.
            val createdVm = MyServersViewModel(
                fleetRepository = repo,
                exchangeRateRepository = fxRepo,
                computationDispatcher = testDispatcher,
                nowMillisProvider = nowMillis::get,
            )
            vm = createdVm
            testDispatcher.scheduler.advanceUntilIdle()

            repo.upsertPanel(
                ProbePanelConfig(
                    id = "panel-a",
                    name = "Healthy",
                    baseUrl = healthyServer.url("/").toString().trimEnd('/'),
                    panelType = ProbePanelType.NEZHA_V1,
                ),
            )
            repo.upsertPanel(
                ProbePanelConfig(
                    id = "panel-b",
                    name = "Broken",
                    baseUrl = brokenServer.url("/").toString().trimEnd('/'),
                    panelType = ProbePanelType.NEZHA_V1,
                ),
            )

            // Tick 1 at t=0: both A and B polled; B fails -> backoff 6s
            createdVm.refreshProbesSilently()
            assertEquals(1, panelAHits.get())
            assertEquals(1, panelBHits.get())
            assertEquals(1, createdVm.currentPanelBackoffConsecutiveFailuresForTest("panel-b"))

            // Tick 2 at t+2s & Tick 3 at t+4s: A keeps polling, B is skipped
            nowMillis.addAndGet(2_000L)
            createdVm.refreshProbesSilently()
            nowMillis.addAndGet(2_000L)
            createdVm.refreshProbesSilently()
            assertEquals(3, panelAHits.get())
            assertEquals("Failing panel B must be skipped during 6s backoff", 1, panelBHits.get())

            // Tick 4 at t+6s: B eligible again -> fails #2 -> backoff 15s
            nowMillis.addAndGet(2_000L)
            createdVm.refreshProbesSilently()
            assertEquals(4, panelAHits.get())
            assertEquals(2, panelBHits.get())
            assertEquals(2, createdVm.currentPanelBackoffConsecutiveFailuresForTest("panel-b"))

            // At t+16s (only +10s after 2nd failure < 15s): B still skipped
            nowMillis.addAndGet(10_000L)
            createdVm.refreshProbesSilently()
            assertEquals(5, panelAHits.get())
            assertEquals("Panel B must stay backed off for 15s after 2nd failure", 2, panelBHits.get())

            // Manual refreshAllProbes resets backoff immediately
            createdVm.refreshAllProbes()
            val manualDeadline = System.currentTimeMillis() + 3_000L
            while ((panelBHits.get() < 3 || createdVm.uiState.value.isRefreshing) && System.currentTimeMillis() < manualDeadline) {
                testDispatcher.scheduler.advanceUntilIdle()
                delay(15L)
            }
            testDispatcher.scheduler.advanceUntilIdle()
            assertEquals(0, createdVm.currentPanelBackoffConsecutiveFailuresForTest("panel-b"))
            assertEquals(3, panelBHits.get())
        } finally {
            vm?.viewModelScope?.cancel()
            fxHttpClient.dispatcher.cancelAll()
            fxHttpClient.dispatcher.executorService.shutdown()
            fxHttpClient.dispatcher.executorService.awaitTermination(2, TimeUnit.SECONDS)
            healthyServer.shutdown()
            brokenServer.shutdown()
        }
    }

    @Test
    fun `FleetRepositoryImpl throttles silent error disk flushes and deduplicates corrupt backups`() = runBlocking {
        val nowMillis = AtomicLong(1_750_000_000_000L)
        val errorSeq = AtomicInteger(0)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val n = errorSeq.incrementAndGet()
                return MockResponse().setResponseCode(500 + (n % 5)).setBody("err-$n")
            }
        }
        server.start()
        try {
            val storeFile = File(tempFolder.root, "silent_flush_store.json")
            val repo = FleetRepositoryImpl(
                storeFile = storeFile,
                probeClient = ProbePanelClient(),
                ioDispatcher = testDispatcher,
                nowMillisProvider = nowMillis::get,
            )
            repo.upsertPanel(
                ProbePanelConfig(
                    id = "p-err",
                    name = "Fluctuating Error",
                    baseUrl = server.url("/").toString(),
                    panelType = ProbePanelType.NEZHA_V1,
                ),
            )
            // First silent refresh flushes because lastSilentDiskFlushEpochMillis == 0
            repo.refreshAllPanels(silent = true)
            val mtimeAfterFirst = storeFile.lastModified()
            val contentAfterFirst = storeFile.readText(Charsets.UTF_8)

            // Subsequent silent refresh 2s later with a DIFFERENT HTTP error code must NOT rewrite disk
            nowMillis.addAndGet(2_000L)
            repo.refreshAllPanels(silent = true)
            assertEquals(contentAfterFirst, storeFile.readText(Charsets.UTF_8))
            assertEquals(mtimeAfterFirst, storeFile.lastModified())

            // Corrupt store deduplicates .corrupt.<ts> backups across repeated load attempts
            val corruptDir = tempFolder.newFolder("corrupt_dedup")
            val corruptFile = File(corruptDir, "fleet_store.json")
            corruptFile.writeText("""{"version":1,"panels":[BROKEN""", Charsets.UTF_8)
            val corruptClock = AtomicLong(1_700_000_000_000L)
            val corruptRepo = FleetRepositoryImpl(
                storeFile = corruptFile,
                ioDispatcher = testDispatcher,
                nowMillisProvider = { corruptClock.addAndGet(1_000L) },
            )
            repeat(3) {
                runCatching { corruptRepo.loadPersistedState() }
            }
            val backups = corruptDir.listFiles { f -> f.name.startsWith("fleet_store.json.corrupt.") }.orEmpty()
            assertEquals("Identical corrupt file must create only 1 backup across repeated loads", 1, backups.size)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `Komari panel terminal preserves pre-command agent error frames and close reason`() = runBlocking {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().withWebSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            webSocket.send("""{"type":"assigned","request_id":"req-deny"}""")
                            webSocket.send("Terminal feature disabled by agent policy")
                            webSocket.close(1008, "terminal disabled")
                        }
                    },
                )
        }
        server.start()
        try {
            val panel = ProbePanelConfig(
                id = "km-err",
                name = "Komari Denied",
                baseUrl = server.url("/").toString().trimEnd('/'),
                panelType = ProbePanelType.KOMARI,
                apiToken = "km_token",
            )
            val transport = ProbePanelTerminalTransport(
                panelLookup = { if (it == "km-err") panel else null },
                allowLoopbackHttpWithCredentials = true,
            )
            val collectedChunks = mutableListOf<String>()
            val err = runCatching {
                transport.execute(
                    request = SshConnectionRequest(
                        host = "198.51.100.77",
                        connectionMode = SshConnectionMode.PANEL_TERMINAL,
                        probePanelId = "km-err",
                        probeServerId = "node-1",
                    ),
                    command = "uname -a",
                ).collect { ev ->
                    if (ev is SshStreamEvent.OutputChunk) {
                        collectedChunks += ev.rawText
                    }
                }
            }.exceptionOrNull()

            assertNotNull("Expected IOException when Komari closes before commandSent", err)
            val joinedOutput = collectedChunks.joinToString("")
            assertTrue("Pre-command agent error must be emitted to output: $joinedOutput", joinedOutput.contains("disabled"))
            assertTrue("Close detail must be included in error message: ${err!!.message}", err.message.orEmpty().contains("disabled"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `DomainRdapClient cancels in-flight request immediately and caches parsed bootstrap index`() = runBlocking {
        val bootstrapHits = AtomicInteger(0)
        val server = MockWebServer()
        val requestStarted = CountDownLatch(1)
        val releaseSlow = CountDownLatch(1)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/bootstrap.json" -> {
                    bootstrapHits.incrementAndGet()
                    MockResponse().setResponseCode(200).setBody(
                        """{"services":[[["xyz","top"],["${server.url("/reg/")}"]]]}""",
                    )
                }

                "/primary/domain/slow.xyz" -> {
                    requestStarted.countDown()
                    releaseSlow.await(5, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(200).setBody("""{"ldhName":"slow.xyz"}""")
                }

                "/primary/domain/a.xyz", "/primary/domain/b.top" -> MockResponse().setResponseCode(404)

                "/reg/domain/a.xyz" -> MockResponse().setResponseCode(200).setBody(
                    """{"ldhName":"a.xyz","events":[{"eventAction":"expiration","eventDate":"2028-01-01T00:00:00Z"}]}""",
                )

                "/reg/domain/b.top" -> MockResponse().setResponseCode(200).setBody(
                    """{"ldhName":"b.top","events":[{"eventAction":"expiration","eventDate":"2029-01-01T00:00:00Z"}]}""",
                )

                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            val client = DomainRdapClient(
                primaryEndpointTemplate = server.url("/primary/domain/{domain}").toString(),
                ianaBootstrapUrl = server.url("/bootstrap.json").toString(),
                ioDispatcher = Dispatchers.IO,
                directTldRdapEndpoints = emptyMap(),
                fallbackTldRdapEndpoints = emptyMap(),
                whoisLookup = null,
            )

            // 1. Bootstrap JSON is fetched & parsed once across multiple TLD lookups
            assertTrue(client.lookupDomain("a.xyz").isSuccess)
            assertTrue(client.lookupDomain("b.top").isSuccess)
            assertEquals("Bootstrap index must be cached across lookups", 1, bootstrapHits.get())

            // 2. Cancelling an in-flight RDAP call aborts via Call.cancel() promptly
            var caughtCancel = false
            val job = launch(Dispatchers.IO) {
                try {
                    client.lookupDomain("slow.xyz")
                } catch (_: CancellationException) {
                    caughtCancel = true
                }
            }
            assertTrue(requestStarted.await(3, TimeUnit.SECONDS))
            val cancelStart = System.nanoTime()
            job.cancel()
            job.join()
            val cancelMs = (System.nanoTime() - cancelStart) / 1_000_000L
            assertTrue("Cancelled RDAP request must return promptly (took ${cancelMs}ms)", cancelMs < 1_500L)
            assertTrue(caughtCancel)
        } finally {
            releaseSlow.countDown()
            server.shutdown()
        }
    }

    @Test
    fun `DomainAssetsViewModel runs batch refresh with bounded parallelism and MyServersViewModel shares nickname update logic`() = runBlocking {
        val storeFile = File(tempFolder.root, "domain_parallel_store.json")
        val repo = FleetRepositoryImpl(storeFile = storeFile, ioDispatcher = testDispatcher)
        val fxHttpClient = OkHttpClient.Builder()
            .addInterceptor { throw IOException("offline test") }
            .build()
        val fxRepo = ExchangeRateRepository(
            cacheFile = File(tempFolder.root, "fx_dom.json"),
            httpClient = fxHttpClient,
            endpointUrl = "http://127.0.0.1:1/fx",
            ioDispatcher = testDispatcher,
        )
        repeat(6) { idx ->
            repo.upsertAsset(
                VpsAssetRecord(
                    id = "dom-$idx",
                    nickname = "d$idx.example",
                    providerName = "Cloudflare",
                    specsSummary = "域名",
                    region = "",
                    renewalAmount = "10",
                    assetType = FleetAssetType.DOMAIN_CERT,
                    domainName = "d$idx.example",
                    tlsHost = "d$idx.example",
                    expiryDateIso = "2027-01-01",
                ),
            )
        }

        val activeConcurrency = AtomicInteger(0)
        val peakConcurrency = AtomicInteger(0)
        val completedLookups = AtomicInteger(0)
        val fakeRdap = object : DomainRdapClient(
            primaryEndpointTemplate = "http://127.0.0.1:1/domain/{domain}",
            ianaBootstrapUrl = null,
            directTldRdapEndpoints = emptyMap(),
            fallbackTldRdapEndpoints = emptyMap(),
            whoisLookup = null,
        ) {
            override suspend fun lookupDomain(rawDomain: String): Result<DomainRdapResult> {
                val cur = activeConcurrency.incrementAndGet()
                peakConcurrency.accumulateAndGet(cur, ::maxOf)
                delay(60L)
                activeConcurrency.decrementAndGet()
                completedLookups.incrementAndGet()
                return Result.success(
                    DomainRdapResult(
                        domainName = rawDomain,
                        registrarName = "Cloudflare",
                        expiryDateIso = "2028-06-01",
                        sourceUrl = "https://rdap.example/$rawDomain",
                        fetchedAtEpochMillis = 1_750_000_000_000L,
                    ),
                )
            }
        }
        val fakeTls = object : TlsCertificateInspector {
            override suspend fun inspect(rawHost: String, port: Int): Result<TlsCertificateInspectionResult> {
                delay(60L)
                return Result.success(
                    TlsCertificateInspectionResult(
                        host = rawHost,
                        port = port,
                        notBeforeEpochMillis = 1_740_000_000_000L,
                        notAfterEpochMillis = 1_760_000_000_000L,
                        expiresDateIso = "2025-10-14",
                        daysRemaining = 90L,
                        isExpired = false,
                        isTrusted = true,
                        issuer = "Let's Encrypt",
                        subject = rawHost,
                        sanDnsNames = listOf(rawHost),
                        checkedAtEpochMillis = 1_750_000_000_000L,
                    ),
                )
            }
        }

        val domainVm = DomainAssetsViewModel(
            fleetRepository = repo,
            exchangeRateRepository = fxRepo,
            computationDispatcher = testDispatcher,
            domainRdapClient = fakeRdap,
            tlsCertificateInspector = fakeTls,
        )
        var serversVm: MyServersViewModel? = null
        try {
            testDispatcher.scheduler.advanceUntilIdle()
            domainVm.refreshAllDomainsAndTls()
            val refreshDeadline = System.currentTimeMillis() + 5_000L
            while ((completedLookups.get() < 6 || domainVm.uiState.value.isRefreshingAll) &&
                System.currentTimeMillis() < refreshDeadline
            ) {
                testDispatcher.scheduler.advanceUntilIdle()
                delay(15L)
            }
            testDispatcher.scheduler.advanceUntilIdle()

            assertEquals(6, completedLookups.get())
            assertFalse(domainVm.uiState.value.isRefreshingAll)
            assertTrue("Expected concurrent domain refreshes (>1), peak=${peakConcurrency.get()}", peakConcurrency.get() > 1)
            assertTrue(
                "Peak concurrency must not exceed ${DomainAssetsViewModel.BATCH_REFRESH_CONCURRENCY}, got ${peakConcurrency.get()}",
                peakConcurrency.get() <= DomainAssetsViewModel.BATCH_REFRESH_CONCURRENCY,
            )

            // Shared helper keeps MyServersViewModel nickname synced when switching domains in draft
            val createdServersVm = MyServersViewModel(
                fleetRepository = repo,
                exchangeRateRepository = fxRepo,
                computationDispatcher = testDispatcher,
                domainRdapClient = fakeRdap,
                tlsCertificateInspector = fakeTls,
            )
            serversVm = createdServersVm
            testDispatcher.scheduler.advanceUntilIdle()
            createdServersVm.openAddDomainAssetSheet()
            createdServersVm.lookupDomainRdapForDraft("first.example")
            testDispatcher.scheduler.advanceUntilIdle()
            assertEquals("first.example", createdServersVm.uiState.value.assetEditorDraft?.nickname)
            createdServersVm.lookupDomainRdapForDraft("second.example")
            testDispatcher.scheduler.advanceUntilIdle()
            assertEquals("second.example", createdServersVm.uiState.value.assetEditorDraft?.nickname)
        } finally {
            domainVm.viewModelScope.cancel()
            serversVm?.viewModelScope?.cancel()
            fxHttpClient.dispatcher.cancelAll()
            fxHttpClient.dispatcher.executorService.shutdown()
            fxHttpClient.dispatcher.executorService.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `JvmTlsCertificateInspector closes hanging SSLSocket promptly when coroutine is cancelled`() = runBlocking {
        val accepted = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        val serverSocket = ServerSocket(0)
        val acceptThread = Thread {
            runCatching {
                serverSocket.accept().use { client ->
                    accepted.countDown()
                    releaseServer.await(5, TimeUnit.SECONDS)
                    client.close()
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
        try {
            val socketOps = JvmTlsSocketOps(
                ioDispatcher = Dispatchers.IO,
                connectAddressResolver = { _, port -> InetSocketAddress("127.0.0.1", port) },
            )
            val inspector = JvmTlsCertificateInspector(
                socketOps = socketOps,
                timeoutMillis = 8_000,
            )
            var caughtCancel = false
            val job = launch(Dispatchers.IO) {
                try {
                    inspector.inspect("hang.example.test", port = serverSocket.localPort)
                } catch (_: CancellationException) {
                    caughtCancel = true
                }
            }
            assertTrue("TLS socket must connect before cancel", accepted.await(3, TimeUnit.SECONDS))
            val cancelStart = System.nanoTime()
            job.cancel()
            job.join()
            val cancelMs = (System.nanoTime() - cancelStart) / 1_000_000L
            assertTrue("Cancelled TLS handshake must return promptly (took ${cancelMs}ms)", cancelMs < 1_500L)
            assertTrue(caughtCancel)
        } finally {
            releaseServer.countDown()
            runCatching { serverSocket.close() }
            acceptThread.join(1_000L)
        }
    }

    @Test
    fun `FleetAlertEvaluator and FleetMonitorRunner refresh stale TLS certs and emit deduplicated 14-day TLS expiry alerts`() = runBlocking {
        val today = LocalDate.of(2026, 5, 1)
        val nowMillis = today.atStartOfDay(VALUATION_ZONE_ID).toInstant().toEpochMilli()
        val expiringSoonMillis = today.plusDays(7).atStartOfDay(VALUATION_ZONE_ID).toInstant().toEpochMilli()
        val renewedCertMillis = today.plusDays(85).atStartOfDay(VALUATION_ZONE_ID).toInstant().toEpochMilli()

        val repo = FleetRepositoryImpl(
            storeFile = File(tempFolder.root, "tls_alert_store.json"),
            ioDispatcher = testDispatcher,
            nowMillisProvider = { nowMillis },
        )
        val domainAsset = repo.upsertAsset(
            VpsAssetRecord(
                id = "dom-tls-1",
                nickname = "主站域名",
                providerName = "Cloudflare",
                specsSummary = "域名/证书",
                region = "",
                renewalAmount = "10",
                assetType = FleetAssetType.DOMAIN_CERT,
                domainName = "blog.example.com",
                tlsHost = "blog.example.com",
                tlsPort = 443,
                expiryDateIso = "2027-05-01",
            ),
        )

        val tlsInspectCalls = AtomicInteger(0)
        var returnedNotAfterMillis = expiringSoonMillis
        var returnedExpiryIso = "2026-05-08"
        var returnedDays = 7L
        val fakeTls = object : TlsCertificateInspector {
            override suspend fun inspect(rawHost: String, port: Int): Result<TlsCertificateInspectionResult> {
                tlsInspectCalls.incrementAndGet()
                return Result.success(
                    TlsCertificateInspectionResult(
                        host = rawHost,
                        port = port,
                        notBeforeEpochMillis = nowMillis - 86_400_000L,
                        notAfterEpochMillis = returnedNotAfterMillis,
                        expiresDateIso = returnedExpiryIso,
                        daysRemaining = returnedDays,
                        isExpired = returnedDays < 0L,
                        isTrusted = true,
                        issuer = "Let's Encrypt",
                        subject = rawHost,
                        sanDnsNames = listOf(rawHost),
                        checkedAtEpochMillis = nowMillis,
                    ),
                )
            }
        }

        val dispatchedTlsAlerts = CopyOnWriteArrayList<FleetAlertTransition.TlsCertificateExpiring>()
        val sink = object : FleetAlertSink {
            override fun ensureChannels() = Unit
            override fun notifyServerOffline(panelName: String, server: ProbeServerSnapshot) = Unit
            override fun notifyServerRecovered(panelName: String, server: ProbeServerSnapshot) = Unit
            override fun notifyRenewalReminder(asset: VpsAssetRecord, daysRemaining: Long, renewalCny: BigDecimal) = Unit
            override fun notifyTlsCertificateExpiring(alert: FleetAlertTransition.TlsCertificateExpiring) {
                dispatchedTlsAlerts += alert
            }
        }
        val forwardedEvents = CopyOnWriteArrayList<ForwardableAlertEvent>()
        val forwarder = object : AlertForwarder {
            override val configFlow: StateFlow<AlertForwardingConfig> = MutableStateFlow(AlertForwardingConfig())
            override suspend fun updateConfig(transform: (AlertForwardingConfig) -> AlertForwardingConfig) = Unit
            override suspend fun forward(event: ForwardableAlertEvent): List<ChannelDeliveryResult> {
                forwardedEvents += event
                return emptyList()
            }
            override suspend fun sendTestAlert(): List<ChannelDeliveryResult> = emptyList()
        }

        val currentClock = AtomicLong(nowMillis)
        val runner = FleetMonitorRunner(
            fleetRepository = repo,
            alertSink = sink,
            todayProvider = { today },
            nowMillisProvider = currentClock::get,
            alertForwarder = forwarder,
            tlsCertificateInspector = fakeTls,
        )

        // Pass 1: inspects TLS (never checked before), persists notAfter, fires 7-day TLS alert + forwards it
        val report1 = runner.runOnce()
        assertEquals(1, tlsInspectCalls.get())
        assertEquals(1, report1.tlsExpiryAlerts.size)
        assertEquals(7L, report1.tlsExpiryAlerts.single().daysRemaining)
        assertEquals(1, dispatchedTlsAlerts.size)
        val forwarded = forwardedEvents.filterIsInstance<ForwardableAlertEvent.AssetRenewalReminder>().single()
        assertEquals("HTTPS 证书", forwarded.assetKindLabel)
        assertEquals(7L, forwarded.daysRemaining)
        assertTrue(FleetAlertNotifier.formatTlsExpiryCopy(report1.tlsExpiryAlerts.single()).first.contains("blog.example.com"))

        // Pass 2 (1 hour later): throttled (<24h) so TLS not re-inspected AND alert deduplicated
        currentClock.addAndGet(3_600_000L)
        val report2 = runner.runOnce()
        assertEquals("TLS refresh must be throttled for 24h", 1, tlsInspectCalls.get())
        assertTrue("Duplicate TLS alert must be suppressed", report2.tlsExpiryAlerts.isEmpty())

        // Pass 3 (25 hours later with renewed cert): re-inspects and clears stale dedup key
        returnedNotAfterMillis = renewedCertMillis
        returnedExpiryIso = "2026-07-25"
        returnedDays = 85L
        currentClock.addAndGet(25L * 3_600_000L)
        val report3 = runner.runOnce()
        assertEquals(2, tlsInspectCalls.get())
        assertTrue(report3.tlsExpiryAlerts.isEmpty())

        // Pure evaluator also triggers when cert is already expired (< 0 days)
        val expiredMillis = today.minusDays(2).atStartOfDay(VALUATION_ZONE_ID).toInstant().toEpochMilli()
        val evalExpired = FleetAlertEvaluator.evaluate(
            previousTracker = FleetAlertTrackerState(),
            panels = emptyList(),
            snapshots = emptyList(),
            assets = listOf(domainAsset.copy(tlsExpiresAtEpochMillis = expiredMillis)),
            monitorSettings = FleetMonitorSettings(),
            today = today,
            nowEpochMillis = nowMillis,
        )
        assertEquals(1, evalExpired.report.tlsExpiryAlerts.size)
        assertEquals(-2L, evalExpired.report.tlsExpiryAlerts.single().daysRemaining)
    }
}
