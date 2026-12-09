package com.nodeseek.app.domain.radar

import com.nodeseek.app.domain.model.NotificationItem
import com.nodeseek.app.domain.model.NotificationKind
import com.nodeseek.app.domain.model.TopicDetailPage
import com.nodeseek.app.navigation.DeepLinkParser
import com.nodeseek.app.navigation.NodePulseDeepLink
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.regex.PatternSyntaxException

enum class KeywordMatchMode {
    CONTAINS,
    REGEX,
}

data class KeywordWatchRule(
    val id: Long = 0L,
    val keyword: String,
    val excludeWords: String = "",
    val categorySlug: String = "",
    val matchMode: KeywordMatchMode = KeywordMatchMode.CONTAINS,
    val isEnabled: Boolean = true,
    val createdAtEpochMillis: Long = System.currentTimeMillis(),
)

data class RadarRuleDedupeKey(
    val normalizedKeywordLower: String,
    val matchMode: KeywordMatchMode,
    val normalizedCategorySlug: String,
    val canonicalExcludeTerms: List<String>,
)

/**
 * Single source of truth for normalizing, validating, and deduplicating [KeywordWatchRule] items
 * across rule creation, backup inspection/preview, and merge/overwrite backup restore.
 */
object RadarRuleCanonicalizer {
    const val MAX_KEYWORD_LENGTH = 64
    const val MAX_REGEX_LENGTH = 160
    private val EXCLUDE_SPLIT_REGEX = Regex("""[,，;；\n\r]+""")
    private val QUANTIFIED_BACKREF_REGEX = Regex("""(?<!\\)(?:\\\\)*\\[1-9]\d*\s*(?:[+*]|\{\s*\d+\s*(?:,\s*\d*)?\})""")
    private val UNBOUNDED_WILDCARD_REGEX = Regex("""(?<!\\)(?:\\\\)*\.\s*[+*]""")

    private data class GroupFrame(
        var hasQuantifierInside: Boolean = false,
        val branches: MutableList<StringBuilder> = mutableListOf(StringBuilder()),
    )

    private data class QuantifierScanResult(
        val endIndex: Int,
        val isRepeating: Boolean,
    )

    private fun scanQuantifierAt(pattern: String, startIndex: Int): QuantifierScanResult? {
        var i = startIndex
        while (i < pattern.length && pattern[i].isWhitespace()) i++
        if (i >= pattern.length) return null
        return when (pattern[i]) {
            '*', '+' -> {
                var end = i + 1
                if (end < pattern.length && (pattern[end] == '?' || pattern[end] == '+')) end++
                QuantifierScanResult(endIndex = end, isRepeating = true)
            }
            '?' -> {
                var end = i + 1
                if (end < pattern.length && (pattern[end] == '?' || pattern[end] == '+')) end++
                QuantifierScanResult(endIndex = end, isRepeating = false)
            }
            '{' -> {
                val close = pattern.indexOf('}', i + 1)
                if (close < 0) return null
                val body = pattern.substring(i + 1, close).trim()
                val match = Regex("""^(\d+)(?:\s*,\s*(\d*))?$""").matchEntire(body) ?: return null
                val minCount = match.groupValues[1].toIntOrNull() ?: return null
                val hasComma = body.contains(',')
                val maxCount = match.groupValues[2].toIntOrNull()
                val isRepeating = when {
                    hasComma && maxCount == null -> true // {m,} unbounded
                    hasComma && maxCount != null -> maxCount >= 2
                    else -> minCount >= 2 // {m} fixed >= 2
                }
                var end = close + 1
                if (end < pattern.length && (pattern[end] == '?' || pattern[end] == '+')) end++
                QuantifierScanResult(endIndex = end, isRepeating = isRepeating)
            }
            else -> null
        }
    }

    private fun hasOverlappingAlternation(branches: List<StringBuilder>): Boolean {
        if (branches.size < 2) return false
        val normalized = branches.map { it.toString().trim() }
        if (normalized.any { it.isEmpty() }) return true
        // Detect wildcard or common-prefix overlap in repeated alternations like (a|aa)+, (.|a)+, (\w|a)+
        val firstTokens = mutableListOf<String>()
        for (branch in normalized) {
            if (branch.startsWith(".") || branch.startsWith("\\w") || branch.startsWith("\\d") ||
                branch.startsWith("\\s") || branch.startsWith("[")
            ) {
                return true
            }
            val lead = if (branch.startsWith("\\") && branch.length >= 2) {
                branch.substring(0, 2).lowercase()
            } else {
                branch.substring(0, 1).lowercase()
            }
            if (lead in firstTokens) return true
            firstTokens += lead
        }
        return false
    }

    /**
     * Static linear-time ReDoS safety analyzer that rejects:
     * - Patterns exceeding [MAX_REGEX_LENGTH]
     * - Nested quantifiers at any group nesting depth: `(a+)+`, `((a)+)+`, `([a-z]+)*`, `(a+){20}`
     * - Overlapping or empty-branch repeated alternations: `(a|aa)+`, `(.|a)+`, `(a|)+`
     * - Quantified backreferences (`(.+)\1+`) and excessive unbounded wildcards (`.*.*.*.*`)
     *
     * Safely permits standard non-capturing alternation groups such as `(?:vps|kvm)+` or `(?:dmit|bwh){1,2}`.
     */
    fun isPotentiallyUnsafeRegex(pattern: String): Boolean {
        if (pattern.length > MAX_REGEX_LENGTH) return true
        if (QUANTIFIED_BACKREF_REGEX.containsMatchIn(pattern)) return true
        if (UNBOUNDED_WILDCARD_REGEX.findAll(pattern).count() >= 4) return true

        val stack = ArrayDeque<GroupFrame>()
        var inCharClass = false
        var i = 0
        while (i < pattern.length) {
            val ch = pattern[i]
            if (ch == '\\') {
                if (!inCharClass && stack.isNotEmpty()) {
                    val escaped = if (i + 1 < pattern.length) pattern.substring(i, i + 2) else "\\"
                    stack.last().branches.last().append(escaped)
                }
                i += 2
                continue
            }
            if (inCharClass) {
                if (ch == ']') {
                    inCharClass = false
                }
                i++
                continue
            }
            when (ch) {
                '[' -> {
                    inCharClass = true
                    if (stack.isNotEmpty()) {
                        stack.last().branches.last().append('[')
                    }
                    // Leading `]` right after `[` or `[^` is a literal inside character class
                    i++
                    if (i < pattern.length && pattern[i] == '^') i++
                    if (i < pattern.length && pattern[i] == ']') i++
                }
                '(' -> {
                    stack.addLast(GroupFrame())
                    i++
                    // Skip group introducer tokens so `?` in `(?:`, `(?i:`, `(?=`, `(?!`, `(?<=`, `(?<!`, `(?<name>`, `(?>`
                    // is NEVER misread as a quantifier!
                    if (i < pattern.length && pattern[i] == '?') {
                        i++
                        if (i < pattern.length) {
                            when (pattern[i]) {
                                ':', '=', '!', '>' -> i++
                                '<' -> {
                                    i++
                                    if (i < pattern.length && (pattern[i] == '=' || pattern[i] == '!')) {
                                        i++
                                    } else {
                                        // Named capture group (?<name>...)
                                        val gt = pattern.indexOf('>', i)
                                        if (gt > i) i = gt + 1
                                    }
                                }
                                else -> {
                                    // Inline flag modifier e.g. (?i) or (?imsx-u:...)
                                    while (i < pattern.length && (pattern[i].isLetter() || pattern[i] == '-')) i++
                                    if (i < pattern.length && pattern[i] == ':') i++
                                }
                            }
                        }
                    }
                }
                '|' -> {
                    if (stack.isNotEmpty()) {
                        stack.last().branches.add(StringBuilder())
                    }
                    i++
                }
                ')' -> {
                    i++
                    val closed = if (stack.isNotEmpty()) stack.removeLast() else null
                    val quant = scanQuantifierAt(pattern, i)
                    if (quant != null) {
                        if (closed != null && quant.isRepeating) {
                            if (closed.hasQuantifierInside || hasOverlappingAlternation(closed.branches)) {
                                return true
                            }
                        }
                        if (stack.isNotEmpty()) {
                            stack.last().hasQuantifierInside = true
                        }
                        i = quant.endIndex
                    } else if (closed != null && closed.hasQuantifierInside && stack.isNotEmpty()) {
                        stack.last().hasQuantifierInside = true
                    }
                }
                '*', '+', '?', '{' -> {
                    val quant = scanQuantifierAt(pattern, i)
                    if (quant != null) {
                        if (stack.isNotEmpty()) {
                            stack.last().hasQuantifierInside = true
                        }
                        i = quant.endIndex
                    } else {
                        if (stack.isNotEmpty()) {
                            stack.last().branches.last().append(ch)
                        }
                        i++
                    }
                }
                else -> {
                    if (stack.isNotEmpty()) {
                        stack.last().branches.last().append(ch)
                    }
                    i++
                }
            }
        }
        return false
    }

    fun normalizeCategorySlug(raw: String): String =
        raw.trim().lowercase()

    fun normalizeExcludeWords(raw: String): String =
        raw.split(EXCLUDE_SPLIT_REGEX)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
            .joinToString(", ")

    fun canonicalExcludeTerms(raw: String): List<String> =
        raw.split(EXCLUDE_SPLIT_REGEX)
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()

    fun parseMatchModeStrict(raw: String): Result<KeywordMatchMode> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return Result.success(KeywordMatchMode.CONTAINS)
        }
        val resolved = KeywordMatchMode.entries.firstOrNull { mode ->
            mode.name.equals(trimmed, ignoreCase = true)
        } ?: return Result.failure(
            IllegalArgumentException("不支持的雷达关键词匹配模式：$trimmed"),
        )
        return Result.success(resolved)
    }

    fun validateAndNormalizeKeyword(
        rawKeyword: String,
        matchMode: KeywordMatchMode,
    ): Result<String> {
        val trimmed = rawKeyword.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("请输入监控关键词"))
        }
        if (matchMode == KeywordMatchMode.REGEX) {
            if (trimmed.length > MAX_REGEX_LENGTH) {
                return Result.failure(
                    IllegalArgumentException("正则表达式长度不能超过 $MAX_REGEX_LENGTH 个字符"),
                )
            }
            if (isPotentiallyUnsafeRegex(trimmed)) {
                return Result.failure(
                    IllegalArgumentException("正则表达式包含嵌套量词或高回溯风险，请简化表达式"),
                )
            }
            try {
                Regex(trimmed, RegexOption.IGNORE_CASE)
            } catch (e: PatternSyntaxException) {
                return Result.failure(
                    IllegalArgumentException(
                        "正则表达式格式无效：${e.description ?: e.message.orEmpty()}",
                        e,
                    ),
                )
            }
            return Result.success(trimmed)
        }
        val normalizedKeyword = trimmed.take(MAX_KEYWORD_LENGTH)
        return Result.success(normalizedKeyword)
    }

    fun dedupeKey(
        keyword: String,
        excludeWords: String,
        categorySlug: String,
        matchMode: KeywordMatchMode,
    ): RadarRuleDedupeKey {
        val maxLen = if (matchMode == KeywordMatchMode.REGEX) MAX_REGEX_LENGTH else MAX_KEYWORD_LENGTH
        return RadarRuleDedupeKey(
            normalizedKeywordLower = keyword.trim().take(maxLen).lowercase(),
            matchMode = matchMode,
            normalizedCategorySlug = normalizeCategorySlug(categorySlug),
            canonicalExcludeTerms = canonicalExcludeTerms(excludeWords),
        )
    }

    fun dedupeKey(rule: KeywordWatchRule): RadarRuleDedupeKey =
        dedupeKey(
            keyword = rule.keyword,
            excludeWords = rule.excludeWords,
            categorySlug = rule.categorySlug,
            matchMode = rule.matchMode,
        )

    fun normalizeRuleForRestore(
        rule: KeywordWatchRule,
        fallbackNowMillis: Long,
    ): Result<KeywordWatchRule> {
        val normalizedKeyword = validateAndNormalizeKeyword(rule.keyword, rule.matchMode)
            .getOrElse { return Result.failure(it) }
        return Result.success(
            KeywordWatchRule(
                id = 0L,
                keyword = normalizedKeyword,
                excludeWords = normalizeExcludeWords(rule.excludeWords),
                categorySlug = normalizeCategorySlug(rule.categorySlug),
                matchMode = rule.matchMode,
                isEnabled = rule.isEnabled,
                createdAtEpochMillis = if (rule.createdAtEpochMillis > 0L) {
                    rule.createdAtEpochMillis
                } else {
                    fallbackNowMillis
                },
            ),
        )
    }

    fun deduplicateForRestore(
        rules: List<KeywordWatchRule>,
        fallbackNowMillis: Long,
        existingRules: List<KeywordWatchRule> = emptyList(),
        strictValidation: Boolean = false,
    ): Result<List<KeywordWatchRule>> {
        val seenKeys = LinkedHashSet<RadarRuleDedupeKey>(existingRules.size + rules.size)
        for (existing in existingRules) {
            seenKeys.add(dedupeKey(existing))
        }
        val deduplicated = ArrayList<KeywordWatchRule>(rules.size)
        for (rule in rules) {
            val normalizedResult = normalizeRuleForRestore(rule, fallbackNowMillis)
            if (normalizedResult.isFailure) {
                if (strictValidation) {
                    return Result.failure(
                        normalizedResult.exceptionOrNull() ?: IllegalArgumentException("无效的雷达规则"),
                    )
                }
                continue
            }
            val normalized = normalizedResult.getOrThrow()
            if (seenKeys.add(dedupeKey(normalized))) {
                deduplicated.add(normalized)
            }
        }
        return Result.success(deduplicated)
    }
}

data class TrackedTopic(
    val topicId: Long,
    val title: String,
    val categorySlug: String = "",
    val categoryName: String = "",
    val authorName: String = "",
    val lastKnownFloor: Int = -1,
    val lastKnownTotalPages: Int = 1,
    val unreadNewReplies: Int = 0,
    val isActive: Boolean = true,
    val createdAtEpochMillis: Long = System.currentTimeMillis(),
    val lastCheckedEpochMillis: Long = 0L,
    val lastUpdatedEpochMillis: Long = System.currentTimeMillis(),
)

enum class LocalAlertKind {
    KEYWORD_HIT,
    TRACKED_REPLY,
}

data class LocalAlertRecord(
    val id: Long = 0L,
    val dedupKey: String,
    val kind: LocalAlertKind,
    val topicId: Long,
    val topicTitle: String,
    val targetFloor: Int = 0,
    val matchedKeyword: String = "",
    val actorName: String = "",
    val summarySnippet: String = "",
    val categoryName: String = "",
    val isRead: Boolean = false,
    val createdAtEpochMillis: Long = System.currentTimeMillis(),
)

data class RadarPollingSettings(
    val isEnabled: Boolean = true,
    val keywordAlertsEnabled: Boolean = true,
    val replyTrackingEnabled: Boolean = true,
    val inboxPushEnabled: Boolean = true,
    val foregroundIntervalMinutes: Int = 2,
    val backgroundIntervalMinutes: Int = MIN_BACKGROUND_INTERVAL_MINUTES,
    val wifiOnlyInBackground: Boolean = false,
    val requireBatteryNotLowInBackground: Boolean = false,
    val quietHoursEnabled: Boolean = false,
    val quietStartMinuteOfDay: Int = 23 * 60,
    val quietEndMinuteOfDay: Int = 7 * 60,
) {
    companion object {
        const val MIN_FOREGROUND_INTERVAL_MINUTES = 1
        const val MAX_FOREGROUND_INTERVAL_MINUTES = 60
        const val MIN_BACKGROUND_INTERVAL_MINUTES = 15
        const val MAX_BACKGROUND_INTERVAL_MINUTES = 180
    }
}

sealed interface RadarBackgroundPollOutcome {
    data class Completed(
        val keywordAlertsTriggered: Int = 0,
        val trackedReplyAlertsTriggered: Int = 0,
        val inboxNotificationsTriggered: Int = 0,
        val skippedInboxUnauthenticated: Boolean = false,
        val errorSummary: String? = null,
    ) : RadarBackgroundPollOutcome

    data class Retry(
        val reason: String,
    ) : RadarBackgroundPollOutcome

    data class Skipped(
        val reason: SkipReason,
    ) : RadarBackgroundPollOutcome {
        enum class SkipReason {
            DISABLED,
            BACKOFF_ACTIVE,
            UNMETERED_NETWORK_REQUIRED,
        }
    }
}

data class RadarRuntimeStatus(
    val isRunningInForeground: Boolean = true,
    val isPollingNow: Boolean = false,
    val lastCheckEpochMillis: Long = 0L,
    val lastErrorSummary: String? = null,
)

sealed interface NotificationTapTarget {
    data class OpenTopic(
        val topicId: Long,
        val initialFloor: Int = 0,
        val titleHint: String = "",
        val alertDedupKey: String? = null,
        val notificationKind: NotificationKind? = null,
        val notificationId: Long = 0L,
    ) : NotificationTapTarget

    data class OpenDirectMessage(
        val peerUid: Long,
        val peerName: String,
        val peerAvatarUrl: String = "",
    ) : NotificationTapTarget

    data object OpenRadarAlerts : NotificationTapTarget

    data object OpenLiteSsh : NotificationTapTarget

    data class OpenSeekMailOtp(
        val mailId: Long = 0L,
        val otpCode: String = "",
    ) : NotificationTapTarget

    data class OpenRestockMonitor(
        val eventId: String = "",
    ) : NotificationTapTarget
}

enum class InAppMessageKind {
    REPLY,
    MENTION,
    DIRECT_MESSAGE,
    SSH_BENCHMARK_COMPLETED,
    RADAR_KEYWORD_HIT,
    RADAR_TRACKED_REPLY,
    SEEK_MAIL_OTP,
    RESTOCK_AVAILABLE,
}

data class InAppMessagePopup(
    val dedupKey: String,
    val kind: InAppMessageKind,
    val itemId: Long,
    val senderUid: Long,
    val senderName: String,
    val senderAvatarUrl: String = "",
    val title: String,
    val previewText: String,
    val createdAtIso: String = "",
    val topicId: Long = 0L,
    val targetFloor: Int = 0,
    val targetPage: Int = 1,
    val peerUid: Long = 0L,
    val peerName: String = "",
    val emittedAtEpochMillis: Long = System.currentTimeMillis(),
    val alertDedupKey: String = "",
    val otpCode: String = "",
    val mailId: Long = 0L,
    val restockEventId: String = "",
)

data class ResolvedTopicLocation(
    val topicId: Long,
    val page: Int,
    val floor: Int,
)

/**
 * Resolves exact topic page/floor locations and direct-message targets from notification rows,
 * embedded NodeSeek post links (`/post-{topicId}-{page}#floor`), and [InAppMessagePopup] payloads.
 */
object InboxTargetResolver {
    private val POST_WITH_PAGE_REGEX = Regex("""^/post-(\d+)-(\d+)(?:\.html)?/?$""", RegexOption.IGNORE_CASE)
    private val POST_NO_PAGE_REGEX = Regex("""^/post-(\d+)(?:\.html)?/?$""", RegexOption.IGNORE_CASE)
    private val FLOOR_FRAGMENT_REGEX = Regex("""^(?:floor-|comment-)?(\d+)$""", RegexOption.IGNORE_CASE)
    private val EMBEDDED_POST_URL_REGEX = Regex(
        """(?:https?://(?:www\.)?nodeseek\.com)?/post-\d+(?:-\d+)?(?:\.html)?(?:[?#][^\s)"'<>]*)?""",
        RegexOption.IGNORE_CASE,
    )

    fun parseTopicLocationFromUrl(
        rawUrl: String?,
        maxRedirectDepth: Int = 2,
    ): ResolvedTopicLocation? {
        if (rawUrl.isNullOrBlank() || maxRedirectDepth < 0) return null
        val normalized = normalizeCandidateUrl(rawUrl) ?: return null
        val parsed = runCatching { URI(normalized) }.getOrNull() ?: return null
        val host = parsed.host?.lowercase() ?: return null
        if (host != "nodeseek.com" && host != "www.nodeseek.com") return null
        val path = parsed.path?.ifBlank { "/" } ?: "/"

        if (path.equals("/jump", ignoreCase = true)) {
            val target = extractQueryParam(parsed.rawQuery, "to")
            if (!target.isNullOrBlank()) {
                return parseTopicLocationFromUrl(target, maxRedirectDepth = maxRedirectDepth - 1)
            }
            return null
        }

        val queryFloor = listOf("floor", "floor_id", "floorId")
            .firstNotNullOfOrNull { key ->
                extractQueryParam(parsed.rawQuery, key)?.toIntOrNull()?.takeIf { it >= 0 }
            }
        val fragmentFloor = parsed.rawFragment
            ?.trim()
            ?.let { frag -> FLOOR_FRAGMENT_REGEX.matchEntire(frag)?.groupValues?.get(1)?.toIntOrNull() }
            ?.takeIf { it >= 0 }

        val deepLink = DeepLinkParser.parseUrl(normalized, maxRedirectDepth = maxRedirectDepth)
        if (deepLink is NodePulseDeepLink.TopicDetail) {
            val explicitPage = POST_WITH_PAGE_REGEX.matchEntire(path)
                ?.groupValues?.getOrNull(2)?.toIntOrNull()?.coerceAtLeast(1) ?: 1
            val resolvedFloor = when {
                fragmentFloor != null -> fragmentFloor
                queryFloor != null -> queryFloor
                deepLink.initialFloor > 0 -> deepLink.initialFloor
                else -> 0
            }
            val resolvedPage = if (resolvedFloor > 0) {
                TopicDetailPage.pageForFloor(resolvedFloor)
            } else {
                explicitPage
            }
            return ResolvedTopicLocation(
                topicId = deepLink.topicId,
                page = resolvedPage,
                floor = resolvedFloor,
            )
        }

        POST_NO_PAGE_REGEX.matchEntire(path)?.let { match ->
            val topicId = match.groupValues[1].toLongOrNull()?.takeIf { it > 0L } ?: return null
            val resolvedFloor = fragmentFloor ?: queryFloor ?: 0
            val resolvedPage = if (resolvedFloor > 0) TopicDetailPage.pageForFloor(resolvedFloor) else 1
            return ResolvedTopicLocation(
                topicId = topicId,
                page = resolvedPage,
                floor = resolvedFloor,
            )
        }

        return null
    }

    fun extractTopicLocationFromText(text: String?): ResolvedTopicLocation? {
        if (text.isNullOrBlank()) return null
        val candidate = EMBEDDED_POST_URL_REGEX.find(text)?.value ?: return null
        return parseTopicLocationFromUrl(candidate)
    }

    fun resolveForNotificationItem(item: NotificationItem): ResolvedTopicLocation? {
        val fallbackLocation = extractTopicLocationFromText(item.excerpt)
            ?: extractTopicLocationFromText(item.topicTitle)

        if (item.topicId > 0L) {
            val resolvedFloor = when {
                item.floorNumber > 0 -> item.floorNumber
                fallbackLocation != null &&
                    fallbackLocation.topicId == item.topicId &&
                    fallbackLocation.floor > 0 -> fallbackLocation.floor
                else -> item.floorNumber.coerceAtLeast(0)
            }
            val resolvedPage = when {
                resolvedFloor > 0 -> TopicDetailPage.pageForFloor(resolvedFloor)
                fallbackLocation != null && fallbackLocation.topicId == item.topicId -> fallbackLocation.page
                else -> 1
            }
            return ResolvedTopicLocation(
                topicId = item.topicId,
                page = resolvedPage,
                floor = resolvedFloor,
            )
        }

        return fallbackLocation
    }

    fun toTapTarget(popup: InAppMessagePopup): NotificationTapTarget? = when (popup.kind) {
        InAppMessageKind.REPLY,
        InAppMessageKind.MENTION,
        InAppMessageKind.RADAR_KEYWORD_HIT,
        InAppMessageKind.RADAR_TRACKED_REPLY,
        -> {
            if (popup.topicId <= 0L) {
                if (popup.kind == InAppMessageKind.RADAR_KEYWORD_HIT ||
                    popup.kind == InAppMessageKind.RADAR_TRACKED_REPLY
                ) {
                    NotificationTapTarget.OpenRadarAlerts
                } else {
                    null
                }
            } else {
                val notificationKind = when (popup.kind) {
                    InAppMessageKind.REPLY -> NotificationKind.REPLIES
                    InAppMessageKind.MENTION -> NotificationKind.MENTIONS
                    else -> null
                }
                val resolvedAlertDedupKey = when (popup.kind) {
                    InAppMessageKind.RADAR_KEYWORD_HIT,
                    InAppMessageKind.RADAR_TRACKED_REPLY,
                    -> popup.alertDedupKey.ifBlank { popup.dedupKey }.takeIf { it.isNotBlank() }
                    else -> null
                }
                NotificationTapTarget.OpenTopic(
                    topicId = popup.topicId,
                    initialFloor = popup.targetFloor.coerceAtLeast(0),
                    titleHint = popup.title,
                    alertDedupKey = resolvedAlertDedupKey,
                    notificationKind = notificationKind,
                    notificationId = if (notificationKind != null) popup.itemId else 0L,
                )
            }
        }

        InAppMessageKind.DIRECT_MESSAGE -> {
            if (popup.peerUid <= 0L) {
                null
            } else {
                NotificationTapTarget.OpenDirectMessage(
                    peerUid = popup.peerUid,
                    peerName = popup.peerName.ifBlank { popup.senderName },
                    peerAvatarUrl = popup.senderAvatarUrl,
                )
            }
        }

        InAppMessageKind.SSH_BENCHMARK_COMPLETED -> NotificationTapTarget.OpenLiteSsh

        InAppMessageKind.SEEK_MAIL_OTP -> NotificationTapTarget.OpenSeekMailOtp(
            mailId = popup.mailId.coerceAtLeast(0L),
            otpCode = popup.otpCode.trim(),
        )

        InAppMessageKind.RESTOCK_AVAILABLE -> NotificationTapTarget.OpenRestockMonitor(
            eventId = popup.restockEventId.trim(),
        )
    }

    private fun normalizeCandidateUrl(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        return when {
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> "https://www.nodeseek.com$trimmed"
            trimmed.startsWith("post-", ignoreCase = true) ||
                trimmed.startsWith("jump?", ignoreCase = true) -> "https://www.nodeseek.com/$trimmed"
            else -> null
        }
    }

    private fun extractQueryParam(rawQuery: String?, key: String): String? {
        if (rawQuery.isNullOrBlank()) return null
        for (pair in rawQuery.split('&')) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val k = pair.substring(0, idx)
            if (k.equals(key, ignoreCase = true)) {
                val encodedValue = pair.substring(idx + 1)
                return runCatching {
                    URLDecoder.decode(encodedValue, StandardCharsets.UTF_8.name())
                }.getOrDefault(encodedValue)
            }
        }
        return null
    }
}
