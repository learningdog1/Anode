package com.nodeseek.app.data.tgcloud

import com.nodeseek.app.data.backup.BackupManagerImpl
import com.nodeseek.app.data.backup.BackupRestoreJournalEntry
import com.nodeseek.app.data.backup.BackupRestoreJournalStore
import com.nodeseek.app.data.backup.FullBackupV2Stores
import com.nodeseek.app.data.backup.InMemoryBackupRestoreJournalStore
import com.nodeseek.app.data.local.InMemoryBlockedUsersCache
import com.nodeseek.app.data.local.SoftwareSettingsSecretCipher
import com.nodeseek.app.domain.backup.AppSettingsBackupDto
import com.nodeseek.app.domain.backup.RestoreStrategy
import com.nodeseek.app.domain.model.AccountSession
import com.nodeseek.app.domain.model.AppSettings
import com.nodeseek.app.domain.model.BookmarkedTopic
import com.nodeseek.app.domain.model.EditorDraft
import com.nodeseek.app.domain.model.FloorAuthor
import com.nodeseek.app.domain.model.ReadHistoryEntry
import com.nodeseek.app.domain.model.ThemeMode
import com.nodeseek.app.domain.model.TopicSummary
import com.nodeseek.app.domain.model.UserProfile
import com.nodeseek.app.domain.model.UserReplyExcerpt
import com.nodeseek.app.domain.radar.KeywordMatchMode
import com.nodeseek.app.domain.radar.KeywordWatchRule
import com.nodeseek.app.domain.radar.LocalAlertRecord
import com.nodeseek.app.domain.radar.RadarPollingSettings
import com.nodeseek.app.domain.radar.RadarRepository
import com.nodeseek.app.domain.radar.TrackedTopic
import com.nodeseek.app.domain.repository.BookmarkAndHistoryRepository
import com.nodeseek.app.domain.repository.DraftRepository
import com.nodeseek.app.domain.repository.SessionRepository
import com.nodeseek.app.domain.repository.SettingsRepository
import com.nodeseek.app.domain.repository.SignInStepResult
import com.nodeseek.app.domain.repository.UserRepository
import com.nodeseek.app.domain.tgcloud.TgCloudHealthState
import com.nodeseek.app.domain.tgcloud.TgCloudHostSettings
import com.nodeseek.app.domain.tgcloud.TgCloudModuleId
import com.nodeseek.app.domain.tgcloud.TgCloudModuleRuntimeSnapshot
import com.nodeseek.app.domain.tgcloud.TgCloudModuleStatus
import com.nodeseek.app.domain.tgcloud.TgCloudPollingTier
import com.nodeseek.app.domain.tgcloud.TgCloudSecrets
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
class TgCloudSettingsStoreTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("tgcloud_store_test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun `store encrypts all secret fields on disk and round-trips settings secrets and module snapshots`() = runTest {
        val storeFile = File(tempDir, TgCloudSettingsStore.STORE_FILE_NAME)
        val cipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey())
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val store = TgCloudSettingsStore(storeFile = storeFile, secretCipher = cipher, ioDispatcher = dispatcher)

        store.updateSettings {
            TgCloudHostSettings(
                enabled = true,
                hostedServerId = "vps-tokyo-1",
                hostedServerAlias = "Tokyo DMIT",
                pollingTier = TgCloudPollingTier.FAST,
                boundAccountUid = 42001L,
                boundAccountUsername = "MainUser",
                useManualCookieOverride = true,
                seekMailCloudOtpEnabled = true,
                interactiveStatusCommandEnabled = true,
                healthState = TgCloudHealthState.PARTIAL_DEGRADED,
                keepAliveModeLabel = "systemd",
                lastSyncedEpochMillis = 1_700_000_001_000L,
                lastHeartbeatEpochMillis = 1_700_000_002_000L,
                lastPulledEventEpochMillis = 1_700_000_003_000L,
                lastErrorSummary = "站内消息触发安全验证",
                statusCommandConflictDisabled = true,
                credentialUploadConsented = true,
            )
        }
        store.updateSecrets {
            TgCloudSecrets(
                manualCookieHeader = "session=top_secret_cookie_val; smac=secret_smac",
                manualUserAgent = "CustomCloudUA/9.9 SecretAgent",
                outboundProxyUrl = "socks5h://proxyUser:proxyPass@10.20.30.40:1080",
            )
        }
        store.updateModuleSnapshots(
            mapOf(
                TgCloudModuleId.INBOX to TgCloudModuleRuntimeSnapshot(
                    moduleId = TgCloudModuleId.INBOX,
                    status = TgCloudModuleStatus.PAUSED_CF_CHALLENGE,
                    lastCheckedEpochMillis = 1_700_000_004_000L,
                    consecutiveErrors = 1,
                    lastErrorMessage = "Cloudflare 403",
                ),
                TgCloudModuleId.RADAR_KEYWORD to TgCloudModuleRuntimeSnapshot(
                    moduleId = TgCloudModuleId.RADAR_KEYWORD,
                    status = TgCloudModuleStatus.HEALTHY,
                    totalHitsCount = 5L,
                ),
            ),
        )

        val rawDiskJson = storeFile.readText(Charsets.UTF_8)
        assertFalse("manualCookieHeader leaked in plaintext", rawDiskJson.contains("top_secret_cookie_val"))
        assertFalse("manualUserAgent leaked in plaintext", rawDiskJson.contains("CustomCloudUA/9.9"))
        assertFalse("outboundProxyUrl leaked in plaintext", rawDiskJson.contains("proxyUser:proxyPass"))
        assertTrue("Expected AES-GCM software envelope prefix", rawDiskJson.contains("v1:sw:"))

        val reloaded = TgCloudSettingsStore(storeFile = storeFile, secretCipher = cipher, ioDispatcher = dispatcher)
        val persisted = reloaded.ensureLoaded()
        assertTrue(persisted.settings.enabled)
        assertEquals("vps-tokyo-1", persisted.settings.hostedServerId)
        assertEquals("Tokyo DMIT", persisted.settings.hostedServerAlias)
        assertEquals(TgCloudPollingTier.FAST, persisted.settings.pollingTier)
        assertEquals(42001L, persisted.settings.boundAccountUid)
        assertEquals("MainUser", persisted.settings.boundAccountUsername)
        assertEquals(TgCloudHealthState.PARTIAL_DEGRADED, persisted.settings.healthState)
        assertTrue(persisted.settings.statusCommandConflictDisabled)
        assertEquals("session=top_secret_cookie_val; smac=secret_smac", persisted.secrets.manualCookieHeader)
        assertEquals("CustomCloudUA/9.9 SecretAgent", persisted.secrets.manualUserAgent)
        assertEquals("socks5h://proxyUser:proxyPass@10.20.30.40:1080", persisted.secrets.outboundProxyUrl)
        assertEquals(TgCloudModuleStatus.PAUSED_CF_CHALLENGE, persisted.moduleSnapshots[TgCloudModuleId.INBOX]?.status)
        assertEquals(TgCloudModuleStatus.HEALTHY, persisted.moduleSnapshots[TgCloudModuleId.RADAR_KEYWORD]?.status)
        assertEquals(5L, persisted.moduleSnapshots[TgCloudModuleId.RADAR_KEYWORD]?.totalHitsCount)

        reloaded.clear()
        assertFalse(storeFile.exists())
        assertFalse(reloaded.settingsFlow.value.enabled)
        assertEquals("", reloaded.secretsFlow.value.manualCookieHeader)
        assertTrue(reloaded.moduleSnapshotsFlow.value.isEmpty())
    }

    @Test
    fun `proxy URL validator accepts http https socks5 socks5h and rejects malformed URLs`() {
        assertTrue(TgCloudSettingsStore.isValidOutboundProxyUrl(""))
        assertTrue(TgCloudSettingsStore.isValidOutboundProxyUrl("http://127.0.0.1:7890"))
        assertTrue(TgCloudSettingsStore.isValidOutboundProxyUrl("https://user:pass@proxy.example.com:8443"))
        assertTrue(TgCloudSettingsStore.isValidOutboundProxyUrl("socks5://10.0.0.1:1080"))
        assertTrue(TgCloudSettingsStore.isValidOutboundProxyUrl("socks5h://user:pass@proxy.internal:1080"))

        assertFalse(TgCloudSettingsStore.isValidOutboundProxyUrl("ftp://proxy.example.com:21"))
        assertFalse(TgCloudSettingsStore.isValidOutboundProxyUrl("not-a-url"))
        assertFalse(TgCloudSettingsStore.isValidOutboundProxyUrl("http://proxy.example.com:8080 bad"))
        assertFalse(TgCloudSettingsStore.isValidOutboundProxyUrl("socks5://"))
    }

    @Test
    fun `v1 plaintext backup excludes TgCloudSecrets while v2 encrypted backup round-trips and rolls back atomically`() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val cipherA = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey())
            val cipherB = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey())
            val storeA = TgCloudSettingsStore(
                storeFile = File(tempDir, "device_a_tgcloud.json"),
                secretCipher = cipherA,
                ioDispatcher = dispatcher,
            )
            storeA.updateSettings {
                TgCloudHostSettings(
                    enabled = true,
                    hostedServerId = "srv-sg-1",
                    hostedServerAlias = "SG Primary",
                    pollingTier = TgCloudPollingTier.ECO,
                    boundAccountUid = 7788L,
                    boundAccountUsername = "CloudOwner",
                    useManualCookieOverride = true,
                    seekMailCloudOtpEnabled = true,
                    interactiveStatusCommandEnabled = false,
                    healthState = TgCloudHealthState.HEALTHY,
                    credentialUploadConsented = true,
                )
            }
            storeA.updateSecrets {
                TgCloudSecrets(
                    manualCookieHeader = "session=ultra_secret_v2_cookie",
                    manualUserAgent = "BackupUA/1.0",
                    outboundProxyUrl = "socks5h://127.0.0.1:10808",
                )
            }

            val managerA = createMinimalBackupManager(tgCloudSettingsStore = storeA)

            // 1. Plaintext v1 export MUST strictly exclude all TgCloud secrets and settings
            val v1Json = managerA.exportBackupJson(includeApiKeys = true).getOrThrow()
            assertFalse(v1Json.contains("ultra_secret_v2_cookie"))
            assertFalse(v1Json.contains("BackupUA/1.0"))
            assertFalse(v1Json.contains("socks5h://127.0.0.1:10808"))
            assertFalse(v1Json.contains("tgCloudMonitor"))

            // 2. Encrypted v2 export MUST include settings & secrets inside ciphertext and restore onto Device B
            val passphrase = "StrongBackupPassword!2026"
            val exportedV2 = managerA.exportEncryptedFullBackup(passphrase).getOrThrow()
            assertFalse(exportedV2.rawEnvelopeJson.contains("ultra_secret_v2_cookie"))

            val storeBFile = File(tempDir, "device_b_tgcloud.json")
            val storeB = TgCloudSettingsStore(
                storeFile = storeBFile,
                secretCipher = cipherB,
                ioDispatcher = dispatcher,
            )
            val managerB = createMinimalBackupManager(tgCloudSettingsStore = storeB)

            val restoreResult = managerB.restoreEncryptedFullBackup(
                rawContent = exportedV2.rawEnvelopeJson,
                passphrase = passphrase,
                strategy = RestoreStrategy.OVERWRITE,
            )
            assertTrue("Expected v2 restore to succeed: ${restoreResult.exceptionOrNull()}", restoreResult.isSuccess)

            val restoredOnB = storeB.ensureLoaded()
            assertTrue(restoredOnB.settings.enabled)
            assertEquals("srv-sg-1", restoredOnB.settings.hostedServerId)
            assertEquals(TgCloudPollingTier.ECO, restoredOnB.settings.pollingTier)
            assertEquals(7788L, restoredOnB.settings.boundAccountUid)
            assertEquals("session=ultra_secret_v2_cookie", restoredOnB.secrets.manualCookieHeader)
            assertEquals("BackupUA/1.0", restoredOnB.secrets.manualUserAgent)
            assertEquals("socks5h://127.0.0.1:10808", restoredOnB.secrets.outboundProxyUrl)
            // Verify re-encrypted on Device B disk (not plaintext)
            val deviceBRaw = storeBFile.readText(Charsets.UTF_8)
            assertFalse(deviceBRaw.contains("ultra_secret_v2_cookie"))
            assertTrue(deviceBRaw.contains("v1:sw:"))

            // 3. Atomic rollback on mid-restore failure restores pre-existing TgCloud state cleanly
            val failingStoreFile = File(tempDir, "rollback_tgcloud.json")
            val rollbackStore = TgCloudSettingsStore(
                storeFile = failingStoreFile,
                secretCipher = cipherB,
                ioDispatcher = dispatcher,
            )
            rollbackStore.updateSettings {
                TgCloudHostSettings(
                    enabled = true,
                    hostedServerId = "original-vps",
                    hostedServerAlias = "Original VPS",
                    healthState = TgCloudHealthState.HEALTHY,
                )
            }
            rollbackStore.updateSecrets {
                TgCloudSecrets(manualCookieHeader = "session=original_keep_me")
            }

            // Simulate a store failure during restore by throwing inside a fake journal/store
            val failingJournal = InMemoryBackupRestoreJournalStore()
            val failingManager = createMinimalBackupManager(
                tgCloudSettingsStore = rollbackStore,
                journalStore = failingJournal,
                failOnDraftRestore = true,
            )
            val failedRestore = failingManager.restoreEncryptedFullBackup(
                rawContent = exportedV2.rawEnvelopeJson,
                passphrase = passphrase,
                strategy = RestoreStrategy.OVERWRITE,
            )
            assertTrue(failedRestore.isFailure)
            // Original TgCloud state must remain completely intact!
            val afterRollback = rollbackStore.ensureLoaded()
            assertEquals("original-vps", afterRollback.settings.hostedServerId)
            assertEquals("session=original_keep_me", afterRollback.secrets.manualCookieHeader)

            // 4. Simulated crash recovery: write pending journal + sidecar, mutate store, then recover
            val preCrashBackup = rollbackStore.exportForBackup()
            rollbackStore.writeRollbackSnapshot(preCrashBackup)
            failingJournal.writePending(
                BackupRestoreJournalEntry(
                    journalVersion = BackupRestoreJournalEntry.FULL_V2_JOURNAL_VERSION,
                    journalId = "crash-test-1",
                    createdAtEpochMillis = 1000L,
                    strategy = RestoreStrategy.OVERWRITE,
                    preRestoreSnapshot = exportedV2.bundle.toCoreV1Bundle(),
                    preRestoreFullSnapshot = exportedV2.bundle,
                ),
            )
            // Corrupt live store as if crash happened right after writing incoming data
            rollbackStore.updateSettings { it.copy(hostedServerId = "crashed-partial-vps") }
            rollbackStore.updateSecrets { TgCloudSecrets(manualCookieHeader = "session=corrupted_mid_restore") }

            val recoveryResult = failingManager.recoverPendingRestoreIfNeeded()
            assertTrue(recoveryResult.isSuccess)
            assertEquals(true, recoveryResult.getOrNull())
            val recovered = rollbackStore.ensureLoaded()
            assertEquals("original-vps", recovered.settings.hostedServerId)
            assertEquals("session=original_keep_me", recovered.secrets.manualCookieHeader)

            // 5. Invalid proxy URL with credentials in v2 backup is rejected upfront without echoing userinfo!
            val badProxyStore = TgCloudSettingsStore(
                storeFile = File(tempDir, "bad_proxy_tgcloud.json"),
                secretCipher = cipherA,
                ioDispatcher = dispatcher,
            )
            badProxyStore.updateSecrets {
                TgCloudSecrets(outboundProxyUrl = "ftp://admin:SUPER_SECRET_PROXY_PASS@10.0.0.1:21")
            }
            val badManager = createMinimalBackupManager(tgCloudSettingsStore = badProxyStore)
            val badExport = badManager.exportEncryptedFullBackup(passphrase).getOrThrow()
            val badRestore = managerB.restoreEncryptedFullBackup(
                rawContent = badExport.rawEnvelopeJson,
                passphrase = passphrase,
                strategy = RestoreStrategy.OVERWRITE,
            )
            assertTrue(badRestore.isFailure)
            val errMsg = badRestore.exceptionOrNull()?.message.orEmpty()
            assertFalse("Error message leaked proxy credentials", errMsg.contains("SUPER_SECRET_PROXY_PASS"))
            assertFalse("Error message echoed raw proxy URL", errMsg.contains("ftp://"))
        }

    private fun createMinimalBackupManager(
        tgCloudSettingsStore: TgCloudSettingsStore,
        journalStore: BackupRestoreJournalStore = InMemoryBackupRestoreJournalStore(),
        failOnDraftRestore: Boolean = false,
    ): BackupManagerImpl = BackupManagerImpl(
        settingsRepository = FakeBackupSettingsRepo(),
        radarRepository = FakeBackupRadarRepo(),
        bookmarkAndHistoryRepository = FakeBackupBookmarkRepo(),
        draftRepository = FakeBackupDraftRepo(failOnRestore = failOnDraftRestore),
        userRepository = FakeBackupUserRepo(),
        sessionRepository = FakeBackupSessionRepo(),
        blockedUsersCache = InMemoryBlockedUsersCache(),
        restoreJournalStore = journalStore,
        fullBackupStores = FullBackupV2Stores(
            tgCloudSettingsStore = tgCloudSettingsStore,
        ),
    )

    private class FakeBackupSettingsRepo : SettingsRepository {
        private val _settings = MutableStateFlow(AppSettings())
        override val settings: StateFlow<AppSettings> = _settings.asStateFlow()
        override val recentSearchQueries: StateFlow<List<String>> = MutableStateFlow<List<String>>(emptyList()).asStateFlow()
        override suspend fun setThemeMode(mode: ThemeMode) = Unit
        override suspend fun setPurePitchAmoled(enabled: Boolean) = Unit
        override suspend fun setUseDynamicColor(enabled: Boolean) = Unit
        override suspend fun setFontScale(scale: Float) = Unit
        override suspend fun setPreferRandomCheckIn(preferRandom: Boolean) = Unit
        override suspend fun setPinnedCategorySlugs(slugs: Set<String>) = Unit
        override suspend fun togglePinnedCategory(slug: String) = Unit
        override suspend fun setIncludeBlockedTopics(include: Boolean) = Unit
        override suspend fun setPreferRssFallback(preferRss: Boolean) = Unit
        override suspend fun setNodeImageApiKey(apiKey: String) = Unit
        override suspend fun setSeekMailApiKey(apiKey: String) = Unit
        override suspend fun setAutoCheckUpdates(enabled: Boolean) = Unit
        override suspend fun setIncludePrereleaseUpdates(enabled: Boolean) = Unit
        override suspend fun setIgnoredUpdateTag(tag: String) = Unit
        override suspend fun addRecentSearchQuery(query: String) = Unit
        override suspend fun removeRecentSearchQuery(query: String) = Unit
        override suspend fun clearRecentSearchQueries() = Unit
        override suspend fun exportSettingsForBackup(includeApiKeys: Boolean): AppSettingsBackupDto = AppSettingsBackupDto()
        override suspend fun restoreSettingsFromBackup(backup: AppSettingsBackupDto, merge: Boolean) = Unit
    }

    private class FakeBackupRadarRepo : RadarRepository {
        override val pollingSettingsFlow: Flow<RadarPollingSettings> = flowOf(RadarPollingSettings())
        override val keywordRulesFlow: Flow<List<KeywordWatchRule>> = flowOf(emptyList())
        override val trackedTopicsFlow: Flow<List<TrackedTopic>> = flowOf(emptyList())
        override val alertRecordsFlow: Flow<List<LocalAlertRecord>> = flowOf(emptyList())
        override val unreadAlertCountFlow: Flow<Int> = flowOf(0)
        override fun observeTrackedTopic(topicId: Long): Flow<TrackedTopic?> = flowOf(null)
        override suspend fun getPollingSettings(): RadarPollingSettings = RadarPollingSettings()
        override suspend fun updatePollingSettings(transform: (RadarPollingSettings) -> RadarPollingSettings) = Unit
        override suspend fun addKeywordRule(keyword: String, excludeWords: String, categorySlug: String, matchMode: KeywordMatchMode): Result<KeywordWatchRule> = Result.failure(UnsupportedOperationException())
        override suspend fun toggleKeywordRule(ruleId: Long, enabled: Boolean) = Unit
        override suspend fun deleteKeywordRule(ruleId: Long) = Unit
        override suspend fun trackTopic(topicId: Long, title: String, categorySlug: String, categoryName: String, authorName: String, currentMaxFloor: Int, totalPages: Int): TrackedTopic = TrackedTopic(topicId, title)
        override suspend fun untrackTopic(topicId: Long) = Unit
        override suspend fun toggleTrackTopic(topicId: Long, title: String, categorySlug: String, categoryName: String, authorName: String, currentMaxFloor: Int, totalPages: Int): Boolean = false
        override suspend fun onTopicFloorSeen(topicId: Long, maxSeenFloor: Int, totalPages: Int) = Unit
        override suspend fun recordAlertIfAbsent(record: LocalAlertRecord): Boolean = true
        override suspend fun markAlertRead(alertId: Long, read: Boolean) = Unit
        override suspend fun markAlertReadByDedupKey(dedupKey: String) = Unit
        override suspend fun markAlertsReadForTopic(topicId: Long) = Unit
        override suspend fun markAllAlertsRead() = Unit
        override suspend fun deleteAlert(alertId: Long) = Unit
        override suspend fun clearReadAlerts() = Unit
        override suspend fun clearAllAlerts() = Unit
    }

    private class FakeBackupBookmarkRepo : BookmarkAndHistoryRepository {
        override suspend fun setTopicBookmarked(topicId: Long, bookmarked: Boolean): Result<Unit> = Result.success(Unit)
        override suspend fun getServerBookmarks(page: Int): Result<Pair<List<TopicSummary>, Boolean>> =
            Result.success(emptyList<TopicSummary>() to false)
        override fun observeReadHistory(): Flow<List<ReadHistoryEntry>> = flowOf(emptyList())
        override fun observeReadStateMap(topicIds: Collection<Long>): Flow<Map<Long, ReadHistoryEntry>> = flowOf(emptyMap())
        override suspend fun recordTopicVisit(entry: ReadHistoryEntry) = Unit
        override suspend fun clearReadHistory() = Unit
    }

    private class FakeBackupDraftRepo(
        private val failOnRestore: Boolean = false,
    ) : DraftRepository {
        override suspend fun getDraft(accountUid: Long, draftKey: String): EditorDraft? = null
        override suspend fun saveDraft(draft: EditorDraft) = Unit
        override suspend fun deleteDraft(accountUid: Long, draftKey: String) = Unit
        override fun observeDrafts(accountUid: Long): Flow<List<EditorDraft>> = flowOf(emptyList())
        override fun observeDraft(accountUid: Long, draftKey: String): Flow<EditorDraft?> = flowOf(null)
        override suspend fun getAllDrafts(): List<EditorDraft> = emptyList()
        override suspend fun restoreDrafts(items: List<EditorDraft>, replaceExisting: Boolean) {
            if (failOnRestore) throw IOException("Simulated draft restore crash")
        }
    }

    private class FakeBackupUserRepo : UserRepository {
        override suspend fun getUserProfile(uid: Long, includeEditableSignature: Boolean): Result<UserProfile> =
            Result.failure(UnsupportedOperationException())
        override suspend fun updateOwnProfile(bio: String, signature: String, readme: String): Result<Unit> =
            Result.success(Unit)
        override suspend fun getUserTopics(uid: Long, page: Int): Result<Pair<List<TopicSummary>, Boolean>> =
            Result.success(emptyList<TopicSummary>() to false)
        override suspend fun getUserReplies(uid: Long, page: Int): Result<Pair<List<UserReplyExcerpt>, Boolean>> =
            Result.success(emptyList<UserReplyExcerpt>() to false)
        override suspend fun searchUsers(keyword: String): Result<List<FloorAuthor>> = Result.success(emptyList())
        override suspend fun setFollowed(targetUid: Long, follow: Boolean): Result<Unit> = Result.success(Unit)
        override suspend fun getConnections(following: Boolean): Result<List<FloorAuthor>> = Result.success(emptyList())
        override suspend fun getBlockedUsers(): Result<List<FloorAuthor>> = Result.success(emptyList())
        override suspend fun blockUserByName(username: String): Result<Unit> = Result.success(Unit)
        override suspend fun unblockUserById(targetUid: Long): Result<Unit> = Result.success(Unit)
    }

    private class FakeBackupSessionRepo : SessionRepository {
        override val sessionState: StateFlow<AccountSession?> = MutableStateFlow<AccountSession?>(null).asStateFlow()
        override val challengeRequired: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
        override val authVerifiedEpoch: StateFlow<Long> = MutableStateFlow(0L).asStateFlow()
        override suspend fun refreshSession(): Result<AccountSession?> = Result.success(null)
        override suspend fun signIn(username: String, password: String, turnstileToken: String): Result<SignInStepResult> =
            Result.failure(UnsupportedOperationException())
        override suspend fun verifyTwoFactor(otpCode: String, otpSession: String): Result<Unit> =
            Result.failure(UnsupportedOperationException())
        override suspend fun onWebViewAuthCompleted(): Result<AccountSession?> = Result.success(null)
        override suspend fun onWebViewDismissed(): Result<AccountSession?> = Result.success(null)
        override suspend fun signOut(): Result<Unit> = Result.success(Unit)
    }
}
