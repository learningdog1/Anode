package com.nodeseek.app.domain.alerts

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Strict secret redaction and length truncation for external alert forwarding error messages
 * and delivery diagnostic labels before persistence or UI display.
 *
 * Guarantees Telegram Bot Tokens (`bot<id>:<secret>` or `<id>:<secret>`), Bark device keys,
 * Webhook URL query parameters/secrets/userinfo/path tokens, custom auth headers, and OTP codes
 * are never written in plaintext to disk or surfaced in diagnostic UI banners.
 */
object AlertErrorSanitizer {

    const val MAX_ERROR_SUMMARY_LENGTH: Int = 160
    const val MAX_EVENT_LABEL_LENGTH: Int = 56
    private const val REDACTED = "***"

    private val TG_BOT_PATH_TOKEN_REGEX = Regex(
        """(?i)\bbot\d{4,}:[A-Za-z0-9_-]{4,}""",
    )
    private val TG_BARE_BOT_TOKEN_REGEX = Regex(
        """\b\d{5,15}:[A-Za-z0-9_-]{10,}\b""",
    )
    private val HTTP_URL_REGEX = Regex(
        """https?://[^\s"'<>]+""",
        RegexOption.IGNORE_CASE,
    )
    private val DISCORD_WEBHOOK_PATH_REGEX = Regex(
        """(/api/webhooks/\d+/)([^/\s?#]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val SLACK_WEBHOOK_PATH_REGEX = Regex(
        """(/services/)([^/\s?#]+/[^/\s?#]+/[^/\s?#]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val HOOK_TOKEN_PATH_REGEX = Regex(
        """(/(?:hook|hooks|webhook|webhooks)/)([A-Za-z0-9_-]{10,})""",
        RegexOption.IGNORE_CASE,
    )
    private val BARK_HOST_KEY_PATH_REGEX = Regex(
        """(https?://[^/\s]*?(?:day\.app|bark)[^/\s]*/)([A-Za-z0-9_-]{8,})(?=/|\?|#|$)""",
        RegexOption.IGNORE_CASE,
    )
    private val AUTH_HEADER_VALUE_REGEX = Regex(
        """(?i)\b(authorization\s*[:=]\s*(?:bearer|basic|token)\s+)[^\s,;'"<>]+""",
    )
    private val BEARER_TOKEN_REGEX = Regex(
        """(?i)\b(bearer\s+)[A-Za-z0-9._~+/=-]{6,}""",
    )
    private val COOKIE_HEADER_REGEX = Regex(
        """(?i)\b(cookie\s*[:=]\s*)[^\r\n]+""",
    )
    private val SENSITIVE_KV_REGEX = Regex(
        """(?i)("?(?:bot_?token|device_?key|access_?token|api_?key|apikey|webhook_?secret|x-anode-secret|secret_?value|secret|password|passwd|pwd|signature|sig|token|auth_?token)"?\s*[:=]\s*"?)([^"\s,}&'<>]{3,})("?)""",
    )
    private val QUERY_PARAM_VALUE_REGEX = Regex(
        """([?&][^=&#\s"'<>]+)=([^&#\s"'<>]*)""",
    )
    private val WHITESPACE_RUN_REGEX = Regex("""\s+""")

    private val COMMON_NON_SECRET_PATH_SEGMENTS = setOf(
        "api", "v1", "v2", "v3", "hook", "hooks", "webhook", "webhooks",
        "notify", "notification", "notifications", "alert", "alerts",
        "send", "push", "message", "messages", "event", "events",
        "robot", "bot", "services", "incoming", "sendmessage", "getme", "getupdates",
    )

    /**
     * Collects secret substrings from [config] and an optional draft [extraTelegramConfig]
     * for exact + URL-encoded scrubbing prior to pattern-based redaction.
     */
    fun collectKnownSecrets(
        config: AlertForwardingConfig? = null,
        extraTelegramConfig: TelegramForwardConfig? = null,
    ): Set<String> {
        val out = LinkedHashSet<String>()

        fun addSecret(raw: String?, minLength: Int = 4) {
            val clean = raw?.trim().orEmpty()
            if (clean.length < minLength) return
            out.add(clean)
            runCatching {
                val encoded = URLEncoder.encode(clean, StandardCharsets.UTF_8.name())
                if (encoded.length >= minLength) {
                    out.add(encoded)
                    out.add(encoded.replace("+", "%20"))
                }
            }
            runCatching {
                val decoded = URLDecoder.decode(clean, StandardCharsets.UTF_8.name()).trim()
                if (decoded.length >= minLength) {
                    out.add(decoded)
                }
            }
        }

        fun addTelegramSecrets(tg: TelegramForwardConfig?) {
            if (tg == null) return
            val token = tg.botToken.trim()
            if (token.isNotEmpty()) {
                addSecret(token, minLength = 4)
                addSecret("bot$token", minLength = 6)
                val colonIdx = token.indexOf(':')
                if (colonIdx > 0 && colonIdx < token.length - 1) {
                    addSecret(token.substring(colonIdx + 1), minLength = 5)
                }
            }
            addUrlEmbeddedSecrets(tg.apiBaseUrl, ::addSecret, scrubNonTrivialPathSegments = true)
        }

        addTelegramSecrets(config?.telegram)
        addTelegramSecrets(extraTelegramConfig)

        config?.bark?.let { bark ->
            addSecret(bark.deviceKey, minLength = 4)
            addUrlEmbeddedSecrets(bark.serverUrl, ::addSecret)
        }

        config?.webhook?.let { webhook ->
            addSecret(webhook.secretValue, minLength = 4)
            webhook.customHeaders.values.forEach { headerVal ->
                addSecret(headerVal, minLength = 4)
            }
            addUrlEmbeddedSecrets(webhook.url, ::addSecret, scrubNonTrivialPathSegments = true)
        }

        return out
    }

    /**
     * Sanitizes and truncates an error message so no forwarding credentials, tokens, keys,
     * or query secrets can ever leak into persisted diagnostics or user-facing summaries.
     */
    fun sanitizeErrorSummary(
        rawMessage: String?,
        config: AlertForwardingConfig? = null,
        extraTelegramConfig: TelegramForwardConfig? = null,
        extraSecrets: Collection<String> = emptyList(),
        maxLength: Int = MAX_ERROR_SUMMARY_LENGTH,
    ): String? {
        val raw = rawMessage?.trim().orEmpty()
        if (raw.isEmpty()) return null

        var text = raw

        // 1. Replace full configured webhook URL with scheme://host/*** before partial scrubbing
        config?.webhook?.url?.trim()?.takeIf { it.isNotEmpty() }?.let { rawWebhookUrl ->
            if (text.contains(rawWebhookUrl, ignoreCase = true)) {
                text = text.replace(rawWebhookUrl, summarizeUrlHostOnly(rawWebhookUrl), ignoreCase = true)
            }
        }

        // 2. Scrub all known configured + extra secret literals (longest first)
        val secrets = LinkedHashSet<String>()
        secrets.addAll(collectKnownSecrets(config = config, extraTelegramConfig = extraTelegramConfig))
        extraSecrets.forEach { s ->
            val clean = s.trim()
            if (clean.length >= 4) secrets.add(clean)
        }
        if (secrets.isNotEmpty()) {
            val orderedSecrets = secrets.sortedByDescending { it.length }
            for (secret in orderedSecrets) {
                if (text.contains(secret, ignoreCase = false)) {
                    text = text.replace(secret, REDACTED)
                }
            }
        }

        // 3. Pattern-based URL sanitization (userinfo, query values, fragments, known webhook paths)
        text = HTTP_URL_REGEX.replace(text) { match ->
            sanitizeUrlToken(match.value)
        }

        // 4. Pattern-based token / key / auth header scrubbing
        text = TG_BOT_PATH_TOKEN_REGEX.replace(text, "bot$REDACTED")
        text = TG_BARE_BOT_TOKEN_REGEX.replace(text, "$REDACTED:$REDACTED")
        text = AUTH_HEADER_VALUE_REGEX.replace(text) { mr -> "${mr.groupValues[1]}$REDACTED" }
        text = BEARER_TOKEN_REGEX.replace(text) { mr -> "${mr.groupValues[1]}$REDACTED" }
        text = COOKIE_HEADER_REGEX.replace(text) { mr -> "${mr.groupValues[1]}$REDACTED" }
        text = QUERY_PARAM_VALUE_REGEX.replace(text) { mr -> "${mr.groupValues[1]}=$REDACTED" }
        text = SENSITIVE_KV_REGEX.replace(text) { mr ->
            "${mr.groupValues[1]}$REDACTED${mr.groupValues[3]}"
        }

        // 5. Collapse control chars / newlines and bound length
        val normalized = normalizeSingleLine(text)
        if (normalized.isEmpty()) return null
        return truncateWithEllipsis(normalized, maxLength)
    }

    /**
     * Produces a concise, privacy-safe event title/type label for delivery diagnostics.
     * Deliberately omits sensitive payloads such as OTP verification codes and DM message previews.
     */
    fun buildDiagnosticEventLabel(
        event: ForwardableAlertEvent,
        isTest: Boolean = false,
        maxLength: Int = MAX_EVENT_LABEL_LENGTH,
    ): String {
        val raw = if (isTest) {
            "测试 · ${event.telegramType.displayName}"
        } else {
            when (event) {
                is ForwardableAlertEvent.SeekMailOtpFound ->
                    event.telegramType.displayName // Never persist OTP verification code!

                is ForwardableAlertEvent.DirectMessageReceived -> {
                    val peer = event.peerName.trim()
                    if (peer.isNotEmpty()) {
                        "${event.telegramType.displayName} · $peer"
                    } else {
                        event.telegramType.displayName
                    }
                }

                is ForwardableAlertEvent.ProbeOffline ->
                    "${event.telegramType.displayName} · ${event.serverName.trim()}"

                is ForwardableAlertEvent.ProbeRecovered ->
                    "${event.telegramType.displayName} · ${event.serverName.trim()}"

                is ForwardableAlertEvent.TrafficThreshold ->
                    "${event.telegramType.displayName} · ${event.serverName.trim()}"

                is ForwardableAlertEvent.AssetRenewalReminder ->
                    "${event.assetKindLabel.trim().ifBlank { event.telegramType.displayName }} · ${event.assetName.trim()}"

                is ForwardableAlertEvent.RestockAvailable ->
                    "${event.telegramType.displayName} · ${event.watchTitle.trim()}"

                is ForwardableAlertEvent.RadarKeywordHit ->
                    "${event.telegramType.displayName} · ${event.matchedKeyword.trim().ifBlank { event.topicTitle.trim() }}"

                is ForwardableAlertEvent.RadarTrackedReply ->
                    "${event.telegramType.displayName} · ${event.topicTitle.trim()}"

                is ForwardableAlertEvent.ForumReply ->
                    "${event.telegramType.displayName} · ${event.topicTitle.trim()}"

                is ForwardableAlertEvent.ForumMention ->
                    "${event.telegramType.displayName} · ${event.topicTitle.trim()}"

                is ForwardableAlertEvent.OverseasPromoAvailable ->
                    "${event.telegramType.displayName} · ${event.title.trim()}"

                is ForwardableAlertEvent.CommunityActivityPublished ->
                    "${event.telegramType.displayName} · ${event.title.trim()}"

                is ForwardableAlertEvent.SshBenchmarkCompleted ->
                    "${event.telegramType.displayName} · ${event.hostLabel.trim()}"
            }
        }
        return sanitizeEventLabel(raw, maxLength = maxLength)
    }

    fun sanitizeEventLabel(
        rawLabel: String?,
        maxLength: Int = MAX_EVENT_LABEL_LENGTH,
    ): String {
        val cleaned = sanitizeErrorSummary(
            rawMessage = rawLabel,
            maxLength = maxLength,
        ).orEmpty()
        return cleaned.trimEnd('·', ' ')
    }

    fun sanitizeDiagnostic(
        diagnostic: ChannelDeliveryDiagnostic,
        config: AlertForwardingConfig? = null,
        extraTelegramConfig: TelegramForwardConfig? = null,
    ): ChannelDeliveryDiagnostic {
        val safeSuccess = diagnostic.lastSuccessAtEpochMillis.coerceAtLeast(0L)
        val safeFailure = diagnostic.lastFailureAtEpochMillis.coerceAtLeast(0L)
        val safeError = sanitizeErrorSummary(
            rawMessage = diagnostic.lastErrorSummary,
            config = config,
            extraTelegramConfig = extraTelegramConfig,
        )
        val safeEvent = sanitizeEventLabel(diagnostic.lastEventTitleOrType)
        return ChannelDeliveryDiagnostic(
            lastSuccessAtEpochMillis = safeSuccess,
            lastFailureAtEpochMillis = safeFailure,
            lastErrorSummary = safeError,
            lastEventTitleOrType = safeEvent,
        )
    }

    fun sanitizeDiagnostics(
        diagnostics: AlertForwardingDiagnostics,
        config: AlertForwardingConfig? = null,
    ): AlertForwardingDiagnostics = AlertForwardingDiagnostics(
        telegram = sanitizeDiagnostic(diagnostics.telegram, config = config),
        bark = sanitizeDiagnostic(diagnostics.bark, config = config),
        webhook = sanitizeDiagnostic(diagnostics.webhook, config = config),
    )

    private fun addUrlEmbeddedSecrets(
        rawUrl: String,
        sink: (String?, Int) -> Unit,
        scrubNonTrivialPathSegments: Boolean = false,
    ) {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return

        uri.rawUserInfo?.takeIf { it.isNotBlank() }?.let { userInfo ->
            sink(userInfo, 3)
            userInfo.split(':').forEach { part -> sink(part, 3) }
        }
        uri.rawQuery?.takeIf { it.isNotBlank() }?.let { rawQuery ->
            sink(rawQuery, 4)
            rawQuery.split('&').forEach { pair ->
                val eq = pair.indexOf('=')
                if (eq >= 0 && eq < pair.length - 1) {
                    sink(pair.substring(eq + 1), 4)
                } else if (eq < 0 && pair.isNotBlank()) {
                    sink(pair, 4)
                }
            }
        }
        uri.rawFragment?.takeIf { it.isNotBlank() }?.let { fragment ->
            sink(fragment, 4)
        }
        if (scrubNonTrivialPathSegments) {
            uri.rawPath?.split('/')?.forEach { segment ->
                val clean = segment.trim()
                if (clean.length >= 12 &&
                    clean.lowercase(Locale.US) !in COMMON_NON_SECRET_PATH_SEGMENTS
                ) {
                    sink(clean, 12)
                }
            }
        }
    }

    private fun summarizeUrlHostOnly(rawUrl: String): String {
        val uri = runCatching { URI(rawUrl.trim()) }.getOrNull()
        val scheme = uri?.scheme?.lowercase(Locale.US)
        val host = uri?.host
        return if (!scheme.isNullOrBlank() && !host.isNullOrBlank()) {
            val portPart = if (uri.port in 1..65535) ":${uri.port}" else ""
            "$scheme://$host$portPart/$REDACTED"
        } else {
            REDACTED
        }
    }

    private fun sanitizeUrlToken(rawUrlToken: String): String {
        // Preserve trailing punctuation like ')', '.', ',', ':', ';'
        var end = rawUrlToken.length
        while (end > 0 && rawUrlToken[end - 1] in charArrayOf(')', ']', '}', ',', '.', ';', ':')) {
            end--
        }
        val urlPart = rawUrlToken.substring(0, end)
        val trailing = rawUrlToken.substring(end)

        var cleaned = urlPart
        // 1. Scrub userinfo in URL: scheme://user:pass@host -> scheme://***@host
        val schemeIdx = cleaned.indexOf("://")
        if (schemeIdx > 0) {
            val authorityStart = schemeIdx + 3
            val pathStart = cleaned.indexOfAny(charArrayOf('/', '?', '#'), startIndex = authorityStart)
                .let { if (it < 0) cleaned.length else it }
            val atIdx = cleaned.lastIndexOf('@', startIndex = (pathStart - 1).coerceAtLeast(authorityStart))
            if (atIdx in authorityStart until pathStart) {
                cleaned = cleaned.substring(0, authorityStart) + REDACTED + "@" + cleaned.substring(atIdx + 1)
            }
        }

        // 2. Scrub Telegram bot token, Bark path key, Discord/Slack/Feishu webhook path tokens
        cleaned = TG_BOT_PATH_TOKEN_REGEX.replace(cleaned, "bot$REDACTED")
        cleaned = BARK_HOST_KEY_PATH_REGEX.replace(cleaned) { mr -> "${mr.groupValues[1]}$REDACTED" }
        cleaned = DISCORD_WEBHOOK_PATH_REGEX.replace(cleaned) { mr -> "${mr.groupValues[1]}$REDACTED" }
        cleaned = SLACK_WEBHOOK_PATH_REGEX.replace(cleaned) { mr -> "${mr.groupValues[1]}$REDACTED" }
        cleaned = HOOK_TOKEN_PATH_REGEX.replace(cleaned) { mr -> "${mr.groupValues[1]}$REDACTED" }

        // 3. Redact every query param value and any fragment
        val hashIdx = cleaned.indexOf('#')
        val withoutFragment = if (hashIdx >= 0) cleaned.substring(0, hashIdx) else cleaned
        val qIdx = withoutFragment.indexOf('?')
        val sanitizedUrl = if (qIdx >= 0) {
            val base = withoutFragment.substring(0, qIdx)
            val rawQuery = withoutFragment.substring(qIdx + 1)
            val redactedQuery = if (rawQuery.isEmpty()) {
                ""
            } else {
                rawQuery.split('&').joinToString("&") { pair ->
                    val eq = pair.indexOf('=')
                    if (eq > 0) {
                        "${pair.substring(0, eq)}=$REDACTED"
                    } else if (pair.isNotEmpty()) {
                        REDACTED
                    } else {
                        ""
                    }
                }
            }
            if (redactedQuery.isNotEmpty()) "$base?$redactedQuery" else base
        } else {
            withoutFragment
        }
        return sanitizedUrl + trailing
    }

    private fun normalizeSingleLine(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            if (ch == '\r' || ch == '\n' || ch == '\t' || ch.isISOControl()) {
                sb.append(' ')
            } else {
                sb.append(ch)
            }
        }
        return WHITESPACE_RUN_REGEX.replace(sb.toString(), " ").trim()
    }

    private fun truncateWithEllipsis(text: String, maxLength: Int): String {
        if (maxLength <= 0 || text.isEmpty()) return ""
        if (text.length <= maxLength) return text
        if (maxLength == 1) return "…"
        return truncateUtf16Safe(text, maxLength - 1).trimEnd() + "…"
    }
}
