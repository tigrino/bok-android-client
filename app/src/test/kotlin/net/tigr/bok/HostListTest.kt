package net.tigr.bok

import net.tigr.bok.core.Host
import net.tigr.bok.core.HostList
import net.tigr.bok.core.StoredNames
import net.tigr.bok.core.storedNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Section 13.7: HostList and storedNames. The text is that of bok_names, section 15.11 of the library. */
class HostListTest {

    private val good = """{"names": ["nas.bok"], "certificate": "nas", "addrs": ["10.20.30.5"], "problem": null}"""
    private val goodHost = Host(listOf("nas.bok"), "nas", listOf("10.20.30.5"), null)

    private fun answer(vararg hosts: String, zones: String = """["bok"]""") =
        """{"node": "77aa", "zones": $zones, "hosts": [${hosts.joinToString(", ")}], "lighthouses": [], "stored": "boknames1:AA"}"""

    private fun hosts(text: String): List<Host> {
        val parsed = HostList.parse(text)
        assertTrue("${text.take(300)} gave ${"$parsed".take(300)}", parsed is HostList.Hosts)
        return (parsed as HostList.Hosts).hosts
    }

    /** A host with the field [name] set to this JSON. */
    private fun host(names: String = "[]", certificate: String = "\"nas\"", addrs: String = """["10.20.30.5"]""", problem: String = "null") =
        hosts(answer("""{"names": $names, "certificate": $certificate, "addrs": $addrs, "problem": $problem}""")).single()

    @Test
    fun exampleOfTheLibrary() {
        val text = """
            {
              "node": "77aa",
              "zones": ["bok"],
              "hosts": [
                {"names": ["printer.bok"], "certificate": null, "fingerprint": null, "addrs": ["192.0.2.10"], "expires": null, "problem": null, "connected": null},
                {"names": ["nas.bok"], "certificate": "nas.bok", "fingerprint": "1cd9", "addrs": ["10.20.30.5"], "expires": "2027-12-01T00:00:00Z", "problem": null, "connected": true},
                {"names": [], "certificate": "desk.lab", "fingerprint": "5f0e", "addrs": ["10.20.30.8"], "expires": "2027-12-01T00:00:00Z", "problem": "dots", "connected": false}
              ],
              "lighthouses": [{"addr": "10.20.30.1", "state": "current", "certificates": 2}],
              "stored": "boknames1:AA"
            }
        """.trimIndent()
        val expected = HostList.Hosts(
            "bok",
            listOf(
                Host(listOf("printer.bok"), null, listOf("192.0.2.10"), null),
                Host(listOf("nas.bok"), "nas.bok", listOf("10.20.30.5"), null),
                Host(emptyList(), "desk.lab", listOf("10.20.30.8"), "dots"),
            ),
        )
        assertEquals(expected, HostList.parse(text))
        assertEquals(StoredNames("77aa", "boknames1:AA"), storedNames(text))
    }

    @Test
    fun noHosts() = assertEquals(HostList.Hosts("bok", emptyList()), HostList.parse(answer()))

    /** The zone is only for texts, so the hosts are shown without it. */
    @Test
    fun aMissingZoneHidesNoHost() {
        for (zones in listOf("null", "[]")) {
            assertEquals(zones, HostList.Hosts(null, listOf(goodHost)), HostList.parse(answer(good, zones = zones)))
        }
        assertEquals(HostList.Hosts(null, listOf(goodHost)), HostList.parse("""{"node": "77aa", "hosts": [$good]}"""))
    }

    @Test
    fun problemsAreKept() {
        for (problem in listOf("expired", "address", "replaced", "characters", "reserved", "dots", "ambiguous", "future")) {
            assertEquals(problem, host(problem = "\"$problem\"").problem)
        }
        assertNull(host().problem)
        assertNull("a missing one", hosts(answer("""{"names": [], "certificate": "nas", "addrs": []}""")).single().problem)
    }

    /** A certificate outside of the networks of the phone has no address in the list, but a problem that the page explains. */
    @Test
    fun aDeviceWithoutAnAddressIsKept() =
        assertEquals(Host(emptyList(), "nas", emptyList(), "address"), host(addrs = "[]", problem = "\"address\""))

    @Test
    fun errors() {
        for (code in listOf("config", "keys", "ca", "cert", "key", "cert_expired", "cert_not_yet_valid", "internal")) {
            assertEquals(HostList.Failed(code), HostList.parse("""{"code": "$code", "error": "text of the error"}"""))
        }
        assertTrue(HostList.parse("""{"code": "no_names", "error": "no node with names"}""") is HostList.Failed)
        assertTrue(HostList.parse("""{"error": "text of the error"}""") is HostList.Failed)
        assertTrue("an error wins", HostList.parse(answer(good).dropLast(1) + """, "code": "ca", "error": "x"}""") is HostList.Failed)
    }

    @Test
    fun brokenTextFails() {
        val texts = listOf(
            "", " ", "\u0000", "null", "true", "42", "\"text\"", "[]", "[{}]", "{", "}", "not JSON", answer(good).dropLast(1), answer(good).drop(1),
        )
        for (text in texts) assertTrue("<$text>", HostList.parse(text) is HostList.Failed)
    }

    @Test
    fun deepNestingNeverThrows() {
        for (open in listOf("[", "{\"a\":", "{\"hosts\":[", "{\"hosts\":[{\"names\":[")) {
            assertTrue(open, HostList.parse(open.repeat(100_000)) is HostList.Failed)
            assertNull(open, storedNames(open.repeat(100_000)))
        }
        val deep = "[".repeat(100_000) + "]".repeat(100_000)
        HostList.parse(answer("""{"names": $deep}""", good))
        HostList.parse(answer(good, zones = deep))
        storedNames("""{"node": "77aa", "stored": "boknames1:AA", "x": $deep}""")
    }

    @Test
    fun wrongTypesOfTheWholeNeverThrow() {
        for (hosts in listOf("null", "5", "\"nas\"", "{}", "true")) {
            val parsed = HostList.parse("""{"node": "77aa", "zones": ["bok"], "hosts": $hosts}""")
            assertTrue("$hosts gave $parsed", parsed is HostList.Failed || parsed == HostList.Hosts("bok", emptyList()))
        }
        for (zones in listOf("5", "\"bok\"", "{}", "[5]", "[null]", "[[]]")) HostList.parse(answer(good, zones = zones))
    }

    /** "One odd certificate must not hide all others." */
    @Test
    fun oddEntriesDoNotHideOthers() {
        val odd = listOf(
            "null", "5", "\"nas\"", "[]", "[$good]", "true",
            """{"names": "nas.bok", "certificate": 5, "addrs": "10.20.30.5"}""",
            """{"names": {}, "certificate": {}, "addrs": {}, "problem": {}}""",
            """{"names": [5, null, []], "certificate": [], "addrs": [5, null, []], "problem": 5}""",
            """{"names": null, "certificate": null, "addrs": null, "problem": null}""",
        )
        for (entry in odd) {
            val found = hosts(answer(good, entry, good.replace("nas", "tv")))
            assertEquals(entry, goodHost, found.first())
            assertEquals(entry, "tv", found.last().certificate)
        }
        assertEquals(2, hosts(answer(*(listOf(good) + odd.take(6) + good).toTypedArray())).size)
    }

    @Test
    fun entriesWithoutCertificateAndNameAreLeftOut() {
        val without = listOf(
            "{}",
            """{"names": [], "certificate": null, "addrs": ["10.20.30.9"]}""",
            """{"addrs": ["10.20.30.9"], "problem": "dots"}""",
            // The only name is none.
            """{"names": ["na s.bok"], "certificate": null, "addrs": ["10.20.30.9"]}""",
        )
        for (entry in without) assertEquals(entry, listOf(goodHost), hosts(answer(entry, good)))
    }

    @Test
    fun namesThatAreNoDnsNamesAreLeftOut() {
        val wrong = listOf(
            "", " ", ".", "NAS.bok", "n_s.bok", "-nas.bok", "nas-.bok", "nas..bok", "nas.bok.", ".nas.bok", "na s.bok", "nas.bok/x", "nas.bok:80",
            "nas.bok@example.com", "nas.bok#", "b\u00fcro.bok", "nas.bok\\n", "nas.bok\\u0000", "nas\\u202e.bok", "javascript:x",
            "a.".repeat(126) + "bok",
        )
        for (name in wrong) assertEquals(name, Host(emptyList(), "nas", listOf("10.20.30.5"), null), host(names = "[\"$name\"]"))
        assertEquals(listOf("nas.bok"), host(names = """["n_s.bok", "nas.bok"]""").names)
        val longest = "a.".repeat(125) + "bok"
        assertEquals(253, longest.length)
        assertEquals(listOf(longest), host(names = "[\"$longest\"]").names)
        assertEquals(listOf("a".repeat(63) + ".bok"), host(names = "[\"${"a".repeat(63)}.bok\"]").names)
    }

    /** Section 15.2 of the library: labels of 1 to 63 characters. */
    @Test
    fun aLabelHasAtMost63Characters() =
        assertEquals(emptyList<String>(), host(names = "[\"${"a".repeat(64)}.bok\"]").names)

    @Test
    fun whatIsNoAddressIsLeftOut() {
        for (wrong in listOf("\"\"", "\"nas.bok\"", "\"10.20.30\"", "\"10.20.30.5/24\"", "\"10.20.30.5:80\"", "\"010.20.30.5\"", "\"10.20.30.5 \"", "\"fe80::1%wlan0\"", "\"[2001:db8::5]\"")) {
            assertEquals(wrong, listOf("10.20.30.5"), host(addrs = "[$wrong, \"10.20.30.5\"]").addresses)
            assertEquals(wrong, emptyList<String>(), host(addrs = "[$wrong]").addresses)
        }
    }

    /** The rules of section 3.1: addresses are treated like DNS servers, which become canonical. Devices are compared by address. */
    @Test
    fun addressesBecomeCanonical() {
        assertEquals(listOf("2001:db8::5", "10.20.30.5"), host(addrs = """["2001:DB8:0:0::5", "10.20.30.5"]""").addresses)
    }

    /** The name in a certificate can be anything. It is cleaned like all texts of the library, section 3.1. */
    @Test
    fun hostileNamesOfCertificatesAreCleaned() {
        for (code in listOf("0000", "0007", "0009", "000a", "000d", "001b", "007f", "0085", "00ad", "200b", "202e", "2028", "2066", "feff")) {
            assertEquals("U+$code", "a b", host(certificate = "\"a\\u${code}b\"").certificate)
        }
        val long = host(certificate = "\"${"x".repeat(500)}${"y".repeat(5000)}\"").certificate!!
        assertTrue(long, long.startsWith("x".repeat(500)) && 'y' !in long && long.length <= 510)
        assertEquals("<b>%s \$x</b>", host(certificate = "\"<b>%s \$x</b>\"").certificate)
        assertEquals("null", host(certificate = "\"null\"").certificate)
    }

    @Test
    fun atMost16AddressesOfADevice() {
        fun addresses(count: Int) = (1..count).map { "10.20.30.$it" }
        fun json(count: Int) = addresses(count).joinToString("\", \"", "[\"", "\"]")
        assertEquals(addresses(16), host(addrs = json(16)).addresses)
        assertEquals(addresses(16), host(addrs = json(17)).addresses)
        assertEquals(addresses(16), host(addrs = json(200)).addresses)
    }

    /** Long lists are cut and never refused. 5000 devices are longer than the 256 Ki characters of a check. */
    @Test
    fun atMost2000Devices() {
        fun list(count: Int) = answer(*Array(count) {
            """{"names": ["h$it.bok"], "certificate": "h$it", "fingerprint": "${"0f".repeat(32)}", "addrs": ["10.20.30.5"], "problem": null}"""
        })
        for (count in listOf(1999, 2000, 2001, 5000)) {
            assertEquals("$count", (0 until minOf(count, 2000)).map { "h$it" }, hosts(list(count)).map { it.certificate })
        }
    }

    // --- storedNames

    /** The service does not store it, section 13.4, but the parser returns it. */
    @Test
    fun theTextWithoutAList() {
        assertEquals("boknames1:AA", StoredNames.NONE)
        assertEquals(StoredNames("77aa", StoredNames.NONE), storedNames("""{"node": "77aa", "stored": "boknames1:AA"}"""))
    }

    @Test
    fun storedNamesNeedBothFields() {
        assertEquals(StoredNames("77aa", "boknames1:AA"), storedNames("""{"node": "77aa", "stored": "boknames1:AA"}"""))
        val texts = listOf(
            """{"node": "77aa"}""", """{"stored": "boknames1:AA"}""", "{}",
            """{"node": null, "stored": "boknames1:AA"}""", """{"node": "77aa", "stored": null}""",
            """{"node": 5, "stored": "boknames1:AA"}""", """{"node": "77aa", "stored": 5}""",
            """{"node": ["77aa"], "stored": "boknames1:AA"}""", """{"node": "77aa", "stored": {}}""",
            """{"code": "no_names", "error": "no node with names"}""",
            "", " ", "null", "[]", "42", "{", "not JSON", """{"node": "77aa", "stored": "boknames1:AA"""",
        )
        for (text in texts) assertNull("<$text>", storedNames(text))
    }

    /** Whatever the hosts look like, the text for the next start does not depend on them. */
    @Test
    fun storedNamesReadOnlyTheirFields() {
        val expected = StoredNames("77aa", "boknames1:AA")
        for (hosts in listOf("null", "5", "[5]", "{}")) {
            assertEquals(hosts, expected, storedNames("""{"node": "77aa", "hosts": $hosts, "zones": 5, "stored": "boknames1:AA"}"""))
        }
    }

    /** The largest text of the library, section 15.4. */
    @Test
    fun aLongStoredTextIsKept() {
        val text = "boknames1:" + "Az0-_".repeat(69906).take(349526)
        assertEquals(349536, text.length)
        assertEquals(text, storedNames("""{"node": "77aa", "stored": "$text"}""")!!.text)
    }

    /** Section 14.3: an answer with more than 4 Mi characters is not read. */
    @Test
    fun anAnswerOverTheLimitIsNotRead() {
        val limit = 4 * 1024 * 1024
        val text = """{"node": "77aa", "stored": "boknames1:AA"}"""
        fun padded(length: Int) = "{" + " ".repeat(length - text.length) + text.drop(1)
        assertEquals(StoredNames("77aa", "boknames1:AA"), storedNames(padded(limit)))
        assertNull(storedNames(padded(limit + 1)))
    }
}
