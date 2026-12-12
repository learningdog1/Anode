package com.nodeseek.app.ui.ssh

import androidx.compose.runtime.Stable
import com.nodeseek.app.data.fleet.ProbePanelTerminalTransport
import com.nodeseek.app.data.fleet.ProbeVaultSyncClient
import com.nodeseek.app.domain.baseline.BaselineDiffEngine
import com.nodeseek.app.domain.baseline.BaselineSnapshotExtractor
import com.nodeseek.app.domain.baseline.BenchmarkBaselineRepository
import com.nodeseek.app.domain.fleet.FleetRepository
import com.nodeseek.app.domain.fleet.FleetServerTargetResolver
import com.nodeseek.app.domain.radar.InAppMessageKind
import com.nodeseek.app.domain.radar.InAppMessagePopup
import com.nodeseek.app.domain.ssh.CustomSshPreset
import com.nodeseek.app.domain.ssh.HostKeyVerificationResult
import com.nodeseek.app.domain.ssh.Iperf3RemoteServerCommands
import com.nodeseek.app.domain.ssh.Iperf3ServiceOwnership
import com.nodeseek.app.domain.ssh.Iperf3StartProbeResult
import com.nodeseek.app.domain.ssh.Iperf3StopOutcome
import com.nodeseek.app.domain.ssh.LiteSshExecutionEvent
import com.nodeseek.app.domain.ssh.LiteSshExecutor
import com.nodeseek.app.domain.ssh.NodeQualityReportFormatter
import com.nodeseek.app.domain.ssh.SanitizedBufferSnapshot
import com.nodeseek.app.domain.ssh.SshAutoRespondConfig
import com.nodeseek.app.domain.ssh.SshConnectionMode
import com.nodeseek.app.domain.ssh.SshConnectionRequest
import com.nodeseek.app.domain.ssh.SshExecutionRecord
import com.nodeseek.app.domain.ssh.SshFormattedPost
import com.nodeseek.app.domain.ssh.SshMergeLayout
import com.nodeseek.app.domain.ssh.SshHostKeyMismatchException
import com.nodeseek.app.domain.ssh.SshJumpHostConnectionException
import com.nodeseek.app.domain.ssh.SshJumpHostCycleException
import com.nodeseek.app.domain.ssh.SshJumpHostResolver
import com.nodeseek.app.domain.ssh.SshLiveProgressStatus
import com.nodeseek.app.domain.ssh.SshOneShotCommandResult
import com.nodeseek.app.domain.ssh.SshPresetCatalog
import com.nodeseek.app.domain.ssh.SshPresetCategory
import com.nodeseek.app.domain.ssh.SshPresetFilter
import com.nodeseek.app.domain.ssh.SshPtyResizeCallbackContext
import com.nodeseek.app.domain.ssh.SshPtyResizer
import com.nodeseek.app.domain.ssh.SshPtySize
import com.nodeseek.app.domain.ssh.SshRunStatus
import com.nodeseek.app.domain.ssh.SshScriptPreset
import com.nodeseek.app.domain.ssh.SshServerDraft
import com.nodeseek.app.domain.ssh.SshServerGroupOption
import com.nodeseek.app.domain.ssh.SshServerProfile
import com.nodeseek.app.domain.ssh.SshSftpClient
import com.nodeseek.app.domain.ssh.SshSftpEntry
import com.nodeseek.app.domain.ssh.SshSftpException
import com.nodeseek.app.domain.ssh.SshSftpQuickShortcut
import com.nodeseek.app.domain.ssh.SshSftpTransport
import com.nodeseek.app.domain.ssh.SshStageDetector
import com.nodeseek.app.domain.ssh.SshStdinCallbackContext
import com.nodeseek.app.domain.ssh.SshStdinWriter
import com.nodeseek.app.domain.ssh.SshVaultCatalogFilter
import com.nodeseek.app.domain.ssh.SshVaultRepository
import com.nodeseek.app.domain.ssh.isValidBakBackupFileName
import com.nodeseek.app.data.ssh.JschSftpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Application-scoped SSH benchmark session manager decoupled from screen and ViewModel lifecycles.
 *
 * Guarantees:
 * - Navigating away from `LiteSshScreen` never cancels or interrupts an active benchmark run.
 * - Coordinates [SshForegroundServiceController] (`dataSync` foreground service + ongoing progress
 *   notification) while a benchmark is running.
 * - Tracks live elapsed time, last output timestamp, inferred script stage, and long-silence
 *   reassurance hints via [SshStageDetector].
 * - Emits completion notifications to both [PulseNotificationDispatcher] (via [onBenchmarkCompleted])
 *   and the in-app popup overlay ([completionPopupEvents]) when a benchmark finishes.
 */
@Stable
class LiteSshSessionManager(
    private val vaultRepository: SshVaultRepository,
    private val executor: LiteSshExecutor,
    private val externalScope: CoroutineScope,
    private val foregroundServiceController: SshForegroundServiceController = NoOpSshForegroundServiceController,
    private val onBenchmarkCompleted: ((record: SshExecutionRecord, errorDetail: String?) -> Unit)? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val enableElapsedTicker: Boolean = true,
    private val silenceThresholdMillis: Long = SshStageDetector.DEFAULT_SILENCE_THRESHOLD_MILLIS,
    fleetRepository: FleetRepository? = null,
    private val probeSyncClientOverride: ProbeVaultSyncClient? = null,
    private val panelTerminalExecutorOverride: LiteSshExecutor? = null,
    private val baseHttpClient: OkHttpClient? = null,
    private val sftpTransportOverride: SshSftpTransport? = null,
    benchmarkBaselineRepository: BenchmarkBaselineRepository? = null,
) {
    private val _consoleStreamState = MutableStateFlow(SshConsoleStreamState())
    val consoleStreamState: StateFlow<SshConsoleStreamState> = _consoleStreamState.asStateFlow()
    val consoleStreamHandle: SshConsoleStreamHandle = SshConsoleStreamHandle(consoleStreamState)

    private val _globalBarState = MutableStateFlow(LiteSshGlobalBarState())
    val globalBarState: StateFlow<LiteSshGlobalBarState> = _globalBarState.asStateFlow()

    private val liveBufferAccessor = LiveBufferAccessor { _consoleStreamState.value.bufferSnapshot }

    private val _uiState = MutableStateFlow(
        LiteSshUiState(
            liveBufferAccessor = liveBufferAccessor,
            collapseState = vaultRepository.collapseStateFlow.value,
            vaultLoadError = vaultRepository.vaultLoadErrorFlow.value,
        ),
    )
    val uiState: StateFlow<LiteSshUiState> = _uiState.asStateFlow()

    private val _completionPopupEvents = MutableSharedFlow<InAppMessagePopup>(extraBufferCapacity = 4)
    val completionPopupEvents: SharedFlow<InAppMessagePopup> = _completionPopupEvents.asSharedFlow()

    private val fleetAttachLock = Any()
    @Volatile
    private var attachedFleetRepository: FleetRepository? = null
    private var fleetPanelsObserveJob: Job? = null
    private var probeSyncJob: Job? = null
    private val baselineAttachLock = Any()
    @Volatile
    private var attachedBaselineRepository: BenchmarkBaselineRepository? = null
    private var baselinesObserveJob: Job? = null
    @Volatile
    private var defaultProbeSyncClient: ProbeVaultSyncClient? = null
    @Volatile
    private var defaultPanelTerminalExecutor: LiteSshExecutor? = null

    private var executionJob: Job? = null
    private var fleetHandoffJob: Job? = null
    private var iperf3ServiceJob: Job? = null
    private var iperf3ServiceGeneration: Long = 0L
    private var baselineCompareJob: Job? = null
    private var baselineCompareGeneration: Long = 0L
    private enum class SftpOpKind { NONE, CONNECT, LIST_DIR, READ_FILE, WRITING, DOWNLOADING }

    @Volatile
    private var sftpOpJob: Job? = null
    @Volatile
    private var sftpGeneration: Long = 0L
    @Volatile
    private var sftpActiveOpKind: SftpOpKind = SftpOpKind.NONE
    private var sftpActiveSaveGeneration: Long = 0L
    private val sftpLifecycleMutex = Mutex()
    private data class ActiveSftpHandle(
        val serverId: String,
        val client: SshSftpClient,
    )
    @Volatile
    private var activeSftpHandle: ActiveSftpHandle? = null
    private var elapsedTickerJob: Job? = null
    private var lastForegroundNotifyMillis: Long = 0L
    private var lastForegroundStatusLine: String = ""
    @Volatile
    private var runGenerationCounter: Long = 0L
    @Volatile
    private var latestOutputTimestampMillis: Long? = null
    @Volatile
    private var desiredPtySize: SshPtySize? = null
    @Volatile
    private var activePtyResizer: SshPtyResizer? = null
    @Volatile
    private var activePtyResizerGeneration: Long = 0L
    private val stdinQueueLock = Any()
    private var activeStdinWriterGeneration: Long = 0L
    private var activeStdinChannel: Channel<String>? = null
    private var activeStdinConsumerJob: Job? = null

    init {
        externalScope.launch {
            vaultRepository.serversFlow.collect { servers ->
                _uiState.update { state ->
                    val resolvedSelection = state.selectedServerId
                        ?.takeIf { id -> servers.any { it.id == id } }
                        ?: servers.firstOrNull()?.id
                    state.copy(
                        servers = servers,
                        selectedServerId = resolvedSelection,
                    )
                }
            }
        }
        externalScope.launch {
            vaultRepository.customPresetsFlow.collect { presets ->
                _uiState.update { state ->
                    val allIds = state.builtInPresets.map { it.id }.toSet() + presets.map { it.id }
                    val validSelectedPreset = if (state.selectedPresetId in allIds) {
                        state.selectedPresetId
                    } else {
                        SshPresetCatalog.PRESET_QUICK_CHECK
                    }
                    state.copy(
                        customPresets = presets,
                        selectedPresetId = validSelectedPreset,
                    )
                }
            }
        }
        externalScope.launch {
            vaultRepository.recentRunsFlow.collect { runs ->
                _uiState.update { it.copy(recentRuns = runs) }
            }
        }
        externalScope.launch {
            vaultRepository.collapseStateFlow.collect { collapse ->
                _uiState.update { it.copy(collapseState = collapse) }
            }
        }
        externalScope.launch {
            vaultRepository.vaultLoadErrorFlow.collect { err ->
                _uiState.update { it.copy(vaultLoadError = err) }
            }
        }
        externalScope.launch {
            runCatching { vaultRepository.ensureLoaded() }
        }
        if (fleetRepository != null) {
            attachFleetIntegration(fleetRepository)
        }
        if (benchmarkBaselineRepository != null) {
            attachBaselineRepository(benchmarkBaselineRepository)
        }
    }

    fun attachBaselineRepository(repository: BenchmarkBaselineRepository) {
        synchronized(baselineAttachLock) {
            if (attachedBaselineRepository === repository) return
            attachedBaselineRepository = repository
            baselinesObserveJob?.cancel()
            baselinesObserveJob = externalScope.launch {
                runCatching { repository.ensureLoaded() }
                repository.baselinesFlow.collect { baselines ->
                    val currentState = _uiState.value
                    val computedDiff = if (currentState.showBaselineCompareSheet) {
                        val selected = baselines.firstOrNull { it.id == currentState.selectedBaselineIdForCompare }
                            ?: currentState.matchingBaselines.firstOrNull()
                            ?: baselines.firstOrNull()
                        val runs = currentState.exportableRuns
                        if (selected != null && runs.isNotEmpty()) {
                            val currentSnap = BaselineSnapshotExtractor.fromSshRuns(
                                runs = runs,
                                id = "current_ssh",
                                label = "当前实测",
                                capturedAtEpochMillis = clock(),
                            )
                            BaselineDiffEngine.compare(selected, currentSnap)
                        } else {
                            null
                        }
                    } else {
                        null
                    }
                    _uiState.update { state ->
                        state.copy(
                            savedBaselines = baselines,
                            activeBaselineDiff = if (state.showBaselineCompareSheet && computedDiff != null) {
                                computedDiff
                            } else {
                                state.activeBaselineDiff
                            },
                        )
                    }
                }
            }
        }
    }

    /**
     * Binds [fleetRepository] to this session manager (idempotently) to enable probe panel sync
     * into the SSH Host Vault and panel WebSocket terminal execution (Nezha v1 / Komari).
     */
    fun attachFleetIntegration(fleetRepository: FleetRepository) {
        synchronized(fleetAttachLock) {
            if (attachedFleetRepository === fleetRepository) return
            attachedFleetRepository = fleetRepository
            defaultProbeSyncClient = probeSyncClientOverride ?: if (baseHttpClient != null) {
                ProbeVaultSyncClient(httpClient = baseHttpClient)
            } else {
                ProbeVaultSyncClient()
            }
            defaultPanelTerminalExecutor = panelTerminalExecutorOverride ?: LiteSshExecutor(
                transport = if (baseHttpClient != null) {
                    ProbePanelTerminalTransport(
                        fleetRepository = fleetRepository,
                        httpClient = baseHttpClient,
                    )
                } else {
                    ProbePanelTerminalTransport(fleetRepository = fleetRepository)
                },
                processingDispatcher = Dispatchers.Default,
            )
            fleetPanelsObserveJob?.cancel()
            fleetPanelsObserveJob = externalScope.launch {
                loadFleetPersistedStateBestEffort(fleetRepository)
                fleetRepository.panelsFlow.collect { panels ->
                    _uiState.update { it.copy(probePanels = panels) }
                }
            }
        }
    }

    private suspend fun loadFleetPersistedStateBestEffort(fleetRepository: FleetRepository) {
        if (fleetRepository.isPersistedStateLoadedFlow.value) return
        try {
            fleetRepository.loadPersistedState()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Best-effort cold load; proceed with currently loaded fleet panels.
        }
    }

    fun selectServer(serverId: String) {
        _uiState.update { it.copy(selectedServerId = serverId) }
    }

    /**
     * Lightweight handoff entry invoked when jumping from "我的服务器" (`MyServersScreen`) into
     * `LiteSshRoute`.
     *
     * - If the SSH Host Vault already contains a matching server (preferring exact
     *   `probePanelId + probeNodeId`, falling back to canonical host match including IPv6 forms),
     *   selects it and resets filters so the user can launch Panel Terminal or Direct SSH in 1 tap.
     * - If unmatched and a valid [targetHost] is available, opens the Add Server dialog prefilled
     *   with [displayName] and the sanitized host.
     * - If unmatched without a host (e.g. a probe node whose panel hides IPs), guides the user to
     *   sync from probe panels without opening an empty broken editor.
     */
    fun prepareTargetFromFleet(
        targetHost: String,
        displayName: String = "",
        probePanelId: String? = null,
        probeNodeId: String? = null,
    ) {
        val cleanHost = FleetServerTargetResolver.sanitizeTargetHost(targetHost)
        val cleanAlias = displayName.trim()
        val cleanPanelId = probePanelId?.trim()?.takeIf { it.isNotEmpty() }
        val cleanNodeId = probeNodeId?.trim()?.takeIf { it.isNotEmpty() }
        val hasProbeKey = cleanPanelId != null && cleanNodeId != null

        if (cleanHost == null && !hasProbeKey) {
            _uiState.update {
                it.copy(
                    statusMessage = "未检测到有效服务器地址或探针节点，请在主机保险库中手动选择或添加",
                )
            }
            return
        }

        fleetHandoffJob?.cancel()
        fleetHandoffJob = externalScope.launch {
            runCatching { vaultRepository.ensureLoaded() }
            val currentServers = vaultRepository.serversFlow.value.ifEmpty { _uiState.value.servers }
            val matched = findMatchingServerForFleetTarget(
                servers = currentServers,
                targetHost = cleanHost,
                probePanelId = cleanPanelId,
                probeNodeId = cleanNodeId,
            )
            if (matched != null) {
                val readyHint = when {
                    matched.resolvedRemoteExecutionMode == SshConnectionMode.PANEL_TERMINAL ->
                        "已定位探针主机「${matched.displayName}」，可直接开启探针终端"
                    matched.canDirectSsh ->
                        "已定位主机「${matched.displayName}」，可直接连接 SSH 终端"
                    else ->
                        "已定位主机「${matched.displayName}」，可补充 SSH 凭据或切换探针终端"
                }
                _uiState.update { state ->
                    state.copy(
                        selectedServerId = matched.id,
                        serverSearchQuery = "",
                        selectedServerGroupKey = SshServerGroupOption.KEY_ALL,
                        showServerEditor = false,
                        editingServer = null,
                        prefilledNewServerDraft = null,
                        statusMessage = readyHint,
                    )
                }
            } else if (cleanHost != null) {
                val hint = if (hasProbeKey) {
                    "该主机尚未入库，已自动预填主机地址（也可点顶部「同步探针」一键导入）"
                } else {
                    "该主机尚未加入 SSH 保险库，已自动预填名称与主机地址"
                }
                _uiState.update { state ->
                    state.copy(
                        showServerEditor = true,
                        editingServer = null,
                        prefilledNewServerDraft = SshServerDraft(
                            alias = cleanAlias,
                            host = cleanHost,
                        ),
                        statusMessage = hint,
                    )
                }
            } else {
                val label = cleanAlias.ifBlank { cleanNodeId.orEmpty() }
                _uiState.update { state ->
                    state.copy(
                        isServerVaultExpanded = true,
                        showServerEditor = false,
                        editingServer = null,
                        prefilledNewServerDraft = null,
                        statusMessage = "探针节点「$label」尚未同步至主机保险库，请点「同步探针」后一键开启探针终端",
                    )
                }
            }
        }
    }

    fun updateServerSearchQuery(query: String) {
        _uiState.update { it.copy(serverSearchQuery = query) }
    }

    fun clearServerSearchQuery() {
        _uiState.update { it.copy(serverSearchQuery = "") }
    }

    fun selectServerGroup(groupKey: String) {
        _uiState.update { it.copy(selectedServerGroupKey = groupKey) }
    }

    fun setServerVaultExpanded(expanded: Boolean) {
        _uiState.update { it.copy(isServerVaultExpanded = expanded) }
    }

    fun toggleServerVaultExpanded() {
        _uiState.update { it.copy(isServerVaultExpanded = !it.isServerVaultExpanded) }
    }

    fun toggleVaultListCollapsed() {
        _uiState.update { it.copy(collapseState = it.collapseState.toggleVaultListCollapsed()) }
        externalScope.launch {
            vaultRepository.updateCollapseState { it.toggleVaultListCollapsed() }
        }
    }

    fun toggleVaultGroupCollapsed(groupKey: String) {
        _uiState.update { it.copy(collapseState = it.collapseState.toggleGroupCollapsed(groupKey)) }
        externalScope.launch {
            vaultRepository.updateCollapseState { it.toggleGroupCollapsed(groupKey) }
        }
    }

    fun setAllVaultGroupsCollapsed(collapsed: Boolean) {
        val keys = _uiState.value.vaultServerGroups.map { it.key }
        if (keys.isEmpty()) return
        _uiState.update {
            it.copy(collapseState = it.collapseState.setAllGroupsCollapsed(keys, collapsed))
        }
        externalScope.launch {
            vaultRepository.updateCollapseState { it.setAllGroupsCollapsed(keys, collapsed) }
        }
    }

    fun toggleVaultServerExpanded(serverId: String) {
        _uiState.update { it.copy(collapseState = it.collapseState.toggleServerExpanded(serverId)) }
        externalScope.launch {
            vaultRepository.updateCollapseState { it.toggleServerExpanded(serverId) }
        }
    }

    fun setServerConnectionMode(serverId: String, mode: SshConnectionMode) {
        externalScope.launch {
            runCatching {
                vaultRepository.updateServerConnectionMode(serverId, mode)
            }.onSuccess {
                _uiState.update { state ->
                    val server = state.servers.firstOrNull { it.id == serverId }
                    val label = server?.displayName ?: "主机"
                    state.copy(statusMessage = "已将「$label」切换为${mode.label}模式")
                }
            }.onFailure { err ->
                _uiState.update { it.copy(statusMessage = err.message ?: "切换连接模式失败") }
            }
        }
    }

    /**
     * Pulls machines from all enabled Nezha / Komari probe panels in [FleetRepository] and merges
     * them into the SSH Host Vault with deduplication and strict credential preservation.
     */
    fun syncFromProbePanels() {
        if (probeSyncJob?.isActive == true) return
        val fleetRepo = attachedFleetRepository
        if (fleetRepo == null) {
            _uiState.update { it.copy(statusMessage = "探针模块未就绪，请先在「我的服务器」配置探针面板") }
            return
        }
        probeSyncJob = externalScope.launch {
            _uiState.update { it.copy(isSyncingProbes = true) }
            try {
                loadFleetPersistedStateBestEffort(fleetRepo)
                val panels = fleetRepo.panelsFlow.value.filter { it.enabled }
                if (panels.isEmpty()) {
                    _uiState.update {
                        it.copy(
                            isSyncingProbes = false,
                            statusMessage = "尚未配置探针面板，请先前往「我的服务器」添加哪吒或 Komari 面板",
                        )
                    }
                    return@launch
                }
                val syncClient = probeSyncClientOverride
                    ?: defaultProbeSyncClient
                    ?: if (baseHttpClient != null) {
                        ProbeVaultSyncClient(httpClient = baseHttpClient)
                    } else {
                        ProbeVaultSyncClient()
                    }
                val fetched = syncClient.fetchAllPanels(
                    panels = panels,
                    fallbackSnapshots = fleetRepo.snapshotsFlow.value,
                )
                if (fetched.machines.isEmpty()) {
                    val firstErr = fetched.failedPanelErrors.values.firstOrNull()
                    val msg = if (firstErr != null) {
                        "探针同步失败：$firstErr"
                    } else {
                        "已连接 ${fetched.succeededPanelCount} 个探针面板，未发现可同步的服务器节点"
                    }
                    _uiState.update {
                        it.copy(
                            isSyncingProbes = false,
                            lastProbeSyncSummary = msg,
                            statusMessage = msg,
                        )
                    }
                    return@launch
                }

                val outcome = vaultRepository.syncProbeMachines(fetched.machines)
                val summary = buildString {
                    append("探针同步完成（共 ${outcome.totalSyncedMachines} 台）：")
                    val parts = buildList {
                        if (outcome.addedCount > 0) add("新增 ${outcome.addedCount} 台")
                        if (outcome.linkedManualCount > 0) add("关联已有 ${outcome.linkedManualCount} 台")
                        if (outcome.updatedCount > 0) add("更新 ${outcome.updatedCount} 台")
                        if (outcome.unchangedCount > 0 && outcome.addedCount == 0 && outcome.updatedCount == 0 && outcome.linkedManualCount == 0) {
                            add("全部已是最新")
                        }
                    }
                    append(parts.joinToString("，"))
                    if (fetched.failedPanelErrors.isNotEmpty()) {
                        append("（${fetched.failedPanelErrors.size} 个面板拉取异常）")
                    }
                }
                _uiState.update {
                    it.copy(
                        isSyncingProbes = false,
                        lastProbeSyncSummary = summary,
                        statusMessage = summary,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val msg = "探针同步失败：${t.message?.takeIf { it.isNotBlank() } ?: "网络异常"}"
                _uiState.update {
                    it.copy(
                        isSyncingProbes = false,
                        statusMessage = msg,
                    )
                }
            }
        }
    }

    /**
     * Opens an interactive PTY terminal session on [serverId] (or the currently selected server)
     * using either Panel Terminal (Nezha v1 / Komari WebSocket) or Direct SSH (`ChannelShell`).
     */
    fun openInteractiveTerminal(
        serverId: String? = null,
        modeOverride: SshConnectionMode? = null,
    ) {
        val state = _uiState.value
        val server = serverId?.let { id -> state.servers.firstOrNull { it.id == id } }
            ?: state.selectedServer
        if (server == null) {
            _uiState.update { it.copy(showServerEditor = true, statusMessage = "请先添加或同步一台 VPS 主机") }
            return
        }
        if (state.selectedServerId != server.id) {
            _uiState.update { it.copy(selectedServerId = server.id) }
        }
        val effectiveMode = modeOverride ?: server.effectiveConnectionMode
        if (effectiveMode == SshConnectionMode.DIRECT_SSH && !server.canDirectSsh) {
            _uiState.update {
                it.copy(
                    showServerEditor = true,
                    editingServer = server,
                    statusMessage = "请先为「${server.displayName}」补充 IP 地址和 SSH 密码/私钥，或切换为「探针终端」",
                )
            }
            return
        }
        if (effectiveMode == SshConnectionMode.PANEL_TERMINAL && !server.isProbeSynced) {
            _uiState.update {
                it.copy(statusMessage = "「${server.displayName}」未关联探针面板，请使用「直连 SSH」模式")
            }
            return
        }
        val interactivePreset = SshScriptPreset(
            id = PRESET_ID_INTERACTIVE_TERMINAL,
            name = if (effectiveMode == SshConnectionMode.PANEL_TERMINAL) "探针交互终端" else "SSH 交互终端",
            tabTitle = "交互终端",
            category = SshPresetCategory.DIAGNOSTIC,
            description = "实时交互式 PTY 终端会话",
            estimatedDurationLabel = "实时",
            commandTemplate = "",
        )
        executePresetOnServer(
            server = server,
            preset = interactivePreset,
            command = "",
            allowHostKeyMismatchOverride = false,
            connectionModeOverride = effectiveMode,
            interactiveShell = true,
        )
    }

    /**
     * Sends raw text or control sequences (`Ctrl+C`, `Tab`, `Esc`, arrows) to the active PTY stdin
     * through a per-session serialized FIFO IO queue so keystrokes remain ordered and a stalled
     * previous SSH socket can never block a newly started session.
     */
    fun sendTerminalInput(text: String, appendNewline: Boolean = false) {
        val payload = if (appendNewline) "$text\r" else text
        if (payload.isEmpty()) return
        synchronized(stdinQueueLock) {
            activeStdinChannel?.trySend(payload)
        }
    }

    private fun attachSessionStdinQueue(generation: Long, writer: SshStdinWriter) {
        val prevChannel: Channel<String>?
        val prevJob: Job?
        synchronized(stdinQueueLock) {
            if (generation < activeStdinWriterGeneration || runGenerationCounter != generation) {
                return
            }
            activeStdinWriterGeneration = generation
            prevChannel = activeStdinChannel
            prevJob = activeStdinConsumerJob
            val sessionChannel = Channel<String>(Channel.UNLIMITED)
            activeStdinChannel = sessionChannel
            activeStdinConsumerJob = externalScope.launch(Dispatchers.IO) {
                for (chunk in sessionChannel) {
                    runCatching { writer.write(chunk) }
                }
            }
        }
        prevChannel?.close()
        prevJob?.cancel()
    }

    private fun detachSessionStdinQueue(expectedGeneration: Long? = null) {
        val prevChannel: Channel<String>?
        val prevJob: Job?
        synchronized(stdinQueueLock) {
            if (expectedGeneration != null && activeStdinWriterGeneration != expectedGeneration) {
                return
            }
            prevChannel = activeStdinChannel
            prevJob = activeStdinConsumerJob
            activeStdinChannel = null
            activeStdinConsumerJob = null
        }
        prevChannel?.close()
        prevJob?.cancel()
    }

    fun openServerQuickPickerSheet() {
        _uiState.update { it.copy(showServerQuickPickerSheet = true) }
    }

    fun dismissServerQuickPickerSheet() {
        _uiState.update { it.copy(showServerQuickPickerSheet = false) }
    }

    fun openAddServerDialog() {
        _uiState.update {
            it.copy(
                showServerEditor = true,
                editingServer = null,
                prefilledNewServerDraft = null,
            )
        }
    }

    fun openEditServerDialog(profile: SshServerProfile) {
        _uiState.update {
            it.copy(
                showServerEditor = true,
                editingServer = profile,
                prefilledNewServerDraft = null,
            )
        }
    }

    fun dismissServerEditor() {
        _uiState.update {
            it.copy(
                showServerEditor = false,
                editingServer = null,
                prefilledNewServerDraft = null,
            )
        }
    }

    fun saveServer(draft: SshServerDraft) {
        externalScope.launch {
            runCatching {
                val normalizedDraft = SshVaultCatalogFilter.normalizeDraftForPersistence(draft)
                vaultRepository.saveServer(normalizedDraft)
            }.onSuccess { saved ->
                _uiState.update {
                    it.copy(
                        selectedServerId = saved.id,
                        showServerEditor = false,
                        editingServer = null,
                        prefilledNewServerDraft = null,
                        statusMessage = "已加密保存主机「${saved.displayName}」",
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(statusMessage = err.message ?: "保存主机失败")
                }
            }
        }
    }

    fun deleteServer(serverId: String) {
        externalScope.launch {
            runCatching {
                vaultRepository.deleteServer(serverId)
            }.onSuccess {
                _uiState.update { state ->
                    state.copy(
                        iperf3Attachments = state.iperf3Attachments.filterKeys { it.serverId != serverId },
                        statusMessage = "已从本地保险库删除主机",
                    )
                }
            }.onFailure { err ->
                _uiState.update { it.copy(statusMessage = err.message ?: "删除主机失败") }
            }
        }
    }

    fun retryLoadVault() {
        externalScope.launch {
            runCatching {
                vaultRepository.retryLoadVault()
            }.onSuccess { loaded ->
                _uiState.update {
                    it.copy(
                        statusMessage = if (loaded) {
                            "已成功重新加载 SSH 保险库"
                        } else {
                            "SSH 保险库文件仍无法解析，原文件已保留备份"
                        },
                    )
                }
            }.onFailure { err ->
                _uiState.update { it.copy(statusMessage = err.message ?: "重新加载保险库失败") }
            }
        }
    }

    fun resetCorruptedVault() {
        externalScope.launch {
            runCatching {
                vaultRepository.resetCorruptedVault()
            }.onSuccess {
                _uiState.update {
                    it.copy(statusMessage = "已备份损坏文件并重置 SSH 保险库，现在可以重新添加主机")
                }
            }.onFailure { err ->
                _uiState.update { it.copy(statusMessage = err.message ?: "重置保险库失败") }
            }
        }
    }

    fun selectPreset(presetId: String) {
        _uiState.update { state ->
            state.copy(selectedPresetId = presetId)
        }
    }

    fun updatePresetSearchQuery(query: String) {
        _uiState.update { it.copy(presetSearchQuery = query) }
    }

    fun clearPresetSearchQuery() {
        _uiState.update { it.copy(presetSearchQuery = "") }
    }

    fun selectPresetFilter(filter: SshPresetFilter) {
        _uiState.update { it.copy(selectedPresetFilter = filter) }
    }

    fun setPresetCatalogExpanded(expanded: Boolean) {
        _uiState.update { it.copy(isPresetCatalogExpanded = expanded) }
    }

    fun togglePresetCatalogExpanded() {
        _uiState.update { it.copy(isPresetCatalogExpanded = !it.isPresetCatalogExpanded) }
    }

    fun openPresetQuickPickerSheet() {
        _uiState.update { it.copy(showPresetQuickPickerSheet = true) }
    }

    fun dismissPresetQuickPickerSheet() {
        _uiState.update { it.copy(showPresetQuickPickerSheet = false) }
    }

    fun togglePresetFlag(presetId: String, flagId: String) {
        _uiState.update { state ->
            val preset = state.allPresets.firstOrNull { it.id == presetId } ?: return@update state
            val targetFlag = preset.flags.firstOrNull { it.id == flagId } ?: return@update state
            val currentFlags = state.enabledFlagIdsByPreset[presetId] ?: preset.defaultEnabledFlagIds
            val updatedFlags = currentFlags.toMutableSet()

            if (flagId in updatedFlags) {
                updatedFlags.remove(flagId)
            } else {
                val exclusiveGroup = targetFlag.exclusiveGroup
                if (exclusiveGroup != null) {
                    preset.flags
                        .filter { it.exclusiveGroup == exclusiveGroup }
                        .forEach { updatedFlags.remove(it.id) }
                }
                updatedFlags.add(flagId)
            }

            state.copy(
                enabledFlagIdsByPreset = state.enabledFlagIdsByPreset + (presetId to updatedFlags),
            )
        }
    }

    fun toggleAutoRespondPrompts(enabled: Boolean) {
        _uiState.update { it.copy(autoRespondPrompts = enabled) }
    }

    fun openAddCustomPresetDialog() {
        _uiState.update { it.copy(showCustomPresetEditor = true, editingCustomPreset = null) }
    }

    fun openEditCustomPresetDialog(preset: CustomSshPreset) {
        _uiState.update { it.copy(showCustomPresetEditor = true, editingCustomPreset = preset) }
    }

    fun dismissCustomPresetEditor() {
        _uiState.update { it.copy(showCustomPresetEditor = false, editingCustomPreset = null) }
    }

    fun saveCustomPreset(
        id: String?,
        name: String,
        tabTitle: String,
        description: String,
        command: String,
        category: SshPresetCategory = SshPresetCategory.CUSTOM,
    ) {
        externalScope.launch {
            runCatching {
                vaultRepository.saveCustomPreset(
                    CustomSshPreset(
                        id = id.orEmpty(),
                        name = name,
                        tabTitle = tabTitle,
                        description = description,
                        command = command,
                        category = category,
                    ),
                )
            }.onSuccess { saved ->
                _uiState.update {
                    it.copy(
                        selectedPresetId = saved.id,
                        showCustomPresetEditor = false,
                        editingCustomPreset = null,
                        statusMessage = "已保存自定义脚本「${saved.name}」",
                    )
                }
            }.onFailure { err ->
                _uiState.update { it.copy(statusMessage = err.message ?: "保存自定义脚本失败") }
            }
        }
    }

    fun deleteCustomPreset(presetId: String) {
        externalScope.launch {
            runCatching {
                vaultRepository.deleteCustomPreset(presetId)
            }.onSuccess {
                _uiState.update { it.copy(statusMessage = "已删除自定义脚本") }
            }.onFailure { err ->
                _uiState.update { it.copy(statusMessage = err.message ?: "删除自定义脚本失败") }
            }
        }
    }

    fun runSelectedPreset() {
        val state = _uiState.value
        val server = state.selectedServer
        if (server == null) {
            _uiState.update { it.copy(showServerEditor = true, statusMessage = "请先添加一台 VPS 主机") }
            return
        }
        val effectiveMode = server.effectiveConnectionMode
        if (effectiveMode == SshConnectionMode.DIRECT_SSH && server.isProbeSynced && !server.canDirectSsh) {
            _uiState.update {
                it.copy(
                    showServerEditor = true,
                    editingServer = server,
                    statusMessage = "「${server.displayName}」尚未填写直连 SSH 凭据，请补充密码/私钥或切换为「探针终端」模式",
                )
            }
            return
        }
        val preset = state.selectedPreset
        val command = state.resolvedSelectedCommand
        executePresetOnServer(
            server = server,
            preset = preset,
            command = command,
            allowHostKeyMismatchOverride = false,
            connectionModeOverride = effectiveMode,
            interactiveShell = false,
        )
    }

    fun confirmTrustChangedHostKey() {
        val prompt = _uiState.value.pendingHostKeyMismatch ?: return
        val server = _uiState.value.servers.firstOrNull { it.id == prompt.serverId }
        _uiState.update { it.copy(pendingHostKeyMismatch = null) }
        if (server == null) return

        externalScope.launch {
            vaultRepository.updateHostKeyFingerprint(
                serverId = prompt.mismatchServerId,
                fingerprintSha256 = prompt.actualHostKey.fingerprintSha256,
                algorithm = prompt.actualHostKey.algorithm,
            )
            val refreshed = vaultRepository.serversFlow.value.firstOrNull { it.id == server.id }
                ?: _uiState.value.servers.firstOrNull { it.id == server.id }
                ?: if (prompt.mismatchServerId == server.id) {
                    server.copy(
                        knownHostKeyFingerprint = prompt.actualHostKey.fingerprintSha256,
                        knownHostKeyAlgorithm = prompt.actualHostKey.algorithm,
                    )
                } else {
                    server
                }
            // Retry with strict verification (allowHostKeyMismatchOverride = false): the exact
            // user-approved fingerprint has just been persisted into the vault, so only that key
            // will succeed and a swapped third key during retry is still rejected.
            if (prompt.isSftpRetry) {
                connectSftpInternal(
                    server = refreshed,
                    allowHostKeyMismatchOverride = false,
                    mismatchOverrideServerId = null,
                )
            } else if (prompt.preset.id in IPERF3_SERVICE_PRESET_IDS) {
                executeIperf3ServiceCommand(
                    server = refreshed,
                    preset = prompt.preset,
                    command = prompt.command,
                    port = prompt.iperf3Port
                        ?: Iperf3RemoteServerCommands.validatePort(_uiState.value.iperf3ServerPortText)
                        ?: Iperf3RemoteServerCommands.DEFAULT_PORT,
                    autoOpenFirewall = prompt.iperf3AutoOpenFirewall,
                    allowHostKeyMismatchOverride = false,
                    mismatchOverrideServerId = null,
                )
            } else {
                executePresetOnServer(
                    server = refreshed,
                    preset = prompt.preset,
                    command = prompt.command,
                    allowHostKeyMismatchOverride = false,
                    mismatchOverrideServerId = null,
                    connectionModeOverride = SshConnectionMode.DIRECT_SSH,
                    interactiveShell = prompt.preset.id == PRESET_ID_INTERACTIVE_TERMINAL,
                )
            }
        }
    }

    fun dismissHostKeyMismatch() {
        val prompt = _uiState.value.pendingHostKeyMismatch
        if (prompt != null && prompt.isSftpRetry) {
            _uiState.update {
                it.copy(
                    pendingHostKeyMismatch = null,
                    sftpDrawer = it.sftpDrawer.copy(
                        isConnecting = false,
                        errorMessage = "已因主机密钥变更取消 SFTP 连接",
                    ),
                )
            }
            return
        }
        if (prompt != null && prompt.preset.id in IPERF3_SERVICE_PRESET_IDS) {
            // iperf3 service utility runs are isolated from the benchmark console state.
            _uiState.update {
                it.copy(
                    pendingHostKeyMismatch = null,
                    statusMessage = "已因主机密钥变更取消 iperf3 服务端操作",
                )
            }
            return
        }
        _uiState.update {
            it.copy(
                pendingHostKeyMismatch = null,
                connectionPhase = SshConnectionPhase.CANCELLED,
                errorMessage = "已因主机密钥变更取消连接",
            )
        }
    }

    fun cancelExecution() {
        val activeJob = executionJob ?: return
        val state = _uiState.value
        val cancelledGeneration = ++runGenerationCounter
        executionJob = null
        activePtyResizer = null
        detachSessionStdinQueue()
        elapsedTickerJob?.cancel()
        elapsedTickerJob = null
        activeJob.cancel()
        foregroundServiceController.onSessionFinished()

        val streamSnapshot = _consoleStreamState.value.bufferSnapshot
        val fallbackLiveOutput = state.liveAnsiOutput
        val hasAnyPartial = !streamSnapshot.isEmpty || fallbackLiveOutput.isNotBlank()
        _uiState.update {
            it.copy(
                isRunning = false,
                isInteractiveSession = false,
                connectionPhase = SshConnectionPhase.CANCELLED,
                hasLiveOutputFlag = hasAnyPartial,
                statusMessage = "已断开终端会话",
            )
        }
        syncGlobalBarState()

        if (hasAnyPartial) {
            externalScope.launch {
                val partialOutput = if (!streamSnapshot.isEmpty) {
                    streamSnapshot.fullAnsiText
                } else {
                    fallbackLiveOutput
                }
                if (runGenerationCounter == cancelledGeneration) {
                    _uiState.update {
                        it.copy(
                            liveAnsiOutput = partialOutput,
                            hasLiveOutputFlag = partialOutput.isNotBlank(),
                        )
                    }
                }
                if (partialOutput.isNotBlank() && !state.isInteractiveSession) {
                    val server = state.selectedServer
                    val cancelledRecord = SshExecutionRecord(
                        id = idGenerator(),
                        serverId = state.activeServerId ?: server?.id.orEmpty(),
                        serverAlias = state.activeServerAlias ?: server?.displayName ?: "VPS",
                        serverHost = state.activeServerHost ?: server?.host.orEmpty(),
                        presetId = state.activePresetId ?: state.selectedPreset.id,
                        presetName = state.activePresetName ?: state.selectedPreset.name,
                        tabTitle = state.activeTabTitle ?: state.selectedPreset.tabTitle,
                        command = state.activeCommand,
                        sanitizedAnsiOutput = partialOutput,
                        exitCode = null,
                        status = SshRunStatus.CANCELLED,
                        startedAtEpochMillis = state.startedAtEpochMillis.takeIf { it > 0L }
                            ?: (clock() - state.elapsedMillis).coerceAtLeast(0L),
                        durationMillis = state.elapsedMillis,
                    )
                    appendCompletedSessionRun(cancelledRecord, autoSelect = false)
                }
            }
        }
    }

    /**
     * Recomputes elapsed duration, output silence duration, and stage hints against [nowMillis].
     */
    fun refreshLiveProgress(nowMillis: Long = clock()) {
        val currentSnapshot = _consoleStreamState.value.bufferSnapshot
        _uiState.update { state ->
            if (!state.isRunning) return@update state
            val elapsed = if (state.startedAtEpochMillis > 0L) {
                (nowMillis - state.startedAtEpochMillis).coerceAtLeast(0L)
            } else {
                state.elapsedMillis
            }
            val effectiveLastOutput = latestOutputTimestampMillis ?: state.lastOutputEpochMillis
            val progress = SshStageDetector.detectFromBuffer(
                presetId = state.activePresetId ?: state.selectedPresetId,
                command = state.activeCommand,
                bufferSnapshot = currentSnapshot,
                fallbackOutput = state.liveAnsiOutput,
                isConnecting = state.connectionPhase == SshConnectionPhase.CONNECTING,
                startedAtEpochMillis = state.startedAtEpochMillis,
                lastOutputEpochMillis = effectiveLastOutput,
                nowEpochMillis = nowMillis,
                silenceThresholdMillis = silenceThresholdMillis,
            )
            state.copy(
                elapsedMillis = elapsed,
                lastOutputEpochMillis = effectiveLastOutput,
                liveProgress = progress,
            )
        }
        syncGlobalBarState()
        syncForegroundNotificationIfNeeded(nowMillis)
    }

    fun toggleMaskServerIp(enabled: Boolean) {
        _uiState.update { it.copy(maskServerIp = enabled) }
    }

    fun adjustConsoleFontScale(
        delta: Float,
        autoFitStartScale: Float? = null,
    ) {
        _uiState.update { state ->
            val baseScale = if (state.terminalAutoFitEnabled && autoFitStartScale != null) {
                autoFitStartScale.coerceIn(
                    LiteSshUiState.MIN_CONSOLE_FONT_SCALE,
                    LiteSshUiState.MAX_CONSOLE_FONT_SCALE,
                )
            } else {
                state.consoleFontScale
            }
            val next = (baseScale + delta).coerceIn(
                LiteSshUiState.MIN_CONSOLE_FONT_SCALE,
                LiteSshUiState.MAX_CONSOLE_FONT_SCALE,
            )
            state.copy(
                terminalAutoFitEnabled = false,
                consoleFontScale = next,
            )
        }
    }

    fun pinchConsoleFontScale(
        zoomFactor: Float,
        autoFitStartScale: Float? = null,
    ) {
        if (!zoomFactor.isFinite() || zoomFactor <= 0f) return
        _uiState.update { state ->
            val baseScale = if (state.terminalAutoFitEnabled && autoFitStartScale != null) {
                autoFitStartScale.coerceIn(
                    LiteSshUiState.MIN_CONSOLE_FONT_SCALE,
                    LiteSshUiState.MAX_CONSOLE_FONT_SCALE,
                )
            } else {
                state.consoleFontScale
            }
            val next = (baseScale * zoomFactor).coerceIn(
                LiteSshUiState.MIN_CONSOLE_FONT_SCALE,
                LiteSshUiState.MAX_CONSOLE_FONT_SCALE,
            )
            state.copy(
                terminalAutoFitEnabled = false,
                consoleFontScale = next,
            )
        }
    }

    fun setTerminalAutoFitEnabled(enabled: Boolean) {
        _uiState.update { it.copy(terminalAutoFitEnabled = enabled) }
    }

    fun resetConsoleFontScale() {
        _uiState.update {
            it.copy(
                terminalAutoFitEnabled = true,
                consoleFontScale = LiteSshUiState.DEFAULT_CONSOLE_FONT_SCALE,
            )
        }
    }

    fun updateTerminalPtySize(ptySize: SshPtySize) {
        val normalized = ptySize.normalized()
        if (desiredPtySize == normalized) return
        desiredPtySize = normalized
        activePtyResizer?.resize(normalized)
    }

    fun toggleAutoScrollConsole(enabled: Boolean) {
        _uiState.update { it.copy(autoScrollConsole = enabled) }
    }

    fun viewRun(runId: String?) {
        _uiState.update { it.copy(viewingRunId = runId) }
    }

    fun toggleRunForExport(runId: String) {
        _uiState.update { state ->
            val next = if (runId in state.selectedRunIdsForExport) {
                state.selectedRunIdsForExport - runId
            } else {
                state.selectedRunIdsForExport + runId
            }
            state.copy(selectedRunIdsForExport = next)
        }
    }

    fun toggleCandidateRunForExport(record: SshExecutionRecord) {
        _uiState.update { state ->
            val inSession = state.sessionRuns.any { it.id == record.id }
            val merged = if (inSession) state.sessionRuns else state.sessionRuns + record
            val nextSession = trimSessionRuns(merged, viewingRunId = state.viewingRunId)
            val keptIds = nextSession.mapTo(HashSet()) { it.id }
            val nextSelected = (if (record.id in state.selectedRunIdsForExport) {
                state.selectedRunIdsForExport - record.id
            } else {
                state.selectedRunIdsForExport + record.id
            }).filterTo(LinkedHashSet()) { it in keptIds }
            state.copy(
                sessionRuns = nextSession,
                selectedRunIdsForExport = nextSelected,
            )
        }
    }

    fun setSelectedRunsForExport(records: List<SshExecutionRecord>) {
        _uiState.update { state ->
            val existingIds = state.sessionRuns.map { it.id }.toSet()
            val chronologicalNew = records
                .filter { it.hasOutput && it.id !in existingIds }
                .sortedBy { it.startedAtEpochMillis }
            val nextSession = trimSessionRuns(state.sessionRuns + chronologicalNew, viewingRunId = state.viewingRunId)
            val keptIds = nextSession.mapTo(HashSet()) { it.id }
            val nextSelected = records.filter { it.hasOutput && it.id in keptIds }.map { it.id }.toSet()
            state.copy(
                sessionRuns = nextSession,
                selectedRunIdsForExport = nextSelected,
            )
        }
    }

    fun removeSessionRun(runId: String) {
        _uiState.update { state ->
            val nextRuns = state.sessionRuns.filterNot { it.id == runId }
            val nextViewing = if (state.viewingRunId == runId) nextRuns.lastOrNull()?.id else state.viewingRunId
            state.copy(
                sessionRuns = nextRuns,
                selectedRunIdsForExport = state.selectedRunIdsForExport - runId,
                viewingRunId = nextViewing,
            )
        }
    }

    fun clearSessionRuns() {
        val stillRunning = _uiState.value.isRunning
        if (!stillRunning) {
            _consoleStreamState.value = SshConsoleStreamState()
        }
        SshTerminalConsoleBuffer.clearStaticCache()
        _uiState.update {
            it.copy(
                sessionRuns = emptyList(),
                selectedRunIdsForExport = emptySet(),
                viewingRunId = null,
                liveAnsiOutput = if (it.isRunning) it.liveAnsiOutput else "",
                hasLiveOutputFlag = if (it.isRunning) it.hasLiveOutputFlag else false,
                connectionPhase = if (it.isRunning) it.connectionPhase else SshConnectionPhase.IDLE,
                exitCode = if (it.isRunning) it.exitCode else null,
                errorMessage = null,
            )
        }
    }

    fun addHistoryRunToSession(record: SshExecutionRecord) {
        _uiState.update { state ->
            val alreadyInSession = state.sessionRuns.any { it.id == record.id }
            val merged = if (alreadyInSession) state.sessionRuns else state.sessionRuns + record
            val nextSession = trimSessionRuns(merged, viewingRunId = record.id)
            val keptIds = nextSession.mapTo(HashSet()) { it.id }
            state.copy(
                sessionRuns = nextSession,
                selectedRunIdsForExport = (state.selectedRunIdsForExport + record.id).filterTo(LinkedHashSet()) { it in keptIds },
                viewingRunId = record.id,
                showHistorySheet = false,
                statusMessage = "已载入历史记录「${record.presetName}」",
            )
        }
    }

    fun addHistoryServerGroupToSession(records: List<SshExecutionRecord>) {
        if (records.isEmpty()) return
        _uiState.update { state ->
            val existingIds = state.sessionRuns.map { it.id }.toSet()
            val chronological = records.sortedBy { it.startedAtEpochMillis }
            val newEntries = chronological.filterNot { it.id in existingIds }
            val viewingTarget = chronological.last().id
            val nextSession = trimSessionRuns(state.sessionRuns + newEntries, viewingRunId = viewingTarget)
            val keptIds = nextSession.mapTo(HashSet()) { it.id }
            val addedIds = chronological.map { it.id }.toSet()
            val serverLabel = records.first().serverAlias.ifBlank { "主机" }
            state.copy(
                sessionRuns = nextSession,
                selectedRunIdsForExport = (state.selectedRunIdsForExport + addedIds).filterTo(LinkedHashSet()) { it in keptIds },
                viewingRunId = viewingTarget,
                showHistorySheet = false,
                statusMessage = "已载入「$serverLabel」的 ${records.size} 条测试记录",
            )
        }
    }

    fun deleteHistoryRun(runId: String) {
        externalScope.launch {
            vaultRepository.deleteRunRecord(runId)
        }
    }

    fun openExportPreviewSheet() {
        _uiState.update { it.copy(showExportPreviewSheet = true) }
    }

    fun dismissExportPreviewSheet() {
        _uiState.update { it.copy(showExportPreviewSheet = false) }
    }

    fun setMergeLayout(layout: SshMergeLayout) {
        _uiState.update { it.copy(mergeLayout = layout) }
    }

    fun openHistorySheet() {
        _uiState.update { it.copy(showHistorySheet = true) }
    }

    fun dismissHistorySheet() {
        _uiState.update { it.copy(showHistorySheet = false) }
    }

    fun buildExportPayload(): SshFormattedPost? = _uiState.value.exportPreviewPost

    suspend fun buildExportPayloadAsync(): SshFormattedPost? {
        val stateSnapshot = _uiState.value
        return withContext(Dispatchers.Default) {
            val runs = stateSnapshot.exportableRuns
            if (runs.isEmpty()) {
                null
            } else {
                com.nodeseek.app.domain.ssh.SshBenchmarkPostFormatter.format(
                    runs = runs,
                    maskIp = stateSnapshot.maskServerIp,
                    mergeLayout = stateSnapshot.mergeLayout,
                )
            }
        }
    }

    fun consumeStatusMessage() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    fun openIperf3ServerDialog(
        preferredHost: String? = null,
        preferredPort: Int? = null,
    ) {
        _uiState.update { state ->
            val cleanHost = preferredHost?.trim()?.takeIf { it.isNotEmpty() }
            val matchedServerId = cleanHost?.let { targetHost ->
                state.servers.firstOrNull { srv ->
                    srv.host.trim().equals(targetHost, ignoreCase = true)
                }?.id
            }
            val nextPortText = preferredPort
                ?.takeIf(Iperf3RemoteServerCommands::isValidPort)
                ?.toString()
                ?: state.iperf3ServerPortText
            state.copy(
                selectedServerId = matchedServerId ?: state.selectedServerId,
                iperf3ServerPortText = nextPortText,
                showIperf3ServerDialog = true,
            )
        }
    }

    fun dismissIperf3ServerDialog() {
        _uiState.update { it.copy(showIperf3ServerDialog = false) }
    }

    fun updateIperf3ServerPortText(portText: String) {
        val digits = portText.filter { it.isDigit() }.take(5)
        _uiState.update { it.copy(iperf3ServerPortText = digits) }
    }

    fun toggleIperf3AutoOpenFirewall(enabled: Boolean) {
        _uiState.update { it.copy(iperf3AutoOpenFirewall = enabled) }
    }

    fun startIperf3Server(
        portOverride: Int? = null,
        autoOpenFirewallOverride: Boolean? = null,
    ) {
        val state = _uiState.value
        val server = state.selectedServer
        if (server == null) {
            _uiState.update {
                it.copy(
                    showIperf3ServerDialog = false,
                    showServerEditor = true,
                    statusMessage = "请先添加一台 VPS 主机",
                )
            }
            return
        }
        val port = portOverride ?: Iperf3RemoteServerCommands.validatePort(state.iperf3ServerPortText)
        if (port == null || !Iperf3RemoteServerCommands.isValidPort(port)) {
            _uiState.update {
                it.copy(statusMessage = "iperf3 端口必须在 1 ~ 65535 之间")
            }
            return
        }
        val openFw = autoOpenFirewallOverride ?: state.iperf3AutoOpenFirewall
        val command = Iperf3RemoteServerCommands.buildCheckAndStartScript(
            port = port,
            autoOpenFirewall = openFw,
        )
        val preset = SshScriptPreset(
            id = Iperf3RemoteServerCommands.PRESET_ID_START,
            name = "开启 iperf3 服务端 ($port)",
            tabTitle = "iperf3 服务端",
            category = SshPresetCategory.NETWORK,
            description = "检测安装状态并在后台守护启动 iperf3 -s -p $port",
            estimatedDurationLabel = "~3 秒",
            commandTemplate = command,
        )
        _uiState.update {
            it.copy(
                iperf3ServerPortText = port.toString(),
                iperf3AutoOpenFirewall = openFw,
                showIperf3ServerDialog = false,
                pendingIperf3InstallPrompt = null,
            )
        }
        executeIperf3ServiceCommand(
            server = server,
            preset = preset,
            command = command,
            port = port,
            autoOpenFirewall = openFw,
            allowHostKeyMismatchOverride = false,
        )
    }

    fun confirmInstallAndStartIperf3Server() {
        val state = _uiState.value
        val prompt = state.pendingIperf3InstallPrompt ?: return
        val server = state.servers.firstOrNull { it.id == prompt.serverId } ?: state.selectedServer
        _uiState.update { it.copy(pendingIperf3InstallPrompt = null) }
        if (server == null) return

        val command = Iperf3RemoteServerCommands.buildInstallAndStartScript(
            distro = prompt.probe.distroFamily,
            isRoot = prompt.probe.isRoot,
            hasDnf = prompt.probe.hasDnf,
            port = prompt.port,
            autoOpenFirewall = prompt.autoOpenFirewall,
        )
        val preset = SshScriptPreset(
            id = Iperf3RemoteServerCommands.PRESET_ID_INSTALL_AND_START,
            name = "安装并开启 iperf3 (${prompt.port})",
            tabTitle = "iperf3 安装与启动",
            category = SshPresetCategory.NETWORK,
            description = "自动安装 iperf3 (${prompt.probe.distroFamily.displayLabel}) 并启动后台服务端",
            estimatedDurationLabel = "~15-45 秒",
            commandTemplate = command,
        )
        executeIperf3ServiceCommand(
            server = server,
            preset = preset,
            command = command,
            port = prompt.port,
            autoOpenFirewall = prompt.autoOpenFirewall,
            allowHostKeyMismatchOverride = false,
        )
    }

    fun dismissIperf3InstallPrompt() {
        _uiState.update { it.copy(pendingIperf3InstallPrompt = null) }
    }

    fun disconnectExternalIperf3Server(portOverride: Int? = null) {
        val state = _uiState.value
        val server = state.selectedServer
        if (server == null) {
            _uiState.update {
                it.copy(
                    showIperf3ServerDialog = false,
                    showServerEditor = true,
                    statusMessage = "请先添加一台 VPS 主机",
                )
            }
            return
        }
        val port = portOverride ?: Iperf3RemoteServerCommands.validatePort(state.iperf3ServerPortText)
        if (port == null || !Iperf3RemoteServerCommands.isValidPort(port)) {
            _uiState.update {
                it.copy(statusMessage = "iperf3 端口必须在 1 ~ 65535 之间")
            }
            return
        }
        val endpointKey = Iperf3EndpointKey(serverId = server.id, port = port)
        _uiState.update { cur ->
            cur.copy(
                iperf3ServerPortText = port.toString(),
                showIperf3ServerDialog = false,
                iperf3Attachments = cur.iperf3Attachments - endpointKey,
                statusMessage = "已断开与「${server.displayName}」端口 $port 外部 iperf3 服务的本地连接（未终止远程进程）",
            )
        }
    }

    fun stopIperf3Server(portOverride: Int? = null) {
        val state = _uiState.value
        val server = state.selectedServer
        if (server == null) {
            _uiState.update {
                it.copy(
                    showIperf3ServerDialog = false,
                    showServerEditor = true,
                    statusMessage = "请先添加一台 VPS 主机",
                )
            }
            return
        }
        val port = portOverride ?: Iperf3RemoteServerCommands.validatePort(state.iperf3ServerPortText)
        if (port == null || !Iperf3RemoteServerCommands.isValidPort(port)) {
            _uiState.update {
                it.copy(statusMessage = "iperf3 端口必须在 1 ~ 65535 之间")
            }
            return
        }
        val endpointKey = Iperf3EndpointKey(serverId = server.id, port = port)
        val attachment = state.iperf3Attachments[endpointKey]
        if (attachment?.isExternalReused == true) {
            disconnectExternalIperf3Server(portOverride = port)
            return
        }
        val ownedInstance = attachment?.ownedInstance
        val command = Iperf3RemoteServerCommands.buildStopScript(
            port = port,
            expectedPid = ownedInstance?.pid,
            expectedStartTime = ownedInstance?.startTime,
        )
        val preset = SshScriptPreset(
            id = Iperf3RemoteServerCommands.PRESET_ID_STOP,
            name = "停止 iperf3 服务端 ($port)",
            tabTitle = "停止 iperf3",
            category = SshPresetCategory.NETWORK,
            description = "仅停止本应用在端口 $port 启动的 iperf3 服务端进程",
            estimatedDurationLabel = "~2 秒",
            commandTemplate = command,
        )
        _uiState.update {
            it.copy(
                iperf3ServerPortText = port.toString(),
                showIperf3ServerDialog = false,
            )
        }
        executeIperf3ServiceCommand(
            server = server,
            preset = preset,
            command = command,
            port = port,
            autoOpenFirewall = state.iperf3AutoOpenFirewall,
            allowHostKeyMismatchOverride = false,
        )
    }

    /**
     * Runs an `iperf3` server utility command (start / install+start / stop) on its own SSH
     * connection, fully isolated from the benchmark pipeline in [executePresetOnServer]:
     * - never cancels or disturbs an in-progress benchmark script (e.g. NodeQuality / YABS);
     * - never touches `isRunning`, the live console stream, or the global running bar;
     * - never appends to `sessionRuns` nor persists a run record into the local history;
     * - never posts foreground-service / completion notifications or in-app completion popups.
     * Only a short [LiteSshUiState.statusMessage] summarises the result.
     */
    private fun executeIperf3ServiceCommand(
        server: SshServerProfile,
        preset: SshScriptPreset,
        command: String,
        port: Int,
        autoOpenFirewall: Boolean,
        allowHostKeyMismatchOverride: Boolean,
        mismatchOverrideServerId: String? = null,
    ) {
        iperf3ServiceJob?.cancel()
        val presetId = preset.id
        val generation = ++iperf3ServiceGeneration
        _uiState.update { it.copy(isIperf3ServiceBusy = true) }

        val job = externalScope.launch {
            try {
                val effectiveMode = server.effectiveConnectionMode
                val selectedExecutor = if (effectiveMode == SshConnectionMode.PANEL_TERMINAL) {
                    resolvePanelTerminalExecutor()
                        ?: throw IllegalStateException("探针终端执行器未就绪，请先在「我的服务器」配置探针面板或切换为「直连 SSH」")
                } else {
                    executor
                }
                val request: SshConnectionRequest = SshJumpHostResolver.buildConnectionRequest(
                    vaultRepository = vaultRepository,
                    server = server,
                    allowHostKeyMismatchOverride = allowHostKeyMismatchOverride,
                    mismatchOverrideServerId = mismatchOverrideServerId,
                    connectionModeOverride = effectiveMode,
                )
                var exitCode: Int? = null
                var output = ""
                selectedExecutor.runCommand(
                    request = request,
                    command = command,
                    autoRespondConfig = SshAutoRespondConfig(enabled = _uiState.value.autoRespondPrompts),
                ).collect { event ->
                    when (event) {
                        is LiteSshExecutionEvent.HostKeyChecked -> {
                            val checkedServerId = event.serverId ?: server.id
                            when (val verification = event.verification) {
                                is HostKeyVerificationResult.FirstUseTrust ->
                                    vaultRepository.updateHostKeyFingerprint(
                                        serverId = checkedServerId,
                                        fingerprintSha256 = verification.hostKey.fingerprintSha256,
                                        algorithm = verification.hostKey.algorithm,
                                    )
                                is HostKeyVerificationResult.KeyChangedWarning ->
                                    vaultRepository.updateHostKeyFingerprint(
                                        serverId = checkedServerId,
                                        fingerprintSha256 = verification.hostKey.fingerprintSha256,
                                        algorithm = verification.hostKey.algorithm,
                                    )
                                is HostKeyVerificationResult.Trusted -> Unit
                            }
                        }
                        LiteSshExecutionEvent.Connected ->
                            vaultRepository.markServerConnected(server.id, clock())
                        is LiteSshExecutionEvent.Completed -> {
                            exitCode = event.exitCode
                            output = event.sanitizedAnsiOutput
                        }
                        else -> Unit
                    }
                }
                handleIperf3ServiceResult(
                    presetId = presetId,
                    server = server,
                    port = port,
                    autoOpenFirewall = autoOpenFirewall,
                    exitCode = exitCode ?: 0,
                    output = output,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (mismatch: SshHostKeyMismatchException) {
                val resolvedMismatchServerId = mismatch.serverId ?: server.id
                val resolvedMismatchAlias = mismatch.serverAlias
                    ?: _uiState.value.servers.firstOrNull { it.id == resolvedMismatchServerId }?.displayName
                    ?: server.displayName
                _uiState.update {
                    it.copy(
                        statusMessage = "检测到主机密钥变更，已阻断 iperf3 服务端操作",
                        pendingHostKeyMismatch = PendingHostKeyMismatchPrompt(
                            serverId = server.id,
                            serverAlias = resolvedMismatchAlias,
                            preset = preset,
                            command = command,
                            expectedFingerprint = mismatch.expectedFingerprint,
                            actualHostKey = mismatch.actualHostKey,
                            mismatchServerId = resolvedMismatchServerId,
                            iperf3Port = port,
                            iperf3AutoOpenFirewall = autoOpenFirewall,
                        ),
                    )
                }
            } catch (t: Throwable) {
                _uiState.update { it.copy(statusMessage = "iperf3 服务端操作失败：${formatFriendlySshError(t)}") }
            } finally {
                if (iperf3ServiceGeneration == generation) {
                    iperf3ServiceJob = null
                    _uiState.update { it.copy(isIperf3ServiceBusy = false) }
                }
            }
        }
        if (iperf3ServiceGeneration == generation && job.isActive) {
            iperf3ServiceJob = job
        }
    }

    private fun handleIperf3ServiceResult(
        presetId: String,
        server: SshServerProfile,
        port: Int,
        autoOpenFirewall: Boolean,
        exitCode: Int,
        output: String,
    ) {
        if (presetId == Iperf3RemoteServerCommands.PRESET_ID_START &&
            exitCode == Iperf3RemoteServerCommands.EXIT_CODE_NOT_INSTALLED
        ) {
            val parsed = Iperf3RemoteServerCommands.parseMissingProbeOutput(output)
            if (parsed != null) {
                _uiState.update { s ->
                    s.copy(
                        statusMessage = "未检测到 iperf3（${parsed.osRelease.displayTitle}），可一键自动安装",
                        pendingIperf3InstallPrompt = PendingIperf3InstallPrompt(
                            serverId = server.id,
                            serverAlias = server.displayName,
                            port = port,
                            autoOpenFirewall = autoOpenFirewall,
                            probe = parsed,
                        ),
                    )
                }
                return
            }
        }
        val endpointKey = Iperf3EndpointKey(serverId = server.id, port = port)
        val isStart = presetId == Iperf3RemoteServerCommands.PRESET_ID_START ||
            presetId == Iperf3RemoteServerCommands.PRESET_ID_INSTALL_AND_START
        if (isStart && exitCode == 0) {
            val startProbe = Iperf3RemoteServerCommands.parseStartResultOutput(output, fallbackPort = port)
            _uiState.update { cur ->
                when (startProbe) {
                    is Iperf3StartProbeResult.StartedByApp -> cur.copy(
                        iperf3Attachments = cur.iperf3Attachments + (
                            endpointKey to Iperf3ServerAttachment(
                                serverId = server.id,
                                serverAlias = server.displayName,
                                port = port,
                                ownership = Iperf3ServiceOwnership.APP_STARTED,
                                ownedInstance = startProbe.instance,
                            )
                        ),
                        statusMessage = "已在「${server.displayName}」开启 iperf3 服务端（端口 $port，PID ${startProbe.instance.pid}）",
                    )
                    is Iperf3StartProbeResult.AlreadyOwnedByApp -> cur.copy(
                        iperf3Attachments = cur.iperf3Attachments + (
                            endpointKey to Iperf3ServerAttachment(
                                serverId = server.id,
                                serverAlias = server.displayName,
                                port = port,
                                ownership = Iperf3ServiceOwnership.APP_STARTED,
                                ownedInstance = startProbe.instance,
                            )
                        ),
                        statusMessage = "「${server.displayName}」端口 $port 已有本应用启动的 iperf3 服务端运行中（PID ${startProbe.instance.pid}）",
                    )
                    is Iperf3StartProbeResult.ReusedExternalService -> cur.copy(
                        iperf3Attachments = cur.iperf3Attachments + (
                            endpointKey to Iperf3ServerAttachment(
                                serverId = server.id,
                                serverAlias = server.displayName,
                                port = port,
                                ownership = Iperf3ServiceOwnership.EXTERNAL_REUSED,
                                ownedInstance = null,
                            )
                        ),
                        statusMessage = "已连接复用「${server.displayName}」端口 $port 已有的外部 iperf3 服务（非本应用启动，仅支持断开本地连接）",
                    )
                    null -> cur.copy(
                        statusMessage = "已在「${server.displayName}」开启 iperf3 服务端（端口 $port）",
                    )
                }
            }
            return
        }
        if (presetId == Iperf3RemoteServerCommands.PRESET_ID_STOP && exitCode == 0) {
            val stopProbe = Iperf3RemoteServerCommands.parseStopResultOutput(output, fallbackPort = port)
            val stopMessage = when (stopProbe?.outcome) {
                Iperf3StopOutcome.STOPPED ->
                    "已停止「${server.displayName}」由本应用启动的 iperf3 服务端（端口 $port${stopProbe.pid?.let { "，PID $it" }.orEmpty()}）"
                Iperf3StopOutcome.ALREADY_STOPPED ->
                    "「${server.displayName}」端口 $port 的本应用 iperf3 服务端已退出，已清理状态记录"
                Iperf3StopOutcome.EXTERNAL_UNTOUCHED ->
                    "「${server.displayName}」端口 $port 运行的是外部 iperf3 服务（非本应用启动），未执行远程终止"
                Iperf3StopOutcome.STALE_PID_MISMATCH ->
                    "检测到「${server.displayName}」端口 $port 记录的 PID 已复用（启动时间不匹配），已拒绝终止并清理旧记录"
                Iperf3StopOutcome.TARGET_MISMATCH,
                Iperf3StopOutcome.METADATA_MISMATCH,
                ->
                    "检测到「${server.displayName}」端口 $port 进程参数或状态元数据不匹配，已拒绝终止以保护其他任务"
                Iperf3StopOutcome.NOT_FOUND ->
                    "「${server.displayName}」端口 $port 未发现由本应用启动的 iperf3 服务端"
                Iperf3StopOutcome.KILL_FAILED,
                null,
                ->
                    "已执行停止「${server.displayName}」的 iperf3 服务端（端口 $port）"
            }
            _uiState.update { cur ->
                cur.copy(
                    iperf3Attachments = cur.iperf3Attachments - endpointKey,
                    statusMessage = stopMessage,
                )
            }
            return
        }
        val message = when {
            isStart && exitCode == Iperf3RemoteServerCommands.EXIT_CODE_PORT_CONFLICT ->
                "端口 $port 已被其他进程占用，请更换端口后重试"
            else -> {
                val action = if (isStart) "开启" else "停止"
                val lastLine = lastMeaningfulOutputLine(output)
                buildString {
                    append("「${server.displayName}」$action iperf3 服务端失败（退出码 $exitCode）")
                    if (lastLine != null) append("：").append(lastLine)
                }
            }
        }
        _uiState.update { it.copy(statusMessage = message) }
    }

    private fun lastMeaningfulOutputLine(output: String): String? =
        output.replace(ANSI_ESCAPE_REGEX, "")
            .lineSequence()
            .map { it.trim() }
            .lastOrNull { it.isNotEmpty() && !Iperf3RemoteServerCommands.isInternalMarkerLine(it) }
            ?.take(120)

    internal fun disposeOwnedScopeForTests() {
        executionJob?.cancel()
        fleetHandoffJob?.cancel()
        elapsedTickerJob?.cancel()
        iperf3ServiceJob?.cancel()
        sftpOpJob?.cancel()
        runCatching { activeSftpHandle?.client?.close() }
        activeSftpHandle = null
        fleetPanelsObserveJob?.cancel()
        probeSyncJob?.cancel()
        baselinesObserveJob?.cancel()
        baselineCompareJob?.cancel()
        detachSessionStdinQueue()
        externalScope.cancel()
    }

    // ── Purchase Baseline & Before-vs-After Comparison (R7) ───────────────────

    fun openSaveBaselineDialog() {
        if (_uiState.value.exportableRuns.isEmpty()) {
            _uiState.update { it.copy(statusMessage = "请先运行至少一次测评脚本后再保存基线") }
            return
        }
        _uiState.update { it.copy(showSaveBaselineDialog = true) }
    }

    fun dismissSaveBaselineDialog() {
        _uiState.update { it.copy(showSaveBaselineDialog = false) }
    }

    fun saveCurrentAsBaseline(
        label: String = "",
        notes: String = "",
    ) {
        val repo = attachedBaselineRepository ?: return
        val runs = _uiState.value.exportableRuns
        if (runs.isEmpty()) return
        val trimmedLabel = label.trim().ifBlank { null }
        val trimmedNotes = notes.trim()
        val capturedAt = clock()
        val newId = idGenerator()
        _uiState.update { it.copy(showSaveBaselineDialog = false) }
        externalScope.launch {
            val snapshot = BaselineSnapshotExtractor.fromSshRuns(
                runs = runs,
                id = newId,
                label = trimmedLabel,
                capturedAtEpochMillis = capturedAt,
            ).copy(notes = trimmedNotes)
            val saved = repo.saveBaseline(snapshot)
            _uiState.update { it.copy(statusMessage = "已保存购入基线「${saved.label}」") }
        }
    }

    fun openBaselineCompareSheet(baselineId: String? = null) {
        val state = _uiState.value
        val runs = state.exportableRuns
        if (runs.isEmpty()) {
            _uiState.update { it.copy(statusMessage = "请先运行至少一次测评脚本后再对比基线") }
            return
        }
        val all = attachedBaselineRepository?.baselinesFlow?.value ?: state.savedBaselines
        val matching = state.matchingBaselines
        val chosen = baselineId?.let { id -> all.firstOrNull { it.id == id } }
            ?: matching.firstOrNull()
            ?: all.firstOrNull()
        if (chosen == null) {
            _uiState.update { it.copy(statusMessage = "暂无已保存的购入基线") }
            return
        }
        baselineCompareJob?.cancel()
        val generation = ++baselineCompareGeneration
        _uiState.update {
            it.copy(
                savedBaselines = all,
                selectedBaselineIdForCompare = chosen.id,
                activeBaselineDiff = null,
            )
        }
        baselineCompareJob = externalScope.launch {
            val currentSnap = BaselineSnapshotExtractor.fromSshRuns(
                runs = runs,
                id = "current_ssh",
                label = "当前实测",
                capturedAtEpochMillis = clock(),
            )
            val diff = BaselineDiffEngine.compare(chosen, currentSnap)
            if (baselineCompareGeneration != generation) return@launch
            _uiState.update {
                it.copy(
                    savedBaselines = all,
                    selectedBaselineIdForCompare = chosen.id,
                    activeBaselineDiff = diff,
                    showBaselineCompareSheet = true,
                )
            }
        }
    }

    fun dismissBaselineCompareSheet() {
        baselineCompareJob?.cancel()
        baselineCompareJob = null
        ++baselineCompareGeneration
        _uiState.update { it.copy(showBaselineCompareSheet = false) }
    }

    fun selectBaselineForComparison(baselineId: String) {
        val state = _uiState.value
        val chosen = state.savedBaselines.firstOrNull { it.id == baselineId } ?: return
        val runs = state.exportableRuns
        if (runs.isEmpty()) return
        baselineCompareJob?.cancel()
        val generation = ++baselineCompareGeneration
        _uiState.update { it.copy(selectedBaselineIdForCompare = chosen.id) }
        baselineCompareJob = externalScope.launch {
            val currentSnap = BaselineSnapshotExtractor.fromSshRuns(
                runs = runs,
                id = "current_ssh",
                label = "当前实测",
                capturedAtEpochMillis = clock(),
            )
            val diff = BaselineDiffEngine.compare(chosen, currentSnap)
            if (baselineCompareGeneration != generation) return@launch
            _uiState.update {
                it.copy(
                    selectedBaselineIdForCompare = chosen.id,
                    activeBaselineDiff = diff,
                )
            }
        }
    }

    fun deleteBaseline(baselineId: String) {
        val repo = attachedBaselineRepository ?: return
        externalScope.launch {
            repo.deleteBaseline(baselineId)
            val remaining = repo.baselinesFlow.value
            val state = _uiState.value
            val nextSelected = state.matchingBaselines.firstOrNull { it.id in remaining.map { r -> r.id } }
                ?: remaining.firstOrNull()
            val runs = state.exportableRuns
            val nextDiff = if (nextSelected != null && runs.isNotEmpty()) {
                val currentSnap = BaselineSnapshotExtractor.fromSshRuns(
                    runs = runs,
                    id = "current_ssh",
                    label = "当前实测",
                    capturedAtEpochMillis = clock(),
                )
                BaselineDiffEngine.compare(nextSelected, currentSnap)
            } else {
                null
            }
            _uiState.update {
                it.copy(
                    savedBaselines = remaining,
                    selectedBaselineIdForCompare = nextSelected?.id,
                    activeBaselineDiff = nextDiff,
                    showBaselineCompareSheet = if (remaining.isEmpty()) false else it.showBaselineCompareSheet,
                    statusMessage = "已删除购入基线",
                )
            }
        }
    }

    /**
     * Executes an isolated one-shot remote command on [profile] (supporting both `DIRECT_SSH` with
     * ProxyJump/TOFU and `PANEL_TERMINAL` via [resolvePanelTerminalExecutor]) without disturbing
     * `isRunning`, `consoleStreamState`, `sessionRuns`, `recentRuns`, or `foregroundServiceController`.
     */
    suspend fun runOneShotCommand(
        profile: SshServerProfile,
        command: String,
        autoRespondPrompts: Boolean = false,
        allowHostKeyMismatchOverride: Boolean = false,
        mismatchOverrideServerId: String? = null,
        connectionModeOverride: SshConnectionMode? = null,
        timeoutMillis: Long = DEFAULT_ONESHOT_COMMAND_TIMEOUT_MILLIS,
    ): Result<SshOneShotCommandResult> {
        val startedAt = clock()
        return try {
            val effectiveMode = connectionModeOverride ?: profile.effectiveConnectionMode
            val selectedExecutor = if (effectiveMode == SshConnectionMode.PANEL_TERMINAL) {
                resolvePanelTerminalExecutor()
                    ?: return Result.failure(
                        IllegalStateException("探针终端执行器未就绪，请先在「我的服务器」配置探针面板或切换为「直连 SSH」"),
                    )
            } else {
                executor
            }
            val request = SshJumpHostResolver.buildConnectionRequest(
                vaultRepository = vaultRepository,
                server = profile,
                allowHostKeyMismatchOverride = allowHostKeyMismatchOverride,
                mismatchOverrideServerId = mismatchOverrideServerId,
                connectionModeOverride = effectiveMode,
            )

            suspend fun collectExecution(): SshOneShotCommandResult {
                var exitCode: Int? = null
                var latestSnapshot: SanitizedBufferSnapshot? = null
                var completedOutput: String? = null
                selectedExecutor.runCommand(
                    request = request,
                    command = command,
                    autoRespondConfig = SshAutoRespondConfig(enabled = autoRespondPrompts),
                ).collect { event ->
                    when (event) {
                        is LiteSshExecutionEvent.HostKeyChecked -> {
                            val checkedServerId = event.serverId ?: profile.id
                            when (val verification = event.verification) {
                                is HostKeyVerificationResult.FirstUseTrust,
                                is HostKeyVerificationResult.KeyChangedWarning,
                                -> vaultRepository.updateHostKeyFingerprint(
                                    serverId = checkedServerId,
                                    fingerprintSha256 = verification.hostKey.fingerprintSha256,
                                    algorithm = verification.hostKey.algorithm,
                                )
                                is HostKeyVerificationResult.Trusted -> Unit
                            }
                        }
                        LiteSshExecutionEvent.Connected -> {
                            vaultRepository.markServerConnected(profile.id, clock())
                        }
                        is LiteSshExecutionEvent.OutputUpdated -> {
                            // Keep only the lazy snapshot reference per 64ms tick to avoid O(N²) concatenation.
                            latestSnapshot = event.bufferSnapshot
                        }
                        is LiteSshExecutionEvent.Completed -> {
                            exitCode = event.exitCode
                            completedOutput = event.sanitizedAnsiOutput
                            latestSnapshot = event.bufferSnapshot
                        }
                        LiteSshExecutionEvent.Connecting,
                        is LiteSshExecutionEvent.AutoResponded,
                        -> Unit
                    }
                }
                val latestOutput = completedOutput ?: latestSnapshot?.fullAnsiText.orEmpty()
                val duration = (clock() - startedAt).coerceAtLeast(0L)
                val plain = NodeQualityReportFormatter.stripAnsiSgrFast(latestOutput)
                    .replace(ANSI_ESCAPE_REGEX, "")
                return SshOneShotCommandResult(
                    serverId = profile.id,
                    serverAlias = profile.displayName,
                    serverHost = profile.host,
                    command = command,
                    sanitizedAnsiOutput = latestOutput,
                    plainOutput = plain,
                    exitCode = exitCode ?: 0,
                    durationMillis = duration,
                    connectionMode = effectiveMode,
                )
            }

            val result = if (timeoutMillis > 0L) {
                withTimeout(timeoutMillis) { collectExecution() }
            } else {
                collectExecution()
            }
            Result.success(result)
        } catch (tce: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Result.failure(tce)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    // ── R6: Lite SFTP File Drawer & Config Editor ─────────────────────────────────────────────

    private fun resolveSftpTransport(): SshSftpTransport? =
        sftpTransportOverride ?: executor.sftpTransport

    fun openSftpDrawer(serverId: String? = null) {
        val state = _uiState.value
        val server = serverId?.let { id -> state.servers.firstOrNull { it.id == id } }
            ?: state.selectedServer
        if (server == null) {
            _uiState.update { it.copy(showServerEditor = true, statusMessage = "请先添加一台 VPS 主机") }
            return
        }
        if (state.selectedServerId != server.id) {
            _uiState.update { it.copy(selectedServerId = server.id) }
        }
        if (!server.canDirectSsh) {
            ++sftpGeneration
            sftpActiveOpKind = SftpOpKind.NONE
            sftpOpJob?.cancel()
            sftpOpJob = null
            closeSftpHandleAsync()
            _uiState.update {
                it.copy(
                    sftpDrawer = SshSftpDrawerState(
                        isOpen = true,
                        serverId = server.id,
                        serverAlias = server.displayName,
                        serverHost = server.host,
                        needsDirectSshCredentials = true,
                        isConnecting = false,
                        isConnected = false,
                        errorMessage = null,
                    ),
                )
            }
            return
        }
        val existingHandle = activeSftpHandle
        if (existingHandle != null && existingHandle.serverId == server.id && existingHandle.client.isConnected) {
            val currentPath = _uiState.value.sftpDrawer.currentPath.ifBlank { existingHandle.client.homeDirectory }
            _uiState.update {
                it.copy(
                    sftpDrawer = it.sftpDrawer.copy(
                        isOpen = true,
                        serverId = server.id,
                        serverAlias = server.displayName,
                        serverHost = server.host,
                        needsDirectSshCredentials = false,
                        isConnecting = false,
                        isConnected = true,
                        errorMessage = null,
                    ),
                )
            }
            sftpListDir(currentPath)
            return
        }

        _uiState.update {
            it.copy(
                sftpDrawer = SshSftpDrawerState(
                    isOpen = true,
                    serverId = server.id,
                    serverAlias = server.displayName,
                    serverHost = server.host,
                    needsDirectSshCredentials = false,
                    isConnecting = true,
                    isConnected = false,
                    currentPath = "/",
                    homePath = "/",
                ),
            )
        }
        connectSftpInternal(
            server = server,
            allowHostKeyMismatchOverride = false,
            mismatchOverrideServerId = null,
        )
    }

    private fun connectSftpInternal(
        server: SshServerProfile,
        allowHostKeyMismatchOverride: Boolean,
        mismatchOverrideServerId: String?,
    ) {
        val transport = resolveSftpTransport()
        if (transport == null) {
            _uiState.update {
                it.copy(
                    sftpDrawer = it.sftpDrawer.copy(
                        isConnecting = false,
                        isConnected = false,
                        errorMessage = "当前传输层不支持 SFTP 会话",
                    ),
                )
            }
            return
        }
        sftpOpJob?.cancel()
        val generation = ++sftpGeneration
        sftpActiveOpKind = SftpOpKind.CONNECT
        _uiState.update {
            it.copy(
                sftpDrawer = it.sftpDrawer.copy(
                    isOpen = true,
                    serverId = server.id,
                    serverAlias = server.displayName,
                    serverHost = server.host,
                    needsDirectSshCredentials = false,
                    isConnecting = true,
                    isConnected = false,
                    errorMessage = null,
                ),
            )
        }

        fun isCurrentSftpConnectTarget(): Boolean {
            val drawer = _uiState.value.sftpDrawer
            return sftpGeneration == generation &&
                drawer.isOpen &&
                drawer.serverId == server.id &&
                !drawer.needsDirectSshCredentials
        }

        val job = externalScope.launch {
            var newClient: SshSftpClient? = null
            try {
                if (!isCurrentSftpConnectTarget()) return@launch
                val request = SshJumpHostResolver.buildConnectionRequest(
                    vaultRepository = vaultRepository,
                    server = server,
                    allowHostKeyMismatchOverride = allowHostKeyMismatchOverride,
                    mismatchOverrideServerId = mismatchOverrideServerId,
                    connectionModeOverride = SshConnectionMode.DIRECT_SSH,
                )
                val observedHostKeys = ArrayList<Pair<HostKeyVerificationResult, String?>>()
                val client = sftpLifecycleMutex.withLock {
                    if (!isCurrentSftpConnectTarget()) return@launch
                    activeSftpHandle?.let { old ->
                        activeSftpHandle = null
                        runCatching { old.client.close() }
                    }
                    transport.openSftpSession(request) { verification, checkedId ->
                        observedHostKeys += verification to checkedId
                    }.also { opened ->
                        newClient = opened
                    }
                }
                if (!isCurrentSftpConnectTarget()) {
                    runCatching { client.close() }
                    newClient = null
                    return@launch
                }
                for ((verification, checkedId) in observedHostKeys) {
                    val targetId = checkedId ?: server.id
                    when (verification) {
                        is HostKeyVerificationResult.FirstUseTrust,
                        is HostKeyVerificationResult.KeyChangedWarning,
                        -> vaultRepository.updateHostKeyFingerprint(
                            serverId = targetId,
                            fingerprintSha256 = verification.hostKey.fingerprintSha256,
                            algorithm = verification.hostKey.algorithm,
                        )
                        is HostKeyVerificationResult.Trusted -> Unit
                    }
                }
                vaultRepository.markServerConnected(server.id, clock())

                val home = client.homeDirectory.ifBlank { "/" }
                val entries = client.listDir(home)

                var committed = false
                sftpLifecycleMutex.withLock {
                    if (isCurrentSftpConnectTarget()) {
                        activeSftpHandle = ActiveSftpHandle(serverId = server.id, client = client)
                        newClient = null
                        committed = true
                    } else {
                        runCatching { client.close() }
                        newClient = null
                    }
                }
                if (!committed) return@launch

                var uiUpdated = false
                _uiState.update { state ->
                    val drawer = state.sftpDrawer
                    val accepted = sftpGeneration == generation &&
                        drawer.isOpen &&
                        drawer.serverId == server.id &&
                        !drawer.needsDirectSshCredentials
                    uiUpdated = accepted
                    if (!accepted) {
                        state
                    } else {
                        state.copy(
                            sftpDrawer = drawer.copy(
                                isConnecting = false,
                                isConnected = true,
                                isLoadingDir = false,
                                homePath = home,
                                currentPath = home,
                                entries = entries,
                                errorMessage = null,
                            ),
                        )
                    }
                }
                if (!uiUpdated) {
                    sftpLifecycleMutex.withLock {
                        val current = activeSftpHandle
                        if (current != null && current.client === client) {
                            activeSftpHandle = null
                            runCatching { client.close() }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                runCatching { newClient?.close() }
                throw ce
            } catch (mismatch: SshHostKeyMismatchException) {
                runCatching { newClient?.close() }
                if (!isCurrentSftpConnectTarget()) return@launch
                val resolvedMismatchServerId = mismatch.serverId ?: server.id
                val resolvedMismatchAlias = mismatch.serverAlias
                    ?: _uiState.value.servers.firstOrNull { it.id == resolvedMismatchServerId }?.displayName
                    ?: server.displayName
                val dummyPreset = SshScriptPreset(
                    id = PRESET_ID_SFTP_SESSION,
                    name = "SFTP 文件连接",
                    tabTitle = "SFTP",
                    category = SshPresetCategory.DIAGNOSTIC,
                    description = "SFTP 文件浏览器与配置编辑",
                    estimatedDurationLabel = "实时",
                    commandTemplate = "",
                )
                _uiState.update {
                    it.copy(
                        sftpDrawer = it.sftpDrawer.copy(
                            isConnecting = false,
                            isConnected = false,
                            errorMessage = "检测到主机密钥变更，已阻断 SFTP 连接",
                        ),
                        pendingHostKeyMismatch = PendingHostKeyMismatchPrompt(
                            serverId = server.id,
                            serverAlias = resolvedMismatchAlias,
                            preset = dummyPreset,
                            command = "",
                            expectedFingerprint = mismatch.expectedFingerprint,
                            actualHostKey = mismatch.actualHostKey,
                            mismatchServerId = resolvedMismatchServerId,
                            isSftpRetry = true,
                        ),
                    )
                }
            } catch (t: Throwable) {
                runCatching { newClient?.close() }
                if (!isCurrentSftpConnectTarget()) return@launch
                val msg = formatSftpError(t, "SFTP 连接失败")
                _uiState.update {
                    it.copy(
                        sftpDrawer = it.sftpDrawer.copy(
                            isConnecting = false,
                            isConnected = false,
                            isLoadingDir = false,
                            errorMessage = msg,
                        ),
                    )
                }
            }
        }
        if (sftpGeneration == generation && job.isActive) {
            sftpOpJob = job
        }
    }

    fun dismissSftpDrawer() {
        ++sftpGeneration
        sftpActiveOpKind = SftpOpKind.NONE
        sftpOpJob?.cancel()
        sftpOpJob = null
        closeSftpHandleAsync()
        _uiState.update { it.copy(sftpDrawer = SshSftpDrawerState()) }
    }

    private fun closeSftpHandleAsync() {
        val prev = activeSftpHandle
        activeSftpHandle = null
        if (prev != null) {
            externalScope.launch(Dispatchers.IO) {
                sftpLifecycleMutex.withLock {
                    runCatching { prev.client.close() }
                }
            }
        }
    }

    fun sftpRefreshCurrentDir() {
        val currentPath = _uiState.value.sftpDrawer.currentPath.ifBlank { "." }
        sftpListDir(currentPath)
    }

    fun sftpNavigateUp() {
        val current = _uiState.value.sftpDrawer.currentPath
        val parent = JschSftpClient.parentDirectory(current)
        if (parent != current || current == "/") {
            sftpListDir(parent)
        }
    }

    private fun isSftpTransferInFlight(): Boolean =
        (sftpActiveOpKind == SftpOpKind.WRITING || sftpActiveOpKind == SftpOpKind.DOWNLOADING) &&
            sftpOpJob?.isActive == true

    private fun rejectIfSftpWriteInFlight(
        unusedStreamToClose: InputStream? = null,
        unusedOutputToClose: OutputStream? = null,
    ): Boolean {
        if (!isSftpTransferInFlight()) return false
        if (unusedStreamToClose != null) {
            runCatching { unusedStreamToClose.close() }
        }
        if (unusedOutputToClose != null) {
            runCatching { unusedOutputToClose.close() }
        }
        val busyMessage = if (sftpActiveOpKind == SftpOpKind.DOWNLOADING) {
            "当前正在下载文件，请等待完成后再操作"
        } else {
            "当前正在写入/上传文件，请等待完成后再操作"
        }
        _uiState.update {
            it.copy(
                sftpDrawer = it.sftpDrawer.copy(
                    errorMessage = busyMessage,
                ),
            )
        }
        return true
    }

    fun sftpListDir(path: String) {
        val handle = activeSftpHandle
        if (handle == null || !handle.client.isConnected) {
            _uiState.update {
                it.copy(
                    sftpDrawer = it.sftpDrawer.copy(
                        isConnected = false,
                        errorMessage = "SFTP 连接已断开，请重新连接",
                    ),
                )
            }
            return
        }
        if (rejectIfSftpWriteInFlight()) return
        sftpOpJob?.cancel()
        val generation = ++sftpGeneration
        sftpActiveOpKind = SftpOpKind.LIST_DIR
        _uiState.update {
            it.copy(
                sftpDrawer = it.sftpDrawer.copy(
                    isLoadingDir = true,
                    isOperating = false,
                    openFile = it.sftpDrawer.openFile?.copy(isSaving = false),
                    errorMessage = null,
                ),
            )
        }
        val job = externalScope.launch {
            var completedNormally = false
            try {
                val targetPath = JschSftpClient.normalizeRemoteDirPath(path, handle.client.homeDirectory)
                val entries = handle.client.listDir(targetPath)
                if (sftpGeneration != generation) return@launch
                _uiState.update {
                    it.copy(
                        sftpDrawer = it.sftpDrawer.copy(
                            isLoadingDir = false,
                            currentPath = targetPath,
                            entries = entries,
                            errorMessage = null,
                        ),
                    )
                }
                completedNormally = true
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (sftpGeneration != generation) return@launch
                _uiState.update {
                    it.copy(
                        sftpDrawer = it.sftpDrawer.copy(
                            isLoadingDir = false,
                            isConnected = handle.client.isConnected,
                            errorMessage = formatSftpError(t, "读取目录失败"),
                        ),
                    )
                }
                completedNormally = true
            } finally {
                if (!completedNormally) {
                    _uiState.update { state ->
                        if (state.sftpDrawer.isLoadingDir &&
                            (sftpGeneration == generation || sftpActiveOpKind != SftpOpKind.LIST_DIR)
                        ) {
                            state.copy(sftpDrawer = state.sftpDrawer.copy(isLoadingDir = false))
                        } else {
                            state
                        }
                    }
                }
            }
        }
        if (sftpGeneration == generation && job.isActive) {
            sftpOpJob = job
        }
    }

    fun sftpOpenQuickShortcut(shortcut: SshSftpQuickShortcut) {
        val handle = activeSftpHandle
        if (handle == null || !handle.client.isConnected) {
            _uiState.update {
                it.copy(
                    sftpDrawer = it.sftpDrawer.copy(
                        isConnected = false,
                        errorMessage = "SFTP 连接已断开，请重新连接",
                    ),
                )
            }
            return
        }
        val currentDir = _uiState.value.sftpDrawer.currentPath.ifBlank { handle.client.homeDirectory }
        val resolvedPath = if (shortcut.path.startsWith("/")) {
            shortcut.path
        } else {
            JschSftpClient.joinRemotePath(currentDir, shortcut.path)
        }
        if (shortcut.isDirectory) {
            sftpListDir(resolvedPath)
        } else {
            sftpOpenFile(remotePath = resolvedPath, preferEditMode = shortcut.preferEditMode)
        }
    }

    fun sftpOpenFile(
        remotePath: String,
        preferEditMode: Boolean = false,
    ) {
        val handle = activeSftpHandle
        if (handle == null || !handle.client.isConnected) {
            _uiState.update {
                it.copy(
                    sftpDrawer = it.sftpDrawer.copy(
                        isConnected = false,
                        errorMessage = "SFTP 连接已断开，请重新连接",
                    ),
                )
            }
            return
        }
        if (rejectIfSftpWriteInFlight()) return
        sftpOpJob?.cancel()
        val generation = ++sftpGeneration
        sftpActiveOpKind = SftpOpKind.READ_FILE
        _uiState.update {
            it.copy(
                sftpDrawer = it.sftpDrawer.copy(
                    isLoadingDir = false,
                    isOperating = true,
                    openFile = it.sftpDrawer.openFile?.copy(isSaving = false),
                    errorMessage = null,
                ),
            )
        }
        val job = externalScope.launch {
            var completedNormally = false
            try {
                val maxBytes = if (preferEditMode) {
                    SshSftpClient.MAX_EDITABLE_BYTES
                } else {
                    SshSftpClient.DEFAULT_PREVIEW_MAX_BYTES
                }
                val content = handle.client.readTextPreview(
                    remotePath = remotePath,
                    maxBytes = maxBytes,
                    tailIfLarger = !preferEditMode,
                )
                val fileName = content.remotePath.substringAfterLast('/').ifBlank { content.remotePath }
                val bakCandidatePath = if (isValidBakBackupFileName(fileName)) null else "${content.remotePath}.bak"
                val hasBak = if (bakCandidatePath != null) {
                    _uiState.value.sftpDrawer.entries.any { !it.isDirectory && it.fullPath == bakCandidatePath } ||
                        runCatching { handle.client.fileExists(bakCandidatePath) }.getOrDefault(false)
                } else {
                    false
                }
                if (sftpGeneration != generation) return@launch
                val enterEdit = preferEditMode && content.canEdit
                _uiState.update {
                    it.copy(
                        sftpDrawer = it.sftpDrawer.copy(
                            isOperating = false,
                            operatingLabel = null,
                            openFile = SshSftpOpenFileState(
                                remotePath = content.remotePath,
                                fileName = fileName,
                                originalText = content.text,
                                editedText = content.text,
                                totalBytes = content.totalBytes,
                                readBytes = content.readBytes,
                                isTruncatedFromHead = content.isTruncatedFromHead,
                                isBinaryDetected = content.isBinaryDetected,
                                canEdit = content.canEdit,
                                isEditMode = enterEdit,
                                hasBakBackup = hasBak,
                            ),
                            errorMessage = null,
                        ),
                    )
                }
                completedNormally = true
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (sftpGeneration != generation) return@launch
                _uiState.update {
                    it.copy(
                        sftpDrawer = it.sftpDrawer.copy(
                            isOperating = false,
                            isConnected = handle.client.isConnected,
                            errorMessage = formatSftpError(t, "打开文件失败"),
                        ),
                    )
                }
                completedNormally = true
            } finally {
                if (!completedNormally && sftpGeneration == generation) {
                    _uiState.update { state ->
                        if (state.sftpDrawer.isOperating) {
                            state.copy(sftpDrawer = state.sftpDrawer.copy(isOperating = false))
                        } else {
                            state
                        }
                    }
                }
            }
        }
        if (sftpGeneration == generation && job.isActive) {
            sftpOpJob = job
        }
    }

    fun sftpEnterEditMode() {
        _uiState.update { state ->
            val file = state.sftpDrawer.openFile ?: return@update state
            if (!file.canEdit) return@update state
            state.copy(
                sftpDrawer = state.sftpDrawer.copy(
                    openFile = file.copy(isEditMode = true),
                ),
            )
        }
    }

    fun sftpUpdateEditorContent(text: String) {
        _uiState.update { state ->
            val file = state.sftpDrawer.openFile ?: return@update state
            state.copy(
                sftpDrawer = state.sftpDrawer.copy(
                    openFile = file.copy(editedText = text),
                ),
            )
        }
    }

    fun sftpSaveFileWithBak() {
        val handle = activeSftpHandle
        val openFile = _uiState.value.sftpDrawer.openFile
        if (handle == null || !handle.client.isConnected || openFile == null) {
            _uiState.update {
                it.copy(
                    sftpDrawer = it.sftpDrawer.copy(
                        errorMessage = "当前没有可保存的打开文件或 SFTP 已断开",
                    ),
                )
            }
            return
        }
        if (!openFile.canEdit) {
            _uiState.update {
                it.copy(
                    sftpDrawer = it.sftpDrawer.copy(
                        errorMessage = "该文件为二进制或截断预览文件，不可直接覆写保存",
                    ),
                )
            }
            return
        }
        if (rejectIfSftpWriteInFlight()) return
        sftpOpJob?.cancel()
        val generation = ++sftpGeneration
        sftpActiveOpKind = SftpOpKind.WRITING
        sftpActiveSaveGeneration = generation
        _uiState.update {
            it.copy(
                sftpDrawer = it.sftpDrawer.copy(
                    isLoadingDir = false,
                    isOperating = true,
                    openFile = openFile.copy(isSaving = true),
                    errorMessage = null,
                ),
            )
        }
        val job = externalScope.launch {
            var completedNormally = false
            try {
                val payload = openFile.editedText.toByteArray(StandardCharsets.UTF_8)
                val result = handle.client.writeWithBakBackup(
                    remotePath = openFile.remotePath,
                    content = payload,
                    createBackupIfExists = true,
                )
                val parentDir = JschSftpClient.parentDirectory(openFile.remotePath)
                val refreshedEntries = if (parentDir == _uiState.value.sftpDrawer.currentPath) {
                    runCatching { handle.client.listDir(parentDir) }.getOrNull()
                } else {
                    null
                }
                if (sftpGeneration != generation) return@launch
                val backupNotice = if (result.backupCreated && result.backupPath != null) {
                    "已保存 ${openFile.fileName}，原配置已自动备份至 ${result.backupPath}"
                } else {
                    "已保存新文件 ${openFile.fileName}"
                }
                _uiState.update { state ->
                    val currentFile = state.sftpDrawer.openFile
                    state.copy(
                        statusMessage = backupNotice,
                        sftpDrawer = state.sftpDrawer.copy(
                            isOperating = false,
                            operatingLabel = null,
                            entries = refreshedEntries ?: state.sftpDrawer.entries,
                            lastBackupBanner = backupNotice,
                            openFile = currentFile?.copy(
                                originalText = openFile.editedText,
                                editedText = openFile.editedText,
                                totalBytes = result.bytesWritten,
                                readBytes = result.bytesWritten,
                                isSaving = false,
                                hasBakBackup = currentFile.hasBakBackup || result.backupCreated,
                            ),
                            errorMessage = null,
                        ),
                    )
                }
                completedNormally = true
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (sftpGeneration != generation) return@launch
                _uiState.update { state ->
                    state.copy(
                        sftpDrawer = state.sftpDrawer.copy(
                            isOperating = false,
                            isConnected = handle.client.isConnected,
                            openFile = state.sftpDrawer.openFile?.copy(isSaving = false),
                            errorMessage = formatSftpError(t, "保存配置文件失败"),
                        ),
                    )
                }
                completedNormally = true
            } finally {
                if (sftpGeneration == generation) {
                    sftpActiveOpKind = SftpOpKind.NONE
                }
                if (!completedNormally) {
                    _uiState.update { state ->
                        val currentOpenFile = state.sftpDrawer.openFile
                        val resetOpenFile = if (currentOpenFile != null &&
                            currentOpenFile.isSaving &&
                            sftpActiveSaveGeneration == generation
                        ) {
                            currentOpenFile.copy(isSaving = false)
                        } else {
                            null
                        }
                        val shouldResetOperating = state.sftpDrawer.isOperating &&
                            (sftpGeneration == generation || sftpActiveOpKind != SftpOpKind.WRITING)
                        if (resetOpenFile == null && !shouldResetOperating) {
                            state
                        } else {
                            state.copy(
                                sftpDrawer = state.sftpDrawer.copy(
                                    isOperating = if (shouldResetOperating) false else state.sftpDrawer.isOperating,
                                    openFile = resetOpenFile ?: currentOpenFile,
                                ),
                            )
                        }
                    }
                }
            }
        }
        if (sftpGeneration == generation && job.isActive) {
            sftpOpJob = job
        }
    }

    fun sftpUploadStream(
        fileName: String,
        inputStream: InputStream,
    ) {
        val handle = activeSftpHandle
        if (handle == null || !handle.client.isConnected) {
            runCatching { inputStream.close() }
            _uiState.update {
                it.copy(
                    sftpDrawer = it.sftpDrawer.copy(
                        isConnected = false,
                        errorMessage = "SFTP 连接已断开，请重新连接",
                    ),
                )
            }
            return
        }
        val cleanName = fileName.trim()
            .replace('/', '_')
            .replace('\\', '_')
            .takeIf { it.isNotEmpty() && it != "." && it != ".." }
        if (cleanName == null) {
            runCatching { inputStream.close() }
            _uiState.update {
                it.copy(
                    sftpDrawer = it.sftpDrawer.copy(errorMessage = "上传文件名无效"),
                )
            }
            return
        }
        val currentDir = _uiState.value.sftpDrawer.currentPath.ifBlank { handle.client.homeDirectory }
        val targetPath = JschSftpClient.joinRemotePath(currentDir, cleanName)
        if (rejectIfSftpWriteInFlight(unusedStreamToClose = inputStream)) return
        sftpOpJob?.cancel()
        val generation = ++sftpGeneration
        sftpActiveOpKind = SftpOpKind.WRITING
        _uiState.update {
            it.copy(
                sftpDrawer = it.sftpDrawer.copy(
                    isLoadingDir = false,
                    isOperating = true,
                    openFile = it.sftpDrawer.openFile?.copy(isSaving = false),
                    errorMessage = null,
                ),
            )
        }
        val job = externalScope.launch {
            var completedNormally = false
            try {
                val uploadedBytes = inputStream.use { stream ->
                    handle.client.uploadStream(
                        remotePath = targetPath,
                        inputStream = stream,
                        overwrite = true,
                    )
                }
                val refreshed = runCatching { handle.client.listDir(currentDir) }.getOrNull()
                if (sftpGeneration != generation) return@launch
                val msg = "已上传 $cleanName (${formatByteSizeCompact(uploadedBytes)}) 至 $currentDir"
                _uiState.update {
                    it.copy(
                        statusMessage = msg,
                        sftpDrawer = it.sftpDrawer.copy(
                            isOperating = false,
                            entries = refreshed ?: it.sftpDrawer.entries,
                            lastBackupBanner = msg,
                            errorMessage = null,
                        ),
                    )
                }
                completedNormally = true
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (sftpGeneration != generation) return@launch
                _uiState.update {
                    it.copy(
                        sftpDrawer = it.sftpDrawer.copy(
                            isOperating = false,
                            isConnected = handle.client.isConnected,
                            errorMessage = formatSftpError(t, "上传文件失败"),
                        ),
                    )
                }
                completedNormally = true
            } finally {
                if (sftpGeneration == generation) {
                    sftpActiveOpKind = SftpOpKind.NONE
                }
                if (!completedNormally && sftpGeneration == generation) {
                    _uiState.update { state ->
                        if (state.sftpDrawer.isOperating) {
                            state.copy(sftpDrawer = state.sftpDrawer.copy(isOperating = false))
                        } else {
                            state
                        }
                    }
                }
            }
        }
        job.invokeOnCompletion { throwable ->
            if (throwable != null) {
                runCatching { inputStream.close() }
            }
        }
        if (sftpGeneration == generation && job.isActive) {
            sftpOpJob = job
        }
    }

    fun sftpCreateDirectory(folderName: String) {
        val handle = activeSftpHandle
        if (handle == null || !handle.client.isConnected) {
            _uiState.update {
                it.copy(
                    sftpDrawer = it.sftpDrawer.copy(
                        isConnected = false,
                        errorMessage = "SFTP 连接已断开，请重新连接",
                    ),
                )
            }
            return
        }
        val cleanName = folderName.trim().trim('/')
        if (cleanName.isEmpty() || cleanName == "." || cleanName == ".." || cleanName.contains('/')) {
            _uiState.update {
                it.copy(sftpDrawer = it.sftpDrawer.copy(errorMessage = "目录名称无效"))
            }
            return
        }
        val currentDir = _uiState.value.sftpDrawer.currentPath.ifBlank { handle.client.homeDirectory }
        val targetPath = JschSftpClient.joinRemotePath(currentDir, cleanName)
        if (rejectIfSftpWriteInFlight()) return
        sftpOpJob?.cancel()
        val generation = ++sftpGeneration
        sftpActiveOpKind = SftpOpKind.WRITING
        _uiState.update {
            it.copy(
                sftpDrawer = it.sftpDrawer.copy(
                    isLoadingDir = false,
                    isOperating = true,
                    openFile = it.sftpDrawer.openFile?.copy(isSaving = false),
                    errorMessage = null,
                ),
            )
        }
        val job = externalScope.launch {
            var completedNormally = false
            try {
                handle.client.mkdir(targetPath)
                val refreshed = handle.client.listDir(currentDir)
                if (sftpGeneration != generation) return@launch
                _uiState.update {
                    it.copy(
                        statusMessage = "已新建目录 $cleanName",
                        sftpDrawer = it.sftpDrawer.copy(
                            isOperating = false,
                            entries = refreshed,
                            errorMessage = null,
                        ),
                    )
                }
                completedNormally = true
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (sftpGeneration != generation) return@launch
                _uiState.update {
                    it.copy(
                        sftpDrawer = it.sftpDrawer.copy(
                            isOperating = false,
                            isConnected = handle.client.isConnected,
                            errorMessage = formatSftpError(t, "创建目录失败"),
                        ),
                    )
                }
                completedNormally = true
            } finally {
                if (sftpGeneration == generation) {
                    sftpActiveOpKind = SftpOpKind.NONE
                }
                if (!completedNormally && sftpGeneration == generation) {
                    _uiState.update { state ->
                        if (state.sftpDrawer.isOperating) {
                            state.copy(sftpDrawer = state.sftpDrawer.copy(isOperating = false))
                        } else {
                            state
                        }
                    }
                }
            }
        }
        if (sftpGeneration == generation && job.isActive) {
            sftpOpJob = job
        }
    }

    fun sftpDeleteEntry(entry: SshSftpEntry) {
        val handle = activeSftpHandle
        if (handle == null || !handle.client.isConnected) {
            _uiState.update {
                it.copy(
                    sftpDrawer = it.sftpDrawer.copy(
                        isConnected = false,
                        errorMessage = "SFTP 连接已断开，请重新连接",
                    ),
                )
            }
            return
        }
        val currentDir = _uiState.value.sftpDrawer.currentPath.ifBlank { handle.client.homeDirectory }
        if (rejectIfSftpWriteInFlight()) return
        sftpOpJob?.cancel()
        val generation = ++sftpGeneration
        sftpActiveOpKind = SftpOpKind.WRITING
        _uiState.update {
            it.copy(
                sftpDrawer = it.sftpDrawer.copy(
                    isLoadingDir = false,
                    isOperating = true,
                    openFile = it.sftpDrawer.openFile?.copy(isSaving = false),
                    errorMessage = null,
                ),
            )
        }
        val job = externalScope.launch {
            var completedNormally = false
            try {
                handle.client.delete(entry.fullPath, isDirectory = entry.isDirectory && !entry.isSymlink)
                val refreshed = handle.client.listDir(currentDir)
                if (sftpGeneration != generation) return@launch
                _uiState.update {
                    it.copy(
                        statusMessage = "已删除 ${entry.name}",
                        sftpDrawer = it.sftpDrawer.copy(
                            isOperating = false,
                            operatingLabel = null,
                            entries = refreshed,
                            openFile = it.sftpDrawer.openFile
                                ?.takeUnless { f -> f.remotePath == entry.fullPath }
                                ?.let { f ->
                                    if ("${f.remotePath}.bak" == entry.fullPath) {
                                        f.copy(hasBakBackup = false)
                                    } else {
                                        f
                                    }
                                },
                            errorMessage = null,
                        ),
                    )
                }
                completedNormally = true
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (sftpGeneration != generation) return@launch
                _uiState.update {
                    it.copy(
                        sftpDrawer = it.sftpDrawer.copy(
                            isOperating = false,
                            isConnected = handle.client.isConnected,
                            errorMessage = formatSftpError(t, "删除失败"),
                        ),
                    )
                }
                completedNormally = true
            } finally {
                if (sftpGeneration == generation) {
                    sftpActiveOpKind = SftpOpKind.NONE
                }
                if (!completedNormally && sftpGeneration == generation) {
                    _uiState.update { state ->
                        if (state.sftpDrawer.isOperating) {
                            state.copy(sftpDrawer = state.sftpDrawer.copy(isOperating = false))
                        } else {
                            state
                        }
                    }
                }
            }
        }
        if (sftpGeneration == generation && job.isActive) {
            sftpOpJob = job
        }
    }

    fun sftpDownloadFileToStream(
        remotePath: String,
        fileName: String,
        outputStream: OutputStream,
        onFailureCleanup: () -> Unit = {},
    ) {
        val cleanedUp = AtomicBoolean(false)
        fun cleanupOnce() {
            if (cleanedUp.compareAndSet(false, true)) {
                runCatching { onFailureCleanup() }
            }
        }

        val handle = activeSftpHandle
        if (handle == null || !handle.client.isConnected) {
            runCatching { outputStream.close() }
            cleanupOnce()
            _uiState.update {
                it.copy(
                    sftpDrawer = it.sftpDrawer.copy(
                        isConnected = false,
                        errorMessage = "SFTP 连接已断开，请重新连接",
                    ),
                )
            }
            return
        }
        val cleanRemotePath = remotePath.trim()
        if (cleanRemotePath.isEmpty()) {
            runCatching { outputStream.close() }
            cleanupOnce()
            _uiState.update {
                it.copy(
                    sftpDrawer = it.sftpDrawer.copy(errorMessage = "下载文件路径无效"),
                )
            }
            return
        }
        if (rejectIfSftpWriteInFlight(unusedOutputToClose = outputStream)) {
            cleanupOnce()
            return
        }
        val displayName = fileName.trim().ifBlank {
            cleanRemotePath.substringAfterLast('/').ifBlank { "remote_file" }
        }
        sftpOpJob?.cancel()
        val generation = ++sftpGeneration
        sftpActiveOpKind = SftpOpKind.DOWNLOADING
        _uiState.update {
            it.copy(
                sftpDrawer = it.sftpDrawer.copy(
                    isLoadingDir = false,
                    isOperating = true,
                    operatingLabel = "正在下载 $displayName…",
                    openFile = it.sftpDrawer.openFile?.copy(isSaving = false),
                    errorMessage = null,
                ),
            )
        }
        val job = externalScope.launch {
            var completedNormally = false
            try {
                val downloadedBytes = outputStream.use { out ->
                    handle.client.downloadToStream(
                        remotePath = cleanRemotePath,
                        output = out,
                    )
                }
                if (sftpGeneration != generation) {
                    cleanupOnce()
                    return@launch
                }
                val msg = "已保存 $displayName (${formatByteSizeCompact(downloadedBytes)}) 到本地"
                _uiState.update {
                    it.copy(
                        statusMessage = msg,
                        sftpDrawer = it.sftpDrawer.copy(
                            isOperating = false,
                            operatingLabel = null,
                            lastBackupBanner = msg,
                            errorMessage = null,
                        ),
                    )
                }
                completedNormally = true
            } catch (ce: CancellationException) {
                cleanupOnce()
                throw ce
            } catch (t: Throwable) {
                cleanupOnce()
                if (sftpGeneration != generation) return@launch
                _uiState.update {
                    it.copy(
                        sftpDrawer = it.sftpDrawer.copy(
                            isOperating = false,
                            operatingLabel = null,
                            isConnected = handle.client.isConnected,
                            errorMessage = formatSftpError(t, "下载文件失败"),
                        ),
                    )
                }
                completedNormally = true
            } finally {
                if (sftpGeneration == generation) {
                    sftpActiveOpKind = SftpOpKind.NONE
                }
                if (!completedNormally && sftpGeneration == generation) {
                    _uiState.update { state ->
                        if (state.sftpDrawer.isOperating) {
                            state.copy(
                                sftpDrawer = state.sftpDrawer.copy(
                                    isOperating = false,
                                    operatingLabel = null,
                                ),
                            )
                        } else {
                            state
                        }
                    }
                }
            }
        }
        job.invokeOnCompletion { throwable ->
            if (throwable != null) {
                runCatching { outputStream.close() }
                cleanupOnce()
            }
        }
        if (sftpGeneration == generation && job.isActive) {
            sftpOpJob = job
        }
    }

    fun sftpRollbackFromBak(remotePath: String) {
        val handle = activeSftpHandle
        if (handle == null || !handle.client.isConnected) {
            _uiState.update {
                it.copy(
                    sftpDrawer = it.sftpDrawer.copy(
                        isConnected = false,
                        errorMessage = "SFTP 连接已断开，请重新连接",
                    ),
                )
            }
            return
        }
        val cleanRemotePath = remotePath.trim()
        if (cleanRemotePath.isEmpty()) {
            _uiState.update {
                it.copy(sftpDrawer = it.sftpDrawer.copy(errorMessage = "回滚目标路径无效"))
            }
            return
        }
        if (rejectIfSftpWriteInFlight()) return
        sftpOpJob?.cancel()
        val generation = ++sftpGeneration
        sftpActiveOpKind = SftpOpKind.WRITING
        val targetDisplayName = cleanRemotePath.removeSuffix(".bak").substringAfterLast('/').ifBlank { cleanRemotePath }
        _uiState.update {
            it.copy(
                sftpDrawer = it.sftpDrawer.copy(
                    isLoadingDir = false,
                    isOperating = true,
                    operatingLabel = "正在从 .bak 回滚 $targetDisplayName…",
                    openFile = it.sftpDrawer.openFile?.copy(isSaving = false),
                    errorMessage = null,
                ),
            )
        }
        val job = externalScope.launch {
            var completedNormally = false
            try {
                val result = handle.client.rollbackFromBak(remotePath = cleanRemotePath)
                val targetParentDir = JschSftpClient.parentDirectory(result.targetPath)
                val refreshedEntries = if (targetParentDir == _uiState.value.sftpDrawer.currentPath) {
                    runCatching { handle.client.listDir(targetParentDir) }.getOrNull()
                } else {
                    null
                }
                val currentOpen = _uiState.value.sftpDrawer.openFile
                val shouldRefreshOpenFile = currentOpen != null && (
                    currentOpen.remotePath == result.targetPath ||
                        currentOpen.remotePath == result.backupPath
                    )
                val reloadedContent = if (shouldRefreshOpenFile) {
                    runCatching {
                        handle.client.readTextPreview(
                            remotePath = result.targetPath,
                            maxBytes = SshSftpClient.MAX_EDITABLE_BYTES,
                            tailIfLarger = false,
                        )
                    }.getOrElse {
                        runCatching {
                            handle.client.readTextPreview(
                                remotePath = result.targetPath,
                                maxBytes = SshSftpClient.DEFAULT_PREVIEW_MAX_BYTES,
                                tailIfLarger = true,
                            )
                        }.getOrNull()
                    }
                } else {
                    null
                }
                if (sftpGeneration != generation) return@launch
                val restoredName = result.targetPath.substringAfterLast('/').ifBlank { result.targetPath }
                val backupName = result.backupPath.substringAfterLast('/').ifBlank { result.backupPath }
                val msg = "已从 $backupName 回滚恢复 $restoredName（${formatByteSizeCompact(result.bytesRestored)}）"
                _uiState.update { state ->
                    val activeOpen = state.sftpDrawer.openFile
                    val nextOpen = if (reloadedContent != null && activeOpen != null &&
                        (activeOpen.remotePath == result.targetPath || activeOpen.remotePath == result.backupPath)
                    ) {
                        val keepEditMode = activeOpen.remotePath == result.targetPath &&
                            activeOpen.isEditMode &&
                            reloadedContent.canEdit
                        SshSftpOpenFileState(
                            remotePath = reloadedContent.remotePath,
                            fileName = restoredName,
                            originalText = reloadedContent.text,
                            editedText = reloadedContent.text,
                            totalBytes = reloadedContent.totalBytes,
                            readBytes = reloadedContent.readBytes,
                            isTruncatedFromHead = reloadedContent.isTruncatedFromHead,
                            isBinaryDetected = reloadedContent.isBinaryDetected,
                            canEdit = reloadedContent.canEdit,
                            isEditMode = keepEditMode,
                            isSaving = false,
                            hasBakBackup = result.backupPreserved,
                        )
                    } else {
                        activeOpen
                    }
                    state.copy(
                        statusMessage = msg,
                        sftpDrawer = state.sftpDrawer.copy(
                            isOperating = false,
                            operatingLabel = null,
                            entries = refreshedEntries ?: state.sftpDrawer.entries,
                            openFile = nextOpen,
                            lastBackupBanner = msg,
                            errorMessage = null,
                        ),
                    )
                }
                completedNormally = true
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (sftpGeneration != generation) return@launch
                _uiState.update {
                    it.copy(
                        sftpDrawer = it.sftpDrawer.copy(
                            isOperating = false,
                            operatingLabel = null,
                            isConnected = handle.client.isConnected,
                            errorMessage = formatSftpError(t, "从 .bak 回滚失败"),
                        ),
                    )
                }
                completedNormally = true
            } finally {
                if (sftpGeneration == generation) {
                    sftpActiveOpKind = SftpOpKind.NONE
                }
                if (!completedNormally && sftpGeneration == generation) {
                    _uiState.update { state ->
                        if (state.sftpDrawer.isOperating) {
                            state.copy(
                                sftpDrawer = state.sftpDrawer.copy(
                                    isOperating = false,
                                    operatingLabel = null,
                                ),
                            )
                        } else {
                            state
                        }
                    }
                }
            }
        }
        if (sftpGeneration == generation && job.isActive) {
            sftpOpJob = job
        }
    }

    fun sftpCloseFileViewer() {
        _uiState.update {
            it.copy(sftpDrawer = it.sftpDrawer.copy(openFile = null, errorMessage = null))
        }
    }

    fun sftpClearError() {
        _uiState.update {
            it.copy(sftpDrawer = it.sftpDrawer.copy(errorMessage = null))
        }
    }

    fun sftpReportError(message: String) {
        val trimmed = message.trim()
        if (trimmed.isEmpty()) return
        _uiState.update {
            it.copy(sftpDrawer = it.sftpDrawer.copy(errorMessage = trimmed))
        }
    }

    private fun formatSftpError(t: Throwable, fallbackPrefix: String): String {
        if (t is SshSftpException) {
            return t.message ?: fallbackPrefix
        }
        return "$fallbackPrefix：${formatFriendlySshError(t)}"
    }

    private fun formatByteSizeCompact(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0)
        else -> String.format(java.util.Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
    }

    private fun resolvePanelTerminalExecutor(): LiteSshExecutor? =
        panelTerminalExecutorOverride ?: defaultPanelTerminalExecutor

    private fun executePresetOnServer(
        server: SshServerProfile,
        preset: SshScriptPreset,
        command: String,
        allowHostKeyMismatchOverride: Boolean,
        mismatchOverrideServerId: String? = null,
        connectionModeOverride: SshConnectionMode? = null,
        interactiveShell: Boolean = false,
    ) {
        val currentRunGeneration = ++runGenerationCounter
        executionJob?.cancel()
        detachSessionStdinQueue()
        elapsedTickerJob?.cancel()

        val effectiveMode = connectionModeOverride ?: server.effectiveConnectionMode
        val startedAt = clock()
        latestOutputTimestampMillis = null
        val autoRespondEnabled = !interactiveShell && _uiState.value.autoRespondPrompts
        val initialProgress = SshStageDetector.detect(
            presetId = preset.id,
            command = command,
            sanitizedOutput = "",
            isConnecting = true,
            startedAtEpochMillis = startedAt,
            lastOutputEpochMillis = null,
            nowEpochMillis = startedAt,
            silenceThresholdMillis = silenceThresholdMillis,
        )

        lastForegroundNotifyMillis = 0L
        lastForegroundStatusLine = ""

        _consoleStreamState.value = SshConsoleStreamState(
            runGeneration = currentRunGeneration,
            bufferSnapshot = SanitizedBufferSnapshot.EMPTY,
            serverHost = server.host,
        )

        _uiState.update {
            it.copy(
                isRunning = true,
                isInteractiveSession = interactiveShell,
                activeConnectionMode = effectiveMode,
                connectionPhase = SshConnectionPhase.CONNECTING,
                activeServerId = server.id,
                activeServerAlias = server.displayName,
                activeServerHost = server.host,
                activePresetId = preset.id,
                activePresetName = preset.name,
                activeTabTitle = preset.tabTitle,
                activeCommand = command,
                liveAnsiOutput = "",
                hasLiveOutputFlag = false,
                liveBufferAccessor = liveBufferAccessor,
                startedAtEpochMillis = startedAt,
                lastOutputEpochMillis = null,
                elapsedMillis = 0L,
                liveProgress = initialProgress,
                autoRespondCount = 0,
                lastAutoRespondedPrompt = null,
                exitCode = null,
                errorMessage = null,
                viewingRunId = null,
                pendingHostKeyMismatch = null,
            )
        }
        syncGlobalBarState()

        syncForegroundNotificationIfNeeded(startedAt, force = true)

        if (enableElapsedTicker) {
            elapsedTickerJob = externalScope.launch {
                while (isActive) {
                    if (hasActiveUiObservers()) {
                        delay(ELAPSED_TICK_MS)
                        val now = clock()
                        if (hasActiveUiObservers()) {
                            refreshLiveProgress(now)
                        } else {
                            syncBackgroundForegroundNotificationOnly(now)
                        }
                    } else {
                        // App UI is stopped / backgrounded: pause 500ms UI state churn and only
                        // wake immediately if a UI collector re-attaches or every 2s for FGS notification.
                        val observerReattached = withTimeoutOrNull(FOREGROUND_NOTIF_UPDATE_INTERVAL_MS) {
                            merge(
                                _uiState.subscriptionCount,
                                _globalBarState.subscriptionCount,
                                _consoleStreamState.subscriptionCount,
                            ).first { it > 0 }
                            true
                        } ?: false
                        val now = clock()
                        if (observerReattached) {
                            refreshLiveProgress(now)
                        } else {
                            syncBackgroundForegroundNotificationOnly(now)
                        }
                    }
                }
            }
        }

        executionJob = externalScope.launch {
            var completedNormallyOrFailed = false
            try {
                val selectedExecutor = if (effectiveMode == SshConnectionMode.PANEL_TERMINAL) {
                    resolvePanelTerminalExecutor()
                        ?: throw IllegalStateException("探针终端执行器未就绪，请先在「我的服务器」配置探针面板或切换为「直连 SSH」")
                } else {
                    executor
                }

                val baseRequest: SshConnectionRequest = SshJumpHostResolver.buildConnectionRequest(
                    vaultRepository = vaultRepository,
                    server = server,
                    allowHostKeyMismatchOverride = allowHostKeyMismatchOverride,
                    mismatchOverrideServerId = mismatchOverrideServerId,
                    connectionModeOverride = effectiveMode,
                    interactiveShell = interactiveShell,
                )
                val initialPty = desiredPtySize
                val request = if (initialPty != null) {
                    baseRequest.copy(
                        ptyCols = initialPty.cols,
                        ptyRows = initialPty.rows,
                        ptyWidthPx = initialPty.widthPx,
                        ptyHeightPx = initialPty.heightPx,
                    )
                } else {
                    baseRequest
                }

                selectedExecutor.runCommand(
                    request = request,
                    command = command,
                    autoRespondConfig = SshAutoRespondConfig(enabled = autoRespondEnabled),
                ).flowOn(
                    SshPtyResizeCallbackContext { resizer ->
                        if (activePtyResizerGeneration <= currentRunGeneration) {
                            activePtyResizerGeneration = currentRunGeneration
                            activePtyResizer = resizer
                            desiredPtySize?.let(resizer::resize)
                        }
                    } + SshStdinCallbackContext { writer ->
                        attachSessionStdinQueue(generation = currentRunGeneration, writer = writer)
                    },
                ).collect { event ->
                    when (event) {
                        LiteSshExecutionEvent.Connecting -> {
                            _uiState.update { it.copy(connectionPhase = SshConnectionPhase.CONNECTING) }
                            syncGlobalBarState()
                        }
                        is LiteSshExecutionEvent.HostKeyChecked -> {
                            val checkedServerId = event.serverId ?: server.id
                            when (val verification = event.verification) {
                                is HostKeyVerificationResult.FirstUseTrust -> {
                                    vaultRepository.updateHostKeyFingerprint(
                                        serverId = checkedServerId,
                                        fingerprintSha256 = verification.hostKey.fingerprintSha256,
                                        algorithm = verification.hostKey.algorithm,
                                    )
                                    _uiState.update {
                                        it.copy(
                                            statusMessage = "首次连接已信任并记录主机指纹 (${verification.hostKey.algorithm})",
                                        )
                                    }
                                }
                                is HostKeyVerificationResult.KeyChangedWarning -> {
                                    vaultRepository.updateHostKeyFingerprint(
                                        serverId = checkedServerId,
                                        fingerprintSha256 = verification.hostKey.fingerprintSha256,
                                        algorithm = verification.hostKey.algorithm,
                                    )
                                }
                                is HostKeyVerificationResult.Trusted -> Unit
                            }
                        }
                        LiteSshExecutionEvent.Connected -> {
                            val now = clock()
                            latestOutputTimestampMillis = now
                            vaultRepository.markServerConnected(server.id, now)
                            val snap = _consoleStreamState.value.bufferSnapshot
                            _uiState.update { state ->
                                val progress = SshStageDetector.detectFromBuffer(
                                    presetId = preset.id,
                                    command = command,
                                    bufferSnapshot = snap,
                                    fallbackOutput = state.liveAnsiOutput,
                                    isConnecting = false,
                                    startedAtEpochMillis = startedAt,
                                    lastOutputEpochMillis = now,
                                    nowEpochMillis = now,
                                    silenceThresholdMillis = silenceThresholdMillis,
                                )
                                state.copy(
                                    connectionPhase = SshConnectionPhase.RUNNING,
                                    lastOutputEpochMillis = now,
                                    liveProgress = progress,
                                )
                            }
                            syncGlobalBarState()
                            syncForegroundNotificationIfNeeded(now, force = true)
                        }
                        is LiteSshExecutionEvent.OutputUpdated -> {
                            val now = clock()
                            latestOutputTimestampMillis = now
                            _consoleStreamState.value = SshConsoleStreamState(
                                runGeneration = currentRunGeneration,
                                bufferSnapshot = event.bufferSnapshot,
                                serverHost = server.host,
                            )

                            val progress = SshStageDetector.detectFromBuffer(
                                presetId = preset.id,
                                command = command,
                                bufferSnapshot = event.bufferSnapshot,
                                isConnecting = false,
                                startedAtEpochMillis = startedAt,
                                lastOutputEpochMillis = now,
                                nowEpochMillis = now,
                                silenceThresholdMillis = silenceThresholdMillis,
                            )

                            val cur = _uiState.value
                            val nonEmpty = !event.bufferSnapshot.isEmpty
                            val elapsedSecondChanged = (event.elapsedMillis / 1_000L) != (cur.elapsedMillis / 1_000L)
                            val progressChanged =
                                progress.currentStageLabel != cur.liveProgress.currentStageLabel ||
                                    progress.stageDetailHint != cur.liveProgress.stageDetailHint ||
                                    progress.isSilentLong != cur.liveProgress.isSilentLong
                            val shouldPublishChromeUpdate =
                                (nonEmpty && !cur.hasLiveOutputFlag) ||
                                    cur.connectionPhase != SshConnectionPhase.RUNNING ||
                                    elapsedSecondChanged ||
                                    progressChanged

                            if (shouldPublishChromeUpdate && (!enableElapsedTicker || hasActiveUiObservers() || !cur.hasLiveOutputFlag)) {
                                _uiState.update { state ->
                                    state.copy(
                                        connectionPhase = SshConnectionPhase.RUNNING,
                                        hasLiveOutputFlag = state.hasLiveOutputFlag || nonEmpty,
                                        lastOutputEpochMillis = now,
                                        elapsedMillis = event.elapsedMillis,
                                        liveProgress = progress,
                                    )
                                }
                                syncGlobalBarState()
                            }
                            syncForegroundNotificationIfNeeded(
                                nowMillis = now,
                                progressOverride = progress,
                                elapsedMillisOverride = event.elapsedMillis,
                            )
                        }
                        is LiteSshExecutionEvent.AutoResponded -> {
                            _uiState.update {
                                it.copy(
                                    autoRespondCount = event.decision.responseNumber,
                                    lastAutoRespondedPrompt = event.decision.matchedPromptLine,
                                )
                            }
                        }
                        is LiteSshExecutionEvent.Completed -> {
                            completedNormallyOrFailed = true
                            _consoleStreamState.value = SshConsoleStreamState(
                                runGeneration = currentRunGeneration,
                                bufferSnapshot = event.bufferSnapshot,
                                serverHost = server.host,
                            )
                            val runStatus = if (event.exitCode == 0) {
                                SshRunStatus.SUCCEEDED
                            } else {
                                SshRunStatus.FAILED
                            }
                            val errMsg = if (event.exitCode != 0) {
                                "脚本退出码为 ${event.exitCode}"
                            } else {
                                null
                            }
                            val record = SshExecutionRecord(
                                id = idGenerator(),
                                serverId = server.id,
                                serverAlias = server.displayName,
                                serverHost = server.host,
                                presetId = preset.id,
                                presetName = preset.name,
                                tabTitle = preset.tabTitle,
                                command = command,
                                sanitizedAnsiOutput = event.sanitizedAnsiOutput,
                                exitCode = event.exitCode,
                                status = runStatus,
                                startedAtEpochMillis = startedAt,
                                durationMillis = event.elapsedMillis,
                                errorMessage = errMsg,
                            )
                            _uiState.update {
                                it.copy(
                                    isRunning = false,
                                    isInteractiveSession = false,
                                    connectionPhase = SshConnectionPhase.COMPLETED,
                                    liveAnsiOutput = event.sanitizedAnsiOutput,
                                    hasLiveOutputFlag = event.sanitizedAnsiOutput.isNotBlank(),
                                    elapsedMillis = event.elapsedMillis,
                                    exitCode = event.exitCode,
                                    errorMessage = errMsg,
                                    statusMessage = when {
                                        interactiveShell -> "终端会话已结束：${server.displayName}"
                                        event.exitCode == 0 -> "测机完成：${server.displayName} · ${preset.name}"
                                        else -> "测机结束（退出码 ${event.exitCode}）：${server.displayName} · ${preset.name}"
                                    },
                                )
                            }
                            syncGlobalBarState()
                            if (!interactiveShell) {
                                appendCompletedSessionRun(record, autoSelect = record.hasOutput)
                                if (record.hasOutput) {
                                    vaultRepository.saveRunRecord(record)
                                }
                                dispatchCompletionNotices(record = record, errorDetail = errMsg)
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (mismatch: SshHostKeyMismatchException) {
                val resolvedMismatchServerId = mismatch.serverId ?: server.id
                val resolvedMismatchAlias = mismatch.serverAlias
                    ?: _uiState.value.servers.firstOrNull { it.id == resolvedMismatchServerId }?.displayName
                    ?: server.displayName
                _uiState.update {
                    it.copy(
                        isRunning = false,
                        isInteractiveSession = false,
                        connectionPhase = SshConnectionPhase.FAILED,
                        errorMessage = "检测到主机密钥变更，已阻断连接",
                        pendingHostKeyMismatch = PendingHostKeyMismatchPrompt(
                            serverId = server.id,
                            serverAlias = resolvedMismatchAlias,
                            preset = preset,
                            command = command,
                            expectedFingerprint = mismatch.expectedFingerprint,
                            actualHostKey = mismatch.actualHostKey,
                            mismatchServerId = resolvedMismatchServerId,
                        ),
                    )
                }
                syncGlobalBarState()
            } catch (t: Throwable) {
                val friendlyError = formatFriendlySshError(t)
                val elapsed = (clock() - startedAt).coerceAtLeast(0L)
                val partialOutput = _uiState.value.resolvedLiveAnsiOutput
                _uiState.update {
                    it.copy(
                        isRunning = false,
                        isInteractiveSession = false,
                        connectionPhase = SshConnectionPhase.FAILED,
                        liveAnsiOutput = partialOutput,
                        hasLiveOutputFlag = partialOutput.isNotBlank(),
                        elapsedMillis = elapsed,
                        errorMessage = friendlyError,
                        statusMessage = friendlyError,
                    )
                }
                syncGlobalBarState()
                if (!completedNormallyOrFailed && !interactiveShell) {
                    val failedRecord = SshExecutionRecord(
                        id = idGenerator(),
                        serverId = server.id,
                        serverAlias = server.displayName,
                        serverHost = server.host,
                        presetId = preset.id,
                        presetName = preset.name,
                        tabTitle = preset.tabTitle,
                        command = command,
                        sanitizedAnsiOutput = partialOutput,
                        exitCode = null,
                        status = SshRunStatus.FAILED,
                        startedAtEpochMillis = startedAt,
                        durationMillis = elapsed,
                        errorMessage = friendlyError,
                    )
                    dispatchCompletionNotices(record = failedRecord, errorDetail = friendlyError)
                }
            } finally {
                if (activePtyResizerGeneration == currentRunGeneration) {
                    activePtyResizer = null
                }
                detachSessionStdinQueue(expectedGeneration = currentRunGeneration)
                if (runGenerationCounter == currentRunGeneration) {
                    elapsedTickerJob?.cancel()
                    elapsedTickerJob = null
                    executionJob = null
                    syncGlobalBarState()
                    foregroundServiceController.onSessionFinished()
                }
            }
        }
    }

    private fun hasActiveUiObservers(): Boolean =
        _uiState.subscriptionCount.value > 0 ||
            _globalBarState.subscriptionCount.value > 0 ||
            _consoleStreamState.subscriptionCount.value > 0

    private fun syncGlobalBarState(state: LiteSshUiState = _uiState.value) {
        _globalBarState.value = state.toGlobalBarState()
    }

    private fun syncBackgroundForegroundNotificationOnly(nowMillis: Long) {
        val state = _uiState.value
        if (!state.isRunning) return
        val elapsed = if (state.startedAtEpochMillis > 0L) {
            (nowMillis - state.startedAtEpochMillis).coerceAtLeast(0L)
        } else {
            state.elapsedMillis
        }
        val effectiveLastOutput = latestOutputTimestampMillis ?: state.lastOutputEpochMillis
        val progress = SshStageDetector.detectFromBuffer(
            presetId = state.activePresetId ?: state.selectedPresetId,
            command = state.activeCommand,
            bufferSnapshot = _consoleStreamState.value.bufferSnapshot,
            fallbackOutput = state.liveAnsiOutput,
            isConnecting = state.connectionPhase == SshConnectionPhase.CONNECTING,
            startedAtEpochMillis = state.startedAtEpochMillis,
            lastOutputEpochMillis = effectiveLastOutput,
            nowEpochMillis = nowMillis,
            silenceThresholdMillis = silenceThresholdMillis,
        )
        syncForegroundNotificationIfNeeded(
            nowMillis = nowMillis,
            progressOverride = progress,
            elapsedMillisOverride = elapsed,
        )
    }

    private fun syncForegroundNotificationIfNeeded(
        nowMillis: Long,
        force: Boolean = false,
        progressOverride: SshLiveProgressStatus? = null,
        elapsedMillisOverride: Long? = null,
    ) {
        val state = _uiState.value
        if (!state.isRunning) return
        val progress = progressOverride ?: state.liveProgress
        val elapsed = elapsedMillisOverride ?: state.elapsedMillis
        val clockStr = formatElapsedClock(elapsed)
        val statusLine = if (progress.isSilentLong) {
            "${progress.silentRunningBannerText} · $clockStr"
        } else {
            "${progress.currentStageLabel} · 已运行 $clockStr"
        }
        val stageChanged = statusLine != lastForegroundStatusLine &&
            (force || (nowMillis - lastForegroundNotifyMillis) >= FOREGROUND_NOTIF_UPDATE_INTERVAL_MS)
        if (!force && !stageChanged) return

        lastForegroundNotifyMillis = nowMillis
        lastForegroundStatusLine = statusLine
        foregroundServiceController.onSessionRunning(
            serverAlias = state.activeServerAlias ?: state.selectedServer?.displayName ?: "VPS",
            presetName = state.activePresetName ?: state.selectedPreset.name,
            statusLine = statusLine,
        )
    }

    private fun dispatchCompletionNotices(
        record: SshExecutionRecord,
        errorDetail: String?,
    ) {
        onBenchmarkCompleted?.invoke(record, errorDetail)

        val durationLabel = formatDurationShort(record.durationMillis)
        val preview = when (record.status) {
            SshRunStatus.SUCCEEDED -> "测机完成 · 耗时 $durationLabel，点击查看 ANSI 报告或一键发测评"
            SshRunStatus.FAILED -> "测机结束（${errorDetail ?: "异常退出"}）· 耗时 $durationLabel"
            else -> "测机已结束"
        }
        _completionPopupEvents.tryEmit(
            InAppMessagePopup(
                dedupKey = "ssh_done_${record.id}",
                kind = InAppMessageKind.SSH_BENCHMARK_COMPLETED,
                itemId = record.startedAtEpochMillis,
                senderUid = 0L,
                senderName = record.serverAlias.ifBlank { "轻量 SSH" },
                title = record.presetName,
                previewText = preview,
                emittedAtEpochMillis = clock(),
            ),
        )
    }

    private fun appendCompletedSessionRun(
        record: SshExecutionRecord,
        autoSelect: Boolean,
    ) {
        _uiState.update { state ->
            val updatedRuns = trimSessionRuns(state.sessionRuns + record, viewingRunId = record.id)
            val keptIds = updatedRuns.mapTo(HashSet()) { it.id }
            val updatedSelection = (if (autoSelect) {
                state.selectedRunIdsForExport + record.id
            } else {
                state.selectedRunIdsForExport
            }).filterTo(LinkedHashSet()) { it in keptIds }
            state.copy(
                sessionRuns = updatedRuns,
                selectedRunIdsForExport = updatedSelection,
                viewingRunId = record.id,
            )
        }
    }

    private fun trimSessionRuns(
        runs: List<SshExecutionRecord>,
        viewingRunId: String?,
    ): List<SshExecutionRecord> {
        if (runs.size <= MAX_SESSION_RUNS) return runs
        val newestTail = runs.takeLast(MAX_SESSION_RUNS)
        if (viewingRunId == null || newestTail.any { it.id == viewingRunId }) {
            return newestTail
        }
        val pinned = runs.firstOrNull { it.id == viewingRunId } ?: return newestTail
        return listOf(pinned) + newestTail.drop(1)
    }

    private fun formatFriendlySshError(t: Throwable): String {
        if (t is SshJumpHostConnectionException || t is SshJumpHostCycleException) {
            return t.message?.trim()?.takeIf { it.isNotEmpty() } ?: "跳板机连接失败"
        }
        val raw = t.message?.trim().orEmpty()
        return when {
            raw.startsWith("跳板机连接失败") ||
                raw.startsWith("目标经跳板连接失败") ||
                raw.startsWith("哪吒") ||
                raw.startsWith("Komari") ||
                raw.startsWith("探针") ||
                raw.startsWith("当前主机") ||
                raw.startsWith("安全校验失败") ||
                raw.startsWith("未找到") ||
                raw.startsWith("等待 Komari") ||
                raw.startsWith("连接哪吒") ||
                raw.startsWith("连接 Komari") ||
                raw.startsWith("创建哪吒") -> raw
            raw.contains("Auth fail", ignoreCase = true) ||
                raw.contains("Auth cancel", ignoreCase = true) ->
                "SSH 认证失败：请检查用户名、密码或私钥（及私钥口令）"
            raw.contains("timeout", ignoreCase = true) ||
                raw.contains("timed out", ignoreCase = true) ->
                "连接超时：请检查服务器地址、端口及防火墙设置"
            raw.contains("Connection refused", ignoreCase = true) ->
                "连接被拒绝：请确认目标主机的 SSH 服务端口已开放"
            raw.contains("UnknownHostException", ignoreCase = true) ||
                raw.contains("Unable to resolve host", ignoreCase = true) ->
                "无法解析主机域名，请检查服务器地址或网络连接"
            raw.contains("invalid privatekey", ignoreCase = true) ->
                "私钥格式无效或私钥密码错误，请确认粘贴完整的 PEM / OpenSSH 私钥"
            raw.isNotEmpty() -> "SSH 执行异常：$raw"
            else -> "SSH 连接失败，请稍后重试"
        }
    }

    companion object {
        const val PRESET_ID_INTERACTIVE_TERMINAL: String = "__interactive_terminal__"
        const val PRESET_ID_SFTP_SESSION: String = "__sftp_session__"
        const val DEFAULT_ONESHOT_COMMAND_TIMEOUT_MILLIS: Long = 45_000L
        const val MAX_SESSION_RUNS: Int = 20
        private const val ELAPSED_TICK_MS: Long = 500L
        private const val FOREGROUND_NOTIF_UPDATE_INTERVAL_MS: Long = 2_000L
        private val ANSI_ESCAPE_REGEX = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")
        private val IPERF3_SERVICE_PRESET_IDS: Set<String> = setOf(
            Iperf3RemoteServerCommands.PRESET_ID_START,
            Iperf3RemoteServerCommands.PRESET_ID_INSTALL_AND_START,
            Iperf3RemoteServerCommands.PRESET_ID_STOP,
        )

        /**
         * Matches a server target handed off from "我的服务器" against saved SSH Host Vault entries.
         * Priority 1: exact `probePanelId + probeNodeId` binding (`probeKey`).
         * Priority 2: canonical host equality (handles IPv4, case-insensitive domains, and IPv6 forms)
         * against both `profile.host` and `profile.probeReportedHost`.
         */
        internal fun findMatchingServerForFleetTarget(
            servers: List<SshServerProfile>,
            targetHost: String?,
            probePanelId: String?,
            probeNodeId: String?,
        ): SshServerProfile? {
            val cleanPanelId = probePanelId?.trim()?.takeIf { it.isNotEmpty() }
            val cleanNodeId = probeNodeId?.trim()?.takeIf { it.isNotEmpty() }
            if (cleanPanelId != null && cleanNodeId != null) {
                val expectedProbeKey = "$cleanPanelId:$cleanNodeId".lowercase(Locale.ROOT)
                servers.firstOrNull { it.probeKey?.lowercase(Locale.ROOT) == expectedProbeKey }?.let {
                    return it
                }
            }
            val targetHostKey = FleetServerTargetResolver.canonicalHostKey(targetHost) ?: return null
            return servers.firstOrNull { srv ->
                val hostKey = FleetServerTargetResolver.canonicalHostKey(srv.host)
                val reportedKey = FleetServerTargetResolver.canonicalHostKey(srv.probeReportedHost)
                hostKey == targetHostKey || reportedKey == targetHostKey
            }
        }
    }
}
