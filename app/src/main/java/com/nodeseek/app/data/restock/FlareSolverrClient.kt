package com.nodeseek.app.data.restock

import com.nodeseek.app.domain.restock.FlareSolverrConfig
import com.nodeseek.app.domain.restock.FlareSolverrPingResult
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Outcome of a single FlareSolverr `request.get` solve attempt.
 */
sealed interface FlareSolverrOutcome {
    /**
     * Challenge solved (or page simply fetched); [html] is the rendered page content
     * ready for [StockPageAnalyzer.analyzeHtml], and [httpStatusCode] carries the
     * upstream target HTTP status reported by FlareSolverr (`solution.status`).
     */
    data class Solved(
        val html: String,
        val finalUrl: String,
        val userAgent: String,
        val httpStatusCode: Int = 200,
    ) : FlareSolverrOutcome

    data class Failure(
        val reason: String,
        val isTransient: Boolean,
        val isUnreachable: Boolean = false,
    ) : FlareSolverrOutcome
}

/**
 * Minimal JSON client for a self-hosted FlareSolverr instance (`POST {base}/v1`).
 *
 * The app never re-uses `cf_clearance` cookies on-device: clearance is bound to the
 * solving browser's User-Agent + egress IP, so only the solved HTML returned by the
 * service is consumed and handed to [StockPageAnalyzer.analyzeHtml].
 */
class FlareSolverrClient(
    private val httpClient: OkHttpClient = createDefaultHttpClient(),
    maxConcurrentSolves: Int = DEFAULT_MAX_CONCURRENT_SOLVES,
) {

    private val solveSemaphore = Semaphore(maxConcurrentSolves.coerceAtLeast(1))

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        encodeDefaults = false
        prettyPrint = false
    }

    /**
     * Solves (or fetches) [targetUrl] via `request.get` using the user's FlareSolverr
     * endpoint from [config]. Concurrent solves are serialized via [solveSemaphore] so
     * multi-watch checks do not overwhelm self-hosted Chromium instances, and the per-call
     * OkHttp client widens both read and total call timeouts to `maxTimeout + margin`.
     */
    suspend fun requestGet(
        config: FlareSolverrConfig,
        targetUrl: String,
    ): FlareSolverrOutcome = withContext(Dispatchers.IO) {
        val normalized = config.normalized()
        val base = normalized.normalizedBaseUrl
        if (base.isBlank()) {
            val reason = if (config.baseUrl.isBlank()) {
                "FlareSolverr 地址未配置"
            } else {
                "FlareSolverr 地址格式无效，请使用 http:// 或 https:// 地址"
            }
            return@withContext FlareSolverrOutcome.Failure(
                reason = reason,
                isTransient = false,
            )
        }

        val cleanTargetUrl = targetUrl.trim()
        if (!cleanTargetUrl.startsWith("http://", ignoreCase = true) &&
            !cleanTargetUrl.startsWith("https://", ignoreCase = true)
        ) {
            return@withContext FlareSolverrOutcome.Failure(
                reason = "目标商品链接仅支持 http:// 或 https:// 协议",
                isTransient = false,
            )
        }

        val timeoutMs = normalized.maxTimeoutMillis.toLong()
        val readTimeoutMs = timeoutMs + READ_TIMEOUT_MARGIN_MILLIS
        val callTimeoutMs = readTimeoutMs + CALL_TIMEOUT_EXTRA_MILLIS

        val payload = json.encodeToString(
            FlareSolverrRequestPayload(
                cmd = CMD_REQUEST_GET,
                url = cleanTargetUrl,
                maxTimeout = timeoutMs,
            ),
        )

        val callClient = httpClient.newBuilder()
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        solveSemaphore.withPermit {
            when (val result = executeCommand(callClient, base, payload)) {
                is CommandResult.Rejected -> FlareSolverrOutcome.Failure(
                    reason = result.reason,
                    isTransient = result.isTransient,
                    isUnreachable = result.isUnreachable,
                )
                is CommandResult.Ok -> {
                    val solution = result.solution
                    if (solution == null) {
                        FlareSolverrOutcome.Failure(
                            reason = "FlareSolverr 响应缺少 solution",
                            isTransient = false,
                        )
                    } else if (solution.response.isBlank()) {
                        FlareSolverrOutcome.Failure(
                            reason = "FlareSolverr 返回了空页面",
                            isTransient = false,
                        )
                    } else {
                        FlareSolverrOutcome.Solved(
                            html = solution.response,
                            finalUrl = solution.url.ifBlank { cleanTargetUrl },
                            userAgent = solution.userAgent,
                            httpStatusCode = solution.status.takeIf { it > 0 } ?: 200,
                        )
                    }
                }
            }
        }
    }

    /**
     * Fast connectivity probe (`sessions.list`) returning structured diagnostics for the
     * Settings UI test button without risking an 85-second hang on unresponsive endpoints.
     */
    suspend fun pingDetailed(config: FlareSolverrConfig): FlareSolverrPingResult = withContext(Dispatchers.IO) {
        val base = config.normalizedBaseUrl
        if (base.isBlank()) {
            val detail = if (config.baseUrl.isBlank()) {
                "请先填写 FlareSolverr 服务地址"
            } else {
                "FlareSolverr 地址格式无效，请使用 http:// 或 https:// 地址"
            }
            return@withContext FlareSolverrPingResult(ok = false, detail = detail)
        }
        val payload = json.encodeToString(FlareSolverrRequestPayload(cmd = CMD_SESSIONS_LIST))
        val pingClient = httpClient.newBuilder()
            .connectTimeout(PING_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(PING_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(PING_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(PING_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        when (val result = executeCommand(pingClient, base, payload)) {
            is CommandResult.Ok -> FlareSolverrPingResult(
                ok = true,
                detail = "FlareSolverr 连接成功，CF 盾自动突破已就绪",
            )
            is CommandResult.Rejected -> FlareSolverrPingResult(
                ok = false,
                detail = result.reason,
            )
        }
    }

    /**
     * Cheap connectivity probe (`sessions.list`) used by callers that only need a boolean result.
     */
    suspend fun ping(config: FlareSolverrConfig): Boolean = pingDetailed(config).ok

    /**
     * Raw command transport result: [Ok] means FlareSolverr answered `status=ok`
     * (solution may legitimately be absent for commands like `sessions.list`).
     */
    private sealed interface CommandResult {
        data class Ok(val solution: FlareSolverrSolution?, val message: String) : CommandResult
        data class Rejected(
            val reason: String,
            val isTransient: Boolean,
            val isUnreachable: Boolean = false,
        ) : CommandResult
    }

    private suspend fun executeCommand(
        client: OkHttpClient,
        base: String,
        payloadJson: String,
    ): CommandResult {
        val request = try {
            val parsedUrl = "$base/v1".toHttpUrlOrNull()
                ?: return CommandResult.Rejected(
                    reason = "FlareSolverr 地址无效：$base",
                    isTransient = false,
                )
            val hasBasicAuth = parsedUrl.username.isNotEmpty() || parsedUrl.password.isNotEmpty()
            val sanitizedUrl = if (hasBasicAuth) {
                parsedUrl.newBuilder().username("").password("").build()
            } else {
                parsedUrl
            }
            Request.Builder()
                .url(sanitizedUrl)
                .post(payloadJson.toRequestBody("application/json".toMediaType()))
                .header("Accept", "application/json")
                .apply {
                    if (hasBasicAuth) {
                        header("Authorization", Credentials.basic(parsedUrl.username, parsedUrl.password))
                    }
                }
                .build()
        } catch (t: Throwable) {
            return CommandResult.Rejected(
                reason = "FlareSolverr 地址无效：${t.message ?: base}",
                isTransient = false,
            )
        }

        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!continuation.isActive) return
                    continuation.resume(
                        CommandResult.Rejected(
                            reason = "FlareSolverr 服务不可达：${e.message?.take(80) ?: "网络连接失败"}",
                            isTransient = true,
                            isUnreachable = true,
                        ),
                    )
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use { resp ->
                            val statusCode = resp.code
                            val bounded = readBoundedResponseBody(resp)
                            val rawBody = bounded.text
                            if (statusCode != 200) {
                                val errorDetail = extractErrorDetail(rawBody)
                                if (errorDetail != null) {
                                    val (reason, isTransient) = formatFlareSolverrError(errorDetail, statusCode)
                                    CommandResult.Rejected(
                                        reason = reason,
                                        isTransient = isTransient,
                                    )
                                } else if (statusCode in REDIRECT_STATUS_CODES) {
                                    CommandResult.Rejected(
                                        reason = "FlareSolverr 地址发生重定向 (HTTP $statusCode)，请检查是否应使用 https:// 或正确服务路径",
                                        isTransient = false,
                                    )
                                } else {
                                    CommandResult.Rejected(
                                        reason = "FlareSolverr 服务响应 HTTP $statusCode",
                                        isTransient = statusCode in 500..599 || statusCode == 429,
                                    )
                                }
                            } else {
                                val decoded = runCatching {
                                    json.decodeFromString<FlareSolverrResponse>(rawBody)
                                }.getOrNull()
                                if (decoded == null) {
                                    if (bounded.truncated) {
                                        CommandResult.Rejected(
                                            reason = "FlareSolverr 返回页面过大（超过 2.5MB 上限，响应已截断），无法解析",
                                            isTransient = false,
                                        )
                                    } else {
                                        val errorDetail = extractErrorDetail(rawBody)
                                        if (errorDetail != null) {
                                            val (reason, isTransient) = formatFlareSolverrError(errorDetail, statusCode)
                                            CommandResult.Rejected(reason = reason, isTransient = isTransient)
                                        } else {
                                            CommandResult.Rejected(
                                                reason = "FlareSolverr 响应解析失败",
                                                isTransient = true,
                                            )
                                        }
                                    }
                                } else if (!decoded.status.equals("ok", ignoreCase = true)) {
                                    val rawReason = decoded.message
                                        .ifBlank { decoded.detail }
                                        .ifBlank { decoded.error }
                                        .ifBlank { "FlareSolverr 未能解开验证" }
                                    val (reason, isTransient) = formatFlareSolverrError(rawReason, statusCode)
                                    CommandResult.Rejected(
                                        reason = reason,
                                        isTransient = isTransient,
                                    )
                                } else {
                                    CommandResult.Ok(
                                        solution = decoded.solution,
                                        message = decoded.message,
                                    )
                                }
                            }
                        }
                    } catch (c: CancellationException) {
                        throw c
                    } catch (e: IOException) {
                        CommandResult.Rejected(
                            reason = "FlareSolverr 服务不可达：${e.message?.take(80) ?: "网络连接失败"}",
                            isTransient = true,
                            isUnreachable = true,
                        )
                    } catch (t: Throwable) {
                        CommandResult.Rejected(
                            reason = "FlareSolverr 调用异常：${t.message?.take(80) ?: "未知错误"}",
                            isTransient = false,
                        )
                    }
                    if (continuation.isActive) {
                        continuation.resume(result)
                    }
                }
            })
        }
    }

    private data class BoundedResponseBody(
        val text: String,
        val truncated: Boolean,
    )

    private fun readBoundedResponseBody(response: Response): BoundedResponseBody {
        val body = response.body ?: return BoundedResponseBody("", truncated = false)
        val source = body.source()
        source.request(MAX_RESPONSE_BYTES + 1L)
        val buffer = source.buffer.clone()
        val truncated = buffer.size > MAX_RESPONSE_BYTES
        val byteCount = minOf(buffer.size, MAX_RESPONSE_BYTES)
        val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
        return BoundedResponseBody(
            text = buffer.readString(byteCount, charset),
            truncated = truncated,
        )
    }

    private fun extractErrorDetail(rawBody: String): String? {
        if (rawBody.isBlank()) return null
        val obj = runCatching {
            json.parseToJsonElement(rawBody) as? JsonObject
        }.getOrNull() ?: return null
        for (key in ERROR_DETAIL_KEYS) {
            val value = (obj[key] as? JsonPrimitive)?.contentOrNull?.trim()
            if (!value.isNullOrEmpty()) return value
        }
        val status = (obj["status"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (status.equals("error", ignoreCase = true) || status.equals("warning", ignoreCase = true)) {
            return "FlareSolverr 未能解开验证"
        }
        return null
    }

    @Serializable
    private data class FlareSolverrRequestPayload(
        val cmd: String,
        val url: String? = null,
        val maxTimeout: Long? = null,
    )

    @Serializable
    private data class FlareSolverrSolution(
        val url: String = "",
        val status: Int = 0,
        val userAgent: String = "",
        val response: String = "",
    )

    @Serializable
    private data class FlareSolverrResponse(
        val status: String = "",
        val message: String = "",
        val detail: String = "",
        val error: String = "",
        val solution: FlareSolverrSolution? = null,
    )

    companion object {
        private const val CMD_REQUEST_GET = "request.get"
        private const val CMD_SESSIONS_LIST = "sessions.list"
        private const val DEFAULT_MAX_CONCURRENT_SOLVES = 1
        private const val READ_TIMEOUT_MARGIN_MILLIS = 25_000L
        private const val CALL_TIMEOUT_EXTRA_MILLIS = 15_000L
        private const val PING_CONNECT_TIMEOUT_SECONDS = 5L
        private const val PING_READ_TIMEOUT_SECONDS = 10L
        private const val PING_WRITE_TIMEOUT_SECONDS = 5L
        private const val PING_CALL_TIMEOUT_SECONDS = 12L
        private const val MAX_RESPONSE_BYTES = 2_500_000L
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
        private val ERROR_DETAIL_KEYS = listOf("message", "detail", "error")
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val OOM_WORD_REGEX = Regex("""\boom\b""")
        private val ERROR_PREFIX_REGEX = Regex(
            """^(?:error:\s*|error solving the challenge\.?\s*|message:\s*|unknown error:\s*)""",
            RegexOption.IGNORE_CASE,
        )

        internal fun formatFlareSolverrError(
            rawMessage: String,
            statusCode: Int,
        ): Pair<String, Boolean> {
            var cleaned = WHITESPACE_REGEX.replace(rawMessage, " ").trim()
            repeat(6) {
                val updated = ERROR_PREFIX_REGEX.replace(cleaned, "").trim()
                if (updated == cleaned) return@repeat
                cleaned = updated
            }
            if (cleaned.isBlank()) {
                cleaned = "FlareSolverr 未能解开验证"
            }
            // Classify against the FULL lowercased message before truncating the displayed summary,
            // so real root causes after verbose ChromeDriver/Selenium preambles are never lost.
            val low = cleaned.lowercase()
            val summary = cleaned.take(160)

            return when {
                low.contains("timeout after") ||
                    low.contains("maximum timeout") ||
                    low.contains("timed out") ||
                    low.contains("func_timeout") -> {
                    "FlareSolverr 解盾超时（$summary）：可能遇到强人机验证或托管机房 IP 受限，可调大超时预算、重建最新 FlareSolverr 容器或更换出口" to true
                }

                low.contains("cloudflare has blocked") ||
                    low.contains("ip is banned") ||
                    low.contains("access denied") -> {
                    "FlareSolverr 出口 IP 被 Cloudflare 拦截（$summary），建议更换托管节点或外部解盾服务" to false
                }

                low.contains("page crash") ||
                    low.contains("session deleted") ||
                    low.contains("cannot connect to chrome") ||
                    low.contains("chrome failed to start") ||
                    low.contains("devtoolsactiveport") ||
                    low.contains("chrome not reachable") ||
                    low.contains("target window already closed") ||
                    low.contains("out of memory") ||
                    OOM_WORD_REGEX.containsMatchIn(low) ||
                    low.contains("unable to connect to webdriver") ||
                    (low.contains("webdriver") && low.contains("crash")) -> {
                    "FlareSolverr 内置浏览器崩溃或内存不足（$summary），建议检查 VPS 可用内存并在托管向导重建容器" to true
                }

                low.contains("net::err_") ||
                    low.contains("err_name_not_resolved") ||
                    low.contains("err_connection_") ||
                    low.contains("err_ssl_") ||
                    low.contains("err_tunnel_") -> {
                    "FlareSolverr 访问目标站网络异常（$summary），请检查容器 DNS 与网络连通性" to true
                }

                low.contains("captcha") ||
                    low.contains("turnstile") ||
                    low.contains("could not bypass") ||
                    low.contains("challenge not solved") -> {
                    "FlareSolverr 无法自动通过人机验证（$summary）" to false
                }

                statusCode == 429 ||
                    (low.contains("pool") && (low.contains("saturated") || low.contains("busy") || low.contains("exhausted"))) -> {
                    "FlareSolverr 解盾队列繁忙（$summary），稍后将自动重试" to true
                }

                statusCode != 200 -> {
                    val isTransient = statusCode in 500..599 || statusCode == 429
                    "FlareSolverr (HTTP $statusCode)：$summary" to isTransient
                }

                else -> {
                    "FlareSolverr：$summary" to false
                }
            }
        }

        fun createDefaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(
                FlareSolverrConfig.DEFAULT_MAX_TIMEOUT_MILLIS.toLong() + READ_TIMEOUT_MARGIN_MILLIS,
                TimeUnit.MILLISECONDS,
            )
            .writeTimeout(10, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
