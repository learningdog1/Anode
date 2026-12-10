package com.nodeseek.app.data.restock

import com.nodeseek.app.data.network.UserAgentProvider
import com.nodeseek.app.domain.restock.FlareSolverrConfig
import com.nodeseek.app.domain.restock.FlareSolverrPingResult
import com.nodeseek.app.domain.restock.MerchantPanelType
import com.nodeseek.app.domain.restock.RestockMonitorSettings
import com.nodeseek.app.domain.restock.RestockStockStatus
import com.nodeseek.app.domain.restock.StockAnalysisResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.Charset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Fetches and inspects VPS merchant product pages (WHMCS, SolusVM, HostBill, VirtFusion,
 * and generic Chinese/English storefronts) using OkHttp + Jsoup to determine stock status,
 * billing panel type, product title, and price hint.
 *
 * When a merchant page is protected by a Cloudflare challenge and a self-hosted
 * FlareSolverr service is configured via [settingsProvider], the solved HTML returned
 * by the service is analyzed instead of failing the check. Hosts that have served a
 * challenge once skip the doomed direct fetch on subsequent polls ([cfProtectedHosts]).
 */
class StockPageAnalyzer(
    private val httpClient: OkHttpClient = createDefaultHttpClient(),
    private val userAgentProvider: () -> String = { UserAgentProvider.DEFAULT_ANDROID_USER_AGENT },
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val flareSolverrClient: FlareSolverrClient? = null,
    private val settingsProvider: (suspend () -> RestockMonitorSettings)? = null,
) {

    private val cfProtectedHosts: ConcurrentHashMap<String, Long> = ConcurrentHashMap()

    internal suspend fun pingFlareSolverr(config: FlareSolverrConfig): FlareSolverrPingResult {
        val client = flareSolverrClient ?: FlareSolverrClient()
        return client.pingDetailed(config.normalized())
    }

    private fun isHostCfProtected(host: String, nowMillis: Long): Boolean {
        if (host.isEmpty()) return false
        val recordedAt = cfProtectedHosts[host] ?: return false
        val age = nowMillis - recordedAt
        if (age in 0L until CF_HOST_CACHE_TTL_MILLIS) {
            return true
        }
        cfProtectedHosts.remove(host, recordedAt)
        return false
    }

    private fun markHostCfProtected(host: String, nowMillis: Long) {
        if (host.isEmpty()) return
        if (cfProtectedHosts.size >= MAX_CF_HOST_CACHE_ENTRIES && !cfProtectedHosts.containsKey(host)) {
            val iter = cfProtectedHosts.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                val age = nowMillis - entry.value
                if (age < 0L || age >= CF_HOST_CACHE_TTL_MILLIS) {
                    iter.remove()
                }
            }
            if (cfProtectedHosts.size >= MAX_CF_HOST_CACHE_ENTRIES) {
                val oldestKey = cfProtectedHosts.entries.minByOrNull { it.value }?.key
                if (oldestKey != null) {
                    cfProtectedHosts.remove(oldestKey)
                }
            }
        }
        cfProtectedHosts[host] = nowMillis
    }

    private fun evictHostCfProtected(host: String) {
        if (host.isEmpty()) return
        cfProtectedHosts.remove(host)
    }

    suspend fun analyzeUrl(
        rawUrl: String,
        customInStockKeyword: String = "",
        customOutOfStockKeyword: String = "",
    ): StockAnalysisResult = withContext(Dispatchers.IO) {
        val checkedAt = clockMillis()
        val resolvedUrl = MerchantLinkDetector.resolveOrderUrl(rawUrl)
        val initialPanel = MerchantLinkDetector.inferPanelTypeFromUrl(resolvedUrl)

        if (!resolvedUrl.startsWith("http://", ignoreCase = true) &&
            !resolvedUrl.startsWith("https://", ignoreCase = true)
        ) {
            return@withContext StockAnalysisResult(
                rawUrl = rawUrl,
                resolvedOrderUrl = resolvedUrl,
                finalUrl = resolvedUrl,
                panelType = initialPanel,
                stockStatus = RestockStockStatus.CHECK_ERROR,
                matchedSignal = "链接格式无效",
                errorMessage = "请输入有效的 http:// 或 https:// 商品链接",
                isTransientNetworkError = false,
                checkedAtEpochMillis = checkedAt,
            )
        }

        val flareSolverrConfig = currentFlareSolverrConfigOrNull()
        val targetHost = runCatching { URI(resolvedUrl).host?.lowercase()?.trim() }.getOrNull().orEmpty()

        // Hosts that previously served a CF challenge go straight to FlareSolverr while within TTL:
        // the direct OkHttp fetch is doomed and typically burns ~5s waiting on the challenge page.
        // If FlareSolverr transiently fails, evict the host entry (and self-heal via a single direct
        // fetch when FlareSolverr itself is unreachable so lifted UAM recovers automatically).
        if (flareSolverrConfig != null && isHostCfProtected(targetHost, checkedAt)) {
            val viaFs = analyzeViaFlareSolverrInternal(
                rawUrl = rawUrl,
                resolvedOrderUrl = resolvedUrl,
                targetUrl = resolvedUrl,
                httpStatusCode = 0,
                panelType = initialPanel,
                checkedAt = checkedAt,
                customInStockKeyword = customInStockKeyword,
                customOutOfStockKeyword = customOutOfStockKeyword,
                flareSolverrConfig = flareSolverrConfig,
            )
            val failure = viaFs.failure
            if (failure != null && failure.isTransient) {
                evictHostCfProtected(targetHost)
                if (failure.isUnreachable) {
                    val directSelfHeal = tryDirectFetchSelfHeal(
                        rawUrl = rawUrl,
                        resolvedUrl = resolvedUrl,
                        targetHost = targetHost,
                        checkedAt = checkedAt,
                        customInStockKeyword = customInStockKeyword,
                        customOutOfStockKeyword = customOutOfStockKeyword,
                    )
                    if (directSelfHeal != null) {
                        return@withContext directSelfHeal
                    }
                }
            }
            return@withContext viaFs.result
        }

        val request = buildDirectGetRequest(resolvedUrl) ?: return@withContext StockAnalysisResult(
            rawUrl = rawUrl,
            resolvedOrderUrl = resolvedUrl,
            finalUrl = resolvedUrl,
            panelType = initialPanel,
            stockStatus = RestockStockStatus.CHECK_ERROR,
            matchedSignal = "无效 URL",
            errorMessage = "链接解析失败",
            isTransientNetworkError = false,
            checkedAtEpochMillis = checkedAt,
        )

        try {
            val fetched = executeFetchCancellable(request)
            val statusCode = fetched.statusCode
            val finalUrl = fetched.finalUrl
            val cfMitigated = fetched.cfMitigated
            val rawBody = fetched.body

            if (isCloudflareChallenge(statusCode, cfMitigated, rawBody)) {
                val finalHost = runCatching { URI(finalUrl).host?.lowercase()?.trim() }.getOrNull().orEmpty()
                // Cache the final challenged host (never poison an unrelated redirector/shortener host).
                val hostToCache = when {
                    finalHost.isEmpty() || finalHost == targetHost -> targetHost
                    else -> finalHost
                }
                markHostCfProtected(hostToCache, checkedAt)
                if (flareSolverrConfig != null) {
                    return@withContext analyzeViaFlareSolverr(
                        rawUrl = rawUrl,
                        resolvedOrderUrl = resolvedUrl,
                        targetUrl = finalUrl,
                        httpStatusCode = statusCode,
                        panelType = detectPanelFromUrls(resolvedUrl, finalUrl),
                        checkedAt = checkedAt,
                        customInStockKeyword = customInStockKeyword,
                        customOutOfStockKeyword = customOutOfStockKeyword,
                        flareSolverrConfig = flareSolverrConfig,
                    )
                }
                return@withContext StockAnalysisResult(
                    rawUrl = rawUrl,
                    resolvedOrderUrl = resolvedUrl,
                    finalUrl = finalUrl,
                    httpStatusCode = statusCode,
                    panelType = detectPanelFromUrls(resolvedUrl, finalUrl),
                    stockStatus = RestockStockStatus.CHECK_ERROR,
                    matchedSignal = "触发 Cloudflare 安全验证",
                    errorMessage = "站点触发 Cloudflare 验证 (HTTP $statusCode)，可在补货设置中配置 FlareSolverr 自动突破",
                    isTransientNetworkError = false,
                    checkedAtEpochMillis = checkedAt,
                )
            }

            validateHttpErrorStatus(
                rawUrl = rawUrl,
                resolvedOrderUrl = resolvedUrl,
                finalUrl = finalUrl,
                statusCode = statusCode,
                checkedAt = checkedAt,
            )?.let { return@withContext it }

            analyzeHtml(
                rawUrl = rawUrl,
                resolvedOrderUrl = resolvedUrl,
                finalUrl = finalUrl,
                html = rawBody,
                httpStatusCode = statusCode,
                customInStockKeyword = customInStockKeyword,
                customOutOfStockKeyword = customOutOfStockKeyword,
                checkedAtEpochMillis = checkedAt,
            )
        } catch (c: CancellationException) {
            throw c
        } catch (e: SocketTimeoutException) {
            StockAnalysisResult(
                rawUrl = rawUrl,
                resolvedOrderUrl = resolvedUrl,
                finalUrl = resolvedUrl,
                panelType = initialPanel,
                stockStatus = RestockStockStatus.CHECK_ERROR,
                matchedSignal = "连接超时",
                errorMessage = "请求超时，商家站点响应较慢",
                isTransientNetworkError = true,
                checkedAtEpochMillis = checkedAt,
            )
        } catch (e: IOException) {
            StockAnalysisResult(
                rawUrl = rawUrl,
                resolvedOrderUrl = resolvedUrl,
                finalUrl = resolvedUrl,
                panelType = initialPanel,
                stockStatus = RestockStockStatus.CHECK_ERROR,
                matchedSignal = "网络异常",
                errorMessage = e.message?.takeIf { it.isNotBlank() } ?: "网络连接失败",
                isTransientNetworkError = true,
                checkedAtEpochMillis = checkedAt,
            )
        } catch (t: Throwable) {
            StockAnalysisResult(
                rawUrl = rawUrl,
                resolvedOrderUrl = resolvedUrl,
                finalUrl = resolvedUrl,
                panelType = initialPanel,
                stockStatus = RestockStockStatus.CHECK_ERROR,
                matchedSignal = "检测失败",
                errorMessage = t.message?.takeIf { it.isNotBlank() } ?: "页面解析异常",
                isTransientNetworkError = false,
                checkedAtEpochMillis = checkedAt,
            )
        }
    }

    /**
     * Pure HTML analyzer (deterministic and offline-testable) that identifies merchant panel type,
     * auto-extracts product title & price hint, and resolves stock availability.
     */
    fun analyzeHtml(
        rawUrl: String,
        resolvedOrderUrl: String = MerchantLinkDetector.resolveOrderUrl(rawUrl),
        finalUrl: String = resolvedOrderUrl,
        html: String,
        httpStatusCode: Int = 200,
        customInStockKeyword: String = "",
        customOutOfStockKeyword: String = "",
        checkedAtEpochMillis: Long = clockMillis(),
    ): StockAnalysisResult {
        if (isCloudflareChallenge(httpStatusCode, "", html)) {
            return StockAnalysisResult(
                rawUrl = rawUrl,
                resolvedOrderUrl = resolvedOrderUrl,
                finalUrl = finalUrl,
                httpStatusCode = httpStatusCode,
                panelType = detectPanelFromUrls(resolvedOrderUrl, finalUrl),
                stockStatus = RestockStockStatus.CHECK_ERROR,
                matchedSignal = "触发 Cloudflare 安全验证",
                errorMessage = "站点触发 Cloudflare 验证 (HTTP $httpStatusCode)，可在补货设置中配置 FlareSolverr 自动突破",
                isTransientNetworkError = false,
                checkedAtEpochMillis = checkedAtEpochMillis,
            )
        }

        val doc = Jsoup.parse(html, finalUrl.ifBlank { resolvedOrderUrl })
        // Clone and strip non-visible script/style/svg tags once so title, price, and stock
        // heuristics never pick up inline JS/CSS/SVG text.
        val cleanedDoc = doc.clone()
        cleanedDoc.select("script, style, noscript, template, svg").remove()

        val panelType = detectPanelType(
            resolvedUrl = resolvedOrderUrl,
            finalUrl = finalUrl,
            doc = doc,
            rawHtml = html,
        )
        val detectedTitle = extractProductTitle(cleanedDoc, finalUrl.ifBlank { resolvedOrderUrl })
        val detectedPriceHint = extractPriceHint(cleanedDoc)

        val evaluation = evaluateStockStatus(
            panelType = panelType,
            resolvedUrl = resolvedOrderUrl,
            finalUrl = finalUrl,
            rawDoc = doc,
            cleanedDoc = cleanedDoc,
            httpStatusCode = httpStatusCode,
            customInStockKeyword = customInStockKeyword,
            customOutOfStockKeyword = customOutOfStockKeyword,
        )

        return StockAnalysisResult(
            rawUrl = rawUrl,
            resolvedOrderUrl = resolvedOrderUrl,
            finalUrl = finalUrl,
            httpStatusCode = httpStatusCode,
            panelType = panelType,
            stockStatus = evaluation.status,
            detectedTitle = detectedTitle,
            detectedPriceHint = detectedPriceHint,
            matchedSignal = evaluation.signal,
            errorMessage = evaluation.errorMessage,
            isTransientNetworkError = evaluation.isTransientError,
            checkedAtEpochMillis = checkedAtEpochMillis,
        )
    }

    private data class FlareSolverrAnalysisAttempt(
        val result: StockAnalysisResult,
        val failure: FlareSolverrOutcome.Failure? = null,
    )

    private fun buildDirectGetRequest(url: String): Request? = runCatching {
        Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", userAgentProvider())
            .header(
                "Accept",
                "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8",
            )
            .header("Accept-Language", "zh-CN,zh;q=0.9,en-US;q=0.8,en;q=0.7")
            .header("Cache-Control", "no-cache")
            .build()
    }.getOrNull()

    private suspend fun tryDirectFetchSelfHeal(
        rawUrl: String,
        resolvedUrl: String,
        targetHost: String,
        checkedAt: Long,
        customInStockKeyword: String,
        customOutOfStockKeyword: String,
    ): StockAnalysisResult? {
        val request = buildDirectGetRequest(resolvedUrl) ?: return null
        val fetched = try {
            executeFetchCancellable(request)
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            return null
        }

        if (isCloudflareChallenge(fetched.statusCode, fetched.cfMitigated, fetched.body)) {
            val finalHost = runCatching { URI(fetched.finalUrl).host?.lowercase()?.trim() }.getOrNull().orEmpty()
            val hostToCache = if (finalHost.isEmpty() || finalHost == targetHost) targetHost else finalHost
            markHostCfProtected(hostToCache, checkedAt)
            return null
        }

        validateHttpErrorStatus(
            rawUrl = rawUrl,
            resolvedOrderUrl = resolvedUrl,
            finalUrl = fetched.finalUrl,
            statusCode = fetched.statusCode,
            checkedAt = checkedAt,
        )?.let { return it }

        return analyzeHtml(
            rawUrl = rawUrl,
            resolvedOrderUrl = resolvedUrl,
            finalUrl = fetched.finalUrl,
            html = fetched.body,
            httpStatusCode = fetched.statusCode,
            customInStockKeyword = customInStockKeyword,
            customOutOfStockKeyword = customOutOfStockKeyword,
            checkedAtEpochMillis = checkedAt,
        )
    }

    /**
     * FlareSolverr fallback path for Cloudflare-protected merchant pages: delegates the
     * fetch to the user's self-hosted service and reuses the deterministic [analyzeHtml]
     * on the solved HTML (no on-device `cf_clearance` re-use, so UA/IP binding is moot).
     */
    private suspend fun analyzeViaFlareSolverr(
        rawUrl: String,
        resolvedOrderUrl: String,
        targetUrl: String,
        httpStatusCode: Int,
        panelType: MerchantPanelType,
        checkedAt: Long,
        customInStockKeyword: String,
        customOutOfStockKeyword: String,
        flareSolverrConfig: FlareSolverrConfig,
    ): StockAnalysisResult = analyzeViaFlareSolverrInternal(
        rawUrl = rawUrl,
        resolvedOrderUrl = resolvedOrderUrl,
        targetUrl = targetUrl,
        httpStatusCode = httpStatusCode,
        panelType = panelType,
        checkedAt = checkedAt,
        customInStockKeyword = customInStockKeyword,
        customOutOfStockKeyword = customOutOfStockKeyword,
        flareSolverrConfig = flareSolverrConfig,
    ).result

    private suspend fun analyzeViaFlareSolverrInternal(
        rawUrl: String,
        resolvedOrderUrl: String,
        targetUrl: String,
        httpStatusCode: Int,
        panelType: MerchantPanelType,
        checkedAt: Long,
        customInStockKeyword: String,
        customOutOfStockKeyword: String,
        flareSolverrConfig: FlareSolverrConfig,
    ): FlareSolverrAnalysisAttempt {
        val client = flareSolverrClient
            ?: return FlareSolverrAnalysisAttempt(
                result = cfChallengeErrorResult(
                    rawUrl = rawUrl,
                    resolvedOrderUrl = resolvedOrderUrl,
                    targetUrl = targetUrl,
                    httpStatusCode = httpStatusCode,
                    panelType = panelType,
                    checkedAt = checkedAt,
                    failure = null,
                    usedFlareSolverr = false,
                ),
            )

        return when (val outcome = client.requestGet(flareSolverrConfig, targetUrl)) {
            is FlareSolverrOutcome.Solved -> {
                val solvedUrl = outcome.finalUrl.ifBlank { targetUrl }
                val solvedStatus = outcome.httpStatusCode
                val resolvedPanel = detectPanelFromUrls(resolvedOrderUrl, solvedUrl)

                if (isCloudflareChallenge(solvedStatus, "", outcome.html)) {
                    return FlareSolverrAnalysisAttempt(
                        result = cfChallengeErrorResult(
                            rawUrl = rawUrl,
                            resolvedOrderUrl = resolvedOrderUrl,
                            targetUrl = solvedUrl,
                            httpStatusCode = solvedStatus,
                            panelType = resolvedPanel,
                            checkedAt = checkedAt,
                            failure = FlareSolverrOutcome.Failure(
                                reason = "解盾后页面仍停留在 Cloudflare 安全验证 (HTTP $solvedStatus)",
                                isTransient = false,
                            ),
                            usedFlareSolverr = true,
                        ),
                    )
                }

                validateHttpErrorStatus(
                    rawUrl = rawUrl,
                    resolvedOrderUrl = resolvedOrderUrl,
                    finalUrl = solvedUrl,
                    statusCode = solvedStatus,
                    checkedAt = checkedAt,
                )?.let { errorResult ->
                    return FlareSolverrAnalysisAttempt(result = errorResult.copy(usedFlareSolverr = true))
                }

                val analysis = analyzeHtml(
                    rawUrl = rawUrl,
                    resolvedOrderUrl = resolvedOrderUrl,
                    finalUrl = solvedUrl,
                    html = outcome.html,
                    httpStatusCode = solvedStatus,
                    customInStockKeyword = customInStockKeyword,
                    customOutOfStockKeyword = customOutOfStockKeyword,
                    checkedAtEpochMillis = checkedAt,
                )
                FlareSolverrAnalysisAttempt(
                    result = analysis.copy(
                        matchedSignal = "CF 盾已突破（FlareSolverr）· ${analysis.matchedSignal}",
                        usedFlareSolverr = true,
                    ),
                )
            }
            is FlareSolverrOutcome.Failure -> FlareSolverrAnalysisAttempt(
                result = cfChallengeErrorResult(
                    rawUrl = rawUrl,
                    resolvedOrderUrl = resolvedOrderUrl,
                    targetUrl = targetUrl,
                    httpStatusCode = httpStatusCode,
                    panelType = panelType,
                    checkedAt = checkedAt,
                    failure = outcome,
                    usedFlareSolverr = false,
                ),
                failure = outcome,
            )
        }
    }

    private data class FetchedHttpPage(
        val statusCode: Int,
        val finalUrl: String,
        val cfMitigated: String,
        val body: String,
    )

    /**
     * In-memory per-request [CookieJar] preserving session cookies across WHMCS / HostBill
     * `cart.php?a=add&pid=X -> 302 -> cart.php?a=confproduct&i=0` redirect chains without
     * persisting stale carts or session cookies across separate polls.
     */
    private class EphemeralCookieJar : CookieJar {
        private val lock = Any()
        private val cookies = ArrayList<Cookie>()

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (cookies.isEmpty()) return
            synchronized(lock) {
                val now = System.currentTimeMillis()
                for (incoming in cookies) {
                    this.cookies.removeAll { existing ->
                        existing.name == incoming.name &&
                            existing.domain.equals(incoming.domain, ignoreCase = true) &&
                            existing.path == incoming.path
                    }
                    if (incoming.expiresAt > now) {
                        this.cookies.add(incoming)
                    }
                }
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> = synchronized(lock) {
            val now = System.currentTimeMillis()
            cookies.removeAll { it.expiresAt <= now }
            cookies.filter { it.matches(url) }
        }
    }

    private suspend fun executeFetchCancellable(request: Request): FetchedHttpPage =
        suspendCancellableCoroutine { continuation ->
            val fetchClient = if (httpClient.cookieJar === CookieJar.NO_COOKIES) {
                httpClient.newBuilder()
                    .cookieJar(EphemeralCookieJar())
                    .build()
            } else {
                httpClient
            }
            val call = fetchClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val fetched = response.use { resp ->
                            FetchedHttpPage(
                                statusCode = resp.code,
                                finalUrl = resp.request.url.toString(),
                                cfMitigated = resp.header("cf-mitigated").orEmpty(),
                                body = readBoundedBody(resp),
                            )
                        }
                        if (continuation.isActive) {
                            continuation.resume(fetched)
                        }
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(t)
                        }
                    }
                }
            })
        }

    private fun validateHttpErrorStatus(
        rawUrl: String,
        resolvedOrderUrl: String,
        finalUrl: String,
        statusCode: Int,
        checkedAt: Long,
    ): StockAnalysisResult? {
        if (statusCode == 429) {
            return StockAnalysisResult(
                rawUrl = rawUrl,
                resolvedOrderUrl = resolvedOrderUrl,
                finalUrl = finalUrl,
                httpStatusCode = statusCode,
                panelType = detectPanelFromUrls(resolvedOrderUrl, finalUrl),
                stockStatus = RestockStockStatus.CHECK_ERROR,
                matchedSignal = "请求频率受限 (HTTP 429)",
                errorMessage = "商家限流 (HTTP 429)，建议调大轮询间隔",
                isTransientNetworkError = true,
                checkedAtEpochMillis = checkedAt,
            )
        }
        if (statusCode in 500..599) {
            return StockAnalysisResult(
                rawUrl = rawUrl,
                resolvedOrderUrl = resolvedOrderUrl,
                finalUrl = finalUrl,
                httpStatusCode = statusCode,
                panelType = detectPanelFromUrls(resolvedOrderUrl, finalUrl),
                stockStatus = RestockStockStatus.CHECK_ERROR,
                matchedSignal = "商家服务器异常 (HTTP $statusCode)",
                errorMessage = "目标服务器暂不可用 (HTTP $statusCode)",
                isTransientNetworkError = true,
                checkedAtEpochMillis = checkedAt,
            )
        }
        if (statusCode >= 400) {
            return StockAnalysisResult(
                rawUrl = rawUrl,
                resolvedOrderUrl = resolvedOrderUrl,
                finalUrl = finalUrl,
                httpStatusCode = statusCode,
                panelType = detectPanelFromUrls(resolvedOrderUrl, finalUrl),
                stockStatus = RestockStockStatus.CHECK_ERROR,
                matchedSignal = "HTTP $statusCode 错误",
                errorMessage = "页面访问失败 (HTTP $statusCode)",
                isTransientNetworkError = false,
                checkedAtEpochMillis = checkedAt,
            )
        }
        return null
    }

    private fun cfChallengeErrorResult(
        rawUrl: String,
        resolvedOrderUrl: String,
        targetUrl: String,
        httpStatusCode: Int,
        panelType: MerchantPanelType,
        checkedAt: Long,
        failure: FlareSolverrOutcome.Failure?,
        usedFlareSolverr: Boolean = false,
    ): StockAnalysisResult = StockAnalysisResult(
        rawUrl = rawUrl,
        resolvedOrderUrl = resolvedOrderUrl,
        finalUrl = targetUrl,
        httpStatusCode = httpStatusCode,
        panelType = panelType,
        stockStatus = RestockStockStatus.CHECK_ERROR,
        matchedSignal = "触发 Cloudflare 安全验证",
        errorMessage = if (failure != null) {
            "Cloudflare 验证突破失败：${failure.reason}"
        } else {
            "站点触发 Cloudflare 验证，可在补货设置中配置 FlareSolverr 自动突破"
        },
        isTransientNetworkError = failure?.isTransient ?: false,
        usedFlareSolverr = usedFlareSolverr,
        checkedAtEpochMillis = checkedAt,
    )

    private suspend fun currentFlareSolverrConfigOrNull(): FlareSolverrConfig? {
        val provider = settingsProvider ?: return null
        if (flareSolverrClient == null) return null
        val config = runCatching { provider().flareSolverr }.getOrNull() ?: return null
        return config.takeIf { it.isConfigured }?.normalized()
    }

    private data class StockEvaluation(
        val status: RestockStockStatus,
        val signal: String,
        val errorMessage: String? = null,
        val isTransientError: Boolean = false,
    )

    private fun evaluateStockStatus(
        panelType: MerchantPanelType,
        resolvedUrl: String,
        finalUrl: String,
        rawDoc: Document,
        cleanedDoc: Document,
        httpStatusCode: Int = 200,
        customInStockKeyword: String,
        customOutOfStockKeyword: String,
    ): StockEvaluation {
        val fullVisibleText = collectVisibleTextWithInputValues(cleanedDoc.body())

        // ------------------------------------------------------------------
        // 1. Custom User Keyword Overrides (Highest Priority)
        // ------------------------------------------------------------------
        val customOosTerms = parseCustomKeywords(customOutOfStockKeyword)
        val customInTerms = parseCustomKeywords(customInStockKeyword)

        if (customOosTerms.isNotEmpty()) {
            val matchedOos = customOosTerms.firstOrNull { term ->
                fullVisibleText.contains(term, ignoreCase = true)
            }
            if (matchedOos != null) {
                return StockEvaluation(
                    status = RestockStockStatus.OUT_OF_STOCK,
                    signal = "命中自定义缺货词：$matchedOos",
                )
            }
        }

        if (customInTerms.isNotEmpty()) {
            val matchedIn = customInTerms.firstOrNull { term ->
                fullVisibleText.contains(term, ignoreCase = true)
            }
            return if (matchedIn != null) {
                StockEvaluation(
                    status = RestockStockStatus.IN_STOCK,
                    signal = "命中自定义有货词：$matchedIn",
                )
            } else {
                StockEvaluation(
                    status = RestockStockStatus.OUT_OF_STOCK,
                    signal = "未命中自定义有货词：${customInTerms.joinToString(" / ")}",
                )
            }
        }

        // ------------------------------------------------------------------
        // 2. Final URL Redirect, Login Wall, Soft-404 & Maintenance Guards
        // ------------------------------------------------------------------
        val finalUrlLower = finalUrl.lowercase()
        if (finalUrlLower.contains("outofstock") || finalUrlLower.contains("out-of-stock")) {
            return StockEvaluation(
                status = RestockStockStatus.OUT_OF_STOCK,
                signal = "页面已跳转至缺货提示链接",
            )
        }

        detectLoginWall(finalUrlLower, cleanedDoc)?.let { return it }
        detectSoftNotFoundOrMaintenance(cleanedDoc)?.let { return it }
        detectWhmcsRedirectAwayFromProduct(panelType, resolvedUrl, finalUrl, cleanedDoc, fullVisibleText)?.let {
            return it
        }

        // Narrow scope to main product container when present to avoid navbar/footer/related-product noise.
        val focusRoot = selectFocusContainer(cleanedDoc, panelType)
        val ctaInspection = inspectPurchaseButtons(focusRoot)
        val hasActiveProductForm = hasVisibleWhmcsConfigForm(panelType, focusRoot) ||
            hasActiveOrderForm(focusRoot) ||
            ctaInspection.enabledPurchaseButtons.isNotEmpty()
        val focusText = collectVisibleTextWithInputValues(
            root = focusRoot,
            excludeSelectableDropdownOos = hasActiveProductForm,
        )
        val sanitizedFocusText = stripNegatedOutOfStockPhrases(focusText)

        // ------------------------------------------------------------------
        // 3. Dedicated OOS Alert / Badge / Element Inspection
        // ------------------------------------------------------------------
        val oosAlertSignal = findOutOfStockElementSignal(focusRoot)
            ?: if (focusRoot !== cleanedDoc.body()) findTopLevelOosBannerSignal(cleanedDoc.body()) else null
        if (oosAlertSignal != null) {
            return StockEvaluation(
                status = RestockStockStatus.OUT_OF_STOCK,
                signal = oosAlertSignal,
            )
        }

        // Check explicit numeric stock counts first (`0 Available` vs `12 Available` / `1,000 Available`).
        // Inspect dedicated stock/qty elements individually before falling back to full focus text so
        // adjacent inline `<span>` elements without whitespace (e.g. `<span>Plan</span><span class="qty">10 Available</span>`)
        // never lose their leading word boundary.
        val elementStockCount = extractStockCountFromStatusElements(focusRoot)
        val textStockCount = extractExplicitStockCount(sanitizedFocusText)
        val stockCountMatch = when {
            elementStockCount?.count == 0 -> elementStockCount
            textStockCount?.count == 0 -> textStockCount
            else -> elementStockCount ?: textStockCount
        }
        if (stockCountMatch != null) {
            if (stockCountMatch.count == 0) {
                return StockEvaluation(
                    status = RestockStockStatus.OUT_OF_STOCK,
                    signal = "检测到库存为 0（${stockCountMatch.rawPhrase}）",
                )
            }
        }

        // Check explicit OOS phrases in focused main content
        val matchedOosPhrase = findFirstOutOfStockKeyword(sanitizedFocusText)
        if (matchedOosPhrase != null) {
            return StockEvaluation(
                status = RestockStockStatus.OUT_OF_STOCK,
                signal = "命中缺货标识：$matchedOosPhrase",
            )
        }

        // ------------------------------------------------------------------
        // 4. Purchase Button State (Disabled vs Enabled Order CTA)
        // ------------------------------------------------------------------
        if (ctaInspection.hasAnyPurchaseButton &&
            ctaInspection.enabledPurchaseButtons.isEmpty() &&
            ctaInspection.disabledPurchaseButtons.isNotEmpty()
        ) {
            val label = ctaInspection.disabledPurchaseButtons.first()
            return StockEvaluation(
                status = RestockStockStatus.OUT_OF_STOCK,
                signal = "购买按钮已禁用：$label",
            )
        }

        // ------------------------------------------------------------------
        // 5. Panel-Specific & General In-Stock Signals
        // ------------------------------------------------------------------
        if (panelType == MerchantPanelType.WHMCS) {
            val whmcsConfigForm = focusRoot.select(
                "#frmConfigureProduct, form[action*=cart.php], #btnCompleteProductConfig",
            ).firstOrNull { !isElementHidden(it) }
            val hasBillingCycleSelect = focusRoot.select("select[name=billingcycle], #inputBillingcycle")
                .any { !isElementHidden(it) }
            val completeBtn = focusRoot.select("#btnCompleteProductConfig, #btnCheckout")
                .firstOrNull { !isElementHidden(it) }
            val completeBtnDisabled = completeBtn != null && isElementDisabled(completeBtn)
            if (completeBtnDisabled) {
                return StockEvaluation(
                    status = RestockStockStatus.OUT_OF_STOCK,
                    signal = "WHMCS 下单按钮不可用",
                )
            }
            if ((whmcsConfigForm != null && hasBillingCycleSelect) ||
                (completeBtn != null && !completeBtnDisabled)
            ) {
                return StockEvaluation(
                    status = RestockStockStatus.IN_STOCK,
                    signal = "WHMCS 检测到可配置下单表单",
                )
            }
        }

        if (stockCountMatch != null && stockCountMatch.count > 0) {
            return StockEvaluation(
                status = RestockStockStatus.IN_STOCK,
                signal = "检测到可用库存：${stockCountMatch.rawPhrase}",
            )
        }

        if (ctaInspection.enabledPurchaseButtons.isNotEmpty()) {
            val label = ctaInspection.enabledPurchaseButtons.first()
            return StockEvaluation(
                status = RestockStockStatus.IN_STOCK,
                signal = "检测到可点击下单按钮：$label",
            )
        }

        val activeOrderForm = hasActiveOrderForm(focusRoot)
        if (activeOrderForm) {
            return StockEvaluation(
                status = RestockStockStatus.IN_STOCK,
                signal = "${panelType.displayName} 检测到活跃订购表单",
            )
        }

        val matchedInPhrase = findFirstInStockKeyword(sanitizedFocusText)
        if (matchedInPhrase != null) {
            return StockEvaluation(
                status = RestockStockStatus.IN_STOCK,
                signal = "命中现货标识：$matchedInPhrase",
            )
        }

        // Last fallback: check broader body text for OOS in case notice was rendered outside focus container
        val broaderOos = findFirstOutOfStockKeyword(stripNegatedOutOfStockPhrases(fullVisibleText))
        if (broaderOos != null) {
            return StockEvaluation(
                status = RestockStockStatus.OUT_OF_STOCK,
                signal = "页面提示缺货：$broaderOos",
            )
        }

        if (httpStatusCode == 200 && isUnrenderedSpaShell(rawDoc, cleanedDoc, fullVisibleText)) {
            return StockEvaluation(
                status = RestockStockStatus.UNKNOWN,
                signal = SPA_DYNAMIC_SHELL_SIGNAL,
            )
        }

        return StockEvaluation(
            status = RestockStockStatus.UNKNOWN,
            signal = "未识别到明确库存标识，建议配置自定义关键词",
        )
    }

    private fun hasVisibleWhmcsConfigForm(panelType: MerchantPanelType, focusRoot: Element): Boolean {
        if (panelType != MerchantPanelType.WHMCS) return false
        val whmcsConfigForm = focusRoot.select(
            "#frmConfigureProduct, form[action*=cart.php], #btnCompleteProductConfig",
        ).firstOrNull { !isElementHidden(it) }
        val hasBillingCycleSelect = focusRoot.select("select[name=billingcycle], #inputBillingcycle")
            .any { !isElementHidden(it) }
        val completeBtn = focusRoot.select("#btnCompleteProductConfig, #btnCheckout")
            .firstOrNull { !isElementHidden(it) && !isElementDisabled(it) }
        return (whmcsConfigForm != null && hasBillingCycleSelect) || completeBtn != null
    }

    private fun isUnrenderedSpaShell(
        doc: Document,
        cleanedDoc: Document,
        fullVisibleText: String,
    ): Boolean {
        if (fullVisibleText.trim().length >= SPA_MAX_VISIBLE_TEXT_CHARS) return false
        if (cleanedDoc.selectFirst("form") != null) return false

        val hasSpaRoot = cleanedDoc.selectFirst(
            "#app, #root, #__nuxt, #__next, #q-app, #svelte, #app-root, app-root",
        ) != null
        if (!hasSpaRoot) return false

        val scripts = doc.select("script")
        for (script in scripts) {
            val type = script.attr("type").trim().lowercase()
            val src = script.attr("src").trim().lowercase()
            if (src.isNotEmpty() && isPassiveTelemetryOrCfScript(src)) continue

            if (type == "module") return true
            if (src.isNotEmpty() && isSpaBundleScriptSrc(src)) return true

            val inline = script.data()
            if (inline.isNotEmpty()) {
                val inlineLower = inline.lowercase()
                if (!isPassiveTelemetryOrCfScript(inlineLower) && (
                        inlineLower.contains("__nuxt__") ||
                            inlineLower.contains("__next_data__") ||
                            inlineLower.contains("webpackchunk") ||
                            inlineLower.contains("vite")
                        )
                ) {
                    return true
                }
            }
        }
        return false
    }

    private fun isPassiveTelemetryOrCfScript(lowerText: String): Boolean =
        lowerText.contains("cdn-cgi/challenge-platform") ||
            lowerText.contains("cloudflareinsights.com") ||
            lowerText.contains("challenges.cloudflare.com/turnstile") ||
            lowerText.contains("googletagmanager.com") ||
            lowerText.contains("google-analytics.com")

    private fun isSpaBundleScriptSrc(lowerSrc: String): Boolean {
        val cleanPath = lowerSrc.substringBefore('?').substringBefore('#')
        return cleanPath.endsWith(".js") ||
            cleanPath.endsWith(".mjs") ||
            cleanPath.endsWith(".ts") ||
            cleanPath.endsWith(".tsx") ||
            cleanPath.contains("/assets/") ||
            cleanPath.contains("/_nuxt/") ||
            cleanPath.contains("/_next/") ||
            cleanPath.contains("/static/js/") ||
            cleanPath.contains("/dist/")
    }

    private fun selectFocusContainer(doc: Document, panelType: MerchantPanelType): Element {
        val preferredSelectors = when (panelType) {
            MerchantPanelType.WHMCS -> listOf(
                "#order-standard_cart",
                "#order-boxes",
                "#order-modern",
                "#order-pure_comparison",
                "#frmConfigureProduct",
                "#main-body",
                "main",
            )
            MerchantPanelType.HOSTBILL -> listOf(
                "#orderpage",
                ".hb-order",
                "#cart",
                "main",
            )
            MerchantPanelType.VIRTFUSION -> listOf(
                ".vf-order",
                "#app main",
                "main",
            )
            MerchantPanelType.SOLUSVM -> listOf(
                ".solus-order",
                ".order-container",
                "main",
            )
            MerchantPanelType.GENERIC -> listOf(
                ".single-product .product",
                ".woocommerce div.product",
                ".product-single",
                ".product-detail",
                ".product-page",
                "product-info",
                "main",
                "#main",
                "#main-body",
                ".order-container",
                "#order-boxes",
            )
        }

        for (selector in preferredSelectors) {
            val found = doc.select(selector).firstOrNull { !isElementHidden(it) && it.text().trim().length >= 8 }
            if (found != null) {
                return stripSecondaryRecommendationNoise(found)
            }
        }

        val bodyClone = (doc.body() ?: doc).clone()
        bodyClone.select(
            "header, nav, footer, .navbar, .site-header, .site-footer, $SECONDARY_RECOMMENDATION_SELECTOR",
        ).remove()
        return if (bodyClone.text().trim().length >= 8) bodyClone else (doc.body() ?: doc)
    }

    private fun stripSecondaryRecommendationNoise(container: Element): Element {
        if (container.selectFirst(SECONDARY_RECOMMENDATION_SELECTOR) == null) return container
        val cloned = container.clone()
        cloned.select(SECONDARY_RECOMMENDATION_SELECTOR).remove()
        return if (cloned.text().trim().length >= 8) cloned else container
    }

    private fun visibleElementText(el: Element): String {
        if (el.childrenSize() == 0) return el.text().trim()
        val clone = el.clone()
        pruneHiddenDescendants(clone)
        return clone.text().trim()
    }

    private fun findOutOfStockElementSignal(root: Element): String? {
        // Explicit OOS containers/badges/attributes
        val explicitOosEls = root.select(
            ".out-of-stock, .outofstock, .sold-out, .soldout, .stock-empty, [data-stock=0], [data-in-stock=false]",
        )
        for (el in explicitOosEls) {
            if (isElementHidden(el)) continue
            val text = visibleElementText(el)
            if (text.isNotBlank()) {
                return "检测到缺货元素：${text.take(40)}"
            }
            if (el.attr("data-stock") == "0" || el.attr("data-in-stock").equals("false", ignoreCase = true)) {
                return "检测到库存属性为 0"
            }
        }

        // WHMCS / Bootstrap alert banners & qty badges
        val alertEls = root.select(
            ".alert-danger, .alert-warning, .errorbox, .qty, .stock-status, .availability, .product-status",
        )
        for (el in alertEls) {
            if (isElementHidden(el)) continue
            val text = stripNegatedOutOfStockPhrases(visibleElementText(el))
            val oosKw = findFirstOutOfStockKeyword(text)
            if (oosKw != null) {
                return "提示栏命中缺货：$oosKw"
            }
            val count = extractExplicitStockCount(text)
            if (count != null && count.count == 0) {
                return "库存提示为 0（${count.rawPhrase}）"
            }
        }

        return null
    }

    private fun findTopLevelOosBannerSignal(body: Element?): String? {
        if (body == null) return null
        val banners = body.select(".alert-danger, .errorbox")
        for (el in banners) {
            if (isElementHidden(el)) continue
            val text = stripNegatedOutOfStockPhrases(visibleElementText(el))
            if (text.isEmpty() || text.length > 300) continue
            val oosKw = findFirstOutOfStockKeyword(text)
            if (oosKw != null) return "页面提示栏命中缺货：$oosKw"
            val count = extractExplicitStockCount(text)
            if (count != null && count.count == 0) return "库存提示为 0（${count.rawPhrase}）"
        }
        return null
    }

    private fun detectLoginWall(
        finalUrlLower: String,
        cleanedDoc: Document,
    ): StockEvaluation? {
        val hasProductConfig = cleanedDoc.select(
            "#frmConfigureProduct, select[name=billingcycle], #inputBillingcycle, #btnCompleteProductConfig",
        ).any { !isElementHidden(it) }
        if (hasProductConfig) return null

        val pathLower = runCatching { URI(finalUrlLower).path?.lowercase().orEmpty() }
            .getOrDefault(finalUrlLower)
        val isLoginPath = LOGIN_URL_PATH_REGEX.containsMatchIn(pathLower) ||
            (pathLower.endsWith("/clientarea.php") && !finalUrlLower.contains("action=product"))
        val hasPasswordInput = cleanedDoc.select("input[type=password]").any { input ->
            !isElementHidden(input) && !isServerProvisionPasswordInput(input)
        }
        val titleAndHeading = buildString {
            append(cleanedDoc.title()).append(' ')
            cleanedDoc.select("h1, h2")
                .filterNot { isElementHidden(it) }
                .take(2)
                .forEach { append(it.text()).append(' ') }
        }.lowercase()
        val hasLoginHeading = LOGIN_HEADING_REGEX.containsMatchIn(titleAndHeading)

        if ((isLoginPath && (hasPasswordInput || hasLoginHeading)) ||
            (hasPasswordInput && hasLoginHeading)
        ) {
            return StockEvaluation(
                status = RestockStockStatus.CHECK_ERROR,
                signal = "需要登录查看库存",
                errorMessage = "商品页面已跳转至登录页，需要登录商家账号后方可查看库存",
            )
        }
        return null
    }

    private fun isServerProvisionPasswordInput(input: Element): Boolean {
        val nameOrId = "${input.attr("name")} ${input.id()}".lowercase()
        if (SERVER_PROVISION_PASSWORD_REGEX.containsMatchIn(nameOrId)) return true
        var parent = input.parent()
        while (parent != null) {
            if (parent.tagName().equals("form", ignoreCase = true)) {
                val formId = parent.id().lowercase()
                val formAction = parent.attr("action").lowercase()
                if (formId.contains("configure") ||
                    formAction.contains("confproduct") ||
                    parent.selectFirst("input[name=hostname], select[name=billingcycle], input[name=pid]") != null
                ) {
                    return true
                }
            }
            parent = parent.parent()
        }
        return false
    }

    private fun detectSoftNotFoundOrMaintenance(cleanedDoc: Document): StockEvaluation? {
        val hasProductConfig = cleanedDoc.select(
            "#frmConfigureProduct, select[name=billingcycle], #inputBillingcycle, #btnCompleteProductConfig",
        ).any { !isElementHidden(it) }
        if (hasProductConfig) return null

        val titleAndHeadings = buildString {
            append(cleanedDoc.title()).append('\n')
            cleanedDoc.select("h1, h2, .alert-danger, .errorbox")
                .filterNot { isElementHidden(it) }
                .take(4)
                .forEach { append(it.text()).append('\n') }
        }
        if (MAINTENANCE_REGEX.containsMatchIn(titleAndHeadings)) {
            return StockEvaluation(
                status = RestockStockStatus.CHECK_ERROR,
                signal = "商家站点维护中",
                errorMessage = "商家站点当前处于维护状态，稍后将自动重试",
                isTransientError = true,
            )
        }
        if (DISCONTINUED_PRODUCT_REGEX.containsMatchIn(titleAndHeadings)) {
            return StockEvaluation(
                status = RestockStockStatus.OUT_OF_STOCK,
                signal = "商品已下架或停售",
            )
        }
        if (SOFT_NOT_FOUND_REGEX.containsMatchIn(titleAndHeadings)) {
            return StockEvaluation(
                status = RestockStockStatus.CHECK_ERROR,
                signal = "商品页面不存在 (404)",
                errorMessage = "商品链接可能已失效或产品不存在，请核对监控链接",
            )
        }
        return null
    }

    private fun detectWhmcsRedirectAwayFromProduct(
        panelType: MerchantPanelType,
        resolvedUrl: String,
        finalUrl: String,
        cleanedDoc: Document,
        fullVisibleText: String,
    ): StockEvaluation? {
        if (panelType != MerchantPanelType.WHMCS) return null
        val resolvedLower = resolvedUrl.lowercase()
        val finalLower = finalUrl.lowercase()
        if (!WHMCS_PID_QUERY_REGEX.containsMatchIn(resolvedLower)) return null
        if (resolvedLower == finalLower) return null
        if (WHMCS_PID_QUERY_REGEX.containsMatchIn(finalLower) || finalLower.contains("confproduct")) {
            return null
        }
        // Modern WHMCS 8+ redirects `aff.php?pid=X` / `cart.php?a=add&pid=X` to a specific
        // friendly product route `/store/<group-slug>/<product-slug>` (or `index.php?rp=/store/...`).
        if (isWhmcsFriendlyProductUrl(finalUrl)) {
            return null
        }
        val hasConfigForm = cleanedDoc.select(
            "#frmConfigureProduct, select[name=billingcycle], #inputBillingcycle, input[name=pid]",
        ).any { !isElementHidden(it) }
        if (hasConfigForm) return null

        if (EMPTY_CART_REGEX.containsMatchIn(fullVisibleText)) {
            return StockEvaluation(
                status = RestockStockStatus.OUT_OF_STOCK,
                signal = "WHMCS 跳转至空购物车（商品可能缺货或已下架）",
            )
        }
        val finalUri = runCatching { URI(finalUrl) }.getOrNull()
        val finalPath = finalUri?.path.orEmpty().lowercase()
        val finalQuery = finalUri?.rawQuery.orEmpty().lowercase()
        val redirectedToStoreOrCatalog = finalLower.contains("/cart.php") ||
            finalLower.contains("/store") ||
            ((finalPath.isEmpty() || finalPath == "/" || finalPath.endsWith("/index.php")) &&
                !finalQuery.contains("a=") &&
                !finalQuery.contains("pid="))
        if (redirectedToStoreOrCatalog) {
            // Some WHMCS themes render a single-product Out-of-Stock notice on `/cart.php`
            // without keeping `pid=` in the URL and without listing a multi-product catalog.
            if (isSingleProductOutOfStockPage(cleanedDoc)) {
                return null
            }
            return StockEvaluation(
                status = RestockStockStatus.CHECK_ERROR,
                signal = "商品链接已跳转至目录页",
                errorMessage = "原套餐链接已跳转至商家商品目录页，未定位到指定套餐，已拦截误报",
            )
        }
        return null
    }

    private fun isWhmcsFriendlyProductUrl(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull()
        val rawPath = (uri?.path ?: url.substringBefore('?').substringBefore('#')).lowercase()
        val routePath = if (rawPath.contains("/store/")) {
            rawPath
        } else {
            val rpParam = extractQueryParam(uri?.rawQuery.orEmpty(), "rp")?.lowercase().orEmpty()
            if (rpParam.contains("/store/")) rpParam else return false
        }
        val marker = "/store/"
        val idx = routePath.indexOf(marker)
        if (idx < 0) return false
        val afterStore = routePath.substring(idx + marker.length).trim('/')
        if (afterStore.isEmpty()) return false
        val segments = afterStore.split('/').filter { it.isNotBlank() }
        if (segments.size < 2) return false
        if (segments.first() in WHMCS_NON_PRODUCT_STORE_SEGMENTS) return false
        if (segments.last() in WHMCS_NON_PRODUCT_STORE_SEGMENTS || segments.last() == "index.php") return false
        return true
    }

    private fun extractQueryParam(rawQuery: String, keyName: String): String? {
        if (rawQuery.isBlank()) return null
        for (pair in rawQuery.split('&')) {
            val eqIdx = pair.indexOf('=')
            if (eqIdx <= 0) continue
            val key = pair.substring(0, eqIdx)
            if (key.equals(keyName, ignoreCase = true)) {
                val rawValue = pair.substring(eqIdx + 1)
                return runCatching { URLDecoder.decode(rawValue, "UTF-8") }.getOrDefault(rawValue)
            }
        }
        return null
    }

    private fun isSingleProductOutOfStockPage(cleanedDoc: Document): Boolean {
        val body = cleanedDoc.body() ?: return false
        val hasOosNotice = findTopLevelOosBannerSignal(body) != null ||
            hasCustomSingleProductOosNotice(body)
        if (!hasOosNotice) return false
        val productCards = body.select("#products .product, .products .product, .package-list .package")
            .filterNot { isElementHidden(it) }
        val standaloneOrderButtons = body.select(".btn-order-now").filterNot { btn ->
            isElementHidden(btn) || productCards.any { card -> btn.parents().contains(card) }
        }
        val catalogProductCount = productCards.size + standaloneOrderButtons.size
        return catalogProductCount < 2
    }

    private fun hasCustomSingleProductOosNotice(body: Element): Boolean {
        val candidates = body.select(
            ".message-danger, .panel-danger, .alert-warning, .out-of-stock, .outofstock, .sold-out, h1, h2",
        )
        for (el in candidates) {
            if (isElementHidden(el)) continue
            val text = stripNegatedOutOfStockPhrases(el.text().trim())
            if (text.isEmpty() || text.length > 300) continue
            if (findFirstOutOfStockKeyword(text) != null) return true
            val count = extractExplicitStockCount(text)
            if (count != null && count.count == 0) return true
        }
        return false
    }

    private data class PurchaseCtaInspection(
        val enabledPurchaseButtons: List<String>,
        val disabledPurchaseButtons: List<String>,
    ) {
        val hasAnyPurchaseButton: Boolean
            get() = enabledPurchaseButtons.isNotEmpty() || disabledPurchaseButtons.isNotEmpty()
    }

    private fun inspectPurchaseButtons(root: Element): PurchaseCtaInspection {
        val enabled = mutableListOf<String>()
        val disabled = mutableListOf<String>()

        val candidates = root.select(
            "button, input[type=submit], input[type=button], a.btn, a.button, a[class*=btn], a[href*=cart.php?a=add], a[href*=checkout], [role=button]",
        )
        for (el in candidates) {
            if (isElementHidden(el)) continue
            val label = when {
                el.tagName().equals("input", ignoreCase = true) -> el.attr("value").trim()
                else -> el.text().trim()
            }.ifBlank { el.attr("aria-label").trim() }
            if (label.isBlank() || label.length > 60) continue

            val lower = label.lowercase()
            // Ignore non-checkout navigation actions such as "Continue Shopping" or "Back"
            if (IGNORED_BUTTON_PHRASES.any { lower.contains(it) }) continue

            val isOosButtonText = OOS_BUTTON_PHRASES.any { lower.contains(it) }
            val isPurchaseCta = PURCHASE_CTA_PHRASES.any { lower.contains(it) } ||
                el.id().equals("btnCompleteProductConfig", ignoreCase = true) ||
                el.id().equals("btnCheckout", ignoreCase = true) ||
                el.hasClass("btn-order-now") ||
                el.hasClass("order-button") ||
                ((lower == "continue" || lower == "继续" || lower == "下一步" || lower == "next step") &&
                    isSubmitInsideOrderForm(el))

            if (isOosButtonText) {
                disabled.add(label)
            } else if (isPurchaseCta) {
                if (isElementDisabled(el)) {
                    disabled.add(label)
                } else {
                    enabled.add(label)
                }
            }
        }

        return PurchaseCtaInspection(
            enabledPurchaseButtons = enabled,
            disabledPurchaseButtons = disabled,
        )
    }

    private fun isSubmitInsideOrderForm(el: Element): Boolean {
        val isSubmit = el.tagName().equals("button", ignoreCase = true) &&
            !el.attr("type").equals("button", ignoreCase = true) ||
            el.attr("type").equals("submit", ignoreCase = true)
        if (!isSubmit) return false
        var parent = el.parent()
        while (parent != null) {
            if (parent.tagName().equals("form", ignoreCase = true)) {
                val action = parent.attr("action").lowercase()
                val id = parent.id().lowercase()
                if (id.contains("configure") || id.contains("order") || id.contains("cart") ||
                    action.contains("cart") || action.contains("order") || action.contains("checkout") ||
                    parent.selectFirst("select[name=billingcycle], input[name=pid]") != null
                ) {
                    return true
                }
            }
            parent = parent.parent()
        }
        return false
    }

    private fun hasActiveOrderForm(root: Element): Boolean {
        val forms = root.select("form")
        for (form in forms) {
            if (isElementHidden(form)) continue
            val action = form.attr("action").lowercase()
            val id = form.id().lowercase()
            val classes = form.className().lowercase()
            val hasExplicitOrderInputs = form.select(
                "select[name=billingcycle], input[name=pid], input[name=hostname]",
            ).any { !isElementHidden(it) || it.attr("type").equals("hidden", ignoreCase = true) }

            if (!hasExplicitOrderInputs && isNonOrderUtilityForm(form, id, classes, action)) {
                continue
            }

            val isOrderForm = hasExplicitOrderInputs ||
                id.contains("configure") ||
                id.contains("order") ||
                id.contains("checkout") ||
                action.contains("cart") ||
                action.contains("order") ||
                action.contains("checkout")
            if (!isOrderForm) continue

            val submitButtons = form.select("button[type=submit], input[type=submit], button:not([type])")
            for (submitBtn in submitButtons) {
                if (isElementHidden(submitBtn) || isElementDisabled(submitBtn)) continue
                val label = when {
                    submitBtn.tagName().equals("input", ignoreCase = true) -> submitBtn.attr("value").trim()
                    else -> submitBtn.text().trim()
                }.ifBlank { submitBtn.attr("aria-label").trim() }.lowercase()
                if (label.isNotEmpty() && (
                        OOS_BUTTON_PHRASES.any { label.contains(it) } ||
                            IGNORED_BUTTON_PHRASES.any { label.contains(it) } ||
                            NON_ORDER_SUBMIT_LABELS.any { label == it || label.contains(it) }
                        )
                ) {
                    continue
                }
                return true
            }
        }
        return false
    }

    private fun isNonOrderUtilityForm(
        form: Element,
        idLower: String,
        classesLower: String,
        actionLower: String,
    ): Boolean {
        val combined = "$idLower $classesLower $actionLower"
        if (NON_ORDER_FORM_MARKER_REGEX.containsMatchIn(combined)) return true
        val hasPromoInput = form.selectFirst("input[name*=promo], input[name*=coupon], input[name*=discount]") != null
        val hasCurrencySelect = form.selectFirst("select[name=currency], input[name=currency]") != null
        val hasSearchInput = form.selectFirst("input[type=search], input[name=search], input[name=q]") != null
        if (hasPromoInput || hasCurrencySelect || hasSearchInput) return true
        if (actionLower.contains("domain=register") || actionLower.contains("domainchecker")) return true
        return false
    }

    private fun isElementDisabled(el: Element): Boolean {
        if (el.hasAttr("disabled")) return true
        if (el.attr("aria-disabled").equals("true", ignoreCase = true)) return true
        if (el.attr("data-disabled").equals("true", ignoreCase = true)) return true
        val classes = el.classNames().map { it.lowercase() }
        return classes.any { cls ->
            cls == "disabled" ||
                cls == "is-disabled" ||
                cls.contains("btn-disabled") ||
                cls.endsWith("--disabled") ||
                cls.endsWith("_disabled") ||
                cls == "pointer-events-none" ||
                cls.contains("unavailable") ||
                cls.contains("out-of-stock") ||
                cls.contains("sold-out")
        }
    }

    private fun isSingleElementHidden(el: Element): Boolean {
        if (el.tagName().equals("input", ignoreCase = true) &&
            el.attr("type").equals("hidden", ignoreCase = true)
        ) {
            return true
        }
        if (el.hasAttr("hidden")) return true
        if (el.attr("aria-hidden").equals("true", ignoreCase = true)) return true
        val style = WHITESPACE_REGEX.replace(el.attr("style").lowercase(), "")
        if (style.contains("display:none") || style.contains("visibility:hidden")) return true
        val classes = el.classNames().map { it.lowercase() }
        if ("d-none" in classes ||
            "hidden" in classes ||
            "hide" in classes ||
            "sr-only" in classes ||
            "visually-hidden" in classes ||
            "invisible" in classes
        ) {
            return true
        }
        if ("price__badge-sold-out" in classes && !hasAncestorWithClass(el, "price--sold-out")) {
            return true
        }
        return false
    }

    private fun hasAncestorWithClass(el: Element, classNameLower: String): Boolean {
        var parent = el.parent()
        var depth = 0
        while (parent != null && depth < 16) {
            if (parent.classNames().any { it.equals(classNameLower, ignoreCase = true) }) {
                return true
            }
            parent = parent.parent()
            depth++
        }
        return false
    }

    private fun isElementHidden(el: Element): Boolean {
        var current: Element? = el
        var depth = 0
        while (current != null && depth < 16) {
            if (isSingleElementHidden(current)) return true
            current = current.parent()
            depth++
        }
        return false
    }

    internal fun detectPanelType(
        resolvedUrl: String,
        finalUrl: String,
        doc: Document,
        rawHtml: String,
    ): MerchantPanelType {
        val urlPanel = detectPanelFromUrls(resolvedUrl, finalUrl)
        if (urlPanel != MerchantPanelType.GENERIC) return urlPanel

        val htmlLower = rawHtml.lowercase()
        val generator = doc.selectFirst("meta[name=generator]")?.attr("content").orEmpty().lowercase()

        return when {
            doc.selectFirst("#order-boxes, #order-standard_cart, #order-modern, #order-pure_comparison, #frmConfigureProduct") != null ||
                htmlLower.contains("whmcs") ||
                htmlLower.contains("templates/orderforms/") ||
                htmlLower.contains("cart.php?a=") ||
                generator.contains("whmcs") -> MerchantPanelType.WHMCS

            htmlLower.contains("virtfusion") ||
                doc.selectFirst(".vf-order, .vf-package, [data-virtfusion]") != null ||
                generator.contains("virtfusion") -> MerchantPanelType.VIRTFUSION

            htmlLower.contains("hostbill") ||
                doc.selectFirst(".hb-order, [data-hostbill]") != null ||
                htmlLower.contains("templates/orderpages/") -> MerchantPanelType.HOSTBILL

            htmlLower.contains("solusvm") ||
                htmlLower.contains("solus.io") ||
                htmlLower.contains("solusio") ||
                generator.contains("solus") -> MerchantPanelType.SOLUSVM

            else -> MerchantPanelType.GENERIC
        }
    }

    private fun detectPanelFromUrls(resolvedUrl: String, finalUrl: String): MerchantPanelType {
        val fromFinal = MerchantLinkDetector.inferPanelTypeFromUrl(finalUrl)
        if (fromFinal != MerchantPanelType.GENERIC) return fromFinal
        return MerchantLinkDetector.inferPanelTypeFromUrl(resolvedUrl)
    }

    internal fun extractProductTitle(doc: Document, url: String): String {
        val specificSelectors = listOf(
            ".product-info .product-title",
            ".product-info p.product-title",
            ".product-info strong",
            ".order-summary .product-name",
            ".summary-container .product-name",
            "#frmConfigureProduct .product-title",
            ".product_title",
            "[class*=product-title]",
            "[class*=product-name]",
            "[class*=plan-name]",
            ".package-name",
            "h1",
            "h2",
        )

        for (selector in specificSelectors) {
            for (el in doc.select(selector)) {
                if (isElementHidden(el)) continue
                val candidate = visibleElementText(el)
                val cleaned = cleanTitleCandidate(candidate)
                if (cleaned.isNotEmpty() && !isGenericHeading(cleaned)) {
                    return cleaned.take(96)
                }
            }
        }

        val ogTitle = doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim().orEmpty()
        val cleanedOg = cleanTitleCandidate(ogTitle)
        if (cleanedOg.isNotEmpty() && !isGenericHeading(cleanedOg)) {
            return cleanedOg.take(96)
        }

        val rawTitle = doc.title().trim()
        val cleanedDocTitle = cleanTitleCandidate(rawTitle)
        if (cleanedDocTitle.isNotEmpty() && !isGenericHeading(cleanedDocTitle)) {
            return cleanedDocTitle.take(96)
        }

        val host = runCatching { URI(url).host }.getOrNull()?.removePrefix("www.").orEmpty()
        return if (host.isNotBlank()) "$host VPS" else "VPS 商品监控"
    }

    internal fun extractPriceHint(doc: Document): String {
        val priceSelectors = listOf(
            "select[name=billingcycle] option[selected]",
            "select[name=billingcycle] option",
            "#producttotal .amt",
            "#producttotal",
            ".total-due-today .amt",
            ".product-pricing",
            ".price",
            "[class*=price]",
            ".order-summary",
        )

        for (selector in priceSelectors) {
            val elements = doc.select(selector)
            for (el in elements) {
                if (isElementHidden(el)) continue
                val text = el.text().trim()
                if (text.isBlank() || text.length > 180) continue
                val matched = matchPositivePriceInText(text)
                if (matched != null) return matched
            }
        }

        val bodyClone = (doc.body() ?: doc).clone()
        bodyClone.select(
            "script, style, noscript, template, svg, header, nav, footer, .navbar, .site-header, .site-footer",
        ).remove()
        pruneHiddenDescendants(bodyClone)
        val bodySample = bodyClone.text().take(3_000)
        return matchPositivePriceInText(bodySample).orEmpty()
    }

    private fun matchPositivePriceInText(text: String): String? {
        for (match in PRICE_REGEX.findAll(text)) {
            val amountRaw = match.groupValues[2].trim().ifEmpty { match.groupValues[4].trim() }
            val numeric = amountRaw.replace(",", "").toDoubleOrNull() ?: continue
            if (numeric <= 0.0) continue
            val formatted = formatPriceMatch(match)
            if (formatted != null) return formatted
        }
        return null
    }

    private fun formatPriceMatch(match: MatchResult): String? {
        val symbol = match.groupValues[1].trim()
        val amount = match.groupValues[2].trim().ifEmpty { match.groupValues[4].trim() }
        val currencyCode = match.groupValues[3].trim().ifEmpty { match.groupValues[5].trim() }
        val cycleRaw = match.groupValues[6].trim().lowercase()
        if (amount.isEmpty()) return null

        val prefix = when {
            symbol.isNotEmpty() -> if (symbol == "￥") "¥" else symbol
            currencyCode.equals("USD", ignoreCase = true) -> "$"
            currencyCode.equals("EUR", ignoreCase = true) -> "€"
            currencyCode.equals("GBP", ignoreCase = true) -> "£"
            currencyCode.equals("CNY", ignoreCase = true) || currencyCode.equals("RMB", ignoreCase = true) -> "¥"
            currencyCode.isNotEmpty() -> "$currencyCode "
            else -> ""
        }
        val suffix = when {
            cycleRaw.contains("annu") || cycleRaw.contains("year") || cycleRaw.contains("yr") || cycleRaw.contains("年") -> "/年"
            cycleRaw.contains("month") || cycleRaw.contains("mo") || cycleRaw.contains("月") -> "/月"
            cycleRaw.contains("quarter") || cycleRaw.contains("季") -> "/季"
            cycleRaw.contains("semi") || cycleRaw.contains("半年") -> "/半年"
            cycleRaw.contains("bienn") -> "/2年"
            cycleRaw.contains("trienn") -> "/3年"
            else -> ""
        }
        val codeSuffix = if (symbol.isNotEmpty() && currencyCode.isNotEmpty() && suffix.isEmpty()) {
            " ${currencyCode.uppercase()}"
        } else {
            ""
        }
        return "$prefix$amount$codeSuffix$suffix".trim()
    }

    private fun cleanTitleCandidate(raw: String): String {
        if (raw.isBlank()) return ""
        var cleaned = raw.replace(Regex("""\s+"""), " ").trim()
        for (suffixRegex in TITLE_NOISE_SUFFIXES) {
            cleaned = suffixRegex.replace(cleaned, "").trim()
        }
        return cleaned.trim('-', '|', '·', '—', ' ')
    }

    private fun isGenericHeading(text: String): Boolean {
        val lower = text.lowercase().trim()
        return lower in GENERIC_HEADINGS || lower.length <= 1
    }

    private data class StockCountMatch(
        val count: Int,
        val rawPhrase: String,
    )

    private fun extractStockCountFromStatusElements(root: Element): StockCountMatch? {
        var firstPositive: StockCountMatch? = null
        val statusEls = root.select(".qty, .stock-status, .availability, .product-status")
        for (el in statusEls) {
            if (isElementHidden(el)) continue
            val text = stripNegatedOutOfStockPhrases(visibleElementText(el))
            if (text.isEmpty() || text.length > 200) continue
            val matched = extractExplicitStockCount(text) ?: continue
            if (matched.count == 0) return matched
            if (firstPositive == null) firstPositive = matched
        }
        return firstPositive
    }

    private fun extractExplicitStockCount(text: String): StockCountMatch? {
        var firstPositive: StockCountMatch? = null
        for (regex in STOCK_COUNT_REGEXES) {
            for (match in regex.findAll(text)) {
                val rawDigits = match.groupValues.drop(1).firstOrNull { it.isNotEmpty() }
                    ?.replace(",", "")
                    ?: continue
                val number = rawDigits.toIntOrNull() ?: continue
                val candidate = StockCountMatch(count = number, rawPhrase = match.value.trim())
                if (number == 0) {
                    return candidate
                }
                if (firstPositive == null) {
                    firstPositive = candidate
                }
            }
        }
        return firstPositive
    }

    private fun findFirstOutOfStockKeyword(text: String): String? {
        for ((kw, boundaryRegex) in OUT_OF_STOCK_KEYWORD_MATCHERS) {
            val matched = if (boundaryRegex != null) {
                boundaryRegex.containsMatchIn(text)
            } else {
                text.contains(kw, ignoreCase = true)
            }
            if (matched) return kw
        }
        return null
    }

    private fun findFirstInStockKeyword(text: String): String? {
        val sanitized = stripNegatedInStockPhrases(text)
        for ((kw, boundaryRegex) in IN_STOCK_KEYWORD_MATCHERS) {
            val matched = if (boundaryRegex != null) {
                boundaryRegex.containsMatchIn(sanitized)
            } else {
                sanitized.contains(kw, ignoreCase = true)
            }
            if (matched) return kw
        }
        return null
    }

    private fun stripNegatedOutOfStockPhrases(text: String): String {
        var result = text
        for (neg in NEGATED_OOS_PHRASES) {
            result = result.replace(neg, "", ignoreCase = true)
        }
        return result
    }

    private fun stripNegatedInStockPhrases(text: String): String {
        var result = text
        for (neg in NEGATED_IN_STOCK_PHRASES) {
            result = result.replace(neg, "", ignoreCase = true)
        }
        return result
    }

    private fun parseCustomKeywords(raw: String): List<String> =
        raw.split(CUSTOM_KEYWORD_SPLIT_REGEX)
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    private fun pruneHiddenDescendants(root: Element) {
        val toRemove = ArrayList<Element>()
        for (el in root.allElements) {
            if (el === root) continue
            if (isSingleElementHidden(el)) {
                toRemove.add(el)
            }
        }
        for (el in toRemove) {
            if (el.parent() != null) {
                el.remove()
            }
        }
    }

    private fun pruneSelectableDropdownOptions(root: Element) {
        for (select in root.select("select")) {
            val options = select.select("option")
            if (options.isEmpty()) continue
            val hasSelectableNonOosOption = options.any { opt ->
                val optText = stripNegatedOutOfStockPhrases(opt.text().trim())
                optText.isNotEmpty() &&
                    !isElementDisabled(opt) &&
                    findFirstOutOfStockKeyword(optText) == null &&
                    (extractExplicitStockCount(optText)?.count ?: 1) > 0
            }
            if (hasSelectableNonOosOption) {
                select.remove()
            }
        }
    }

    private fun collectVisibleTextWithInputValues(
        root: Element?,
        excludeSelectableDropdownOos: Boolean = false,
    ): String {
        if (root == null) return ""
        val visibleClone = root.clone()
        pruneHiddenDescendants(visibleClone)
        if (excludeSelectableDropdownOos) {
            pruneSelectableDropdownOptions(visibleClone)
        }
        val sb = StringBuilder(visibleClone.text())
        for (input in visibleClone.select("input[type=submit], input[type=button]")) {
            val value = input.attr("value").trim()
            if (value.isNotEmpty()) {
                sb.append(' ').append(value)
            }
        }
        return sb.toString()
    }

    private fun isCloudflareChallenge(
        statusCode: Int,
        cfMitigatedHeader: String,
        body: String,
    ): Boolean {
        if (cfMitigatedHeader.trim().equals("challenge", ignoreCase = true)) return true
        val lower = body.lowercase()
        val titleText = extractNormalizedHtmlTitle(lower)

        val hasChallengePlatformOrchestration = lower.contains("cdn-cgi/challenge-platform") && (
            lower.contains("orchestrate/chl_page") ||
                lower.contains("orchestrate/chl_api") ||
                lower.contains("orchestrate/managed") ||
                lower.contains("orchestrate/jsch") ||
                lower.contains("/turnstile/if/")
            )
        val hasStrongInterstitialMarker = hasChallengePlatformOrchestration ||
            lower.contains("attention required! | cloudflare") ||
            lower.contains("<title>just a moment...</title>") ||
            lower.contains("<title>请稍候…</title>") ||
            lower.contains("<title>请稍候...</title>") ||
            lower.contains("<title>請稍候…</title>") ||
            lower.contains("<title>請稍候...</title>") ||
            titleText == "just a moment..." ||
            titleText == "请稍候…" ||
            titleText == "请稍候..." ||
            titleText == "請稍候…" ||
            titleText == "請稍候..." ||
            lower.contains("_cf_chl_opt") ||
            lower.contains("id=\"challenge-running\"") ||
            lower.contains("id='challenge-running'") ||
            lower.contains("id=\"cf-challenge-running\"") ||
            lower.contains("id='cf-challenge-running'") ||
            lower.contains("id=\"challenge-form\"") ||
            lower.contains("id='challenge-form'") ||
            lower.contains("id=\"challenge-stage\"") ||
            lower.contains("id='challenge-stage'") ||
            lower.contains("id=\"challenge-error-title\"") ||
            lower.contains("id='challenge-error-title'") ||
            lower.contains("checking if the site connection is secure") ||
            lower.contains("enable javascript and cookies to continue") ||
            (lower.contains("ddos-guard") && (lower.contains("checking your browser") || lower.contains("check.ddos-guard.net")))

        val hasTurnstileMarker = lower.contains("cf-turnstile") ||
            lower.contains("challenges.cloudflare.com/turnstile")
        val hasOrderFormMarkers = lower.contains("frmconfigureproduct") ||
            lower.contains("name=\"billingcycle\"") ||
            lower.contains("name='billingcycle'") ||
            lower.contains("btn-order-now")
        val hasChallengeTitle = titleText.contains("just a moment") ||
            titleText.contains("请稍候") ||
            titleText.contains("請稍候") ||
            titleText.contains("attention required") ||
            titleText.contains("security check") ||
            titleText.contains("安全验证") ||
            titleText.contains("安全驗證") ||
            titleText.contains("verify you are human") ||
            titleText.contains("cloudflare")
        val hasTurnstileInterstitialPhrase = lower.contains("verify you are human") ||
            lower.contains("just a moment") ||
            lower.contains("请稍候") ||
            lower.contains("請稍候") ||
            lower.contains("security check") ||
            lower.contains("安全验证") ||
            lower.contains("安全驗證") ||
            lower.contains("ray id")
        val hasStandaloneTurnstileGate = if (hasTurnstileMarker && !hasOrderFormMarkers) {
            if (hasChallengeTitle && hasTurnstileInterstitialPhrase) {
                true
            } else if (lower.contains("cf-turnstile")) {
                val hasNormalAppChrome = lower.contains("<nav") ||
                    lower.contains("type=\"password\"") ||
                    lower.contains("type='password'") ||
                    SPA_ROOT_ATTR_REGEX.containsMatchIn(lower)
                if (hasNormalAppChrome) {
                    false
                } else {
                    val visibleBodyText = extractVisibleBodyTextForChallengeCheck(lower)
                    visibleBodyText.isNotEmpty() &&
                        visibleBodyText.length <= 400 &&
                        (
                            visibleBodyText.contains("verify you are human") ||
                                visibleBodyText.contains("just a moment") ||
                                visibleBodyText.contains("请稍候") ||
                                visibleBodyText.contains("請稍候") ||
                                visibleBodyText.contains("checking if the site connection is secure") ||
                                visibleBodyText.contains("performing security verification") ||
                                visibleBodyText.contains("verify that you are not a robot")
                            )
                }
            } else {
                false
            }
        } else {
            false
        }

        if (statusCode == 200) {
            return hasStrongInterstitialMarker || hasStandaloneTurnstileGate
        }
        if (statusCode != 403 && statusCode != 503 && statusCode != 429) return false
        val hasNonPassiveChallengePlatform = lower.contains("cdn-cgi/challenge-platform") &&
            PASSIVE_CF_JSD_REGEX.replace(lower, "").contains("cdn-cgi/challenge-platform")
        return hasStrongInterstitialMarker ||
            hasStandaloneTurnstileGate ||
            hasNonPassiveChallengePlatform ||
            lower.contains("just a moment...") ||
            lower.contains("请稍候") ||
            lower.contains("請稍候") ||
            lower.contains("cf-turnstile") ||
            lower.contains("verify you are human")
    }

    private fun extractNormalizedHtmlTitle(lowerHtml: String): String {
        val raw = HTML_TITLE_REGEX.find(lowerHtml)?.groupValues?.getOrNull(1) ?: return ""
        return WHITESPACE_REGEX.replace(raw, " ").trim()
    }

    private fun extractVisibleBodyTextForChallengeCheck(lowerHtml: String): String {
        val bodySlice = HTML_BODY_REGEX.find(lowerHtml)?.groupValues?.getOrNull(1) ?: lowerHtml
        val noComments = HTML_COMMENT_REGEX.replace(bodySlice, " ")
        val noScripts = NON_VISIBLE_BLOCK_REGEX.replace(noComments, " ")
        val noTags = HTML_TAG_REGEX.replace(noScripts, " ")
        return WHITESPACE_REGEX.replace(noTags, " ").trim()
    }

    private fun readBoundedBody(response: okhttp3.Response): String {
        val body = response.body ?: return ""
        val source = body.source()
        source.request(MAX_BODY_BYTES)
        val buffer = source.buffer.clone()
        val byteCount = minOf(buffer.size, MAX_BODY_BYTES).toInt()
        if (byteCount <= 0) return ""
        val bytes = buffer.readByteArray(byteCount.toLong())
        val charset = resolveResponseCharset(body.contentType()?.charset(null), bytes)
        return String(bytes, charset)
    }

    private fun resolveResponseCharset(headerCharset: Charset?, bytes: ByteArray): Charset {
        if (headerCharset != null) {
            return normalizeChineseCharset(headerCharset)
        }
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return Charsets.UTF_8
        }
        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0xFE && b1 == 0xFF) return Charsets.UTF_16BE
            if (b0 == 0xFF && b1 == 0xFE) return Charsets.UTF_16LE
        }
        val sniffLen = minOf(bytes.size, CHARSET_SNIFF_BYTES)
        val asciiPrefix = String(bytes, 0, sniffLen, Charsets.ISO_8859_1)
        val metaCharset = META_CHARSET_REGEX.find(asciiPrefix)?.groupValues?.getOrNull(1)?.trim()
            ?: META_CONTENT_TYPE_CHARSET_REGEX.find(asciiPrefix)?.groupValues?.getOrNull(1)?.trim()
        if (!metaCharset.isNullOrEmpty()) {
            val resolved = resolveCharsetByName(metaCharset)
            if (resolved != null) return resolved
        }
        return Charsets.UTF_8
    }

    private fun normalizeChineseCharset(charset: Charset): Charset {
        val lower = charset.name().lowercase()
        return if (lower == "gb2312" || lower == "gbk" || lower == "x-gbk") {
            runCatching { Charset.forName("GB18030") }.getOrDefault(charset)
        } else {
            charset
        }
    }

    private fun resolveCharsetByName(rawName: String): Charset? {
        val cleaned = rawName.trim().trim('"', '\'')
        val mapped = when (cleaned.lowercase()) {
            "gb2312", "gbk", "gb_2312-80", "csgb2312", "x-gbk" -> "GB18030"
            else -> cleaned
        }
        return runCatching { Charset.forName(mapped) }.getOrNull()
            ?: runCatching { Charset.forName(cleaned) }.getOrNull()
    }

    companion object {
        private const val MAX_BODY_BYTES = 1_500_000L
        private const val CHARSET_SNIFF_BYTES = 4_096
        internal const val CF_HOST_CACHE_TTL_MILLIS = 6L * 60L * 60L * 1000L
        private const val MAX_CF_HOST_CACHE_ENTRIES = 128
        internal const val SPA_MAX_VISIBLE_TEXT_CHARS = 120
        internal const val SPA_DYNAMIC_SHELL_SIGNAL =
            "前端动态渲染页面 (SPA)，静态 HTML 未包含库存信息，可配置自定义关键词或监控直出页面"

        private const val SECONDARY_RECOMMENDATION_SELECTOR =
            ".related.products, .related-products, .upsells, .up-sells, .cross-sells, .product-recommendations, product-recommendations, [class*=related-product], [class*=recommended-product]"

        private val WHMCS_NON_PRODUCT_STORE_SEGMENTS = setOf(
            "cart", "view", "checkout", "order", "login", "account", "clientarea", "search",
        )

        private val META_CHARSET_REGEX = Regex(
            """<meta\b[^>]*\bcharset\s*=\s*["']?([A-Za-z0-9._-]+)["']?""",
            RegexOption.IGNORE_CASE,
        )
        private val META_CONTENT_TYPE_CHARSET_REGEX = Regex(
            """<meta\b[^>]*http-equiv\s*=\s*["']?content-type["']?[^>]*content\s*=\s*["'][^"']*charset\s*=\s*([A-Za-z0-9._-]+)""",
            RegexOption.IGNORE_CASE,
        )
        private val SERVER_PROVISION_PASSWORD_REGEX = Regex(
            """root_?pw|root_?pass|server_?pw|server_?pass|vps_?pass|os_?pass|instance_?pass""",
            RegexOption.IGNORE_CASE,
        )
        private val NON_ORDER_FORM_MARKER_REGEX = Regex(
            """\b(?:promo|coupon|discount|currency|search|login|signin|sign-in|register|signup|notify|waitlist|subscribe|newsletter|newsletter-form)\b""",
            RegexOption.IGNORE_CASE,
        )
        private val NON_ORDER_SUBMIT_LABELS = setOf(
            "apply",
            "validate",
            "validate code",
            "search",
            "subscribe",
            "notify",
            "notify me",
            "join waitlist",
            "应用",
            "验证",
            "搜索",
            "订阅",
            "到货通知",
            "补货通知",
        )

        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val HTML_TITLE_REGEX = Regex(
            """<title\b[^>]*>(.*?)</title>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val HTML_BODY_REGEX = Regex(
            """<body\b[^>]*>(.*?)</body>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val HTML_COMMENT_REGEX = Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL)
        private val NON_VISIBLE_BLOCK_REGEX = Regex(
            """<(script|style|noscript|template|svg)\b[^>]*>.*?</\1>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val HTML_TAG_REGEX = Regex("""<[^>]+>""")
        private val PASSIVE_CF_JSD_REGEX = Regex(
            """cdn-cgi/challenge-platform/(?:h/[a-z0-9_-]+/)?scripts/jsd(?:/[^\s"'<>]*)?""",
            RegexOption.IGNORE_CASE,
        )
        private val SPA_ROOT_ATTR_REGEX = Regex(
            """\bid\s*=\s*["'](?:app|root|__nuxt|__next|q-app|svelte|app-root)["']""",
            RegexOption.IGNORE_CASE,
        )

        private val CUSTOM_KEYWORD_SPLIT_REGEX = Regex("""[,，;；\n\r]+""")

        // Require either a leading currency symbol (groups 1..3) or trailing currency code (groups 4..5),
        // followed by an optional billing cycle (group 6). Uses ASCII `(?<![A-Za-z0-9_.])` (matching
        // Python parity for CJK prefixes like "仅10 USD/月") and supports thousands separators ($1,299.00).
        private val PRICE_REGEX = Regex(
            pattern = """(?:([\$€£¥￥])\s*((?:\d{1,3}(?:,\d{3})+|\d{1,6})(?:\.\d{1,2})?)(?:\s*(USD|EUR|GBP|CNY|RMB|HKD|JPY|CAD|AUD)(?![A-Za-z]))?|(?<![A-Za-z0-9_.])((?:\d{1,3}(?:,\d{3})+|\d{1,6})(?:\.\d{1,2})?)\s*(USD|EUR|GBP|CNY|RMB|HKD|JPY|CAD|AUD)(?![A-Za-z]))(?:\s*(?:/|per\s+)?(annually|annual|yearly|year|yr|monthly|month|mo|quarterly|quarter|semi-annually|biennially|triennially|年|月|季|半年)(?![A-Za-z]))?""",
            option = RegexOption.IGNORE_CASE,
        )

        private val LOGIN_URL_PATH_REGEX = Regex(
            """/(?:login|dologin\.php|signin|sign-in|auth/login|user/login)(?:[/?#]|$)""",
            RegexOption.IGNORE_CASE,
        )
        private val LOGIN_HEADING_REGEX = Regex(
            """\b(?:sign\s+in|log\s*in|client\s+login|member\s+login|authentication\s+required)\b|会员登录|用户登录|账号登录|请先登录""",
            RegexOption.IGNORE_CASE,
        )
        private val MAINTENANCE_REGEX = Regex(
            """\b(?:site\s+maintenance|under\s+maintenance|scheduled\s+maintenance|down\s+for\s+maintenance)\b|系统维护中|站点维护中|正在维护""",
            RegexOption.IGNORE_CASE,
        )
        private val DISCONTINUED_PRODUCT_REGEX = Regex(
            """\b(?:product\s+(?:is\s+)?(?:discontinued|unavailable|no\s+longer\s+available))\b|商品已下架|产品已下架|已停售""",
            RegexOption.IGNORE_CASE,
        )
        private val SOFT_NOT_FOUND_REGEX = Regex(
            """\b(?:404\s+not\s+found|page\s+not\s+found|product\s+not\s+found|invalid\s+product|product\s+does\s+not\s+exist|we\s+couldn['’]t\s+find)\b|商品不存在|产品不存在|页面不存在""",
            RegexOption.IGNORE_CASE,
        )
        private val WHMCS_PID_QUERY_REGEX = Regex("""[?&]pid=\d+""", RegexOption.IGNORE_CASE)
        private val EMPTY_CART_REGEX = Regex(
            """your\s+shopping\s+cart\s+is\s+empty|shopping\s+cart\s+is\s+empty|购物车为空|购物车是空的""",
            RegexOption.IGNORE_CASE,
        )

        private val STOCK_COUNT_REGEXES = listOf(
            Regex(
                """(?<![A-Za-z0-9_./,])((?:\d{1,3}(?:,\d{3})+|\d+))\s*(?:available|in\s+stock|left\s+in\s+stock|units?\s+available)\b(?!\s*(?:support|hours?|days?|months?|years?|ips?|ipv[46]|snapshots?|backups?|locations?|regions?|zones?|gb|tb|mb|gbps|mbps|cores?|vcpu))""",
                RegexOption.IGNORE_CASE,
            ),
            Regex(
                """(?<![A-Za-z0-9_])(?:available(?:\s+(?:stock|qty|quantity))?|stock(?:\s+(?:qty|quantity|count))?|remaining\s+(?:stock|qty|quantity)|qty\s+available|quantity\s+available)\s*[:：]\s*((?:\d{1,3}(?:,\d{3})+|\d+))(?![A-Za-z0-9_.,])""",
                RegexOption.IGNORE_CASE,
            ),
            // Bare Qty/Quantity only counts as stock when explicitly 0 (avoids cart order-form "Quantity: 1" false IN_STOCK)
            Regex(
                """(?<![A-Za-z0-9_])(?:qty|quantity)\s*[:：]\s*(0)(?![A-Za-z0-9_.,])""",
                RegexOption.IGNORE_CASE,
            ),
            // Explicit Chinese stock prefixes (库存/可用库存/剩余库存/可售) exclude non-stock units like 天/元/GB/%
            Regex(
                """(?:可用库存|剩余库存|库存|可售)\s*[:：]?\s*((?:\d{1,3}(?:,\d{3})+|\d+))(?!\s*(?:天|日|小时|时|分|分钟|秒|周|月|年|元|块|刀|美元|美金|港币|港元|欧元|英镑|日元|CNY|USD|EUR|GBP|GB|TB|MB|KB|GiB|TiB|MiB|G|M|T|%|次|张|折))\s*(?:台|件|个|份|席|名额)?""",
                RegexOption.IGNORE_CASE,
            ),
            // Generic "剩余/仅剩" must carry an explicit inventory unit (台/件/份/席/名额) and not be preceded by coupon/balance/traffic terms
            Regex(
                """(?<!余额|优惠券|折扣券|代金券|活动|倒计时|流量|带宽|时间|天数|免费备份)(?:剩余|仅剩)\s*[:：]?\s*((?:\d{1,3}(?:,\d{3})+|\d+))\s*(?:台|件|份|席|名额)(?!\s*(?:天|日|小时|元|GB|TB|MB|%|次|张))""",
            ),
            Regex(
                """(?<![A-Za-z0-9_./,%])((?:\d{1,3}(?:,\d{3})+|\d+))\s*(?:台|件|个|份|席|名额)?\s*(?:可用|可售)(?!\s*(?:区|区域|地区|ip|ipv4|ipv6|快照|备份|节点|机房|端口|内存|硬盘|带宽|流量|线|线路|地址|核心|cpu|gb|tb|mb|优惠码|优惠券))""",
                RegexOption.IGNORE_CASE,
            ),
        )

        private val OUT_OF_STOCK_KEYWORDS = listOf(
            "out of stock",
            "currently out of stock",
            "not in stock",
            "sold out",
            "no stock",
            "no nodes available",
            "currently unavailable",
            "temporarily unavailable",
            "out-of-stock",
            "sold-out",
            "notify me when available",
            "notify when available",
            "notify me when back in stock",
            "when back in stock",
            "back in stock notification",
            "back in stock alert",
            "when in stock",
            "暂时缺货",
            "已售罄",
            "已售完",
            "已售空",
            "已卖完",
            "已卖光",
            "已抢光",
            "已抢完",
            "库存不足",
            "库存为0",
            "库存为 0",
            "无库存",
            "暂无库存",
            "没有库存",
            "暂不可购买",
            "没有货",
            "暂无现货",
            "无现货",
            "没现货",
            "缺货",
            "售罄",
            "无货",
            "补货中",
            "到货通知",
        )

        private val NEGATED_OOS_PHRASES = listOf(
            "不缺货",
            "非缺货",
            "无缺货",
            "never out of stock",
            "not out of stock",
        )

        private val NEGATED_IN_STOCK_PHRASES = listOf(
            "not in stock",
            "when back in stock",
            "back in stock",
            "when in stock",
            "没有货",
            "暂没有货",
            "无现货",
            "暂无现货",
            "没现货",
            "没有现货",
            "非现货",
        )

        private val IN_STOCK_KEYWORDS = listOf(
            "in stock",
            "available now",
            "instant deployment",
            "现货",
            "有货",
            "库存充足",
        )

        private fun buildBoundaryMatcher(kw: String): Pair<String, Regex?> {
            val isAscii = kw.all { it.code < 128 }
            return if (isAscii) {
                kw to Regex("""(?<![A-Za-z0-9])${Regex.escape(kw)}(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
            } else {
                kw to null
            }
        }

        private val OUT_OF_STOCK_KEYWORD_MATCHERS: List<Pair<String, Regex?>> =
            OUT_OF_STOCK_KEYWORDS.map(::buildBoundaryMatcher)

        private val IN_STOCK_KEYWORD_MATCHERS: List<Pair<String, Regex?>> =
            IN_STOCK_KEYWORDS.map(::buildBoundaryMatcher)

        private val PURCHASE_CTA_PHRASES = listOf(
            "order now",
            "buy now",
            "add to cart",
            "configure",
            "checkout",
            "deploy now",
            "deploy server",
            "create server",
            "purchase",
            "立即购买",
            "立即订购",
            "立即抢购",
            "加入购物车",
            "立即下单",
            "去结账",
            "立即开通",
            "配置产品",
            "继续下单",
        )

        private val OOS_BUTTON_PHRASES = listOf(
            "out of stock",
            "sold out",
            "unavailable",
            "notify me",
            "waitlist",
            "缺货",
            "售罄",
            "无货",
            "已抢光",
            "已售完",
            "到货通知",
            "补货通知",
            "敬请期待",
        )

        private val IGNORED_BUTTON_PHRASES = listOf(
            "continue shopping",
            "back to store",
            "view cart",
            "继续购物",
            "返回商店",
            "登录",
            "sign in",
            "login",
            "register",
        )

        private val GENERIC_HEADINGS = setOf(
            "shopping cart",
            "cart",
            "configure",
            "checkout",
            "out of stock",
            "oops, there's a problem...",
            "oops, there's a problem",
            "client area",
            "order",
            "store",
            "购物车",
            "配置产品",
            "结账",
            "缺货",
            "产品列表",
        )

        private val TITLE_NOISE_SUFFIXES = listOf(
            Regex("""\s*[-|·—]\s*Shopping Cart.*$""", RegexOption.IGNORE_CASE),
            Regex("""\s*[-|·—]\s*Client Area.*$""", RegexOption.IGNORE_CASE),
            Regex("""\s*[-|·—]\s*WHMCS.*$""", RegexOption.IGNORE_CASE),
            Regex("""\s*[-|·—]\s*购物车.*$"""),
            Regex("""^Shopping Cart\s*[-|·—]\s*""", RegexOption.IGNORE_CASE),
        )

        fun createDefaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }
}
