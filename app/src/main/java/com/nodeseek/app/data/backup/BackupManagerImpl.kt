package com.nodeseek.app.data.backup

import com.nodeseek.app.BuildConfig
import com.nodeseek.app.data.local.BlockedUsersCache
import com.nodeseek.app.data.local.SettingsRepositoryImpl
import com.nodeseek.app.data.local.normalizeBlockedUserList
import com.nodeseek.app.data.netbench.NetBenchReportPreferences
import com.nodeseek.app.data.repository.RadarRepositoryImpl
import com.nodeseek.app.data.restock.RemotePushOverrideStore
import com.nodeseek.app.data.tgcloud.TgCloudBackupDto
import com.nodeseek.app.data.tgcloud.TgCloudSettingsStore
import com.nodeseek.app.data.trust.OfficialTradeKeyStore
import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.backup.ActivityBackupDto
import com.nodeseek.app.domain.backup.AlertForwardingBackupDto
import com.nodeseek.app.domain.backup.AppSettingsBackupDto
import com.nodeseek.app.domain.backup.BackupExportPayload
import com.nodeseek.app.domain.backup.BackupManager
import com.nodeseek.app.domain.backup.BackupPreviewSummary
import com.nodeseek.app.domain.backup.BackupRestoreSummary
import com.nodeseek.app.domain.backup.BackupSyncTargetAccount
import com.nodeseek.app.domain.backup.BlockedUserBackupDto
import com.nodeseek.app.domain.backup.BlocklistBackupDto
import com.nodeseek.app.domain.backup.ContentFilterBackupBridge
import com.nodeseek.app.domain.backup.ContentFilterBackupDto
import com.nodeseek.app.domain.backup.ContentFilterRuleBackupDto
import com.nodeseek.app.domain.backup.EncryptedBackupEnvelope
import com.nodeseek.app.domain.backup.EncryptedBackupErrorKind
import com.nodeseek.app.domain.backup.EncryptedBackupException
import com.nodeseek.app.domain.backup.EncryptedBackupExportPayload
import com.nodeseek.app.domain.backup.EncryptedBackupPreviewSummary
import com.nodeseek.app.domain.backup.EncryptedBackupRestoreSummary
import com.nodeseek.app.domain.backup.FleetBackupDto
import com.nodeseek.app.domain.backup.NetBenchBackupDto
import com.nodeseek.app.domain.backup.NoOpContentFilterBackupBridge
import com.nodeseek.app.domain.backup.NodePulseBackupBundle
import com.nodeseek.app.domain.backup.NodePulseFullBackupBundle
import com.nodeseek.app.domain.backup.OverseasIntelBackupDto
import com.nodeseek.app.domain.backup.PendingRemoteBlocklistSync
import com.nodeseek.app.domain.backup.RadarBackupDto
import com.nodeseek.app.domain.backup.RemoteBlocklistSyncResult
import com.nodeseek.app.domain.backup.RestockBackupDto
import com.nodeseek.app.domain.backup.RestoreStrategy
import com.nodeseek.app.domain.backup.SeekMailBackupDto
import com.nodeseek.app.domain.backup.SshVaultBackupDto
import com.nodeseek.app.domain.backup.TrustBackupDto
import com.nodeseek.app.domain.backup.ValuationBackupDto
import com.nodeseek.app.domain.backup.toBackupDto
import com.nodeseek.app.domain.backup.toBlockedUserBackupDto
import com.nodeseek.app.domain.filter.ContentBlockRule
import com.nodeseek.app.domain.filter.ContentFilterConfig
import com.nodeseek.app.domain.filter.ContentFilterEngine
import com.nodeseek.app.domain.model.AccountSession
import com.nodeseek.app.domain.model.AppSettings
import com.nodeseek.app.domain.model.BookmarkedTopic
import com.nodeseek.app.domain.model.EditorDraft
import com.nodeseek.app.domain.model.FloorAuthor
import com.nodeseek.app.domain.radar.KeywordWatchRule
import com.nodeseek.app.domain.radar.RadarPollingSettings
import com.nodeseek.app.domain.radar.RadarRepository
import com.nodeseek.app.domain.radar.RadarRuleCanonicalizer
import com.nodeseek.app.domain.radar.TrackedTopic
import com.nodeseek.app.domain.repository.BookmarkAndHistoryRepository
import com.nodeseek.app.domain.repository.DraftRepository
import com.nodeseek.app.domain.repository.SessionRepository
import com.nodeseek.app.domain.repository.SettingsRepository
import com.nodeseek.app.domain.repository.UserRepository
import com.nodeseek.app.domain.ssh.SshJumpHostResolver
import com.nodeseek.app.domain.ssh.SshServerProfile
import com.nodeseek.app.domain.valuation.ValuationCurrency
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.coroutineContext

class BackupManagerImpl(
    private val settingsRepository: SettingsRepository,
    private val radarRepository: RadarRepository,
    private val bookmarkAndHistoryRepository: BookmarkAndHistoryRepository,
    private val draftRepository: DraftRepository,
    private val userRepository: UserRepository,
    private val sessionRepository: SessionRepository,
    private val blockedUsersCache: BlockedUsersCache,
    private val contentFilterBackupBridge: ContentFilterBackupBridge = NoOpContentFilterBackupBridge,
    private val onRadarSettingsRestored: (suspend (RadarPollingSettings) -> Unit)? = null,
    private val transactionRunner: LocalRestoreTransactionRunner = LocalRestoreTransactionRunner.Direct,
    private val restoreJournalStore: BackupRestoreJournalStore = InMemoryBackupRestoreJournalStore(),
    private val appVersionProvider: () -> String = { BuildConfig.VERSION_NAME },
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val fullBackupStores: FullBackupV2Stores = FullBackupV2Stores(),
    private val backupCryptoV2: BackupCryptoV2 = BackupCryptoV2(),
    private val remotePushOverrideStore: RemotePushOverrideStore? = null,
) : BackupManager {

    private val restoreMutex = Mutex()

    private val _pendingRemoteBlocklistSyncState = MutableStateFlow<PendingRemoteBlocklistSync?>(null)
    override val pendingRemoteBlocklistSyncState: StateFlow<PendingRemoteBlocklistSync?> =
        _pendingRemoteBlocklistSyncState.asStateFlow()

    override val currentSyncTargetAccountFlow: Flow<BackupSyncTargetAccount?> =
        sessionRepository.sessionState
            .map { session -> session.toSyncTargetAccount() }
            .distinctUntilChanged()

    override suspend fun recoverPendingRestoreIfNeeded(): Result<Boolean> =
        restoreMutex.withLock {
            recoverPendingRestoreLocked(notifyRadarSchedulerOnRecovery = true)
        }

    override suspend fun exportBackupJson(includeApiKeys: Boolean): Result<String> =
        exportBackupPayload(includeApiKeys).map { it.rawJson }

    override suspend fun exportBackupPayload(includeApiKeys: Boolean): Result<BackupExportPayload> =
        exportBundle(includeApiKeys).mapCatching { bundle ->
            BackupExportPayload(
                bundle = bundle,
                rawJson = backupJson.encodeToString(bundle),
            )
        }

    override suspend fun exportBundle(includeApiKeys: Boolean): Result<NodePulseBackupBundle> {
        return try {
            restoreMutex.withLock {
                recoverPendingRestoreLocked(notifyRadarSchedulerOnRecovery = true).getOrThrow()

                val settingsDto = settingsRepository.exportSettingsForBackup(includeApiKeys = includeApiKeys)

                val pollingSettings = radarRepository.getPollingSettings().toBackupDto()
                val keywordRules = radarRepository.getKeywordRulesForBackup().map { it.toBackupDto() }
                val trackedTopics = radarRepository.getTrackedTopicsForBackup().map { it.toBackupDto() }

                val blockedUsers = resolveBlockedUsersForExport()
                val contentFilterDto = contentFilterBackupBridge.export()

                val bookmarks = bookmarkAndHistoryRepository.getAllBookmarksForBackup()
                val drafts = draftRepository.getAllDrafts()

                Result.success(
                    NodePulseBackupBundle(
                        schemaVersion = NodePulseBackupBundle.CURRENT_SCHEMA_VERSION,
                        appVersion = appVersionProvider(),
                        exportedAtEpochMillis = clockMillis(),
                        settings = settingsDto,
                        radar = RadarBackupDto(
                            pollingSettings = pollingSettings,
                            keywordRules = keywordRules,
                            trackedTopics = trackedTopics,
                        ),
                        blocklist = BlocklistBackupDto(
                            blockedUsers = blockedUsers,
                            contentFilter = contentFilterDto,
                        ),
                        bookmarks = bookmarks,
                        drafts = drafts,
                    ),
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    override suspend fun inspectBackup(rawJson: String): Result<BackupPreviewSummary> {
        return try {
            restoreMutex.withLock {
                recoverPendingRestoreLocked(notifyRadarSchedulerOnRecovery = true).getOrThrow()
            }
            val now = clockMillis()
            parseAndPrepareBundle(rawJson = rawJson, fallbackNowMillis = now).map { prepared ->
                BackupPreviewSummary(
                    schemaVersion = prepared.schemaVersion,
                    appVersion = prepared.appVersion,
                    exportedAtEpochMillis = prepared.exportedAtEpochMillis,
                    radarKeywordRuleCount = prepared.radarKeywordRules.size,
                    radarTrackedTopicCount = prepared.radarTrackedTopics.size,
                    blockedUserCount = prepared.blockedUsers.size,
                    contentFilterRuleCount = prepared.contentFilterDto.rules.size,
                    mutedCategoryCount = prepared.contentFilterDto.mutedCategorySlugs.size,
                    bookmarkCount = prepared.bookmarks.size,
                    draftCount = prepared.drafts.size,
                    recentSearchQueryCount = prepared.settings.recentSearchQueries.size,
                    containsApiKeys = prepared.settings.nodeImageApiKey.isNotBlank() ||
                        prepared.settings.seekMailApiKey.isNotBlank(),
                    targetSyncAccount = currentSignedInTargetAccount(),
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    override suspend fun restoreBackup(
        rawJson: String,
        strategy: RestoreStrategy,
    ): Result<BackupRestoreSummary> {
        // 1. Upfront full validation & normalization across all 6 backup sections BEFORE mutating anything.
        val now = clockMillis()
        val prepared = parseAndPrepareBundle(
            rawJson = rawJson,
            fallbackNowMillis = now,
        ).getOrElse { error ->
            return Result.failure(error)
        }

        return restoreMutex.withLock {
            // 2. Recover any uncommitted journal left over from an earlier interrupted/crashed restore.
            recoverPendingRestoreLocked(notifyRadarSchedulerOnRecovery = true).getOrElse { recoveryError ->
                return@withLock Result.failure(recoveryError)
            }

            // 3. Snapshot all current local stores and durably write rollback journal BEFORE mutating anything.
            val blocklistTargetUid = currentBlocklistSlotUid()
            val preRestoreSnapshot = try {
                captureLocalSnapshotLocked(blocklistTargetUid = blocklistTargetUid)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                return@withLock Result.failure(t)
            }

            val journalEntry = BackupRestoreJournalEntry(
                journalId = UUID.randomUUID().toString(),
                createdAtEpochMillis = now,
                strategy = strategy,
                preRestoreSnapshot = preRestoreSnapshot,
                blocklistTargetUid = blocklistTargetUid,
            )
            try {
                restoreJournalStore.writePending(journalEntry)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ioError: Throwable) {
                return@withLock Result.failure(
                    IOException(
                        "无法写入恢复事务日志，已中止恢复以保护本地数据：${ioError.message.orEmpty()}",
                        ioError,
                    ),
                )
            }

            val merge = (strategy == RestoreStrategy.MERGE)
            val replaceExisting = (strategy == RestoreStrategy.OVERWRITE)
            val reachedCore = LinkedHashSet<CoreStoreStage>()

            val radarResult = try {
                val dbResult = applyCoreRestoreLocked(
                    prepared = prepared,
                    merge = merge,
                    replaceExisting = replaceExisting,
                    blocklistTargetUid = blocklistTargetUid,
                    reachedCore = reachedCore,
                )

                // Commit point: remove the rollback journal now that all local stores have succeeded.
                withContext(NonCancellable) {
                    restoreJournalStore.clear()
                }
                dbResult
            } catch (t: Throwable) {
                withContext(NonCancellable) {
                    rollbackLocalStateLocked(
                        snapshot = preRestoreSnapshot,
                        reachedCore = reachedCore,
                        blocklistTargetUid = blocklistTargetUid,
                        primaryError = t,
                    )
                }
                if (t is CancellationException) {
                    throw t
                }
                return@withLock Result.failure(t)
            }

            // 4. Only AFTER local restore is committed, sync Radar background scheduling and expose
            //    pending remote blocklist sync (decoupled from local import — zero automatic server writes!).
            try {
                onRadarSettingsRestored?.invoke(radarRepository.getPollingSettings())
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Local restore has already durably committed; scheduler observer will still pick up DataStore flow.
            }

            val targetAccount = currentSignedInTargetAccount()
            _pendingRemoteBlocklistSyncState.value = if (prepared.blockedUsers.isNotEmpty()) {
                PendingRemoteBlocklistSync(
                    users = prepared.blockedUsers,
                    targetAccountAtRestore = targetAccount,
                    strategy = strategy,
                    restoredAtEpochMillis = clockMillis(),
                )
            } else {
                null
            }

            Result.success(
                BackupRestoreSummary(
                    strategy = strategy,
                    radarKeywordRulesImported = radarResult.keywordRulesImported,
                    radarTrackedTopicsImported = radarResult.trackedTopicsImported,
                    blockedUsersImported = prepared.blockedUsers.size,
                    blockedUsersSyncedToServer = 0,
                    blockedUsersServerSyncSkippedOrFailed = 0,
                    pendingRemoteBlockUsers = prepared.blockedUsers,
                    targetSyncAccount = targetAccount,
                    contentFilterRulesImported = prepared.contentFilterDto.rules.size,
                    mutedCategoriesCount = prepared.contentFilterDto.mutedCategorySlugs.size,
                    bookmarksImported = prepared.bookmarks.size,
                    draftsImported = prepared.drafts.size,
                    recentSearchQueriesCount = prepared.settings.recentSearchQueries.size,
                ),
            )
        }
    }

    override fun dismissPendingRemoteBlocklistSync() {
        _pendingRemoteBlocklistSyncState.value = null
    }

    // ────────────────────────────────────────────────────────────────────────
    // Encrypted Full Backup v2 (PBKDF2-HMAC-SHA256 + AES-256-GCM)
    // ────────────────────────────────────────────────────────────────────────

    override fun isEncryptedBackupEnvelope(rawContent: String): Boolean =
        BackupCryptoV2.isEncryptedEnvelope(rawContent)

    override suspend fun exportEncryptedFullBackup(
        passphrase: String,
    ): Result<EncryptedBackupExportPayload> {
        return try {
            BackupCryptoV2.validatePassphraseForEncryption(passphrase)
            val (bundle, tgCloudBackup) = restoreMutex.withLock {
                recoverPendingRestoreLocked(notifyRadarSchedulerOnRecovery = true).getOrThrow()
                val fullBundle = captureFullLocalSnapshotLocked(resolveRemoteBlockedUsers = true)
                val tgCloudDto = fullBackupStores.tgCloudSettingsStore?.exportForBackup()
                fullBundle to tgCloudDto
            }
            val plaintextJson = encodeFullBackupBundleJson(
                bundle = bundle,
                tgCloudBackup = tgCloudBackup,
            )
            val envelope = backupCryptoV2.encrypt(
                plaintextUtf8 = plaintextJson,
                passphrase = passphrase,
            )
            val rawEnvelopeJson = backupCryptoV2.encodeEnvelope(envelope)
            Result.success(
                EncryptedBackupExportPayload(
                    bundle = bundle,
                    envelope = envelope,
                    rawEnvelopeJson = rawEnvelopeJson,
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    override suspend fun inspectEncryptedFullBackup(
        rawContent: String,
        passphrase: String,
    ): Result<EncryptedBackupPreviewSummary> {
        return try {
            restoreMutex.withLock {
                recoverPendingRestoreLocked(notifyRadarSchedulerOnRecovery = true).getOrThrow()
            }
            val now = clockMillis()
            val prepared = decryptAndPrepareFullBundle(
                rawContent = rawContent,
                passphrase = passphrase,
                fallbackNowMillis = now,
            ).getOrElse { return Result.failure(it) }

            val core = prepared.core
            val env = prepared.envelope
            val bundle = prepared.fullBundle
            Result.success(
                EncryptedBackupPreviewSummary(
                    formatVersion = env.formatVersion,
                    schemaVersion = bundle.schemaVersion,
                    appVersion = core.appVersion,
                    exportedAtEpochMillis = core.exportedAtEpochMillis,
                    kdfAlgorithm = env.header.kdf,
                    kdfIterations = env.header.iterations,
                    cipherAlgorithm = env.header.cipher,
                    radarKeywordRuleCount = core.radarKeywordRules.size,
                    radarTrackedTopicCount = core.radarTrackedTopics.size,
                    blockedUserCount = core.blockedUsers.size,
                    contentFilterRuleCount = core.contentFilterDto.rules.size,
                    mutedCategoryCount = core.contentFilterDto.mutedCategorySlugs.size,
                    bookmarkCount = core.bookmarks.size,
                    draftCount = core.drafts.size,
                    recentSearchQueryCount = core.settings.recentSearchQueries.size,
                    containsApiKeys = core.settings.nodeImageApiKey.isNotBlank() ||
                        core.settings.seekMailApiKey.isNotBlank() ||
                        bundle.trust.officialTradeApiKey.isNotBlank(),
                    fleetPanelCount = bundle.fleet.panels.size,
                    fleetAssetCount = bundle.fleet.assets.size,
                    restockWatchCount = bundle.restock.watchItems.size,
                    sshServerCount = bundle.sshVault.servers.size,
                    sshCustomPresetCount = bundle.sshVault.customPresets.size,
                    seekMailTagCount = bundle.seekMail.localTagStore.tags.size,
                    seekMailArchivedCount = bundle.seekMail.localArchiveStore.archivedMails.size,
                    sellerNoteCount = bundle.trust.sellerNotes.size,
                    hasOfficialTradeApiKey = bundle.trust.officialTradeApiKey.isNotBlank(),
                    overseasBlockedMerchantCount = bundle.overseasIntel.filterConfig.blockedMerchants.size,
                    overseasBlockedKeywordCount = bundle.overseasIntel.filterConfig.extraBlockedKeywords.size,
                    overseasNotificationsEnabled = bundle.overseasIntel.promoMonitorSettings.notificationsEnabled,
                    activityNotificationsEnabled = bundle.activity.monitorSettings.notificationsEnabled,
                    manualFxOverrideCount = bundle.valuation.manualFxOverridesToCny.size,
                    targetSyncAccount = currentSignedInTargetAccount(),
                    baselineCount = bundle.benchmarkBaselines.size,
                    alertForwardingChannelCount = bundle.alertForwarding.configuredChannelCount(),
                    restockRemotePushOverrideChannelCount = bundle.restock.remotePushOverride?.configuredChannelCount() ?: 0,
                    hasTgCloudMonitorConfig = prepared.tgCloudBackup.hasConfiguredData(),
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    override suspend fun restoreEncryptedFullBackup(
        rawContent: String,
        passphrase: String,
        strategy: RestoreStrategy,
    ): Result<EncryptedBackupRestoreSummary> {
        // 1. Decrypt, authenticate GCM tag & AAD, and fully validate ALL v1 + v2 sections
        //    BEFORE mutating any local store or writing a journal entry.
        val now = clockMillis()
        val prepared = decryptAndPrepareFullBundle(
            rawContent = rawContent,
            passphrase = passphrase,
            fallbackNowMillis = now,
        ).getOrElse { error ->
            return Result.failure(error)
        }

        return restoreMutex.withLock {
            // 2. Recover any uncommitted journal left over from an earlier interrupted restore.
            recoverPendingRestoreLocked(notifyRadarSchedulerOnRecovery = true).getOrElse { recoveryError ->
                return@withLock Result.failure(recoveryError)
            }

            // 3. Snapshot all current local stores (v1 + v2) and persist WAL journal BEFORE mutating anything.
            val blocklistTargetUid = currentBlocklistSlotUid()
            val preRestoreFullSnapshot = try {
                captureFullLocalSnapshotLocked(
                    resolveRemoteBlockedUsers = false,
                    blocklistTargetUid = blocklistTargetUid,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                return@withLock Result.failure(t)
            }
            val preRestoreTgCloud = try {
                fullBackupStores.tgCloudSettingsStore?.exportForBackup()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                return@withLock Result.failure(t)
            }

            val journalEntry = BackupRestoreJournalEntry(
                journalVersion = BackupRestoreJournalEntry.FULL_V2_JOURNAL_VERSION,
                journalId = UUID.randomUUID().toString(),
                createdAtEpochMillis = now,
                strategy = strategy,
                preRestoreSnapshot = preRestoreFullSnapshot.toCoreV1Bundle(),
                preRestoreFullSnapshot = preRestoreFullSnapshot,
                blocklistTargetUid = blocklistTargetUid,
            )
            try {
                fullBackupStores.tgCloudSettingsStore?.writeRollbackSnapshot(preRestoreTgCloud)
                restoreJournalStore.writePending(journalEntry)
            } catch (ce: CancellationException) {
                withContext(NonCancellable) {
                    runCatching { fullBackupStores.tgCloudSettingsStore?.clearRollbackSnapshot() }
                }
                throw ce
            } catch (ioError: Throwable) {
                withContext(NonCancellable) {
                    runCatching { fullBackupStores.tgCloudSettingsStore?.clearRollbackSnapshot() }
                }
                return@withLock Result.failure(
                    IOException(
                        "无法写入恢复事务日志，已中止恢复以保护本地数据：${ioError.message.orEmpty()}",
                        ioError,
                    ),
                )
            }

            val merge = (strategy == RestoreStrategy.MERGE)
            val replaceExisting = (strategy == RestoreStrategy.OVERWRITE)
            val core = prepared.core
            val bundle = prepared.fullBundle
            val reachedCore = LinkedHashSet<CoreStoreStage>()
            val extendedAdapters = buildExtendedV2Adapters()
            val reachedExtendedAdapters = ArrayList<BackupStoreAdapter>(extendedAdapters.size)

            val radarResult = try {
                // ── Core v1 stores ──
                val dbResult = applyCoreRestoreLocked(
                    prepared = core,
                    merge = merge,
                    replaceExisting = replaceExisting,
                    blocklistTargetUid = blocklistTargetUid,
                    reachedCore = reachedCore,
                )

                // ── Extended v2 stores ──
                for (adapter in extendedAdapters) {
                    coroutineContext.ensureActive()
                    reachedExtendedAdapters.add(adapter)
                    adapter.restore(
                        prepared = prepared,
                        merge = merge,
                        replaceExisting = replaceExisting,
                    )
                }

                // Commit point: remove the rollback journal now that ALL local stores have succeeded.
                withContext(NonCancellable) {
                    restoreJournalStore.clear()
                    runCatching { fullBackupStores.tgCloudSettingsStore?.clearRollbackSnapshot() }
                }
                dbResult
            } catch (t: Throwable) {
                withContext(NonCancellable) {
                    rollbackFullLocalStateLocked(
                        snapshot = preRestoreFullSnapshot,
                        reachedCore = reachedCore,
                        reachedExtendedAdapters = reachedExtendedAdapters,
                        blocklistTargetUid = blocklistTargetUid,
                        rollbackTgCloudFromSidecar = false,
                        preRestoreTgCloud = preRestoreTgCloud,
                        primaryError = t,
                    )
                }
                if (t is CancellationException) {
                    throw t
                }
                return@withLock Result.failure(t)
            }

            // 4. Post-commit side effects (same safe non-fatal pattern as v1).
            try {
                onRadarSettingsRestored?.invoke(radarRepository.getPollingSettings())
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Local restore already durably committed.
            }

            val targetAccount = currentSignedInTargetAccount()
            _pendingRemoteBlocklistSyncState.value = if (core.blockedUsers.isNotEmpty()) {
                PendingRemoteBlocklistSync(
                    users = core.blockedUsers,
                    targetAccountAtRestore = targetAccount,
                    strategy = strategy,
                    restoredAtEpochMillis = clockMillis(),
                )
            } else {
                null
            }

            Result.success(
                EncryptedBackupRestoreSummary(
                    strategy = strategy,
                    radarKeywordRulesImported = radarResult.keywordRulesImported,
                    radarTrackedTopicsImported = radarResult.trackedTopicsImported,
                    blockedUsersImported = core.blockedUsers.size,
                    pendingRemoteBlockUsers = core.blockedUsers,
                    targetSyncAccount = targetAccount,
                    contentFilterRulesImported = core.contentFilterDto.rules.size,
                    mutedCategoriesCount = core.contentFilterDto.mutedCategorySlugs.size,
                    bookmarksImported = core.bookmarks.size,
                    draftsImported = core.drafts.size,
                    recentSearchQueriesCount = core.settings.recentSearchQueries.size,
                    fleetPanelsImported = bundle.fleet.panels.size,
                    fleetAssetsImported = bundle.fleet.assets.size,
                    restockWatchesImported = bundle.restock.watchItems.size,
                    sshServersImported = bundle.sshVault.servers.size,
                    sshCustomPresetsImported = bundle.sshVault.customPresets.size,
                    seekMailTagsImported = bundle.seekMail.localTagStore.tags.size,
                    seekMailArchivedImported = bundle.seekMail.localArchiveStore.archivedMails.size,
                    sellerNotesImported = bundle.trust.sellerNotes.size,
                    officialTradeApiKeyImported = bundle.trust.officialTradeApiKey.isNotBlank(),
                    manualFxOverridesImported = bundle.valuation.manualFxOverridesToCny.size,
                    baselinesImported = bundle.benchmarkBaselines.size,
                    alertForwardingChannelsImported = bundle.alertForwarding.configuredChannelCount(),
                    restockRemotePushOverrideChannelsImported = bundle.restock.remotePushOverride?.configuredChannelCount() ?: 0,
                    tgCloudMonitorImported = fullBackupStores.tgCloudSettingsStore != null &&
                        prepared.tgCloudBackup.hasConfiguredData(),
                ),
            )
        }
    }

    private data class PreparedFullBackupPlan(
        val envelope: EncryptedBackupEnvelope,
        val fullBundle: NodePulseFullBackupBundle,
        val core: PreparedBackupPlan,
        val tgCloudBackup: TgCloudBackupDto? = null,
    )

    private fun decryptAndPrepareFullBundle(
        rawContent: String,
        passphrase: String,
        fallbackNowMillis: Long,
    ): Result<PreparedFullBackupPlan> {
        val decrypted = try {
            backupCryptoV2.decrypt(
                rawEnvelopeJson = rawContent,
                passphrase = passphrase,
            )
        } catch (e: EncryptedBackupException) {
            return Result.failure(e)
        } catch (t: Throwable) {
            return Result.failure(
                EncryptedBackupException(
                    kind = EncryptedBackupErrorKind.WRONG_PASSPHRASE_OR_TAMPERED,
                    message = "解密备份文件失败：${t.message.orEmpty()}",
                    cause = t,
                ),
            )
        }

        val (bundle, rawTgCloudBackup) = try {
            val rootObj = backupJson.parseToJsonElement(decrypted.plaintextUtf8).jsonObject
            val parsedBundle = backupJson.decodeFromJsonElement(
                NodePulseFullBackupBundle.serializer(),
                rootObj,
            )
            val parsedTgCloud = rootObj[TG_CLOUD_MONITOR_JSON_KEY]?.let { element ->
                backupJson.decodeFromJsonElement(TgCloudBackupDto.serializer(), element).normalized()
            }
            parsedBundle to parsedTgCloud
        } catch (e: SerializationException) {
            return Result.failure(
                EncryptedBackupException(
                    kind = EncryptedBackupErrorKind.INVALID_FORMAT,
                    message = "解密后的备份内容格式无效或已损坏",
                    cause = e,
                ),
            )
        } catch (e: IllegalArgumentException) {
            return Result.failure(
                EncryptedBackupException(
                    kind = EncryptedBackupErrorKind.INVALID_FORMAT,
                    message = "解密后的备份内容格式无效或已损坏",
                    cause = e,
                ),
            )
        }

        if (bundle.schemaVersion < 1 || bundle.schemaVersion > NodePulseFullBackupBundle.CURRENT_SCHEMA_VERSION) {
            return Result.failure(
                EncryptedBackupException(
                    kind = EncryptedBackupErrorKind.UNSUPPORTED_VERSION,
                    message = "不支持的加密备份数据版本 v${bundle.schemaVersion}（当前支持 v1～v${NodePulseFullBackupBundle.CURRENT_SCHEMA_VERSION}）",
                ),
            )
        }

        // Reuse v1 strict validation for all 5 core sections.
        val corePlan = validateAndNormalizeCoreBundle(
            bundle = bundle.toCoreV1Bundle(),
            fallbackNowMillis = fallbackNowMillis,
        ).getOrElse { error ->
            return Result.failure(error)
        }

        // Upfront validation for v2 sections BEFORE mutating anything.
        val officialKey = bundle.trust.officialTradeApiKey.trim()
        if (officialKey.isNotEmpty() && !OfficialTradeKeyStore.isValidKeyFormat(officialKey)) {
            return Result.failure(
                IllegalArgumentException("备份文件包含格式无效的官方交易平台 API Key（必须以 ntk_ 开头）"),
            )
        }

        // Validate SSH jump-host graph has no cycles.
        val sshValidationProfiles = bundle.sshVault.servers.map { dto ->
            SshServerProfile(
                id = dto.id.trim(),
                alias = dto.alias,
                host = dto.host,
                port = dto.port.coerceIn(1, 65535),
                username = dto.username,
                jumpHostId = SshJumpHostResolver.normalizeJumpHostId(dto.jumpHostId),
            )
        }
        val sshIds = sshValidationProfiles.map { it.id }.filter { it.isNotEmpty() }.toSet()
        val sshSanitized = sshValidationProfiles.map { p ->
            if (p.jumpHostId != null && (p.jumpHostId == p.id || p.jumpHostId !in sshIds)) {
                p.copy(jumpHostId = null)
            } else {
                p
            }
        }
        for (profile in sshSanitized) {
            if (profile.id.isNotEmpty()) {
                try {
                    SshJumpHostResolver.validateJumpHostSelection(
                        serverId = profile.id,
                        jumpHostId = profile.jumpHostId,
                        servers = sshSanitized,
                    )
                } catch (e: IllegalArgumentException) {
                    return Result.failure(
                        IllegalArgumentException("备份文件包含循环 SSH 跳板机配置：${e.message.orEmpty()}", e),
                    )
                }
            }
        }

        // Validate manual FX override values are finite positive BigDecimals when present.
        val cleanedFxOverrides = LinkedHashMap<String, String>()
        for ((code, rawRate) in bundle.valuation.manualFxOverridesToCny) {
            val currency = ValuationCurrency.fromCode(code) ?: continue
            if (currency == ValuationCurrency.CNY) continue
            val parsed = rawRate.trim().toBigDecimalOrNull()
            if (parsed == null || parsed <= java.math.BigDecimal.ZERO) {
                return Result.failure(
                    IllegalArgumentException("备份文件包含无效的手动汇率配置：$code=$rawRate"),
                )
            }
            cleanedFxOverrides[currency.code] = rawRate.trim()
        }

        // Validate external alert forwarding URLs upfront BEFORE mutating any local store.
        val barkUrl = bundle.alertForwarding.bark.serverUrl.trim()
        if (barkUrl.isNotEmpty() && !isValidHttpUrlForBackup(barkUrl)) {
            return Result.failure(
                IllegalArgumentException("备份文件包含无效的 Bark 服务端地址：$barkUrl"),
            )
        }
        val webhookUrl = bundle.alertForwarding.webhook.url.trim()
        if (webhookUrl.isNotEmpty() && !isValidHttpUrlForBackup(webhookUrl)) {
            return Result.failure(
                IllegalArgumentException("备份文件包含无效的 Webhook 回调地址：$webhookUrl"),
            )
        }

        // Validate isolated cloud restock push override URLs upfront BEFORE mutating any local store.
        bundle.restock.remotePushOverride?.let { overrideDto ->
            val overrideTgBase = overrideDto.telegram.apiBaseUrl.trim()
            if (overrideTgBase.isNotEmpty() && !isValidHttpUrlForBackup(overrideTgBase)) {
                return Result.failure(
                    IllegalArgumentException("备份文件包含无效的云端托管独立 Telegram API 地址：$overrideTgBase"),
                )
            }
            val overrideBarkUrl = overrideDto.bark.serverUrl.trim()
            if (overrideBarkUrl.isNotEmpty() && !isValidHttpUrlForBackup(overrideBarkUrl)) {
                return Result.failure(
                    IllegalArgumentException("备份文件包含无效的云端托管独立 Bark 地址：$overrideBarkUrl"),
                )
            }
            val overrideWebhookUrl = overrideDto.webhook.url.trim()
            if (overrideWebhookUrl.isNotEmpty() && !isValidHttpUrlForBackup(overrideWebhookUrl)) {
                return Result.failure(
                    IllegalArgumentException("备份文件包含无效的云端托管独立 Webhook 地址：$overrideWebhookUrl"),
                )
            }
        }

        rawTgCloudBackup?.let { tgCloudDto ->
            val proxyUrl = tgCloudDto.secrets.outboundProxyUrl.trim()
            if (proxyUrl.isNotEmpty() && !TgCloudSettingsStore.isValidOutboundProxyUrl(proxyUrl)) {
                return Result.failure(
                    IllegalArgumentException("备份文件包含无效的 Telegram 云托管出口代理地址（请使用 http/https/socks5/socks5h 格式）"),
                )
            }
        }

        val normalizedBundle = bundle.copy(
            settings = corePlan.settings,
            trust = bundle.trust.copy(
                sellerNotes = bundle.trust.sellerNotes.filter { it.uid > 0L && it.isMeaningful },
                officialTradeApiKey = officialKey,
            ),
            valuation = ValuationBackupDto(manualFxOverridesToCny = cleanedFxOverrides),
        )

        return Result.success(
            PreparedFullBackupPlan(
                envelope = decrypted.envelope,
                fullBundle = normalizedBundle,
                core = corePlan,
                tgCloudBackup = rawTgCloudBackup,
            ),
        )
    }

    private enum class CoreStoreStage {
        SETTINGS,
        CONTENT_FILTER,
        BLOCKED_USERS,
        RADAR_POLLING,
        RADAR_DB,
        BOOKMARKS,
        DRAFTS,
    }

    private interface BackupStoreAdapter {
        val name: String
        suspend fun restore(
            prepared: PreparedFullBackupPlan,
            merge: Boolean,
            replaceExisting: Boolean,
        )

        suspend fun rollback(
            snapshot: NodePulseFullBackupBundle,
            preRestoreTgCloud: TgCloudBackupDto?,
            fromSidecar: Boolean,
        )
    }

    private fun buildExtendedV2Adapters(): List<BackupStoreAdapter> = buildList {
        fullBackupStores.fleetRepository?.let { repo ->
            add(
                object : BackupStoreAdapter {
                    override val name: String = "fleet"
                    override suspend fun restore(prepared: PreparedFullBackupPlan, merge: Boolean, replaceExisting: Boolean) {
                        repo.restoreFromBackup(backup = prepared.fullBundle.fleet, replaceExisting = replaceExisting)
                    }

                    override suspend fun rollback(snapshot: NodePulseFullBackupBundle, preRestoreTgCloud: TgCloudBackupDto?, fromSidecar: Boolean) {
                        repo.restoreFromBackup(snapshot.fleet, replaceExisting = true)
                    }
                },
            )
        }
        fullBackupStores.restockRepository?.let { repo ->
            add(
                object : BackupStoreAdapter {
                    override val name: String = "restock"
                    override suspend fun restore(prepared: PreparedFullBackupPlan, merge: Boolean, replaceExisting: Boolean) {
                        repo.restoreFromBackup(backup = prepared.fullBundle.restock, replaceExisting = replaceExisting)
                    }

                    override suspend fun rollback(snapshot: NodePulseFullBackupBundle, preRestoreTgCloud: TgCloudBackupDto?, fromSidecar: Boolean) {
                        repo.restoreFromBackup(snapshot.restock, replaceExisting = true)
                    }
                },
            )
        }
        remotePushOverrideStore?.let { store ->
            add(
                object : BackupStoreAdapter {
                    override val name: String = "remotePushOverride"
                    override suspend fun restore(prepared: PreparedFullBackupPlan, merge: Boolean, replaceExisting: Boolean) {
                        store.restoreFromBackup(backup = prepared.fullBundle.restock.remotePushOverride, replaceExisting = replaceExisting)
                    }

                    override suspend fun rollback(snapshot: NodePulseFullBackupBundle, preRestoreTgCloud: TgCloudBackupDto?, fromSidecar: Boolean) {
                        store.restoreFromBackup(backup = snapshot.restock.remotePushOverride, replaceExisting = true)
                    }
                },
            )
        }
        fullBackupStores.sshVaultRepository?.let { repo ->
            add(
                object : BackupStoreAdapter {
                    override val name: String = "sshVault"
                    override suspend fun restore(prepared: PreparedFullBackupPlan, merge: Boolean, replaceExisting: Boolean) {
                        repo.restoreFromBackup(backup = prepared.fullBundle.sshVault, replaceExisting = replaceExisting)
                    }

                    override suspend fun rollback(snapshot: NodePulseFullBackupBundle, preRestoreTgCloud: TgCloudBackupDto?, fromSidecar: Boolean) {
                        repo.restoreFromBackup(snapshot.sshVault, replaceExisting = true)
                    }
                },
            )
        }
        fullBackupStores.seekMailRepository?.let { repo ->
            add(
                object : BackupStoreAdapter {
                    override val name: String = "seekMail"
                    override suspend fun restore(prepared: PreparedFullBackupPlan, merge: Boolean, replaceExisting: Boolean) {
                        repo.restoreFromBackup(backup = prepared.fullBundle.seekMail, replaceExisting = replaceExisting)
                    }

                    override suspend fun rollback(snapshot: NodePulseFullBackupBundle, preRestoreTgCloud: TgCloudBackupDto?, fromSidecar: Boolean) {
                        repo.restoreFromBackup(snapshot.seekMail, replaceExisting = true)
                    }
                },
            )
        }
        fullBackupStores.overseasIntelRepository?.let { repo ->
            add(
                object : BackupStoreAdapter {
                    override val name: String = "overseasIntel"
                    override suspend fun restore(prepared: PreparedFullBackupPlan, merge: Boolean, replaceExisting: Boolean) {
                        repo.restoreFilterConfigFromBackup(
                            config = prepared.fullBundle.overseasIntel.filterConfig.toDomain(),
                            merge = merge,
                        )
                    }

                    override suspend fun rollback(snapshot: NodePulseFullBackupBundle, preRestoreTgCloud: TgCloudBackupDto?, fromSidecar: Boolean) {
                        repo.restoreFilterConfigFromBackup(
                            config = snapshot.overseasIntel.filterConfig.toDomain(),
                            merge = false,
                        )
                    }
                },
            )
        }
        fullBackupStores.overseasPromoPreferencesStore?.let { store ->
            add(
                object : BackupStoreAdapter {
                    override val name: String = "overseasPromo"
                    override suspend fun restore(prepared: PreparedFullBackupPlan, merge: Boolean, replaceExisting: Boolean) {
                        store.restoreSettingsFromBackup(prepared.fullBundle.overseasIntel.promoMonitorSettings)
                    }

                    override suspend fun rollback(snapshot: NodePulseFullBackupBundle, preRestoreTgCloud: TgCloudBackupDto?, fromSidecar: Boolean) {
                        store.restoreSettingsFromBackup(snapshot.overseasIntel.promoMonitorSettings)
                    }
                },
            )
        }
        fullBackupStores.activityPreferencesStore?.let { store ->
            add(
                object : BackupStoreAdapter {
                    override val name: String = "activity"
                    override suspend fun restore(prepared: PreparedFullBackupPlan, merge: Boolean, replaceExisting: Boolean) {
                        store.restoreSettingsFromBackup(prepared.fullBundle.activity.monitorSettings)
                    }

                    override suspend fun rollback(snapshot: NodePulseFullBackupBundle, preRestoreTgCloud: TgCloudBackupDto?, fromSidecar: Boolean) {
                        store.restoreSettingsFromBackup(snapshot.activity.monitorSettings)
                    }
                },
            )
        }
        fullBackupStores.sellerTrustRepository?.let { repo ->
            add(
                object : BackupStoreAdapter {
                    override val name: String = "sellerTrust"
                    override suspend fun restore(prepared: PreparedFullBackupPlan, merge: Boolean, replaceExisting: Boolean) {
                        repo.restoreLocalNotesFromBackup(
                            notes = prepared.fullBundle.trust.sellerNotes,
                            replaceExisting = replaceExisting,
                        )
                    }

                    override suspend fun rollback(snapshot: NodePulseFullBackupBundle, preRestoreTgCloud: TgCloudBackupDto?, fromSidecar: Boolean) {
                        repo.restoreLocalNotesFromBackup(notes = snapshot.trust.sellerNotes, replaceExisting = true)
                    }
                },
            )
        }
        fullBackupStores.officialTradeRepository?.let { repo ->
            add(
                object : BackupStoreAdapter {
                    override val name: String = "officialTrade"
                    override suspend fun restore(prepared: PreparedFullBackupPlan, merge: Boolean, replaceExisting: Boolean) {
                        repo.restoreApiKeyFromBackup(
                            apiKey = prepared.fullBundle.trust.officialTradeApiKey,
                            merge = merge,
                        )
                    }

                    override suspend fun rollback(snapshot: NodePulseFullBackupBundle, preRestoreTgCloud: TgCloudBackupDto?, fromSidecar: Boolean) {
                        repo.restoreApiKeyFromBackup(apiKey = snapshot.trust.officialTradeApiKey, merge = false)
                    }
                },
            )
        }
        fullBackupStores.netBenchHistoryStore?.let { store ->
            add(
                object : BackupStoreAdapter {
                    override val name: String = "netBench"
                    override suspend fun restore(prepared: PreparedFullBackupPlan, merge: Boolean, replaceExisting: Boolean) {
                        val nb = prepared.fullBundle.netBench
                        store.restorePreferencesFromBackup(
                            NetBenchReportPreferences(
                                maskTargetIp = nb.maskTargetIp,
                                includeClientNetwork = nb.includeClientNetwork,
                                markdownStyle = nb.markdownStyle,
                                includeReportImages = nb.includeReportImages,
                            ),
                        )
                    }

                    override suspend fun rollback(snapshot: NodePulseFullBackupBundle, preRestoreTgCloud: TgCloudBackupDto?, fromSidecar: Boolean) {
                        store.restorePreferencesFromBackup(
                            NetBenchReportPreferences(
                                maskTargetIp = snapshot.netBench.maskTargetIp,
                                includeClientNetwork = snapshot.netBench.includeClientNetwork,
                                markdownStyle = snapshot.netBench.markdownStyle,
                                includeReportImages = snapshot.netBench.includeReportImages,
                            ),
                        )
                    }
                },
            )
        }
        fullBackupStores.exchangeRateRepository?.let { repo ->
            add(
                object : BackupStoreAdapter {
                    override val name: String = "valuation"
                    override suspend fun restore(prepared: PreparedFullBackupPlan, merge: Boolean, replaceExisting: Boolean) {
                        repo.restoreManualOverridesFromBackup(
                            overrides = prepared.fullBundle.valuation.manualFxOverridesToCny,
                            merge = merge,
                        )
                    }

                    override suspend fun rollback(snapshot: NodePulseFullBackupBundle, preRestoreTgCloud: TgCloudBackupDto?, fromSidecar: Boolean) {
                        repo.restoreManualOverridesFromBackup(
                            overrides = snapshot.valuation.manualFxOverridesToCny,
                            merge = false,
                        )
                    }
                },
            )
        }
        fullBackupStores.benchmarkBaselineRepository?.let { repo ->
            add(
                object : BackupStoreAdapter {
                    override val name: String = "baselines"
                    override suspend fun restore(prepared: PreparedFullBackupPlan, merge: Boolean, replaceExisting: Boolean) {
                        repo.restoreFromBackup(
                            items = prepared.fullBundle.benchmarkBaselines,
                            replaceExisting = replaceExisting,
                        )
                    }

                    override suspend fun rollback(snapshot: NodePulseFullBackupBundle, preRestoreTgCloud: TgCloudBackupDto?, fromSidecar: Boolean) {
                        repo.restoreFromBackup(items = snapshot.benchmarkBaselines, replaceExisting = true)
                    }
                },
            )
        }
        fullBackupStores.alertForwardingStore?.let { store ->
            add(
                object : BackupStoreAdapter {
                    override val name: String = "alertForwarding"
                    override suspend fun restore(prepared: PreparedFullBackupPlan, merge: Boolean, replaceExisting: Boolean) {
                        val incomingAlertConfig = prepared.fullBundle.alertForwarding.toDomain()
                        store.updateConfig { current ->
                            if (replaceExisting) {
                                incomingAlertConfig
                            } else {
                                mergeAlertForwardingConfig(current = current, incoming = incomingAlertConfig)
                            }
                        }
                    }

                    override suspend fun rollback(snapshot: NodePulseFullBackupBundle, preRestoreTgCloud: TgCloudBackupDto?, fromSidecar: Boolean) {
                        val restoredAlertConfig = snapshot.alertForwarding.toDomain()
                        store.updateConfig { restoredAlertConfig }
                    }
                },
            )
        }
        fullBackupStores.tgCloudSettingsStore?.let { store ->
            add(
                object : BackupStoreAdapter {
                    override val name: String = "tgCloud"
                    override suspend fun restore(prepared: PreparedFullBackupPlan, merge: Boolean, replaceExisting: Boolean) {
                        store.restoreFromBackup(backup = prepared.tgCloudBackup, replaceExisting = replaceExisting)
                    }

                    override suspend fun rollback(snapshot: NodePulseFullBackupBundle, preRestoreTgCloud: TgCloudBackupDto?, fromSidecar: Boolean) {
                        if (fromSidecar) {
                            store.recoverRollbackSnapshotIfPresent()
                        } else {
                            store.restoreFromBackup(backup = preRestoreTgCloud, replaceExisting = true)
                        }
                    }
                },
            )
        }
    }

    private fun currentBlocklistSlotUid(): Long =
        blockedUsersCache.currentSlotUid().coerceAtLeast(0L)

    private fun TgCloudBackupDto?.hasConfiguredData(): Boolean {
        if (this == null) return false
        return settings.enabled ||
            !settings.hostedServerId.isNullOrBlank() ||
            settings.boundAccountUid != null ||
            secrets.manualCookieHeader.isNotBlank() ||
            secrets.outboundProxyUrl.isNotBlank()
    }

    private suspend fun applyCoreRestoreLocked(
        prepared: PreparedBackupPlan,
        merge: Boolean,
        replaceExisting: Boolean,
        blocklistTargetUid: Long,
        reachedCore: MutableSet<CoreStoreStage>,
    ): com.nodeseek.app.domain.radar.RadarBackupRestoreResult {
        coroutineContext.ensureActive()
        reachedCore.add(CoreStoreStage.SETTINGS)
        settingsRepository.restoreSettingsFromBackup(
            backup = prepared.settings,
            merge = merge,
        )

        coroutineContext.ensureActive()
        reachedCore.add(CoreStoreStage.CONTENT_FILTER)
        contentFilterBackupBridge.restore(
            dto = prepared.contentFilterDto,
            merge = merge,
        )

        coroutineContext.ensureActive()
        reachedCore.add(CoreStoreStage.BLOCKED_USERS)
        if (replaceExisting) {
            blockedUsersCache.replaceAllForUid(blocklistTargetUid, prepared.blockedUsers)
        } else {
            blockedUsersCache.mergeAllForUid(blocklistTargetUid, prepared.blockedUsers)
        }

        // Keep DataStore polling-settings writes outside Room's SQLite write transaction.
        val radarImpl = radarRepository as? RadarRepositoryImpl
        if (radarImpl != null) {
            coroutineContext.ensureActive()
            reachedCore.add(CoreStoreStage.RADAR_POLLING)
            radarImpl.updatePollingSettings { prepared.radarPollingSettings }
        }

        coroutineContext.ensureActive()
        return transactionRunner.runInTransaction {
            coroutineContext.ensureActive()
            reachedCore.add(CoreStoreStage.RADAR_DB)
            val r = if (radarImpl != null) {
                radarImpl.restoreDatabaseFromBackup(
                    keywordRules = prepared.radarKeywordRules,
                    trackedTopics = prepared.radarTrackedTopics,
                    replaceExisting = replaceExisting,
                )
            } else {
                reachedCore.add(CoreStoreStage.RADAR_POLLING)
                radarRepository.restoreFromBackup(
                    pollingSettings = prepared.radarPollingSettings,
                    keywordRules = prepared.radarKeywordRules,
                    trackedTopics = prepared.radarTrackedTopics,
                    replaceExisting = replaceExisting,
                )
            }

            coroutineContext.ensureActive()
            reachedCore.add(CoreStoreStage.BOOKMARKS)
            bookmarkAndHistoryRepository.restoreBookmarks(
                items = prepared.bookmarks,
                replaceExisting = replaceExisting,
            )

            coroutineContext.ensureActive()
            reachedCore.add(CoreStoreStage.DRAFTS)
            draftRepository.restoreDrafts(
                items = prepared.drafts,
                replaceExisting = replaceExisting,
            )
            r
        }
    }

    private suspend fun captureFullLocalSnapshotLocked(
        resolveRemoteBlockedUsers: Boolean,
        blocklistTargetUid: Long = currentBlocklistSlotUid(),
    ): NodePulseFullBackupBundle {
        val settingsDto = settingsRepository.exportSettingsForBackup(includeApiKeys = true)
        val pollingSettings = radarRepository.getPollingSettings().toBackupDto()
        val keywordRules = radarRepository.getKeywordRulesForBackup().map { it.toBackupDto() }
        val trackedTopics = radarRepository.getTrackedTopicsForBackup().map { it.toBackupDto() }
        val blockedUsers = if (resolveRemoteBlockedUsers) {
            resolveBlockedUsersForExport(blocklistTargetUid)
        } else {
            blockedUsersCache.getBlockedUsersForUid(blocklistTargetUid).map { it.toBlockedUserBackupDto() }
        }
        val contentFilterDto = contentFilterBackupBridge.export()
        val bookmarks = bookmarkAndHistoryRepository.getAllBookmarksForBackup()
        val drafts = draftRepository.getAllDrafts()

        val fleetDto = fullBackupStores.fleetRepository?.exportForBackup() ?: FleetBackupDto()
        val rawRestockDto = fullBackupStores.restockRepository?.exportForBackup() ?: RestockBackupDto()
        val restockDto = if (rawRestockDto.remotePushOverride == null && remotePushOverrideStore != null) {
            rawRestockDto.copy(remotePushOverride = remotePushOverrideStore.exportForBackup())
        } else {
            rawRestockDto
        }
        val sshVaultDto = fullBackupStores.sshVaultRepository?.exportForBackup() ?: SshVaultBackupDto()
        val seekMailDto = fullBackupStores.seekMailRepository?.exportForBackup() ?: SeekMailBackupDto()
        val overseasFilterDto = fullBackupStores.overseasIntelRepository
            ?.exportFilterConfigForBackup()
            ?.toBackupDto()
            ?: OverseasIntelBackupDto().filterConfig
        val overseasPromoSettings = fullBackupStores.overseasPromoPreferencesStore
            ?.exportSettingsForBackup()
            ?: OverseasIntelBackupDto().promoMonitorSettings
        val activitySettings = fullBackupStores.activityPreferencesStore
            ?.exportSettingsForBackup()
            ?: ActivityBackupDto().monitorSettings
        val sellerNotes = fullBackupStores.sellerTrustRepository?.getAllNotes().orEmpty()
        val officialTradeKey = fullBackupStores.officialTradeRepository?.exportApiKeyForBackup().orEmpty()
        val netBenchPrefs = fullBackupStores.netBenchHistoryStore?.exportPreferencesForBackup()
            ?: NetBenchReportPreferences()
        val manualFxOverrides = fullBackupStores.exchangeRateRepository
            ?.exportManualOverridesForBackup()
            .orEmpty()
        val benchmarkBaselines = fullBackupStores.benchmarkBaselineRepository
            ?.exportForBackup()
            .orEmpty()
        val alertForwardingDto = fullBackupStores.alertForwardingStore
            ?.ensureLoaded()
            ?.toBackupDto()
            ?: AlertForwardingBackupDto()

        return NodePulseFullBackupBundle(
            schemaVersion = NodePulseFullBackupBundle.CURRENT_SCHEMA_VERSION,
            appVersion = appVersionProvider(),
            exportedAtEpochMillis = clockMillis(),
            settings = settingsDto,
            radar = RadarBackupDto(
                pollingSettings = pollingSettings,
                keywordRules = keywordRules,
                trackedTopics = trackedTopics,
            ),
            blocklist = BlocklistBackupDto(
                blockedUsers = blockedUsers,
                contentFilter = contentFilterDto,
            ),
            bookmarks = bookmarks,
            drafts = drafts,
            fleet = fleetDto,
            restock = restockDto,
            sshVault = sshVaultDto,
            seekMail = seekMailDto,
            overseasIntel = OverseasIntelBackupDto(
                filterConfig = overseasFilterDto,
                promoMonitorSettings = overseasPromoSettings,
            ),
            activity = ActivityBackupDto(
                monitorSettings = activitySettings,
            ),
            trust = TrustBackupDto(
                sellerNotes = sellerNotes,
                officialTradeApiKey = officialTradeKey,
            ),
            netBench = NetBenchBackupDto(
                maskTargetIp = netBenchPrefs.maskTargetIp,
                includeClientNetwork = netBenchPrefs.includeClientNetwork,
                markdownStyle = netBenchPrefs.markdownStyle,
                includeReportImages = netBenchPrefs.includeReportImages,
            ),
            valuation = ValuationBackupDto(
                manualFxOverridesToCny = manualFxOverrides,
            ),
            benchmarkBaselines = benchmarkBaselines,
            alertForwarding = alertForwardingDto,
        )
    }

    /**
     * Rolls back every core v1 and extended v2 local store reached during an interrupted full restore
     * back to [snapshot]. Clears [restoreJournalStore] iff ALL stores roll back cleanly.
     *
     * Note: Core settings (including `seekMailApiKey`) are rolled back BEFORE extended v2 adapters
     * so key-partitioned SeekMail local tags/archives are restored under the pre-restore API key.
     */
    private suspend fun rollbackFullLocalStateLocked(
        snapshot: NodePulseFullBackupBundle,
        reachedCore: Set<CoreStoreStage>,
        reachedExtendedAdapters: List<BackupStoreAdapter>,
        blocklistTargetUid: Long,
        rollbackTgCloudFromSidecar: Boolean = false,
        preRestoreTgCloud: TgCloudBackupDto? = null,
        primaryError: Throwable?,
    ): Boolean {
        val coreClean = rollbackCoreStoresOnlyLocked(
            snapshot = snapshot.toCoreV1Bundle(),
            reachedCore = reachedCore,
            blocklistTargetUid = blocklistTargetUid,
            primaryError = primaryError,
        )

        var extendedClean = true
        for (adapter in reachedExtendedAdapters.asReversed()) {
            val adapterOk = runCatching {
                adapter.rollback(
                    snapshot = snapshot,
                    preRestoreTgCloud = preRestoreTgCloud,
                    fromSidecar = rollbackTgCloudFromSidecar,
                )
            }.onFailure { primaryError?.addSuppressed(it) }.isSuccess
            if (!adapterOk) {
                extendedClean = false
            }
        }

        val allClean = coreClean && extendedClean
        if (allClean) {
            runCatching { restoreJournalStore.clear() }
                .onFailure { primaryError?.addSuppressed(it) }
            runCatching { fullBackupStores.tgCloudSettingsStore?.clearRollbackSnapshot() }
                .onFailure { primaryError?.addSuppressed(it) }
        }
        return allClean
    }

    override suspend fun syncBlockedUsersToServer(
        expectedAccountUid: Long,
        expectedUsername: String?,
        users: List<FloorAuthor>?,
    ): Result<RemoteBlocklistSyncResult> {
        if (expectedAccountUid <= 0L) {
            return Result.failure(IllegalArgumentException("无效的目标账号 UID"))
        }

        restoreMutex.withLock {
            recoverPendingRestoreLocked(notifyRadarSchedulerOnRecovery = true).getOrElse { error ->
                return Result.failure(error)
            }
        }

        val verifiedTarget = verifyActiveTargetAccount(
            expectedAccountUid = expectedAccountUid,
            expectedUsername = expectedUsername,
        ).getOrElse { error ->
            return Result.failure(error)
        }

        val activeSlotUid = currentBlocklistSlotUid()
        val candidates = normalizeBlockedUserList(
            users
                ?: _pendingRemoteBlocklistSyncState.value?.users
                ?: blockedUsersCache.getBlockedUsersForUid(activeSlotUid)
                    .ifEmpty { blockedUsersCache.getBlockedUsersForUid(0L) },
        )
        if (candidates.isEmpty()) {
            _pendingRemoteBlocklistSyncState.value = null
            return Result.success(
                RemoteBlocklistSyncResult(
                    targetAccount = verifiedTarget,
                    requestedCount = 0,
                    syncedCount = 0,
                    failedCount = 0,
                ),
            )
        }

        // Ensure explicitly confirmed target account also holds these users in its local slot
        // (covers backups restored while signed out / in guest slot 0 before signing in).
        runCatching { blockedUsersCache.mergeAllForUid(activeSlotUid, candidates) }

        var syncedCount = 0
        val failedUsers = ArrayList<FloorAuthor>()

        for (blockedUser in candidates) {
            coroutineContext.ensureActive()
            // Re-verify the active signed-in account before EVERY remote mutation so an account
            // switch or sign-out mid-sync can never mutate another account's server blocklist.
            verifyActiveTargetAccount(
                expectedAccountUid = expectedAccountUid,
                expectedUsername = expectedUsername ?: verifiedTarget.username,
            ).getOrElse { accountMismatch ->
                return Result.failure(accountMismatch)
            }

            val synced = try {
                userRepository.blockUserByName(blockedUser.username).isSuccess
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                false
            }
            if (synced) {
                syncedCount++
            } else {
                failedUsers.add(blockedUser)
            }
        }

        _pendingRemoteBlocklistSyncState.value = if (failedUsers.isEmpty()) {
            null
        } else {
            PendingRemoteBlocklistSync(
                users = failedUsers,
                targetAccountAtRestore = verifiedTarget,
                strategy = _pendingRemoteBlocklistSyncState.value?.strategy ?: RestoreStrategy.MERGE,
                restoredAtEpochMillis = clockMillis(),
            )
        }

        return Result.success(
            RemoteBlocklistSyncResult(
                targetAccount = verifiedTarget,
                requestedCount = candidates.size,
                syncedCount = syncedCount,
                failedCount = failedUsers.size,
                failedUsernames = failedUsers.map { it.username },
            ),
        )
    }

    private fun verifyActiveTargetAccount(
        expectedAccountUid: Long,
        expectedUsername: String?,
    ): Result<BackupSyncTargetAccount> {
        val current = currentSignedInTargetAccount()
            ?: return Result.failure(IllegalStateException("当前未登录在线账号，已取消远程屏蔽名单同步"))
        if (current.uid != expectedAccountUid) {
            return Result.failure(
                IllegalStateException(
                    "当前登录账号已变更（确认账号 UID=$expectedAccountUid，当前为 @${current.username} UID=${current.uid}），已中止远程屏蔽同步",
                ),
            )
        }
        val cleanExpectedName = expectedUsername?.trim().orEmpty()
        if (cleanExpectedName.isNotEmpty() && !current.username.equals(cleanExpectedName, ignoreCase = true)) {
            return Result.failure(
                IllegalStateException(
                    "当前登录账号与确认的目标账号不一致（期望 @$cleanExpectedName，当前为 @${current.username}），已中止远程屏蔽同步",
                ),
            )
        }
        return Result.success(current)
    }

    private fun currentSignedInTargetAccount(): BackupSyncTargetAccount? =
        sessionRepository.sessionState.value.toSyncTargetAccount()

    private fun AccountSession?.toSyncTargetAccount(): BackupSyncTargetAccount? {
        val session = this ?: return null
        val cleanName = session.username.trim()
        if (session.uid <= 0L || cleanName.isEmpty()) return null
        return BackupSyncTargetAccount(
            uid = session.uid,
            username = cleanName,
        )
    }

    private suspend fun captureLocalSnapshotLocked(
        blocklistTargetUid: Long = currentBlocklistSlotUid(),
    ): NodePulseBackupBundle {
        val settingsDto = settingsRepository.exportSettingsForBackup(includeApiKeys = true)
        val pollingSettings = radarRepository.getPollingSettings().toBackupDto()
        val keywordRules = radarRepository.getKeywordRulesForBackup().map { it.toBackupDto() }
        val trackedTopics = radarRepository.getTrackedTopicsForBackup().map { it.toBackupDto() }
        val blockedUsers = blockedUsersCache.getBlockedUsersForUid(blocklistTargetUid).map { it.toBlockedUserBackupDto() }
        val contentFilterDto = contentFilterBackupBridge.export()
        val bookmarks = bookmarkAndHistoryRepository.getAllBookmarksForBackup()
        val drafts = draftRepository.getAllDrafts()

        return NodePulseBackupBundle(
            schemaVersion = NodePulseBackupBundle.CURRENT_SCHEMA_VERSION,
            appVersion = appVersionProvider(),
            exportedAtEpochMillis = clockMillis(),
            settings = settingsDto,
            radar = RadarBackupDto(
                pollingSettings = pollingSettings,
                keywordRules = keywordRules,
                trackedTopics = trackedTopics,
            ),
            blocklist = BlocklistBackupDto(
                blockedUsers = blockedUsers,
                contentFilter = contentFilterDto,
            ),
            bookmarks = bookmarks,
            drafts = drafts,
        )
    }

    private suspend fun recoverPendingRestoreLocked(
        notifyRadarSchedulerOnRecovery: Boolean,
    ): Result<Boolean> {
        val pending = try {
            restoreJournalStore.readPending()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return Result.failure(t)
        }
        if (pending == null) {
            // Primary WAL journal is absent: any leftover sidecar belongs to an already-committed
            // or pre-mutation aborted restore and must be cleaned up without rolling back state.
            runCatching { fullBackupStores.tgCloudSettingsStore?.clearRollbackSnapshot() }
            return Result.success(false)
        }

        val snapshot = pending.preRestoreSnapshot
        val fullSnapshot = pending.preRestoreFullSnapshot
        val recoveryBlocklistUid = (pending.blocklistTargetUid ?: currentBlocklistSlotUid()).coerceAtLeast(0L)
        val allCoreStages = CoreStoreStage.entries.toSet()
        return try {
            withContext(NonCancellable) {
                val cleanlyRolledBack = if (fullSnapshot != null) {
                    rollbackFullLocalStateLocked(
                        snapshot = fullSnapshot,
                        reachedCore = allCoreStages,
                        reachedExtendedAdapters = buildExtendedV2Adapters(),
                        blocklistTargetUid = recoveryBlocklistUid,
                        rollbackTgCloudFromSidecar = true,
                        primaryError = null,
                    )
                } else {
                    rollbackLocalStateLocked(
                        snapshot = snapshot,
                        reachedCore = allCoreStages,
                        blocklistTargetUid = recoveryBlocklistUid,
                        primaryError = null,
                    )
                }
                if (!cleanlyRolledBack) {
                    throw IOException("恢复未提交的备份事务日志失败，将在下次操作时重试")
                }
            }
            if (notifyRadarSchedulerOnRecovery) {
                onRadarSettingsRestored?.invoke(radarRepository.getPollingSettings())
            }
            Result.success(true)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /**
     * Rolls back every local store reached during an interrupted restore back to [snapshot].
     * Clears [restoreJournalStore] iff all local stores are verified back at [snapshot].
     */
    private suspend fun rollbackLocalStateLocked(
        snapshot: NodePulseBackupBundle,
        reachedCore: Set<CoreStoreStage>,
        blocklistTargetUid: Long,
        primaryError: Throwable?,
    ): Boolean {
        val allClean = rollbackCoreStoresOnlyLocked(
            snapshot = snapshot,
            reachedCore = reachedCore,
            blocklistTargetUid = blocklistTargetUid,
            primaryError = primaryError,
        )
        if (allClean) {
            runCatching { restoreJournalStore.clear() }
                .onFailure { primaryError?.addSuppressed(it) }
        }
        return allClean
    }

    private suspend fun rollbackCoreStoresOnlyLocked(
        snapshot: NodePulseBackupBundle,
        reachedCore: Set<CoreStoreStage>,
        blocklistTargetUid: Long,
        primaryError: Throwable?,
    ): Boolean {
        val rollbackSettings = CoreStoreStage.SETTINGS in reachedCore
        val rollbackContentFilter = CoreStoreStage.CONTENT_FILTER in reachedCore
        val rollbackBlockedUsers = CoreStoreStage.BLOCKED_USERS in reachedCore
        val rollbackRadarPolling = CoreStoreStage.RADAR_POLLING in reachedCore
        val rollbackRadarDb = CoreStoreStage.RADAR_DB in reachedCore
        val rollbackBookmarks = CoreStoreStage.BOOKMARKS in reachedCore
        val rollbackDrafts = CoreStoreStage.DRAFTS in reachedCore

        val radarImpl = radarRepository as? RadarRepositoryImpl
        var draftsClean = !rollbackDrafts
        var bookmarksClean = !rollbackBookmarks
        var radarDbClean = !rollbackRadarDb

        if (rollbackDrafts || rollbackBookmarks || rollbackRadarDb) {
            val txRollback = runCatching {
                transactionRunner.runInTransaction {
                    if (rollbackDrafts) {
                        draftRepository.restoreDrafts(
                            items = snapshot.drafts,
                            replaceExisting = true,
                        )
                        draftsClean = true
                    }
                    if (rollbackBookmarks) {
                        bookmarkAndHistoryRepository.restoreBookmarks(
                            items = snapshot.bookmarks,
                            replaceExisting = true,
                        )
                        bookmarksClean = true
                    }
                    if (rollbackRadarDb) {
                        if (radarImpl != null) {
                            radarImpl.restoreExactDatabaseSnapshot(
                                keywordRules = snapshot.radar.keywordRules.map { it.toDomain() },
                                trackedTopics = snapshot.radar.trackedTopics.map { it.toDomain() },
                            )
                        } else {
                            radarRepository.restoreExactSnapshot(
                                pollingSettings = snapshot.radar.pollingSettings.toDomain(),
                                keywordRules = snapshot.radar.keywordRules.map { it.toDomain() },
                                trackedTopics = snapshot.radar.trackedTopics.map { it.toDomain() },
                            )
                        }
                        radarDbClean = true
                    }
                }
            }
            if (txRollback.isFailure) {
                // Fall back to isolated per-store rollback so one throwing store cannot block others.
                if (rollbackDrafts && !draftsClean) {
                    draftsClean = runCatching {
                        draftRepository.restoreDrafts(snapshot.drafts, replaceExisting = true)
                    }.onFailure { primaryError?.addSuppressed(it) }.isSuccess ||
                        runCatching { draftRepository.getAllDrafts() == snapshot.drafts }.getOrDefault(false)
                }
                if (rollbackBookmarks && !bookmarksClean) {
                    bookmarksClean = runCatching {
                        bookmarkAndHistoryRepository.restoreBookmarks(snapshot.bookmarks, replaceExisting = true)
                    }.onFailure { primaryError?.addSuppressed(it) }.isSuccess ||
                        runCatching {
                            bookmarkAndHistoryRepository.getAllBookmarksForBackup() == snapshot.bookmarks
                        }.getOrDefault(false)
                }
                if (rollbackRadarDb && !radarDbClean) {
                    radarDbClean = runCatching {
                        if (radarImpl != null) {
                            radarImpl.restoreExactDatabaseSnapshot(
                                keywordRules = snapshot.radar.keywordRules.map { it.toDomain() },
                                trackedTopics = snapshot.radar.trackedTopics.map { it.toDomain() },
                            )
                        } else {
                            radarRepository.restoreExactSnapshot(
                                pollingSettings = snapshot.radar.pollingSettings.toDomain(),
                                keywordRules = snapshot.radar.keywordRules.map { it.toDomain() },
                                trackedTopics = snapshot.radar.trackedTopics.map { it.toDomain() },
                            )
                        }
                    }.onFailure { primaryError?.addSuppressed(it) }.isSuccess
                }
            }
        }

        // Roll back DataStore polling settings strictly outside Room's SQLite write transaction.
        val radarPollingClean = if (!rollbackRadarPolling || radarImpl == null) {
            true
        } else {
            runCatching {
                radarImpl.updatePollingSettings { snapshot.radar.pollingSettings.toDomain() }
            }.onFailure { primaryError?.addSuppressed(it) }.isSuccess
        }

        val expectedBlockedUsers = normalizeBlockedUserList(
            snapshot.blocklist.blockedUsers.map { it.toDomain() },
        )
        val blockedUsersClean = if (!rollbackBlockedUsers) {
            true
        } else {
            runCatching {
                blockedUsersCache.replaceAllForUid(blocklistTargetUid, expectedBlockedUsers)
            }.onFailure { primaryError?.addSuppressed(it) }.isSuccess ||
                runCatching {
                    blockedUsersCache.getBlockedUsersForUid(blocklistTargetUid) == expectedBlockedUsers
                }.getOrDefault(false)
        }

        val contentFilterClean = if (!rollbackContentFilter) {
            true
        } else {
            runCatching {
                contentFilterBackupBridge.restore(
                    dto = snapshot.blocklist.contentFilter,
                    merge = false,
                )
            }.onFailure { primaryError?.addSuppressed(it) }.isSuccess
        }

        val settingsClean = if (!rollbackSettings) {
            true
        } else {
            runCatching {
                settingsRepository.restoreSettingsFromBackup(
                    backup = snapshot.settings,
                    merge = false,
                )
            }.onFailure { primaryError?.addSuppressed(it) }.isSuccess
        }

        return draftsClean &&
            bookmarksClean &&
            radarDbClean &&
            radarPollingClean &&
            blockedUsersClean &&
            contentFilterClean &&
            settingsClean
    }

    private suspend fun resolveBlockedUsersForExport(
        targetUid: Long = currentBlocklistSlotUid(),
    ): List<BlockedUserBackupDto> {
        val remoteResult = try {
            userRepository.getBlockedUsers()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }

        val resolved = remoteResult.getOrNull()
        val finalUsers = if (resolved != null) {
            blockedUsersCache.replaceAllForUid(targetUid, resolved)
            resolved
        } else {
            blockedUsersCache.getBlockedUsersForUid(targetUid)
        }
        return finalUsers.map { it.toBlockedUserBackupDto() }
    }

    private data class PreparedBackupPlan(
        val schemaVersion: Int,
        val appVersion: String,
        val exportedAtEpochMillis: Long,
        val settings: AppSettingsBackupDto,
        val radarPollingSettings: RadarPollingSettings,
        val radarKeywordRules: List<KeywordWatchRule>,
        val radarTrackedTopics: List<TrackedTopic>,
        val blockedUsers: List<FloorAuthor>,
        val contentFilterDto: ContentFilterBackupDto,
        val bookmarks: List<BookmarkedTopic>,
        val drafts: List<EditorDraft>,
    )

    private fun mergeAlertForwardingConfig(
        current: AlertForwardingConfig,
        incoming: AlertForwardingConfig,
    ): AlertForwardingConfig {
        val incomingHasTelegram = incoming.telegram.botToken.isNotBlank() && incoming.telegram.chatId.isNotBlank()
        val incomingHasBark = incoming.bark.deviceKey.isNotBlank()
        val incomingHasWebhook = incoming.webhook.url.isNotBlank()
        val incomingHasAnyChannel = incomingHasTelegram || incomingHasBark || incomingHasWebhook

        val mergedTelegram = if (incomingHasTelegram) incoming.telegram else current.telegram
        val mergedBark = if (incomingHasBark) incoming.bark else current.bark
        val mergedWebhook = if (incomingHasWebhook) {
            incoming.webhook.copy(
                customHeaders = current.webhook.customHeaders + incoming.webhook.customHeaders,
            )
        } else {
            current.webhook
        }
        val mergedEvents = if (incomingHasAnyChannel || incoming.enabled) {
            current.enabledEvents + incoming.enabledEvents
        } else {
            current.enabledEvents
        }
        return AlertForwardingConfig(
            enabled = current.enabled || incoming.enabled,
            enabledEvents = mergedEvents,
            telegram = mergedTelegram,
            bark = mergedBark,
            webhook = mergedWebhook,
        )
    }

    private fun isValidHttpUrlForBackup(rawUrl: String): Boolean {
        if (rawUrl.any { it.isWhitespace() || it.isISOControl() }) return false
        val uri = runCatching { java.net.URI(rawUrl) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase()
        return (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
    }

    private fun parseAndPrepareBundle(
        rawJson: String,
        fallbackNowMillis: Long,
    ): Result<PreparedBackupPlan> {
        val trimmed = rawJson.removePrefix("\uFEFF").trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("备份文件内容为空"))
        }
        if (BackupCryptoV2.isEncryptedEnvelope(trimmed)) {
            return Result.failure(
                EncryptedBackupException(
                    kind = EncryptedBackupErrorKind.INVALID_FORMAT,
                    message = "检测到加密完整备份（v2），请使用「加密完整备份」入口并输入口令导入",
                ),
            )
        }

        val bundle = try {
            backupJson.decodeFromString<NodePulseBackupBundle>(trimmed)
        } catch (e: SerializationException) {
            return Result.failure(
                IllegalArgumentException("备份文件格式无效或已损坏：${e.message ?: "无法解析 JSON"}", e),
            )
        } catch (e: IllegalArgumentException) {
            return Result.failure(
                IllegalArgumentException("备份文件格式无效或已损坏：${e.message ?: "无法解析 JSON"}", e),
            )
        }

        if (bundle.schemaVersion < 1 || bundle.schemaVersion > NodePulseBackupBundle.CURRENT_SCHEMA_VERSION) {
            return Result.failure(
                IllegalArgumentException(
                    "不支持的备份版本 v${bundle.schemaVersion}（当前仅支持 v1～v${NodePulseBackupBundle.CURRENT_SCHEMA_VERSION}）",
                ),
            )
        }

        return validateAndNormalizeCoreBundle(
            bundle = bundle,
            fallbackNowMillis = fallbackNowMillis,
        )
    }

    private fun validateAndNormalizeCoreBundle(
        bundle: NodePulseBackupBundle,
        fallbackNowMillis: Long,
    ): Result<PreparedBackupPlan> {
        if (bundle.exportedAtEpochMillis < 0L) {
            return Result.failure(IllegalArgumentException("备份文件包含无效的导出时间戳"))
        }

        // 1. Validate & normalize Settings
        if (!bundle.settings.fontScale.isFinite() || !bundle.settings.homeCardScale.isFinite()) {
            return Result.failure(IllegalArgumentException("备份文件包含无效的字体或卡片缩放比例"))
        }
        val normalizedSettings = bundle.settings.copy(
            fontScale = bundle.settings.fontScale.coerceIn(
                SettingsRepositoryImpl.MIN_FONT_SCALE,
                SettingsRepositoryImpl.MAX_FONT_SCALE,
            ),
            homeCardScale = bundle.settings.homeCardScale.coerceIn(
                SettingsRepositoryImpl.MIN_HOME_CARD_SCALE,
                SettingsRepositoryImpl.MAX_HOME_CARD_SCALE,
            ),
            pinnedCategorySlugs = bundle.settings.pinnedCategorySlugs
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toCollection(LinkedHashSet()),
            homepageCategoryOrder = bundle.settings.homepageCategoryOrder
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct(),
            nodeImageApiKey = bundle.settings.nodeImageApiKey.trim(),
            seekMailApiKey = bundle.settings.seekMailApiKey.trim(),
            ignoredUpdateTag = bundle.settings.ignoredUpdateTag.trim(),
            awayDigestThresholdMinutes = bundle.settings.awayDigestThresholdMinutes.coerceIn(
                AppSettings.MIN_AWAY_DIGEST_THRESHOLD_MINUTES,
                AppSettings.MAX_AWAY_DIGEST_THRESHOLD_MINUTES,
            ),
            recentSearchQueries = bundle.settings.recentSearchQueries
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinctBy { it.lowercase() }
                .take(SettingsRepositoryImpl.MAX_RECENT_SEARCHES),
        )

        // 2. Validate & normalize Radar (polling settings, keyword rules with canonical key, tracked topics)
        val normalizedPolling = bundle.radar.pollingSettings.toDomain()
        val parsedRadarRules = ArrayList<KeywordWatchRule>(bundle.radar.keywordRules.size)
        for (ruleDto in bundle.radar.keywordRules) {
            val mode = RadarRuleCanonicalizer.parseMatchModeStrict(ruleDto.matchMode)
                .getOrElse { return Result.failure(it) }
            parsedRadarRules.add(
                KeywordWatchRule(
                    id = ruleDto.id,
                    keyword = ruleDto.keyword,
                    excludeWords = ruleDto.excludeWords,
                    categorySlug = ruleDto.categorySlug,
                    matchMode = mode,
                    isEnabled = ruleDto.isEnabled,
                    createdAtEpochMillis = ruleDto.createdAtEpochMillis,
                ),
            )
        }
        val normalizedRadarRules = RadarRuleCanonicalizer.deduplicateForRestore(
            rules = parsedRadarRules,
            fallbackNowMillis = fallbackNowMillis,
            existingRules = emptyList(),
            strictValidation = true,
        ).getOrElse { error ->
            return Result.failure(
                IllegalArgumentException("备份文件包含无效的雷达监控规则：${error.message.orEmpty()}", error),
            )
        }

        val uniqueTopics = LinkedHashMap<Long, TrackedTopic>()
        for (topicDto in bundle.radar.trackedTopics) {
            if (topicDto.topicId <= 0L) {
                return Result.failure(
                    IllegalArgumentException("备份文件包含无效的追踪主题 ID：${topicDto.topicId}"),
                )
            }
            val domain = topicDto.toDomain()
            val prev = uniqueTopics[domain.topicId]
            if (prev == null || domain.lastUpdatedEpochMillis >= prev.lastUpdatedEpochMillis) {
                uniqueTopics[domain.topicId] = domain
            }
        }

        // 3. Validate & normalize Blocklist (blocked users + content filter rules)
        for (blockedDto in bundle.blocklist.blockedUsers) {
            if (blockedDto.username.trim().isEmpty()) {
                return Result.failure(IllegalArgumentException("备份文件包含空的屏蔽用户名"))
            }
        }
        val normalizedBlockedUsers = normalizeBlockedUserList(
            normalizeBlockedUsers(bundle.blocklist.blockedUsers).map { it.toDomain() },
        )

        val validatedFilterRules = ArrayList<ContentBlockRule>(bundle.blocklist.contentFilter.rules.size)
        for (ruleDto in bundle.blocklist.contentFilter.rules) {
            val cleanPattern = ruleDto.pattern.trim()
            if (cleanPattern.isEmpty()) {
                return Result.failure(IllegalArgumentException("备份文件包含空的内容过滤规则"))
            }
            val resolvedMode = RadarRuleCanonicalizer.parseMatchModeStrict(ruleDto.matchMode)
                .getOrElse { cause ->
                    return Result.failure(
                        IllegalArgumentException("备份文件包含不支持的内容过滤匹配模式：${ruleDto.matchMode}", cause),
                    )
                }
            val validationError = ContentFilterEngine.validateRulePattern(cleanPattern, resolvedMode)
            if (validationError != null) {
                return Result.failure(
                    IllegalArgumentException("备份文件包含无效的内容过滤规则：$validationError"),
                )
            }
            validatedFilterRules.add(
                ContentBlockRule(
                    id = ruleDto.id,
                    pattern = cleanPattern,
                    matchMode = resolvedMode,
                    categorySlug = ruleDto.categorySlug,
                    isEnabled = ruleDto.isEnabled,
                    note = ruleDto.note,
                    createdAtEpochMillis = ruleDto.createdAtEpochMillis,
                ),
            )
        }
        val normalizedContentFilterConfig = ContentFilterEngine.normalizeConfig(
            ContentFilterConfig(
                isEnabled = bundle.blocklist.contentFilter.isEnabled,
                mutedCategorySlugs = bundle.blocklist.contentFilter.mutedCategorySlugs,
                rules = validatedFilterRules,
            ),
        )
        val normalizedContentFilterDto = ContentFilterBackupDto(
            isEnabled = normalizedContentFilterConfig.isEnabled,
            mutedCategorySlugs = normalizedContentFilterConfig.mutedCategorySlugs,
            rules = normalizedContentFilterConfig.rules.map { rule ->
                ContentFilterRuleBackupDto(
                    id = rule.id,
                    pattern = rule.pattern,
                    matchMode = rule.matchMode.name,
                    categorySlug = rule.categorySlug,
                    isEnabled = rule.isEnabled,
                    note = rule.note,
                    createdAtEpochMillis = rule.createdAtEpochMillis,
                )
            },
        )

        // 4. Validate & normalize Bookmarks
        val dedupedBookmarks = LinkedHashMap<Pair<Long, Long>, BookmarkedTopic>()
        for (raw in bundle.bookmarks) {
            if (raw.accountUid < 0L) {
                return Result.failure(
                    IllegalArgumentException("备份文件包含无效的收藏账号 UID：${raw.accountUid}"),
                )
            }
            if (raw.topicId <= 0L) {
                return Result.failure(
                    IllegalArgumentException("备份文件包含无效的收藏主题 ID：${raw.topicId}"),
                )
            }
            val normalized = raw.copy(
                summary = raw.summary.copy(id = raw.topicId, isBookmarked = true),
                savedAtEpochMillis = raw.savedAtEpochMillis.coerceAtLeast(0L),
            )
            val key = normalized.accountUid to normalized.topicId
            val prev = dedupedBookmarks[key]
            if (prev == null) {
                dedupedBookmarks[key] = normalized
            } else {
                val mergedSnapshot = when {
                    normalized.offlineDetailSnapshot != null && prev.offlineDetailSnapshot != null ->
                        if (normalized.savedAtEpochMillis >= prev.savedAtEpochMillis) {
                            normalized.offlineDetailSnapshot
                        } else {
                            prev.offlineDetailSnapshot
                        }
                    else -> normalized.offlineDetailSnapshot ?: prev.offlineDetailSnapshot
                }
                dedupedBookmarks[key] = normalized.copy(
                    offlineDetailSnapshot = mergedSnapshot,
                    savedAtEpochMillis = maxOf(prev.savedAtEpochMillis, normalized.savedAtEpochMillis),
                    isSyncedWithServer = prev.isSyncedWithServer || normalized.isSyncedWithServer,
                )
            }
        }

        // 5. Validate & normalize Drafts
        val dedupedDrafts = LinkedHashMap<Pair<Long, String>, EditorDraft>()
        for (raw in bundle.drafts) {
            if (raw.accountUid < 0L) {
                return Result.failure(
                    IllegalArgumentException("备份文件包含无效的草稿账号 UID：${raw.accountUid}"),
                )
            }
            val cleanKey = raw.draftKey.trim()
            if (cleanKey.isEmpty()) {
                return Result.failure(IllegalArgumentException("备份文件包含空的草稿标识"))
            }
            if (raw.title.isBlank() && raw.markdownContent.isBlank()) {
                continue
            }
            val normalized = raw.copy(
                draftKey = cleanKey,
                categorySlug = raw.categorySlug.trim().ifBlank { "daily" },
                updatedAtMillis = if (raw.updatedAtMillis > 0L) raw.updatedAtMillis else fallbackNowMillis,
            )
            val mapKey = normalized.accountUid to normalized.draftKey
            val prev = dedupedDrafts[mapKey]
            if (prev == null || normalized.updatedAtMillis >= prev.updatedAtMillis) {
                dedupedDrafts[mapKey] = normalized
            }
        }

        return Result.success(
            PreparedBackupPlan(
                schemaVersion = bundle.schemaVersion,
                appVersion = bundle.appVersion.trim().ifBlank { "unknown" },
                exportedAtEpochMillis = bundle.exportedAtEpochMillis,
                settings = normalizedSettings,
                radarPollingSettings = normalizedPolling,
                radarKeywordRules = normalizedRadarRules,
                radarTrackedTopics = uniqueTopics.values.toList(),
                blockedUsers = normalizedBlockedUsers,
                contentFilterDto = normalizedContentFilterDto,
                bookmarks = dedupedBookmarks.values.toList(),
                drafts = dedupedDrafts.values.toList(),
            ),
        )
    }

    private fun normalizeBlockedUsers(raw: List<BlockedUserBackupDto>): List<BlockedUserBackupDto> {
        val deduped = LinkedHashMap<String, BlockedUserBackupDto>()
        for (item in raw) {
            val cleanName = item.username.trim()
            if (cleanName.isEmpty()) continue
            val key = cleanName.lowercase()
            val normalized = item.copy(
                uid = item.uid.coerceAtLeast(0L),
                username = cleanName,
                avatarUrl = item.avatarUrl.trim(),
            )
            val prev = deduped[key]
            if (prev == null) {
                deduped[key] = normalized
            } else {
                deduped[key] = normalized.copy(
                    uid = if (normalized.uid > 0L) normalized.uid else prev.uid,
                    avatarUrl = normalized.avatarUrl.ifBlank { prev.avatarUrl },
                )
            }
        }
        return deduped.values.toList()
    }

    private fun encodeFullBackupBundleJson(
        bundle: NodePulseFullBackupBundle,
        tgCloudBackup: TgCloudBackupDto?,
    ): String {
        if (tgCloudBackup == null) {
            return backupJson.encodeToString(bundle)
        }
        val baseObj = backupJson.encodeToJsonElement(
            NodePulseFullBackupBundle.serializer(),
            bundle,
        ).jsonObject
        val merged = JsonObject(
            baseObj + (TG_CLOUD_MONITOR_JSON_KEY to backupJson.encodeToJsonElement(
                TgCloudBackupDto.serializer(),
                tgCloudBackup.normalized(),
            )),
        )
        return backupJson.encodeToString(JsonObject.serializer(), merged)
    }

    companion object {
        private const val TG_CLOUD_MONITOR_JSON_KEY = "tgCloudMonitor"

        val backupJson: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = true
        }

        fun scheduleStartupRecoveryIfPresent(
            scope: CoroutineScope,
            journalFile: File,
            managerProvider: () -> BackupManager,
        ) {
            scope.launch {
                if (journalFile.isFile) {
                    managerProvider().recoverPendingRestoreIfNeeded()
                }
            }
        }
    }
}
