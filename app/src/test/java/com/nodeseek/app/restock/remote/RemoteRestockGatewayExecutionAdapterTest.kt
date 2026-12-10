package com.nodeseek.app.restock.remote

import com.nodeseek.app.data.restock.remote.RemoteRestockGatewayExecutionAdapter
import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.alerts.BarkForwardConfig
import com.nodeseek.app.domain.alerts.TelegramForwardConfig
import com.nodeseek.app.domain.alerts.WebhookForwardConfig
import com.nodeseek.app.domain.restock.CloudFlareSolverrMode
import com.nodeseek.app.domain.restock.CloudHeartbeatDigestMode
import com.nodeseek.app.domain.restock.MerchantPanelType
import com.nodeseek.app.domain.restock.RemoteRestockSyncPayload
import com.nodeseek.app.domain.restock.RestockStockStatus
import com.nodeseek.app.domain.restock.RestockWatchItem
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
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RemoteRestockGatewayExecutionAdapterTest {

    private class RecordingGateway : RemoteRestockGateway {
        var lastDeployServerId: String? = null
        var lastDeployConfig: RemoteDaemonConfigDto? = null
        var lastPushServerId: String? = null
        var lastPushConfig: RemoteDaemonConfigDto? = null
        var lastTestPushConfig: RemoteDaemonConfigDto? = null
        var lastMigrateCall: Triple<String?, String, RemoteDaemonConfigDto>? = null
        var lastProbeUrlFlare: RemoteFlareSolverrDto? = null
        var lastPullAfterEpochMillis: Long? = null
        var lastUninstallServerId: String? = null
        var lastLoopbackDeployServerId: String? = null

        var probeEnvResult: Result<RemoteEnvProbeResult> = Result.success(
            RemoteEnvProbeResult(
                python3Available = true,
                pythonVersion = "3.11.2",
                isRoot = true,
                hasSystemd = true,
                hasCrontab = true,
                hasDocker = true,
                dockerDaemonReady = true,
                totalMemoryMb = 2048L,
                availableMemoryMb = 1512L,
                localFlareSolverrReachable = true,
                installedScriptVersion = 1,
                isDaemonRunning = true,
                keepAliveMode = RemoteKeepAliveMode.SYSTEMD_SYSTEM,
            ),
        )
        var pullResult: Result<RemotePullResult> = Result.success(
            RemotePullResult(
                daemonRunning = true,
                keepAliveMode = RemoteKeepAliveMode.SYSTEMD_USER,
                state = RemoteDaemonStateDto(
                    scriptVersion = 1,
                    daemonPid = 4242L,
                    startedAtEpochMillis = 1_760_000_000_000L,
                    lastHeartbeatEpochMillis = 1_760_000_090_000L,
                    totalChecksCount = 128L,
                    watches = mapOf(
                        "w-1" to RemoteWatchRuntimeStateDto(
                            watchId = "w-1",
                            stockStatus = RestockStockStatus.IN_STOCK,
                            alertWaveArmed = false,
                            lastCheckedEpochMillis = 1_760_000_085_000L,
                            lastRestockedEpochMillis = 1_760_000_085_000L,
                            consecutiveErrors = 0,
                            lastEvidenceSummary = "Order Now",
                        ),
                    ),
                ),
                events = listOf(
                    RemoteRestockWaveEventDto(
                        id = "evt-cloud-1",
                        watchItemId = "w-1",
                        watchTitle = "DMIT LAX.Pro",
                        resolvedOrderUrl = "https://merchant.example/cart?pid=9",
                        panelType = MerchantPanelType.WHMCS,
                        priceHint = "$36.9/yr",
                        evidenceSummary = "Order Now",
                        detectedAtEpochMillis = 1_760_000_085_000L,
                        sourceTopicId = 512001L,
                    ),
                ),
                localFlareSolverrReachable = true,
            ),
        )

        override suspend fun probeEnvironment(serverId: String): Result<RemoteEnvProbeResult> =
            probeEnvResult

        override suspend fun deployOrUpgradeDaemon(
            serverId: String,
            config: RemoteDaemonConfigDto,
            initialState: RemoteDaemonStateDto?,
        ): Result<RemoteEnvProbeResult> {
            lastDeployServerId = serverId
            lastDeployConfig = config
            return probeEnvResult
        }

        override suspend fun deployLoopbackFlareSolverr(serverId: String): Result<Unit> {
            lastLoopbackDeployServerId = serverId
            return Result.success(Unit)
        }

        override suspend fun pushConfigAndReload(
            serverId: String,
            config: RemoteDaemonConfigDto,
        ): Result<Unit> {
            lastPushServerId = serverId
            lastPushConfig = config
            return Result.success(Unit)
        }

        override suspend fun pullStateAndEvents(
            serverId: String,
            afterEpochMillis: Long,
        ): Result<RemotePullResult> {
            lastPullAfterEpochMillis = afterEpochMillis
            return pullResult
        }

        override suspend fun probeUrlViaRemote(
            serverId: String,
            rawUrl: String,
            customInStockKeyword: String,
            customOutOfStockKeyword: String,
            flareSolverr: RemoteFlareSolverrDto,
        ): Result<StockAnalysisResult> {
            lastProbeUrlFlare = flareSolverr
            return Result.success(
                StockAnalysisResult(
                    rawUrl = rawUrl,
                    resolvedOrderUrl = rawUrl,
                    finalUrl = rawUrl,
                    httpStatusCode = 200,
                    panelType = MerchantPanelType.WHMCS,
                    stockStatus = RestockStockStatus.OUT_OF_STOCK,
                    matchedSignal = "Out of Stock",
                    usedFlareSolverr = flareSolverr.isConfigured,
                ),
            )
        }

        override suspend fun sendRemoteTestPush(
            serverId: String,
            config: RemoteDaemonConfigDto,
        ): Result<Unit> {
            lastTestPushConfig = config
            return Result.success(Unit)
        }

        override suspend fun uninstallAndWipe(serverId: String): Result<Unit> {
            lastUninstallServerId = serverId
            return Result.success(Unit)
        }

        override suspend fun migrateHost(
            fromServerId: String?,
            toServerId: String,
            config: RemoteDaemonConfigDto,
        ): Result<RemoteEnvProbeResult> {
            lastMigrateCall = Triple(fromServerId, toServerId, config)
            return probeEnvResult
        }
    }

    @Test
    fun `deployOrUpgrade maps sub-minute 30s watch, loopback FlareSolverr, global push channels, and heartbeat`() =
        runTest {
            val gateway = RecordingGateway()
            val adapter = RemoteRestockGatewayExecutionAdapter(gateway)

            val payload = RemoteRestockSyncPayload(
                serverAlias = "HK-Pro",
                watches = listOf(
                    RestockWatchItem(
                        id = "w-30s",
                        title = "DMIT Tiny",
                        rawUrl = "https://example.com/cart?pid=1",
                        resolvedOrderUrl = "https://example.com/cart?pid=1",
                        panelType = MerchantPanelType.WHMCS,
                        priceHint = "$36.9/yr",
                        customInStockKeyword = "Checkout",
                        customOutOfStockKeyword = "Sold Out",
                        pollIntervalMinutes = 1,
                        pollIntervalSeconds = 30,
                        isEnabled = true,
                        sourceTopicId = 8899L,
                    ),
                    RestockWatchItem(
                        id = "w-legacy",
                        title = "Legacy Watch",
                        rawUrl = "https://example.com/cart?pid=2",
                        resolvedOrderUrl = "https://example.com/cart?pid=2",
                        pollIntervalMinutes = 5,
                        pollIntervalSeconds = 0,
                        isEnabled = false,
                    ),
                ),
                flareSolverrMode = CloudFlareSolverrMode.LOOPBACK_127_0_0_1,
                flareSolverrUrl = "",
                flareSolverrTimeoutMillis = 90_000,
                heartbeatDigestMode = CloudHeartbeatDigestMode.DAILY,
                pushChannels = AlertForwardingConfig(
                    enabled = true,
                    telegram = TelegramForwardConfig(
                        enabled = true,
                        botToken = "123456:AA_GLOBAL_TOKEN",
                        chatId = "-100999",
                        messageThreadId = 7L,
                        apiBaseUrl = "https://tg-relay.example/",
                        disableNotification = true,
                    ),
                    bark = BarkForwardConfig(
                        enabled = true,
                        serverUrl = "https://bark.example",
                        deviceKey = "bark-key-1",
                        sound = "alarm",
                        group = "Restock",
                        isArchive = false,
                    ),
                    webhook = WebhookForwardConfig(
                        enabled = false,
                        url = "https://should-not-leak.example/hook",
                        secretValue = "never-upload-disabled-secret",
                    ),
                ),
                usesPushOverride = false,
            )

            val probe = adapter.deployOrUpgrade("srv-1", payload).getOrThrow()

            assertEquals("srv-1", gateway.lastDeployServerId)
            val cfg = requireNotNull(gateway.lastDeployConfig)
            assertEquals("HK-Pro", cfg.serverAlias)
            assertEquals(RemoteHeartbeatDigestMode.DAILY, cfg.heartbeatMode)

            // Loopback FlareSolverr always resolves to http://127.0.0.1:8191
            assertTrue(cfg.flareSolverr.enabled)
            assertEquals("http://127.0.0.1:8191", cfg.flareSolverr.baseUrl)
            assertEquals(90_000, cfg.flareSolverr.maxTimeoutMillis)

            // Watch rules preserve 30s sub-minute & normalize legacy 0s -> 5*60=300s
            assertEquals(2, cfg.watches.size)
            assertEquals(30, cfg.watches[0].pollIntervalSeconds)
            assertEquals("Checkout", cfg.watches[0].customInStockKeyword)
            assertEquals(8899L, cfg.watches[0].sourceTopicId)
            assertEquals(300, cfg.watches[1].pollIntervalSeconds)
            assertFalse(cfg.watches[1].isEnabled)

            // Enabled channels uploaded; disabled webhook secrets stripped!
            assertTrue(cfg.pushChannels.telegram.enabled)
            assertEquals("123456:AA_GLOBAL_TOKEN", cfg.pushChannels.telegram.botToken)
            assertEquals("https://tg-relay.example", cfg.pushChannels.telegram.apiBaseUrl)
            assertEquals(7L, cfg.pushChannels.telegram.messageThreadId)
            assertTrue(cfg.pushChannels.telegram.disableNotification)
            assertTrue(cfg.pushChannels.bark.enabled)
            assertEquals("bark-key-1", cfg.pushChannels.bark.deviceKey)
            assertFalse(cfg.pushChannels.webhook.enabled)
            assertEquals("", cfg.pushChannels.webhook.url)
            assertEquals("", cfg.pushChannels.webhook.secretValue)

            // Probe result mapped cleanly
            assertTrue(probe.python3Available)
            assertEquals("3.11.2", probe.pythonVersion)
            assertEquals(2048, probe.totalMemoryMb)
            assertEquals(1512, probe.availableMemoryMb)
            assertEquals("systemd", probe.keepAliveModeLabel)
            assertTrue(probe.localFlareSolverrReachable)
        }

    @Test
    fun `pushConfigAndReload respects global master toggle vs isolated override credentials`() = runTest {
        val gateway = RecordingGateway()
        val adapter = RemoteRestockGatewayExecutionAdapter(gateway)

        // Global master disabled -> global secrets must not be uploaded
        val globalDisabledPayload = RemoteRestockSyncPayload(
            serverAlias = "JP",
            watches = emptyList(),
            flareSolverrMode = CloudFlareSolverrMode.DISABLED,
            flareSolverrUrl = "http://ignored:8191",
            heartbeatDigestMode = CloudHeartbeatDigestMode.OFF,
            pushChannels = AlertForwardingConfig(
                enabled = false,
                telegram = TelegramForwardConfig(
                    enabled = true,
                    botToken = "111:GLOBAL_DISABLED",
                    chatId = "100",
                ),
            ),
            usesPushOverride = false,
        )
        adapter.pushConfigAndReload("srv-jp", globalDisabledPayload).getOrThrow()
        val disabledCfg = requireNotNull(gateway.lastPushConfig)
        assertFalse(disabledCfg.flareSolverr.enabled)
        assertEquals("", disabledCfg.flareSolverr.baseUrl)
        assertFalse(disabledCfg.pushChannels.hasAnyConfiguredChannel)
        assertEquals("", disabledCfg.pushChannels.telegram.botToken)

        // Isolated override active even if outer AlertForwardingConfig.enabled is false
        val overridePayload = RemoteRestockSyncPayload(
            serverAlias = "JP",
            watches = emptyList(),
            flareSolverrMode = CloudFlareSolverrMode.CUSTOM_URL,
            flareSolverrUrl = "fs.example.com:8191/",
            heartbeatDigestMode = CloudHeartbeatDigestMode.WEEKLY,
            pushChannels = AlertForwardingConfig(
                enabled = false,
                webhook = WebhookForwardConfig(
                    enabled = true,
                    url = "https://hook.isolated.example/restock",
                    secretHeaderName = "X-Custom-Sign",
                    secretValue = "isolated-secret",
                    customHeaders = mapOf("X-Env" to "vps"),
                ),
            ),
            usesPushOverride = true,
        )
        adapter.pushConfigAndReload("srv-jp", overridePayload).getOrThrow()
        val overrideCfg = requireNotNull(gateway.lastPushConfig)
        assertTrue(overrideCfg.flareSolverr.enabled)
        assertEquals("http://fs.example.com:8191", overrideCfg.flareSolverr.baseUrl)
        assertEquals(RemoteHeartbeatDigestMode.WEEKLY, overrideCfg.heartbeatMode)
        assertTrue(overrideCfg.pushChannels.webhook.enabled)
        assertEquals("https://hook.isolated.example/restock", overrideCfg.pushChannels.webhook.url)
        assertEquals("X-Custom-Sign", overrideCfg.pushChannels.webhook.secretHeaderName)
        assertEquals("isolated-secret", overrideCfg.pushChannels.webhook.secretValue)
        assertEquals(mapOf("X-Env" to "vps"), overrideCfg.pushChannels.webhook.customHeaders)
    }

    @Test
    fun `probeEnvironment maps NONE keepAliveMode to blank label so readiness checks do not false-pass`() =
        runTest {
            val gateway = RecordingGateway().apply {
                probeEnvResult = Result.success(
                    RemoteEnvProbeResult(
                        python3Available = true,
                        hasSystemd = false,
                        hasUserSystemd = false,
                        hasCrontab = false,
                        keepAliveMode = RemoteKeepAliveMode.NONE,
                    ),
                )
            }
            val adapter = RemoteRestockGatewayExecutionAdapter(gateway)

            val probe = adapter.probeEnvironment("srv-bare").getOrThrow()
            assertEquals("", probe.keepAliveModeLabel)
            assertFalse(probe.hasSystemd)
            assertFalse(probe.hasCrontab)
        }

    @Test
    fun `pullStateAndEvents and checkHealth map daemon state, events, stopped daemon, and SSH errors`() =
        runTest {
            val gateway = RecordingGateway()
            val adapter = RemoteRestockGatewayExecutionAdapter(gateway)

            val health = adapter.checkHealth("srv-1", afterEpochMillis = 1_760_000_000_000L).getOrThrow()
            assertEquals(1_760_000_000_000L, gateway.lastPullAfterEpochMillis)
            assertTrue(health.isHealthy)
            assertTrue(health.reachable)
            assertTrue(health.daemonRunning)
            assertEquals("systemd --user", health.keepAliveModeLabel)
            assertEquals(1_760_000_090_000L, health.lastHeartbeatEpochMillis)
            assertNull(health.errorSummary)

            val snapshot = requireNotNull(health.pulledSnapshot)
            assertEquals(4242L, snapshot.daemonPid)
            assertEquals(128L, snapshot.totalChecksCount)
            assertEquals(RestockStockStatus.IN_STOCK, snapshot.watchStatuses["w-1"]?.stockStatus)
            assertEquals(1, snapshot.events.size)
            assertEquals("evt-cloud-1", snapshot.events.first().id)
            assertEquals(RestockStockStatus.OUT_OF_STOCK, snapshot.events.first().previousStatus)
            assertEquals(RestockStockStatus.IN_STOCK, snapshot.events.first().detectedStatus)
            assertFalse(snapshot.events.first().isRead)
            assertEquals(512001L, snapshot.events.first().sourceTopicId)

            // Daemon stopped -> reachable=true, daemonRunning=false, isHealthy=false
            gateway.pullResult = Result.success(
                RemotePullResult(
                    daemonRunning = false,
                    keepAliveMode = RemoteKeepAliveMode.CRON_WATCHDOG,
                    state = null,
                    events = emptyList(),
                ),
            )
            val stoppedHealth = adapter.checkHealth("srv-1").getOrThrow()
            assertTrue(stoppedHealth.reachable)
            assertFalse(stoppedHealth.daemonRunning)
            assertFalse(stoppedHealth.isHealthy)
            assertEquals("cron", stoppedHealth.keepAliveModeLabel)
            assertTrue(!stoppedHealth.errorSummary.isNullOrBlank())

            // SSH unreachable -> Result.failure propagated
            gateway.pullResult = Result.failure(IOException("Connection timed out"))
            val failed = adapter.checkHealth("srv-1")
            assertTrue(failed.isFailure)
        }

    @Test
    fun `probeUrlViaRemote, deployLoopbackFlareSolverr, migrateHost, and uninstallAndWipe delegate accurately`() =
        runTest {
            val gateway = RecordingGateway()
            val adapter = RemoteRestockGatewayExecutionAdapter(gateway)

            val probeRes = adapter.probeUrlViaRemote(
                serverId = "srv-1",
                rawUrl = "https://merchant.example/pid=1",
                customInStockKeyword = "Buy",
                customOutOfStockKeyword = "Sold",
                flareSolverrEnabled = true,
                flareSolverrUrl = "http://127.0.0.1:8191/",
                flareSolverrTimeoutMillis = 45_000,
            ).getOrThrow()
            assertTrue(probeRes.usedFlareSolverr)
            assertEquals("http://127.0.0.1:8191", gateway.lastProbeUrlFlare?.baseUrl)
            assertEquals(45_000, gateway.lastProbeUrlFlare?.maxTimeoutMillis)

            adapter.deployLoopbackFlareSolverr("srv-1").getOrThrow()
            assertEquals("srv-1", gateway.lastLoopbackDeployServerId)

            val payload = RemoteRestockSyncPayload(
                serverAlias = "New-VPS",
                watches = emptyList(),
                flareSolverrMode = CloudFlareSolverrMode.DISABLED,
                flareSolverrUrl = "",
            )
            adapter.migrateHost("srv-1", "srv-2", payload).getOrThrow()
            assertEquals("srv-1", gateway.lastMigrateCall?.first)
            assertEquals("srv-2", gateway.lastMigrateCall?.second)
            assertEquals("New-VPS", gateway.lastMigrateCall?.third?.serverAlias)

            adapter.sendRemoteTestPush("srv-2", payload).getOrThrow()
            assertEquals("New-VPS", gateway.lastTestPushConfig?.serverAlias)

            adapter.uninstallAndWipe("srv-2").getOrThrow()
            assertEquals("srv-2", gateway.lastUninstallServerId)
        }

    @Test
    fun `pullStateAndEvents resolves scriptVersion from both state and installedScriptVersion to catch stale running v1 daemons`() =
        runTest {
            val gateway = RecordingGateway()
            val adapter = RemoteRestockGatewayExecutionAdapter(gateway)

            // 1. Running daemon still v1 while disk script was already upgraded to v2 -> resolves to 1!
            gateway.pullResult = Result.success(
                RemotePullResult(
                    daemonRunning = true,
                    keepAliveMode = RemoteKeepAliveMode.SYSTEMD_SYSTEM,
                    state = RemoteDaemonStateDto(scriptVersion = 1),
                    installedScriptVersion = 2,
                ),
            )
            assertEquals(1, adapter.pullStateAndEvents("srv-1").getOrThrow().scriptVersion)

            // 2. state.json absent yet, but disk reports v1 -> resolves to 1!
            gateway.pullResult = Result.success(
                RemotePullResult(
                    daemonRunning = true,
                    keepAliveMode = RemoteKeepAliveMode.SYSTEMD_SYSTEM,
                    state = null,
                    installedScriptVersion = 1,
                ),
            )
            assertEquals(1, adapter.pullStateAndEvents("srv-1").getOrThrow().scriptVersion)

            // 3. Both running daemon and disk are v2 -> resolves to 2!
            gateway.pullResult = Result.success(
                RemotePullResult(
                    daemonRunning = true,
                    keepAliveMode = RemoteKeepAliveMode.SYSTEMD_SYSTEM,
                    state = RemoteDaemonStateDto(scriptVersion = 2),
                    installedScriptVersion = 2,
                ),
            )
            assertEquals(2, adapter.pullStateAndEvents("srv-1").getOrThrow().scriptVersion)
        }

    @Test
    fun `RemoteFlareSolverrDto strips trailing v1 and rejects non-http schemes cleanly`() {
        assertEquals(
            "http://127.0.0.1:8191",
            RemoteFlareSolverrDto(enabled = true, baseUrl = "http://127.0.0.1:8191/v1/").normalizedBaseUrl,
        )
        assertEquals(
            "http://127.0.0.1:8191",
            RemoteFlareSolverrDto(enabled = true, baseUrl = "127.0.0.1:8191/V1").normalizedBaseUrl,
        )
        assertEquals(
            "https://fs.example.com",
            RemoteFlareSolverrDto(enabled = true, baseUrl = "https://fs.example.com/v1").normalizedBaseUrl,
        )
        assertEquals(
            "",
            RemoteFlareSolverrDto(enabled = true, baseUrl = "ftp://fs.example.com:8191").normalizedBaseUrl,
        )
        assertEquals(
            "",
            RemoteFlareSolverrDto(enabled = true, baseUrl = "javascript:alert(1)").normalizedBaseUrl,
        )
        assertEquals(
            "",
            RemoteFlareSolverrDto(enabled = true, baseUrl = "http://").normalizedBaseUrl,
        )
        assertFalse(RemoteFlareSolverrDto(enabled = true, baseUrl = "ftp://fs.example.com").normalized().isConfigured)
    }

    @Test
    fun `adapter maps warningSummary optional watch metadata and detects hung daemon via serverNowEpochMillis`() =
        runTest {
            val gateway = RecordingGateway().apply {
                probeEnvResult = Result.success(
                    RemoteEnvProbeResult(
                        python3Available = true,
                        isDaemonRunning = true,
                        keepAliveMode = RemoteKeepAliveMode.SYSTEMD_SYSTEM,
                        warningSummary = "旧主机清理失败",
                    ),
                )
                pullResult = Result.success(
                    RemotePullResult(
                        daemonRunning = true,
                        keepAliveMode = RemoteKeepAliveMode.SYSTEMD_SYSTEM,
                        serverNowEpochMillis = 1_760_001_000_000L,
                        state = RemoteDaemonStateDto(
                            scriptVersion = 4,
                            lastHeartbeatEpochMillis = 1_760_000_000_000L, // 1,000s (> 10m) stale!
                            watches = mapOf(
                                "w-meta" to RemoteWatchRuntimeStateDto(
                                    watchId = "w-meta",
                                    stockStatus = RestockStockStatus.IN_STOCK,
                                    detectedTitle = "DMIT LAX.Pro",
                                    detectedPriceHint = "$36.90/年",
                                    panelType = MerchantPanelType.WHMCS,
                                ),
                            ),
                        ),
                    ),
                )
            }
            val adapter = RemoteRestockGatewayExecutionAdapter(gateway)

            val probe = adapter.probeEnvironment("srv-1").getOrThrow()
            assertEquals("旧主机清理失败", probe.warningSummary)

            val hungHealth = adapter.checkHealth("srv-1").getOrThrow()
            assertTrue(hungHealth.reachable)
            assertFalse("Daemon with >10m stale heartbeat must be flagged unhealthy", hungHealth.daemonRunning)
            assertFalse(hungHealth.isHealthy)
            assertTrue(hungHealth.errorSummary.orEmpty().contains("心跳已停滞"))
            val snap = requireNotNull(hungHealth.pulledSnapshot)
            assertEquals(1_760_001_000_000L, snap.serverNowEpochMillis)
            val metaWatch = requireNotNull(snap.watchStatuses["w-meta"])
            assertEquals("DMIT LAX.Pro", metaWatch.detectedTitle)
            assertEquals("$36.90/年", metaWatch.detectedPriceHint)
            assertEquals(MerchantPanelType.WHMCS, metaWatch.panelType)

            // Fresh heartbeat (within 10m) -> healthy!
            gateway.pullResult = Result.success(
                RemotePullResult(
                    daemonRunning = true,
                    keepAliveMode = RemoteKeepAliveMode.SYSTEMD_SYSTEM,
                    serverNowEpochMillis = 1_760_000_030_000L,
                    state = RemoteDaemonStateDto(
                        scriptVersion = 4,
                        lastHeartbeatEpochMillis = 1_760_000_000_000L,
                    ),
                ),
            )
            val healthy = adapter.checkHealth("srv-1").getOrThrow()
            assertTrue(healthy.isHealthy)
            assertTrue(healthy.daemonRunning)
            assertNull(healthy.errorSummary)
        }
}
