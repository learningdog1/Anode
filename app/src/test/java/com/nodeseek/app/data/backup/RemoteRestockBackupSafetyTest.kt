package com.nodeseek.app.data.backup

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.nodeseek.app.data.local.DataStoreBlockedUsersCache
import com.nodeseek.app.data.local.DraftDao
import com.nodeseek.app.data.local.DraftEntity
import com.nodeseek.app.data.local.DraftRepositoryImpl
import com.nodeseek.app.data.local.RadarPreferencesStore
import com.nodeseek.app.data.local.SettingsRepositoryImpl
import com.nodeseek.app.data.local.SoftwareSettingsSecretCipher
import com.nodeseek.app.data.network.NodeSeekApiClient
import com.nodeseek.app.data.network.UserAgentProvider
import com.nodeseek.app.data.network.WebViewCookieBridge
import com.nodeseek.app.data.radar.FakeRadarDao
import com.nodeseek.app.data.repository.BookmarkAndHistoryRepositoryImpl
import com.nodeseek.app.data.repository.FakeBookmarkDao
import com.nodeseek.app.data.repository.FakeReadHistoryDao
import com.nodeseek.app.data.repository.RadarRepositoryImpl
import com.nodeseek.app.data.repository.SessionRepositoryImpl
import com.nodeseek.app.data.repository.UserRepositoryImpl
import com.nodeseek.app.data.restock.RemotePushOverrideStore
import com.nodeseek.app.data.restock.RestockRepositoryImpl
import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.alerts.BarkForwardConfig
import com.nodeseek.app.domain.alerts.TelegramForwardConfig
import com.nodeseek.app.domain.alerts.WebhookForwardConfig
import com.nodeseek.app.domain.backup.AlertForwardingBackupDto
import com.nodeseek.app.domain.backup.NodePulseFullBackupBundle
import com.nodeseek.app.domain.backup.RestockBackupDto
import com.nodeseek.app.domain.backup.RestoreStrategy
import com.nodeseek.app.domain.backup.WebhookForwardBackupDto
import com.nodeseek.app.domain.restock.CloudFlareSolverrMode
import com.nodeseek.app.domain.restock.CloudHeartbeatDigestMode
import com.nodeseek.app.domain.restock.CloudHostHealthState
import com.nodeseek.app.domain.restock.CloudRestockHostSettings
import com.nodeseek.app.domain.restock.MerchantPanelType
import com.nodeseek.app.domain.restock.RestockWatchItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RemoteRestockBackupSafetyTest {

    private lateinit var tempDir: File
    private lateinit var ioScope: CoroutineScope
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("remote_restock_backup_test").toFile()
        ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
        ioScope.cancel()
        tempDir.deleteRecursively()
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
        override suspend fun upsertAll(entities: List<DraftEntity>) = entities.forEach { upsert(it) }
        override suspend fun clearAll() {
            state.value = emptyList()
        }
    }

    private class DeviceStack(
        name: String,
        tempDir: File,
        ioScope: CoroutineScope,
        server: MockWebServer,
        val cryptoV2: BackupCryptoV2 = BackupCryptoV2(),
    ) {
        val dir = File(tempDir, name).apply { mkdirs() }
        val deviceCipher = SoftwareSettingsSecretCipher(SoftwareSettingsSecretCipher.randomKey())
        val overrideFile = File(dir, RemotePushOverrideStore.STORE_FILE_NAME)
        val remotePushOverrideStore = RemotePushOverrideStore(
            storeFile = overrideFile,
            secretCipher = deviceCipher,
        )
        val restockRepository = RestockRepositoryImpl(
            storeFile = File(dir, RestockRepositoryImpl.STORE_FILE_NAME),
            remotePushOverrideStore = remotePushOverrideStore,
        )

        val settingsRepository = SettingsRepositoryImpl(
            dataStore = PreferenceDataStoreFactory.create(
                scope = ioScope,
                produceFile = { File(dir, "settings.preferences_pb") },
            ),
            externalScope = ioScope,
        )
        val radarRepository = RadarRepositoryImpl(
            radarDao = FakeRadarDao(),
            preferencesStore = RadarPreferencesStore(
                PreferenceDataStoreFactory.create(
                    scope = ioScope,
                    produceFile = { File(dir, "radar.preferences_pb") },
                ),
            ),
        )
        val blockedUsersCache = DataStoreBlockedUsersCache(
            PreferenceDataStoreFactory.create(
                scope = ioScope,
                produceFile = { File(dir, "blocked.preferences_pb") },
            ),
        )
        val cookieBridge = WebViewCookieBridge(forceInMemory = true)
        val apiClient: NodeSeekApiClient
        val sessionRepository: SessionRepositoryImpl
        val bookmarkRepository: BookmarkAndHistoryRepositoryImpl
        val userRepository: UserRepositoryImpl
        val backupManager: BackupManagerImpl

        init {
            lateinit var clientRef: NodeSeekApiClient
            sessionRepository = SessionRepositoryImpl(
                apiClientProvider = { clientRef },
                cookieBridge = cookieBridge,
            )
            val baseUrl = server.url("/")
            val okHttp = NodeSeekApiClient.createDefaultHttpClient(
                cookieBridge = cookieBridge,
                userAgentProvider = UserAgentProvider("AnodeBackupSafetyTest/1.0"),
                additionalTargetHost = baseUrl.host,
            )
            clientRef = NodeSeekApiClient(
                httpClient = okHttp,
                baseOrigin = baseUrl,
                rssUrl = server.url("/rss.xml"),
                nodeImageOrigin = baseUrl,
                onConfigObserved = sessionRepository::onConfigPayloadObserved,
            )
            apiClient = clientRef
            bookmarkRepository = BookmarkAndHistoryRepositoryImpl(
                apiClientProvider = { apiClient },
                sessionRepository = sessionRepository,
                bookmarkDao = FakeBookmarkDao(),
                readHistoryDao = FakeReadHistoryDao(),
            )
            userRepository = UserRepositoryImpl(
                apiClientProvider = { apiClient },
                sessionRepository = sessionRepository,
                blockedUsersCache = blockedUsersCache,
            )
            backupManager = BackupManagerImpl(
                settingsRepository = settingsRepository,
                radarRepository = radarRepository,
                bookmarkAndHistoryRepository = bookmarkRepository,
                draftRepository = DraftRepositoryImpl(InMemoryDraftDao()),
                userRepository = userRepository,
                sessionRepository = sessionRepository,
                blockedUsersCache = blockedUsersCache,
                appVersionProvider = { "2.12.0-test" },
                fullBackupStores = FullBackupV2Stores(
                    restockRepository = restockRepository,
                ),
                backupCryptoV2 = cryptoV2,
                remotePushOverrideStore = remotePushOverrideStore,
            )
        }
    }

    @Test
    fun `plaintext v1 backup never leaks cloud push override secrets or hostedServerId`() = runBlocking {
        val deviceA = DeviceStack("device_v1", tempDir, ioScope, server)
        deviceA.restockRepository.updateSettings {
            it.copy(
                cloudHost = CloudRestockHostSettings(
                    enabled = true,
                    hostedServerId = "vps-secret-host-id-999",
                    hostedServerAliasSnapshot = "SecretVPS",
                    usePushChannelOverride = true,
                    pushCredentialUploadConsented = true,
                    healthState = CloudHostHealthState.HEALTHY,
                ),
            )
        }
        deviceA.remotePushOverrideStore.updateConfig {
            AlertForwardingConfig(
                enabled = true,
                telegram = TelegramForwardConfig(
                    enabled = true,
                    botToken = "555666:V1NeverLeakTelegramSecret",
                    chatId = "-100999888",
                    apiBaseUrl = "https://tg.secret-proxy.example",
                ),
                bark = BarkForwardConfig(
                    enabled = true,
                    serverUrl = "https://bark.secret.example",
                    deviceKey = "V1NeverLeakBarkDeviceKey",
                ),
                webhook = WebhookForwardConfig(
                    enabled = true,
                    url = "https://hooks.secret.example/v1-never-leak",
                    secretHeaderName = "X-Secret",
                    secretValue = "V1NeverLeakWebhookSecret",
                    customHeaders = mapOf("X-Custom" to "V1NeverLeakCustomHeader"),
                ),
            )
        }

        val v1Json = deviceA.backupManager.exportBackupJson(includeApiKeys = true).getOrThrow()
        assertFalse(v1Json.contains("vps-secret-host-id-999"))
        assertFalse(v1Json.contains("V1NeverLeakTelegramSecret"))
        assertFalse(v1Json.contains("tg.secret-proxy.example"))
        assertFalse(v1Json.contains("V1NeverLeakBarkDeviceKey"))
        assertFalse(v1Json.contains("v1-never-leak"))
        assertFalse(v1Json.contains("V1NeverLeakWebhookSecret"))
        assertFalse(v1Json.contains("V1NeverLeakCustomHeader"))
    }

    @Test
    fun `encrypted v2 backup round-trips cloud host settings, 30s watches, and re-encrypts push override in OVERWRITE and MERGE modes`() = runBlocking {
        val fastCrypto = BackupCryptoV2()
        val deviceA = DeviceStack("device_a", tempDir, ioScope, server, fastCrypto)
        val deviceB = DeviceStack("device_b", tempDir, ioScope, server, fastCrypto)

        deviceA.restockRepository.updateSettings {
            it.copy(
                cloudHost = CloudRestockHostSettings(
                    enabled = true,
                    hostedServerId = "vps-cloud-1",
                    hostedServerAliasSnapshot = "Tokyo-VPS",
                    keepAliveModeLabel = "systemd",
                    flareSolverrMode = CloudFlareSolverrMode.LOOPBACK_127_0_0_1,
                    usePushChannelOverride = true,
                    pushCredentialUploadConsented = true,
                    heartbeatDigestMode = CloudHeartbeatDigestMode.WEEKLY,
                    healthState = CloudHostHealthState.HEALTHY,
                ),
            )
        }
        deviceA.restockRepository.addOrUpdateWatch(
            RestockWatchItem(
                id = "cloud-30s-watch",
                title = "DMIT 30s Watch",
                rawUrl = "https://www.dmit.io/cart.php?a=add&pid=183",
                resolvedOrderUrl = "https://www.dmit.io/cart.php?a=add&pid=183",
                panelType = MerchantPanelType.WHMCS,
                pollIntervalSeconds = 30,
            ),
        )
        deviceA.remotePushOverrideStore.updateConfig {
            AlertForwardingConfig(
                enabled = true,
                telegram = TelegramForwardConfig(
                    enabled = true,
                    botToken = "777888:CloudOverrideBotToken",
                    chatId = "-100777",
                    messageThreadId = 9L,
                    apiBaseUrl = "https://tg-cf.example.com",
                ),
                webhook = WebhookForwardConfig(
                    enabled = true,
                    url = "https://hooks.example.com/restock",
                    secretHeaderName = "X-Anode-Sign",
                    secretValue = "WebhookOverrideSecret99",
                    customHeaders = mapOf("X-Env" to "cloud-vps"),
                ),
            )
        }

        val passphrase = "StrongBackupPass!2026"
        val exported = deviceA.backupManager.exportEncryptedFullBackup(passphrase).getOrThrow()

        // Ciphertext envelope must NEVER leak override secrets
        assertFalse(exported.rawEnvelopeJson.contains("CloudOverrideBotToken"))
        assertFalse(exported.rawEnvelopeJson.contains("WebhookOverrideSecret99"))

        val preview = deviceB.backupManager.inspectEncryptedFullBackup(
            rawContent = exported.rawEnvelopeJson,
            passphrase = passphrase,
        ).getOrThrow()
        assertEquals(1, preview.restockWatchCount)
        assertEquals(2, preview.restockRemotePushOverrideChannelCount)

        // Seed Device B with its own Bark override so we can verify MERGE vs OVERWRITE
        deviceB.remotePushOverrideStore.updateConfig {
            AlertForwardingConfig(
                enabled = true,
                bark = BarkForwardConfig(
                    enabled = true,
                    serverUrl = "https://api.day.app",
                    deviceKey = "LocalDeviceBBarkKey",
                    group = "LocalOnly",
                ),
            )
        }

        // 1. MERGE retains Device B's Bark AND imports Device A's Telegram + Webhook re-encrypted under Device B's key
        val mergeSummary = deviceB.backupManager.restoreEncryptedFullBackup(
            rawContent = exported.rawEnvelopeJson,
            passphrase = passphrase,
            strategy = RestoreStrategy.MERGE,
        ).getOrThrow()
        assertEquals(2, mergeSummary.restockRemotePushOverrideChannelsImported)

        val mergedOverride = deviceB.remotePushOverrideStore.ensureLoaded()
        assertEquals("777888:CloudOverrideBotToken", mergedOverride.telegram.botToken)
        assertEquals(9L, mergedOverride.telegram.messageThreadId)
        assertEquals("https://tg-cf.example.com", mergedOverride.telegram.apiBaseUrl)
        assertEquals("LocalDeviceBBarkKey", mergedOverride.bark.deviceKey)
        assertEquals("WebhookOverrideSecret99", mergedOverride.webhook.secretValue)
        assertEquals(mapOf("X-Env" to "cloud-vps"), mergedOverride.webhook.customHeaders)

        // Verify Device B's on-disk override file is re-encrypted with Device B's key (no plaintext & differs from Device A's ciphertext)
        val deviceADisk = deviceA.overrideFile.readText(Charsets.UTF_8)
        val deviceBDisk = deviceB.overrideFile.readText(Charsets.UTF_8)
        assertFalse(deviceBDisk.contains("CloudOverrideBotToken"))
        assertFalse(deviceBDisk.contains("LocalDeviceBBarkKey"))
        assertNotEquals(deviceADisk, deviceBDisk)

        // Verify 30s polling interval and cloud host settings survived round-trip
        val restoredWatch = deviceB.restockRepository.getWatchItemsSnapshot().single { it.id == "cloud-30s-watch" }
        assertEquals(30, restoredWatch.pollIntervalSeconds)
        val restoredCloud = deviceB.restockRepository.getSettingsSnapshot().cloudHost
        assertTrue(restoredCloud.enabled)
        assertEquals("vps-cloud-1", restoredCloud.hostedServerId)
        assertEquals(CloudHeartbeatDigestMode.WEEKLY, restoredCloud.heartbeatDigestMode)

        // 2. OVERWRITE replaces Device B's local Bark override cleanly
        deviceB.backupManager.restoreEncryptedFullBackup(
            rawContent = exported.rawEnvelopeJson,
            passphrase = passphrase,
            strategy = RestoreStrategy.OVERWRITE,
        ).getOrThrow()
        val overwrittenOverride = deviceB.remotePushOverrideStore.ensureLoaded()
        assertEquals("777888:CloudOverrideBotToken", overwrittenOverride.telegram.botToken)
        assertEquals("", overwrittenOverride.bark.deviceKey)

        // 3. Invalid override URL in v2 backup is rejected upfront BEFORE mutating Device B
        val invalidBundle = NodePulseFullBackupBundle(
            appVersion = "2.12.0-test",
            exportedAtEpochMillis = 1_760_000_000_000L,
            restock = RestockBackupDto(
                remotePushOverride = AlertForwardingBackupDto(
                    enabled = true,
                    webhook = WebhookForwardBackupDto(
                        enabled = true,
                        url = "ftp://invalid-scheme.example/hook",
                    ),
                ),
            ),
        )
        val invalidEnvelope = fastCrypto.encodeEnvelope(
            fastCrypto.encrypt(BackupManagerImpl.backupJson.encodeToString(invalidBundle), passphrase),
        )
        val invalidRestore = deviceB.backupManager.restoreEncryptedFullBackup(
            rawContent = invalidEnvelope,
            passphrase = passphrase,
            strategy = RestoreStrategy.OVERWRITE,
        )
        assertTrue(invalidRestore.isFailure)
        // Device B's existing override remains intact!
        assertEquals("777888:CloudOverrideBotToken", deviceB.remotePushOverrideStore.ensureLoaded().telegram.botToken)
    }
}
