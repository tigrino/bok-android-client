package io.github.tigrino.bok

import io.github.tigrino.bok.data.Network
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** Section 4: the JSON of a network. */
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
    ) = Network(id, name, config, keys, pki, notAfter, allTraffic, routes, dnsServers, excludedApps)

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
        for (text in listOf("$network", "${network.withExcludedApps(setOf("com.example.a"))}")) {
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
