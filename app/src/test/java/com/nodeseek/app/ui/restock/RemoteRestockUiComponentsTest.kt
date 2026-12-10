package com.nodeseek.app.ui.restock

import com.nodeseek.app.domain.restock.RestockStockStatus
import com.nodeseek.app.domain.restock.RestockWatchItem
import com.nodeseek.app.domain.ssh.SshAuthMethod
import com.nodeseek.app.domain.ssh.SshConnectionMode
import com.nodeseek.app.domain.ssh.SshServerProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteRestockUiComponentsTest {

    private fun directSshServer(
        id: String = "vps-tokyo-1",
        alias: String = "东京特惠鸡",
        host: String = "203.0.113.10",
    ): SshServerProfile = SshServerProfile(
        id = id,
        alias = alias,
        host = host,
        port = 22,
        username = "root",
        authMethod = SshAuthMethod.PRIVATE_KEY,
        encryptedSecret = "enc:private-key-blob",
    )

    private fun probeOnlyServer(
        id: String = "probe-node-1",
        alias: String = "探针同步节点",
        probePanelType: String = "NEZHA_V0",
        host: String = "198.51.100.22",
        encryptedSecret: String = "",
        connectionMode: SshConnectionMode = SshConnectionMode.DIRECT_SSH,
    ): SshServerProfile = SshServerProfile(
        id = id,
        alias = alias,
        host = host,
        encryptedSecret = encryptedSecret,
        probePanelId = "panel-1",
        probePanelName = if (probePanelType == "KOMARI") "MyKomari" else "MyNezha",
        probePanelType = probePanelType,
        probeServerId = "42",
        connectionMode = connectionMode,
    )

    private fun healthyProbe(
        totalMemoryMb: Int = 2048,
        availableMemoryMb: Int = 1400,
        dockerAvailable: Boolean = true,
        loopbackFlareSolverrRunning: Boolean = true,
        systemdAvailable: Boolean = true,
        cronAvailable: Boolean = true,
    ): RemoteEnvProbeUiModel = RemoteEnvProbeUiModel(
        python3Available = true,
        python3Version = "Python 3.11.6",
        keepAliveMethod = if (systemdAvailable) "systemd" else if (cronAvailable) "cron" else "",
        systemdAvailable = systemdAvailable,
        cronAvailable = cronAvailable,
        totalMemoryMb = totalMemoryMb,
        availableMemoryMb = availableMemoryMb,
        dockerAvailable = dockerAvailable,
        dockerVersion = if (dockerAvailable) "26.1.0" else "",
        loopbackFlareSolverrRunning = loopbackFlareSolverrRunning,
        probedAtEpochMillis = 1_700_000_000_000L,
    )

    private fun validBaseWizardState(
        server: SshServerProfile = directSshServer(),
        probe: RemoteEnvProbeUiModel? = healthyProbe(),
    ): RemoteRestockWizardUiState = RemoteRestockWizardUiState(
        availableServers = listOf(server),
        selectedServerId = server.id,
        envProbe = probe,
        hasGlobalTelegram = true,
        hasCredentialUploadConsent = true,
        flareSolverrMode = RemoteFlareSolverrMode.LOOPBACK_LOCAL,
    )

    // ── RestockIntervalChips tests ──────────────────────────────────────────────

    @Test
    fun formatRestockIntervalCompact_formatsSecondsMinutesAndMixedDurations() {
        assertEquals("30s", formatRestockIntervalCompact(30))
        assertEquals("45s", formatRestockIntervalCompact(45))
        assertEquals("1m", formatRestockIntervalCompact(60))
        assertEquals("1m30s", formatRestockIntervalCompact(90))
        assertEquals("2m", formatRestockIntervalCompact(120))
        assertEquals("5m", formatRestockIntervalCompact(300))
        assertEquals("15m", formatRestockIntervalCompact(900))
        assertEquals("30m", formatRestockIntervalCompact(1800))
        assertEquals("60m", formatRestockIntervalCompact(3600))
        assertEquals("1s", formatRestockIntervalCompact(0))
        assertEquals("1s", formatRestockIntervalCompact(-15))
    }

    @Test
    fun formatRestockIntervalChinese_formatsReadableChineseCadence() {
        assertEquals("每 30 秒", formatRestockIntervalChinese(30))
        assertEquals("每 1 分钟", formatRestockIntervalChinese(60))
        assertEquals("每 1 分 30 秒", formatRestockIntervalChinese(90))
        assertEquals("每 2 分钟", formatRestockIntervalChinese(120))
        assertEquals("每 15 分钟", formatRestockIntervalChinese(900))
        assertEquals("每 60 分钟", formatRestockIntervalChinese(3600))
        assertEquals("每 1 秒", formatRestockIntervalChinese(0))
    }

    @Test
    fun availableIntervalOptionsSeconds_unlocks30sOnlyWhenCloudHosted() {
        val cloudOptions = availableIntervalOptionsSeconds(isCloudHosted = true)
        val localOptions = availableIntervalOptionsSeconds(isCloudHosted = false)

        assertEquals(listOf(30, 60, 120, 300, 600, 900, 1800, 3600), cloudOptions)
        assertEquals(listOf(60, 120, 300, 600, 900, 1800, 3600), localOptions)
        assertTrue(30 in cloudOptions)
        assertFalse(30 in localOptions)
    }

    // ── validateRemoteDeployReadiness tests ─────────────────────────────────────

    @Test
    fun validateRemoteDeployReadiness_blocksWhenSshHostIsMissing() {
        val state = validBaseWizardState().copy(
            selectedServerId = null,
        )

        val result = validateRemoteDeployReadiness(state)

        assertFalse(result.isReady)
        assertTrue(RemoteDeployBlockingIssue.MISSING_SSH_HOST in result.blockingIssues)
    }

    @Test
    fun validateRemoteDeployReadiness_blocksNezhaV0AndCredentialLessHosts() {
        val nezhaV0Only = probeOnlyServer(probePanelType = "NEZHA_V0")
        assertFalse(nezhaV0Only.canRemoteExecute)
        val v0Result = validateRemoteDeployReadiness(validBaseWizardState(server = nezhaV0Only))
        assertFalse(v0Result.isReady)
        assertTrue(RemoteDeployBlockingIssue.SELECTED_HOST_MISSING_CREDENTIALS in v0Result.blockingIssues)

        val plainNoSecret = SshServerProfile(
            id = "plain-incomplete",
            alias = "无密码主机",
            host = "203.0.113.99",
            encryptedSecret = "",
        )
        assertFalse(plainNoSecret.canRemoteExecute)
        val plainResult = validateRemoteDeployReadiness(validBaseWizardState(server = plainNoSecret))
        assertFalse(plainResult.isReady)
        assertTrue(RemoteDeployBlockingIssue.SELECTED_HOST_MISSING_CREDENTIALS in plainResult.blockingIssues)
    }

    @Test
    fun validateRemoteDeployReadiness_allowsPasswordlessKomariAndNezhaV1ProbeHostsAndResolvesMode() {
        val komariPasswordless = probeOnlyServer(
            id = "km-1",
            alias = "Komari 免密节点",
            probePanelType = "KOMARI",
            host = "",
            encryptedSecret = "",
            connectionMode = SshConnectionMode.DIRECT_SSH,
        )
        assertFalse(komariPasswordless.canDirectSsh)
        assertTrue(komariPasswordless.canRemoteExecute)
        assertEquals(SshConnectionMode.PANEL_TERMINAL, komariPasswordless.resolvedRemoteExecutionMode)
        val komariResult = validateRemoteDeployReadiness(validBaseWizardState(server = komariPasswordless))
        assertTrue(komariResult.isReady)
        assertTrue(komariResult.blockingIssues.isEmpty())

        val nezhaV1Passwordless = probeOnlyServer(
            id = "nz1-1",
            alias = "哪吒 v1 免密节点",
            probePanelType = "NEZHA_V1",
            host = "198.51.100.22",
            encryptedSecret = "",
            connectionMode = SshConnectionMode.DIRECT_SSH,
        )
        assertFalse(nezhaV1Passwordless.canDirectSsh)
        assertTrue(nezhaV1Passwordless.canRemoteExecute)
        assertEquals(SshConnectionMode.PANEL_TERMINAL, nezhaV1Passwordless.resolvedRemoteExecutionMode)
        val nezhaV1Result = validateRemoteDeployReadiness(validBaseWizardState(server = nezhaV1Passwordless))
        assertTrue(nezhaV1Result.isReady)
        assertTrue(nezhaV1Result.blockingIssues.isEmpty())

        // Dual-capable host respects explicit PANEL_TERMINAL vs DIRECT_SSH preference
        val dualDirectPreferred = probeOnlyServer(
            probePanelType = "KOMARI",
            encryptedSecret = "enc-pass",
            connectionMode = SshConnectionMode.DIRECT_SSH,
        )
        assertEquals(SshConnectionMode.DIRECT_SSH, dualDirectPreferred.resolvedRemoteExecutionMode)

        val dualPanelPreferred = dualDirectPreferred.copy(connectionMode = SshConnectionMode.PANEL_TERMINAL)
        assertEquals(SshConnectionMode.PANEL_TERMINAL, dualPanelPreferred.resolvedRemoteExecutionMode)
    }

    @Test
    fun validateRemoteDeployReadiness_blocksWhenNoGlobalAndNoOverridePushChannel() {
        val state = validBaseWizardState().copy(
            hasGlobalTelegram = false,
            hasGlobalBark = false,
            hasGlobalWebhook = false,
            useIsolatedPushOverride = false,
        )

        val result = validateRemoteDeployReadiness(state)

        assertFalse(result.isReady)
        assertTrue(RemoteDeployBlockingIssue.MISSING_PUSH_CHANNEL in result.blockingIssues)
    }

    @Test
    fun validateRemoteDeployReadiness_blocksWhenOverrideEnabledWithoutAnyChannel() {
        val state = validBaseWizardState().copy(
            hasGlobalTelegram = true,
            useIsolatedPushOverride = true,
            isolatedPushDraft = RemotePushOverrideDraft(),
        )

        val result = validateRemoteDeployReadiness(state)

        assertFalse(result.isReady)
        assertTrue(RemoteDeployBlockingIssue.MISSING_PUSH_CHANNEL in result.blockingIssues)
    }

    @Test
    fun validateRemoteDeployReadiness_blocksWhenOverrideChannelsAreIncomplete() {
        val badTelegram = validBaseWizardState().copy(
            useIsolatedPushOverride = true,
            isolatedPushDraft = RemotePushOverrideDraft(
                telegramEnabled = true,
                telegramBotToken = "123456:token",
                telegramChatId = "",
            ),
        )
        assertTrue(
            RemoteDeployBlockingIssue.INVALID_OVERRIDE_TELEGRAM in
                validateRemoteDeployReadiness(badTelegram).blockingIssues,
        )

        val badBark = validBaseWizardState().copy(
            useIsolatedPushOverride = true,
            isolatedPushDraft = RemotePushOverrideDraft(
                barkEnabled = true,
                barkServerUrl = "https://api.day.app",
                barkDeviceKey = "",
            ),
        )
        assertTrue(
            RemoteDeployBlockingIssue.INVALID_OVERRIDE_BARK in
                validateRemoteDeployReadiness(badBark).blockingIssues,
        )

        val badWebhook = validBaseWizardState().copy(
            useIsolatedPushOverride = true,
            isolatedPushDraft = RemotePushOverrideDraft(
                webhookEnabled = true,
                webhookUrl = "not-a-url",
            ),
        )
        assertTrue(
            RemoteDeployBlockingIssue.INVALID_OVERRIDE_WEBHOOK in
                validateRemoteDeployReadiness(badWebhook).blockingIssues,
        )
    }

    @Test
    fun validateRemoteDeployReadiness_blocksWhen0600CredentialConsentUnchecked() {
        val state = validBaseWizardState().copy(
            hasCredentialUploadConsent = false,
        )

        val result = validateRemoteDeployReadiness(state)

        assertFalse(result.isReady)
        assertTrue(RemoteDeployBlockingIssue.MISSING_CREDENTIAL_CONSENT in result.blockingIssues)
    }

    @Test
    fun validateRemoteDeployReadiness_detectsLowRamFlareSolverrWarningWithoutBlocking() {
        val lowRam512 = validBaseWizardState(
            probe = healthyProbe(totalMemoryMb = 512, availableMemoryMb = 320),
        )
        val result512 = validateRemoteDeployReadiness(lowRam512)
        assertTrue(result512.isReady)
        assertTrue(result512.hasLowRamFlareSolverrWarning)
        assertTrue(RemoteDeployWarning.LOW_RAM_FLARESOLVERR in result512.warnings)

        val boundary1023 = validBaseWizardState(
            probe = healthyProbe(totalMemoryMb = 1023, availableMemoryMb = 700),
        )
        assertTrue(validateRemoteDeployReadiness(boundary1023).hasLowRamFlareSolverrWarning)

        val exact1024 = validBaseWizardState(
            probe = healthyProbe(totalMemoryMb = 1024, availableMemoryMb = 768),
        )
        assertFalse(validateRemoteDeployReadiness(exact1024).hasLowRamFlareSolverrWarning)

        val lowRamExternalMode = lowRam512.copy(
            flareSolverrMode = RemoteFlareSolverrMode.EXTERNAL_URL,
            externalFlareSolverrUrl = "http://192.168.1.50:8191",
        )
        val externalResult = validateRemoteDeployReadiness(lowRamExternalMode)
        assertTrue(externalResult.isReady)
        assertFalse(externalResult.hasLowRamFlareSolverrWarning)

        val lowRamDisabledMode = lowRam512.copy(
            flareSolverrMode = RemoteFlareSolverrMode.DISABLED,
        )
        assertFalse(validateRemoteDeployReadiness(lowRamDisabledMode).hasLowRamFlareSolverrWarning)
    }

    @Test
    fun validateRemoteDeployReadiness_blocksInvalidExternalFlareSolverrUrl() {
        val state = validBaseWizardState().copy(
            flareSolverrMode = RemoteFlareSolverrMode.EXTERNAL_URL,
            externalFlareSolverrUrl = "ftp://bad-scheme:8191",
        )

        val result = validateRemoteDeployReadiness(state)

        assertFalse(result.isReady)
        assertTrue(RemoteDeployBlockingIssue.INVALID_EXTERNAL_FLARESOLVERR_URL in result.blockingIssues)
    }

    @Test
    fun validateRemoteDeployReadiness_warnsWhenDockerMissingForLoopbackFlareSolverr() {
        val state = validBaseWizardState(
            probe = healthyProbe(
                totalMemoryMb = 2048,
                dockerAvailable = false,
                loopbackFlareSolverrRunning = false,
            ),
        )

        val result = validateRemoteDeployReadiness(state)

        assertTrue(result.isReady)
        assertTrue(RemoteDeployWarning.DOCKER_NOT_INSTALLED_FOR_LOOPBACK in result.warnings)
    }

    @Test
    fun validateRemoteDeployReadiness_blocksWhenProbeShowsMissingPython3OrKeepAlive() {
        val noPythonState = validBaseWizardState(
            probe = healthyProbe().copy(python3Available = false),
        )
        val noPythonResult = validateRemoteDeployReadiness(noPythonState)
        assertFalse(noPythonResult.isReady)
        assertTrue(RemoteDeployBlockingIssue.PYTHON3_MISSING in noPythonResult.blockingIssues)

        val noKeepAliveState = validBaseWizardState(
            probe = healthyProbe(systemdAvailable = false, cronAvailable = false),
        )
        val noKeepAliveResult = validateRemoteDeployReadiness(noKeepAliveState)
        assertFalse(noKeepAliveResult.isReady)
        assertTrue(RemoteDeployBlockingIssue.NO_KEEP_ALIVE_BACKEND in noKeepAliveResult.blockingIssues)
    }

    @Test
    fun validateRemoteDeployReadiness_succeedsForValidGlobalAndIsolatedDeployStates() {
        val globalState = validBaseWizardState()
        val globalResult = validateRemoteDeployReadiness(globalState)
        assertTrue(globalResult.isReady)
        assertTrue(globalResult.blockingIssues.isEmpty())
        assertTrue(globalResult.warnings.isEmpty())
        assertNull(globalResult.primaryBlockingMessage)

        val isolatedState = validBaseWizardState(
            probe = healthyProbe(systemdAvailable = false, cronAvailable = true),
        ).copy(
            hasGlobalTelegram = false,
            hasGlobalBark = false,
            hasGlobalWebhook = false,
            useIsolatedPushOverride = true,
            isolatedPushDraft = RemotePushOverrideDraft(
                telegramEnabled = true,
                telegramBotToken = "999888:isolated-bot-token",
                telegramChatId = "-1001234567890",
                telegramThreadId = "42",
                telegramApiBaseUrl = "https://tg-proxy.example.com",
            ),
            flareSolverrMode = RemoteFlareSolverrMode.DISABLED,
            heartbeatSchedule = RemoteHeartbeatSchedule.DAILY,
        )
        val isolatedResult = validateRemoteDeployReadiness(isolatedState)
        assertTrue(isolatedResult.isReady)
        assertTrue(isolatedResult.blockingIssues.isEmpty())
        assertTrue(isolatedResult.warnings.isEmpty())
    }

    @Test
    fun validateRestockWatchUrl_acceptsNormalizedHttpUrlsAndRejectsMalformedHosts() {
        val validHttps = validateRestockWatchUrl("https://www.dmit.io/cart.php?a=add&pid=186")
        assertTrue(validHttps.isValid)
        assertEquals("https://www.dmit.io/cart.php?a=add&pid=186", validHttps.resolvedUrl)

        val validBareDomain = validateRestockWatchUrl("  my.racknerd.com/cart.php?a=add&pid=123  ")
        assertTrue(validBareDomain.isValid)
        assertEquals("https://my.racknerd.com/cart.php?a=add&pid=123", validBareDomain.resolvedUrl)

        val validIpv4 = validateRestockWatchUrl("http://192.168.1.10:8191")
        assertTrue(validIpv4.isValid)

        assertFalse(validateRestockWatchUrl("").isValid)
        assertFalse(validateRestockWatchUrl("   ").isValid)
        assertFalse(validateRestockWatchUrl("https://").isValid)
        assertFalse(validateRestockWatchUrl("http://:8080").isValid)
        assertFalse(validateRestockWatchUrl("https://foo bar/cart.php").isValid)
        assertFalse(validateRestockWatchUrl("https://dmit.io/cart.php?pid=1 （有货）").isValid)
        assertFalse(validateRestockWatchUrl("ftp://merchant.example/item").isValid)
        assertFalse(validateRestockWatchUrl("https://singleword").isValid)
        assertFalse(validateRestockWatchUrl("https://foo..bar/cart.php").isValid)
    }

    @Test
    fun formatCompactOrderUrl_omitsSchemeAndWwwWithoutDuplicatingMalformedStrings() {
        assertEquals(
            "dmit.io/cart.php?a=add&pid=186",
            formatCompactOrderUrl("https://www.dmit.io/cart.php?a=add&pid=186"),
        )
        assertEquals(
            "panel.example.com:8443/order/package/42",
            formatCompactOrderUrl("https://panel.example.com:8443/order/package/42"),
        )
        assertEquals(
            "not a valid uri",
            formatCompactOrderUrl("not a valid uri"),
        )
    }

    @Test
    fun sortAndFilterRestockWatches_surfacesInStockAndErrorsFirstAndPausedLast() {
        val pausedInStock = RestockWatchItem(
            id = "w-paused",
            title = "Paused",
            rawUrl = "https://a.example/1",
            resolvedOrderUrl = "https://a.example/1",
            isEnabled = false,
            stockStatus = RestockStockStatus.IN_STOCK,
        )
        val unknown = RestockWatchItem(
            id = "w-unknown",
            title = "Unknown",
            rawUrl = "https://a.example/2",
            resolvedOrderUrl = "https://a.example/2",
            isEnabled = true,
            stockStatus = RestockStockStatus.UNKNOWN,
        )
        val oos = RestockWatchItem(
            id = "w-oos",
            title = "OOS",
            rawUrl = "https://a.example/3",
            resolvedOrderUrl = "https://a.example/3",
            isEnabled = true,
            stockStatus = RestockStockStatus.OUT_OF_STOCK,
        )
        val err = RestockWatchItem(
            id = "w-err",
            title = "Error",
            rawUrl = "https://a.example/4",
            resolvedOrderUrl = "https://a.example/4",
            isEnabled = true,
            stockStatus = RestockStockStatus.CHECK_ERROR,
        )
        val inStock = RestockWatchItem(
            id = "w-instock",
            title = "InStock",
            rawUrl = "https://a.example/5",
            resolvedOrderUrl = "https://a.example/5",
            isEnabled = true,
            stockStatus = RestockStockStatus.IN_STOCK,
        )

        val all = listOf(pausedInStock, unknown, oos, err, inStock)
        assertEquals(
            listOf("w-instock", "w-err", "w-oos", "w-unknown", "w-paused"),
            sortAndFilterRestockWatches(all, RestockWatchFilter.ALL).map { it.id },
        )
        assertEquals(
            listOf("w-instock"),
            sortAndFilterRestockWatches(all, RestockWatchFilter.IN_STOCK).map { it.id },
        )
        assertEquals(
            listOf("w-oos"),
            sortAndFilterRestockWatches(all, RestockWatchFilter.OUT_OF_STOCK).map { it.id },
        )
        assertEquals(
            listOf("w-err"),
            sortAndFilterRestockWatches(all, RestockWatchFilter.ERROR).map { it.id },
        )
        assertEquals(
            listOf("w-paused"),
            sortAndFilterRestockWatches(all, RestockWatchFilter.PAUSED).map { it.id },
        )
    }

    @Test
    fun wizardUiState_computedFlagsAndDockerStoppedDetectionWorkAccurately() {
        val srv1 = directSshServer(id = "s1", alias = "HK")
        val srv2 = directSshServer(id = "s2", alias = "JP")
        val stoppedDockerProbe = healthyProbe(
            dockerAvailable = false,
            loopbackFlareSolverrRunning = false,
        ).copy(
            dockerInstalled = true,
            dockerVersion = "守护进程未启动",
        )
        assertTrue(stoppedDockerProbe.isDockerDaemonStopped)

        val switchingState = validBaseWizardState(server = srv2, probe = stoppedDockerProbe).copy(
            isAlreadyHosted = true,
            hostedServerId = srv1.id,
            availableServers = listOf(srv1, srv2),
            selectedServerId = srv2.id,
            isLoopbackFlareSolverrVerified = true,
        )
        assertTrue(switchingState.isSwitchingHost)
        assertTrue(switchingState.isLoopbackFlareSolverrRunningEffective)
        val readiness = validateRemoteDeployReadiness(switchingState)
        assertTrue(readiness.isReady)
        assertFalse(RemoteDeployWarning.LOOPBACK_FLARESOLVERR_NOT_RUNNING in readiness.warnings)
        assertFalse(RemoteDeployWarning.DOCKER_NOT_INSTALLED_FOR_LOOPBACK in readiness.warnings)
    }
}
