@file:OptIn(coil3.annotation.ExperimentalCoilApi::class)

package com.nodeseek.app.data.network

import coil3.Extras
import coil3.network.CacheStrategy
import coil3.network.NetworkClient
import coil3.network.NetworkHeaders
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.request.Options
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * URL classification and cache-bucket normalization for NodeSeek user avatars.
 *
 * NodeSeek serves every user's avatar at a fixed, versionless path (`/avatar/{uid}.png`)
 * and overwrites that file in place on upload. Grouping cache invalidation by UID bucket
 * ensures all URL spellings (`/avatar/101.png`, `https://nodeseek.com/avatar/101.png`,
 * `https://www.nodeseek.com/avatar/101.png`, or alternate extensions) stay synchronized.
 */
object NodeSeekAvatarCachePolicy {

    const val DEFAULT_AVATAR_FRESHNESS_TTL_MILLIS: Long = 10L * 60L * 1000L // 10 minutes
    const val DEFAULT_FOREGROUND_SELF_REVALIDATE_COOLDOWN_MILLIS: Long = 5L * 1000L // 5 seconds
    const val DEFAULT_STALE_FALLBACK_BACKOFF_MILLIS: Long = 60L * 1000L // 60 seconds

    private val AVATAR_PATH_UID_REGEX = Regex(
        """^/avatar/(\d+)(?:\.[a-z0-9]+)?$""",
        RegexOption.IGNORE_CASE,
    )

    fun isNodeSeekAvatarUrl(rawUrl: String?): Boolean {
        val parsed = parseNormalizedAvatarHttpUrl(rawUrl) ?: return false
        return NodeSeekUrlNormalizer.isNodeSeekHost(parsed.host) &&
            parsed.encodedPath.startsWith("/avatar/", ignoreCase = true)
    }

    fun avatarCacheBucketKey(rawUrl: String?): String? {
        val parsed = parseNormalizedAvatarHttpUrl(rawUrl) ?: return null
        if (!NodeSeekUrlNormalizer.isNodeSeekHost(parsed.host)) return null
        val path = parsed.encodedPath
        if (!path.startsWith("/avatar/", ignoreCase = true)) return null
        val uid = AVATAR_PATH_UID_REGEX.matchEntire(path)?.groupValues?.getOrNull(1)?.toLongOrNull()
        return if (uid != null && uid > 0L) {
            bucketKeyForUid(uid)
        } else {
            "path:${path.lowercase(Locale.ROOT)}"
        }
    }

    fun bucketKeyForUid(uid: Long): String = "uid:$uid"

    fun canonicalAvatarUrlForUid(uid: Long): String =
        "${NodeSeekUrlNormalizer.ORIGIN}/avatar/$uid.png"

    private fun parseNormalizedAvatarHttpUrl(rawUrl: String?) = run {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            null
        } else {
            val normalized = when {
                trimmed.startsWith("//") -> "https:$trimmed"
                trimmed.startsWith("/") -> "${NodeSeekUrlNormalizer.ORIGIN}$trimmed"
                trimmed.startsWith("http://", ignoreCase = true) ||
                    trimmed.startsWith("https://", ignoreCase = true) -> trimmed
                trimmed.startsWith("avatar/", ignoreCase = true) -> "${NodeSeekUrlNormalizer.ORIGIN}/$trimmed"
                else -> trimmed
            }
            normalized.toHttpUrlOrNull()
        }
    }
}

/**
 * Snapshot of reactive Compose reload epochs and explicit disk-cache invalidation tokens
 * for NodeSeek avatars.
 */
data class AvatarCacheState(
    val globalEpoch: Long = 0L,
    val globalInvalidationToken: String? = null,
    val bucketEpochs: Map<String, Long> = emptyMap(),
    val bucketInvalidationTokens: Map<String, String> = emptyMap(),
) {
    fun epochForBucket(bucketKey: String): Long =
        globalEpoch + (bucketEpochs[bucketKey] ?: 0L)

    fun requiredTokenForBucket(bucketKey: String): String? =
        bucketInvalidationTokens[bucketKey] ?: globalInvalidationToken
}

/**
 * Coordinates reactive Compose reload epochs, explicit per-UID/global avatar invalidations,
 * foreground revalidation throttling, and transient failure backoff across the app.
 */
class AvatarCacheCoordinator(
    private val clockMillis: () -> Long = System::currentTimeMillis,
    val avatarFreshnessTtlMillis: Long = NodeSeekAvatarCachePolicy.DEFAULT_AVATAR_FRESHNESS_TTL_MILLIS,
    val foregroundSelfRevalidateCooldownMillis: Long =
        NodeSeekAvatarCachePolicy.DEFAULT_FOREGROUND_SELF_REVALIDATE_COOLDOWN_MILLIS,
    val staleFallbackBackoffMillis: Long = NodeSeekAvatarCachePolicy.DEFAULT_STALE_FALLBACK_BACKOFF_MILLIS,
    private val bucketKeyResolver: (String) -> String? = NodeSeekAvatarCachePolicy::avatarCacheBucketKey,
) {
    private val processBootId: String = UUID.randomUUID().toString().take(8)
    private val tokenSeq = AtomicLong(0L)
    private val lifecycleLock = Any()

    private var hasEnteredBackground: Boolean = false
    private var lastGlobalStaleRefreshAtMillis: Long = clockMillis()
    private val lastExplicitInvalidationAtByBucket = HashMap<String, Long>()
    private val backoffUntilByBucket = HashMap<String, Long>()

    private val _state = MutableStateFlow(AvatarCacheState())
    val state: StateFlow<AvatarCacheState> = _state.asStateFlow()

    fun nowMillis(): Long = clockMillis()

    fun resolveBucketKey(url: String?): String? =
        url?.takeIf { it.isNotBlank() }?.let(bucketKeyResolver)

    fun currentEpochForBucket(bucketKey: String): Long =
        _state.value.epochForBucket(bucketKey)

    fun epochFlowForBucket(bucketKey: String): Flow<Long> =
        _state.map { it.epochForBucket(bucketKey) }.distinctUntilChanged()

    fun requiredTokenForBucket(bucketKey: String): String? =
        _state.value.requiredTokenForBucket(bucketKey)

    /**
     * Marks a specific member's avatar for immediate conditional revalidation and bumps its
     * Compose reload epoch so mounted `PulseAvatar`s refresh in place without flicker.
     */
    fun invalidateAvatarForUid(uid: Long) {
        if (uid <= 0L) return
        invalidateAvatarBucket(NodeSeekAvatarCachePolicy.bucketKeyForUid(uid))
    }

    /**
     * Marks multiple members' avatars for immediate conditional revalidation in a single
     * state emission.
     */
    fun invalidateAvatarsForUids(uids: Collection<Long>) {
        val validBuckets = uids.asSequence()
            .filter { it > 0L }
            .map(NodeSeekAvatarCachePolicy::bucketKeyForUid)
            .distinct()
            .toList()
        if (validBuckets.isEmpty()) return
        val now = clockMillis()
        val token = nextToken()
        synchronized(lifecycleLock) {
            for (bucket in validBuckets) {
                lastExplicitInvalidationAtByBucket[bucket] = now
                backoffUntilByBucket.remove(bucket)
            }
            trimAuxiliaryMapsLocked()
        }
        _state.update { current ->
            val nextEpochs = LinkedHashMap(current.bucketEpochs)
            val nextTokens = LinkedHashMap(current.bucketInvalidationTokens)
            for (bucket in validBuckets) {
                nextEpochs[bucket] = (nextEpochs[bucket] ?: 0L) + 1L
                nextTokens[bucket] = token
            }
            pruneBucketMaps(current, nextEpochs, nextTokens)
        }
    }

    fun invalidateAvatarForUrl(url: String?) {
        val bucket = resolveBucketKey(url) ?: return
        invalidateAvatarBucket(bucket)
    }

    private fun invalidateAvatarBucket(bucketKey: String) {
        val now = clockMillis()
        val token = nextToken()
        synchronized(lifecycleLock) {
            lastExplicitInvalidationAtByBucket[bucketKey] = now
            backoffUntilByBucket.remove(bucketKey)
            trimAuxiliaryMapsLocked()
        }
        _state.update { current ->
            val nextEpochs = LinkedHashMap(current.bucketEpochs)
            val nextTokens = LinkedHashMap(current.bucketInvalidationTokens)
            nextEpochs[bucketKey] = (nextEpochs[bucketKey] ?: 0L) + 1L
            nextTokens[bucketKey] = token
            pruneBucketMaps(current, nextEpochs, nextTokens)
        }
    }

    /**
     * Forces all mounted NodeSeek avatars to reload and revalidate (used after manual
     * "Clear Image Cache").
     */
    fun invalidateAllAvatars() {
        val now = clockMillis()
        val token = nextToken()
        synchronized(lifecycleLock) {
            lastGlobalStaleRefreshAtMillis = now
            lastExplicitInvalidationAtByBucket.clear()
            backoffUntilByBucket.clear()
        }
        _state.update { current ->
            AvatarCacheState(
                globalEpoch = current.globalEpoch + 1L,
                globalInvalidationToken = token,
                bucketEpochs = emptyMap(),
                bucketInvalidationTokens = emptyMap(),
            )
        }
    }

    /**
     * Bumps the Compose reload epoch without forcing revalidation of fresh disk-cache entries.
     * Mounted avatars whose disk TTL has elapsed will revalidate via `304`/`200`; fresh avatars
     * will hit Coil's disk cache with zero network traffic.
     */
    fun refreshStaleAvatars() {
        synchronized(lifecycleLock) {
            lastGlobalStaleRefreshAtMillis = clockMillis()
        }
        _state.update { current ->
            current.copy(globalEpoch = current.globalEpoch + 1L)
        }
    }

    fun onAppEnteredBackground() {
        synchronized(lifecycleLock) {
            hasEnteredBackground = true
        }
    }

    /**
     * Called on cold launch and when returning to foreground from another app (for example,
     * after changing avatar in a mobile/desktop web browser).
     */
    fun onAppEnteredForeground(activeUid: Long?) {
        val now = clockMillis()
        var shouldInvalidateSelf = false
        var shouldRefreshStaleAll = false

        synchronized(lifecycleLock) {
            val returnedFromBackground = hasEnteredBackground
            hasEnteredBackground = false

            if (activeUid != null && activeUid > 0L) {
                val selfBucket = NodeSeekAvatarCachePolicy.bucketKeyForUid(activeUid)
                val lastSelfInvalidation = lastExplicitInvalidationAtByBucket[selfBucket]
                val elapsedSinceSelf = if (lastSelfInvalidation == null) {
                    Long.MAX_VALUE
                } else {
                    now - lastSelfInvalidation
                }
                if (lastSelfInvalidation == null ||
                    (returnedFromBackground && (elapsedSinceSelf < 0L || elapsedSinceSelf >= foregroundSelfRevalidateCooldownMillis))
                ) {
                    shouldInvalidateSelf = true
                }
            }

            if (returnedFromBackground) {
                val elapsedSinceGlobal = now - lastGlobalStaleRefreshAtMillis
                if (elapsedSinceGlobal < 0L || elapsedSinceGlobal >= avatarFreshnessTtlMillis) {
                    shouldRefreshStaleAll = true
                    lastGlobalStaleRefreshAtMillis = now
                }
            }
        }

        if (shouldRefreshStaleAll) {
            refreshStaleAvatars()
        }
        if (shouldInvalidateSelf && activeUid != null && activeUid > 0L) {
            invalidateAvatarForUid(activeUid)
        }
    }

    internal fun isInStaleFallbackBackoff(bucketKey: String, now: Long = clockMillis()): Boolean {
        synchronized(lifecycleLock) {
            val until = backoffUntilByBucket[bucketKey] ?: return false
            if (now < until) return true
            backoffUntilByBucket.remove(bucketKey)
            return false
        }
    }

    internal fun recordStaleFallbackBackoff(bucketKey: String, now: Long = clockMillis()) {
        if (staleFallbackBackoffMillis <= 0L) return
        synchronized(lifecycleLock) {
            backoffUntilByBucket[bucketKey] = now + staleFallbackBackoffMillis
            trimAuxiliaryMapsLocked()
        }
    }

    internal fun clearBackoff(bucketKey: String) {
        synchronized(lifecycleLock) {
            backoffUntilByBucket.remove(bucketKey)
        }
    }

    internal fun shouldSendNoCacheForEmptyDiskFetch(url: String): Boolean {
        val bucket = resolveBucketKey(url) ?: return false
        val current = _state.value
        val hasGlobalToken = current.globalInvalidationToken != null
        val hasBucketToken = current.bucketInvalidationTokens.containsKey(bucket)
        if (!hasGlobalToken && !hasBucketToken) return false
        val now = clockMillis()
        synchronized(lifecycleLock) {
            val lastInvalidated = lastExplicitInvalidationAtByBucket[bucket]
                ?: if (hasGlobalToken) lastGlobalStaleRefreshAtMillis else return false
            val elapsed = now - lastInvalidated
            return elapsed in 0L..EMPTY_CACHE_NO_CACHE_WINDOW_MILLIS
        }
    }

    private fun nextToken(): String = "$processBootId:${tokenSeq.incrementAndGet()}"

    private fun pruneBucketMaps(
        previous: AvatarCacheState,
        nextEpochs: LinkedHashMap<String, Long>,
        nextTokens: LinkedHashMap<String, String>,
    ): AvatarCacheState {
        if (nextEpochs.size <= MAX_TRACKED_BUCKETS) {
            return previous.copy(
                bucketEpochs = nextEpochs,
                bucketInvalidationTokens = nextTokens,
            )
        }
        // Evict oldest tracked bucket entries to keep per-URL maps bounded.
        while (nextEpochs.size > MAX_TRACKED_BUCKETS) {
            val oldest = nextEpochs.keys.firstOrNull() ?: break
            nextEpochs.remove(oldest)
            nextTokens.remove(oldest)
        }
        return previous.copy(
            bucketEpochs = nextEpochs,
            bucketInvalidationTokens = nextTokens,
        )
    }

    private fun trimAuxiliaryMapsLocked() {
        if (lastExplicitInvalidationAtByBucket.size > MAX_TRACKED_BUCKETS * 2) {
            val cutoff = clockMillis() - maxOf(avatarFreshnessTtlMillis, foregroundSelfRevalidateCooldownMillis)
            lastExplicitInvalidationAtByBucket.entries.removeAll { (_, ts) -> ts < cutoff }
        }
        if (backoffUntilByBucket.size > MAX_TRACKED_BUCKETS * 2) {
            val now = clockMillis()
            backoffUntilByBucket.entries.removeAll { (_, until) -> until <= now }
        }
    }

    companion object {
        private const val MAX_TRACKED_BUCKETS = 256
        private const val EMPTY_CACHE_NO_CACHE_WINDOW_MILLIS = 60L * 1000L
    }
}

internal val STALE_AVATAR_FALLBACK_EXTRA = Extras.Key(default = false)
internal const val HEADER_INTERNAL_AVATAR_TOKEN = "X-Anode-Avatar-Token"
internal const val HEADER_INTERNAL_STALE_FALLBACK = "X-Anode-Stale-Fallback"

/**
 * Coil 3 [CacheStrategy] that keeps default permanent caching for non-avatar forum images,
 * while giving NodeSeek avatars (`/avatar/{uid}.png`) bounded TTL freshness, explicit invalidation
 * tokens, conditional revalidation (`If-None-Match` / `If-Modified-Since` -> `304`), offline
 * fallback, and non-caching of 404/403/HTML challenge responses.
 */
class NodeSeekAvatarCacheStrategy(
    private val coordinator: AvatarCacheCoordinator,
    private val fallbackStrategy: CacheStrategy = CacheStrategy.DEFAULT,
) : CacheStrategy {

    override suspend fun read(
        cacheResponse: NetworkResponse,
        networkRequest: NetworkRequest,
        options: Options,
    ): CacheStrategy.ReadResult {
        val bucketKey = coordinator.resolveBucketKey(networkRequest.url)
            ?: return fallbackStrategy.read(cacheResponse, networkRequest, options)

        val requestCacheControl = networkRequest.headers["Cache-Control"].orEmpty()
        val isOfflineOrCacheOnly = !options.networkCachePolicy.readEnabled ||
            requestCacheControl.contains("only-if-cached", ignoreCase = true)

        val isCachedImageUsable = isUsableCachedAvatarResponse(cacheResponse)
        if (!isCachedImageUsable) {
            return if (isOfflineOrCacheOnly) {
                CacheStrategy.ReadResult(cacheResponse)
            } else {
                CacheStrategy.ReadResult(networkRequest)
            }
        }

        if (isOfflineOrCacheOnly) {
            return CacheStrategy.ReadResult(cacheResponse)
        }

        val now = coordinator.nowMillis()
        if (coordinator.isInStaleFallbackBackoff(bucketKey, now)) {
            return CacheStrategy.ReadResult(cacheResponse)
        }

        val requiredToken = coordinator.requiredTokenForBucket(bucketKey)
        val cachedToken = cacheResponse.headers[HEADER_INTERNAL_AVATAR_TOKEN]
        val isExplicitlyInvalidated = requiredToken != null && cachedToken != requiredToken

        val cachedAtMillis = maxOf(cacheResponse.responseMillis, cacheResponse.requestMillis)
        val ageMillis = now - cachedAtMillis
        val isTtlExpired = cachedAtMillis <= 0L ||
            ageMillis < 0L ||
            ageMillis >= coordinator.avatarFreshnessTtlMillis

        val requestForcesNoCache = requestCacheControl.contains("no-cache", ignoreCase = true)

        if (!isExplicitlyInvalidated && !isTtlExpired && !requestForcesNoCache) {
            return CacheStrategy.ReadResult(cacheResponse)
        }

        val headersBuilder = networkRequest.headers.newBuilder()
        cacheResponse.headers["ETag"]?.trim()?.takeIf { it.isNotEmpty() }?.let { etag ->
            if (networkRequest.headers["If-None-Match"].isNullOrBlank()) {
                headersBuilder.set("If-None-Match", etag)
            }
        }
        cacheResponse.headers["Last-Modified"]?.trim()?.takeIf { it.isNotEmpty() }?.let { lastModified ->
            if (networkRequest.headers["If-Modified-Since"].isNullOrBlank()) {
                headersBuilder.set("If-Modified-Since", lastModified)
            }
        }
        if ((isExplicitlyInvalidated || requestForcesNoCache) &&
            !requestCacheControl.contains("no-cache", ignoreCase = true)
        ) {
            headersBuilder.set("Cache-Control", "no-cache")
        }

        val extras = networkRequest.extras.newBuilder()
            .set(STALE_AVATAR_FALLBACK_EXTRA, true)
            .build()

        val revalidationRequest = networkRequest.copy(
            headers = headersBuilder.build(),
            extras = extras,
        )
        return CacheStrategy.ReadResult(revalidationRequest)
    }

    override suspend fun write(
        cacheResponse: NetworkResponse?,
        networkRequest: NetworkRequest,
        networkResponse: NetworkResponse,
        options: Options,
    ): CacheStrategy.WriteResult {
        val bucketKey = coordinator.resolveBucketKey(networkRequest.url)
            ?: return fallbackStrategy.write(cacheResponse, networkRequest, networkResponse, options)

        val now = coordinator.nowMillis()
        val isStaleFallback = networkResponse.code == 304 &&
            networkResponse.headers[HEADER_INTERNAL_STALE_FALLBACK] == "1"

        if (isStaleFallback && cacheResponse != null && isUsableCachedAvatarResponse(cacheResponse)) {
            coordinator.recordStaleFallbackBackoff(bucketKey, now)
            return CacheStrategy.WriteResult(
                cacheResponse.copy(
                    body = null,
                    delegate = null,
                ),
            )
        }

        val requiredToken = coordinator.requiredTokenForBucket(bucketKey)

        if (networkResponse.code == 304 && cacheResponse != null && isUsableCachedAvatarResponse(cacheResponse)) {
            coordinator.clearBackoff(bucketKey)
            val mergedHeaders = mergeHeadersForNotModified(
                cached = cacheResponse.headers,
                fresh = networkResponse.headers,
                tokenToStamp = requiredToken,
            )
            val preservedSuccessCode = if (cacheResponse.code in 200..299) cacheResponse.code else 200
            return CacheStrategy.WriteResult(
                networkResponse.copy(
                    code = preservedSuccessCode,
                    requestMillis = now,
                    responseMillis = now,
                    headers = mergedHeaders,
                    body = null,
                    delegate = null,
                ),
            )
        }

        if (isCacheableAvatarSuccessResponse(networkResponse)) {
            coordinator.clearBackoff(bucketKey)
            val headersWithToken = stampInternalToken(networkResponse.headers, requiredToken)
            return CacheStrategy.WriteResult(
                networkResponse.copy(
                    requestMillis = now,
                    responseMillis = now,
                    headers = headersWithToken,
                ),
            )
        }

        // Never cache 404, 403 Cloudflare challenges, 5xx, or HTML interstitials over avatar entries.
        return CacheStrategy.WriteResult.DISABLED
    }

    private fun mergeHeadersForNotModified(
        cached: NetworkHeaders,
        fresh: NetworkHeaders,
        tokenToStamp: String?,
    ): NetworkHeaders {
        val builder = NetworkHeaders.Builder()
        for ((key, values) in cached.asMap()) {
            if (key.equals(HEADER_INTERNAL_STALE_FALLBACK, ignoreCase = true) ||
                key.equals(HEADER_INTERNAL_AVATAR_TOKEN, ignoreCase = true)
            ) {
                continue
            }
            if (fresh.getAll(key).isEmpty()) {
                builder.set(key, values)
            }
        }
        for ((key, values) in fresh.asMap()) {
            if (key.equals(HEADER_INTERNAL_STALE_FALLBACK, ignoreCase = true) ||
                key.equals(HEADER_INTERNAL_AVATAR_TOKEN, ignoreCase = true)
            ) {
                continue
            }
            builder.set(key, values)
        }
        if (tokenToStamp != null) {
            builder.set(HEADER_INTERNAL_AVATAR_TOKEN, tokenToStamp)
        }
        return builder.build()
    }

    private fun stampInternalToken(
        headers: NetworkHeaders,
        tokenToStamp: String?,
    ): NetworkHeaders {
        val builder = NetworkHeaders.Builder()
        for ((key, values) in headers.asMap()) {
            if (key.equals(HEADER_INTERNAL_STALE_FALLBACK, ignoreCase = true) ||
                key.equals(HEADER_INTERNAL_AVATAR_TOKEN, ignoreCase = true)
            ) {
                continue
            }
            builder.set(key, values)
        }
        if (tokenToStamp != null) {
            builder.set(HEADER_INTERNAL_AVATAR_TOKEN, tokenToStamp)
        }
        return builder.build()
    }
}

/**
 * Wraps Coil's [NetworkClient] so conditional NodeSeek avatar revalidation falls back cleanly
 * to the existing disk-cached avatar on transient network errors, Cloudflare 403/HTML challenges,
 * or 5xx responses — while propagating `Cache-Control: no-cache` on fresh empty-cache reloads
 * immediately following an explicit invalidation.
 */
class AvatarRevalidationNetworkClient(
    private val delegate: NetworkClient,
    private val coordinator: AvatarCacheCoordinator,
) : NetworkClient {

    override suspend fun <T> executeRequest(
        request: NetworkRequest,
        block: suspend (response: NetworkResponse) -> T,
    ): T {
        val allowStaleFallback = request.extras[STALE_AVATAR_FALLBACK_EXTRA] == true
        val effectiveRequest = if (!allowStaleFallback &&
            coordinator.shouldSendNoCacheForEmptyDiskFetch(request.url) &&
            !request.headers["Cache-Control"].orEmpty().contains("only-if-cached", ignoreCase = true) &&
            !request.headers["Cache-Control"].orEmpty().contains("no-cache", ignoreCase = true)
        ) {
            request.copy(
                headers = request.headers.newBuilder()
                    .set("Cache-Control", "no-cache")
                    .build(),
            )
        } else {
            request
        }

        if (!allowStaleFallback) {
            return delegate.executeRequest(effectiveRequest, block)
        }

        var blockInvoked = false
        return try {
            delegate.executeRequest(effectiveRequest) { response ->
                val resolvedResponse = if (shouldFallbackToStaleAvatar(response)) {
                    syntheticStaleFallbackResponse(coordinator.nowMillis())
                } else {
                    response
                }
                blockInvoked = true
                block(resolvedResponse)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (ioe: IOException) {
            if (blockInvoked) throw ioe
            block(syntheticStaleFallbackResponse(coordinator.nowMillis()))
        }
    }

    private fun syntheticStaleFallbackResponse(nowMillis: Long): NetworkResponse =
        NetworkResponse(
            code = 304,
            requestMillis = nowMillis,
            responseMillis = nowMillis,
            headers = NetworkHeaders.Builder()
                .set(HEADER_INTERNAL_STALE_FALLBACK, "1")
                .build(),
            body = null,
            delegate = null,
        )
}

internal fun isHtmlChallengeContentType(contentType: String?): Boolean {
    val normalized = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
    return normalized == "text/html" || normalized == "application/xhtml+xml"
}

internal fun isCacheableAvatarSuccessResponse(response: NetworkResponse): Boolean {
    if (response.code !in 200..299) return false
    return !isHtmlChallengeContentType(response.headers["Content-Type"])
}

internal fun isUsableCachedAvatarResponse(response: NetworkResponse): Boolean {
    if (response.code == 304) return !isHtmlChallengeContentType(response.headers["Content-Type"])
    return isCacheableAvatarSuccessResponse(response)
}

internal fun shouldFallbackToStaleAvatar(response: NetworkResponse): Boolean {
    if (response.code == 304) return false
    if (response.code in 200..299) {
        return isHtmlChallengeContentType(response.headers["Content-Type"])
    }
    return response.code == 403 || response.code == 429 || response.code >= 500
}
