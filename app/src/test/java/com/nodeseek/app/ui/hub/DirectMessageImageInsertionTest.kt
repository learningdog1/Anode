package com.nodeseek.app.ui.hub

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.nodeseek.app.data.repository.FakeSettingsRepository
import com.nodeseek.app.di.AppContainer
import com.nodeseek.app.domain.model.AccountSession
import com.nodeseek.app.domain.model.DirectMessage
import com.nodeseek.app.domain.model.DirectMessageSummary
import com.nodeseek.app.domain.model.EditorDraft
import com.nodeseek.app.domain.model.NotificationItem
import com.nodeseek.app.domain.model.NotificationKind
import com.nodeseek.app.domain.radar.InAppMessagePopup
import com.nodeseek.app.domain.repository.DraftRepository
import com.nodeseek.app.domain.repository.ImageHostRepository
import com.nodeseek.app.domain.repository.InboxRepository
import com.nodeseek.app.domain.repository.SessionRepository
import com.nodeseek.app.domain.repository.SignInStepResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy

@OptIn(ExperimentalCoroutinesApi::class)
class DirectMessageImageInsertionTest {

    private val testDispatcher = StandardTestDispatcher()

    private val alice = AccountSession(uid = 101L, username = "alice")
    private val bob = AccountSession(uid = 202L, username = "bob")

    private val staticPngBytes = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 'I'.code.toByte(), 'H'.code.toByte(), 'D'.code.toByte(), 'R'.code.toByte(),
    ) + ByteArray(17)
    private val editedJpegBytes = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10, 0x42,
    )
    private val animatedGifBytes = "GIF89a".toByteArray(Charsets.US_ASCII) + ByteArray(8)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class RecordingImageHostRepository(
        private val onUpload: (suspend (ByteArray, String, String?) -> Result<String>)? = null,
    ) : ImageHostRepository {
        data class UploadCall(val bytes: ByteArray, val mimeType: String, val fileName: String?)

        val uploads = mutableListOf<UploadCall>()

        override suspend fun uploadImage(
            bytes: ByteArray,
            mimeType: String,
            deleteAfterDays: Int?,
            fileName: String?,
        ): Result<String> {
            uploads += UploadCall(bytes, mimeType, fileName)
            return onUpload?.invoke(bytes, mimeType, fileName)
                ?: Result.success("https://cdn.nodeimage.com/i/dm_${uploads.size}.png")
        }
    }

    private class FakeDmSessionRepository(
        initial: AccountSession? = null,
    ) : SessionRepository {
        val state = MutableStateFlow(initial)
        override val sessionState: StateFlow<AccountSession?> = state.asStateFlow()
        override val challengeRequired: StateFlow<Boolean> = MutableStateFlow(false)
        override val authVerifiedEpoch: StateFlow<Long> = MutableStateFlow(0L)
        override suspend fun refreshSession(): Result<AccountSession?> = Result.success(state.value)
        override suspend fun signIn(
            username: String,
            password: String,
            turnstileToken: String,
        ): Result<SignInStepResult> = Result.success(SignInStepResult.Authenticated)
        override suspend fun verifyTwoFactor(otpCode: String, otpSession: String): Result<Unit> = Result.success(Unit)
        override suspend fun onWebViewAuthCompleted(): Result<AccountSession?> = Result.success(state.value)
        override suspend fun onWebViewDismissed(): Result<AccountSession?> = Result.success(state.value)
        override suspend fun signOut(): Result<Unit> {
            state.value = null
            return Result.success(Unit)
        }
    }

    private open class FakeDmInboxRepository : InboxRepository {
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
        override suspend fun sendDirectMessage(receiverUid: Long, content: String, isMarkdown: Boolean) =
            Result.success(Unit)
    }

    private class FakeDmDraftRepository : DraftRepository {
        val store = mutableMapOf<Pair<Long, String>, EditorDraft>()
        override fun observeDrafts(accountUid: Long): Flow<List<EditorDraft>> =
            flowOf(store.values.filter { it.accountUid == accountUid })
        override fun observeDraft(accountUid: Long, draftKey: String): Flow<EditorDraft?> =
            flowOf(store[accountUid to draftKey])
        override suspend fun getDraft(accountUid: Long, draftKey: String): EditorDraft? =
            store[accountUid to draftKey]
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

    private fun buildContainer(
        sessionRepository: FakeDmSessionRepository = FakeDmSessionRepository(alice),
        inboxRepository: InboxRepository = FakeDmInboxRepository(),
        draftRepository: FakeDmDraftRepository = FakeDmDraftRepository(),
        settingsRepository: FakeSettingsRepository = FakeSettingsRepository(),
        imageHostRepository: ImageHostRepository = RecordingImageHostRepository(),
    ): AppContainer = Proxy.newProxyInstance(
        AppContainer::class.java.classLoader,
        arrayOf(AppContainer::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "getSessionRepository" -> sessionRepository
            "getInboxRepository" -> inboxRepository
            "getDraftRepository" -> draftRepository
            "getSettingsRepository" -> settingsRepository
            "getImageHostRepository" -> imageHostRepository
            else -> throw UnsupportedOperationException("Unexpected AppContainer call: ${method.name}")
        }
    } as AppContainer

    @Test
    fun `photo upload prompts for missing API key, routes static images through privacy mosaic, auto-enables markdown, and saves draft`() =
        runTest(testDispatcher) {
            val imageHost = RecordingImageHostRepository()
            val settings = FakeSettingsRepository()
            val drafts = FakeDmDraftRepository()
            val vm = DirectMessageViewModel(
                container = buildContainer(
                    draftRepository = drafts,
                    settingsRepository = settings,
                    imageHostRepository = imageHost,
                ),
                peerUid = 303L,
                peerName = "Charlie",
            )
            advanceUntilIdle()

            // 1. Missing API key -> opens key dialog without uploading or opening mosaic editor yet
            vm.onPhotoSelectedForDirectMessage(staticPngBytes, "image/png", "invoice.png")
            assertTrue(vm.uiState.value.showApiKeyDialog)
            assertTrue(vm.uiState.value.hasPendingUploadImage)
            assertNull(vm.uiState.value.pendingPrivacyImage)
            assertEquals(0, imageHost.uploads.size)

            // 2. Save API key -> opens privacy mosaic sheet instead of bypassing it
            vm.saveNodeImageApiKeyAndContinue("0123456789abcdef0123456789abcdef")
            advanceUntilIdle()
            assertFalse(vm.uiState.value.showApiKeyDialog)
            assertFalse(vm.uiState.value.hasPendingUploadImage)
            assertNotNull(vm.uiState.value.pendingPrivacyImage)
            assertEquals(0, imageHost.uploads.size)

            // 3. Confirm mosaic edit -> uploads edited bytes, inserts markdown image, enables Markdown mode
            vm.confirmPrivacyImageUpload(editedJpegBytes, "image/jpeg", "invoice.jpg")
            advanceUntilIdle()
            assertNull(vm.uiState.value.pendingPrivacyImage)
            assertFalse(vm.uiState.value.isUploadingImage)
            assertEquals(1, imageHost.uploads.size)
            assertArrayEquals(editedJpegBytes, imageHost.uploads[0].bytes)
            assertEquals("image/jpeg", imageHost.uploads[0].mimeType)
            assertEquals("![image](https://cdn.nodeimage.com/i/dm_1.png)", vm.uiState.value.draftText)
            assertTrue(vm.uiState.value.isMarkdownMode)

            // Draft saved as markdown
            advanceTimeBy(400L)
            advanceUntilIdle()
            val savedDraft = drafts.store[alice.uid to "dm_303"]
            assertNotNull(savedDraft)
            assertEquals("markdown", savedDraft!!.categorySlug)
            assertEquals("![image](https://cdn.nodeimage.com/i/dm_1.png)", savedDraft.markdownContent)

            // 4. Skip mosaic uploads original bytes on a new line
            vm.onPhotoSelectedForDirectMessage(staticPngBytes, "image/png", "raw.png")
            assertNotNull(vm.uiState.value.pendingPrivacyImage)
            vm.skipPrivacyEditAndUpload()
            advanceUntilIdle()
            assertEquals(2, imageHost.uploads.size)
            assertArrayEquals(staticPngBytes, imageHost.uploads[1].bytes)
            assertEquals(
                "![image](https://cdn.nodeimage.com/i/dm_1.png)\n![image](https://cdn.nodeimage.com/i/dm_2.png)",
                vm.uiState.value.draftText,
            )

            // 5. Dismiss privacy editor cancels upload cleanly
            vm.onPhotoSelectedForDirectMessage(staticPngBytes, "image/png", "cancel.png")
            assertNotNull(vm.uiState.value.pendingPrivacyImage)
            vm.dismissPrivacyEditor()
            advanceUntilIdle()
            assertNull(vm.uiState.value.pendingPrivacyImage)
            assertEquals(2, imageHost.uploads.size)

            // 6. Animated GIF bypasses privacy mosaic and uploads immediately
            vm.onPhotoSelectedForDirectMessage(animatedGifBytes, "image/gif", "party.gif")
            advanceUntilIdle()
            assertNull(vm.uiState.value.pendingPrivacyImage)
            assertEquals(3, imageHost.uploads.size)
            assertArrayEquals(animatedGifBytes, imageHost.uploads[2].bytes)
            assertTrue(vm.uiState.value.draftText.endsWith("\n![image](https://cdn.nodeimage.com/i/dm_3.png)"))
        }

    @Test
    fun `gallery snippet, external image URL, paste auto-markdown, and draft image removal work cleanly`() =
        runTest(testDispatcher) {
            val vm = DirectMessageViewModel(
                container = buildContainer(),
                peerUid = 303L,
                peerName = "Charlie",
            )
            advanceUntilIdle()

            // Insert gallery snippet at cursor inside existing text
            vm.onDraftChanged("前文后文")
            assertFalse(vm.uiState.value.isMarkdownMode)
            vm.insertGalleryImageSnippet(
                snippet = "\n![vps_bill](https://cdn.nodeimage.com/i/bill.png)\n",
                selectionStart = 2,
                selectionEnd = 2,
            )
            assertTrue(vm.uiState.value.isMarkdownMode)
            assertEquals("前文\n![vps_bill](https://cdn.nodeimage.com/i/bill.png)\n后文", vm.uiState.value.draftText)
            assertEquals("前文\n![vps_bill](https://cdn.nodeimage.com/i/bill.png)".length, vm.uiState.value.draftCursorOverride)

            // Invalid external URLs are rejected
            assertFalse(vm.insertImageUrl("javascript:alert(1)"))
            assertFalse(vm.insertImageUrl("https://cdn.example.com/has space.png"))
            assertFalse(vm.insertImageUrl("   "))

            // Valid external URL with brackets in alt text gets sanitized and inserted
            assertTrue(
                vm.insertImageUrl(
                    rawUrl = "https://img.example.com/screen.webp",
                    rawAlt = "[付款截图]",
                ),
            )
            val draftImages = extractDirectMessageDraftImages(vm.uiState.value.draftText)
            assertEquals(2, draftImages.size)
            assertEquals("vps_bill", draftImages[0].altText)
            assertEquals("付款截图", draftImages[1].altText)

            // Remove first image cleanly without leaving doubled blank lines
            vm.removeDraftImage(draftImages[0])
            assertEquals("前文\n后文\n![付款截图](https://img.example.com/screen.webp)", vm.uiState.value.draftText)

            // Remove second image cleanly
            val remaining = extractDirectMessageDraftImages(vm.uiState.value.draftText)
            assertEquals(1, remaining.size)
            vm.removeDraftImage(remaining[0])
            assertEquals("前文\n后文", vm.uiState.value.draftText)

            // Manual paste of image markdown auto-enables Markdown once, but respects explicit toggle off
            vm.toggleMarkdownMode()
            assertFalse(vm.uiState.value.isMarkdownMode)
            vm.onDraftChanged("![pasted](https://cdn.nodeimage.com/i/pasted.png)")
            assertTrue(vm.uiState.value.isMarkdownMode)
            vm.toggleMarkdownMode()
            assertFalse(vm.uiState.value.isMarkdownMode)
            vm.onDraftChanged("![pasted](https://cdn.nodeimage.com/i/pasted.png) 说明")
            assertFalse(vm.uiState.value.isMarkdownMode)
        }

    @Test
    fun `upload failure, system thread guard, and account switch cancellation are isolated cleanly`() =
        runTest(testDispatcher) {
            // 1. System thread rejects all image insertions
            val sysEvents = mutableListOf<String>()
            val sysVm = DirectMessageViewModel(
                container = buildContainer(),
                peerUid = 0L,
                peerName = "系统通知",
            )
            val sysCollector = launch { sysVm.events.collect { sysEvents += it } }
            advanceUntilIdle()
            sysVm.onPhotoSelectedForDirectMessage(staticPngBytes, "image/png", "a.png")
            assertFalse(sysVm.insertImageUrl("https://cdn.nodeimage.com/i/a.png"))
            sysVm.insertGalleryImageSnippet("![a](https://cdn.nodeimage.com/i/a.png)")
            advanceUntilIdle()
            assertEquals("", sysVm.uiState.value.draftText)
            assertTrue(sysEvents.all { it.contains("系统通知") })
            sysCollector.cancel()

            // 2. Upload failure preserves existing draft and clears spinner
            val settings = FakeSettingsRepository().apply {
                setNodeImageApiKey("0123456789abcdef0123456789abcdef")
            }
            val failingHost = RecordingImageHostRepository { _, _, _ ->
                Result.failure(IllegalStateException("NodeImage 限流"))
            }
            val failEvents = mutableListOf<String>()
            val failVm = DirectMessageViewModel(
                container = buildContainer(settingsRepository = settings, imageHostRepository = failingHost),
                peerUid = 303L,
                peerName = "Charlie",
            )
            val failCollector = launch { failVm.events.collect { failEvents += it } }
            advanceUntilIdle()
            failVm.onDraftChanged("已有文字")
            failVm.onPhotoSelectedForDirectMessage(animatedGifBytes, "image/gif", "a.gif")
            advanceUntilIdle()
            assertFalse(failVm.uiState.value.isUploadingImage)
            assertEquals("已有文字", failVm.uiState.value.draftText)
            assertTrue(failEvents.any { it.contains("NodeImage 限流") })
            failCollector.cancel()

            // 3. Account switch during in-flight upload cancels and drops stale upload result
            val sessionRepo = FakeDmSessionRepository(alice)
            val uploadGate = CompletableDeferred<Result<String>>()
            val gatedHost = RecordingImageHostRepository { _, _, _ -> uploadGate.await() }
            val switchVm = DirectMessageViewModel(
                container = buildContainer(
                    sessionRepository = sessionRepo,
                    settingsRepository = settings,
                    imageHostRepository = gatedHost,
                ),
                peerUid = 303L,
                peerName = "Charlie",
            )
            advanceUntilIdle()
            switchVm.onPhotoSelectedForDirectMessage(animatedGifBytes, "image/gif", "in_flight.gif")
            advanceUntilIdle()
            assertTrue(switchVm.uiState.value.isUploadingImage)

            sessionRepo.state.value = bob
            uploadGate.complete(Result.success("https://cdn.nodeimage.com/i/stale.gif"))
            advanceUntilIdle()
            assertFalse(switchVm.uiState.value.isUploadingImage)
            assertEquals("", switchVm.uiState.value.draftText)
            assertEquals(bob.uid, switchVm.uiState.value.currentUid)
        }

    @Test
    fun `image DM sends with markdown enabled, reconciles HTML img server echoes, and restores markdown on failed draft dismiss`() =
        runTest(testDispatcher) {
            var sendFail = true
            var lastSentMarkdown = false
            val serverMessages = mutableListOf(
                DirectMessage(
                    id = 1L,
                    senderUid = 303L,
                    receiverUid = alice.uid,
                    body = "发张截图看看",
                    createdAtIso = "2026-11-24T09:59:00Z",
                    isRead = true,
                ),
            )
            val inbox = object : FakeDmInboxRepository() {
                override suspend fun getConversation(peerUid: Long): Result<List<DirectMessage>> =
                    Result.success(serverMessages.toList())

                override suspend fun sendDirectMessage(
                    receiverUid: Long,
                    content: String,
                    isMarkdown: Boolean,
                ): Result<Unit> {
                    lastSentMarkdown = isMarkdown
                    if (sendFail) return Result.failure(IllegalStateException("网络中断"))
                    // Simulate fixed-window history where server replaces oldest message and echoes HTML <img>
                    serverMessages.clear()
                    serverMessages += DirectMessage(
                        id = 2L,
                        senderUid = alice.uid,
                        receiverUid = receiverUid,
                        body = """<p>看看这张图</p><p><img src="https://cdn.nodeimage.com/i/echo.png" alt="image"></p>""",
                        isMarkdown = true,
                        createdAtIso = "2026-11-24T10:00:00Z",
                        isRead = true,
                    )
                    return Result.success(Unit)
                }
            }

            val vm = DirectMessageViewModel(
                container = buildContainer(inboxRepository = inbox),
                peerUid = 303L,
                peerName = "Charlie",
            )
            advanceUntilIdle()

            vm.onDraftChanged("看看这张图")
            assertTrue(vm.insertImageUrl("https://cdn.nodeimage.com/i/echo.png"))
            assertTrue(vm.uiState.value.isMarkdownMode)

            // Failed send -> dismiss restores both draft content and markdown mode
            vm.sendMessage()
            advanceUntilIdle()
            assertTrue(lastSentMarkdown)
            val failed = vm.uiState.value.pendingMessages.single()
            assertEquals(PendingDirectMessageState.FAILED, failed.state)

            vm.toggleMarkdownMode()
            assertFalse(vm.uiState.value.isMarkdownMode)
            vm.dismissPendingMessage(failed.localId, restoreToDraft = true)
            assertTrue(vm.uiState.value.isMarkdownMode)
            assertEquals("看看这张图\n![image](https://cdn.nodeimage.com/i/echo.png)", vm.uiState.value.draftText)

            // Successful send -> server echoes HTML <img> with same list size -> pending message reconciles cleanly
            sendFail = false
            vm.sendMessage()
            advanceUntilIdle()
            assertTrue(lastSentMarkdown)
            assertTrue(vm.uiState.value.pendingMessages.isEmpty())
            assertEquals(1, vm.uiState.value.messages.size)
        }

    @Test
    fun `clearing DirectMessageViewModel before 300ms debounce flushes pending draft and blank deletion`() =
        runTest(testDispatcher) {
            val drafts = FakeDmDraftRepository()
            val container = buildContainer(draftRepository = drafts)
            val flushScope = CoroutineScope(SupervisorJob() + testDispatcher)
            try {
                // 1. Typing and exiting within 100ms (< 300ms debounce) flushes draft on onCleared()
                val store1 = ViewModelStore()
                val vm1 = ViewModelProvider(
                    store1,
                    object : ViewModelProvider.Factory {
                        @Suppress("UNCHECKED_CAST")
                        override fun <T : ViewModel> create(modelClass: Class<T>): T =
                            DirectMessageViewModel(
                                container = container,
                                peerUid = 303L,
                                peerName = "Charlie",
                                draftFlushScope = flushScope,
                            ) as T
                    },
                )[DirectMessageViewModel::class.java]
                advanceUntilIdle()

                vm1.onDraftChanged("还没发出去的私信内容")
                advanceTimeBy(100)
                assertNull("Draft should not yet be saved before 300ms debounce", drafts.getDraft(alice.uid, "dm_303"))

                store1.clear()
                advanceUntilIdle()
                val flushed = drafts.getDraft(alice.uid, "dm_303")
                assertNotNull("onCleared must flush pending DM draft immediately", flushed)
                assertEquals("还没发出去的私信内容", flushed!!.markdownContent)

                // 2. Clearing draft text and exiting before 300ms flushes deletion cleanly
                val store2 = ViewModelStore()
                val vm2 = ViewModelProvider(
                    store2,
                    object : ViewModelProvider.Factory {
                        @Suppress("UNCHECKED_CAST")
                        override fun <T : ViewModel> create(modelClass: Class<T>): T =
                            DirectMessageViewModel(
                                container = container,
                                peerUid = 303L,
                                peerName = "Charlie",
                                draftFlushScope = flushScope,
                            ) as T
                    },
                )[DirectMessageViewModel::class.java]
                advanceUntilIdle()
                assertEquals("还没发出去的私信内容", vm2.uiState.value.draftText)

                vm2.onDraftChanged("")
                advanceTimeBy(100)
                assertNotNull("Draft deletion not yet flushed before debounce", drafts.getDraft(alice.uid, "dm_303"))

                store2.clear()
                advanceUntilIdle()
                assertNull("onCleared must flush blank draft deletion", drafts.getDraft(alice.uid, "dm_303"))
            } finally {
                flushScope.cancel()
            }
        }
}
