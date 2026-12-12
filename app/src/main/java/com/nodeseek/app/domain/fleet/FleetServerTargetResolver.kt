package com.nodeseek.app.domain.fleet

import com.nodeseek.app.domain.netbench.NetBenchTargetParser
import java.util.Locale

/**
 * Resolved quick-connect capability for launching Mobile NetBench or Lite SSH from a server card
 * in "我的服务器" without ever forwarding blank, masked, or malformed host targets into navigation.
 */
data class FleetQuickConnectTarget(
    val cleanHost: String?,
    val displayName: String,
    val probePanelId: String? = null,
    val probeNodeId: String? = null,
    val supportsProbeTerminal: Boolean = false,
) {
    val canOpenNetBench: Boolean
        get() = !cleanHost.isNullOrBlank()

    val canOpenSsh: Boolean
        get() = !cleanHost.isNullOrBlank() ||
            (supportsProbeTerminal && !probePanelId.isNullOrBlank() && !probeNodeId.isNullOrBlank())
}

/**
 * Pure domain utility for cleaning server/probe host inputs (stripping URL schemes, userinfo,
 * paths, ports, IPv6 brackets/zones, and masked placeholders) and resolving quick-connect targets.
 */
object FleetServerTargetResolver {

    private val SCHEME_REGEX = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*)://(.*)$")
    private val IPV4_TOKEN_REGEX = Regex(
        """(?<![0-9.])((?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(?:\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3})(?![0-9.])""",
    )
    private val BRACKETED_IPV6_TOKEN_REGEX = Regex("""\[([0-9a-fA-F:.%]{2,64})]""")
    private val BARE_IPV6_TOKEN_REGEX = Regex("""(?<![0-9a-fA-F:])([0-9a-fA-F:]{3,45})(?![0-9a-fA-F:])""")

    /**
     * Cleans and validates [raw] into a bare host suitable for `MobileNetBenchRoute` and SSH Vault:
     * - IPv4 (`203.0.113.10`, `https://203.0.113.10:8443/path` -> `203.0.113.10`)
     * - IPv6 (`[2001:DB8::1]:2222`, `2001:0db8::1%eth0` -> `2001:db8::1`, no brackets)
     * - Domain (`https://user@VPS.Example.com:443/panel?x=1` -> `vps.example.com`)
     *
     * Returns `null` for blank strings, masked IPs (`198.51.*.*`), unspecified addresses (`0.0.0.0`,
     * `::`), control characters, invalid ports, or non-host tokens.
     */
    fun sanitizeTargetHost(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it == '\u0000' || it == '\r' || it == '\n' || it == '\t' || it.isWhitespace() }) {
            return null
        }
        if (trimmed.contains('*') || trimmed.equals("null", ignoreCase = true)) {
            return null
        }

        var working = trimmed
        val schemeMatch = SCHEME_REGEX.matchEntire(working)
        if (schemeMatch != null) {
            working = schemeMatch.groupValues[2]
        } else if (working.startsWith("//")) {
            working = working.substring(2)
        }

        // Strip path, query, and fragment before userinfo so '@' in paths does not corrupt host.
        val pathCut = working.indexOfAny(charArrayOf('/', '?', '#'))
        if (pathCut >= 0) {
            working = working.substring(0, pathCut)
        }
        val atIndex = working.lastIndexOf('@')
        if (atIndex >= 0) {
            working = working.substring(atIndex + 1)
        }

        working = working.trim()
        if (working.isEmpty()) return null

        // Case 1: Bracketed IPv6 e.g. [2001:db8::1] or [2001:db8::1]:8443
        if (working.startsWith('[')) {
            val closeIdx = working.indexOf(']')
            if (closeIdx <= 1) return null
            val inner = stripIpv6Zone(working.substring(1, closeIdx).trim()).trim()
            val remainder = working.substring(closeIdx + 1).trim()
            if (remainder.isNotEmpty()) {
                if (!remainder.startsWith(':')) return null
                if (!isValidPortToken(remainder.substring(1).trim())) return null
            }
            return canonicalizeUsableIpv6(inner)
        }

        // Case 2: Raw IPv6 (contains >= 2 colons)
        val colonCount = working.count { it == ':' }
        if (colonCount >= 2) {
            val inner = stripIpv6Zone(working).trim()
            return canonicalizeUsableIpv6(inner)
        }

        // Case 3: IPv4 or Domain (optionally with :port)
        val hostPart = if (colonCount == 1) {
            val idx = working.indexOf(':')
            val portToken = working.substring(idx + 1).trim()
            if (!isValidPortToken(portToken)) return null
            working.substring(0, idx).trim()
        } else {
            working
        }.trimEnd('.')

        if (hostPart.isEmpty()) return null

        if (NetBenchTargetParser.isIpv4Literal(hostPart)) {
            val octets = NetBenchTargetParser.parseIpv4Octets(hostPart) ?: return null
            if (octets[0] == 0) return null
            return hostPart
        }

        return VpsAssetRecord.normalizeDomainName(hostPart)
    }

    /**
     * Canonical lowercase host key for matching Fleet targets against SSH Vault profiles
     * (normalizes IPv6 expanded/bracketed/compressed forms identically).
     */
    fun canonicalHostKey(raw: String?): String? =
        sanitizeTargetHost(raw)?.lowercase(Locale.ROOT)

    /**
     * Extracts a usable non-loopback IPv4/IPv6 literal from free-form text (such as asset notes).
     */
    fun extractIpFromFreeText(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null

        for (match in IPV4_TOKEN_REGEX.findAll(text)) {
            val candidate = match.groupValues[1]
            val clean = sanitizeTargetHost(candidate) ?: continue
            if (!isLoopbackLiteral(clean)) return clean
        }

        if (text.contains(':')) {
            for (match in BRACKETED_IPV6_TOKEN_REGEX.findAll(text)) {
                val candidate = "[${match.groupValues[1]}]"
                val clean = sanitizeTargetHost(candidate) ?: continue
                if (!isLoopbackLiteral(clean)) return clean
            }
            for (match in BARE_IPV6_TOKEN_REGEX.findAll(text)) {
                val candidate = match.groupValues[1]
                if (candidate.count { it == ':' } < 2) continue
                val clean = sanitizeTargetHost(candidate) ?: continue
                if (!isLoopbackLiteral(clean)) return clean
            }
        }

        return null
    }

    /**
     * Extracts a literal IP host from a URL (e.g. direct-IP 1Panel / 3x-ui control panel),
     * intentionally skipping provider portal domain names such as `kiwivm.64clouds.com`.
     */
    fun extractIpHostFromUrl(rawUrl: String?): String? {
        val clean = sanitizeTargetHost(rawUrl) ?: return null
        val isLiteral = NetBenchTargetParser.isIpv4Literal(clean) || NetBenchTargetParser.isIpv6Literal(clean)
        if (!isLiteral || isLoopbackLiteral(clean)) return null
        return clean
    }

    /**
     * Splits a probe key (`"panelId:remoteServerId"`) into `(panelId, remoteServerId)`.
     */
    fun parseProbeKey(probeKey: String?): Pair<String, String>? {
        val trimmed = probeKey?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val idx = trimmed.indexOf(':')
        if (idx <= 0 || idx >= trimmed.lastIndex) return null
        val panelId = trimmed.substring(0, idx).trim()
        val nodeId = trimmed.substring(idx + 1).trim()
        if (panelId.isEmpty() || nodeId.isEmpty()) return null
        return panelId to nodeId
    }

    fun supportsProbeTerminal(panel: ProbePanelConfig?): Boolean {
        if (panel == null) return false
        if (panel.apiToken.isNullOrBlank()) return false
        return when (panel.effectivePanelType) {
            ProbePanelType.NEZHA_V1,
            ProbePanelType.KOMARI,
            -> true
            ProbePanelType.NEZHA_V0,
            ProbePanelType.AUTO,
            -> false
        }
    }

    fun resolveProbeTargetHost(
        snapshot: ProbeServerSnapshot?,
        linkedAsset: VpsAssetRecord? = null,
    ): String? {
        if (snapshot != null) {
            sanitizeTargetHost(snapshot.ipv4)?.let { return it }
            sanitizeTargetHost(snapshot.ipv6)?.let { return it }
        }
        if (linkedAsset != null) {
            return resolveAssetTargetHost(linkedAsset, linkedProbe = null)
        }
        return null
    }

    fun resolveAssetTargetHost(
        asset: VpsAssetRecord,
        linkedProbe: ProbeServerSnapshot? = null,
    ): String? {
        sanitizeTargetHost(asset.serverHost)?.let { return it }
        if (linkedProbe != null) {
            sanitizeTargetHost(linkedProbe.ipv4)?.let { return it }
            sanitizeTargetHost(linkedProbe.ipv6)?.let { return it }
        }
        sanitizeTargetHost(asset.tlsHost)?.let { return it }
        sanitizeTargetHost(asset.domainName)?.let { return it }
        extractIpFromFreeText(asset.notes)?.let { return it }
        extractIpFromFreeText(asset.nickname)?.let { return it }
        extractIpHostFromUrl(asset.panelManageUrl)?.let { return it }
        return null
    }

    fun resolveForProbe(
        snapshot: ProbeServerSnapshot,
        panel: ProbePanelConfig?,
        linkedAsset: VpsAssetRecord? = null,
    ): FleetQuickConnectTarget {
        val cleanHost = resolveProbeTargetHost(snapshot = snapshot, linkedAsset = linkedAsset)
        val panelId = snapshot.panelId.trim().takeIf { it.isNotEmpty() }
        val nodeId = snapshot.remoteServerId.trim().takeIf { it.isNotEmpty() }
        return FleetQuickConnectTarget(
            cleanHost = cleanHost,
            displayName = snapshot.name.trim().ifBlank { linkedAsset?.nickname?.trim().orEmpty() },
            probePanelId = panelId,
            probeNodeId = nodeId,
            supportsProbeTerminal = supportsProbeTerminal(panel),
        )
    }

    fun resolveForAsset(
        asset: VpsAssetRecord,
        linkedProbe: ProbeServerSnapshot? = null,
        panelsById: Map<String, ProbePanelConfig> = emptyMap(),
    ): FleetQuickConnectTarget {
        if (asset.isDomainAsset) {
            return FleetQuickConnectTarget(
                cleanHost = null,
                displayName = asset.nickname.trim(),
            )
        }
        val cleanHost = resolveAssetTargetHost(asset = asset, linkedProbe = linkedProbe)
        val parsedProbe = linkedProbe?.let { it.panelId.trim() to it.remoteServerId.trim() }
            ?: parseProbeKey(asset.linkedProbeKey)
        val panelId = parsedProbe?.first?.takeIf { it.isNotEmpty() }
        val nodeId = parsedProbe?.second?.takeIf { it.isNotEmpty() }
        val panel = panelId?.let { panelsById[it] }
        return FleetQuickConnectTarget(
            cleanHost = cleanHost,
            displayName = asset.nickname.trim().ifBlank { linkedProbe?.name?.trim().orEmpty() },
            probePanelId = panelId,
            probeNodeId = nodeId,
            supportsProbeTerminal = supportsProbeTerminal(panel),
        )
    }

    private fun canonicalizeUsableIpv6(candidate: String): String? {
        val hextets = NetBenchTargetParser.parseIpv6Hextets(candidate) ?: return null
        // Reject unspecified address `::`
        if (hextets.all { it == 0 }) return null
        return NetBenchTargetParser.formatCanonicalIpv6Compressed(hextets).lowercase(Locale.ROOT)
    }

    private fun isLoopbackLiteral(host: String): Boolean {
        NetBenchTargetParser.parseIpv4Octets(host)?.let { octets ->
            return octets[0] == 127
        }
        NetBenchTargetParser.parseIpv6Hextets(host)?.let { hextets ->
            return (0..6).all { hextets[it] == 0 } && hextets[7] == 1
        }
        return false
    }

    private fun stripIpv6Zone(raw: String): String {
        val pct = raw.indexOf('%')
        return if (pct >= 0) raw.substring(0, pct) else raw
    }

    private fun isValidPortToken(token: String): Boolean {
        if (token.isEmpty() || token.any { !it.isDigit() }) return false
        val parsed = token.toIntOrNull() ?: return false
        return parsed in 1..65535
    }
}
