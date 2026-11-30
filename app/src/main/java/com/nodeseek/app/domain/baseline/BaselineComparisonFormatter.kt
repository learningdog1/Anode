package com.nodeseek.app.domain.baseline

import com.nodeseek.app.domain.netbench.NetBenchMarkdownFormatter
import com.nodeseek.app.domain.netbench.NetBenchReportSanitizer
import com.nodeseek.app.domain.netbench.NetBenchTargetParser
import com.nodeseek.app.domain.ssh.IpPrivacyMasker
import com.nodeseek.app.domain.valuation.VALUATION_ZONE_ID
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Renders a shareable NodeSeek Markdown Before-vs-After comparison card from [BaselineDiffReport]
 * with strict target IP privacy masking.
 */
object BaselineComparisonFormatter {

    private val DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")

    fun formatMarkdown(
        diff: BaselineDiffReport,
        maskTargetIp: Boolean = true,
        titleOverride: String? = null,
    ): String {
        val beforeDate = formatDate(diff.baseline.capturedAtEpochMillis)
        val afterDate = formatDate(diff.current.capturedAtEpochMillis)
        val rawHost = diff.current.hostDisplay.ifBlank { diff.baseline.hostDisplay }
        val displayHost = maskDisplayHost(rawHost, maskTargetIp)

        val sb = StringBuilder()
        val headerTitle = titleOverride?.trim()?.takeIf { it.isNotEmpty() }
            ?: "📊 Before vs After 购入基线对比卡"
        sb.append("## ").append(headerTitle).append('\n')
        sb.append("> **对比目标**: `").append(displayHost).append("` · ")
        sb.append("**购入基线**: `").append(diff.baseline.label).append("` (").append(beforeDate).append(") → ")
        sb.append("**当前实测**: ").append(afterDate).append(" (间隔 **").append(diff.elapsedDays).append("** 天)\n")
        sb.append("> **综合结论**: **").append(diff.overallVerdict.label).append("**\n\n")

        if (diff.highlightBullets.isNotEmpty()) {
            sb.append("### 核心变化摘要\n")
            for (bullet in diff.highlightBullets) {
                sb.append("- ").append(bullet).append('\n')
            }
            sb.append('\n')
        }

        val headers = listOf("对比维度", "购入基线 (Before)", "当前实测 (After)", "增减 / 变化结论")
        val rows = mutableListOf<List<String>>()

        for (bw in diff.bandwidthDeltas) {
            val deltaText = buildString {
                val d = bw.deltaMbps
                val p = bw.deltaPercent
                if (d != null) {
                    append(String.format(Locale.US, "%+.1f Mbps", d))
                }
                if (p != null) {
                    if (isNotEmpty()) append(" ")
                    append(String.format(Locale.US, "(%+.1f%%)", p))
                }
                append(" · ").append(trendBadge(bw.trend))
            }
            rows += listOf(
                bw.metricLabel,
                formatMbps(bw.beforeMbps),
                formatMbps(bw.afterMbps),
                deltaText,
            )
        }

        for (lat in diff.latencyDeltas) {
            val bStr = lat.beforeValue?.let { String.format(Locale.US, "%.1f %s", it, lat.unit) } ?: "-"
            val aStr = lat.afterValue?.let { String.format(Locale.US, "%.1f %s", it, lat.unit) } ?: "-"
            val dStr = lat.deltaValue?.let { String.format(Locale.US, "%+.1f %s", it, lat.unit) } ?: "-"
            rows += listOf(
                lat.metricLabel,
                bStr,
                aStr,
                "$dStr · ${trendBadge(lat.trend)}",
            )
        }

        for (shift in diff.routingShifts) {
            rows += listOf(
                shift.directionLabel,
                shift.beforeRoute?.ifBlank { "-" } ?: "-",
                shift.afterRoute?.ifBlank { "-" } ?: "-",
                shift.shiftSummary,
            )
        }

        if (diff.baseline.ipMetrics != null || diff.current.ipMetrics != null) {
            val bIp = diff.baseline.ipMetrics?.originType?.label ?: "-"
            val aIp = diff.current.ipMetrics?.originType?.label ?: "-"
            val verdict = if (diff.ipOriginChanged) "⚠️ 属性变更" else "保持不变"
            rows += listOf("IP 原生/广播", bIp, aIp, verdict)
        }

        for (unlock in diff.streamingDiffs) {
            val bText = formatUnlockCell(unlock.beforeStatus, unlock.beforeRegion)
            val aText = formatUnlockCell(unlock.afterStatus, unlock.afterRegion)
            rows += listOf(
                "流媒体 · ${unlock.displayName}",
                bText,
                aText,
                unlock.changeType.label,
            )
        }

        if (rows.isNotEmpty()) {
            sb.append(NetBenchMarkdownFormatter.renderAlignedMarkdownTable(headers, rows))
            sb.append('\n')
        }

        val rawOutput = sb.toString().trimEnd()
        return if (maskTargetIp) {
            scrubSensitiveIps(
                text = rawOutput,
                knownIps = listOfNotNull(diff.baseline.resolvedIp, diff.current.resolvedIp, diff.baseline.hostDisplay, diff.current.hostDisplay),
            )
        } else {
            rawOutput
        }
    }

    internal fun maskDisplayHost(
        rawHost: String,
        maskTargetIp: Boolean,
    ): String {
        if (!maskTargetIp) return rawHost
        val trimmed = rawHost.trim()
        if (trimmed.isEmpty()) return rawHost
        val parsed = NetBenchTargetParser.parse(trimmed)
        if (parsed != null) {
            if (parsed.isLiteralIp) {
                // Hide explicit port alongside IP when target privacy masking is enabled.
                return NetBenchTargetParser.maskTargetIpLastSegment(parsed.host)
            }
            if (parsed.explicitPort != null) {
                return parsed.host
            }
        }
        return if (NetBenchTargetParser.detectIpFamily(trimmed) != com.nodeseek.app.domain.netbench.IpFamily.UNKNOWN) {
            NetBenchTargetParser.maskTargetIpLastSegment(trimmed)
        } else {
            rawHost
        }
    }

    internal fun scrubSensitiveIps(
        text: String,
        knownIps: List<String> = emptyList(),
    ): String {
        var out = text
        for (candidate in knownIps) {
            val clean = candidate.trim()
            if (clean.isEmpty()) continue
            val extractedIp = if (NetBenchTargetParser.detectIpFamily(clean) != com.nodeseek.app.domain.netbench.IpFamily.UNKNOWN) {
                clean
            } else {
                NetBenchTargetParser.parse(clean)?.takeIf { it.isLiteralIp }?.host
            }
            if (extractedIp != null) {
                val masked = NetBenchTargetParser.maskTargetIpLastSegment(extractedIp)
                val isIpv6 = NetBenchTargetParser.detectIpFamily(extractedIp) == com.nodeseek.app.domain.netbench.IpFamily.IPV6
                val forms = NetBenchTargetParser.allCanonicalIpForms(extractedIp)
                    .sortedByDescending { it.length }
                for (form in forms) {
                    out = replaceIpLiteralBoundarySafe(
                        text = out,
                        needle = form,
                        replacement = masked,
                        isIpv6 = isIpv6,
                    )
                }
            }
        }
        out = IpPrivacyMasker.mask(out)
        out = NetBenchReportSanitizer.maskAnyRemainingIpLiterals(out)
        return out
    }

    private fun replaceIpLiteralBoundarySafe(
        text: String,
        needle: String,
        replacement: String,
        isIpv6: Boolean,
    ): String {
        if (needle.isEmpty() || text.length < needle.length) return text
        val sb = StringBuilder(text.length)
        var cursor = 0
        while (cursor < text.length) {
            val matchStart = text.indexOf(needle, startIndex = cursor, ignoreCase = true)
            if (matchStart < 0) {
                sb.append(text, cursor, text.length)
                break
            }
            val matchEnd = matchStart + needle.length
            val prev = if (matchStart > 0) text[matchStart - 1] else null
            val next = if (matchEnd < text.length) text[matchEnd] else null

            val leftOk = if (isIpv6) {
                prev == null || !(isAsciiHex(prev) || prev == ':')
            } else {
                prev == null || !(isAsciiAlnum(prev) || prev == '.')
            }
            val rightOk = if (isIpv6) {
                next == null || !(isAsciiHex(next) || next == ':' || next == '.')
            } else {
                next == null || !(isAsciiAlnum(next) || next == '.')
            }

            if (!leftOk || !rightOk) {
                sb.append(text, cursor, matchStart + 1)
                cursor = matchStart + 1
                continue
            }

            // Strip brackets and optional explicit :port immediately attached to the matched IP.
            var replaceStart = matchStart
            var replaceEnd = matchEnd
            if (isIpv6 && prev == '[' && next == ']') {
                replaceStart = matchStart - 1
                replaceEnd = matchEnd + 1
                replaceEnd = consumeOptionalPortSuffix(text, replaceEnd)
            } else if (!isIpv6) {
                replaceEnd = consumeOptionalPortSuffix(text, replaceEnd)
            }

            sb.append(text, cursor, replaceStart)
            sb.append(replacement)
            cursor = replaceEnd
        }
        return sb.toString()
    }

    private fun consumeOptionalPortSuffix(text: String, index: Int): Int {
        if (index >= text.length || text[index] != ':') return index
        var p = index + 1
        while (p < text.length && text[p] in '0'..'9' && (p - (index + 1)) <= 5) {
            p++
        }
        val digitsLen = p - (index + 1)
        if (digitsLen !in 1..5) return index
        val portNum = text.substring(index + 1, p).toIntOrNull() ?: return index
        if (portNum !in 1..65535) return index
        val after = if (p < text.length) text[p] else null
        if (after != null && (isAsciiAlnum(after) || after == '.' || after == ':')) return index
        return p
    }

    private fun isAsciiHex(c: Char): Boolean =
        c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    private fun isAsciiAlnum(c: Char): Boolean =
        c in '0'..'9' || c in 'a'..'z' || c in 'A'..'Z'

    private fun formatDate(epochMillis: Long): String =
        DATE_FORMATTER.format(Instant.ofEpochMilli(epochMillis).atZone(VALUATION_ZONE_ID).toLocalDate())

    private fun formatMbps(v: Double?): String =
        if (v == null) "-" else String.format(Locale.US, "%.1f Mbps", v)

    private fun formatUnlockCell(status: StreamingUnlockStatus, region: String?): String =
        if (region.isNullOrBlank()) status.label else "${status.label} ($region)"

    private fun trendBadge(trend: MetricTrend): String = when (trend) {
        MetricTrend.IMPROVED -> "提升"
        MetricTrend.UNCHANGED -> "稳定"
        MetricTrend.DEGRADED_WARN -> "轻度回落"
        MetricTrend.DEGRADED_SEVERE -> "明显缩水/劣化"
        MetricTrend.INFO -> "变化"
    }
}
