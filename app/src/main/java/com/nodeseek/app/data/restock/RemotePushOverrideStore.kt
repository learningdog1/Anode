package com.nodeseek.app.data.restock

import android.content.Context
import com.nodeseek.app.data.local.SettingsSecretCipher
import com.nodeseek.app.data.local.SettingsSecretCipherFactory
import com.nodeseek.app.domain.alerts.AlertEventCategory
import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.alerts.BarkForwardConfig
import com.nodeseek.app.domain.alerts.TelegramForwardConfig
import com.nodeseek.app.domain.alerts.WebhookForwardConfig
import com.nodeseek.app.domain.backup.AlertForwardingBackupDto
import com.nodeseek.app.domain.backup.toBackupDto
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

/**
 * Atomic Keystore-encrypted JSON store (`filesDir/restock_remote_push_override.json`) for
 * isolated VPS cloud-hosted restock push credentials (Telegram Bot / Bark / Webhook).
 *
 * Isolates push secrets uploaded to a hosted VPS from the user's primary notification channels
 * and encrypts every sensitive credential (`botToken`, non-default `apiBaseUrl`, `deviceKey`,
 * `webhookUrl`, `webhookSecretValue`, and all `webhookCustomHeaders` values) with
 * [SettingsSecretCipher] (`AES/GCM/NoPadding`). Never exported in plaintext v1 backups.
 */
class RemotePushOverrideStore(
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

    private val _configFlow = MutableStateFlow(defaultEmptyConfig())
    val configFlow: StateFlow<AlertForwardingConfig> = _configFlow.asStateFlow()

    @Volatile
    private var loaded: Boolean = false

    suspend fun ensureLoaded(): AlertForwardingConfig {
        if (loaded) return _configFlow.value
        return mutex.withLock {
            if (loaded) return@withLock _configFlow.value
            val initial = readFromDisk()
            _configFlow.value = initial
            loaded = true
            initial
        }
    }

    suspend fun updateConfig(
        transform: (AlertForwardingConfig) -> AlertForwardingConfig,
    ): AlertForwardingConfig = mutex.withLock {
        val current = if (loaded) {
            _configFlow.value
        } else {
            readFromDisk().also { loaded = true }
        }
        val updated = normalizeConfig(transform(current))
        writeToDisk(updated)
        _configFlow.value = updated
        updated
    }

    suspend fun replaceConfig(config: AlertForwardingConfig): AlertForwardingConfig =
        updateConfig { config }

    suspend fun clear(): AlertForwardingConfig = mutex.withLock {
        val empty = defaultEmptyConfig()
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
        _configFlow.value = empty
        empty
    }

    /**
     * Exports plaintext override credentials STRICTLY for passphrase-encrypted full backup v2.
     * Returns `null` when no override channel or credential has been configured.
     */
    suspend fun exportForBackup(): AlertForwardingBackupDto? {
        val config = ensureLoaded()
        return if (hasAnyPersistedOverrideData(config)) {
            config.toBackupDto()
        } else {
            null
        }
    }

    /**
     * Restores isolated cloud push override credentials from an encrypted full backup v2 payload,
     * re-encrypting all secrets using this device's [SettingsSecretCipher].
     */
    suspend fun restoreFromBackup(
        backup: AlertForwardingBackupDto?,
        replaceExisting: Boolean,
    ): AlertForwardingConfig {
        if (backup == null) {
            return if (replaceExisting) {
                clear()
            } else {
                ensureLoaded()
            }
        }
        val incoming = normalizeConfig(backup.toDomain())
        return updateConfig { current ->
            if (replaceExisting) {
                incoming
            } else {
                mergeOverrideConfig(current = current, incoming = incoming)
            }
        }
    }

    private suspend fun readFromDisk(): AlertForwardingConfig = withContext(ioDispatcher) {
        if (!storeFile.isFile) return@withContext defaultEmptyConfig()
        val raw = runCatching { storeFile.readText(Charsets.UTF_8) }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: return@withContext defaultEmptyConfig()
        val dto = runCatching { json.decodeFromString<PersistedRemotePushOverrideDto>(raw) }.getOrNull()
            ?: return@withContext defaultEmptyConfig()
        normalizeConfig(dto.toDomain(secretCipher))
    }

    private suspend fun writeToDisk(config: AlertForwardingConfig) = withContext(ioDispatcher) {
        val dto = PersistedRemotePushOverrideDto.fromDomain(config, secretCipher)
        val encoded = json.encodeToString(dto).toByteArray(Charsets.UTF_8)
        storeFile.parentFile?.mkdirs()
        val tmpFile = File(storeFile.parentFile, "${storeFile.name}.tmp")
        FileOutputStream(tmpFile).use { fos ->
            fos.write(encoded)
            fos.fd.sync()
        }
        if (!tmpFile.renameTo(storeFile)) {
            FileOutputStream(storeFile).use { fos ->
                fos.write(encoded)
                fos.fd.sync()
            }
            tmpFile.delete()
        }
    }

    @Serializable
    private data class PersistedRemotePushOverrideDto(
        val schemaVersion: Int = 1,
        val enabled: Boolean = false,
        val telegramEnabled: Boolean = false,
        val telegramBotTokenEncrypted: String = "",
        val telegramChatId: String = "",
        val telegramMessageThreadId: Long? = null,
        val telegramApiBaseUrlEncrypted: String = "",
        val telegramDisableNotification: Boolean = false,
        val barkEnabled: Boolean = false,
        val barkServerUrl: String = BarkForwardConfig.DEFAULT_BARK_SERVER_URL,
        val barkDeviceKeyEncrypted: String = "",
        val barkSound: String = "",
        val barkGroup: String = "Anode",
        val barkIsArchive: Boolean = true,
        val webhookEnabled: Boolean = false,
        val webhookUrlEncrypted: String = "",
        val webhookSecretHeaderName: String = WebhookForwardConfig.DEFAULT_SECRET_HEADER,
        val webhookSecretValueEncrypted: String = "",
        val webhookCustomHeadersEncrypted: Map<String, String> = emptyMap(),
    ) {
        fun toDomain(cipher: SettingsSecretCipher): AlertForwardingConfig {
            val decryptedCustomHeaders = buildMap<String, String> {
                webhookCustomHeadersEncrypted.forEach { (key, encValue) ->
                    val cleanKey = key.trim()
                    val plainValue = cipher.decrypt(encValue)
                    if (cleanKey.isNotEmpty() && plainValue.isNotEmpty()) {
                        put(cleanKey, plainValue)
                    }
                }
            }
            val decryptedTelegramApiBaseUrl = cipher.decrypt(telegramApiBaseUrlEncrypted)
                .trim()
                .trimEnd('/')
                .ifBlank { TelegramForwardConfig.DEFAULT_API_BASE_URL }

            return AlertForwardingConfig(
                enabled = enabled,
                enabledEvents = setOf(AlertEventCategory.RESTOCK_AVAILABLE),
                telegram = TelegramForwardConfig(
                    enabled = telegramEnabled,
                    botToken = cipher.decrypt(telegramBotTokenEncrypted),
                    chatId = telegramChatId.trim(),
                    disableNotification = telegramDisableNotification,
                    apiBaseUrl = decryptedTelegramApiBaseUrl,
                    messageThreadId = telegramMessageThreadId?.takeIf { it > 0L },
                ),
                bark = BarkForwardConfig(
                    enabled = barkEnabled,
                    serverUrl = barkServerUrl.trim().ifBlank { BarkForwardConfig.DEFAULT_BARK_SERVER_URL },
                    deviceKey = cipher.decrypt(barkDeviceKeyEncrypted),
                    sound = barkSound.trim(),
                    group = barkGroup.trim().ifBlank { "Anode" },
                    isArchive = barkIsArchive,
                ),
                webhook = WebhookForwardConfig(
                    enabled = webhookEnabled,
                    url = cipher.decrypt(webhookUrlEncrypted),
                    secretHeaderName = webhookSecretHeaderName.trim()
                        .ifBlank { WebhookForwardConfig.DEFAULT_SECRET_HEADER },
                    secretValue = cipher.decrypt(webhookSecretValueEncrypted),
                    customHeaders = decryptedCustomHeaders,
                ),
            )
        }

        companion object {
            fun fromDomain(
                config: AlertForwardingConfig,
                cipher: SettingsSecretCipher,
            ): PersistedRemotePushOverrideDto {
                val normalizedTelegramApiBaseUrl = config.telegram.apiBaseUrl
                    .trim()
                    .trimEnd('/')
                    .ifBlank { TelegramForwardConfig.DEFAULT_API_BASE_URL }
                val encryptedTelegramApiBaseUrl =
                    if (normalizedTelegramApiBaseUrl == TelegramForwardConfig.DEFAULT_API_BASE_URL) {
                        ""
                    } else {
                        cipher.encrypt(normalizedTelegramApiBaseUrl)
                    }
                return PersistedRemotePushOverrideDto(
                    enabled = config.enabled,
                    telegramEnabled = config.telegram.enabled,
                    telegramBotTokenEncrypted = cipher.encrypt(config.telegram.botToken),
                    telegramChatId = config.telegram.chatId.trim(),
                    telegramMessageThreadId = config.telegram.messageThreadId?.takeIf { it > 0L },
                    telegramApiBaseUrlEncrypted = encryptedTelegramApiBaseUrl,
                    telegramDisableNotification = config.telegram.disableNotification,
                    barkEnabled = config.bark.enabled,
                    barkServerUrl = config.bark.serverUrl.trim().ifBlank { BarkForwardConfig.DEFAULT_BARK_SERVER_URL },
                    barkDeviceKeyEncrypted = cipher.encrypt(config.bark.deviceKey),
                    barkSound = config.bark.sound.trim(),
                    barkGroup = config.bark.group.trim().ifBlank { "Anode" },
                    barkIsArchive = config.bark.isArchive,
                    webhookEnabled = config.webhook.enabled,
                    webhookUrlEncrypted = cipher.encrypt(config.webhook.url),
                    webhookSecretHeaderName = config.webhook.secretHeaderName.trim()
                        .ifBlank { WebhookForwardConfig.DEFAULT_SECRET_HEADER },
                    webhookSecretValueEncrypted = cipher.encrypt(config.webhook.secretValue),
                    webhookCustomHeadersEncrypted = config.webhook.customHeaders.entries
                        .mapNotNull { (key, value) ->
                            val cleanKey = key.trim()
                            if (cleanKey.isEmpty() || value.isEmpty()) {
                                null
                            } else {
                                cleanKey to cipher.encrypt(value)
                            }
                        }
                        .toMap(),
                )
            }
        }
    }

    companion object {
        const val STORE_FILE_NAME = "restock_remote_push_override.json"

        fun forContext(context: Context): RemotePushOverrideStore {
            val appContext = context.applicationContext ?: context
            return RemotePushOverrideStore(
                storeFile = File(appContext.filesDir, STORE_FILE_NAME),
                secretCipher = SettingsSecretCipherFactory.createDefault(appContext),
            )
        }

        fun defaultEmptyConfig(): AlertForwardingConfig = AlertForwardingConfig(
            enabled = false,
            enabledEvents = setOf(AlertEventCategory.RESTOCK_AVAILABLE),
        )

        fun normalizeConfig(config: AlertForwardingConfig): AlertForwardingConfig {
            val normalizedTelegramApiBaseUrl = config.telegram.apiBaseUrl
                .trim()
                .trimEnd('/')
                .ifBlank { TelegramForwardConfig.DEFAULT_API_BASE_URL }
            return config.copy(
                enabledEvents = setOf(AlertEventCategory.RESTOCK_AVAILABLE),
                telegram = config.telegram.copy(
                    botToken = config.telegram.botToken.trim(),
                    chatId = config.telegram.chatId.trim(),
                    apiBaseUrl = normalizedTelegramApiBaseUrl,
                    messageThreadId = config.telegram.messageThreadId?.takeIf { it > 0L },
                ),
                bark = config.bark.copy(
                    serverUrl = config.bark.serverUrl.trim().ifBlank { BarkForwardConfig.DEFAULT_BARK_SERVER_URL },
                    deviceKey = config.bark.deviceKey.trim(),
                    sound = config.bark.sound.trim(),
                    group = config.bark.group.trim().ifBlank { "Anode" },
                ),
                webhook = config.webhook.copy(
                    url = config.webhook.url.trim(),
                    secretHeaderName = config.webhook.secretHeaderName.trim()
                        .ifBlank { WebhookForwardConfig.DEFAULT_SECRET_HEADER },
                    secretValue = config.webhook.secretValue.trim(),
                    customHeaders = config.webhook.customHeaders.entries
                        .mapNotNull { (k, v) ->
                            val cleanKey = k.trim()
                            if (cleanKey.isEmpty() || v.isEmpty()) null else cleanKey to v
                        }
                        .toMap(),
                ),
            )
        }

        fun hasAnyPersistedOverrideData(config: AlertForwardingConfig): Boolean {
            return config.enabled ||
                config.telegram.enabled ||
                config.telegram.botToken.isNotBlank() ||
                config.telegram.chatId.isNotBlank() ||
                config.bark.enabled ||
                config.bark.deviceKey.isNotBlank() ||
                config.webhook.enabled ||
                config.webhook.url.isNotBlank() ||
                config.webhook.secretValue.isNotBlank() ||
                config.webhook.customHeaders.isNotEmpty()
        }

        fun mergeOverrideConfig(
            current: AlertForwardingConfig,
            incoming: AlertForwardingConfig,
        ): AlertForwardingConfig {
            val incomingHasTelegram = incoming.telegram.botToken.isNotBlank() && incoming.telegram.chatId.isNotBlank()
            val incomingHasBark = incoming.bark.deviceKey.isNotBlank()
            val incomingHasWebhook = incoming.webhook.url.isNotBlank()

            val mergedTelegram = if (incomingHasTelegram) incoming.telegram else current.telegram
            val mergedBark = if (incomingHasBark) incoming.bark else current.bark
            val mergedWebhook = if (incomingHasWebhook) {
                incoming.webhook.copy(
                    customHeaders = current.webhook.customHeaders + incoming.webhook.customHeaders,
                )
            } else {
                current.webhook
            }
            return normalizeConfig(
                AlertForwardingConfig(
                    enabled = current.enabled || incoming.enabled,
                    enabledEvents = setOf(AlertEventCategory.RESTOCK_AVAILABLE),
                    telegram = mergedTelegram,
                    bark = mergedBark,
                    webhook = mergedWebhook,
                ),
            )
        }
    }
}
