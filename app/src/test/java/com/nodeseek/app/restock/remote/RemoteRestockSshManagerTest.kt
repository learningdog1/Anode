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
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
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
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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

    private fun panelTerminalProfile(
        id: String = "komari-1",
        alias: String = "Komari-HK",
        panelType: String = "KOMARI",
        panelId: String = "panel-km",
        probeServerId: String = "node-uuid-1",
        host: String = "",
        connectionMode: SshConnectionMode = SshConnectionMode.DIRECT_SSH,
    ): SshServerProfile = SshServerProfile(
        id = id,
        alias = alias,
        host = host,
        port = 22,
        username = "root",
        authMethod = SshAuthMethod.PASSWORD,
        encryptedSecret = "",
        probePanelId = panelId,
        probePanelName = if (panelType == "KOMARI") "MyKomari" else "MyNezha",
        probePanelType = panelType,
        probeServerId = probeServerId,
        connectionMode = connectionMode,
    )

    private fun assumePython3Available() {
        val available = runCatching {
            val proc = ProcessBuilder("python3", "--version").start()
            proc.waitFor(5, TimeUnit.SECONDS) && proc.exitValue() == 0
        }.getOrDefault(false)
        Assume.assumeTrue("python3 binary is required to run live script staging tests", available)
    }

    private fun runLocalSh(script: String, fakeHome: File): FakeExecResponse {
        val proc = ProcessBuilder("/bin/sh", "-c", script).apply {
            environment()["HOME"] = fakeHome.absolutePath
            redirectErrorStream(true)
        }.start()
        val output = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
        assertTrue("Local sh command timed out: $output", proc.waitFor(20, TimeUnit.SECONDS))
        return FakeExecResponse(output = output, exitCode = proc.exitValue())
    }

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
                            "mem_avail=700|fs_local=0|script_ver=${RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION}|running=1|keep_alive=SYSTEMD_SYSTEM\n",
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
                            "mem_avail=256|fs_local=0|script_ver=${RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION}|running=1|keep_alive=CRON_WATCHDOG\n",
                        exitCode = 0,
                    )
                    cmd.contains("__ANODE_RESTOCK_PROBE__|") -> FakeExecResponse(
                        output = "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.9.2|is_root=0|sudo_np=0|" +
                            "systemd=0|user_systemd=0|crontab=1|docker=0|docker_ready=0|mem_total=512|" +
                            "mem_avail=256|fs_local=0|script_ver=${RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION}|running=1|keep_alive=CRON_WATCHDOG\n",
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
        assertTrue(dockerCmd.contains("pull ghcr.io/flaresolverr/flaresolverr:latest"))
        assertTrue(
            dockerCmd.contains(
                "run -d --restart unless-stopped --name anode-flaresolverr " +
                    "--shm-size=512m --log-opt max-size=10m --log-opt max-file=2 " +
                    "-e LANG=en_US -e TZ=UTC -e LOG_LEVEL=info " +
                    "-p 127.0.0.1:8191:8191 ghcr.io/flaresolverr/flaresolverr:latest",
            ),
        )
        assertFalse(dockerCmd.contains("BROWSER_WAIT_TIMEOUT"))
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
        assertEquals(1, pulled.installedScriptVersion)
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
        val sftpClient = FakeSshSftpClient(homeDirectory = "/root")
        val transport = FakeSshAndSftpTransport(
            sftpClient = sftpClient,
            commandHandler = { _, cmd ->
                when {
                    cmd.contains("__ANODE_RESTOCK_PREP__|") -> FakeExecResponse(
                        output = "__ANODE_RESTOCK_PREP__|script_ver=${RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION}\n",
                        exitCode = 0,
                    )
                    cmd.contains("--probe-url") -> {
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
                    }
                    else -> FakeExecResponse(exitCode = 1)
                }
            },
        )
        val manager = RemoteRestockSshManager(vault, transport)

        val res = manager.probeUrlViaRemote(
            serverId = "vps-1",
            rawUrl = "https://www.dmit.io/cart.php?a=add&pid=183",
            flareSolverr = RemoteFlareSolverrDto(enabled = true, baseUrl = "http://127.0.0.1:8191"),
        )
        assertTrue(res.isSuccess)
        // Up-to-date v2 remote script -> must NOT re-upload anode_restockd.py
        assertTrue(sftpClient.uploadedFiles.isEmpty())
        val analysis = res.getOrThrow()
        assertEquals(MerchantPanelType.WHMCS, analysis.panelType)
        assertEquals(RestockStockStatus.IN_STOCK, analysis.stockStatus)
        assertEquals("DMIT LAX.Pro.WEE", analysis.detectedTitle)
        assertEquals("$36.90/年", analysis.detectedPriceHint)
        assertTrue(analysis.usedFlareSolverr)
        assertEquals(1760000012345L, analysis.checkedAtEpochMillis)
    }

    @Test
    fun `probeUrlViaRemote auto-upgrades outdated remote script to current version in the same session before probing`() = runTest {
        val vault = FakeSshVaultRepository(listOf(sampleProfile()))
        val sftpClient = FakeSshSftpClient(homeDirectory = "/root")
        val muxTransport = FakeMultiplexedSshTransport(
            sftpClient = sftpClient,
            commandHandler = { _, cmd ->
                when {
                    cmd.contains("__ANODE_RESTOCK_PREP__|") -> FakeExecResponse(
                        output = "__ANODE_RESTOCK_PREP__|script_ver=1\n",
                        exitCode = 0,
                    )
                    cmd.contains("--probe-url") -> {
                        val responseJson = """
                            {
                              "rawUrl": "https://akile.io/shop/server?productId=21&planId=236&cycle=1",
                              "resolvedOrderUrl": "https://akile.io/shop/server?productId=21&planId=236&cycle=1",
                              "finalUrl": "https://akile.io/shop/server?productId=21&planId=236&cycle=1",
                              "httpStatusCode": 200,
                              "panelType": "GENERIC",
                              "stockStatus": "UNKNOWN",
                              "detectedTitle": "AkileCloud",
                              "detectedPriceHint": "",
                              "matchedSignal": "前端动态渲染页面 (SPA)，静态 HTML 未包含库存信息，可配置自定义关键词或监控直出页面",
                              "errorMessage": null,
                              "isTransientNetworkError": false,
                              "usedFlareSolverr": false,
                              "checkedAtEpochMillis": 1760000099999
                            }
                        """.trimIndent()
                        FakeExecResponse(
                            output = "__ANODE_RESTOCK_JSON_BEGIN__\n$responseJson\n__ANODE_RESTOCK_JSON_END__\n",
                            exitCode = 0,
                        )
                    }
                    else -> FakeExecResponse(exitCode = 1)
                }
            },
        )
        val manager = RemoteRestockSshManager(
            vaultRepository = vault,
            sshTransport = muxTransport,
            retryDelayMillis = 0L,
        )

        val res = manager.probeUrlViaRemote(
            serverId = "vps-1",
            rawUrl = "https://akile.io/shop/server?productId=21&planId=236&cycle=1",
        )
        assertTrue("Expected auto-upgrade probe success: ${res.exceptionOrNull()}", res.isSuccess)
        // Must reuse ONE multiplexed SSH session for prep + SFTP stage + promote&probe!
        assertEquals(1, muxTransport.openSessionCount)
        assertEquals(1, muxTransport.closedSessionCount)
        assertEquals(1, muxTransport.muxSftpCallCount)
        // Must stage to a unique per-call probe tmp filename (never colliding with .anode_restockd.py.tmp!)
        assertFalse(sftpClient.uploadedFiles.containsKey("/root/.anode/restock/.anode_restockd.py.tmp"))
        val uploadedPath = sftpClient.uploadedFiles.keys.single()
        val uniqueTmpRegex = Regex("""^/root/\.anode/restock/(\.anode_restockd\.py\.probe\.[0-9a-f]{12}\.tmp)$""")
        val tmpName = uniqueTmpRegex.matchEntire(uploadedPath)?.groupValues?.get(1)
        assertTrue("Expected unique probe tmp path, got: $uploadedPath", tmpName != null)
        val uploadedScript = sftpClient.uploadedFiles[uploadedPath]?.toString(StandardCharsets.UTF_8)
        assertTrue(
            "Expected latest v${RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION} script to be staged",
            uploadedScript.orEmpty().contains("SCRIPT_VERSION = ${RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION}"),
        )
        val probeCmd = muxTransport.muxExecCommands.last().second
        assertTrue(probeCmd.contains("""trap 'rm -f "${'$'}BASE/$tmpName" 2>/dev/null || true' EXIT HUP INT TERM"""))
        assertTrue(probeCmd.contains("""[ -f "${'$'}BASE/$tmpName" ] && chmod 600 "${'$'}BASE/$tmpName" && mv -f "${'$'}BASE/$tmpName" "${'$'}BASE/anode_restockd.py" || exit 5"""))
        assertTrue(probeCmd.contains("--probe-url"))

        val analysis = res.getOrThrow()
        assertEquals(RestockStockStatus.UNKNOWN, analysis.stockStatus)
        assertTrue(analysis.matchedSignal.contains("SPA"))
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

        // Configured channels -> uploads temp config, executes test push & cleans up via SFTP
        val okRes = manager.sendRemoteTestPush("vps-1", sampleConfig())
        assertTrue(okRes.isSuccess)
        assertTrue(sftpClient.uploadedFiles.containsKey("/root/.anode/restock/.test_push_config.json"))
        assertTrue(sftpClient.deletedFiles.contains("/root/.anode/restock/.test_push_config.json"))
        assertFalse(sftpClient.uploadedFiles.containsKey("/root/.anode/restock/.config.json.tmp"))
        assertFalse(sftpClient.uploadedFiles.containsKey("/root/.anode/restock/.anode_restockd.py.tmp"))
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

    @Test
    fun `live python3 GZIP Base64 SHA256 staging and single-trip pull reader work accurately without SFTP`() {
        assumePython3Available()
        val fakeHome = Files.createTempDirectory("anode-panel-stage-test").toFile()
        try {
            val secretToken = "999888:SUPER_SECRET_BOT_TOKEN_DO_NOT_LEAK_ON_ARGV"
            val configPayload = json.encodeToString(
                sampleConfig(alias = "Komari 'Quotes' & \$Vars 中文").copy(
                    pushChannels = RemotePushChannelsDto(
                        telegram = RemoteTelegramPushDto(
                            enabled = true,
                            botToken = secretToken,
                            chatId = "-100123456",
                        ),
                    ),
                ),
            ).toByteArray(StandardCharsets.UTF_8)
            val scriptPayload = RemoteRestockDaemonScriptBuilder.buildPythonDaemonScript()
                .toByteArray(StandardCharsets.UTF_8)

            val stageScript = RemoteRestockDaemonScriptBuilder.buildStageFilesViaPythonScript(
                listOf(
                    RemoteRestockDaemonScriptBuilder.StagedRemoteFile(
                        fileName = ".anode_restockd.py.tmp",
                        payloadBytes = scriptPayload,
                        modeOctal = "600",
                    ),
                    RemoteRestockDaemonScriptBuilder.StagedRemoteFile(
                        fileName = ".config.json.tmp",
                        payloadBytes = configPayload,
                        modeOctal = "600",
                    ),
                ),
            )

            // Raw secret must NEVER appear in plaintext anywhere in the shell script
            assertFalse(stageScript.contains(secretToken))
            assertTrue(stageScript.contains("<<'__ANODE_PAYLOAD__'"))
            // Every payload line inside the heredoc must be <= 76 Base64 chars (PTY-safe)
            val heredocBodies = Regex("""<<'__ANODE_PAYLOAD__'\n([\s\S]*?)\n__ANODE_PAYLOAD__""")
                .findAll(stageScript)
                .map { it.groupValues[1] }
                .toList()
            assertEquals(2, heredocBodies.size)
            heredocBodies.forEach { body ->
                body.lineSequence().forEach { line ->
                    assertTrue("Base64 line too long (${line.length}): $line", line.length <= 76)
                    assertTrue("Unexpected char in Base64 line: $line", line.matches(Regex("""^[A-Za-z0-9+/=]+$""")))
                }
            }

            // Execute live on /bin/sh + python3
            val stageOutcome = runLocalSh(stageScript, fakeHome)
            assertEquals("Stage script failed: ${stageOutcome.output}", 0, stageOutcome.exitCode)

            val restockDir = File(fakeHome, RemoteRestockDaemonScriptBuilder.REMOTE_BASE_DIR_REL)
            val stagedScript = File(restockDir, ".anode_restockd.py.tmp")
            val stagedConfig = File(restockDir, ".config.json.tmp")
            assertTrue(stagedScript.isFile)
            assertTrue(stagedConfig.isFile)
            assertEquals(scriptPayload.toList(), stagedScript.readBytes().toList())
            assertEquals(configPayload.toList(), stagedConfig.readBytes().toList())
            runCatching {
                assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(restockDir.toPath())))
                assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(stagedConfig.toPath())))
            }

            // Tampering with expected SHA-256 must fail non-zero and NOT overwrite the file
            val tamperedScript = stageScript.replace(
                RemoteRestockDaemonScriptBuilder.sha256Hex(configPayload),
                "0".repeat(64),
            )
            val tamperedOutcome = runLocalSh(tamperedScript, fakeHome)
            assertTrue("Expected SHA-256 mismatch to exit non-zero", tamperedOutcome.exitCode != 0)
            assertTrue(tamperedOutcome.output.contains("sha256 mismatch"))

            // Now test single-trip pull status + GZIP/Base64 payload reader
            val stateDto = RemoteDaemonStateDto(
                scriptVersion = 1,
                daemonPid = 7788L,
                startedAtEpochMillis = 1_760_000_000_000L,
                lastHeartbeatEpochMillis = 1_760_000_060_000L,
                totalChecksCount = 42L,
            )
            File(restockDir, RemoteRestockDaemonScriptBuilder.REMOTE_STATE_NAME)
                .writeText(json.encodeToString(stateDto), StandardCharsets.UTF_8)
            val evOld = RemoteRestockWaveEventDto(
                id = "ev-old",
                watchItemId = "w-1",
                watchTitle = "Old",
                resolvedOrderUrl = "https://shop.example/old",
                panelType = MerchantPanelType.WHMCS,
                detectedAtEpochMillis = 1_000L,
            )
            val evNew = evOld.copy(id = "ev-new", watchTitle = "New 中文", detectedAtEpochMillis = 2_500L)
            File(restockDir, RemoteRestockDaemonScriptBuilder.REMOTE_EVENTS_NAME).writeText(
                listOf(json.encodeToString(evOld), "{corrupt-json-line", json.encodeToString(evNew)).joinToString("\n"),
                StandardCharsets.UTF_8,
            )

            val pullScript = RemoteRestockDaemonScriptBuilder.buildPullStatusScript(
                includePayloads = true,
                afterEpochMillis = 1_500L,
            )
            val pullOutcome = runLocalSh(pullScript, fakeHome)
            assertEquals("Pull script failed: ${pullOutcome.output}", 0, pullOutcome.exitCode)

            val status = RemoteRestockDaemonScriptBuilder.parsePullStatusOutput(pullOutcome.output)
            assertTrue("Expected pull status marker", status != null)

            val decodedStateJson = RemoteRestockDaemonScriptBuilder.extractMarkedGzipBase64Text(
                rawOutput = pullOutcome.output,
                beginMarker = RemoteRestockDaemonScriptBuilder.STATE_B64_BEGIN_MARKER,
                endMarker = RemoteRestockDaemonScriptBuilder.STATE_B64_END_MARKER,
            )
            val decodedState = json.decodeFromString<RemoteDaemonStateDto>(requireNotNull(decodedStateJson))
            assertEquals(7788L, decodedState.daemonPid)
            assertEquals(42L, decodedState.totalChecksCount)

            val decodedEventsText = RemoteRestockDaemonScriptBuilder.extractMarkedGzipBase64Text(
                rawOutput = pullOutcome.output,
                beginMarker = RemoteRestockDaemonScriptBuilder.EVENTS_B64_BEGIN_MARKER,
                endMarker = RemoteRestockDaemonScriptBuilder.EVENTS_B64_END_MARKER,
            )
            val decodedEvents = requireNotNull(decodedEventsText).lineSequence()
                .filter { it.isNotBlank() }
                .map { json.decodeFromString<RemoteRestockWaveEventDto>(it) }
                .toList()
            assertEquals(listOf("ev-new"), decodedEvents.map { it.id })
            assertEquals("New 中文", decodedEvents.single().watchTitle)
        } finally {
            val restockDir = File(fakeHome, RemoteRestockDaemonScriptBuilder.REMOTE_BASE_DIR_REL)
            File(restockDir, "daemon.pid").takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull()?.let { pid ->
                runCatching {
                    ProcessBuilder("kill", "-TERM", pid.toString()).start().waitFor(5, TimeUnit.SECONDS)
                }
            }
            fakeHome.deleteRecursively()
        }
    }

    @Test
    fun `passwordless Komari PANEL_TERMINAL host runs full lifecycle without SFTP or SSH credentials`() = runTest {
        assumePython3Available()
        val fakeHome = Files.createTempDirectory("anode-komari-lifecycle").toFile()
        try {
            val komariHost = panelTerminalProfile(
                id = "komari-hk",
                alias = "Komari-HK",
                panelType = "KOMARI",
                host = "",
                connectionMode = SshConnectionMode.DIRECT_SSH, // auto-resolves to PANEL_TERMINAL!
            )
            assertFalse(komariHost.canDirectSsh)
            assertTrue(komariHost.canRemoteExecute)
            assertEquals(SshConnectionMode.PANEL_TERMINAL, komariHost.resolvedRemoteExecutionMode)

            val vault = FakeSshVaultRepository(
                initialServers = listOf(komariHost),
                failOnDecrypt = true,
            )
            val directTransport = FakeSshAndSftpTransport()
            val panelTransport = FakeSshAndSftpTransport(
                hostKeyEvent = HostKeyVerificationResult.FirstUseTrust(
                    HostKeyInfo("ignored", 22, "ssh-ed25519", "SHA256:shouldNotBeStored"),
                ),
                commandHandler = { req, cmd ->
                    assertEquals(SshConnectionMode.PANEL_TERMINAL, req.connectionMode)
                    assertEquals("panel-km", req.probePanelId)
                    assertEquals("node-uuid-1", req.probeServerId)
                    when {
                        cmd.contains("<<'__ANODE_PAYLOAD__'") && cmd.contains("--test-push") -> {
                            // Combined PANEL_TERMINAL test push: run staging portion locally to verify
                            // SHA-256 staging of .test_push_config.json without calling live Telegram API
                            val stageOnly = cmd.substringBefore("\nset +e\n")
                                .lineSequence()
                                .filterNot { it.startsWith("trap ") }
                                .joinToString("\n")
                            val stageOutcome = runLocalSh(stageOnly, fakeHome)
                            assertEquals("Combined test-push stage failed: ${stageOutcome.output}", 0, stageOutcome.exitCode)
                            FakeExecResponse(
                                output = "__ANODE_RESTOCK_TEST_PUSH__|ok=1|detail=OK\n",
                                exitCode = 0,
                            )
                        }
                        cmd.contains("<<'__ANODE_PAYLOAD__'") && cmd.contains("--probe-url") -> {
                            // Combined PANEL_TERMINAL probe-url auto-upgrade: verify EXIT cleanup trap &
                            // per-call unique tmp filename, then run staging + promote locally
                            assertTrue("Expected EXIT cleanup trap before staging", cmd.startsWith("trap 'rm -f "))
                            assertTrue("Expected unique probe tmp filename", cmd.contains(".anode_restockd.py.probe."))
                            assertFalse(
                                "PANEL_TERMINAL probe upgrade must not touch shared .anode_restockd.py.tmp",
                                cmd.contains(".anode_restockd.py.tmp"),
                            )
                            val stageOnly = cmd.substringBefore("\nset +e\n")
                                .lineSequence()
                                .filterNot { it.startsWith("trap ") }
                                .joinToString("\n")
                            val stageOutcome = runLocalSh(stageOnly, fakeHome)
                            assertEquals("Combined probe-url stage failed: ${stageOutcome.output}", 0, stageOutcome.exitCode)
                            val promoteLines = cmd.substringAfter("\nset +e\n")
                                .lineSequence()
                                .takeWhile { !it.contains("--probe-url") }
                                .joinToString("\n")
                            val promoteOutcome = runLocalSh(promoteLines, fakeHome)
                            assertEquals("Combined probe-url promote failed: ${promoteOutcome.output}", 0, promoteOutcome.exitCode)
                            FakeExecResponse(
                                output = "__ANODE_RESTOCK_JSON_BEGIN__\n" +
                                    """{"rawUrl":"https://dmit.io/cart","resolvedOrderUrl":"https://dmit.io/cart","finalUrl":"https://dmit.io/cart","httpStatusCode":200,"panelType":"WHMCS","stockStatus":"IN_STOCK","detectedTitle":"DMIT","detectedPriceHint":"$36.90/年","matchedSignal":"Order Now","usedFlareSolverr":false,"checkedAtEpochMillis":1760000010000}""" +
                                    "\n__ANODE_RESTOCK_JSON_END__\n",
                                exitCode = 0,
                            )
                        }
                        cmd.contains("<<'__ANODE_PAYLOAD__'") && cmd.contains("systemctl enable") -> {
                            // Combined PANEL_TERMINAL deploy: run staging part locally to verify
                            // SHA-256 staging of .anode_restockd.py.tmp + .config.json.tmp, then
                            // return mocked systemd probe result.
                            val stageOnly = cmd.substringBefore("\nset -e\nexport PATH=")
                            val stageOutcome = runLocalSh(stageOnly, fakeHome)
                            assertEquals("Combined deploy stage failed: ${stageOutcome.output}", 0, stageOutcome.exitCode)
                            FakeExecResponse(
                                output = "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.11.6|is_root=1|sudo_np=0|" +
                                    "systemd=1|user_systemd=0|crontab=1|docker=1|docker_ready=1|mem_total=2048|" +
                                    "mem_avail=1500|fs_local=0|script_ver=${RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION}|running=1|keep_alive=SYSTEMD_SYSTEM\n",
                                exitCode = 0,
                            )
                        }
                        cmd.contains("<<'__ANODE_PAYLOAD__'") -> runLocalSh(cmd, fakeHome)
                        cmd.contains("__ANODE_RESTOCK_PULL__|") -> runLocalSh(cmd, fakeHome)
                        cmd.contains("__ANODE_RESTOCK_PREP__|") -> runLocalSh(cmd, fakeHome)
                        cmd.contains("systemctl enable") -> FakeExecResponse(
                            output = "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.11.6|is_root=1|sudo_np=0|" +
                                "systemd=1|user_systemd=0|crontab=1|docker=1|docker_ready=1|mem_total=2048|" +
                                "mem_avail=1500|fs_local=0|script_ver=1|running=1|keep_alive=SYSTEMD_SYSTEM\n",
                            exitCode = 0,
                        )
                        cmd.contains("__ANODE_RESTOCK_PROBE__|") -> FakeExecResponse(
                            output = "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.11.6|is_root=1|sudo_np=0|" +
                                "systemd=1|user_systemd=0|crontab=1|docker=1|docker_ready=1|mem_total=2048|" +
                                "mem_avail=1500|fs_local=0|script_ver=|running=0|keep_alive=NONE\n",
                            exitCode = 0,
                        )
                        cmd.contains("--test-push") -> FakeExecResponse(
                            output = "__ANODE_RESTOCK_TEST_PUSH__|ok=1|detail=OK\n",
                            exitCode = 0,
                        )
                        cmd.contains("--probe-url") -> FakeExecResponse(
                            output = "__ANODE_RESTOCK_JSON_BEGIN__\n" +
                                """{"rawUrl":"https://dmit.io/cart","resolvedOrderUrl":"https://dmit.io/cart","finalUrl":"https://dmit.io/cart","httpStatusCode":200,"panelType":"WHMCS","stockStatus":"IN_STOCK","detectedTitle":"DMIT","detectedPriceHint":"$36.90/年","matchedSignal":"Order Now","usedFlareSolverr":false,"checkedAtEpochMillis":1760000010000}""" +
                                "\n__ANODE_RESTOCK_JSON_END__\n",
                            exitCode = 0,
                        )
                        else -> FakeExecResponse(exitCode = 0)
                    }
                },
            )
            val manager = RemoteRestockSshManager(
                vaultRepository = vault,
                sshTransport = directTransport,
                sftpTransport = null,
                panelTerminalTransport = panelTransport,
                clockMillis = { 1_760_200_000_000L },
            )

            // 1. deployOrUpgradeDaemon -> stages script + config via python3 heredoc
            val deployRes = manager.deployOrUpgradeDaemon("komari-hk", sampleConfig("Komari-HK"))
            assertTrue("deploy failed: ${deployRes.exceptionOrNull()}", deployRes.isSuccess)
            val restockDir = File(fakeHome, RemoteRestockDaemonScriptBuilder.REMOTE_BASE_DIR_REL)
            assertTrue(File(restockDir, ".anode_restockd.py.tmp").isFile)
            val stagedCfg = json.decodeFromString<RemoteDaemonConfigDto>(
                File(restockDir, ".config.json.tmp").readText(StandardCharsets.UTF_8),
            )
            assertEquals("Komari-HK", stagedCfg.serverAlias)
            assertEquals(30, stagedCfg.watches.single().pollIntervalSeconds)

            // 2. pushConfigAndReload -> prep + combined stage & promote (2 WS opens instead of 3!)
            //    Use empty watches so live daemon self-heal doesn't hit external URLs during unit tests.
            val panelCallsBeforePush = panelTransport.executedCommands.size
            val updatedCfg = sampleConfig("Komari-HK-Reloaded").copy(watches = emptyList())
            val pushRes = manager.pushConfigAndReload("komari-hk", updatedCfg)
            assertTrue("pushConfigAndReload failed: ${pushRes.exceptionOrNull()}", pushRes.isSuccess)
            assertEquals(2, panelTransport.executedCommands.size - panelCallsBeforePush)
            val reloadedCfg = json.decodeFromString<RemoteDaemonConfigDto>(
                File(restockDir, RemoteRestockDaemonScriptBuilder.REMOTE_CONFIG_NAME).readText(StandardCharsets.UTF_8),
            )
            assertEquals("Komari-HK-Reloaded", reloadedCfg.serverAlias)
            assertFalse(File(restockDir, ".config.json.tmp").exists())
            // Stop the live daemon spawned by self-heal and wait until it exits completely
            // so its shutdown finally-block cannot clobber state.json written in Step 3.
            File(restockDir, "daemon.pid").takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull()?.let { pid ->
                runCatching {
                    ProcessBuilder("kill", "-TERM", pid.toString()).start().waitFor(5, TimeUnit.SECONDS)
                    var alive = true
                    repeat(30) {
                        val check = ProcessBuilder("kill", "-0", pid.toString()).start()
                        check.waitFor(2, TimeUnit.SECONDS)
                        if (check.exitValue() != 0) {
                            alive = false
                            return@repeat
                        }
                        Thread.sleep(100)
                    }
                    if (alive) {
                        ProcessBuilder("kill", "-KILL", pid.toString()).start().waitFor(5, TimeUnit.SECONDS)
                    }
                }
            }
            // Remove script so Step 5 verifies probeUrlViaRemote auto-upgrade when script is absent
            File(restockDir, RemoteRestockDaemonScriptBuilder.REMOTE_SCRIPT_NAME).delete()

            // 3. pullStateAndEvents -> single round-trip live python3 GZIP+Base64 decode
            val remoteState = RemoteDaemonStateDto(
                scriptVersion = 1,
                daemonPid = 5150L,
                totalChecksCount = 99L,
                watches = mapOf(
                    "w-1" to RemoteWatchRuntimeStateDto(
                        watchId = "w-1",
                        stockStatus = RestockStockStatus.IN_STOCK,
                        alertWaveArmed = false,
                        lastCheckedEpochMillis = 1_760_200_000_000L,
                    ),
                ),
            )
            File(restockDir, RemoteRestockDaemonScriptBuilder.REMOTE_STATE_NAME)
                .writeText(json.encodeToString(remoteState), StandardCharsets.UTF_8)
            val ev1 = RemoteRestockWaveEventDto(
                id = "ev-km-old",
                watchItemId = "w-1",
                watchTitle = "Old",
                resolvedOrderUrl = "https://dmit.io/1",
                panelType = MerchantPanelType.WHMCS,
                detectedAtEpochMillis = 1_000L,
            )
            val ev2 = ev1.copy(id = "ev-km-new", watchTitle = "New", detectedAtEpochMillis = 3_000L)
            File(restockDir, RemoteRestockDaemonScriptBuilder.REMOTE_EVENTS_NAME)
                .writeText("${json.encodeToString(ev1)}\n${json.encodeToString(ev2)}\n", StandardCharsets.UTF_8)

            val pullRes = manager.pullStateAndEvents("komari-hk", afterEpochMillis = 2_000L)
            assertTrue("pullStateAndEvents failed: ${pullRes.exceptionOrNull()}", pullRes.isSuccess)
            val pulled = pullRes.getOrThrow()
            assertEquals(5150L, pulled.state?.daemonPid)
            assertEquals(99L, pulled.state?.totalChecksCount)
            assertEquals(listOf("ev-km-new"), pulled.events.map { it.id })

            // 4. sendRemoteTestPush -> combined dir prep + staging + test push in ONE WebSocket open!
            val panelCallsBeforeTestPush = panelTransport.executedCommands.size
            val testPushRes = manager.sendRemoteTestPush("komari-hk", sampleConfig("Komari-HK"))
            assertTrue("sendRemoteTestPush failed: ${testPushRes.exceptionOrNull()}", testPushRes.isSuccess)
            assertEquals(1, panelTransport.executedCommands.size - panelCallsBeforeTestPush)
            assertTrue(File(restockDir, RemoteRestockDaemonScriptBuilder.REMOTE_TEST_CONFIG_NAME).isFile)

            // 5. probeUrlViaRemote -> auto-upgrades missing/outdated script & routes via panelTerminalTransport
            val probeUrlRes = manager.probeUrlViaRemote("komari-hk", "https://dmit.io/cart")
            assertTrue("probeUrlViaRemote failed: ${probeUrlRes.exceptionOrNull()}", probeUrlRes.isSuccess)
            assertEquals(RestockStockStatus.IN_STOCK, probeUrlRes.getOrThrow().stockStatus)
            val promotedPanelScript = File(restockDir, RemoteRestockDaemonScriptBuilder.REMOTE_SCRIPT_NAME)
            assertTrue(promotedPanelScript.isFile)
            assertTrue(
                promotedPanelScript.readText(StandardCharsets.UTF_8)
                    .contains("SCRIPT_VERSION = ${RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION}"),
            )

            // Verify zero Direct SSH / SFTP usage, TOFU skipped, lastConnected recorded
            assertTrue(directTransport.executedCommands.isEmpty())
            assertTrue(vault.recordedFingerprints.isEmpty())
            assertEquals(1_760_200_000_000L, vault.recordedConnections["komari-hk"])
        } finally {
            val restockDir = File(fakeHome, RemoteRestockDaemonScriptBuilder.REMOTE_BASE_DIR_REL)
            File(restockDir, "daemon.pid").takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull()?.let { pid ->
                runCatching {
                    ProcessBuilder("kill", "-TERM", pid.toString()).start().waitFor(5, TimeUnit.SECONDS)
                }
            }
            fakeHome.deleteRecursively()
        }
    }

    @Test
    fun `panel terminal rejects Nezha v0 passwordless host and fails clearly when transport missing`() = runTest {
        val v0Host = panelTerminalProfile(
            id = "nz-v0",
            alias = "Nezha-V0-Node",
            panelType = "NEZHA_V0",
            probeServerId = "7",
        )
        val v1Host = panelTerminalProfile(
            id = "nz-v1",
            alias = "Nezha-V1-Node",
            panelType = "NEZHA_V1",
            probeServerId = "42",
        )
        assertFalse(v0Host.canRemoteExecute)
        assertTrue(v1Host.canRemoteExecute)
        assertEquals(SshConnectionMode.PANEL_TERMINAL, v1Host.resolvedRemoteExecutionMode)

        val vault = FakeSshVaultRepository(listOf(v0Host, v1Host))
        val directTransport = FakeSshAndSftpTransport()
        val managerWithoutPanel = RemoteRestockSshManager(
            vaultRepository = vault,
            sshTransport = directTransport,
            panelTerminalTransport = null,
        )

        val v0Res = managerWithoutPanel.probeEnvironment("nz-v0")
        assertTrue(v0Res.isFailure)
        assertTrue(v0Res.exceptionOrNull()?.message.orEmpty().contains("不支持免密终端"))
        assertTrue(directTransport.executedCommands.isEmpty())

        val v1Res = managerWithoutPanel.probeEnvironment("nz-v1")
        assertTrue(v1Res.isFailure)
        assertTrue(v1Res.exceptionOrNull()?.message.orEmpty().contains("探针终端"))
        assertTrue(directTransport.executedCommands.isEmpty())
    }

    @Test
    fun `migrateHost transfers state seamlessly between PANEL_TERMINAL and DIRECT_SSH hosts in both directions`() = runTest {
        assumePython3Available()
        val fakePanelHome = Files.createTempDirectory("anode-migrate-panel").toFile()
        try {
            val komariHost = panelTerminalProfile(
                id = "komari-src",
                alias = "Komari-Src",
                panelType = "KOMARI",
            )
            val directHost = sampleProfile(
                id = "direct-dst",
                alias = "Direct-Dst",
                host = "203.0.113.55",
            )
            val nezhaV1Host = panelTerminalProfile(
                id = "nezha-dst",
                alias = "Nezha-V1-Dst",
                panelType = "NEZHA_V1",
                probeServerId = "88",
            )
            val vault = FakeSshVaultRepository(listOf(komariHost, directHost, nezhaV1Host))

            // Seed state.json on the Komari PANEL_TERMINAL source host
            val restockDir = File(fakePanelHome, RemoteRestockDaemonScriptBuilder.REMOTE_BASE_DIR_REL).apply { mkdirs() }
            val panelState = RemoteDaemonStateDto(
                scriptVersion = 1,
                daemonPid = 3333L,
                totalChecksCount = 77L,
                watches = mapOf(
                    "w-1" to RemoteWatchRuntimeStateDto(
                        watchId = "w-1",
                        stockStatus = RestockStockStatus.OUT_OF_STOCK,
                        alertWaveArmed = true,
                        lastCheckedEpochMillis = 5_000L,
                    ),
                ),
            )
            File(restockDir, RemoteRestockDaemonScriptBuilder.REMOTE_STATE_NAME)
                .writeText(json.encodeToString(panelState), StandardCharsets.UTF_8)

            val directSftp = FakeSshSftpClient(
                homeDirectory = "/root",
                readableFiles = mutableMapOf(
                    "/root/.anode/restock/state.json" to json.encodeToString(
                        panelState.copy(daemonPid = 4444L, totalChecksCount = 88L),
                    ),
                ),
            )
            var komariWiped = false
            var directWiped = false

            val directTransport = FakeSshAndSftpTransport(
                sftpClient = directSftp,
                commandHandler = { req, cmd ->
                    assertEquals(SshConnectionMode.DIRECT_SSH, req.connectionMode)
                    when {
                        cmd.contains("rm -rf") -> {
                            directWiped = true
                            FakeExecResponse(exitCode = 0)
                        }
                        cmd.contains("__ANODE_RESTOCK_PULL__|") -> FakeExecResponse(
                            output = "__ANODE_RESTOCK_PULL__|running=1|keep_alive=SYSTEMD_SYSTEM|fs_local=0|script_ver=1\n",
                            exitCode = 0,
                        )
                        cmd.contains("systemctl enable") -> FakeExecResponse(
                            output = "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.12.0|is_root=1|sudo_np=0|" +
                                "systemd=1|user_systemd=0|crontab=1|docker=0|docker_ready=0|mem_total=1024|" +
                                "mem_avail=800|fs_local=0|script_ver=1|running=1|keep_alive=SYSTEMD_SYSTEM\n",
                            exitCode = 0,
                        )
                        cmd.contains("__ANODE_RESTOCK_PROBE__|") -> FakeExecResponse(
                            output = "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.12.0|is_root=1|sudo_np=0|" +
                                "systemd=1|user_systemd=0|crontab=1|docker=0|docker_ready=0|mem_total=1024|" +
                                "mem_avail=800|fs_local=0|script_ver=|running=0|keep_alive=NONE\n",
                            exitCode = 0,
                        )
                        else -> FakeExecResponse(exitCode = 0)
                    }
                },
            )

            val panelTargetHome = Files.createTempDirectory("anode-migrate-nezha-dst").toFile()
            try {
                val panelTransport = FakeSshAndSftpTransport(
                    commandHandler = { req, cmd ->
                        assertEquals(SshConnectionMode.PANEL_TERMINAL, req.connectionMode)
                        when (req.serverId) {
                            "komari-src" -> when {
                                cmd.contains("__ANODE_RESTOCK_PULL__|") -> runLocalSh(cmd, fakePanelHome)
                                cmd.contains("rm -rf") -> {
                                    komariWiped = true
                                    FakeExecResponse(exitCode = 0)
                                }
                                else -> FakeExecResponse(exitCode = 0)
                            }
                            "nezha-dst" -> when {
                                cmd.contains("<<'__ANODE_PAYLOAD__'") && cmd.contains("systemctl enable") -> {
                                    val stageOnly = cmd.substringBefore("\nset -e\nexport PATH=")
                                    val stageOutcome = runLocalSh(stageOnly, panelTargetHome)
                                    assertEquals("Combined nezha migrate stage failed: ${stageOutcome.output}", 0, stageOutcome.exitCode)
                                    FakeExecResponse(
                                        output = "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.11.0|is_root=1|sudo_np=0|" +
                                            "systemd=1|user_systemd=0|crontab=1|docker=0|docker_ready=0|mem_total=1024|" +
                                            "mem_avail=800|fs_local=0|script_ver=${RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION}|running=1|keep_alive=SYSTEMD_SYSTEM\n",
                                        exitCode = 0,
                                    )
                                }
                                cmd.contains("<<'__ANODE_PAYLOAD__'") -> runLocalSh(cmd, panelTargetHome)
                                cmd.contains("__ANODE_RESTOCK_PREP__|") -> runLocalSh(cmd, panelTargetHome)
                                cmd.contains("systemctl enable") -> FakeExecResponse(
                                    output = "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.11.0|is_root=1|sudo_np=0|" +
                                        "systemd=1|user_systemd=0|crontab=1|docker=0|docker_ready=0|mem_total=1024|" +
                                        "mem_avail=800|fs_local=0|script_ver=1|running=1|keep_alive=SYSTEMD_SYSTEM\n",
                                    exitCode = 0,
                                )
                                cmd.contains("__ANODE_RESTOCK_PROBE__|") -> FakeExecResponse(
                                    output = "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.11.0|is_root=1|sudo_np=0|" +
                                        "systemd=1|user_systemd=0|crontab=1|docker=0|docker_ready=0|mem_total=1024|" +
                                        "mem_avail=800|fs_local=0|script_ver=|running=0|keep_alive=NONE\n",
                                    exitCode = 0,
                                )
                                else -> FakeExecResponse(exitCode = 0)
                            }
                            else -> FakeExecResponse(exitCode = 1)
                        }
                    },
                )

                val manager = RemoteRestockSshManager(
                    vaultRepository = vault,
                    sshTransport = directTransport,
                    sftpTransport = directTransport,
                    panelTerminalTransport = panelTransport,
                )

                // Direction 1: PANEL_TERMINAL (Komari) -> DIRECT_SSH
                val res1 = manager.migrateHost(
                    fromServerId = "komari-src",
                    toServerId = "direct-dst",
                    config = sampleConfig("Direct-Dst"),
                )
                assertTrue("PANEL -> DIRECT migrate failed: ${res1.exceptionOrNull()}", res1.isSuccess)
                assertTrue(komariWiped)
                val carriedToDirect = json.decodeFromString<RemoteDaemonStateDto>(
                    directSftp.uploadedFiles.getValue("/root/.anode/restock/.state.json.tmp")
                        .toString(StandardCharsets.UTF_8),
                )
                assertEquals(77L, carriedToDirect.totalChecksCount)
                assertEquals(true, carriedToDirect.watches["w-1"]?.alertWaveArmed)

                // Direction 2: DIRECT_SSH -> PANEL_TERMINAL (Nezha v1)
                val res2 = manager.migrateHost(
                    fromServerId = "direct-dst",
                    toServerId = "nezha-dst",
                    config = sampleConfig("Nezha-V1-Dst"),
                )
                assertTrue("DIRECT -> PANEL migrate failed: ${res2.exceptionOrNull()}", res2.isSuccess)
                assertTrue(directWiped)
                val stagedOnNezha = File(
                    panelTargetHome,
                    "${RemoteRestockDaemonScriptBuilder.REMOTE_BASE_DIR_REL}/.state.json.tmp",
                )
                assertTrue(stagedOnNezha.isFile)
                val carriedToPanel = json.decodeFromString<RemoteDaemonStateDto>(
                    stagedOnNezha.readText(StandardCharsets.UTF_8),
                )
                assertEquals(88L, carriedToPanel.totalChecksCount)
                assertEquals(4444L, carriedToPanel.daemonPid)
            } finally {
                panelTargetHome.deleteRecursively()
            }
        } finally {
            fakePanelHome.deleteRecursively()
        }
    }

    @Test
    fun `appendTailBounded caps output memory while preserving trailing status markers`() {
        val buf = StringBuilder()
        RemoteRestockSshManager.appendTailBounded(buf, "ECHO_NOISE_".repeat(10), maxChars = 64)
        RemoteRestockSshManager.appendTailBounded(buf, "__ANODE_RESTOCK_PROBE__|py_ok=1", maxChars = 64)
        assertEquals(64, buf.length)
        assertTrue(buf.toString().endsWith("__ANODE_RESTOCK_PROBE__|py_ok=1"))

        // Oversized single chunk still keeps only the trailing maxChars
        RemoteRestockSshManager.appendTailBounded(buf, "X".repeat(200) + "TAIL_MARKER", maxChars = 32)
        assertEquals(32, buf.length)
        assertTrue(buf.toString().endsWith("TAIL_MARKER"))
    }

    @Test
    fun `multiplexed DIRECT_SSH opens only 1 session per multi-step deploy, push, pull, and testPush`() = runTest {
        val vault = FakeSshVaultRepository(listOf(sampleProfile()))
        val sftpClient = FakeSshSftpClient(
            homeDirectory = "/root",
            readableFiles = mutableMapOf(
                "/root/.anode/restock/state.json" to json.encodeToString(
                    RemoteDaemonStateDto(scriptVersion = 1, daemonPid = 8080L, totalChecksCount = 12L),
                ),
            ),
        )
        val muxTransport = FakeMultiplexedSshTransport(
            sftpClient = sftpClient,
            hostKeyEvent = HostKeyVerificationResult.FirstUseTrust(
                HostKeyInfo("203.0.113.10", 22, "ssh-ed25519", "SHA256:muxHostKey"),
            ),
            commandHandler = { _, cmd ->
                when {
                    cmd.contains("systemctl enable") -> FakeExecResponse(
                        output = "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.11.8|is_root=1|sudo_np=0|" +
                            "systemd=1|user_systemd=0|crontab=1|docker=1|docker_ready=1|mem_total=2048|" +
                            "mem_avail=1500|fs_local=1|script_ver=${RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION}|running=1|keep_alive=SYSTEMD_SYSTEM\n",
                        exitCode = 0,
                    )
                    cmd.contains("__ANODE_RESTOCK_PROBE__|") -> FakeExecResponse(
                        output = "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.11.8|is_root=1|sudo_np=0|" +
                            "systemd=1|user_systemd=0|crontab=1|docker=1|docker_ready=1|mem_total=2048|" +
                            "mem_avail=1500|fs_local=1|script_ver=0|running=0|keep_alive=NONE\n",
                        exitCode = 0,
                    )
                    cmd.contains("__ANODE_RESTOCK_PREP__|") -> FakeExecResponse(
                        output = "__ANODE_RESTOCK_PREP__|script_ver=${RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION}\n",
                        exitCode = 0,
                    )
                    cmd.contains("__ANODE_RESTOCK_PULL__|") -> FakeExecResponse(
                        output = "__ANODE_RESTOCK_PULL__|running=1|keep_alive=SYSTEMD_SYSTEM|fs_local=1|script_ver=${RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION}\n",
                        exitCode = 0,
                    )
                    cmd.contains("--test-push") -> FakeExecResponse(
                        output = "__ANODE_RESTOCK_TEST_PUSH__|ok=1|detail=OK\n",
                        exitCode = 0,
                    )
                    else -> FakeExecResponse(exitCode = 0)
                }
            },
        )
        val manager = RemoteRestockSshManager(
            vaultRepository = vault,
            sshTransport = muxTransport,
            clockMillis = { 1_760_500_000_000L },
            retryDelayMillis = 0L,
        )

        // 1. deployOrUpgradeDaemon -> 1 multiplexed session (preProbe + prep + SFTP + install)
        val deployRes = manager.deployOrUpgradeDaemon("vps-1", sampleConfig())
        assertTrue("deploy failed: ${deployRes.exceptionOrNull()}", deployRes.isSuccess)
        assertEquals(1, muxTransport.openSessionCount)
        assertEquals(1, muxTransport.closedSessionCount)
        assertEquals(0, muxTransport.legacyExecuteCount)
        assertEquals(3, muxTransport.muxExecCommands.size)
        assertEquals(1, muxTransport.muxSftpCallCount)
        assertEquals("SHA256:muxHostKey", vault.recordedFingerprints["vps-1"])
        assertEquals(1_760_500_000_000L, vault.recordedConnections["vps-1"])

        // 2. sendRemoteTestPush -> 1 multiplexed session (prep + SFTP upload + testPush + NonCancellable SFTP cleanup)
        val testPushRes = manager.sendRemoteTestPush("vps-1", sampleConfig())
        assertTrue("testPush failed: ${testPushRes.exceptionOrNull()}", testPushRes.isSuccess)
        assertEquals(2, muxTransport.openSessionCount)
        assertEquals(2, muxTransport.closedSessionCount)
        assertEquals(0, muxTransport.legacyExecuteCount)
        assertEquals(3, muxTransport.muxSftpCallCount)

        // 3. pushConfigAndReload -> 1 multiplexed session (prep + SFTP + reload)
        val pushRes = manager.pushConfigAndReload("vps-1", sampleConfig())
        assertTrue("pushConfigAndReload failed: ${pushRes.exceptionOrNull()}", pushRes.isSuccess)
        assertEquals(3, muxTransport.openSessionCount)
        assertEquals(3, muxTransport.closedSessionCount)

        // 4. pullStateAndEvents -> 1 multiplexed session (pullStatus + SFTP state/events)
        val pullRes = manager.pullStateAndEvents("vps-1")
        assertTrue("pull failed: ${pullRes.exceptionOrNull()}", pullRes.isSuccess)
        assertEquals(8080L, pullRes.getOrThrow().state?.daemonPid)
        assertEquals(4, muxTransport.openSessionCount)
        assertEquals(4, muxTransport.closedSessionCount)
        assertEquals(0, muxTransport.legacyExecuteCount)
    }

    @Test
    fun `transient SSH handshake failures retry once and succeed while post-connect errors never retry`() = runTest {
        val vault = FakeSshVaultRepository(listOf(sampleProfile()))

        // Case 1: "connection is closed by foreign host" on 1st attempt -> succeeds on 2nd attempt
        var foreignCloseAttempts = 0
        val foreignCloseTransport = FakeMultiplexedSshTransport(
            onOpenSession = {
                foreignCloseAttempts++
                if (foreignCloseAttempts == 1) {
                    throw RuntimeException("connection is closed by foreign host")
                }
            },
            commandHandler = { _, _ ->
                FakeExecResponse(
                    output = "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.11.0|is_root=1|sudo_np=0|" +
                        "systemd=1|user_systemd=0|crontab=1|docker=0|docker_ready=0|mem_total=1024|" +
                        "mem_avail=800|fs_local=0|script_ver=1|running=1|keep_alive=SYSTEMD_SYSTEM\n",
                    exitCode = 0,
                )
            },
        )
        val manager1 = RemoteRestockSshManager(
            vaultRepository = vault,
            sshTransport = foreignCloseTransport,
            retryDelayMillis = 0L,
        )
        val res1 = manager1.probeEnvironment("vps-1")
        assertTrue("Expected retry success on foreign host close: ${res1.exceptionOrNull()}", res1.isSuccess)
        assertEquals(2, foreignCloseAttempts)

        // Case 2: SocketTimeoutException("Read timed out") on 1st attempt -> succeeds on 2nd attempt
        var timeoutAttempts = 0
        val timeoutTransport = FakeMultiplexedSshTransport(
            onOpenSession = {
                timeoutAttempts++
                if (timeoutAttempts == 1) {
                    throw RuntimeException(
                        "Session.connect: java.net.SocketTimeoutException: Read timed out",
                        SocketTimeoutException("Read timed out"),
                    )
                }
            },
            commandHandler = { _, _ ->
                FakeExecResponse(
                    output = "__ANODE_RESTOCK_TEST_PUSH__|ok=1|detail=OK\n",
                    exitCode = 0,
                )
            },
        )
        val manager2 = RemoteRestockSshManager(
            vaultRepository = vault,
            sshTransport = timeoutTransport,
            retryDelayMillis = 0L,
        )
        val res2 = manager2.sendRemoteTestPush("vps-1", sampleConfig())
        assertTrue("Expected retry success on Read timed out: ${res2.exceptionOrNull()}", res2.isSuccess)
        assertEquals(2, timeoutAttempts)

        // Case 3: Non-zero command exit after connected must NEVER retry
        var postConnectAttempts = 0
        val nonZeroTransport = FakeMultiplexedSshTransport(
            onOpenSession = { postConnectAttempts++ },
            commandHandler = { _, _ ->
                FakeExecResponse(output = "command failed", exitCode = 1)
            },
        )
        val manager3 = RemoteRestockSshManager(
            vaultRepository = vault,
            sshTransport = nonZeroTransport,
            retryDelayMillis = 0L,
        )
        val res3 = manager3.probeEnvironment("vps-1")
        assertTrue(res3.isFailure)
        assertEquals(1, postConnectAttempts)
    }

    @Test
    fun `dual-capable host automatically falls back from blocked DIRECT_SSH to PANEL_TERMINAL`() = runTest {
        val dualHost = SshServerProfile(
            id = "dual-neburst",
            alias = "neburst",
            host = "203.0.113.88",
            port = 22,
            username = "root",
            authMethod = SshAuthMethod.PASSWORD,
            encryptedSecret = "enc-pass",
            probePanelId = "panel-nz1",
            probePanelName = "NezhaV1",
            probePanelType = "NEZHA_V1",
            probeServerId = "15",
            connectionMode = SshConnectionMode.DIRECT_SSH,
        )
        assertTrue(dualHost.canDirectSsh)
        assertTrue(dualHost.supportsPanelTerminalProtocol)

        val vault = FakeSshVaultRepository(listOf(dualHost))
        var directAttempts = 0
        val blockedDirectTransport = FakeMultiplexedSshTransport(
            onOpenSession = {
                directAttempts++
                throw RuntimeException(
                    "Session.connect: java.net.SocketTimeoutException: Read timed out",
                    SocketTimeoutException("Read timed out"),
                )
            },
        )
        val panelTransport = FakeSshAndSftpTransport(
            commandHandler = { req, cmd ->
                assertEquals(SshConnectionMode.PANEL_TERMINAL, req.connectionMode)
                when {
                    cmd.contains("__ANODE_RESTOCK_PROBE__|") -> FakeExecResponse(
                        output = "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.12.2|is_root=1|sudo_np=0|" +
                            "systemd=1|user_systemd=0|crontab=1|docker=1|docker_ready=1|mem_total=2048|" +
                            "mem_avail=1600|fs_local=0|script_ver=1|running=1|keep_alive=SYSTEMD_SYSTEM\n",
                        exitCode = 0,
                    )
                    cmd.contains("--test-push") -> FakeExecResponse(
                        output = "__ANODE_RESTOCK_TEST_PUSH__|ok=1|detail=Panel Fallback OK\n",
                        exitCode = 0,
                    )
                    else -> FakeExecResponse(exitCode = 0)
                }
            },
        )
        val manager = RemoteRestockSshManager(
            vaultRepository = vault,
            sshTransport = blockedDirectTransport,
            panelTerminalTransport = panelTransport,
            retryDelayMillis = 0L,
        )

        // 1. probeEnvironment fails DIRECT_SSH (1 initial + 1 retry) then succeeds via PANEL_TERMINAL!
        val probeRes = manager.probeEnvironment("dual-neburst")
        assertTrue("Expected panel fallback probe success: ${probeRes.exceptionOrNull()}", probeRes.isSuccess)
        assertEquals("3.12.2", probeRes.getOrThrow().pythonVersion)
        assertEquals(2, directAttempts)
        assertEquals(1, panelTransport.executedCommands.size)

        // 2. sendRemoteTestPush also falls back to PANEL_TERMINAL and completes in 1 WS open!
        val testPushRes = manager.sendRemoteTestPush("dual-neburst", sampleConfig("neburst"))
        assertTrue("Expected panel fallback testPush success: ${testPushRes.exceptionOrNull()}", testPushRes.isSuccess)
        assertEquals(4, directAttempts)
        assertEquals(2, panelTransport.executedCommands.size)
    }

    @Test
    fun `friendly Chinese diagnostics format exhausted handshake errors and never retry or fallback Auth fail or HostKeyMismatch`() = runTest {
        val directOnlyHost = sampleProfile(id = "direct-only", alias = "DirectOnly")
        val dualHost = SshServerProfile(
            id = "dual-1",
            alias = "DualHost",
            host = "203.0.113.90",
            port = 22,
            username = "root",
            authMethod = SshAuthMethod.PASSWORD,
            encryptedSecret = "enc-pass",
            probePanelId = "panel-km",
            probePanelName = "Komari",
            probePanelType = "KOMARI",
            probeServerId = "node-9",
            connectionMode = SshConnectionMode.DIRECT_SSH,
        )
        val vault = FakeSshVaultRepository(listOf(directOnlyHost, dualHost))

        // 1. Exhausted "connection is closed by foreign host" -> friendly Chinese message + raw tail
        var foreignAttempts = 0
        val foreignMgr = RemoteRestockSshManager(
            vaultRepository = vault,
            sshTransport = FakeMultiplexedSshTransport(
                onOpenSession = {
                    foreignAttempts++
                    throw RuntimeException("connection is closed by foreign host")
                },
            ),
            retryDelayMillis = 0L,
        )
        val foreignRes = foreignMgr.probeEnvironment("direct-only")
        assertTrue(foreignRes.isFailure)
        assertEquals(2, foreignAttempts)
        val foreignMsg = foreignRes.exceptionOrNull()?.message.orEmpty()
        assertTrue("Unexpected foreignMsg: $foreignMsg", foreignMsg.contains("SSH 握手被远端中断"))
        assertTrue("Expected VPN/panel hint: $foreignMsg", foreignMsg.contains("探针终端"))
        assertTrue("Expected raw tail: $foreignMsg", foreignMsg.contains("connection is closed by foreign host"))

        // 2. Exhausted SocketTimeoutException("Read timed out") -> friendly Chinese message + raw tail
        var timeoutAttempts = 0
        val timeoutMgr = RemoteRestockSshManager(
            vaultRepository = vault,
            sshTransport = FakeMultiplexedSshTransport(
                onOpenSession = {
                    timeoutAttempts++
                    throw RuntimeException(
                        "Session.connect: java.net.SocketTimeoutException: Read timed out",
                        SocketTimeoutException("Read timed out"),
                    )
                },
            ),
            retryDelayMillis = 0L,
        )
        val timeoutRes = timeoutMgr.probeEnvironment("direct-only")
        assertTrue(timeoutRes.isFailure)
        assertEquals(2, timeoutAttempts)
        val timeoutMsg = timeoutRes.exceptionOrNull()?.message.orEmpty()
        assertTrue("Unexpected timeoutMsg: $timeoutMsg", timeoutMsg.contains("SSH 连接握手超时"))
        assertTrue("Expected raw tail: $timeoutMsg", timeoutMsg.contains("Read timed out"))

        // 3. Connection refused -> no retry, friendly Chinese message
        var refusedAttempts = 0
        val refusedMgr = RemoteRestockSshManager(
            vaultRepository = vault,
            sshTransport = FakeMultiplexedSshTransport(
                onOpenSession = {
                    refusedAttempts++
                    throw ConnectException("Connection refused")
                },
            ),
            retryDelayMillis = 0L,
        )
        val refusedRes = refusedMgr.probeEnvironment("direct-only")
        assertTrue(refusedRes.isFailure)
        assertEquals(1, refusedAttempts)
        assertTrue(refusedRes.exceptionOrNull()?.message.orEmpty().contains("SSH 连接被拒绝"))

        // 4. Auth fail on dual-capable host -> NEVER retried, NEVER fallen back to PANEL_TERMINAL!
        var authAttempts = 0
        val panelSpy = FakeSshAndSftpTransport()
        val authMgr = RemoteRestockSshManager(
            vaultRepository = vault,
            sshTransport = FakeMultiplexedSshTransport(
                onOpenSession = {
                    authAttempts++
                    throw RuntimeException("Auth fail for methods 'password,keyboard-interactive'")
                },
            ),
            panelTerminalTransport = panelSpy,
            retryDelayMillis = 0L,
        )
        val authRes = authMgr.probeEnvironment("dual-1")
        assertTrue(authRes.isFailure)
        assertEquals(1, authAttempts)
        assertTrue("Auth fail must NEVER fall back to PANEL_TERMINAL", panelSpy.executedCommands.isEmpty())
        assertTrue(authRes.exceptionOrNull()?.message.orEmpty().contains("SSH 登录认证失败"))

        // 5. SshHostKeyMismatchException on dual-capable host -> NEVER retried, NEVER fallen back, exact type preserved!
        var mismatchAttempts = 0
        val mismatchMgr = RemoteRestockSshManager(
            vaultRepository = vault,
            sshTransport = FakeMultiplexedSshTransport(
                onOpenSession = {
                    mismatchAttempts++
                    throw SshHostKeyMismatchException(
                        expectedFingerprint = "SHA256:oldKey",
                        actualHostKey = HostKeyInfo("203.0.113.90", 22, "ssh-ed25519", "SHA256:newKey"),
                        serverId = "dual-1",
                        serverAlias = "DualHost",
                    )
                },
            ),
            panelTerminalTransport = panelSpy,
            retryDelayMillis = 0L,
        )
        val mismatchRes = mismatchMgr.probeEnvironment("dual-1")
        assertTrue(mismatchRes.isFailure)
        assertEquals(1, mismatchAttempts)
        assertTrue("Host key mismatch must NEVER fall back to PANEL_TERMINAL", panelSpy.executedCommands.isEmpty())
        assertTrue(mismatchRes.exceptionOrNull() is SshHostKeyMismatchException)
    }

    @Test
    fun `multiplexed exec fails instead of defaulting to exitCode 0 when channel ends without Completed event`() = runTest {
        val vault = FakeSshVaultRepository(listOf(sampleProfile()))
        val abruptEofTransport = object : SshTransport, SshMultiplexedSessionTransport {
            override fun execute(request: SshConnectionRequest, command: String): Flow<SshStreamEvent> = flow {}

            override suspend fun openMultiplexedSession(
                request: SshConnectionRequest,
                onHostKeyObserved: (HostKeyVerificationResult, String?) -> Unit,
            ): SshMultiplexedSession = object : SshMultiplexedSession {
                override fun executeCommand(command: String): Flow<SshStreamEvent> = flow {
                    emit(SshStreamEvent.Connected)
                    emit(SshStreamEvent.OutputChunk("partial output before drop\n"))
                    // Intentionally omit SshStreamEvent.Completed to simulate mid-stream channel disconnect
                }

                override suspend fun <T> withSftpClient(block: suspend (SshSftpClient) -> T): T =
                    error("unused")

                override fun close() = Unit
            }
        }
        val manager = RemoteRestockSshManager(
            vaultRepository = vault,
            sshTransport = abruptEofTransport,
            retryDelayMillis = 0L,
        )

        val res = manager.uninstallAndWipe("vps-1")
        assertTrue("Expected failure when Completed exit event is missing", res.isFailure)
        assertTrue(
            "Expected missing exit status diagnostic, got: ${res.exceptionOrNull()?.message}",
            res.exceptionOrNull()?.message.orEmpty().contains("未收到退出状态"),
        )
    }

    @Test
    fun `legacy exec fails instead of fabricating exitCode 0 when Completed event is missing`() = runTest {
        val vault = FakeSshVaultRepository(listOf(sampleProfile()))
        val abruptLegacyTransport = object : SshTransport {
            override fun execute(request: SshConnectionRequest, command: String): Flow<SshStreamEvent> = flow {
                emit(SshStreamEvent.Connected)
                emit(SshStreamEvent.OutputChunk("partial output before drop\n"))
                // Deliberately omit SshStreamEvent.Completed
            }
        }
        val manager = RemoteRestockSshManager(
            vaultRepository = vault,
            sshTransport = abruptLegacyTransport,
            sftpTransport = null,
            retryDelayMillis = 0L,
        )

        val res = manager.uninstallAndWipe("vps-1")
        assertTrue("Expected failure on missing legacy Completed event", res.isFailure)
        assertTrue(res.exceptionOrNull()?.message.orEmpty().contains("未收到退出状态"))
    }

    @Test
    fun `deployOrUpgradeDaemon fails when post-install probe reports daemon not running`() = runTest {
        val vault = FakeSshVaultRepository(listOf(sampleProfile()))
        val sftpClient = FakeSshSftpClient(homeDirectory = "/root")
        val transport = FakeSshAndSftpTransport(
            sftpClient = sftpClient,
            commandHandler = { _, cmd ->
                when {
                    cmd.contains("systemctl enable") -> FakeExecResponse(
                        output = "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.11.8|is_root=1|sudo_np=0|" +
                            "systemd=1|user_systemd=0|crontab=1|docker=0|docker_ready=0|mem_total=1024|" +
                            "mem_avail=800|fs_local=0|script_ver=${RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION}|running=0|keep_alive=SYSTEMD_SYSTEM\n",
                        exitCode = 0,
                    )
                    cmd.contains("__ANODE_RESTOCK_PROBE__|") -> FakeExecResponse(
                        output = "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.11.8|is_root=1|sudo_np=0|" +
                            "systemd=1|user_systemd=0|crontab=1|docker=0|docker_ready=0|mem_total=1024|" +
                            "mem_avail=800|fs_local=0|script_ver=|running=0|keep_alive=NONE\n",
                        exitCode = 0,
                    )
                    else -> FakeExecResponse(exitCode = 0)
                }
            },
        )
        val manager = RemoteRestockSshManager(vault, transport)

        val res = manager.deployOrUpgradeDaemon("vps-1", sampleConfig())
        assertTrue("Expected deploy failure when daemon is not running", res.isFailure)
        assertTrue(res.exceptionOrNull()?.message.orEmpty().contains("未能保持运行"))
    }

    @Test
    fun `pushConfigAndReload self-heals missing script when prepare reports empty script_ver`() = runTest {
        val vault = FakeSshVaultRepository(listOf(sampleProfile()))
        val sftpClient = FakeSshSftpClient(homeDirectory = "/root")
        val transport = FakeSshAndSftpTransport(
            sftpClient = sftpClient,
            commandHandler = { _, cmd ->
                if (cmd.contains("__ANODE_RESTOCK_PREP__|")) {
                    FakeExecResponse(output = "__ANODE_RESTOCK_PREP__|script_ver=\n", exitCode = 0)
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
    }

    @Test
    fun `sendRemoteTestPush fails on missing marker redacts secrets skips redundant script upload and cleans up on error`() = runTest {
        val vault = FakeSshVaultRepository(listOf(sampleProfile()))
        val sftpClient = FakeSshSftpClient(homeDirectory = "/root")
        var returnMissingMarker = true
        val transport = FakeSshAndSftpTransport(
            sftpClient = sftpClient,
            commandHandler = { _, cmd ->
                when {
                    cmd.contains("__ANODE_RESTOCK_PREP__|") -> FakeExecResponse(
                        output = "__ANODE_RESTOCK_PREP__|script_ver=${RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION}\n",
                        exitCode = 0,
                    )
                    cmd.contains("--test-push") -> if (returnMissingMarker) {
                        FakeExecResponse(output = "shell closed early without marker", exitCode = 0)
                    } else {
                        FakeExecResponse(
                            output = "__ANODE_RESTOCK_TEST_PUSH__|ok=0|detail=Telegram failed https://api.telegram.org/bot123456:SECRET_PUSH_TOKEN/sendMessage\n",
                            exitCode = 1,
                        )
                    }
                    else -> FakeExecResponse(exitCode = 0)
                }
            },
        )
        val manager = RemoteRestockSshManager(vault, transport)
        val cfg = sampleConfig().copy(
            pushChannels = RemotePushChannelsDto(
                telegram = RemoteTelegramPushDto(
                    enabled = true,
                    botToken = "123456:SECRET_PUSH_TOKEN",
                    chatId = "42",
                ),
            ),
        )

        // 1. Missing marker with exitCode == 0 MUST fail (and skip redundant script upload since version matched)
        val missingRes = manager.sendRemoteTestPush("vps-1", cfg)
        assertTrue(missingRes.isFailure)
        assertEquals(setOf("/root/.anode/restock/.test_push_config.json"), sftpClient.uploadedFiles.keys)
        assertTrue(sftpClient.deletedFiles.contains("/root/.anode/restock/.test_push_config.json"))

        // 2. Error detail containing bot token MUST be redacted AND cleanup must still run
        returnMissingMarker = false
        sftpClient.deletedFiles.clear()
        val failedRes = manager.sendRemoteTestPush("vps-1", cfg)
        assertTrue(failedRes.isFailure)
        val errMsg = failedRes.exceptionOrNull()?.message.orEmpty()
        assertFalse("Secret token leaked in test-push error: $errMsg", errMsg.contains("SECRET_PUSH_TOKEN"))
        assertTrue("Expected [REDACTED] in error: $errMsg", errMsg.contains("[REDACTED]"))
        assertTrue(sftpClient.deletedFiles.contains("/root/.anode/restock/.test_push_config.json"))
    }

    @Test
    fun `migrateHost surfaces non-fatal warningSummary when old host wipe fails`() = runTest {
        val oldVps = sampleProfile(id = "vps-old", alias = "Old-VPS", host = "203.0.113.1")
        val newVps = sampleProfile(id = "vps-new", alias = "New-VPS", host = "203.0.113.2")
        val vault = FakeSshVaultRepository(listOf(oldVps, newVps))
        val transport = FakeSshAndSftpTransport(
            commandHandler = { req, cmd ->
                when (req.serverId) {
                    "vps-old" -> when {
                        cmd.contains("rm -rf") -> FakeExecResponse(output = "old host unreachable", exitCode = 1)
                        cmd.contains("__ANODE_RESTOCK_PULL__|") -> FakeExecResponse(
                            output = "__ANODE_RESTOCK_PULL__|running=1|keep_alive=SYSTEMD_SYSTEM|fs_local=0|script_ver=4\n",
                            exitCode = 0,
                        )
                        else -> FakeExecResponse(exitCode = 0)
                    }
                    "vps-new" -> when {
                        cmd.contains("systemctl enable") -> FakeExecResponse(
                            output = "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.12.0|is_root=1|sudo_np=0|" +
                                "systemd=1|user_systemd=0|crontab=1|docker=0|docker_ready=0|mem_total=1024|" +
                                "mem_avail=800|fs_local=0|script_ver=${RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION}|running=1|keep_alive=SYSTEMD_SYSTEM\n",
                            exitCode = 0,
                        )
                        cmd.contains("__ANODE_RESTOCK_PROBE__|") -> FakeExecResponse(
                            output = "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.12.0|is_root=1|sudo_np=0|" +
                                "systemd=1|user_systemd=0|crontab=1|docker=0|docker_ready=0|mem_total=1024|" +
                                "mem_avail=800|fs_local=0|script_ver=|running=0|keep_alive=NONE\n",
                            exitCode = 0,
                        )
                        else -> FakeExecResponse(exitCode = 0)
                    }
                    else -> FakeExecResponse(exitCode = 1)
                }
            },
        )
        val manager = RemoteRestockSshManager(vault, transport)

        val migrated = manager.migrateHost("vps-old", "vps-new", sampleConfig("New-VPS"))
        assertTrue(migrated.isSuccess)
        val probe = migrated.getOrThrow()
        assertTrue(probe.isDaemonRunning)
        assertTrue(probe.warningSummary.orEmpty().contains("旧主机清理失败"))
    }

    @Test
    fun `withRemoteSession serializes concurrent calls targeting the same serverId`() = runTest {
        val vault = FakeSshVaultRepository(listOf(sampleProfile()))
        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val slowTransport = object : SshTransport {
            override fun execute(request: SshConnectionRequest, command: String): Flow<SshStreamEvent> = flow {
                val cur = inFlight.incrementAndGet()
                maxConcurrent.accumulateAndGet(cur, Math::max)
                try {
                    emit(SshStreamEvent.Connected)
                    delay(50L)
                    emit(
                        SshStreamEvent.OutputChunk(
                            "__ANODE_RESTOCK_PROBE__|py_ok=1|py_ver=3.11.0|is_root=1|sudo_np=0|" +
                                "systemd=1|user_systemd=0|crontab=1|docker=0|docker_ready=0|mem_total=1024|" +
                                "mem_avail=800|fs_local=0|script_ver=4|running=1|keep_alive=SYSTEMD_SYSTEM\n",
                        ),
                    )
                    emit(SshStreamEvent.Completed(0))
                } finally {
                    inFlight.decrementAndGet()
                }
            }
        }
        val manager = RemoteRestockSshManager(vault, slowTransport, sftpTransport = null, retryDelayMillis = 0L)

        val jobs = (1..3).map {
            async { manager.probeEnvironment("vps-1") }
        }
        val results = jobs.map { it.await() }
        assertTrue(results.all { it.isSuccess })
        assertEquals("Concurrent operations on same serverId must serialize", 1, maxConcurrent.get())
    }

    // ── Test Doubles ────────────────────────────────────────────────────────────────────────

    private data class FakeExecResponse(
        val output: String = "",
        val exitCode: Int = 0,
    )

    private class FakeSshVaultRepository(
        initialServers: List<SshServerProfile>,
        private val failOnDecrypt: Boolean = false,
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

        override suspend fun decryptCredentials(profile: SshServerProfile): DecryptedSshCredentials {
            if (failOnDecrypt) {
                throw IllegalStateException("decryptCredentials must not be called for PANEL_TERMINAL host ${profile.id}")
            }
            return DecryptedSshCredentials(secret = "decrypted-secret", passphrase = null)
        }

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
        val deletedFiles = mutableListOf<String>()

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
        override suspend fun delete(remotePath: String, isDirectory: Boolean) {
            deletedFiles += remotePath
        }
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

    private class FakeMultiplexedSshTransport(
        private val sftpClient: FakeSshSftpClient = FakeSshSftpClient(),
        private val hostKeyEvent: HostKeyVerificationResult? = null,
        private val onOpenSession: (SshConnectionRequest) -> Unit = {},
        private val commandHandler: (SshConnectionRequest, String) -> FakeExecResponse = { _, _ -> FakeExecResponse() },
    ) : SshTransport, SshMultiplexedSessionTransport {
        var openSessionCount: Int = 0
        var closedSessionCount: Int = 0
        var legacyExecuteCount: Int = 0
        var muxSftpCallCount: Int = 0
        val muxExecCommands = mutableListOf<Pair<SshConnectionRequest, String>>()

        override fun execute(request: SshConnectionRequest, command: String): Flow<SshStreamEvent> = flow {
            legacyExecuteCount++
            emit(SshStreamEvent.Completed(0))
        }

        override suspend fun openMultiplexedSession(
            request: SshConnectionRequest,
            onHostKeyObserved: (HostKeyVerificationResult, String?) -> Unit,
        ): SshMultiplexedSession {
            openSessionCount++
            onOpenSession(request)
            if (hostKeyEvent != null) {
                onHostKeyObserved(hostKeyEvent, request.serverId)
            }
            return object : SshMultiplexedSession {
                private var closed = false

                override fun executeCommand(command: String): Flow<SshStreamEvent> = flow {
                    check(!closed) { "Multiplexed session already closed" }
                    muxExecCommands += request to command
                    emit(SshStreamEvent.Connected)
                    val response = commandHandler(request, command)
                    if (response.output.isNotEmpty()) {
                        emit(SshStreamEvent.OutputChunk(response.output))
                    }
                    emit(SshStreamEvent.Completed(response.exitCode))
                }

                override suspend fun <T> withSftpClient(block: suspend (SshSftpClient) -> T): T {
                    check(!closed) { "Multiplexed session already closed" }
                    muxSftpCallCount++
                    return block(sftpClient)
                }

                override fun close() {
                    if (!closed) {
                        closed = true
                        closedSessionCount++
                    }
                }
            }
        }
    }
}
