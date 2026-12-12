package com.nodeseek.app.data.repository

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.nodeseek.app.data.local.InMemoryCheckInStatusStore
import com.nodeseek.app.data.local.RadarPreferencesStore
import com.nodeseek.app.data.local.RadarWatermarks
import com.nodeseek.app.data.local.SoftwareSettingsSecretCipher
import com.nodeseek.app.data.mail.SeekMailApiClient
import com.nodeseek.app.data.mail.SeekMailDiskCache
import com.nodeseek.app.data.mail.SeekMailRepositoryImpl
import com.nodeseek.app.data.network.CsrfTokenStore
import com.nodeseek.app.data.network.NodeSeekApiClient
import com.nodeseek.app.data.network.UserAgentProvider
import com.nodeseek.app.data.network.WebViewCookieBridge
import com.nodeseek.app.data.network.WebViewSameOriginActionRunner
import com.nodeseek.app.data.radar.FakeRadarDao
import com.nodeseek.app.data.widget.WidgetSnapshotRepositoryImpl
import com.nodeseek.app.domain.fleet.FleetRepository
import com.nodeseek.app.domain.fleet.FleetMonitorSettings
import com.nodeseek.app.domain.fleet.FleetRefreshSummary
import com.nodeseek.app.domain.fleet.FleetMonitorCheckReport
import com.nodeseek.app.domain.fleet.ProbeConnectivityResult
import com.nodeseek.app.domain.fleet.ProbePanelConfig
import com.nodeseek.app.domain.fleet.ProbeServerSnapshot
import com.nodeseek.app.domain.fleet.VpsAssetRecord
import com.nodeseek.app.domain.model.AccountSession
import com.nodeseek.app.domain.model.AccountSlotStatus
import com.nodeseek.app.domain.model.AccountSwitchResult
import com.nodeseek.app.domain.model.CookieHostScope
import com.nodeseek.app.domain.model.FeedSort
import com.nodeseek.app.domain.model.StoredCookieRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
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
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class CoreIsolationSingleFlightAndCheckInTest {

    private lateinit var tempDir: File
    private lateinit var ioScope: CoroutineScope
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("core_isolation_sf_checkin_test").toFile()
        ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        ioScope.cancel()
        tempDir.deleteRecursively()
    }

    private fun buildClientAndSession(
        cookieBridge: WebViewCookieBridge = WebViewCookieBridge(forceInMemory = true),
        csrfTokenStore: CsrfTokenStore = CsrfTokenStore(),
    ): Triple<WebViewCookieBridge, SessionRepositoryImpl, NodeSeekApiClient> {
        val baseUrl = server.url("/")
        lateinit var apiClient: NodeSeekApiClient
        val sessionRepo = SessionRepositoryImpl(
            apiClientProvider = { apiClient },
            cookieBridge = cookieBridge,
        )
        val okHttp = NodeSeekApiClient.createDefaultHttpClient(
            cookieBridge = cookieBridge,
            userAgentProvider = UserAgentProvider("AnodeCoreTest/1.0"),
            csrfTokenStore = csrfTokenStore,
            additionalTargetHost = baseUrl.host,
        )
        apiClient = NodeSeekApiClient(
            httpClient = okHttp,
            baseOrigin = baseUrl,
            rssUrl = server.url("/rss.xml"),
            nodeImageOrigin = baseUrl,
            sessionGenerationProvider = sessionRepo::currentSessionGeneration,
            onConfigObservedWithGeneration = sessionRepo::onConfigPayloadObserved,
        )
        return Triple(cookieBridge, sessionRepo, apiClient)
    }

    private fun htmlWithUserConfig(uid: Long, username: String, extraPostJson: String? = null): String {
        val postSection = if (extraPostJson != null) ""","postData":$extraPostJson""" else ""
        val raw = """
            {
              "user":{"member_id":$uid,"member_name":"$username","coin":500},
              "allCategory":[{"key":"tech","cn_text":"技术"}]
              $postSection
            }
        """.trimIndent()
        val b64 = Base64.getEncoder().encodeToString(raw.toByteArray(Charsets.UTF_8))
        return """<html><body><div id="nsk-body"><ul class="post-list"><li class="post-list-item"><div class="post-title"><a href="/post-700-1">Test Post</a></div><div class="post-info"><a href="/space/10">Author</a><span class="info-views">12</span><span class="info-comments">3</span></div></li></ul></div><script id="temp-script" type="application/json">$b64</script></body></html>"""
    }

    @Test
    fun `RadarPreferencesStore preserves per-UID watermarks across A-B-A switches and caps history at 8 accounts`() =
        runBlocking {
            val dataStore = PreferenceDataStoreFactory.create(
                scope = ioScope,
                produceFile = { File(tempDir, "radar_per_uid.preferences_pb") },
            )
            val store = RadarPreferencesStore(dataStore)

            // Account 101 writes watermarks
            store.updateWatermarks {
                it.switchToAccount(101L).copy(
                    lastNotifiedReplyId = 500L,
                    lastNotifiedMentionId = 400L,
                    dmInitialized = true,
                    lastNotifiedDmMap = mapOf(888L to 9001L),
                )
            }

            // Simulate legacy caller (e.g. PulseRadarMonitor) resetting top-level fields on switch to Account 202
            store.updateWatermarks {
                it.copy(
                    inboxAccountUid = 202L,
                    lastNotifiedReplyId = -1L,
                    lastNotifiedMentionId = -1L,
                    dmInitialized = false,
                    lastNotifiedDmMap = emptyMap(),
                )
            }
            store.updateWatermarks {
                it.copy(
                    inboxAccountUid = 202L,
                    lastNotifiedReplyId = 120L,
                    dmInitialized = true,
                    lastNotifiedDmMap = mapOf(777L to 3001L),
                )
            }

            // Switch back to Account 101 via legacy reset -> MUST automatically restore 101's saved watermarks!
            val backTo101 = store.updateWatermarks {
                it.copy(
                    inboxAccountUid = 101L,
                    lastNotifiedReplyId = -1L,
                    lastNotifiedMentionId = -1L,
                    dmInitialized = false,
                    lastNotifiedDmMap = emptyMap(),
                )
            }
            assertEquals(101L, backTo101.inboxAccountUid)
            assertEquals(500L, backTo101.lastNotifiedReplyId)
            assertEquals(400L, backTo101.lastNotifiedMentionId)
            assertTrue(backTo101.dmInitialized)
            assertEquals(mapOf(888L to 9001L), backTo101.lastNotifiedDmMap)
            assertEquals(120L, backTo101.inboxSnapshotForUid(202L)?.lastNotifiedReplyId)

            // Rotate through 10 distinct accounts -> perUid map stays bounded at MAX_PER_UID_ACCOUNTS (8)
            for (uid in 1001L..1010L) {
                store.updateWatermarks {
                    it.switchToAccount(uid).copy(lastNotifiedReplyId = uid)
                }
            }
            val finalState = store.getWatermarks()
            assertEquals(1010L, finalState.inboxAccountUid)
            assertEquals(RadarWatermarks.MAX_PER_UID_ACCOUNTS, finalState.perUid.size)
            assertTrue(1010L in finalState.perUid)
            assertFalse("Oldest evicted account must not remain beyond 8-account cap", 101L in finalState.perUid)
        }

    @Test
    fun `in-flight pre-switch OkHttp Set-Cookie and CSRF response headers do not pollute switched account`() =
        runBlocking {
            val slowEntered = CountDownLatch(1)
            val releaseSlow = CountDownLatch(1)
            val activeCookieExpected = AtomicReference("bob_session_valid")

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.startsWith("/categories/tech") -> {
                            slowEntered.countDown()
                            releaseSlow.await(5, TimeUnit.SECONDS)
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Set-Cookie", "session=stale_alice_cookie_overwrite; Path=/")
                                .addHeader("x-security-token", "stale.alice_sec")
                                .addHeader("x-csrf-token", "stale_alice_csrf")
                                .setBody(htmlWithUserConfig(101L, "Alice"))
                        }
                        path == "/" -> {
                            MockResponse()
                                .setResponseCode(200)
                                .setBody(htmlWithUserConfig(202L, "Bob"))
                        }
                        else -> MockResponse().setResponseCode(200).setBody("""{"success":true}""")
                    }
                }
            }

            val csrfStore = CsrfTokenStore()
            val (cookieBridge, sessionRepo, apiClient) = buildClientAndSession(csrfTokenStore = csrfStore)
            val baseUrl = server.url("/")
            val futureExp = System.currentTimeMillis() + 3_600_000L

            // Seed Alice active cookies on both server host and www.nodeseek.com
            val aliceCookie = Cookie.Builder()
                .name("session")
                .value("alice_session_initial")
                .domain(baseUrl.host)
                .path("/")
                .expiresAt(futureExp)
                .build()
            cookieBridge.saveFromResponse(baseUrl, listOf(aliceCookie))
            cookieBridge.restoreAccountCookies(
                listOf(StoredCookieRecord("session", "alice_session_initial", CookieHostScope.SHARED_DOT_DOMAIN)),
            )
            sessionRepo.applyOptimisticSwitchedSession(AccountSession(uid = 101L, username = "Alice"))

            // Start slow request under Alice
            val aliceReq = async(Dispatchers.IO) {
                apiClient.fetchFeedPage(categorySlug = "tech", page = 1)
            }
            assertTrue(slowEntered.await(5, TimeUnit.SECONDS))

            // Switch to Bob: clear session cookies, clear CSRF store, restore Bob's cookies
            csrfStore.clear()
            cookieBridge.clearSessionCookies(includeClearance = false)
            cookieBridge.saveFromResponse(
                baseUrl,
                listOf(
                    Cookie.Builder()
                        .name("session")
                        .value(activeCookieExpected.get())
                        .domain(baseUrl.host)
                        .path("/")
                        .expiresAt(futureExp)
                        .build(),
                ),
            )
            cookieBridge.restoreAccountCookies(
                listOf(StoredCookieRecord("session", activeCookieExpected.get(), CookieHostScope.SHARED_DOT_DOMAIN)),
            )
            sessionRepo.applyOptimisticSwitchedSession(AccountSession(uid = 202L, username = "Bob"))

            // Release Alice's slow response containing stale Set-Cookie & CSRF headers
            releaseSlow.countDown()
            aliceReq.await()

            val liveServerCookies = cookieBridge.loadForRequest(baseUrl).associate { it.name to it.value }
            assertEquals(
                "Stale pre-switch Set-Cookie from Alice must NOT overwrite Bob's cookie",
                "bob_session_valid",
                liveServerCookies["session"],
            )
            assertNull("Stale x-security-token from Alice must NOT be written into CsrfTokenStore", csrfStore.securityToken)
            assertNull("Stale x-csrf-token from Alice must NOT be written into CsrfTokenStore", csrfStore.csrfToken)

            // SameOriginActionRunner parseBridgeResponseForTest also respects generation guard
            WebViewSameOriginActionRunner.parseBridgeResponseForTest(
                rawJson = """{"ok":true,"status":200,"csrfToken":"stale_wv_csrf","securityToken":"stale.wv_sec","body":"{}"}""",
                requestUrl = "https://www.nodeseek.com/api/test",
                csrfTokenStore = csrfStore,
                canWriteTokens = { false },
            )
            assertNull(csrfStore.csrfToken)
            assertNull(csrfStore.securityToken)
        }

    @Test
    fun `ForumRepositoryImpl and BookmarkAndHistoryRepositoryImpl verify sessionGeneration before Room bookmark writes`() =
        runBlocking {
            val detailEntered = CountDownLatch(1)
            val detailRelease = CountDownLatch(1)
            val collectionEntered = CountDownLatch(1)
            val collectionRelease = CountDownLatch(1)

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.startsWith("/post-901-1") -> {
                            detailEntered.countDown()
                            detailRelease.await(5, TimeUnit.SECONDS)
                            val postJson = """
                                {
                                  "postId":901,"postPage":1,"postPageCount":1,"title":"Alice Bookmarked Post",
                                  "category":"tech","categoryWord":"技术","views":10,"collected":1,
                                  "op":{"uid":10,"name":"Author"},
                                  "comments":[{"commentId":1,"floorIndex":0,"poster":{"uid":10,"name":"Author"},"markdown":"body"}]
                                }
                            """.trimIndent()
                            MockResponse().setResponseCode(200).setBody(htmlWithUserConfig(101L, "Alice", postJson))
                        }
                        path.startsWith("/api/statistics/list-collection") -> {
                            collectionEntered.countDown()
                            collectionRelease.await(5, TimeUnit.SECONDS)
                            MockResponse().setResponseCode(200)
                                .setBody("""{"success":true,"collections":[{"postId":902,"title":"Alice Server Bookmark","rank":0}]}""")
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }

            val (_, sessionRepo, apiClient) = buildClientAndSession()
            val bookmarkDao = FakeBookmarkDao()
            val readHistoryDao = FakeReadHistoryDao()
            val bookmarkRepo = BookmarkAndHistoryRepositoryImpl(
                apiClientProvider = { apiClient },
                sessionRepository = sessionRepo,
                bookmarkDao = bookmarkDao,
                readHistoryDao = readHistoryDao,
            )
            val forumRepo = ForumRepositoryImpl(
                apiClientProvider = { apiClient },
                sessionRepository = sessionRepo,
                settingsRepository = FakeSettingsRepository(),
                categoryDao = FakeCategoryDao(),
                readHistoryDao = readHistoryDao,
                bookmarkDao = bookmarkDao,
                bookmarkAndHistoryRepository = bookmarkRepo,
                backgroundScope = ioScope,
            )

            sessionRepo.applyOptimisticSwitchedSession(AccountSession(uid = 101L, username = "Alice"))
            val detailJob = async(Dispatchers.IO) { forumRepo.getTopicDetail(901L, page = 1) }
            val collectionJob = async(Dispatchers.IO) { bookmarkRepo.getServerBookmarks(page = 1) }
            assertTrue(detailEntered.await(5, TimeUnit.SECONDS))
            assertTrue(collectionEntered.await(5, TimeUnit.SECONDS))

            // Switch to Bob mid-flight
            sessionRepo.applyOptimisticSwitchedSession(AccountSession(uid = 202L, username = "Bob"))
            detailRelease.countDown()
            collectionRelease.countDown()

            detailJob.await()
            val collectionRes = collectionJob.await()
            assertTrue("Stale server bookmarks sync must fail cleanly on account switch", collectionRes.isFailure)
            assertTrue(
                "Neither Alice nor Bob Room bookmarks should receive stale mid-switch writes",
                bookmarkDao.getAllBookmarks().isEmpty(),
            )
        }

    @Test
    fun `single-flight cancellation isolation prevents cancelling caller A from aborting caller B`() =
        runBlocking {
            val catCalls = AtomicInteger(0)
            val catEntered = CountDownLatch(1)
            val catRelease = CountDownLatch(1)

            val feedCalls = AtomicInteger(0)
            val feedEntered = CountDownLatch(1)
            val feedRelease = CountDownLatch(1)

            val checkInCalls = AtomicInteger(0)
            val checkInEntered = CountDownLatch(1)
            val checkInRelease = CountDownLatch(1)

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.startsWith("/api/content/list-categories") -> {
                            catCalls.incrementAndGet()
                            catEntered.countDown()
                            catRelease.await(5, TimeUnit.SECONDS)
                            MockResponse().setResponseCode(200)
                                .setBody("""{"success":true,"data":[{"key":"tech","cn_text":"技术"}]}""")
                        }
                        path.startsWith("/categories/tech") -> {
                            feedCalls.incrementAndGet()
                            feedEntered.countDown()
                            feedRelease.await(5, TimeUnit.SECONDS)
                            MockResponse().setResponseCode(200).setBody(htmlWithUserConfig(101L, "Alice"))
                        }
                        path.startsWith("/api/attendance/board") -> {
                            checkInCalls.incrementAndGet()
                            checkInEntered.countDown()
                            checkInRelease.await(5, TimeUnit.SECONDS)
                            MockResponse().setResponseCode(200)
                                .setBody("""{"success":true,"total":1,"order":1,"record":{"member_id":101,"gain":5},"list":[{"member_id":101,"member_name":"Alice","gain":5}]}""")
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }

            val (_, sessionRepo, apiClient) = buildClientAndSession()
            sessionRepo.applyOptimisticSwitchedSession(AccountSession(uid = 101L, username = "Alice"))

            val forumRepo = ForumRepositoryImpl(
                apiClientProvider = { apiClient },
                sessionRepository = sessionRepo,
                settingsRepository = FakeSettingsRepository(),
                categoryDao = FakeCategoryDao(),
                readHistoryDao = FakeReadHistoryDao(),
                bookmarkDao = FakeBookmarkDao(),
                backgroundScope = ioScope,
            )
            val checkInRepo = CheckInRepositoryImpl(
                apiClientProvider = { apiClient },
                sessionRepository = sessionRepo,
                backgroundScope = ioScope,
            )

            // 1. refreshCategories single-flight
            val catCallerA = async(Dispatchers.IO) { forumRepo.refreshCategories(force = true) }
            assertTrue(catEntered.await(5, TimeUnit.SECONDS))
            val catCallerB = async(Dispatchers.IO) { forumRepo.refreshCategories(force = true) }
            delay(50L)
            catCallerA.cancel()
            catRelease.countDown()
            val catResultB = catCallerB.await()
            assertTrue("Caller B must succeed after Caller A cancelled: $catResultB", catResultB.isSuccess)
            assertEquals(1, catCalls.get())

            // 2. singleFlightFeed
            val feedCallerA = async(Dispatchers.IO) {
                forumRepo.getFeed(categorySlug = "tech", sort = FeedSort.LATEST_REPLY, page = 1, forceRefresh = true)
            }
            assertTrue(feedEntered.await(5, TimeUnit.SECONDS))
            val feedCallerB = async(Dispatchers.IO) {
                forumRepo.getFeed(categorySlug = "tech", sort = FeedSort.LATEST_REPLY, page = 1, forceRefresh = true)
            }
            delay(50L)
            feedCallerA.cancel()
            feedRelease.countDown()
            val feedResultB = feedCallerB.await()
            assertTrue("Feed Caller B must succeed after Caller A cancelled: $feedResultB", feedResultB.isSuccess)
            assertEquals(1, feedCalls.get())

            // 3. CheckInRepositoryImpl getCheckInBoard single-flight
            val checkInCallerA = async(Dispatchers.IO) { checkInRepo.getCheckInBoard(page = 1, forceRefresh = true) }
            assertTrue(checkInEntered.await(5, TimeUnit.SECONDS))
            val checkInCallerB = async(Dispatchers.IO) { checkInRepo.getCheckInBoard(page = 1, forceRefresh = true) }
            delay(50L)
            checkInCallerA.cancel()
            checkInRelease.countDown()
            val checkInResultB = checkInCallerB.await()
            assertTrue("CheckIn Caller B must succeed after Caller A cancelled: $checkInResultB", checkInResultB.isSuccess)
            assertTrue(checkInResultB.getOrThrow().hasCheckedInToday)
            assertEquals(1, checkInCalls.get())
        }

    @Test
    fun `CheckInStatusStore persists today check-in for cold-start widgets and rolls over cleanly at Beijing midnight`() =
        runBlocking {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.startsWith("/api/attendance") && request.method == "POST" ->
                            MockResponse().setResponseCode(200)
                                .setBody("""{"success":true,"gain":5,"current":505,"message":"签到成功"}""")
                        path.startsWith("/api/attendance/board") ->
                            MockResponse().setResponseCode(200)
                                .setBody("""{"success":true,"total":50,"order":12,"record":{"member_id":101,"gain":5,"created_at":"2026-11-26T08:00:00+08:00"},"list":[{"member_id":101,"member_name":"Alice","gain":5}]}""")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }

            val day1Instant = Instant.parse("2026-11-26T00:05:00Z") // 08:05 Beijing on 2026-11-26
            val clockMs = AtomicLong(day1Instant.toEpochMilli())
            val sharedStore = InMemoryCheckInStatusStore()
            val (_, sessionRepo, apiClient) = buildClientAndSession()
            sessionRepo.applyOptimisticSwitchedSession(AccountSession(uid = 101L, username = "Alice", drumsticks = 500))

            // Process 1: User completes check-in on 2026-11-26
            val repoProcess1 = CheckInRepositoryImpl(
                apiClientProvider = { apiClient },
                sessionRepository = sessionRepo,
                clockMillis = { clockMs.get() },
                statusStore = sharedStore,
                backgroundScope = ioScope,
            )
            val checkedIn = repoProcess1.checkIn(randomReward = false).getOrThrow()
            assertTrue(checkedIn.hasCheckedInToday)
            assertEquals(5, checkedIn.todayGain)
            assertEquals(12, checkedIn.todayOrder)

            // Process 2 (cold start): brand new CheckInRepositoryImpl with EMPTY in-memory state!
            val repoProcess2 = CheckInRepositoryImpl(
                apiClientProvider = { apiClient },
                sessionRepository = sessionRepo,
                clockMillis = { clockMs.get() },
                statusStore = sharedStore,
                backgroundScope = ioScope,
            )
            assertNull("Cold-start RAM StateFlow begins null", repoProcess2.checkInStatus.value)

            val todayRef = AtomicReference(LocalDate.of(2026, 11, 26))
            val widgetRepo = buildWidgetRepo(
                sessionRepo = sessionRepo,
                checkInRepo = repoProcess2,
                todayProvider = { todayRef.get() },
            )

            // Cold-start widget immediately shows today's persisted check-in!
            val pulseDay1 = widgetRepo.loadDailyPulseSnapshot()
            assertTrue("Cold-start widget must show checked-in on same Beijing date", pulseDay1.hasCheckedInToday)
            assertEquals(5, pulseDay1.todayGain)
            assertEquals(12, pulseDay1.todayOrder)

            // Cross Beijing midnight -> 2026-11-27 00:01 Beijing -> widget MUST reset to pending immediately!
            todayRef.set(LocalDate.of(2026, 11, 27))
            val pulseDay2 = widgetRepo.loadDailyPulseSnapshot()
            assertFalse("Widget must NOT stay stuck on yesterday's checked-in state after Beijing midnight", pulseDay2.hasCheckedInToday)
            assertNull(pulseDay2.todayGain)
            assertNull(sharedStore.readForUid(101L))
        }

    private fun buildWidgetRepo(
        sessionRepo: SessionRepositoryImpl,
        checkInRepo: CheckInRepositoryImpl,
        todayProvider: () -> LocalDate,
    ): WidgetSnapshotRepositoryImpl {
        val radarDs = PreferenceDataStoreFactory.create(
            scope = ioScope,
            produceFile = { File(tempDir, "widget_radar_${System.nanoTime()}.preferences_pb") },
        )
        val radarRepo = RadarRepositoryImpl(
            radarDao = FakeRadarDao(),
            preferencesStore = RadarPreferencesStore(radarDs),
        )
        val settingsRepo = FakeSettingsRepository()
        val seekMailRepo = SeekMailRepositoryImpl(
            apiClient = SeekMailApiClient(baseHttpClient = OkHttpClient()),
            settingsRepository = settingsRepo,
            diskCache = SeekMailDiskCache(File(tempDir, "widget_mail"), ioScope),
            externalScope = ioScope,
        )
        val emptyFleet = object : FleetRepository {
            override val isPersistedStateLoadedFlow: StateFlow<Boolean> = MutableStateFlow(true).asStateFlow()
            override val panelsFlow: StateFlow<List<ProbePanelConfig>> = MutableStateFlow(emptyList<ProbePanelConfig>()).asStateFlow()
            override val snapshotsFlow: StateFlow<List<ProbeServerSnapshot>> = MutableStateFlow(emptyList<ProbeServerSnapshot>()).asStateFlow()
            override val assetsFlow: StateFlow<List<VpsAssetRecord>> = MutableStateFlow(emptyList<VpsAssetRecord>()).asStateFlow()
            override val monitorSettingsFlow: StateFlow<FleetMonitorSettings> = MutableStateFlow(FleetMonitorSettings()).asStateFlow()
            override val lastSyncEpochMillisFlow: StateFlow<Long> = MutableStateFlow(0L).asStateFlow()
            override val isRefreshingFlow: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
            override val panelErrorsFlow: StateFlow<Map<String, String>> = MutableStateFlow(emptyMap<String, String>()).asStateFlow()
            override suspend fun loadPersistedState() = Unit
            override suspend fun upsertPanel(config: ProbePanelConfig) = config
            override suspend fun deletePanel(panelId: String) = Unit
            override suspend fun testPanelConnection(config: ProbePanelConfig) = ProbeConnectivityResult(true)
            override suspend fun refreshAllPanels() = FleetRefreshSummary(0, 0, emptyMap(), emptyList(), 0L)
            override suspend fun refreshPanel(panelId: String) = Result.success(emptyList<ProbeServerSnapshot>())
            override suspend fun upsertAsset(asset: VpsAssetRecord) = asset
            override suspend fun deleteAsset(assetId: String) = Unit
            override suspend fun linkAssetToProbe(assetId: String, probeKey: String?) = Unit
            override suspend fun updateMonitorSettings(settings: FleetMonitorSettings) = Unit
            override suspend fun evaluateAlerts(
                today: LocalDate,
                nowEpochMillis: Long,
                fxRatesState: com.nodeseek.app.data.valuation.FxRatesState?,
                checkedPanels: Int?,
                failedPanels: Int,
            ) = FleetMonitorCheckReport()
        }
        return WidgetSnapshotRepositoryImpl(
            fleetRepository = emptyFleet,
            sessionRepository = sessionRepo,
            checkInRepository = checkInRepo,
            settingsRepository = settingsRepo,
            radarRepository = radarRepo,
            seekMailRepository = seekMailRepo,
            todayProvider = todayProvider,
        )
    }
}
