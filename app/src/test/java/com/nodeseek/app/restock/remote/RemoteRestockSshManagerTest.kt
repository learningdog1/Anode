package com.nodeseek.app.restock.remote

import com.nodeseek.app.data.restock.remote.RemoteRestockDaemonScriptBuilder
import com.nodeseek.app.data.restock.remote.RemoteRestockSshManager
import com.nodeseek.app.domain.restock.MerchantPanelType
import com.nodeseek.app.domain.restock.RestockStockStatus
import com.nodeseek.app.domain.restock.remote.RemoteBarkPushDto
import com.nodeseek.app.domain.restock.remote.RemoteDaemonConfigDto
import com.nodeseek.app.domain.restock.remote.RemoteDaemonStateDto
import com.nodeseek.app.domain.restock.remote.RemoteFlareSolverrDto
import com.nodeseek.app.domain.restock.remote.RemoteKeepAliveMode
import com.nodeseek.app.domain.restock.remote.RemotePushChannelsDto
import com.nodeseek.app.domain.restock.remote.RemoteRestockWaveEventDto
import com.nodeseek.app.domain.restock.remote.RemoteTelegramPushDto
import com.nodeseek.app.domain.restock.remote.RemoteWatchRuleDto
import com.nodeseek.app.domain.restock.remote.RemoteWatchRuntimeStateDto
import com.nodeseek.app.domain.ssh.CustomSshPreset
import com.nodeseek.app.domain.ssh.DecryptedSshCredentials
import com.nodeseek.app.domain.ssh.HostKeyInfo
import com.nodeseek.app.domain.ssh.HostKeyVerificationResult
import com.nodeseek.app.domain.ssh.SshAuthMethod
import com.nodeseek.app.domain.ssh.SshConnectionRequest
import com.nodeseek.app.domain.ssh.SshExecutionRecord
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
import java.nio.charset.StandardCharsets

class RemoteRestockSshManagerTest {

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    private fun sampleProfile(
        id: String = "vps-1",
        alias: String = "JP-VPS",
        host: String = "203.0.113.10",
        encryptedSecret: String = "enc-pass",
    ): SshServerProfile = SshServerProfile(
        id = id,
        alias = alias,
        host = host,
        port = 22,
        username = "root",
        authMethod = SshAuthMethod.PASSWORD,
        encryptedSecret = encryptedSecret,
    )

    private fun sampleConfig(alias: String = "JP-VPS"): RemoteDaemonConfigDto =
        RemoteDaemonConfigDto(
            serverAlias = alias,
            flareSolverr = RemoteFlareSolverrDto(
                enabled = true,
                baseUrl = RemoteFlareSolverrDto.LOOPBACK_BASE_URL,
            ),
            pushChannels = RemotePushChannelsDto(
                telegram = RemoteTelegramPushDto(
                    enabled = true,
                    botToken = "123456:ABC-DEF",
                    chatId = "987654321",
                ),
                bark = RemoteBarkPushDto(
                    enabled = true,
                    deviceKey = "bark-key-1",
                ),
            ),
            watches = listOf(
                RemoteWatchRuleDto(
                    id = "w-1",
                    title = "DMIT LAX.Pro.WEE",
                    rawUrl = "https://www.dmit.io/cart.php?a=add&pid=183",
                    resolvedOrderUrl = "https://www.dmit.io/cart.php?a=add&pid=183",
                    panelType = MerchantPanelType.WHMCS,
                    pollIntervalSeconds = 10, // should clamp to 30
                    isEnabled = true,
                ),
            ),
        )

    @Test
    fun `probeEnvironment parses fields persists TOFU fingerprint and marks server connected`() = runTest {
        val vault = FakeSshVaultRepository(listOf(sampleProfile()))
        val transport = FakeSshAndSftpTransport(
            hostKeyEvent = HostKeyVerificationResult.FirstUseTrust(
                HostKeyInfo("203.0.113.10", 22, "ssh-ed25519", "SHA256:firstTrustKey"),
            ),
            commandHandler = { _, cmd ->
                assertTrue(cmd.contains("__ANODE_RESTOCK_PROBE__|"))
                FakeExecResponse(
                    output = "\u001B[32mWelcome\u001B[0m\n" +
                        "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.11.6|is_root=1|sudo_np=0|systemd=1|" +
                        "user_systemd=0|crontab=1|docker=1|docker_ready=1|mem_total=2048|mem_avail=1536|" +
                        "fs_local=1|script_ver=1|running=1|keep_alive=SYSTEMD_SYSTEM\n",
                    exitCode = 0,
                )
            },
        )
        val manager = RemoteRestockSshManager(
            vaultRepository = vault,
            sshTransport = transport,
            clockMillis = { 1_760_000_000_000L },
        )

        val result = manager.probeEnvironment("vps-1")
        assertTrue(result.isSuccess)
        val probe = result.getOrThrow()
        assertTrue(probe.python3Available)
        assertEquals("3.11.6", probe.pythonVersion)
        assertTrue(probe.isRoot)
        assertTrue(probe.hasSystemd)
        assertTrue(probe.hasDocker)
        assertTrue(probe.dockerDaemonReady)
        assertEquals(2048L, probe.totalMemoryMb)
        assertEquals(1536L, probe.availableMemoryMb)
        assertTrue(probe.localFlareSolverrReachable)
        assertEquals(1, probe.installedScriptVersion)
        assertTrue(probe.isDaemonRunning)
        assertEquals(RemoteKeepAliveMode.SYSTEMD_SYSTEM, probe.keepAliveMode)

        assertEquals("SHA256:firstTrustKey", vault.recordedFingerprints["vps-1"])
        assertEquals(1_760_000_000_000L, vault.recordedConnections["vps-1"])
    }

    @Test
    fun `probeEnvironment rejects probe-only host without direct SSH credentials`() = runTest {
        val probeOnlyProfile = sampleProfile(id = "probe-only", encryptedSecret = "")
        assertFalse(probeOnlyProfile.canDirectSsh)
        val vault = FakeSshVaultRepository(listOf(probeOnlyProfile))
        val transport = FakeSshAndSftpTransport()
        val manager = RemoteRestockSshManager(vault, transport)

        val result = manager.probeEnvironment("probe-only")
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("直连 SSH"))
        assertTrue(transport.executedCommands.isEmpty())
    }

    @Test
    fun `deployOrUpgradeDaemon installs systemd on root host and auto-upgrades outdated script`() = runTest {
        val vault = FakeSshVaultRepository(listOf(sampleProfile()))
        val sftpClient = FakeSshSftpClient(homeDirectory = "/root")
        var probeCount = 0
        val transport = FakeSshAndSftpTransport(
            sftpClient = sftpClient,
            commandHandler = { _, cmd ->
                when {
                    cmd.contains("systemctl enable") -> FakeExecResponse(
                        output = "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.10.12|is_root=1|sudo_np=0|" +
                            "systemd=1|user_systemd=0|crontab=1|docker=0|docker_ready=0|mem_total=1024|" +
                            "mem_avail=700|fs_local=0|script_ver=1|running=1|keep_alive=SYSTEMD_SYSTEM\n",
                        exitCode = 0,
                    )
                    cmd.contains("__ANODE_RESTOCK_PROBE__|") -> {
                        probeCount++
                        // Pre-probe reports outdated script_ver=0 so auto-upgrade triggers!
                        FakeExecResponse(
                            output = "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.10.12|is_root=1|sudo_np=0|" +
                                "systemd=1|user_systemd=0|crontab=1|docker=0|docker_ready=0|mem_total=1024|" +
                                "mem_avail=700|fs_local=0|script_ver=0|running=0|keep_alive=NONE\n",
                            exitCode = 0,
                        )
                    }
                    else -> FakeExecResponse(output = "__ANODE_RESTOCK_PREP__|script_ver=0\n", exitCode = 0)
                }
            },
        )
        val manager = RemoteRestockSshManager(vault, transport)

        val res = manager.deployOrUpgradeDaemon("vps-1", sampleConfig())
        assertTrue(res.isSuccess)
        val postProbe = res.getOrThrow()
        assertEquals(RemoteKeepAliveMode.SYSTEMD_SYSTEM, postProbe.keepAliveMode)
        assertEquals(RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION, postProbe.installedScriptVersion)
        assertTrue(postProbe.isDaemonRunning)

        // Verify atomic staged uploads for both script (upgraded!) and config.json
        assertTrue(sftpClient.uploadedFiles.containsKey("/root/.anode/restock/.anode_restockd.py.tmp"))
        assertTrue(sftpClient.uploadedFiles.containsKey("/root/.anode/restock/.config.json.tmp"))

        val uploadedConfigJson = sftpClient.uploadedFiles.getValue("/root/.anode/restock/.config.json.tmp")
            .toString(StandardCharsets.UTF_8)
        val parsedCfg = json.decodeFromString<RemoteDaemonConfigDto>(uploadedConfigJson)
        assertEquals(30, parsedCfg.watches.first().pollIntervalSeconds) // clamped >= 30s

        val installCmd = transport.executedCommands.last().second
        assertTrue(installCmd.contains("chmod 700 \"\${'$'}BASE/.anode_restockd.py.tmp\"".replace("\${'$'}", "$")))
        assertTrue(installCmd.contains("chmod 600 \"\${'$'}BASE/.config.json.tmp\"".replace("\${'$'}", "$")))
        assertTrue(installCmd.contains("/etc/systemd/system/anode-restock.service"))
    }

    @Test
    fun `deployOrUpgradeDaemon skips script upload when version already matches and supports cron fallback`() = runTest {
        val vault = FakeSshVaultRepository(listOf(sampleProfile()))
        val sftpClient = FakeSshSftpClient(homeDirectory = "/home/nat")
        val transport = FakeSshAndSftpTransport(
            sftpClient = sftpClient,
            commandHandler = { _, cmd ->
                when {
                    cmd.contains("crontab -") -> FakeExecResponse(
                        output = "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.9.2|is_root=0|sudo_np=0|" +
                            "systemd=0|user_systemd=0|crontab=1|docker=0|docker_ready=0|mem_total=512|" +
                            "mem_avail=256|fs_local=0|script_ver=1|running=1|keep_alive=CRON_WATCHDOG\n",
                        exitCode = 0,
                    )
                    cmd.contains("__ANODE_RESTOCK_PROBE__|") -> FakeExecResponse(
                        output = "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.9.2|is_root=0|sudo_np=0|" +
                            "systemd=0|user_systemd=0|crontab=1|docker=0|docker_ready=0|mem_total=512|" +
                            "mem_avail=256|fs_local=0|script_ver=1|running=1|keep_alive=CRON_WATCHDOG\n",
                        exitCode = 0,
                    )
                    else -> FakeExecResponse(exitCode = 0)
                }
            },
        )
        val manager = RemoteRestockSshManager(vault, transport)

        val res = manager.deployOrUpgradeDaemon("vps-1", sampleConfig())
        assertTrue(res.isSuccess)
        assertEquals(RemoteKeepAliveMode.CRON_WATCHDOG, res.getOrThrow().keepAliveMode)
        assertTrue(res.getOrThrow().isLowMemoryForFlareSolverr)
        assertFalse(sftpClient.uploadedFiles.containsKey("/home/nat/.anode/restock/.anode_restockd.py.tmp"))
        assertTrue(sftpClient.uploadedFiles.containsKey("/home/nat/.anode/restock/.config.json.tmp"))

        val installCmd = transport.executedCommands.last().second
        assertTrue(installCmd.contains("@reboot"))
        assertTrue(installCmd.contains("* * * * *"))
        assertTrue(installCmd.contains("--watchdog"))
    }

    @Test
    fun `deployOrUpgradeDaemon fails before uploading secrets when python3 is unavailable`() = runTest {
        val vault = FakeSshVaultRepository(listOf(sampleProfile()))
        val sftpClient = FakeSshSftpClient()
        val transport = FakeSshAndSftpTransport(
            sftpClient = sftpClient,
            commandHandler = { _, _ ->
                FakeExecResponse(
                    output = "__ANODE_RESTOCK_PROBE__|py_ok=0|py_ver=3.6.9|is_root=1|sudo_np=0|" +
                        "systemd=1|user_systemd=0|crontab=1|docker=0|docker_ready=0|mem_total=512|" +
                        "mem_avail=400|fs_local=0|script_ver=|running=0|keep_alive=NONE\n",
                    exitCode = 0,
                )
            },
        )
        val manager = RemoteRestockSshManager(vault, transport)

        val res = manager.deployOrUpgradeDaemon("vps-1", sampleConfig())
        assertTrue(res.isFailure)
        assertTrue(res.exceptionOrNull()?.message.orEmpty().contains("Python 3.8+"))
        assertTrue(sftpClient.uploadedFiles.isEmpty())
    }

    @Test
    fun `deployLoopbackFlareSolverr strictly binds 127_0_0_1_8191 and never exposes 0_0_0_0`() = runTest {
        val vault = FakeSshVaultRepository(listOf(sampleProfile()))
        val transport = FakeSshAndSftpTransport(
            commandHandler = { _, _ -> FakeExecResponse(output = "container-id-123\n", exitCode = 0) },
        )
        val manager = RemoteRestockSshManager(vault, transport)

        val res = manager.deployLoopbackFlareSolverr("vps-1")
        assertTrue(res.isSuccess)
        val dockerCmd = transport.executedCommands.single().second
        assertTrue(
            dockerCmd.contains(
                "run -d --restart unless-stopped --name anode-flaresolverr " +
                    "-p 127.0.0.1:8191:8191 ghcr.io/flaresolverr/flaresolverr:latest",
            ),
        )
        assertFalse(dockerCmd.contains("0.0.0.0:8191"))
        assertFalse(dockerCmd.contains("-p 8191:8191"))
    }

    @Test
    fun `pushConfigAndReload uploads config atomically and auto-upgrades when prepare detects old script`() = runTest {
        val vault = FakeSshVaultRepository(listOf(sampleProfile()))
        val sftpClient = FakeSshSftpClient(homeDirectory = "/root")
        val transport = FakeSshAndSftpTransport(
            sftpClient = sftpClient,
            commandHandler = { _, cmd ->
                if (cmd.contains("__ANODE_RESTOCK_PREP__|")) {
                    FakeExecResponse(output = "__ANODE_RESTOCK_PREP__|script_ver=0\n", exitCode = 0)
                } else {
                    FakeExecResponse(exitCode = 0)
                }
            },
        )
        val manager = RemoteRestockSshManager(vault, transport)

        val res = manager.pushConfigAndReload("vps-1", sampleConfig())
        assertTrue(res.isSuccess)
        assertTrue(sftpClient.uploadedFiles.containsKey("/root/.anode/restock/.anode_restockd.py.tmp"))
        assertTrue(sftpClient.uploadedFiles.containsKey("/root/.anode/restock/.config.json.tmp"))

        val reloadCmd = transport.executedCommands.last().second
        assertTrue(reloadCmd.contains("mv -f \"\${'$'}BASE/.anode_restockd.py.tmp\"".replace("\${'$'}", "$")))
        assertTrue(reloadCmd.contains("mv -f \"\${'$'}BASE/.config.json.tmp\"".replace("\${'$'}", "$")))
        assertTrue(reloadCmd.contains("systemctl restart"))
    }

    @Test
    fun `pullStateAndEvents filters incremental events after epoch and parses state ignoring internal fields`() = runTest {
        val vault = FakeSshVaultRepository(listOf(sampleProfile()))
        val stateJson = """
            {
              "scriptVersion": 1,
              "daemonPid": 4242,
              "startedAtEpochMillis": 1760000000000,
              "lastHeartbeatEpochMillis": 1760000060000,
              "totalChecksCount": 18,
              "_cfProtectedHosts": {"dmit.io": 1760000000000},
              "watches": {
                "w-1": {
                  "watchId": "w-1",
                  "stockStatus": "IN_STOCK",
                  "alertWaveArmed": false,
                  "lastCheckedEpochMillis": 1760000060000,
                  "lastRestockedEpochMillis": 1760000050000,
                  "consecutiveErrors": 0,
                  "consecutiveBlocks": 0,
                  "currentBackoffMultiplier": 1,
                  "lastErrorMessage": null,
                  "lastEvidenceSummary": "WHMCS 检测到可配置下单表单",
                  "_blockAlertSent": false
                }
              }
            }
        """.trimIndent()
        val oldEvent = RemoteRestockWaveEventDto(
            id = "ev-old",
            watchItemId = "w-1",
            watchTitle = "Old Wave",
            resolvedOrderUrl = "https://www.dmit.io/cart.php?a=add&pid=183",
            panelType = MerchantPanelType.WHMCS,
            priceHint = "$36.90/年",
            evidenceSummary = "old",
            detectedAtEpochMillis = 1_000L,
        )
        val newEvent1 = oldEvent.copy(id = "ev-new-1", watchTitle = "New Wave 1", detectedAtEpochMillis = 2_000L)
        val newEvent2 = oldEvent.copy(id = "ev-new-2", watchTitle = "New Wave 2", detectedAtEpochMillis = 3_000L)
        val eventsJsonl = listOf(oldEvent, newEvent1, newEvent2).joinToString("\n") { json.encodeToString(it) }

        val sftpClient = FakeSshSftpClient(
            homeDirectory = "/root",
            readableFiles = mutableMapOf(
                "/root/.anode/restock/state.json" to stateJson,
                "/root/.anode/restock/events.jsonl" to eventsJsonl,
            ),
        )
        val transport = FakeSshAndSftpTransport(
            sftpClient = sftpClient,
            commandHandler = { _, _ ->
                FakeExecResponse(
                    output = "__ANODE_RESTOCK_PULL__|running=1|keep_alive=SYSTEMD_SYSTEM|fs_local=1|script_ver=1\n",
                    exitCode = 0,
                )
            },
        )
        val manager = RemoteRestockSshManager(vault, transport)

        val res = manager.pullStateAndEvents("vps-1", afterEpochMillis = 1_500L)
        assertTrue(res.isSuccess)
        val pulled = res.getOrThrow()
        assertTrue(pulled.daemonRunning)
        assertEquals(RemoteKeepAliveMode.SYSTEMD_SYSTEM, pulled.keepAliveMode)
        assertTrue(pulled.localFlareSolverrReachable)
        val state = requireNotNull(pulled.state)
        assertEquals(4242L, state.daemonPid)
        assertEquals(18L, state.totalChecksCount)
        assertEquals(RestockStockStatus.IN_STOCK, state.watches["w-1"]?.stockStatus)
        assertEquals(listOf("ev-new-2", "ev-new-1"), pulled.events.map { it.id })
    }

    @Test
    fun `pullStateAndEvents returns empty state and events when remote files do not exist yet`() = runTest {
        val vault = FakeSshVaultRepository(listOf(sampleProfile()))
        val sftpClient = FakeSshSftpClient(homeDirectory = "/root")
        val transport = FakeSshAndSftpTransport(
            sftpClient = sftpClient,
            commandHandler = { _, _ ->
                FakeExecResponse(
                    output = "__ANODE_RESTOCK_PULL__|running=0|keep_alive=NONE|fs_local=0|script_ver=\n",
                    exitCode = 0,
                )
            },
        )
        val manager = RemoteRestockSshManager(vault, transport)

        val res = manager.pullStateAndEvents("vps-1")
        assertTrue(res.isSuccess)
        val pulled = res.getOrThrow()
        assertFalse(pulled.daemonRunning)
        assertNull(pulled.state)
        assertTrue(pulled.events.isEmpty())
    }

    @Test
    fun `probeUrlViaRemote parses structured JSON between markers into StockAnalysisResult`() = runTest {
        val vault = FakeSshVaultRepository(listOf(sampleProfile()))
        val transport = FakeSshAndSftpTransport(
            commandHandler = { _, cmd ->
                assertTrue(cmd.contains("--probe-url"))
                val responseJson = """
                    {
                      "rawUrl": "https://www.dmit.io/cart.php?a=add&pid=183",
                      "resolvedOrderUrl": "https://www.dmit.io/cart.php?a=add&pid=183",
                      "finalUrl": "https://www.dmit.io/cart.php?a=confproduct&i=0",
                      "httpStatusCode": 200,
                      "panelType": "WHMCS",
                      "stockStatus": "IN_STOCK",
                      "detectedTitle": "DMIT LAX.Pro.WEE",
                      "detectedPriceHint": "$36.90/年",
                      "matchedSignal": "CF 盾已突破（FlareSolverr）· WHMCS 检测到可配置下单表单",
                      "errorMessage": null,
                      "isTransientNetworkError": false,
                      "usedFlareSolverr": true,
                      "checkedAtEpochMillis": 1760000012345
                    }
                """.trimIndent()
                FakeExecResponse(
                    output = "MOTD noise\n__ANODE_RESTOCK_JSON_BEGIN__\n$responseJson\n__ANODE_RESTOCK_JSON_END__\n",
                    exitCode = 0,
                )
            },
        )
        val manager = RemoteRestockSshManager(vault, transport)

        val res = manager.probeUrlViaRemote(
            serverId = "vps-1",
            rawUrl = "https://www.dmit.io/cart.php?a=add&pid=183",
            flareSolverr = RemoteFlareSolverrDto(enabled = true, baseUrl = "http://127.0.0.1:8191"),
        )
        assertTrue(res.isSuccess)
        val analysis = res.getOrThrow()
        assertEquals(MerchantPanelType.WHMCS, analysis.panelType)
        assertEquals(RestockStockStatus.IN_STOCK, analysis.stockStatus)
        assertEquals("DMIT LAX.Pro.WEE", analysis.detectedTitle)
        assertEquals("$36.90/年", analysis.detectedPriceHint)
        assertTrue(analysis.usedFlareSolverr)
        assertEquals(1760000012345L, analysis.checkedAtEpochMillis)
    }

    @Test
    fun `sendRemoteTestPush rejects unconfigured channels and runs isolated temp config test push`() = runTest {
        val vault = FakeSshVaultRepository(listOf(sampleProfile()))
        val sftpClient = FakeSshSftpClient(homeDirectory = "/root")
        val transport = FakeSshAndSftpTransport(
            sftpClient = sftpClient,
            commandHandler = { _, cmd ->
                if (cmd.contains("--test-push")) {
                    assertTrue(cmd.contains(".test_push_config.json"))
                    assertTrue(cmd.contains("rm -f"))
                    FakeExecResponse(
                        output = "__ANODE_RESTOCK_TEST_PUSH__|ok=1|detail=已成功向 2 个推送通道发送测试消息\n",
                        exitCode = 0,
                    )
                } else {
                    FakeExecResponse(exitCode = 0)
                }
            },
        )
        val manager = RemoteRestockSshManager(vault, transport)

        // No enabled push channels -> fails fast without SSH
        val emptyPushRes = manager.sendRemoteTestPush("vps-1", RemoteDaemonConfigDto())
        assertTrue(emptyPushRes.isFailure)
        assertTrue(transport.executedCommands.isEmpty())

        // Configured channels -> uploads temp config & executes test push
        val okRes = manager.sendRemoteTestPush("vps-1", sampleConfig())
        assertTrue(okRes.isSuccess)
        assertTrue(sftpClient.uploadedFiles.containsKey("/root/.anode/restock/.test_push_config.json"))
        assertFalse(sftpClient.uploadedFiles.containsKey("/root/.anode/restock/.config.json.tmp"))
    }

    @Test
    fun `migrateHost carries state to new host and wipes old host only after new host succeeds`() = runTest {
        val oldVps = sampleProfile(id = "vps-old", alias = "Old-VPS", host = "203.0.113.1")
        val newVps = sampleProfile(id = "vps-new", alias = "New-VPS", host = "203.0.113.2")
        val vault = FakeSshVaultRepository(listOf(oldVps, newVps))

        val oldState = RemoteDaemonStateDto(
            scriptVersion = 1,
            daemonPid = 1001L,
            startedAtEpochMillis = 1000L,
            lastHeartbeatEpochMillis = 2000L,
            totalChecksCount = 55L,
            watches = mapOf(
                "w-1" to RemoteWatchRuntimeStateDto(
                    watchId = "w-1",
                    stockStatus = RestockStockStatus.OUT_OF_STOCK,
                    alertWaveArmed = true,
                    lastCheckedEpochMillis = 2000L,
                ),
            ),
        )
        val oldSftp = FakeSshSftpClient(
            homeDirectory = "/root",
            readableFiles = mutableMapOf(
                "/root/.anode/restock/state.json" to json.encodeToString(oldState),
            ),
        )
        val newSftp = FakeSshSftpClient(homeDirectory = "/root")
        var oldWiped = false

        val transport = FakeSshAndSftpTransport(
            sftpProvider = { req -> if (req.serverId == "vps-old") oldSftp else newSftp },
            commandHandler = { req, cmd ->
                when (req.serverId) {
                    "vps-old" -> when {
                        cmd.contains("__ANODE_RESTOCK_PULL__|") -> FakeExecResponse(
                            output = "__ANODE_RESTOCK_PULL__|running=1|keep_alive=SYSTEMD_SYSTEM|fs_local=0|script_ver=1\n",
                            exitCode = 0,
                        )
                        cmd.contains("rm -rf") -> {
                            oldWiped = true
                            FakeExecResponse(exitCode = 0)
                        }
                        else -> FakeExecResponse(exitCode = 0)
                    }
                    "vps-new" -> when {
                        cmd.contains("systemctl enable") -> FakeExecResponse(
                            output = "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.12.0|is_root=1|sudo_np=0|" +
                                "systemd=1|user_systemd=0|crontab=1|docker=1|docker_ready=1|mem_total=2048|" +
                                "mem_avail=1800|fs_local=0|script_ver=1|running=1|keep_alive=SYSTEMD_SYSTEM\n",
                            exitCode = 0,
                        )
                        cmd.contains("__ANODE_RESTOCK_PROBE__|") -> FakeExecResponse(
                            output = "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.12.0|is_root=1|sudo_np=0|" +
                                "systemd=1|user_systemd=0|crontab=1|docker=1|docker_ready=1|mem_total=2048|" +
                                "mem_avail=1800|fs_local=0|script_ver=|running=0|keep_alive=NONE\n",
                            exitCode = 0,
                        )
                        else -> FakeExecResponse(exitCode = 0)
                    }
                    else -> FakeExecResponse(exitCode = 1)
                }
            },
        )
        val manager = RemoteRestockSshManager(vault, transport)

        val migrated = manager.migrateHost(
            fromServerId = "vps-old",
            toServerId = "vps-new",
            config = sampleConfig(alias = "New-VPS"),
        )
        assertTrue(migrated.isSuccess)
        assertTrue(oldWiped)
        assertTrue(newSftp.uploadedFiles.containsKey("/root/.anode/restock/.state.json.tmp"))
        val migratedState = json.decodeFromString<RemoteDaemonStateDto>(
            newSftp.uploadedFiles.getValue("/root/.anode/restock/.state.json.tmp").toString(StandardCharsets.UTF_8),
        )
        assertEquals(55L, migratedState.totalChecksCount)
        assertEquals(true, migratedState.watches["w-1"]?.alertWaveArmed)
    }

    @Test
    fun `migrateHost does not wipe old host when target host deployment fails`() = runTest {
        val oldVps = sampleProfile(id = "vps-old", host = "203.0.113.1")
        val newVps = sampleProfile(id = "vps-new", host = "203.0.113.2")
        val vault = FakeSshVaultRepository(listOf(oldVps, newVps))
        var oldWiped = false

        val transport = FakeSshAndSftpTransport(
            commandHandler = { req, cmd ->
                when (req.serverId) {
                    "vps-old" -> {
                        if (cmd.contains("rm -rf")) oldWiped = true
                        FakeExecResponse(
                            output = "__ANODE_RESTOCK_PULL__|running=1|keep_alive=SYSTEMD_SYSTEM|fs_local=0|script_ver=1\n",
                            exitCode = 0,
                        )
                    }
                    "vps-new" -> FakeExecResponse(
                        output = "__ANODE_RESTOCK_PROBE__|py_ok=0|py_ver=2.7|is_root=1|sudo_np=0|" +
                            "systemd=1|user_systemd=0|crontab=1|docker=0|docker_ready=0|mem_total=512|" +
                            "mem_avail=256|fs_local=0|script_ver=|running=0|keep_alive=NONE\n",
                        exitCode = 0,
                    )
                    else -> FakeExecResponse(exitCode = 1)
                }
            },
        )
        val manager = RemoteRestockSshManager(vault, transport)

        val migrated = manager.migrateHost("vps-old", "vps-new", sampleConfig())
        assertTrue(migrated.isFailure)
        assertFalse(oldWiped)
    }

    @Test
    fun `uninstallAndWipe executes complete systemd cron pid and directory wipe`() = runTest {
        val vault = FakeSshVaultRepository(listOf(sampleProfile()))
        val transport = FakeSshAndSftpTransport(
            commandHandler = { _, _ -> FakeExecResponse(exitCode = 0) },
        )
        val manager = RemoteRestockSshManager(vault, transport)

        val res = manager.uninstallAndWipe("vps-1")
        assertTrue(res.isSuccess)
        val cmd = transport.executedCommands.single().second
        assertTrue(cmd.contains("/etc/systemd/system/anode-restock.service"))
        assertTrue(cmd.contains(".config/systemd/user/anode-restock.service"))
        assertTrue(cmd.contains("anode-restock-watchdog"))
        assertTrue(cmd.contains("rm -rf \"\${'$'}HOME/.anode/restock\"".replace("\${'$'}", "$")))
    }

    // ── Test Doubles ────────────────────────────────────────────────────────────────────────

    private data class FakeExecResponse(
        val output: String = "",
        val exitCode: Int = 0,
    )

    private class FakeSshVaultRepository(
        initialServers: List<SshServerProfile>,
    ) : SshVaultRepository {
        private val _servers = MutableStateFlow(initialServers)
        override val serversFlow: StateFlow<List<SshServerProfile>> = _servers.asStateFlow()
        override val customPresetsFlow: StateFlow<List<CustomSshPreset>> =
            MutableStateFlow<List<CustomSshPreset>>(emptyList()).asStateFlow()
        override val recentRunsFlow: StateFlow<List<SshExecutionRecord>> =
            MutableStateFlow<List<SshExecutionRecord>>(emptyList()).asStateFlow()

        val recordedFingerprints = mutableMapOf<String, String>()
        val recordedConnections = mutableMapOf<String, Long>()

        override suspend fun saveServer(draft: SshServerDraft): SshServerProfile =
            throw UnsupportedOperationException()

        override suspend fun deleteServer(serverId: String) = Unit

        override suspend fun decryptCredentials(profile: SshServerProfile): DecryptedSshCredentials =
            DecryptedSshCredentials(secret = "decrypted-secret", passphrase = null)

        override suspend fun updateHostKeyFingerprint(
            serverId: String,
            fingerprintSha256: String,
            algorithm: String?,
        ) {
            recordedFingerprints[serverId] = fingerprintSha256
        }

        override suspend fun markServerConnected(serverId: String, timestampMillis: Long) {
            recordedConnections[serverId] = timestampMillis
        }

        override suspend fun saveCustomPreset(preset: CustomSshPreset): CustomSshPreset = preset
        override suspend fun deleteCustomPreset(presetId: String) = Unit
        override suspend fun saveRunRecord(record: SshExecutionRecord) = Unit
        override suspend fun deleteRunRecord(runId: String) = Unit
        override suspend fun clearRunRecords() = Unit
    }

    private class FakeSshSftpClient(
        override val homeDirectory: String = "/root",
        val readableFiles: MutableMap<String, String> = mutableMapOf(),
    ) : SshSftpClient {
        override var isConnected: Boolean = true
        val uploadedFiles = linkedMapOf<String, ByteArray>()

        override suspend fun listDir(path: String): List<SshSftpEntry> = emptyList()

        override suspend fun readTextPreview(
            remotePath: String,
            maxBytes: Long,
            tailIfLarger: Boolean,
        ): SshSftpTextContent {
            val text = readableFiles[remotePath]
                ?: throw SshSftpException(SshSftpErrorCode.NOT_FOUND, "Not found: $remotePath")
            val size = text.toByteArray(StandardCharsets.UTF_8).size.toLong()
            return SshSftpTextContent(
                remotePath = remotePath,
                text = text,
                totalBytes = size,
                readBytes = size,
            )
        }

        override suspend fun writeWithBakBackup(
            remotePath: String,
            content: ByteArray,
            createBackupIfExists: Boolean,
        ): SshSftpWriteResult {
            uploadedFiles[remotePath] = content
            return SshSftpWriteResult(remotePath, null, content.size.toLong(), false)
        }

        override suspend fun uploadStream(
            remotePath: String,
            inputStream: InputStream,
            overwrite: Boolean,
        ): Long {
            val bytes = inputStream.readBytes()
            uploadedFiles[remotePath] = bytes
            return bytes.size.toLong()
        }

        override suspend fun mkdir(remotePath: String) = Unit
        override suspend fun delete(remotePath: String, isDirectory: Boolean) = Unit
        override fun close() {
            isConnected = false
        }
    }

    private class FakeSshAndSftpTransport(
        private val sftpClient: FakeSshSftpClient = FakeSshSftpClient(),
        private val sftpProvider: ((SshConnectionRequest) -> FakeSshSftpClient)? = null,
        private val hostKeyEvent: HostKeyVerificationResult? = null,
        private val commandHandler: (SshConnectionRequest, String) -> FakeExecResponse = { _, _ -> FakeExecResponse() },
    ) : SshTransport, SshSftpTransport {
        val executedCommands = mutableListOf<Pair<SshConnectionRequest, String>>()

        override fun execute(request: SshConnectionRequest, command: String): Flow<SshStreamEvent> = flow {
            executedCommands += request to command
            if (hostKeyEvent != null) {
                emit(SshStreamEvent.HostKeyObserved(hostKeyEvent, request.serverId))
            }
            emit(SshStreamEvent.Connected)
            val response = commandHandler(request, command)
            if (response.output.isNotEmpty()) {
                emit(SshStreamEvent.OutputChunk(response.output))
            }
            emit(SshStreamEvent.Completed(response.exitCode))
        }

        override suspend fun openSftpSession(
            request: SshConnectionRequest,
            onHostKeyObserved: (HostKeyVerificationResult, String?) -> Unit,
        ): SshSftpClient {
            if (hostKeyEvent != null) {
                onHostKeyObserved(hostKeyEvent, request.serverId)
            }
            return sftpProvider?.invoke(request) ?: sftpClient
        }
    }
}
