package com.nodeseek.app.ui.restock

import android.content.Context
import android.content.ContextWrapper
import com.nodeseek.app.data.restock.FlareSolverrClient
import com.nodeseek.app.data.restock.RestockNotificationHelper
import com.nodeseek.app.data.restock.RestockRepositoryImpl
import com.nodeseek.app.domain.restock.FlareSolverrConfig
import com.nodeseek.app.domain.restock.FlareSolverrPingResult
import com.nodeseek.app.domain.restock.MerchantPanelType
import com.nodeseek.app.domain.restock.RestockBackgroundPollOutcome
import com.nodeseek.app.domain.restock.RestockMonitorController
import com.nodeseek.app.domain.restock.RestockRuntimeStatus
import com.nodeseek.app.domain.restock.RestockStockStatus
import com.nodeseek.app.domain.restock.RestockWatchDraft
import com.nodeseek.app.domain.restock.StockAnalysisResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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

@OptIn(ExperimentalCoroutinesApi::class)
class RestockMonitorViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var tempDir: File
    private var fakeNowMillis: Long = 1_760_200_000_000L

    private class FakeAppContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    private class StubNotificationHelper : RestockNotificationHelper(FakeAppContext()) {
        override fun ensureChannel() = Unit
        override fun hasPostNotificationsPermission(): Boolean = true
    }

    private class ControllableMonitorController : RestockMonitorController {
        private val _runtimeStatus = MutableStateFlow(RestockRuntimeStatus())
        override val runtimeStatus: StateFlow<RestockRuntimeStatus> = _runtimeStatus.asStateFlow()

        val triggeredSingleIds = mutableListOf<String>()
        val checkedSingleIds = mutableListOf<String>()
        val testedFlareSolverrConfigs = mutableListOf<FlareSolverrConfig>()

        var probeHandler: suspend (String, String, String) -> StockAnalysisResult = { rawUrl, _, _ ->
            StockAnalysisResult(
                rawUrl = rawUrl,
                resolvedOrderUrl = rawUrl,
                finalUrl = rawUrl,
                panelType = MerchantPanelType.WHMCS,
                stockStatus = RestockStockStatus.OUT_OF_STOCK,
                detectedTitle = "DMIT LAX.Pro.WEE",
                detectedPriceHint = "$36.90/yr",
                matchedSignal = "缺货关键词：Out of Stock",
            )
        }
        var checkWatchHandler: suspend (String) -> StockAnalysisResult? = {
            StockAnalysisResult(
                rawUrl = "https://merchant.example/cart.php?pid=1",
                resolvedOrderUrl = "https://merchant.example/cart.php?pid=1",
                finalUrl = "https://merchant.example/cart.php?pid=1",
                stockStatus = RestockStockStatus.OUT_OF_STOCK,
                matchedSignal = "缺货",
            )
        }
        var flarePingHandler: suspend (FlareSolverrConfig) -> FlareSolverrPingResult = {
            FlareSolverrPingResult(ok = true, detail = "FlareSolverr v3.3.21 就绪")
        }

        override fun start() = Unit
        override fun stop() = Unit
        override fun onForegroundChanged(inForeground: Boolean) = Unit
        override fun triggerImmediateCheckAll() = Unit

        override fun triggerCheckSingle(watchId: String) {
            triggeredSingleIds += watchId
        }

        override suspend fun probeUrl(
            rawUrl: String,
            customInStockKeyword: String,
            customOutOfStockKeyword: String,
        ): StockAnalysisResult = probeHandler(rawUrl, customInStockKeyword, customOutOfStockKeyword)

        override suspend fun checkWatchNow(watchId: String): StockAnalysisResult? {
            checkedSingleIds += watchId
            return checkWatchHandler(watchId)
        }

        override suspend fun checkAllNow(onlyEnabled: Boolean): List<StockAnalysisResult> = emptyList()

        override suspend fun runBackgroundPollPass(): RestockBackgroundPollOutcome =
            RestockBackgroundPollOutcome.Completed()

        override suspend fun testFlareSolverrConnection(config: FlareSolverrConfig): FlareSolverrPingResult {
            testedFlareSolverrConfigs += config
            return flarePingHandler(config)
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        tempDir = Files.createTempDirectory("restock-vm-test").toFile()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        tempDir.deleteRecursively()
    }

    private fun createSubject(): Triple<RestockRepositoryImpl, ControllableMonitorController, RestockMonitorViewModel> {
        val repository = RestockRepositoryImpl(
            storeFile = File(tempDir, "restock_store.json"),
            clockMillis = { fakeNowMillis },
            ioDispatcher = testDispatcher,
        )
        val controller = ControllableMonitorController()
        val viewModel = RestockMonitorViewModel(
            repository = repository,
            monitorController = controller,
            notificationHelper = StubNotificationHelper(),
            flareSolverrClient = FlareSolverrClient(),
            clockMillis = { fakeNowMillis },
        )
        return Triple(repository, controller, viewModel)
    }

    @Test
    fun `probeQuickUrl cancels stale in-flight probe when URL changes or clears`() = runTest(testDispatcher) {
        val (_, controller, vm) = createSubject()
        val uiJob = backgroundScope.launch { vm.uiState.collect {} }
        advanceUntilIdle()

        val firstGate = CompletableDeferred<StockAnalysisResult>()
        controller.probeHandler = { raw, _, _ ->
            if (raw.contains("pid=1")) {
                firstGate.await()
            } else {
                StockAnalysisResult(
                    rawUrl = raw,
                    resolvedOrderUrl = raw,
                    finalUrl = raw,
                    stockStatus = RestockStockStatus.IN_STOCK,
                    matchedSignal = "Order Now",
                )
            }
        }

        vm.onQuickUrlChange("https://merchant.example/cart.php?pid=1")
        vm.probeQuickUrl()
        runCurrent()
        assertTrue(vm.uiState.value.isProbingQuickUrl)

        // User edits URL while first probe is still running -> first probe cancelled immediately
        vm.onQuickUrlChange("https://merchant.example/cart.php?pid=2")
        runCurrent()
        assertFalse(vm.uiState.value.isProbingQuickUrl)
        assertNull(vm.uiState.value.quickProbeResult)

        // Complete stale probe deferred -> must NOT overwrite UI with pid=1 result
        firstGate.complete(
            StockAnalysisResult(
                rawUrl = "https://merchant.example/cart.php?pid=1",
                resolvedOrderUrl = "https://merchant.example/cart.php?pid=1",
                finalUrl = "https://merchant.example/cart.php?pid=1",
                stockStatus = RestockStockStatus.OUT_OF_STOCK,
                matchedSignal = "Stale OOS",
            ),
        )
        advanceUntilIdle()
        assertNull(vm.uiState.value.quickProbeResult)

        // Probing new URL succeeds cleanly
        vm.probeQuickUrl()
        advanceUntilIdle()
        assertEquals(RestockStockStatus.IN_STOCK, vm.uiState.value.quickProbeResult?.stockStatus)

        uiJob.cancel()
    }

    @Test
    fun `quickAddCurrentUrl validates strict URL, preserves CHECK_ERROR detail, and blocks double submit`() =
        runTest(testDispatcher) {
            val (repo, controller, vm) = createSubject()
            val uiJob = backgroundScope.launch { vm.uiState.collect {} }
            advanceUntilIdle()

            // Malformed URL rejected before persistence
            vm.onQuickUrlChange("https://not a valid host/cart.php")
            vm.quickAddCurrentUrl()
            advanceUntilIdle()
            assertTrue(repo.getWatchItemsSnapshot().isEmpty())

            // Probe returns CHECK_ERROR with detailed Cloudflare error message
            controller.probeHandler = { raw, _, _ ->
                StockAnalysisResult(
                    rawUrl = raw,
                    resolvedOrderUrl = raw,
                    finalUrl = raw,
                    stockStatus = RestockStockStatus.CHECK_ERROR,
                    matchedSignal = "触发 Cloudflare 安全验证",
                    errorMessage = "站点触发 Cloudflare 验证 (HTTP 403)，请配置 FlareSolverr",
                )
            }
            vm.onQuickUrlChange("https://cf.example/cart.php?pid=9")
            vm.probeQuickUrl()
            advanceUntilIdle()

            // Rapid double-tap quickAddCurrentUrl must create ONLY ONE watch item
            vm.quickAddCurrentUrl()
            vm.quickAddCurrentUrl()
            advanceUntilIdle()

            val items = repo.getWatchItemsSnapshot()
            assertEquals(1, items.size)
            val saved = items.single()
            assertEquals(RestockStockStatus.CHECK_ERROR, saved.stockStatus)
            assertEquals("站点触发 Cloudflare 验证 (HTTP 403)，请配置 FlareSolverr", saved.lastErrorMessage)
            assertEquals(1, saved.consecutiveErrors)

            uiJob.cancel()
        }

    @Test
    fun `saveWatchDraft edit with explicit hasFreshProbe preserves fresh probe even when status and signal match old item`() =
        runTest(testDispatcher) {
            val (repo, controller, vm) = createSubject()
            advanceUntilIdle()

            vm.saveWatchDraft(
                draft = RestockWatchDraft(
                    rawUrl = "https://merchant.example/cart.php?pid=10",
                    title = "Plan A",
                    initialStockStatus = RestockStockStatus.OUT_OF_STOCK,
                    initialEvidenceSummary = "缺货关键词：Out of Stock",
                ),
                hasFreshProbe = true,
            )
            advanceUntilIdle()
            val original = repo.getWatchItemsSnapshot().single()
            assertTrue(controller.triggeredSingleIds.isEmpty())

            // Edit URL to pid=11 and probe it -> new page ALSO returns OUT_OF_STOCK with identical matchedSignal
            fakeNowMillis += 60_000L
            vm.saveWatchDraft(
                draft = RestockWatchDraft(
                    rawUrl = "https://merchant.example/cart.php?pid=11",
                    title = "Plan B",
                    initialStockStatus = RestockStockStatus.OUT_OF_STOCK,
                    initialEvidenceSummary = "缺货关键词：Out of Stock",
                    editingId = original.id,
                ),
                hasFreshProbe = true,
            )
            advanceUntilIdle()

            val updated = repo.getWatchItemsSnapshot().single()
            assertEquals("https://merchant.example/cart.php?pid=11", updated.resolvedOrderUrl)
            assertEquals(RestockStockStatus.OUT_OF_STOCK, updated.stockStatus)
            assertEquals(fakeNowMillis, updated.lastCheckedEpochMillis)
            assertTrue("Should not trigger redundant check when freshly probed", controller.triggeredSingleIds.isEmpty())
        }

    @Test
    fun `testFlareSolverrConnection reports detailed inline feedback without overwriting saved URL`() =
        runTest(testDispatcher) {
            val (repo, controller, vm) = createSubject()
            advanceUntilIdle()

            repo.updateSettings {
                it.copy(
                    flareSolverr = FlareSolverrConfig(
                        enabled = true,
                        baseUrl = "http://192.168.1.10:8191",
                    ),
                )
            }

            controller.flarePingHandler = {
                FlareSolverrPingResult(ok = false, detail = "FlareSolverr 服务不可达：Connection refused")
            }
            vm.testFlareSolverrConnection(draftBaseUrl = "http://10.0.0.99:8191")
            advanceUntilIdle()

            // Saved URL must remain untouched!
            assertEquals("http://192.168.1.10:8191", repo.getSettingsSnapshot().flareSolverr.baseUrl)
            val feedback = requireNotNull(vm.flareSolverrTestFeedback.value)
            assertFalse(feedback.ok)
            assertTrue(feedback.message.contains("Connection refused"))
            assertEquals("http://10.0.0.99:8191", controller.testedFlareSolverrConfigs.single().normalizedBaseUrl)

            // Testing invalid URL fails locally without overwriting saved URL or calling controller
            vm.testFlareSolverrConnection(draftBaseUrl = "ftp://invalid:8191")
            advanceUntilIdle()
            assertEquals("http://192.168.1.10:8191", repo.getSettingsSnapshot().flareSolverr.baseUrl)
            assertEquals(1, controller.testedFlareSolverrConfigs.size)
            assertFalse(requireNotNull(vm.flareSolverrTestFeedback.value).ok)
        }

    @Test
    fun `checkSingleWatch tracks pendingSingleCheckIds immediately and ignores duplicate taps`() =
        runTest(testDispatcher) {
            val (repo, controller, vm) = createSubject()
            val uiJob = backgroundScope.launch { vm.uiState.collect {} }
            advanceUntilIdle()

            vm.saveWatchDraft(
                RestockWatchDraft(
                    rawUrl = "https://merchant.example/cart.php?pid=5",
                    title = "Plan 5",
                    initialStockStatus = RestockStockStatus.OUT_OF_STOCK,
                ),
                hasFreshProbe = true,
            )
            advanceUntilIdle()
            val watchId = repo.getWatchItemsSnapshot().single().id

            val gate = CompletableDeferred<StockAnalysisResult?>()
            controller.checkWatchHandler = { gate.await() }

            vm.checkSingleWatch(watchId)
            vm.checkSingleWatch(watchId) // duplicate tap ignored while pending
            runCurrent()

            assertTrue(watchId in vm.uiState.value.pendingSingleCheckIds)
            assertEquals(listOf(watchId), controller.checkedSingleIds)

            gate.complete(
                StockAnalysisResult(
                    rawUrl = "https://merchant.example/cart.php?pid=5",
                    resolvedOrderUrl = "https://merchant.example/cart.php?pid=5",
                    finalUrl = "https://merchant.example/cart.php?pid=5",
                    stockStatus = RestockStockStatus.IN_STOCK,
                    matchedSignal = "Order Now",
                ),
            )
            advanceUntilIdle()
            assertFalse(watchId in vm.uiState.value.pendingSingleCheckIds)

            uiJob.cancel()
        }

    @Test
    fun `uiState excludes paused watches from active stock and error counts`() = runTest(testDispatcher) {
        val (repo, _, vm) = createSubject()
        val uiJob = backgroundScope.launch { vm.uiState.collect {} }
        advanceUntilIdle()

        vm.saveWatchDraft(
            RestockWatchDraft(
                rawUrl = "https://merchant.example/cart.php?pid=1",
                title = "Active In Stock",
                initialStockStatus = RestockStockStatus.IN_STOCK,
            ),
            hasFreshProbe = true,
        )
        vm.saveWatchDraft(
            RestockWatchDraft(
                rawUrl = "https://merchant.example/cart.php?pid=2",
                title = "Paused In Stock",
                isEnabled = false,
                initialStockStatus = RestockStockStatus.IN_STOCK,
            ),
            hasFreshProbe = true,
        )
        vm.saveWatchDraft(
            RestockWatchDraft(
                rawUrl = "https://merchant.example/cart.php?pid=3",
                title = "Active Error",
                initialStockStatus = RestockStockStatus.CHECK_ERROR,
            ),
            hasFreshProbe = true,
        )
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(3, state.watchItems.size)
        assertEquals(1, state.inStockCount)
        assertEquals(0, state.outOfStockCount)
        assertEquals(1, state.errorCount)
        assertEquals(1, state.pausedCount)
        assertNotNull(repo.getWatchItemsSnapshot().firstOrNull { !it.isEnabled })

        uiJob.cancel()
    }
}
