package com.nodeseek.app.data.remote

import android.annotation.SuppressLint
import android.content.Context
import android.content.ContextWrapper
import androidx.work.BackoffPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.testing.TestListenableWorkerBuilder
import com.nodeseek.app.data.local.SoftwareSettingsSecretCipher
import com.nodeseek.app.data.restock.RemotePushOverrideStore
import com.nodeseek.app.data.restock.RemoteRestockCoordinator
import com.nodeseek.app.data.restock.RestockNotificationHelper
import com.nodeseek.app.data.restock.RestockRepositoryImpl
import com.nodeseek.app.data.restock.RestockWorkManagerGateway
import com.nodeseek.app.data.restock.RestockWorkScheduler
import com.nodeseek.app.domain.alerts.NoOpAlertForwarder
import com.nodeseek.app.domain.restock.CloudHostHealthState
import com.nodeseek.app.domain.restock.CloudRestockHostSettings
import com.nodeseek.app.domain.restock.MerchantPanelType
import com.nodeseek.app.domain.restock.RemoteHostEnvProbe
import com.nodeseek.app.domain.restock.RemoteHostHealthCheckResult
import com.nodeseek.app.domain.restock.RemotePulledSnapshot
import com.nodeseek.app.domain.restock.RemoteRestockExecutionPort
import com.nodeseek.app.domain.restock.RemoteRestockSyncPayload
import com.nodeseek.app.domain.restock.RestockMonitorSettings
import com.nodeseek.app.domain.restock.RestockWatchItem
import com.nodeseek.app.domain.restock.StockAnalysisResult
import com.nodeseek.app.domain.ssh.CustomSshPreset
import com.nodeseek.app.domain.ssh.DecryptedSshCredentials
import com.nodeseek.app.domain.ssh.SshExecutionRecord
import com.nodeseek.app.domain.ssh.SshServerDraft
import com.nodeseek.app.domain.ssh.SshServerProfile
import com.nodeseek.app.domain.ssh.SshVaultRepository
import com.nodeseek.app.domain.tgcloud.TgCloudCoordinatorState
import com.nodeseek.app.domain.tgcloud.TgCloudHealthCheckResult
import com.nodeseek.app.domain.tgcloud.TgCloudHealthState
import com.nodeseek.app.domain.tgcloud.TgCloudHostSettings
import com.nodeseek.app.notifications.OtpWatchNotificationHelper
import com.nodeseek.app.notifications.PulseNotificationDispatcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class CloudHostHealthSchedulerAndWorkerTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("cloud_host_health_test").toFile()
        CloudHostHealthWorker.registerDependenciesProvider(null)
    }

    @After
    fun tearDown() {
        CloudHostHealthWorker.registerDependenciesProvider(null)
        tempDir.deleteRecursively()
    }

    private class RecordingGateway : CloudHostHealthWorkManagerGateway {
        data class EnqueueCall(
            val uniqueWorkName: String,
            val policy: ExistingPeriodicWorkPolicy,
            val request: PeriodicWorkRequest,
        )

        val enqueueCalls = mutableListOf<EnqueueCall>()
        val cancelCalls = mutableListOf<String>()

        override fun enqueueUniquePeriodicWork(
            uniqueWorkName: String,
            existingPeriodicWorkPolicy: ExistingPeriodicWorkPolicy,
            request: PeriodicWorkRequest,
        ) {
            enqueueCalls += EnqueueCall(uniqueWorkName, existingPeriodicWorkPolicy, request)
        }

        override fun cancelUniqueWork(uniqueWorkName: String) {
            cancelCalls += uniqueWorkName
        }
    }

    private class RecordingNotificationSink : CloudHostHealthNotificationSink {
        data class Posted(
            val notificationId: Int,
            val title: String,
            val summaryLine: String,
            val bigText: String,
            val openTelegramBotSettings: Boolean,
        )

        val posted = mutableListOf<Posted>()
        val cancelledIds = mutableListOf<Int>()

        override fun postOfflineFallbackNotification(
            notificationId: Int,
            title: String,
            summaryLine: String,
            bigText: String,
            openTelegramBotSettings: Boolean,
        ) {
            posted += Posted(notificationId, title, summaryLine, bigText, openTelegramBotSettings)
        }

        override fun cancelOfflineFallbackNotification(notificationId: Int) {
            cancelledIds += notificationId
        }
    }

    private class MinimalTestContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    @SuppressLint("RestrictedApi")
    @Test
    fun `CloudHostHealthScheduler schedules only when at least one cloud host is enabled and cancels immediately when both off`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val gateway = RecordingGateway()
            val scheduler = CloudHostHealthScheduler(gateway)

            val tgStateFlow = MutableStateFlow(TgCloudCoordinatorState())
            val restockSettingsFlow = MutableStateFlow(RestockMonitorSettings())

            scheduler.observe(
                scope = CoroutineScope(dispatcher),
                tgCloudStateFlow = tgStateFlow,
                restockSettingsFlow = restockSettingsFlow,
            )
            advanceUntilIdle()

            // Neither cloud host enabled -> 0 enqueues, cancels any stale unique work (zero overhead)
            assertEquals(0, gateway.enqueueCalls.size)
            assertEquals(listOf(CloudHostHealthScheduler.UNIQUE_WORK_NAME), gateway.cancelCalls)

            // Enable TG Cloud only -> registers ONE 4-hour periodic work with NetworkType.CONNECTED
            tgStateFlow.value = TgCloudCoordinatorState(
                settings = TgCloudHostSettings(
                    enabled = true,
                    hostedServerId = "vps-tg-1",
                    healthState = TgCloudHealthState.HEALTHY,
                ),
            )
            advanceUntilIdle()
            assertEquals(1, gateway.enqueueCalls.size)
            val req = gateway.enqueueCalls.single()
            assertEquals(CloudHostHealthScheduler.UNIQUE_WORK_NAME, req.uniqueWorkName)
            assertEquals(ExistingPeriodicWorkPolicy.KEEP, req.policy)
            assertEquals(TimeUnit.HOURS.toMillis(4L), req.request.workSpec.intervalDuration)
            assertEquals(TimeUnit.HOURS.toMillis(4L), req.request.workSpec.initialDelay)
            assertEquals(NetworkType.CONNECTED, req.request.workSpec.constraints.requiredNetworkType)
            assertEquals(BackoffPolicy.EXPONENTIAL, req.request.workSpec.backoffPolicy)

            // Also enable Restock Cloud -> stays scheduled without churning WorkManager
            restockSettingsFlow.value = RestockMonitorSettings(
                cloudHost = CloudRestockHostSettings(
                    enabled = true,
                    hostedServerId = "vps-restock-2",
                    healthState = CloudHostHealthState.HEALTHY,
                ),
            )
            advanceUntilIdle()
            assertEquals(1, gateway.enqueueCalls.size)
            assertEquals(1, gateway.cancelCalls.size)

            // Disable TG Cloud while Restock Cloud stays enabled -> MUST remain scheduled
            tgStateFlow.value = TgCloudCoordinatorState()
            advanceUntilIdle()
            assertEquals(1, gateway.enqueueCalls.size)
            assertEquals(1, gateway.cancelCalls.size)

            // Unbind Restock Cloud (enabled=true but hostedServerId=null) -> IMMEDIATELY cancels unique work
            restockSettingsFlow.value = RestockMonitorSettings(
                cloudHost = CloudRestockHostSettings(
                    enabled = true,
                    hostedServerId = null,
                    healthState = CloudHostHealthState.UNCONFIGURED,
                ),
            )
            advanceUntilIdle()
            assertEquals(2, gateway.cancelCalls.size)
            assertEquals(CloudHostHealthScheduler.UNIQUE_WORK_NAME, gateway.cancelCalls.last())

            // Re-enable Restock Cloud in OFFLINE_FALLBACK state -> MUST stay scheduled to detect recovery!
            restockSettingsFlow.value = RestockMonitorSettings(
                cloudHost = CloudRestockHostSettings(
                    enabled = true,
                    hostedServerId = "vps-restock-2",
                    healthState = CloudHostHealthState.OFFLINE_FALLBACK,
                ),
            )
            advanceUntilIdle()
            assertEquals(2, gateway.enqueueCalls.size)

            // Disable Restock Cloud -> immediately cancels
            restockSettingsFlow.value = RestockMonitorSettings()
            advanceUntilIdle()
            assertEquals(3, gateway.cancelCalls.size)
            scheduler.stopObserving()
        }

    @Test
    fun `CloudHostHealthScheduler observeHydrated awaits disk hydration before cancelling on cold start`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val gateway = RecordingGateway()
            val scheduler = CloudHostHealthScheduler(gateway)

            val tgStateFlow = MutableStateFlow(TgCloudCoordinatorState())
            val restockSettingsFlow = MutableStateFlow(RestockMonitorSettings())
            val hydrationGate = CompletableDeferred<Unit>()

            scheduler.observeHydrated(
                scope = CoroutineScope(dispatcher),
                hydrate = {
                    hydrationGate.await()
                    tgStateFlow.value = TgCloudCoordinatorState(
                        settings = TgCloudHostSettings(
                            enabled = true,
                            hostedServerId = "vps-1",
                            healthState = TgCloudHealthState.HEALTHY,
                        ),
                    )
                },
                tgCloudStateFlow = tgStateFlow,
                restockSettingsFlow = restockSettingsFlow,
            )
            runCurrent()

            // Before hydration finishes: zero premature cancel calls!
            assertEquals(0, gateway.cancelCalls.size)
            assertEquals(0, gateway.enqueueCalls.size)

            hydrationGate.complete(Unit)
            advanceUntilIdle()

            assertEquals(0, gateway.cancelCalls.size)
            assertEquals(1, gateway.enqueueCalls.size)
            scheduler.stopObserving()
        }

    @Test
    fun `CloudHostHealthRunner detects offline fallback, restores local schedulers, deduplicates per wave across restarts, and re-notifies after recovery`() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val waveFile = File(tempDir, CloudHostOfflineWaveStore.STORE_FILE_NAME)
            val notificationSink = RecordingNotificationSink()

            var tgSettings = TgCloudHostSettings(
                enabled = true,
                hostedServerId = "vps-jp-1",
                hostedServerAlias = "JP-Tokyo",
                healthState = TgCloudHealthState.HEALTHY,
            )
            var tgReachable = false
            var localFallbackResyncCalls = 0

            fun buildRunner(): CloudHostHealthRunner = CloudHostHealthRunner(
                CloudHostHealthDependencies(
                    tgCloudSettingsProvider = { tgSettings },
                    tgCloudHealthChecker = {
                        if (tgReachable) {
                            tgSettings = tgSettings.copy(
                                healthState = TgCloudHealthState.HEALTHY,
                                lastErrorSummary = null,
                            )
                            Result.success(TgCloudHealthCheckResult(reachable = true, daemonRunning = true))
                        } else {
                            tgSettings = tgSettings.copy(
                                healthState = TgCloudHealthState.OFFLINE_FALLBACK,
                                lastErrorSummary = "SSH timeout https://api.telegram.org/bot123456:SuperSecretLeak/sendMessage",
                            )
                            Result.failure(IOException("SSH timeout"))
                        }
                    },
                    syncLocalFallbackSchedulers = { localFallbackResyncCalls += 1 },
                    notificationSink = notificationSink,
                    // Fresh store instance every run to simulate process kills between 4-hour wakeups!
                    waveStore = CloudHostOfflineWaveStore(waveFile, ioDispatcher = dispatcher),
                ),
            )

            // Wave #1: HEALTHY -> OFFLINE_FALLBACK -> notifies ONCE, syncs local fallback, redacts secret
            val wave1 = buildRunner().runOnce()
            assertTrue(wave1.tgCloudChecked)
            assertEquals(false, wave1.tgCloudHealthy)
            assertTrue(wave1.tgCloudEnteredOfflineFallback)
            assertTrue(wave1.localFallbackResynced)
            assertEquals(1, wave1.notificationsDispatchedCount)
            assertEquals(1, localFallbackResyncCalls)
            assertEquals(1, notificationSink.posted.size)
            val firstNotif = notificationSink.posted.single()
            assertEquals(PulseNotificationDispatcher.ID_CLOUD_HOST_TG_OFFLINE, firstNotif.notificationId)
            assertTrue(firstNotif.title.contains("JP-Tokyo"))
            assertTrue(firstNotif.openTelegramBotSettings)
            assertFalse(
                "Notification reason must not leak bot token",
                firstNotif.bigText.contains("SuperSecretLeak"),
            )

            // 4 hours later (new process, still offline) -> MUST NOT spam another notification!
            val stillOffline = buildRunner().runOnce()
            assertTrue(stillOffline.tgCloudChecked)
            assertEquals(false, stillOffline.tgCloudHealthy)
            assertFalse(stillOffline.tgCloudEnteredOfflineFallback)
            assertEquals(0, stillOffline.notificationsDispatchedCount)
            assertEquals(1, notificationSink.posted.size)
            assertEquals(2, localFallbackResyncCalls)

            // 4 hours later: VPS recovers online -> clears dedup wave, cancels notification, re-syncs local schedulers
            tgReachable = true
            val recovered = buildRunner().runOnce()
            assertTrue(recovered.tgCloudChecked)
            assertEquals(true, recovered.tgCloudHealthy)
            assertFalse(recovered.tgCloudEnteredOfflineFallback)
            assertEquals(0, recovered.notificationsDispatchedCount)
            assertTrue(recovered.localFallbackResynced)
            assertEquals(3, localFallbackResyncCalls)
            assertTrue(PulseNotificationDispatcher.ID_CLOUD_HOST_TG_OFFLINE in notificationSink.cancelledIds)
            assertEquals(
                null,
                CloudHostOfflineWaveStore(waveFile, ioDispatcher = dispatcher)
                    .getNotifiedServerId(CloudHostDaemonKind.TG_CLOUD),
            )

            // Wave #2: VPS crashes again -> MUST notify ONCE for the new wave!
            tgReachable = false
            val wave2 = buildRunner().runOnce()
            assertTrue(wave2.tgCloudEnteredOfflineFallback)
            assertEquals(1, wave2.notificationsDispatchedCount)
            assertEquals(2, notificationSink.posted.size)

            // Edge case: user recovers in foreground (healthState becomes HEALTHY without running worker)
            // -> wave store still has "vps-jp-1", then later VPS goes offline in background -> Wave #3 MUST notify!
            tgSettings = tgSettings.copy(healthState = TgCloudHealthState.HEALTHY, lastErrorSummary = null)
            val wave3 = buildRunner().runOnce()
            assertTrue(wave3.tgCloudEnteredOfflineFallback)
            assertEquals(1, wave3.notificationsDispatchedCount)
            assertEquals(3, notificationSink.posted.size)
        }

    @Test
    fun `CloudHostHealthRunner coalesces notification on shared offline VPS and self-cancels when both disabled`() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val waveFile = File(tempDir, "shared_wave.json")
            val notificationSink = RecordingNotificationSink()

            var tgSettings = TgCloudHostSettings(
                enabled = true,
                hostedServerId = "vps-shared",
                hostedServerAlias = "DMIT-LAX",
                healthState = TgCloudHealthState.HEALTHY,
            )
            var restockSettings = CloudRestockHostSettings(
                enabled = true,
                hostedServerId = "vps-shared",
                hostedServerAliasSnapshot = "DMIT-LAX",
                healthState = CloudHostHealthState.HEALTHY,
            )
            var cancelCalls = 0
            var resyncCalls = 0

            val runner = CloudHostHealthRunner(
                CloudHostHealthDependencies(
                    tgCloudSettingsProvider = { tgSettings },
                    tgCloudHealthChecker = {
                        tgSettings = tgSettings.copy(
                            healthState = TgCloudHealthState.OFFLINE_FALLBACK,
                            lastErrorSummary = "Connection refused",
                        )
                        Result.failure(IOException("Connection refused"))
                    },
                    restockCloudSettingsProvider = { restockSettings },
                    restockCloudHealthChecker = {
                        restockSettings = restockSettings.copy(
                            healthState = CloudHostHealthState.OFFLINE_FALLBACK,
                            lastErrorSummary = "Connection refused",
                        )
                        Result.failure(IOException("Connection refused"))
                    },
                    syncLocalFallbackSchedulers = { resyncCalls += 1 },
                    notificationSink = notificationSink,
                    waveStore = CloudHostOfflineWaveStore(waveFile, ioDispatcher = dispatcher),
                    cancelPeriodicScheduleIfBothDisabled = { cancelCalls += 1 },
                ),
            )

            // Both daemons go offline on the same VPS -> ONE coalesced notification!
            val sharedOffline = runner.runOnce()
            assertTrue(sharedOffline.tgCloudEnteredOfflineFallback)
            assertTrue(sharedOffline.restockCloudEnteredOfflineFallback)
            assertEquals(1, sharedOffline.notificationsDispatchedCount)
            assertEquals(1, notificationSink.posted.size)
            assertEquals(
                PulseNotificationDispatcher.ID_CLOUD_HOST_SHARED_OFFLINE,
                notificationSink.posted.single().notificationId,
            )
            assertEquals(1, resyncCalls)
            assertEquals(0, cancelCalls)

            // Both daemons disabled -> worker self-cancels periodic schedule and clears notifications
            tgSettings = TgCloudHostSettings()
            restockSettings = CloudRestockHostSettings()
            val disabledPass = runner.runOnce()
            assertTrue(disabledPass.selfCancelledBecauseDisabled)
            assertEquals(1, cancelCalls)
            assertEquals(0, disabledPass.notificationsDispatchedCount)
            assertTrue(PulseNotificationDispatcher.ID_CLOUD_HOST_SHARED_OFFLINE in notificationSink.cancelledIds)
        }

    @Test
    fun `CloudHostHealthWorker executes registered cold-start provider and retries on UninitializedPropertyAccessException`() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val waveFile = File(tempDir, "worker_cold_start.json")
            val notificationSink = RecordingNotificationSink()
            var restockCloud = CloudRestockHostSettings(
                enabled = true,
                hostedServerId = "vps-restock-9",
                hostedServerAliasSnapshot = "RackNerd-SJ",
                healthState = CloudHostHealthState.HEALTHY,
            )
            var resyncInvoked = false

            CloudHostHealthWorker.registerDependenciesProvider {
                CloudHostHealthDependencies(
                    restockCloudSettingsProvider = { restockCloud },
                    restockCloudHealthChecker = {
                        restockCloud = restockCloud.copy(
                            healthState = CloudHostHealthState.OFFLINE_FALLBACK,
                            lastErrorSummary = "远端补货守护进程已停止",
                        )
                        Result.success(
                            RemoteHostHealthCheckResult(
                                reachable = true,
                                daemonRunning = false,
                                errorSummary = "远端补货守护进程已停止",
                            ),
                        )
                    },
                    syncLocalFallbackSchedulers = { resyncInvoked = true },
                    notificationSink = notificationSink,
                    waveStore = CloudHostOfflineWaveStore(waveFile, ioDispatcher = dispatcher),
                )
            }

            val worker = TestListenableWorkerBuilder<CloudHostHealthWorker>(MinimalTestContext()).build()
            assertEquals(ListenableWorker.Result.success(), worker.doWork())
            assertTrue(resyncInvoked)
            assertEquals(1, notificationSink.posted.size)
            assertEquals(
                PulseNotificationDispatcher.ID_CLOUD_HOST_RESTOCK_OFFLINE,
                notificationSink.posted.single().notificationId,
            )
            assertFalse(notificationSink.posted.single().openTelegramBotSettings)

            // Early ContentProvider cold-start before Application.onCreate() sets container -> bounded retry
            CloudHostHealthWorker.registerDependenciesProvider {
                throw UninitializedPropertyAccessException("container not initialized")
            }
            val earlyWorker = TestListenableWorkerBuilder<CloudHostHealthWorker>(MinimalTestContext()).build()
            assertEquals(ListenableWorker.Result.retry(), earlyWorker.doWork())
        }

    @Test
    fun `real RemoteRestockCoordinator background probe restores local RestockWorkScheduler without duplicate legacy notification`() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val restockRepo = RestockRepositoryImpl(
                storeFile = File(tempDir, "restock_bg_fallback.json"),
                ioDispatcher = dispatcher,
            )
            val pushOverrideStore = RemotePushOverrideStore(
                storeFile = File(tempDir, "restock_override.json"),
                secretCipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey()),
                ioDispatcher = dispatcher,
            )
            val fakeVault = object : SshVaultRepository {
                override val serversFlow = MutableStateFlow(
                    listOf(SshServerProfile(id = "vps-restock-1", alias = "SG-Restock", host = "203.0.113.10")),
                )
                override val customPresetsFlow = MutableStateFlow<List<CustomSshPreset>>(emptyList())
                override val recentRunsFlow = MutableStateFlow<List<SshExecutionRecord>>(emptyList())
                override suspend fun ensureLoaded() = Unit
                override suspend fun saveServer(draft: SshServerDraft): SshServerProfile = error("unused")
                override suspend fun deleteServer(serverId: String) = Unit
                override suspend fun decryptCredentials(profile: SshServerProfile): DecryptedSshCredentials =
                    DecryptedSshCredentials(secret = "")
                override suspend fun updateHostKeyFingerprint(
                    serverId: String,
                    fingerprintSha256: String,
                    algorithm: String?,
                ) = Unit
                override suspend fun markServerConnected(serverId: String, connectedAtEpochMillis: Long) = Unit
                override suspend fun updateServerConnectionMode(
                    serverId: String,
                    mode: com.nodeseek.app.domain.ssh.SshConnectionMode,
                ) = Unit
                override suspend fun saveCustomPreset(preset: CustomSshPreset): CustomSshPreset = preset
                override suspend fun deleteCustomPreset(presetId: String) = Unit
                override suspend fun saveRunRecord(record: SshExecutionRecord) = Unit
                override suspend fun deleteRunRecord(runId: String) = Unit
                override suspend fun clearRunRecords() = Unit
            }
            var legacyRestockFallbackNotifCalls = 0
            val legacyRestockNotifier = object : RestockNotificationHelper(MinimalTestContext()) {
                override fun ensureChannel() = Unit
                override fun hasPostNotificationsPermission(): Boolean = true
                override fun postCloudHostOfflineFallbackNotification(serverAlias: String, reason: String) {
                    legacyRestockFallbackNotifCalls += 1
                }
                override fun cancelCloudHostOfflineFallbackNotification() = Unit
            }
            var remoteHealthy = false
            val fakePort = object : RemoteRestockExecutionPort {
                override val isAvailable: Boolean = true
                override suspend fun probeEnvironment(serverId: String): Result<RemoteHostEnvProbe> =
                    Result.success(RemoteHostEnvProbe(python3Available = true, isDaemonRunning = true))
                override suspend fun deployLoopbackFlareSolverr(serverId: String): Result<Unit> =
                    Result.success(Unit)
                override suspend fun deployOrUpgrade(serverId: String, payload: RemoteRestockSyncPayload): Result<RemoteHostEnvProbe> =
                    Result.success(RemoteHostEnvProbe(python3Available = true, isDaemonRunning = true))
                override suspend fun pushConfigAndReload(serverId: String, payload: RemoteRestockSyncPayload): Result<Unit> =
                    Result.success(Unit)
                override suspend fun pullStateAndEvents(serverId: String, afterEpochMillis: Long): Result<RemotePulledSnapshot> =
                    Result.success(RemotePulledSnapshot(daemonRunning = remoteHealthy))
                override suspend fun checkHealth(serverId: String, afterEpochMillis: Long): Result<RemoteHostHealthCheckResult> =
                    if (remoteHealthy) {
                        Result.success(RemoteHostHealthCheckResult(reachable = true, daemonRunning = true))
                    } else {
                        Result.failure(IOException("SSH connection timed out"))
                    }
                override suspend fun sendRemoteTestPush(serverId: String, payload: RemoteRestockSyncPayload): Result<Unit> =
                    Result.success(Unit)
                override suspend fun probeUrlViaRemote(
                    serverId: String,
                    rawUrl: String,
                    customInStockKeyword: String,
                    customOutOfStockKeyword: String,
                    flareSolverrEnabled: Boolean,
                    flareSolverrUrl: String,
                    flareSolverrTimeoutMillis: Int,
                ): Result<StockAnalysisResult> = Result.failure(UnsupportedOperationException("unused"))
                override suspend fun migrateHost(fromServerId: String?, toServerId: String, payload: RemoteRestockSyncPayload): Result<RemoteHostEnvProbe> =
                    Result.success(RemoteHostEnvProbe(python3Available = true, isDaemonRunning = true))
                override suspend fun uninstallAndWipe(serverId: String): Result<Unit> = Result.success(Unit)
            }

            // Seed an enabled watch item and HEALTHY cloud host (local WorkManager is paused)
            restockRepo.addOrUpdateWatch(
                RestockWatchItem(
                    id = "w-1",
                    title = "SG KVM",
                    rawUrl = "https://shop.example.com/cart.php?a=add&pid=1",
                    resolvedOrderUrl = "https://shop.example.com/cart.php?a=add&pid=1",
                    panelType = MerchantPanelType.WHMCS,
                    isEnabled = true,
                ),
            )
            restockRepo.updateSettings {
                it.copy(
                    isMonitorEnabled = true,
                    cloudHost = CloudRestockHostSettings(
                        enabled = true,
                        hostedServerId = "vps-restock-1",
                        hostedServerAliasSnapshot = "SG-Restock",
                        healthState = CloudHostHealthState.HEALTHY,
                    ),
                )
            }

            val coordinator = RemoteRestockCoordinator(
                restockRepository = restockRepo,
                remotePushOverrideStore = pushOverrideStore,
                alertForwarder = NoOpAlertForwarder,
                sshVaultRepository = fakeVault,
                executionPort = fakePort,
                notificationHelper = legacyRestockNotifier,
                scope = backgroundScope,
            )

            val restockWorkEnqueues = mutableListOf<String>()
            val restockWorkCancels = mutableListOf<String>()
            val restockWorkScheduler = RestockWorkScheduler(
                object : RestockWorkManagerGateway {
                    override fun enqueueUniquePeriodicWork(
                        uniqueWorkName: String,
                        existingPeriodicWorkPolicy: ExistingPeriodicWorkPolicy,
                        request: PeriodicWorkRequest,
                    ) {
                        restockWorkEnqueues += uniqueWorkName
                    }

                    override fun cancelUniqueWork(uniqueWorkName: String) {
                        restockWorkCancels += uniqueWorkName
                    }
                },
            )
            val notificationSink = RecordingNotificationSink()
            val waveStore = CloudHostOfflineWaveStore(File(tempDir, "real_restock_wave.json"), ioDispatcher = dispatcher)

            val runner = CloudHostHealthRunner(
                CloudHostHealthDependencies(
                    restockCloudSettingsProvider = { restockRepo.getSettingsSnapshot().cloudHost },
                    restockCloudHealthChecker = {
                        coordinator.onAppLaunchOrForegroundCheck(
                            force = true,
                            notifyOfflineFallback = false,
                        )
                    },
                    syncLocalFallbackSchedulers = {
                        val settings = restockRepo.getSettingsSnapshot()
                        val hasWatches = restockRepo.getWatchItemsSnapshot().any { it.isEnabled }
                        restockWorkScheduler.sync(settings = settings, hasEnabledWatches = hasWatches)
                    },
                    notificationSink = notificationSink,
                    waveStore = waveStore,
                ),
            )

            // Before probe: local restock polling is paused because cloud is HEALTHY
            assertFalse(RestockWorkScheduler.shouldSchedule(restockRepo.getSettingsSnapshot(), hasEnabledWatches = true))

            // Background probe fails -> switches to OFFLINE_FALLBACK, resumes local RestockWorkScheduler,
            // dispatches ONE PulseNotificationDispatcher notification, and ZERO duplicate legacy RestockNotificationHelper popups!
            val summary = runner.runOnce()
            assertTrue(summary.restockCloudChecked)
            assertEquals(false, summary.restockCloudHealthy)
            assertTrue(summary.restockCloudEnteredOfflineFallback)
            assertEquals(CloudHostHealthState.OFFLINE_FALLBACK, restockRepo.getSettingsSnapshot().cloudHost.healthState)
            assertEquals(1, restockWorkEnqueues.size)
            assertEquals(RestockWorkScheduler.UNIQUE_WORK_NAME, restockWorkEnqueues.single())
            assertEquals(1, notificationSink.posted.size)
            assertEquals(0, legacyRestockFallbackNotifCalls)

            // VPS recovers -> re-pauses local RestockWorkScheduler and cancels offline notification
            remoteHealthy = true
            val recoverSummary = runner.runOnce()
            assertEquals(true, recoverSummary.restockCloudHealthy)
            assertEquals(CloudHostHealthState.HEALTHY, restockRepo.getSettingsSnapshot().cloudHost.healthState)
            assertEquals(1, restockWorkCancels.size)
            assertTrue(PulseNotificationDispatcher.ID_CLOUD_HOST_RESTOCK_OFFLINE in notificationSink.cancelledIds)
            restockRepo.close()
        }

    @Test
    fun `cloud host notification IDs stay distinct and outside OtpWatchNotificationHelper 90000-99999 band`() {
        val ids = setOf(
            PulseNotificationDispatcher.ID_CLOUD_HOST_TG_OFFLINE,
            PulseNotificationDispatcher.ID_CLOUD_HOST_RESTOCK_OFFLINE,
            PulseNotificationDispatcher.ID_CLOUD_HOST_SHARED_OFFLINE,
        )
        assertEquals(3, ids.size)
        for (id in ids) {
            assertTrue("Expected ID $id >= 100_000", id >= 100_000)
            assertTrue(id != OtpWatchNotificationHelper.ID_OTP_WATCH_ONGOING)
            assertTrue(id != OtpWatchNotificationHelper.ID_OTP_WATCH_TIMED_OUT)
        }
    }
}
