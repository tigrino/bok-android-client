package net.tigr.bok

import net.tigr.bok.core.CheckResult
import net.tigr.bok.core.FixedName
import net.tigr.bok.core.Names
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Section 3.1: the fields "names" and "certificate.fingerprint" of CheckResult. */
class CheckNamesTest {

    private val fingerprint = "0123456789abcdef".repeat(4)

    private fun result(names: String? = null, fingerprint: String? = null, dns: String = "null"): String {
        val more = fingerprint?.let { ", \"fingerprint\": $it" }.orEmpty()
        return """{"certificate": {"name": "phone", "not_after": "2027-12-01T00:00:00Z"$more}, "networks": ["10.20.30.7/24"],
            "mtu": 1300, "dns": $dns${names?.let { ", \"names\": $it" }.orEmpty()}}"""
    }

    /** The field "names" made of JSON fragments. A fragment that is null is left out. */
    private fun names(
        zones: String? = """["bok"]""",
        servers: String? = """["10.20.30.1"]""",
        search: String? = """["bok"]""",
        hosts: String? = """[{"names": ["printer.bok"], "addrs": ["192.0.2.10"]}]""",
    ): String = listOfNotNull(
        zones?.let { "\"zones\": $it" },
        servers?.let { "\"servers\": $it" },
        search?.let { "\"search_domains\": $it" },
        hosts?.let { "\"hosts\": $it" },
    ).joinToString(", ", "{", "}")

    private fun host(name: String, addresses: String = """["192.0.2.10"]""") = """[{"names": ["$name"], "addrs": $addresses}]"""

    private fun list(count: Int, entry: (Int) -> String) = (1..count).joinToString(", ", "[", "]", transform = entry)

    private fun valid(text: String): CheckResult.Valid {
        val parsed = CheckResult.parse(text)
        assertTrue("${text.take(500)} gave $parsed", parsed is CheckResult.Valid)
        return parsed as CheckResult.Valid
    }

    private fun parsed(names: String): Names = valid(result(names)).names ?: throw AssertionError("no names: $names")

    private fun internal(vararg names: String) = names.forEach { text ->
        val parsed = CheckResult.parse(result(text))
        assertTrue("${text.take(300)} gave $parsed", parsed is CheckResult.Invalid && parsed.code == "internal")
    }

    @Test
    fun exampleOfTheDesign() {
        val text = """{"zones": ["bok"], "servers": ["10.20.30.1"], "search_domains": ["bok"], "hosts": [{"names": ["printer.bok"],
            "addrs": ["192.0.2.10"]}]}"""
        assertEquals(
            Names("bok", listOf("10.20.30.1"), listOf("bok"), listOf(FixedName("printer.bok", listOf("192.0.2.10")))),
            parsed(text),
        )
    }

    @Test
    fun severalValuesKeepTheirOrder() {
        val names = parsed(
            names(
                zones = """["lan.example.com"]""",
                servers = """["2001:db8::53", "10.20.30.1"]""",
                search = """["lan.example.com", "example.net"]""",
                hosts = """[{"names": ["b.lan.example.com"], "addrs": ["2001:db8::10", "192.0.2.10"]},
                    {"names": ["a.lan.example.com"], "addrs": ["10.20.30.91"]}]""",
            ),
        )
        val hosts = listOf(
            FixedName("b.lan.example.com", listOf("2001:db8::10", "192.0.2.10")),
            FixedName("a.lan.example.com", listOf("10.20.30.91")),
        )
        assertEquals(
            Names("lan.example.com", listOf("2001:db8::53", "10.20.30.1"), listOf("lan.example.com", "example.net"), hosts),
            names,
        )
    }

    @Test
    fun namesCanBeMissingOrNull() {
        assertNull(valid(result()).names)
        assertNull(valid(result("null")).names)
    }

    @Test
    fun fingerprintCanBeMissing() {
        assertNull(valid(result()).fingerprint)
        assertNull(valid(result(fingerprint = "null")).fingerprint)
        assertEquals(fingerprint, valid(result(fingerprint = "\"$fingerprint\"")).fingerprint)
        assertEquals("with names", fingerprint, valid(result(names(), "\"$fingerprint\"")).fingerprint)
    }

    @Test
    fun wrongTypesOfTheFingerprint() {
        for (wrong in listOf("5", "true", "[]", "{}", "[\"$fingerprint\"]")) {
            val parsed = CheckResult.parse(result(fingerprint = wrong))
            assertTrue("$wrong gave $parsed", parsed is CheckResult.Invalid && parsed.code == "internal")
        }
    }

    @Test
    fun onlyZoneIsRequired() {
        val zoneOnly = Names("bok", emptyList(), emptyList(), emptyList())
        assertEquals(zoneOnly, parsed(names(servers = null, search = null, hosts = null)))
        assertEquals(zoneOnly, parsed(names(servers = "[]", search = "[]", hosts = "[]")))
        // Section 3.1, first list: what is not required "can be missing or null".
        assertEquals(zoneOnly, parsed(names(servers = "null", search = "null", hosts = "null")))
        assertEquals(emptyList<String>(), parsed(names(servers = null)).servers)
        assertEquals(emptyList<String>(), parsed(names(search = null)).searchDomains)
        assertEquals(emptyList<FixedName>(), parsed(names(hosts = null)).hosts)
    }

    @Test
    fun thereIsExactlyOneZone() = internal(
        "{}",
        names(zones = null),
        names(zones = "null"),
        names(zones = "[]"),
        names(zones = """["bok", "example.com"]"""),
        names(zones = """["bok", "bok"]"""),
        names(zones = """["bok", null]"""),
    )

    @Test
    fun aFixedNameHasExactlyOneName() = internal(
        names(hosts = """[{"addrs": ["192.0.2.10"]}]"""),
        names(hosts = """[{"names": null, "addrs": ["192.0.2.10"]}]"""),
        names(hosts = """[{"names": [], "addrs": ["192.0.2.10"]}]"""),
        names(hosts = """[{"names": ["a.bok", "b.bok"], "addrs": ["192.0.2.10"]}]"""),
    )

    @Test
    fun theAddressesOfAFixedNameAreRequired() = internal(
        names(hosts = """[{"names": ["printer.bok"]}]"""),
        names(hosts = """[{"names": ["printer.bok"], "addrs": null}]"""),
        // One wrong entry is enough.
        names(hosts = """[{"names": ["a.bok"], "addrs": ["192.0.2.10"]}, {"names": ["b.bok"]}]"""),
    )

    @Test
    fun wrongTypes() = internal(
        "5", "true", "\"bok\"", "[]", """["bok"]""",
        names(zones = "\"bok\""), names(zones = "{}"), names(zones = "[5]"), names(zones = "[null]"), names(zones = """[["bok"]]"""),
        names(servers = "\"10.20.30.1\""), names(servers = "{}"), names(servers = "[10]"), names(servers = "[null]"),
        names(search = "\"bok\""), names(search = "{}"), names(search = "[1]"), names(search = "[null]"),
        names(hosts = "\"printer.bok\""), names(hosts = "{}"), names(hosts = "[null]"), names(hosts = "[[]]"),
        names(hosts = """["printer.bok"]"""), names(hosts = "[{}]"),
        names(hosts = """[{"names": "printer.bok", "addrs": ["192.0.2.10"]}]"""),
        names(hosts = """[{"names": [5], "addrs": ["192.0.2.10"]}]"""),
        names(hosts = """[{"names": [null], "addrs": ["192.0.2.10"]}]"""),
        names(hosts = """[{"names": ["printer.bok"], "addrs": "192.0.2.10"}]"""),
        names(hosts = """[{"names": ["printer.bok"], "addrs": [5]}]"""),
        names(hosts = """[{"names": ["printer.bok"], "addrs": [null]}]"""),
        names(hosts = """[{"names": ["printer.bok"], "addrs": {}}]"""),
    )

    @Test
    fun unknownFieldsAreIgnored() {
        val text = """{"zones": ["bok"], "future": [5], "hosts": [{"names": ["printer.bok"], "addrs": ["192.0.2.10"], "ttl": {}}]}"""
        assertEquals(Names("bok", emptyList(), emptyList(), listOf(FixedName("printer.bok", listOf("192.0.2.10")))), parsed(text))
    }

    private val invalidNames = listOf(
        "", " ", ".", "..", "BOK", "Bok", "b\u00fcro", "xn--b\u00fcro", "my_zone", "-bok", "bok-", "-", "bok.", ".bok", "a..bok", "a.-b.bok",
        "a.b-.bok", "a b", " bok", "bok ", "bok\\n", "bok\\u0000", "bok/", "*.bok", "a:b", "bok\\u200b", "\u0431\u043e\u043a", "10.20.30.0/24",
    )

    @Test
    fun invalidZones() = invalidNames.forEach { internal(names(zones = "[\"$it\"]", hosts = null)) }

    @Test
    fun invalidFixedNames() {
        for (name in invalidNames) {
            internal(names(hosts = host(name)))
            if (!name.endsWith("bok")) internal(names(hosts = host("$name.bok")))
        }
    }

    /** Section 15.2 of the library: labels of 1 to 63 characters. */
    @Test
    fun aLabelHasAtMost63Characters() {
        val label = "a".repeat(64)
        for (name in listOf(label, "$label.bok", "nas.$label")) {
            internal(names(zones = "[\"$name\"]", hosts = null), names(hosts = host(name)))
        }
    }

    @Test
    fun unusualButValidNames() {
        for (zone in listOf("a", "x1", "1x.bok", "a-b", "a--b.example", "xn--bro-hoa", "home.arpa", "lan.home.arpa", "a".repeat(63))) {
            assertEquals(zone, parsed(names(zones = "[\"$zone\"]", hosts = null)).zone)
        }
        for (name in listOf("a.bok", "1.bok", "a.b.c.bok", "a-1.bok", "bok", "${"a".repeat(63)}.bok")) {
            assertEquals(name, parsed(names(hosts = host(name))).hosts.single().name)
        }
    }

    @Test
    fun aNameHasAtMost253Characters() {
        // Three labels of 63 characters and their dots are 192 characters.
        val front = "${"a".repeat(63)}.".repeat(3)
        val longest = front + "b".repeat(57) + ".bok"
        assertEquals(253, longest.length)
        assertEquals(longest, parsed(names(hosts = host(longest))).hosts.single().name)
        val tooLong = front + "b".repeat(58) + ".bok"
        assertEquals(254, tooLong.length)
        internal(names(hosts = host(tooLong)), names(zones = "[\"$tooLong\"]", hosts = null))
    }

    @Test
    fun atMost16EntriesInAList() {
        fun addresses(count: Int) = list(count) { "\"10.20.30.$it\"" }
        fun domains(count: Int) = list(count) { "\"d$it.example.com\"" }
        assertEquals(16, parsed(names(servers = addresses(16))).servers.size)
        // The zone and 16 of dns.
        assertEquals(17, parsed(names(search = domains(17))).searchDomains.size)
        assertEquals(16, parsed(names(hosts = host("printer.bok", addresses(16)))).hosts.single().addresses.size)
        internal(
            names(servers = addresses(17)),
            names(search = domains(18)),
            names(hosts = host("printer.bok", addresses(17))),
        )
    }

    @Test
    fun atMost256Hosts() {
        fun hosts(count: Int) = list(count) { """{"names": ["h$it.bok"], "addrs": ["192.0.2.10"]}""" }
        assertEquals((1..256).map { "h$it.bok" }, parsed(names(hosts = hosts(256))).hosts.map { it.name })
        internal(names(hosts = hosts(257)))
    }

    @Test
    fun addressesBecomeCanonical() {
        val other = """["2001:DB8:0:0::1", "10.20.30.1"]"""
        val names = parsed(names(servers = other, hosts = host("printer.bok", other)))
        assertEquals(listOf("2001:db8::1", "10.20.30.1"), names.servers)
        assertEquals(listOf("2001:db8::1", "10.20.30.1"), names.hosts.single().addresses)
    }

    @Test
    fun whatIsNoAddressIsRefused() {
        val wrong = listOf(
            "", " ", "printer.bok", "10.20.30", "10.20.30.256", "010.20.30.1", "10.20.30.1/24", "10.20.30.1:53", " 10.20.30.1",
            "10.20.30.1 ", "2001:db8::1::2", "[2001:db8::1]", "2001:db8::1%wlan0", "2001:db8::g",
        )
        for (address in wrong) {
            internal(names(servers = "[\"$address\"]"), names(hosts = host("printer.bok", "[\"192.0.2.10\", \"$address\"]")))
        }
    }

    /** "Addresses are treated like DNS servers, and search domains like those of dns." */
    @Test
    fun theSameRulesAsForDns() {
        fun outcome(result: CheckResult, value: (CheckResult.Valid) -> List<String>) = (result as? CheckResult.Valid)?.let(value)
        for (text in listOf("10.20.30.1", "::FFFF:192.0.2.1", "2001:db8::192.0.2.1", "0.0.0.0", "::", "255.255.255.255", "1", "2001:DB8::")) {
            val dns = outcome(CheckResult.parse(result(dns = """{"servers": ["$text"]}"""))) { it.dns!!.servers }
            assertEquals(text, dns, outcome(CheckResult.parse(result(names(servers = "[\"$text\"]")))) { it.names!!.servers })
        }
        for (text in listOf("example.com", "Example.COM", "a\\nb", "a\\u202eb", "x_y", "", "x".repeat(600), "b\u00fcro.example")) {
            val dns = outcome(CheckResult.parse(result(dns = """{"search_domains": ["$text"]}"""))) { it.dns!!.searchDomains }
            assertEquals(text, dns, outcome(CheckResult.parse(result(names(search = "[\"$text\"]")))) { it.names!!.searchDomains })
        }
        assertEquals(listOf("a b"), parsed(names(search = """["a\nb"]""")).searchDomains)
    }

    @Test
    fun anErrorWinsOverNames() {
        val text = result(names()).dropLast(1) + """, "code": "ca", "error": "wrong"}"""
        assertEquals(CheckResult.Invalid("ca", "wrong"), CheckResult.parse(text))
    }
}
