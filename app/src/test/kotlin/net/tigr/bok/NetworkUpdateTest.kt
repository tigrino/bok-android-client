package net.tigr.bok

import net.tigr.bok.core.Action
import net.tigr.bok.core.Agreement
import net.tigr.bok.core.Change
import net.tigr.bok.core.Fetch
import net.tigr.bok.core.FixedName
import net.tigr.bok.core.Obstacle
import net.tigr.bok.core.Part
import net.tigr.bok.core.Report
import net.tigr.bok.core.Step
import net.tigr.bok.core.Version
import net.tigr.bok.data.Network
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Section 15.2: the fields of Network for updates, and what take and after do with the two versions. */
class NetworkUpdateTest {

    private val id = "3f0c2a5e-8b1d-4c6f-9a7e-0123456789ab"
    private val now = 1_800_000_000_000L
    private val oldTime = "2026-12-30T00:00:00Z"
    private val newTime = "2027-01-05T00:00:00Z"
    private val laterTime = "2027-01-20T00:00:00Z"
    private val both = setOf(Part.LIGHTHOUSES, Part.CA)

    private fun agreement(mark: String) = Agreement(
        "$mark.example.com", listOf(FixedName("a.$mark.example.com", listOf("192.0.2.10"))), listOf(mark), listOf("$mark.example.net"),
    )

    /** The version in use, with a value of its own in everything that belongs to the network. */
    private fun present(
        fetch: Fetch = Fetch.ASK,
        seen: String? = oldTime,
        report: Report? = null,
        changedAt: Map<Part, Long> = emptyMap(),
        other: Network? = null,
        change: Change? = null,
        agreed: Agreement? = agreement("old"),
    ) = Network(
        id, "home", "config-old", "keys-old", Network.pki("ca-old", "cert-old", "key-old"), "2027-12-01T00:00:00Z", false,
        listOf("10.20.30.0/24"), listOf("192.0.2.53"), setOf("com.example.a"), created = oldTime, renewedBy = "WFQG-WM6W-TZKC-FPQQ",
        deviceName = "phone", addresses = listOf("10.20.30.7/24"), agreed = agreed,
        fetch = fetch, seen = seen, report = report, changedAt = changedAt, other = other, change = change,
    )

    /** The version of an update. Everything differs from [present]. */
    private fun update(mark: String = "new", created: String = newTime, agreed: Agreement? = agreement(mark)) = Network(
        id, "name-$mark", "config-$mark", "keys-$mark", Network.pki("ca-$mark", "cert-$mark", "key-$mark"), "2028-12-01T00:00:00Z", true,
        listOf("10.20.30.0/24", "0.0.0.0/0", "::/0"), listOf("198.51.100.53"), setOf("com.example.$mark"), created = created,
        renewedBy = "renewed-$mark", deviceName = "phone-$mark", addresses = listOf("10.20.30.8/24"), agreed = agreed,
    )

    /** What belongs to a version. */
    private fun version(n: Network?): List<Any?> = n!!.let {
        listOf(
            it.created, it.config, it.keys, it.pki, it.notAfter, it.allTraffic, it.routes, it.dnsServers, it.deviceName, it.addresses,
            it.agreed,
        )
    }

    /** What belongs to the network. */
    private fun shared(n: Network): List<Any?> =
        listOf(n.id, n.name, n.excludedApps, n.renewedBy, n.fetch, n.seen, n.report, n.changedAt)

    private fun assertSame(what: String, expected: Network, actual: Network) {
        assertEquals(what, version(expected), version(actual))
        assertEquals(what, shared(expected), shared(actual))
        assertEquals(what, expected.change, actual.change)
        assertEquals(what, expected.other?.let { version(it) }, actual.other?.let { version(it) })
    }

    private fun read(json: JSONObject) = Network.fromJson(id, json.toString())

    private fun stored(network: Network) = Network.fromJson(id, network.toJson()).also { assertSame("as JSON", network, it) }

    /** During a change: [Change.running] says which version is the outer one. */
    private fun changing(change: Change = Change(parts = both), report: Report? = null): Network {
        val taken = present(report = report, changedAt = mapOf(Part.CA to 5L)).take(update(), change.parts)
        return taken.after(Step(change, if (change.running == Version.NEW) Action.NONE else Action.SWITCH), now)
    }

    // --- JSON

    @Test
    fun roundTripKeepsEveryNewField() {
        for (fetch in Fetch.entries) stored(present(fetch = fetch))
        for (seen in listOf(null, oldTime, laterTime)) stored(present(seen = seen))
        for (why in Obstacle.entries) stored(present(report = Report(why, newTime)))
        for (at in listOf(mapOf(Part.CA to now), mapOf(Part.LIGHTHOUSES to 1L), mapOf(Part.CA to now, Part.LIGHTHOUSES to now + 1))) {
            stored(present(changedAt = at))
        }
        for (agreed in listOf(null, agreement("x"))) stored(present(agreed = agreed, other = update(agreed = agreed), change = Change()))
    }

    @Test
    fun roundTripKeepsEveryState() {
        val states = listOf(
            Change(),
            Change(parts = setOf(Part.CA)),
            Change(Version.NEW, 4, 3_599_999, 2, null, both),
            Change(Version.OLD, 1, 7, 0, null, setOf(Part.LIGHTHOUSES)),
            Change(Version.OLD, 0, 0, 2, now, both),
            // The rest because of a wrong clock, section 15.4.
            Change(Version.OLD, 0, 0, 0, 1L, both),
        )
        for (state in states) stored(present(other = update(), change = state))
    }

    /** The names and words in the table of the section. */
    @Test
    fun theFormOfTheJson() {
        val report = Report(Obstacle.UNREACHED, newTime)
        val changedAt = mapOf(Part.LIGHTHOUSES to 1_798_750_000_000L)
        val state = Change(Version.OLD, 0, 0, 2, now, both)
        val json = JSONObject(present(Fetch.ASK, newTime, report, changedAt, update(), state).toJson())
        assertEquals("ask", json.getString("updates"))
        assertEquals(newTime, json.getString("seen"))
        val told = json.getJSONObject("report")
        assertEquals(mapOf<String, Any>("why" to "unreached", "created" to newTime), told.keys().asSequence().associateWith { told.get(it) })
        assertEquals(1_798_750_000_000L, json.getJSONObject("changed").getLong("lighthouses"))
        assertFalse(json.getJSONObject("changed").has("ca"))
        val change = json.getJSONObject("change")
        assertEquals("old", change.getString("running"))
        assertEquals(listOf(0L, 0L, 2L, now), listOf("step", "waited", "failures", "resting_since").map { change.getLong(it) })
        assertEquals(setOf<Any>("lighthouses", "ca"), change.getJSONArray("parts").let { a -> (0 until a.length()).map(a::get).toSet() })
        assertEquals("config-new", json.getJSONObject("other").getString("config"))
        assertEquals("new", JSONObject(changing().toJson()).getJSONObject("change").getString("running"))
        val words = mapOf(Fetch.AUTOMATIC to "automatic", Fetch.ASK to "ask", Fetch.OFF to "off")
        for ((fetch, word) in words) assertEquals(fetch, read(JSONObject(present().toJson()).put("updates", word)).fetch)
        for (why in Obstacle.entries) {
            val written = JSONObject(present(report = Report(why, newTime)).toJson()).getJSONObject("report")
            assertEquals(why.name.lowercase(), written.getString("why"))
        }
    }

    /** Without any of the fields, as a version before 1.3.0 has stored it. */
    @Test
    fun aNetworkOfAnOlderVersionHasNoneOfTheFields() {
        val text = """{"name":"home","config":"bok: {}\n","keys":"bok1:keys","pki":null,"not_after":"2027-12-01T00:00:00Z",""" +
            """"all_traffic":true,"routes":["10.20.30.0/24"],"dns_servers":[],"excluded_apps":[],"created":"$oldTime",""" +
            """"renewed_by":null,"device_name":"phone"}"""
        val imported = Network(id, "home", "bok: {}\n", "bok1:keys", null, "", false, emptyList(), emptyList())
        for (network in listOf(Network.fromJson(id, text), imported, stored(imported))) {
            assertEquals(Fetch.AUTOMATIC, network.fetch)
            assertNull(network.seen)
            assertNull(network.report)
            assertEquals(emptyMap<Part, Long>(), network.changedAt)
            assertNull(network.other)
            assertNull(network.change)
        }
        assertEquals(oldTime, Network.fromJson(id, text).created)
    }

    /** Reads the network with one field changed, null removes it. The version in use must always be there. */
    private fun readWith(network: Network, name: String, value: Any?): Network {
        val read = read(JSONObject(network.toJson()).put(name, value))
        assertEquals("$name: $value", version(network), version(read))
        return read
    }

    @Test
    fun anUnknownChoiceIsAutomatic() {
        for (value in listOf(null, JSONObject.NULL, "", "never", "ASK", "Off", 5, true, JSONArray(), JSONObject())) {
            val read = readWith(present(Fetch.OFF), "updates", value)
            assertEquals("$value", shared(present(Fetch.AUTOMATIC)), shared(read))
        }
    }

    @Test
    fun seenAndReportThatMakeNoSenseAreMissing() {
        val report = Report(Obstacle.DECLINED, newTime)
        val network = present(seen = newTime, report = report)
        for (value in listOf(null, JSONObject.NULL, 5, true, JSONArray(), JSONObject())) {
            assertEquals("$value", shared(present(seen = null, report = report)), shared(readWith(network, "seen", value)))
        }
        val objects = listOf(
            """{}""", """{"why": "unreached"}""", """{"created": "$newTime"}""", """{"why": null, "created": "$newTime"}""",
            """{"why": "later", "created": "$newTime"}""", """{"why": "UNREACHED", "created": "$newTime"}""",
            """{"why": 5, "created": "$newTime"}""", """{"why": "unreached", "created": null}""",
            """{"why": "unreached", "created": 5}""", """{"why": ["unreached"], "created": {}}""",
        ).map { JSONObject(it) }
        for (value in listOf(null, JSONObject.NULL, 5, true, "", "unreached", JSONArray()) + objects) {
            assertEquals("$value", shared(present(seen = newTime)), shared(readWith(network, "report", value)))
        }
    }

    /** Both are times, so other texts make no sense. */
    @Test
    fun textsThatAreNoTimesAreMissing() {
        val network = present(seen = newTime, report = Report(Obstacle.DECLINED, newTime))
        for (text in listOf("", " ", "today", "2027-01-05", "2027-13-05T00:00:00Z")) {
            assertNull("seen: $text", readWith(network, "seen", text).seen)
            val report = JSONObject().put("why", "declined").put("created", text)
            assertNull("report: $text", readWith(network, "report", report).report)
        }
    }

    @Test
    fun entriesOfChangedThatMakeNoSenseAreMissing() {
        val network = present(changedAt = mapOf(Part.LIGHTHOUSES to 7L, Part.CA to 8L))
        for (value in listOf(null, JSONObject.NULL, 5, true, "", "ca", JSONArray(), JSONArray(listOf("ca")), JSONObject())) {
            assertEquals("$value", shared(present()), shared(readWith(network, "changed", value)))
        }
        for (bad in listOf("null", "\"yesterday\"", "true", "[]", "{}", "[8]")) {
            val value = JSONObject("""{"lighthouses": 7, "ca": $bad, "later": 9}""")
            assertEquals("$value", shared(present(changedAt = mapOf(Part.LIGHTHOUSES to 7L))), shared(readWith(network, "changed", value)))
        }
    }

    private fun assertNoChange(network: Network, name: String, value: Any?) {
        val read = readWith(network, name, value)
        assertNull("other after $name: $value", read.other)
        assertNull("change after $name: $value", read.change)
        assertEquals("$name: $value", shared(network), shared(read))
    }

    /** The two only make sense together. */
    @Test
    fun withoutOneOfOtherAndChangeBothAreMissing() {
        for (network in listOf(changing(), changing(Change(Version.OLD, 0, 0, 2, now, both)))) {
            for (name in listOf("other", "change")) {
                for (value in listOf(null, JSONObject.NULL, 5, true, "", "{}", JSONArray(), JSONObject())) {
                    assertNoChange(network, name, value)
                }
            }
            for (name in listOf("config", "keys")) {
                for (value in listOf(null, JSONArray(), JSONObject())) {
                    assertNoChange(network, "other", JSONObject(network.toJson()).getJSONObject("other").put(name, value))
                }
            }
        }
    }

    @Test
    fun impossibleValuesInChange() {
        val huge = 1L shl 32
        val cases = mapOf<String, List<Any?>>(
            "running" to listOf(null, JSONObject.NULL, "", "NEW", "both", 5, JSONArray()),
            "step" to listOf(-1, 5, huge, -huge, Long.MAX_VALUE, "x", JSONArray(), JSONObject()),
            "waited" to listOf(-1, Long.MIN_VALUE, "x", JSONArray(), JSONObject()),
            "failures" to listOf(-1, 3, huge, huge + 1, "x", JSONArray(), JSONObject()),
            "resting_since" to listOf("x", JSONArray(), JSONObject()),
        )
        for (network in listOf(changing(), changing(Change(Version.OLD, 3, 5, 1, null, both)))) {
            fun state() = JSONObject(network.toJson()).getJSONObject("change")
            assertEquals("without a change of the JSON", network.change, readWith(network, "change", state()).change)
            for ((name, values) in cases) for (value in values) assertNoChange(network, "change", state().put(name, value))
        }
        // Only OLD rests.
        assertNoChange(changing(), "change", JSONObject(changing().toJson()).getJSONObject("change").put("resting_since", now))
    }

    /** A file could otherwise hold any number of versions with their keys. */
    @Test
    fun otherIsNeverNested() {
        val written = JSONObject(changing().toJson()).getJSONObject("other")
        for (name in listOf("other", "change")) assertTrue(name, written.isNull(name))
        val nested = JSONObject(present().toJson())
            .put("other", JSONObject(update("inner", laterTime).toJson())).put("change", JSONObject(changing().toJson()).get("change"))
        val read = readWith(changing(), "other", nested)
        assertNull(read.other?.other)
        assertNull(read.other?.change)
        assertFalse("inner" in read.toJson())
    }

    @Test
    fun manyLevelsOfOtherDoNotMakeTheNetworkUnreadable() {
        val text = changing().toJson()
        var inner = JSONObject(text).getJSONObject("other")
        repeat(100) { inner = JSONObject(text).put("other", inner) }
        assertNull(readWith(changing(), "other", inner).other?.other)
    }

    // --- sameVersion

    @Test
    fun aVersionIsKnownByFourFields() {
        fun of(
            created: String? = oldTime, config: String = "config", keys: String = "keys", pki: String? = "{}",
            name: String = "home", notAfter: String = "", fetch: Fetch = Fetch.ASK, seen: String? = null,
        ) = Network(id, name, config, keys, pki, notAfter, false, emptyList(), emptyList(), created = created, fetch = fetch, seen = seen)

        val network = of()
        for (same in listOf(network, of(), of(name = "x"), of(notAfter = "x"), of(fetch = Fetch.OFF), of(seen = newTime))) {
            assertTrue(network.sameVersion(same))
            assertTrue(same.sameVersion(network))
        }
        assertTrue(of(created = null, pki = null).sameVersion(of(created = null, pki = null)))
        val others = listOf(of(created = newTime), of(created = null), of(config = "x"), of(keys = "x"), of(pki = "x"), of(pki = null))
        for ((i, other) in others.withIndex()) {
            assertFalse("case $i", network.sameVersion(other))
            assertFalse("case $i", other.sameVersion(network))
        }
    }

    @Test
    fun theStateOfAChangeDoesNotChangeTheVersion() {
        val network = changing()
        assertTrue(network.sameVersion(update()))
        assertFalse(network.sameVersion(present()))
        assertTrue(network.sameVersion(stored(network)))
        assertTrue(network.sameVersion(network.withExcludedApps(emptySet())))
        assertTrue(present().sameVersion(network.other!!))
    }

    // --- take

    @Test
    fun takePutsTheUpdateInUse() {
        val report = Report(Obstacle.ASKING, newTime)
        val changedAt = mapOf(Part.CA to 5L)
        for (parts in listOf(emptySet<Part>(), setOf(Part.CA), both)) {
            for (fetch in Fetch.entries) {
                val before = present(fetch, oldTime, report, changedAt)
                val after = stored(before.take(update(), parts))
                assertEquals(version(update()), version(after))
                assertEquals("only seen changes", shared(present(fetch, newTime, report, changedAt)), shared(after))
                assertEquals(version(before), version(after.other))
                assertEquals(Change(parts = parts), after.change)
                assertNull("the old object", before.other)
            }
        }
    }

    /** A newer update that arrives while OLD runs, section 15.4. */
    @Test
    fun takeWhileOldRunsDropsTheFormerUpdate() {
        val report = Report(Obstacle.UNREACHED, newTime)
        for (state in listOf(Change(Version.OLD, 3, 9, 1, null, both), Change(Version.OLD, 0, 0, 2, now, both))) {
            val before = changing(state, report)
            assertEquals("OLD runs", version(present()), version(before))
            val after = before.take(update("later", laterTime), setOf(Part.CA))
            assertNull(after.other?.other)
            assertNull(after.other?.change)
            stored(after)
            assertEquals(version(update("later", laterTime)), version(after))
            assertEquals(version(present()), version(after.other))
            assertEquals("begins again", Change(parts = setOf(Part.CA)), after.change)
            assertEquals(shared(present(seen = laterTime, report = report, changedAt = mapOf(Part.CA to 5L))), shared(after))
            assertFalse("the keys of the former update are gone", "keys-new" in after.toJson())
        }
    }

    // --- after

    @Test
    fun noneAndConfirmStoreOnlyTheState() {
        val report = Report(Obstacle.DECLINED, oldTime)
        for (running in Version.entries) {
            val before = changing(Change(running, 2, 5, 1, null, both), report)
            for (action in listOf(Action.NONE, Action.CONFIRM)) {
                val state = Change(running, 0, 77, 2, null, both)
                val after = stored(before.after(Step(state, action), now))
                assertEquals(state, after.change)
                assertEquals(version(before), version(after))
                assertEquals(version(before.other), version(after.other))
                assertEquals(shared(before), shared(after))
            }
        }
    }

    @Test
    fun switchLetsTheVersionsChangePlaces() {
        val before = changing()
        for (why in listOf(Obstacle.UNREACHED, Obstacle.ACTIVATION)) {
            val old = stored(before.after(Step(Change(Version.OLD, 1, 0, 0, null, both), Action.SWITCH, why), now))
            assertEquals(version(present()), version(old))
            assertEquals(version(update()), version(old.other))
            assertEquals(Change(Version.OLD, 1, 0, 0, null, both), old.change)
            // The report has the time of NEW, although OLD is in use now.
            val reported = Report(why, newTime)
            assertEquals(shared(present(seen = newTime, report = reported, changedAt = mapOf(Part.CA to 5L))), shared(old))
            // The way back to NEW has no obstacle, so the report stays.
            val new = stored(old.after(Step(Change(Version.NEW, 0, 0, 1, null, both), Action.SWITCH), now))
            assertEquals(version(update()), version(new))
            assertEquals(version(present()), version(new.other))
            assertEquals(Change(Version.NEW, 0, 0, 1, null, both), new.change)
            assertEquals(shared(old), shared(new))
        }
    }

    @Test
    fun finishKeepsNewAndForgetsOld() {
        val cases = listOf(
            emptySet<Part>() to mapOf(Part.CA to 5L),
            setOf(Part.CA) to mapOf(Part.CA to now),
            setOf(Part.LIGHTHOUSES) to mapOf(Part.CA to 5L, Part.LIGHTHOUSES to now),
            both to mapOf(Part.CA to now, Part.LIGHTHOUSES to now),
        )
        for ((parts, changedAt) in cases) {
            val before = changing(Change(Version.NEW, 1, 5, 2, null, parts), Report(Obstacle.UNREACHED, newTime))
            val after = stored(before.after(Step(null, Action.FINISH), now))
            assertEquals(version(update()), version(after))
            assertEquals(shared(present(seen = newTime, changedAt = changedAt)), shared(after))
            assertNull(after.other)
            assertNull(after.change)
            assertFalse("the old keys are gone", "keys-old" in after.toJson())
        }
    }

    @Test
    fun giveUpKeepsOldAndForgetsNew() {
        val before = changing(Change(Version.OLD, 1, 5, 2, null, both), Report(Obstacle.UNREACHED, newTime))
        for (why in listOf(null, Obstacle.ACTIVATION)) {
            val after = stored(before.after(Step(null, Action.GIVE_UP, why), now))
            assertEquals(version(present()), version(after))
            // seen stays, so that the update is not fetched again. NEW is not in use, but the report has its time.
            val report = Report(why ?: Obstacle.UNREACHED, newTime)
            assertEquals(shared(present(seen = newTime, report = report, changedAt = mapOf(Part.CA to 5L))), shared(after))
            assertNull(after.other)
            assertNull(after.change)
            assertFalse("the new keys are gone", "keys-new" in after.toJson())
        }
    }

    /** From an update that crashes to its end, stored after every step as in the service. */
    @Test
    fun aWholeChangeThroughTheStorage() {
        var network = stored(present().take(update(), both))
        fun next(action: Action, call: (Change) -> Step) {
            val step = call(network.change!!)
            assertEquals(action, step.action)
            network = stored(network.after(step, now))
            val inUse = if (step.change?.running == Version.NEW || action == Action.FINISH) update() else present()
            assertEquals("$action", version(inUse), version(network))
            assertEquals("home", network.name)
        }
        repeat(2) { next(Action.NONE) { it.crash() } }
        next(Action.SWITCH) { it.crash() }
        next(Action.SWITCH) { it.reached(now) }
        next(Action.SWITCH) { it.waiting(300_000) }
        next(Action.NONE) { it.reached(now) }
        next(Action.NONE) { it.waiting(300_000) }
        next(Action.SWITCH) { it.networkChanged() }
        assertEquals(Report(Obstacle.UNREACHED, newTime), network.report)
        val last = network
        next(Action.CONFIRM) { it.reached(now) }
        next(Action.FINISH) { it.confirmed() }
        assertNull(network.report)
        assertEquals(mapOf(Part.LIGHTHOUSES to now, Part.CA to now), network.changedAt)

        network = last
        next(Action.SWITCH) { it.refused() }
        next(Action.GIVE_UP) { it.reached(now) }
        assertEquals(Report(Obstacle.ACTIVATION, newTime), network.report)
        assertEquals(newTime, network.seen)
        assertEquals(emptyMap<Part, Long>(), network.changedAt)
    }

    // --- the functions of section 4 during a change

    /** The apps belong to the network, so they stay when the versions change places. */
    @Test
    fun excludedAppsDuringAChange() {
        val before = changing(report = Report(Obstacle.UNREACHED, newTime))
        val apps = setOf("com.example.b", "com.example.c")
        val after = stored(before.withExcludedApps(apps))
        assertEquals(apps, after.excludedApps)
        assertSame("only the apps", before, after.withExcludedApps(before.excludedApps))
        assertEquals(apps, after.after(Step(Change(Version.OLD), Action.SWITCH, Obstacle.UNREACHED), now).excludedApps)
    }

    /** An agreement during a change counts for the version in use only. */
    @Test
    fun agreementDuringAChange() {
        val before = present(agreed = null).take(update(agreed = null), both)
        assertNull(before.agreed)
        val after = stored(before.withAgreement(agreement("new")))
        assertNotNull(after.other)
        assertNull(after.other!!.agreed)
        assertEquals(version(update()), version(after))
        assertEquals(shared(before), shared(after))
        assertEquals(before.change, after.change)
    }

    @Test
    fun toStringContainsNoSecret() {
        val network = changing(Change(Version.OLD, 1, 0, 0, null, both), Report(Obstacle.UNREACHED, newTime))
        for (text in listOf("$network", "${network.other}", "${changing()}")) {
            for (secret in listOf("config-", "keys-", "key-", "cert-")) assertFalse(text, secret in text)
        }
    }
}
