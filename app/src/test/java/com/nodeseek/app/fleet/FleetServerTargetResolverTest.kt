package com.nodeseek.app.fleet

import com.nodeseek.app.data.fleet.ProbePanelClient
import com.nodeseek.app.domain.fleet.FleetAssetType
import com.nodeseek.app.domain.fleet.FleetServerTargetResolver
import com.nodeseek.app.domain.fleet.ProbePanelConfig
import com.nodeseek.app.domain.fleet.ProbePanelType
import com.nodeseek.app.domain.fleet.ProbeServerSnapshot
import com.nodeseek.app.domain.fleet.VpsAssetRecord
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FleetServerTargetResolverTest {

    @Test
    fun `sanitizeTargetHost cleans IPv4 IPv6 URLs and domains while rejecting empty masked and malformed inputs`() {
        // IPv4 + ports + URLs
        assertEquals("203.0.113.10", FleetServerTargetResolver.sanitizeTargetHost("203.0.113.10"))
        assertEquals("203.0.113.10", FleetServerTargetResolver.sanitizeTargetHost("  203.0.113.10:2222  "))
        assertEquals(
            "203.0.113.10",
            FleetServerTargetResolver.sanitizeTargetHost("https://user:pass@203.0.113.10:8443/panel?tab=1#top"),
        )
        assertEquals("198.51.100.7", FleetServerTargetResolver.sanitizeTargetHost("//198.51.100.7/status"))

        // IPv6 raw, bracketed, uppercase, expanded, with zone and port
        assertEquals(
            "2001:db8::1",
            FleetServerTargetResolver.sanitizeTargetHost("2001:0DB8:0000:0000:0000:0000:0000:0001"),
        )
        assertEquals("2001:db8::1", FleetServerTargetResolver.sanitizeTargetHost("[2001:DB8::1]"))
        assertEquals("2001:db8::1", FleetServerTargetResolver.sanitizeTargetHost("[2001:db8::1]:2222"))
        assertEquals(
            "2001:db8::1",
            FleetServerTargetResolver.sanitizeTargetHost("ssh://root@[2001:db8::1%25eth0]:22/shell"),
        )
        assertEquals("fe80::1", FleetServerTargetResolver.sanitizeTargetHost("fe80::1%wlan0"))

        // Domains (case, trailing dot, URL, userinfo, port, IDN)
        assertEquals("vps.example.com", FleetServerTargetResolver.sanitizeTargetHost("VPS.Example.COM."))
        assertEquals(
            "node-01.example.net",
            FleetServerTargetResolver.sanitizeTargetHost("https://admin@Node-01.Example.Net:8443/api/v1?x=@y"),
        )
        val punycode = FleetServerTargetResolver.sanitizeTargetHost("测试.example.com")
        assertNotNull(punycode)
        assertTrue(punycode!!.startsWith("xn--") && punycode.endsWith(".example.com"))

        // Canonical host key matches all equivalent forms
        assertEquals(
            FleetServerTargetResolver.canonicalHostKey("[2001:0db8:0000::1]:22"),
            FleetServerTargetResolver.canonicalHostKey("2001:db8::1"),
        )
        assertEquals(
            FleetServerTargetResolver.canonicalHostKey("https://VPS.EXAMPLE.COM:443/a"),
            FleetServerTargetResolver.canonicalHostKey("vps.example.com"),
        )

        // Rejected inputs
        val invalidInputs = listOf(
            null,
            "",
            "   ",
            "null",
            "NULL",
            "198.51.*.*",
            "2001:db8::****",
            "0.0.0.0",
            "0.1.2.3",
            "::",
            "[::]",
            "0:0:0:0:0:0:0:0",
            "999.999.999.999",
            "localhost",
            "198.51.100.1:0",
            "198.51.100.1:70000",
            "198.51.100.1:abc",
            "[2001:db8::1]garbage",
            "[2001:db8::1]:99999",
            "[2001:db8::1",
            "bad host.com",
            "198.51.100.1\nevil",
            "198.51.100.1\u0000",
        )
        invalidInputs.forEach { raw ->
            assertNull("Expected null for '$raw'", FleetServerTargetResolver.sanitizeTargetHost(raw))
        }
    }

    @Test
    fun `resolveForProbe handles exposed IP hidden IP with panel terminal and fallback availability`() {
        val v1PanelWithToken = ProbePanelConfig(
            id = "panel-v1",
            name = "Nezha V1",
            baseUrl = "https://status.example.com",
            panelType = ProbePanelType.NEZHA_V1,
            apiToken = "jwt-secret",
        )
        val komariPanelWithToken = ProbePanelConfig(
            id = "panel-km",
            name = "Komari",
            baseUrl = "https://km.example.com",
            panelType = ProbePanelType.KOMARI,
            apiToken = "km-key",
        )
        val v1PanelNoToken = v1PanelWithToken.copy(id = "panel-pub", apiToken = null)
        val v0PanelWithToken = ProbePanelConfig(
            id = "panel-v0",
            name = "Nezha V0",
            baseUrl = "https://v0.example.com",
            panelType = ProbePanelType.NEZHA_V0,
            apiToken = "v0-secret",
        )

        // 1. Exposed IPv4 + IPv6 prefers clean IPv4
        val withDualStack = ProbeServerSnapshot(
            panelId = "panel-v1",
            remoteServerId = "12",
            name = "JP-GIA",
            ipv4 = "198.51.100.12",
            ipv6 = "[2001:db8::12]",
        )
        val resDual = FleetServerTargetResolver.resolveForProbe(withDualStack, v1PanelWithToken)
        assertEquals("198.51.100.12", resDual.cleanHost)
        assertTrue(resDual.canOpenNetBench)
        assertTrue(resDual.canOpenSsh)
        assertTrue(resDual.supportsProbeTerminal)

        // 2. IPv6-only probe cleans brackets/uppercase
        val ipv6Only = ProbeServerSnapshot(
            panelId = "panel-v1",
            remoteServerId = "13",
            name = "DE-IPv6",
            ipv4 = "198.51.*.*",
            ipv6 = "[2001:0DB8::13]:22",
        )
        val resV6 = FleetServerTargetResolver.resolveForProbe(ipv6Only, v1PanelWithToken)
        assertEquals("2001:db8::13", resV6.cleanHost)
        assertTrue(resV6.canOpenNetBench)
        assertTrue(resV6.canOpenSsh)

        // 3. Hidden IP + Nezha v1 / Komari token: NetBench disabled, SSH enabled via panel terminal
        val hiddenV1 = ProbeServerSnapshot(panelId = "panel-v1", remoteServerId = "42", name = "Hidden-V1")
        val resHiddenV1 = FleetServerTargetResolver.resolveForProbe(hiddenV1, v1PanelWithToken)
        assertNull(resHiddenV1.cleanHost)
        assertFalse(resHiddenV1.canOpenNetBench)
        assertTrue(resHiddenV1.canOpenSsh)
        assertEquals("panel-v1", resHiddenV1.probePanelId)
        assertEquals("42", resHiddenV1.probeNodeId)

        val hiddenKomari = ProbeServerSnapshot(panelId = "panel-km", remoteServerId = "uuid-abc", name = "Hidden-KM")
        val resHiddenKm = FleetServerTargetResolver.resolveForProbe(hiddenKomari, komariPanelWithToken)
        assertFalse(resHiddenKm.canOpenNetBench)
        assertTrue(resHiddenKm.canOpenSsh)

        // 4. Hidden IP without token (or Nezha v0): both NetBench & SSH disabled
        val resPub = FleetServerTargetResolver.resolveForProbe(
            ProbeServerSnapshot(panelId = "panel-pub", remoteServerId = "1", name = "Public"),
            v1PanelNoToken,
        )
        assertFalse(resPub.canOpenNetBench)
        assertFalse(resPub.canOpenSsh)

        val resV0 = FleetServerTargetResolver.resolveForProbe(
            ProbeServerSnapshot(panelId = "panel-v0", remoteServerId = "1", name = "V0"),
            v0PanelWithToken,
        )
        assertFalse(resV0.canOpenNetBench)
        assertFalse(resV0.canOpenSsh)

        // 5. Hidden IP on probe falls back to linked asset's explicit serverHost
        val linkedAsset = testAsset(
            id = "vps-1",
            nickname = "JP-GIA",
            serverHost = "https://jp.example.com:2222",
            linkedProbeKey = "panel-v0:1",
        )
        val resFallback = FleetServerTargetResolver.resolveForProbe(
            snapshot = ProbeServerSnapshot(panelId = "panel-v0", remoteServerId = "1", name = "V0"),
            panel = v0PanelWithToken,
            linkedAsset = linkedAsset,
        )
        assertEquals("jp.example.com", resFallback.cleanHost)
        assertTrue(resFallback.canOpenNetBench)
        assertTrue(resFallback.canOpenSsh)
    }

    @Test
    fun `resolveForAsset prioritizes explicit host linked probe notes IP and ignores vendor portal domains`() {
        val komariPanel = ProbePanelConfig(
            id = "km-1",
            name = "KM",
            baseUrl = "https://km.example.com",
            panelType = ProbePanelType.KOMARI,
            apiToken = "secret",
        )
        val panels = mapOf(komariPanel.id to komariPanel)

        // 1. Explicit serverHost wins over notes/panelManageUrl
        val explicitAsset = testAsset(
            id = "a1",
            nickname = "BWG DC6",
            serverHost = "[2001:db8::99]:2222",
            notes = "old ip 198.51.100.1",
            panelManageUrl = "https://kiwivm.64clouds.com/main",
        )
        val resExplicit = FleetServerTargetResolver.resolveForAsset(explicitAsset, panelsById = panels)
        assertEquals("2001:db8::99", resExplicit.cleanHost)
        assertTrue(resExplicit.canOpenNetBench)
        assertTrue(resExplicit.canOpenSsh)

        // 2. Vendor portal domain in panelManageUrl is NOT mistakenly treated as server host
        val vendorOnlyAsset = testAsset(
            id = "a2",
            nickname = "BWG No IP",
            panelManageUrl = "https://kiwivm.64clouds.com/main",
            notes = "local proxy 127.0.0.1 and ::1 only",
        )
        val resVendorOnly = FleetServerTargetResolver.resolveForAsset(vendorOnlyAsset, panelsById = panels)
        assertNull(resVendorOnly.cleanHost)
        assertFalse(resVendorOnly.canOpenNetBench)
        assertFalse(resVendorOnly.canOpenSsh)

        // 3. Direct-IP control panel URL IS extracted (e.g. 1Panel/3x-ui on VPS IP)
        val directPanelAsset = testAsset(
            id = "a3",
            nickname = "1Panel Box",
            panelManageUrl = "https://203.0.113.55:8443/admin",
        )
        val resDirectPanel = FleetServerTargetResolver.resolveForAsset(directPanelAsset, panelsById = panels)
        assertEquals("203.0.113.55", resDirectPanel.cleanHost)
        assertTrue(resDirectPanel.canOpenNetBench)
        assertTrue(resDirectPanel.canOpenSsh)

        // 4. Notes IPv4/IPv6 extraction skips loopback and grabs public IP
        val notesAsset = testAsset(
            id = "a4",
            nickname = "Notes VPS",
            notes = "local 127.0.0.1 / public IP: 198.51.100.77 (backup)",
        )
        assertEquals("198.51.100.77", FleetServerTargetResolver.resolveForAsset(notesAsset).cleanHost)

        val notesIpv6Asset = testAsset(
            id = "a5",
            nickname = "Notes V6",
            notes = "ssh root@[2001:db8::77]:2222",
        )
        assertEquals("2001:db8::77", FleetServerTargetResolver.resolveForAsset(notesIpv6Asset).cleanHost)

        // 5. Linked Komari probe without IP still enables SSH via panel terminal
        val probeBoundAsset = testAsset(
            id = "a6",
            nickname = "Bound Komari",
            linkedProbeKey = "km-1:node-uuid-9",
        )
        val resBound = FleetServerTargetResolver.resolveForAsset(probeBoundAsset, panelsById = panels)
        assertNull(resBound.cleanHost)
        assertFalse(resBound.canOpenNetBench)
        assertTrue(resBound.canOpenSsh)
        assertEquals("km-1", resBound.probePanelId)
        assertEquals("node-uuid-9", resBound.probeNodeId)

        // 6. Domain assets never resolve quick-connect VPS targets
        val domainAsset = testAsset(
            id = "d1",
            assetType = FleetAssetType.DOMAIN_CERT,
            nickname = "My Domain",
            domainName = "example.com",
        )
        val resDomain = FleetServerTargetResolver.resolveForAsset(domainAsset, panelsById = panels)
        assertFalse(resDomain.canOpenNetBench)
        assertFalse(resDomain.canOpenSsh)
    }

    @Test
    fun `ProbePanelClient extracts and sanitizes ipv4 and ipv6 across Nezha v0 Nezha v1 and Komari`() = runTest {
        val server = MockWebServer()
        val fixedNowMillis = 1_763_560_845_000L
        val nowSec = fixedNowMillis / 1000L
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/v1/server/details" -> MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "code": 0,
                      "result": [
                        {
                          "id": 10,
                          "name": "V0-Host",
                          "ipv4": "198.51.100.10",
                          "ipv6": "[2001:0DB8::10]",
                          "last_active": ${nowSec - 5}
                        },
                        {
                          "id": 11,
                          "name": "V0-Masked",
                          "ipv4": "198.51.*.*",
                          "ipv6": "::",
                          "last_active": ${nowSec - 5}
                        }
                      ]
                    }
                    """.trimIndent(),
                )
                "/api/v1/server" -> MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "success": true,
                      "data": [
                        {
                          "id": 20,
                          "name": "V1-GeoIp",
                          "last_active": "2025-11-19T14:00:40Z",
                          "geoip": {
                            "country_code": "jp",
                            "ip": {
                              "ipv4_addr": "203.0.113.20",
                              "ipv6_addr": "2001:db8:0:0::20"
                            }
                          }
                        }
                      ]
                    }
                    """.trimIndent(),
                )
                "/api/nodes" -> MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "status": "success",
                      "data": [
                        {
                          "uuid": "km-node-1",
                          "name": "KM-Node",
                          "ipv4": "198.51.100.30",
                          "ipv6": "2001:db8::30"
                        }
                      ]
                    }
                    """.trimIndent(),
                )
                "/api/recent/km-node-1" -> MockResponse().setResponseCode(200).setBody(
                    """{"status":"success","data":[]}""",
                )
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            val client = ProbePanelClient(
                nowMillisProvider = { fixedNowMillis },
                allowLoopbackHttpWithCredentials = true,
            )

            // Nezha v0
            val v0 = client.fetchPanelServers(
                ProbePanelConfig(
                    id = "pv0",
                    name = "V0",
                    baseUrl = server.url("/").toString(),
                    panelType = ProbePanelType.NEZHA_V0,
                    apiToken = "tok",
                ),
            ).snapshots
            assertEquals("198.51.100.10", v0[0].ipv4)
            assertEquals("2001:db8::10", v0[0].ipv6)
            assertEquals("198.51.100.10", v0[0].preferredHost)
            assertEquals("", v0[1].ipv4)
            assertEquals("", v0[1].ipv6)
            assertEquals("", v0[1].preferredHost)

            // Nezha v1
            val v1 = client.fetchPanelServers(
                ProbePanelConfig(
                    id = "pv1",
                    name = "V1",
                    baseUrl = server.url("/").toString(),
                    panelType = ProbePanelType.NEZHA_V1,
                    apiToken = "jwt",
                ),
            ).snapshots
            assertEquals("203.0.113.20", v1.single().ipv4)
            assertEquals("2001:db8::20", v1.single().ipv6)

            // Komari
            val km = client.fetchPanelServers(
                ProbePanelConfig(
                    id = "pkm",
                    name = "KM",
                    baseUrl = server.url("/").toString(),
                    panelType = ProbePanelType.KOMARI,
                    apiToken = "key",
                ),
            ).snapshots
            assertEquals("198.51.100.30", km.single().ipv4)
            assertEquals("2001:db8::30", km.single().ipv6)
        } finally {
            server.shutdown()
        }
    }

    private fun testAsset(
        id: String,
        nickname: String,
        assetType: FleetAssetType = FleetAssetType.VPS,
        serverHost: String = "",
        notes: String = "",
        panelManageUrl: String = "",
        linkedProbeKey: String? = null,
        domainName: String? = null,
    ): VpsAssetRecord = VpsAssetRecord(
        id = id,
        nickname = nickname,
        providerName = "DMIT",
        specsSummary = "2C / 2G",
        region = "JP",
        renewalAmount = "39.90",
        expiryDateIso = "2027-01-01",
        panelManageUrl = panelManageUrl,
        linkedProbeKey = linkedProbeKey,
        notes = notes,
        assetType = assetType,
        domainName = domainName,
        serverHost = serverHost,
    )
}
