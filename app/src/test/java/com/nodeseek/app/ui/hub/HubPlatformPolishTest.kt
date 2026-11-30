package com.nodeseek.app.ui.hub

import com.nodeseek.app.data.fleet.FleetWorkScheduler
import com.nodeseek.app.data.netbench.NetBenchHistoryStore
import com.nodeseek.app.data.repository.FakeSettingsRepository
import com.nodeseek.app.data.restock.FlareSolverrClient
import com.nodeseek.app.data.restock.RestockNotificationHelper
import com.nodeseek.app.data.valuation.ExchangeRateRepository
import com.nodeseek.app.di.AppContainer
import com.nodeseek.app.domain.activity.ActivityRepository
import com.nodeseek.app.domain.backup.BackupManager
import com.nodeseek.app.domain.filter.ContentFilterRepository
import com.nodeseek.app.domain.fleet.FleetRepository
import com.nodeseek.app.domain.mail.SeekMailRepository
import com.nodeseek.app.domain.model.AccountSession
import com.nodeseek.app.domain.model.AccountSlotSummary
import com.nodeseek.app.domain.model.AccountSwitchResult
import com.nodeseek.app.domain.model.BookmarkedTopic
import com.nodeseek.app.domain.model.CheckInStatus
import com.nodeseek.app.domain.model.DailyQuotaProgress
import com.nodeseek.app.domain.model.DirectMessage
import com.nodeseek.app.domain.model.DirectMessageSummary
import com.nodeseek.app.domain.model.EditorDraft
import com.nodeseek.app.domain.model.FloorAuthor
import com.nodeseek.app.domain.model.NotificationItem
import com.nodeseek.app.domain.model.NotificationKind
import com.nodeseek.app.domain.model.ReadHistoryEntry
import com.nodeseek.app.domain.model.TopicSummary
import com.nodeseek.app.domain.model.UserProfile
import com.nodeseek.app.domain.model.UserReplyExcerpt
import com.nodeseek.app.domain.overseas.OverseasIntelRepository
import com.nodeseek.app.domain.radar.InAppMessagePopup
import com.nodeseek.app.domain.radar.RadarMonitorController
import com.nodeseek.app.domain.radar.RadarRepository
import com.nodeseek.app.domain.repository.BookmarkAndHistoryRepository
import com.nodeseek.app.domain.repository.CheckInRepository
import com.nodeseek.app.domain.repository.DraftRepository
import com.nodeseek.app.domain.repository.ForumRepository
import com.nodeseek.app.domain.repository.ImageHostRepository
import com.nodeseek.app.domain.repository.InboxRepository
import com.nodeseek.app.domain.repository.MultiAccountManager
import com.nodeseek.app.domain.repository.NoOpMultiAccountManager
import com.nodeseek.app.domain.repository.SessionRepository
import com.nodeseek.app.domain.repository.SettingsRepository
import com.nodeseek.app.domain.repository.SignInStepResult
import com.nodeseek.app.domain.repository.UserRepository
import com.nodeseek.app.domain.restock.RestockMonitorController
import com.nodeseek.app.domain.restock.RestockRepository
import com.nodeseek.app.domain.ssh.SshVaultRepository
import com.nodeseek.app.domain.trust.SellerTrustRepository
import com.nodeseek.app.domain.update.AppUpdateManager
import com.nodeseek.app.notifications.PulseNotificationDispatcher
import com.nodeseek.app.ui.ssh.LiteSshSessionManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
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
import java.lang.reflect.Proxy

@OptIn(ExperimentalCoroutinesApi::class)
class HubPlatformPolishTest {

    private val testDispatcher = StandardTestDispatcher()
    private val alice = AccountSession(uid = 101L, username = "Alice", drumsticks = 500)
    private val bob = AccountSession(uid = 202L, username = "Bob", drumsticks = 800)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `PulseHubViewModel onInternalWebViewDismissed keeps new login and avoids bogus cancel toast`() =
        runTest(testDispatcher) {
            val sessionFlow = MutableStateFlow<AccountSession?>(alice)
            val pendingAddFlow = MutableStateFlow(false)
            var webViewDismissedCalls = 0
            var cancelAddCalls = 0
            var sessionReturnedOnDismiss: AccountSession? = alice

            val fakeSessionRepo = object : PolishSessionRepo(sessionFlow) {
                override suspend fun onWebViewDismissed(): Result<AccountSession?> {
                    webViewDismissedCalls += 1
                    sessionFlow.value = sessionReturnedOnDismiss
                    return Result.success(sessionReturnedOnDismiss)
                }
            }
            val fakeMulti = object : MultiAccountManager {
                override val accountsFlow: StateFlow<List<AccountSlotSummary>> = MutableStateFlow(emptyList())
                override val isSwitchingFlow: StateFlow<Boolean> = MutableStateFlow(false)
                override val pendingAddAccountFlow: StateFlow<Boolean> = pendingAddFlow
                override suspend fun initializeAndSyncActiveAccount() = Unit
                override suspend fun switchAccount(targetUid: Long) = AccountSwitchResult.Failure("unused")
                override suspend fun beginAddAccount(): Result<Unit> {
                    pendingAddFlow.value = true
                    sessionFlow.value = null
                    return Result.success(Unit)
                }
                override suspend fun cancelAddAccountIfUnauthenticated(): AccountSession? {
                    cancelAddCalls += 1
                    return if (pendingAddFlow.value) {
                        pendingAddFlow.value = false
                        sessionFlow.value = alice
                        alice
                    } else {
                        sessionFlow.value
                    }
                }
                override suspend fun removeAccount(uid: Long) = Result.success(Unit)
                override suspend fun onActiveAccountSignedOut(signedOutUid: Long?) = Unit
            }

            val vm = PulseHubViewModel(
                PolishTestContainer(
                    sessionRepository = fakeSessionRepo,
                    multiAccountManager = fakeMulti,
                ),
            )
            val events = mutableListOf<String>()
            val collector = launch { vm.events.collect { events += it } }
            advanceUntilIdle()

            // 1. Not in pending add-account flow -> cancelPendingAddAccountIfUnauthenticated must NOT emit cancel toast
            vm.cancelPendingAddAccountIfUnauthenticated()
            advanceUntilIdle()
            assertTrue("Must not emit cancel toast when not adding an account: $events", events.isEmpty())

            // 2. Begin add account, user logs in as Bob and manually dismisses WebView -> keeps Bob!
            fakeMulti.beginAddAccount()
            sessionReturnedOnDismiss = bob
            vm.onInternalWebViewDismissed()
            advanceUntilIdle()
            assertEquals(1, webViewDismissedCalls)
            assertEquals(bob.uid, sessionFlow.value?.uid)
            assertTrue(events.last().contains("已连接账号：Bob"))

            // 3. Begin add account again, user dismisses without logging in -> rolls back to Alice with toast!
            fakeMulti.beginAddAccount()
            sessionReturnedOnDismiss = null
            vm.onInternalWebViewDismissed()
            advanceUntilIdle()
            assertEquals(2, webViewDismissedCalls)
            assertEquals(alice.uid, sessionFlow.value?.uid)
            assertTrue(events.last().contains("已取消添加账号，恢复至 Alice"))

            collector.cancel()
        }

    @Test
    fun `UserProfileViewModel clears viewer-scoped state and refreshes when session switches`() =
        runTest(testDispatcher) {
            val sessionFlow = MutableStateFlow<AccountSession?>(alice)
            val profileFetches = mutableListOf<Long>()
            val fakeUserRepo = object : PolishUserRepo() {
                override suspend fun getUserProfile(uid: Long, includeEditableSignature: Boolean): Result<UserProfile> {
                    val viewerUid = sessionFlow.value?.uid ?: 0L
                    profileFetches += viewerUid
                    return Result.success(
                        UserProfile(
                            uid = uid,
                            username = "TargetMember",
                            isFollowedByViewer = viewerUid == alice.uid,
                            isBlockedByViewer = viewerUid == alice.uid,
                        ),
                    )
                }
            }

            val vm = UserProfileViewModel(
                container = PolishTestContainer(
                    sessionRepository = PolishSessionRepo(sessionFlow),
                    userRepository = fakeUserRepo,
                ),
                uid = 999L,
                initialUsernameHint = "TargetMember",
            )
            val uiJob = launch { vm.uiState.collect {} }
            advanceUntilIdle()
            assertEquals(true, vm.uiState.value.profile?.isFollowedByViewer)
            assertTrue(vm.uiState.value.profile?.isBlockedByViewer == true)

            // Switch viewer from Alice -> Bob
            sessionFlow.value = bob
            advanceUntilIdle()
            assertEquals(false, vm.uiState.value.profile?.isFollowedByViewer)
            assertFalse(vm.uiState.value.profile?.isBlockedByViewer == true)
            assertEquals(listOf(alice.uid, bob.uid), profileFetches)

            uiJob.cancel()
        }

    @Test
    fun `HubCollectionViewModel clears Alice bookmarks immediately on direct switch to Bob and drops stale page`() =
        runTest(testDispatcher) {
            val sessionFlow = MutableStateFlow<AccountSession?>(alice)
            val alicePage2Gate = CompletableDeferred<Result<Pair<List<TopicSummary>, Boolean>>>()
            val fakeBookmarkRepo = object : PolishBookmarkRepo() {
                override suspend fun getServerBookmarks(page: Int): Result<Pair<List<TopicSummary>, Boolean>> {
                    return when {
                        page == 2 -> alicePage2Gate.await()
                        sessionFlow.value?.uid == alice.uid -> Result.success(
                            listOf(
                                TopicSummary(
                                    id = 11L,
                                    title = "Alice BM",
                                    categorySlug = "tech",
                                    categoryName = "技术",
                                    authorName = "Alice",
                                ),
                            ) to true,
                        )
                        else -> Result.failure(IllegalStateException("Bob offline"))
                    }
                }
            }

            val vm = HubCollectionViewModel(
                PolishTestContainer(
                    sessionRepository = PolishSessionRepo(sessionFlow),
                    bookmarkAndHistoryRepository = fakeBookmarkRepo,
                ),
            )
            val uiJob = launch { vm.uiState.collect {} }
            advanceUntilIdle()
            assertEquals(listOf(11L), vm.uiState.value.bookmarks.map { it.topicId })

            // Start page-2 load for Alice, then switch directly to Bob (whose fetch fails)
            vm.loadMoreServerBookmarks()
            testScheduler.runCurrent()

            sessionFlow.value = bob
            advanceUntilIdle()
            assertTrue("Alice server bookmarks must not leak into Bob", vm.uiState.value.bookmarks.isEmpty())

            // Late completion of Alice's page-2 must be discarded
            alicePage2Gate.complete(
                Result.success(
                    listOf(
                        TopicSummary(
                            id = 12L,
                            title = "Alice P2",
                            categorySlug = "tech",
                            categoryName = "技术",
                            authorName = "Alice",
                        ),
                    ) to false,
                ),
            )
            advanceUntilIdle()
            assertTrue(vm.uiState.value.bookmarks.isEmpty())

            uiJob.cancel()
        }

    @Test
    fun `SettingsViewModel clears blockedUsers and closes dialog on account switch`() =
        runTest(testDispatcher) {
            val sessionFlow = MutableStateFlow<AccountSession?>(alice)
            val fakeUserRepo = object : PolishUserRepo() {
                override suspend fun getBlockedUsers(): Result<List<FloorAuthor>> =
                    Result.success(listOf(FloorAuthor(88L, "BlockedByAlice")))
            }

            val vm = SettingsViewModel(
                PolishTestContainer(
                    sessionRepository = PolishSessionRepo(sessionFlow),
                    userRepository = fakeUserRepo,
                ),
            )
            val uiJob = launch { vm.uiState.collect {} }
            advanceUntilIdle()

            vm.openBlockedUsersManager()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.showBlockedUsersDialog)
            assertEquals(listOf(88L), vm.uiState.value.blockedUsers.map { it.uid })

            sessionFlow.value = bob
            advanceUntilIdle()
            assertFalse(vm.uiState.value.showBlockedUsersDialog)
            assertTrue(vm.uiState.value.blockedUsers.isEmpty())

            uiJob.cancel()
        }

    @Test
    fun `CheckInBoardViewModel guards signed-out checkIn, updates status immediately, and resets on account switch`() =
        runTest(testDispatcher) {
            val sessionFlow = MutableStateFlow<AccountSession?>(null)
            val settingsRepo = FakeSettingsRepository()
            var boardReloadShouldFail = false
            val fakeCheckInRepo = object : PolishCheckInRepo() {
                override suspend fun getCheckInBoard(page: Int, forceRefresh: Boolean): Result<CheckInStatus> =
                    if (boardReloadShouldFail) {
                        Result.failure(IllegalStateException("Board reload failed"))
                    } else {
                        Result.success(CheckInStatus(hasCheckedInToday = false))
                    }

                override suspend fun checkIn(randomReward: Boolean): Result<CheckInStatus> =
                    Result.success(CheckInStatus(hasCheckedInToday = true, todayGain = 5, todayOrder = 42))
            }

            val vm = CheckInBoardViewModel(
                PolishTestContainer(
                    sessionRepository = PolishSessionRepo(sessionFlow),
                    settingsRepository = settingsRepo,
                    checkInRepository = fakeCheckInRepo,
                ),
            )
            val uiJob = launch { vm.uiState.collect {} }
            advanceUntilIdle()

            // 1. Signed-out checkIn must NOT mutate preferRandomCheckIn
            vm.checkIn(randomReward = true)
            advanceUntilIdle()
            assertFalse(settingsRepo.settings.value.preferRandomCheckIn)

            // 2. Signed-in checkIn applies returned status immediately even if follow-up loadPage(1) fails
            sessionFlow.value = alice
            advanceUntilIdle()
            boardReloadShouldFail = true
            vm.checkIn(randomReward = false)
            advanceUntilIdle()
            assertTrue(vm.uiState.value.hasCheckedInToday)
            assertEquals(5, vm.uiState.value.todayGain)
            assertEquals(42, vm.uiState.value.todayOrder)

            // 3. Switching to Bob clears Alice's checked-in status
            boardReloadShouldFail = false
            sessionFlow.value = bob
            advanceUntilIdle()
            assertFalse(vm.uiState.value.hasCheckedInToday)
            assertNull(vm.uiState.value.todayGain)

            uiJob.cancel()
        }

    @Test
    fun `DirectMessageViewModel supports optimistic sending, failure retry, restore to draft, and account switch isolation`() =
        runTest(testDispatcher) {
            val sessionFlow = MutableStateFlow<AccountSession?>(alice)
            var sendShouldFail = true
            val serverMessages = mutableListOf<DirectMessage>()
            val sendGate = CompletableDeferred<Result<Unit>>()
            var useGate = false

            val fakeInbox = object : PolishInboxRepo() {
                override suspend fun getConversation(peerUid: Long): Result<List<DirectMessage>> =
                    Result.success(serverMessages.toList())

                override suspend fun sendDirectMessage(receiverUid: Long, content: String, isMarkdown: Boolean): Result<Unit> {
                    if (useGate) return sendGate.await()
                    return if (sendShouldFail) {
                        Result.failure(IllegalStateException("发送超时"))
                    } else {
                        serverMessages += DirectMessage(
                            id = 500L,
                            senderUid = sessionFlow.value?.uid ?: 0L,
                            receiverUid = receiverUid,
                            body = content,
                            isMarkdown = isMarkdown,
                            createdAtIso = "2026-11-24T10:00:00Z",
                            isRead = true,
                        )
                        Result.success(Unit)
                    }
                }
            }
            val fakeDraftRepo = PolishDraftRepo()

            val vm = DirectMessageViewModel(
                container = PolishTestContainer(
                    sessionRepository = PolishSessionRepo(sessionFlow),
                    inboxRepository = fakeInbox,
                    draftRepository = fakeDraftRepo,
                ),
                peerUid = 303L,
                peerName = "Charlie",
            )
            advanceUntilIdle()

            // 1. Send fails -> message appears in pendingMessages as FAILED
            vm.onDraftChanged("Hello Charlie")
            vm.sendMessage()
            advanceUntilIdle()
            assertEquals("", vm.uiState.value.draftText)
            assertEquals(1, vm.uiState.value.pendingMessages.size)
            val failedItem = vm.uiState.value.pendingMessages.single()
            assertEquals(PendingDirectMessageState.FAILED, failedItem.state)
            assertEquals("发送超时", failedItem.errorMessage)

            // 2. Retry succeeds -> message reconciled into server messages and pending list cleared
            sendShouldFail = false
            vm.retryPendingMessage(failedItem.localId)
            advanceUntilIdle()
            assertTrue(vm.uiState.value.pendingMessages.isEmpty())
            assertEquals(listOf("Hello Charlie"), vm.uiState.value.messages.map { it.body })

            // 3. Another failed message can be dismissed & restored back into draft
            sendShouldFail = true
            vm.onDraftChanged("Restore me")
            vm.sendMessage()
            advanceUntilIdle()
            val secondFailed = vm.uiState.value.pendingMessages.single()
            vm.dismissPendingMessage(secondFailed.localId, restoreToDraft = true)
            assertTrue(vm.uiState.value.pendingMessages.isEmpty())
            assertEquals("Restore me", vm.uiState.value.draftText)

            // 4. Optimistic SENDING state is visible while network call is in flight
            useGate = true
            vm.sendMessage()
            assertEquals(1, vm.uiState.value.pendingMessages.size)
            assertEquals(PendingDirectMessageState.SENDING, vm.uiState.value.pendingMessages.single().state)

            // 5. Account switch clears messages, pending messages, and draft cleanly
            sessionFlow.value = bob
            serverMessages.clear()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.messages.isEmpty())
            assertTrue(vm.uiState.value.pendingMessages.isEmpty())
            assertEquals("", vm.uiState.value.draftText)
            assertEquals(bob.uid, vm.uiState.value.currentUid)
        }

    @Test
    fun `InboxViewModel resets error on account switch and surfaces markNotificationRead failure`() =
        runTest(testDispatcher) {
            val sessionFlow = MutableStateFlow<AccountSession?>(alice)
            var loadCount = 0
            val fakeInbox = object : PolishInboxRepo() {
                override suspend fun getNotifications(kind: NotificationKind): Result<List<NotificationItem>> {
                    loadCount += 1
                    return Result.success(emptyList())
                }

                override suspend fun markNotificationsRead(kind: NotificationKind, ids: List<Long>?): Result<Unit> =
                    Result.failure(IllegalStateException("同步已读失败"))
            }

            val vm = InboxViewModel(
                PolishTestContainer(
                    sessionRepository = PolishSessionRepo(sessionFlow),
                    inboxRepository = fakeInbox,
                ),
            )
            val events = mutableListOf<String>()
            val collector = launch { vm.events.collect { events += it } }
            advanceUntilIdle()
            val callsAfterAlice = loadCount

            vm.markNotificationRead(
                NotificationItem(
                    id = 77L,
                    kind = NotificationKind.REPLIES,
                    topicId = 1L,
                    topicTitle = "T",
                    floorNumber = 2,
                    senderUid = 2L,
                    senderName = "u",
                    createdAtIso = "2026-11-24T10:00:00Z",
                    isRead = false,
                ),
            )
            advanceUntilIdle()
            assertEquals("同步已读失败", events.last())

            // Account switch triggers fresh reload
            sessionFlow.value = bob
            advanceUntilIdle()
            assertTrue(loadCount > callsAfterAlice)

            collector.cancel()
        }

    @Test
    fun `AlertForwardingConfigValidator validates Telegram, Bark, and Webhook inputs`() {
        assertNotNull(AlertForwardingConfigValidator.validateTelegram("", "123"))
        assertNotNull(AlertForwardingConfigValidator.validateTelegram("no_colon", "123"))
        assertNotNull(AlertForwardingConfigValidator.validateTelegram("123:abc", ""))
        assertNull(AlertForwardingConfigValidator.validateTelegram("123456:ABC-DEF", "@my_channel"))

        assertNotNull(AlertForwardingConfigValidator.validateBark("ftp://bad.host", "key"))
        assertNotNull(AlertForwardingConfigValidator.validateBark("https://api.day.app", ""))
        assertNull(AlertForwardingConfigValidator.validateBark("", "myDeviceKey"))
        assertNull(AlertForwardingConfigValidator.validateBark("https://bark.example.com", "myDeviceKey"))

        assertNotNull(AlertForwardingConfigValidator.validateWebhook(""))
        assertNotNull(AlertForwardingConfigValidator.validateWebhook("javascript:alert(1)"))
        assertNotNull(AlertForwardingConfigValidator.validateWebhook("https://"))
        assertNull(AlertForwardingConfigValidator.validateWebhook("https://hooks.example.com/anode"))
    }
}

private open class PolishSessionRepo(
    override val sessionState: MutableStateFlow<AccountSession?>,
) : SessionRepository {
    override val challengeRequired = MutableStateFlow(false)
    override val authVerifiedEpoch = MutableStateFlow(0L)
    override suspend fun refreshSession(): Result<AccountSession?> = Result.success(sessionState.value)
    override suspend fun signIn(username: String, password: String, turnstileToken: String) =
        Result.success(SignInStepResult.Authenticated)
    override suspend fun verifyTwoFactor(otpCode: String, otpSession: String) = Result.success(Unit)
    override suspend fun onWebViewAuthCompleted(): Result<AccountSession?> = Result.success(sessionState.value)
    override suspend fun onWebViewDismissed(): Result<AccountSession?> = Result.success(sessionState.value)
    override suspend fun signOut(): Result<Unit> {
        sessionState.value = null
        return Result.success(Unit)
    }
}

private open class PolishUserRepo : UserRepository {
    override suspend fun getUserProfile(uid: Long, includeEditableSignature: Boolean) =
        Result.success(UserProfile(uid = uid, username = "user_$uid"))
    override suspend fun updateOwnProfile(bio: String, signature: String, readme: String) = Result.success(Unit)
    override suspend fun getUserTopics(uid: Long, page: Int) = Result.success(emptyList<TopicSummary>() to false)
    override suspend fun getUserReplies(uid: Long, page: Int) = Result.success(emptyList<UserReplyExcerpt>() to false)
    override suspend fun searchUsers(keyword: String) = Result.success(emptyList<FloorAuthor>())
    override suspend fun setFollowed(targetUid: Long, follow: Boolean) = Result.success(Unit)
    override suspend fun getConnections(following: Boolean) = Result.success(emptyList<FloorAuthor>())
    override suspend fun getBlockedUsers() = Result.success(emptyList<FloorAuthor>())
    override suspend fun blockUserByName(username: String) = Result.success(Unit)
    override suspend fun unblockUserById(targetUid: Long) = Result.success(Unit)
}

private open class PolishBookmarkRepo : BookmarkAndHistoryRepository {
    override suspend fun setTopicBookmarked(topicId: Long, bookmarked: Boolean) = Result.success(Unit)
    override suspend fun getServerBookmarks(page: Int) = Result.success(emptyList<TopicSummary>() to false)
    override fun observeLocalBookmarks(): Flow<List<BookmarkedTopic>> = flowOf(emptyList())
    override fun observeBookmarkedIds(): Flow<Set<Long>> = flowOf(emptySet())
    override fun observeReadHistory(): Flow<List<ReadHistoryEntry>> = flowOf(emptyList())
    override fun observeReadStateMap(topicIds: Collection<Long>): Flow<Map<Long, ReadHistoryEntry>> = flowOf(emptyMap())
    override suspend fun recordTopicVisit(entry: ReadHistoryEntry) = Unit
    override suspend fun clearReadHistory() = Unit
}

private open class PolishCheckInRepo : CheckInRepository {
    override val checkInStatus: StateFlow<CheckInStatus?> = MutableStateFlow(null)
    override fun clearCachedStatus() = Unit
    override suspend fun getCheckInBoard(page: Int, forceRefresh: Boolean) =
        Result.success(CheckInStatus(hasCheckedInToday = false))
    override suspend fun checkIn(randomReward: Boolean) =
        Result.success(CheckInStatus(hasCheckedInToday = true))
    override suspend fun getDailyProgress() = Result.success(DailyQuotaProgress())
}

private open class PolishInboxRepo : InboxRepository {
    override val unreadTotalCount: StateFlow<Int> = MutableStateFlow(0)
    override val replyNotifications: StateFlow<List<NotificationItem>> = MutableStateFlow(emptyList())
    override val mentionNotifications: StateFlow<List<NotificationItem>> = MutableStateFlow(emptyList())
    override val messageThreads: StateFlow<List<DirectMessageSummary>> = MutableStateFlow(emptyList())
    override val inAppPopupEvents: Flow<InAppMessagePopup> = emptyFlow()
    override val unreadIncreaseEvents: Flow<Int> = emptyFlow()
    override suspend fun refreshUnreadCount() = Result.success(0)
    override suspend fun syncForegroundInbox(forceListSync: Boolean) = Result.success(Unit)
    override suspend fun getNotifications(kind: NotificationKind) = Result.success(emptyList<NotificationItem>())
    override suspend fun markNotificationsRead(kind: NotificationKind, ids: List<Long>?) = Result.success(Unit)
    override suspend fun getMessageThreads() = Result.success(emptyList<DirectMessageSummary>())
    override suspend fun getConversation(peerUid: Long) = Result.success(emptyList<DirectMessage>())
    override suspend fun markThreadRead(peerUid: Long) = Result.success(Unit)
    override suspend fun markMessagesRead(messageIds: List<Long>?) = Result.success(Unit)
    override suspend fun sendDirectMessage(receiverUid: Long, content: String, isMarkdown: Boolean) = Result.success(Unit)
}

private class PolishDraftRepo : DraftRepository {
    private val store = mutableMapOf<Pair<Long, String>, EditorDraft>()
    override fun observeDrafts(accountUid: Long): Flow<List<EditorDraft>> =
        flowOf(store.values.filter { it.accountUid == accountUid })
    override fun observeDraft(accountUid: Long, draftKey: String): Flow<EditorDraft?> =
        flowOf(store[accountUid to draftKey])
    override suspend fun getDraft(accountUid: Long, draftKey: String): EditorDraft? = store[accountUid to draftKey]
    override suspend fun saveDraft(draft: EditorDraft) {
        store[draft.accountUid to draft.draftKey] = draft
    }
    override suspend fun deleteDraft(accountUid: Long, draftKey: String) {
        store.remove(accountUid to draftKey)
    }
    override suspend fun getAllDrafts(): List<EditorDraft> = store.values.toList()
    override suspend fun restoreDrafts(items: List<EditorDraft>, replaceExisting: Boolean) {
        if (replaceExisting) store.clear()
        items.forEach { store[it.accountUid to it.draftKey] = it }
    }
}

private inline fun <reified T> polishUnusedStub(): T =
    Proxy.newProxyInstance(
        T::class.java.classLoader,
        arrayOf(T::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "toString" -> "Stub(${T::class.java.simpleName})"
            "hashCode" -> 0
            "equals" -> false
            else -> throw UnsupportedOperationException("Unused stub: ${T::class.java.simpleName}.${method.name}")
        }
    } as T

private class PolishTestContainer(
    override val sessionRepository: SessionRepository,
    override val settingsRepository: SettingsRepository = FakeSettingsRepository(),
    override val checkInRepository: CheckInRepository = PolishCheckInRepo(),
    override val inboxRepository: InboxRepository = PolishInboxRepo(),
    override val userRepository: UserRepository = PolishUserRepo(),
    override val bookmarkAndHistoryRepository: BookmarkAndHistoryRepository = PolishBookmarkRepo(),
    override val draftRepository: DraftRepository = PolishDraftRepo(),
    override val multiAccountManager: MultiAccountManager = NoOpMultiAccountManager,
) : AppContainer {
    override val forumRepository: ForumRepository get() = polishUnusedStub()
    override val imageHostRepository: ImageHostRepository get() = polishUnusedStub()
    override val seekMailRepository: SeekMailRepository get() = polishUnusedStub()
    override val radarRepository: RadarRepository get() = polishUnusedStub()
    override val radarMonitorController: RadarMonitorController get() = polishUnusedStub()
    override val contentFilterRepository: ContentFilterRepository get() = polishUnusedStub()
    override val notificationDispatcher: PulseNotificationDispatcher get() = error("unused")
    override val appUpdateManager: AppUpdateManager get() = polishUnusedStub()
    override val backupManager: BackupManager get() = polishUnusedStub()
    override val exchangeRateRepository: ExchangeRateRepository get() = error("unused")
    override val restockRepository: RestockRepository get() = polishUnusedStub()
    override val restockMonitorController: RestockMonitorController get() = polishUnusedStub()
    override val restockNotificationHelper: RestockNotificationHelper get() = error("unused")
    override val flareSolverrClient: FlareSolverrClient get() = error("unused")
    override val activityRepository: ActivityRepository get() = polishUnusedStub()
    override val sellerTrustRepository: SellerTrustRepository get() = polishUnusedStub()
    override val fleetRepository: FleetRepository get() = polishUnusedStub()
    override val fleetWorkScheduler: FleetWorkScheduler get() = error("unused")
    override val netBenchHistoryStore: NetBenchHistoryStore get() = error("unused")
    override val sshVaultRepository: SshVaultRepository get() = polishUnusedStub()
    override val sshSessionManager: LiteSshSessionManager get() = error("unused")
    override val overseasIntelRepository: OverseasIntelRepository get() = polishUnusedStub()
}
