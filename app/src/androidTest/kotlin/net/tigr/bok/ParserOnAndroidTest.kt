package net.tigr.bok

import androidx.test.ext.junit.runners.AndroidJUnit4
import net.tigr.bok.core.CheckResult
import net.tigr.bok.core.NodeStatus
import net.tigr.bok.core.ReplyResult
import net.tigr.bok.core.RequestResult
import net.tigr.bok.data.Network
import org.json.JSONObject
import org.junit.Assert.assertEquals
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
}
