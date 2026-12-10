package com.nodeseek.app.restock

import android.content.Context
import android.content.ContextWrapper
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequest
import com.nodeseek.app.data.local.SoftwareSettingsSecretCipher
import com.nodeseek.app.data.restock.RemotePushOverrideStore
import com.nodeseek.app.data.restock.RemoteRestockCoordinator
import com.nodeseek.app.data.restock.RestockMonitorControllerImpl
import com.nodeseek.app.data.restock.RestockNotificationHelper
import com.nodeseek.app.data.restock.RestockRepositoryImpl
import com.nodeseek.app.data.restock.RestockWorkManagerGateway
import com.nodeseek.app.data.restock.RestockWorkScheduler
import com.nodeseek.app.data.restock.StockPageAnalyzer
import com.nodeseek.app.data.restock.remote.RemoteRestockDaemonScriptBuilder
import com.nodeseek.app.domain.alerts.AlertForwarder
import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.alerts.BarkForwardConfig
import com.nodeseek.app.domain.alerts.ChannelDeliveryResult
import com.nodeseek.app.domain.alerts.ForwardableAlertEvent
import com.nodeseek.app.domain.alerts.TelegramForwardConfig
import com.nodeseek.app.domain.alerts.WebhookForwardConfig
import com.nodeseek.app.domain.fleet.FleetMonitorCheckReport
import com.nodeseek.app.domain.fleet.FleetMonitorSettings
import com.nodeseek.app.domain.fleet.FleetRefreshSummary
import com.nodeseek.app.domain.fleet.FleetRepository
import com.nodeseek.app.domain.fleet.ProbeConnectivityResult
import com.nodeseek.app.domain.fleet.ProbePanelConfig
import com.nodeseek.app.domain.fleet.ProbeServerSnapshot
import com.nodeseek.app.domain.fleet.VpsAssetRecord
import com.nodeseek.app.domain.restock.CloudFlareSolverrMode
import com.nodeseek.app.domain.restock.CloudHeartbeatDigestMode
import com.nodeseek.app.domain.restock.CloudHostHealthState
import com.nodeseek.app.domain.restock.CloudRestockHostSettings
import com.nodeseek.app.domain.restock.MerchantPanelType
import com.nodeseek.app.domain.restock.RemoteHostEnvProbe
import com.nodeseek.app.domain.restock.RemoteHostHealthCheckResult
import com.nodeseek.app.domain.restock.RemotePulledSnapshot
import com.nodeseek.app.domain.restock.RemoteRestockExecutionPort
import com.nodeseek.app.domain.restock.RemoteRestockSyncPayload
import com.nodeseek.app.domain.restock.RemoteWatchStatusSnapshot
import com.nodeseek.app.domain.restock.RestockBackgroundPollOutcome
import com.nodeseek.app.domain.restock.RestockEventRecord
import com.nodeseek.app.domain.restock.RestockMonitorSettings
import com.nodeseek.app.domain.restock.RestockStockStatus
import com.nodeseek.app.domain.restock.RestockWatchDraft
import com.nodeseek.app.domain.restock.RestockWatchItem
import com.nodeseek.app.domain.restock.StockAnalysisResult
import com.nodeseek.app.domain.ssh.CustomSshPreset
import com.nodeseek.app.domain.ssh.DecryptedSshCredentials
import com.nodeseek.app.domain.ssh.SshExecutionRecord
import com.nodeseek.app.domain.ssh.SshServerDraft
import com.nodeseek.app.domain.ssh.SshServerProfile
import com.nodeseek.app.domain.ssh.SshVaultRepository
import com.nodeseek.app.data.valuation.FxRatesState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.LocalDate

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteRestockCoreStateTest {

    private lateinit var tempDir: File
    private var fakeClockMillis: Long = 1_760_000_000_000L

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("remote_restock_core_test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private class FakeAppContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    private class RecordingNotificationHelper : RestockNotificationHelper(FakeAppContext()) {
        val offlineFallbackNotifications = mutableListOf<Pair<String, String>>()
        var cancelOfflineFallbackCount = 0

        override fun ensureChannel() = Unit
        override fun hasPostNotificationsPermission(): Boolean = true

        override fun postCloudHostOfflineFallbackNotification(serverAlias: String, reason: String) {
            offlineFallbackNotifications.add(serverAlias to reason)
        }

        override fun cancelCloudHostOfflineFallbackNotification() {
            cancelOfflineFallbackCount += 1
        }
    }

    private class RecordingWorkManagerGateway : RestockWorkManagerGateway {
        val enqueueCalls = mutableListOf<String>()
        val cancelCalls = mutableListOf<String>()

        override fun enqueueUniquePeriodicWork(
            uniqueWorkName: String,
            existingPeriodicWorkPolicy: ExistingPeriodicWorkPolicy,
            request: PeriodicWorkRequest,
        ) {
            enqueueCalls.add(uniqueWorkName)
        }

        override fun cancelUniqueWork(uniqueWorkName: String) {
            cancelCalls.add(uniqueWorkName)
        }
    }

    private class FakeAlertForwarder(
        initial: AlertForwardingConfig = AlertForwardingConfig(),
    ) : AlertForwarder {
        private val _configFlow = MutableStateFlow(initial)
        override val configFlow: StateFlow<AlertForwardingConfig> = _configFlow.asStateFlow()

        override suspend fun updateConfig(transform: (AlertForwardingConfig) -> AlertForwardingConfig) {
            _configFlow.update(transform)
        }

        override suspend fun forward(event: ForwardableAlertEvent): List<ChannelDeliveryResult> = emptyList()
        override suspend fun sendTestAlert(): List<ChannelDeliveryResult> = emptyList()
    }

    private class FakeSshVaultRepository(
        initialServers: List<SshServerProfile> = emptyList(),
    ) : SshVaultRepository {
        val mutableServers = MutableStateFlow(initialServers)
        override val serversFlow: StateFlow<List<SshServerProfile>> = mutableServers.asStateFlow()
        override val customPresetsFlow: StateFlow<List<CustomSshPreset>> =
            MutableStateFlow<List<CustomSshPreset>>(emptyList()).asStateFlow()
        override val recentRunsFlow: StateFlow<List<SshExecutionRecord>> =
            MutableStateFlow<List<SshExecutionRecord>>(emptyList()).asStateFlow()

        override suspend fun saveServer(draft: SshServerDraft): SshServerProfile = error("unused")
        override suspend fun deleteServer(serverId: String) = Unit
        override suspend fun decryptCredentials(profile: SshServerProfile): DecryptedSshCredentials =
            DecryptedSshCredentials(secret = "secret")
        override suspend fun updateHostKeyFingerprint(serverId: String, fingerprintSha256: String, algorithm: String?) = Unit
        override suspend fun markServerConnected(serverId: String, timestampMillis: Long) = Unit
        override suspend fun saveCustomPreset(preset: CustomSshPreset): CustomSshPreset = preset
        override suspend fun deleteCustomPreset(presetId: String) = Unit
        override suspend fun saveRunRecord(record: SshExecutionRecord) = Unit
        override suspend fun deleteRunRecord(runId: String) = Unit
        override suspend fun clearRunRecords() = Unit
    }

    private class FakeFleetRepository(
        initialSnapshots: List<ProbeServerSnapshot> = emptyList(),
    ) : FleetRepository {
        val mutableSnapshots = MutableStateFlow(initialSnapshots)
        override val panelsFlow: StateFlow<List<ProbePanelConfig>> = MutableStateFlow<List<ProbePanelConfig>>(emptyList()).asStateFlow()
        override val snapshotsFlow: StateFlow<List<ProbeServerSnapshot>> = mutableSnapshots.asStateFlow()
        override val assetsFlow: StateFlow<List<VpsAssetRecord>> = MutableStateFlow<List<VpsAssetRecord>>(emptyList()).asStateFlow()
        override val monitorSettingsFlow: StateFlow<FleetMonitorSettings> = MutableStateFlow(FleetMonitorSettings()).asStateFlow()
        override val lastSyncEpochMillisFlow: StateFlow<Long> = MutableStateFlow(0L).asStateFlow()
        override val isRefreshingFlow: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
        override val panelErrorsFlow: StateFlow<Map<String, String>> = MutableStateFlow<Map<String, String>>(emptyMap()).asStateFlow()

        override suspend fun loadPersistedState() = Unit
        override suspend fun upsertPanel(config: ProbePanelConfig): ProbePanelConfig = config
        override suspend fun deletePanel(panelId: String) = Unit
        override suspend fun testPanelConnection(config: ProbePanelConfig): ProbeConnectivityResult =
            ProbeConnectivityResult(success = true)
        override suspend fun refreshAllPanels(): FleetRefreshSummary =
            FleetRefreshSummary(0, 0, emptyMap(), mutableSnapshots.value, 0L)
        override suspend fun refreshPanel(panelId: String): Result<List<ProbeServerSnapshot>> =
            Result.success(mutableSnapshots.value)
        override suspend fun upsertAsset(asset: VpsAssetRecord): VpsAssetRecord = asset
        override suspend fun deleteAsset(assetId: String) = Unit
        override suspend fun linkAssetToProbe(assetId: String, probeKey: String?) = Unit
        override suspend fun updateMonitorSettings(settings: FleetMonitorSettings) = Unit
        override suspend fun evaluateAlerts(
            today: LocalDate,
            nowEpochMillis: Long,
            fxRatesState: FxRatesState?,
            checkedPanels: Int?,
            failedPanels: Int,
        ): FleetMonitorCheckReport = FleetMonitorCheckReport()
    }

    private class FakeRemoteExecutionPort : RemoteRestockExecutionPort {
        data class PushCall(val serverId: String, val payload: RemoteRestockSyncPayload)
        data class RemoteProbeCall(
            val serverId: String,
            val rawUrl: String,
            val flareSolverrEnabled: Boolean,
            val flareSolverrUrl: String,
            val flareSolverrTimeoutMillis: Int,
        )

        val pushCalls = mutableListOf<PushCall>()
        val healthCheckCalls = mutableListOf<Pair<String, Long>>()
        val remoteProbeCalls = mutableListOf<RemoteProbeCall>()
        val deployCalls = mutableListOf<PushCall>()
        val migrateCalls = mutableListOf<Triple<String?, String, RemoteRestockSyncPayload>>()
        val uninstallCalls = mutableListOf<String>()

        var nextPushResult: Result<Unit> = Result.success(Unit)
        var nextHealthResult: Result<RemoteHostHealthCheckResult> = Result.success(
            RemoteHostHealthCheckResult(
                reachable = true,
                daemonRunning = true,
                keepAliveModeLabel = "systemd",
                lastHeartbeatEpochMillis = 1_760_000_010_000L,
                pulledSnapshot = RemotePulledSnapshot(
                    daemonRunning = true,
                    keepAliveModeLabel = "systemd",
                    lastHeartbeatEpochMillis = 1_760_000_010_000L,
                ),
            ),
        )
        var nextProbeUrlResult: Result<StockAnalysisResult> = Result.success(
            StockAnalysisResult(
                rawUrl = "https://cf-merchant.example/cart.php?a=add&pid=77",
                resolvedOrderUrl = "https://cf-merchant.example/cart.php?a=add&pid=77",
                finalUrl = "https://cf-merchant.example/cart.php?a=add&pid=77",
                httpStatusCode = 200,
                panelType = MerchantPanelType.WHMCS,
                stockStatus = RestockStockStatus.IN_STOCK,
                detectedTitle = "CF Protected KVM",
                detectedPriceHint = "$29.90/年",
                matchedSignal = "远端回环 FlareSolverr 解盾成功",
                usedFlareSolverr = true,
            ),
        )
        var nextDeployResult: Result<RemoteHostEnvProbe> = Result.success(
            RemoteHostEnvProbe(
                python3Available = true,
                pythonVersion = "3.11.6",
                hasSystemd = true,
                isDaemonRunning = true,
                keepAliveModeLabel = "systemd",
            ),
        )
        var nextUninstallResult: Result<Unit> = Result.success(Unit)

        override suspend fun probeEnvironment(serverId: String): Result<RemoteHostEnvProbe> = nextDeployResult

        override suspend fun deployOrUpgrade(
            serverId: String,
            payload: RemoteRestockSyncPayload,
        ): Result<RemoteHostEnvProbe> {
            deployCalls.add(PushCall(serverId, payload))
            return nextDeployResult
        }

        override suspend fun deployLoopbackFlareSolverr(serverId: String): Result<Unit> = Result.success(Unit)

        override suspend fun pushConfigAndReload(
            serverId: String,
            payload: RemoteRestockSyncPayload,
        ): Result<Unit> {
            pushCalls.add(PushCall(serverId, payload))
            return nextPushResult
        }

        override suspend fun pullStateAndEvents(
            serverId: String,
            afterEpochMillis: Long,
        ): Result<RemotePulledSnapshot> =
            nextHealthResult.map { it.pulledSnapshot ?: RemotePulledSnapshot(daemonRunning = it.daemonRunning) }

        override suspend fun checkHealth(
            serverId: String,
            afterEpochMillis: Long,
        ): Result<RemoteHostHealthCheckResult> {
            healthCheckCalls.add(serverId to afterEpochMillis)
            return nextHealthResult
        }

        override suspend fun probeUrlViaRemote(
            serverId: String,
            rawUrl: String,
            customInStockKeyword: String,
            customOutOfStockKeyword: String,
            flareSolverrEnabled: Boolean,
            flareSolverrUrl: String,
            flareSolverrTimeoutMillis: Int,
        ): Result<StockAnalysisResult> {
            remoteProbeCalls.add(
                RemoteProbeCall(
                    serverId = serverId,
                    rawUrl = rawUrl,
                    flareSolverrEnabled = flareSolverrEnabled,
                    flareSolverrUrl = flareSolverrUrl,
                    flareSolverrTimeoutMillis = flareSolverrTimeoutMillis,
                ),
            )
            return nextProbeUrlResult
        }

        override suspend fun sendRemoteTestPush(
            serverId: String,
            payload: RemoteRestockSyncPayload,
        ): Result<Unit> = Result.success(Unit)

        override suspend fun migrateHost(
            fromServerId: String?,
            toServerId: String,
            payload: RemoteRestockSyncPayload,
        ): Result<RemoteHostEnvProbe> {
            migrateCalls.add(Triple(fromServerId, toServerId, payload))
            return nextDeployResult
        }

        override suspend fun uninstallAndWipe(serverId: String): Result<Unit> {
            uninstallCalls.add(serverId)
            return nextUninstallResult
        }
    }

    @Test
    fun `pollIntervalSeconds migrates legacy JSON and enforces local vs cloud clamping`() = runTest {
        val storeFile = File(tempDir, "legacy_restock_store.json")
        storeFile.writeText(
            """
            {
              "version": 1,
              "watchItems": [
                {
                  "id": "legacy-omitted",
                  "title": "Legacy Omitted Seconds",
                  "rawUrl": "https://example.com/cart.php?a=add&pid=1",
                  "resolvedOrderUrl": "https://example.com/cart.php?a=add&pid=1",
                  "pollIntervalMinutes": 5
                },
                {
                  "id": "legacy-zero",
                  "title": "Legacy Explicit Zero Seconds",
                  "rawUrl": "https://example.com/cart.php?a=add&pid=2",
                  "resolvedOrderUrl": "https://example.com/cart.php?a=add&pid=2",
                  "pollIntervalMinutes": 3,
                  "pollIntervalSeconds": 0
                },
                {
                  "id": "legacy-zero-both",
                  "title": "Legacy Zero Minutes",
                  "rawUrl": "https://example.com/cart.php?a=add&pid=3",
                  "resolvedOrderUrl": "https://example.com/cart.php?a=add&pid=3",
                  "pollIntervalMinutes": 0,
                  "pollIntervalSeconds": 0
                }
              ],
              "events": [],
              "settings": {
                "isMonitorEnabled": true,
                "defaultPollIntervalMinutes": 2
              }
            }
            """.trimIndent(),
        )

        val repo = RestockRepositoryImpl(storeFile = storeFile, clockMillis = { fakeClockMillis })
        val loaded = repo.getWatchItemsSnapshot().associateBy { it.id }

        assertEquals(300, loaded.getValue("legacy-omitted").pollIntervalSeconds)
        assertEquals(5, loaded.getValue("legacy-omitted").pollIntervalMinutes)
        assertEquals(180, loaded.getValue("legacy-zero").pollIntervalSeconds)
        assertEquals(3, loaded.getValue("legacy-zero").pollIntervalMinutes)
        assertEquals(60, loaded.getValue("legacy-zero-both").pollIntervalSeconds)
        assertEquals(1, loaded.getValue("legacy-zero-both").pollIntervalMinutes)

        // Verify RestockWatchDraft backward compatibility
        val draftLegacy = RestockWatchDraft(rawUrl = "https://example.com", pollIntervalMinutes = 5)
        assertEquals(300, draftLegacy.pollIntervalSeconds)
        assertEquals(300, draftLegacy.effectivePollIntervalSeconds)
        val draftCloud = RestockWatchDraft(rawUrl = "https://example.com", pollIntervalSeconds = 30)
        assertEquals(30, draftCloud.effectivePollIntervalSeconds)

        // Local-only mode clamps 30s up to MIN_LOCAL_POLL_INTERVAL_SECONDS (60s)
        repo.updateWatchPollIntervalSeconds("legacy-omitted", 30)
        val afterLocalClamp = repo.getWatchItemsSnapshot().first { it.id == "legacy-omitted" }
        assertEquals(RestockWatchItem.MIN_LOCAL_POLL_INTERVAL_SECONDS, afterLocalClamp.pollIntervalSeconds)
        assertEquals(1, afterLocalClamp.pollIntervalMinutes)

        // Legacy minute API delegates cleanly to seconds
        repo.updateWatchPollInterval("legacy-omitted", 10)
        val afterMinutesApi = repo.getWatchItemsSnapshot().first { it.id == "legacy-omitted" }
        assertEquals(600, afterMinutesApi.pollIntervalSeconds)
        assertEquals(10, afterMinutesApi.pollIntervalMinutes)

        // Cloud-hosted mode unlocks 30s minimum and clamps below 30s / above 3600s
        repo.updateSettings {
            it.copy(
                cloudHost = CloudRestockHostSettings(
                    enabled = true,
                    hostedServerId = "srv-1",
                    healthState = CloudHostHealthState.HEALTHY,
                ),
            )
        }
        repo.updateWatchPollIntervalSeconds("legacy-omitted", 10)
        val afterCloudMin = repo.getWatchItemsSnapshot().first { it.id == "legacy-omitted" }
        assertEquals(RestockWatchItem.MIN_CLOUD_POLL_INTERVAL_SECONDS, afterCloudMin.pollIntervalSeconds)
        assertEquals(1, afterCloudMin.pollIntervalMinutes)

        repo.updateWatchPollIntervalSeconds("legacy-omitted", 99_999)
        val afterMaxClamp = repo.getWatchItemsSnapshot().first { it.id == "legacy-omitted" }
        assertEquals(RestockWatchItem.MAX_POLL_INTERVAL_SECONDS, afterMaxClamp.pollIntervalSeconds)
        assertEquals(60, afterMaxClamp.pollIntervalMinutes)

        // Legacy callers using existing.copy(pollIntervalMinutes = 4) still update pollIntervalSeconds
        val updatedViaLegacyCopy = repo.addOrUpdateWatch(afterMaxClamp.copy(pollIntervalMinutes = 4))
        assertEquals(240, updatedViaLegacyCopy.pollIntervalSeconds)
        assertEquals(4, updatedViaLegacyCopy.pollIntervalMinutes)
    }

    @Test
    fun `mergeRemoteSnapshot preserves local rule edits, skips stale checks, and deduplicates capped events`() = runTest {
        val repo = RestockRepositoryImpl(
            storeFile = File(tempDir, "merge_snapshot_store.json"),
            clockMillis = { fakeClockMillis },
        )
        val saved = repo.addOrUpdateWatch(
            RestockWatchItem(
                id = "w-1",
                title = "Local Edited Title",
                rawUrl = "https://merchant.example/cart.php?a=add&pid=10",
                resolvedOrderUrl = "https://merchant.example/cart.php?a=add&pid=10",
                customInStockKeyword = "现货",
                pollIntervalSeconds = 60,
                isEnabled = true,
            ),
        )

        // 1. Fresh remote status applies runtime fields without overwriting local config fields
        val firstMerge = repo.mergeRemoteSnapshot(
            watchStatuses = mapOf(
                saved.id to RemoteWatchStatusSnapshot(
                    watchId = saved.id,
                    stockStatus = RestockStockStatus.OUT_OF_STOCK,
                    alertWaveArmed = true,
                    lastCheckedEpochMillis = fakeClockMillis + 10_000L,
                    lastEvidenceSummary = "远端检测缺货",
                ),
            ),
            remoteEvents = listOf(
                RestockEventRecord(
                    id = "evt-1",
                    watchItemId = saved.id,
                    watchTitle = "Old Remote Title",
                    resolvedOrderUrl = saved.resolvedOrderUrl,
                    detectedAtEpochMillis = fakeClockMillis + 5_000L,
                ),
                RestockEventRecord(
                    id = "evt-1", // duplicate inside same batch
                    watchItemId = saved.id,
                    watchTitle = "Duplicate",
                    resolvedOrderUrl = saved.resolvedOrderUrl,
                    detectedAtEpochMillis = fakeClockMillis + 5_000L,
                ),
            ),
        )
        assertEquals(1, firstMerge.updatedWatchCount)
        assertEquals(1, firstMerge.newlyAddedEvents.size)

        val afterFirst = repo.getWatchItemsSnapshot().single()
        assertEquals("Local Edited Title", afterFirst.title)
        assertEquals("现货", afterFirst.customInStockKeyword)
        assertEquals(RestockStockStatus.OUT_OF_STOCK, afterFirst.stockStatus)
        assertTrue(afterFirst.alertWaveArmed)

        // Mark evt-1 as read locally, then re-pull evt-1 -> must stay deduplicated AND remain read!
        repo.markEventRead("evt-1")
        val dupMerge = repo.mergeRemoteSnapshot(
            watchStatuses = emptyMap(),
            remoteEvents = listOf(
                RestockEventRecord(
                    id = "evt-1",
                    watchItemId = saved.id,
                    watchTitle = "Replayed Event",
                    resolvedOrderUrl = saved.resolvedOrderUrl,
                    detectedAtEpochMillis = fakeClockMillis + 5_000L,
                    isRead = false,
                ),
            ),
        )
        assertEquals(0, dupMerge.newlyAddedEvents.size)
        assertEquals(1, repo.getEventHistorySnapshot().size)
        assertTrue(repo.getEventHistorySnapshot().single().isRead)

        // 2. Edit watch URL locally at t+30s -> stale remote check from t+20s must be ignored!
        fakeClockMillis += 30_000L
        repo.addOrUpdateWatch(
            afterFirst.copy(
                rawUrl = "https://merchant.example/cart.php?a=add&pid=99",
                resolvedOrderUrl = "https://merchant.example/cart.php?a=add&pid=99",
            ),
        )
        val staleMerge = repo.mergeRemoteSnapshot(
            watchStatuses = mapOf(
                saved.id to RemoteWatchStatusSnapshot(
                    watchId = saved.id,
                    stockStatus = RestockStockStatus.IN_STOCK,
                    alertWaveArmed = false,
                    lastCheckedEpochMillis = fakeClockMillis - 10_000L,
                    lastEvidenceSummary = "stale check before URL edit",
                ),
            ),
        )
        assertEquals(0, staleMerge.updatedWatchCount)
        assertEquals(RestockStockStatus.UNKNOWN, repo.getWatchItemsSnapshot().single().stockStatus)

        // 3. Newer remote check at t+40s applies cleanly AND capping events at MAX_EVENT_HISTORY works
        val bulkEvents = (1..250).map { idx ->
            RestockEventRecord(
                id = "bulk-$idx",
                watchItemId = saved.id,
                watchTitle = "Wave #$idx",
                resolvedOrderUrl = "https://merchant.example/cart.php?a=add&pid=99",
                detectedAtEpochMillis = fakeClockMillis + idx * 1_000L,
            )
        }
        val freshMerge = repo.mergeRemoteSnapshot(
            watchStatuses = mapOf(
                saved.id to RemoteWatchStatusSnapshot(
                    watchId = saved.id,
                    stockStatus = RestockStockStatus.IN_STOCK,
                    alertWaveArmed = false,
                    lastCheckedEpochMillis = fakeClockMillis + 10_000L,
                    lastRestockedEpochMillis = fakeClockMillis + 10_000L,
                    lastEvidenceSummary = "新链接检测到有货",
                ),
            ),
            remoteEvents = bulkEvents,
        )
        assertEquals(1, freshMerge.updatedWatchCount)
        assertEquals(RestockStockStatus.IN_STOCK, repo.getWatchItemsSnapshot().single().stockStatus)
        assertEquals("https://merchant.example/cart.php?a=add&pid=99", repo.getWatchItemsSnapshot().single().resolvedOrderUrl)
        assertEquals(RestockRepositoryImpl.MAX_EVENT_HISTORY, repo.getEventHistorySnapshot().size)
        assertEquals("bulk-250", repo.getEventHistorySnapshot().first().id)
    }

    @Test
    fun `RemotePushOverrideStore encrypts all secrets at rest with AES-GCM and round-trips cleanly`() = runTest {
        val storeFile = File(tempDir, RemotePushOverrideStore.STORE_FILE_NAME)
        val cipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey())
        val store = RemotePushOverrideStore(storeFile = storeFile, secretCipher = cipher)

        val saved = store.updateConfig {
            AlertForwardingConfig(
                enabled = true,
                telegram = TelegramForwardConfig(
                    enabled = true,
                    botToken = "99887766:AAIsolatedCloudBotSecretToken",
                    chatId = "-1001234567890",
                    messageThreadId = 42L,
                    apiBaseUrl = "https://tg-proxy.isolated.example",
                    disableNotification = true,
                ),
                bark = BarkForwardConfig(
                    enabled = true,
                    serverUrl = "https://bark.isolated.example",
                    deviceKey = "BarkIsolatedKeyXYZ987",
                    sound = "alarm",
                    group = "CloudRestock",
                    isArchive = true,
                ),
                webhook = WebhookForwardConfig(
                    enabled = true,
                    url = "https://hooks.isolated.example/secret-path-777",
                    secretHeaderName = "X-Cloud-Token",
                    secretValue = "SuperSecretWebhookToken!42",
                    customHeaders = mapOf("Authorization" to "Bearer TopSecretCustomHeader"),
                ),
            )
        }

        val rawDiskJson = storeFile.readText(Charsets.UTF_8)
        assertFalse(rawDiskJson.contains("AAIsolatedCloudBotSecretToken"))
        assertFalse(rawDiskJson.contains("tg-proxy.isolated.example"))
        assertFalse(rawDiskJson.contains("BarkIsolatedKeyXYZ987"))
        assertFalse(rawDiskJson.contains("secret-path-777"))
        assertFalse(rawDiskJson.contains("SuperSecretWebhookToken!42"))
        assertFalse(rawDiskJson.contains("TopSecretCustomHeader"))
        assertTrue(rawDiskJson.contains("v1:sw:"))

        // Reload in a brand new instance with the same key
        val reloadedStore = RemotePushOverrideStore(storeFile = storeFile, secretCipher = cipher)
        val loaded = reloadedStore.ensureLoaded()
        assertEquals(saved.telegram.botToken, loaded.telegram.botToken)
        assertEquals(saved.telegram.chatId, loaded.telegram.chatId)
        assertEquals(42L, loaded.telegram.messageThreadId)
        assertEquals("https://tg-proxy.isolated.example", loaded.telegram.apiBaseUrl)
        assertEquals(saved.bark.deviceKey, loaded.bark.deviceKey)
        assertEquals(saved.webhook.url, loaded.webhook.url)
        assertEquals(saved.webhook.secretValue, loaded.webhook.secretValue)
        assertEquals(mapOf("Authorization" to "Bearer TopSecretCustomHeader"), loaded.webhook.customHeaders)

        // Clear deletes persisted file
        reloadedStore.clear()
        assertFalse(storeFile.exists())
        assertEquals("", reloadedStore.configFlow.value.telegram.botToken)
    }

    @Test
    fun `RestockWorkScheduler pauses local WorkManager on healthy cloud host and resumes on OFFLINE_FALLBACK`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val gateway = RecordingWorkManagerGateway()
        val scheduler = RestockWorkScheduler(gateway)

        val settingsFlow = MutableStateFlow(RestockMonitorSettings(isMonitorEnabled = true))
        val watchesFlow = MutableStateFlow(
            listOf(
                RestockWatchItem(
                    id = "w-1",
                    title = "Test VPS",
                    rawUrl = "https://example.com/cart.php?a=add&pid=1",
                    resolvedOrderUrl = "https://example.com/cart.php?a=add&pid=1",
                    isEnabled = true,
                ),
            ),
        )

        scheduler.observe(
            scope = CoroutineScope(testDispatcher),
            settingsFlow = settingsFlow,
            watchItemsFlow = watchesFlow,
        )
        advanceUntilIdle()
        assertEquals(1, gateway.enqueueCalls.size)
        assertEquals(0, gateway.cancelCalls.size)

        // Enable cloud hosting (HEALTHY) -> automatically pauses/cancels local WorkManager
        settingsFlow.value = settingsFlow.value.copy(
            cloudHost = CloudRestockHostSettings(
                enabled = true,
                hostedServerId = "srv-1",
                healthState = CloudHostHealthState.HEALTHY,
            ),
        )
        advanceUntilIdle()
        assertEquals(1, gateway.enqueueCalls.size)
        assertEquals(1, gateway.cancelCalls.size)

        // SYNC_PENDING still keeps local WorkManager paused without churn
        settingsFlow.value = settingsFlow.value.copy(
            cloudHost = settingsFlow.value.cloudHost.copy(
                pendingRemoteSync = true,
                healthState = CloudHostHealthState.SYNC_PENDING,
            ),
        )
        advanceUntilIdle()
        assertEquals(1, gateway.enqueueCalls.size)
        assertEquals(1, gateway.cancelCalls.size)

        // OFFLINE_FALLBACK immediately resumes local WorkManager!
        settingsFlow.value = settingsFlow.value.copy(
            cloudHost = settingsFlow.value.cloudHost.copy(
                healthState = CloudHostHealthState.OFFLINE_FALLBACK,
            ),
        )
        advanceUntilIdle()
        assertEquals(2, gateway.enqueueCalls.size)
        assertEquals(1, gateway.cancelCalls.size)

        // Recovery back to HEALTHY cancels local WorkManager again!
        settingsFlow.value = settingsFlow.value.copy(
            cloudHost = settingsFlow.value.cloudHost.copy(
                healthState = CloudHostHealthState.HEALTHY,
            ),
        )
        advanceUntilIdle()
        assertEquals(2, gateway.enqueueCalls.size)
        assertEquals(2, gateway.cancelCalls.size)

        // Disabling cloud hosting resumes local WorkManager
        settingsFlow.value = settingsFlow.value.copy(
            cloudHost = settingsFlow.value.cloudHost.copy(
                enabled = false,
                healthState = CloudHostHealthState.UNCONFIGURED,
            ),
        )
        advanceUntilIdle()
        assertEquals(3, gateway.enqueueCalls.size)
        scheduler.stopObserving()
    }

    @Test
    fun `RestockMonitorControllerImpl pauses local polling and delegates probeUrl to remote VPS when healthy`() = runTest {
        val mockServer = MockWebServer()
        mockServer.start()
        try {
            val productUrl = mockServer.url("/cart.php?a=add&pid=77").toString()
            mockServer.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """
                    <html><body>
                      <div id="order-standard_cart">
                        <div class="alert alert-danger">Out of Stock</div>
                      </div>
                    </body></html>
                    """.trimIndent(),
                ),
            )

            val repo = RestockRepositoryImpl(
                storeFile = File(tempDir, "ctrl_cloud_store.json"),
                clockMillis = { fakeClockMillis },
            )
            repo.addOrUpdateWatch(
                RestockWatchItem(
                    id = "cf-watch",
                    title = "CF Watch",
                    rawUrl = productUrl,
                    resolvedOrderUrl = productUrl,
                    isEnabled = true,
                ),
            )
            repo.updateSettings {
                it.copy(
                    isMonitorEnabled = true,
                    cloudHost = CloudRestockHostSettings(
                        enabled = true,
                        hostedServerId = "vps-cf-1",
                        flareSolverrMode = CloudFlareSolverrMode.LOOPBACK_127_0_0_1,
                        flareSolverrTimeoutMillis = 45_000,
                        healthState = CloudHostHealthState.HEALTHY,
                    ),
                )
            }

            val remotePort = FakeRemoteExecutionPort()
            var cloudRefreshCalls = 0
            val controller = RestockMonitorControllerImpl(
                repository = repo,
                analyzer = StockPageAnalyzer(
                    httpClient = OkHttpClient(),
                    clockMillis = { fakeClockMillis },
                ),
                notificationHelper = RecordingNotificationHelper(),
                scope = this,
                clockMillis = { fakeClockMillis },
                remoteExecutionPort = remotePort,
                onCloudManualRefresh = {
                    cloudRefreshCalls += 1
                    true
                },
            )

            // 1. Background poll pass skips when cloud hosting is active & healthy
            val bgOutcome = controller.runBackgroundPollPass()
            assertEquals(
                RestockBackgroundPollOutcome.Skipped(
                    RestockBackgroundPollOutcome.Skipped.SkipReason.CLOUD_HOSTED_ACTIVE,
                ),
                bgOutcome,
            )
            assertEquals(0, mockServer.requestCount)

            // 2. probeUrl delegates to hosted VPS + loopback FlareSolverr
            val remoteProbed = controller.probeUrl("https://cf-merchant.example/cart.php?a=add&pid=77")
            assertEquals(1, remotePort.remoteProbeCalls.size)
            val recordedProbe = remotePort.remoteProbeCalls.single()
            assertEquals("vps-cf-1", recordedProbe.serverId)
            assertTrue(recordedProbe.flareSolverrEnabled)
            assertEquals("http://127.0.0.1:8191", recordedProbe.flareSolverrUrl)
            assertEquals(45_000, recordedProbe.flareSolverrTimeoutMillis)
            assertEquals(RestockStockStatus.IN_STOCK, remoteProbed.stockStatus)
            assertTrue(remoteProbed.usedFlareSolverr)
            assertEquals(0, mockServer.requestCount)

            // 3. Manual checkAllNow invokes cloud refresh hook instead of local HTTP fetch
            val manualResults = controller.checkAllNow()
            assertEquals(1, cloudRefreshCalls)
            assertEquals(1, manualResults.size)
            assertEquals(0, mockServer.requestCount)

            // 4. Transition to OFFLINE_FALLBACK -> probeUrl and background poll pass fall back to local HTTP
            repo.updateSettings {
                it.copy(cloudHost = it.cloudHost.copy(healthState = CloudHostHealthState.OFFLINE_FALLBACK))
            }
            val localProbed = controller.probeUrl(productUrl)
            assertEquals(1, remotePort.remoteProbeCalls.size) // unchanged
            assertEquals(1, mockServer.requestCount)
            assertEquals(RestockStockStatus.OUT_OF_STOCK, localProbed.stockStatus)
        } finally {
            mockServer.shutdown()
        }
    }

    @Test
    fun `RemoteRestockCoordinator debounces rule mutations, retries pendingRemoteSync, and throttles 3h checks`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val coordinatorScope = CoroutineScope(testDispatcher)

        val repo = RestockRepositoryImpl(
            storeFile = File(tempDir, "coord_sync_store.json"),
            clockMillis = { fakeClockMillis },
            ioDispatcher = testDispatcher,
        )
        val overrideStore = RemotePushOverrideStore(
            storeFile = File(tempDir, "coord_override.json"),
            secretCipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey()),
            ioDispatcher = testDispatcher,
        )
        val alertForwarder = FakeAlertForwarder(
            AlertForwardingConfig(
                enabled = true,
                telegram = TelegramForwardConfig(enabled = true, botToken = "123:GLOBAL", chatId = "100"),
            ),
        )
        val sshVault = FakeSshVaultRepository(
            listOf(
                SshServerProfile(
                    id = "srv-1",
                    alias = "HK-NAT",
                    host = "198.51.100.1",
                    encryptedSecret = "enc",
                ),
            ),
        )
        val remotePort = FakeRemoteExecutionPort()
        val notifSpy = RecordingNotificationHelper()

        repo.updateSettings {
            it.copy(
                cloudHost = CloudRestockHostSettings(
                    enabled = true,
                    hostedServerId = "srv-1",
                    hostedServerAliasSnapshot = "HK-NAT",
                    healthState = CloudHostHealthState.HEALTHY,
                ),
            )
        }

        val coordinator = RemoteRestockCoordinator(
            restockRepository = repo,
            remotePushOverrideStore = overrideStore,
            alertForwarder = alertForwarder,
            sshVaultRepository = sshVault,
            executionPort = remotePort,
            notificationHelper = notifSpy,
            scope = coordinatorScope,
            clockMillis = { fakeClockMillis },
            syncDebounceMillis = 1_000L,
            healthCheckThrottleMillis = 3L * 3_600_000L,
        )

        coordinator.start()
        runCurrent()
        advanceTimeBy(2_000L)
        advanceUntilIdle()
        // Baseline capture on cold start must NOT trigger a spurious push
        assertEquals(0, remotePort.pushCalls.size)

        // Rapid burst of mutations (add from TopicDetailScreen + edit + toggle) coalesces into ONE push
        repo.addOrUpdateWatch(
            RestockWatchItem(
                id = "topic-watch-1",
                title = "Topic Link VPS",
                rawUrl = "https://merchant.example/cart.php?a=add&pid=1",
                resolvedOrderUrl = "https://merchant.example/cart.php?a=add&pid=1",
                pollIntervalSeconds = 30,
                sourceTopicId = 12345L,
            ),
        )
        advanceTimeBy(300L)
        repo.updateWatchPollIntervalSeconds("topic-watch-1", 60)
        advanceTimeBy(300L)
        repo.setWatchEnabled("topic-watch-1", false)
        advanceTimeBy(300L)
        repo.setWatchEnabled("topic-watch-1", true)
        assertEquals(0, remotePort.pushCalls.size) // still within debounce window

        advanceTimeBy(1_100L)
        advanceUntilIdle()
        assertEquals(1, remotePort.pushCalls.size)
        assertEquals("123:GLOBAL", remotePort.pushCalls.last().payload.pushChannels.telegram.botToken)
        assertEquals(60, remotePort.pushCalls.last().payload.watches.single().pollIntervalSeconds)
        assertEquals(CloudHostHealthState.HEALTHY, repo.getSettingsSnapshot().cloudHost.healthState)

        // Merging remote runtime snapshot must NOT trigger a feedback-loop config push
        repo.mergeRemoteSnapshot(
            watchStatuses = mapOf(
                "topic-watch-1" to RemoteWatchStatusSnapshot(
                    watchId = "topic-watch-1",
                    stockStatus = RestockStockStatus.OUT_OF_STOCK,
                    alertWaveArmed = true,
                    lastCheckedEpochMillis = fakeClockMillis + 5_000L,
                ),
            ),
        )
        advanceTimeBy(2_000L)
        advanceUntilIdle()
        assertEquals(1, remotePort.pushCalls.size)

        // Silent health check throttled to once per 3 hours
        val firstHealth = coordinator.onAppLaunchOrForegroundCheck()
        assertNotNull(firstHealth)
        assertEquals(1, remotePort.healthCheckCalls.size)

        fakeClockMillis += 3_600_000L // +1 hour (< 3 hours)
        val throttledHealth = coordinator.onAppLaunchOrForegroundCheck()
        assertNull(throttledHealth)
        assertEquals(1, remotePort.healthCheckCalls.size)

        // Failing SSH push sets pendingRemoteSync = true & SYNC_PENDING, and next foreground check auto-retries!
        remotePort.nextPushResult = Result.failure(IOException("SSH connection refused"))
        repo.addOrUpdateWatch(
            RestockWatchItem(
                id = "topic-watch-2",
                title = "Second VPS",
                rawUrl = "https://merchant.example/cart.php?a=add&pid=2",
                resolvedOrderUrl = "https://merchant.example/cart.php?a=add&pid=2",
            ),
        )
        advanceTimeBy(1_500L)
        advanceUntilIdle()
        assertEquals(2, remotePort.pushCalls.size)
        val pendingCloud = repo.getSettingsSnapshot().cloudHost
        assertTrue(pendingCloud.pendingRemoteSync)
        assertEquals(CloudHostHealthState.SYNC_PENDING, pendingCloud.healthState)
        assertTrue(pendingCloud.lastErrorSummary!!.contains("SSH connection refused"))

        // Next foreground check bypasses 3h throttle because pendingRemoteSync == true!
        remotePort.nextPushResult = Result.success(Unit)
        fakeClockMillis += 60_000L
        val retryHealth = coordinator.onAppLaunchOrForegroundCheck()
        assertNotNull(retryHealth)
        assertEquals(2, remotePort.healthCheckCalls.size)
        assertEquals(3, remotePort.pushCalls.size)
        val syncedCloud = repo.getSettingsSnapshot().cloudHost
        assertFalse(syncedCloud.pendingRemoteSync)
        assertEquals(CloudHostHealthState.HEALTHY, syncedCloud.healthState)
        assertNull(syncedCloud.lastErrorSummary)

        // After 3h+1ms, silent health check runs again
        fakeClockMillis += 3L * 3_600_000L + 1L
        assertNotNull(coordinator.onAppLaunchOrForegroundCheck())
        assertEquals(3, remotePort.healthCheckCalls.size)

        // Updating global AlertForwarder triggers push when usePushChannelOverride == false
        alertForwarder.updateConfig {
            it.copy(telegram = it.telegram.copy(botToken = "456:GLOBAL_UPDATED"))
        }
        advanceTimeBy(1_200L)
        advanceUntilIdle()
        assertEquals(4, remotePort.pushCalls.size)
        assertEquals("456:GLOBAL_UPDATED", remotePort.pushCalls.last().payload.pushChannels.telegram.botToken)

        // Enabling isolated override switches payload to RemotePushOverrideStore and ignores global AlertForwarder edits
        overrideStore.updateConfig {
            AlertForwardingConfig(
                enabled = true,
                telegram = TelegramForwardConfig(enabled = true, botToken = "789:ISOLATED", chatId = "999"),
            )
        }
        repo.updateSettings {
            it.copy(cloudHost = it.cloudHost.copy(usePushChannelOverride = true))
        }
        advanceTimeBy(1_200L)
        advanceUntilIdle()
        assertEquals(5, remotePort.pushCalls.size)
        assertEquals("789:ISOLATED", remotePort.pushCalls.last().payload.pushChannels.telegram.botToken)

        alertForwarder.updateConfig {
            it.copy(telegram = it.telegram.copy(botToken = "999:IGNORED_WHEN_OVERRIDDEN"))
        }
        advanceTimeBy(1_500L)
        advanceUntilIdle()
        assertEquals(5, remotePort.pushCalls.size) // global change ignored while override is active

        coordinator.stop()
    }

    @Test
    fun `RemoteRestockCoordinator probe-offline triggers OFFLINE_FALLBACK, deduplicated alert, local WorkManager takeover, and auto-recovery`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = CoroutineScope(testDispatcher)

        val repo = RestockRepositoryImpl(
            storeFile = File(tempDir, "coord_probe_store.json"),
            clockMillis = { fakeClockMillis },
            ioDispatcher = testDispatcher,
        )
        val overrideStore = RemotePushOverrideStore(
            storeFile = File(tempDir, "coord_probe_override.json"),
            secretCipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey()),
            ioDispatcher = testDispatcher,
        )
        val alertForwarder = FakeAlertForwarder()
        val sshVault = FakeSshVaultRepository(
            listOf(
                SshServerProfile(
                    id = "srv-probe-1",
                    alias = "DMIT-LAX",
                    host = "203.0.113.10",
                    encryptedSecret = "enc",
                    probePanelId = "nezha-1",
                    probeServerId = "42",
                ),
            ),
        )
        val fleetRepo = FakeFleetRepository(
            listOf(
                ProbeServerSnapshot(
                    panelId = "nezha-1",
                    remoteServerId = "42",
                    name = "DMIT LAX Pro",
                    isOnline = true,
                ),
            ),
        )
        val remotePort = FakeRemoteExecutionPort()
        val notifSpy = RecordingNotificationHelper()
        val workGateway = RecordingWorkManagerGateway()
        val workScheduler = RestockWorkScheduler(workGateway)

        repo.addOrUpdateWatch(
            RestockWatchItem(
                id = "w-probe",
                title = "Target VPS",
                rawUrl = "https://example.com/cart.php?a=add&pid=1",
                resolvedOrderUrl = "https://example.com/cart.php?a=add&pid=1",
                isEnabled = true,
            ),
        )
        repo.updateSettings {
            it.copy(
                isMonitorEnabled = true,
                cloudHost = CloudRestockHostSettings(
                    enabled = true,
                    hostedServerId = "srv-probe-1",
                    hostedServerAliasSnapshot = "DMIT-LAX",
                    pendingRemoteSync = true,
                    healthState = CloudHostHealthState.HEALTHY,
                ),
            )
        }

        workScheduler.observe(
            scope = testScope,
            settingsFlow = repo.settingsFlow,
            watchItemsFlow = repo.watchItemsFlow,
        )
        val coordinator = RemoteRestockCoordinator(
            restockRepository = repo,
            remotePushOverrideStore = overrideStore,
            alertForwarder = alertForwarder,
            sshVaultRepository = sshVault,
            fleetRepository = fleetRepo,
            executionPort = remotePort,
            notificationHelper = notifSpy,
            scope = testScope,
            clockMillis = { fakeClockMillis },
            syncDebounceMillis = 500L,
        )
        coordinator.start()
        advanceUntilIdle()

        // Initially HEALTHY -> local WorkManager cancelled
        assertEquals(0, workGateway.enqueueCalls.size)
        assertEquals(1, workGateway.cancelCalls.size)
        assertEquals(0, notifSpy.offlineFallbackNotifications.size)

        // 1. Linked Nezha/Komari probe goes offline -> immediate OFFLINE_FALLBACK + 1 notification + WorkManager takeover!
        fleetRepo.mutableSnapshots.value = listOf(
            ProbeServerSnapshot(
                panelId = "nezha-1",
                remoteServerId = "42",
                name = "DMIT LAX Pro",
                isOnline = false,
            ),
        )
        advanceUntilIdle()

        assertEquals(CloudHostHealthState.OFFLINE_FALLBACK, repo.getSettingsSnapshot().cloudHost.healthState)
        assertEquals(1, notifSpy.offlineFallbackNotifications.size)
        assertEquals("DMIT-LAX", notifSpy.offlineFallbackNotifications.single().first)
        assertEquals(1, workGateway.enqueueCalls.size)

        // 2. Subsequent failed SSH health check while already in OFFLINE_FALLBACK must NOT duplicate notification!
        remotePort.nextHealthResult = Result.failure(IOException("Host unreachable"))
        coordinator.onAppLaunchOrForegroundCheck(force = true)
        advanceUntilIdle()
        assertEquals(CloudHostHealthState.OFFLINE_FALLBACK, repo.getSettingsSnapshot().cloudHost.healthState)
        assertEquals(1, notifSpy.offlineFallbackNotifications.size)

        // 3. Probe recovers online -> coordinator runs SSH verification, pushes pendingRemoteSync, clears OFFLINE_FALLBACK, and pauses local WorkManager!
        remotePort.nextHealthResult = Result.success(
            RemoteHostHealthCheckResult(
                reachable = true,
                daemonRunning = true,
                keepAliveModeLabel = "systemd",
                lastHeartbeatEpochMillis = fakeClockMillis + 20_000L,
                pulledSnapshot = RemotePulledSnapshot(
                    daemonRunning = true,
                    keepAliveModeLabel = "systemd",
                    lastHeartbeatEpochMillis = fakeClockMillis + 20_000L,
                ),
            ),
        )
        fleetRepo.mutableSnapshots.value = listOf(
            ProbeServerSnapshot(
                panelId = "nezha-1",
                remoteServerId = "42",
                name = "DMIT LAX Pro",
                isOnline = true,
            ),
        )
        advanceUntilIdle()

        val recovered = repo.getSettingsSnapshot().cloudHost
        assertEquals(CloudHostHealthState.HEALTHY, recovered.healthState)
        assertFalse(recovered.pendingRemoteSync)
        assertTrue(notifSpy.cancelOfflineFallbackCount >= 1)
        assertEquals(2, workGateway.cancelCalls.size) // local WorkManager paused again!

        coordinator.stop()
        workScheduler.stopObserving()
    }

    @Test
    fun `RemoteRestockCoordinator deploy, migrateHost, and uninstallAndDisable lifecycle`() = runTest {
        val repo = RestockRepositoryImpl(
            storeFile = File(tempDir, "coord_lifecycle_store.json"),
            clockMillis = { fakeClockMillis },
        )
        val overrideStore = RemotePushOverrideStore(
            storeFile = File(tempDir, "coord_lifecycle_override.json"),
            secretCipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey()),
        )
        val alertForwarder = FakeAlertForwarder()
        val sshVault = FakeSshVaultRepository(
            listOf(
                SshServerProfile(id = "srv-a", alias = "Alpha-VPS", host = "198.51.100.1", encryptedSecret = "enc"),
                SshServerProfile(id = "srv-b", alias = "Beta-VPS", host = "198.51.100.2", encryptedSecret = "enc"),
            ),
        )
        val remotePort = FakeRemoteExecutionPort()
        val coordinator = RemoteRestockCoordinator(
            restockRepository = repo,
            remotePushOverrideStore = overrideStore,
            alertForwarder = alertForwarder,
            sshVaultRepository = sshVault,
            executionPort = remotePort,
            scope = this,
            clockMillis = { fakeClockMillis },
        )

        // Deploy requires credential upload consent
        val rejected = coordinator.deployAndEnable(
            serverId = "srv-a",
            pushCredentialUploadConsented = false,
        )
        assertTrue(rejected.isFailure)
        assertFalse(repo.getSettingsSnapshot().cloudHost.enabled)

        // Valid deploy enables cloud hosting & marks HEALTHY
        val deployed = coordinator.deployAndEnable(
            serverId = "srv-a",
            flareSolverrMode = CloudFlareSolverrMode.LOOPBACK_127_0_0_1,
            heartbeatDigestMode = CloudHeartbeatDigestMode.DAILY,
            pushCredentialUploadConsented = true,
        )
        assertTrue(deployed.isSuccess)
        val afterDeploy = repo.getSettingsSnapshot().cloudHost
        assertTrue(afterDeploy.enabled)
        assertEquals("srv-a", afterDeploy.hostedServerId)
        assertEquals("Alpha-VPS", afterDeploy.hostedServerAliasSnapshot)
        assertEquals("systemd", afterDeploy.keepAliveModeLabel)
        assertEquals(CloudHostHealthState.HEALTHY, afterDeploy.healthState)

        // Migrate to srv-b
        val migrated = coordinator.migrateHost("srv-b")
        assertTrue(migrated.isSuccess)
        assertEquals("srv-a", remotePort.migrateCalls.single().first)
        assertEquals("srv-b", remotePort.migrateCalls.single().second)
        val afterMigrate = repo.getSettingsSnapshot().cloudHost
        assertEquals("srv-b", afterMigrate.hostedServerId)
        assertEquals("Beta-VPS", afterMigrate.hostedServerAliasSnapshot)
        assertEquals(CloudHostHealthState.HEALTHY, afterMigrate.healthState)

        // Uninstall wipes srv-b and resets to local-only UNCONFIGURED
        val uninstalled = coordinator.uninstallAndDisable()
        assertTrue(uninstalled.isSuccess)
        assertEquals(listOf("srv-b"), remotePort.uninstallCalls)
        val afterUninstall = repo.getSettingsSnapshot().cloudHost
        assertFalse(afterUninstall.enabled)
        assertNull(afterUninstall.hostedServerId)
        assertEquals(CloudHostHealthState.UNCONFIGURED, afterUninstall.healthState)
    }

    @Test
    fun `RemoteRestockCoordinator serializes probe, testPush, flareSolverr, pull, sync, deploy, migrate, and uninstall without overlap or deadlock`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val repo = RestockRepositoryImpl(
            storeFile = File(tempDir, "coord_mutex_store.json"),
            clockMillis = { fakeClockMillis },
            ioDispatcher = testDispatcher,
        )
        val overrideStore = RemotePushOverrideStore(
            storeFile = File(tempDir, "coord_mutex_override.json"),
            secretCipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey()),
            ioDispatcher = testDispatcher,
        )
        val alertForwarder = FakeAlertForwarder(
            AlertForwardingConfig(
                enabled = true,
                telegram = TelegramForwardConfig(enabled = true, botToken = "123:BOT", chatId = "456"),
            ),
        )
        val sshVault = FakeSshVaultRepository(
            listOf(
                SshServerProfile(id = "srv-a", alias = "Alpha", host = "198.51.100.1", encryptedSecret = "enc"),
                SshServerProfile(id = "srv-b", alias = "Beta", host = "198.51.100.2", encryptedSecret = "enc"),
            ),
        )

        repo.updateSettings {
            it.copy(
                cloudHost = CloudRestockHostSettings(
                    enabled = true,
                    hostedServerId = "srv-a",
                    hostedServerAliasSnapshot = "Alpha",
                    pendingRemoteSync = true, // forces performHealthCheckLocked -> syncConfigLocked path!
                    healthState = CloudHostHealthState.SYNC_PENDING,
                ),
            )
        }

        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val completedOps = AtomicInteger(0)
        val pullStarted = CompletableDeferred<Unit>()
        val releasePull = CompletableDeferred<Unit>()

        suspend fun <T> trackSerialized(op: suspend () -> T): T {
            val current = inFlight.incrementAndGet()
            while (true) {
                val prevMax = maxConcurrent.get()
                if (current <= prevMax || maxConcurrent.compareAndSet(prevMax, current)) break
            }
            try {
                return op()
            } finally {
                completedOps.incrementAndGet()
                inFlight.decrementAndGet()
            }
        }

        val serializedPort = object : RemoteRestockExecutionPort {
            private val probeDto = RemoteHostEnvProbe(
                python3Available = true,
                pythonVersion = "3.11.9",
                hasSystemd = true,
                isDaemonRunning = true,
                keepAliveModeLabel = "systemd",
            )

            override suspend fun probeEnvironment(serverId: String): Result<RemoteHostEnvProbe> =
                trackSerialized {
                    delay(20L)
                    Result.success(probeDto)
                }

            override suspend fun deployOrUpgrade(
                serverId: String,
                payload: RemoteRestockSyncPayload,
            ): Result<RemoteHostEnvProbe> = trackSerialized {
                delay(20L)
                Result.success(probeDto)
            }

            override suspend fun deployLoopbackFlareSolverr(serverId: String): Result<Unit> =
                trackSerialized {
                    delay(20L)
                    Result.success(Unit)
                }

            override suspend fun pushConfigAndReload(
                serverId: String,
                payload: RemoteRestockSyncPayload,
            ): Result<Unit> = trackSerialized {
                delay(20L)
                Result.success(Unit)
            }

            override suspend fun pullStateAndEvents(
                serverId: String,
                afterEpochMillis: Long,
            ): Result<RemotePulledSnapshot> = trackSerialized {
                delay(20L)
                Result.success(RemotePulledSnapshot(daemonRunning = true, keepAliveModeLabel = "systemd"))
            }

            override suspend fun checkHealth(
                serverId: String,
                afterEpochMillis: Long,
            ): Result<RemoteHostHealthCheckResult> = trackSerialized {
                pullStarted.complete(Unit)
                releasePull.await()
                Result.success(
                    RemoteHostHealthCheckResult(
                        reachable = true,
                        daemonRunning = true,
                        keepAliveModeLabel = "systemd",
                        lastHeartbeatEpochMillis = fakeClockMillis,
                        pulledSnapshot = RemotePulledSnapshot(
                            daemonRunning = true,
                            keepAliveModeLabel = "systemd",
                            lastHeartbeatEpochMillis = fakeClockMillis,
                        ),
                    ),
                )
            }

            override suspend fun probeUrlViaRemote(
                serverId: String,
                rawUrl: String,
                customInStockKeyword: String,
                customOutOfStockKeyword: String,
                flareSolverrEnabled: Boolean,
                flareSolverrUrl: String,
                flareSolverrTimeoutMillis: Int,
            ): Result<StockAnalysisResult> = Result.success(
                StockAnalysisResult(rawUrl = rawUrl, resolvedOrderUrl = rawUrl, finalUrl = rawUrl),
            )

            override suspend fun sendRemoteTestPush(
                serverId: String,
                payload: RemoteRestockSyncPayload,
            ): Result<Unit> = trackSerialized {
                delay(20L)
                Result.success(Unit)
            }

            override suspend fun uninstallAndWipe(serverId: String): Result<Unit> = trackSerialized {
                delay(20L)
                Result.success(Unit)
            }

            override suspend fun migrateHost(
                fromServerId: String?,
                toServerId: String,
                payload: RemoteRestockSyncPayload,
            ): Result<RemoteHostEnvProbe> = trackSerialized {
                delay(20L)
                Result.success(probeDto)
            }
        }

        val coordinator = RemoteRestockCoordinator(
            restockRepository = repo,
            remotePushOverrideStore = overrideStore,
            alertForwarder = alertForwarder,
            sshVaultRepository = sshVault,
            executionPort = serializedPort,
            scope = this,
            clockMillis = { fakeClockMillis },
        )

        withTimeout(10_000L) {
            // Launch pullLatestNow() first (holds remoteOpMutex AND triggers nested syncConfigLocked!)
            val pullJob = async { coordinator.pullLatestNow() }
            pullStarted.await()

            // Concurrently launch wizard actions while pullLatestNow() holds remoteOpMutex
            val probeJob = async { coordinator.probeEnvironment("srv-a") }
            val testPushJob = async {
                coordinator.sendRemoteTestPush(
                    serverId = "srv-a",
                    usePushChannelOverride = false,
                )
            }
            val flareJob = async { coordinator.deployLoopbackFlareSolverr("srv-a") }
            val syncJob = async { coordinator.syncConfigNow() }

            // Let queued operations pile onto the mutex, then release pullLatestNow()
            delay(10L)
            assertEquals("No concurrent remote op may overlap with held pullLatestNow", 1, maxConcurrent.get())
            releasePull.complete(Unit)

            val results = awaitAll(pullJob, probeJob, testPushJob, flareJob, syncJob)
            results.forEach { res ->
                assertTrue("Expected serialized operation success, got $res", res.isSuccess)
            }

            // Exercise deploy, migrate, and uninstall sequentially without any deadlock
            assertTrue(coordinator.deployAndEnable(serverId = "srv-a", pushCredentialUploadConsented = true).isSuccess)
            assertTrue(coordinator.migrateHost("srv-b").isSuccess)
            assertTrue(coordinator.uninstallAndDisable().isSuccess)
        }

        assertEquals("Max concurrent remote operations MUST stay strictly 1", 1, maxConcurrent.get())
        assertTrue("Expected all serialized operations to execute", completedOps.get() >= 9)
        assertFalse(coordinator.stateFlow.value.isTestingPush)
        assertFalse(coordinator.stateFlow.value.isInstallingFlareSolverr)
        assertFalse(coordinator.stateFlow.value.isCheckingHealth)
        assertFalse(coordinator.stateFlow.value.isSyncing)
    }

    @Test
    fun `RemoteRestockCoordinator clears isDeploying and rolls back cloudHost on cancellation and keeps concurrent loading flags accurate`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val repo = RestockRepositoryImpl(
            storeFile = File(tempDir, "coord_cancel_store.json"),
            clockMillis = { fakeClockMillis },
            ioDispatcher = testDispatcher,
        )
        val overrideStore = RemotePushOverrideStore(
            storeFile = File(tempDir, "coord_cancel_override.json"),
            secretCipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey()),
            ioDispatcher = testDispatcher,
        )
        val alertForwarder = FakeAlertForwarder(
            AlertForwardingConfig(
                enabled = true,
                telegram = TelegramForwardConfig(enabled = true, botToken = "123:BOT", chatId = "456"),
            ),
        )
        val sshVault = FakeSshVaultRepository(
            listOf(
                SshServerProfile(id = "srv-a", alias = "Alpha", host = "198.51.100.1", encryptedSecret = "enc"),
            ),
        )

        val deployEntered = CompletableDeferred<Unit>()
        val neverCompletes = CompletableDeferred<Unit>()
        val firstTestPushEntered = CompletableDeferred<Unit>()
        val releaseFirstTestPush = CompletableDeferred<Unit>()

        val port = object : RemoteRestockExecutionPort {
            override suspend fun probeEnvironment(serverId: String): Result<RemoteHostEnvProbe> =
                Result.success(RemoteHostEnvProbe(python3Available = true))

            override suspend fun deployOrUpgrade(
                serverId: String,
                payload: RemoteRestockSyncPayload,
            ): Result<RemoteHostEnvProbe> {
                deployEntered.complete(Unit)
                neverCompletes.await()
                return Result.success(RemoteHostEnvProbe(python3Available = true))
            }

            override suspend fun deployLoopbackFlareSolverr(serverId: String): Result<Unit> =
                Result.success(Unit)

            override suspend fun pushConfigAndReload(
                serverId: String,
                payload: RemoteRestockSyncPayload,
            ): Result<Unit> = Result.success(Unit)

            override suspend fun pullStateAndEvents(
                serverId: String,
                afterEpochMillis: Long,
            ): Result<RemotePulledSnapshot> = Result.success(RemotePulledSnapshot(daemonRunning = true))

            override suspend fun checkHealth(
                serverId: String,
                afterEpochMillis: Long,
            ): Result<RemoteHostHealthCheckResult> = Result.success(
                RemoteHostHealthCheckResult(reachable = true, daemonRunning = true),
            )

            override suspend fun probeUrlViaRemote(
                serverId: String,
                rawUrl: String,
                customInStockKeyword: String,
                customOutOfStockKeyword: String,
                flareSolverrEnabled: Boolean,
                flareSolverrUrl: String,
                flareSolverrTimeoutMillis: Int,
            ): Result<StockAnalysisResult> = Result.success(
                StockAnalysisResult(rawUrl = rawUrl, resolvedOrderUrl = rawUrl, finalUrl = rawUrl),
            )

            override suspend fun sendRemoteTestPush(
                serverId: String,
                payload: RemoteRestockSyncPayload,
            ): Result<Unit> {
                firstTestPushEntered.complete(Unit)
                releaseFirstTestPush.await()
                return Result.success(Unit)
            }

            override suspend fun uninstallAndWipe(serverId: String): Result<Unit> = Result.success(Unit)

            override suspend fun migrateHost(
                fromServerId: String?,
                toServerId: String,
                payload: RemoteRestockSyncPayload,
            ): Result<RemoteHostEnvProbe> = Result.success(RemoteHostEnvProbe(python3Available = true))
        }

        val coordinator = RemoteRestockCoordinator(
            restockRepository = repo,
            remotePushOverrideStore = overrideStore,
            alertForwarder = alertForwarder,
            sshVaultRepository = sshVault,
            executionPort = port,
            scope = this,
            clockMillis = { fakeClockMillis },
        )

        // 1. Mid-deploy cancellation MUST clear isDeploying and roll back DEPLOYING -> UNCONFIGURED via NonCancellable
        val deployJob = async {
            coordinator.deployAndEnable(
                serverId = "srv-a",
                pushCredentialUploadConsented = true,
            )
        }
        deployEntered.await()
        assertTrue(coordinator.stateFlow.value.isDeploying)
        assertEquals(CloudHostHealthState.DEPLOYING, repo.getSettingsSnapshot().cloudHost.healthState)

        deployJob.cancel()
        deployJob.join()
        assertFalse("isDeploying must reset to false after cancellation", coordinator.stateFlow.value.isDeploying)
        assertEquals(
            "cloudHost healthState must roll back on cancellation",
            CloudHostHealthState.UNCONFIGURED,
            repo.getSettingsSnapshot().cloudHost.healthState,
        )

        // 2. Overlapping sendRemoteTestPush calls (one cancelled while queued) MUST leave isTestingPush == false
        val push1 = async { coordinator.sendRemoteTestPush("srv-a", usePushChannelOverride = false) }
        firstTestPushEntered.await()
        val push2 = async { coordinator.sendRemoteTestPush("srv-a", usePushChannelOverride = false) }
        runCurrent()
        assertTrue(coordinator.stateFlow.value.isTestingPush)

        push2.cancel()
        push2.join()
        assertTrue("isTestingPush must stay true while push1 is still active", coordinator.stateFlow.value.isTestingPush)

        releaseFirstTestPush.complete(Unit)
        assertTrue(push1.await().isSuccess)
        assertFalse("isTestingPush must clear to false once all ops finish", coordinator.stateFlow.value.isTestingPush)
    }

    @Test
    fun `RemoteRestockCoordinator pullLatestNow auto-upgrades outdated remote daemon via syncConfigLocked and skips when current`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val repo = RestockRepositoryImpl(
            storeFile = File(tempDir, "coord_v2_upgrade_store.json"),
            clockMillis = { fakeClockMillis },
            ioDispatcher = testDispatcher,
        )
        val overrideStore = RemotePushOverrideStore(
            storeFile = File(tempDir, "coord_v2_upgrade_override.json"),
            secretCipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey()),
            ioDispatcher = testDispatcher,
        )
        val alertForwarder = FakeAlertForwarder()
        val sshVault = FakeSshVaultRepository(
            listOf(
                SshServerProfile(id = "zgo9929", alias = "zgo9929", host = "198.51.100.99", encryptedSecret = "enc"),
            ),
        )
        repo.updateSettings {
            it.copy(
                cloudHost = CloudRestockHostSettings(
                    enabled = true,
                    hostedServerId = "zgo9929",
                    hostedServerAliasSnapshot = "zgo9929",
                    pendingRemoteSync = false,
                    healthState = CloudHostHealthState.HEALTHY,
                ),
            )
        }

        val remotePort = FakeRemoteExecutionPort().apply {
            nextHealthResult = Result.success(
                RemoteHostHealthCheckResult(
                    reachable = true,
                    daemonRunning = true,
                    keepAliveModeLabel = "systemd",
                    lastHeartbeatEpochMillis = fakeClockMillis + 1_000L,
                    pulledSnapshot = RemotePulledSnapshot(
                        daemonRunning = true,
                        keepAliveModeLabel = "systemd",
                        scriptVersion = 1, // Outdated v1 running daemon!
                        lastHeartbeatEpochMillis = fakeClockMillis + 1_000L,
                    ),
                ),
            )
        }
        val coordinator = RemoteRestockCoordinator(
            restockRepository = repo,
            remotePushOverrideStore = overrideStore,
            alertForwarder = alertForwarder,
            sshVaultRepository = sshVault,
            executionPort = remotePort,
            scope = this,
            clockMillis = { fakeClockMillis },
        )

        // 1. Pulling from a running v1 daemon triggers automatic syncConfigLocked() upgrade!
        val v1Pull = coordinator.pullLatestNow()
        assertTrue(v1Pull.isSuccess)
        assertEquals(1, remotePort.pushCalls.size)
        assertEquals("zgo9929", remotePort.pushCalls.single().serverId)
        assertEquals(CloudHostHealthState.HEALTHY, repo.getSettingsSnapshot().cloudHost.healthState)
        assertFalse(repo.getSettingsSnapshot().cloudHost.pendingRemoteSync)

        // 2. Once remote daemon reports CURRENT_SCRIPT_VERSION, subsequent pull does NOT push redundantly!
        remotePort.nextHealthResult = Result.success(
            RemoteHostHealthCheckResult(
                reachable = true,
                daemonRunning = true,
                keepAliveModeLabel = "systemd",
                lastHeartbeatEpochMillis = fakeClockMillis + 2_000L,
                pulledSnapshot = RemotePulledSnapshot(
                    daemonRunning = true,
                    keepAliveModeLabel = "systemd",
                    scriptVersion = RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION,
                    lastHeartbeatEpochMillis = fakeClockMillis + 2_000L,
                ),
            ),
        )
        val currentPull = coordinator.pullLatestNow()
        assertTrue(currentPull.isSuccess)
        assertEquals(1, remotePort.pushCalls.size)
    }

    @Test
    fun `RemoteRestockCoordinator isolates lastEnvProbeServerId and persists pushOverrideDraft only after deploy or migrate succeeds`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val repo = RestockRepositoryImpl(
            storeFile = File(tempDir, "coord_draft_store.json"),
            clockMillis = { fakeClockMillis },
            ioDispatcher = testDispatcher,
        )
        val overrideStore = RemotePushOverrideStore(
            storeFile = File(tempDir, "coord_draft_override.json"),
            secretCipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey()),
            ioDispatcher = testDispatcher,
        )
        overrideStore.replaceConfig(
            AlertForwardingConfig(
                enabled = true,
                telegram = TelegramForwardConfig(enabled = true, botToken = "111:OLD_TOKEN", chatId = "100"),
            ),
        )
        val alertForwarder = FakeAlertForwarder()
        val sshVault = FakeSshVaultRepository(
            listOf(
                SshServerProfile(id = "srv-a", alias = "Host-A", host = "198.51.100.1", encryptedSecret = "enc"),
                SshServerProfile(id = "srv-b", alias = "Host-B", host = "198.51.100.2", encryptedSecret = "enc"),
            ),
        )
        val remotePort = FakeRemoteExecutionPort().apply {
            nextDeployResult = Result.success(
                RemoteHostEnvProbe(
                    python3Available = true,
                    pythonVersion = "3.11.8",
                    hasSystemd = true,
                    localFlareSolverrReachable = false,
                    isDaemonRunning = true,
                    keepAliveModeLabel = "systemd",
                ),
            )
        }
        val coordinator = RemoteRestockCoordinator(
            restockRepository = repo,
            remotePushOverrideStore = overrideStore,
            alertForwarder = alertForwarder,
            sshVaultRepository = sshVault,
            executionPort = remotePort,
            scope = this,
            clockMillis = { fakeClockMillis },
        )

        // 1. Probe srv-a -> lastEnvProbeServerId == "srv-a"; installing FlareSolverr on srv-b must NOT mutate srv-a's probe
        assertTrue(coordinator.probeEnvironment("srv-a").isSuccess)
        assertEquals("srv-a", coordinator.stateFlow.value.lastEnvProbeServerId)
        assertFalse(coordinator.stateFlow.value.lastEnvProbe!!.localFlareSolverrReachable)

        assertTrue(coordinator.deployLoopbackFlareSolverr("srv-b").isSuccess)
        assertFalse(
            "Deploying FlareSolverr on srv-b must not flip srv-a's probe flag",
            coordinator.stateFlow.value.lastEnvProbe!!.localFlareSolverrReachable,
        )
        assertTrue(coordinator.deployLoopbackFlareSolverr("srv-a").isSuccess)
        assertTrue(coordinator.stateFlow.value.lastEnvProbe!!.localFlareSolverrReachable)

        // 2. Failing deployAndEnable with pushOverrideDraft must NOT persist draft to overrideStore!
        val draftA = AlertForwardingConfig(
            enabled = true,
            telegram = TelegramForwardConfig(enabled = true, botToken = "222:DRAFT_A", chatId = "200"),
        )
        remotePort.nextDeployResult = Result.failure(IOException("SSH unreachable"))
        val failedDeploy = coordinator.deployAndEnable(
            serverId = "srv-a",
            usePushChannelOverride = true,
            pushOverrideDraft = draftA,
        )
        assertTrue(failedDeploy.isFailure)
        assertEquals("111:OLD_TOKEN", overrideStore.ensureLoaded().telegram.botToken)
        assertFalse(repo.getSettingsSnapshot().cloudHost.enabled)

        // 3. Deploy returning isDaemonRunning == false must also fail & NOT persist draft!
        remotePort.nextDeployResult = Result.success(
            RemoteHostEnvProbe(python3Available = true, isDaemonRunning = false, keepAliveModeLabel = "systemd"),
        )
        val deadDeploy = coordinator.deployAndEnable(
            serverId = "srv-a",
            usePushChannelOverride = true,
            pushOverrideDraft = draftA,
        )
        assertTrue(deadDeploy.isFailure)
        assertEquals("111:OLD_TOKEN", overrideStore.ensureLoaded().telegram.botToken)
        assertFalse(repo.getSettingsSnapshot().cloudHost.enabled)

        // 4. Succeeding deployAndEnable sends draftA in payload AND persists it AFTER SSH succeeds
        remotePort.nextDeployResult = Result.success(
            RemoteHostEnvProbe(python3Available = true, isDaemonRunning = true, keepAliveModeLabel = "systemd"),
        )
        val okDeploy = coordinator.deployAndEnable(
            serverId = "srv-a",
            usePushChannelOverride = true,
            pushOverrideDraft = draftA,
        )
        assertTrue(okDeploy.isSuccess)
        assertEquals("222:DRAFT_A", remotePort.deployCalls.last().payload.pushChannels.telegram.botToken)
        assertEquals("222:DRAFT_A", overrideStore.ensureLoaded().telegram.botToken)

        // 5. migrateHost with wizard overrides & draftB: failure leaves draftA intact; success persists draftB & wizard params
        val draftB = AlertForwardingConfig(
            enabled = true,
            telegram = TelegramForwardConfig(enabled = true, botToken = "333:DRAFT_B", chatId = "300"),
        )
        remotePort.nextDeployResult = Result.failure(IOException("Target host timeout"))
        val failedMigrate = coordinator.migrateHost(
            toServerId = "srv-b",
            flareSolverrMode = CloudFlareSolverrMode.CUSTOM_URL,
            customFlareSolverrUrl = "http://10.0.0.5:8191",
            flareSolverrTimeoutMillis = 90_000,
            usePushChannelOverride = true,
            heartbeatDigestMode = CloudHeartbeatDigestMode.WEEKLY,
            pushOverrideDraft = draftB,
        )
        assertTrue(failedMigrate.isFailure)
        assertEquals("222:DRAFT_A", overrideStore.ensureLoaded().telegram.botToken)
        assertEquals("srv-a", repo.getSettingsSnapshot().cloudHost.hostedServerId)
        assertEquals(CloudHostHealthState.HEALTHY, repo.getSettingsSnapshot().cloudHost.healthState)
        assertTrue(repo.getSettingsSnapshot().cloudHost.lastErrorSummary.orEmpty().contains("Target host timeout"))

        remotePort.nextDeployResult = Result.success(
            RemoteHostEnvProbe(python3Available = true, isDaemonRunning = true, keepAliveModeLabel = "cron"),
        )
        val okMigrate = coordinator.migrateHost(
            toServerId = "srv-b",
            flareSolverrMode = CloudFlareSolverrMode.CUSTOM_URL,
            customFlareSolverrUrl = "http://10.0.0.5:8191",
            flareSolverrTimeoutMillis = 90_000,
            usePushChannelOverride = true,
            heartbeatDigestMode = CloudHeartbeatDigestMode.WEEKLY,
            pushOverrideDraft = draftB,
        )
        assertTrue(okMigrate.isSuccess)
        assertEquals("333:DRAFT_B", overrideStore.ensureLoaded().telegram.botToken)
        val migratedCloud = repo.getSettingsSnapshot().cloudHost
        assertEquals("srv-b", migratedCloud.hostedServerId)
        assertEquals(CloudFlareSolverrMode.CUSTOM_URL, migratedCloud.flareSolverrMode)
        assertEquals("http://10.0.0.5:8191", migratedCloud.customFlareSolverrUrl)
        assertEquals(90_000, migratedCloud.flareSolverrTimeoutMillis)
        assertEquals(CloudHeartbeatDigestMode.WEEKLY, migratedCloud.heartbeatDigestMode)
        assertEquals("cron", migratedCloud.keepAliveModeLabel)
        assertEquals("srv-b", coordinator.stateFlow.value.lastEnvProbeServerId)
    }

    @Test
    fun `RemoteRestockCoordinator detects mid-deploy watch mutation and schedules follow-up sync`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val repo = RestockRepositoryImpl(
            storeFile = File(tempDir, "coord_mid_deploy_store.json"),
            clockMillis = { fakeClockMillis },
            ioDispatcher = testDispatcher,
        )
        val overrideStore = RemotePushOverrideStore(
            storeFile = File(tempDir, "coord_mid_deploy_override.json"),
            secretCipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey()),
            ioDispatcher = testDispatcher,
        )
        val alertForwarder = FakeAlertForwarder()
        val sshVault = FakeSshVaultRepository(
            listOf(SshServerProfile(id = "vps-1", alias = "VPS-1", host = "198.51.100.1", encryptedSecret = "enc")),
        )

        val deployEntered = CompletableDeferred<Unit>()
        val releaseDeploy = CompletableDeferred<Unit>()
        val pushedPayloads = mutableListOf<RemoteRestockSyncPayload>()
        val gatedPort = object : RemoteRestockExecutionPort {
            override val isAvailable: Boolean = true
            override suspend fun probeEnvironment(serverId: String): Result<RemoteHostEnvProbe> =
                Result.success(RemoteHostEnvProbe(python3Available = true, isDaemonRunning = true))
            override suspend fun deployOrUpgrade(
                serverId: String,
                payload: RemoteRestockSyncPayload,
            ): Result<RemoteHostEnvProbe> {
                deployEntered.complete(Unit)
                releaseDeploy.await()
                return Result.success(
                    RemoteHostEnvProbe(python3Available = true, isDaemonRunning = true, keepAliveModeLabel = "systemd"),
                )
            }
            override suspend fun deployLoopbackFlareSolverr(serverId: String): Result<Unit> = Result.success(Unit)
            override suspend fun pushConfigAndReload(
                serverId: String,
                payload: RemoteRestockSyncPayload,
            ): Result<Unit> {
                pushedPayloads += payload
                return Result.success(Unit)
            }
            override suspend fun pullStateAndEvents(
                serverId: String,
                afterEpochMillis: Long,
            ): Result<RemotePulledSnapshot> = Result.success(RemotePulledSnapshot(daemonRunning = true))
            override suspend fun probeUrlViaRemote(
                serverId: String,
                rawUrl: String,
                customInStockKeyword: String,
                customOutOfStockKeyword: String,
                flareSolverrEnabled: Boolean,
                flareSolverrUrl: String,
                flareSolverrTimeoutMillis: Int,
            ): Result<StockAnalysisResult> = Result.failure(UnsupportedOperationException())
            override suspend fun sendRemoteTestPush(
                serverId: String,
                payload: RemoteRestockSyncPayload,
            ): Result<Unit> = Result.success(Unit)
            override suspend fun migrateHost(
                fromServerId: String?,
                toServerId: String,
                payload: RemoteRestockSyncPayload,
            ): Result<RemoteHostEnvProbe> = Result.success(RemoteHostEnvProbe(python3Available = true, isDaemonRunning = true))
            override suspend fun uninstallAndWipe(serverId: String): Result<Unit> = Result.success(Unit)
        }

        val coordinator = RemoteRestockCoordinator(
            restockRepository = repo,
            remotePushOverrideStore = overrideStore,
            alertForwarder = alertForwarder,
            sshVaultRepository = sshVault,
            executionPort = gatedPort,
            scope = this,
            clockMillis = { fakeClockMillis },
            syncDebounceMillis = 100L,
        )
        coordinator.start()
        runCurrent()

        val deployJob = async { coordinator.deployAndEnable(serverId = "vps-1") }
        deployEntered.await()

        // User adds a new watch while SSH deployment is in flight!
        repo.addOrUpdateWatch(
            RestockWatchItem(
                id = "w-mid-deploy",
                title = "Added Mid Deploy",
                rawUrl = "https://shop.example/cart.php?a=add&pid=99",
                resolvedOrderUrl = "https://shop.example/cart.php?a=add&pid=99",
            ),
        )
        runCurrent()

        releaseDeploy.complete(Unit)
        assertTrue(deployJob.await().isSuccess)

        advanceTimeBy(300L)
        advanceUntilIdle()
        assertEquals("Follow-up sync must push watch added during DEPLOYING", 1, pushedPayloads.size)
        assertEquals(listOf("w-mid-deploy"), pushedPayloads.single().watches.map { it.id })
        assertEquals(CloudHostHealthState.HEALTHY, repo.getSettingsSnapshot().cloudHost.healthState)
        coordinator.stop()
    }

    @Test
    fun `RemoteRestockCoordinator persists monotonic event watermark across history clear merges events on stopped daemon and uses 5m recovery throttle`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val repo = RestockRepositoryImpl(
            storeFile = File(tempDir, "coord_watermark_store.json"),
            clockMillis = { fakeClockMillis },
            ioDispatcher = testDispatcher,
        )
        val overrideStore = RemotePushOverrideStore(
            storeFile = File(tempDir, "coord_watermark_override.json"),
            secretCipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey()),
            ioDispatcher = testDispatcher,
        )
        val alertForwarder = FakeAlertForwarder()
        val sshVault = FakeSshVaultRepository(
            listOf(SshServerProfile(id = "vps-1", alias = "VPS-1", host = "198.51.100.1", encryptedSecret = "enc")),
        )
        repo.addOrUpdateWatch(
            RestockWatchItem(
                id = "w-1",
                title = "Plan 1",
                rawUrl = "https://shop.example/1",
                resolvedOrderUrl = "https://shop.example/1",
            ),
        )
        repo.updateSettings {
            it.copy(
                cloudHost = CloudRestockHostSettings(
                    enabled = true,
                    hostedServerId = "vps-1",
                    hostedServerAliasSnapshot = "VPS-1",
                    healthState = CloudHostHealthState.HEALTHY,
                ),
            )
        }

        val evt1 = RestockEventRecord(
            id = "ev-1",
            watchItemId = "w-1",
            watchTitle = "Plan 1",
            resolvedOrderUrl = "https://shop.example/1",
            panelType = MerchantPanelType.WHMCS,
            previousStatus = RestockStockStatus.OUT_OF_STOCK,
            detectedStatus = RestockStockStatus.IN_STOCK,
            detectedAtEpochMillis = 1_760_000_500_000L,
        )
        val evt2 = evt1.copy(id = "ev-2", detectedAtEpochMillis = 1_760_000_600_000L)

        val remotePort = FakeRemoteExecutionPort().apply {
            nextHealthResult = Result.success(
                RemoteHostHealthCheckResult(
                    reachable = true,
                    daemonRunning = true,
                    keepAliveModeLabel = "systemd",
                    lastHeartbeatEpochMillis = fakeClockMillis + 1_000L,
                    pulledSnapshot = RemotePulledSnapshot(
                        daemonRunning = true,
                        keepAliveModeLabel = "systemd",
                        scriptVersion = RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION,
                        lastHeartbeatEpochMillis = fakeClockMillis + 1_000L,
                        events = listOf(evt1),
                    ),
                ),
            )
        }
        val coordinator = RemoteRestockCoordinator(
            restockRepository = repo,
            remotePushOverrideStore = overrideStore,
            alertForwarder = alertForwarder,
            sshVaultRepository = sshVault,
            executionPort = remotePort,
            scope = this,
            clockMillis = { fakeClockMillis },
        )

        // 1. First pull starts at watermark 0 and advances lastPulledEventEpochMillis to evt1.detectedAtEpochMillis
        assertTrue(coordinator.pullLatestNow().isSuccess)
        assertEquals(0L, remotePort.healthCheckCalls.last().second)
        assertEquals(1_760_000_500_000L, repo.getSettingsSnapshot().cloudHost.lastPulledEventEpochMillis)

        // 2. Clearing local event history MUST NOT reset the persisted incremental pull watermark!
        repo.clearEventHistory()
        assertTrue(repo.getEventHistorySnapshot().isEmpty())

        // 3. Even when daemon is stopped (reachable=true, daemonRunning=false), pre-crash events & statuses are still merged
        remotePort.nextHealthResult = Result.success(
            RemoteHostHealthCheckResult(
                reachable = true,
                daemonRunning = false,
                keepAliveModeLabel = "systemd",
                lastHeartbeatEpochMillis = fakeClockMillis + 2_000L,
                errorSummary = "远端补货守护进程未在运行",
                pulledSnapshot = RemotePulledSnapshot(
                    daemonRunning = false,
                    keepAliveModeLabel = "systemd",
                    lastHeartbeatEpochMillis = fakeClockMillis + 2_000L,
                    watchStatuses = mapOf(
                        "w-1" to RemoteWatchStatusSnapshot(
                            watchId = "w-1",
                            stockStatus = RestockStockStatus.IN_STOCK,
                            lastCheckedEpochMillis = fakeClockMillis + 2_000L,
                        ),
                    ),
                    events = listOf(evt2),
                ),
            ),
        )
        assertTrue(coordinator.onAppLaunchOrForegroundCheck(force = true)!!.isSuccess)
        assertEquals(1_760_000_500_000L, remotePort.healthCheckCalls.last().second)
        assertEquals(CloudHostHealthState.OFFLINE_FALLBACK, repo.getSettingsSnapshot().cloudHost.healthState)
        assertEquals(1_760_000_600_000L, repo.getSettingsSnapshot().cloudHost.lastPulledEventEpochMillis)
        assertEquals(listOf("ev-2"), repo.getEventHistorySnapshot().map { it.id })
        assertEquals(RestockStockStatus.IN_STOCK, repo.getWatchItemsSnapshot().single().stockStatus)

        // 4. In OFFLINE_FALLBACK, foreground recovery throttle is shortened to 5 minutes (instead of 3 hours!)
        fakeClockMillis += 4L * 60_000L // +4m -> still throttled
        assertNull(coordinator.onAppLaunchOrForegroundCheck(force = false))

        remotePort.nextHealthResult = Result.success(
            RemoteHostHealthCheckResult(
                reachable = true,
                daemonRunning = true,
                keepAliveModeLabel = "systemd",
                lastHeartbeatEpochMillis = fakeClockMillis + 10_000L,
                pulledSnapshot = RemotePulledSnapshot(
                    daemonRunning = true,
                    keepAliveModeLabel = "systemd",
                    scriptVersion = RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION,
                    lastHeartbeatEpochMillis = fakeClockMillis + 10_000L,
                ),
            ),
        )
        fakeClockMillis += 61_000L // total +5m 1s -> bypasses 3h healthy throttle and recovers!
        val recovered = coordinator.onAppLaunchOrForegroundCheck(force = false)
        assertNotNull("Expected 5-minute recovery check to run during OFFLINE_FALLBACK", recovered)
        assertTrue(recovered!!.isSuccess)
        assertEquals(CloudHostHealthState.HEALTHY, repo.getSettingsSnapshot().cloudHost.healthState)
    }

    @Test
    fun `RemoteRestockCoordinator migrateHost rolls back DEPLOYING state and clears isMigrating on CancellationException`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val repo = RestockRepositoryImpl(
            storeFile = File(tempDir, "coord_mig_cancel_store.json"),
            clockMillis = { fakeClockMillis },
            ioDispatcher = testDispatcher,
        )
        val overrideStore = RemotePushOverrideStore(
            storeFile = File(tempDir, "coord_mig_cancel_override.json"),
            secretCipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey()),
            ioDispatcher = testDispatcher,
        )
        val sshVault = FakeSshVaultRepository(
            listOf(
                SshServerProfile(id = "srv-old", alias = "Old", host = "198.51.100.1", encryptedSecret = "enc"),
                SshServerProfile(id = "srv-new", alias = "New", host = "198.51.100.2", encryptedSecret = "enc"),
            ),
        )
        repo.updateSettings {
            it.copy(
                cloudHost = CloudRestockHostSettings(
                    enabled = true,
                    hostedServerId = "srv-old",
                    hostedServerAliasSnapshot = "Old",
                    healthState = CloudHostHealthState.HEALTHY,
                ),
            )
        }
        val entered = CompletableDeferred<Unit>()
        val never = CompletableDeferred<Unit>()
        val blockingPort = object : RemoteRestockExecutionPort {
            override val isAvailable: Boolean = true
            override suspend fun probeEnvironment(serverId: String): Result<RemoteHostEnvProbe> =
                Result.success(RemoteHostEnvProbe(python3Available = true, isDaemonRunning = true))
            override suspend fun deployOrUpgrade(serverId: String, payload: RemoteRestockSyncPayload): Result<RemoteHostEnvProbe> =
                Result.success(RemoteHostEnvProbe(python3Available = true, isDaemonRunning = true))
            override suspend fun deployLoopbackFlareSolverr(serverId: String): Result<Unit> = Result.success(Unit)
            override suspend fun pushConfigAndReload(serverId: String, payload: RemoteRestockSyncPayload): Result<Unit> =
                Result.success(Unit)
            override suspend fun pullStateAndEvents(serverId: String, afterEpochMillis: Long): Result<RemotePulledSnapshot> =
                Result.success(RemotePulledSnapshot(daemonRunning = true))
            override suspend fun probeUrlViaRemote(
                serverId: String,
                rawUrl: String,
                customInStockKeyword: String,
                customOutOfStockKeyword: String,
                flareSolverrEnabled: Boolean,
                flareSolverrUrl: String,
                flareSolverrTimeoutMillis: Int,
            ): Result<StockAnalysisResult> = Result.failure(UnsupportedOperationException())
            override suspend fun sendRemoteTestPush(serverId: String, payload: RemoteRestockSyncPayload): Result<Unit> =
                Result.success(Unit)
            override suspend fun migrateHost(
                fromServerId: String?,
                toServerId: String,
                payload: RemoteRestockSyncPayload,
            ): Result<RemoteHostEnvProbe> {
                entered.complete(Unit)
                never.await()
                return Result.success(RemoteHostEnvProbe(python3Available = true, isDaemonRunning = true))
            }
            override suspend fun uninstallAndWipe(serverId: String): Result<Unit> = Result.success(Unit)
        }

        val coordinator = RemoteRestockCoordinator(
            restockRepository = repo,
            remotePushOverrideStore = overrideStore,
            alertForwarder = FakeAlertForwarder(),
            sshVaultRepository = sshVault,
            executionPort = blockingPort,
            scope = this,
            clockMillis = { fakeClockMillis },
        )

        val job = async { coordinator.migrateHost(toServerId = "srv-new") }
        entered.await()
        assertTrue(coordinator.stateFlow.value.isMigrating)
        assertEquals(CloudHostHealthState.DEPLOYING, repo.getSettingsSnapshot().cloudHost.healthState)

        job.cancel()
        job.join()
        assertFalse(coordinator.stateFlow.value.isMigrating)
        assertEquals("srv-old", repo.getSettingsSnapshot().cloudHost.hostedServerId)
        assertEquals(CloudHostHealthState.HEALTHY, repo.getSettingsSnapshot().cloudHost.healthState)
    }
}
