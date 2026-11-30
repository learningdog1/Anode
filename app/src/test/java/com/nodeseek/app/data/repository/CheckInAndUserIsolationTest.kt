package com.nodeseek.app.data.repository

import com.nodeseek.app.data.local.BlockedUsersCache
import com.nodeseek.app.data.network.NodeSeekApiClient
import com.nodeseek.app.data.network.UserAgentProvider
import com.nodeseek.app.data.network.WebViewCookieBridge
import com.nodeseek.app.domain.model.AccountSession
import com.nodeseek.app.domain.model.FloorAuthor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CheckInAndUserIsolationTest {

    private lateinit var server: MockWebServer
    private lateinit var cookieBridge: WebViewCookieBridge
    private lateinit var sessionRepository: SessionRepositoryImpl
    private lateinit var apiClient: NodeSeekApiClient

    private val alice = AccountSession(uid = 1001L, username = "Alice", drumsticks = 500)
    private val bob = AccountSession(uid = 2002L, username = "Bob", drumsticks = 800)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        cookieBridge = WebViewCookieBridge(forceInMemory = true)
        val baseUrl = server.url("/")
        val okHttp = NodeSeekApiClient.createDefaultHttpClient(
            cookieBridge = cookieBridge,
            userAgentProvider = UserAgentProvider("AnodeIsolationTest/1.0"),
            additionalTargetHost = baseUrl.host,
        )
        sessionRepository = SessionRepositoryImpl(
            apiClientProvider = { apiClient },
            cookieBridge = cookieBridge,
        )
        apiClient = NodeSeekApiClient(
            httpClient = okHttp,
            baseOrigin = baseUrl,
            rssUrl = server.url("/rss.xml"),
            nodeImageOrigin = baseUrl,
            onConfigObserved = sessionRepository::onConfigPayloadObserved,
        )
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    @Test
    fun `CheckInRepositoryImpl isolates in-flight page-1 board across account switches`() = runBlocking {
        val aliceRequestEntered = CountDownLatch(1)
        val releaseAliceRequest = CountDownLatch(1)
        val boardCalls = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val callNum = boardCalls.incrementAndGet()
                return if (callNum == 1) {
                    aliceRequestEntered.countDown()
                    releaseAliceRequest.await(5, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(200).setBody(
                        """{"success":true,"total":1,"order":1,"record":{"member_id":1001,"gain":9,"created_at":"2026-11-24T08:00:00+08:00"},"list":[{"member_id":1001,"member_name":"Alice","gain":9}]}""",
                    )
                } else {
                    MockResponse().setResponseCode(200).setBody(
                        """{"success":true,"total":1,"order":null,"record":null,"list":[{"member_id":1001,"member_name":"Alice","gain":9}]}""",
                    )
                }
            }
        }

        val checkInRepo = CheckInRepositoryImpl(
            apiClientProvider = { apiClient },
            sessionRepository = sessionRepository,
            clockMillis = { java.time.Instant.parse("2026-11-24T01:00:00Z").toEpochMilli() },
        )

        sessionRepository.applyOptimisticSwitchedSession(alice)
        val aliceDeferred = async(Dispatchers.IO) { checkInRepo.getCheckInBoard(page = 1, forceRefresh = true) }
        assertTrue(aliceRequestEntered.await(5, TimeUnit.SECONDS))

        // Switch to Bob while Alice's board request is in flight
        checkInRepo.clearCachedStatus()
        sessionRepository.applyOptimisticSwitchedSession(bob)

        val bobResult = checkInRepo.getCheckInBoard(page = 1, forceRefresh = false).getOrThrow()
        assertFalse("Bob must NOT inherit Alice's checked-in status", bobResult.hasCheckedInToday)
        assertEquals(2, boardCalls.get())

        // Release Alice's slow request -> must NOT overwrite Bob's checkInStatus
        releaseAliceRequest.countDown()
        aliceDeferred.await()
        assertFalse(checkInRepo.checkInStatus.value?.hasCheckedInToday ?: false)
    }

    @Test
    fun `CheckInRepositoryImpl prevents pre-check-in board fetch from clobbering post-check-in status`() = runBlocking {
        val boardEntered = CountDownLatch(1)
        val releaseFirstBoard = CountDownLatch(1)
        val boardCallCount = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.contains("/api/attendance") && request.method == "POST" -> {
                        MockResponse().setResponseCode(200).setBody(
                            """{"success":true,"gain":5,"current":505,"message":"签到成功，获得 5 个鸡腿"}""",
                        )
                    }
                    path.contains("/api/attendance/board") -> {
                        val n = boardCallCount.incrementAndGet()
                        if (n == 1) {
                            boardEntered.countDown()
                            releaseFirstBoard.await(5, TimeUnit.SECONDS)
                            MockResponse().setResponseCode(200).setBody(
                                """{"success":true,"total":1,"order":null,"record":null,"list":[]}""",
                            )
                        } else {
                            MockResponse().setResponseCode(200).setBody(
                                """{"success":true,"total":1,"order":1,"record":{"member_id":1001,"gain":5,"created_at":"2026-11-24T08:05:00+08:00"},"list":[{"member_id":1001,"member_name":"Alice","gain":5}]}""",
                            )
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val checkInRepo = CheckInRepositoryImpl(
            apiClientProvider = { apiClient },
            sessionRepository = sessionRepository,
            clockMillis = { java.time.Instant.parse("2026-11-24T01:05:00Z").toEpochMilli() },
        )
        sessionRepository.applyOptimisticSwitchedSession(alice)

        // Start board fetch #1 (returns not-checked-in)
        val staleBoard = async(Dispatchers.IO) { checkInRepo.getCheckInBoard(page = 1, forceRefresh = true) }
        assertTrue(boardEntered.await(5, TimeUnit.SECONDS))

        // Perform check-in while board #1 is still in flight
        val checkedIn = checkInRepo.checkIn(randomReward = false).getOrThrow()
        assertTrue(checkedIn.hasCheckedInToday)
        assertEquals(5, checkedIn.todayGain)
        assertTrue(checkInRepo.checkInStatus.value?.hasCheckedInToday == true)

        // Now stale board #1 completes -> must NOT overwrite _checkInStatus back to false!
        releaseFirstBoard.countDown()
        staleBoard.await()
        assertTrue(
            "Stale pre-check-in board must not revert checkInStatus to false",
            checkInRepo.checkInStatus.value?.hasCheckedInToday == true,
        )
    }

    @Test
    fun `CheckInRepositoryImpl handles already-checked-in gracefully even when board sync fails`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.contains("/api/attendance") && request.method == "POST" -> {
                        MockResponse().setResponseCode(200).setBody(
                            """{"success":false,"message":"今天已签到，请勿重复操作"}""",
                        )
                    }
                    else -> MockResponse().setResponseCode(500).setBody("internal error")
                }
            }
        }

        val checkInRepo = CheckInRepositoryImpl(
            apiClientProvider = { apiClient },
            sessionRepository = sessionRepository,
        )
        sessionRepository.applyOptimisticSwitchedSession(alice)

        val result = checkInRepo.checkIn(randomReward = false)
        assertTrue("Already-checked-in must still succeed even if follow-up board fails", result.isSuccess)
        assertTrue(result.getOrThrow().hasCheckedInToday)
        assertTrue(checkInRepo.checkInStatus.value?.hasCheckedInToday == true)
        assertTrue(CheckInRepositoryImpl.isAlreadyCheckedInMessage("Already checked in today"))
        assertTrue(CheckInRepositoryImpl.isAlreadyCheckedInMessage("您今天已经签到了"))
    }

    @Test
    fun `UserRepositoryImpl skips blockedUsersCache mutation when session switches mid-flight`() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                return MockResponse().setResponseCode(200).setBody(
                    """{"success":true,"data":[{"block_member_id":999,"block_member_name":"AliceBlockedUser"}]}""",
                )
            }
        }

        val cacheWritesByUid = mutableMapOf<Long, List<FloorAuthor>>()
        val fakeCache = object : BlockedUsersCache {
            override suspend fun getBlockedUsers(): List<FloorAuthor> =
                cacheWritesByUid[sessionRepository.sessionState.value?.uid ?: 0L].orEmpty()
            override suspend fun replaceAll(users: List<FloorAuthor>) {
                cacheWritesByUid[sessionRepository.sessionState.value?.uid ?: 0L] = users
            }
            override suspend fun mergeAll(users: List<FloorAuthor>) {
                val uid = sessionRepository.sessionState.value?.uid ?: 0L
                cacheWritesByUid[uid] = (cacheWritesByUid[uid].orEmpty() + users).distinctBy { it.uid }
            }
            override suspend fun recordBlockedByName(username: String) {
                val uid = sessionRepository.sessionState.value?.uid ?: 0L
                cacheWritesByUid[uid] = cacheWritesByUid[uid].orEmpty() + FloorAuthor(0L, username)
            }
            override suspend fun removeByUid(uid: Long) {
                val activeUid = sessionRepository.sessionState.value?.uid ?: 0L
                cacheWritesByUid[activeUid] = cacheWritesByUid[activeUid].orEmpty().filterNot { it.uid == uid }
            }
        }

        val userRepo = UserRepositoryImpl(
            apiClientProvider = { apiClient },
            sessionRepository = sessionRepository,
            blockedUsersCache = fakeCache,
        )

        sessionRepository.applyOptimisticSwitchedSession(alice)
        val aliceJob = async(Dispatchers.IO) { userRepo.getBlockedUsers() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        // Switch to Bob before Alice's listBlockedUsers completes
        sessionRepository.applyOptimisticSwitchedSession(bob)
        release.countDown()
        aliceJob.await()

        assertTrue(
            "Alice's blocked users must NOT overwrite Bob's blockedUsersCache",
            cacheWritesByUid[bob.uid].isNullOrEmpty(),
        )
    }

    @Test
    fun `InboxRepositoryImpl clears thread unreadCount to zero when server confirms conversation read`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.contains("/api/notification/message/list") -> {
                        MockResponse().setResponseCode(200).setBody(
                            """{"success":true,"msgArray":[{"id":101,"sender_id":2002,"sender_name":"Bob","receiver_id":1001,"receiver_name":"Alice","content":"Hi Alice","is_markdown":false,"viewed":0,"created_at":"2026-11-24T01:00:00Z"},{"id":102,"sender_id":2002,"sender_name":"Bob","receiver_id":1001,"receiver_name":"Alice","content":"Second msg","is_markdown":false,"viewed":0,"created_at":"2026-11-24T01:01:00Z"}]}""",
                        )
                    }
                    path.contains("/api/notification/message/with/") -> {
                        MockResponse().setResponseCode(200).setBody(
                            """{"success":true,"talkTo":{"member_id":2002,"member_name":"Bob"},"msgArray":[{"id":101,"sender_id":2002,"sender_name":"Bob","receiver_id":1001,"receiver_name":"Alice","content":"Hi Alice","is_markdown":false,"viewed":1,"created_at":"2026-11-24T01:00:00Z"},{"id":102,"sender_id":2002,"sender_name":"Bob","receiver_id":1001,"receiver_name":"Alice","content":"Second msg","is_markdown":false,"viewed":1,"created_at":"2026-11-24T01:01:00Z"}]}""",
                        )
                    }
                    else -> MockResponse().setResponseCode(200).setBody("""{"success":true,"data":[]}""")
                }
            }
        }

        val inboxRepo = InboxRepositoryImpl(
            apiClientProvider = { apiClient },
            sessionRepository = sessionRepository,
        )
        sessionRepository.applyOptimisticSwitchedSession(alice)

        val initialThreads = inboxRepo.getMessageThreads().getOrThrow()
        assertEquals(1, initialThreads.size)
        assertFalse(initialThreads.first().isRead)
        assertEquals(2, initialThreads.first().unreadCount)

        // Opening conversation returns all messages viewed -> thread must clear isRead=true AND unreadCount=0
        inboxRepo.getConversation(2002L).getOrThrow()
        val updatedThread = inboxRepo.messageThreads.value.firstOrNull { it.peerUid == 2002L }
        assertNotNull(updatedThread)
        assertTrue(updatedThread!!.isRead)
        assertEquals(0, updatedThread.unreadCount)
    }
}
