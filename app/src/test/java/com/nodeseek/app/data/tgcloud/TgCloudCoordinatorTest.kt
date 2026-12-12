package com.nodeseek.app.data.tgcloud

import com.nodeseek.app.data.activity.ActivityPreferencesStore
import com.nodeseek.app.data.activity.ActivityWorkScheduler
import com.nodeseek.app.data.alerts.AlertForwarderImpl
import com.nodeseek.app.data.alerts.AlertForwardingStore
import com.nodeseek.app.data.fleet.FleetWorkScheduler
import com.nodeseek.app.data.local.RadarWatermarkStore
import com.nodeseek.app.data.local.RadarWatermarks
import com.nodeseek.app.data.local.SoftwareSettingsSecretCipher
import com.nodeseek.app.data.network.SessionCookieStore
import com.nodeseek.app.data.network.UserAgentProvider
import com.nodeseek.app.data.overseas.OverseasPromoPreferencesStore
import com.nodeseek.app.data.overseas.OverseasPromoWorkScheduler
import com.nodeseek.app.data.radar.RadarWorkScheduler
import com.nodeseek.app.data.repository.FileAccountCookieVault
import com.nodeseek.app.data.valuation.FxRatesState
import com.nodeseek.app.domain.activity.ActivityMonitorController
import com.nodeseek.app.domain.activity.ActivityMonitorRuntimeStatus
import com.nodeseek.app.domain.activity.ActivityMonitorSettings
import com.nodeseek.app.domain.activity.ActivityPollOutcome
import com.nodeseek.app.domain.alerts.AlertEventCategory
import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.alerts.BarkForwardConfig
import com.nodeseek.app.domain.alerts.ForwardableAlertEvent
import com.nodeseek.app.domain.alerts.TelegramForwardConfig
import com.nodeseek.app.domain.alerts.TelegramNotificationType
import com.nodeseek.app.domain.alerts.WebhookForwardConfig
import com.nodeseek.app.domain.backup.AppSettingsBackupDto
import com.nodeseek.app.domain.fleet.FleetMonitorCheckReport
import com.nodeseek.app.domain.fleet.FleetMonitorSettings
import com.nodeseek.app.domain.fleet.FleetRefreshSummary
import com.nodeseek.app.domain.fleet.FleetRepository
import com.nodeseek.app.domain.fleet.ProbeConnectivityResult
import com.nodeseek.app.domain.fleet.ProbePanelConfig
import com.nodeseek.app.domain.fleet.ProbePanelType
import com.nodeseek.app.domain.fleet.ProbeServerSnapshot
import com.nodeseek.app.domain.fleet.VpsAssetRecord
import com.nodeseek.app.domain.model.AccountSession
import com.nodeseek.app.domain.model.AccountSlotStatus
import com.nodeseek.app.domain.model.AppSettings
import com.nodeseek.app.domain.model.CookieHostScope
import com.nodeseek.app.domain.model.StoredCookieRecord
import com.nodeseek.app.domain.model.ThemeMode
import com.nodeseek.app.domain.overseas.OverseasDealOffer
import com.nodeseek.app.domain.overseas.OverseasIntelRepository
import com.nodeseek.app.domain.overseas.OverseasIntelSnapshot
import com.nodeseek.app.domain.overseas.OverseasOfferDetail
import com.nodeseek.app.domain.overseas.OverseasOfferFilterConfig
import com.nodeseek.app.domain.overseas.OverseasPromoMonitorController
import com.nodeseek.app.domain.overseas.OverseasPromoMonitorSettings
import com.nodeseek.app.domain.overseas.OverseasPromoPollOutcome
import com.nodeseek.app.domain.overseas.OverseasPromoRuntimeStatus
import com.nodeseek.app.domain.overseas.OverseasRepostContent
import com.nodeseek.app.domain.radar.KeywordMatchMode
import com.nodeseek.app.domain.radar.KeywordWatchRule
import com.nodeseek.app.domain.radar.LocalAlertKind
import com.nodeseek.app.domain.radar.LocalAlertRecord
import com.nodeseek.app.domain.radar.RadarMonitorSyncSupport
import com.nodeseek.app.domain.radar.RadarPollingSettings
import com.nodeseek.app.domain.radar.RadarRepository
import com.nodeseek.app.domain.radar.TrackedTopic
import com.nodeseek.app.domain.repository.SessionRepository
import com.nodeseek.app.domain.repository.SettingsRepository
import com.nodeseek.app.domain.repository.SignInStepResult
import com.nodeseek.app.domain.ssh.CustomSshPreset
import com.nodeseek.app.domain.ssh.DecryptedSshCredentials
import com.nodeseek.app.domain.ssh.SshExecutionRecord
import com.nodeseek.app.domain.ssh.SshServerDraft
import com.nodeseek.app.domain.ssh.SshServerProfile
import com.nodeseek.app.domain.ssh.SshVaultRepository
import com.nodeseek.app.domain.tgcloud.TgCloudEnvProbe
import com.nodeseek.app.domain.tgcloud.TgCloudExecutionPort
import com.nodeseek.app.domain.tgcloud.TgCloudHealthCheckResult
import com.nodeseek.app.domain.tgcloud.TgCloudHealthState
import com.nodeseek.app.domain.tgcloud.TgCloudHitEvent
import com.nodeseek.app.domain.tgcloud.TgCloudModuleId
import com.nodeseek.app.domain.tgcloud.TgCloudModuleRuntimeSnapshot
import com.nodeseek.app.domain.tgcloud.TgCloudModuleStatus
import com.nodeseek.app.domain.tgcloud.TgCloudPulledSnapshot
import com.nodeseek.app.domain.tgcloud.TgCloudSecrets
import com.nodeseek.app.domain.tgcloud.TgCloudSyncPayload
import com.nodeseek.app.domain.tgcloud.TgCloudWatermarksSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl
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
import java.io.IOException
import java.nio.file.Files
import java.time.LocalDate

@OptIn(ExperimentalCoroutinesApi::class)
class TgCloudCoordinatorTest {

    private lateinit var tempDir: File
    private lateinit var mockServer: MockWebServer

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("tgcloud_coord_test").toFile()
        mockServer = MockWebServer()
        mockServer.start()
    }

    @After
    fun tearDown() {
        mockServer.shutdown()
        tempDir.deleteRecursively()
    }

    @Test
    fun `multi-account boundAccountUid isolates cloud cookies when switching to alt account and syncs bound refreshes`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val harness = TestHarness(tempDir = tempDir, dispatcher = dispatcher, scope = backgroundScope)

            val mainAccount = AccountSession(uid = 1001L, username = "MainUser")
            val altAccount = AccountSession(uid = 2002L, username = "AltUser")
            val mainCookiesV1 = listOf(
                StoredCookieRecord("session", "main_cookie_v1", CookieHostScope.SHARED_DOT_DOMAIN),
                StoredCookieRecord("smac", "main_smac_v1", CookieHostScope.WWW_ONLY),
            )
            val mainCookiesV2 = listOf(
                StoredCookieRecord("session", "main_cookie_v2_refreshed", CookieHostScope.SHARED_DOT_DOMAIN),
            )
            val altCookies = listOf(
                StoredCookieRecord("session", "alt_secret_cookie_NEVER_UPLOAD", CookieHostScope.SHARED_DOT_DOMAIN),
            )

            harness.enableDefaultTelegramForwarding()
            harness.sessionRepo.setSession(mainAccount)
            harness.cookieStore.restoreAccountCookies(mainCookiesV1)
            harness.accountCookieVault.saveOrUpdateSlot(mainAccount, mainCookiesV1, AccountSlotStatus.ACTIVE)
            harness.accountCookieVault.saveOrUpdateSlot(altAccount, altCookies, AccountSlotStatus.READY)

            harness.coordinator.start()
            runCurrent()

            // Deploy while signed in as mainAccount -> binds boundAccountUid = 1001
            val deployResult = harness.coordinator.deployAndEnable(serverId = "vps-1")
            assertTrue(deployResult.isSuccess)
            assertEquals(1001L, harness.coordinator.stateFlow.value.settings.boundAccountUid)
            assertEquals("MainUser", harness.coordinator.stateFlow.value.settings.boundAccountUsername)

            val deployedPayload = harness.executionPort.deployedPayloads.single()
            assertEquals(1001L, deployedPayload.nodeSeekAuth.boundUid)
            assertEquals("main_cookie_v1", deployedPayload.nodeSeekAuth.cookies["session"])
            assertEquals("TestAnodeUA/1.0", deployedPayload.nodeSeekAuth.userAgent)

            // Switch phone to altAccount: live cookieStore now holds ONLY altCookies!
            harness.cookieStore.clearSessionCookies()
            harness.cookieStore.restoreAccountCookies(altCookies)
            harness.sessionRepo.setSession(altAccount)
            advanceTimeBy(5_000L)
            advanceUntilIdle()

            // Switching to altAccount MUST NOT trigger a config push or overwrite cloud cookies!
            assertEquals(0, harness.executionPort.pushedPayloads.size)

            // Even an explicit syncNow() while on altAccount MUST pull mainAccount's cookies from vault!
            val syncOnAlt = harness.coordinator.syncNow()
            assertTrue(syncOnAlt.isSuccess)
            val syncedWhileAlt = harness.executionPort.pushedPayloads.last()
            assertEquals(1001L, syncedWhileAlt.nodeSeekAuth.boundUid)
            assertEquals("MainUser", syncedWhileAlt.nodeSeekAuth.boundUsername)
            assertEquals("main_cookie_v1", syncedWhileAlt.nodeSeekAuth.cookies["session"])
            assertFalse(syncedWhileAlt.nodeSeekAuth.resolvedCookieHeader().contains("alt_secret_cookie"))

            // Switch back to mainAccount and refresh its cookies -> debounced auto-sync pushes fresh main cookies!
            harness.cookieStore.clearSessionCookies()
            harness.cookieStore.restoreAccountCookies(mainCookiesV2)
            harness.sessionRepo.setSession(mainAccount)
            harness.sessionRepo.bumpAuthVerifiedEpoch()

            // Before debounce window expires (2.5s), not pushed yet
            advanceTimeBy(1_000L)
            assertEquals(1, harness.executionPort.pushedPayloads.size)

            // After debounce window, fresh main cookies are pushed!
            advanceTimeBy(2_000L)
            advanceUntilIdle()
            assertEquals(2, harness.executionPort.pushedPayloads.size)
            val refreshedPayload = harness.executionPort.pushedPayloads.last()
            assertEquals("main_cookie_v2_refreshed", refreshedPayload.nodeSeekAuth.cookies["session"])

            // Manual cookie override takes precedence over bound account cookies
            harness.coordinator.updateSecrets {
                TgCloudSecrets(
                    manualCookieHeader = "session=manual_override_cookie; smac=manual_smac",
                    manualUserAgent = "ManualOverrideUA/2.0",
                )
            }
            harness.coordinator.updateSettings { it.copy(useManualCookieOverride = true) }
            advanceTimeBy(3_000L)
            advanceUntilIdle()
            val manualPayload = harness.executionPort.pushedPayloads.last()
            assertEquals("manual_override_cookie", manualPayload.nodeSeekAuth.cookies["session"])
            assertEquals("ManualOverrideUA/2.0", manualPayload.nodeSeekAuth.userAgent)

            harness.coordinator.stop()
        }

    @Test
    fun `AlertForwarderImpl suppresses actively cloud-hosted live events while never suppressing restock ssh test pushes or degraded modules`() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val recordedPaths = java.util.Collections.synchronizedList(mutableListOf<String>())
            mockServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    recordedPaths += request.path.orEmpty()
                    return when {
                        request.path?.contains("/sendMessage") == true ->
                            MockResponse().setResponseCode(200).setBody("""{"ok":true,"result":{"message_id":1}}""")
                        request.path == "/push" ->
                            MockResponse().setResponseCode(200).setBody("""{"code":200}""")
                        request.path == "/hook" ->
                            MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }

            val cipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey())
            val forwardingStore = AlertForwardingStore(
                storeFile = File(tempDir, "alert_forwarding_suppress.json"),
                secretCipher = cipher,
                ioDispatcher = dispatcher,
            )
            lateinit var coordinator: TgCloudCoordinator
            val forwarder = AlertForwarderImpl(
                store = forwardingStore,
                baseHttpClient = OkHttpClient(),
                ioDispatcher = dispatcher,
                allowLoopbackTargets = true,
                allowPrivateNetworkTargets = true,
                shouldSuppressCloudHostedEvent = { event ->
                    coordinator.isTypeActivelyCloudHosted(event.telegramType)
                },
            )
            val harness = TestHarness(
                tempDir = tempDir,
                dispatcher = dispatcher,
                scope = backgroundScope,
                overrideAlertForwarder = forwarder,
            )
            coordinator = harness.coordinator

            val baseUrl = mockServer.url("").toString().trimEnd('/')
            forwarder.updateConfig {
                AlertForwardingConfig(
                    enabled = true,
                    enabledEvents = AlertEventCategory.entries.toSet(),
                    telegram = TelegramForwardConfig(
                        enabled = true,
                        botToken = "123456:ValidBotTokenSecret",
                        chatId = "987654321",
                        apiBaseUrl = baseUrl,
                        useCustomNotificationTypes = true,
                        selectedNotificationTypes = TelegramNotificationType.entries.toSet(),
                    ),
                    bark = BarkForwardConfig(
                        enabled = true,
                        serverUrl = baseUrl,
                        deviceKey = "bark-key-1",
                    ),
                    webhook = WebhookForwardConfig(
                        enabled = true,
                        url = "$baseUrl/hook",
                        secretValue = "wh-secret",
                    ),
                )
            }

            // Deploy cloud monitor -> HEALTHY
            assertTrue(coordinator.deployAndEnable(serverId = "vps-1").isSuccess)

            // 1. Cloud-hosted live events MUST be suppressed across Telegram + Bark + Webhook!
            val keywordRes = forwarder.forward(
                ForwardableAlertEvent.RadarKeywordHit(
                    topicId = 500L,
                    topicTitle = "DMIT LAX",
                    matchedKeyword = "DMIT",
                    authorName = "Alice",
                ),
            )
            assertTrue("Expected RADAR_KEYWORD_HIT to be suppressed", keywordRes.isEmpty())

            val replyRes = forwarder.forward(
                ForwardableAlertEvent.ForumReply(
                    notificationId = 1L,
                    senderName = "Bob",
                    topicId = 500L,
                    topicTitle = "DMIT LAX",
                ),
            )
            assertTrue("Expected FORUM_REPLY to be suppressed", replyRes.isEmpty())
            assertEquals(0, recordedPaths.size)

            // 2. RESTOCK_AVAILABLE and SSH_BENCHMARK_COMPLETED are NEVER cloud-hosted -> NEVER suppressed!
            assertFalse(coordinator.isTypeActivelyCloudHosted(TelegramNotificationType.RESTOCK_AVAILABLE))
            assertFalse(coordinator.isTypeActivelyCloudHosted(TelegramNotificationType.SSH_BENCHMARK_COMPLETED))

            val restockRes = forwarder.forward(
                ForwardableAlertEvent.RestockAvailable(
                    watchId = "w1",
                    watchTitle = "VPS Deal",
                    resolvedOrderUrl = "https://example.com/cart",
                ),
            )
            assertEquals(3, restockRes.size)
            assertTrue(restockRes.all { it.success })

            val sshRes = forwarder.forward(
                ForwardableAlertEvent.SshBenchmarkCompleted(
                    hostLabel = "Tokyo",
                    presetTitle = "YABS",
                    succeeded = true,
                ),
            )
            assertEquals(3, sshRes.size)
            assertTrue(sshRes.all { it.success })

            // 3. sendTestAlert() and sendTelegramTestNotification() MUST NEVER be suppressed!
            val beforeTests = recordedPaths.size
            val testAlertRes = forwarder.sendTestAlert()
            assertEquals(3, testAlertRes.size)
            assertTrue(testAlertRes.all { it.success })

            val tgTestTypeRes = forwarder.sendTelegramTestNotification(
                sampleType = TelegramNotificationType.RADAR_KEYWORD_HIT,
            )
            assertTrue(tgTestTypeRes.success)
            assertEquals(beforeTests + 4, recordedPaths.size)

            // 4. INBOX module enters PAUSED_CF_CHALLENGE -> FORUM_REPLY stops being suppressed, RADAR_KEYWORD stays suppressed!
            harness.executionPort.nextHealthResult = Result.success(
                TgCloudHealthCheckResult(
                    reachable = true,
                    daemonRunning = true,
                    keepAliveModeLabel = "systemd",
                    lastHeartbeatEpochMillis = 2_000_000L,
                    pulledSnapshot = TgCloudPulledSnapshot(
                        daemonRunning = true,
                        moduleSnapshots = mapOf(
                            TgCloudModuleId.INBOX to TgCloudModuleRuntimeSnapshot(
                                moduleId = TgCloudModuleId.INBOX,
                                status = TgCloudModuleStatus.PAUSED_CF_CHALLENGE,
                                lastErrorMessage = "HTTP 403 cf-mitigated",
                            ),
                            TgCloudModuleId.RADAR_KEYWORD to TgCloudModuleRuntimeSnapshot(
                                moduleId = TgCloudModuleId.RADAR_KEYWORD,
                                status = TgCloudModuleStatus.HEALTHY,
                            ),
                        ),
                    ),
                ),
            )
            assertTrue(coordinator.checkHealthNow(force = true).isSuccess)
            assertEquals(TgCloudHealthState.PARTIAL_DEGRADED, coordinator.stateFlow.value.settings.healthState)
            assertFalse(coordinator.isTypeActivelyCloudHosted(TelegramNotificationType.FORUM_REPLY))
            assertFalse(coordinator.isTypeActivelyCloudHosted(TelegramNotificationType.FORUM_MENTION))
            assertFalse(coordinator.isTypeActivelyCloudHosted(TelegramNotificationType.DIRECT_MESSAGE))
            assertTrue(coordinator.isTypeActivelyCloudHosted(TelegramNotificationType.RADAR_KEYWORD_HIT))

            val fallbackReplyRes = forwarder.forward(
                ForwardableAlertEvent.ForumReply(
                    notificationId = 2L,
                    senderName = "Charlie",
                    topicId = 501L,
                    topicTitle = "Fallback works",
                ),
            )
            assertEquals(3, fallbackReplyRes.size)
            assertTrue(fallbackReplyRes.all { it.success })

            val stillSuppressedKeyword = forwarder.forward(
                ForwardableAlertEvent.RadarKeywordHit(
                    topicId = 502L,
                    topicTitle = "Still cloud hosted",
                    matchedKeyword = "DMIT",
                    authorName = "Alice",
                ),
            )
            assertTrue(stillSuppressedKeyword.isEmpty())

            // 5. SeekMail OTP is opt-in (off by default) -> NOT suppressed when seekMailCloudOtpEnabled == false
            assertFalse(coordinator.isTypeActivelyCloudHosted(TelegramNotificationType.SEEK_MAIL_OTP))
            val otpLocalRes = forwarder.forward(
                ForwardableAlertEvent.SeekMailOtpFound(code = "123456"),
            )
            assertEquals(3, otpLocalRes.size)
        }

    @Test
    fun `WorkManager pause and offline fallback reactivation across probe outage partial degradation recovery and uninstall`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val harness = TestHarness(tempDir = tempDir, dispatcher = dispatcher, scope = backgroundScope)
            val coord = harness.coordinator
            harness.enableDefaultTelegramForwarding()

            val radarSettings = RadarPollingSettings(
                isEnabled = true,
                keywordAlertsEnabled = true,
                replyTrackingEnabled = true,
                inboxPushEnabled = true,
            )
            val fleetSettings = FleetMonitorSettings(
                backgroundMonitorEnabled = true,
                notifyOnRecovery = true,
            )
            val panels = listOf(
                ProbePanelConfig(
                    id = "panel-1",
                    name = "Nezha",
                    baseUrl = "https://probe.example.com",
                    panelType = ProbePanelType.NEZHA_V1,
                    notifyOnOffline = true,
                    notifyOnRecovery = true,
                    enabled = true,
                ),
            )
            val assets = listOf(
                VpsAssetRecord(
                    id = "asset-1",
                    nickname = "Tokyo VPS",
                    providerName = "DMIT",
                    specsSummary = "2C2G",
                    region = "JP",
                    renewalAmount = "36.9",
                    expiryDateIso = "2027-01-01",
                    linkedProbeKey = "panel-1:10",
                    monthlyTrafficQuotaGb = 1000.0,
                    remindDaysBeforeExpiry = 7,
                ),
            )
            val overseasSettings = OverseasPromoMonitorSettings(notificationsEnabled = true)
            val activitySettings = ActivityMonitorSettings(notificationsEnabled = true)

            // Before cloud deploy -> all 4 WorkManager schedulers remain active
            assertTrue(RadarWorkScheduler.shouldSchedule(coord.effectiveRadarPollingSettingsForWorkManager(radarSettings)))
            assertTrue(
                FleetWorkScheduler.shouldSchedule(
                    coord.effectiveFleetMonitorSettingsForWorkManager(fleetSettings, panels, assets),
                    hasActiveTargets = true,
                ),
            )
            assertTrue(OverseasPromoWorkScheduler.shouldSchedule(coord.effectiveOverseasPromoSettingsForWorkManager(overseasSettings)))
            assertTrue(ActivityWorkScheduler.shouldSchedule(coord.effectiveActivitySettingsForWorkManager(activitySettings)))

            // Start observers + deploy cloud monitor on probe-linked VPS ("panel-1:10")
            harness.fleetRepo.panelsFlow.value = panels
            harness.fleetRepo.assetsFlow.value = assets
            harness.fleetRepo.snapshotsFlow.value = listOf(
                ProbeServerSnapshot(
                    panelId = "panel-1",
                    remoteServerId = "10",
                    name = "Hosted-VPS",
                    isOnline = true,
                ),
            )
            coord.start()
            runCurrent()
            assertTrue(coord.deployAndEnable(serverId = "vps-1").isSuccess)
            runCurrent()

            // While HEALTHY and all notification types subscribed -> ALL 4 WorkManager schedulers PAUSE!
            assertFalse(RadarWorkScheduler.shouldSchedule(coord.effectiveRadarPollingSettingsForWorkManager(radarSettings)))
            assertFalse(
                FleetWorkScheduler.shouldSchedule(
                    coord.effectiveFleetMonitorSettingsForWorkManager(fleetSettings, panels, assets),
                    hasActiveTargets = true,
                ),
            )
            assertFalse(OverseasPromoWorkScheduler.shouldSchedule(coord.effectiveOverseasPromoSettingsForWorkManager(overseasSettings)))
            assertFalse(ActivityWorkScheduler.shouldSchedule(coord.effectiveActivitySettingsForWorkManager(activitySettings)))

            // Partial degradation: INBOX hits PAUSED_CF_CHALLENGE -> ONLY RadarWorkScheduler reactivates; Fleet/Overseas/Activity stay paused!
            harness.executionPort.nextHealthResult = Result.success(
                TgCloudHealthCheckResult(
                    reachable = true,
                    daemonRunning = true,
                    pulledSnapshot = TgCloudPulledSnapshot(
                        daemonRunning = true,
                        moduleSnapshots = mapOf(
                            TgCloudModuleId.INBOX to TgCloudModuleRuntimeSnapshot(
                                moduleId = TgCloudModuleId.INBOX,
                                status = TgCloudModuleStatus.PAUSED_CF_CHALLENGE,
                            ),
                            TgCloudModuleId.RADAR_KEYWORD to TgCloudModuleRuntimeSnapshot(
                                moduleId = TgCloudModuleId.RADAR_KEYWORD,
                                status = TgCloudModuleStatus.HEALTHY,
                            ),
                        ),
                    ),
                ),
            )
            assertTrue(coord.checkHealthNow(force = true).isSuccess)
            assertEquals(TgCloudHealthState.PARTIAL_DEGRADED, coord.stateFlow.value.settings.healthState)

            assertTrue(
                "RadarWorkScheduler must reactivate when INBOX is paused and inboxPushEnabled is true",
                RadarWorkScheduler.shouldSchedule(coord.effectiveRadarPollingSettingsForWorkManager(radarSettings)),
            )
            // If user only has keywordAlertsEnabled (inboxPushEnabled=false), Radar stays paused because RADAR_KEYWORD is healthy
            assertFalse(
                RadarWorkScheduler.shouldSchedule(
                    coord.effectiveRadarPollingSettingsForWorkManager(
                        radarSettings.copy(inboxPushEnabled = false),
                    ),
                ),
            )
            assertFalse(
                FleetWorkScheduler.shouldSchedule(
                    coord.effectiveFleetMonitorSettingsForWorkManager(fleetSettings, panels, assets),
                    hasActiveTargets = true,
                ),
            )
            assertFalse(OverseasPromoWorkScheduler.shouldSchedule(coord.effectiveOverseasPromoSettingsForWorkManager(overseasSettings)))
            assertFalse(ActivityWorkScheduler.shouldSchedule(coord.effectiveActivitySettingsForWorkManager(activitySettings)))

            // Keyword rule edit while INBOX is PAUSED_CF_CHALLENGE pushes updated rule WITHOUT wiping PAUSED_CF_CHALLENGE!
            harness.radarRepo.addKeywordRule(keyword = "BandwagonHost")
            advanceTimeBy(3_000L)
            advanceUntilIdle()
            assertEquals(1, harness.executionPort.pushedPayloads.size)
            assertEquals(TgCloudHealthState.PARTIAL_DEGRADED, coord.stateFlow.value.settings.healthState)
            assertEquals(
                TgCloudModuleStatus.PAUSED_CF_CHALLENGE,
                coord.stateFlow.value.moduleSnapshots[TgCloudModuleId.INBOX]?.status,
            )

            // Probe-linked offline detection: linked VPS probe goes offline -> immediate OFFLINE_FALLBACK -> ALL 4 schedulers reactivate!
            harness.fleetRepo.snapshotsFlow.value = listOf(
                ProbeServerSnapshot(
                    panelId = "panel-1",
                    remoteServerId = "10",
                    name = "Hosted-VPS",
                    isOnline = false,
                ),
            )
            runCurrent()
            advanceUntilIdle()
            assertEquals("panel-1:10", coord.stateFlow.value.linkedProbeKey)
            assertEquals(false, coord.stateFlow.value.linkedProbeOnline)
            assertEquals(TgCloudHealthState.OFFLINE_FALLBACK, coord.stateFlow.value.settings.healthState)
            assertTrue(RadarWorkScheduler.shouldSchedule(coord.effectiveRadarPollingSettingsForWorkManager(radarSettings)))
            assertTrue(
                FleetWorkScheduler.shouldSchedule(
                    coord.effectiveFleetMonitorSettingsForWorkManager(fleetSettings, panels, assets),
                    hasActiveTargets = true,
                ),
            )
            assertTrue(OverseasPromoWorkScheduler.shouldSchedule(coord.effectiveOverseasPromoSettingsForWorkManager(overseasSettings)))
            assertTrue(ActivityWorkScheduler.shouldSchedule(coord.effectiveActivitySettingsForWorkManager(activitySettings)))

            // Probe comes back online -> auto health check recovers to HEALTHY -> all 4 schedulers pause again!
            harness.executionPort.nextHealthResult = Result.success(
                TgCloudHealthCheckResult(
                    reachable = true,
                    daemonRunning = true,
                    keepAliveModeLabel = "systemd",
                    lastHeartbeatEpochMillis = 3_000_000L,
                    pulledSnapshot = TgCloudPulledSnapshot(
                        daemonRunning = true,
                        moduleSnapshots = mapOf(
                            TgCloudModuleId.INBOX to TgCloudModuleRuntimeSnapshot(
                                moduleId = TgCloudModuleId.INBOX,
                                status = TgCloudModuleStatus.HEALTHY,
                            ),
                        ),
                    ),
                ),
            )
            harness.fleetRepo.snapshotsFlow.value = listOf(
                ProbeServerSnapshot(
                    panelId = "panel-1",
                    remoteServerId = "10",
                    name = "Hosted-VPS",
                    isOnline = true,
                ),
            )
            runCurrent()
            advanceUntilIdle()
            assertEquals(TgCloudHealthState.HEALTHY, coord.stateFlow.value.settings.healthState)
            assertFalse(RadarWorkScheduler.shouldSchedule(coord.effectiveRadarPollingSettingsForWorkManager(radarSettings)))
            assertFalse(OverseasPromoWorkScheduler.shouldSchedule(coord.effectiveOverseasPromoSettingsForWorkManager(overseasSettings)))

            // Unsubscribing OVERSEAS_PROMO in Telegram keeps OverseasPromoWorkScheduler active for local system notifications!
            harness.alertForwarder.updateConfig { cfg ->
                cfg.copy(
                    telegram = cfg.telegram.copy(
                        useCustomNotificationTypes = true,
                        selectedNotificationTypes = TelegramNotificationType.entries
                            .filterNot { it == TelegramNotificationType.OVERSEAS_PROMO }
                            .toSet(),
                    ),
                )
            }
            assertTrue(OverseasPromoWorkScheduler.shouldSchedule(coord.effectiveOverseasPromoSettingsForWorkManager(overseasSettings)))
            assertFalse(ActivityWorkScheduler.shouldSchedule(coord.effectiveActivitySettingsForWorkManager(activitySettings)))

            // Uninstall -> UNCONFIGURED -> all 4 schedulers reactivated
            assertTrue(coord.uninstallAndDisable().isSuccess)
            assertEquals(TgCloudHealthState.UNCONFIGURED, coord.stateFlow.value.settings.healthState)
            assertTrue(RadarWorkScheduler.shouldSchedule(coord.effectiveRadarPollingSettingsForWorkManager(radarSettings)))
            assertTrue(ActivityWorkScheduler.shouldSchedule(coord.effectiveActivitySettingsForWorkManager(activitySettings)))

            coord.stop()
        }

    @Test
    fun `silent history and watermark backfill merges radar alerts tracked floors and monotonic watermarks across stores`() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val harness = TestHarness(tempDir = tempDir, dispatcher = dispatcher, scope = backgroundScope)
            val coord = harness.coordinator
            harness.enableDefaultTelegramForwarding()

            harness.sessionRepo.setSession(AccountSession(uid = 505L, username = "BackfillUser"))
            harness.radarWatermarkStore.watermarks = RadarWatermarks(
                lastSeenMaxTopicId = 1000L,
                inboxAccountUid = 505L,
                lastNotifiedReplyId = 50L,
                lastNotifiedMentionId = 80L,
                dmInitialized = true,
                lastNotifiedDmMap = mapOf(77L to 300L, 88L to 500L),
            )
            harness.radarRepo.trackTopic(topicId = 9001L, title = "Tracked Thread", currentMaxFloor = 10, totalPages = 1)

            assertTrue(coord.deployAndEnable(serverId = "vps-1").isSuccess)

            val pulledSnapshot = TgCloudPulledSnapshot(
                daemonRunning = true,
                keepAliveModeLabel = "systemd",
                lastHeartbeatEpochMillis = 5_000_000L,
                statusCommandConflictDisabled = true,
                moduleSnapshots = mapOf(
                    TgCloudModuleId.RADAR_KEYWORD to TgCloudModuleRuntimeSnapshot(
                        moduleId = TgCloudModuleId.RADAR_KEYWORD,
                        status = TgCloudModuleStatus.HEALTHY,
                        totalHitsCount = 1L,
                    ),
                    TgCloudModuleId.RADAR_TRACKED to TgCloudModuleRuntimeSnapshot(
                        moduleId = TgCloudModuleId.RADAR_TRACKED,
                        status = TgCloudModuleStatus.HEALTHY,
                        totalHitsCount = 1L,
                    ),
                ),
                watermarks = TgCloudWatermarksSnapshot(
                    lastNotifiedReplyId = 65L,       // higher than 50 -> advance
                    lastNotifiedMentionId = 70L,     // lower than 80 -> MUST NOT regress!
                    lastNotifiedDmIdByPeer = mapOf(
                        77L to 350L,                 // advance
                        88L to 400L,                 // MUST NOT regress!
                        99L to 120L,                 // new peer
                    ),
                    lastKeywordRssPostId = 1500L,
                    trackedTopicMaxFloors = mapOf(9001L to 25),
                    seenOverseasOfferIds = setOf("let-offer-1", "let-offer-2"),
                    seenActivityIds = setOf("act-1"),
                ),
                events = listOf(
                    TgCloudHitEvent(
                        id = "evt-kw-1",
                        telegramType = TelegramNotificationType.RADAR_KEYWORD_HIT,
                        dedupKey = "kw:1505",
                        title = "[出] 搬瓦工 MEGA",
                        summary = "明盘 300",
                        topicId = 1505L,
                        matchedKeyword = "搬瓦工",
                        actorName = "SellerA",
                        categoryName = "交易",
                        occurredAtEpochMillis = 4_999_000L,
                    ),
                    TgCloudHitEvent(
                        id = "evt-reply-1",
                        telegramType = TelegramNotificationType.RADAR_TRACKED_REPLY,
                        dedupKey = "reply:9001:22",
                        title = "Tracked Thread",
                        summary = "已出楼下止步",
                        topicId = 9001L,
                        targetFloor = 22,
                        actorName = "OPUser",
                        categoryName = "交易",
                        occurredAtEpochMillis = 4_999_500L,
                    ),
                    TgCloudHitEvent(
                        id = "evt-overseas-1",
                        telegramType = TelegramNotificationType.OVERSEAS_PROMO,
                        dedupKey = "let:a1b2c3d4e5f60708",
                        title = "Promo Deal",
                        targetUrl = "https://lowendtalk.com/discussion/223566/cheap-kvm-deal",
                        occurredAtEpochMillis = 4_999_600L,
                    ),
                    TgCloudHitEvent(
                        id = "evt-act-1",
                        telegramType = TelegramNotificationType.COMMUNITY_ACTIVITY,
                        dedupKey = "nodeseek-8800",
                        title = "社区抽奖活动",
                        topicId = 8800L,
                        targetUrl = "https://www.nodeseek.com/post-8800-1",
                        occurredAtEpochMillis = 4_999_700L,
                    ),
                ),
            )

            harness.executionPort.nextHealthResult = Result.success(
                TgCloudHealthCheckResult(
                    reachable = true,
                    daemonRunning = true,
                    keepAliveModeLabel = "systemd",
                    lastHeartbeatEpochMillis = 5_000_000L,
                    pulledSnapshot = pulledSnapshot,
                ),
            )

            val checkRes = coord.checkHealthNow(force = true)
            assertTrue(checkRes.isSuccess)

            // 1. Radar alerts silently inserted with canonical dedup keys
            val recordedAlerts = harness.radarRepo.recordedAlerts
            assertEquals(2, recordedAlerts.size)
            val kwRecord = recordedAlerts.first { it.kind == LocalAlertKind.KEYWORD_HIT }
            assertEquals("kw:1505", kwRecord.dedupKey)
            assertEquals("搬瓦工", kwRecord.matchedKeyword)
            val replyRecord = recordedAlerts.first { it.kind == LocalAlertKind.TRACKED_REPLY }
            assertEquals("reply:9001:22", replyRecord.dedupKey)
            assertEquals(22, replyRecord.targetFloor)

            // 2. Tracked topic floor progress advanced monotonically via RadarMonitorSyncSupport (to watermark floor 25)
            val progressCall = harness.radarRepo.monitorProgressUpdates.single()
            assertEquals(9001L, progressCall.topicId)
            assertEquals(25, progressCall.newMaxFloor)
            assertEquals(1, progressCall.unreadDelta)

            // 3. RadarWatermarkStore monotonically advanced without regressing higher local values
            val wm = harness.radarWatermarkStore.getWatermarks()
            assertEquals(1505L, wm.lastSeenMaxTopicId)
            assertEquals(65L, wm.lastNotifiedReplyId)
            assertEquals(80L, wm.lastNotifiedMentionId) // did NOT regress from 80 to 70!
            assertEquals(350L, wm.lastNotifiedDmMap[77L])
            assertEquals(500L, wm.lastNotifiedDmMap[88L]) // did NOT regress from 500 to 400!
            assertEquals(120L, wm.lastNotifiedDmMap[99L])

            // 4. OverseasPromoPreferencesStore & ActivityPreferencesStore baselines populated
            val seenOffers = harness.overseasPrefsStore.getSeenOfferIds()
            assertTrue(seenOffers.containsAll(setOf("let-offer-1", "let-offer-2", "let:a1b2c3d4e5f60708", "223566")))
            assertTrue(harness.overseasPrefsStore.isBaselineInitialized())

            val seenActivities = harness.activityPrefsStore.getSeenActivityIds()
            assertTrue(seenActivities.containsAll(setOf("act-1", "nodeseek-8800", "ns_topic:8800")))
            assertTrue(seenActivities.contains("url:https://www.nodeseek.com/post-8800-1"))
            assertTrue(harness.activityPrefsStore.isBaselineInitialized())

            // 5. Status command conflict flag & lastPulledEventEpochMillis persisted
            assertTrue(coord.stateFlow.value.settings.statusCommandConflictDisabled)
            assertEquals(4_999_700L, coord.stateFlow.value.settings.lastPulledEventEpochMillis)

            // 6. Repeated pull is idempotent (no duplicate alerts inserted, passes afterEpochMillis cursor)
            assertTrue(coord.checkHealthNow(force = true).isSuccess)
            assertEquals(2, harness.radarRepo.recordedAlerts.size)
            assertEquals(4_999_700L, harness.executionPort.lastCheckAfterEpochMillis)
        }

    @Test
    fun `throttled foreground health check avoids redundant SSH calls, retries pending sync, and SeekMail API key is strictly opt-in`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var fakeNow = 10_000_000L
            val harness = TestHarness(
                tempDir = tempDir,
                dispatcher = dispatcher,
                scope = backgroundScope,
                clockMillis = { fakeNow },
                healthCheckThrottleMillis = 20L * 60_000L,
            )
            val coord = harness.coordinator
            harness.enableDefaultTelegramForwarding()
            harness.settingsRepo.setSeekMailApiKey("sk_live_seekmail_secret_key")

            // Default deploy has seekMailCloudOtpEnabled = false -> seek.li API key MUST NOT be uploaded!
            assertTrue(coord.deployAndEnable(serverId = "vps-1").isSuccess)
            val initialPayload = harness.executionPort.deployedPayloads.single()
            assertFalse(initialPayload.seekMailOtpConfig.enabled)
            assertEquals("", initialPayload.seekMailOtpConfig.apiKey)
            assertFalse(coord.isTypeActivelyCloudHosted(TelegramNotificationType.SEEK_MAIL_OTP))

            // Throttled check within 20 min returns cached success WITHOUT hitting remote port
            fakeNow += 5L * 60_000L
            val throttledRes = coord.checkHealthNow(force = false)
            assertTrue(throttledRes.isSuccess)
            assertEquals(0, harness.executionPort.checkHealthCalls)

            // After 21 minutes, non-forced check hits remote port
            fakeNow += 16L * 60_000L
            val unthrottledRes = coord.checkHealthNow(force = false)
            assertTrue(unthrottledRes.isSuccess)
            assertEquals(1, harness.executionPort.checkHealthCalls)

            // Enable opt-in SeekMail Cloud OTP -> API key is uploaded and SEEK_MAIL_OTP becomes cloud-hosted
            coord.updateSettings { it.copy(seekMailCloudOtpEnabled = true) }
            harness.executionPort.nextPushResult = Result.failure(IOException("transient network error"))
            val failedSync = coord.syncNow()
            assertTrue(failedSync.isFailure)

            // Because pendingRemoteSync == true, non-forced checkHealthNow bypasses throttle and retries push!
            harness.executionPort.nextPushResult = Result.success(Unit)
            fakeNow += 1_000L
            val retryHealthRes = coord.checkHealthNow(force = false)
            assertTrue(retryHealthRes.isSuccess)
            assertEquals(2, harness.executionPort.checkHealthCalls)
            val retriedPayload = harness.executionPort.pushedPayloads.last()
            assertTrue(retriedPayload.seekMailOtpConfig.enabled)
            assertEquals("sk_live_seekmail_secret_key", retriedPayload.seekMailOtpConfig.apiKey)
            assertTrue(coord.isTypeActivelyCloudHosted(TelegramNotificationType.SEEK_MAIL_OTP))

            // Host migration switches serverId and alias cleanly
            val migrateRes = coord.migrateHost("vps-2")
            assertTrue(migrateRes.isSuccess)
            assertEquals("vps-2", coord.stateFlow.value.settings.hostedServerId)
            assertEquals("SG Backup", coord.stateFlow.value.settings.hostedServerAlias)
            assertEquals("vps-1" to "vps-2", harness.executionPort.migratedHosts.single())
        }

    @Test
    fun `deployAndEnable cancellation restores previous healthState without leaving DEPLOYING stuck`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = TestHarness(tempDir = tempDir, dispatcher = dispatcher, scope = backgroundScope)
        val deployGate = CompletableDeferred<Unit>()
        harness.executionPort.deployGate = deployGate

        val job = launch {
            harness.coordinator.deployAndEnable(serverId = "vps-1")
        }
        runCurrent()
        assertEquals(TgCloudHealthState.DEPLOYING, harness.coordinator.stateFlow.value.settings.healthState)

        job.cancel()
        advanceUntilIdle()
        assertEquals(TgCloudHealthState.UNCONFIGURED, harness.coordinator.stateFlow.value.settings.healthState)
        assertFalse(harness.coordinator.stateFlow.value.isDeploying)
    }

    @Test
    fun `pending auth or proxy retry during checkHealthNow clears stale PARTIAL_DEGRADED and strips disabled probe panel tokens`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var fakeNow = 20_000_000L
            val harness = TestHarness(
                tempDir = tempDir,
                dispatcher = dispatcher,
                scope = backgroundScope,
                clockMillis = { fakeNow },
            )
            val coord = harness.coordinator
            harness.enableDefaultTelegramForwarding()

            harness.fleetRepo.panelsFlow.value = listOf(
                ProbePanelConfig(
                    id = "panel-enabled",
                    name = "Enabled Panel",
                    baseUrl = "https://enabled.example.com",
                    panelType = ProbePanelType.NEZHA_V1,
                    apiToken = "enabled_live_token",
                    enabled = true,
                ),
                ProbePanelConfig(
                    id = "panel-disabled",
                    name = "Disabled Panel",
                    baseUrl = "https://disabled.example.com",
                    panelType = ProbePanelType.NEZHA_V1,
                    apiToken = "disabled_secret_token_MUST_NOT_LEAK",
                    enabled = false,
                ),
            )

            coord.start()
            runCurrent()
            assertTrue(coord.deployAndEnable(serverId = "vps-1").isSuccess)
            runCurrent()

            // Verify disabled probe panel's apiToken is stripped while enabled panel retains its token
            val deployedPanels = harness.executionPort.deployedPayloads.single().probePanels
            assertEquals("enabled_live_token", deployedPanels.first { it.id == "panel-enabled" }.apiToken)
            assertEquals("", deployedPanels.first { it.id == "panel-disabled" }.apiToken)

            // Daemon reports INBOX paused due to expired Cookie -> PARTIAL_DEGRADED
            val preRetryDegradedHealth = TgCloudHealthCheckResult(
                reachable = true,
                daemonRunning = true,
                keepAliveModeLabel = "systemd",
                lastHeartbeatEpochMillis = fakeNow + 1_000L,
                pulledSnapshot = TgCloudPulledSnapshot(
                    daemonRunning = true,
                    moduleSnapshots = mapOf(
                        TgCloudModuleId.INBOX to TgCloudModuleRuntimeSnapshot(
                            moduleId = TgCloudModuleId.INBOX,
                            status = TgCloudModuleStatus.PAUSED_AUTH_EXPIRED,
                            lastErrorMessage = "HTTP 401",
                        ),
                        TgCloudModuleId.RADAR_KEYWORD to TgCloudModuleRuntimeSnapshot(
                            moduleId = TgCloudModuleId.RADAR_KEYWORD,
                            status = TgCloudModuleStatus.HEALTHY,
                        ),
                    ),
                ),
            )
            harness.executionPort.nextHealthResult = Result.success(preRetryDegradedHealth)
            assertTrue(coord.checkHealthNow(force = true).isSuccess)
            assertEquals(TgCloudHealthState.PARTIAL_DEGRADED, coord.stateFlow.value.settings.healthState)
            assertFalse(coord.isTypeActivelyCloudHosted(TelegramNotificationType.FORUM_REPLY))

            // User sets a fresh manual cookie + proxy, but the debounced push fails transiently (pendingRemoteSync = true)
            harness.executionPort.nextPushResult = Result.failure(IOException("temporary ssh timeout"))
            coord.updateSecrets {
                TgCloudSecrets(
                    manualCookieHeader = "session=fresh_cookie_for_retry",
                    outboundProxyUrl = "socks5h://127.0.0.1:1080",
                )
            }
            coord.updateSettings { it.copy(useManualCookieOverride = true) }
            advanceTimeBy(3_000L)
            runCurrent()
            advanceUntilIdle()
            assertEquals(1, harness.executionPort.pushedPayloads.size)
            assertEquals(TgCloudHealthState.PARTIAL_DEGRADED, coord.stateFlow.value.settings.healthState)

            // Next foreground health check retries the pending auth/proxy push (now succeeding) even though the
            // pre-retry pulled snapshot still reported INBOX=PAUSED_AUTH_EXPIRED -> must clear stale PARTIAL_DEGRADED!
            harness.executionPort.nextPushResult = Result.success(Unit)
            fakeNow += 1_000L
            val recoveredCheck = coord.checkHealthNow(force = false)
            assertTrue(recoveredCheck.isSuccess)
            assertEquals(2, harness.executionPort.pushedPayloads.size)
            assertEquals("session=fresh_cookie_for_retry", harness.executionPort.pushedPayloads.last().nodeSeekAuth.resolvedCookieHeader())
            assertEquals(TgCloudHealthState.HEALTHY, coord.stateFlow.value.settings.healthState)
            assertEquals(
                TgCloudModuleStatus.HEALTHY,
                coord.stateFlow.value.moduleSnapshots[TgCloudModuleId.INBOX]?.status,
            )
            assertTrue(coord.isTypeActivelyCloudHosted(TelegramNotificationType.FORUM_REPLY))

            coord.stop()
        }

    @Test
    fun `uninstallAndDisable forceLocalUnbindOnRemoteError unbinds locally when remote fails and sendRemoteTestPush override does not persist proxy`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val harness = TestHarness(tempDir, dispatcher, backgroundScope)
            harness.enableDefaultTelegramForwarding()
            val coord = harness.coordinator
            coord.start()
            advanceUntilIdle()

            assertTrue(coord.deployAndEnable(serverId = "vps-1", credentialUploadConsented = true).isSuccess)
            advanceUntilIdle()

            // Test push with transient proxy override MUST NOT mutate persisted secrets
            val pushRes = coord.sendRemoteTestPush(
                serverId = "vps-1",
                outboundProxyUrlOverride = "socks5h://127.0.0.1:1088",
            )
            assertTrue(pushRes.isSuccess)
            assertEquals("socks5h://127.0.0.1:1088", harness.executionPort.testPushPayloads.last().outboundProxyUrl)
            assertEquals("", coord.stateFlow.value.secrets.outboundProxyUrl)

            // Remote uninstall failure without force keeps enabled; with force=true clears local binding cleanly
            harness.executionPort.nextUninstallResult = Result.failure(IOException("VPS permanently deleted"))
            assertTrue(coord.uninstallAndDisable(forceLocalUnbindOnRemoteError = false).isFailure)
            assertTrue(coord.stateFlow.value.settings.enabled)

            assertTrue(coord.uninstallAndDisable(forceLocalUnbindOnRemoteError = true).isSuccess)
            assertFalse(coord.stateFlow.value.settings.enabled)
            assertNull(coord.stateFlow.value.settings.hostedServerId)
            assertEquals(TgCloudHealthState.UNCONFIGURED, coord.stateFlow.value.settings.healthState)

            coord.stop()
        }

    @Test
    fun `checkHealth backfills pre-crash pulledSnapshot watermarks before entering OFFLINE_FALLBACK`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val harness = TestHarness(tempDir, dispatcher, backgroundScope)
            harness.enableDefaultTelegramForwarding()
            val coord = harness.coordinator
            coord.start()
            advanceUntilIdle()

            assertTrue(coord.deployAndEnable(serverId = "vps-1", credentialUploadConsented = true).isSuccess)
            advanceUntilIdle()

            val preCrashPulled = TgCloudPulledSnapshot(
                daemonRunning = false,
                keepAliveModeLabel = "systemd",
                scriptVersion = 2,
                lastHeartbeatEpochMillis = 1_700_000_500_000L,
                watermarks = TgCloudWatermarksSnapshot(
                    lastNotifiedReplyId = 888L,
                    seenOverseasOfferIds = setOf("224001"),
                    seenActivityIds = setOf("ns_topic:9001"),
                ),
            )
            harness.executionPort.nextHealthResult = Result.success(
                TgCloudHealthCheckResult(
                    reachable = true,
                    daemonRunning = false,
                    keepAliveModeLabel = "systemd",
                    lastHeartbeatEpochMillis = 1_700_000_500_000L,
                    pulledSnapshot = preCrashPulled,
                    errorSummary = "远端进程已停止",
                ),
            )
            val res = coord.checkHealthNow(force = true)
            assertTrue(res.isSuccess)
            assertEquals(TgCloudHealthState.OFFLINE_FALLBACK, coord.stateFlow.value.settings.healthState)
            assertEquals(888L, harness.radarWatermarkStore.getWatermarks().lastNotifiedReplyId)
            assertTrue("224001" in harness.overseasPrefsStore.getSeenOfferIds())
            assertTrue("ns_topic:9001" in harness.activityPrefsStore.getSeenActivityIds())

            coord.stop()
        }

    @Test
    fun `config mutation during DEPLOYING is not swallowed and triggers follow-up push after deploy completes`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val harness = TestHarness(tempDir, dispatcher, backgroundScope)
            harness.enableDefaultTelegramForwarding()
            val gate = CompletableDeferred<Unit>()
            harness.executionPort.deployGate = gate

            val coord = harness.coordinator
            coord.start()
            advanceUntilIdle()

            val deployDeferred = async {
                coord.deployAndEnable(serverId = "vps-1", credentialUploadConsented = true)
            }
            // Wait until deploy is in-flight in DEPLOYING state
            advanceTimeBy(100L)
            assertEquals(TgCloudHealthState.DEPLOYING, coord.stateFlow.value.settings.healthState)

            // Mutate keyword rules while DEPLOYING is held
            harness.radarRepo.addKeywordRule(keyword = "MidDeployRule")
            advanceTimeBy(3_000L)
            assertEquals("Must not push while DEPLOYING", 0, harness.executionPort.pushedPayloads.size)

            // Release deploy gate -> follow-up push must fire with the new rule!
            gate.complete(Unit)
            assertTrue(deployDeferred.await().isSuccess)
            advanceTimeBy(3_500L)
            advanceUntilIdle()

            assertTrue(
                "Expected follow-up pushConfigAndReload carrying MidDeployRule, got=${harness.executionPort.pushedPayloads.size}",
                harness.executionPort.pushedPayloads.any { payload ->
                    payload.keywordRules.any { it.keyword == "MidDeployRule" }
                },
            )
            coord.stop()
        }

    // ────────────────────────────────────────────────────────────────────────
    // Test Harness & Fakes
    // ────────────────────────────────────────────────────────────────────────

    private class TestHarness(
        tempDir: File,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        scope: kotlinx.coroutines.CoroutineScope,
        clockMillis: () -> Long = { 1_700_000_000_000L },
        healthCheckThrottleMillis: Long = TgCloudCoordinator.DEFAULT_HEALTH_CHECK_THROTTLE_MILLIS,
        overrideAlertForwarder: AlertForwarderImpl? = null,
    ) {
        val cipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey())
        val settingsStore = TgCloudSettingsStore(
            storeFile = File(tempDir, "tgcloud_settings_${System.nanoTime()}.json"),
            secretCipher = cipher,
            ioDispatcher = dispatcher,
        )
        val forwardingStore = AlertForwardingStore(
            storeFile = File(tempDir, "alert_fwd_${System.nanoTime()}.json"),
            secretCipher = cipher,
            ioDispatcher = dispatcher,
        )
        val alertForwarder: AlertForwarderImpl = overrideAlertForwarder ?: AlertForwarderImpl(
            store = forwardingStore,
            baseHttpClient = OkHttpClient(),
            ioDispatcher = dispatcher,
        )

        suspend fun enableDefaultTelegramForwarding() {
            forwardingStore.updateConfig {
                AlertForwardingConfig(
                    enabled = true,
                    enabledEvents = AlertEventCategory.entries.toSet(),
                    telegram = TelegramForwardConfig(
                        enabled = true,
                        botToken = "123456:ValidTestBotToken",
                        chatId = "100200300",
                        useCustomNotificationTypes = true,
                        selectedNotificationTypes = TelegramNotificationType.entries.toSet(),
                    ),
                )
            }
        }
        val sshVaultRepo = FakeSshVaultRepo(
            listOf(
                SshServerProfile(
                    id = "vps-1",
                    alias = "Tokyo Primary",
                    host = "1.2.3.4",
                    probePanelId = "panel-1",
                    probeServerId = "10",
                ),
                SshServerProfile(
                    id = "vps-2",
                    alias = "SG Backup",
                    host = "5.6.7.8",
                ),
            ),
        )
        val sessionRepo = FakeSessionRepo()
        val cookieStore = FakeSessionCookieStore()
        val accountCookieVault = FileAccountCookieVault(
            vaultFile = File(tempDir, "cookie_vault_${System.nanoTime()}.json"),
            cipher = cipher,
            ioDispatcher = dispatcher,
            deferInitialLoad = true,
        )
        val userAgentProvider = UserAgentProvider(initialOverride = "TestAnodeUA/1.0")
        val radarRepo = FakeRadarRepo()
        val radarWatermarkStore = FakeRadarWatermarkStore()
        val fleetRepo = FakeFleetRepo()
        val overseasIntelRepo = FakeOverseasIntelRepo()
        val overseasPrefsStore = OverseasPromoPreferencesStore(
            storeFile = File(tempDir, "overseas_prefs_${System.nanoTime()}.json"),
            ioDispatcher = dispatcher,
        )
        val overseasController = FakeOverseasController(overseasPrefsStore)
        val activityPrefsStore = ActivityPreferencesStore(
            storeFile = File(tempDir, "activity_prefs_${System.nanoTime()}.json"),
            ioDispatcher = dispatcher,
        )
        val activityController = FakeActivityController(activityPrefsStore)
        val settingsRepo = FakeSettingsRepo()
        val executionPort = FakeTgCloudExecutionPort()

        val coordinator = TgCloudCoordinator(
            settingsStore = settingsStore,
            alertForwarder = alertForwarder,
            sshVaultRepository = sshVaultRepo,
            sessionRepository = sessionRepo,
            sessionCookieStore = cookieStore,
            accountCookieVault = accountCookieVault,
            userAgentProvider = userAgentProvider,
            radarRepository = radarRepo,
            radarWatermarkStore = radarWatermarkStore,
            fleetRepository = fleetRepo,
            overseasIntelRepository = overseasIntelRepo,
            overseasPromoMonitorController = overseasController,
            overseasPromoPreferencesStore = overseasPrefsStore,
            activityMonitorController = activityController,
            activityPreferencesStore = activityPrefsStore,
            settingsRepository = settingsRepo,
            executionPort = executionPort,
            scope = scope,
            clockMillis = clockMillis,
            syncDebounceMillis = 2_500L,
            healthCheckThrottleMillis = healthCheckThrottleMillis,
        )
    }

    private class FakeTgCloudExecutionPort : TgCloudExecutionPort {
        val deployedPayloads = mutableListOf<TgCloudSyncPayload>()
        val pushedPayloads = mutableListOf<TgCloudSyncPayload>()
        val testPushPayloads = mutableListOf<TgCloudSyncPayload>()
        val migratedHosts = mutableListOf<Pair<String?, String>>()
        var checkHealthCalls: Int = 0
        var lastCheckAfterEpochMillis: Long = -1L
        var deployGate: CompletableDeferred<Unit>? = null
        var nextPushResult: Result<Unit> = Result.success(Unit)
        var nextUninstallResult: Result<Unit> = Result.success(Unit)
        var nextHealthResult: Result<TgCloudHealthCheckResult> = Result.success(
            TgCloudHealthCheckResult(
                reachable = true,
                daemonRunning = true,
                keepAliveModeLabel = "systemd",
                lastHeartbeatEpochMillis = 1_700_000_100_000L,
                pulledSnapshot = TgCloudPulledSnapshot(daemonRunning = true, keepAliveModeLabel = "systemd"),
            ),
        )

        override suspend fun probeEnvironment(serverId: String): Result<TgCloudEnvProbe> =
            Result.success(TgCloudEnvProbe(python3Available = true, hasSystemd = true, keepAliveModeLabel = "systemd"))

        override suspend fun deployOrUpgrade(serverId: String, payload: TgCloudSyncPayload): Result<TgCloudEnvProbe> {
            deployGate?.await()
            deployedPayloads += payload
            return Result.success(
                TgCloudEnvProbe(
                    python3Available = true,
                    hasSystemd = true,
                    isDaemonRunning = true,
                    keepAliveModeLabel = "systemd",
                ),
            )
        }

        override suspend fun pushConfigAndReload(serverId: String, payload: TgCloudSyncPayload): Result<Unit> {
            pushedPayloads += payload
            return nextPushResult
        }

        override suspend fun pullStateAndEvents(
            serverId: String,
            afterEpochMillis: Long,
        ): Result<TgCloudPulledSnapshot> =
            Result.success(TgCloudPulledSnapshot(daemonRunning = true, keepAliveModeLabel = "systemd"))

        override suspend fun checkHealth(
            serverId: String,
            afterEpochMillis: Long,
        ): Result<TgCloudHealthCheckResult> {
            checkHealthCalls++
            lastCheckAfterEpochMillis = afterEpochMillis
            return nextHealthResult
        }

        override suspend fun sendRemoteTestPush(serverId: String, payload: TgCloudSyncPayload): Result<Unit> {
            testPushPayloads += payload
            return Result.success(Unit)
        }

        override suspend fun migrateHost(
            fromServerId: String?,
            toServerId: String,
            payload: TgCloudSyncPayload,
        ): Result<TgCloudEnvProbe> {
            migratedHosts += (fromServerId to toServerId)
            deployedPayloads += payload
            return Result.success(
                TgCloudEnvProbe(
                    python3Available = true,
                    hasSystemd = true,
                    isDaemonRunning = true,
                    keepAliveModeLabel = "systemd",
                ),
            )
        }

        override suspend fun uninstallAndWipe(serverId: String): Result<Unit> = nextUninstallResult
    }

    private class FakeSessionRepo : SessionRepository {
        private val _sessionState = MutableStateFlow<AccountSession?>(null)
        override val sessionState: StateFlow<AccountSession?> = _sessionState.asStateFlow()
        override val challengeRequired: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
        private val _authVerifiedEpoch = MutableStateFlow(0L)
        override val authVerifiedEpoch: StateFlow<Long> = _authVerifiedEpoch.asStateFlow()

        fun setSession(session: AccountSession?) {
            _sessionState.value = session
        }

        fun bumpAuthVerifiedEpoch() {
            _authVerifiedEpoch.update { it + 1L }
        }

        override suspend fun refreshSession(): Result<AccountSession?> = Result.success(_sessionState.value)
        override suspend fun signIn(username: String, password: String, turnstileToken: String): Result<SignInStepResult> =
            Result.failure(UnsupportedOperationException())
        override suspend fun verifyTwoFactor(otpCode: String, otpSession: String): Result<Unit> =
            Result.failure(UnsupportedOperationException())
        override suspend fun onWebViewAuthCompleted(): Result<AccountSession?> = Result.success(_sessionState.value)
        override suspend fun onWebViewDismissed(): Result<AccountSession?> = Result.success(_sessionState.value)
        override suspend fun signOut(): Result<Unit> = Result.success(Unit)
    }

    private class FakeSessionCookieStore : SessionCookieStore {
        private var stored: List<StoredCookieRecord> = emptyList()
        override fun exportAccountCookies(): List<StoredCookieRecord> = stored
        override fun restoreAccountCookies(cookies: List<StoredCookieRecord>) {
            stored = cookies
        }
        override fun clearSessionCookies(includeClearance: Boolean) {
            stored = emptyList()
        }
        override fun hasClearanceCookie(url: HttpUrl): Boolean = false
        override fun hasAnyAuthCookie(urls: List<HttpUrl>): Boolean = stored.isNotEmpty()
        override fun flush() = Unit
    }

    private data class MonitorProgressRecord(
        val topicId: Long,
        val newMaxFloor: Int,
        val unreadDelta: Int,
    )

    private class FakeRadarRepo : RadarRepository, RadarMonitorSyncSupport {
        private val _polling = MutableStateFlow(RadarPollingSettings())
        private val _rules = MutableStateFlow<List<KeywordWatchRule>>(emptyList())
        private val _topics = MutableStateFlow<List<TrackedTopic>>(emptyList())
        private val _alerts = MutableStateFlow<List<LocalAlertRecord>>(emptyList())

        val recordedAlerts: List<LocalAlertRecord> get() = _alerts.value
        val monitorProgressUpdates = mutableListOf<MonitorProgressRecord>()

        override val pollingSettingsFlow: Flow<RadarPollingSettings> = _polling
        override val keywordRulesFlow: Flow<List<KeywordWatchRule>> = _rules
        override val trackedTopicsFlow: Flow<List<TrackedTopic>> = _topics
        override val alertRecordsFlow: Flow<List<LocalAlertRecord>> = _alerts
        override val unreadAlertCountFlow: Flow<Int> = _alerts.map { list -> list.count { !it.isRead } }

        override fun observeTrackedTopic(topicId: Long): Flow<TrackedTopic?> =
            _topics.map { list -> list.firstOrNull { it.topicId == topicId } }

        override suspend fun getPollingSettings(): RadarPollingSettings = _polling.value
        override suspend fun updatePollingSettings(transform: (RadarPollingSettings) -> RadarPollingSettings) {
            _polling.update(transform)
        }

        override suspend fun addKeywordRule(
            keyword: String,
            excludeWords: String,
            categorySlug: String,
            matchMode: KeywordMatchMode,
        ): Result<KeywordWatchRule> {
            val rule = KeywordWatchRule(
                id = (_rules.value.size + 1).toLong(),
                keyword = keyword,
                excludeWords = excludeWords,
                categorySlug = categorySlug,
                matchMode = matchMode,
            )
            _rules.update { it + rule }
            return Result.success(rule)
        }

        override suspend fun toggleKeywordRule(ruleId: Long, enabled: Boolean) = Unit
        override suspend fun deleteKeywordRule(ruleId: Long) = Unit

        override suspend fun trackTopic(
            topicId: Long,
            title: String,
            categorySlug: String,
            categoryName: String,
            authorName: String,
            currentMaxFloor: Int,
            totalPages: Int,
        ): TrackedTopic {
            val topic = TrackedTopic(
                topicId = topicId,
                title = title,
                categorySlug = categorySlug,
                categoryName = categoryName,
                authorName = authorName,
                lastKnownFloor = currentMaxFloor,
                lastKnownTotalPages = totalPages,
            )
            _topics.update { list -> list.filterNot { it.topicId == topicId } + topic }
            return topic
        }

        override suspend fun untrackTopic(topicId: Long) = Unit
        override suspend fun toggleTrackTopic(
            topicId: Long,
            title: String,
            categorySlug: String,
            categoryName: String,
            authorName: String,
            currentMaxFloor: Int,
            totalPages: Int,
        ): Boolean = true

        override suspend fun onTopicFloorSeen(topicId: Long, maxSeenFloor: Int, totalPages: Int) = Unit

        override suspend fun recordAlertIfAbsent(record: LocalAlertRecord): Boolean {
            if (_alerts.value.any { it.dedupKey == record.dedupKey }) return false
            _alerts.update { it + record }
            return true
        }

        override suspend fun markAlertRead(alertId: Long, read: Boolean) = Unit
        override suspend fun markAlertReadByDedupKey(dedupKey: String) = Unit
        override suspend fun markAlertsReadForTopic(topicId: Long) = Unit
        override suspend fun markAllAlertsRead() = Unit
        override suspend fun deleteAlert(alertId: Long) = Unit
        override suspend fun clearReadAlerts() = Unit
        override suspend fun clearAllAlerts() = Unit

        override suspend fun recordMonitorTopicProgress(
            topicId: Long,
            title: String?,
            categorySlug: String?,
            categoryName: String?,
            authorName: String?,
            newMaxFloor: Int,
            newTotalPages: Int,
            unreadDelta: Int,
            checkedAtEpochMillis: Long,
        ) {
            monitorProgressUpdates += MonitorProgressRecord(topicId, newMaxFloor, unreadDelta)
            _topics.update { list ->
                list.map { topic ->
                    if (topic.topicId == topicId) {
                        topic.copy(
                            lastKnownFloor = maxOf(topic.lastKnownFloor, newMaxFloor),
                            lastKnownTotalPages = maxOf(topic.lastKnownTotalPages, newTotalPages),
                            unreadNewReplies = topic.unreadNewReplies + unreadDelta,
                            lastCheckedEpochMillis = checkedAtEpochMillis,
                        )
                    } else {
                        topic
                    }
                }
            }
        }

        override suspend fun markTopicCheckedWithoutNewReplies(
            topicId: Long,
            totalPages: Int?,
            checkedAtEpochMillis: Long,
        ) = Unit
    }

    private class FakeRadarWatermarkStore : RadarWatermarkStore {
        var watermarks: RadarWatermarks = RadarWatermarks()
        override suspend fun getWatermarks(): RadarWatermarks = watermarks
        override suspend fun updateWatermarks(transform: (RadarWatermarks) -> RadarWatermarks): RadarWatermarks {
            watermarks = transform(watermarks)
            return watermarks
        }
    }

    private class FakeFleetRepo : FleetRepository {
        override val panelsFlow = MutableStateFlow<List<ProbePanelConfig>>(emptyList())
        override val snapshotsFlow = MutableStateFlow<List<ProbeServerSnapshot>>(emptyList())
        override val assetsFlow = MutableStateFlow<List<VpsAssetRecord>>(emptyList())
        override val monitorSettingsFlow = MutableStateFlow(FleetMonitorSettings())
        override val lastSyncEpochMillisFlow = MutableStateFlow(0L)
        override val isRefreshingFlow = MutableStateFlow(false)
        override val panelErrorsFlow = MutableStateFlow<Map<String, String>>(emptyMap())

        override suspend fun loadPersistedState() = Unit
        override suspend fun upsertPanel(config: ProbePanelConfig): ProbePanelConfig = config
        override suspend fun deletePanel(panelId: String) = Unit
        override suspend fun testPanelConnection(config: ProbePanelConfig): ProbeConnectivityResult =
            ProbeConnectivityResult(success = true)
        override suspend fun refreshAllPanels(): FleetRefreshSummary = FleetRefreshSummary(0, 0, emptyMap(), emptyList(), 0L)
        override suspend fun refreshPanel(panelId: String): Result<List<ProbeServerSnapshot>> = Result.success(emptyList())
        override suspend fun upsertAsset(asset: VpsAssetRecord): VpsAssetRecord = asset
        override suspend fun deleteAsset(assetId: String) = Unit
        override suspend fun linkAssetToProbe(assetId: String, probeKey: String?) = Unit
        override suspend fun updateMonitorSettings(settings: FleetMonitorSettings) {
            monitorSettingsFlow.value = settings
        }
        override suspend fun evaluateAlerts(
            today: LocalDate,
            nowEpochMillis: Long,
            fxRatesState: FxRatesState?,
            checkedPanels: Int?,
            failedPanels: Int,
        ): FleetMonitorCheckReport = FleetMonitorCheckReport()
    }

    private class FakeSshVaultRepo(
        initialServers: List<SshServerProfile>,
    ) : SshVaultRepository {
        override val serversFlow = MutableStateFlow(initialServers)
        override val customPresetsFlow = MutableStateFlow<List<CustomSshPreset>>(emptyList())
        override val recentRunsFlow = MutableStateFlow<List<SshExecutionRecord>>(emptyList())
        override suspend fun saveServer(draft: SshServerDraft): SshServerProfile = error("not used")
        override suspend fun deleteServer(serverId: String) = Unit
        override suspend fun decryptCredentials(profile: SshServerProfile): DecryptedSshCredentials = error("not used")
        override suspend fun updateHostKeyFingerprint(serverId: String, fingerprintSha256: String, algorithm: String?) = Unit
        override suspend fun markServerConnected(serverId: String, timestampMillis: Long) = Unit
        override suspend fun saveCustomPreset(preset: CustomSshPreset): CustomSshPreset = preset
        override suspend fun deleteCustomPreset(presetId: String) = Unit
        override suspend fun saveRunRecord(record: SshExecutionRecord) = Unit
        override suspend fun deleteRunRecord(runId: String) = Unit
        override suspend fun clearRunRecords() = Unit
    }

    private class FakeOverseasIntelRepo : OverseasIntelRepository {
        override val snapshot = MutableStateFlow(OverseasIntelSnapshot())
        override suspend fun loadFromCache(): List<OverseasDealOffer> = emptyList()
        override suspend fun refresh(query: String): Result<List<OverseasDealOffer>> = Result.success(emptyList())
        override suspend fun loadNextPage(query: String): Result<List<OverseasDealOffer>> = Result.success(emptyList())
        override suspend fun getOfferDetail(offerId: String, forceRefresh: Boolean): Result<OverseasOfferDetail> =
            Result.failure(UnsupportedOperationException())
        override suspend fun getRepostContent(offerId: String, forceRefresh: Boolean): Result<OverseasRepostContent> =
            Result.failure(UnsupportedOperationException())
        override suspend fun updateFilterConfig(config: OverseasOfferFilterConfig) {
            snapshot.update { it.copy(filterConfig = config) }
        }
    }

    private class FakeOverseasController(
        private val store: OverseasPromoPreferencesStore,
    ) : OverseasPromoMonitorController {
        override val settingsFlow: StateFlow<OverseasPromoMonitorSettings> get() = store.settingsFlow
        override val runtimeStatus = MutableStateFlow(OverseasPromoRuntimeStatus()).asStateFlow()
        override fun start() = Unit
        override fun stop() = Unit
        override fun onForegroundChanged(inForeground: Boolean) = Unit
        override fun triggerImmediateCheck() = Unit
        override suspend fun setNotificationsEnabled(enabled: Boolean) {
            store.setNotificationsEnabled(enabled)
        }
        override suspend fun updateSettings(
            transform: (OverseasPromoMonitorSettings) -> OverseasPromoMonitorSettings,
        ): OverseasPromoMonitorSettings = store.updateSettings(transform)
        override suspend fun checkNow(manualTrigger: Boolean): OverseasPromoPollOutcome =
            OverseasPromoPollOutcome.Completed()
        override suspend fun runBackgroundPollPass(): OverseasPromoPollOutcome =
            OverseasPromoPollOutcome.Completed()
    }

    private class FakeActivityController(
        private val store: ActivityPreferencesStore,
    ) : ActivityMonitorController {
        override val settingsFlow: StateFlow<ActivityMonitorSettings> get() = store.settingsFlow
        override val runtimeStatus = MutableStateFlow(ActivityMonitorRuntimeStatus()).asStateFlow()
        override fun start() = Unit
        override fun stop() = Unit
        override fun onForegroundChanged(inForeground: Boolean) = Unit
        override fun triggerImmediateCheck() = Unit
        override suspend fun setNotificationsEnabled(enabled: Boolean) {
            store.setNotificationsEnabled(enabled)
        }
        override suspend fun updateSettings(
            transform: (ActivityMonitorSettings) -> ActivityMonitorSettings,
        ): ActivityMonitorSettings = store.updateSettings(transform)
        override suspend fun checkNow(manualTrigger: Boolean): ActivityPollOutcome =
            ActivityPollOutcome.Completed()
        override suspend fun runBackgroundPollPass(): ActivityPollOutcome =
            ActivityPollOutcome.Completed()
    }

    private class FakeSettingsRepo : SettingsRepository {
        private val _settings = MutableStateFlow(AppSettings())
        override val settings: StateFlow<AppSettings> = _settings.asStateFlow()
        override val recentSearchQueries = MutableStateFlow<List<String>>(emptyList()).asStateFlow()
        override suspend fun setThemeMode(mode: ThemeMode) = Unit
        override suspend fun setPurePitchAmoled(enabled: Boolean) = Unit
        override suspend fun setUseDynamicColor(enabled: Boolean) = Unit
        override suspend fun setFontScale(scale: Float) = Unit
        override suspend fun setPreferRandomCheckIn(preferRandom: Boolean) = Unit
        override suspend fun setPinnedCategorySlugs(slugs: Set<String>) = Unit
        override suspend fun togglePinnedCategory(slug: String) = Unit
        override suspend fun setIncludeBlockedTopics(include: Boolean) = Unit
        override suspend fun setPreferRssFallback(preferRss: Boolean) = Unit
        override suspend fun setNodeImageApiKey(apiKey: String) = Unit
        override suspend fun setSeekMailApiKey(apiKey: String) {
            _settings.update { it.copy(seekMailApiKey = apiKey) }
        }
        override suspend fun setAutoCheckUpdates(enabled: Boolean) = Unit
        override suspend fun setIncludePrereleaseUpdates(enabled: Boolean) = Unit
        override suspend fun setIgnoredUpdateTag(tag: String) = Unit
        override suspend fun addRecentSearchQuery(query: String) = Unit
        override suspend fun removeRecentSearchQuery(query: String) = Unit
        override suspend fun clearRecentSearchQueries() = Unit
        override suspend fun exportSettingsForBackup(includeApiKeys: Boolean): AppSettingsBackupDto = AppSettingsBackupDto()
        override suspend fun restoreSettingsFromBackup(backup: AppSettingsBackupDto, merge: Boolean) = Unit
    }
}
