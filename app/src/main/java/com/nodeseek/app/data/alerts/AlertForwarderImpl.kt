package com.nodeseek.app.data.alerts

import com.nodeseek.app.domain.alerts.AlertErrorSanitizer
import com.nodeseek.app.domain.alerts.AlertForwarder
import com.nodeseek.app.domain.alerts.AlertForwardingChannel
import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.alerts.AlertForwardingDiagnostics
import com.nodeseek.app.domain.alerts.AlertHttpRequestSpec
import com.nodeseek.app.domain.alerts.AlertUrlValidator
import com.nodeseek.app.domain.alerts.BarkFormatter
import com.nodeseek.app.domain.alerts.ChannelDeliveryDiagnostic
import com.nodeseek.app.domain.alerts.ChannelDeliveryResult
import com.nodeseek.app.domain.alerts.ForwardableAlertEvent
import com.nodeseek.app.domain.alerts.TelegramBotFormatter
import com.nodeseek.app.domain.alerts.TelegramBotProfile
import com.nodeseek.app.domain.alerts.TelegramDetectedChat
import com.nodeseek.app.domain.alerts.TelegramForwardConfig
import com.nodeseek.app.domain.alerts.TelegramNotificationType
import com.nodeseek.app.domain.alerts.WebhookFormatter
import com.nodeseek.app.domain.alerts.truncateUtf16Safe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Production [AlertForwarder] dispatching alerts to Telegram Bot, Bark, and Webhook endpoints
 * over an isolated cookie-free [OkHttpClient] (`CookieJar.NO_COOKIES`, redirects disabled,
 * cleared interceptors) so NodeSeek session cookies and forwarding secrets never leak.
 */
class AlertForwarderImpl(
    private val store: AlertForwardingStore,
    baseHttpClient: OkHttpClient,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val allowLoopbackTargets: Boolean = true,
    private val allowPrivateNetworkTargets: Boolean = true,
    private val dnsResolver: Dns = Dns.SYSTEM,
    private val shouldSuppressCloudHostedEvent: (ForwardableAlertEvent) -> Boolean = { false },
) : AlertForwarder {

    internal val httpClient: OkHttpClient = createIsolatedHttpClient(
        baseHttpClient = baseHttpClient,
        allowLoopbackTargets = allowLoopbackTargets,
        allowPrivateNetworkTargets = allowPrivateNetworkTargets,
        dnsResolver = dnsResolver,
    )

    override val configFlow: StateFlow<AlertForwardingConfig>
        get() = store.configFlow

    override val diagnosticsFlow: StateFlow<AlertForwardingDiagnostics>
        get() = store.diagnosticsFlow

    override suspend fun ensureLoaded(): AlertForwardingConfig = store.ensureLoaded()

    override suspend fun updateConfig(transform: (AlertForwardingConfig) -> AlertForwardingConfig) {
        store.updateConfig(transform)
    }

    override suspend fun clearDeliveryDiagnostics(channel: AlertForwardingChannel?) {
        store.clearDiagnostics(channel)
    }

    override suspend fun forward(event: ForwardableAlertEvent): List<ChannelDeliveryResult> {
        val config = runCatching { store.ensureLoaded() }.getOrElse { store.configFlow.value }
        if (!config.enabled) {
            return emptyList()
        }
        if (shouldSuppressCloudHostedEvent(event)) {
            return emptyList()
        }
        val includeTelegram = config.telegram.acceptsEvent(event, config.enabledEvents)
        val includeBark = config.bark.enabled && event.category in config.enabledEvents
        val includeWebhook = config.webhook.enabled && event.category in config.enabledEvents
        if (!includeTelegram && !includeBark && !includeWebhook) {
            return emptyList()
        }
        val results = dispatchToChannels(
            config = config,
            event = event,
            includeTelegram = includeTelegram,
            includeBark = includeBark,
            includeWebhook = includeWebhook,
        )
        recordDeliveryDiagnostics(
            results = results,
            event = event,
            isTest = false,
            config = config,
        )
        return results
    }

    override suspend fun sendTestAlert(): List<ChannelDeliveryResult> {
        val config = runCatching { store.ensureLoaded() }.getOrElse { store.configFlow.value }
        val testEvent = ForwardableAlertEvent.ProbeRecovered(
            panelName = "Anode 测试告警",
            serverName = "Demo-VPS",
            probeKey = "anode-test-probe",
            flagEmoji = "🚀",
            occurredAtEpochMillis = clockMillis(),
        )
        val results = dispatchToChannels(
            config = config,
            event = testEvent,
            includeTelegram = config.telegram.enabled,
            includeBark = config.bark.enabled,
            includeWebhook = config.webhook.enabled,
        )
        recordDeliveryDiagnostics(
            results = results,
            event = testEvent,
            isTest = true,
            config = config,
        )
        return results
    }

    override suspend fun verifyTelegramBot(
        botToken: String,
        apiBaseUrl: String,
    ): Result<TelegramBotProfile> = withContext(ioDispatcher) {
        try {
            val token = botToken.trim()
            if (!AlertUrlValidator.isValidTelegramBotToken(token)) {
                return@withContext Result.failure(
                    IllegalArgumentException("Telegram Bot Token 格式无效"),
                )
            }
            val url = TelegramBotFormatter.buildMethodUrl(
                botToken = token,
                method = "getMe",
                apiBaseUrl = apiBaseUrl,
                allowLoopback = allowLoopbackTargets,
                allowPrivateNetwork = allowPrivateNetworkTargets,
            ) ?: return@withContext Result.failure(
                IllegalArgumentException("Telegram Bot API 地址无效或被安全策略拦截"),
            )

            val request = Request.Builder()
                .url(url)
                .get()
                .build()
            val (status, isSuccessful, bodyStr) = executeRawRequest(request)
            val tgDraftForRedaction = TelegramForwardConfig(botToken = token, apiBaseUrl = apiBaseUrl)
            if (!isSuccessful) {
                val safeDetail = AlertErrorSanitizer.sanitizeErrorSummary(
                    rawMessage = extractErrorDetail(bodyStr) ?: "HTTP $status",
                    extraTelegramConfig = tgDraftForRedaction,
                ) ?: "HTTP $status"
                return@withContext Result.failure(IOException(safeDetail))
            }
            val root = runCatching { Json.parseToJsonElement(bodyStr).jsonObject }.getOrNull()
                ?: return@withContext Result.failure(IOException("Telegram getMe 响应格式无效"))
            val ok = root["ok"]?.jsonPrimitive?.booleanOrNull == true
            if (!ok) {
                val desc = AlertErrorSanitizer.sanitizeErrorSummary(
                    rawMessage = root["description"]?.jsonPrimitive?.contentOrNull
                        ?.takeIf { it.isNotBlank() }
                        ?: "Telegram API 返回失败",
                    extraTelegramConfig = tgDraftForRedaction,
                ) ?: "Telegram API 返回失败"
                return@withContext Result.failure(IOException(desc))
            }
            val resultObj = (root["result"] as? JsonObject)
                ?: return@withContext Result.failure(IOException("Telegram getMe 缺少 Bot 信息"))
            val botId = resultObj["id"]?.jsonPrimitive?.longOrNull
                ?: return@withContext Result.failure(IOException("Telegram getMe 缺少 Bot ID"))
            val username = resultObj["username"]?.jsonPrimitive?.contentOrNull
                ?.trim()
                .orEmpty()
                .removePrefix("@")
            val firstName = resultObj["first_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val lastName = resultObj["last_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val displayName = listOf(firstName, lastName)
                .filter { it.isNotEmpty() }
                .joinToString(" ")
                .ifBlank { username.ifBlank { "Telegram Bot" } }

            Result.success(
                TelegramBotProfile(
                    botId = botId,
                    username = username,
                    displayName = displayName,
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val safeMsg = AlertErrorSanitizer.sanitizeErrorSummary(
                rawMessage = t.message?.takeIf { it.isNotBlank() } ?: t::class.java.simpleName,
                extraTelegramConfig = TelegramForwardConfig(botToken = botToken.trim(), apiBaseUrl = apiBaseUrl),
            ) ?: t::class.java.simpleName
            Result.failure(IOException(safeMsg, t))
        }
    }

    override suspend fun detectTelegramChats(
        botToken: String,
        apiBaseUrl: String,
    ): Result<List<TelegramDetectedChat>> = withContext(ioDispatcher) {
        try {
            val token = botToken.trim()
            if (!AlertUrlValidator.isValidTelegramBotToken(token)) {
                return@withContext Result.failure(
                    IllegalArgumentException("Telegram Bot Token 格式无效"),
                )
            }
            val url = TelegramBotFormatter.buildMethodUrl(
                botToken = token,
                method = "getUpdates",
                apiBaseUrl = apiBaseUrl,
                allowLoopback = allowLoopbackTargets,
                allowPrivateNetwork = allowPrivateNetworkTargets,
            ) ?: return@withContext Result.failure(
                IllegalArgumentException("Telegram Bot API 地址无效或被安全策略拦截"),
            )

            val payloadJson = buildJsonObject {
                put("limit", 30)
                put("timeout", 0)
                put(
                    "allowed_updates",
                    buildJsonArray {
                        add(JsonPrimitive("message"))
                        add(JsonPrimitive("edited_message"))
                        add(JsonPrimitive("channel_post"))
                        add(JsonPrimitive("my_chat_member"))
                    },
                )
            }.toString()

            val request = Request.Builder()
                .url(url)
                .post(payloadJson.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val (status, isSuccessful, bodyStr) = executeRawRequest(request)
            val tgDraftForRedaction = TelegramForwardConfig(botToken = token, apiBaseUrl = apiBaseUrl)
            if (!isSuccessful) {
                val safeDetail = AlertErrorSanitizer.sanitizeErrorSummary(
                    rawMessage = extractErrorDetail(bodyStr) ?: "HTTP $status",
                    extraTelegramConfig = tgDraftForRedaction,
                ) ?: "HTTP $status"
                return@withContext Result.failure(IOException(safeDetail))
            }
            val root = runCatching { Json.parseToJsonElement(bodyStr).jsonObject }.getOrNull()
                ?: return@withContext Result.failure(IOException("Telegram getUpdates 响应格式无效"))
            val ok = root["ok"]?.jsonPrimitive?.booleanOrNull == true
            if (!ok) {
                val desc = AlertErrorSanitizer.sanitizeErrorSummary(
                    rawMessage = root["description"]?.jsonPrimitive?.contentOrNull
                        ?.takeIf { it.isNotBlank() }
                        ?: "Telegram getUpdates 返回失败",
                    extraTelegramConfig = tgDraftForRedaction,
                ) ?: "Telegram getUpdates 返回失败"
                return@withContext Result.failure(IOException(desc))
            }
            val updates = (root["result"] as? JsonArray) ?: JsonArray(emptyList())
            val sortedUpdates = updates.withIndex().sortedWith(
                compareByDescending<IndexedValue<JsonElement>> { indexed ->
                    (indexed.value as? JsonObject)
                        ?.get("update_id")
                        ?.jsonPrimitive
                        ?.longOrNull
                        ?: Long.MIN_VALUE
                }.thenByDescending { it.index },
            )

            val deduplicated = LinkedHashMap<Pair<String, Long?>, TelegramDetectedChat>()
            for (entry in sortedUpdates) {
                val updateObj = entry.value as? JsonObject ?: continue
                for (containerKey in TELEGRAM_UPDATE_CONTAINER_KEYS) {
                    val container = updateObj[containerKey] as? JsonObject ?: continue
                    val detected = parseDetectedChat(containerKey, container) ?: continue
                    val key = detected.chatId to detected.messageThreadId
                    if (!deduplicated.containsKey(key)) {
                        deduplicated[key] = detected
                    }
                }
            }
            Result.success(deduplicated.values.toList())
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val safeMsg = AlertErrorSanitizer.sanitizeErrorSummary(
                rawMessage = t.message?.takeIf { it.isNotBlank() } ?: t::class.java.simpleName,
                extraTelegramConfig = TelegramForwardConfig(botToken = botToken.trim(), apiBaseUrl = apiBaseUrl),
            ) ?: t::class.java.simpleName
            Result.failure(IOException(safeMsg, t))
        }
    }

    override suspend fun sendTelegramTestNotification(
        telegramConfig: TelegramForwardConfig?,
        sampleType: TelegramNotificationType?,
    ): ChannelDeliveryResult {
        val storedConfig = runCatching { store.ensureLoaded() }.getOrElse { store.configFlow.value }
        val resolvedConfig = (telegramConfig ?: storedConfig.telegram).copy(enabled = true)
        val event = sampleType?.sampleEvent(clockMillis())
            ?: ForwardableAlertEvent.ProbeRecovered(
                panelName = "Anode 测试通知",
                serverName = "Demo-VPS",
                probeKey = "anode-test-probe",
                flagEmoji = "🚀",
                occurredAtEpochMillis = clockMillis(),
            )
        val result = dispatchTelegram(
            telegramConfig = resolvedConfig,
            event = event,
            activeConfig = storedConfig,
        )
        recordDeliveryDiagnostics(
            results = listOf(result),
            event = event,
            isTest = true,
            config = storedConfig,
            extraTelegramConfig = resolvedConfig,
        )
        return result
    }

    private fun parseDetectedChat(
        containerKey: String,
        container: JsonObject,
    ): TelegramDetectedChat? {
        val chatObj = container["chat"] as? JsonObject ?: return null
        val chatIdPrimitive = chatObj["id"]?.jsonPrimitive ?: return null
        val chatId = (chatIdPrimitive.longOrNull?.toString() ?: chatIdPrimitive.contentOrNull?.trim().orEmpty())
            .takeIf { it.isNotEmpty() }
            ?: return null

        val rawTitle = chatObj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val firstName = chatObj["first_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val lastName = chatObj["last_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val fullName = listOf(firstName, lastName).filter { it.isNotEmpty() }.joinToString(" ")
        val username = chatObj["username"]?.jsonPrimitive?.contentOrNull
            ?.trim()
            .orEmpty()
            .removePrefix("@")
        val title = when {
            rawTitle.isNotEmpty() -> rawTitle
            fullName.isNotEmpty() -> fullName
            username.isNotEmpty() -> "@$username"
            else -> "Chat $chatId"
        }
        val chatType = chatObj["type"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifBlank { "unknown" }

        val isTopicMessage = container["is_topic_message"]?.jsonPrimitive?.booleanOrNull
        val threadId = if (isTopicMessage == false) {
            null
        } else {
            container["message_thread_id"]?.jsonPrimitive?.longOrNull?.takeIf { it > 0L }
        }

        val previewRaw = when (containerKey) {
            "my_chat_member" -> {
                val status = (container["new_chat_member"] as? JsonObject)
                    ?.get("status")
                    ?.jsonPrimitive
                    ?.contentOrNull
                    ?.trim()
                    .orEmpty()
                if (status.isNotEmpty()) "机器人成员状态：$status" else ""
            }

            else -> {
                container["text"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    .ifBlank { container["caption"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty() }
                    .ifBlank {
                        (container["forum_topic_created"] as? JsonObject)
                            ?.get("name")
                            ?.jsonPrimitive
                            ?.contentOrNull
                            ?.trim()
                            ?.let { "话题：$it" }
                            .orEmpty()
                    }
            }
        }
        val preview = truncateUtf16Safe(
            previewRaw.replace(Regex("""\s+"""), " ").trim(),
            MAX_PREVIEW_LENGTH,
        )

        return TelegramDetectedChat(
            chatId = chatId,
            title = title,
            chatType = chatType,
            username = username,
            messageThreadId = threadId,
            lastMessagePreview = preview,
        )
    }

    private suspend fun dispatchTelegram(
        telegramConfig: TelegramForwardConfig,
        event: ForwardableAlertEvent,
        activeConfig: AlertForwardingConfig? = null,
    ): ChannelDeliveryResult {
        val spec = TelegramBotFormatter.buildRequest(
            config = telegramConfig,
            event = event,
            allowLoopback = allowLoopbackTargets,
            allowPrivateNetwork = allowPrivateNetworkTargets,
        )
        if (spec == null) {
            val error = when {
                !AlertUrlValidator.isValidTelegramBotToken(telegramConfig.botToken) ->
                    "Telegram Bot Token 无效"
                telegramConfig.chatId.trim().let { it.isEmpty() || it.any { ch -> ch.isWhitespace() || ch.isISOControl() } } ->
                    "Telegram Chat ID 无效"
                TelegramBotFormatter.normalizeApiBaseUrl(
                    rawBaseUrl = telegramConfig.apiBaseUrl,
                    allowLoopback = allowLoopbackTargets,
                    allowPrivateNetwork = allowPrivateNetworkTargets,
                ) == null ->
                    "Telegram Bot API 地址无效或被安全策略拦截"
                else ->
                    "Telegram Bot Token 或 Chat ID 无效"
            }
            return ChannelDeliveryResult(
                channelName = CHANNEL_TELEGRAM,
                success = false,
                errorMessage = error,
            )
        }
        return executeJsonPost(
            channelName = CHANNEL_TELEGRAM,
            spec = spec,
            validateTelegramOk = true,
            activeConfig = activeConfig,
            extraTelegramConfig = telegramConfig,
        )
    }

    private suspend fun dispatchToChannels(
        config: AlertForwardingConfig,
        event: ForwardableAlertEvent,
        includeTelegram: Boolean,
        includeBark: Boolean,
        includeWebhook: Boolean,
    ): List<ChannelDeliveryResult> = coroutineScope {
        val jobs = buildList {
            if (includeTelegram) {
                add(
                    async {
                        dispatchTelegram(
                            telegramConfig = config.telegram,
                            event = event,
                            activeConfig = config,
                        )
                    },
                )
            }
            if (includeBark) {
                add(
                    async {
                        val spec = BarkFormatter.buildRequest(
                            config = config.bark,
                            event = event,
                            allowLoopback = allowLoopbackTargets,
                            allowPrivateNetwork = allowPrivateNetworkTargets,
                        )
                        if (spec == null) {
                            ChannelDeliveryResult(
                                channelName = CHANNEL_BARK,
                                success = false,
                                errorMessage = "Bark 服务器 URL 或 Device Key 无效",
                            )
                        } else {
                            executeJsonPost(
                                channelName = CHANNEL_BARK,
                                spec = spec,
                                validateTelegramOk = false,
                                validateBarkOk = true,
                                activeConfig = config,
                            )
                        }
                    },
                )
            }
            if (includeWebhook) {
                add(
                    async {
                        val spec = WebhookFormatter.buildRequest(
                            config = config.webhook,
                            event = event,
                            allowLoopback = allowLoopbackTargets,
                            allowPrivateNetwork = allowPrivateNetworkTargets,
                        )
                        if (spec == null) {
                            ChannelDeliveryResult(
                                channelName = CHANNEL_WEBHOOK,
                                success = false,
                                errorMessage = "Webhook URL 必须是有效的 http/https 地址",
                            )
                        } else {
                            executeJsonPost(
                                channelName = CHANNEL_WEBHOOK,
                                spec = spec,
                                validateTelegramOk = false,
                                activeConfig = config,
                            )
                        }
                    },
                )
            }
        }
        jobs.awaitAll()
    }

    private suspend fun recordDeliveryDiagnostics(
        results: List<ChannelDeliveryResult>,
        event: ForwardableAlertEvent,
        isTest: Boolean,
        config: AlertForwardingConfig,
        extraTelegramConfig: TelegramForwardConfig? = null,
    ) {
        if (results.isEmpty()) return
        val recordedAt = clockMillis().coerceAtLeast(1L)
        val eventLabel = AlertErrorSanitizer.buildDiagnosticEventLabel(
            event = event,
            isTest = isTest,
        )
        try {
            store.updateDiagnostics { current ->
                var updated = current
                for (result in results) {
                    val channel = AlertForwardingChannel.fromChannelName(result.channelName) ?: continue
                    val existing = updated.forChannel(channel)
                    val nextDiag = if (result.success) {
                        ChannelDeliveryDiagnostic(
                            lastSuccessAtEpochMillis = maxOf(existing.lastSuccessAtEpochMillis, recordedAt),
                            lastFailureAtEpochMillis = existing.lastFailureAtEpochMillis,
                            lastErrorSummary = if (recordedAt >= existing.lastFailureAtEpochMillis) {
                                null
                            } else {
                                existing.lastErrorSummary
                            },
                            lastEventTitleOrType = eventLabel,
                        )
                    } else {
                        val sanitizedError = AlertErrorSanitizer.sanitizeErrorSummary(
                            rawMessage = result.errorMessage
                                ?: result.httpStatus?.let { "HTTP $it" }
                                ?: "推送失败",
                            config = config,
                            extraTelegramConfig = extraTelegramConfig,
                        ) ?: "推送失败"
                        ChannelDeliveryDiagnostic(
                            lastSuccessAtEpochMillis = existing.lastSuccessAtEpochMillis,
                            lastFailureAtEpochMillis = maxOf(existing.lastFailureAtEpochMillis, recordedAt),
                            lastErrorSummary = sanitizedError,
                            lastEventTitleOrType = eventLabel,
                        )
                    }
                    updated = updated.withChannel(channel, nextDiag)
                }
                updated
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Persisting delivery diagnostics must never disrupt external alert delivery.
        }
    }

    private suspend fun executeRawRequest(request: Request): Triple<Int, Boolean, String> {
        val call = httpClient.newCall(request)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                runCatching { call.cancel() }
            }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (!cont.isCompleted) {
                            cont.resumeWithException(e)
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.use { resp ->
                            val code = resp.code
                            val ok = resp.isSuccessful
                            val body = runCatching { resp.body.string() }.getOrDefault("")
                            if (!cont.isCompleted) {
                                cont.resume(Triple(code, ok, body))
                            }
                        }
                    }
                },
            )
        }
    }

    private suspend fun executeJsonPost(
        channelName: String,
        spec: AlertHttpRequestSpec,
        validateTelegramOk: Boolean,
        validateBarkOk: Boolean = false,
        activeConfig: AlertForwardingConfig? = null,
        extraTelegramConfig: TelegramForwardConfig? = null,
    ): ChannelDeliveryResult = withContext(ioDispatcher) {
        fun sanitize(raw: String?): String? = AlertErrorSanitizer.sanitizeErrorSummary(
            rawMessage = raw,
            config = activeConfig,
            extraTelegramConfig = extraTelegramConfig,
        )
        try {
            val builder = Request.Builder()
                .url(spec.url)
                .post(spec.jsonBody.toRequestBody(JSON_MEDIA_TYPE))
            spec.headers.forEach { (k, v) ->
                builder.header(k, v)
            }
            val (status, isSuccessful, bodyStr) = executeRawRequest(builder.build())
            if (!isSuccessful) {
                return@withContext ChannelDeliveryResult(
                    channelName = channelName,
                    success = false,
                    httpStatus = status,
                    errorMessage = sanitize(extractErrorDetail(bodyStr)) ?: "HTTP $status",
                )
            }
            if (validateTelegramOk && bodyStr.isNotBlank()) {
                val obj = runCatching { Json.parseToJsonElement(bodyStr).jsonObject }.getOrNull()
                val okFlag = obj?.get("ok")?.jsonPrimitive?.booleanOrNull
                if (okFlag == false) {
                    val desc = sanitize(
                        obj["description"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                    ) ?: "Telegram API 返回失败"
                    return@withContext ChannelDeliveryResult(
                        channelName = channelName,
                        success = false,
                        httpStatus = status,
                        errorMessage = desc,
                    )
                }
            }
            if (validateBarkOk && bodyStr.isNotBlank()) {
                val obj = runCatching { Json.parseToJsonElement(bodyStr).jsonObject }.getOrNull()
                val barkCode = obj?.get("code")?.jsonPrimitive?.intOrNull
                if (barkCode != null && barkCode != 200) {
                    val msg = sanitize(
                        obj["message"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                    ) ?: "Bark API 返回错误码 $barkCode"
                    return@withContext ChannelDeliveryResult(
                        channelName = channelName,
                        success = false,
                        httpStatus = status,
                        errorMessage = msg,
                    )
                }
            }
            ChannelDeliveryResult(
                channelName = channelName,
                success = true,
                httpStatus = status,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            ChannelDeliveryResult(
                channelName = channelName,
                success = false,
                errorMessage = sanitize(t.message?.takeIf { it.isNotBlank() }) ?: t::class.java.simpleName,
            )
        }
    }

    private fun extractErrorDetail(body: String): String? {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return null
        val jsonDetail = runCatching {
            val obj = Json.parseToJsonElement(trimmed).jsonObject
            obj["description"]?.jsonPrimitive?.contentOrNull
                ?: obj["message"]?.jsonPrimitive?.contentOrNull
                ?: obj["error"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()
        return jsonDetail?.takeIf { it.isNotBlank() } ?: trimmed.take(120)
    }

    companion object {
        const val CHANNEL_TELEGRAM = "Telegram Bot"
        const val CHANNEL_BARK = "Bark"
        const val CHANNEL_WEBHOOK = "Webhook"
        private const val MAX_PREVIEW_LENGTH = 120
        private val TELEGRAM_UPDATE_CONTAINER_KEYS = listOf(
            "message",
            "edited_message",
            "channel_post",
            "my_chat_member",
        )
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun createIsolatedHttpClient(
            baseHttpClient: OkHttpClient,
            allowLoopbackTargets: Boolean = true,
            allowPrivateNetworkTargets: Boolean = true,
            dnsResolver: Dns = Dns.SYSTEM,
        ): OkHttpClient =
            baseHttpClient.newBuilder()
                .cookieJar(CookieJar.NO_COOKIES)
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .callTimeout(10, TimeUnit.SECONDS)
                .apply {
                    interceptors().clear()
                    networkInterceptors().clear()
                    dns(
                        Dns { hostname ->
                            val resolved = dnsResolver.lookup(hostname)
                            if (
                                resolved.any { addr ->
                                    AlertUrlValidator.isIpAddressBlocked(
                                        address = addr,
                                        allowLoopback = allowLoopbackTargets,
                                        allowPrivateNetwork = allowPrivateNetworkTargets,
                                    )
                                }
                            ) {
                                throw UnknownHostException("Blocked non-public alert target host: $hostname")
                            }
                            resolved
                        },
                    )
                }
                .build()
    }
}
