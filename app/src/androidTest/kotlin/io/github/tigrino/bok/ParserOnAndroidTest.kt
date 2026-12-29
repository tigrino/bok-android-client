package io.github.tigrino.bok

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.tigrino.bok.core.CheckResult
import io.github.tigrino.bok.core.NodeStatus
import io.github.tigrino.bok.data.Network
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Section 3.1 and the JSON of section 4 again on a device: the JSON classes of Android differ from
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
}
