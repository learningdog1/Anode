package com.nodeseek.app.data.alerts

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import com.nodeseek.app.data.activity.ActivityMonitorControllerImpl
import com.nodeseek.app.data.activity.ActivityPreferencesStore
import com.nodeseek.app.data.fleet.FleetAlertSink
import com.nodeseek.app.data.fleet.FleetMonitorRunner
import com.nodeseek.app.data.fleet.FleetMonitorWorker
import com.nodeseek.app.data.fleet.FleetRepositoryImpl
import com.nodeseek.app.data.fleet.ProbePanelClient
import com.nodeseek.app.data.fleet.SoftwareAesGcmTokenCipher
import com.nodeseek.app.data.local.KeywordWatchRuleEntity
import com.nodeseek.app.data.local.RadarPreferencesStore
import com.nodeseek.app.data.local.TrackedTopicEntity
import com.nodeseek.app.data.network.NodeSeekApiClient
import com.nodeseek.app.data.network.UserAgentProvider
import com.nodeseek.app.data.network.WebViewCookieBridge
import com.nodeseek.app.data.overseas.OverseasPromoMonitorControllerImpl
import com.nodeseek.app.data.overseas.OverseasPromoPreferencesStore
import com.nodeseek.app.data.radar.FakeRadarDao
import com.nodeseek.app.data.radar.PulseRadarMonitor
import com.nodeseek.app.data.repository.FakeSettingsRepository
import com.nodeseek.app.data.repository.InboxRepositoryImpl
import com.nodeseek.app.data.repository.RadarRepositoryImpl
import com.nodeseek.app.data.repository.SessionRepositoryImpl
import com.nodeseek.app.data.restock.RestockMonitorControllerImpl
import com.nodeseek.app.data.restock.RestockNotificationHelper
import com.nodeseek.app.data.restock.RestockRepositoryImpl
import com.nodeseek.app.data.restock.StockPageAnalyzer
import com.nodeseek.app.di.buildSshBenchmarkCompletedEvent
import com.nodeseek.app.di.forwardSshBenchmarkCompletedSafely
import com.nodeseek.app.domain.activity.ActivityFeedSnapshot
import com.nodeseek.app.domain.activity.ActivityKind
import com.nodeseek.app.domain.activity.ActivityPollOutcome
import com.nodeseek.app.domain.activity.ActivityRepository
import com.nodeseek.app.domain.activity.ActivityTimeStatus
import com.nodeseek.app.domain.activity.ForumWatchActivityDetail
import com.nodeseek.app.domain.activity.ForumWatchActivityItem
import com.nodeseek.app.domain.alerts.AlertForwarder
import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.alerts.ChannelDeliveryResult
import com.nodeseek.app.domain.alerts.ForwardableAlertEvent
import com.nodeseek.app.domain.fleet.FleetAssetType
import com.nodeseek.app.domain.fleet.FleetMonitorSettings
import com.nodeseek.app.domain.fleet.ProbePanelConfig
import com.nodeseek.app.domain.fleet.ProbePanelType
import com.nodeseek.app.domain.fleet.ProbeServerSnapshot
import com.nodeseek.app.domain.fleet.VpsAssetRecord
import com.nodeseek.app.domain.mail.DefaultSeekMailOtpWatcher
import com.nodeseek.app.domain.mail.OtpWatchNotificationSink
import com.nodeseek.app.domain.mail.OtpWatchState
import com.nodeseek.app.domain.mail.SeekMailAttachment
import com.nodeseek.app.domain.mail.SeekMailConnectionStatus
import com.nodeseek.app.domain.mail.SeekMailContact
import com.nodeseek.app.domain.mail.SeekMailDetail
import com.nodeseek.app.domain.mail.SeekMailPage
import com.nodeseek.app.domain.mail.SeekMailRateLimit
import com.nodeseek.app.domain.mail.SeekMailRepository
import com.nodeseek.app.domain.mail.SeekMailSummary
import com.nodeseek.app.domain.mail.SeekMailTag
import com.nodeseek.app.domain.mail.SeekMailUnreadPage
import com.nodeseek.app.domain.mail.SeekMailbox
import com.nodeseek.app.domain.overseas.OverseasDealOffer
import com.nodeseek.app.domain.overseas.OverseasIntelRepository
import com.nodeseek.app.domain.overseas.OverseasIntelSnapshot
import com.nodeseek.app.domain.overseas.OverseasOfferDetail
import com.nodeseek.app.domain.overseas.OverseasPromoPollOutcome
import com.nodeseek.app.domain.overseas.OverseasRepostContent
import com.nodeseek.app.domain.overseas.OverseasSyncStatus
import com.nodeseek.app.domain.radar.KeywordMatchMode
import com.nodeseek.app.domain.radar.LocalAlertRecord
import com.nodeseek.app.domain.restock.RestockEventRecord
import com.nodeseek.app.domain.restock.RestockStockStatus
import com.nodeseek.app.domain.restock.RestockWatchItem
import com.nodeseek.app.domain.ssh.SshExecutionRecord
import com.nodeseek.app.domain.ssh.SshRunStatus
import com.nodeseek.app.domain.valuation.BillingCyclePreset
import com.nodeseek.app.domain.valuation.ValuationCurrency
import com.nodeseek.app.notifications.PulseNotificationDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.math.BigDecimal
import java.nio.file.Files
import java.time.LocalDate
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalCoroutinesApi::class)
class AlertForwardingEmittersTest {

    private class RecordingAlertForwarder(
        initialConfig: AlertForwardingConfig = AlertForwardingConfig(enabled = true),
        var failureToThrow: Throwable? = null,
    ) : AlertForwarder {
        private val _configFlow = MutableStateFlow(initialConfig)
        override val configFlow: StateFlow<AlertForwardingConfig> = _configFlow.asStateFlow()
        val forwarded = mutableListOf<ForwardableAlertEvent>()

        override suspend fun updateConfig(transform: (AlertForwardingConfig) -> AlertForwardingConfig) {
            _configFlow.value = transform(_configFlow.value)
        }

        override suspend fun forward(event: ForwardableAlertEvent): List<ChannelDeliveryResult> {
            failureToThrow?.let { throw it }
            forwarded += event
            return listOf(ChannelDeliveryResult("test", success = true, httpStatus = 200))
        }

        override suspend fun sendTestAlert(): List<ChannelDeliveryResult> = emptyList()
    }

    private class NoOpFleetAlertSink : FleetAlertSink {
        override fun ensureChannels() = Unit
        override fun notifyServerOffline(panelName: String, server: ProbeServerSnapshot) = Unit
        override fun notifyServerRecovered(panelName: String, server: ProbeServerSnapshot) = Unit
        override fun notifyRenewalReminder(asset: VpsAssetRecord, daysRemaining: Long, renewalCny: BigDecimal) = Unit
    }

    private lateinit var tempDir: File
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("alert_emitters_test").toFile()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        FleetMonitorWorker.externalRepositoryFactory = null
        FleetMonitorWorker.externalAlertForwarderFactory = null
        server.shutdown()
        tempDir.deleteRecursively()
    }

    @Test
    fun `FleetMonitorRunner and FleetMonitorWorker forward offline, recovery, and traffic alerts`() = runTest {
        val nowMillis = 1_763_560_845_000L // 2025-11-19T14:00:45Z
        val isNodeOnline = AtomicBoolean(false)
        val gib = 1024L * 1024L * 1024L
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/api/v1/server") {
                    val lastActive = if (isNodeOnline.get()) "2025-11-19T14:00:40Z" else "2025-11-19T13:30:00Z"
                    return MockResponse().setResponseCode(200).setBody(
                        """{"success":true,"data":[{"id":5,"name":"SG-Edge","last_active":"$lastActive","host":{"mem_total":1024,"country_code":"SG"},"state":{"cpu":5.0,"mem_used":128,"uptime":100,"net_out_transfer":${90L * gib}}}]}""",
                    )
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val repo = FleetRepositoryImpl(
            storeFile = File(tempDir, "fleet_fwd.json"),
            tokenCipher = SoftwareAesGcmTokenCipher(SoftwareAesGcmTokenCipher.randomKey()),
            probeClient = ProbePanelClient(nowMillisProvider = { nowMillis }),
        )
        repo.upsertPanel(
            ProbePanelConfig(
                id = "p1",
                name = "MainPanel",
                baseUrl = server.url("/").toString(),
                panelType = ProbePanelType.NEZHA_V1,
                notifyOnOffline = true,
                notifyOnRecovery = true,
            ),
        )
        repo.upsertAsset(
            VpsAssetRecord(
                id = "asset-sg",
                nickname = "SG-Edge",
                providerName = "DMIT",
                specsSummary = "1C/1G",
                region = "SG",
                renewalAmount = "10.00",
                currency = ValuationCurrency.USD,
                cyclePreset = BillingCyclePreset.MONTHLY,
                expiryDateIso = "2026-12-30",
                linkedProbeKey = "p1:5",
                monthlyTrafficQuotaGb = 100.0,
                trafficResetDay = 1,
            ),
        )
        repo.updateMonitorSettings(
            FleetMonitorSettings(
                backgroundMonitorEnabled = true,
                notifyOnRecovery = true,
            ),
        )
        // Seed online baseline via initial refresh
        isNodeOnline.set(true)
        repo.refreshAllPanels()
        // Node goes offline with 90 GiB / 100 GiB (>= 80% traffic)
        isNodeOnline.set(false)

        val forwarder = RecordingAlertForwarder()
        val runner = FleetMonitorRunner(
            fleetRepository = repo,
            alertSink = NoOpFleetAlertSink(),
            todayProvider = { LocalDate.of(2025, 11, 19) },
            nowMillisProvider = { nowMillis },
            alertForwarder = forwarder,
        )
        runner.runOnce()

        assertTrue(forwarder.forwarded.any { it is ForwardableAlertEvent.ProbeOffline && it.serverName == "SG-Edge" })
        assertTrue(forwarder.forwarded.any { it is ForwardableAlertEvent.TrafficThreshold && it.serverName == "SG-Edge" })

        // Now server recovers -> FleetMonitorWorker resolves externalAlertForwarderFactory and forwards ProbeRecovered
        isNodeOnline.set(true)
        forwarder.forwarded.clear()
        FleetMonitorWorker.externalRepositoryFactory = { repo }
        FleetMonitorWorker.externalAlertForwarderFactory = { forwarder }

        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = tempDir
            override fun getNoBackupFilesDir(): File = tempDir
            override fun getSystemService(name: String): Any? = null
            override fun checkPermission(permission: String, pid: Int, uid: Int): Int =
                PackageManager.PERMISSION_DENIED
        }
        val worker = TestListenableWorkerBuilder<FleetMonitorWorker>(ctx)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters,
                ): ListenableWorker = FleetMonitorWorker(appContext, workerParameters)
            })
            .build()
        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        assertTrue(forwarder.forwarded.any { it is ForwardableAlertEvent.ProbeRecovered && it.serverName == "SG-Edge" })
    }

    @Test
    fun `RestockMonitorControllerImpl forwards RestockAvailable only on OUT_OF_STOCK to IN_STOCK transition`() = runTest {
        val url = server.url("/cart.php?a=add&pid=1").toString()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200)
                    .setBody("<html><body><h1>Cloud VPS</h1><button>Add to Cart</button><p>$12.00/yr</p></body></html>")
        }

        val repo = RestockRepositoryImpl(storeFile = File(tempDir, "restock_fwd.json"))
        repo.addOrUpdateWatch(
            RestockWatchItem(
                id = "w1",
                title = "LAX Flash",
                rawUrl = url,
                resolvedOrderUrl = url,
                stockStatus = RestockStockStatus.OUT_OF_STOCK,
                alertWaveArmed = true,
            ),
        )
        val forwarder = RecordingAlertForwarder()
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = tempDir
            override fun getNoBackupFilesDir(): File = tempDir
            override fun getSystemService(name: String): Any? = null
            override fun checkPermission(permission: String, pid: Int, uid: Int): Int =
                PackageManager.PERMISSION_DENIED
        }
        val helper = object : RestockNotificationHelper(ctx) {
            override fun ensureChannel() = Unit
            override fun hasPostNotificationsPermission(): Boolean = false
            override fun postRestockUrgentNotification(event: RestockEventRecord) = Unit
        }
        val controller = RestockMonitorControllerImpl(
            repository = repo,
            analyzer = StockPageAnalyzer(httpClient = OkHttpClient()),
            notificationHelper = helper,
            scope = this,
            alertForwarder = forwarder,
        )

        controller.runBackgroundPollPass()
        assertEquals(1, forwarder.forwarded.size)
        val ev = forwarder.forwarded.single() as ForwardableAlertEvent.RestockAvailable
        assertEquals("LAX Flash", ev.watchTitle)
        assertEquals(url, ev.resolvedOrderUrl)

        // Subsequent IN_STOCK poll is deduplicated and does not forward again
        controller.runBackgroundPollPass()
        assertEquals(1, forwarder.forwarded.size)
    }

    @Test
    fun `PulseRadarMonitor forwards RadarKeywordHit and RadarTrackedReply on newly inserted alerts`() = runTest {
        val baseUrl = server.url("/")
        val configB64 = Base64.getEncoder().encodeToString(
            """{"allCategory":[{"key":"trade","cn_text":"交易"}]}""".toByteArray(Charsets.UTF_8),
        )
        val threadConfigB64 = Base64.getEncoder().encodeToString(
            """
            {
              "allCategory":[{"key":"trade","cn_text":"交易"}],
              "postData":{
                "postId":601,
                "postPage":1,
                "postPageCount":1,
                "title":"Tracked Thread",
                "category":"trade",
                "categoryWord":"交易",
                "op":{"uid":10,"name":"OP"},
                "comments":[{"commentId":22,"floorIndex":2,"poster":{"uid":77,"name":"Buyer"},"markdown":"PM me"}]
              }
            }
            """.trimIndent().toByteArray(Charsets.UTF_8),
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.contains("sortBy=postTime") || path.startsWith("/rss.xml") -> MockResponse().setResponseCode(200).setBody(
                        """
                        <html><body>
                          <div id="nsk-body">
                            <div class="post-list-item">
                              <div class="post-title"><a href="/post-501-1">[出] DMIT LAX Pro</a></div>
                              <a class="post-category" href="/categories/trade">trade</a>
                              <span class="info-author"><a href="/space/10">Seller</a></span>
                              <span class="info-views"><span>88</span></span>
                              <span class="info-comments-count"><span>2</span></span>
                            </div>
                          </div>
                          <script id="temp-script" type="application/json">$configB64</script>
                        </body></html>
                        """.trimIndent(),
                    )
                    path.contains("sortBy=reply") -> MockResponse().setResponseCode(200).setBody(
                        """
                        <html><body>
                          <div id="nsk-body">
                            <div class="post-list-item">
                              <div class="post-title"><a href="/post-601-1">Tracked Thread</a></div>
                              <a class="post-category" href="/categories/trade">trade</a>
                              <span class="info-author"><a href="/space/10">OP</a></span>
                              <span class="info-views"><span>88</span></span>
                              <span class="info-comments-count"><span>2</span></span>
                            </div>
                          </div>
                          <script id="temp-script" type="application/json">$configB64</script>
                        </body></html>
                        """.trimIndent(),
                    )
                    path.startsWith("/post-601-") -> MockResponse().setResponseCode(200).setBody(
                        """
                        <html><body>
                          <div id="nsk-body"><div class="nsk-post"></div></div>
                          <script id="temp-script" type="application/json">$threadConfigB64</script>
                        </body></html>
                        """.trimIndent(),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val cookieBridge = WebViewCookieBridge(forceInMemory = true)
            lateinit var apiClient: NodeSeekApiClient
            val settingsRepo = FakeSettingsRepository()
            val sessionRepo = SessionRepositoryImpl(apiClientProvider = { apiClient }, cookieBridge = cookieBridge)
            val inboxRepo = InboxRepositoryImpl(apiClientProvider = { apiClient }, sessionRepository = sessionRepo)
            apiClient = NodeSeekApiClient(
                httpClient = NodeSeekApiClient.createDefaultHttpClient(
                    cookieBridge = cookieBridge,
                    userAgentProvider = UserAgentProvider("Test/1.0"),
                    additionalTargetHost = baseUrl.host,
                ),
                baseOrigin = baseUrl,
                rssUrl = server.url("/rss.xml"),
                nodeImageOrigin = baseUrl,
                onConfigObserved = sessionRepo::onConfigPayloadObserved,
            )

            val fakeDao = FakeRadarDao()
            fakeDao.insertKeywordRule(
                KeywordWatchRuleEntity(
                    keyword = "DMIT",
                    matchMode = KeywordMatchMode.CONTAINS.name,
                    categorySlug = "",
                    excludeWords = "",
                    isEnabled = true,
                    createdAtEpochMillis = 1L,
                ),
            )
            fakeDao.upsertTrackedTopic(
                TrackedTopicEntity(
                    topicId = 601L,
                    title = "Tracked Thread",
                    categorySlug = "trade",
                    categoryName = "交易",
                    authorName = "OP",
                    lastKnownFloor = 1,
                    lastKnownTotalPages = 1,
                    unreadNewReplies = 0,
                    isActive = true,
                    createdAtEpochMillis = 1L,
                    lastCheckedEpochMillis = 0L,
                    lastUpdatedEpochMillis = 1L,
                ),
            )

            val prefsStore = RadarPreferencesStore(
                PreferenceDataStoreFactory.create(
                    scope = dataStoreScope,
                    produceFile = { File(tempDir, "radar_fwd.preferences_pb") },
                ),
            )
            prefsStore.updateWatermarks { it.copy(lastSeenMaxTopicId = 400L) }
            val radarRepo = RadarRepositoryImpl(fakeDao, prefsStore)
            radarRepo.updatePollingSettings {
                it.copy(
                    isEnabled = true,
                    keywordAlertsEnabled = true,
                    replyTrackingEnabled = true,
                    inboxPushEnabled = false,
                )
            }
            val ctx = object : ContextWrapper(null) {
                override fun getApplicationContext(): Context = this
            }
            val dispatcher = object : PulseNotificationDispatcher(ctx) {
                override fun ensureChannels() = Unit
                override fun postKeywordHitNotification(record: LocalAlertRecord) = Unit
                override fun postTrackedReplyNotification(record: LocalAlertRecord, newReplyCount: Int) = Unit
            }
            val forwarder = RecordingAlertForwarder()
            val monitor = PulseRadarMonitor(
                appContext = ctx,
                scope = this,
                apiClient = apiClient,
                inboxRepository = inboxRepo,
                sessionRepository = sessionRepo,
                settingsRepository = settingsRepo,
                radarRepository = radarRepo,
                notificationDispatcher = dispatcher,
                watermarkStore = prefsStore,
                alertForwarder = forwarder,
            )

            monitor.runBackgroundPollPass()
            assertTrue(forwarder.forwarded.any { it is ForwardableAlertEvent.RadarKeywordHit && it.topicId == 501L })
            assertTrue(forwarder.forwarded.any { it is ForwardableAlertEvent.RadarTrackedReply && it.topicId == 601L && it.targetFloor == 2 })
        } finally {
            dataStoreScope.cancel()
        }
    }

    @Test
    fun `FleetMonitorRunner forwards AssetRenewalReminder for VPS and domain assets with dedup and error isolation`() = runTest {
        val nowMillis = 1_763_560_845_000L
        val today = LocalDate.of(2025, 11, 19)
        val repo = FleetRepositoryImpl(
            storeFile = File(tempDir, "fleet_renewal_fwd.json"),
            tokenCipher = SoftwareAesGcmTokenCipher(SoftwareAesGcmTokenCipher.randomKey()),
            probeClient = ProbePanelClient(nowMillisProvider = { nowMillis }),
        )
        repo.upsertAsset(
            VpsAssetRecord(
                id = "vps-due",
                nickname = "DMIT LAX",
                providerName = "DMIT",
                specsSummary = "1C/1G",
                region = "US",
                renewalAmount = "36.90",
                currency = ValuationCurrency.USD,
                cyclePreset = BillingCyclePreset.ANNUAL,
                expiryDateIso = "2025-11-24",
                remindDaysBeforeExpiry = 7,
            ),
        )
        repo.upsertAsset(
            VpsAssetRecord(
                id = "domain-due",
                nickname = "anode.dev",
                providerName = "",
                specsSummary = "Domain + TLS",
                region = "",
                renewalAmount = "12.00",
                currency = ValuationCurrency.USD,
                cyclePreset = BillingCyclePreset.ANNUAL,
                expiryDateIso = "2025-11-21",
                remindDaysBeforeExpiry = 7,
                assetType = FleetAssetType.DOMAIN_CERT,
                domainName = "anode.dev",
                registrarName = "Cloudflare",
            ),
        )

        val forwarder = RecordingAlertForwarder()
        val runner = FleetMonitorRunner(
            fleetRepository = repo,
            alertSink = NoOpFleetAlertSink(),
            todayProvider = { today },
            nowMillisProvider = { nowMillis },
            alertForwarder = forwarder,
        )

        runner.runOnce()
        val renewals = forwarder.forwarded.filterIsInstance<ForwardableAlertEvent.AssetRenewalReminder>()
        assertEquals(2, renewals.size)

        val vpsEvent = renewals.first { it.assetId == "vps-due" }
        assertEquals("DMIT LAX", vpsEvent.assetName)
        assertEquals("VPS", vpsEvent.assetKindLabel)
        assertEquals("DMIT", vpsEvent.providerName)
        assertEquals("2025-11-24", vpsEvent.expiryDateIso)
        assertEquals(5L, vpsEvent.daysRemaining)
        assertEquals("$36.90", vpsEvent.renewalAmountText)
        assertTrue(vpsEvent.renewalCnyText.contains("¥"))

        val domainEvent = renewals.first { it.assetId == "domain-due" }
        assertEquals("anode.dev", domainEvent.assetName)
        assertEquals("域名/证书", domainEvent.assetKindLabel)
        assertEquals("Cloudflare", domainEvent.providerName)
        assertEquals(2L, domainEvent.daysRemaining)

        // Second pass on same expiry cycle is deduplicated -> zero additional events
        runner.runOnce()
        assertEquals(2, forwarder.forwarded.size)

        // Error isolation: throwing forwarder does not abort runOnce
        repo.upsertAsset(
            VpsAssetRecord(
                id = "vps-err",
                nickname = "Err-Node",
                providerName = "RackNerd",
                specsSummary = "1C/1G",
                region = "US",
                renewalAmount = "10.00",
                currency = ValuationCurrency.CNY,
                cyclePreset = BillingCyclePreset.ANNUAL,
                expiryDateIso = "2025-11-20",
                remindDaysBeforeExpiry = 7,
            ),
        )
        forwarder.failureToThrow = IllegalStateException("Telegram unreachable")
        val errReport = runner.runOnce()
        assertEquals(1, errReport.renewalReminders.size)
    }

    @Test
    fun `PulseRadarMonitor forwards ForumReply ForumMention and DirectMessage without POST_NOTIFICATIONS and deduplicates`() = runTest {
        val baseUrl = server.url("/")
        val userConfigB64 = Base64.getEncoder().encodeToString(
            """{"user":{"member_id":101,"member_name":"Me","coin":100},"allCategory":[{"key":"trade","cn_text":"交易"}]}""".toByteArray(Charsets.UTF_8),
        )
        var step = 1
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/" -> MockResponse().setResponseCode(200).setBody(
                        """<html><body><div id="nsk-body"></div><script id="temp-script" type="application/json">$userConfigB64</script></body></html>""",
                    )
                    path == "/api/notification/reply-to-me/list" && step == 1 -> MockResponse().setResponseCode(200)
                        .setBody("""{"success":true,"data":[{"id":5,"viewed":0,"post_id":600,"title":"历史回帖","floor_id":2,"commenter_id":202,"commenter_name":"OldPeer","created_at":"2026-11-15T08:00:00Z"}]}""")
                    path == "/api/notification/at-me/list" && step == 1 -> MockResponse().setResponseCode(200)
                        .setBody("""{"success":true,"data":[{"id":7,"viewed":0,"post_id":601,"title":"历史提及","floor_id":4,"commenter_id":203,"commenter_name":"OldMention","created_at":"2026-11-15T08:00:00Z"}]}""")
                    path == "/api/notification/message/list" && step == 1 -> MockResponse().setResponseCode(200)
                        .setBody("""{"success":true,"msgArray":[{"id":30,"sender_id":888,"sender_name":"Bob","receiver_id":101,"receiver_name":"Me","content":"旧未读私信","is_markdown":0,"created_at":"2026-11-15T08:00:00Z","viewed":0}]}""")
                    path == "/api/notification/reply-to-me/list" && step == 2 -> MockResponse().setResponseCode(200)
                        .setBody("""{"success":true,"data":[{"id":6,"viewed":0,"post_id":700,"title":"双响主题","floor_id":8,"commenter_id":202,"commenter_name":"Alice","created_at":"2026-11-15T09:00:00Z"}]}""")
                    path == "/api/notification/at-me/list" && step == 2 -> MockResponse().setResponseCode(200)
                        .setBody(
                            """{"success":true,"data":[
                                {"id":8,"viewed":0,"post_id":700,"title":"双响主题","floor_id":8,"commenter_id":202,"commenter_name":"Alice","created_at":"2026-11-15T09:00:00Z"},
                                {"id":9,"viewed":0,"post_id":701,"title":"独立提及贴","floor_id":3,"commenter_id":204,"commenter_name":"Carol","created_at":"2026-11-15T09:05:00Z"}
                            ]}""",
                        )
                    path == "/api/notification/message/list" && step == 2 -> MockResponse().setResponseCode(200)
                        .setBody("""{"success":true,"msgArray":[{"id":55,"sender_id":888,"sender_name":"Bob","receiver_id":101,"receiver_name":"Me","content":"**你好** [链接](https://example.com)","is_markdown":1,"created_at":"2026-11-15T09:10:00Z","viewed":0}]}""")
                    else -> MockResponse().setResponseCode(200).setBody("""{"success":true,"data":[],"msgArray":[]}""")
                }
            }
        }

        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val cookieBridge = WebViewCookieBridge(forceInMemory = true)
            lateinit var apiClient: NodeSeekApiClient
            val settingsRepo = FakeSettingsRepository()
            val sessionRepo = SessionRepositoryImpl(apiClientProvider = { apiClient }, cookieBridge = cookieBridge)
            val prefsStore = RadarPreferencesStore(
                PreferenceDataStoreFactory.create(
                    scope = dataStoreScope,
                    produceFile = { File(tempDir, "radar_inbox_fwd.preferences_pb") },
                ),
            )
            val inboxRepo = InboxRepositoryImpl(
                apiClientProvider = { apiClient },
                sessionRepository = sessionRepo,
                watermarkStore = prefsStore,
            )
            apiClient = NodeSeekApiClient(
                httpClient = NodeSeekApiClient.createDefaultHttpClient(
                    cookieBridge = cookieBridge,
                    userAgentProvider = UserAgentProvider("Test/1.0"),
                    additionalTargetHost = baseUrl.host,
                ),
                baseOrigin = baseUrl,
                rssUrl = server.url("/rss.xml"),
                nodeImageOrigin = baseUrl,
                onConfigObserved = sessionRepo::onConfigPayloadObserved,
            )
            sessionRepo.refreshSession().getOrThrow()

            val radarRepo = RadarRepositoryImpl(FakeRadarDao(), prefsStore)
            radarRepo.updatePollingSettings {
                it.copy(
                    isEnabled = true,
                    keywordAlertsEnabled = false,
                    replyTrackingEnabled = false,
                    inboxPushEnabled = true,
                )
            }

            var localInteractionCount = 0
            var localDmCount = 0
            val ctx = object : ContextWrapper(null) {
                override fun getApplicationContext(): Context = this
            }
            val deniedPermissionDispatcher = object : PulseNotificationDispatcher(ctx) {
                override fun ensureChannels() = Unit
                override fun hasPostNotificationsPermission(): Boolean = false
                override fun postForumInteractionNotification(
                    itemId: Long,
                    isMention: Boolean,
                    senderName: String,
                    topicId: Long,
                    topicTitle: String,
                    floorNumber: Int,
                    excerpt: String,
                ) {
                    localInteractionCount++
                }
                override fun postDirectMessageNotification(
                    peerUid: Long,
                    peerName: String,
                    messageId: Long,
                    previewText: String,
                ) {
                    localDmCount++
                }
            }
            val forwarder = RecordingAlertForwarder()
            val monitor = PulseRadarMonitor(
                appContext = ctx,
                scope = this,
                apiClient = apiClient,
                inboxRepository = inboxRepo,
                sessionRepository = sessionRepo,
                settingsRepository = settingsRepo,
                radarRepository = radarRepo,
                notificationDispatcher = deniedPermissionDispatcher,
                watermarkStore = prefsStore,
                clockMillis = { 1_764_000_000_000L },
                alertForwarder = forwarder,
            )

            // Step 1: Initial baseline seeding -> zero events forwarded
            monitor.runBackgroundPollPass()
            assertTrue(forwarder.forwarded.isEmpty())

            // Step 2: New reply, deduped mention + separate mention, and unread DM forwarded even with POST_NOTIFICATIONS denied
            step = 2
            monitor.runBackgroundPollPass()
            assertEquals(0, localInteractionCount)
            assertEquals(0, localDmCount)
            assertEquals(3, forwarder.forwarded.size)

            val reply = forwarder.forwarded.filterIsInstance<ForwardableAlertEvent.ForumReply>().single()
            assertEquals(6L, reply.notificationId)
            assertEquals("Alice", reply.senderName)
            assertEquals(700L, reply.topicId)
            assertEquals(8, reply.floorNumber)
            assertEquals("https://www.nodeseek.com/post-700-1#8", reply.topicUrl)

            val mention = forwarder.forwarded.filterIsInstance<ForwardableAlertEvent.ForumMention>().single()
            assertEquals(9L, mention.notificationId)
            assertEquals("Carol", mention.senderName)
            assertEquals(701L, mention.topicId)
            assertEquals(3, mention.floorNumber)

            val dm = forwarder.forwarded.filterIsInstance<ForwardableAlertEvent.DirectMessageReceived>().single()
            assertEquals(888L, dm.peerUid)
            assertEquals("Bob", dm.peerName)
            assertEquals(55L, dm.messageId)
            assertEquals("你好 链接", dm.previewText)

            // Step 3: Polling again with same unread items produces zero duplicates
            monitor.runBackgroundPollPass()
            assertEquals(3, forwarder.forwarded.size)
        } finally {
            dataStoreScope.cancel()
        }
    }

    @Test
    fun `ActivityMonitorControllerImpl forwards CommunityActivityPublished after baseline without POST_NOTIFICATIONS`() = runTest {
        var nowMs = 1_764_100_000_000L
        val prefs = ActivityPreferencesStore(
            storeFile = File(tempDir, "activity_fwd_prefs.json"),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val historical = ForumWatchActivityItem(
            id = "hist-1",
            title = "历史抽奖活动",
            sourceUrl = "https://www.nodeseek.com/post-610001-1",
            organizer = "Admin",
            status = ActivityTimeStatus.ONGOING,
            kind = ActivityKind.LOTTERY,
            sourceId = "nodeseek",
            topicId = "610001",
            luckyUrl = "https://www.nodeseek.com/lucky?post=610001&time=${nowMs + 7_200_000L}&count=1",
        )
        var serverItems = listOf(historical)
        val fakeRepo = object : ActivityRepository {
            private val _snapshot = MutableStateFlow(ActivityFeedSnapshot())
            override val snapshot: StateFlow<ActivityFeedSnapshot> = _snapshot.asStateFlow()
            override suspend fun loadCachedActivities(): ActivityFeedSnapshot = _snapshot.value
            override suspend fun refreshActivities(force: Boolean): Result<ActivityFeedSnapshot> {
                val snap = ActivityFeedSnapshot(
                    activities = serverItems,
                    updatedAtEpochMillis = nowMs,
                    lastSyncedEpochMillis = nowMs,
                    loadedFromCache = false,
                )
                _snapshot.value = snap
                return Result.success(snap)
            }
            override suspend fun getActivityDetail(id: String, forceRefresh: Boolean): Result<ForumWatchActivityDetail> =
                Result.failure(NoSuchElementException(id))
        }
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }
        val deniedDispatcher = object : PulseNotificationDispatcher(ctx) {
            override fun ensureChannels() = Unit
            override fun hasPostNotificationsPermission(): Boolean = false
            override fun postCommunityActivityNotifications(activities: List<ForumWatchActivityItem>) = Unit
        }
        val forwarder = RecordingAlertForwarder()
        val controller = ActivityMonitorControllerImpl(
            repository = fakeRepo,
            preferencesStore = prefs,
            notificationDispatcher = deniedDispatcher,
            scope = backgroundScope,
            clockMillis = { nowMs },
            startupDelayMillis = 0L,
            alertForwarder = forwarder,
        )

        // Enable notifications -> first poll establishes baseline with ZERO forwarded items
        prefs.setNotificationsEnabled(enabled = true)
        val baseline = controller.runBackgroundPollPass() as ActivityPollOutcome.Completed
        assertTrue(baseline.baselineInitializedNow)
        assertTrue(forwarder.forwarded.isEmpty())

        // Second poll adds 1 active lottery, 1 non-lottery event, and 1 ended lottery
        nowMs += 180_000L
        val activeLottery = ForumWatchActivityItem(
            id = "new-lottery-2",
            title = "搬瓦工年付免单抽奖",
            sourceUrl = "https://www.nodeseek.com/post-620002-1",
            organizer = "HostOp",
            status = ActivityTimeStatus.ONGOING,
            kind = ActivityKind.LOTTERY,
            sourceId = "nodeseek",
            topicId = "620002",
            luckyUrl = "https://www.nodeseek.com/lucky?post=620002&time=${nowMs + 3_600_000L}&count=1",
            endsAtEpochMillis = nowMs + 3_600_000L,
        )
        val nonLotteryEvent = ForumWatchActivityItem(
            id = "new-event-3",
            title = "社区国庆征文福利活动",
            sourceUrl = "https://www.nodeseek.com/post-620003-1",
            organizer = "CommunityMod",
            status = ActivityTimeStatus.ONGOING,
            kind = ActivityKind.EVENT,
            sourceId = "nodeseek",
            topicId = "620003",
        )
        val endedLottery = ForumWatchActivityItem(
            id = "ended-lottery-4",
            title = "已开奖活动",
            sourceUrl = "https://www.nodeseek.com/post-620004-1",
            status = ActivityTimeStatus.ENDED,
            kind = ActivityKind.LOTTERY,
            sourceId = "nodeseek",
            topicId = "620004",
            luckyUrl = "https://lucky.nodeseek.com/?post=620004",
        )
        serverItems = listOf(activeLottery, nonLotteryEvent, endedLottery, historical)

        val second = controller.runBackgroundPollPass() as ActivityPollOutcome.Completed
        assertEquals(0, second.newActivitiesNotified) // local OS permission denied
        val events = forwarder.forwarded.filterIsInstance<ForwardableAlertEvent.CommunityActivityPublished>()
        assertEquals(2, events.size)

        assertEquals("new-lottery-2", events[0].activityId)
        assertEquals("抽奖", events[0].categoryLabel)
        assertEquals("进行中", events[0].statusLabel)
        assertEquals("HostOp", events[0].authorName)
        assertEquals("https://www.nodeseek.com/post-620002-1", events[0].topicUrl)

        assertEquals("new-event-3", events[1].activityId)
        assertEquals("社区活动", events[1].categoryLabel)
        assertEquals("", events[1].statusLabel)

        // Third poll deduplicates -> zero new events
        nowMs += 180_000L
        controller.runBackgroundPollPass()
        assertEquals(2, forwarder.forwarded.size)

        // Error isolation when alertForwarder throws
        nowMs += 180_000L
        forwarder.failureToThrow = RuntimeException("Network error")
        serverItems = listOf(
            nonLotteryEvent.copy(id = "new-event-5", sourceUrl = "https://www.nodeseek.com/post-620005-1", topicId = "620005"),
        ) + serverItems
        val fourth = controller.runBackgroundPollPass()
        assertTrue(fourth is ActivityPollOutcome.Completed)
    }

    @Test
    fun `OverseasPromoMonitorControllerImpl forwards OverseasPromoAvailable after baseline without POST_NOTIFICATIONS`() = runTest {
        var nowMs = 1_764_200_000_000L
        val prefs = OverseasPromoPreferencesStore(
            storeFile = File(tempDir, "overseas_fwd_prefs.json"),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val histOffer = OverseasDealOffer(
            id = "hist-100",
            title = "HostHatch NVMe Storage VPS $15/yr",
            summary = "2 vCPU / 2GB RAM / 1TB HDD",
            merchant = "HostHatch",
            sourceLink = "https://lowendtalk.com/discussion/100/hosthatch",
        )
        var serverOffers = listOf(histOffer)
        val fakeRepo = object : OverseasIntelRepository {
            private val _snapshot = MutableStateFlow(OverseasIntelSnapshot())
            override val snapshot: StateFlow<OverseasIntelSnapshot> = _snapshot.asStateFlow()
            override suspend fun loadFromCache(): List<OverseasDealOffer> = _snapshot.value.offers
            override suspend fun refresh(query: String): Result<List<OverseasDealOffer>> {
                _snapshot.value = OverseasIntelSnapshot(
                    offers = serverOffers,
                    syncStatus = OverseasSyncStatus(lastSyncedEpochMillis = nowMs, loadedFromCache = false),
                )
                return Result.success(serverOffers)
            }
            override suspend fun loadNextPage(query: String): Result<List<OverseasDealOffer>> = Result.success(serverOffers)
            override suspend fun getOfferDetail(offerId: String, forceRefresh: Boolean): Result<OverseasOfferDetail> =
                Result.failure(UnsupportedOperationException())
            override suspend fun getRepostContent(offerId: String, forceRefresh: Boolean): Result<OverseasRepostContent> =
                Result.failure(UnsupportedOperationException())
        }
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }
        val deniedDispatcher = object : PulseNotificationDispatcher(ctx) {
            override fun ensureChannels() = Unit
            override fun hasPostNotificationsPermission(): Boolean = false
            override fun postOverseasPromoNotifications(offers: List<OverseasDealOffer>) = Unit
        }
        val forwarder = RecordingAlertForwarder()
        val controller = OverseasPromoMonitorControllerImpl(
            repository = fakeRepo,
            preferencesStore = prefs,
            notificationDispatcher = deniedDispatcher,
            scope = backgroundScope,
            clockMillis = { nowMs },
            startupDelayMillis = 0L,
            alertForwarder = forwarder,
        )

        // First poll seeds baseline -> zero forwarded events
        val baseline = controller.runBackgroundPollPass() as OverseasPromoPollOutcome.Completed
        assertTrue(baseline.baselineInitializedNow)
        assertTrue(forwarder.forwarded.isEmpty())

        // Second poll discovers 1 new promo + 1 generic buzz spam
        nowMs += 120_000L
        val freshOffer = OverseasDealOffer(
            id = "fresh-201",
            title = "RackNerd Black Friday 2GB KVM VPS $10.98/yr",
            summary = "Telegram 通知：2 vCPU / 2GB RAM / 30GB NVMe @ LA",
            merchant = "RackNerd",
            sourceLink = "https://lowendtalk.com/discussion/201/racknerd",
        )
        val buzzSpam = OverseasDealOffer(
            id = "spam-999",
            title = "99.9% Uptime High powered cloud servers 50+ locations world wide",
            summary = "",
            merchant = "SpamHost",
            sourceLink = "https://lowendtalk.com/discussion/999/spam",
        )
        serverOffers = listOf(freshOffer, buzzSpam, histOffer)

        val second = controller.runBackgroundPollPass() as OverseasPromoPollOutcome.Completed
        assertEquals(0, second.newOffersNotified) // local OS permission denied
        val promo = forwarder.forwarded.filterIsInstance<ForwardableAlertEvent.OverseasPromoAvailable>().single()
        assertEquals("fresh-201", promo.offerId)
        assertEquals("RackNerd", promo.providerName)
        assertEquals("$10.98/yr", promo.priceSummary)
        assertFalse(promo.specsSummary.contains("telegram", ignoreCase = true))
        assertTrue(promo.specsSummary.contains("2 vCPU / 2GB RAM"))
        assertEquals("https://lowendtalk.com/discussion/201/racknerd", promo.sourceUrl)

        // Third poll deduplicates -> zero duplicates
        nowMs += 120_000L
        controller.runBackgroundPollPass()
        assertEquals(1, forwarder.forwarded.size)

        // Error isolation when alertForwarder throws
        nowMs += 120_000L
        forwarder.failureToThrow = RuntimeException("Timeout")
        serverOffers = listOf(
            freshOffer.copy(id = "fresh-202", title = "GreenCloud Tokyo EPYC VPS $25/yr"),
        ) + serverOffers
        val fourth = controller.runBackgroundPollPass()
        assertTrue(fourth is OverseasPromoPollOutcome.Completed)
    }

    @Test
    fun `DefaultSeekMailOtpWatcher forwards SeekMailOtpFound and isolates forwarding errors`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val settings = FakeSettingsRepository().apply {
            setSeekMailApiKey("sk_live_test_key_123456")
        }
        val oldMail = SeekMailSummary(
            id = 100L,
            mailboxId = 10L,
            fromAddress = "old@example.com",
            fromName = "Old",
            toAddress = "otp@seek.li",
            subject = "Old OTP 111222",
            snippet = "111222",
            verificationCode = "111222",
            receivedAt = "2026-11-26T06:00:00Z",
        )
        val newOtpMail = SeekMailSummary(
            id = 102L,
            mailboxId = 10L,
            fromAddress = "noreply@github.com",
            fromName = "GitHub",
            toAddress = "otp@seek.li",
            subject = "GitHub Login Code",
            snippet = "Your verification code is 839201",
            verificationCode = "839201",
            receivedAt = "2026-11-26T06:01:00Z",
        )

        var pollIndex = 0
        val repo = object : SeekMailRepository {
            override val locallyReadMailIds: StateFlow<Set<Long>> = MutableStateFlow(emptySet<Long>()).asStateFlow()
            override val latestRateLimit: StateFlow<SeekMailRateLimit?> = MutableStateFlow<SeekMailRateLimit?>(null).asStateFlow()
            override suspend fun verifyApiKey(candidateKey: String?): Result<SeekMailConnectionStatus> =
                Result.failure(UnsupportedOperationException())
            override suspend fun getMailboxes(forceRefresh: Boolean): Result<List<SeekMailbox>> = Result.success(emptyList())
            override suspend fun checkMailboxAvailable(address: String): Result<Boolean> = Result.success(true)
            override suspend fun createMailbox(address: String): Result<SeekMailbox> = Result.failure(UnsupportedOperationException())
            override suspend fun getMails(
                mailboxId: Long?,
                search: String?,
                tagId: Long?,
                limit: Int,
                offset: Int,
                forceRefresh: Boolean,
            ): Result<SeekMailPage> {
                val idx = pollIndex++
                return if (idx == 0) {
                    Result.success(SeekMailPage(listOf(oldMail), 20, 0, 1, false))
                } else {
                    Result.success(SeekMailPage(listOf(newOtpMail, oldMail), 20, 0, 2, false))
                }
            }
            override suspend fun getUnreadMails(mailboxId: Long?, limit: Int, cursor: String?): Result<SeekMailUnreadPage> =
                Result.success(SeekMailUnreadPage(emptyList(), 50, false))
            override suspend fun getMailDetail(mailId: Long, forceRefresh: Boolean): Result<SeekMailDetail> =
                Result.failure(UnsupportedOperationException())
            override suspend fun getAttachments(mailId: Long): Result<List<SeekMailAttachment>> = Result.success(emptyList())
            override suspend fun downloadAttachmentBytes(mailId: Long, attachmentId: String): Result<ByteArray> =
                Result.failure(UnsupportedOperationException())
            override suspend fun getTags(forceRefresh: Boolean): Result<List<SeekMailTag>> = Result.success(emptyList())
            override suspend fun getContacts(limit: Int, forceRefresh: Boolean): Result<List<SeekMailContact>> = Result.success(emptyList())
            override suspend fun markMailReadLocally(mailId: Long) = Unit
            override suspend fun clearCache() = Unit
        }
        val sinkFound = mutableListOf<OtpWatchState.Found>()
        val sink = object : OtpWatchNotificationSink {
            override fun ensureChannel() = Unit
            override fun postWatchingNotification(state: OtpWatchState.Watching) = Unit
            override fun postOtpFoundNotification(found: OtpWatchState.Found) {
                sinkFound += found
            }
            override fun postTimedOutNotification(timedOut: OtpWatchState.TimedOut) = Unit
            override fun cancelWatchingNotification() = Unit
        }

        val forwarder = RecordingAlertForwarder()
        val watcher = DefaultSeekMailOtpWatcher(
            seekMailRepository = repo,
            settingsRepository = settings,
            notificationSink = sink,
            scope = backgroundScope,
            ioDispatcher = testDispatcher,
            clockMillis = { testScheduler.currentTime },
            alertForwarder = forwarder,
        )

        watcher.startWatch(mailboxId = 10L, mailboxAddress = "otp@seek.li")
        runCurrent()
        assertTrue(forwarder.forwarded.isEmpty())

        advanceTimeBy(4_500L)
        runCurrent()
        assertTrue(watcher.state.value is OtpWatchState.Found)
        val otpEvent = forwarder.forwarded.filterIsInstance<ForwardableAlertEvent.SeekMailOtpFound>().single()
        assertEquals("839201", otpEvent.code)
        assertEquals("GitHub", otpEvent.sender)
        assertEquals("otp@seek.li", otpEvent.recipientAlias)
        assertEquals("GitHub Login Code", otpEvent.subject)

        // Error isolation: throwing forwarder does not corrupt OtpWatchState.Found
        pollIndex = 0
        forwarder.failureToThrow = IllegalStateException("Telegram 500")
        watcher.startWatch(mailboxId = 10L, mailboxAddress = "otp@seek.li")
        runCurrent()
        advanceTimeBy(4_500L)
        runCurrent()
        val foundAfterError = watcher.state.value as OtpWatchState.Found
        assertEquals("839201", foundAfterError.code)
        assertEquals(2, sinkFound.size)
    }

    @Test
    fun `SSH benchmark helper maps success and failure records and isolates errors while rethrowing cancellation`() = runTest {
        val succeededRecord = SshExecutionRecord(
            id = "run-1",
            serverId = "srv-1",
            serverAlias = "Tokyo-Node",
            serverHost = "203.0.113.10",
            presetId = "nq",
            presetName = "NodeQuality 综合测机",
            tabTitle = "NQ",
            command = "bash nq.sh",
            sanitizedAnsiOutput = "OK",
            exitCode = 0,
            status = SshRunStatus.SUCCEEDED,
            startedAtEpochMillis = 1_764_300_000_000L,
            durationMillis = 42_500L,
        )
        val failedRecord = succeededRecord.copy(
            id = "run-2",
            serverAlias = "",
            exitCode = 124,
            status = SshRunStatus.FAILED,
            durationMillis = 15_000L,
            errorMessage = "Remote command timed out",
        )

        val forwarder = RecordingAlertForwarder()
        forwardSshBenchmarkCompletedSafely(
            alertForwarder = forwarder,
            record = succeededRecord,
            errorDetail = null,
            occurredAtEpochMillis = 1_764_300_042_500L,
        )
        forwardSshBenchmarkCompletedSafely(
            alertForwarder = forwarder,
            record = failedRecord,
            errorDetail = "Connection timed out",
            occurredAtEpochMillis = 1_764_300_060_000L,
        )

        val events = forwarder.forwarded.filterIsInstance<ForwardableAlertEvent.SshBenchmarkCompleted>()
        assertEquals(2, events.size)

        assertEquals("Tokyo-Node", events[0].hostLabel)
        assertEquals("NodeQuality 综合测机", events[0].presetTitle)
        assertTrue(events[0].succeeded)
        assertEquals(42L, events[0].durationSeconds)
        assertTrue(events[0].summaryText.contains("0"))

        assertEquals("203.0.113.10", events[1].hostLabel)
        assertFalse(events[1].succeeded)
        assertEquals(15L, events[1].durationSeconds)
        assertEquals("Connection timed out", events[1].summaryText)

        // Direct builder verification + error isolation
        val built = buildSshBenchmarkCompletedEvent(failedRecord, errorDetail = null, occurredAtEpochMillis = 123L)
        assertEquals("Remote command timed out", built.summaryText)

        forwarder.failureToThrow = RuntimeException("Forwarding down")
        forwardSshBenchmarkCompletedSafely(forwarder, succeededRecord)

        // CancellationException MUST be rethrown
        forwarder.failureToThrow = CancellationException("cancelled")
        var caughtCancellation = false
        try {
            forwardSshBenchmarkCompletedSafely(forwarder, succeededRecord)
        } catch (_: CancellationException) {
            caughtCancellation = true
        }
        assertTrue("Expected CancellationException to be rethrown", caughtCancellation)
    }
}
