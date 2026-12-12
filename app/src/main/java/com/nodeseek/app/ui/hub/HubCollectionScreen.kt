@file:OptIn(ExperimentalMaterial3Api::class)

package com.nodeseek.app.ui.hub

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.nodeseek.app.di.AppContainer
import com.nodeseek.app.di.LocalAppContainer
import com.nodeseek.app.domain.model.BookmarkedTopic
import com.nodeseek.app.domain.model.ReadHistoryEntry
import com.nodeseek.app.domain.model.TopicSummary
import com.nodeseek.app.ui.components.PulseConfirmDialog
import com.nodeseek.app.ui.components.PulseDialogTone
import com.nodeseek.app.ui.components.PulseSnackbarHost
import com.nodeseek.app.ui.components.PulseTopicCard
import com.nodeseek.app.ui.components.PulseTopicCardModel
import com.nodeseek.app.ui.components.formatCompactCount
import com.nodeseek.app.ui.theme.NodePulseMotion
import com.nodeseek.app.ui.theme.NodePulseThemeTokens
import com.nodeseek.app.ui.theme.pulseBouncyClickable
import com.nodeseek.app.ui.theme.pulseGlassSurface
import com.nodeseek.app.ui.theme.withTabularNumbers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant

/**
 * Local case-insensitive substring matcher for Bookmarks & Read History across title, author,
 * category display name, and category slug. Zero network cost.
 */
internal fun matchesHubCollectionQuery(
    query: String,
    title: String,
    authorName: String,
    categoryName: String,
    categorySlug: String,
): Boolean {
    val normalized = query.trim()
    if (normalized.isEmpty()) return true
    return title.contains(normalized, ignoreCase = true) ||
        authorName.contains(normalized, ignoreCase = true) ||
        categoryName.contains(normalized, ignoreCase = true) ||
        categorySlug.contains(normalized, ignoreCase = true)
}

internal fun filterHubBookmarks(
    bookmarks: List<HubBookmarkDisplayItem>,
    query: String,
): List<HubBookmarkDisplayItem> {
    val normalized = query.trim()
    if (normalized.isEmpty()) return bookmarks
    return bookmarks.filter { item ->
        val summary = item.summary
        matchesHubCollectionQuery(
            query = normalized,
            title = summary.title,
            authorName = summary.authorName,
            categoryName = summary.categoryName,
            categorySlug = summary.categorySlug,
        )
    }
}

internal fun filterHubReadHistory(
    history: List<ReadHistoryEntry>,
    query: String,
): List<ReadHistoryEntry> {
    val normalized = query.trim()
    if (normalized.isEmpty()) return history
    return history.filter { entry ->
        matchesHubCollectionQuery(
            query = normalized,
            title = entry.title,
            authorName = entry.authorName,
            categoryName = entry.categoryName,
            categorySlug = entry.categorySlug,
        )
    }
}

data class HubCollectionUiState(
    val selectedTab: HubCollectionTab = HubCollectionTab.BOOKMARKS,
    val isRefreshing: Boolean = false,
    val bookmarks: List<HubBookmarkDisplayItem> = emptyList(),
    val hasMoreServerBookmarks: Boolean = false,
    val isLoadingServerBookmarks: Boolean = false,
    val readHistory: List<ReadHistoryEntry> = emptyList(),
    val searchQuery: String = "",
    val filteredBookmarks: List<HubBookmarkDisplayItem> = bookmarks,
    val filteredReadHistory: List<ReadHistoryEntry> = readHistory,
)

/**
 * Lightweight ViewModel dedicated to [HubCollectionScreen] that only observes bookmarks and
 * read history without triggering unrelated Hub check-in, quota, or inbox unread requests.
 */
class HubCollectionViewModel(
    private val container: AppContainer,
) : ViewModel() {

    private data class CollectionTransientState(
        val selectedTab: HubCollectionTab = HubCollectionTab.BOOKMARKS,
        val isRefreshing: Boolean = false,
        val serverBookmarks: List<TopicSummary> = emptyList(),
        val serverBookmarksPage: Int = 1,
        val hasMoreServerBookmarks: Boolean = false,
        val isLoadingServerBookmarks: Boolean = false,
        val searchQuery: String = "",
    )

    private val transientState = MutableStateFlow(CollectionTransientState())

    private val _events = Channel<String>(Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    val uiState: StateFlow<HubCollectionUiState> = combine(
        container.bookmarkAndHistoryRepository.observeLocalBookmarks(),
        container.bookmarkAndHistoryRepository.observeReadHistory(),
        transientState.asStateFlow(),
    ) { localBookmarks, history, transient ->
        val mergedBookmarks = mergeHubBookmarks(
            local = localBookmarks,
            server = transient.serverBookmarks,
            history = history,
        )
        HubCollectionUiState(
            selectedTab = transient.selectedTab,
            isRefreshing = transient.isRefreshing,
            bookmarks = mergedBookmarks,
            hasMoreServerBookmarks = transient.hasMoreServerBookmarks,
            isLoadingServerBookmarks = transient.isLoadingServerBookmarks,
            readHistory = history,
            searchQuery = transient.searchQuery,
            filteredBookmarks = filterHubBookmarks(mergedBookmarks, transient.searchQuery),
            filteredReadHistory = filterHubReadHistory(history, transient.searchQuery),
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Lazily,
        initialValue = HubCollectionUiState(),
    )

    private val cachedLocalBookmarkedIds = MutableStateFlow(
        (container.bookmarkAndHistoryRepository.observeLocalBookmarks() as? StateFlow<List<BookmarkedTopic>>)?.value
            ?.mapTo(HashSet()) { it.topicId }
            ?: emptySet(),
    )
    private val cachedRepoBookmarkedIds = MutableStateFlow(
        (container.bookmarkAndHistoryRepository.observeBookmarkedIds() as? StateFlow<Set<Long>>)?.value
            ?: emptySet(),
    )

    @Volatile
    private var hasReceivedLocalBookmarks =
        container.bookmarkAndHistoryRepository.observeLocalBookmarks() is StateFlow<*>

    @Volatile
    private var hasReceivedRepoBookmarks =
        container.bookmarkAndHistoryRepository.observeBookmarkedIds() is StateFlow<*>

    private suspend fun isTopicBookmarkedWithoutUiState(topicId: Long): Boolean {
        if (transientState.value.serverBookmarks.any { it.id == topicId }) return true
        if (topicId in cachedLocalBookmarkedIds.value || topicId in cachedRepoBookmarkedIds.value) return true
        val liveLocal = (container.bookmarkAndHistoryRepository.observeLocalBookmarks() as? StateFlow<List<BookmarkedTopic>>)?.value
        if (liveLocal?.any { it.topicId == topicId } == true) return true
        val liveIds = (container.bookmarkAndHistoryRepository.observeBookmarkedIds() as? StateFlow<Set<Long>>)?.value
        if (liveIds?.contains(topicId) == true) return true
        if (!hasReceivedRepoBookmarks) {
            val ids = container.bookmarkAndHistoryRepository.observeBookmarkedIds().firstOrNull()
            if (ids != null) {
                cachedRepoBookmarkedIds.value = ids
                hasReceivedRepoBookmarks = true
                if (topicId in ids) return true
            }
        }
        if (!hasReceivedLocalBookmarks) {
            val localList = container.bookmarkAndHistoryRepository.observeLocalBookmarks().firstOrNull()
            if (localList != null) {
                val localIds = localList.mapTo(HashSet(localList.size)) { it.topicId }
                cachedLocalBookmarkedIds.value = localIds
                hasReceivedLocalBookmarks = true
                if (topicId in localIds) return true
            }
        }
        return container.bookmarkAndHistoryRepository.getOfflineBookmarkSnapshot(topicId) != null
    }

    private var serverBookmarksJob: Job? = null
    private var serverBookmarksGeneration: Long = 0L

    init {
        viewModelScope.launch {
            container.bookmarkAndHistoryRepository.observeLocalBookmarks().collect { list ->
                cachedLocalBookmarkedIds.value = list.mapTo(HashSet(list.size)) { it.topicId }
                hasReceivedLocalBookmarks = true
            }
        }
        viewModelScope.launch {
            container.bookmarkAndHistoryRepository.observeBookmarkedIds().collect { ids ->
                cachedRepoBookmarkedIds.value = ids
                hasReceivedRepoBookmarks = true
            }
        }
        viewModelScope.launch {
            var lastUid = Long.MIN_VALUE
            container.sessionRepository.sessionState.collect { session ->
                val nextUid = session?.uid ?: 0L
                if (nextUid != lastUid) {
                    lastUid = nextUid
                    serverBookmarksGeneration += 1L
                    serverBookmarksJob?.cancel()
                    transientState.update {
                        it.copy(
                            serverBookmarks = emptyList(),
                            serverBookmarksPage = 1,
                            hasMoreServerBookmarks = false,
                            isLoadingServerBookmarks = session != null,
                            searchQuery = "",
                        )
                    }
                    if (session != null) {
                        refreshServerBookmarks(showSpinner = true)
                    }
                }
            }
        }
    }

    fun selectCollectionTab(tab: HubCollectionTab) {
        transientState.update { it.copy(selectedTab = tab) }
    }

    fun updateSearchQuery(query: String) {
        transientState.update { it.copy(searchQuery = query) }
    }

    fun clearSearchQuery() {
        transientState.update { if (it.searchQuery.isEmpty()) it else it.copy(searchQuery = "") }
    }

    fun refreshAll() {
        val currentSession = container.sessionRepository.sessionState.value
        if (currentSession == null) {
            transientState.update { it.copy(isRefreshing = false) }
            return
        }
        val expectedUid = currentSession.uid
        val expectedGen = serverBookmarksGeneration
        serverBookmarksJob?.cancel()
        serverBookmarksJob = viewModelScope.launch {
            transientState.update { it.copy(isRefreshing = true) }
            try {
                loadServerBookmarksPage(
                    page = 1,
                    append = false,
                    expectedUid = expectedUid,
                    expectedGen = expectedGen,
                )
            } finally {
                if (serverBookmarksGeneration == expectedGen) {
                    transientState.update { it.copy(isRefreshing = false) }
                }
            }
        }
    }

    fun loadMoreServerBookmarks() {
        val current = transientState.value
        if (current.isLoadingServerBookmarks || !current.hasMoreServerBookmarks) return
        val session = container.sessionRepository.sessionState.value ?: return
        val expectedUid = session.uid
        val expectedGen = serverBookmarksGeneration
        serverBookmarksJob = viewModelScope.launch {
            loadServerBookmarksPage(
                page = current.serverBookmarksPage + 1,
                append = true,
                expectedUid = expectedUid,
                expectedGen = expectedGen,
            )
        }
    }

    fun removeBookmark(topicId: Long) {
        viewModelScope.launch {
            removeBookmarkInternal(topicId)
        }
    }

    private suspend fun removeBookmarkInternal(topicId: Long) {
        val isSignedIn = container.sessionRepository.sessionState.value != null
        if (isSignedIn) {
            val remoteResult = container.bookmarkAndHistoryRepository
                .setTopicBookmarked(topicId, bookmarked = false)
            if (remoteResult.isFailure) {
                val err = remoteResult.exceptionOrNull()
                _events.trySend(
                    err?.message?.takeIf { it.isNotBlank() }
                        ?: "取消云端收藏失败，请稍后重试",
                )
                return
            }
        }
        container.bookmarkAndHistoryRepository.removeLocalBookmark(topicId)
        cachedLocalBookmarkedIds.update { it - topicId }
        cachedRepoBookmarkedIds.update { it - topicId }
        transientState.update { state ->
            state.copy(
                serverBookmarks = state.serverBookmarks.filterNot { it.id == topicId },
            )
        }
        _events.trySend("已从收藏移除")
    }

    fun toggleHistoryBookmark(entry: ReadHistoryEntry) {
        viewModelScope.launch {
            if (isTopicBookmarkedWithoutUiState(entry.topicId)) {
                removeBookmarkInternal(entry.topicId)
                return@launch
            }
            val summary = TopicSummary(
                id = entry.topicId,
                title = entry.title,
                categorySlug = entry.categorySlug,
                categoryName = entry.categoryName,
                authorName = entry.authorName,
                authorAvatarUrl = entry.authorAvatarUrl,
                lastActivityIso = Instant.ofEpochMilli(entry.visitedAtEpochMillis).toString(),
                lastReadFloor = entry.lastReadFloor.takeIf { it > 0 },
                isBookmarked = true,
            )
            container.bookmarkAndHistoryRepository.saveOfflineBookmark(
                summary = summary,
                detailSnapshot = null,
                syncedWithServer = false,
            )
            cachedLocalBookmarkedIds.update { it + entry.topicId }
            if (container.sessionRepository.sessionState.value != null) {
                container.bookmarkAndHistoryRepository.setTopicBookmarked(entry.topicId, bookmarked = true)
                    .onSuccess {
                        container.bookmarkAndHistoryRepository.saveOfflineBookmark(
                            summary = summary,
                            detailSnapshot = null,
                            syncedWithServer = true,
                        )
                        _events.trySend("已加入我的收藏")
                    }
                    .onFailure { err ->
                        _events.trySend(err.message ?: "云端收藏同步未完成，已保存在本机")
                    }
            } else {
                _events.trySend("已加入我的收藏")
            }
        }
    }

    fun clearReadHistory() {
        viewModelScope.launch {
            container.bookmarkAndHistoryRepository.clearReadHistory()
            _events.trySend("浏览记录已清空")
        }
    }

    private fun refreshServerBookmarks(showSpinner: Boolean) {
        val session = container.sessionRepository.sessionState.value ?: return
        val expectedUid = session.uid
        val expectedGen = serverBookmarksGeneration
        serverBookmarksJob?.cancel()
        serverBookmarksJob = viewModelScope.launch {
            if (showSpinner) {
                transientState.update { it.copy(isLoadingServerBookmarks = true) }
            }
            loadServerBookmarksPage(
                page = 1,
                append = false,
                expectedUid = expectedUid,
                expectedGen = expectedGen,
            )
        }
    }

    private suspend fun loadServerBookmarksPage(
        page: Int,
        append: Boolean,
        expectedUid: Long,
        expectedGen: Long,
    ) {
        transientState.update { it.copy(isLoadingServerBookmarks = true) }
        container.bookmarkAndHistoryRepository.getServerBookmarks(page)
            .onSuccess { (items, hasNext) ->
                if (serverBookmarksGeneration != expectedGen ||
                    container.sessionRepository.sessionState.value?.uid != expectedUid
                ) {
                    return@onSuccess
                }
                transientState.update { s ->
                    val merged = if (append) {
                        (s.serverBookmarks + items).distinctBy { it.id }
                    } else {
                        items.distinctBy { it.id }
                    }
                    s.copy(
                        serverBookmarks = merged,
                        serverBookmarksPage = page,
                        hasMoreServerBookmarks = hasNext && items.isNotEmpty(),
                        isLoadingServerBookmarks = false,
                    )
                }
            }
            .onFailure {
                if (serverBookmarksGeneration != expectedGen) return@onFailure
                transientState.update { it.copy(isLoadingServerBookmarks = false) }
            }
    }

    companion object {
        fun factory(container: AppContainer): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return HubCollectionViewModel(container) as T
                }
            }
    }
}

/**
 * Dedicated screen for managing offline/server Bookmarks and floor-resuming Read History.
 */
@Composable
fun HubCollectionScreen(
    onBack: () -> Unit,
    onOpenTopic: (topicId: Long, initialFloor: Int, titleHint: String) -> Unit,
    modifier: Modifier = Modifier,
    initialTab: Int = 0,
    onOpenAuthorProfile: ((uid: Long, usernameHint: String) -> Unit)? = null,
    onOpenCategory: ((slug: String) -> Unit)? = null,
    selectedTopicId: Long? = null,
    previewUiState: PulseHubUiState? = null,
    viewModel: HubCollectionViewModel = viewModel(
        factory = HubCollectionViewModel.factory(LocalAppContainer.current),
    ),
) {
    val observedUiState by viewModel.uiState.collectAsStateWithLifecycle()
    var previewSearchQuery by rememberSaveable { mutableStateOf("") }
    val uiState = previewUiState?.let { preview ->
        HubCollectionUiState(
            selectedTab = preview.selectedTab,
            isRefreshing = preview.isRefreshing,
            bookmarks = preview.bookmarks,
            hasMoreServerBookmarks = preview.hasMoreServerBookmarks,
            isLoadingServerBookmarks = preview.isLoadingServerBookmarks,
            readHistory = preview.readHistory,
            searchQuery = previewSearchQuery,
            filteredBookmarks = filterHubBookmarks(preview.bookmarks, previewSearchQuery),
            filteredReadHistory = filterHubReadHistory(preview.readHistory, previewSearchQuery),
        )
    } ?: observedUiState
    val onSearchQueryChange: (String) -> Unit = if (previewUiState != null) {
        { previewSearchQuery = it }
    } else {
        viewModel::updateSearchQuery
    }
    val onClearSearch: () -> Unit = if (previewUiState != null) {
        { previewSearchQuery = "" }
    } else {
        viewModel::clearSearchQuery
    }
    val trimmedSearchQuery = uiState.searchQuery.trim()
    val hasActiveSearch = trimmedSearchQuery.isNotEmpty()
    val snackbarHostState = remember { SnackbarHostState() }
    val bookmarkedIds = remember(uiState.bookmarks) {
        uiState.bookmarks.map { it.topicId }.toSet()
    }
    var showClearHistoryConfirm by rememberSaveable { mutableStateOf(false) }
    var appliedInitialTab by rememberSaveable { mutableStateOf<Int?>(null) }

    LaunchedEffect(initialTab, viewModel) {
        if (appliedInitialTab != initialTab) {
            appliedInitialTab = initialTab
            viewModel.selectCollectionTab(
                if (initialTab == 1) HubCollectionTab.HISTORY else HubCollectionTab.BOOKMARKS,
            )
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            text = "收藏与足迹",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1,
                        )
                        Text(
                            text = "${formatCompactCount(uiState.bookmarks.size)} 篇收藏 · ${formatCompactCount(uiState.readHistory.size)} 条浏览",
                            style = MaterialTheme.typography.labelSmall.withTabularNumbers(),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "返回",
                        )
                    }
                },
                actions = {
                    if (uiState.selectedTab == HubCollectionTab.HISTORY && uiState.readHistory.isNotEmpty()) {
                        IconButton(onClick = { showClearHistoryConfirm = true }) {
                            Icon(
                                imageVector = Icons.Rounded.DeleteSweep,
                                contentDescription = "清空记录",
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent,
                ),
                modifier = Modifier.pulseGlassSurface(
                    showTopBorder = false,
                    showBottomBorder = true,
                    tonalAccent = MaterialTheme.colorScheme.primary,
                ),
            )
        },
        snackbarHost = {
            PulseSnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.navigationBarsPadding(),
            )
        },
    ) { innerPadding ->
        PullToRefreshBox(
            isRefreshing = uiState.isRefreshing,
            onRefresh = viewModel::refreshAll,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                HubCollectionsTabHeader(
                    selectedTab = uiState.selectedTab,
                    bookmarkCount = uiState.bookmarks.size,
                    historyCount = uiState.readHistory.size,
                    onSelectTab = viewModel::selectCollectionTab,
                    modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp),
                )
                Spacer(modifier = Modifier.height(8.dp))
                HubCollectionSearchBar(
                    query = uiState.searchQuery,
                    selectedTab = uiState.selectedTab,
                    matchedCount = when (uiState.selectedTab) {
                        HubCollectionTab.BOOKMARKS -> uiState.filteredBookmarks.size
                        HubCollectionTab.HISTORY -> uiState.filteredReadHistory.size
                    },
                    totalCount = when (uiState.selectedTab) {
                        HubCollectionTab.BOOKMARKS -> uiState.bookmarks.size
                        HubCollectionTab.HISTORY -> uiState.readHistory.size
                    },
                    onQueryChange = onSearchQueryChange,
                    onClear = onClearSearch,
                    modifier = Modifier.padding(horizontal = 14.dp),
                )
                Spacer(modifier = Modifier.height(6.dp))

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(
                        top = 4.dp,
                        bottom = 28.dp,
                    ),
                ) {
                    when (uiState.selectedTab) {
                        HubCollectionTab.BOOKMARKS -> {
                            if (uiState.bookmarks.isEmpty() && !uiState.isLoadingServerBookmarks) {
                                item(key = "bookmarks_empty") {
                                    Box(modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)) {
                                        HubEmptyPlaceholderCard(
                                            icon = Icons.Rounded.Bookmark,
                                            title = "暂无收藏主题",
                                            subtitle = "浏览帖子时点按右上角书签即可加入收藏；本地将自动保存离线快照以便无网翻阅。",
                                        )
                                    }
                                }
                            } else if (uiState.bookmarks.isEmpty() && uiState.isLoadingServerBookmarks) {
                                item(key = "bookmarks_loading") {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 32.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(28.dp),
                                            strokeWidth = 2.6.dp,
                                        )
                                    }
                                }
                            } else {
                                if (hasActiveSearch && uiState.filteredBookmarks.isEmpty()) {
                                    item(key = "bookmarks_search_empty") {
                                        Box(modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)) {
                                            HubEmptyPlaceholderCard(
                                                icon = Icons.Rounded.SearchOff,
                                                title = "未找到匹配的收藏",
                                                subtitle = "在已加载的 ${uiState.bookmarks.size} 篇收藏中未匹配到「$trimmedSearchQuery」，请尝试更换标题、作者或版块关键词。",
                                                actionLabel = "清空筛选",
                                                onAction = onClearSearch,
                                            )
                                        }
                                    }
                                } else {
                                    items(
                                        items = uiState.filteredBookmarks,
                                        key = { item -> "bm_${item.topicId}" },
                                    ) { item ->
                                        val summary = item.summary
                                        val resolvedIso = remember(summary.lastActivityIso, item.savedAtEpochMillis) {
                                            summary.lastActivityIso.ifBlank {
                                                item.savedAtEpochMillis?.let { Instant.ofEpochMilli(it).toString() }.orEmpty()
                                            }
                                        }
                                        val cardModel = PulseTopicCardModel(
                                            id = summary.id,
                                            title = summary.title,
                                            categorySlug = summary.categorySlug,
                                            categoryName = summary.categoryName,
                                            authorId = summary.authorId,
                                            authorName = summary.authorName,
                                            authorAvatarUrl = summary.authorAvatarUrl,
                                            authorLevel = summary.authorLevel,
                                            viewCount = summary.viewCount,
                                            replyCount = summary.replyCount,
                                            lastActivityIso = resolvedIso,
                                            isPinned = summary.isPinned,
                                            requiredViewLevel = summary.requiredViewLevel,
                                            isRead = false,
                                            lastReadFloor = summary.lastReadFloor,
                                            isBookmarked = true,
                                            isHot = summary.isHot,
                                        )
                                        PulseTopicCard(
                                            topic = cardModel,
                                            showCategoryTag = true,
                                            selectedTopicId = selectedTopicId,
                                            onClick = {
                                                val floor = summary.lastReadFloor ?: 0
                                                onOpenTopic(item.topicId, floor, summary.title)
                                            },
                                            onBookmarkToggle = { viewModel.removeBookmark(item.topicId) },
                                            onAuthorClick = if (onOpenAuthorProfile != null) {
                                                { authorUid ->
                                                    onOpenAuthorProfile(authorUid, summary.authorName)
                                                }
                                            } else {
                                                null
                                            },
                                            onCategoryClick = if (onOpenCategory != null && summary.categorySlug.isNotBlank()) {
                                                { slug -> onOpenCategory(slug) }
                                            } else {
                                                null
                                            },
                                        )
                                    }
                                }

                                if (uiState.hasMoreServerBookmarks || uiState.isLoadingServerBookmarks) {
                                    item(key = "bookmarks_load_more") {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 14.dp, vertical = 10.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            if (uiState.isLoadingServerBookmarks) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(24.dp),
                                                    strokeWidth = 2.5.dp,
                                                )
                                            } else {
                                                OutlinedButton(
                                                    onClick = viewModel::loadMoreServerBookmarks,
                                                    shape = CircleShape,
                                                ) {
                                                    Text("加载更多云端收藏")
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        HubCollectionTab.HISTORY -> {
                            if (uiState.readHistory.isEmpty()) {
                                item(key = "history_empty") {
                                    Box(modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)) {
                                        HubEmptyPlaceholderCard(
                                            icon = Icons.Rounded.History,
                                            title = "暂无浏览记录",
                                            subtitle = "您阅读过的主题与上次停留楼层会保存在设备本地，点击即可一键续读。",
                                        )
                                    }
                                }
                            } else if (hasActiveSearch && uiState.filteredReadHistory.isEmpty()) {
                                item(key = "history_search_empty") {
                                    Box(modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)) {
                                        HubEmptyPlaceholderCard(
                                            icon = Icons.Rounded.SearchOff,
                                            title = "未找到匹配的足迹",
                                            subtitle = "在 ${uiState.readHistory.size} 条浏览记录中未匹配到「$trimmedSearchQuery」，请尝试更换标题、作者或版块关键词。",
                                            actionLabel = "清空筛选",
                                            onAction = onClearSearch,
                                        )
                                    }
                                }
                            } else {
                                items(
                                    items = uiState.filteredReadHistory,
                                    key = { entry -> "hist_${entry.topicId}" },
                                ) { entry ->
                                    val visitedIso = remember(entry.visitedAtEpochMillis) {
                                        Instant.ofEpochMilli(entry.visitedAtEpochMillis).toString()
                                    }
                                    val resumeLabel = if (entry.lastReadFloor > 0) {
                                        "续读 #${entry.lastReadFloor} 楼"
                                    } else {
                                        "重新打开"
                                    }
                                    val cardModel = PulseTopicCardModel(
                                        id = entry.topicId,
                                        title = entry.title,
                                        categorySlug = entry.categorySlug,
                                        categoryName = entry.categoryName,
                                        authorName = entry.authorName,
                                        authorAvatarUrl = entry.authorAvatarUrl,
                                        lastActivityIso = visitedIso,
                                        isRead = false,
                                        lastReadFloor = entry.lastReadFloor.takeIf { it > 0 },
                                        isBookmarked = entry.topicId in bookmarkedIds,
                                    )
                                    PulseTopicCard(
                                        topic = cardModel,
                                        showCategoryTag = true,
                                        showEngagementMetrics = false,
                                        resumeBadgeTextOverride = resumeLabel,
                                        selectedTopicId = selectedTopicId,
                                        onClick = {
                                            onOpenTopic(
                                                entry.topicId,
                                                entry.lastReadFloor,
                                                entry.title,
                                            )
                                        },
                                        onBookmarkToggle = { viewModel.toggleHistoryBookmark(entry) },
                                        onAuthorClick = if (onOpenAuthorProfile != null && entry.authorName.isNotBlank()) {
                                            { _ -> onOpenAuthorProfile(0L, entry.authorName) }
                                        } else {
                                            null
                                        },
                                        onCategoryClick = if (onOpenCategory != null && entry.categorySlug.isNotBlank()) {
                                            { slug -> onOpenCategory(slug) }
                                        } else {
                                            null
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showClearHistoryConfirm) {
        PulseConfirmDialog(
            onDismissRequest = { showClearHistoryConfirm = false },
            title = "清空浏览记录",
            message = "确定要清空保存在本机的全部浏览历史与楼层进度记录吗？此操作无法撤销。",
            confirmText = "确认清空",
            onConfirm = {
                showClearHistoryConfirm = false
                viewModel.clearReadHistory()
            },
            dismissText = "取消",
            icon = Icons.Rounded.DeleteSweep,
            tone = PulseDialogTone.DESTRUCTIVE,
        )
    }
}

/**
 * Tracks locally emitted search text values for [HubCollectionSearchBar] so stale asynchronous
 * echoes from `HubCollectionViewModel.uiState` (`combine(...).stateIn(...)`) never overwrite
 * in-flight fast keystrokes or disrupt Chinese IME composition, while genuine external updates
 * (empty-state clear, account switch) still sync cleanly into `TextFieldState`.
 */
internal class HubCollectionSearchEchoGuard(initialQuery: String = "") {
    private val pendingEmitted = ArrayDeque<String>()
    var lastDispatchedQuery: String = initialQuery
        private set

    fun onLocalTextChanged(typed: String): Boolean {
        if (typed == lastDispatchedQuery) return false
        lastDispatchedQuery = typed
        if (pendingEmitted.lastOrNull() != typed) {
            pendingEmitted.addLast(typed)
            if (pendingEmitted.size > MAX_PENDING_ECHOES) {
                pendingEmitted.removeFirst()
            }
        }
        return true
    }

    fun onLocalClearRequested() {
        lastDispatchedQuery = ""
        if (pendingEmitted.lastOrNull() != "") {
            pendingEmitted.addLast("")
            if (pendingEmitted.size > MAX_PENDING_ECHOES) {
                pendingEmitted.removeFirst()
            }
        }
    }

    fun shouldApplyExternalQuery(externalQuery: String, currentFieldText: String): Boolean {
        val echoIndex = pendingEmitted.indexOfFirst { it == externalQuery }
        if (echoIndex >= 0) {
            repeat(echoIndex + 1) { pendingEmitted.removeFirst() }
            return false
        }
        pendingEmitted.clear()
        lastDispatchedQuery = externalQuery
        return currentFieldText != externalQuery
    }

    companion object {
        private const val MAX_PENDING_ECHOES = 32
    }
}

@Composable
private fun HubCollectionSearchBar(
    query: String,
    selectedTab: HubCollectionTab,
    matchedCount: Int,
    totalCount: Int,
    onQueryChange: (String) -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ext = NodePulseThemeTokens.extendedColors
    val focusManager = LocalFocusManager.current
    var isFocused by remember { mutableStateOf(false) }
    val textFieldState = rememberTextFieldState(initialText = query)
    val echoGuard = remember { HubCollectionSearchEchoGuard(initialQuery = query) }
    val latestOnQueryChange by rememberUpdatedState(onQueryChange)

    LaunchedEffect(query) {
        if (echoGuard.shouldApplyExternalQuery(
                externalQuery = query,
                currentFieldText = textFieldState.text.toString(),
            )
        ) {
            textFieldState.setTextAndPlaceCursorAtEnd(query)
        }
    }

    LaunchedEffect(textFieldState) {
        snapshotFlow { textFieldState.text.toString() }
            .distinctUntilChanged()
            .collect { typed ->
                if (echoGuard.onLocalTextChanged(typed)) {
                    latestOnQueryChange(typed)
                }
            }
    }

    val hasAppliedQuery = query.trim().isNotEmpty()
    val hasVisualQuery = hasAppliedQuery || textFieldState.text.toString().trim().isNotEmpty()

    val borderColor by animateColorAsState(
        targetValue = when {
            isFocused || hasVisualQuery -> MaterialTheme.colorScheme.primary.copy(alpha = 0.48f)
            else -> ext.cardBorder
        },
        label = "collectionSearchBorder",
    )
    val iconTint by animateColorAsState(
        targetValue = if (isFocused || hasVisualQuery) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f)
        },
        label = "collectionSearchIcon",
    )
    val placeholderText = when (selectedTab) {
        HubCollectionTab.BOOKMARKS -> "搜索收藏（标题 / 作者 / 版块）"
        HubCollectionTab.HISTORY -> "搜索足迹（标题 / 作者 / 版块）"
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(40.dp)
            .clip(CircleShape)
            .background(ext.cardSurface)
            .border(width = 0.85.dp, color = borderColor, shape = CircleShape)
            .padding(start = 12.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.Search,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(17.dp),
        )

        BasicTextField(
            state = textFieldState,
            lineLimits = TextFieldLineLimits.SingleLine,
            textStyle = MaterialTheme.typography.bodySmall.copy(
                color = MaterialTheme.colorScheme.onSurface,
            ),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            onKeyboardAction = { focusManager.clearFocus() },
            decorator = { innerTextField ->
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (textFieldState.text.isEmpty()) {
                        Text(
                            text = placeholderText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    innerTextField()
                }
            },
            modifier = Modifier
                .weight(1f)
                .onFocusChanged { isFocused = it.isFocused },
        )

        if (hasAppliedQuery && totalCount > 0) {
            Text(
                text = "$matchedCount/$totalCount",
                style = MaterialTheme.typography.labelSmall.withTabularNumbers(),
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                maxLines = 1,
                softWrap = false,
            )
        }

        if (textFieldState.text.isNotEmpty() || query.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .clickable(
                        role = Role.Button,
                        onClickLabel = "清空搜索关键词",
                        onClick = {
                            echoGuard.onLocalClearRequested()
                            textFieldState.setTextAndPlaceCursorAtEnd("")
                            onClear()
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "清空搜索关键词",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
}

@Composable
private fun HubCollectionsTabHeader(
    selectedTab: HubCollectionTab,
    bookmarkCount: Int,
    historyCount: Int,
    onSelectTab: (HubCollectionTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ext = NodePulseThemeTokens.extendedColors

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(0.8.dp, ext.cardBorder, CircleShape)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        CollectionSegmentPill(
            selected = selectedTab == HubCollectionTab.BOOKMARKS,
            icon = Icons.Rounded.Bookmark,
            label = "我的收藏 (${formatCompactCount(bookmarkCount)})",
            onClick = { onSelectTab(HubCollectionTab.BOOKMARKS) },
            modifier = Modifier.weight(1f),
        )
        CollectionSegmentPill(
            selected = selectedTab == HubCollectionTab.HISTORY,
            icon = Icons.Rounded.History,
            label = "浏览记录 (${formatCompactCount(historyCount)})",
            onClick = { onSelectTab(HubCollectionTab.HISTORY) },
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun CollectionSegmentPill(
    selected: Boolean,
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            Color.Transparent
        },
        label = "collectionTabBg",
    )
    val fg by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        label = "collectionTabFg",
    )
    val borderColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)
        } else {
            Color.Transparent
        },
        label = "collectionTabBorder",
    )

    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(bg)
            .border(0.8.dp, borderColor, CircleShape)
            .pulseBouncyClickable(
                pressedScale = NodePulseMotion.chipPressScale,
                role = Role.Tab,
                onClick = onClick,
            )
            .padding(vertical = 8.dp, horizontal = 10.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = fg,
            modifier = Modifier.size(15.dp),
        )
        Spacer(modifier = Modifier.width(5.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge.withTabularNumbers(),
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = fg,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
