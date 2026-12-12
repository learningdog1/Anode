package com.nodeseek.app.data.backup

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.nodeseek.app.data.local.CachedFeedSnapshot
import com.nodeseek.app.data.local.DataStoreBlockedUsersCache
import com.nodeseek.app.data.local.DraftDao
import com.nodeseek.app.data.local.DraftEntity
import com.nodeseek.app.data.local.DraftRepositoryImpl
import com.nodeseek.app.data.local.RadarPreferencesStore
import com.nodeseek.app.data.local.SettingsRepositoryImpl
import com.nodeseek.app.data.local.SoftwareSettingsSecretCipher
import com.nodeseek.app.data.network.CloudflareChallengeDetector
import com.nodeseek.app.data.network.CloudflareChallengeException
import com.nodeseek.app.data.network.NodeSeekApiClient
import com.nodeseek.app.data.network.NodeSeekApiException
import com.nodeseek.app.data.network.UserAgentProvider
import com.nodeseek.app.data.network.WebViewCookieBridge
import com.nodeseek.app.data.radar.FakeRadarDao
import com.nodeseek.app.data.repository.BookmarkAndHistoryRepositoryImpl
import com.nodeseek.app.data.repository.FakeBookmarkDao
import com.nodeseek.app.data.repository.FakeReadHistoryDao
import com.nodeseek.app.data.repository.ForumRepositoryImpl
import com.nodeseek.app.data.repository.RadarRepositoryImpl
import com.nodeseek.app.data.repository.SessionRepositoryImpl
import com.nodeseek.app.data.repository.UserRepositoryImpl
import com.nodeseek.app.data.tgcloud.TgCloudSettingsStore
import com.nodeseek.app.di.DefaultAppContainer
import com.nodeseek.app.domain.backup.RestoreStrategy
import com.nodeseek.app.domain.model.AccountSession
import com.nodeseek.app.domain.model.FeedPageResult
import com.nodeseek.app.domain.model.FeedSort
import com.nodeseek.app.domain.model.FloorAuthor
import com.nodeseek.app.domain.model.TopicSummary
import com.nodeseek.app.domain.radar.RadarPollingSettings
import com.nodeseek.app.domain.tgcloud.TgCloudHealthState
import com.nodeseek.app.navigation.DualPaneTopicViewModelStoreHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class CoreBackupNavAndParserHardeningTest {

    private lateinit var tempDir: File
    private lateinit var ioScope: CoroutineScope
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("core_backup_nav_parser_test").toFile()
        ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        ioScope.cancel()
        tempDir.deleteRecursively()
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val map = ConcurrentHashMap<String, Any>()
        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String?, defValue: String?): String? = (map[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = key != null && map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply { if (key != null) pending[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?): SharedPreferences.Editor = apply { if (key != null) pending[key] = null }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean {
                if (clearAll) map.clear()
                for ((k, v) in pending) {
                    if (v == null) map.remove(k) else map[k] = v
                }
                return true
            }
            override fun apply() { commit() }
        }
    }

    private fun fakeAndroidContext(dir: File): Context {
        val files = File(dir, "files").apply { mkdirs() }
        val noBackup = File(dir, "no_backup").apply { mkdirs() }
        val cache = File(dir, "cache").apply { mkdirs() }
        val prefsByName = ConcurrentHashMap<String, SharedPreferences>()
        return object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = files
            override fun getNoBackupFilesDir(): File = noBackup
            override fun getCacheDir(): File = cache
            override fun getPackageName(): String = "com.nodeseek.app.test"
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
                prefsByName.computeIfAbsent(name ?: "default") { InMemorySharedPreferences() }
        }
    }

    @Test
    fun `DefaultAppContainer wires shared blockedUsersCache singleton into ForumRepositoryImpl and filters blocked authors`() =
        runBlocking {
            val containerDir = File(tempDir, "prod_container_wiring")
            val container = DefaultAppContainer(fakeAndroidContext(containerDir))
            try {
                val forumRepo = container.forumRepository as ForumRepositoryImpl
                val blockedCache = container.blockedUsersCache

                // Verify production ForumRepositoryImpl received the EXACT same blockedUsersCache singleton
                val forumCacheField = ForumRepositoryImpl::class.java.getDeclaredField("blockedUsersCache")
                forumCacheField.isAccessible = true
                assertSame(
                    "DefaultAppContainer must inject singleton blockedUsersCache into ForumRepositoryImpl",
                    blockedCache,
                    forumCacheField.get(forumRepo),
                )

                // Verify UserRepositoryImpl and SharedPreferencesAwayDigestStore also share the exact same singleton
                val userCacheField = UserRepositoryImpl::class.java.getDeclaredField("blockedUsersCache")
                userCacheField.isAccessible = true
                assertSame(blockedCache, userCacheField.get(container.userRepository))

                val awayDigestStoreMethod = DefaultAppContainer::class.java.getDeclaredMethod("getAwayDigestStore")
                awayDigestStoreMethod.isAccessible = true
                val awayDigestStore = awayDigestStoreMethod.invoke(container) as com.nodeseek.app.data.local.AwayDigestStore
                assertSame(blockedCache, awayDigestStore.defaultBlockedUsersCache())

                // Behavioral check: blocking an author immediately filters cached feed & updates observeBlockedUsers()
                blockedCache.replaceAll(listOf(FloorAuthor(uid = 999L, username = "BlockedAuthor")))
                val observed = forumRepo.observeBlockedUsers().first { it.isNotEmpty() }
                assertEquals(listOf(999L), observed.map { it.uid })

                container.feedDiskCache.put(
                    accountUid = 0L,
                    categorySlug = "tech",
                    sort = FeedSort.LATEST_REPLY,
                    snapshot = CachedFeedSnapshot(
                        fetchedAtEpochMillis = System.currentTimeMillis(),
                        result = FeedPageResult(
                            topics = listOf(
                                TopicSummary(1L, "Clean", "tech", "技术", 10L, "Good"),
                                TopicSummary(2L, "Muted", "tech", "技术", 999L, "BlockedAuthor"),
                            ),
                            currentPage = 1,
                            hasNextPage = false,
                        ),
                    ),
                )
                delay(100L)
                val filtered = forumRepo.getCachedFeed("tech", FeedSort.LATEST_REPLY)
                assertEquals(listOf(1L), filtered?.topics?.map { it.id })
            } finally {
                container.applicationScope.cancel()
            }
        }

    @Test
    fun `CloudflareChallengeDetector aligns script#temp-script selector and avoids false CF loop on 200 forum pages`() {
        val rawConfig = """{"allCategory":[{"key":"tech","cn_text":"技术"}]}"""
        val b64 = Base64.getEncoder().encodeToString(rawConfig.toByteArray(Charsets.UTF_8))

        // 1. script#temp-script WITHOUT type="application/json" must be accepted
        CloudflareChallengeDetector.inspectHtmlResponse(
            statusCode = 200,
            headers = Headers.headersOf(),
            htmlBody = """<html><body><div id="nsk-body"></div><script id="temp-script">$b64</script></body></html>""",
            checkingPostAccess = false,
            requireTempScript = true,
        )

        // 2. Normal 200 forum page (#nsk-body present, no challenge markers) missing temp-script must NOT trigger false CF challenge
        CloudflareChallengeDetector.inspectHtmlResponse(
            statusCode = 200,
            headers = Headers.headersOf(),
            htmlBody = """<html><body><div id="nsk-body"><ul class="post-list"></ul></div></body></html>""",
            checkingPostAccess = false,
            requireTempScript = true,
        )

        // 3. Real Cloudflare challenge page MUST still throw CloudflareChallengeException
        try {
            CloudflareChallengeDetector.inspectHtmlResponse(
                statusCode = 200,
                headers = Headers.headersOf(),
                htmlBody = """<html><head><title>Just a moment...</title></head><body><div id="nsk-body"></div></body></html>""",
                checkingPostAccess = false,
                requireTempScript = true,
            )
            fail("Expected CloudflareChallengeException for challenge page")
        } catch (_: CloudflareChallengeException) {
            // Expected
        }
    }

    @Test
    fun `fetchCuratedFeedPage returns empty last page on HTTP 404 for page greater than 1`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(404).setBody("Not Found")
        }

        val baseUrl = server.url("/")
        val okHttp = NodeSeekApiClient.createDefaultHttpClient(
            cookieBridge = WebViewCookieBridge(forceInMemory = true),
            userAgentProvider = UserAgentProvider("AnodeCuratedTest/1.0"),
            additionalTargetHost = baseUrl.host,
        )
        val client = NodeSeekApiClient(httpClient = okHttp, baseOrigin = baseUrl)

        val page2 = client.fetchCuratedFeedPage(page = 2)
        assertTrue(page2.topics.isEmpty())
        assertFalse(page2.hasNextPage)
        assertEquals(2, page2.currentPage)

        // Page 1 404 still surfaces as NodeSeekApiException
        try {
            client.fetchCuratedFeedPage(page = 1)
            fail("Expected NodeSeekApiException on page 1 HTTP 404")
        } catch (err: NodeSeekApiException) {
            assertEquals(404, err.statusCode)
        }
    }

    class SamplePaneViewModel : ViewModel() {
        var cleared: Boolean = false
        override fun onCleared() {
            cleared = true
            super.onCleared()
        }
    }

    @Test
    fun `DualPaneTopicViewModelStoreHolder preserves ViewModelStore across config changes and clears on topic switch or close`() {
        val holder = DualPaneTopicViewModelStoreHolder()

        // Same topicId across rotation/recomposition returns the EXACT same ViewModelStore & ViewModel instance
        val owner1 = holder.ownerFor(888L)
        val vm1 = ViewModelProvider(owner1)[SamplePaneViewModel::class.java]
        val owner1AfterRotation = holder.ownerFor(888L)
        val vm1AfterRotation = ViewModelProvider(owner1AfterRotation)[SamplePaneViewModel::class.java]
        assertSame(owner1.viewModelStore, owner1AfterRotation.viewModelStore)
        assertSame(vm1, vm1AfterRotation)
        assertFalse(vm1.cleared)

        // Switching topicId clears previous topic's ViewModelStore and allocates a fresh store
        val owner2 = holder.ownerFor(999L)
        assertTrue("Previous topic ViewModel must be cleared on topic switch", vm1.cleared)
        assertNotSame(owner1.viewModelStore, owner2.viewModelStore)
        val vm2 = ViewModelProvider(owner2)[SamplePaneViewModel::class.java]
        assertFalse(vm2.cleared)

        // Closing right pane (selectedPaneTopic == null) clears active store cleanly
        holder.clearIfInactive(null)
        assertTrue("Active topic ViewModel must be cleared when right pane closes", vm2.cleared)

        // Leaving host clears any active store in onCleared()
        val owner3 = holder.ownerFor(1000L)
        val vm3 = ViewModelProvider(owner3)[SamplePaneViewModel::class.java]
        val onClearedMethod = ViewModel::class.java.getDeclaredMethod("onCleared")
        onClearedMethod.isAccessible = true
        onClearedMethod.invoke(holder)
        assertTrue("onCleared must clean up active right-pane store", vm3.cleared)
    }

    @Test
    fun `BackupManagerImpl moves DataStore polling outside Room transaction, exposes tgCloudMonitor preview, and handles guest-to-account blocklist boundary`() =
        runBlocking {
            val dir = File(tempDir, "backup_hardening").apply { mkdirs() }
            val settingsDs = PreferenceDataStoreFactory.create(
                scope = ioScope,
                produceFile = { File(dir, "settings.preferences_pb") },
            )
            val radarDs = PreferenceDataStoreFactory.create(
                scope = ioScope,
                produceFile = { File(dir, "radar.preferences_pb") },
            )
            val blockedDs = PreferenceDataStoreFactory.create(
                scope = ioScope,
                produceFile = { File(dir, "blocked.preferences_pb") },
            )

            val inRoomTransaction = AtomicBoolean(false)
            val dataStoreWrittenInsideRoomTx = AtomicBoolean(false)
            val trackingTxRunner = object : LocalRestoreTransactionRunner {
                override suspend fun <R> runInTransaction(block: suspend () -> R): R {
                    inRoomTransaction.set(true)
                    return try {
                        block()
                    } finally {
                        inRoomTransaction.set(false)
                    }
                }
            }

            // Wrap DataStore to assert NO DataStore.updateData happens inside Room transaction!
            val guardedRadarDs = object : androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> by radarDs {
                override suspend fun updateData(
                    transform: suspend (t: androidx.datastore.preferences.core.Preferences) -> androidx.datastore.preferences.core.Preferences,
                ): androidx.datastore.preferences.core.Preferences {
                    if (inRoomTransaction.get()) {
                        dataStoreWrittenInsideRoomTx.set(true)
                    }
                    return radarDs.updateData(transform)
                }
            }

            val cookieBridge = WebViewCookieBridge(forceInMemory = true)
            lateinit var apiClient: NodeSeekApiClient
            val sessionRepo = SessionRepositoryImpl(apiClientProvider = { apiClient }, cookieBridge = cookieBridge)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    when {
                        request.path?.startsWith("/api/block-list/add") == true ->
                            MockResponse().setResponseCode(200).setBody("""{"success":true}""")
                        else -> MockResponse().setResponseCode(500)
                    }
            }
            val baseUrl = server.url("/")
            apiClient = NodeSeekApiClient(
                httpClient = NodeSeekApiClient.createDefaultHttpClient(
                    cookieBridge = cookieBridge,
                    userAgentProvider = UserAgentProvider("AnodeBackupHardening/1.0"),
                    additionalTargetHost = baseUrl.host,
                ),
                baseOrigin = baseUrl,
            )

            val settingsRepo = SettingsRepositoryImpl(settingsDs, ioScope)
            val radarRepo = RadarRepositoryImpl(FakeRadarDao(), RadarPreferencesStore(guardedRadarDs))
            val bookmarkDao = FakeBookmarkDao()
            val readHistoryDao = FakeReadHistoryDao()
            val bookmarkRepo = BookmarkAndHistoryRepositoryImpl({ apiClient }, sessionRepo, bookmarkDao, readHistoryDao)
            val draftRepo = DraftRepositoryImpl(InMemoryDraftDao())
            val blockedCache = DataStoreBlockedUsersCache(blockedDs) { sessionRepo.sessionState.value?.uid ?: 0L }
            val userRepo = UserRepositoryImpl({ apiClient }, sessionRepo, blockedCache)
            val tgCloudStore = TgCloudSettingsStore(
                storeFile = File(dir, "tg_cloud.json"),
                secretCipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey()),
            )
            tgCloudStore.updateSettings {
                it.copy(
                    enabled = true,
                    hostedServerId = "srv-1",
                    healthState = TgCloudHealthState.HEALTHY,
                )
            }

            val backupManager = BackupManagerImpl(
                settingsRepository = settingsRepo,
                radarRepository = radarRepo,
                bookmarkAndHistoryRepository = bookmarkRepo,
                draftRepository = draftRepo,
                userRepository = userRepo,
                sessionRepository = sessionRepo,
                blockedUsersCache = blockedCache,
                transactionRunner = trackingTxRunner,
                fullBackupStores = FullBackupV2Stores(tgCloudSettingsStore = tgCloudStore),
            )

            // Seed guest blocklist and export encrypted v2 backup containing tgCloudMonitor config
            blockedCache.replaceAll(listOf(FloorAuthor(uid = 77L, username = "spam_guest")))
            radarRepo.updatePollingSettings { RadarPollingSettings(foregroundIntervalMinutes = 5) }

            val exported = backupManager.exportEncryptedFullBackup("StrongPass!2026").getOrThrow()

            // 1. Inspect summary exposes hasTgCloudMonitorConfig = true
            val preview = backupManager.inspectEncryptedFullBackup(exported.rawEnvelopeJson, "StrongPass!2026").getOrThrow()
            assertTrue("EncryptedBackupPreviewSummary must expose tgCloudMonitor presence", preview.hasTgCloudMonitorConfig)

            // 2. Restore while signed out (guest slot 0) -> DataStore MUST NOT be touched inside Room transaction!
            blockedCache.clearForUid(0L)
            val restored = backupManager.restoreEncryptedFullBackup(
                rawContent = exported.rawEnvelopeJson,
                passphrase = "StrongPass!2026",
                strategy = RestoreStrategy.OVERWRITE,
            ).getOrThrow()
            assertFalse("DataStore polling write must run strictly OUTSIDE Room transaction", dataStoreWrittenInsideRoomTx.get())
            assertTrue("EncryptedBackupRestoreSummary must report tgCloudMonitorImported", restored.tgCloudMonitorImported)
            assertEquals(listOf("spam_guest"), blockedCache.getBlockedUsersForUid(0L).map { it.username })

            // 3. User now signs in as Account 101 and confirms remote sync -> Account 101 local slot receives blocklist!
            sessionRepo.applyOptimisticSwitchedSession(AccountSession(uid = 101L, username = "Alice"))
            assertTrue("Freshly signed-in Account 101 slot starts empty before explicit sync", blockedCache.getBlockedUsersForUid(101L).isEmpty())
            val syncRes = backupManager.syncBlockedUsersToServer(
                expectedAccountUid = 101L,
                expectedUsername = "Alice",
            ).getOrThrow()
            assertEquals(1, syncRes.syncedCount)
            assertEquals(listOf("spam_guest"), blockedCache.getBlockedUsersForUid(101L).map { it.username })
        }

    private class InMemoryDraftDao : DraftDao {
        private val state = MutableStateFlow<List<DraftEntity>>(emptyList())
        override suspend fun getDraft(accountUid: Long, draftKey: String): DraftEntity? =
            state.value.firstOrNull { it.accountUid == accountUid && it.draftKey == draftKey }
        override fun observeDraft(accountUid: Long, draftKey: String): Flow<DraftEntity?> =
            state.map { list -> list.firstOrNull { it.accountUid == accountUid && it.draftKey == draftKey } }
        override fun observeDrafts(accountUid: Long): Flow<List<DraftEntity>> =
            state.map { list -> list.filter { it.accountUid == accountUid } }
        override suspend fun upsert(entity: DraftEntity) {
            state.value = state.value.filterNot { it.accountUid == entity.accountUid && it.draftKey == entity.draftKey } + entity
        }
        override suspend fun deleteDraft(accountUid: Long, draftKey: String) {
            state.value = state.value.filterNot { it.accountUid == accountUid && it.draftKey == draftKey }
        }
        override suspend fun clearForAccount(accountUid: Long) {
            state.value = state.value.filterNot { it.accountUid == accountUid }
        }
        override suspend fun getAllDrafts(): List<DraftEntity> = state.value
        override suspend fun upsertAll(entities: List<DraftEntity>) { entities.forEach { upsert(it) } }
        override suspend fun clearAll() { state.value = emptyList() }
    }
}
