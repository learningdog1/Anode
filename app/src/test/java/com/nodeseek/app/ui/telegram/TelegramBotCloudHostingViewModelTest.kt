package com.nodeseek.app.ui.telegram

import com.nodeseek.app.domain.alerts.AlertForwarder
import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.alerts.ChannelDeliveryResult
import com.nodeseek.app.domain.alerts.ForwardableAlertEvent
import com.nodeseek.app.domain.alerts.TelegramBotProfile
import com.nodeseek.app.domain.alerts.TelegramDetectedChat
import com.nodeseek.app.domain.alerts.TelegramForwardConfig
import com.nodeseek.app.domain.alerts.TelegramNotificationType
import com.nodeseek.app.domain.backup.AppSettingsBackupDto
import com.nodeseek.app.domain.model.AccountSession
import com.nodeseek.app.domain.model.AppSettings
import com.nodeseek.app.domain.model.ThemeMode
import com.nodeseek.app.domain.repository.SessionRepository
import com.nodeseek.app.domain.repository.SettingsRepository
import com.nodeseek.app.domain.repository.SignInStepResult
import com.nodeseek.app.domain.restock.CloudHostHealthState
import com.nodeseek.app.domain.restock.CloudRestockHostSettings
import com.nodeseek.app.domain.restock.RestockEventRecord
import com.nodeseek.app.domain.restock.RestockMonitorSettings
import com.nodeseek.app.domain.restock.RestockRepository
import com.nodeseek.app.domain.restock.RestockWatchItem
import com.nodeseek.app.domain.restock.StockAnalysisResult
import com.nodeseek.app.domain.ssh.CustomSshPreset
import com.nodeseek.app.domain.ssh.DecryptedSshCredentials
import com.nodeseek.app.domain.ssh.SshAuthMethod
import com.nodeseek.app.domain.ssh.SshConnectionMode
import com.nodeseek.app.domain.ssh.SshExecutionRecord
import com.nodeseek.app.domain.ssh.SshServerDraft
import com.nodeseek.app.domain.ssh.SshServerProfile
import com.nodeseek.app.domain.ssh.SshVaultRepository
import com.nodeseek.app.domain.tgcloud.TgCloudCoordinatorContract
import com.nodeseek.app.domain.tgcloud.TgCloudCoordinatorState
import com.nodeseek.app.domain.tgcloud.TgCloudEnvProbe
import com.nodeseek.app.domain.tgcloud.TgCloudHealthCheckResult
import com.nodeseek.app.domain.tgcloud.TgCloudHealthState
import com.nodeseek.app.domain.tgcloud.TgCloudHostSettings
import com.nodeseek.app.domain.tgcloud.TgCloudModuleId
import com.nodeseek.app.domain.tgcloud.TgCloudModuleRuntimeSnapshot
import com.nodeseek.app.domain.tgcloud.TgCloudModuleStatus
import com.nodeseek.app.domain.tgcloud.TgCloudPollingTier
import com.nodeseek.app.domain.tgcloud.TgCloudSecrets
import com.nodeseek.app.domain.tgcloud.tgCloudModuleIdOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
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

@OptIn(ExperimentalCoroutinesApi::class)
class TelegramBotCloudHostingViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `status card model maps all 5 health states and independent restock cross-link accurately`() {
        val vps1 = directSshServer(id = "vps-1", alias = "DMIT-LAX", host = "1.2.3.4")
        val vps2 = panelTerminalServer(id = "vps-2", alias = "RackNerd-SJ", panelType = "NEZHA_V1")

        // 1. UNCONFIGURED + restock selected (local-only restock)
        val unconfigured = buildTgCloudStatusCardUiModel(
            cloudState = TgCloudCoordinatorState(),
            servers = listOf(vps1, vps2),
            restockCloudSettings = CloudRestockHostSettings(),
            isRestockTypeSelected = true,
            isTelegramBotConfigured = false,
        )
        assertEquals(TgCloudHealthState.UNCONFIGURED, unconfigured.healthState)
        assertFalse(unconfigured.isTelegramBotConfigured)
        assertTrue(unconfigured.restockCrossLink.visible)
        assertEquals("本机补货", unconfigured.restockCrossLink.badgeText)

        // 2. DEPLOYING
        val deploying = buildTgCloudStatusCardUiModel(
            cloudState = TgCloudCoordinatorState(
                settings = TgCloudHostSettings(hostedServerId = "vps-1", hostedServerAlias = "DMIT-LAX"),
                isDeploying = true,
            ),
            servers = listOf(vps1),
            restockCloudSettings = CloudRestockHostSettings(),
            isRestockTypeSelected = false,
            isTelegramBotConfigured = true,
        )
        assertEquals(TgCloudHealthState.DEPLOYING, deploying.healthState)
        assertFalse(deploying.restockCrossLink.visible)

        // 3. HEALTHY + independent restock cloud active
        val healthy = buildTgCloudStatusCardUiModel(
            cloudState = TgCloudCoordinatorState(
                settings = TgCloudHostSettings(
                    enabled = true,
                    hostedServerId = "vps-1",
                    hostedServerAlias = "",
                    pollingTier = TgCloudPollingTier.FAST,
                    boundAccountUid = 10086L,
                    boundAccountUsername = "NodeSeeker",
                    healthState = TgCloudHealthState.HEALTHY,
                    keepAliveModeLabel = "systemd",
                    lastSyncedEpochMillis = 1_700_000_000_000L,
                    lastHeartbeatEpochMillis = 1_700_000_060_000L,
                ),
            ),
            servers = listOf(vps1, vps2),
            restockCloudSettings = CloudRestockHostSettings(
                enabled = true,
                hostedServerId = "vps-2",
                hostedServerAliasSnapshot = "RackNerd-SJ",
                healthState = CloudHostHealthState.HEALTHY,
            ),
            isRestockTypeSelected = true,
            isTelegramBotConfigured = true,
        )
        assertEquals(TgCloudHealthState.HEALTHY, healthy.healthState)
        assertEquals("DMIT-LAX", healthy.resolvedServerDisplayName)
        assertEquals("systemd", healthy.keepAliveLabel)
        assertEquals("极速档", healthy.pollingTierShortLabel)
        assertEquals("@NodeSeeker", healthy.boundAccountLabel)
        assertTrue(healthy.restockCrossLink.visible)
        assertTrue(healthy.restockCrossLink.isCloudHosted)
        assertEquals("独立补货云端", healthy.restockCrossLink.badgeText)

        // 4. PARTIAL_DEGRADED with CF challenge on INBOX while public modules remain healthy
        val degraded = buildTgCloudStatusCardUiModel(
            cloudState = TgCloudCoordinatorState(
                settings = TgCloudHostSettings(
                    enabled = true,
                    hostedServerId = "vps-1",
                    hostedServerAlias = "DMIT-LAX",
                    healthState = TgCloudHealthState.PARTIAL_DEGRADED,
                ),
                moduleSnapshots = mapOf(
                    TgCloudModuleId.INBOX to TgCloudModuleRuntimeSnapshot(
                        moduleId = TgCloudModuleId.INBOX,
                        status = TgCloudModuleStatus.PAUSED_CF_CHALLENGE,
                    ),
                    TgCloudModuleId.RADAR_KEYWORD to TgCloudModuleRuntimeSnapshot(
                        moduleId = TgCloudModuleId.RADAR_KEYWORD,
                        status = TgCloudModuleStatus.HEALTHY,
                    ),
                    TgCloudModuleId.FLEET_PROBE to TgCloudModuleRuntimeSnapshot(
                        moduleId = TgCloudModuleId.FLEET_PROBE,
                        status = TgCloudModuleStatus.HEALTHY,
                    ),
                ),
            ),
            servers = listOf(vps1),
            restockCloudSettings = CloudRestockHostSettings(),
            isRestockTypeSelected = false,
            isTelegramBotConfigured = true,
        )
        assertEquals(TgCloudHealthState.PARTIAL_DEGRADED, degraded.healthState)
        assertTrue(degraded.degradedSummary.contains("安全验证"))
        assertTrue(degraded.degradedSummary.contains("公开 RSS 雷达与探针仍正常运行"))
        assertEquals(listOf("站内回复/私信 · 触发验证"), degraded.degradedModuleLabels)
        assertEquals(2, degraded.healthyModuleCount)

        // 5. OFFLINE_FALLBACK
        val offline = buildTgCloudStatusCardUiModel(
            cloudState = TgCloudCoordinatorState(
                settings = TgCloudHostSettings(
                    enabled = true,
                    hostedServerId = "vps-1",
                    hostedServerAlias = "DMIT-LAX",
                    healthState = TgCloudHealthState.OFFLINE_FALLBACK,
                    lastErrorSummary = "SSH timeout",
                ),
            ),
            servers = listOf(vps1),
            restockCloudSettings = CloudRestockHostSettings(),
            isRestockTypeSelected = false,
            isTelegramBotConfigured = true,
        )
        assertEquals(TgCloudHealthState.OFFLINE_FALLBACK, offline.healthState)
        assertEquals("SSH timeout", offline.errorSummary)
    }

    @Test
    fun `execution badge resolution covers all 14 TelegramNotificationTypes across cloud states`() {
        val restockCloudHealthy = CloudRestockHostSettings(
            enabled = true,
            hostedServerId = "vps-restock",
            healthState = CloudHostHealthState.HEALTHY,
        )

        // A. Cloud hosting OFF
        val offState = TgCloudCoordinatorState()
        for (type in TelegramNotificationType.entries) {
            val badge = resolveTelegramTypeExecutionBadge(
                type = type,
                cloudState = offState,
                restockCloudSettings = CloudRestockHostSettings(),
                isSeekMailApiKeyConfigured = false,
            )
            when (type) {
                TelegramNotificationType.RESTOCK_AVAILABLE -> {
                    assertEquals("本机补货", badge.label)
                    assertEquals(TelegramTypeExecutionBadgeTone.LOCAL_ONLY, badge.tone)
                }
                TelegramNotificationType.SSH_BENCHMARK_COMPLETED -> {
                    assertEquals("手机即时直推", badge.label)
                    assertEquals(TelegramTypeExecutionBadgeTone.LOCAL_DIRECT, badge.tone)
                }
                else -> {
                    assertEquals("仅本机轮询", badge.label)
                    assertEquals(TelegramTypeExecutionBadgeTone.LOCAL_ONLY, badge.tone)
                }
            }
        }

        // B. Cloud hosting HEALTHY (SeekMail OTP opt-in OFF) + Restock Cloud ON
        val healthyState = TgCloudCoordinatorState(
            settings = TgCloudHostSettings(
                enabled = true,
                hostedServerId = "vps-main",
                healthState = TgCloudHealthState.HEALTHY,
                seekMailCloudOtpEnabled = false,
            ),
        )
        for (type in TelegramNotificationType.entries) {
            val badge = resolveTelegramTypeExecutionBadge(
                type = type,
                cloudState = healthyState,
                restockCloudSettings = restockCloudHealthy,
                isSeekMailApiKeyConfigured = true,
            )
            when (type) {
                TelegramNotificationType.RESTOCK_AVAILABLE -> {
                    assertEquals("独立补货云端", badge.label)
                    assertEquals(TelegramTypeExecutionBadgeTone.INDEPENDENT_CLOUD, badge.tone)
                }
                TelegramNotificationType.SSH_BENCHMARK_COMPLETED -> {
                    assertEquals("手机即时直推", badge.label)
                    assertEquals(TelegramTypeExecutionBadgeTone.LOCAL_DIRECT, badge.tone)
                }
                TelegramNotificationType.SEEK_MAIL_OTP -> {
                    assertEquals("仅本机轮询", badge.label)
                    assertEquals(TelegramTypeExecutionBadgeTone.LOCAL_ONLY, badge.tone)
                }
                else -> {
                    assertEquals("Expected 云端 7×24 for $type", "云端 7×24", badge.label)
                    assertEquals(TelegramTypeExecutionBadgeTone.CLOUD_ACTIVE, badge.tone)
                }
            }
        }

        // C. SeekMail OTP opt-in ON with/without API key
        val otpEnabledState = healthyState.copy(
            settings = healthyState.settings.copy(seekMailCloudOtpEnabled = true),
        )
        assertEquals(
            "云端暂停·本机兜底",
            resolveTelegramTypeExecutionBadge(
                type = TelegramNotificationType.SEEK_MAIL_OTP,
                cloudState = otpEnabledState,
                isSeekMailApiKeyConfigured = false,
            ).label,
        )
        assertEquals(
            "云端 7×24",
            resolveTelegramTypeExecutionBadge(
                type = TelegramNotificationType.SEEK_MAIL_OTP,
                cloudState = otpEnabledState,
                isSeekMailApiKeyConfigured = true,
            ).label,
        )

        // D. PARTIAL_DEGRADED: INBOX paused due to auth expiry, RADAR_KEYWORD & FLEET_PROBE healthy
        val partialState = TgCloudCoordinatorState(
            settings = TgCloudHostSettings(
                enabled = true,
                hostedServerId = "vps-main",
                healthState = TgCloudHealthState.PARTIAL_DEGRADED,
            ),
            moduleSnapshots = mapOf(
                TgCloudModuleId.INBOX to TgCloudModuleRuntimeSnapshot(
                    moduleId = TgCloudModuleId.INBOX,
                    status = TgCloudModuleStatus.PAUSED_AUTH_EXPIRED,
                ),
                TgCloudModuleId.RADAR_KEYWORD to TgCloudModuleRuntimeSnapshot(
                    moduleId = TgCloudModuleId.RADAR_KEYWORD,
                    status = TgCloudModuleStatus.HEALTHY,
                ),
            ),
        )
        for (inboxType in listOf(
            TelegramNotificationType.FORUM_REPLY,
            TelegramNotificationType.FORUM_MENTION,
            TelegramNotificationType.DIRECT_MESSAGE,
        )) {
            val badge = resolveTelegramTypeExecutionBadge(inboxType, partialState)
            assertEquals("云端暂停·本机兜底", badge.label)
            assertEquals(TelegramTypeExecutionBadgeTone.CLOUD_DEGRADED, badge.tone)
        }
        assertEquals(
            "云端 7×24",
            resolveTelegramTypeExecutionBadge(TelegramNotificationType.RADAR_KEYWORD_HIT, partialState).label,
        )
        assertEquals(
            "云端 7×24",
            resolveTelegramTypeExecutionBadge(TelegramNotificationType.PROBE_OFFLINE, partialState).label,
        )

        // E. OFFLINE_FALLBACK: cloud modules fall back, SSH benchmark stays direct, restock stays independent
        val offlineState = TgCloudCoordinatorState(
            settings = TgCloudHostSettings(
                enabled = true,
                hostedServerId = "vps-main",
                healthState = TgCloudHealthState.OFFLINE_FALLBACK,
            ),
        )
        assertEquals(
            "云端暂停·本机兜底",
            resolveTelegramTypeExecutionBadge(TelegramNotificationType.RADAR_KEYWORD_HIT, offlineState).label,
        )
        assertEquals(
            "独立补货云端",
            resolveTelegramTypeExecutionBadge(
                TelegramNotificationType.RESTOCK_AVAILABLE,
                offlineState,
                restockCloudSettings = restockCloudHealthy,
            ).label,
        )
        assertEquals(
            "手机即时直推",
            resolveTelegramTypeExecutionBadge(TelegramNotificationType.SSH_BENCHMARK_COMPLETED, offlineState).label,
        )
    }

    @Test
    fun `wizard readiness validates Telegram config, SSH or Nezha-Komari terminal, Python 3_8+, cookie override, proxy, and consent`() {
        val panelServer = panelTerminalServer(id = "komari-1", alias = "Komari-JP", panelType = "KOMARI")
        val noCredServer = SshServerProfile(
            id = "no-cred",
            alias = "Incomplete",
            host = "10.0.0.2",
            encryptedSecret = "",
        )

        // 1. Missing Telegram config + missing server + missing consent
        val emptyResult = validateTgCloudWizardReadiness(TgCloudWizardUiState())
        assertFalse(emptyResult.isReady)
        assertTrue(TgCloudDeployBlockingIssue.MISSING_TELEGRAM_BOT_CONFIG in emptyResult.blockingIssues)
        assertTrue(TgCloudDeployBlockingIssue.MISSING_SSH_HOST in emptyResult.blockingIssues)
        assertTrue(TgCloudDeployBlockingIssue.MISSING_CREDENTIAL_CONSENT in emptyResult.blockingIssues)

        // 2. Host missing SSH credentials & no panel terminal
        val missingCredResult = validateTgCloudWizardReadiness(
            TgCloudWizardUiState(
                isTelegramBotConfigured = true,
                availableServers = listOf(noCredServer),
                selectedServerId = noCredServer.id,
                hasCredentialUploadConsent = true,
            ),
        )
        assertFalse(missingCredResult.isReady)
        assertTrue(TgCloudDeployBlockingIssue.SELECTED_HOST_MISSING_CREDENTIALS in missingCredResult.blockingIssues)

        // 3. Passwordless Komari panel terminal host with Python 3.7 fails Python 3.8+ check
        val oldPythonResult = validateTgCloudWizardReadiness(
            TgCloudWizardUiState(
                isTelegramBotConfigured = true,
                availableServers = listOf(panelServer),
                selectedServerId = panelServer.id,
                envProbe = TgCloudEnvProbeUiModel(
                    python3Available = true,
                    pythonVersion = "Python 3.7.12",
                    hasSystemd = true,
                ),
                hasCredentialUploadConsent = true,
            ),
        )
        assertFalse(oldPythonResult.isReady)
        assertTrue(TgCloudDeployBlockingIssue.PYTHON3_MISSING_OR_TOO_OLD in oldPythonResult.blockingIssues)

        // 4. Manual cookie override enabled without cookie & invalid proxy URL
        val badAdvancedResult = validateTgCloudWizardReadiness(
            TgCloudWizardUiState(
                isTelegramBotConfigured = true,
                availableServers = listOf(panelServer),
                selectedServerId = panelServer.id,
                envProbe = TgCloudEnvProbeUiModel(
                    python3Available = true,
                    pythonVersion = "Python 3.11.6",
                    hasSystemd = true,
                ),
                useManualCookieOverride = true,
                manualCookieInput = "   ",
                outboundProxyInput = "ftp://bad-proxy:21",
                seekMailCloudOtpEnabled = true,
                isSeekMailApiKeyConfigured = false,
                hasCredentialUploadConsent = true,
            ),
        )
        assertFalse(badAdvancedResult.isReady)
        assertTrue(TgCloudDeployBlockingIssue.MISSING_MANUAL_COOKIE in badAdvancedResult.blockingIssues)
        assertTrue(TgCloudDeployBlockingIssue.INVALID_OUTBOUND_PROXY in badAdvancedResult.blockingIssues)
        assertTrue(TgCloudDeployWarning.SEEK_MAIL_API_KEY_MISSING in badAdvancedResult.warnings)

        // 5. Valid Komari panel terminal host + valid socks5h proxy + valid manual cookie + consent
        val readyResult = validateTgCloudWizardReadiness(
            TgCloudWizardUiState(
                isTelegramBotConfigured = true,
                availableServers = listOf(panelServer),
                selectedServerId = panelServer.id,
                envProbe = TgCloudEnvProbeUiModel(
                    python3Available = true,
                    pythonVersion = "Python 3.11.6",
                    hasCrontab = true,
                ),
                useManualCookieOverride = true,
                manualCookieInput = "smac=abc; session=xyz",
                outboundProxyInput = "socks5h://user:pass@127.0.0.1:1080",
                hasCredentialUploadConsent = true,
            ),
        )
        assertTrue(readyResult.isReady)
        assertTrue(readyResult.blockingIssues.isEmpty())

        // Helper assertions
        assertTrue(isValidOutboundProxyUrl("http://127.0.0.1:7890"))
        assertTrue(isValidOutboundProxyUrl("https://proxy.example.com:8443"))
        assertTrue(isValidOutboundProxyUrl("socks5://10.0.0.1:1080"))
        assertTrue(isValidOutboundProxyUrl("socks5h://u:p@proxy.local:1080"))
        assertFalse(isValidOutboundProxyUrl("ftp://proxy.local:21"))
        assertFalse(isValidOutboundProxyUrl("http://"))
        assertFalse(isValidOutboundProxyUrl("socks5://bad host:1080"))

        assertTrue(isPythonVersionSupported("Python 3.8.0"))
        assertTrue(isPythonVersionSupported("Python 3.12.3"))
        assertTrue(isPythonVersionSupported("4.0.0"))
        assertFalse(isPythonVersionSupported("Python 3.6.9"))
        assertFalse(isPythonVersionSupported("Python 2.7.18"))
    }

    @Test
    fun `viewModel wizard probe, remote test push, deploy, sync, checkHealth, migrate, and uninstall flows`() =
        runTest(testDispatcher) {
            val configuredForwarder = FakeAlertForwarder(
                AlertForwardingConfig(
                    enabled = true,
                    telegram = TelegramForwardConfig(
                        enabled = true,
                        botToken = "123456:Valid_Token",
                        chatId = "10086",
                    ),
                ),
            )
            val coordinator = FakeTgCloudCoordinator()
            val vps1 = directSshServer(id = "vps-1", alias = "Main-LAX", host = "1.1.1.1")
            val vps2 = panelTerminalServer(id = "vps-2", alias = "Backup-JP", panelType = "NEZHA_V1")
            val vault = FakeSshVaultRepository(listOf(vps1, vps2))
            val sessionRepo = FakeSessionRepository(AccountSession(uid = 9527L, username = "AnodeUser"))
            val settingsRepo = FakeSettingsRepository(AppSettings(seekMailApiKey = "sk-seek-123"))
            val restockRepo = FakeRestockRepository(
                RestockMonitorSettings(
                    cloudHost = CloudRestockHostSettings(
                        enabled = true,
                        hostedServerId = "vps-2",
                        hostedServerAliasSnapshot = "Backup-JP",
                        healthState = CloudHostHealthState.HEALTHY,
                    ),
                ),
            )

            val viewModel = TelegramBotViewModel(
                alertForwarder = configuredForwarder,
                tgCloudCoordinator = coordinator,
                sshVaultRepository = vault,
                sessionRepository = sessionRepo,
                settingsRepository = settingsRepo,
                restockRepository = restockRepo,
                clockMillis = { 1_700_000_000_000L },
            )
            val wizardCollector = launch { viewModel.cloudWizardUiState.collect {} }
            advanceUntilIdle()

            assertTrue(vault.ensureLoadedCount >= 1)
            assertEquals(9527L, viewModel.uiState.value.currentSessionUid)
            assertEquals("AnodeUser", viewModel.uiState.value.currentSessionUsername)
            assertTrue(viewModel.uiState.value.isSeekMailApiKeyConfigured)

            // 1. Open wizard & verify default hydration
            viewModel.openCloudWizard()
            advanceUntilIdle()
            assertTrue(viewModel.isCloudWizardOpen.value)
            assertEquals("vps-1", viewModel.cloudWizardUiState.value.selectedServerId)
            assertEquals(TgCloudPollingTier.STANDARD, viewModel.cloudWizardUiState.value.pollingTier)
            assertFalse(viewModel.cloudWizardUiState.value.seekMailCloudOtpEnabled)
            assertTrue(viewModel.cloudWizardUiState.value.interactiveStatusCommandEnabled)

            // 2. Probe selected VPS
            coordinator.probeResult = Result.success(
                TgCloudEnvProbe(
                    python3Available = true,
                    pythonVersion = "Python 3.11.4",
                    hasSystemd = true,
                    totalMemoryMb = 1024,
                    availableMemoryMb = 640,
                    keepAliveModeLabel = "systemd",
                ),
            )
            viewModel.probeSelectedCloudServer()
            advanceUntilIdle()
            assertEquals(listOf("vps-1"), coordinator.probeCalls)
            assertEquals("Python 3.11.4", viewModel.cloudWizardUiState.value.envProbe?.pythonVersion)
            assertTrue(viewModel.cloudWizardUiState.value.envProbe?.isPython38OrNewer == true)

            // 3. Configure options & reject invalid outbound proxy on test push
            viewModel.selectCloudPollingTier(TgCloudPollingTier.FAST)
            viewModel.setCloudSeekMailOtpEnabled(true)
            viewModel.setCloudInteractiveStatusEnabled(true)
            viewModel.setCloudUseManualCookieOverride(true)
            viewModel.onCloudManualCookieChange("smac=token123")
            viewModel.onCloudManualUserAgentChange("Custom-UA/1.0")
            viewModel.onCloudOutboundProxyChange("ftp://invalid")
            viewModel.sendCloudRemoteTestPush()
            advanceUntilIdle()
            assertEquals(0, coordinator.testPushCalls.size)
            assertEquals(false, viewModel.cloudWizardUiState.value.remoteTestPushSuccess)

            // 4. Valid proxy -> remote test push passes transient override WITHOUT persisting secrets
            viewModel.onCloudOutboundProxyChange("socks5h://127.0.0.1:1080")
            viewModel.sendCloudRemoteTestPush()
            advanceUntilIdle()
            assertEquals(listOf("vps-1"), coordinator.testPushCalls)
            assertEquals(listOf("socks5h://127.0.0.1:1080"), coordinator.testPushProxyOverrides)
            assertEquals(true, viewModel.cloudWizardUiState.value.remoteTestPushSuccess)
            assertEquals("", coordinator.stateFlow.value.secrets.outboundProxyUrl)

            // 5. Deploy blocked until consent is checked
            viewModel.confirmDeployOrSyncCloudHost()
            advanceUntilIdle()
            assertEquals(0, coordinator.deployCalls.size)
            assertNotNull(viewModel.cloudWizardUiState.value.operationError)

            // 6. Grant consent and deploy -> NOW secrets including proxy are persisted
            viewModel.setCloudCredentialUploadConsent(true)
            viewModel.confirmDeployOrSyncCloudHost()
            advanceUntilIdle()
            assertEquals(1, coordinator.deployCalls.size)
            val deployCall = coordinator.deployCalls.single()
            assertEquals("vps-1", deployCall.serverId)
            assertEquals(TgCloudPollingTier.FAST, deployCall.pollingTier)
            assertEquals(true, deployCall.useManualCookieOverride)
            assertEquals(true, deployCall.seekMailCloudOtpEnabled)
            assertEquals(true, deployCall.interactiveStatusCommandEnabled)
            assertEquals(true, deployCall.credentialUploadConsented)
            assertEquals("smac=token123", coordinator.stateFlow.value.secrets.manualCookieHeader)
            assertEquals("Custom-UA/1.0", coordinator.stateFlow.value.secrets.manualUserAgent)
            assertEquals("socks5h://127.0.0.1:1080", coordinator.stateFlow.value.secrets.outboundProxyUrl)
            assertFalse(viewModel.isCloudWizardOpen.value)
            assertEquals(TgCloudHealthState.HEALTHY, viewModel.uiState.value.cloudStatusCardModel.healthState)

            // 7. Quick actions: syncNow & checkHealthNow
            viewModel.syncCloudNow()
            viewModel.checkCloudHealthNow(force = true)
            advanceUntilIdle()
            assertEquals(1, coordinator.syncCalls)
            assertEquals(listOf(true), coordinator.healthCheckCalls)

            // 8. Re-open wizard & migrate to vps-2
            viewModel.openCloudWizard()
            advanceUntilIdle()
            assertTrue(viewModel.cloudWizardUiState.value.isAlreadyHosted)
            viewModel.migrateCloudHost("vps-2")
            advanceUntilIdle()
            assertEquals(listOf("vps-2"), coordinator.migrateCalls)
            assertFalse(viewModel.isCloudWizardOpen.value)
            assertEquals("vps-2", coordinator.stateFlow.value.settings.hostedServerId)

            // 9. Uninstall & wipe
            viewModel.openCloudWizard()
            advanceUntilIdle()
            viewModel.uninstallAndDisableCloudHost()
            advanceUntilIdle()
            assertEquals(1, coordinator.uninstallCalls)
            assertFalse(viewModel.isCloudWizardOpen.value)
            assertEquals(TgCloudHealthState.UNCONFIGURED, viewModel.uiState.value.cloudStatusCardModel.healthState)

            wizardCollector.cancel()
        }

    @Test
    fun `dual-mode connection switch re-probes server and deploy or uninstall failure keeps wizard open with error`() =
        runTest(testDispatcher) {
            val dualServer = SshServerProfile(
                id = "dual-1",
                alias = "Dual-Mode-VPS",
                host = "2.2.2.2",
                port = 22,
                username = "root",
                authMethod = SshAuthMethod.PASSWORD,
                encryptedSecret = "enc-pass",
                probePanelId = "panel-1",
                probePanelName = "NezhaV1",
                probePanelType = "NEZHA_V1",
                probeServerId = "9",
                connectionMode = SshConnectionMode.DIRECT_SSH,
            )
            val forwarder = FakeAlertForwarder(
                AlertForwardingConfig(
                    enabled = true,
                    telegram = TelegramForwardConfig(
                        enabled = true,
                        botToken = "123456:Valid_Token",
                        chatId = "10086",
                    ),
                ),
            )
            val coordinator = FakeTgCloudCoordinator()
            val vault = FakeSshVaultRepository(listOf(dualServer))

            val viewModel = TelegramBotViewModel(
                alertForwarder = forwarder,
                tgCloudCoordinator = coordinator,
                sshVaultRepository = vault,
            )
            val wizardCollector = launch { viewModel.cloudWizardUiState.collect {} }
            advanceUntilIdle()

            viewModel.openCloudWizard()
            advanceUntilIdle()
            assertEquals(SshConnectionMode.DIRECT_SSH, viewModel.cloudWizardUiState.value.selectedServer?.resolvedRemoteExecutionMode)

            // Switch to Nezha v1 panel terminal mode -> updates vault & auto re-probes
            viewModel.switchCloudServerConnectionMode(dualServer.id, SshConnectionMode.PANEL_TERMINAL)
            advanceUntilIdle()
            assertEquals(SshConnectionMode.PANEL_TERMINAL, viewModel.cloudWizardUiState.value.selectedServer?.resolvedRemoteExecutionMode)
            assertEquals(listOf("dual-1"), coordinator.probeCalls)

            // Deploy failure keeps wizard open and populates operationError
            coordinator.probeResult = Result.failure(IllegalStateException("SSH handshake refused"))
            viewModel.setCloudCredentialUploadConsent(true)
            viewModel.confirmDeployOrSyncCloudHost()
            advanceUntilIdle()
            assertTrue(viewModel.isCloudWizardOpen.value)
            assertEquals("SSH handshake refused", viewModel.cloudWizardUiState.value.operationError)

            wizardCollector.cancel()
        }

    @Test
    fun `updateSecrets Keystore or IO exception is caught cleanly in sendCloudRemoteTestPush and confirmDeployOrSyncCloudHost`() =
        runTest(testDispatcher) {
            val server = directSshServer(id = "vps-sec", alias = "Keystore-VPS", host = "3.3.3.3")
            val forwarder = FakeAlertForwarder(
                AlertForwardingConfig(
                    enabled = true,
                    telegram = TelegramForwardConfig(
                        enabled = true,
                        botToken = "123456:Valid_Token",
                        chatId = "10086",
                    ),
                ),
            )
            val coordinator = FakeTgCloudCoordinator().apply {
                updateSecretsException = IllegalStateException("Keystore write failed")
            }
            val vault = FakeSshVaultRepository(listOf(server))

            val viewModel = TelegramBotViewModel(
                alertForwarder = forwarder,
                tgCloudCoordinator = coordinator,
                sshVaultRepository = vault,
            )
            val wizardCollector = launch { viewModel.cloudWizardUiState.collect {} }
            advanceUntilIdle()

            viewModel.openCloudWizard()
            advanceUntilIdle()

            // 1. Test push does NOT touch updateSecrets (passes draft proxy as transient override only)
            viewModel.onCloudOutboundProxyChange("socks5h://127.0.0.1:1080")
            viewModel.sendCloudRemoteTestPush()
            advanceUntilIdle()
            assertFalse(viewModel.cloudWizardUiState.value.isSendingRemoteTestPush)
            assertEquals(true, viewModel.cloudWizardUiState.value.remoteTestPushSuccess)
            assertEquals(listOf("vps-sec"), coordinator.testPushCalls)
            assertEquals(listOf("socks5h://127.0.0.1:1080"), coordinator.testPushProxyOverrides)
            assertEquals("", coordinator.stateFlow.value.secrets.outboundProxyUrl)

            // 2. Deploy catches updateSecrets exception without crashing viewModelScope
            viewModel.setCloudCredentialUploadConsent(true)
            viewModel.confirmDeployOrSyncCloudHost()
            advanceUntilIdle()
            assertTrue(viewModel.isCloudWizardOpen.value)
            assertFalse(viewModel.cloudWizardUiState.value.isSubmittingDeploy)
            assertEquals("Keystore write failed", viewModel.cloudWizardUiState.value.operationError)
            assertEquals(0, coordinator.deployCalls.size)

            wizardCollector.cancel()
        }

    @Test
    fun `uninstallAndDisableCloudHost enables two-step force local unbind when remote host is unreachable`() =
        runTest(testDispatcher) {
            val server = directSshServer(id = "vps-dead", alias = "Dead-VPS", host = "9.9.9.9")
            val forwarder = FakeAlertForwarder(
                AlertForwardingConfig(
                    enabled = true,
                    telegram = TelegramForwardConfig(
                        enabled = true,
                        botToken = "123456:Valid_Token",
                        chatId = "10086",
                    ),
                ),
            )
            val coordinator = FakeTgCloudCoordinator().apply {
                updateSettings {
                    it.copy(
                        enabled = true,
                        hostedServerId = "vps-dead",
                        hostedServerAlias = "Dead-VPS",
                        healthState = TgCloudHealthState.OFFLINE_FALLBACK,
                    )
                }
                uninstallResult = Result.failure(IllegalStateException("SSH 连接超时"))
            }
            val vault = FakeSshVaultRepository(listOf(server))
            val viewModel = TelegramBotViewModel(
                alertForwarder = forwarder,
                tgCloudCoordinator = coordinator,
                sshVaultRepository = vault,
            )
            val wizardCollector = launch { viewModel.cloudWizardUiState.collect {} }
            advanceUntilIdle()

            viewModel.openCloudWizard()
            advanceUntilIdle()
            assertFalse(viewModel.cloudWizardUiState.value.canForceLocalUnbind)

            // First uninstall attempt hits unreachable VPS -> keeps wizard open & enables force local unbind
            viewModel.uninstallAndDisableCloudHost()
            advanceUntilIdle()
            assertEquals(listOf(false), coordinator.uninstallForceFlags)
            assertTrue(viewModel.isCloudWizardOpen.value)
            assertTrue(viewModel.cloudWizardUiState.value.canForceLocalUnbind)
            assertTrue(viewModel.cloudWizardUiState.value.operationError.orEmpty().contains("强制"))

            // Second tap automatically passes forceLocalUnbindOnRemoteError = true and clears local state
            viewModel.uninstallAndDisableCloudHost()
            advanceUntilIdle()
            assertEquals(listOf(false, true), coordinator.uninstallForceFlags)
            assertFalse(viewModel.isCloudWizardOpen.value)
            assertEquals(TgCloudHealthState.UNCONFIGURED, viewModel.uiState.value.cloudStatusCardModel.healthState)

            wizardCollector.cancel()
        }

    private fun directSshServer(
        id: String,
        alias: String,
        host: String,
    ) = SshServerProfile(
        id = id,
        alias = alias,
        host = host,
        port = 22,
        username = "root",
        authMethod = SshAuthMethod.PRIVATE_KEY,
        encryptedSecret = "enc-key",
    )

    private fun panelTerminalServer(
        id: String,
        alias: String,
        panelType: String,
    ) = SshServerProfile(
        id = id,
        alias = alias,
        host = "",
        encryptedSecret = "",
        probePanelId = "panel-1",
        probePanelName = "MyProbe",
        probePanelType = panelType,
        probeServerId = "42",
        connectionMode = SshConnectionMode.PANEL_TERMINAL,
    )

    private data class DeployCall(
        val serverId: String,
        val pollingTier: TgCloudPollingTier?,
        val useManualCookieOverride: Boolean?,
        val seekMailCloudOtpEnabled: Boolean?,
        val interactiveStatusCommandEnabled: Boolean?,
        val credentialUploadConsented: Boolean,
    )

    private class FakeTgCloudCoordinator : TgCloudCoordinatorContract {
        private val _stateFlow = MutableStateFlow(TgCloudCoordinatorState(isExecutionPortAvailable = true))
        override val stateFlow: StateFlow<TgCloudCoordinatorState> = _stateFlow.asStateFlow()

        var probeResult: Result<TgCloudEnvProbe> = Result.success(
            TgCloudEnvProbe(
                python3Available = true,
                pythonVersion = "Python 3.11.0",
                hasSystemd = true,
                totalMemoryMb = 1024,
                availableMemoryMb = 768,
                keepAliveModeLabel = "systemd",
            ),
        )
        var testPushResult: Result<Unit> = Result.success(Unit)
        var syncResult: Result<Unit> = Result.success(Unit)
        var uninstallResult: Result<Unit> = Result.success(Unit)
        var updateSecretsException: Throwable? = null
        var healthCheckResult: Result<TgCloudHealthCheckResult> = Result.success(
            TgCloudHealthCheckResult(
                reachable = true,
                daemonRunning = true,
                keepAliveModeLabel = "systemd",
            ),
        )

        val probeCalls = mutableListOf<String>()
        val testPushCalls = mutableListOf<String?>()
        val testPushProxyOverrides = mutableListOf<String?>()
        val deployCalls = mutableListOf<DeployCall>()
        var syncCalls: Int = 0
        val healthCheckCalls = mutableListOf<Boolean>()
        val migrateCalls = mutableListOf<String>()
        var uninstallCalls: Int = 0
        val uninstallForceFlags = mutableListOf<Boolean>()
        var foregroundCalls: Int = 0

        override fun isTypeActivelyCloudHosted(type: TelegramNotificationType): Boolean {
            val moduleId = type.tgCloudModuleIdOrNull() ?: return false
            val settings = _stateFlow.value.settings
            if (!settings.isActivelyHosting) return false
            val snap = _stateFlow.value.moduleSnapshots[moduleId]
            return snap == null || !snap.status.isDegraded
        }

        override suspend fun probeEnvironment(serverId: String): Result<TgCloudEnvProbe> {
            probeCalls += serverId
            return probeResult
        }

        override suspend fun updateSettings(
            transform: (TgCloudHostSettings) -> TgCloudHostSettings,
        ): TgCloudHostSettings {
            var updated = _stateFlow.value.settings
            _stateFlow.update { state ->
                updated = transform(state.settings).normalized()
                state.copy(settings = updated)
            }
            return updated
        }

        override suspend fun updateSecrets(
            transform: (TgCloudSecrets) -> TgCloudSecrets,
        ): TgCloudSecrets {
            updateSecretsException?.let { throw it }
            var updated = _stateFlow.value.secrets
            _stateFlow.update { state ->
                updated = transform(state.secrets).normalized()
                state.copy(secrets = updated)
            }
            return updated
        }

        override suspend fun sendRemoteTestPush(
            serverId: String?,
            outboundProxyUrlOverride: String?,
        ): Result<Unit> {
            testPushCalls += serverId
            testPushProxyOverrides += outboundProxyUrlOverride
            return testPushResult
        }

        override suspend fun deployAndEnable(
            serverId: String,
            pollingTier: TgCloudPollingTier?,
            useManualCookieOverride: Boolean?,
            seekMailCloudOtpEnabled: Boolean?,
            interactiveStatusCommandEnabled: Boolean?,
            credentialUploadConsented: Boolean,
        ): Result<TgCloudEnvProbe> {
            deployCalls += DeployCall(
                serverId = serverId,
                pollingTier = pollingTier,
                useManualCookieOverride = useManualCookieOverride,
                seekMailCloudOtpEnabled = seekMailCloudOtpEnabled,
                interactiveStatusCommandEnabled = interactiveStatusCommandEnabled,
                credentialUploadConsented = credentialUploadConsented,
            )
            return probeResult.onSuccess { probe ->
                _stateFlow.update { state ->
                    state.copy(
                        settings = state.settings.copy(
                            enabled = true,
                            hostedServerId = serverId,
                            pollingTier = pollingTier ?: state.settings.pollingTier,
                            useManualCookieOverride = useManualCookieOverride ?: state.settings.useManualCookieOverride,
                            seekMailCloudOtpEnabled = seekMailCloudOtpEnabled ?: state.settings.seekMailCloudOtpEnabled,
                            interactiveStatusCommandEnabled = interactiveStatusCommandEnabled
                                ?: state.settings.interactiveStatusCommandEnabled,
                            credentialUploadConsented = credentialUploadConsented,
                            healthState = TgCloudHealthState.HEALTHY,
                            keepAliveModeLabel = probe.keepAliveModeLabel.ifBlank { probe.recommendedKeepAliveModeLabel },
                        ),
                        lastEnvProbe = probe,
                    )
                }
            }
        }

        override suspend fun syncNow(): Result<Unit> {
            syncCalls += 1
            return syncResult
        }

        override suspend fun checkHealthNow(force: Boolean): Result<TgCloudHealthCheckResult> {
            healthCheckCalls += force
            return healthCheckResult
        }

        override suspend fun migrateHost(toServerId: String): Result<TgCloudEnvProbe> {
            migrateCalls += toServerId
            return probeResult.onSuccess { probe ->
                _stateFlow.update { state ->
                    state.copy(
                        settings = state.settings.copy(
                            enabled = true,
                            hostedServerId = toServerId,
                            healthState = TgCloudHealthState.HEALTHY,
                        ),
                        lastEnvProbe = probe,
                    )
                }
            }
        }

        override suspend fun uninstallAndDisable(
            forceLocalUnbindOnRemoteError: Boolean,
        ): Result<Unit> {
            uninstallCalls += 1
            uninstallForceFlags += forceLocalUnbindOnRemoteError
            if (uninstallResult.isSuccess || forceLocalUnbindOnRemoteError) {
                _stateFlow.update { state ->
                    state.copy(
                        settings = TgCloudHostSettings(),
                        moduleSnapshots = emptyMap(),
                    )
                }
                return Result.success(Unit)
            }
            return uninstallResult
        }

        override fun onAppForegrounded() {
            foregroundCalls += 1
        }
    }

    private class FakeAlertForwarder(
        initialConfig: AlertForwardingConfig = AlertForwardingConfig(),
    ) : AlertForwarder {
        private val _configFlow = MutableStateFlow(initialConfig)
        override val configFlow: StateFlow<AlertForwardingConfig> = _configFlow.asStateFlow()
        override suspend fun updateConfig(transform: (AlertForwardingConfig) -> AlertForwardingConfig) {
            _configFlow.update(transform)
        }
        override suspend fun forward(event: ForwardableAlertEvent): List<ChannelDeliveryResult> = emptyList()
        override suspend fun sendTestAlert(): List<ChannelDeliveryResult> = emptyList()
        override suspend fun verifyTelegramBot(botToken: String, apiBaseUrl: String): Result<TelegramBotProfile> =
            Result.failure(UnsupportedOperationException())
        override suspend fun detectTelegramChats(botToken: String, apiBaseUrl: String): Result<List<TelegramDetectedChat>> =
            Result.success(emptyList())
        override suspend fun sendTelegramTestNotification(
            telegramConfig: TelegramForwardConfig?,
            sampleType: TelegramNotificationType?,
        ): ChannelDeliveryResult = ChannelDeliveryResult("Telegram Bot", true, 200)
    }

    private class FakeSshVaultRepository(
        initialServers: List<SshServerProfile>,
    ) : SshVaultRepository {
        private val _serversFlow = MutableStateFlow(initialServers)
        override val serversFlow: StateFlow<List<SshServerProfile>> = _serversFlow.asStateFlow()
        override val customPresetsFlow: StateFlow<List<CustomSshPreset>> = MutableStateFlow(emptyList())
        override val recentRunsFlow: StateFlow<List<SshExecutionRecord>> = MutableStateFlow(emptyList())
        var ensureLoadedCount: Int = 0

        override suspend fun ensureLoaded() {
            ensureLoadedCount += 1
        }

        override suspend fun updateServerConnectionMode(serverId: String, mode: SshConnectionMode) {
            _serversFlow.update { list ->
                list.map { if (it.id == serverId) it.copy(connectionMode = mode) else it }
            }
        }

        override suspend fun saveServer(draft: SshServerDraft): SshServerProfile = error("unused")
        override suspend fun deleteServer(serverId: String) = Unit
        override suspend fun decryptCredentials(profile: SshServerProfile): DecryptedSshCredentials = error("unused")
        override suspend fun updateHostKeyFingerprint(serverId: String, fingerprintSha256: String, algorithm: String?) = Unit
        override suspend fun markServerConnected(serverId: String, timestampMillis: Long) = Unit
        override suspend fun saveCustomPreset(preset: CustomSshPreset): CustomSshPreset = preset
        override suspend fun deleteCustomPreset(presetId: String) = Unit
        override suspend fun saveRunRecord(record: SshExecutionRecord) = Unit
        override suspend fun deleteRunRecord(runId: String) = Unit
        override suspend fun clearRunRecords() = Unit
    }

    private class FakeSessionRepository(
        initialSession: AccountSession?,
    ) : SessionRepository {
        override val sessionState: StateFlow<AccountSession?> = MutableStateFlow(initialSession)
        override val challengeRequired: StateFlow<Boolean> = MutableStateFlow(false)
        override val authVerifiedEpoch: StateFlow<Long> = MutableStateFlow(0L)
        override suspend fun refreshSession(): Result<AccountSession?> = Result.success(sessionState.value)
        override suspend fun signIn(username: String, password: String, turnstileToken: String): Result<SignInStepResult> =
            Result.failure(UnsupportedOperationException())
        override suspend fun verifyTwoFactor(otpCode: String, otpSession: String): Result<Unit> =
            Result.failure(UnsupportedOperationException())
        override suspend fun onWebViewAuthCompleted(): Result<AccountSession?> = Result.success(sessionState.value)
        override suspend fun onWebViewDismissed(): Result<AccountSession?> = Result.success(sessionState.value)
        override suspend fun signOut(): Result<Unit> = Result.success(Unit)
    }

    private class FakeSettingsRepository(
        initial: AppSettings = AppSettings(),
    ) : SettingsRepository {
        private val _settings = MutableStateFlow(initial)
        override val settings: StateFlow<AppSettings> = _settings.asStateFlow()
        override val recentSearchQueries: StateFlow<List<String>> = MutableStateFlow(emptyList())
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

    private class FakeRestockRepository(
        initialSettings: RestockMonitorSettings = RestockMonitorSettings(),
    ) : RestockRepository {
        private val _settingsFlow = MutableStateFlow(initialSettings)
        override val watchItemsFlow: StateFlow<List<RestockWatchItem>> = MutableStateFlow(emptyList())
        override val eventHistoryFlow: StateFlow<List<RestockEventRecord>> = MutableStateFlow(emptyList())
        override val settingsFlow: StateFlow<RestockMonitorSettings> = _settingsFlow.asStateFlow()
        override suspend fun getWatchItemsSnapshot(): List<RestockWatchItem> = emptyList()
        override suspend fun getEventHistorySnapshot(): List<RestockEventRecord> = emptyList()
        override suspend fun getSettingsSnapshot(): RestockMonitorSettings = _settingsFlow.value
        override suspend fun addOrUpdateWatch(item: RestockWatchItem): RestockWatchItem = item
        override suspend fun removeWatch(id: String) = Unit
        override suspend fun setWatchEnabled(id: String, enabled: Boolean) = Unit
        override suspend fun updateWatchPollInterval(id: String, intervalMinutes: Int) = Unit
        override suspend fun recordCheckResult(watchId: String, analysis: StockAnalysisResult): RestockEventRecord? = null
        override suspend fun markEventRead(eventId: String) = Unit
        override suspend fun markAllEventsRead() = Unit
        override suspend fun deleteEvent(eventId: String) = Unit
        override suspend fun clearEventHistory() = Unit
        override suspend fun updateSettings(
            transform: (RestockMonitorSettings) -> RestockMonitorSettings,
        ): RestockMonitorSettings {
            val next = transform(_settingsFlow.value)
            _settingsFlow.value = next
            return next
        }
    }
}
