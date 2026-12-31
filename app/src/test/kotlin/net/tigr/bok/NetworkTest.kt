package net.tigr.bok

import net.tigr.bok.core.Agreement
import net.tigr.bok.core.FixedName
import net.tigr.bok.data.Network
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sections 4 and 9.2: the JSON of a network. */
class NetworkTest {

    private val id = "3f0c2a5e-8b1d-4c6f-9a7e-0123456789ab"
    private val otherId = "7d1e4b90-2c3f-4a5b-8c6d-ba9876543210"
    private val awkward = "\"'\\/ \n\r\t\b\u0000\u0001\u001f\u007f\u2028\u2029\ufeff </x> {[]}:, \\n \\u0041 %s \$x " +
        "\u00fc\u00df\u4e2d\u0628 \uD83D\uDD11 # - |"

    private fun network(
        name: String = "home",
        config: String = "bok: {}\n",
        keys: String = "bok1:keys",
        pki: String? = null,
        notAfter: String = "2027-12-01T00:00:00Z",
        allTraffic: Boolean = false,
        routes: List<String> = listOf("10.20.30.0/24"),
        dnsServers: List<String> = emptyList(),
        excludedApps: Set<String> = emptySet(),
        created: String? = null,
        renewedBy: String? = null,
        deviceName: String? = null,
        addresses: List<String>? = null,
        agreed: Agreement? = null,
    ) = Network(
        id, name, config, keys, pki, notAfter, allTraffic, routes, dnsServers, excludedApps,
        created = created, renewedBy = renewedBy, deviceName = deviceName, addresses = addresses, agreed = agreed,
    )

    private fun assertSame(expected: Network, actual: Network) {
        assertEquals(expected.name, actual.name)
        assertEquals(expected.config, actual.config)
        assertEquals(expected.keys, actual.keys)
        assertEquals(expected.pki, actual.pki)
        assertEquals(expected.notAfter, actual.notAfter)
        assertEquals(expected.allTraffic, actual.allTraffic)
        assertEquals(expected.routes, actual.routes)
        assertEquals(expected.dnsServers, actual.dnsServers)
        assertEquals(expected.excludedApps, actual.excludedApps)
        assertEquals(expected.created, actual.created)
        assertEquals(expected.renewedBy, actual.renewedBy)
        assertEquals(expected.deviceName, actual.deviceName)
        assertEquals(expected.addresses, actual.addresses)
        assertEquals(expected.agreed, actual.agreed)
    }

    private fun roundTrip(network: Network) = assertSame(network, Network.fromJson(id, network.toJson()))

    @Test
    fun roundTripKeepsEveryField() {
        roundTrip(network())
        roundTrip(network(pki = """{"ca":"x"}""", excludedApps = setOf("com.example.a", "com.example.b")))
        roundTrip(network(allTraffic = true))
        // The order of routes and servers is kept.
        roundTrip(network(routes = listOf("192.0.2.0/24", "0.0.0.0/0", "10.20.30.0/24", "::/0")))
        roundTrip(network(dnsServers = listOf("2001:db8::53", "192.0.2.53")))
        roundTrip(network(routes = emptyList(), dnsServers = emptyList()))
    }

    @Test
    fun roundTripKeepsTheOriginOfAJoinedNetwork() {
        roundTrip(network(created = "2026-12-30T00:00:00Z", renewedBy = "WFQG-WM6W-TZKC-FPQQ"))
        roundTrip(network(created = "2026-12-30T00:00:00Z"))
        roundTrip(network(renewedBy = "WFQG-WM6W-TZKC-FPQQ"))
        roundTrip(network(created = "null", renewedBy = "null"))
    }

    /** The parameters do not have to be given for an import. */
    @Test
    fun anImportedNetworkHasNoOrigin() {
        val imported = Network(id, "home", "bok: {}\n", "bok1:keys", null, "", false, emptyList(), emptyList())
        for (network in listOf(imported, Network.fromJson(id, imported.toJson()))) {
            assertNull(network.created)
            assertNull(network.renewedBy)
        }
    }

    /** As stored by a version of the app without these fields. The names in the JSON do not matter here. */
    @Test
    fun aStoredNetworkWithoutTheNewFieldsIsRead() {
        val json = JSONObject(network(pki = "{}", created = "mark 1", renewedBy = "mark 2").toJson())
        val added = json.keys().asSequence().toSet().filter { json.get(it) == "mark 1" || json.get(it) == "mark 2" }
        assertEquals("the new fields in the JSON", 2, added.size)
        added.forEach { json.remove(it) }
        assertSame(network(pki = "{}"), Network.fromJson(id, json.toString()))
    }

    /** The name and the addresses in the certificate, for the comparison in section 9.7. */
    @Test
    fun roundTripKeepsTheDevice() {
        for (addresses in listOf(null, emptyList(), listOf("10.20.30.7/24"), listOf("2001:db8::7/64", "10.20.30.7/24"))) {
            roundTrip(network(deviceName = "phone", addresses = addresses))
            roundTrip(network(addresses = addresses))
        }
        roundTrip(network(deviceName = awkward))
        roundTrip(network(deviceName = "null", addresses = listOf("null", "", awkward)))
    }

    /**
     * The files that versions of the app have really written: the first one, and that with requests, which had
     * no addresses. Networks on the devices of users have these forms.
     */
    @Test
    fun filesOfOlderVersionsAreRead() {
        val first = """{"name":"home","config":"bok: {}\n","keys":"bok1:keys","pki":null,"not_after":"2027-12-01T00:00:00Z",""" +
            """"all_traffic":true,"routes":["10.20.30.0/24","0.0.0.0/0"],"dns_servers":["192.0.2.53"],"excluded_apps":["com.example.a"]"""
        fun expected(created: String? = null, renewedBy: String? = null, deviceName: String? = null) = network(
            allTraffic = true, routes = listOf("10.20.30.0/24", "0.0.0.0/0"), dnsServers = listOf("192.0.2.53"),
            excludedApps = setOf("com.example.a"), created = created, renewedBy = renewedBy, deviceName = deviceName,
        )
        assertSame(expected(), Network.fromJson(id, "$first}"))
        val imported = """$first,"created":null,"renewed_by":null,"device_name":"phone"}"""
        assertSame(expected(deviceName = "phone"), Network.fromJson(id, imported))
        val joined = """$first,"created":"2026-12-30T00:00:00Z","renewed_by":"WFQG-WM6W-TZKC-FPQQ","device_name":"phone"}"""
        val read = Network.fromJson(id, joined)
        assertSame(expected("2026-12-30T00:00:00Z", "WFQG-WM6W-TZKC-FPQQ", "phone"), read)
        assertNull(read.addresses)
        // Changing the apps outside the VPN stores such a network in the new form.
        assertSame(read, Network.fromJson(id, read.withExcludedApps(read.excludedApps).toJson()))
    }

    // --- the agreement about names, sections 4 and 13.2

    private val agreement = Agreement(
        zone = "example.com",
        hosts = listOf(FixedName("b.example.com", listOf("192.0.2.10", "2001:db8::10")), FixedName("a.example.com", listOf("10.20.30.91"))),
        searchDomains = listOf("search.example.net", "example.org"),
        matchDomains = listOf("match.example.net"),
    )

    /** Every field differs from its default. */
    private fun complete(agreed: Agreement?) = network(
        pki = Network.pki("ca", "cert", "key"), allTraffic = true, dnsServers = listOf("10.20.30.5"), excludedApps = setOf("com.example.a"),
        created = "2026-12-30T00:00:00Z", renewedBy = "WFQG-WM6W-TZKC-FPQQ", deviceName = "phone", addresses = listOf("10.20.30.7/24"),
        agreed = agreed,
    )

    @Test
    fun roundTripKeepsTheAgreement() {
        roundTrip(complete(agreement))
        roundTrip(complete(null))
        // Without names. This is not the same as no agreement.
        roundTrip(complete(Agreement(null, emptyList(), emptyList(), emptyList())))
        roundTrip(complete(Agreement(null, emptyList(), listOf("example.com"), listOf("example.net"))))
        roundTrip(complete(Agreement("bok", emptyList(), emptyList(), emptyList())))
        roundTrip(complete(Agreement("bok", listOf(FixedName("a.bok", emptyList())), listOf(awkward), listOf("", "null"))))
        roundTrip(complete(Agreement("null", emptyList(), emptyList(), emptyList())))
    }

    @Test
    fun aNetworkOf100HasNoAgreement() {
        val stored = JSONObject(complete(agreement).toJson())
        assertTrue("the agreement is the field names", stored.has("names"))
        stored.remove("names")
        assertSame(complete(null), Network.fromJson(id, stored.toString()))
        stored.put("names", JSONObject.NULL)
        assertSame(complete(null), Network.fromJson(id, stored.toString()))
        assertNull(Network(id, "home", "", "", null, "", false, emptyList(), emptyList()).agreed)
    }

    @Test
    fun withAgreementChangesNothingElse() {
        for (before in listOf(null, Agreement("bok", emptyList(), emptyList(), emptyList()))) {
            val network = complete(before)
            val after = network.withAgreement(agreement)
            assertEquals(id, after.id)
            assertSame(complete(agreement), after)
            assertEquals("the old object", before, network.agreed)
        }
    }

    @Test
    fun excludedAppsDoNotChangeTheAgreement() {
        val apps = complete(agreement).excludedApps
        assertSame(complete(agreement), complete(agreement).withExcludedApps(setOf("com.example.b")).withExcludedApps(apps))
        assertSame(complete(null), complete(null).withExcludedApps(apps))
    }

    @Test
    fun publicPkiHasNoPrivateKey() {
        fun fields(text: String?) = JSONObject(text!!).let { json -> json.keys().asSequence().toSet().associateWith { json.getString(it) } }
        val pem = "-----BEGIN EXAMPLE-----\nQUJD+/==\n-----END EXAMPLE-----\n"
        assertEquals(mapOf("ca" to pem, "cert" to awkward), fields(network(pki = Network.pki(pem, awkward, "key-secret")).publicPki))
        assertEquals(mapOf("ca" to pem, "cert" to pem), fields(network(pki = Network.pki(pem, pem, "")).publicPki))
        assertEquals(mapOf("cert" to "B"), fields(network(pki = Network.pki("", "B", "key-secret")).publicPki))
        assertNull(network(pki = null).publicPki)
        // Only the key, the rest is in the configuration.
        assertFalse(network(pki = Network.pki("", "", "key-secret")).publicPki.orEmpty().contains("secret"))
        // The network itself keeps its key.
        val network = network(pki = Network.pki("A", "B", "C"))
        network.publicPki
        assertEquals("C", JSONObject(network.pki!!).getString("key"))
    }

    @Test
    fun excludedAppsDoNotChangeTheDevice() {
        val network = network(deviceName = "phone", addresses = listOf("10.20.30.7/24"))
        assertSame(network, network.withExcludedApps(emptySet()))
    }

    @Test
    fun excludedAppsDoNotChangeTheOrigin() {
        val network = network(created = "2026-12-30T00:00:00Z", renewedBy = "WFQG-WM6W-TZKC-FPQQ")
        assertSame(network, network.withExcludedApps(emptySet()))
    }

    @Test
    fun roundTripKeepsAwkwardCharacters() {
        roundTrip(network(name = awkward))
        roundTrip(network(config = awkward))
        roundTrip(network(keys = awkward))
        roundTrip(network(pki = Network.pki(awkward, awkward, awkward)))
        roundTrip(network(notAfter = awkward))
    }

    @Test
    fun roundTripKeepsTextsThatLookLikeOtherTypes() {
        for (text in listOf("", " ", "null", "true", "0123", "1.0", "[]", "{}")) {
            roundTrip(network(name = text, config = text, keys = text, pki = text, notAfter = text))
        }
    }

    @Test
    fun roundTripKeepsALongConfiguration() {
        roundTrip(network(config = "# line with \"quotes\"\n".repeat(3000)))
    }

    @Test
    fun idComesFromOutside() {
        val read = Network.fromJson(otherId, network().toJson())
        assertEquals(otherId, read.id)
        assertSame(network(), read)
    }

    @Test
    fun excludedAppsAreReplacedAndNothingElse() {
        val before = network(pki = "{}", allTraffic = true, excludedApps = setOf("com.example.a"))
        val after = before.withExcludedApps(setOf("com.example.b", "com.example.c"))
        assertEquals(id, after.id)
        assertSame(network(pki = "{}", allTraffic = true, excludedApps = setOf("com.example.b", "com.example.c")), after)
        assertEquals(setOf("com.example.a"), before.excludedApps)
        assertEquals(emptySet<String>(), after.withExcludedApps(emptySet()).excludedApps)
    }

    @Test
    fun excludedAppsAreEmptyByDefault() {
        assertEquals(emptySet<String>(), Network(id, "home", "", "", null, "", false, emptyList(), emptyList()).excludedApps)
    }

    @Test
    fun toStringContainsNoSecret() {
        val pki = Network.pki("ca-secret", "cert-secret", "key-secret")
        val network = network(config = "config-secret", keys = "keys-secret", pki = pki)
        val others = listOf(network.withExcludedApps(setOf("com.example.a")), network.withAgreement(agreement))
        for (text in listOf("$network") + others.map { "$it" }) {
            assertFalse(text, text.contains("secret"))
        }
    }

    @Test
    fun pkiIsNullIfAllTextsAreBlank() {
        assertNull(Network.pki("", "", ""))
        assertNull(Network.pki(" ", "\n", "\t \r\n"))
    }

    @Test
    fun pkiContainsOnlyTextsThatAreNotBlank() {
        fun fields(text: String?) = JSONObject(text!!).let { json -> json.keys().asSequence().toSet().associateWith { json.getString(it) } }
        assertEquals(mapOf("ca" to "A", "cert" to "B", "key" to "C"), fields(Network.pki("A", "B", "C")))
        assertEquals(mapOf("ca" to "A"), fields(Network.pki("A", "", " ")))
        assertEquals(mapOf("cert" to "B"), fields(Network.pki("\n", "B", "")))
        assertEquals(mapOf("key" to "C"), fields(Network.pki("", "", "C")))
        assertEquals(mapOf("ca" to "A", "key" to "C"), fields(Network.pki("A", "", "C")))
    }

    @Test
    fun pkiKeepsTheTexts() {
        val pem = "-----BEGIN EXAMPLE-----\nQUJD+/==\n-----END EXAMPLE-----\n"
        assertEquals(pem, JSONObject(Network.pki(pem, "", "")!!).getString("ca"))
        assertEquals(awkward, JSONObject(Network.pki("", "", awkward)!!).getString("key"))
    }
}
