package com.nodeseek.app.data.tgcloud

import android.content.Context
import com.nodeseek.app.data.local.SettingsSecretCipher
import com.nodeseek.app.data.local.SettingsSecretCipherFactory
import com.nodeseek.app.domain.tgcloud.TgCloudHealthState
import com.nodeseek.app.domain.tgcloud.TgCloudHostSettings
import com.nodeseek.app.domain.tgcloud.TgCloudModuleId
import com.nodeseek.app.domain.tgcloud.TgCloudModuleRuntimeSnapshot
import com.nodeseek.app.domain.tgcloud.TgCloudModuleStatus
import com.nodeseek.app.domain.tgcloud.TgCloudPollingTier
import com.nodeseek.app.domain.tgcloud.TgCloudSecrets
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Combined persisted state managed atomically by [TgCloudSettingsStore].
 */
data class TgCloudPersistedState(
    val settings: TgCloudHostSettings = TgCloudHostSettings(),
    val secrets: TgCloudSecrets = TgCloudSecrets(),
    val moduleSnapshots: Map<TgCloudModuleId, TgCloudModuleRuntimeSnapshot> = emptyMap(),
)

/**
 * Portable backup representation of Telegram Cloud Monitor configuration and encrypted secrets.
 *
 * Strictly included ONLY inside passphrase-encrypted `.anodebackup` (v2) bundles and NEVER
 * exported inside plaintext v1 JSON backups.
 */
@Serializable
data class TgCloudBackupDto(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val settings: TgCloudHostSettings = TgCloudHostSettings(),
    val secrets: TgCloudSecrets = TgCloudSecrets(),
) {
    fun normalized(): TgCloudBackupDto {
        val cleanSettings = settings.normalized().let { normalized ->
            if (normalized.healthState == TgCloudHealthState.DEPLOYING) {
                normalized.copy(
                    healthState = if (normalized.enabled && !normalized.hostedServerId.isNullOrBlank()) {
                        TgCloudHealthState.OFFLINE_FALLBACK
                    } else {
                        TgCloudHealthState.UNCONFIGURED
                    },
                )
            } else {
                normalized
            }
        }
        return copy(
            schemaVersion = CURRENT_SCHEMA_VERSION,
            settings = cleanSettings,
            secrets = secrets.normalized(),
        )
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION: Int = 1
    }
}

/**
 * Atomic Keystore-encrypted JSON store (`filesDir/tg_cloud_monitor_settings.json`) persisting
 * [TgCloudHostSettings], [TgCloudSecrets] (`manualCookieHeader`, `manualUserAgent`,
 * `outboundProxyUrl`), and per-module runtime circuit-breaker snapshots.
 *
 * Every secret field is encrypted at rest using [SettingsSecretCipher] (`AES/GCM/NoPadding`)
 * and never serialized in plaintext to disk or v1 plaintext backups.
 */
class TgCloudSettingsStore(
    private val storeFile: File,
    private val secretCipher: SettingsSecretCipher,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutex = Mutex()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    private val rollbackFile: File
        get() = File(storeFile.parentFile ?: File("."), "${storeFile.name}.rollback")

    private val _stateFlow = MutableStateFlow(TgCloudPersistedState())
    val stateFlow: StateFlow<TgCloudPersistedState> = _stateFlow.asStateFlow()

    private val _settingsFlow = MutableStateFlow(TgCloudHostSettings())
    val settingsFlow: StateFlow<TgCloudHostSettings> = _settingsFlow.asStateFlow()

    private val _secretsFlow = MutableStateFlow(TgCloudSecrets())
    val secretsFlow: StateFlow<TgCloudSecrets> = _secretsFlow.asStateFlow()

    private val _moduleSnapshotsFlow =
        MutableStateFlow<Map<TgCloudModuleId, TgCloudModuleRuntimeSnapshot>>(emptyMap())
    val moduleSnapshotsFlow: StateFlow<Map<TgCloudModuleId, TgCloudModuleRuntimeSnapshot>> =
        _moduleSnapshotsFlow.asStateFlow()

    @Volatile
    private var loaded: Boolean = false

    suspend fun ensureLoaded(): TgCloudPersistedState {
        if (loaded) return _stateFlow.value
        return mutex.withLock {
            ensureLoadedLocked()
        }
    }

    suspend fun updateSettings(
        transform: (TgCloudHostSettings) -> TgCloudHostSettings,
    ): TgCloudHostSettings = mutex.withLock {
        val current = ensureLoadedLocked()
        val updatedSettings = transform(current.settings).normalized()
        val updatedState = current.copy(settings = updatedSettings)
        persistStateLocked(updatedState)
        updatedSettings
    }

    suspend fun updateSecrets(
        transform: (TgCloudSecrets) -> TgCloudSecrets,
    ): TgCloudSecrets = mutex.withLock {
        val current = ensureLoadedLocked()
        val updatedSecrets = transform(current.secrets).normalized()
        val updatedState = current.copy(secrets = updatedSecrets)
        persistStateLocked(updatedState)
        updatedSecrets
    }

    suspend fun updateModuleSnapshots(
        snapshots: Map<TgCloudModuleId, TgCloudModuleRuntimeSnapshot>,
    ): Map<TgCloudModuleId, TgCloudModuleRuntimeSnapshot> = mutex.withLock {
        val current = ensureLoadedLocked()
        val updatedState = current.copy(moduleSnapshots = snapshots)
        persistStateLocked(updatedState)
        snapshots
    }

    suspend fun updateState(
        transform: (TgCloudPersistedState) -> TgCloudPersistedState,
    ): TgCloudPersistedState = mutex.withLock {
        val current = ensureLoadedLocked()
        val candidate = transform(current)
        val normalized = TgCloudPersistedState(
            settings = candidate.settings.normalized(),
            secrets = candidate.secrets.normalized(),
            moduleSnapshots = candidate.moduleSnapshots,
        )
        persistStateLocked(normalized)
        normalized
    }

    suspend fun clear(): TgCloudPersistedState = mutex.withLock {
        val empty = TgCloudPersistedState()
        withContext(ioDispatcher) {
            if (storeFile.exists()) {
                storeFile.delete()
            }
            val tmpFile = File(storeFile.parentFile, "${storeFile.name}.tmp")
            if (tmpFile.exists()) {
                tmpFile.delete()
            }
        }
        loaded = true
        publishStateLocked(empty)
        empty
    }

    /**
     * Exports settings and plaintext secrets STRICTLY for passphrase-encrypted full backup v2.
     * Returns `null` when nothing meaningful has been configured.
     */
    suspend fun exportForBackup(): TgCloudBackupDto? {
        val current = ensureLoaded()
        return if (hasAnyPersistedData(current.settings, current.secrets)) {
            TgCloudBackupDto(
                schemaVersion = TgCloudBackupDto.CURRENT_SCHEMA_VERSION,
                settings = current.settings.normalized(),
                secrets = current.secrets.normalized(),
            )
        } else {
            null
        }
    }

    /**
     * Restores settings and secrets from an encrypted full backup v2 payload, re-encrypting all
     * secrets using this device's [SettingsSecretCipher].
     */
    suspend fun restoreFromBackup(
        backup: TgCloudBackupDto?,
        replaceExisting: Boolean,
    ): TgCloudPersistedState {
        if (backup == null) {
            return if (replaceExisting) {
                clear()
            } else {
                ensureLoaded()
            }
        }
        val normalizedIncoming = backup.normalized()
        return updateState { current ->
            if (replaceExisting) {
                TgCloudPersistedState(
                    settings = normalizedIncoming.settings,
                    secrets = normalizedIncoming.secrets,
                    moduleSnapshots = emptyMap(),
                )
            } else {
                mergeBackupState(current = current, incoming = normalizedIncoming)
            }
        }
    }

    /**
     * Persists an encrypted sidecar rollback snapshot before a v2 full-backup restore mutates
     * this store so process death mid-restore rolls back cleanly on startup recovery.
     */
    suspend fun writeRollbackSnapshot(snapshot: TgCloudBackupDto?) = mutex.withLock {
        val entry = RollbackSidecarDto(
            present = snapshot != null,
            snapshot = snapshot?.normalized(),
        )
        val plainJson = json.encodeToString(entry)
        val encryptedEnvelope = secretCipher.encrypt(plainJson)
        require(encryptedEnvelope.isNotBlank() && secretCipher.isEncryptedEnvelope(encryptedEnvelope)) {
            "无法加密 Telegram 云托管恢复事务快照"
        }
        withContext(ioDispatcher) {
            writeBytesAtomically(rollbackFile, encryptedEnvelope.toByteArray(Charsets.UTF_8))
        }
    }

    /**
     * Recovers any uncommitted encrypted rollback sidecar left behind by an interrupted restore.
     * Returns `true` if a sidecar existed and was rolled back cleanly.
     */
    suspend fun recoverRollbackSnapshotIfPresent(): Boolean {
        val sidecar = withContext(ioDispatcher) {
            if (!rollbackFile.isFile) return@withContext null
            val raw = runCatching { rollbackFile.readText(Charsets.UTF_8).trim() }.getOrNull()
                ?.takeIf { it.isNotEmpty() }
                ?: run {
                    runCatching { Files.deleteIfExists(rollbackFile.toPath()) }
                    return@withContext null
                }
            val decrypted = if (secretCipher.isEncryptedEnvelope(raw)) {
                secretCipher.decrypt(raw).trim()
            } else {
                ""
            }
            if (decrypted.isEmpty()) {
                runCatching { Files.deleteIfExists(rollbackFile.toPath()) }
                return@withContext null
            }
            runCatching { json.decodeFromString<RollbackSidecarDto>(decrypted) }.getOrElse {
                runCatching { Files.deleteIfExists(rollbackFile.toPath()) }
                null
            }
        } ?: return false

        restoreFromBackup(
            backup = if (sidecar.present) sidecar.snapshot else null,
            replaceExisting = true,
        )
        clearRollbackSnapshot()
        return true
    }

    suspend fun clearRollbackSnapshot() {
        withContext(ioDispatcher) {
            runCatching { Files.deleteIfExists(rollbackFile.toPath()) }
            runCatching { Files.deleteIfExists(File(rollbackFile.parentFile, "${rollbackFile.name}.tmp").toPath()) }
        }
    }

    private suspend fun ensureLoadedLocked(): TgCloudPersistedState {
        if (loaded) return _stateFlow.value
        val diskState = readFromDisk()
        loaded = true
        publishStateLocked(diskState)
        return diskState
    }

    private suspend fun persistStateLocked(state: TgCloudPersistedState) {
        writeToDisk(state)
        loaded = true
        publishStateLocked(state)
    }

    private fun publishStateLocked(state: TgCloudPersistedState) {
        _stateFlow.value = state
        _settingsFlow.value = state.settings
        _secretsFlow.value = state.secrets
        _moduleSnapshotsFlow.value = state.moduleSnapshots
    }

    private suspend fun readFromDisk(): TgCloudPersistedState = withContext(ioDispatcher) {
        if (!storeFile.isFile) return@withContext TgCloudPersistedState()
        val raw = runCatching { storeFile.readText(Charsets.UTF_8) }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: return@withContext TgCloudPersistedState()
        val dto = runCatching { json.decodeFromString<PersistedTgCloudStoreDto>(raw) }.getOrNull()
            ?: return@withContext TgCloudPersistedState()
        dto.toDomain(secretCipher)
    }

    private suspend fun writeToDisk(state: TgCloudPersistedState) = withContext(ioDispatcher) {
        val dto = PersistedTgCloudStoreDto.fromDomain(state, secretCipher)
        val encoded = json.encodeToString(dto).toByteArray(Charsets.UTF_8)
        writeBytesAtomically(storeFile, encoded)
    }

    private fun writeBytesAtomically(targetFile: File, encoded: ByteArray) {
        targetFile.parentFile?.mkdirs()
        val tmpFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
        FileOutputStream(tmpFile).use { fos ->
            fos.write(encoded)
            fos.flush()
            runCatching { fos.fd.sync() }
        }
        try {
            Files.move(
                tmpFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            if (!tmpFile.renameTo(targetFile)) {
                FileOutputStream(targetFile).use { fos ->
                    fos.write(encoded)
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
                tmpFile.delete()
            }
        }
    }

    @Serializable
    private data class RollbackSidecarDto(
        val present: Boolean = false,
        val snapshot: TgCloudBackupDto? = null,
    )

    @Serializable
    private data class PersistedModuleSnapshotDto(
        val moduleId: String,
        val status: String = TgCloudModuleStatus.DISABLED.name,
        val lastCheckedEpochMillis: Long = 0L,
        val lastHitEpochMillis: Long = 0L,
        val totalHitsCount: Long = 0L,
        val consecutiveErrors: Int = 0,
        val lastErrorMessage: String? = null,
        val totalChecksCount: Long = 0L,
    ) {
        fun toDomain(): TgCloudModuleRuntimeSnapshot? {
            val resolvedId = TgCloudModuleId.fromWireName(moduleId) ?: return null
            return TgCloudModuleRuntimeSnapshot(
                moduleId = resolvedId,
                status = TgCloudModuleStatus.fromWireName(status),
                lastCheckedEpochMillis = lastCheckedEpochMillis.coerceAtLeast(0L),
                lastHitEpochMillis = lastHitEpochMillis.coerceAtLeast(0L),
                totalHitsCount = totalHitsCount.coerceAtLeast(0L),
                consecutiveErrors = consecutiveErrors.coerceAtLeast(0),
                lastErrorMessage = lastErrorMessage?.trim()?.takeIf { it.isNotEmpty() },
                totalChecksCount = totalChecksCount.coerceAtLeast(0L),
            )
        }

        companion object {
            fun fromDomain(snapshot: TgCloudModuleRuntimeSnapshot): PersistedModuleSnapshotDto =
                PersistedModuleSnapshotDto(
                    moduleId = snapshot.moduleId.name,
                    status = snapshot.status.name,
                    lastCheckedEpochMillis = snapshot.lastCheckedEpochMillis,
                    lastHitEpochMillis = snapshot.lastHitEpochMillis,
                    totalHitsCount = snapshot.totalHitsCount,
                    consecutiveErrors = snapshot.consecutiveErrors,
                    lastErrorMessage = snapshot.lastErrorMessage,
                    totalChecksCount = snapshot.totalChecksCount,
                )
        }
    }

    @Serializable
    private data class PersistedTgCloudStoreDto(
        val schemaVersion: Int = 1,
        val enabled: Boolean = false,
        val hostedServerId: String? = null,
        val hostedServerAlias: String = "",
        val pollingTier: String = TgCloudPollingTier.STANDARD.name,
        val boundAccountUid: Long? = null,
        val boundAccountUsername: String = "",
        val useManualCookieOverride: Boolean = false,
        val seekMailCloudOtpEnabled: Boolean = false,
        val interactiveStatusCommandEnabled: Boolean = true,
        val healthState: String = TgCloudHealthState.UNCONFIGURED.name,
        val keepAliveModeLabel: String = "",
        val lastSyncedEpochMillis: Long = 0L,
        val lastHeartbeatEpochMillis: Long = 0L,
        val lastPulledEventEpochMillis: Long = 0L,
        val lastErrorSummary: String? = null,
        val statusCommandConflictDisabled: Boolean = false,
        val credentialUploadConsented: Boolean = false,
        val manualCookieHeaderEncrypted: String = "",
        val manualUserAgentEncrypted: String = "",
        val outboundProxyUrlEncrypted: String = "",
        val moduleSnapshots: List<PersistedModuleSnapshotDto> = emptyList(),
    ) {
        fun toDomain(cipher: SettingsSecretCipher): TgCloudPersistedState {
            val resolvedHealth = runCatching {
                TgCloudHealthState.valueOf(healthState.trim().uppercase())
            }.getOrDefault(TgCloudHealthState.UNCONFIGURED)
            val resolvedSettings = TgCloudHostSettings(
                enabled = enabled,
                hostedServerId = hostedServerId,
                hostedServerAlias = hostedServerAlias,
                pollingTier = TgCloudPollingTier.fromWireName(pollingTier),
                boundAccountUid = boundAccountUid?.takeIf { it > 0L },
                boundAccountUsername = boundAccountUsername,
                useManualCookieOverride = useManualCookieOverride,
                seekMailCloudOtpEnabled = seekMailCloudOtpEnabled,
                interactiveStatusCommandEnabled = interactiveStatusCommandEnabled,
                healthState = resolvedHealth,
                keepAliveModeLabel = keepAliveModeLabel,
                lastSyncedEpochMillis = lastSyncedEpochMillis,
                lastHeartbeatEpochMillis = lastHeartbeatEpochMillis,
                lastPulledEventEpochMillis = lastPulledEventEpochMillis,
                lastErrorSummary = lastErrorSummary,
                statusCommandConflictDisabled = statusCommandConflictDisabled,
                credentialUploadConsented = credentialUploadConsented,
            ).normalized()
            val resolvedSecrets = TgCloudSecrets(
                manualCookieHeader = cipher.decrypt(manualCookieHeaderEncrypted),
                manualUserAgent = cipher.decrypt(manualUserAgentEncrypted),
                outboundProxyUrl = cipher.decrypt(outboundProxyUrlEncrypted),
            ).normalized()
            val resolvedSnapshots = moduleSnapshots
                .mapNotNull { it.toDomain() }
                .associateBy { it.moduleId }
            return TgCloudPersistedState(
                settings = resolvedSettings,
                secrets = resolvedSecrets,
                moduleSnapshots = resolvedSnapshots,
            )
        }

        companion object {
            fun fromDomain(
                state: TgCloudPersistedState,
                cipher: SettingsSecretCipher,
            ): PersistedTgCloudStoreDto {
                val s = state.settings.normalized()
                val sec = state.secrets.normalized()
                return PersistedTgCloudStoreDto(
                    schemaVersion = 1,
                    enabled = s.enabled,
                    hostedServerId = s.hostedServerId,
                    hostedServerAlias = s.hostedServerAlias,
                    pollingTier = s.pollingTier.name,
                    boundAccountUid = s.boundAccountUid?.takeIf { it > 0L },
                    boundAccountUsername = s.boundAccountUsername,
                    useManualCookieOverride = s.useManualCookieOverride,
                    seekMailCloudOtpEnabled = s.seekMailCloudOtpEnabled,
                    interactiveStatusCommandEnabled = s.interactiveStatusCommandEnabled,
                    healthState = s.healthState.name,
                    keepAliveModeLabel = s.keepAliveModeLabel,
                    lastSyncedEpochMillis = s.lastSyncedEpochMillis,
                    lastHeartbeatEpochMillis = s.lastHeartbeatEpochMillis,
                    lastPulledEventEpochMillis = s.lastPulledEventEpochMillis,
                    lastErrorSummary = s.lastErrorSummary,
                    statusCommandConflictDisabled = s.statusCommandConflictDisabled,
                    credentialUploadConsented = s.credentialUploadConsented,
                    manualCookieHeaderEncrypted = cipher.encrypt(sec.manualCookieHeader),
                    manualUserAgentEncrypted = cipher.encrypt(sec.manualUserAgent),
                    outboundProxyUrlEncrypted = cipher.encrypt(sec.outboundProxyUrl),
                    moduleSnapshots = state.moduleSnapshots.values.map {
                        PersistedModuleSnapshotDto.fromDomain(it)
                    },
                )
            }
        }
    }

    companion object {
        const val STORE_FILE_NAME = "tg_cloud_monitor_settings.json"
        private val SUPPORTED_PROXY_SCHEMES = setOf("http", "https", "socks5", "socks5h")

        fun forContext(context: Context): TgCloudSettingsStore {
            val appContext = context.applicationContext ?: context
            return TgCloudSettingsStore(
                storeFile = File(appContext.filesDir, STORE_FILE_NAME),
                secretCipher = SettingsSecretCipherFactory.createDefault(appContext),
            )
        }

        fun hasAnyPersistedData(
            settings: TgCloudHostSettings,
            secrets: TgCloudSecrets,
        ): Boolean =
            settings.enabled ||
                !settings.hostedServerId.isNullOrBlank() ||
                settings.hostedServerAlias.isNotBlank() ||
                settings.boundAccountUid != null ||
                settings.useManualCookieOverride ||
                settings.seekMailCloudOtpEnabled ||
                !settings.interactiveStatusCommandEnabled ||
                settings.pollingTier != TgCloudPollingTier.STANDARD ||
                secrets.hasManualCookie ||
                secrets.manualUserAgent.isNotBlank() ||
                secrets.hasOutboundProxy

        fun isValidOutboundProxyUrl(rawUrl: String): Boolean {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return true
            if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return false
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase() ?: return false
            return scheme in SUPPORTED_PROXY_SCHEMES && !uri.host.isNullOrBlank()
        }

        fun mergeBackupState(
            current: TgCloudPersistedState,
            incoming: TgCloudBackupDto,
        ): TgCloudPersistedState {
            val curSettings = current.settings.normalized()
            val incSettings = incoming.settings.normalized()
            val curSecrets = current.secrets.normalized()
            val incSecrets = incoming.secrets.normalized()

            val preferIncomingHost = incSettings.enabled || !incSettings.hostedServerId.isNullOrBlank()
            val mergedSettings = if (preferIncomingHost) {
                incSettings.copy(
                    boundAccountUid = incSettings.boundAccountUid ?: curSettings.boundAccountUid,
                    boundAccountUsername = incSettings.boundAccountUsername.ifBlank { curSettings.boundAccountUsername },
                )
            } else {
                curSettings.copy(
                    pollingTier = if (incSettings.pollingTier != TgCloudPollingTier.STANDARD) {
                        incSettings.pollingTier
                    } else {
                        curSettings.pollingTier
                    },
                    useManualCookieOverride = curSettings.useManualCookieOverride || incSettings.useManualCookieOverride,
                    seekMailCloudOtpEnabled = curSettings.seekMailCloudOtpEnabled || incSettings.seekMailCloudOtpEnabled,
                    interactiveStatusCommandEnabled = curSettings.interactiveStatusCommandEnabled &&
                        incSettings.interactiveStatusCommandEnabled,
                )
            }
            val mergedSecrets = TgCloudSecrets(
                manualCookieHeader = incSecrets.manualCookieHeader.ifBlank { curSecrets.manualCookieHeader },
                manualUserAgent = incSecrets.manualUserAgent.ifBlank { curSecrets.manualUserAgent },
                outboundProxyUrl = incSecrets.outboundProxyUrl.ifBlank { curSecrets.outboundProxyUrl },
            ).normalized()

            return TgCloudPersistedState(
                settings = mergedSettings.normalized(),
                secrets = mergedSecrets,
                moduleSnapshots = if (preferIncomingHost) emptyMap() else current.moduleSnapshots,
            )
        }
    }
}
