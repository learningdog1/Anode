package com.nodeseek.app.data.tgcloud.remote

import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.alerts.BarkForwardConfig
import com.nodeseek.app.domain.alerts.TelegramForwardConfig
import com.nodeseek.app.domain.alerts.TelegramNotificationType
import com.nodeseek.app.domain.alerts.WebhookForwardConfig
import com.nodeseek.app.domain.ssh.CustomSshPreset
import com.nodeseek.app.domain.ssh.DecryptedSshCredentials
import com.nodeseek.app.domain.ssh.HostKeyInfo
import com.nodeseek.app.domain.ssh.HostKeyVerificationResult
import com.nodeseek.app.domain.ssh.SshAuthMethod
import com.nodeseek.app.domain.ssh.SshConnectionMode
import com.nodeseek.app.domain.ssh.SshConnectionRequest
import com.nodeseek.app.domain.ssh.SshExecutionRecord
import com.nodeseek.app.domain.ssh.SshHostKeyMismatchException
import com.nodeseek.app.domain.ssh.SshMultiplexedSession
import com.nodeseek.app.domain.ssh.SshMultiplexedSessionTransport
import com.nodeseek.app.domain.ssh.SshServerDraft
import com.nodeseek.app.domain.ssh.SshServerProfile
import com.nodeseek.app.domain.ssh.SshSftpClient
import com.nodeseek.app.domain.ssh.SshSftpEntry
import com.nodeseek.app.domain.ssh.SshSftpErrorCode
import com.nodeseek.app.domain.ssh.SshSftpException
import com.nodeseek.app.domain.ssh.SshSftpTextContent
import com.nodeseek.app.domain.ssh.SshSftpTransport
import com.nodeseek.app.domain.ssh.SshSftpWriteResult
import com.nodeseek.app.domain.ssh.SshStreamEvent
import com.nodeseek.app.domain.ssh.SshTransport
import com.nodeseek.app.domain.ssh.SshVaultRepository
import com.nodeseek.app.domain.tgcloud.TgCloudHitEvent
import com.nodeseek.app.domain.tgcloud.TgCloudModuleId
import com.nodeseek.app.domain.tgcloud.TgCloudModuleStatus
import com.nodeseek.app.domain.tgcloud.TgCloudNodeSeekAuthPayload
import com.nodeseek.app.domain.tgcloud.TgCloudPollingTier
import com.nodeseek.app.domain.tgcloud.TgCloudSeekMailOtpPayload
import com.nodeseek.app.domain.tgcloud.TgCloudSyncPayload
import com.nodeseek.app.domain.tgcloud.TgCloudWatermarksSnapshot
import com.nodeseek.app.domain.tgcloud.tgCloudModuleIdOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.net.ConnectException
import java.nio.charset.StandardCharsets

class TgCloudSshManagerAndAdapterTest {

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    private fun directProfile(
        id: String = "vps-1",
        alias: String = "JP-VPS",
        withPanelFallback: Boolean = false,
    ): SshServerProfile = SshServerProfile(
        id = id,
        alias = alias,
        host = "203.0.113.10",
        port = 22,
        username = "root",
        authMethod = SshAuthMethod.PASSWORD,
        encryptedSecret = "enc-pass",
        probePanelId = if (withPanelFallback) "panel-1" else null,
        probePanelName = if (withPanelFallback) "MyKomari" else null,
        probePanelType = if (withPanelFallback) "KOMARI" else null,
        probeServerId = if (withPanelFallback) "node-1" else null,
    )

    private fun panelOnlyProfile(
        id: String = "komari-1",
        alias: String = "Komari-HK",
    ): SshServerProfile = SshServerProfile(
        id = id,
        alias = alias,
        host = "",
        port = 22,
        username = "root",
        authMethod = SshAuthMethod.PASSWORD,
        encryptedSecret = "",
        probePanelId = "panel-km",
        probePanelName = "MyKomari",
        probePanelType = "KOMARI",
        probeServerId = "uuid-1",
        connectionMode = SshConnectionMode.PANEL_TERMINAL,
    )

    private fun sampleSyncPayload(
        selectedTypes: Set<TelegramNotificationType> = setOf(
            TelegramNotificationType.FORUM_REPLY,
            TelegramNotificationType.RADAR_KEYWORD_HIT,
            TelegramNotificationType.RESTOCK_AVAILABLE,
            TelegramNotificationType.SSH_BENCHMARK_COMPLETED,
        ),
        seekMailEnabled: Boolean = false,
    ): TgCloudSyncPayload = TgCloudSyncPayload(
        serverAlias = "JP-VPS",
        pollingTier = TgCloudPollingTier.STANDARD,
        interactiveStatusCommandEnabled = true,
        outboundProxyUrl = "socks5h://127.0.0.1:1080",
        pushChannels = AlertForwardingConfig(
            enabled = false,
            telegram = TelegramForwardConfig(
                enabled = true,
                botToken = "123456:BOT_SECRET",
                chatId = "777888",
                botUsername = "@anode_bot",
            ),
            bark = BarkForwardConfig(
                enabled = true,
                deviceKey = "BARK_SHOULD_NOT_UPLOAD_WHEN_GLOBAL_OFF",
            ),
            webhook = WebhookForwardConfig(
                enabled = false,
                url = "https://hook.example.com",
                secretValue = "WEBHOOK_SHOULD_NOT_UPLOAD",
            ),
        ),
        selectedTelegramTypes = selectedTypes,
        nodeSeekAuth = TgCloudNodeSeekAuthPayload(
            cookies = mapOf("session" to "ns_cookie_val"),
            boundUid = 1001L,
            boundUsername = "tester",
        ),
        seekMailOtpConfig = TgCloudSeekMailOtpPayload(
            enabled = seekMailEnabled,
            apiKey = "seek_secret_key",
        ),
    )

    @Test
    fun `contracts map all 14 notification types and polling tiers accurately`() {
        assertNull(TelegramNotificationType.RESTOCK_AVAILABLE.tgCloudModuleIdOrNull())
        assertNull(TelegramNotificationType.SSH_BENCHMARK_COMPLETED.tgCloudModuleIdOrNull())
        assertEquals(TgCloudModuleId.INBOX, TelegramNotificationType.FORUM_REPLY.tgCloudModuleIdOrNull())
        assertEquals(TgCloudModuleId.INBOX, TelegramNotificationType.FORUM_MENTION.tgCloudModuleIdOrNull())
        assertEquals(TgCloudModuleId.INBOX, TelegramNotificationType.DIRECT_MESSAGE.tgCloudModuleIdOrNull())
        assertEquals(TgCloudModuleId.RADAR_KEYWORD, TelegramNotificationType.RADAR_KEYWORD_HIT.tgCloudModuleIdOrNull())
        assertEquals(TgCloudModuleId.RADAR_TRACKED, TelegramNotificationType.RADAR_TRACKED_REPLY.tgCloudModuleIdOrNull())
        assertEquals(TgCloudModuleId.FLEET_PROBE, TelegramNotificationType.PROBE_OFFLINE.tgCloudModuleIdOrNull())
        assertEquals(TgCloudModuleId.FLEET_PROBE, TelegramNotificationType.PROBE_RECOVERED.tgCloudModuleIdOrNull())
        assertEquals(TgCloudModuleId.FLEET_PROBE, TelegramNotificationType.TRAFFIC_THRESHOLD.tgCloudModuleIdOrNull())
        assertEquals(TgCloudModuleId.ASSET_RENEWAL, TelegramNotificationType.ASSET_RENEWAL.tgCloudModuleIdOrNull())
        assertEquals(TgCloudModuleId.OVERSEAS_PROMO, TelegramNotificationType.OVERSEAS_PROMO.tgCloudModuleIdOrNull())
        assertEquals(TgCloudModuleId.COMMUNITY_ACTIVITY, TelegramNotificationType.COMMUNITY_ACTIVITY.tgCloudModuleIdOrNull())
        assertEquals(TgCloudModuleId.SEEK_MAIL_OTP, TelegramNotificationType.SEEK_MAIL_OTP.tgCloudModuleIdOrNull())

        assertEquals(30, TgCloudPollingTier.STANDARD.rssKeywordIntervalSeconds)
        assertEquals(30, TgCloudPollingTier.STANDARD.fleetProbeIntervalSeconds)
        assertEquals(15, TgCloudPollingTier.STANDARD.seekMailOtpIntervalSeconds)
        assertEquals(45, TgCloudPollingTier.STANDARD.inboxIntervalSeconds)
        assertEquals(180, TgCloudPollingTier.STANDARD.trackedReplyIntervalSeconds)
        assertEquals(300, TgCloudPollingTier.STANDARD.overseasPromoIntervalSeconds)
        assertEquals(300, TgCloudPollingTier.STANDARD.communityActivityIntervalSeconds)
        assertEquals(43_200, TgCloudPollingTier.STANDARD.assetRenewalIntervalSeconds)
        assertTrue(TgCloudPollingTier.FAST.rssKeywordIntervalSeconds < TgCloudPollingTier.STANDARD.rssKeywordIntervalSeconds)
        assertTrue(TgCloudPollingTier.ECO.rssKeywordIntervalSeconds > TgCloudPollingTier.STANDARD.rssKeywordIntervalSeconds)
    }

    @Test
    fun `adapter excludes restock and ssh benchmark strips disabled channel and opt-out secrets`() {
        val dto = with(TgCloudGatewayExecutionAdapter) {
            sampleSyncPayload(
                selectedTypes = setOf(
                    TelegramNotificationType.RADAR_KEYWORD_HIT,
                    TelegramNotificationType.RESTOCK_AVAILABLE,
                    TelegramNotificationType.SSH_BENCHMARK_COMPLETED,
                    TelegramNotificationType.SEEK_MAIL_OTP,
                ),
                seekMailEnabled = false,
            ).toRemoteConfigDto()
        }

        assertEquals(listOf("RADAR_KEYWORD_HIT"), dto.selectedTelegramTypes)
        assertTrue(dto.pushChannels.telegram.enabled)
        assertEquals("anode_bot", dto.pushChannels.telegram.botUsername)
        assertFalse(dto.pushChannels.bark.enabled)
        assertEquals("", dto.pushChannels.bark.deviceKey)
        assertFalse(dto.pushChannels.webhook.enabled)
        assertEquals("", dto.pushChannels.webhook.secretValue)
        assertFalse("SeekMail must stay off when opt-in is false", dto.seekMailOtpConfig.enabled)
        assertEquals("", dto.seekMailOtpConfig.apiKey)
        assertTrue("NodeSeek cookies should not be uploaded when only public RSS is selected", dto.nodeSeekAuth.cookies.isEmpty())

        // Verify sendRemoteTestPush strips all unrelated credentials (NodeSeek cookies, probe tokens, SeekMail API key)
        val fullPayload = sampleSyncPayload(
            selectedTypes = setOf(
                TelegramNotificationType.FORUM_REPLY,
                TelegramNotificationType.PROBE_OFFLINE,
                TelegramNotificationType.SEEK_MAIL_OTP,
            ),
            seekMailEnabled = true,
        ).copy(
            probePanels = listOf(
                com.nodeseek.app.domain.tgcloud.TgCloudProbePanelPayload(
                    id = "p1",
                    name = "Nezha",
                    baseUrl = "https://probe.example.com",
                    apiToken = "PROBE_SECRET_TOKEN",
                ),
            ),
        )
        val testPushDto = with(TgCloudGatewayExecutionAdapter) { fullPayload.toRemoteTestPushConfigDto() }
        assertTrue(testPushDto.pushChannels.telegram.enabled)
        assertEquals("123456:BOT_SECRET", testPushDto.pushChannels.telegram.botToken)
        assertTrue("Test push DTO must strip NodeSeek cookies", testPushDto.nodeSeekAuth.cookies.isEmpty())
        assertEquals("", testPushDto.nodeSeekAuth.cookieHeader)
        assertTrue("Test push DTO must strip probePanels", testPushDto.probePanels.isEmpty())
        assertFalse("Test push DTO must strip SeekMail OTP config", testPushDto.seekMailOtpConfig.enabled)
        assertEquals("", testPushDto.seekMailOtpConfig.apiKey)
    }

    @Test
    fun `adapter maps pulled state module circuit breaker and conflict flag accurately`() {
        val pullResult = TgCloudPullResult(
            daemonRunning = true,
            keepAliveModeLabel = "systemd",
            installedScriptVersion = 1,
            state = TgCloudRemoteStateDto(
                scriptVersion = 1,
                daemonPid = 4321L,
                startedAtEpochMillis = 1000L,
                lastHeartbeatEpochMillis = 5000L,
                statusCommandConflictDisabled = true,
                modules = mapOf(
                    "INBOX" to TgCloudRemoteModuleStateDto(
                        moduleId = "INBOX",
                        status = "PAUSED_CF_CHALLENGE",
                        totalChecksCount = 12L,
                        consecutiveErrors = 1,
                        lastErrorMessage = "HTTP 403 challenge",
                    ),
                    "RADAR_KEYWORD" to TgCloudRemoteModuleStateDto(
                        moduleId = "RADAR_KEYWORD",
                        status = "HEALTHY",
                        totalChecksCount = 40L,
                        totalHitsCount = 3L,
                    ),
                ),
                watermarks = TgCloudWatermarksSnapshot(lastKeywordRssPostId = 999L),
            ),
            events = listOf(
                TgCloudHitEvent(
                    id = "ev-1",
                    telegramType = TelegramNotificationType.RADAR_KEYWORD_HIT,
                    dedupKey = "kw:999:dmit",
                    title = "DMIT Hit",
                    occurredAtEpochMillis = 4500L,
                ),
            ),
        )

        val snap = with(TgCloudGatewayExecutionAdapter) { pullResult.toDomainSnapshot() }
        assertTrue(snap.daemonRunning)
        assertEquals("systemd", snap.keepAliveModeLabel)
        assertEquals(4321L, snap.daemonPid)
        assertTrue(snap.statusCommandConflictDisabled)
        assertEquals(TgCloudModuleStatus.PAUSED_CF_CHALLENGE, snap.moduleSnapshots[TgCloudModuleId.INBOX]?.status)
        assertEquals(TgCloudModuleStatus.HEALTHY, snap.moduleSnapshots[TgCloudModuleId.RADAR_KEYWORD]?.status)
        assertEquals(999L, snap.watermarks.lastKeywordRssPostId)
        assertEquals(1, snap.events.size)
    }

    @Test
    fun `ssh manager deploys via multiplexed session and isolates paths to tg_monitor`() = runTest {
        val vault = FakeVault(listOf(directProfile()))
        val transport = FakeMultiplexedTransport { cmd ->
            when {
                cmd.contains("WantedBy=multi-user.target") -> {
                    FakeExec(
                        "${TgCloudDaemonScriptBuilder.PROBE_MARKER_PREFIX}py_ok=1|py_ver=3.11.6|is_root=1|sudo_np=0|systemd=1|user_systemd=0|crontab=1|curl=1|mem_total=1024|mem_avail=512|script_ver=1|running=1|keep_alive=SYSTEMD_SYSTEM\n",
                        0,
                    )
                }
                cmd.contains("__ANODE_TGCLOUD_PROBE__|") -> {
                    FakeExec(
                        "${TgCloudDaemonScriptBuilder.PROBE_MARKER_PREFIX}py_ok=1|py_ver=3.11.6|is_root=1|sudo_np=0|systemd=1|user_systemd=0|crontab=1|curl=1|mem_total=1024|mem_avail=512|script_ver=|running=0|keep_alive=NONE\n",
                        0,
                    )
                }
                else -> FakeExec("${TgCloudDaemonScriptBuilder.PREP_MARKER_PREFIX}script_ver=\n", 0)
            }
        }
        val mgr = TgCloudSshManager(vaultRepository = vault, sshTransport = transport)
        val adapter = TgCloudGatewayExecutionAdapter(mgr)

        val res = adapter.deployOrUpgrade("vps-1", sampleSyncPayload())
        assertTrue("deploy failed: ${res.exceptionOrNull()}", res.isSuccess)
        val probe = res.getOrThrow()
        assertTrue(probe.isDaemonRunning)
        assertEquals("systemd", probe.keepAliveModeLabel)
        assertEquals(1, transport.muxSessionsOpened)
        assertTrue(transport.uploadedFiles.keys.any { it.endsWith("/.anode/tg_monitor/.anode_tg_monitord.py.tmp") })
        assertTrue(transport.uploadedFiles.keys.any { it.endsWith("/.anode/tg_monitor/.config.json.tmp") })
        assertFalse(transport.uploadedFiles.keys.any { it.contains("restock") })
    }

    @Test
    fun `ssh manager falls back from blocked port 22 to panel terminal but never on host key mismatch`() = runTest {
        val dualProfile = directProfile(withPanelFallback = true)
        val vault = FakeVault(listOf(dualProfile))

        val blockedDirect = FakeSimpleTransport { _, _ -> throw ConnectException("Connection refused") }
        val panelTransport = FakeSimpleTransport { _, _ ->
            FakeExec(
                "${TgCloudDaemonScriptBuilder.PROBE_MARKER_PREFIX}py_ok=1|py_ver=3.10.12|is_root=1|sudo_np=0|systemd=1|user_systemd=0|crontab=1|curl=1|mem_total=512|mem_avail=256|script_ver=1|running=1|keep_alive=CRON_WATCHDOG\n",
                0,
            )
        }
        val mgr = TgCloudSshManager(
            vaultRepository = vault,
            sshTransport = blockedDirect,
            sftpTransport = null,
            panelTerminalTransport = panelTransport,
            multiplexedTransport = null,
            retryDelayMillis = 0L,
        )

        val probeRes = mgr.probeEnvironment("vps-1")
        assertTrue("Expected fallback to panel terminal to succeed: ${probeRes.exceptionOrNull()}", probeRes.isSuccess)
        assertEquals(SshConnectionMode.PANEL_TERMINAL.label, probeRes.getOrThrow().transportLabel)
        assertEquals("cron", probeRes.getOrThrow().keepAliveModeLabel)

        // Host-key mismatch MUST NOT fall back to panel terminal
        var panelCalled = false
        val mismatchDirect = FakeSimpleTransport { _, _ ->
            throw SshHostKeyMismatchException(
                expectedFingerprint = "SHA256:old",
                actualHostKey = HostKeyInfo("203.0.113.10", 22, "ssh-ed25519", "SHA256:new"),
            )
        }
        val spyPanel = FakeSimpleTransport { _, _ ->
            panelCalled = true
            FakeExec("", 0)
        }
        val mgrMismatch = TgCloudSshManager(
            vaultRepository = vault,
            sshTransport = mismatchDirect,
            sftpTransport = null,
            panelTerminalTransport = spyPanel,
            multiplexedTransport = null,
            retryDelayMillis = 0L,
        )
        val mismatchRes = mgrMismatch.probeEnvironment("vps-1")
        assertTrue(mismatchRes.isFailure)
        assertFalse("Must never bypass host key mismatch via panel fallback", panelCalled)
    }

    @Test
    fun `migrateHost carries state deploys target first and wipes old host only on success`() = runTest {
        val vault = FakeVault(listOf(panelOnlyProfile("old-1", "Old"), panelOnlyProfile("new-2", "New")))
        val executedByTarget = LinkedHashMap<String, MutableList<String>>()
        val stateJson = """{"scriptVersion":1,"daemonPid":88,"startedAtEpochMillis":100,"lastHeartbeatEpochMillis":200,"statusCommandConflictDisabled":false,"modules":{},"watermarks":{"lastKeywordRssPostId":777}}"""
        val b64State = TgCloudDaemonScriptBuilder.gzipAndWrapBase64(stateJson.toByteArray(StandardCharsets.UTF_8))

        val panelTransport = FakeSimpleTransport { req, cmd ->
            val key = req.serverId ?: ""
            executedByTarget.getOrPut(key) { mutableListOf() }.add(cmd)
            when {
                cmd.contains("__ANODE_TGCLOUD_PULL__|") -> FakeExec(
                    "${TgCloudDaemonScriptBuilder.PULL_STATUS_MARKER_PREFIX}running=1|keep_alive=CRON_WATCHDOG|script_ver=1\n" +
                        "${TgCloudDaemonScriptBuilder.STATE_B64_BEGIN_MARKER}\n$b64State\n${TgCloudDaemonScriptBuilder.STATE_B64_END_MARKER}\n",
                    0,
                )
                cmd.contains("__ANODE_TGCLOUD_PROBE__|") -> FakeExec(
                    "${TgCloudDaemonScriptBuilder.PROBE_MARKER_PREFIX}py_ok=1|py_ver=3.11.0|is_root=1|sudo_np=0|systemd=1|user_systemd=0|crontab=1|curl=1|mem_total=512|mem_avail=256|script_ver=|running=1|keep_alive=SYSTEMD_SYSTEM\n",
                    0,
                )
                else -> FakeExec("ok", 0)
            }
        }
        val mgr = TgCloudSshManager(
            vaultRepository = vault,
            sshTransport = FakeSimpleTransport { _, _ -> error("direct ssh should not be used") },
            sftpTransport = null,
            panelTerminalTransport = panelTransport,
            multiplexedTransport = null,
        )
        val cfg = with(TgCloudGatewayExecutionAdapter) { sampleSyncPayload().toRemoteConfigDto() }

        val res = mgr.migrateHost(fromServerId = "old-1", toServerId = "new-2", config = cfg)
        assertTrue("migrateHost failed: ${res.exceptionOrNull()}", res.isSuccess)
        assertTrue(
            "new-2 deploy must stage carried .state.json.tmp",
            executedByTarget["new-2"]!!.any { it.contains(".state.json.tmp") },
        )
        assertTrue(
            "old-1 must be uninstalled after new-2 succeeds",
            executedByTarget["old-1"]!!.any { it.contains("rm -rf") && it.contains(".anode/tg_monitor") },
        )
        assertFalse(
            "uninstall must never touch .anode/restock",
            executedByTarget["old-1"]!!.any { it.contains(".anode/restock") },
        )
    }

    @Test
    fun `sendRemoteTestPush SFTP branch deletes temp test config in finally even when exec throws`() = runTest {
        val vault = FakeVault(listOf(directProfile()))
        val transport = FakeMultiplexedTransport { cmd ->
            if (cmd.contains("--test-push")) {
                throw java.io.IOException("simulated exec channel drop before trap")
            }
            FakeExec("${TgCloudDaemonScriptBuilder.PREP_MARKER_PREFIX}script_ver=1\n", 0)
        }
        val mgr = TgCloudSshManager(vaultRepository = vault, sshTransport = transport)
        val adapter = TgCloudGatewayExecutionAdapter(mgr)

        val res = adapter.sendRemoteTestPush("vps-1", sampleSyncPayload(seekMailEnabled = true))
        assertTrue("Expected failure from simulated exec drop", res.isFailure)
        val expectedRemoteTempPath =
            "/root/${TgCloudDaemonScriptBuilder.REMOTE_BASE_DIR_REL}/${TgCloudDaemonScriptBuilder.REMOTE_TEST_CONFIG_NAME}"
        assertTrue(
            "Temp test config must be deleted via SFTP finally cleanup: ${transport.deletedPaths}",
            expectedRemoteTempPath in transport.deletedPaths,
        )
        val uploadedTestJson = String(transport.uploadedFiles[expectedRemoteTempPath] ?: ByteArray(0), StandardCharsets.UTF_8)
        assertFalse("Uploaded test push config must not include NodeSeek cookie", uploadedTestJson.contains("ns_cookie_val"))
        assertFalse("Uploaded test push config must not include SeekMail key", uploadedTestJson.contains("seek_secret_key"))
    }

    // ── Lightweight Fakes ─────────────────────────────────────────────────────

    private data class FakeExec(val output: String, val exitCode: Int)

    private class FakeVault(initial: List<SshServerProfile>) : SshVaultRepository {
        private val _servers = MutableStateFlow(initial)
        override val serversFlow: StateFlow<List<SshServerProfile>> = _servers.asStateFlow()
        override val customPresetsFlow: StateFlow<List<CustomSshPreset>> = MutableStateFlow(emptyList())
        override val recentRunsFlow: StateFlow<List<SshExecutionRecord>> = MutableStateFlow(emptyList())
        override suspend fun saveServer(draft: SshServerDraft): SshServerProfile = error("unused")
        override suspend fun deleteServer(serverId: String) = Unit
        override suspend fun decryptCredentials(profile: SshServerProfile): DecryptedSshCredentials =
            DecryptedSshCredentials(secret = "pass")
        override suspend fun updateHostKeyFingerprint(serverId: String, fingerprintSha256: String, algorithm: String?) = Unit
        override suspend fun markServerConnected(serverId: String, timestampMillis: Long) = Unit
        override suspend fun saveCustomPreset(preset: CustomSshPreset): CustomSshPreset = error("unused")
        override suspend fun deleteCustomPreset(presetId: String) = Unit
        override suspend fun saveRunRecord(record: SshExecutionRecord) = Unit
        override suspend fun deleteRunRecord(runId: String) = Unit
        override suspend fun clearRunRecords() = Unit
    }

    private class FakeSimpleTransport(
        private val onExec: (SshConnectionRequest, String) -> FakeExec,
    ) : SshTransport {
        override fun execute(request: SshConnectionRequest, command: String): Flow<SshStreamEvent> = flow {
            val res = onExec(request, command)
            emit(SshStreamEvent.Connected)
            if (res.output.isNotEmpty()) emit(SshStreamEvent.OutputChunk(res.output))
            emit(SshStreamEvent.Completed(res.exitCode))
        }
    }

    private class FakeMultiplexedTransport(
        private val onExec: (String) -> FakeExec,
    ) : SshTransport, SshSftpTransport, SshMultiplexedSessionTransport {
        var muxSessionsOpened: Int = 0
        val uploadedFiles = LinkedHashMap<String, ByteArray>()
        val deletedPaths = mutableListOf<String>()

        override fun execute(request: SshConnectionRequest, command: String): Flow<SshStreamEvent> = flow {
            val res = onExec(command)
            emit(SshStreamEvent.Connected)
            if (res.output.isNotEmpty()) emit(SshStreamEvent.OutputChunk(res.output))
            emit(SshStreamEvent.Completed(res.exitCode))
        }

        override suspend fun openSftpSession(
            request: SshConnectionRequest,
            onHostKeyObserved: (HostKeyVerificationResult, String?) -> Unit,
        ): SshSftpClient = fakeSftpClient()

        override suspend fun openMultiplexedSession(
            request: SshConnectionRequest,
            onHostKeyObserved: (HostKeyVerificationResult, String?) -> Unit,
        ): SshMultiplexedSession {
            muxSessionsOpened++
            return object : SshMultiplexedSession {
                override fun executeCommand(command: String): Flow<SshStreamEvent> = flow {
                    val res = onExec(command)
                    if (res.output.isNotEmpty()) emit(SshStreamEvent.OutputChunk(res.output))
                    emit(SshStreamEvent.Completed(res.exitCode))
                }

                override suspend fun <T> withSftpClient(block: suspend (SshSftpClient) -> T): T =
                    block(fakeSftpClient())

                override fun close() = Unit
            }
        }

        private fun fakeSftpClient(): SshSftpClient = object : SshSftpClient {
            override val homeDirectory: String = "/root"
            override val isConnected: Boolean = true
            override suspend fun listDir(path: String): List<SshSftpEntry> = emptyList()
            override suspend fun readTextPreview(remotePath: String, maxBytes: Long, tailIfLarger: Boolean): SshSftpTextContent {
                val bytes = uploadedFiles[remotePath]
                    ?: throw SshSftpException(SshSftpErrorCode.NOT_FOUND, "not found")
                return SshSftpTextContent(
                    remotePath = remotePath,
                    text = String(bytes, StandardCharsets.UTF_8),
                    totalBytes = bytes.size.toLong(),
                    readBytes = bytes.size.toLong(),
                )
            }
            override suspend fun writeWithBakBackup(remotePath: String, content: ByteArray, createBackupIfExists: Boolean): SshSftpWriteResult {
                uploadedFiles[remotePath] = content
                return SshSftpWriteResult(remotePath = remotePath, backupPath = null, bytesWritten = content.size.toLong(), backupCreated = false)
            }
            override suspend fun uploadStream(remotePath: String, inputStream: InputStream, overwrite: Boolean): Long {
                val bytes = inputStream.readBytes()
                uploadedFiles[remotePath] = bytes
                return bytes.size.toLong()
            }
            override suspend fun mkdir(remotePath: String) = Unit
            override suspend fun delete(remotePath: String, isDirectory: Boolean) {
                deletedPaths += remotePath
            }
            override fun close() = Unit
        }
    }
}
