package com.nodeseek.app.ui.hub

import com.nodeseek.app.di.AppContainer
import com.nodeseek.app.domain.model.AccountSession
import com.nodeseek.app.domain.model.BookmarkedTopic
import com.nodeseek.app.domain.model.ReadHistoryEntry
import com.nodeseek.app.domain.model.TopicDetailPage
import com.nodeseek.app.domain.model.TopicSummary
import com.nodeseek.app.domain.repository.BookmarkAndHistoryRepository
import com.nodeseek.app.domain.repository.SessionRepository
import com.nodeseek.app.domain.repository.SignInStepResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy

@OptIn(ExperimentalCoroutinesApi::class)
class HubCollectionSearchTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun bookmarkItem(
        id: Long,
        title: String,
        authorName: String,
        categoryName: String,
        categorySlug: String,
    ) = HubBookmarkDisplayItem(
        topicId = id,
        summary = TopicSummary(
            id = id,
            title = title,
            categorySlug = categorySlug,
            categoryName = categoryName,
            authorName = authorName,
        ),
        hasOfflineSnapshot = true,
        savedAtEpochMillis = id * 1_000L,
    )

    private fun historyEntry(
        id: Long,
        title: String,
        authorName: String,
        categoryName: String,
        categorySlug: String,
        lastReadFloor: Int = 5,
    ) = ReadHistoryEntry(
        topicId = id,
        title = title,
        categoryName = categoryName,
        authorName = authorName,
        authorAvatarUrl = "",
        lastReadPage = 1,
        lastReadFloor = lastReadFloor,
        visitedAtEpochMillis = id * 1_000L,
        categorySlug = categorySlug,
    )

    @Test
    fun `matchesHubCollectionQuery filters case-insensitively across title, author, category name and slug`() {
        val bookmarks = listOf(
            bookmarkItem(1L, "DMIT LAX.Pro.WEE 溢价出", "AliceDev", "交易", "trade"),
            bookmarkItem(2L, "WireGuard 多节点组网教程", "BobNet", "技术", "tech"),
            bookmarkItem(3L, "BWG MegaBox 测评报告", "Charlie", "测评", "review"),
        )

        // Blank / whitespace returns full list
        assertEquals(listOf(1L, 2L, 3L), filterHubBookmarks(bookmarks, "").map { it.topicId })
        assertEquals(listOf(1L, 2L, 3L), filterHubBookmarks(bookmarks, "   ").map { it.topicId })

        // Title substring (case-insensitive + trimmed)
        assertEquals(listOf(1L), filterHubBookmarks(bookmarks, "  dmit  ").map { it.topicId })
        assertEquals(listOf(2L), filterHubBookmarks(bookmarks, "WIREGUARD").map { it.topicId })

        // Author substring (case-insensitive)
        assertEquals(listOf(1L), filterHubBookmarks(bookmarks, "alicedev").map { it.topicId })
        assertEquals(listOf(2L), filterHubBookmarks(bookmarks, "bob").map { it.topicId })

        // Category display name and category slug (case-insensitive)
        assertEquals(listOf(3L), filterHubBookmarks(bookmarks, "测评").map { it.topicId })
        assertEquals(listOf(1L), filterHubBookmarks(bookmarks, "TRADE").map { it.topicId })
        assertEquals(listOf(2L), filterHubBookmarks(bookmarks, "tech").map { it.topicId })

        // Non-matching query yields empty list
        assertTrue(filterHubBookmarks(bookmarks, "nonexistent-keyword").isEmpty())
    }

    @Test
    fun `filterHubReadHistory filters read history entries identically by title, author, category name and slug`() {
        val history = listOf(
            historyEntry(10L, "甲骨文春川保号技巧", "OracleFan", "日常", "daily"),
            historyEntry(11L, "Netflix 4K 合租拼车", "CarpoolHost", "拼车", "carpool"),
        )

        assertEquals(listOf(10L, 11L), filterHubReadHistory(history, "").map { it.topicId })
        assertEquals(listOf(10L), filterHubReadHistory(history, "春川").map { it.topicId })
        assertEquals(listOf(11L), filterHubReadHistory(history, "carpoolhost").map { it.topicId })
        assertEquals(listOf(10L), filterHubReadHistory(history, "日常").map { it.topicId })
        assertEquals(listOf(11L), filterHubReadHistory(history, "CARPOOL").map { it.topicId })
        assertTrue(filterHubReadHistory(history, "找不到的关键词").isEmpty())
    }

    @Test
    fun `HubCollectionViewModel local instant search filters in memory with zero extra network calls and clears cleanly`() =
        runTest(testDispatcher) {
            val alice = AccountSession(uid = 101L, username = "Alice", permissionRank = 4)
            val bob = AccountSession(uid = 202L, username = "Bob", permissionRank = 4)
            val sessionFlow = MutableStateFlow<AccountSession?>(alice)
            val localBookmarksFlow = MutableStateFlow(
                listOf(
                    BookmarkedTopic(
                        topicId = 1L,
                        summary = TopicSummary(
                            id = 1L,
                            title = "DMIT Pro 测评",
                            categorySlug = "review",
                            categoryName = "测评",
                            authorName = "Alice",
                        ),
                        savedAtEpochMillis = 2_000L,
                        isSyncedWithServer = true,
                    ),
                    BookmarkedTopic(
                        topicId = 2L,
                        summary = TopicSummary(
                            id = 2L,
                            title = "绿云东京闪购交易",
                            categorySlug = "trade",
                            categoryName = "交易",
                            authorName = "SellerOne",
                        ),
                        savedAtEpochMillis = 1_000L,
                        isSyncedWithServer = true,
                    ),
                ),
            )
            val historyFlow = MutableStateFlow(
                listOf(
                    historyEntry(10L, "DMIT 线路实测", "NetTester", "测评", "review", lastReadFloor = 18),
                    historyEntry(11L, "Debian 12 优化脚本", "Linuxer", "技术", "tech", lastReadFloor = 4),
                ),
            )

            var serverBookmarksFetchCount = 0
            val fakeBookmarkRepo = object : BookmarkAndHistoryRepository {
                override suspend fun getServerBookmarks(page: Int): Result<Pair<List<TopicSummary>, Boolean>> {
                    serverBookmarksFetchCount += 1
                    return Result.success(emptyList<TopicSummary>() to false)
                }

                override fun observeLocalBookmarks(): Flow<List<BookmarkedTopic>> = localBookmarksFlow
                override fun observeBookmarkedIds(): Flow<Set<Long>> =
                    localBookmarksFlow.map { list -> list.mapTo(HashSet()) { it.topicId } }

                override suspend fun setTopicBookmarked(topicId: Long, bookmarked: Boolean): Result<Unit> =
                    Result.success(Unit)

                override suspend fun saveOfflineBookmark(
                    summary: TopicSummary,
                    detailSnapshot: TopicDetailPage?,
                    syncedWithServer: Boolean,
                ) = Unit

                override suspend fun removeLocalBookmark(topicId: Long) = Unit
                override suspend fun getOfflineBookmarkSnapshot(topicId: Long): TopicDetailPage? = null
                override fun observeReadHistory(): Flow<List<ReadHistoryEntry>> = historyFlow
                override fun observeReadStateMap(topicIds: Collection<Long>): Flow<Map<Long, ReadHistoryEntry>> =
                    MutableStateFlow(emptyMap())

                override suspend fun recordTopicVisit(entry: ReadHistoryEntry) = Unit
                override suspend fun clearReadHistory() = Unit
            }
            val fakeSessionRepo = object : SessionRepository {
                override val sessionState: StateFlow<AccountSession?> = sessionFlow
                override val challengeRequired: StateFlow<Boolean> = MutableStateFlow(false)
                override val authVerifiedEpoch: StateFlow<Long> = MutableStateFlow(0L)
                override suspend fun refreshSession(): Result<AccountSession?> = Result.success(sessionFlow.value)
                override suspend fun signIn(
                    username: String,
                    password: String,
                    turnstileToken: String,
                ): Result<SignInStepResult> = Result.success(SignInStepResult.Authenticated)

                override suspend fun verifyTwoFactor(otpCode: String, otpSession: String): Result<Unit> =
                    Result.success(Unit)

                override suspend fun onWebViewAuthCompleted(): Result<AccountSession?> =
                    Result.success(sessionFlow.value)

                override suspend fun onWebViewDismissed(): Result<AccountSession?> =
                    Result.success(sessionFlow.value)

                override suspend fun signOut(): Result<Unit> = Result.success(Unit)
            }
            val container = Proxy.newProxyInstance(
                AppContainer::class.java.classLoader,
                arrayOf(AppContainer::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getBookmarkAndHistoryRepository" -> fakeBookmarkRepo
                    "getSessionRepository" -> fakeSessionRepo
                    else -> throw UnsupportedOperationException("Unexpected call: ${method.name}")
                }
            } as AppContainer

            val vm = HubCollectionViewModel(container)
            val collector = launch { vm.uiState.collect {} }
            advanceUntilIdle()

            assertEquals(1, serverBookmarksFetchCount)
            assertEquals(2, vm.uiState.value.bookmarks.size)
            assertEquals(2, vm.uiState.value.filteredBookmarks.size)
            assertEquals(2, vm.uiState.value.filteredReadHistory.size)

            // Instant local filtering updates both bookmarks & history with zero extra network calls
            vm.updateSearchQuery("dmit")
            advanceUntilIdle()
            assertEquals(1, serverBookmarksFetchCount)
            assertEquals("dmit", vm.uiState.value.searchQuery)
            assertEquals(2, vm.uiState.value.bookmarks.size)
            assertEquals(listOf(1L), vm.uiState.value.filteredBookmarks.map { it.topicId })
            assertEquals(listOf(10L), vm.uiState.value.filteredReadHistory.map { it.topicId })

            // Non-matching query empties filtered lists while preserving raw loaded lists
            vm.updateSearchQuery("无匹配关键词")
            advanceUntilIdle()
            assertEquals(1, serverBookmarksFetchCount)
            assertTrue(vm.uiState.value.filteredBookmarks.isEmpty())
            assertTrue(vm.uiState.value.filteredReadHistory.isEmpty())
            assertFalse(vm.uiState.value.bookmarks.isEmpty())
            assertFalse(vm.uiState.value.readHistory.isEmpty())

            // One-tap clear restores full lists with zero network calls
            vm.clearSearchQuery()
            advanceUntilIdle()
            assertEquals(1, serverBookmarksFetchCount)
            assertEquals("", vm.uiState.value.searchQuery)
            assertEquals(2, vm.uiState.value.filteredBookmarks.size)
            assertEquals(2, vm.uiState.value.filteredReadHistory.size)

            // Switching accounts clears active query
            vm.updateSearchQuery("trade")
            advanceUntilIdle()
            assertEquals("trade", vm.uiState.value.searchQuery)
            sessionFlow.value = bob
            advanceUntilIdle()
            assertEquals("", vm.uiState.value.searchQuery)

            collector.cancel()
        }

    @Test
    fun `HubCollectionSearchEchoGuard suppresses stale async echoes while applying genuine external resets`() {
        val guard = HubCollectionSearchEchoGuard(initialQuery = "")

        // Initial composition sync with matching query is a no-op
        assertFalse(guard.shouldApplyExternalQuery(externalQuery = "", currentFieldText = ""))
        assertFalse(guard.onLocalTextChanged(""))

        // Rapid typing ("a" -> "ab" -> "abc") before ViewModel emits "a"
        assertTrue(guard.onLocalTextChanged("a"))
        assertTrue(guard.onLocalTextChanged("ab"))
        assertTrue(guard.onLocalTextChanged("abc"))

        // Stale echoes "a" and "ab" must NOT overwrite current field text "abc"
        assertFalse(guard.shouldApplyExternalQuery(externalQuery = "a", currentFieldText = "abc"))
        assertFalse(guard.shouldApplyExternalQuery(externalQuery = "ab", currentFieldText = "abc"))
        assertFalse(guard.shouldApplyExternalQuery(externalQuery = "abc", currentFieldText = "abc"))

        // External clear (empty-state "清空筛选" or account switch) MUST overwrite field text
        assertTrue(guard.shouldApplyExternalQuery(externalQuery = "", currentFieldText = "abc"))
        assertFalse(guard.onLocalTextChanged(""))

        // Conflated StateFlow emission: user types "x" -> "xy" -> "xyz", VM skips directly to "xyz"
        assertTrue(guard.onLocalTextChanged("x"))
        assertTrue(guard.onLocalTextChanged("xy"))
        assertTrue(guard.onLocalTextChanged("xyz"))
        assertFalse(guard.shouldApplyExternalQuery(externalQuery = "xyz", currentFieldText = "xyz"))

        // Local clear button while an earlier keystroke is still in-flight must reject the stale echo
        assertTrue(guard.onLocalTextChanged("xyza"))
        guard.onLocalClearRequested()
        assertFalse(guard.onLocalTextChanged(""))
        assertFalse(guard.shouldApplyExternalQuery(externalQuery = "xyza", currentFieldText = ""))
        assertFalse(guard.shouldApplyExternalQuery(externalQuery = "", currentFieldText = ""))

        // Typing -> immediate backspace before VM echoes still dispatches the backspace
        assertTrue(guard.onLocalTextChanged("n"))
        assertTrue(guard.onLocalTextChanged(""))
        assertFalse(guard.shouldApplyExternalQuery(externalQuery = "n", currentFieldText = ""))
        assertFalse(guard.shouldApplyExternalQuery(externalQuery = "", currentFieldText = ""))
    }
}
