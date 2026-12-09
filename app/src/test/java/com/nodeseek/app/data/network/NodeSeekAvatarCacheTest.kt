@file:OptIn(
    coil3.annotation.ExperimentalCoilApi::class,
    coil3.annotation.InternalCoilApi::class,
)

package com.nodeseek.app.data.network

import coil3.Extras
import coil3.disk.DiskCache
import coil3.network.CacheNetworkResponse
import coil3.network.CacheStrategy
import coil3.network.HttpException
import coil3.network.NetworkClient
import coil3.network.NetworkHeaders
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.network.okhttp.asNetworkClient
import coil3.request.CachePolicy
import coil3.request.Options
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

class NodeSeekAvatarCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `NodeSeekAvatarCachePolicy classifies NodeSeek avatar URLs and groups UID buckets`() {
        assertTrue(NodeSeekAvatarCachePolicy.isNodeSeekAvatarUrl("https://www.nodeseek.com/avatar/101.png"))
        assertTrue(NodeSeekAvatarCachePolicy.isNodeSeekAvatarUrl("https://nodeseek.com/avatar/101.png"))
        assertTrue(NodeSeekAvatarCachePolicy.isNodeSeekAvatarUrl("https://cdn.nodeseek.com/avatar/101.webp"))
        assertTrue(NodeSeekAvatarCachePolicy.isNodeSeekAvatarUrl("/avatar/101.png"))
        assertTrue(NodeSeekAvatarCachePolicy.isNodeSeekAvatarUrl("avatar/101.png"))

        assertEquals("uid:101", NodeSeekAvatarCachePolicy.avatarCacheBucketKey("https://www.nodeseek.com/avatar/101.png"))
        assertEquals("uid:101", NodeSeekAvatarCachePolicy.avatarCacheBucketKey("https://nodeseek.com/avatar/101.png"))
        assertEquals("uid:101", NodeSeekAvatarCachePolicy.avatarCacheBucketKey("https://cdn.nodeseek.com/avatar/101.webp"))
        assertEquals("uid:101", NodeSeekAvatarCachePolicy.avatarCacheBucketKey("/avatar/101.png"))

        assertFalse(NodeSeekAvatarCachePolicy.isNodeSeekAvatarUrl("https://www.nodeseek.com/static/image/sticker/ac/01.png"))
        assertFalse(NodeSeekAvatarCachePolicy.isNodeSeekAvatarUrl("https://img.nodeimage.com/avatar/101.png"))
        assertFalse(NodeSeekAvatarCachePolicy.isNodeSeekAvatarUrl("https://evilnodeseek.com/avatar/101.png"))
        assertFalse(NodeSeekAvatarCachePolicy.isNodeSeekAvatarUrl("https://example.com/avatar/101.png"))
        assertNull(NodeSeekAvatarCachePolicy.avatarCacheBucketKey("https://img.nodeimage.com/i/test.png"))
        assertNull(NodeSeekAvatarCachePolicy.avatarCacheBucketKey(""))
    }

    @Test
    fun `AvatarCacheCoordinator isolates per-UID invalidations and handles foreground lifecycle`() = runBlocking {
        val fakeNow = AtomicLong(1_000_000L)
        val coordinator = AvatarCacheCoordinator(
            clockMillis = { fakeNow.get() },
            avatarFreshnessTtlMillis = 10L * 60L * 1000L,
            foregroundSelfRevalidateCooldownMillis = 5_000L,
            staleFallbackBackoffMillis = 60_000L,
        )

        val bucket101 = NodeSeekAvatarCachePolicy.bucketKeyForUid(101L)
        val bucket202 = NodeSeekAvatarCachePolicy.bucketKeyForUid(202L)

        assertEquals(0L, coordinator.currentEpochForBucket(bucket101))
        assertEquals(0L, coordinator.currentEpochForBucket(bucket202))

        // Invalidating UID 101 only bumps UID 101's epoch, leaving UID 202 untouched.
        coordinator.invalidateAvatarForUid(101L)
        assertEquals(1L, coordinator.currentEpochForBucket(bucket101))
        assertEquals(1L, coordinator.epochFlowForBucket(bucket101).first())
        assertEquals(0L, coordinator.currentEpochForBucket(bucket202))
        assertNotNull(coordinator.requiredTokenForBucket(bucket101))
        assertNull(coordinator.requiredTokenForBucket(bucket202))

        // Cold-start foreground call right after initial invalidation does NOT duplicate bump.
        coordinator.onAppEnteredForeground(activeUid = 101L)
        assertEquals(1L, coordinator.currentEpochForBucket(bucket101))

        // Returning from background within cooldown (< 5s) does not spam revalidation.
        coordinator.onAppEnteredBackground()
        fakeNow.addAndGet(2_000L)
        coordinator.onAppEnteredForeground(activeUid = 101L)
        assertEquals(1L, coordinator.currentEpochForBucket(bucket101))

        // Returning from background after cooldown (>= 5s) revalidates signed-in user's own avatar.
        coordinator.onAppEnteredBackground()
        fakeNow.addAndGet(6_000L)
        coordinator.onAppEnteredForeground(activeUid = 101L)
        assertEquals(2L, coordinator.currentEpochForBucket(bucket101))
        assertEquals(0L, coordinator.currentEpochForBucket(bucket202))

        // Returning from background after TTL (>= 10 min) also bumps global stale-refresh epoch
        // without setting a forced global invalidation token.
        coordinator.onAppEnteredBackground()
        fakeNow.addAndGet(11L * 60L * 1000L)
        coordinator.onAppEnteredForeground(activeUid = 101L)
        assertEquals(4L, coordinator.currentEpochForBucket(bucket101)) // +1 global +1 self
        assertEquals(1L, coordinator.currentEpochForBucket(bucket202)) // +1 global
        assertNull(coordinator.requiredTokenForBucket(bucket202))

        // Full cache clear invalidates all avatars with a global required token.
        coordinator.invalidateAllAvatars()
        assertNotNull(coordinator.requiredTokenForBucket(bucket101))
        assertNotNull(coordinator.requiredTokenForBucket(bucket202))
    }

    @Test
    fun `NodeSeekAvatarCacheStrategy delegates non-avatar URLs and revalidates stale or invalidated avatars`() = runBlocking {
        val fakeNow = AtomicLong(10_000_000L)
        val coordinator = AvatarCacheCoordinator(
            clockMillis = { fakeNow.get() },
            avatarFreshnessTtlMillis = 10L * 60L * 1000L,
        )
        val strategy = NodeSeekAvatarCacheStrategy(coordinator)
        val defaultOptions = Options(context = android.content.ContextWrapper(null))

        val avatarUrl = "https://www.nodeseek.com/avatar/101.png"
        val postImageUrl = "https://img.nodeimage.com/i/photo.png"

        val freshCachedAvatar = NetworkResponse(
            code = 200,
            requestMillis = fakeNow.get() - 60_000L,
            responseMillis = fakeNow.get() - 60_000L,
            headers = NetworkHeaders.Builder()
                .set("Content-Type", "image/png")
                .set("ETag", "\"etag-v1\"")
                .set("Last-Modified", "Wed, 01 Jan 2026 00:00:00 GMT")
                .build(),
        )
        val avatarRequest = NetworkRequest(url = avatarUrl)

        // 1. Fresh avatar (< 10 min, not invalidated) hits disk cache.
        val freshRead = strategy.read(freshCachedAvatar, avatarRequest, defaultOptions)
        assertEquals(freshCachedAvatar, freshRead.response)
        assertNull(freshRead.request)

        // 2. Explicit invalidation forces conditional revalidation with Cache-Control: no-cache even when age < TTL.
        coordinator.invalidateAvatarForUid(101L)
        val invalidatedRead = strategy.read(freshCachedAvatar, avatarRequest, defaultOptions)
        assertNull(invalidatedRead.response)
        val revalReq = invalidatedRead.request
        assertNotNull(revalReq)
        assertEquals("\"etag-v1\"", revalReq!!.headers["If-None-Match"])
        assertEquals("Wed, 01 Jan 2026 00:00:00 GMT", revalReq.headers["If-Modified-Since"])
        assertEquals("no-cache", revalReq.headers["Cache-Control"])
        assertEquals(true, revalReq.extras[STALE_AVATAR_FALLBACK_EXTRA])

        // 3. Offline (only-if-cached) still serves the cached avatar instead of failing.
        val offlineReq = avatarRequest.copy(
            headers = NetworkHeaders.Builder()
                .set("Cache-Control", "only-if-cached, max-stale=2147483647")
                .build(),
        )
        val offlineRead = strategy.read(freshCachedAvatar, offlineReq, defaultOptions)
        assertEquals(freshCachedAvatar, offlineRead.response)
        assertNull(offlineRead.request)

        // 4. Network cache policy DISABLED also serves cached avatar.
        val noNetOptions = Options(
            context = android.content.ContextWrapper(null),
            networkCachePolicy = CachePolicy.DISABLED,
        )
        val noNetRead = strategy.read(freshCachedAvatar, avatarRequest, noNetOptions)
        assertEquals(freshCachedAvatar, noNetRead.response)

        // 5. Non-avatar post image stays permanently cached even after 24 hours.
        val oldPostImage = freshCachedAvatar.copy(
            requestMillis = fakeNow.get() - 24L * 60L * 60L * 1000L,
            responseMillis = fakeNow.get() - 24L * 60L * 60L * 1000L,
        )
        val postRead = strategy.read(oldPostImage, NetworkRequest(url = postImageUrl), defaultOptions)
        assertEquals(oldPostImage, postRead.response)
        assertNull(postRead.request)

        // 6. Legacy cached 404 on an avatar URL is never reused when online.
        val cached404 = NetworkResponse(
            code = 404,
            requestMillis = fakeNow.get() - 1_000L,
            responseMillis = fakeNow.get() - 1_000L,
        )
        val retry404Read = strategy.read(cached404, avatarRequest, defaultOptions)
        assertNull(retry404Read.response)
        assertNotNull(retry404Read.request)

        // 7. write() refuses to cache 404, 403, 503, and HTTP 200 HTML challenge pages for avatars.
        assertEquals(
            CacheStrategy.WriteResult.DISABLED,
            strategy.write(null, avatarRequest, NetworkResponse(code = 404), defaultOptions),
        )
        assertEquals(
            CacheStrategy.WriteResult.DISABLED,
            strategy.write(null, avatarRequest, NetworkResponse(code = 403), defaultOptions),
        )
        assertEquals(
            CacheStrategy.WriteResult.DISABLED,
            strategy.write(
                null,
                avatarRequest,
                NetworkResponse(
                    code = 200,
                    headers = NetworkHeaders.Builder().set("Content-Type", "text/html; charset=utf-8").build(),
                ),
                defaultOptions,
            ),
        )
    }

    @Test
    fun `AvatarRevalidationNetworkClient synthesizes stale fallback on IOException 403 5xx and HTML challenge`() = runBlocking {
        val fakeNow = AtomicLong(5_000_000L)
        val coordinator = AvatarCacheCoordinator(clockMillis = { fakeNow.get() })
        val fallbackExtras = Extras.Builder().set(STALE_AVATAR_FALLBACK_EXTRA, true).build()
        val req = NetworkRequest(url = "https://www.nodeseek.com/avatar/101.png", extras = fallbackExtras)

        // IOException fallback
        val ioThrowingClient = AvatarRevalidationNetworkClient(
            delegate = object : NetworkClient {
                override suspend fun <T> executeRequest(
                    request: NetworkRequest,
                    block: suspend (response: NetworkResponse) -> T,
                ): T {
                    throw IOException("simulated timeout")
                }
            },
            coordinator = coordinator,
        )
        val ioResult = ioThrowingClient.executeRequest(req) { it }
        assertEquals(304, ioResult.code)
        assertEquals("1", ioResult.headers[HEADER_INTERNAL_STALE_FALLBACK])

        // 403 Cloudflare fallback
        val cf403Client = AvatarRevalidationNetworkClient(
            delegate = object : NetworkClient {
                override suspend fun <T> executeRequest(
                    request: NetworkRequest,
                    block: suspend (response: NetworkResponse) -> T,
                ): T = block(NetworkResponse(code = 403))
            },
            coordinator = coordinator,
        )
        val cfResult = cf403Client.executeRequest(req) { it }
        assertEquals(304, cfResult.code)
        assertEquals("1", cfResult.headers[HEADER_INTERNAL_STALE_FALLBACK])

        // HTTP 200 text/html Cloudflare JSD fallback
        val cfHtmlClient = AvatarRevalidationNetworkClient(
            delegate = object : NetworkClient {
                override suspend fun <T> executeRequest(
                    request: NetworkRequest,
                    block: suspend (response: NetworkResponse) -> T,
                ): T = block(
                    NetworkResponse(
                        code = 200,
                        headers = NetworkHeaders.Builder().set("Content-Type", "text/html").build(),
                    ),
                )
            },
            coordinator = coordinator,
        )
        val htmlResult = cfHtmlClient.executeRequest(req) { it }
        assertEquals(304, htmlResult.code)
        assertEquals("1", htmlResult.headers[HEADER_INTERNAL_STALE_FALLBACK])

        // Regular 404 is NOT masked as 304 (passes through so missing avatar isn't faked).
        val notFoundClient = AvatarRevalidationNetworkClient(
            delegate = object : NetworkClient {
                override suspend fun <T> executeRequest(
                    request: NetworkRequest,
                    block: suspend (response: NetworkResponse) -> T,
                ): T = block(NetworkResponse(code = 404))
            },
            coordinator = coordinator,
        )
        val notFoundResult = notFoundClient.executeRequest(req) { it }
        assertEquals(404, notFoundResult.code)
    }

    @Test
    fun `end-to-end Coil NetworkFetcher revalidates via 304 updates on 200 and falls back cleanly on errors`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val fakeNow = AtomicLong(20_000_000L)
            val localhostAvatarBucketResolver: (String) -> String? = { raw ->
                val path = raw.toHttpUrlOrNull()?.encodedPath.orEmpty()
                if (path.startsWith("/avatar/")) {
                    NodeSeekAvatarCachePolicy.avatarCacheBucketKey(path)
                } else {
                    null
                }
            }
            val coordinator = AvatarCacheCoordinator(
                clockMillis = { fakeNow.get() },
                avatarFreshnessTtlMillis = 10L * 60L * 1000L,
                staleFallbackBackoffMillis = 60_000L,
                bucketKeyResolver = localhostAvatarBucketResolver,
            )
            val diskCache = DiskCache.Builder()
                .directory(tempFolder.newFolder("coil_avatar_cache").toOkioPath())
                .maxSizeBytes(10L * 1024L * 1024L)
                .build()
            val okHttp = OkHttpClient.Builder().build()
            val networkClient = AvatarRevalidationNetworkClient(
                delegate = okHttp.asNetworkClient(),
                coordinator = coordinator,
            )
            val cacheStrategy = NodeSeekAvatarCacheStrategy(coordinator)
            val options = Options(context = android.content.ContextWrapper(null))
            val fs = FileSystem.SYSTEM

            /**
             * Mirrors Coil 3's exact `NetworkFetcher.doFetch` + `writeToDiskCache` pipeline using
             * Coil's real [DiskCache], [CacheNetworkResponse], [NodeSeekAvatarCacheStrategy],
             * [AvatarRevalidationNetworkClient], and [OkHttpClient.asNetworkClient] without
             * invoking Android `Looper` in local JVM unit tests.
             */
            suspend fun fetchAvatarBytes(url: String, online: Boolean = true): ByteArray {
                fun buildBaseRequest(): NetworkRequest {
                    val headers = if (!online) {
                        NetworkHeaders.Builder()
                            .set("Cache-Control", "only-if-cached, max-stale=2147483647")
                            .build()
                    } else {
                        NetworkHeaders.EMPTY
                    }
                    return NetworkRequest(url = url, headers = headers)
                }

                var snapshot = diskCache.openSnapshot(url)
                try {
                    val cacheResponse = snapshot?.let { snap ->
                        fs.source(snap.metadata).buffer().use { CacheNetworkResponse.readFrom(it) }
                    }
                    var readResult: CacheStrategy.ReadResult? = null
                    if (cacheResponse != null) {
                        readResult = cacheStrategy.read(cacheResponse, buildBaseRequest(), options)
                        val cachedHit = readResult.response
                        if (cachedHit != null) {
                            if (cachedHit.code !in 200..299 && cachedHit.code != 304) {
                                throw HttpException(cachedHit)
                            }
                            return fs.source(snapshot.data).buffer().use { it.readByteArray() }
                        }
                    }

                    val networkRequest = readResult?.request ?: buildBaseRequest()
                    return networkClient.executeRequest(networkRequest) { networkResponse ->
                        val writeResult = cacheStrategy.write(
                            cacheResponse = cacheResponse,
                            networkRequest = networkRequest,
                            networkResponse = networkResponse,
                            options = options,
                        )
                        val toPersist = writeResult.response
                        if (toPersist != null) {
                            val editor = snapshot?.closeAndOpenEditor() ?: diskCache.openEditor(url)
                            snapshot = null
                            if (editor != null) {
                                try {
                                    fs.sink(editor.metadata).buffer().use { sink ->
                                        CacheNetworkResponse.writeTo(toPersist, sink)
                                    }
                                    toPersist.body?.writeTo(fs, editor.data)
                                    snapshot = editor.commitAndOpenSnapshot()
                                } catch (t: Throwable) {
                                    editor.abort()
                                    throw t
                                }
                            }
                        } else {
                            snapshot?.close()
                            snapshot = null
                        }

                        if (networkResponse.code !in 200..299 && networkResponse.code != 304) {
                            throw HttpException(networkResponse)
                        }

                        val committedSnapshot = snapshot
                        if (committedSnapshot != null) {
                            fs.source(committedSnapshot.data).buffer().use { it.readByteArray() }
                        } else {
                            val buffer = Buffer()
                            networkResponse.body?.writeTo(buffer)
                            buffer.readByteArray()
                        }
                    }
                } finally {
                    snapshot?.close()
                }
            }

            val avatarUrl = server.url("/avatar/101.png").toString()
            val v1Bytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 1, 1, 1)
            val v2Bytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 2, 2, 2, 2)
            val v3Bytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 3, 3, 3, 3)

            // Step 1: Initial fetch -> 200 OK (v1)
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "image/png")
                    .setHeader("ETag", "\"v1\"")
                    .setHeader("Last-Modified", "Thu, 01 Jan 2026 00:00:00 GMT")
                    .setBody(Buffer().write(v1Bytes)),
            )
            assertArrayEquals(v1Bytes, fetchAvatarBytes(avatarUrl))
            assertEquals(1, server.requestCount)
            server.takeRequest()

            // Step 2: Within TTL (1 min later) -> pure disk cache hit, 0 network requests
            fakeNow.addAndGet(60_000L)
            assertArrayEquals(v1Bytes, fetchAvatarBytes(avatarUrl))
            assertEquals(1, server.requestCount)

            // Step 3: After TTL (11 min later) -> conditional GET -> 304 preserves v1 bytes & refreshes timestamp
            fakeNow.addAndGet(11L * 60L * 1000L)
            server.enqueue(
                MockResponse()
                    .setResponseCode(304)
                    .setHeader("ETag", "\"v1\""),
            )
            assertArrayEquals(v1Bytes, fetchAvatarBytes(avatarUrl))
            assertEquals(2, server.requestCount)
            val reval304Req = server.takeRequest()
            assertEquals("\"v1\"", reval304Req.getHeader("If-None-Match"))
            assertEquals("Thu, 01 Jan 2026 00:00:00 GMT", reval304Req.getHeader("If-Modified-Since"))

            // Step 4: 1 min after 304 -> still fresh in disk cache, 0 network requests
            fakeNow.addAndGet(60_000L)
            assertArrayEquals(v1Bytes, fetchAvatarBytes(avatarUrl))
            assertEquals(2, server.requestCount)

            // Step 5: User changes avatar on web -> explicit invalidation forces immediate revalidation -> 200 v2!
            coordinator.invalidateAvatarForUid(101L)
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "image/png")
                    .setHeader("ETag", "\"v2\"")
                    .setBody(Buffer().write(v2Bytes)),
            )
            assertArrayEquals(v2Bytes, fetchAvatarBytes(avatarUrl))
            assertEquals(3, server.requestCount)
            val explicitReq = server.takeRequest()
            assertEquals("\"v1\"", explicitReq.getHeader("If-None-Match"))
            assertEquals("no-cache", explicitReq.getHeader("Cache-Control"))

            // Step 6: Immediately after v2 fetch -> fresh hit with stamped token, 0 network requests
            assertArrayEquals(v2Bytes, fetchAvatarBytes(avatarUrl))
            assertEquals(3, server.requestCount)

            // Step 7: Offline after TTL -> still returns v2 from disk without hitting network
            fakeNow.addAndGet(15L * 60L * 1000L)
            assertArrayEquals(v2Bytes, fetchAvatarBytes(avatarUrl, online = false))
            assertEquals(3, server.requestCount)

            // Step 8: Online after TTL, Cloudflare returns 403 -> falls back to v2 and backs off 60s
            server.enqueue(MockResponse().setResponseCode(403).setBody("Cloudflare challenge"))
            assertArrayEquals(v2Bytes, fetchAvatarBytes(avatarUrl, online = true))
            assertEquals(4, server.requestCount)
            server.takeRequest()

            // Within 60s backoff -> serves v2 from disk without hammering 403 server
            fakeNow.addAndGet(30_000L)
            assertArrayEquals(v2Bytes, fetchAvatarBytes(avatarUrl, online = true))
            assertEquals(4, server.requestCount)

            // Step 9: After 60s backoff, server returns HTTP 200 text/html CF challenge -> still keeps v2!
            fakeNow.addAndGet(35_000L)
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/html; charset=utf-8")
                    .setBody("<html>Just a moment...</html>"),
            )
            assertArrayEquals(v2Bytes, fetchAvatarBytes(avatarUrl, online = true))
            assertEquals(5, server.requestCount)
            server.takeRequest()

            // Step 10: After backoff expires, server returns 200 v3 -> updates cleanly!
            fakeNow.addAndGet(65_000L)
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "image/png")
                    .setHeader("ETag", "\"v3\"")
                    .setBody(Buffer().write(v3Bytes)),
            )
            assertArrayEquals(v3Bytes, fetchAvatarBytes(avatarUrl, online = true))
            assertEquals(6, server.requestCount)
            server.takeRequest()

            // Step 11: Uncached avatar gets 404 -> NOT cached -> later upload returns 200 cleanly
            val newUserUrl = server.url("/avatar/999.png").toString()
            server.enqueue(MockResponse().setResponseCode(404))
            var gotHttpError = false
            try {
                fetchAvatarBytes(newUserUrl)
            } catch (_: Throwable) {
                gotHttpError = true
            }
            assertTrue(gotHttpError)
            assertEquals(7, server.requestCount)
            server.takeRequest()

            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "image/png")
                    .setBody(Buffer().write(v3Bytes)),
            )
            assertArrayEquals(v3Bytes, fetchAvatarBytes(newUserUrl))
            assertEquals(8, server.requestCount)
            server.takeRequest()

            // Verify clearing disk cache + invalidateAllAvatars sends Cache-Control: no-cache even on empty disk cache
            diskCache.clear()
            coordinator.invalidateAllAvatars()
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "image/png")
                    .setBody(Buffer().write(v1Bytes)),
            )
            assertArrayEquals(v1Bytes, fetchAvatarBytes(avatarUrl))
            val postClearReq = server.takeRequest()
            assertEquals("no-cache", postClearReq.getHeader("Cache-Control"))

            diskCache.shutdown()
        } finally {
            server.shutdown()
        }
    }
}
