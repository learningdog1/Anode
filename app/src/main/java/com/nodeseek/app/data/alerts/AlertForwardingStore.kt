package com.nodeseek.app.data.alerts

import android.content.Context
import com.nodeseek.app.data.local.SettingsSecretCipher
import com.nodeseek.app.data.local.SettingsSecretCipherFactory
import com.nodeseek.app.domain.alerts.AlertErrorSanitizer
import com.nodeseek.app.domain.alerts.AlertEventCategory
import com.nodeseek.app.domain.alerts.AlertForwardingChannel
import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.alerts.AlertForwardingDiagnostics
import com.nodeseek.app.domain.alerts.BarkForwardConfig
import com.nodeseek.app.domain.alerts.ChannelDeliveryDiagnostic
import com.nodeseek.app.domain.alerts.TelegramForwardConfig
import com.nodeseek.app.domain.alerts.TelegramNotificationType
import com.nodeseek.app.domain.alerts.WebhookForwardConfig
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
 * Atomic JSON store for external alert forwarding configuration, encrypting all sensitive
 * channel credentials (`botToken`, `deviceKey`, `webhookUrl`, `webhookSecretValue`) via
 * [SettingsSecretCipher] (`AES/GCM/NoPadding`). Never touched by plaintext v1 backups.
 */
class AlertForwardingStore(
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

    private val _configFlow = MutableStateFlow(AlertForwardingConfig())
    val configFlow: StateFlow<AlertForwardingConfig> = _configFlow.asStateFlow()

    private val _diagnosticsFlow = MutableStateFlow(AlertForwardingDiagnostics())
    val diagnosticsFlow: StateFlow<AlertForwardingDiagnostics> = _diagnosticsFlow.asStateFlow()

    @Volatile
    private var loaded: Boolean = false

    suspend fun ensureLoaded(): AlertForwardingConfig {
        if (loaded) return _configFlow.value
        return mutex.withLock {
            if (loaded) return@withLock _configFlow.value
            val (initialConfig, initialDiagnostics) = readFromDisk()
            _configFlow.value = initialConfig
            _diagnosticsFlow.value = initialDiagnostics
            loaded = true
            initialConfig
        }
    }

    suspend fun ensureDiagnosticsLoaded(): AlertForwardingDiagnostics {
        ensureLoaded()
        return _diagnosticsFlow.value
    }

    suspend fun updateConfig(transform: (AlertForwardingConfig) -> AlertForwardingConfig): AlertForwardingConfig {
        return mutex.withLock {
            val currentConfig = if (loaded) {
                _configFlow.value
            } else {
                val (diskConfig, diskDiag) = readFromDisk()
                _configFlow.value = diskConfig
                _diagnosticsFlow.value = diskDiag
                loaded = true
                diskConfig
            }
            val updated = transform(currentConfig)
            val sanitizedDiagnostics = AlertErrorSanitizer.sanitizeDiagnostics(
                diagnostics = _diagnosticsFlow.value,
                config = updated,
            )
            writeToDisk(config = updated, diagnostics = sanitizedDiagnostics)
            _configFlow.value = updated
            _diagnosticsFlow.value = sanitizedDiagnostics
            updated
        }
    }

    suspend fun updateDiagnostics(
        transform: (AlertForwardingDiagnostics) -> AlertForwardingDiagnostics,
    ): AlertForwardingDiagnostics {
        return mutex.withLock {
            val currentConfig = if (loaded) {
                _configFlow.value
            } else {
                val (diskConfig, diskDiag) = readFromDisk()
                _configFlow.value = diskConfig
                _diagnosticsFlow.value = diskDiag
                loaded = true
                diskConfig
            }
            val currentDiagnostics = _diagnosticsFlow.value
            val updated = AlertErrorSanitizer.sanitizeDiagnostics(
                diagnostics = transform(currentDiagnostics),
                config = currentConfig,
            )
            if (updated == currentDiagnostics && storeFile.isFile) {
                return@withLock updated
            }
            writeToDisk(config = currentConfig, diagnostics = updated)
            _diagnosticsFlow.value = updated
            updated
        }
    }

    suspend fun clearDiagnostics(channel: AlertForwardingChannel? = null): AlertForwardingDiagnostics =
        updateDiagnostics { current ->
            if (channel == null) {
                AlertForwardingDiagnostics(
                    telegram = current.telegram.clearedFailure(),
                    bark = current.bark.clearedFailure(),
                    webhook = current.webhook.clearedFailure(),
                )
            } else {
                current.withChannel(channel, current.forChannel(channel).clearedFailure())
            }
        }

    private suspend fun readFromDisk(): Pair<AlertForwardingConfig, AlertForwardingDiagnostics> =
        withContext(ioDispatcher) {
            if (!storeFile.isFile) {
                return@withContext AlertForwardingConfig() to AlertForwardingDiagnostics()
            }
            val raw = runCatching { storeFile.readText(Charsets.UTF_8) }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: return@withContext AlertForwardingConfig() to AlertForwardingDiagnostics()
            val dto = runCatching { json.decodeFromString<PersistedAlertForwardingDto>(raw) }.getOrNull()
                ?: return@withContext AlertForwardingConfig() to AlertForwardingDiagnostics()
            val domainConfig = dto.toDomain(secretCipher)
            val rawDiagnostics = dto.toDiagnostics()
            val sanitizedDiagnostics = AlertErrorSanitizer.sanitizeDiagnostics(
                diagnostics = rawDiagnostics,
                config = domainConfig,
            )
            if (dto.webhookCustomHeaders.isNotEmpty() || sanitizedDiagnostics != rawDiagnostics) {
                // Migrate legacy plaintext custom headers or scrub any unredacted diagnostic entries on disk.
                runCatching { writeToDisk(config = domainConfig, diagnostics = sanitizedDiagnostics) }
            }
            domainConfig to sanitizedDiagnostics
        }

    private suspend fun writeToDisk(
        config: AlertForwardingConfig,
        diagnostics: AlertForwardingDiagnostics = _diagnosticsFlow.value,
    ) = withContext(ioDispatcher) {
        val safeDiagnostics = AlertErrorSanitizer.sanitizeDiagnostics(
            diagnostics = diagnostics,
            config = config,
        )
        val dto = PersistedAlertForwardingDto.fromDomain(
            config = config,
            diagnostics = safeDiagnostics,
            cipher = secretCipher,
        )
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
    private data class PersistedChannelDiagnosticDto(
        val lastSuccessAtEpochMillis: Long = 0L,
        val lastFailureAtEpochMillis: Long = 0L,
        val lastErrorSummary: String? = null,
        val lastEventTitleOrType: String = "",
    ) {
        fun toDomain(): ChannelDeliveryDiagnostic = ChannelDeliveryDiagnostic(
            lastSuccessAtEpochMillis = lastSuccessAtEpochMillis.coerceAtLeast(0L),
            lastFailureAtEpochMillis = lastFailureAtEpochMillis.coerceAtLeast(0L),
            lastErrorSummary = lastErrorSummary?.trim()?.takeIf { it.isNotEmpty() },
            lastEventTitleOrType = lastEventTitleOrType.trim(),
        )

        companion object {
            fun fromDomainOrNull(
                diagnostic: ChannelDeliveryDiagnostic,
                config: AlertForwardingConfig,
            ): PersistedChannelDiagnosticDto? {
                val safe = AlertErrorSanitizer.sanitizeDiagnostic(diagnostic, config = config)
                if (!safe.hasAnyRecord && safe.lastErrorSummary.isNullOrBlank() && safe.lastEventTitleOrType.isBlank()) {
                    return null
                }
                return PersistedChannelDiagnosticDto(
                    lastSuccessAtEpochMillis = safe.lastSuccessAtEpochMillis,
                    lastFailureAtEpochMillis = safe.lastFailureAtEpochMillis,
                    lastErrorSummary = safe.lastErrorSummary,
                    lastEventTitleOrType = safe.lastEventTitleOrType,
                )
            }
        }
    }

    @Serializable
    private data class PersistedAlertForwardingDto(
        val schemaVersion: Int = 2,
        val enabled: Boolean = false,
        val enabledEvents: Set<String>? = null,
        val telegramEnabled: Boolean = false,
        val telegramBotTokenEncrypted: String = "",
        val telegramChatId: String = "",
        val telegramDisableNotification: Boolean = false,
        val telegramApiBaseUrlEncrypted: String = "",
        val telegramMessageThreadId: Long? = null,
        val telegramBotUsername: String = "",
        val telegramChatTitle: String = "",
        val telegramUseCustomNotificationTypes: Boolean = false,
        val telegramSelectedNotificationTypes: Set<String>? = null,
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
        // Legacy plaintext field retained solely for one-way transparent migration on read; always persisted empty.
        val webhookCustomHeaders: Map<String, String> = emptyMap(),
        val webhookCustomHeadersEncrypted: Map<String, String> = emptyMap(),
        val telegramDiagnostic: PersistedChannelDiagnosticDto? = null,
        val barkDiagnostic: PersistedChannelDiagnosticDto? = null,
        val webhookDiagnostic: PersistedChannelDiagnosticDto? = null,
    ) {
        fun toDiagnostics(): AlertForwardingDiagnostics = AlertForwardingDiagnostics(
            telegram = telegramDiagnostic?.toDomain() ?: ChannelDeliveryDiagnostic(),
            bark = barkDiagnostic?.toDomain() ?: ChannelDeliveryDiagnostic(),
            webhook = webhookDiagnostic?.toDomain() ?: ChannelDeliveryDiagnostic(),
        )
        fun toDomain(cipher: SettingsSecretCipher): AlertForwardingConfig {
            val decryptedCustomHeaders = buildMap<String, String> {
                webhookCustomHeaders.forEach { (k, v) ->
                    val cleanKey = k.trim()
                    if (cleanKey.isNotEmpty() && v.isNotEmpty()) {
                        put(cleanKey, v)
                    }
                }
                webhookCustomHeadersEncrypted.forEach { (k, encVal) ->
                    val cleanKey = k.trim()
                    val plain = cipher.decrypt(encVal)
                    if (cleanKey.isNotEmpty() && plain.isNotEmpty()) {
                        put(cleanKey, plain)
                    }
                }
            }
            val parsedEnabledEvents = enabledEvents
                ?.mapNotNull { raw ->
                    runCatching { AlertEventCategory.valueOf(raw.trim().uppercase()) }.getOrNull()
                }
                ?.toSet()
                ?: AlertEventCategory.DEFAULT_ENABLED
            val parsedTelegramTypes = telegramSelectedNotificationTypes
                ?.mapNotNull { raw ->
                    runCatching { TelegramNotificationType.valueOf(raw.trim().uppercase()) }.getOrNull()
                }
                ?.toSet()
                ?: TelegramNotificationType.DEFAULT_ENABLED
            val decryptedTelegramApiBaseUrl = cipher.decrypt(telegramApiBaseUrlEncrypted)
                .trim()
                .trimEnd('/')
                .ifBlank { TelegramForwardConfig.DEFAULT_API_BASE_URL }

            return AlertForwardingConfig(
                enabled = enabled,
                enabledEvents = parsedEnabledEvents,
                telegram = TelegramForwardConfig(
                    enabled = telegramEnabled,
                    botToken = cipher.decrypt(telegramBotTokenEncrypted),
                    chatId = telegramChatId,
                    disableNotification = telegramDisableNotification,
                    apiBaseUrl = decryptedTelegramApiBaseUrl,
                    messageThreadId = telegramMessageThreadId?.takeIf { it > 0L },
                    botUsername = telegramBotUsername.trim().removePrefix("@"),
                    chatTitle = telegramChatTitle.trim(),
                    useCustomNotificationTypes = telegramUseCustomNotificationTypes,
                    selectedNotificationTypes = parsedTelegramTypes,
                ),
                bark = BarkForwardConfig(
                    enabled = barkEnabled,
                    serverUrl = barkServerUrl.ifBlank { BarkForwardConfig.DEFAULT_BARK_SERVER_URL },
                    deviceKey = cipher.decrypt(barkDeviceKeyEncrypted),
                    sound = barkSound,
                    group = barkGroup.ifBlank { "Anode" },
                    isArchive = barkIsArchive,
                ),
                webhook = WebhookForwardConfig(
                    enabled = webhookEnabled,
                    url = cipher.decrypt(webhookUrlEncrypted),
                    secretHeaderName = webhookSecretHeaderName.ifBlank { WebhookForwardConfig.DEFAULT_SECRET_HEADER },
                    secretValue = cipher.decrypt(webhookSecretValueEncrypted),
                    customHeaders = decryptedCustomHeaders,
                ),
            )
        }

        companion object {
            fun fromDomain(
                config: AlertForwardingConfig,
                diagnostics: AlertForwardingDiagnostics = AlertForwardingDiagnostics(),
                cipher: SettingsSecretCipher,
            ): PersistedAlertForwardingDto {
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
                return PersistedAlertForwardingDto(
                    enabled = config.enabled,
                    enabledEvents = config.enabledEvents.map { it.name }.toSet(),
                    telegramEnabled = config.telegram.enabled,
                    telegramBotTokenEncrypted = cipher.encrypt(config.telegram.botToken),
                    telegramChatId = config.telegram.chatId.trim(),
                    telegramDisableNotification = config.telegram.disableNotification,
                    telegramApiBaseUrlEncrypted = encryptedTelegramApiBaseUrl,
                    telegramMessageThreadId = config.telegram.messageThreadId?.takeIf { it > 0L },
                    telegramBotUsername = config.telegram.botUsername.trim().removePrefix("@"),
                    telegramChatTitle = config.telegram.chatTitle.trim(),
                    telegramUseCustomNotificationTypes = config.telegram.useCustomNotificationTypes,
                    telegramSelectedNotificationTypes = config.telegram.selectedNotificationTypes
                        .map { it.name }
                        .toSet(),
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
                    webhookCustomHeaders = emptyMap(),
                    webhookCustomHeadersEncrypted = config.webhook.customHeaders.entries
                        .mapNotNull { (k, v) ->
                            val cleanKey = k.trim()
                            if (cleanKey.isEmpty() || v.isEmpty()) null else cleanKey to cipher.encrypt(v)
                        }
                        .toMap(),
                    telegramDiagnostic = PersistedChannelDiagnosticDto.fromDomainOrNull(
                        diagnostic = diagnostics.telegram,
                        config = config,
                    ),
                    barkDiagnostic = PersistedChannelDiagnosticDto.fromDomainOrNull(
                        diagnostic = diagnostics.bark,
                        config = config,
                    ),
                    webhookDiagnostic = PersistedChannelDiagnosticDto.fromDomainOrNull(
                        diagnostic = diagnostics.webhook,
                        config = config,
                    ),
                )
            }
        }
    }

    companion object {
        const val STORE_FILE_NAME = "alert_forwarding_config.json"

        fun forContext(context: Context): AlertForwardingStore {
            val appContext = context.applicationContext ?: context
            return AlertForwardingStore(
                storeFile = File(appContext.filesDir, STORE_FILE_NAME),
                secretCipher = SettingsSecretCipherFactory.createDefault(appContext),
            )
        }
    }
}
