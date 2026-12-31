package net.tigr.bok

import net.tigr.bok.core.BokCore
import net.tigr.bok.core.CheckResult
import net.tigr.bok.core.Part
import net.tigr.bok.core.UpdateEvent
import net.tigr.bok.core.updateError
import net.tigr.bok.core.updateOf
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Section 15.1: UpdateEvent, updateOf, updateError and the field "updates" of CheckResult. */
class UpdateEventTest {

    private val time = "2027-01-05T00:00:00Z"

    private fun event(change: JSONObject.() -> Unit = {}): String = JSONObject()
        .put("event", "update").put("created", time).put("changed", JSONArray(listOf("lighthouses", "ca")))
        .put("config", "bok: {}\n").put("keys", "bok1:AAAA\n")
        .put("pki", JSONObject().put("ca", "CA\n").put("cert", "CERT\n").put("key", "KEY\n"))
        .apply(change).toString()

    private fun update(text: String): UpdateEvent.Update {
        val parsed = UpdateEvent.parse(text)
        return parsed as? UpdateEvent.Update ?: throw AssertionError("${text.take(300)} gave $parsed")
    }

    private fun unknown(vararg texts: String) = texts.forEach { text ->
        assertEquals(text.take(300), UpdateEvent.Unknown, UpdateEvent.parse(text))
    }

    // --- UpdateEvent.parse

    @Test
    fun anUpdateHasEveryField() {
        val parsed = update(event())
        assertEquals(time, parsed.created)
        assertEquals(setOf(Part.LIGHTHOUSES, Part.CA), parsed.changed)
        assertEquals("bok: {}\n", parsed.config)
        assertEquals("bok1:AAAA\n", parsed.keys)
        val pki = JSONObject(parsed.pki)
        assertEquals(listOf("CA\n", "CERT\n", "KEY\n"), listOf("ca", "cert", "key").map { pki.getString(it) })
    }

    @Test
    fun reached() {
        assertEquals(UpdateEvent.Reached, UpdateEvent.parse("""{"event": "reached"}"""))
        // Section 3.1: unknown fields are ignored.
        assertEquals(UpdateEvent.Reached, UpdateEvent.parse("""{"event": "reached", "later": {"x": [1]}, "y": null}"""))
    }

    @Test
    fun unknownFieldsOfAnUpdateAreIgnored() {
        assertEquals(time, update(event { put("later", JSONObject().put("x", 1)).put("y", JSONObject.NULL) }).created)
    }

    /** Later versions can have further events. */
    @Test
    fun otherEventsAreUnknown() {
        val names = listOf("", " ", "later", "REACHED", "Reached", "reached ", "Update", "null", 1, true, JSONObject(), JSONArray())
        for (name in names) {
            unknown(event { put("event", name) }, JSONObject().put("event", name).toString())
        }
        unknown(event { put("event", JSONObject.NULL) }, event { remove("event") }, """{"event": ["reached"]}""")
    }

    @Test
    fun missingFieldsAndWrongTypesAreUnknown() {
        val wrong = listOf(null, JSONObject.NULL, 5, 1.5, true, JSONArray(), JSONArray(listOf("text")))
        for (name in listOf("created", "config", "keys")) {
            for (value in wrong) unknown(event { put(name, value) })
            unknown(event { put(name, JSONObject()) })
        }
        for (value in wrong) unknown(event { put("pki", value) })
        // The object as a text is another type.
        for (text in listOf("", "{}", """{"ca": "CA", "cert": "CERT", "key": "KEY"}""")) unknown(event { put("pki", text) })
        unknown("""{"event": "update"}""")
    }

    /** A time as in a reply, section 9.1. */
    @Test
    fun createdMustBeATime() {
        for (good in listOf("2026-12-30T00:00:00Z", "1970-01-01T00:00:00Z", "2028-02-29T23:59:59Z")) {
            assertEquals(good, update(event { put("created", good) }).created)
        }
        val wrong = listOf(
            "", " ", "null", "today", "2026-12-30", "2026-12-30T00:00:00", "2026-12-30 00:00:00Z", "30.12.2026", "1798588800",
            "2026-13-30T00:00:00Z", "2027-02-29T00:00:00Z", "2026-12-30T25:00:00Z", "2026-12-30T00:00:00Z x", "9".repeat(200_000),
        )
        for (bad in wrong) unknown(event { put("created", bad) })
    }

    @Test
    fun changedKeepsOnlyWhatItKnows() {
        val cases = listOf(
            """[]""" to emptySet<Part>(),
            """["lighthouses"]""" to setOf(Part.LIGHTHOUSES),
            """["ca"]""" to setOf(Part.CA),
            """["ca", "lighthouses"]""" to setOf(Part.LIGHTHOUSES, Part.CA),
            """["ca", "ca"]""" to setOf(Part.CA),
            """["later", "ca"]""" to setOf(Part.CA),
            """["", "CA", "Lighthouses", "ca ", "relays"]""" to emptySet<Part>(),
            """[5, null, true, {}, ["ca"], {"ca": 1}, "lighthouses"]""" to setOf(Part.LIGHTHOUSES),
        )
        for ((list, expected) in cases) assertEquals(list, expected, update(event { put("changed", JSONArray(list)) }).changed)
        assertEquals("missing", emptySet<Part>(), update(event { remove("changed") }).changed)
    }

    /** The node uses these texts, so nothing in them may be cleaned or trimmed. */
    @Test
    fun textsAreKeptExactly() {
        val awkward = " a\n\r\n\t\u0000\u200b\u202e\ufeff\u00fc\uD83D\uDD11 \"\\ </x> "
        val pki = JSONObject().put("ca", awkward).put("cert", awkward).put("key", awkward)
        val parsed = update(event { put("config", awkward).put("keys", awkward).put("pki", pki) })
        assertEquals(awkward, parsed.config)
        assertEquals(awkward, parsed.keys)
        for (name in listOf("ca", "cert", "key")) assertEquals(awkward, JSONObject(parsed.pki).getString(name))
    }

    @Test
    fun aLongConfigurationIsKept() {
        val config = "# line\n".repeat(20_000)
        assertEquals(config, update(event { put("config", config) }).config)
    }

    @Test
    fun brokenTextsAreUnknown() = unknown(
        "", " ", "\u0000", "null", "true", "42", "\"reached\"", "reached", "[]", "{}", "{", "not JSON", "[{\"event\": \"reached\"}]",
        event().dropLast(1), event().drop(1), "[".repeat(100_000), "{\"event\":".repeat(100_000), "x".repeat(3_000_000),
        "\"".repeat(1_000_000), "{\"event\": \"${"reached".repeat(400_000)}\"}",
    )

    /** Section 3.1: the parsers never throw. What these give is not part of the design. */
    @Test
    fun hostileValuesNeverThrow() {
        val deep = "[".repeat(100_000) + "]".repeat(100_000)
        val objects = "{\"a\":".repeat(100_000) + "1" + "}".repeat(100_000)
        for (value in listOf(deep, objects, "1" + "0".repeat(100_000), "1e999999999", "-0", "\"${"x".repeat(1_000_000)}\"")) {
            UpdateEvent.parse("""{"event": "reached", "later": $value}""")
            UpdateEvent.parse("""{"event": $value}""")
            for (name in listOf("created", "changed", "config", "keys", "pki")) {
                UpdateEvent.parse(event { put(name, "MARK") }.replace("\"MARK\"", value))
            }
        }
        // Empty texts and an odd content of pki.
        for (name in listOf("config", "keys", "changed")) UpdateEvent.parse(event { put(name, "") })
        for (name in listOf("ca", "cert", "key")) {
            for (value in listOf(null, JSONObject.NULL, "", 5, JSONArray(), JSONObject())) {
                UpdateEvent.parse(event { getJSONObject("pki").put(name, value) })
            }
        }
        for (value in listOf(JSONObject.NULL, 5, true, JSONObject())) UpdateEvent.parse(event { put("changed", value) })
    }

    @Test
    fun toStringContainsOnlyTheTime() {
        val secret = JSONObject().put("ca", "secret-ca").put("cert", "secret-cert").put("key", "secret-key")
        val text = "${update(event { put("config", "secret-config").put("keys", "secret-keys").put("pki", secret) })}"
        assertTrue(text, time in text)
        for (other in listOf("secret", "lighthouses", "\"ca\"")) assertFalse(text, text.contains(other, ignoreCase = true))
    }

    /** Nothing of the text is ever quoted. */
    @Test
    fun unknownDoesNotQuoteTheText() {
        for (text in listOf("secret", """{"event": "secret"}""", event { put("created", "secret") })) {
            assertFalse("secret" in "${UpdateEvent.parse(text)}")
        }
    }

    // --- the version of the library

    private fun version(update: String?): String {
        val more = update?.let { ", \"update\": $it" }.orEmpty()
        return """{"bok": "0.3.0", "nebula": "1.12.0", "interface": 1, "enroll": 1, "invite": 1, "names": 1$more}"""
    }

    private fun updateError(version: String): String? = object : BokCore {
        private fun unused(): Nothing = throw AssertionError("only the version is needed")
        override fun version() = version
        override fun check(config: String, keys: String, pki: String?) = unused()
        override fun startNames(config: String, keys: String, pki: String?, names: String?, tunFd: Int, logFd: Int, namesFd: Int) = unused()
        override fun names(config: String?, pki: String?, names: String?) = unused()
        override fun await() = unused()
        override fun stop() = unused()
        override fun rebind() = unused()
        override fun status() = unused()
        override fun enrollRequest(name: String) = unused()
        override fun enrollOpen(state: String, reply: String, knownCa: String?) = unused()
        override fun inviteOpen(invitation: String, scanned: Boolean, password: String?, knownCa: String?) = unused()
        override fun updateBegin(used: String?, seen: String?, ask: Boolean, problem: String?, problemWith: String?) = unused()
        override fun updateWait() = unused()
    }.updateError()

    @Test
    fun updateOfReadsTheNumber() {
        assertEquals(1, updateOf(version("1")))
        assertEquals(2, updateOf(version("2")))
        assertNull("a library without updates", updateOf(version(null)))
        for (wrong in listOf("null", "[]", "{}", "\"one\"", "true")) assertNull(wrong, updateOf(version(wrong)))
        for (text in listOf("", " ", "null", "[]", "{}", "{", "not JSON")) assertNull("<$text>", updateOf(text))
    }

    /** Refused like a library without names, whose message names the wrong version (section 3). */
    @Test
    fun updatesNeedVersion1() {
        assertNull(updateError(version("1")))
        for (wrong in listOf(null, "0", "2", "-1", "null", "[]", "\"one\"")) {
            assertFalse("update: $wrong", updateError(version(wrong)).isNullOrBlank())
        }
        for (text in listOf("", "{}", "not JSON")) assertFalse("<$text>", updateError(text).isNullOrBlank())
        val error = updateError(version("73")).orEmpty()
        assertTrue(error, "73" in error)
    }

    // --- CheckResult.Valid.updates

    private fun checked(updates: String?): CheckResult = CheckResult.parse(
        """{"certificate": {"name": "phone", "not_after": "2027-12-01T00:00:00Z"}, "networks": ["10.20.30.7/24"],
            "mtu": 1300${updates?.let { ", \"updates\": $it" }.orEmpty()}}""",
    )

    @Test
    fun updatesOfACheckNeverLeadToInvalid() {
        val cases = listOf("true" to true, "false" to false) +
            listOf(null, "null", "0", "1", "\"true\"", "\"false\"", "\"\"", "[]", "[true]", "{}", "1.5").map { it to null }
        for ((value, expected) in cases) {
            val parsed = checked(value)
            assertTrue("$value gave $parsed", parsed is CheckResult.Valid)
            assertEquals("updates: $value", expected, (parsed as CheckResult.Valid).updates)
            // Nothing else depends on it.
            assertEquals(checked(null), parsed.copy(updates = null))
        }
    }
}
