package net.tigr.bok

import net.tigr.bok.core.LookupsOff
import net.tigr.bok.vpn.Running
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Section 13.7: what the process of the VPN says about the connection. */
class RunningTest {

    private val id = "3f0c2a5e-8b1d-4c6f-9a7e-0123456789ab"
    private val connected = Running(id = id, zone = "bok", excludedApps = setOf("com.example.a"), lists = 3)

    @Test
    fun roundTripKeepsEverything() {
        for (id in listOf(null, id)) {
            for ((off, zone) in LookupsOff.entries.map { it to null } + listOf(null to "bok", null to "lan.example.com", null to null)) {
                for (apps in listOf(emptySet(), setOf("com.example.a"), setOf("com.example.a", "com.example.b"))) {
                    for (lists in listOf(0, 1, Int.MAX_VALUE)) {
                        for (lockdown in listOf(false, true)) {
                            val running = Running(id = id, off = off, zone = zone, excludedApps = apps, lists = lists, lockdown = lockdown)
                            assertEquals(running, Running.parse(running.toJson()))
                        }
                    }
                }
            }
        }
    }

    @Test
    fun nothingRunsByDefault() {
        assertEquals(Running(id = null, off = null, zone = null, excludedApps = emptySet(), lists = 0, lockdown = false), Running())
        assertEquals(Running(), Running.parse(Running().toJson()))
    }

    /** While a network is being connected, id is null. It must not become a text. */
    @Test
    fun nullIsNotTheTextNull() {
        val connecting = Running.parse(Running(lists = 3).toJson())
        assertNull(connecting.id)
        assertNull(connecting.zone)
        val texts = Running.parse(Running(id = "null", zone = "null").toJson())
        assertEquals("null", texts.id)
        assertEquals("null", texts.zone)
    }

    @Test
    fun aTextThatCannotBeReadMeansThatNothingRuns() {
        val whole = connected.toJson()
        val texts = listOf("", " ", "null", "[]", "42", "true", "\"$id\"", "not JSON", "[".repeat(100_000), "{\"a\":".repeat(100_000)) +
            whole.indices.map { whole.take(it) } + whole.drop(1)
        for (text in texts) assertNull(text.take(100), Running.parse(text).id)
    }

    /** A field of a wrong type never throws. */
    @Test
    fun wrongTypesNeverThrow() {
        for (field in listOf("id", "lookups", "off", "zone", "excluded_apps", "lists", "lockdown")) {
            for (value in listOf(JSONObject.NULL, 5, true, "x", JSONObject(), listOf(5, null))) {
                Running.parse(JSONObject(connected.toJson()).put(field, value).toString())
            }
            Running.parse(JSONObject(connected.toJson()).apply { remove(field) }.toString())
        }
    }

    /** Since 1.4.0. A text without the field says the same as before. */
    @Test
    fun withoutTheFieldAndroidBlocksNothing() {
        for (lockdown in listOf(false, true)) {
            val text = JSONObject(connected.copy(lockdown = lockdown).toJson())
            if (lockdown) assertTrue("the text has no field lockdown: $text", text.has("lockdown"))
            text.remove("lockdown")
            assertEquals(connected, Running.parse(text.toString()))
        }
    }

    /** Otherwise the page would claim that Android blocks connections. */
    @Test
    fun aWrongTypeDoesNotMeanThatAndroidBlocks() {
        val text = connected.copy(lockdown = true).toJson()
        for (value in listOf(JSONObject.NULL, 0, 1, "", "x", JSONObject(), listOf(true))) {
            assertFalse("$value", Running.parse(JSONObject(text).put("lockdown", value).toString()).lockdown)
        }
    }

    /** What cannot be read says nothing about Android either. */
    @Test
    fun nothingRunsWithoutLockdown() {
        val whole = connected.copy(lockdown = true).toJson()
        for (text in listOf("", "null", "[]", "not JSON") + whole.indices.map { whole.take(it) }) {
            assertFalse(text, Running.parse(text).lockdown)
        }
    }

    /** Otherwise the page would offer to open a browser. */
    @Test
    fun anUnknownReasonDoesNotSwitchLookupsOn() {
        val text = Running(id = id, off = LookupsOff.PROVIDER).toJson()
        for (other in listOf("FUTURE", "", 5, JSONObject())) {
            val running = Running.parse(JSONObject(text).put("off", other).toString())
            assertTrue("$other gave $running", running.id == null || running.off != null)
        }
    }
}
