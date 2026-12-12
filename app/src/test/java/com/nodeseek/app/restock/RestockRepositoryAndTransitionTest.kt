package com.nodeseek.app.restock

import com.nodeseek.app.data.restock.RestockRepositoryImpl
import com.nodeseek.app.domain.restock.CloudHostHealthState
import com.nodeseek.app.domain.restock.CloudRestockHostSettings
import com.nodeseek.app.domain.restock.MerchantPanelType
import com.nodeseek.app.domain.restock.RemoteWatchStatusSnapshot
import com.nodeseek.app.domain.restock.RestockEventRecord
import com.nodeseek.app.domain.restock.RestockStockStatus
import com.nodeseek.app.domain.restock.RestockWatchItem
import com.nodeseek.app.domain.restock.StockAnalysisResult
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RestockRepositoryAndTransitionTest {

    private lateinit var tempDir: File
    private lateinit var storeFile: File
    private var fakeClock: Long = 1_760_000_000_000L

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("restock_repo_test").toFile()
        storeFile = File(tempDir, RestockRepositoryImpl.STORE_FILE_NAME)
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun createRepo(): RestockRepositoryImpl = RestockRepositoryImpl(
        storeFile = storeFile,
        clockMillis = { fakeClock },
    )

    private fun analysis(
        status: RestockStockStatus,
        signal: String = status.displayName,
        panel: MerchantPanelType = MerchantPanelType.WHMCS,
        price: String = "$10.98/年",
        error: String? = null,
    ): StockAnalysisResult = StockAnalysisResult(
        rawUrl = "https://my.racknerd.com/cart.php?a=add&pid=801",
        resolvedOrderUrl = "https://my.racknerd.com/cart.php?a=add&pid=801",
        finalUrl = "https://my.racknerd.com/cart.php?a=add&pid=801",
        httpStatusCode = if (status == RestockStockStatus.CHECK_ERROR) 503 else 200,
        panelType = panel,
        stockStatus = status,
        detectedTitle = "RackNerd 2G",
        detectedPriceHint = price,
        matchedSignal = signal,
        errorMessage = error,
        checkedAtEpochMillis = fakeClock,
    )

    @Test
    fun `deduplicates restock waves while IN_STOCK and re-arms after OUT_OF_STOCK`() = runTest {
        val repo = createRepo()
        val item = repo.addOrUpdateWatch(
            RestockWatchItem(
                id = "watch-1",
                title = "RackNerd BF 2G",
                rawUrl = "https://www.nodeseek.com/jump?to=https%3A%2F%2Fmy.racknerd.com%2Fcart.php%3Fa%3Dadd%26pid%3D801",
                resolvedOrderUrl = "",
                stockStatus = RestockStockStatus.UNKNOWN,
                sourceTopicId = 54321L,
            ),
        )
        assertEquals("https://my.racknerd.com/cart.php?a=add&pid=801", item.resolvedOrderUrl)
        assertEquals(MerchantPanelType.WHMCS, item.panelType)

        // 1. UNKNOWN -> OUT_OF_STOCK: arms the wave, no event
        fakeClock += 10_000L
        assertNull(repo.recordCheckResult("watch-1", analysis(RestockStockStatus.OUT_OF_STOCK, "命中缺货标识：Out of Stock")))
        assertEquals(0, repo.getEventHistorySnapshot().size)
        assertTrue(repo.getWatchItemsSnapshot().single().alertWaveArmed)

        // 2. OUT_OF_STOCK -> IN_STOCK: triggers wave #1!
        fakeClock += 60_000L
        val wave1 = repo.recordCheckResult("watch-1", analysis(RestockStockStatus.IN_STOCK, "WHMCS 检测到可配置下单表单"))
        assertNotNull(wave1)
        assertEquals(RestockStockStatus.OUT_OF_STOCK, wave1!!.previousStatus)
        assertEquals(RestockStockStatus.IN_STOCK, wave1.detectedStatus)
        assertEquals(54321L, wave1.sourceTopicId)
        assertEquals(1, repo.getEventHistorySnapshot().size)
        assertFalse(repo.getWatchItemsSnapshot().single().alertWaveArmed)

        // 3. IN_STOCK -> IN_STOCK (repeated polls): deduped! No second event
        fakeClock += 60_000L
        assertNull(repo.recordCheckResult("watch-1", analysis(RestockStockStatus.IN_STOCK)))
        fakeClock += 60_000L
        assertNull(repo.recordCheckResult("watch-1", analysis(RestockStockStatus.IN_STOCK)))
        assertEquals(1, repo.getEventHistorySnapshot().size)

        // 4. Transient network error while IN_STOCK (IN_STOCK -> CHECK_ERROR -> IN_STOCK): STILL deduped!
        fakeClock += 60_000L
        assertNull(repo.recordCheckResult("watch-1", analysis(RestockStockStatus.CHECK_ERROR, error = "503")))
        assertEquals(1, repo.getWatchItemsSnapshot().single().consecutiveErrors)
        fakeClock += 60_000L
        assertNull(repo.recordCheckResult("watch-1", analysis(RestockStockStatus.IN_STOCK)))
        assertEquals(0, repo.getWatchItemsSnapshot().single().consecutiveErrors)
        assertEquals(1, repo.getEventHistorySnapshot().size)

        // 5. Goes OUT_OF_STOCK again -> re-arms!
        fakeClock += 60_000L
        assertNull(repo.recordCheckResult("watch-1", analysis(RestockStockStatus.OUT_OF_STOCK)))
        assertTrue(repo.getWatchItemsSnapshot().single().alertWaveArmed)

        // 6. Transient error while OUT_OF_STOCK -> stays armed!
        fakeClock += 60_000L
        assertNull(repo.recordCheckResult("watch-1", analysis(RestockStockStatus.CHECK_ERROR, error = "Timeout")))
        assertTrue(repo.getWatchItemsSnapshot().single().alertWaveArmed)

        // 7. Recovers directly into IN_STOCK -> triggers wave #2!
        fakeClock += 60_000L
        val wave2 = repo.recordCheckResult("watch-1", analysis(RestockStockStatus.IN_STOCK))
        assertNotNull(wave2)
        assertEquals(2, repo.getEventHistorySnapshot().size)
        assertEquals(fakeClock, repo.getWatchItemsSnapshot().single().lastRestockedEpochMillis)
    }

    @Test
    fun `first check on an already IN_STOCK UNKNOWN item does not fire false restock alert`() = runTest {
        val repo = createRepo()
        repo.addOrUpdateWatch(
            RestockWatchItem(
                id = "already-in-stock",
                title = "Always Available VPS",
                rawUrl = "https://example.com/cart.php?a=add&pid=1",
                resolvedOrderUrl = "https://example.com/cart.php?a=add&pid=1",
                stockStatus = RestockStockStatus.UNKNOWN,
            ),
        )

        val event = repo.recordCheckResult("already-in-stock", analysis(RestockStockStatus.IN_STOCK))
        assertNull(event)
        assertEquals(RestockStockStatus.IN_STOCK, repo.getWatchItemsSnapshot().single().stockStatus)
        assertEquals(0, repo.getEventHistorySnapshot().size)
    }

    @Test
    fun `persists watch items, events, and settings cleanly across repository restarts`() = runTest {
        val repo1 = createRepo()
        repo1.updateSettings {
            it.copy(
                defaultPollIntervalMinutes = 5,
                backgroundIntervalMinutes = 30,
                wifiOnlyInBackground = true,
                urgentNotificationsEnabled = true,
            )
        }
        repo1.addOrUpdateWatch(
            RestockWatchItem(
                id = "persist-1",
                title = "DMIT Pro Wee",
                rawUrl = "https://www.dmit.io/cart.php?a=add&pid=183",
                resolvedOrderUrl = "https://www.dmit.io/cart.php?a=add&pid=183",
                panelType = MerchantPanelType.WHMCS,
                pollIntervalMinutes = 3,
                stockStatus = RestockStockStatus.OUT_OF_STOCK,
            ),
        )
        fakeClock += 30_000L
        val created = repo1.recordCheckResult("persist-1", analysis(RestockStockStatus.IN_STOCK, price = "$39.90/年"))
        assertNotNull(created)

        // Reload a fresh repository instance pointing at the same JSON file
        val repo2 = createRepo()
        val loadedItems = repo2.getWatchItemsSnapshot()
        val loadedEvents = repo2.getEventHistorySnapshot()
        val loadedSettings = repo2.getSettingsSnapshot()

        assertEquals(1, loadedItems.size)
        assertEquals("DMIT Pro Wee", loadedItems.single().title)
        assertEquals("$39.90/年", loadedItems.single().priceHint)
        assertEquals(RestockStockStatus.IN_STOCK, loadedItems.single().stockStatus)
        assertEquals(3, loadedItems.single().pollIntervalMinutes)
        assertFalse(loadedItems.single().alertWaveArmed)

        assertEquals(1, loadedEvents.size)
        assertEquals(created!!.id, loadedEvents.single().id)
        assertFalse(loadedEvents.single().isRead)

        assertEquals(5, loadedSettings.defaultPollIntervalMinutes)
        assertEquals(30, loadedSettings.backgroundIntervalMinutes)
        assertTrue(loadedSettings.wifiOnlyInBackground)

        // Verify read/delete/clear operations persist too
        repo2.markAllEventsRead()
        assertTrue(createRepo().getEventHistorySnapshot().single().isRead)

        repo2.updateWatchPollInterval("persist-1", 999)
        assertEquals(RestockWatchItem.MAX_POLL_INTERVAL_MINUTES, createRepo().getWatchItemsSnapshot().single().pollIntervalMinutes)

        repo2.clearEventHistory()
        assertTrue(createRepo().getEventHistorySnapshot().isEmpty())
    }

    @Test
    fun `recovers gracefully when store JSON file is corrupted`() = runTest {
        storeFile.writeText("{corrupted-json!!!")
        val repo = createRepo()
        assertTrue(repo.getWatchItemsSnapshot().isEmpty())
        assertTrue(repo.getEventHistorySnapshot().isEmpty())
    }

    @Test
    fun `updating watch URL resets stock status and disarms alert wave to prevent false restock`() = runTest {
        val repo = createRepo()
        val added = repo.addOrUpdateWatch(
            RestockWatchItem(
                id = "url-change-1",
                title = "Old Plan",
                rawUrl = "https://merchant.example/cart.php?a=add&pid=1",
                resolvedOrderUrl = "https://merchant.example/cart.php?a=add&pid=1",
            ),
        )
        // Arm wave via OUT_OF_STOCK check
        repo.recordCheckResult(added.id, analysis(RestockStockStatus.OUT_OF_STOCK))
        val armed = repo.getWatchItemsSnapshot().single()
        assertEquals(RestockStockStatus.OUT_OF_STOCK, armed.stockStatus)
        assertTrue(armed.alertWaveArmed)

        // Change URL to a different already-in-stock product -> must reset status & disarm wave
        repo.addOrUpdateWatch(
            armed.copy(
                rawUrl = "https://merchant.example/cart.php?a=add&pid=2",
                resolvedOrderUrl = "https://merchant.example/cart.php?a=add&pid=2",
            ),
        )
        val afterEdit = repo.getWatchItemsSnapshot().single()
        assertEquals(RestockStockStatus.UNKNOWN, afterEdit.stockStatus)
        assertFalse(afterEdit.alertWaveArmed)

        // First IN_STOCK check on new URL must NOT trigger a false restock event
        val falseEvent = repo.recordCheckResult(afterEdit.id, analysis(RestockStockStatus.IN_STOCK))
        assertEquals(null, falseEvent)
    }

    @Test
    fun `editing custom keywords resets status and disarms alert wave without false restock alarm`() = runTest {
        val repo = createRepo()
        val added = repo.addOrUpdateWatch(
            RestockWatchItem(
                id = "kw-edit-1",
                title = "Keyword Watch",
                rawUrl = "https://merchant.example/cart.php?a=add&pid=10",
                resolvedOrderUrl = "https://merchant.example/cart.php?a=add&pid=10",
            ),
        )
        repo.recordCheckResult(added.id, analysis(RestockStockStatus.OUT_OF_STOCK))
        val armed = repo.getWatchItemsSnapshot().single()
        assertTrue(armed.alertWaveArmed)

        // 1. Direct keyword edit (same lastCheckedEpochMillis) resets status & disarms alertWaveArmed
        fakeClock += 10_000L
        repo.addOrUpdateWatch(armed.copy(customInStockKeyword = "现货"))
        val afterDirectEdit = repo.getWatchItemsSnapshot().single()
        assertEquals(RestockStockStatus.UNKNOWN, afterDirectEdit.stockStatus)
        assertFalse(afterDirectEdit.alertWaveArmed)
        assertEquals(0L, afterDirectEdit.lastCheckedEpochMillis)
        assertEquals("", afterDirectEdit.lastEvidenceSummary)
        assertNull(repo.recordCheckResult(afterDirectEdit.id, analysis(RestockStockStatus.IN_STOCK)))

        // 2. ViewModel-style reset (explicit UNKNOWN + lastCheckedEpochMillis = 0L + alertWaveArmed = false)
        //    must NEVER resurrect existing.alertWaveArmed = true
        fakeClock += 10_000L
        repo.recordCheckResult(afterDirectEdit.id, analysis(RestockStockStatus.OUT_OF_STOCK))
        val armedAgain = repo.getWatchItemsSnapshot().single()
        assertTrue(armedAgain.alertWaveArmed)
        repo.addOrUpdateWatch(
            armedAgain.copy(
                customOutOfStockKeyword = "已售罄",
                stockStatus = RestockStockStatus.UNKNOWN,
                lastCheckedEpochMillis = 0L,
                alertWaveArmed = false,
            ),
        )
        val afterVmEdit = repo.getWatchItemsSnapshot().single()
        assertFalse(afterVmEdit.alertWaveArmed)
        assertNull(repo.recordCheckResult(afterVmEdit.id, analysis(RestockStockStatus.IN_STOCK)))
    }

    @Test
    fun `case-sensitive URL path change triggers reset while host case difference does not`() = runTest {
        val repo = createRepo()
        val added = repo.addOrUpdateWatch(
            RestockWatchItem(
                id = "case-url-1",
                title = "Case Watch",
                rawUrl = "https://Merchant.Example/store/PlanA",
                resolvedOrderUrl = "https://Merchant.Example/store/PlanA",
            ),
        )
        repo.recordCheckResult(added.id, analysis(RestockStockStatus.OUT_OF_STOCK))
        val armed = repo.getWatchItemsSnapshot().single()

        // Host case change only -> NOT treated as target change (keeps OOS & armed)
        repo.addOrUpdateWatch(
            armed.copy(
                rawUrl = "https://merchant.example/store/PlanA",
                resolvedOrderUrl = "https://merchant.example/store/PlanA",
            ),
        )
        val afterHostCase = repo.getWatchItemsSnapshot().single()
        assertEquals(RestockStockStatus.OUT_OF_STOCK, afterHostCase.stockStatus)
        assertTrue(afterHostCase.alertWaveArmed)

        // Path case change -> treated as URL change -> resets to UNKNOWN & disarms
        repo.addOrUpdateWatch(
            afterHostCase.copy(
                rawUrl = "https://merchant.example/store/plana",
                resolvedOrderUrl = "https://merchant.example/store/plana",
            ),
        )
        val afterPathCase = repo.getWatchItemsSnapshot().single()
        assertEquals(RestockStockStatus.UNKNOWN, afterPathCase.stockStatus)
        assertFalse(afterPathCase.alertWaveArmed)
    }

    @Test
    fun `auto-upgrades placeholder titles, merges remote metadata, deduplicates local-vs-remote waves, and backs up corrupt store`() = runTest {
        // 1. Corrupt store creates a .corrupt backup before recovering cleanly
        storeFile.writeText("{broken-json")
        val recoveredRepo = createRepo()
        assertTrue(recoveredRepo.getWatchItemsSnapshot().isEmpty())
        val corruptBackup = File(tempDir, "${RestockRepositoryImpl.STORE_FILE_NAME}.corrupt")
        assertTrue(corruptBackup.isFile)
        assertEquals("{broken-json", corruptBackup.readText())

        // 2. Placeholder host fallback title upgrades automatically on local check result
        val quickAdded = recoveredRepo.addOrUpdateWatch(
            RestockWatchItem(
                id = "upgrade-title-1",
                title = "my.racknerd.com VPS",
                rawUrl = "https://my.racknerd.com/cart.php?a=add&pid=801",
                resolvedOrderUrl = "https://my.racknerd.com/cart.php?a=add&pid=801",
            ),
        )
        recoveredRepo.recordCheckResult(quickAdded.id, analysis(RestockStockStatus.OUT_OF_STOCK))
        assertEquals("RackNerd 2G", recoveredRepo.getWatchItemsSnapshot().single().title)

        // 3. Local wave followed within 90s by a remote event with a different UUID is deduplicated,
        //    and remote metadata (detectedTitle/detectedPriceHint/panelType) upgrades placeholders
        val quickCloud = recoveredRepo.addOrUpdateWatch(
            RestockWatchItem(
                id = "upgrade-remote-1",
                title = "VPS 商品监控",
                rawUrl = "https://shop.example.com/item/1",
                resolvedOrderUrl = "https://shop.example.com/item/1",
                panelType = MerchantPanelType.GENERIC,
                stockStatus = RestockStockStatus.OUT_OF_STOCK,
                alertWaveArmed = true,
            ),
        )
        fakeClock += 10_000L
        val localWave = recoveredRepo.recordCheckResult(
            quickCloud.id,
            analysis(RestockStockStatus.IN_STOCK, price = "", panel = MerchantPanelType.GENERIC).copy(
                rawUrl = quickCloud.rawUrl,
                resolvedOrderUrl = quickCloud.resolvedOrderUrl,
                finalUrl = quickCloud.resolvedOrderUrl,
                detectedTitle = "",
            ),
        )
        assertNotNull(localWave)
        assertEquals(1, recoveredRepo.getEventHistorySnapshot().size)

        val mergeRes = recoveredRepo.mergeRemoteSnapshot(
            watchStatuses = mapOf(
                quickCloud.id to RemoteWatchStatusSnapshot(
                    watchId = quickCloud.id,
                    stockStatus = RestockStockStatus.IN_STOCK,
                    alertWaveArmed = false,
                    lastCheckedEpochMillis = fakeClock + 15_000L,
                    detectedTitle = "Remote Detected KVM",
                    detectedPriceHint = "$29.99/年",
                    panelType = MerchantPanelType.WHMCS,
                ),
            ),
            remoteEvents = listOf(
                RestockEventRecord(
                    id = "remote-uuid-dup",
                    watchItemId = quickCloud.id,
                    watchTitle = "Remote Detected KVM",
                    resolvedOrderUrl = quickCloud.resolvedOrderUrl,
                    detectedAtEpochMillis = fakeClock + 15_000L,
                ),
            ),
        )
        assertEquals(1, mergeRes.updatedWatchCount)
        assertEquals(0, mergeRes.newlyAddedEvents.size)
        assertEquals(1, recoveredRepo.getEventHistorySnapshot().size)
        val mergedWatch = recoveredRepo.getWatchItemsSnapshot().first { it.id == quickCloud.id }
        assertEquals("Remote Detected KVM", mergedWatch.title)
        assertEquals("$29.99/年", mergedWatch.priceHint)
        assertEquals(MerchantPanelType.WHMCS, mergedWatch.panelType)
    }

    @Test
    fun `CloudRestockHostSettings shouldPauseLocalPolling requires bound serverId and configured health state`() {
        assertFalse(CloudRestockHostSettings(enabled = true, hostedServerId = null, healthState = CloudHostHealthState.HEALTHY).shouldPauseLocalPolling)
        assertFalse(CloudRestockHostSettings(enabled = true, hostedServerId = "  ", healthState = CloudHostHealthState.HEALTHY).shouldPauseLocalPolling)
        assertFalse(CloudRestockHostSettings(enabled = true, hostedServerId = "srv-1", healthState = CloudHostHealthState.UNCONFIGURED).shouldPauseLocalPolling)
        assertFalse(CloudRestockHostSettings(enabled = true, hostedServerId = "srv-1", healthState = CloudHostHealthState.OFFLINE_FALLBACK).shouldPauseLocalPolling)
        assertTrue(CloudRestockHostSettings(enabled = true, hostedServerId = "srv-1", healthState = CloudHostHealthState.HEALTHY).shouldPauseLocalPolling)
        assertTrue(CloudRestockHostSettings(enabled = true, hostedServerId = "srv-1", healthState = CloudHostHealthState.SYNC_PENDING).shouldPauseLocalPolling)
        assertEquals(0L, CloudRestockHostSettings(lastPulledEventEpochMillis = -50L).normalized().lastPulledEventEpochMillis)
    }

    @Test
    fun `mergeRemoteSnapshot calibrates lagging VPS clock via serverNowEpochMillis so fresh remote checks are not discarded`() = runTest {
        val repo = createRepo()
        val item = repo.addOrUpdateWatch(
            RestockWatchItem(
                id = "skew-watch-1",
                title = "Skew VPS",
                rawUrl = "https://skew.example/cart.php?a=add&pid=1",
                resolvedOrderUrl = "https://skew.example/cart.php?a=add&pid=1",
                stockStatus = RestockStockStatus.OUT_OF_STOCK,
                alertWaveArmed = true,
            ),
        )
        // Phone checked locally at T = fakeClock
        repo.recordCheckResult(item.id, analysis(RestockStockStatus.OUT_OF_STOCK))
        assertEquals(fakeClock, repo.getWatchItemsSnapshot().single().lastCheckedEpochMillis)

        // Advance phone clock by 60s, while VPS clock lags 10 minutes behind phone clock!
        fakeClock += 60_000L
        val vpsSkewBehindMs = 10 * 60_000L
        val vpsNowMs = fakeClock - vpsSkewBehindMs
        // Remote daemon checked 5s ago on VPS clock -> RAW timestamp is ~9m55s BEFORE phone's local lastCheckedEpochMillis!
        val remoteCheckedRawMs = vpsNowMs - 5_000L

        val mergeRes = repo.mergeRemoteSnapshot(
            watchStatuses = mapOf(
                item.id to RemoteWatchStatusSnapshot(
                    watchId = item.id,
                    stockStatus = RestockStockStatus.IN_STOCK,
                    alertWaveArmed = false,
                    lastCheckedEpochMillis = remoteCheckedRawMs,
                    lastEvidenceSummary = "WHMCS 检测到可配置下单表单",
                ),
            ),
            remoteEvents = listOf(
                RestockEventRecord(
                    id = "skew-ev-1",
                    watchItemId = item.id,
                    watchTitle = "Skew VPS",
                    resolvedOrderUrl = item.resolvedOrderUrl,
                    detectedAtEpochMillis = remoteCheckedRawMs,
                ),
            ),
            serverNowEpochMillis = vpsNowMs,
        )

        assertEquals(1, mergeRes.updatedWatchCount)
        assertEquals(1, mergeRes.newlyAddedEvents.size)
        val merged = repo.getWatchItemsSnapshot().single()
        assertEquals(RestockStockStatus.IN_STOCK, merged.stockStatus)
        assertEquals(fakeClock - 5_000L, merged.lastCheckedEpochMillis)
        assertEquals(fakeClock - 5_000L, mergeRes.newlyAddedEvents.single().detectedAtEpochMillis)
    }
}
