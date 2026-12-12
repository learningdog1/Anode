package com.nodeseek.app.data.local

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypts sensitive API keys (NodeImage / SeekMail) stored inside `nodepulse_settings` DataStore.
 *
 * Supports seamless read migration from legacy unencrypted values while guaranteeing that an
 * unreadable ciphertext envelope (`v1:aks:...` / `v1:sw:...`) is NEVER returned as a raw API key.
 */
interface SettingsSecretCipher {
    fun encrypt(plainText: String): String
    fun decrypt(storedValue: String): String
    fun isEncryptedEnvelope(storedValue: String): Boolean =
        storedValue.startsWith(PREFIX_AKS) || storedValue.startsWith(PREFIX_SW)

    companion object {
        const val PREFIX_AKS = "v1:aks:"
        const val PREFIX_SW = "v1:sw:"
    }
}

class AndroidKeystoreSettingsCipher(
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
) : SettingsSecretCipher {

    override fun encrypt(plainText: String): String {
        val trimmed = plainText.trim()
        if (trimmed.isEmpty()) return ""
        val secretKey = getOrCreateKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        val encrypted = cipher.doFinal(trimmed.toByteArray(Charsets.UTF_8))
        val encoder = Base64.getEncoder()
        return "${SettingsSecretCipher.PREFIX_AKS}${encoder.encodeToString(iv)}:${encoder.encodeToString(encrypted)}"
    }

    override fun decrypt(storedValue: String): String {
        val trimmed = storedValue.trim()
        if (trimmed.isEmpty()) return ""
        if (!isEncryptedEnvelope(trimmed)) {
            // Legacy plaintext value written before encryption was introduced.
            return trimmed
        }
        if (!trimmed.startsWith(SettingsSecretCipher.PREFIX_AKS)) {
            return ""
        }
        val payload = trimmed.removePrefix(SettingsSecretCipher.PREFIX_AKS)
        val sep = payload.indexOf(':')
        if (sep <= 0 || sep >= payload.lastIndex) return ""
        return runCatching {
            val decoder = Base64.getDecoder()
            val iv = decoder.decode(payload.substring(0, sep))
            val encrypted = decoder.decode(payload.substring(sep + 1))
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(encrypted), Charsets.UTF_8)
        }.getOrDefault("")
    }

    internal fun isAvailable(): Boolean = runCatching {
        getOrCreateKey()
        true
    }.getOrDefault(false)

    @Synchronized
    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(keyAlias, null) as? SecretKey
        if (existing != null) return existing

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    companion object {
        const val DEFAULT_KEY_ALIAS = "anode_settings_api_key_aes_gcm_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
    }
}

class SoftwareSettingsSecretCipher(
    keyBytes: ByteArray,
) : SettingsSecretCipher {

    private val secretKey: SecretKey
    private val secureRandom = SecureRandom()

    init {
        require(keyBytes.size == 16 || keyBytes.size == 24 || keyBytes.size == 32) {
            "AES key must be 128/192/256 bits"
        }
        secretKey = SecretKeySpec(keyBytes.copyOf(), "AES")
    }

    override fun encrypt(plainText: String): String {
        val trimmed = plainText.trim()
        if (trimmed.isEmpty()) return ""
        val iv = ByteArray(IV_LENGTH_BYTES).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        val encrypted = cipher.doFinal(trimmed.toByteArray(Charsets.UTF_8))
        val encoder = Base64.getEncoder()
        return "${SettingsSecretCipher.PREFIX_SW}${encoder.encodeToString(iv)}:${encoder.encodeToString(encrypted)}"
    }

    override fun decrypt(storedValue: String): String {
        val trimmed = storedValue.trim()
        if (trimmed.isEmpty()) return ""
        if (!isEncryptedEnvelope(trimmed)) {
            return trimmed
        }
        if (!trimmed.startsWith(SettingsSecretCipher.PREFIX_SW)) {
            return ""
        }
        val payload = trimmed.removePrefix(SettingsSecretCipher.PREFIX_SW)
        val sep = payload.indexOf(':')
        if (sep <= 0 || sep >= payload.lastIndex) return ""
        return runCatching {
            val decoder = Base64.getDecoder()
            val iv = decoder.decode(payload.substring(0, sep))
            val encrypted = decoder.decode(payload.substring(sep + 1))
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(encrypted), Charsets.UTF_8)
        }.getOrDefault("")
    }

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val IV_LENGTH_BYTES = 12

        private val processTestCipher: SoftwareSettingsSecretCipher by lazy {
            SoftwareSettingsSecretCipher(randomKey())
        }

        fun randomKey(): ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }

        fun defaultJvmCipher(): SoftwareSettingsSecretCipher = processTestCipher

        @Synchronized
        fun loadOrCreateFromFile(keyFile: File): SoftwareSettingsSecretCipher {
            if (keyFile.exists()) {
                if (!keyFile.isFile) {
                    throw IOException("Fallback secret key path is not a regular file: ${keyFile.absolutePath}")
                }
                val rawText = try {
                    keyFile.readText(Charsets.UTF_8).trim()
                } catch (e: IOException) {
                    throw IOException("Failed to read existing fallback secret key file: ${keyFile.absolutePath}", e)
                }
                val decoded = try {
                    Base64.getDecoder().decode(rawText)
                } catch (e: IllegalArgumentException) {
                    throw IOException("Existing fallback secret key file is not valid Base64: ${keyFile.absolutePath}", e)
                }
                if (decoded.size != 32) {
                    throw IOException(
                        "Existing fallback secret key file has invalid length (${decoded.size} bytes): ${keyFile.absolutePath}",
                    )
                }
                return SoftwareSettingsSecretCipher(decoded)
            }

            val fresh = randomKey()
            val parent = keyFile.parentFile
            if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                throw IOException("Failed to create fallback secret key directory: ${parent.absolutePath}")
            }
            val encoded = Base64.getEncoder().encodeToString(fresh).toByteArray(Charsets.UTF_8)
            val tmpFile = File(parent ?: File("."), "${keyFile.name}.tmp")
            try {
                FileOutputStream(tmpFile).use { fos ->
                    fos.write(encoded)
                    fos.fd.sync()
                }
                if (keyFile.exists()) {
                    runCatching { tmpFile.delete() }
                    return loadOrCreateFromFile(keyFile)
                }
                try {
                    Files.move(
                        tmpFile.toPath(),
                        keyFile.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (_: FileAlreadyExistsException) {
                    runCatching { tmpFile.delete() }
                    return loadOrCreateFromFile(keyFile)
                } catch (_: AtomicMoveNotSupportedException) {
                    if (keyFile.exists()) {
                        runCatching { tmpFile.delete() }
                        return loadOrCreateFromFile(keyFile)
                    }
                    try {
                        Files.move(tmpFile.toPath(), keyFile.toPath())
                    } catch (_: FileAlreadyExistsException) {
                        runCatching { tmpFile.delete() }
                        return loadOrCreateFromFile(keyFile)
                    }
                }
            } catch (t: Throwable) {
                runCatching { tmpFile.delete() }
                if (t is IOException) throw t
                throw IOException("Failed to persist fallback secret key file: ${keyFile.absolutePath}", t)
            }
            return SoftwareSettingsSecretCipher(fresh)
        }
    }
}

internal class CompositeSettingsSecretCipher(
    private val keystoreCipher: SettingsSecretCipher?,
    private val softwareCipherResolver: () -> SettingsSecretCipher,
) : SettingsSecretCipher {

    @Volatile
    private var cachedSoftwareCipher: SettingsSecretCipher? = null

    private fun resolveSoftwareCipher(): SettingsSecretCipher {
        cachedSoftwareCipher?.let { return it }
        synchronized(this) {
            cachedSoftwareCipher?.let { return it }
            val loaded = softwareCipherResolver()
            cachedSoftwareCipher = loaded
            return loaded
        }
    }

    override fun encrypt(plainText: String): String {
        val trimmed = plainText.trim()
        if (trimmed.isEmpty()) return ""
        keystoreCipher?.let { aks ->
            val encrypted = runCatching { aks.encrypt(trimmed) }.getOrNull()
            if (!encrypted.isNullOrBlank()) return encrypted
        }
        val sw = try {
            resolveSoftwareCipher()
        } catch (t: Throwable) {
            throw IllegalStateException("No available persistent cipher to encrypt secret: ${t.message}", t)
        }
        return sw.encrypt(trimmed)
    }

    override fun decrypt(storedValue: String): String {
        val trimmed = storedValue.trim()
        if (trimmed.isEmpty()) return ""
        return when {
            trimmed.startsWith(SettingsSecretCipher.PREFIX_AKS) ->
                runCatching { keystoreCipher?.decrypt(trimmed).orEmpty() }.getOrDefault("")
            trimmed.startsWith(SettingsSecretCipher.PREFIX_SW) ->
                runCatching { resolveSoftwareCipher().decrypt(trimmed) }.getOrDefault("")
            else -> trimmed
        }
    }
}

object SettingsSecretCipherFactory {
    internal const val FALLBACK_KEY_FILE_NAME = ".anode_settings_secret_sw.key"

    private val cachedByKeyPath = ConcurrentHashMap<String, SettingsSecretCipher>()
    private val jvmDefaultCipher: SettingsSecretCipher by lazy {
        CompositeSettingsSecretCipher(
            keystoreCipher = AndroidKeystoreSettingsCipher(),
            softwareCipherResolver = { SoftwareSettingsSecretCipher.defaultJvmCipher() },
        )
    }

    fun createDefault(context: Context? = null): SettingsSecretCipher {
        if (context == null) {
            return jvmDefaultCipher
        }
        val appContext = context.applicationContext ?: context
        val baseDir = runCatching { appContext.noBackupFilesDir }.getOrNull()
            ?: runCatching { appContext.filesDir }.getOrNull()
        val keyFile = baseDir?.let { File(it, FALLBACK_KEY_FILE_NAME) }
        if (keyFile == null) {
            return CompositeSettingsSecretCipher(
                keystoreCipher = AndroidKeystoreSettingsCipher(),
                softwareCipherResolver = {
                    throw IOException("Persistent files directory is unavailable for fallback secret key")
                },
            )
        }
        val cacheKey = runCatching { keyFile.canonicalPath }.getOrDefault(keyFile.absolutePath)
        return cachedByKeyPath.computeIfAbsent(cacheKey) {
            createForFallbackKeyFile(keyFile)
        }
    }

    internal fun createForFallbackKeyFile(
        keyFile: File,
        keystoreCipher: SettingsSecretCipher? = AndroidKeystoreSettingsCipher(),
    ): SettingsSecretCipher = CompositeSettingsSecretCipher(
        keystoreCipher = keystoreCipher,
        softwareCipherResolver = { SoftwareSettingsSecretCipher.loadOrCreateFromFile(keyFile) },
    )
}
