package net.tigr.bok

import androidx.test.ext.junit.runners.AndroidJUnit4
import net.tigr.bok.core.Agreement
import net.tigr.bok.core.CheckResult
import net.tigr.bok.core.FixedName
import net.tigr.bok.core.Groups
import net.tigr.bok.core.Host
import net.tigr.bok.core.HostList
import net.tigr.bok.core.LookupsOff
import net.tigr.bok.core.Names
import net.tigr.bok.core.NodeStatus
import net.tigr.bok.core.ReplyResult
import net.tigr.bok.core.RequestResult
import net.tigr.bok.core.storedNames
import net.tigr.bok.data.Network
import net.tigr.bok.vpn.Running
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Sections 3.1 and 9.1 and the JSON of section 4 again on a device: the JSON classes of Android differ from
 * those of the unit tests. They convert numbers to texts and texts to numbers, for example.
 */
@RunWith(AndroidJUnit4::class)
class ParserOnAndroidTest {

    private fun result(
        certificate: String = """{"name": "phone", "not_after": "2027-12-01T00:00:00Z"}""",
        networks: String = """["10.20.30.7/24"]""",
        mtu: String = "1300",
        more: String = "",
    ) = """{"certificate": $certificate, "networks": $networks, "mtu": $mtu$more}"""

    private fun internal(vararg texts: String) = texts.forEach { text ->
        val parsed = CheckResult.parse(text)
        assertTrue("${text.take(200)} gave $parsed", parsed is CheckResult.Invalid && parsed.code == "internal")
    }

    @Test
    fun validResult() {
        assertTrue(CheckResult.parse(result()) is CheckResult.Valid)
        val parsed = CheckResult.parse(result(more = """, "unsafe_routes": null, "dns": null, "warnings": null"""))
        assertTrue("$parsed", parsed is CheckResult.Valid && parsed.dns == null)
    }

    @Test
    fun wrongTypesAreNotConverted() {
        internal(
            result(certificate = """{"name": 5, "not_after": "2027-12-01T00:00:00Z"}"""),
            result(certificate = """{"name": null, "not_after": "2027-12-01T00:00:00Z"}"""),
            result(certificate = """{"name": "phone", "not_after": null}"""),
            result(certificate = """{"name": "phone", "not_after": 5}"""),
            result(networks = "[null]"),
            result(networks = "[5]"),
            result(mtu = "\"1300\""),
            result(mtu = "1300.5"),
            result(mtu = "4294968596"),
            result(mtu = "null"),
            result(more = """, "warnings": [1]"""),
            result(more = """, "warnings": [null]"""),
            result(more = """, "dns": {"servers": [53]}"""),
            result(more = """, "dns": {"servers": "192.0.2.53"}"""),
            result(more = """, "unsafe_routes": [{"route": null}]"""),
        )
    }

    @Test
    fun garbageNeverThrows() {
        internal("", "null", "[]", "42", "{", "not JSON", "[".repeat(100_000), "{\"a\":".repeat(100_000))
        for (text in listOf("", "null", "[]", "42", "{", "{\"state\": null}", "{\"state\": 1}", "[".repeat(100_000))) {
            assertEquals(text.take(20), NodeStatus.STOPPED, NodeStatus.parse(text))
        }
    }

    @Test
    fun textsOfTheLibraryAreCleaned() {
        for (code in listOf("0000", "000a", "0085", "00ad", "200b", "2028", "202e", "feff")) {
            val parsed = CheckResult.parse("""{"code": "config", "error": "a\u${code}b"}""")
            assertEquals("U+$code", CheckResult.Invalid("config", "a b"), parsed)
        }
    }

    @Test
    fun nullIsNotTheTextNull() {
        val status = NodeStatus.parse("""{"state": "running", "bok": null, "peers": [{"name": null, "remote": null}]}""")
        assertEquals("running", status.state)
        assertEquals(null, status.peers.single().name)
        assertEquals(null, status.peers.single().remote)
        assertEquals(
            CheckResult.Invalid("internal", "wrong"),
            CheckResult.parse("""{"code": null, "error": "wrong"}"""),
        )
    }

    @Test
    fun networkKeepsAwkwardCharacters() {
        val text = "\"'\\/ \n\r\t\u0000\u0001\u2028 </x> \\n \u00fc\u4e2d \uD83D\uDD11"
        val id = "3f0c2a5e-8b1d-4c6f-9a7e-0123456789ab"
        val before = Network(
            id, text, text, text, Network.pki(text, "", text), text, true,
            listOf("0.0.0.0/0", "::/0"), listOf("192.0.2.53"), setOf("com.example.a"),
        )
        val after = Network.fromJson(id, before.toJson())
        assertEquals(before.name, after.name)
        assertEquals(before.config, after.config)
        assertEquals(before.keys, after.keys)
        assertEquals(before.pki, after.pki)
        assertEquals(before.notAfter, after.notAfter)
        assertEquals(before.routes, after.routes)
        assertEquals(before.dnsServers, after.dnsServers)
        assertEquals(before.excludedApps, after.excludedApps)
        val without = Network(id, "a", "b", "c", null, "d", false, emptyList(), emptyList())
        assertEquals(null, Network.fromJson(id, without.toJson()).pki)
    }

    private fun reply(vararg changes: Pair<String, String?>): String {
        val fields = mapOf<String, String?>(
            "network" to "\"example-net\"", "ca_check" to "\"7W2T-K3N7-R1QP-EB95\"", "known" to "false",
            "created" to "\"2026-12-30T00:00:00Z\"", "config" to "\"bok: {}\\n\"", "keys" to "\"bok1:AAAA\\n\"",
            "pki" to """{"ca": "A/B\n", "cert": "C", "key": "D"}""",
        ) + changes
        return fields.filterValues { it != null }.map { "\"${it.key}\": ${it.value}" }.joinToString(", ", "{", "}")
    }

    @Test
    fun resultsOfTheEnrolment() {
        assertEquals(
            RequestResult.Created("bokreq1:A", "B", "bokstate1:C"),
            RequestResult.parse("""{"request": "bokreq1:A", "check": "B", "state": "bokstate1:C"}"""),
        )
        val opened = ReplyResult.parse(reply()) as ReplyResult.Opened
        assertEquals("bok: {}\n", opened.config)
        assertEquals("bok1:AAAA\n", opened.keys)
        assertEquals("A/B\n", JSONObject(opened.pki).getString("ca"))
        assertEquals(false, opened.known)
        assertEquals(true, (ReplyResult.parse(reply("known" to "true")) as ReplyResult.Opened).known)
    }

    @Test
    fun resultsOfTheEnrolmentAreNotConverted() {
        fun failed(text: String) {
            val parsed = ReplyResult.parse(text)
            assertTrue("$text gave $parsed", parsed is ReplyResult.Failed && parsed.code == "internal")
        }
        for (field in listOf("network", "ca_check", "created", "config", "keys", "pki")) {
            for (value in listOf(null, "null", "5", "true", "[]")) failed(reply(field to value))
        }
        for (value in listOf(null, "null", "\"true\"", "\"false\"", "1", "0")) failed(reply("known" to value))
        failed(reply("pki" to """{"ca": 1, "cert": "C", "key": "D"}"""))
        failed(reply("pki" to """{"ca": "A", "cert": null, "key": "D"}"""))
        failed(reply("pki" to """{"ca": "A", "cert": "C"}"""))
        for (value in listOf("null", "5", "true", "\"\"")) {
            val parsed = RequestResult.parse("""{"request": "A", "check": "B", "state": $value}""")
            assertTrue("$value gave $parsed", parsed is RequestResult.Failed && parsed.code == "internal")
        }
    }

    @Test
    fun garbageInsteadOfAnEnrolmentNeverThrows() {
        for (text in listOf("", "null", "[]", "42", "{", "{}", "not JSON", "[".repeat(100_000), "{\"a\":".repeat(100_000))) {
            val request = RequestResult.parse(text)
            assertTrue("${text.take(20)} gave $request", request is RequestResult.Failed && request.code == "internal")
            val reply = ReplyResult.parse(text)
            assertTrue("${text.take(20)} gave $reply", reply is ReplyResult.Failed && reply.code == "internal")
        }
    }

    @Test
    fun originOfANetworkIsKept() {
        val id = "3f0c2a5e-8b1d-4c6f-9a7e-0123456789ab"
        fun network(created: String?, renewedBy: String?) = Network(
            id, "a", "b", "c", null, "d", false, emptyList(), emptyList(), created = created, renewedBy = renewedBy,
        )
        for ((created, renewedBy) in listOf(null to null, "x" to null, null to "y", "x" to "y")) {
            val read = Network.fromJson(id, network(created, renewedBy).toJson())
            assertEquals(created, read.created)
            assertEquals(renewedBy, read.renewedBy)
        }
    }

    // --- names, sections 3.1 and 13.7

    private fun names(names: String) = CheckResult.parse(result(more = ", \"names\": $names"))

    @Test
    fun namesOfACheck() {
        val text = """{"zones": ["bok"], "servers": ["10.20.30.1"], "search_domains": ["bok"], "hosts": [{"names": ["printer.bok"],
            "addrs": ["192.0.2.10"]}]}"""
        val expected = Names("bok", listOf("10.20.30.1"), listOf("bok"), listOf(FixedName("printer.bok", listOf("192.0.2.10"))))
        assertEquals(expected, (names(text) as CheckResult.Valid).names)
        assertNull((names("null") as CheckResult.Valid).names)
        val nulls = names("""{"zones": ["bok"], "servers": null, "search_domains": null, "hosts": null}""")
        assertEquals(Names("bok", emptyList(), emptyList(), emptyList()), (nulls as CheckResult.Valid).names)
    }

    @Test
    fun namesOfACheckAreNotConverted() {
        val wrong = listOf(
            "5", "\"bok\"", "[]", "{}", """{"zones": "bok"}""", """{"zones": [5]}""", """{"zones": [true]}""", """{"zones": [null]}""",
            """{"zones": null}""", """{"zones": ["bok"], "servers": "10.20.30.1"}""", """{"zones": ["bok"], "servers": [10]}""",
            """{"zones": ["bok"], "search_domains": [5]}""", """{"zones": ["bok"], "search_domains": [null]}""",
            """{"zones": ["bok"], "hosts": {}}""", """{"zones": ["bok"], "hosts": [{"names": [5], "addrs": ["192.0.2.10"]}]}""",
            """{"zones": ["bok"], "hosts": [{"names": ["a.bok"], "addrs": null}]}""",
            """{"zones": ["bok"], "hosts": [{"names": ["a.bok"], "addrs": [5]}]}""",
        )
        for (text in wrong) {
            val parsed = names(text)
            assertTrue("$text gave $parsed", parsed is CheckResult.Invalid && parsed.code == "internal")
        }
        for (fingerprint in listOf("5", "[]", "{}", "true")) {
            internal(result(certificate = """{"name": "phone", "not_after": "2027-12-01T00:00:00Z", "fingerprint": $fingerprint}"""))
        }
        val missing = result(certificate = """{"name": "phone", "not_after": "2027-12-01T00:00:00Z", "fingerprint": null}""")
        assertNull((CheckResult.parse(missing) as CheckResult.Valid).fingerprint)
    }

    @Test
    fun oddDevicesDoNotHideOthers() {
        val good = """{"names": ["nas.bok"], "certificate": "nas", "addrs": ["10.20.30.5"], "problem": null}"""
        val odd = listOf(
            "null", "5", "\"x\"", "[]", "{}", """{"names": null, "certificate": null, "addrs": null, "problem": null}""",
            """{"names": [5, null], "certificate": null, "addrs": [5, null], "problem": 5}""",
        )
        val parsed = HostList.parse("""{"node": "77aa", "zones": ["bok"], "hosts": [${(odd + good).joinToString(", ")}], "stored": "boknames1:AA"}""")
        val hosts = (parsed as HostList.Hosts).hosts
        assertEquals("bok", parsed.zone)
        assertEquals(Host(listOf("nas.bok"), "nas", listOf("10.20.30.5"), null), hosts.last())
        assertTrue("$hosts", hosts.none { it.certificate == null })
        assertNull((HostList.parse("""{"zones": null, "hosts": [$good]}""") as HostList.Hosts).zone)
    }

    // --- groups, section 14.1

    /** The groups in both places. Neither the result nor the entry may be lost. */
    private fun groupsOf(groups: String, cut: String): List<Groups?> {
        val fields = """"groups": $groups, "groups_cut": $cut"""
        val check = CheckResult.parse(result(certificate = """{"name": "phone", "not_after": "2027-12-01T00:00:00Z", $fields}"""))
        val list = HostList.parse("""{"zones": ["bok"], "hosts": [{"names": ["nas.bok"], "certificate": "nas", "addrs": ["10.20.30.5"], $fields}]}""")
        assertTrue("$fields gave $check", check is CheckResult.Valid)
        assertTrue("$fields gave $list", list is HostList.Hosts)
        return listOf((check as CheckResult.Valid).groups, (list as HostList.Hosts).hosts.single().groups)
    }

    @Test
    fun groupsAreNotConverted() {
        fun both(expected: Groups?, groups: String, cut: String) = assertEquals("$groups, $cut", listOf(expected, expected), groupsOf(groups, cut))
        both(Groups(listOf("a", "", "a", "null", "5"), false), """["a", "", "a", "null", "5"]""", "false")
        both(Groups(emptyList(), false), "[]", "false")
        for (wrong in listOf("null", "5", "true", "\"a\"", "\"[]\"", "{}")) both(null, wrong, "false")
        for (wrong in listOf("null", "5", "1.5", "true", "[]", "{}")) both(Groups(listOf("a", "b"), true), """["a", $wrong, "b"]""", "false")
        for (cut in listOf("null", "true", "0", "\"false\"", "\"\"", "[]")) both(Groups(listOf("a"), true), """["a"]""", cut)
    }

    /** The number 5 must not become the certificate "5". */
    @Test
    fun aCertificateThatIsNoTextHasNoGroups() {
        for (certificate in listOf("null", "5", "true", "{}")) {
            val list = HostList.parse(
                """{"zones": ["bok"], "hosts": [{"names": ["nas.bok"], "certificate": $certificate, "addrs": ["10.20.30.5"], "groups": ["a"], "groups_cut": false}]}""",
            )
            assertEquals(certificate, HostList.Hosts("bok", listOf(Host(listOf("nas.bok"), null, listOf("10.20.30.5"), null))), list)
        }
    }

    @Test
    fun groupsAreCleaned() {
        for (code in listOf("0000", "0009", "000a", "0085", "00ad", "200b", "2028", "202e", "feff")) {
            val expected = Groups(listOf("a b"), true)
            assertEquals("U+$code", listOf(expected, expected), groupsOf("""["a\u${code}b"]""", "false"))
        }
    }

    @Test
    fun brokenListsNeverThrow() {
        for (text in listOf("", "null", "[]", "42", "{", "not JSON", "[".repeat(100_000), "{\"a\":".repeat(100_000), "{\"hosts\":[".repeat(100_000))) {
            assertTrue(text.take(20), HostList.parse(text) is HostList.Failed)
            assertNull(text.take(20), storedNames(text))
            assertNull(text.take(20), Running.parse(text).id)
        }
        val deep = "[".repeat(100_000) + "]".repeat(100_000)
        HostList.parse("""{"zones": ["bok"], "hosts": [{"names": $deep}]}""")
        storedNames("""{"node": "77aa", "stored": "boknames1:AA", "x": $deep}""")
        names(deep)
    }

    @Test
    fun storedNamesAreNotConverted() {
        assertEquals("boknames1:AA", storedNames("""{"node": "77aa", "stored": "boknames1:AA"}""")!!.text)
        for (text in listOf("""{"node": 5, "stored": "x"}""", """{"node": "77aa", "stored": 5}""", """{"node": null, "stored": "x"}""", """{"node": "77aa", "stored": null}""")) {
            assertNull(text, storedNames(text))
        }
    }

    @Test
    fun theConnectionIsKept() {
        for (off in LookupsOff.entries + null) {
            for (id in listOf(null, "3f0c2a5e-8b1d-4c6f-9a7e-0123456789ab")) {
                val running = Running(id = id, off = off, zone = if (off == null) "bok" else null, excludedApps = setOf("com.example.a"), lists = 3)
                assertEquals(running, Running.parse(running.toJson()))
            }
        }
        assertEquals(Running(), Running.parse(Running().toJson()))
    }

    @Test
    fun theAgreementOfANetworkIsKept() {
        val id = "3f0c2a5e-8b1d-4c6f-9a7e-0123456789ab"
        val before = Network(id, "a", "b", "c", null, "d", false, emptyList(), emptyList())
        assertNull(Network.fromJson(id, before.toJson()).agreed)
        for (zone in listOf(null, "bok", "null")) {
            val agreement = Agreement(zone, listOf(FixedName("printer.bok", listOf("192.0.2.10"))), listOf("example.com"), listOf("example.net"))
            assertEquals(agreement, Network.fromJson(id, before.withAgreement(agreement).toJson()).agreed)
        }
    }
}
