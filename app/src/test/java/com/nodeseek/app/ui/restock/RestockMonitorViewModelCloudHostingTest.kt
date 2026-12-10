package com.nodeseek.app.ui.restock

import android.content.Context
import android.content.ContextWrapper
import com.nodeseek.app.data.local.SoftwareSettingsSecretCipher
import com.nodeseek.app.data.restock.FlareSolverrClient
import com.nodeseek.app.data.restock.RemotePushOverrideStore
import com.nodeseek.app.data.restock.RemoteRestockCoordinator
import com.nodeseek.app.data.restock.RestockNotificationHelper
import com.nodeseek.app.data.restock.RestockRepositoryImpl
import com.nodeseek.app.data.restock.remote.RemoteRestockGatewayExecutionAdapter
import com.nodeseek.app.domain.alerts.AlertForwarder
import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.alerts.ChannelDeliveryResult
import com.nodeseek.app.domain.alerts.ForwardableAlertEvent
import com.nodeseek.app.domain.alerts.TelegramForwardConfig
import com.nodeseek.app.domain.restock.CloudFlareSolverrMode
import com.nodeseek.app.domain.restock.CloudHeartbeatDigestMode
import com.nodeseek.app.domain.restock.CloudHostHealthState
import com.nodeseek.app.domain.restock.MerchantPanelType
import com.nodeseek.app.domain.restock.RestockBackgroundPollOutcome
import com.nodeseek.app.domain.restock.RestockMonitorController
import com.nodeseek.app.domain.restock.RestockRuntimeStatus
import com.nodeseek.app.domain.restock.RestockStockStatus
import com.nodeseek.app.domain.restock.RestockWatchDraft
import com.nodeseek.app.domain.restock.StockAnalysisResult
import com.nodeseek.app.domain.restock.remote.RemoteDaemonConfigDto
import com.nodeseek.app.domain.restock.remote.RemoteDaemonStateDto
import com.nodeseek.app.domain.restock.remote.RemoteEnvProbeResult
import com.nodeseek.app.domain.restock.remote.RemoteFlareSolverrDto
import com.nodeseek.app.domain.restock.remote.RemoteHeartbeatDigestMode
import com.nodeseek.app.domain.restock.remote.RemoteKeepAliveMode
import com.nodeseek.app.domain.restock.remote.RemotePullResult
import com.nodeseek.app.domain.restock.remote.RemoteRestockGateway
import com.nodeseek.app.domain.restock.remote.RemoteRestockWaveEventDto
import com.nodeseek.app.domain.restock.remote.RemoteWatchRuntimeStateDto
import com.nodeseek.app.domain.ssh.CustomSshPreset
import com.nodeseek.app.domain.ssh.DecryptedSshCredentials
import com.nodeseek.app.domain.ssh.SshAuthMethod
import com.nodeseek.app.domain.ssh.SshConnectionMode
import com.nodeseek.app.domain.ssh.SshExecutionRecord
import com.nodeseek.app.domain.ssh.SshServerDraft
import com.nodeseek.app.domain.ssh.SshServerProfile
import com.nodeseek.app.domain.ssh.SshVaultRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
class RestockMonitorViewModelCloudHostingTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var tempDir: File
    private var fakeNowMillis: Long = 1_760_100_000_000L

    private class FakeAppContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    private class StubNotificationHelper : RestockNotificationHelper(FakeAppContext()) {
        override fun ensureChannel() = Unit
        override fun hasPostNotificationsPermission(): Boolean = true
        override fun postCloudHostOfflineFallbackNotification(serverAlias: String, reason: String) = Unit
        override fun cancelCloudHostOfflineFallbackNotification() = Unit
    }

    private class FakeMonitorController : RestockMonitorController {
        private val _runtimeStatus = MutableStateFlow(RestockRuntimeStatus())
        override val runtimeStatus: StateFlow<RestockRuntimeStatus> = _runtimeStatus.asStateFlow()
        override fun start() = Unit
        override fun stop() = Unit
        override fun onForegroundChanged(inForeground: Boolean) = Unit
        override fun triggerImmediateCheckAll() = Unit
        override fun triggerCheckSingle(watchId: String) = Unit
        override suspend fun probeUrl(
            rawUrl: String,
            customInStockKeyword: String,
            customOutOfStockKeyword: String,
        ): StockAnalysisResult = StockAnalysisResult(
            rawUrl = rawUrl,
            resolvedOrderUrl = rawUrl,
            finalUrl = rawUrl,
            stockStatus = RestockStockStatus.OUT_OF_STOCK,
        )

        override suspend fun checkWatchNow(watchId: String): StockAnalysisResult? = null
        override suspend fun checkAllNow(onlyEnabled: Boolean): List<StockAnalysisResult> = emptyList()
        override suspend fun runBackgroundPollPass(): RestockBackgroundPollOutcome =
            RestockBackgroundPollOutcome.Completed()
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
        initialServers: List<SshServerProfile>,
    ) : SshVaultRepository {
        private val _serversFlow = MutableStateFlow(initialServers)
        override val serversFlow: StateFlow<List<SshServerProfile>> = _serversFlow.asStateFlow()
        override val customPresetsFlow: StateFlow<List<CustomSshPreset>> =
            MutableStateFlow<List<CustomSshPreset>>(emptyList()).asStateFlow()
        override val recentRunsFlow: StateFlow<List<SshExecutionRecord>> =
            MutableStateFlow<List<SshExecutionRecord>>(emptyList()).asStateFlow()

        override suspend fun ensureLoaded() = Unit
        override suspend fun saveServer(draft: SshServerDraft): SshServerProfile = error("unused")
        override suspend fun deleteServer(serverId: String) = Unit
        override suspend fun decryptCredentials(profile: SshServerProfile): DecryptedSshCredentials =
            DecryptedSshCredentials(secret = "secret")

        override suspend fun updateHostKeyFingerprint(
            serverId: String,
            fingerprintSha256: String,
            algorithm: String?,
        ) = Unit

        override suspend fun markServerConnected(serverId: String, timestampMillis: Long) = Unit

        override suspend fun updateServerConnectionMode(
            serverId: String,
            mode: SshConnectionMode,
        ) {
            _serversFlow.update { list ->
                list.map { profile ->
                    if (profile.id == serverId && profile.isProbeSynced) {
                        profile.copy(connectionMode = mode)
                    } else {
                        profile
                    }
                }
            }
        }

        override suspend fun saveCustomPreset(preset: CustomSshPreset): CustomSshPreset = preset
        override suspend fun deleteCustomPreset(presetId: String) = Unit
        override suspend fun saveRunRecord(record: SshExecutionRecord) = Unit
        override suspend fun deleteRunRecord(runId: String) = Unit
        override suspend fun clearRunRecords() = Unit
    }

    private class FakeRemoteRestockGateway : RemoteRestockGateway {
        val deployCalls = mutableListOf<Pair<String, RemoteDaemonConfigDto>>()
        val pushCalls = mutableListOf<Pair<String, RemoteDaemonConfigDto>>()
        val testPushCalls = mutableListOf<Pair<String, RemoteDaemonConfigDto>>()
        val loopbackDeployCalls = mutableListOf<String>()
        val migrateCalls = mutableListOf<Triple<String?, String, RemoteDaemonConfigDto>>()
        val uninstallCalls = mutableListOf<String>()
        var pullCount: Int = 0

        var envProbeResult: Result<RemoteEnvProbeResult> = Result.success(
            RemoteEnvProbeResult(
                python3Available = true,
                pythonVersion = "3.11.4",
                isRoot = true,
                hasSystemd = true,
                hasCrontab = true,
                hasDocker = true,
                dockerDaemonReady = true,
                totalMemoryMb = 2048L,
                availableMemoryMb = 1400L,
                localFlareSolverrReachable = false,
                isDaemonRunning = true,
                keepAliveMode = RemoteKeepAliveMode.SYSTEMD_SYSTEM,
            ),
        )
        var envProbeByServer: MutableMap<String, Result<RemoteEnvProbeResult>> = mutableMapOf()
        var deployResultOverride: Result<RemoteEnvProbeResult>? = null
        var migrateResultOverride: Result<RemoteEnvProbeResult>? = null
        var loopbackDeployResult: Result<Unit> = Result.success(Unit)
        var pullResult: Result<RemotePullResult> = Result.success(
            RemotePullResult(
                daemonRunning = true,
                keepAliveMode = RemoteKeepAliveMode.SYSTEMD_SYSTEM,
                state = RemoteDaemonStateDto(
                    scriptVersion = 1,
                    daemonPid = 9001L,
                    lastHeartbeatEpochMillis = 1_760_100_050_000L,
                    watches = emptyMap(),
                ),
                events = emptyList(),
                localFlareSolverrReachable = true,
            ),
        )
        var uninstallResult: Result<Unit> = Result.success(Unit)
        var pushResult: Result<Unit> = Result.success(Unit)

        override suspend fun probeEnvironment(serverId: String): Result<RemoteEnvProbeResult> =
            envProbeByServer[serverId] ?: envProbeResult

        override suspend fun deployOrUpgradeDaemon(
            serverId: String,
            config: RemoteDaemonConfigDto,
            initialState: RemoteDaemonStateDto?,
        ): Result<RemoteEnvProbeResult> {
            deployCalls += serverId to config
            return deployResultOverride ?: envProbeByServer[serverId] ?: envProbeResult
        }

        override suspend fun deployLoopbackFlareSolverr(serverId: String): Result<Unit> {
            loopbackDeployCalls += serverId
            return loopbackDeployResult
        }

        override suspend fun pushConfigAndReload(
            serverId: String,
            config: RemoteDaemonConfigDto,
        ): Result<Unit> {
            pushCalls += serverId to config
            return pushResult
        }

        override suspend fun pullStateAndEvents(
            serverId: String,
            afterEpochMillis: Long,
        ): Result<RemotePullResult> {
            pullCount++
            return pullResult
        }

        override suspend fun probeUrlViaRemote(
            serverId: String,
            rawUrl: String,
            customInStockKeyword: String,
            customOutOfStockKeyword: String,
            flareSolverr: RemoteFlareSolverrDto,
        ): Result<StockAnalysisResult> = Result.success(
            StockAnalysisResult(
                rawUrl = rawUrl,
                resolvedOrderUrl = rawUrl,
                finalUrl = rawUrl,
                stockStatus = RestockStockStatus.OUT_OF_STOCK,
            ),
        )

        override suspend fun sendRemoteTestPush(
            serverId: String,
            config: RemoteDaemonConfigDto,
        ): Result<Unit> {
            testPushCalls += serverId to config
            return Result.success(Unit)
        }

        override suspend fun uninstallAndWipe(serverId: String): Result<Unit> {
            uninstallCalls += serverId
            return uninstallResult
        }

        override suspend fun migrateHost(
            fromServerId: String?,
            toServerId: String,
            config: RemoteDaemonConfigDto,
        ): Result<RemoteEnvProbeResult> {
            migrateCalls += Triple(fromServerId, toServerId, config)
            return migrateResultOverride ?: envProbeByServer[toServerId] ?: envProbeResult
        }
    }

    private data class Harness(
        val repository: RestockRepositoryImpl,
        val overrideStore: RemotePushOverrideStore,
        val alertForwarder: FakeAlertForwarder,
        val gateway: FakeRemoteRestockGateway,
        val coordinator: RemoteRestockCoordinator,
        val viewModel: RestockMonitorViewModel,
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        tempDir = Files.createTempDirectory("restock-vm-cloud-test").toFile()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        tempDir.deleteRecursively()
    }

    private fun createHarness(
        testScope: TestScope,
        initialServers: List<SshServerProfile> = listOf(
            SshServerProfile(
                id = "srv-hk",
                alias = "HK-Edge",
                host = "198.51.100.10",
                port = 22,
                username = "root",
                authMethod = SshAuthMethod.PRIVATE_KEY,
                encryptedSecret = "enc-key-1",
            ),
            SshServerProfile(
                id = "srv-jp",
                alias = "JP-Backup",
                host = "198.51.100.20",
                port = 2222,
                username = "ubuntu",
                authMethod = SshAuthMethod.PASSWORD,
                encryptedSecret = "enc-pass-2",
            ),
        ),
        globalAlertConfig: AlertForwardingConfig = AlertForwardingConfig(
            enabled = true,
            telegram = TelegramForwardConfig(
                enabled = true,
                botToken = "10000:AA_GLOBAL_BOT",
                chatId = "777000",
            ),
        ),
    ): Harness {
        val cipher = SoftwareSettingsSecretCipher(ByteArray(32) { (it * 7 + 13).toByte() })
        val overrideStore = RemotePushOverrideStore(
            storeFile = File(tempDir, "restock_remote_push_override.json"),
            secretCipher = cipher,
            ioDispatcher = testDispatcher,
        )
        val repository = RestockRepositoryImpl(
            storeFile = File(tempDir, "restock_monitor_store.json"),
            clockMillis = { fakeNowMillis },
            remotePushOverrideStore = overrideStore,
            ioDispatcher = testDispatcher,
        )
        val alertForwarder = FakeAlertForwarder(globalAlertConfig)
        val sshVault = FakeSshVaultRepository(initialServers)
        val gateway = FakeRemoteRestockGateway()
        val executionPort = RemoteRestockGatewayExecutionAdapter(gateway)
        val coordinator = RemoteRestockCoordinator(
            restockRepository = repository,
            remotePushOverrideStore = overrideStore,
            alertForwarder = alertForwarder,
            sshVaultRepository = sshVault,
            executionPort = executionPort,
            notificationHelper = StubNotificationHelper(),
            scope = testScope.backgroundScope,
            clockMillis = { fakeNowMillis },
            syncDebounceMillis = 200L,
        )
        coordinator.start()

        val viewModel = RestockMonitorViewModel(
            repository = repository,
            monitorController = FakeMonitorController(),
            notificationHelper = StubNotificationHelper(),
            flareSolverrClient = FlareSolverrClient(),
            remoteCoordinator = coordinator,
            remotePushOverrideStore = overrideStore,
            sshVaultRepository = sshVault,
            alertForwarder = alertForwarder,
            clockMillis = { fakeNowMillis },
        )
        return Harness(
            repository = repository,
            overrideStore = overrideStore,
            alertForwarder = alertForwarder,
            gateway = gateway,
            coordinator = coordinator,
            viewModel = viewModel,
        )
    }

    @Test
    fun `full cloud wizard deploy with isolated override unlocks 30s intervals and syncs to VPS`() =
        runTest(testDispatcher) {
            val h = createHarness(this)
            val uiJob = backgroundScope.launch { h.viewModel.uiState.collect {} }
            val bannerJob = backgroundScope.launch { h.viewModel.cloudBannerUiModel.collect {} }
            val wizardJob = backgroundScope.launch { h.viewModel.wizardUiState.collect {} }
            advanceUntilIdle()

            // Initially LOCAL_ONLY -> 30s draft clamps to 60s
            assertEquals(RemoteRestockBannerMode.LOCAL_ONLY, h.viewModel.cloudBannerUiModel.value.mode)
            h.viewModel.saveWatchDraft(
                RestockWatchDraft(
                    rawUrl = "https://merchant.example/cart.php?a=add&pid=1",
                    title = "Local Clamp Test",
                    pollIntervalSeconds = 30,
                    initialStockStatus = RestockStockStatus.OUT_OF_STOCK,
                ),
            )
            advanceUntilIdle()
            val localItem = h.repository.getWatchItemsSnapshot().single()
            assertEquals(60, localItem.effectivePollIntervalSeconds)

            // Open cloud hosting wizard, probe selected host, deploy loopback FlareSolverr,
            // configure isolated Telegram override, test push, and deploy!
            h.viewModel.openCloudWizard()
            advanceUntilIdle()
            assertTrue(h.viewModel.isWizardOpen.value)
            assertEquals("srv-hk", h.viewModel.wizardUiState.value.selectedServerId)
            assertTrue(h.viewModel.wizardUiState.value.hasGlobalTelegram)

            h.viewModel.probeSelectedCloudServer()
            advanceUntilIdle()
            val probe = requireNotNull(h.viewModel.wizardUiState.value.envProbe)
            assertTrue(probe.python3Available)
            assertTrue(probe.systemdAvailable)
            assertTrue(probe.dockerAvailable)
            assertFalse(probe.loopbackFlareSolverrRunning)

            h.viewModel.deployLoopbackFlareSolverrFromWizard()
            advanceUntilIdle()
            assertEquals(listOf("srv-hk"), h.gateway.loopbackDeployCalls)
            assertTrue(h.viewModel.wizardUiState.value.envProbe?.loopbackFlareSolverrRunning == true)

            h.viewModel.setWizardUseIsolatedPushOverride(true)
            h.viewModel.updateWizardIsolatedPushDraft(
                RemotePushOverrideDraft(
                    telegramEnabled = true,
                    telegramBotToken = "99999:AA_ISOLATED_VPS_BOT",
                    telegramChatId = "-100888777",
                    telegramThreadId = "12",
                ),
            )
            h.viewModel.setWizardFlareSolverrMode(RemoteFlareSolverrMode.LOOPBACK_LOCAL)
            h.viewModel.setWizardHeartbeatSchedule(RemoteHeartbeatSchedule.DAILY)
            h.viewModel.setWizardCredentialUploadConsent(true)
            advanceUntilIdle()

            // Remote test push uses isolated bot token and never modifies global AlertForwarder
            h.viewModel.sendRemoteTestPushFromWizard()
            advanceUntilIdle()
            assertEquals(1, h.gateway.testPushCalls.size)
            assertEquals(
                "99999:AA_ISOLATED_VPS_BOT",
                h.gateway.testPushCalls.single().second.pushChannels.telegram.botToken,
            )
            assertEquals("10000:AA_GLOBAL_BOT", h.alertForwarder.configFlow.value.telegram.botToken)
            assertEquals(true, h.viewModel.wizardUiState.value.remoteTestPushSuccess)

            // Deploy & enable cloud hosting
            h.viewModel.confirmDeployOrUpdateCloudHost()
            advanceUntilIdle()

            assertFalse(h.viewModel.isWizardOpen.value)
            assertEquals(1, h.gateway.deployCalls.size)
            val deployedCfg = h.gateway.deployCalls.single().second
            assertEquals("http://127.0.0.1:8191", deployedCfg.flareSolverr.baseUrl)
            assertEquals(RemoteHeartbeatDigestMode.DAILY, deployedCfg.heartbeatMode)
            assertEquals("99999:AA_ISOLATED_VPS_BOT", deployedCfg.pushChannels.telegram.botToken)

            // Isolated push override was persisted encrypted in RemotePushOverrideStore
            assertEquals(
                "99999:AA_ISOLATED_VPS_BOT",
                h.overrideStore.ensureLoaded().telegram.botToken,
            )

            // Banner reflects CLOUD_HEALTHY with HK-Edge & systemd
            val banner = h.viewModel.cloudBannerUiModel.value
            assertEquals(RemoteRestockBannerMode.CLOUD_HEALTHY, banner.mode)
            assertEquals("HK-Edge", banner.serverAlias)
            assertEquals("systemd", banner.keepAliveBadge)
            assertTrue(banner.pushSummaryLabel.contains("独立推送"))

            // Now 30s sub-minute interval is UNLOCKED and auto-synced to remote VPS!
            h.viewModel.updateWatchPollIntervalSeconds(localItem.id, 30)
            advanceTimeBy(500L)
            advanceUntilIdle()

            val updatedItem = h.repository.getWatchItemsSnapshot().single()
            assertEquals(30, updatedItem.pollIntervalSeconds)
            assertEquals(30, updatedItem.effectivePollIntervalSeconds)
            assertEquals(1, updatedItem.pollIntervalMinutes)
            assertTrue(h.gateway.pushCalls.isNotEmpty())
            assertEquals(30, h.gateway.pushCalls.last().second.watches.single().pollIntervalSeconds)

            uiJob.cancel()
            bannerJob.cancel()
            wizardJob.cancel()
        }

    @Test
    fun `onScreenEntered pulls missed cloud wave events and updates watch statuses automatically`() =
        runTest(testDispatcher) {
            val h = createHarness(this)
            val uiJob = backgroundScope.launch { h.viewModel.uiState.collect {} }
            val bannerJob = backgroundScope.launch { h.viewModel.cloudBannerUiModel.collect {} }
            advanceUntilIdle()

            // When not hosted, onScreenEntered does NOT touch SSH gateway
            h.viewModel.onScreenEntered()
            advanceUntilIdle()
            assertEquals(0, h.gateway.pullCount)

            // Enable cloud hosting & add a watch
            h.viewModel.saveWatchDraft(
                RestockWatchDraft(
                    rawUrl = "https://merchant.example/cart.php?pid=77",
                    title = "BandwagonHost DC6",
                    pollIntervalSeconds = 60,
                    initialStockStatus = RestockStockStatus.OUT_OF_STOCK,
                ),
            )
            advanceUntilIdle()
            val watchId = h.repository.getWatchItemsSnapshot().single().id

            h.coordinator.deployAndEnable(
                serverId = "srv-hk",
                flareSolverrMode = CloudFlareSolverrMode.DISABLED,
                pushCredentialUploadConsented = true,
            ).getOrThrow()
            advanceUntilIdle()

            // Remote VPS observed a restock wave while the app was closed
            fakeNowMillis += 60_000L
            h.gateway.pullResult = Result.success(
                RemotePullResult(
                    daemonRunning = true,
                    keepAliveMode = RemoteKeepAliveMode.SYSTEMD_SYSTEM,
                    state = RemoteDaemonStateDto(
                        scriptVersion = 1,
                        lastHeartbeatEpochMillis = fakeNowMillis,
                        watches = mapOf(
                            watchId to RemoteWatchRuntimeStateDto(
                                watchId = watchId,
                                stockStatus = RestockStockStatus.IN_STOCK,
                                alertWaveArmed = false,
                                lastCheckedEpochMillis = fakeNowMillis,
                                lastRestockedEpochMillis = fakeNowMillis,
                                lastEvidenceSummary = "Order Now",
                            ),
                        ),
                    ),
                    events = listOf(
                        RemoteRestockWaveEventDto(
                            id = "evt-missed-1",
                            watchItemId = watchId,
                            watchTitle = "BandwagonHost DC6",
                            resolvedOrderUrl = "https://merchant.example/cart.php?pid=77",
                            panelType = MerchantPanelType.WHMCS,
                            evidenceSummary = "Order Now",
                            detectedAtEpochMillis = fakeNowMillis,
                        ),
                    ),
                ),
            )

            h.viewModel.onScreenEntered()
            advanceUntilIdle()

            assertEquals(1, h.gateway.pullCount)
            val uiState = h.viewModel.uiState.value
            assertEquals(RestockStockStatus.IN_STOCK, uiState.watchItems.single().stockStatus)
            assertEquals(1, uiState.eventHistory.size)
            assertEquals("evt-missed-1", uiState.eventHistory.single().id)
            assertEquals(1, uiState.unreadEventCount)

            uiJob.cancel()
            bannerJob.cancel()
        }

    @Test
    fun `hot migration, offline reconnect probe, and two-step force unbind on dead VPS work cleanly`() =
        runTest(testDispatcher) {
            val h = createHarness(this)
            val bannerJob = backgroundScope.launch { h.viewModel.cloudBannerUiModel.collect {} }
            val wizardJob = backgroundScope.launch { h.viewModel.wizardUiState.collect {} }
            advanceUntilIdle()

            // Deploy on srv-hk
            h.coordinator.deployAndEnable(
                serverId = "srv-hk",
                flareSolverrMode = CloudFlareSolverrMode.DISABLED,
                heartbeatDigestMode = CloudHeartbeatDigestMode.OFF,
                pushCredentialUploadConsented = true,
            ).getOrThrow()
            advanceUntilIdle()
            assertEquals("HK-Edge", h.viewModel.cloudBannerUiModel.value.serverAlias)

            // Hot migrate srv-hk -> srv-jp via ViewModel
            h.viewModel.openCloudWizard()
            advanceUntilIdle()
            h.viewModel.migrateCloudHost("srv-jp")
            advanceUntilIdle()
            assertEquals(1, h.gateway.migrateCalls.size)
            assertEquals("srv-hk", h.gateway.migrateCalls.single().first)
            assertEquals("srv-jp", h.gateway.migrateCalls.single().second)
            assertEquals("srv-jp", h.repository.getSettingsSnapshot().cloudHost.hostedServerId)
            assertEquals("JP-Backup", h.viewModel.cloudBannerUiModel.value.serverAlias)

            // Simulate host offline -> banner transitions to CLOUD_OFFLINE_FALLBACK
            h.gateway.pullResult = Result.failure(IOException("Host unreachable"))
            h.viewModel.reconnectAndProbeCloudHost()
            advanceUntilIdle()
            assertEquals(
                RemoteRestockBannerMode.CLOUD_OFFLINE_FALLBACK,
                h.viewModel.cloudBannerUiModel.value.mode,
            )

            // Host comes back -> reconnectAndProbeCloudHost restores CLOUD_HEALTHY
            h.gateway.pullResult = Result.success(
                RemotePullResult(
                    daemonRunning = true,
                    keepAliveMode = RemoteKeepAliveMode.SYSTEMD_SYSTEM,
                    state = RemoteDaemonStateDto(lastHeartbeatEpochMillis = fakeNowMillis + 5_000L),
                ),
            )
            h.viewModel.reconnectAndProbeCloudHost()
            advanceUntilIdle()
            assertEquals(
                RemoteRestockBannerMode.CLOUD_HEALTHY,
                h.viewModel.cloudBannerUiModel.value.mode,
            )
            assertEquals(
                CloudHostHealthState.HEALTHY,
                h.repository.getSettingsSnapshot().cloudHost.healthState,
            )

            // Destroyed VPS unbind: 1st call fails safely & warns; 2nd call forces local unbind
            h.viewModel.openCloudWizard()
            advanceUntilIdle()
            h.gateway.uninstallResult = Result.failure(IOException("VPS destroyed"))
            h.viewModel.unbindAndWipeCloudHost()
            advanceUntilIdle()
            assertTrue(h.repository.getSettingsSnapshot().cloudHost.enabled)
            assertNotNull(h.viewModel.wizardUiState.value.operationError)

            h.viewModel.unbindAndWipeCloudHost()
            advanceUntilIdle()
            assertFalse(h.repository.getSettingsSnapshot().cloudHost.enabled)
            assertEquals(RemoteRestockBannerMode.LOCAL_ONLY, h.viewModel.cloudBannerUiModel.value.mode)
            assertFalse(h.viewModel.isWizardOpen.value)

            bannerJob.cancel()
            wizardJob.cancel()
        }

    @Test
    fun `switching host via wizard primary deploy CTA delegates to migrateHost and cancels redundant debounced sync`() =
        runTest(testDispatcher) {
            val h = createHarness(this)
            val bannerJob = backgroundScope.launch { h.viewModel.cloudBannerUiModel.collect {} }
            val wizardJob = backgroundScope.launch { h.viewModel.wizardUiState.collect {} }
            advanceUntilIdle()

            // Initial deploy onto srv-hk
            h.coordinator.deployAndEnable(
                serverId = "srv-hk",
                flareSolverrMode = CloudFlareSolverrMode.DISABLED,
                heartbeatDigestMode = CloudHeartbeatDigestMode.OFF,
                pushCredentialUploadConsented = true,
            ).getOrThrow()
            advanceUntilIdle()
            assertEquals(1, h.gateway.deployCalls.size)
            assertEquals(0, h.gateway.migrateCalls.size)
            assertEquals(0, h.gateway.pushCalls.size)

            // Open wizard, switch to srv-jp in Section 1, enable isolated override, and tap primary CTA
            h.viewModel.openCloudWizard()
            advanceUntilIdle()
            h.viewModel.selectCloudServer("srv-jp")
            h.viewModel.setWizardUseIsolatedPushOverride(true)
            h.viewModel.updateWizardIsolatedPushDraft(
                RemotePushOverrideDraft(
                    telegramEnabled = true,
                    telegramBotToken = "88888:AA_SWITCHED_HOST_BOT",
                    telegramChatId = "-100777666",
                ),
            )
            h.viewModel.setWizardCredentialUploadConsent(true)
            h.viewModel.confirmDeployOrUpdateCloudHost()

            // Advance well past syncDebounceMillis (200ms) to verify no redundant debounced push fires
            advanceTimeBy(1_000L)
            advanceUntilIdle()

            // Must have migrated srv-hk -> srv-jp (wiping old host) instead of raw deployOrUpgrade
            assertEquals(1, h.gateway.deployCalls.size)
            assertEquals(1, h.gateway.migrateCalls.size)
            val (fromId, toId, migratedConfig) = h.gateway.migrateCalls.single()
            assertEquals("srv-hk", fromId)
            assertEquals("srv-jp", toId)
            assertEquals("JP-Backup", migratedConfig.serverAlias)
            assertEquals("88888:AA_SWITCHED_HOST_BOT", migratedConfig.pushChannels.telegram.botToken)

            // No redundant debounced pushConfigAndReload after deploy/migrate
            assertEquals(0, h.gateway.pushCalls.size)

            // Settings & banner updated to JP-Backup
            val settings = h.repository.getSettingsSnapshot().cloudHost
            assertEquals("srv-jp", settings.hostedServerId)
            assertEquals("JP-Backup", settings.hostedServerAliasSnapshot)
            assertEquals(CloudHostHealthState.HEALTHY, settings.healthState)
            assertEquals("JP-Backup", h.viewModel.cloudBannerUiModel.value.serverAlias)

            bannerJob.cancel()
            wizardJob.cancel()
        }

    @Test
    fun `openCloudWizard skips Nezha v0 and auto-selects passwordless Komari and Nezha v1 probe hosts for deployment`() =
        runTest(testDispatcher) {
            val nezhaV0 = SshServerProfile(
                id = "srv-nz0",
                alias = "Old-Nezha-V0",
                host = "198.51.100.1",
                encryptedSecret = "",
                probePanelId = "p-v0",
                probePanelName = "LegacyNezha",
                probePanelType = "NEZHA_V0",
                probeServerId = "1",
            )
            val komariHost = SshServerProfile(
                id = "srv-komari",
                alias = "Komari-SG",
                host = "",
                encryptedSecret = "",
                probePanelId = "p-km",
                probePanelName = "MyKomari",
                probePanelType = "KOMARI",
                probeServerId = "uuid-sg-1",
                connectionMode = SshConnectionMode.DIRECT_SSH,
            )
            val nezhaV1Host = SshServerProfile(
                id = "srv-nz1",
                alias = "NezhaV1-JP",
                host = "198.51.100.3",
                encryptedSecret = "",
                probePanelId = "p-v1",
                probePanelName = "MyNezhaV1",
                probePanelType = "NEZHA_V1",
                probeServerId = "42",
                connectionMode = SshConnectionMode.PANEL_TERMINAL,
            )

            val h = createHarness(
                testScope = this,
                initialServers = listOf(nezhaV0, komariHost, nezhaV1Host),
            )
            val bannerJob = backgroundScope.launch { h.viewModel.cloudBannerUiModel.collect {} }
            val wizardJob = backgroundScope.launch { h.viewModel.wizardUiState.collect {} }
            advanceUntilIdle()

            // Wizard should skip Nezha v0 and auto-select the first canRemoteExecute host (Komari)
            h.viewModel.openCloudWizard()
            advanceUntilIdle()
            assertEquals("srv-komari", h.viewModel.wizardUiState.value.selectedServerId)

            // Confirm Komari host passes readiness and deploys cleanly
            h.viewModel.setWizardCredentialUploadConsent(true)
            advanceUntilIdle()
            val readiness = validateRemoteDeployReadiness(h.viewModel.wizardUiState.value)
            assertTrue("Expected Komari passwordless host ready: ${readiness.blockingIssues}", readiness.isReady)

            h.viewModel.confirmDeployOrUpdateCloudHost()
            advanceUntilIdle()
            assertFalse(h.viewModel.isWizardOpen.value)
            assertEquals(listOf("srv-komari"), h.gateway.deployCalls.map { it.first })
            assertEquals("Komari-SG", h.viewModel.cloudBannerUiModel.value.serverAlias)
            assertEquals("MyKomari", h.viewModel.cloudBannerUiModel.value.serverHostHint)

            // Selecting Nezha v0 explicitly must remain blocked
            h.viewModel.openCloudWizard()
            advanceUntilIdle()
            h.viewModel.selectCloudServer("srv-nz0")
            advanceUntilIdle()
            val v0Readiness = validateRemoteDeployReadiness(h.viewModel.wizardUiState.value)
            assertFalse(v0Readiness.isReady)
            assertTrue(RemoteDeployBlockingIssue.SELECTED_HOST_MISSING_CREDENTIALS in v0Readiness.blockingIssues)

            // Selecting Nezha v1 must pass readiness
            h.viewModel.selectCloudServer("srv-nz1")
            advanceUntilIdle()
            val v1Readiness = validateRemoteDeployReadiness(h.viewModel.wizardUiState.value)
            assertTrue(v1Readiness.isReady)

            bannerJob.cancel()
            wizardJob.cancel()
        }

    @Test
    fun `setCloudServerConnectionMode switches dual-capable host mode, clears stale probe error, and auto re-probes`() =
        runTest(testDispatcher) {
            val dualHost = SshServerProfile(
                id = "srv-dual-neburst",
                alias = "neburst",
                host = "203.0.113.88",
                port = 22,
                username = "root",
                authMethod = SshAuthMethod.PASSWORD,
                encryptedSecret = "enc-pass",
                probePanelId = "p-nz1",
                probePanelName = "NezhaV1",
                probePanelType = "NEZHA_V1",
                probeServerId = "15",
                connectionMode = SshConnectionMode.DIRECT_SSH,
            )
            val directOnlyHost = SshServerProfile(
                id = "srv-direct-only",
                alias = "DirectOnly",
                host = "203.0.113.89",
                port = 22,
                username = "root",
                authMethod = SshAuthMethod.PASSWORD,
                encryptedSecret = "enc-pass",
            )

            val h = createHarness(
                testScope = this,
                initialServers = listOf(dualHost, directOnlyHost),
            )
            val wizardJob = backgroundScope.launch { h.viewModel.wizardUiState.collect {} }
            advanceUntilIdle()

            h.viewModel.openCloudWizard()
            advanceUntilIdle()
            assertEquals("srv-dual-neburst", h.viewModel.wizardUiState.value.selectedServerId)
            assertEquals(
                SshConnectionMode.DIRECT_SSH,
                h.viewModel.wizardUiState.value.selectedServer?.resolvedRemoteExecutionMode,
            )

            // 1. Initial probe fails under DIRECT_SSH (e.g. VPN blocked port 22)
            h.gateway.envProbeResult = Result.failure(IOException("SSH 连接握手超时"))
            h.viewModel.probeSelectedCloudServer()
            advanceUntilIdle()
            assertEquals(
                "SSH 连接握手超时",
                h.viewModel.wizardUiState.value.envProbe?.probeError,
            )

            // 2. User switches to PANEL_TERMINAL inside wizard -> vault updated, error cleared, auto re-probe succeeds!
            h.gateway.envProbeResult = Result.success(
                RemoteEnvProbeResult(
                    python3Available = true,
                    pythonVersion = "3.12.3",
                    isRoot = true,
                    hasSystemd = true,
                    hasCrontab = true,
                    totalMemoryMb = 2048L,
                    availableMemoryMb = 1600L,
                    isDaemonRunning = false,
                    keepAliveMode = RemoteKeepAliveMode.SYSTEMD_SYSTEM,
                ),
            )
            h.viewModel.setCloudServerConnectionMode("srv-dual-neburst", SshConnectionMode.PANEL_TERMINAL)
            advanceUntilIdle()

            val updatedWizard = h.viewModel.wizardUiState.value
            assertEquals(
                SshConnectionMode.PANEL_TERMINAL,
                updatedWizard.selectedServer?.resolvedRemoteExecutionMode,
            )
            assertEquals(null, updatedWizard.envProbe?.probeError)
            assertTrue(updatedWizard.envProbe?.python3Available == true)
            assertEquals("3.12.3", updatedWizard.envProbe?.python3Version)

            // 3. Direct-only host ignores mode switch to PANEL_TERMINAL cleanly
            h.viewModel.setCloudServerConnectionMode("srv-direct-only", SshConnectionMode.PANEL_TERMINAL)
            advanceUntilIdle()
            val directOnlyAfter = h.viewModel.wizardUiState.value.availableServers
                .first { it.id == "srv-direct-only" }
            assertEquals(SshConnectionMode.DIRECT_SSH, directOnlyAfter.resolvedRemoteExecutionMode)

            wizardJob.cancel()
        }

    @Test
    fun `migrateCloudHost validates wizard edits, sends isolated credentials instead of global secrets, and does not persist override on SSH failure`() =
        runTest(testDispatcher) {
            val h = createHarness(this)
            val wizardJob = backgroundScope.launch { h.viewModel.wizardUiState.collect {} }
            advanceUntilIdle()

            // Initial deploy on srv-hk using global Telegram bot
            h.coordinator.deployAndEnable(
                serverId = "srv-hk",
                flareSolverrMode = CloudFlareSolverrMode.DISABLED,
                heartbeatDigestMode = CloudHeartbeatDigestMode.OFF,
                pushCredentialUploadConsented = true,
            ).getOrThrow()
            advanceUntilIdle()

            // Open wizard, enable isolated override with INCOMPLETE draft -> migration must be blocked locally
            h.viewModel.openCloudWizard()
            advanceUntilIdle()
            h.viewModel.setWizardUseIsolatedPushOverride(true)
            h.viewModel.updateWizardIsolatedPushDraft(
                RemotePushOverrideDraft(
                    telegramEnabled = true,
                    telegramBotToken = "55555:AA_INCOMPLETE",
                    telegramChatId = "",
                ),
            )
            h.viewModel.migrateCloudHost("srv-jp")
            advanceUntilIdle()
            assertEquals(0, h.gateway.migrateCalls.size)
            assertNotNull(h.viewModel.wizardUiState.value.operationError)
            assertEquals("", h.overrideStore.ensureLoaded().telegram.botToken)

            // Complete valid isolated draft + update FlareSolverr & heartbeat, but simulate SSH failure:
            // remotePushOverrideStore must NOT be mutated when migration fails!
            h.viewModel.updateWizardIsolatedPushDraft(
                RemotePushOverrideDraft(
                    telegramEnabled = true,
                    telegramBotToken = "77777:AA_ISOLATED_NAT_BOT",
                    telegramChatId = "-100999888",
                ),
            )
            h.viewModel.setWizardFlareSolverrMode(RemoteFlareSolverrMode.EXTERNAL_URL)
            h.viewModel.setWizardExternalFlareSolverrUrl("http://10.0.0.5:8191")
            h.viewModel.setWizardHeartbeatSchedule(RemoteHeartbeatSchedule.WEEKLY)
            h.gateway.migrateResultOverride = Result.failure(IOException("Target VPS SSH timeout"))

            h.viewModel.migrateCloudHost("srv-jp")
            advanceUntilIdle()
            assertEquals(1, h.gateway.migrateCalls.size)
            // Crucial P0 check: payload sent to srv-jp used the ISOLATED bot token, NEVER the global bot!
            val failedAttemptCfg = h.gateway.migrateCalls.single().third
            assertEquals("77777:AA_ISOLATED_NAT_BOT", failedAttemptCfg.pushChannels.telegram.botToken)
            assertEquals("http://10.0.0.5:8191", failedAttemptCfg.flareSolverr.baseUrl)
            assertEquals(RemoteHeartbeatDigestMode.WEEKLY, failedAttemptCfg.heartbeatMode)
            // Failed SSH did NOT persist override store
            assertEquals("", h.overrideStore.ensureLoaded().telegram.botToken)

            // Retry with SSH succeeding -> override store is persisted and settings updated
            h.gateway.migrateResultOverride = null
            h.viewModel.migrateCloudHost("srv-jp")
            advanceUntilIdle()
            assertEquals(2, h.gateway.migrateCalls.size)
            assertEquals("77777:AA_ISOLATED_NAT_BOT", h.overrideStore.ensureLoaded().telegram.botToken)
            val savedCloud = h.repository.getSettingsSnapshot().cloudHost
            assertEquals("srv-jp", savedCloud.hostedServerId)
            assertTrue(savedCloud.usePushChannelOverride)
            assertEquals(CloudFlareSolverrMode.CUSTOM_URL, savedCloud.flareSolverrMode)
            assertEquals(CloudHeartbeatDigestMode.WEEKLY, savedCloud.heartbeatDigestMode)

            wizardJob.cancel()
        }

    @Test
    fun `probing another server does not contaminate hosted server probe across wizard reopen`() =
        runTest(testDispatcher) {
            val h = createHarness(this)
            val wizardJob = backgroundScope.launch { h.viewModel.wizardUiState.collect {} }
            advanceUntilIdle()

            h.gateway.envProbeByServer["srv-hk"] = Result.success(
                RemoteEnvProbeResult(
                    python3Available = true,
                    pythonVersion = "3.11.4",
                    isRoot = true,
                    hasSystemd = true,
                    hasDocker = true,
                    dockerDaemonReady = true,
                    totalMemoryMb = 4096L,
                    availableMemoryMb = 3000L,
                    localFlareSolverrReachable = true,
                    installedScriptVersion = 4,
                    isDaemonRunning = true,
                    keepAliveMode = RemoteKeepAliveMode.SYSTEMD_SYSTEM,
                ),
            )
            h.gateway.envProbeByServer["srv-jp"] = Result.success(
                RemoteEnvProbeResult(
                    python3Available = false,
                    pythonVersion = "",
                    isRoot = false,
                    hasSystemd = false,
                    hasCrontab = false,
                    hasDocker = false,
                    dockerDaemonReady = false,
                    totalMemoryMb = 512L,
                    availableMemoryMb = 200L,
                    localFlareSolverrReachable = false,
                    isDaemonRunning = false,
                    keepAliveMode = RemoteKeepAliveMode.NONE,
                ),
            )

            // Deploy on srv-hk (4GB RAM, Python 3, Docker, FlareSolverr running)
            h.coordinator.deployAndEnable(
                serverId = "srv-hk",
                flareSolverrMode = CloudFlareSolverrMode.LOOPBACK_127_0_0_1,
                pushCredentialUploadConsented = true,
            ).getOrThrow()
            advanceUntilIdle()

            // Open wizard, probe srv-hk, then select & probe srv-jp (512MB RAM, no Python 3)
            h.viewModel.openCloudWizard()
            advanceUntilIdle()
            h.viewModel.probeSelectedCloudServer()
            advanceUntilIdle()
            assertEquals(4096, h.viewModel.wizardUiState.value.envProbe?.totalMemoryMb)
            assertTrue(h.viewModel.wizardUiState.value.envProbe?.daemonRunning == true)
            assertEquals(4, h.viewModel.wizardUiState.value.envProbe?.installedScriptVersion)

            h.viewModel.selectCloudServer("srv-jp")
            advanceUntilIdle()
            assertTrue(h.viewModel.wizardUiState.value.isSwitchingHost)
            h.viewModel.probeSelectedCloudServer()
            advanceUntilIdle()
            assertEquals(512, h.viewModel.wizardUiState.value.envProbe?.totalMemoryMb)
            assertFalse(h.viewModel.wizardUiState.value.envProbe?.python3Available == true)

            // Close and reopen wizard -> srv-hk is selected and MUST keep its 4096MB probe, NOT srv-jp's 512MB probe!
            h.viewModel.dismissCloudWizard()
            h.viewModel.openCloudWizard()
            advanceUntilIdle()
            assertEquals("srv-hk", h.viewModel.wizardUiState.value.selectedServerId)
            val hkProbe = requireNotNull(h.viewModel.wizardUiState.value.envProbe)
            assertEquals(4096, hkProbe.totalMemoryMb)
            assertTrue(hkProbe.python3Available)
            assertTrue(hkProbe.loopbackFlareSolverrRunning)

            wizardJob.cancel()
        }

    @Test
    fun `deployLoopbackFlareSolverr before env probe marks verified, test push validates locally, and detour preserves draft`() =
        runTest(testDispatcher) {
            val h = createHarness(this)
            val wizardJob = backgroundScope.launch { h.viewModel.wizardUiState.collect {} }
            advanceUntilIdle()

            h.viewModel.openCloudWizard()
            advanceUntilIdle()
            // Deploy loopback FlareSolverr BEFORE running env probe
            assertEquals(null, h.viewModel.wizardUiState.value.envProbe)
            h.viewModel.deployLoopbackFlareSolverrFromWizard()
            advanceUntilIdle()
            assertTrue(h.viewModel.wizardUiState.value.isLoopbackFlareSolverrVerified)
            assertTrue(h.viewModel.wizardUiState.value.isLoopbackFlareSolverrRunningEffective)
            assertEquals(true, h.viewModel.wizardUiState.value.flareSolverrDeploySuccess)

            // Invalid Thread ID in isolated override blocks test push locally (no gateway call)
            h.viewModel.setWizardUseIsolatedPushOverride(true)
            h.viewModel.updateWizardIsolatedPushDraft(
                RemotePushOverrideDraft(
                    telegramEnabled = true,
                    telegramBotToken = "123:abc",
                    telegramChatId = "456",
                    telegramThreadId = "not-a-number",
                ),
            )
            h.viewModel.sendRemoteTestPushFromWizard()
            advanceUntilIdle()
            assertEquals(0, h.gateway.testPushCalls.size)
            assertEquals(false, h.viewModel.wizardUiState.value.remoteTestPushSuccess)

            // Detour to SSH vault / notification center preserves unsaved wizard inputs on reopen
            h.viewModel.setWizardExternalFlareSolverrUrl("http://192.168.50.2:8191")
            h.viewModel.dismissCloudWizardForDetour()
            h.viewModel.openCloudWizard()
            advanceUntilIdle()
            assertEquals("http://192.168.50.2:8191", h.viewModel.wizardUiState.value.externalFlareSolverrUrl)
            assertTrue(h.viewModel.wizardUiState.value.useIsolatedPushOverride)

            wizardJob.cancel()
        }

    @Test
    fun `onScreenResumed throttles cloud pulls within 30s and pulls after throttle window`() =
        runTest(testDispatcher) {
            val h = createHarness(this)
            advanceUntilIdle()

            h.coordinator.deployAndEnable(
                serverId = "srv-hk",
                flareSolverrMode = CloudFlareSolverrMode.DISABLED,
                pushCredentialUploadConsented = true,
            ).getOrThrow()
            advanceUntilIdle()

            h.viewModel.onScreenEntered()
            advanceUntilIdle()
            assertEquals(1, h.gateway.pullCount)

            // Resuming 10s later is throttled
            fakeNowMillis += 10_000L
            h.viewModel.onScreenResumed()
            advanceUntilIdle()
            assertEquals(1, h.gateway.pullCount)

            // Resuming after 30s triggers a fresh pull
            fakeNowMillis += 25_000L
            h.viewModel.onScreenResumed()
            advanceUntilIdle()
            assertEquals(2, h.gateway.pullCount)
        }

    @Test
    fun `migrateCloudHost and host-switch deploy surface warningSummary instead of claiming old host wiped`() =
        runTest(testDispatcher) {
            val h = createHarness(this)
            val wizardJob = backgroundScope.launch { h.viewModel.wizardUiState.collect {} }
            val snackbars = mutableListOf<String>()
            val snackbarJob = backgroundScope.launch {
                h.viewModel.snackbarMessages.collect { snackbars += it }
            }
            advanceUntilIdle()

            // Initial deploy on srv-hk
            h.coordinator.deployAndEnable(
                serverId = "srv-hk",
                flareSolverrMode = CloudFlareSolverrMode.DISABLED,
                pushCredentialUploadConsented = true,
            ).getOrThrow()
            advanceUntilIdle()

            val partialWipeWarning =
                "新主机已部署运行，但旧主机清理失败（请手动停用旧主机守护进程）：Connection timed out"
            h.gateway.migrateResultOverride = Result.success(
                RemoteEnvProbeResult(
                    python3Available = true,
                    pythonVersion = "3.11.4",
                    isRoot = true,
                    hasSystemd = true,
                    hasCrontab = true,
                    totalMemoryMb = 2048L,
                    availableMemoryMb = 1400L,
                    isDaemonRunning = true,
                    keepAliveMode = RemoteKeepAliveMode.SYSTEMD_SYSTEM,
                    warningSummary = partialWipeWarning,
                ),
            )

            // 1. Direct migrateCloudHost surfaces warningSummary (never claims old host wiped)
            h.viewModel.openCloudWizard()
            advanceUntilIdle()
            h.viewModel.migrateCloudHost("srv-jp")
            advanceUntilIdle()
            assertEquals(partialWipeWarning, snackbars.last())
            assertFalse(snackbars.last().contains("旧主机凭据已清理"))

            // 2. Host-switching via confirmDeployOrUpdateCloudHost (srv-jp -> srv-hk) also surfaces warningSummary
            h.viewModel.openCloudWizard()
            advanceUntilIdle()
            h.viewModel.selectCloudServer("srv-hk")
            h.viewModel.confirmDeployOrUpdateCloudHost()
            advanceUntilIdle()
            assertEquals(partialWipeWarning, snackbars.last())
            assertFalse(snackbars.last().contains("旧主机凭据已清理"))

            snackbarJob.cancel()
            wizardJob.cancel()
        }
}
