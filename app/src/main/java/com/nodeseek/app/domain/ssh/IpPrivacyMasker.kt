package com.nodeseek.app.domain.ssh

import com.nodeseek.app.domain.netbench.NetBenchTargetParser
import java.util.Locale

/**
 * Privacy masker for VPS benchmark terminal logs.
 *
 * Masks public IPv4 (`203.0.113.42` -> `203.0.*.*`) and public IPv6
 * (`2a01:4f8:c012:1234::1` -> `2a01:4f8:*:*`) addresses while:
 * - Preserving all ANSI SGR escape sequences (`\u001B[...m`) completely intact, even when an IP
 *   is immediately wrapped by color codes.
 * - Keeping routing prefixes (`/16` IPv4 & `/32` IPv6) readable for NodeSeek network reviews
 *   (e.g. `59.43.*.*` CN2 GIA remains identifiable without exposing exact host IPs).
 * - Preserving loopback, RFC1918 private addresses, and well-known DNS resolvers (`1.1.1.1`,
 *   `8.8.8.8`, `8.8.4.4`, `9.9.9.9`) unless explicitly equal to [knownServerHost].
 *
 * Performance guarantee:
 * - Uses [IpMarkdownStructuralScanner] (single-pass, zero-regex scanner with lazy `StringBuilder`
 *   allocation) so multi-megabyte ANSI benchmark transcripts with >150,000 SGR sequences complete
 *   in a few milliseconds without `Matcher`, `substring`, or `split` churn.
 */
object IpPrivacyMasker {
    private val WELL_KNOWN_DNS_IPV4: Set<String> = setOf(
        "1.1.1.1",
        "1.0.0.1",
        "8.8.8.8",
        "8.8.4.4",
        "9.9.9.9",
        "114.114.114.114",
        "223.5.5.5",
        "223.6.6.6",
    )

    /**
     * Masks public IPv4 and IPv6 addresses inside [text].
     *
     * If [knownServerHost] is provided and is an IPv4/IPv6 literal, that exact address is always
     * masked even if it falls in a private or reserved range.
     */
    fun mask(
        text: String,
        knownServerHost: String? = null,
    ): String {
        val rawHost = knownServerHost
            ?.trim()
            ?.removePrefix("[")
            ?.removeSuffix("]")
            ?.substringBefore('%')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val normalizedHost = rawHost?.lowercase(Locale.US)
        val knownHostForms: Set<String> = if (rawHost != null) {
            val forms = NetBenchTargetParser.allCanonicalIpForms(rawHost)
            if (forms.isEmpty()) setOf(normalizedHost!!) else forms.mapTo(HashSet(forms.size + 1)) { it.lowercase(Locale.US) }.apply { add(normalizedHost!!) }
        } else {
            emptySet()
        }
        return IpMarkdownStructuralScanner.scanAndTransform(
            text = text,
            skipAnsiSgr = true,
            onMaskedIpToken = null,
            onRawIpv4 = { s, start, end, out ->
                out.replacement = evaluateIpv4Candidate(s, start, end, knownHostForms)
            },
            onRawIpv6 = { s, start, n, totalOpen, out ->
                evaluateIpv6Candidate(s, start, n, totalOpen, knownHostForms, out)
            },
        )
    }

    private fun evaluateIpv6Candidate(
        text: String,
        start: Int,
        n: Int,
        totalOpen: Int,
        knownHostForms: Set<String>,
        out: IpMarkdownStructuralScanner.TokenResult,
    ) {
        val ipv6End = IpMarkdownStructuralScanner.scanIpv6CandidateEnd(text, start, n, maxLen = 41)
        val tokenLen = ipv6End - start

        // Check IPv4-embedded IPv6 (e.g. `::ffff:203.0.113.42`, `0:0:0:0:0:ffff:203.0.113.42`)
        if (ipv6End < n && text[ipv6End] == '.' && tokenLen >= 3) {
            val lastColon = IpMarkdownStructuralScanner.findLastColon(text, start, ipv6End)
            if (lastColon >= start && lastColon + 1 < ipv6End) {
                val embeddedV4End = IpMarkdownStructuralScanner.tryScanIpv4End(text, lastColon + 1, n)
                if (embeddedV4End > lastColon + 1 &&
                    IpMarkdownStructuralScanner.isRawIpv4RightBoundaryAllowed(
                        text = text,
                        ipv4End = embeddedV4End,
                        totalOpen = totalOpen,
                        n = n,
                        skipAnsiSgr = true,
                    ) &&
                    IpMarkdownStructuralScanner.isValidIpv6PrefixForEmbeddedIpv4(text, start, lastColon)
                ) {
                    val fullLower = text.substring(start, embeddedV4End).lowercase(Locale.US)
                    val isExplicitServerHost = knownHostForms.isNotEmpty() && fullLower in knownHostForms
                    val embeddedHostOverride = if (isExplicitServerHost) {
                        setOf(text.substring(lastColon + 1, embeddedV4End).lowercase(Locale.US))
                    } else {
                        knownHostForms
                    }
                    val maskedEmbeddedV4 = evaluateIpv4Candidate(
                        text = text,
                        start = lastColon + 1,
                        end = embeddedV4End,
                        knownHostForms = embeddedHostOverride,
                    )
                    if (maskedEmbeddedV4 != null) {
                        out.replacement = text.substring(start, lastColon + 1) + maskedEmbeddedV4
                    }
                    out.endIndex = embeddedV4End
                    return
                }
            }
        }

        var effectiveEnd = ipv6End
        var hasTrailingColonBeforeStar = false
        if (effectiveEnd - start >= 3 &&
            text[effectiveEnd - 1] == ':' &&
            text[effectiveEnd - 2] != ':' &&
            IpMarkdownStructuralScanner.peekNextNonSgrChar(text, effectiveEnd, n) == '*'
        ) {
            effectiveEnd -= 1
            hasTrailingColonBeforeStar = true
        }
        val effectiveLen = effectiveEnd - start
        if (effectiveLen in 2..39) {
            val nextPlainChar = if (hasTrailingColonBeforeStar) {
                '*'
            } else {
                IpMarkdownStructuralScanner.peekNextNonSgrCharForIpRightBoundary(text, effectiveEnd, n)
            }
            val dotFollowsDigitOrStar = if (!hasTrailingColonBeforeStar && nextPlainChar == '.') {
                val afterDotIdx = IpMarkdownStructuralScanner.skipSgrSequences(text, effectiveEnd + 1, n)
                val afterDot = if (afterDotIdx < n) text[afterDotIdx] else '\u0000'
                afterDot in '0'..'9' || (
                    afterDot == '*' && (
                        hasDotInRange(text, start, effectiveEnd) ||
                            IpMarkdownStructuralScanner.peekNextNonSgrChar(text, afterDotIdx + 1, n) == '.'
                        )
                    )
            } else {
                false
            }
            val trailingStarAfterColon = if (!hasTrailingColonBeforeStar &&
                nextPlainChar == '*' &&
                text[effectiveEnd - 1] == ':'
            ) {
                val starStartIdx = IpMarkdownStructuralScanner.skipSgrSequences(text, effectiveEnd, n)
                var starEndIdx = starStartIdx
                while (starEndIdx < n && text[starEndIdx] == '*') {
                    starEndIdx++
                }
                val starRunLen = starEndIdx - starStartIdx
                val afterStars = IpMarkdownStructuralScanner.peekNextNonSgrChar(text, starEndIdx, n)
                val afterColonAfterStar = if (afterStars == ':') {
                    val colonIdx = IpMarkdownStructuralScanner.skipSgrSequences(text, starEndIdx, n)
                    IpMarkdownStructuralScanner.peekNextNonSgrChar(text, colonIdx + 1, n)
                } else {
                    '\u0000'
                }
                val isColonWildcardAfterStar = afterStars == ':' &&
                    afterColonAfterStar != '\u0000' &&
                    !afterColonAfterStar.isWhitespace()
                isColonWildcardAfterStar ||
                    !(starRunLen in 1..3 && (totalOpen >= starRunLen || IpMarkdownStructuralScanner.isItalicOpeningAfterStar(afterStars)))
            } else {
                false
            }
            if (!dotFollowsDigitOrStar &&
                !trailingStarAfterColon &&
                (hasTrailingColonBeforeStar || !IpMarkdownStructuralScanner.isIpv6BoundaryBlocked(nextPlainChar)) &&
                IpMarkdownStructuralScanner.hasAtLeastTwoColons(text, start, effectiveEnd)
            ) {
                val candidate = text.substring(start, effectiveEnd)
                if (isValidIpv6Address(candidate)) {
                    val lower = candidate.lowercase(Locale.US)
                    val isExplicitServerHost = knownHostForms.isNotEmpty() && lower in knownHostForms
                    if (isExplicitServerHost || !shouldPreserveIpv6(lower)) {
                        out.replacement = maskIpv6Literal(candidate)
                    }
                    out.endIndex = effectiveEnd
                    return
                }
            }
        }

        // Advance past non-matching hex/colon run safely without ever truncating mid-octet before '.'
        if (IpMarkdownStructuralScanner.scanHexColonRunSkipEnd(text, start, n) - start > 1) {
            out.skipRunOnMiss = true
        }
    }

    private fun hasDotInRange(text: String, start: Int, end: Int): Boolean {
        for (idx in start until end) {
            if (text[idx] == '.') return true
        }
        return false
    }

    private fun evaluateIpv4Candidate(
        text: String,
        start: Int,
        end: Int,
        knownHostForms: Set<String>,
    ): String? {
        var pos = start
        var a = 0
        var b = 0
        var c = 0
        for (octetIdx in 0 until 4) {
            if (octetIdx > 0) pos++ // skip '.'
            val octStart = pos
            var value = 0
            while (pos < end && text[pos] != '.') {
                value = value * 10 + (text[pos] - '0')
                pos++
            }
            val octLen = pos - octStart
            // Reject leading-zero tokens like "01.02.03.04" that are usually version numbers or dates
            if (octLen > 1 && text[octStart] == '0') return null
            if (value !in 0..255) return null
            when (octetIdx) {
                0 -> a = value
                1 -> b = value
                2 -> c = value
            }
        }
        val literal = text.substring(start, end)
        val isExplicitServerHost = knownHostForms.isNotEmpty() && literal in knownHostForms
        if (!isExplicitServerHost &&
            (shouldPreserveIpv4(literal, a, b, c) || isLikelyVersionNumber(text, start, end, a, b))
        ) {
            return null
        }
        return "$a.$b.*.*"
    }

    /**
     * Heuristic guard distinguishing 4-part software/kernel/browser version strings
     * (e.g. `kernel 5.15.0.105-generic`, `NextTrace 1.3.4.2`, `OpenSSL 3.0.13.1`,
     * `Chrome/124.0.63.207`) from real IPv4 addresses while never suppressing URLs,
     * `host/ip:port`, `/cidr`, or CLI IP arguments like `nexttrace 203.0.113.42`.
     */
    internal fun isLikelyVersionNumber(
        text: String,
        start: Int,
        end: Int,
        firstOctet: Int = -1,
        secondOctet: Int = -1,
    ): Boolean {
        val n = text.length
        val rightIdx = IpMarkdownStructuralScanner.skipSgrSequences(text, end, n)
        if (rightIdx < n) {
            val rightCh = text[rightIdx]
            // Explicit IP:port or IP/CIDR suffix strongly indicates an actual IPv4 address
            if (rightCh == ':' && rightIdx + 1 < n && text[rightIdx + 1] in '0'..'9') {
                return false
            }
            if (rightCh == '/' && rightIdx + 1 < n && text[rightIdx + 1] in '0'..'9') {
                var slashDigitsEnd = rightIdx + 1
                while (slashDigitsEnd < n && text[slashDigitsEnd] in '0'..'9') slashDigitsEnd++
                val prefixLen = text.substring(rightIdx + 1, slashDigitsEnd).toIntOrNull()
                if (prefixLen != null && prefixLen in 0..32) {
                    return false
                }
            }
            // Kernel / distro / semver prerelease or build suffix (e.g. `-generic`, `-amd64`, `-lts`, `+deb12u1`)
            if (rightCh == '-' || rightCh == '+') {
                var suffixEnd = rightIdx + 1
                while (suffixEnd < n && isVersionSuffixChar(text[suffixEnd])) {
                    suffixEnd++
                }
                if (suffixEnd > rightIdx + 1) {
                    val suffixLower = text.substring(rightIdx + 1, suffixEnd).lowercase(Locale.US)
                    val firstTag = suffixLower.substringBefore('-').substringBefore('.').substringBefore('+')
                    if (firstTag in VERSION_RIGHT_SUFFIX_EXACT ||
                        VERSION_RIGHT_SUFFIX_REGEX.matches(firstTag)
                    ) {
                        return true
                    }
                }
            }
        }

        // Resolve first two octets lazily when called without pre-parsed values
        var a = firstOctet
        var b = secondOctet
        if (a < 0) {
            val firstDot = text.indexOf('.', start)
            val secondDot = if (firstDot in (start + 1) until end) text.indexOf('.', firstDot + 1) else -1
            if (firstDot > start && secondDot > firstDot) {
                a = text.substring(start, firstDot).toIntOrNull() ?: -1
                b = text.substring(firstDot + 1, secondDot).toIntOrNull() ?: -1
            }
        }

        // Scan backwards past ANSI SGR sequences immediately before `start`
        var left = skipBackwardSgr(text, start - 1)
        if (left < 0) return false

        // Case 1: Product/version slash syntax (e.g. `Chrome/124.0.63.207`, `OpenSSL/3.0.13.1`, `curl/8.5.0.1`)
        // Exclude `://`, `//`, leading `/180.168.12.88`, and `host.example.com/203.0.113.42`
        if (text[left] == '/') {
            val beforeSlash = skipBackwardSgr(text, left - 1)
            if (beforeSlash >= 0 && text[beforeSlash] != '/' && text[beforeSlash] != ':') {
                var tokStart = beforeSlash
                while (tokStart >= 0 && isAsciiIdentChar(text[tokStart])) {
                    tokStart--
                }
                tokStart++
                val beforeIdent = if (tokStart > 0) text[tokStart - 1] else '\u0000'
                if (tokStart <= beforeSlash && beforeIdent != '.' && beforeIdent != '/') {
                    val productLower = text.substring(tokStart, beforeSlash + 1).lowercase(Locale.US)
                    if (productLower in VERSION_SLASH_PRODUCTS) {
                        return true
                    }
                }
            }
            return false
        }

        // Case 2: Space / separator preceded by a version keyword or software name (same line only)
        var sepIdx = left
        var sawSeparator = false
        while (sepIdx >= 0 && (text[sepIdx] == ' ' || text[sepIdx] == '\t')) {
            sawSeparator = true
            sepIdx--
        }
        if (sepIdx >= 0 && (text[sepIdx] == ':' || text[sepIdx] == '=' || text[sepIdx] == '：' || text[sepIdx] == '(')) {
            sawSeparator = true
            sepIdx--
            while (sepIdx >= 0 && (text[sepIdx] == ' ' || text[sepIdx] == '\t')) {
                sepIdx--
            }
        }
        if (!sawSeparator || sepIdx < 0) return false
        sepIdx = skipBackwardSgr(text, sepIdx)
        if (sepIdx < 0) return false

        var wordStart = sepIdx
        while (wordStart >= 0 && isVersionWordChar(text[wordStart])) {
            wordStart--
        }
        wordStart++
        if (wordStart > sepIdx) return false

        val rawWord = text.substring(wordStart, sepIdx + 1)
        val wordLower = rawWord.lowercase(Locale.US)
        if (wordLower in UNAMBIGUOUS_VERSION_PREFIX_WORDS) {
            return true
        }
        // Network CLI tools (`NextTrace`, `iperf3`, `mtr`, `curl`, etc.) can also take a target IP
        // on the command line (e.g. `nexttrace 203.0.113.42`), so treat as version ONLY when the
        // 4-part number looks like a low-major software version (e.g. `NextTrace 1.3.4.2`).
        if (wordLower in NETWORK_TOOL_VERSION_WORDS && a in 0..19 && b in 0..50) {
            val hasUpper = rawWord.any { it in 'A'..'Z' }
            val followedBySeparator = text[left] == ':' || text[left] == '=' || text[left] == '：'
            if (hasUpper || followedBySeparator) {
                return true
            }
        }
        return false
    }

    private fun skipBackwardSgr(text: String, fromIndex: Int): Int {
        var k = fromIndex
        while (k >= 2 && text[k] == 'm') {
            var esc = k - 1
            while (esc >= 0 && k - esc <= 66 && (text[esc] in '0'..'9' || text[esc] == ';' || text[esc] == ':')) {
                esc--
            }
            if (esc >= 1 && text[esc] == '[' && text[esc - 1] == '\u001B') {
                k = esc - 2
            } else {
                break
            }
        }
        return k
    }

    private fun isAsciiIdentChar(ch: Char): Boolean =
        ch in '0'..'9' || ch in 'a'..'z' || ch in 'A'..'Z' || ch == '_' || ch == '-' || ch == '+'

    private fun isVersionWordChar(ch: Char): Boolean =
        isAsciiIdentChar(ch) || Character.isLetter(ch)

    private fun isVersionSuffixChar(ch: Char): Boolean =
        ch in '0'..'9' || ch in 'a'..'z' || ch in 'A'..'Z' || ch == '_' || ch == '-' || ch == '.' || ch == '+'

    private val VERSION_RIGHT_SUFFIX_EXACT: Set<String> = setOf(
        "generic", "amd64", "arm64", "x86_64", "aarch64", "i386", "i686",
        "lts", "cloud", "debian", "ubuntu", "alpine", "virtual", "lowlatency",
        "hwe", "pae", "rt", "aws", "gcp", "azure", "standard", "server",
        "desktop", "default", "liquorix", "xanmod", "bbr", "zen", "pve",
        "alpha", "beta", "rc", "pre", "dev", "nightly", "snapshot", "dfsg",
    )

    private val VERSION_RIGHT_SUFFIX_REGEX = Regex(
        """^(?:rc\d+|alpha\d*|beta\d*|pre\d*|dev\d*|deb\d+u?\d*|el\d+.*|fc\d+|ubuntu\d*.*|dfsg\d*)$""",
    )

    private val VERSION_SLASH_PRODUCTS: Set<String> = setOf(
        "chrome", "chromium", "edg", "edge", "firefox", "safari", "opera", "opr",
        "webkit", "applewebkit", "gecko", "mozilla", "okhttp", "curl", "wget",
        "nginx", "apache", "caddy", "envoy", "haproxy", "openresty",
        "openssl", "libressl", "boringssl", "openssh", "dropbear",
        "python", "python3", "ruby", "perl", "php", "node", "nodejs",
        "go", "golang", "rust", "java", "openjdk", "gcc", "clang", "glibc", "musl",
        "docker", "containerd", "systemd", "linux", "kernel",
        "iperf", "iperf3", "fio", "sysbench", "nexttrace", "besttrace",
        "mtr", "speedtest", "geekbench", "goecs", "yabs", "anode", "android", "ios",
    )

    private val UNAMBIGUOUS_VERSION_PREFIX_WORDS: Set<String> = setOf(
        "v", "ver", "vers", "version", "release", "rel", "rev", "build",
        "kernel", "linux", "ubuntu", "debian", "centos", "rocky", "alma", "almalinux",
        "fedora", "alpine", "freebsd", "openbsd", "windows", "darwin", "macos",
        "openssl", "libressl", "boringssl", "openssh", "glibc", "musl",
        "gcc", "g++", "clang", "python", "python3", "perl", "ruby", "php",
        "node", "nodejs", "golang", "rust", "java", "openjdk",
        "docker", "podman", "containerd", "systemd", "bash", "zsh", "git",
        "fio", "sysbench", "geekbench", "goecs", "yabs", "nodequality",
        "chrome", "chromium", "firefox", "safari", "edge",
        "版本", "版本号", "内核", "内核版本",
    )

    private val NETWORK_TOOL_VERSION_WORDS: Set<String> = setOf(
        "nexttrace", "besttrace", "iperf", "iperf3", "mtr", "traceroute",
        "curl", "wget", "nginx", "apache", "caddy", "haproxy", "speedtest",
    )

    private fun shouldPreserveIpv4(literal: String, a: Int, b: Int, c: Int): Boolean {
        if (literal in WELL_KNOWN_DNS_IPV4) return true
        if (a == 0 || a == 10 || a == 127) return true
        if (a == 169 && b == 254) return true
        if (a == 172 && b in 16..31) return true
        if (a == 192 && b == 168) return true
        if (a == 255 && b == 255 && c == 255) return true
        return false
    }

    private fun shouldPreserveIpv6(lower: String): Boolean {
        if (lower == "::" || lower == "::1") return true
        if (lower.startsWith("fe80:") || lower.startsWith("fc") || lower.startsWith("fd")) return true
        if (lower.startsWith("ff")) return true // multicast
        if (lower == "2606:4700:4700::1111" || lower == "2606:4700:4700::1001" ||
            lower == "2001:4860:4860::8888" || lower == "2001:4860:4860::8844"
        ) {
            return true
        }
        return false
    }

    internal fun isValidIpv6Address(token: String): Boolean {
        if (!token.contains(':')) return false
        if (token.contains(":::")) return false

        val doubleColonIndex = token.indexOf("::")
        if (doubleColonIndex >= 0) {
            // At most one "::" allowed
            if (token.indexOf("::", startIndex = doubleColonIndex + 2) >= 0) return false
            val leftGroups = IpMarkdownStructuralScanner.countAndValidateHextetGroups(token, 0, doubleColonIndex)
            if (leftGroups < 0) return false
            val rightGroups = IpMarkdownStructuralScanner.countAndValidateHextetGroups(token, doubleColonIndex + 2, token.length)
            if (rightGroups < 0) return false
            val totalGroups = leftGroups + rightGroups
            return totalGroups in 1..7
        } else {
            // Uncompressed IPv6 must have exactly 8 colon-separated hex groups (excludes HH:MM:SS & MACs)
            return IpMarkdownStructuralScanner.countAndValidateHextetGroups(token, 0, token.length) == 8
        }
    }

    private fun maskIpv6Literal(address: String): String {
        if (address.startsWith("::")) {
            return "0:0:*:*"
        }
        // Only inspect groups BEFORE any `::` compression so a compressed host identifier
        // like `240e::1234` never leaks `1234` as the second routing-prefix hextet.
        val doubleColonIdx = address.indexOf("::")
        val prefixPart = if (doubleColonIdx >= 0) address.substring(0, doubleColonIdx) else address
        var g1Start = -1
        var g1End = -1
        var g2Start = -1
        var g2End = -1
        var segStart = 0
        for (idx in 0..prefixPart.length) {
            if (idx == prefixPart.length || prefixPart[idx] == ':') {
                if (idx > segStart) {
                    if (g1Start < 0) {
                        g1Start = segStart
                        g1End = idx
                    } else if (g2Start < 0) {
                        g2Start = segStart
                        g2End = idx
                        break
                    }
                }
                segStart = idx + 1
            }
        }
        return when {
            g2Start >= 0 -> "${prefixPart.substring(g1Start, g1End)}:${prefixPart.substring(g2Start, g2End)}:*:*"
            g1Start >= 0 -> "${prefixPart.substring(g1Start, g1End)}:*:*"
            else -> "0:0:*:*"
        }
    }
}
