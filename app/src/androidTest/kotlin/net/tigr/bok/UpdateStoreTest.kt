package net.tigr.bok

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import net.tigr.bok.core.Action
import net.tigr.bok.core.Change
import net.tigr.bok.core.Fetch
import net.tigr.bok.core.Obstacle
import net.tigr.bok.core.Part
import net.tigr.bok.core.Report
import net.tigr.bok.core.Step
import net.tigr.bok.core.UpdateEvent
import net.tigr.bok.core.Version
import net.tigr.bok.data.Listing
import net.tigr.bok.data.Loaded
import net.tigr.bok.data.Network
import net.tigr.bok.data.NetworkStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Sections 15.1 and 15.2 on a device: networks with two versions in the real Keystore, and the JSON classes of Android. */
@RunWith(AndroidJUnit4::class)
class UpdateStoreTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    @get:Rule
    val state = CleanState(context)

    private val id = "3f0c2a5e-8b1d-4c6f-9a7e-0123456789ab"
    private val oldTime = "2026-12-30T00:00:00Z"
    private val newTime = "2027-01-05T00:00:00Z"
    private val now = 1_800_000_000_000L
    private val both = setOf(Part.LIGHTHOUSES, Part.CA)
    private val changedAt = mapOf(Part.CA to 5L)

    private fun network(mark: String, created: String, fetch: Fetch = Fetch.AUTOMATIC) = Network(
        id, "home", "bok: {}\n# $mark config\n", "bok1:$mark", Network.pki("$mark ca", "$mark cert", "$mark key"),
        "2027-12-01T00:00:00Z", false, listOf("10.20.30.0/24"), emptyList(), setOf("com.example.a"), created = created,
        deviceName = "phone", addresses = listOf("10.20.30.7/24"), fetch = fetch, changedAt = changedAt,
    )

    /** OLD runs and rests, with everything that can be stored. */
    private fun resting(mark: String = "x"): Network {
        val taken = network("$mark-old", oldTime, Fetch.ASK).take(network("$mark-new", newTime), both)
        return taken.after(Step(Change(Version.OLD, 0, 0, 2, now, both), Action.SWITCH, Obstacle.UNREACHED), now)
    }

    private fun store() = NetworkStore(context)

    private fun load(): Network = (store().load(id) as Loaded.Found).network

    @Test
    fun bothVersionsAreStored() {
        val network = resting()
        store().save(network)
        val found = load()
        assertTrue(found.sameVersion(network))
        assertTrue(found.other!!.sameVersion(network.other!!))
        assertEquals(Change(Version.OLD, 0, 0, 2, now, both), found.change)
        assertEquals(Fetch.ASK, found.fetch)
        assertEquals(newTime, found.seen)
        assertEquals(Report(Obstacle.UNREACHED, newTime), found.report)
        assertEquals(changedAt, found.changedAt)
        // One file for all of it, so that a loss of power cannot separate them.
        assertEquals(1, context.noBackupFilesDir.walk().count { it.isFile && id in it.name })
        store().save(found.after(Step(null, Action.GIVE_UP), now))
        assertNull(load().other)
        assertNull(load().change)
    }

    @Test
    fun theScreensGetTheVersionInUse() {
        store().save(resting())
        val summary = store().list().networks.single()
        assertEquals(oldTime, summary.created)
        assertEquals(Fetch.ASK, summary.fetch)
        assertEquals(Report(Obstacle.UNREACHED, newTime), summary.report)
        assertEquals(changedAt, summary.changedAt)
        assertFalse("$summary", "x-old" in "$summary" || "x-new" in "$summary")
    }

    @Test
    fun noPlainTextOfEitherVersionInAnyFile() {
        val mark = "mark" + UUID.randomUUID().toString().replace("-", "")
        store().save(resting(mark))
        val files = context.dataDir.walk().filter { it.isFile }.toList()
        assertTrue(files.any { id in it.name })
        for (file in files) {
            // Each byte becomes one character.
            assertFalse(file.name, mark in file.readBytes().toString(Charsets.ISO_8859_1))
        }
    }

    @Test
    fun aDamagedFileWithTwoVersionsIsLost() {
        store().save(resting())
        val file = context.noBackupFilesDir.walk().single { it.isFile && id in it.name }
        file.writeBytes(file.readBytes().let { it.copyOf(it.size / 2) })
        assertEquals(Loaded.Lost, store().load(id))
        assertEquals(Listing(emptyList(), lost = 1, unavailable = 0), store().list())
        store().deleteLost()
        assertEquals(Loaded.Missing, store().load(id))
        store().save(resting())
        assertEquals(Change(Version.OLD, 0, 0, 2, now, both), load().change)
    }

    @Test
    fun aDeletedNetworkLeavesNothing() {
        store().save(resting())
        store().delete(id)
        assertEquals(Loaded.Missing, store().load(id))
        assertEquals(0, context.noBackupFilesDir.walk().count { it.isFile && id in it.name })
    }

    // --- the JSON classes of Android

    /** They convert between numbers and texts. */
    @Test
    fun unreadableValuesKeepTheVersionInUse() {
        val good = resting()
        fun read(name: String, value: String): Network {
            val text = JSONObject(good.toJson()).put(name, "MARK").toString().replace("\"MARK\"", value)
            val read = Network.fromJson(id, text)
            assertTrue("$name: $value", read.sameVersion(good))
            return read
        }
        for (value in listOf("null", "5", "true", "[]", "{}", "\"later\"")) {
            assertEquals(Fetch.AUTOMATIC, read("updates", value).fetch)
            assertNull(read("seen", value).seen)
            assertNull(read("report", value).report)
            assertEquals(emptyMap<Part, Long>(), read("changed", value).changedAt)
            for (name in listOf("other", "change")) {
                val read = read(name, value)
                assertNull("$name: $value", read.other)
                assertNull("$name: $value", read.change)
            }
        }
        assertNull(read("report", """{"why": "unreached", "created": 5}""").report)
        assertEquals(mapOf(Part.LIGHTHOUSES to 7L), read("changed", """{"lighthouses": 7, "ca": "yesterday"}""").changedAt)
        val change = """{"running": "old", "step": 0, "waited": 0, "failures": 2, "resting_since": null, "parts": []}"""
        assertEquals(Change(Version.OLD, 0, 0, 2), read("change", change).change)
        for (wrong in listOf("\"step\": 5", "\"step\": 4294967296", "\"step\": \"x\"", "\"step\": null")) {
            assertNull(wrong, read("change", change.replace("\"step\": 0", wrong)).change)
        }
    }

    private fun event(field: String? = null, value: String = "") = mapOf(
        "event" to "\"update\"", "created" to "\"$newTime\"", "config" to "\"bok: {}\"", "keys" to "\"bok1:AAAA\"",
        "pki" to """{"ca": "CA", "cert": "CERT", "key": "KEY"}""",
    ).entries.joinToString(", ", "{", "}") { (name, usual) -> "\"$name\": " + if (name == field) value else usual }

    @Test
    fun eventsAreReadStrictly() {
        assertEquals(UpdateEvent.Reached, UpdateEvent.parse("""{"event": "reached"}"""))
        assertTrue(UpdateEvent.parse(event()) is UpdateEvent.Update)
        // The getters of Android would make texts of these.
        for (field in listOf("event", "created", "config", "keys", "pki")) {
            for (value in listOf("null", "5", "true", "[]")) {
                assertEquals("$field: $value", UpdateEvent.Unknown, UpdateEvent.parse(event(field, value)))
            }
        }
        // As a text, the object is another type.
        assertEquals(UpdateEvent.Unknown, UpdateEvent.parse(event("pki", "\"{}\"")))
        for (text in listOf("", "null", "[]", "{", "reached", "[".repeat(100_000), "{\"event\":".repeat(100_000))) {
            assertEquals(text.take(20), UpdateEvent.Unknown, UpdateEvent.parse(text))
        }
    }
}
