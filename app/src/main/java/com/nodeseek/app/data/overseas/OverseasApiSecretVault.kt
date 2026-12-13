package com.nodeseek.app.data.overseas

import okhttp3.CertificatePinner
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Compile-time obfuscated credential & TLS pinning vault for the Overseas Promotions API.
 *
 * All sensitive material (API endpoint, 256-bit master shared secret, pinned X.509 certificate,
 * and SPKI pin) is split across interleaved byte shards with per-index bit rotation and a
 * 32-bit SplitMix/Murmur rolling XOR stream so plaintext strings never appear in source or DEX.
 */
object OverseasApiSecretVault {

    private const val MASK_SALT: UInt = 0x5A3C96E1u

    private const val URL_SEED: UInt = 0x1F73A92Bu
    private val URL_SHARD_A = byteArrayOf(
        29, -113, -70, 108, 15, 41, -113, -23, 73, 65, 12, 78, -27,
    )
    private val URL_SHARD_B = byteArrayOf(
        -91, -6, 93, -48, -113, 83, 114, -10, 3, -46, 54, -116,
    )

    private const val SECRET_SEED: UInt = 0x6D4E8C15u
    private val SECRET_SHARD_A = byteArrayOf(
        75, 107, -110, -94, 119, -18, 79, 103, -110, -84, 96, -52, -3, 65, 3, -15,
    )
    private val SECRET_SHARD_B = byteArrayOf(
        31, -47, -92, 42, 120, -3, 111, -12, -35, 99, 54, -85, -122, 51, -87, -54,
    )

    private const val PIN_SEED: UInt = 0x3B91E47Au
    private val PIN_SHARD_A = byteArrayOf(
        -20, 28, -81, 28, -94, 32, -18, 96, -46, 69, -28, -63, -76, -91, 110, 82,
        122, 84, -46, 53, 23, -123, 110, 3, 78, -80,
    )
    private val PIN_SHARD_B = byteArrayOf(
        114, 83, -64, 99, 72, 52, -43, -62, 1, -48, 31, 54, -94, -101, 82, -115,
        57, -117, 65, -22, 40, -38, 8, 24, -31,
    )

    private const val CERT_HASH_SEED: UInt = 0x7C25D08Eu
    private val CERT_HASH_SHARD_A = byteArrayOf(
        30, -52, -123, 74, -28, 72, 4, 19, -31, 103, -3, 113, 52, 120, 12, -6,
    )
    private val CERT_HASH_SHARD_B = byteArrayOf(
        40, -10, -4, 53, -112, 4, -66, -46, 52, -124, 13, 104, -80, -74, 69, 49,
    )

    private const val CERT_DER_SEED: UInt = 0x4E82B63Du
    private val CERT_DER_SHARD_A = byteArrayOf(
        91, -20, -108, -79, -77, 88, 39, 113, -51, 123, -28, 32, -75, -45, -61, -27,
        -62, -89, -28, -97, -83, -81, -78, -83, -124, -102, -18, 9, -47, 70, -102, -50,
        -14, -12, -91, 60, -122, -56, -14, 9, 105, -53, -38, -29, -64, 26, 10, 113,
        18, -25, -118, 106, 39, -80, -14, 109, -74, 73, 32, -35, 23, 29, 83, 3,
        38, 116, -31, 21, -61, -117, 22, 114, -86, -100, -30, -32, -10, -78, -68, -6,
        -94, -14, 37, 29, -91, -97, -36, 17, -4, -52, 3, 66, 57, 110, -75, 1,
        -62, -28, 40, -73, -91, 88, 19, 73, 2, -84, -106, 30, -16, -95, -53, 102,
        116, 6, 109, 20, 112, -55, 51, 2, 117, 22, 124, -46, 64, 23, -63, 35,
        37, 46, 62, 59, -16, -25, 94, 107, -36, -70, 109, 72, -63, -96, 6, -77,
        98, 119, -57, -113, 13, 62, 55, 69, 121, 123, -8, -123, -111, 94, 9, -17,
        -1, 100, 102, -67, 75, 81, -28, -121, 9, -31, -85, 48, 21, -104, -91, 69,
        45, 91, 107, -101, -114, -84, -51, -7, 20, 85, -107, -91, -48, -94, 21, 18,
        125, 5, 98, 95, 30, 24, -79, 107, -63, 14, -85, 58, 29, 10, -80, 17,
        1, 106, 74, 2, -101, -105, 97, -40, 89, -123, -28, -51, -28, 1, 108, -67,
        -72, 30, 25, -48, 0, -30, 123, 38, 5, 119, -115, 39, 110, -83, 118, -55,
        -53, -37, -76, 124, -71, -110, -10, 25, -3, 68, 41, 40, -53, -97, 96, -5,
        -17, 114, 64, 49, 67, -60, 95, -94, -49, -51, 0, 74, 68, 12, 86, 57,
        -36, -120, 24, 8, 58, 98, 26, -85, 57, 30, -117, -96, -100, -127, 44, 67,
        6, 44, 55, -42, -20, 114, -50, -97, 41, -29, -121, -7, -68, -119, -114, -100,
        114, -121, -42, 56, 16, 48, 63, -89, 41, -101, -52, -75, 80, 62, -19, 88,
        113, 18, 118, 82, 10, 119, 93, 57, -112, -27, -108, 38, -57, 79, -8, -15,
        -109, 47, -80, -82, -27, -78, 94, 118, -86, -45, -70, 119, -111, 107, 21, 88,
        107, 48, -20, -6, -71, -10, 43, 122, 51, 43, 24, 124, 66, -117, -92, -124,
        37, -48, 61, 64, 117, 70, -67, 8, -38, 80, 106, 46, -18, -41, -4, -126,
        -103, -81, -62, 47, -123, 50, 74, -49, -124, 6, -6, -94, -6, -122, 50, 58,
        96, -45, -31, -111, -2, 3, -100, 126, -80, -9, 124, 27, -54, -65, 29, -70,
        14, -41, 12, 77, -40, -58, 46, 116, -28, 3, 40, -126,
    )
    private val CERT_DER_SHARD_B = byteArrayOf(
        -27, -22, 85, -34, -116, 117, 111, 83, -57, -59, -41, -58, 98, 1, 67, -110,
        34, -53, 45, 107, 93, 118, -30, -120, 127, -127, 38, -16, -12, -79, 101, -69,
        -20, -115, 37, 19, -106, -59, 84, 41, -10, 98, -28, -108, 121, 56, 5, -10,
        -63, 84, 49, 25, -44, -1, 66, 59, -64, 113, -106, 42, -57, -3, 115, 1,
        -55, 112, -75, 68, -74, -56, 34, 56, -70, 47, 16, -88, 20, 50, -57, 104,
        -47, -30, -26, 84, -35, -98, -119, 68, -44, -95, 87, -21, -74, 61, -111, 65,
        112, -121, -124, 41, 38, -60, -72, -90, -103, 30, 10, -95, 119, -25, -31, 35,
        -80, 33, 121, -67, 97, 93, 58, -35, 0, -97, 91, -115, 99, -64, -39, 27,
        -14, -18, -117, -30, -55, -46, 19, 99, 6, 52, -121, -91, -57, -81, 4, 106,
        -50, 79, 9, -70, -60, -92, 90, 28, 80, -19, 4, 52, -124, 101, -16, -101,
        66, 111, -83, 96, -73, -65, 61, 92, 79, 83, -32, 37, 64, -122, 91, 31,
        106, 10, 84, -95, 70, -74, 55, 110, -100, -126, 39, -61, -91, -61, -112, 25,
        24, -33, 38, 61, 111, -27, -43, 16, 96, -21, 118, -26, 76, 59, -66, 114,
        -17, -9, -32, -31, 117, 117, 114, 108, 67, 94, -64, 38, -115, -20, 23, 19,
        -24, 2, 75, -38, 72, 9, -126, -17, 66, 30, 82, 75, 53, -100, 124, -68,
        43, -69, 83, -77, 22, 44, 4, -120, -8, -12, 59, -17, 81, 3, 77, -109,
        -6, 15, -42, 72, 94, 61, 117, -112, -29, -73, 68, 114, -116, -82, -95, -56,
        -32, 8, -77, -78, -47, -68, 119, 11, 41, 43, 43, 0, -52, -35, -44, 61,
        -98, 96, 62, -22, -34, -13, 65, 71, -48, 3, 2, 9, 28, 48, 50, -99,
        112, -104, -97, 103, -38, -6, -64, -126, 45, -66, 110, 16, 5, -42, -82, 21,
        -120, -114, -5, -85, -106, 19, -125, -89, -113, 6, 41, -109, 66, -23, 121, 96,
        -11, 94, 106, 10, -102, -91, 10, -74, -74, -24, 98, -116, 104, -42, 82, -78,
        -125, -16, 102, -39, -14, 91, 109, 53, -35, -41, -63, -41, 33, 72, 67, -27,
        -53, 17, -2, 36, -19, 20, -85, -73, -33, -21, -102, -69, -112, -51, 120, 55,
        74, -24, -21, -115, 47, -46, -2, 48, -7, -126, -36, -113, -47, -22, 48, 58,
        -68, -81, -40, 83, 11, 85, -20, 125, 119, 57, -5, -115, 15, 52, 34, -8,
        -38, -120, -18, 58, 23, 28, -101, 89, 95, 24, 100,
    )

    fun resolveBaseUrl(): String =
        decodeShards(URL_SHARD_A, URL_SHARD_B, URL_SEED).toString(Charsets.UTF_8)

    fun resolveMasterSecret(): ByteArray =
        decodeShards(SECRET_SHARD_A, SECRET_SHARD_B, SECRET_SEED)

    fun resolveSpkiPin(): String =
        decodeShards(PIN_SHARD_A, PIN_SHARD_B, PIN_SEED).toString(Charsets.UTF_8)

    fun resolveExpectedCertSha256(): ByteArray =
        decodeShards(CERT_HASH_SHARD_A, CERT_HASH_SHARD_B, CERT_HASH_SEED)

    fun resolvePinnedCertificate(): X509Certificate {
        val derBytes = decodeShards(CERT_DER_SHARD_A, CERT_DER_SHARD_B, CERT_DER_SEED)
        val factory = CertificateFactory.getInstance("X.509")
        val cert = ByteArrayInputStream(derBytes).use { stream ->
            factory.generateCertificate(stream) as X509Certificate
        }
        val actualHash = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        if (!MessageDigest.isEqual(actualHash, resolveExpectedCertSha256())) {
            throw SecurityException("Pinned overseas server certificate integrity check failed")
        }
        return cert
    }

    /**
     * Shared singleton [OkHttpClient] reusing connection pool, dispatcher, and TLS sessions
     * across repository instances.
     */
    val sharedPinnedHttpClient: OkHttpClient by lazy { buildPinnedHttpClient() }

    /**
     * Computes the OkHttp `sha256/<base64>` SPKI pin for any X.509 certificate so backup leaf or
     * intermediate rotation certificates passed into [buildPinnedHttpClient] automatically participate
     * in both TrustManager validation and OkHttp [CertificatePinner] enforcement.
     */
    fun computeSpkiPin(cert: X509Certificate): String {
        val spkiSha256 = MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded)
        return "sha256/" + Base64.getEncoder().encodeToString(spkiSha256)
    }

    /**
     * Builds an [OkHttpClient] exclusively trusting the pinned X.509 v3 server certificate
     * (self-signed IP leaf cert `O=NodeSeek-Intel-API`, valid 2026-12-13 through 2036-12-10)
     * plus optional [backupCertificates] / [backupSpkiPins] / [backupLeafSha256Fingerprints] for
     * zero-downtime certificate rotation, with redirects disabled so signed headers can never leak
     * cross-origin.
     */
    fun buildPinnedHttpClient(
        connectTimeoutSec: Long = 10L,
        readTimeoutSec: Long = 15L,
        callTimeoutSec: Long = 20L,
        backupSpkiPins: List<String> = emptyList(),
        backupLeafSha256Fingerprints: List<ByteArray> = emptyList(),
        backupCertificates: List<X509Certificate> = emptyList(),
    ): OkHttpClient {
        val pinnedCert = resolvePinnedCertificate()
        val expectedLeafSha256 = resolveExpectedCertSha256()
        val trustedCerts = buildList {
            add(pinnedCert)
            addAll(backupCertificates)
        }
        val acceptedFingerprints = buildList {
            add(expectedLeafSha256)
            backupLeafSha256Fingerprints.forEach { if (it.size == 32) add(it.copyOf()) }
            backupCertificates.forEach { cert ->
                add(MessageDigest.getInstance("SHA-256").digest(cert.encoded))
            }
        }

        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            trustedCerts.forEachIndexed { index, cert ->
                setCertificateEntry("overseas_intel_server_$index", cert)
            }
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore)
        }
        val delegateTrustManager = tmf.trustManagers
            .filterIsInstance<X509TrustManager>()
            .firstOrNull()
            ?: throw IllegalStateException("No X509TrustManager initialized for pinned cert")

        val strictPinnedTrustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                delegateTrustManager.checkClientTrusted(chain, authType)
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) {
                    throw CertificateException("Empty server certificate chain")
                }
                delegateTrustManager.checkServerTrusted(chain, authType)
                val leafSha256 = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded)
                val matched = acceptedFingerprints.any { expected ->
                    MessageDigest.isEqual(leafSha256, expected)
                }
                if (!matched) {
                    throw CertificateException("Server certificate SHA-256 fingerprint mismatch")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = trustedCerts.toTypedArray()
        }

        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(strictPinnedTrustManager), SecureRandom())
        }

        val targetHost = resolveBaseUrl().toHttpUrl().host
        val pinnerBuilder = CertificatePinner.Builder()
            .add(targetHost, resolveSpkiPin())
        val derivedBackupSpkiPins = backupCertificates.map(::computeSpkiPin)
        (backupSpkiPins + derivedBackupSpkiPins)
            .map { it.trim() }
            .filter { it.startsWith("sha256/") || it.startsWith("sha1/") }
            .distinct()
            .forEach { backupPin -> pinnerBuilder.add(targetHost, backupPin) }
        val pinner = pinnerBuilder.build()

        return OkHttpClient.Builder()
            .sslSocketFactory(sslContext.socketFactory, strictPinnedTrustManager)
            .certificatePinner(pinner)
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectionPool(ConnectionPool(5, 5L, TimeUnit.MINUTES))
            .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .callTimeout(callTimeoutSec, TimeUnit.SECONDS)
            // Disabled here so OverseasIntelApiClient retries with a fresh HMAC nonce & backoff+jitter.
            .retryOnConnectionFailure(false)
            .build()
    }

    internal fun decodeShards(
        evenShard: ByteArray,
        oddShard: ByteArray,
        seed32: UInt,
    ): ByteArray {
        val total = evenShard.size + oddShard.size
        val out = ByteArray(total)
        for (i in 0 until total) {
            val raw = if ((i and 1) == 0) evenShard[i ushr 1] else oddShard[i ushr 1]
            val enc = raw.toInt() and 0xFF
            val shift = (i % 5) + 1
            val unmasked = enc xor maskByte(seed32, i)
            out[i] = rotr8(unmasked, shift).toByte()
        }
        return out
    }

    private fun maskByte(seed32: UInt, index: Int): Int {
        var x = (seed32 xor MASK_SALT) + ((index.toUInt() + 1u) * 0x9E3779B9u)
        x = (x xor (x shr 16)) * 0x85EBCA6Bu
        x = (x xor (x shr 13)) * 0xC2B2AE35u
        x = x xor (x shr 16)
        return (x and 0xFFu).toInt()
    }

    private fun rotr8(value: Int, shift: Int): Int {
        val v = value and 0xFF
        return ((v ushr shift) or (v shl (8 - shift))) and 0xFF
    }
}
