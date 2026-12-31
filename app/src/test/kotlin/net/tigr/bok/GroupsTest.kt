package net.tigr.bok

import net.tigr.bok.core.CheckResult
import net.tigr.bok.core.Device
import net.tigr.bok.core.Groups
import net.tigr.bok.core.Host
import net.tigr.bok.core.HostList
import net.tigr.bok.core.Peer
import net.tigr.bok.core.agreement
import net.tigr.bok.core.devices
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Section 14.1: the groups in CheckResult, HostList and devices. */
class GroupsTest {

    private val none = Groups(emptyList(), false)

    /** The two fields as JSON. One that is null is left out. */
    private fun fields(groups: String?, cut: String?) =
        groups?.let { ", \"groups\": $it" }.orEmpty() + cut?.let { ", \"groups_cut\": $it" }.orEmpty()

    private fun result(fields: String) =
        """{"certificate": {"name": "phone", "not_after": "2027-12-01T00:00:00Z"$fields}, "networks": ["10.20.30.7/24"], "mtu": 1300}"""

    private fun entry(fields: String, name: String = "nas", certificate: String = "\"$name\"") =
        """{"names": ["$name.bok"], "certificate": $certificate, "addrs": ["10.20.30.5"], "problem": null$fields}"""

    private fun answer(vararg hosts: String) =
        """{"node": "77aa", "zones": ["bok"], "hosts": [${hosts.joinToString(", ")}], "lighthouses": [], "stored": "boknames1:AA"}"""

    private fun valid(text: String): CheckResult.Valid {
        val parsed = CheckResult.parse(text)
        assertTrue("${text.take(500)} gave ${"$parsed".take(500)}", parsed is CheckResult.Valid)
        return parsed as CheckResult.Valid
    }

    private fun hosts(vararg entries: String): List<Host> {
        val parsed = HostList.parse(answer(*entries))
        assertTrue("${entries.joinToString().take(500)} gave ${"$parsed".take(500)}", parsed is HostList.Hosts)
        return (parsed as HostList.Hosts).hosts
    }

    /** Reads the fields in both places, which follow the same rules. Neither the result nor the entry may be lost. */
    private fun parsed(groups: String?, cut: String? = "false"): Groups? {
        val fields = fields(groups, cut)
        val check = valid(result(fields))
        assertEquals("the rest of the result", valid(result("")), check.copy(groups = null))
        val before = Host(listOf("a.bok"), "a", listOf("10.20.30.5"), null, none)
        val host = hosts(entry(fields("[]", "false"), "a"), entry(fields), entry(fields("[]", "false"), "z"))
        assertEquals("the entries: ${fields.take(300)}", listOf("a", "nas", "z"), host.map { it.certificate })
        assertEquals("the entry before", before, host.first())
        assertEquals("the entry after", none, host.last().groups)
        assertEquals("the rest of the entry", Host(listOf("nas.bok"), "nas", listOf("10.20.30.5"), null), host[1].copy(groups = null))
        assertEquals("check and names differ: ${fields.take(300)}", check.groups, host[1].groups)
        return check.groups
    }

    private fun texts(vararg names: String) = names.joinToString(", ", "[", "]") { "\"$it\"" }

    // --- known, none, not known

    @Test
    fun groupsOfACertificate() =
        assertEquals(Groups(listOf("phones", "office"), false), parsed(texts("phones", "office")))

    /** An empty list is a statement of the certificate, a missing one is not. */
    @Test
    fun noneIsNotTheSameAsNotKnown() {
        assertEquals(none, parsed("[]"))
        assertNull(parsed(null))
        assertNotEquals(parsed("[]"), parsed(null))
    }

    @Test
    fun aLibraryBefore120ReportsNothing() {
        assertNull(parsed(null, null))
        assertEquals(valid(result("")), valid(result(fields(null, null))))
        assertNull(valid(result("")).groups)
    }

    @Test
    fun whatIsNoListIsNotKnown() {
        for (wrong in listOf(null, "null", "5", "0", "true", "false", "\"\"", "\"phones\"", "\"[]\"", "{}", """{"0": "phones"}""")) {
            for (cut in listOf(null, "null", "false", "true", "5")) assertNull("$wrong, $cut", parsed(wrong, cut))
        }
    }

    /** Only the field in "certificate" counts. */
    @Test
    fun groupsInAnotherPlaceAreIgnored() {
        val outside = result("").dropLast(1) + fields(texts("phones"), "false") + "}"
        assertNull(valid(outside).groups)
        assertNull((HostList.parse(answer(entry("")).dropLast(1) + fields(texts("phones"), "false") + "}") as HostList.Hosts).hosts.single().groups)
    }

    /** A fixed name has no certificate, so nothing is known, whatever the entry contains. */
    @Test
    fun fixedNames() {
        val expected = Host(listOf("printer.bok"), null, listOf("10.20.30.5"), null, null)
        val cases = listOf("null" to "null", null to null, "[]" to "false", texts("phones") to "false", texts("phones") to "true", "5" to "5")
        for ((groups, cut) in cases) {
            assertEquals("$groups, $cut", listOf(expected), hosts(entry(fields(groups, cut), "printer", "null")))
        }
    }

    /** A certificate that is not a text counts like none. The entry stays, because it has a name. */
    @Test
    fun aCertificateThatIsNoTextHasNoGroups() {
        val expected = Host(listOf("nas.bok"), null, listOf("10.20.30.5"), null, null)
        for (certificate in listOf("5", "true", "false", "[]", "[\"nas\"]", "{}")) {
            for (groups in listOf("[]", texts("a"))) {
                assertEquals("$certificate, $groups", listOf(expected), hosts(entry(fields(groups, "false"), certificate = certificate)))
            }
        }
        val without = """{"names": ["nas.bok"], "addrs": ["10.20.30.5"], "problem": null${fields(texts("a"), "false")}}"""
        assertEquals("no field", listOf(expected), hosts(without))
    }

    // --- what is kept

    @Test
    fun orderAndRepetitionsAreKept() {
        val names = listOf("z", "a", "z", "Z", "m", "a", "a")
        assertEquals(Groups(names, false), parsed(texts(*names.toTypedArray())))
    }

    @Test
    fun emptyTextsAreKept() {
        assertEquals(Groups(listOf(""), false), parsed(texts("")))
        assertEquals(Groups(listOf("", "a", "", ""), false), parsed(texts("", "a", "", "")))
        assertEquals("spaces", Groups(listOf(" ", "   ", " a  b "), false), parsed(texts(" ", "   ", " a  b ")))
    }

    @Test
    fun ordinaryTextsAreNotChanged() {
        val names = listOf(
            "a,b", "a, b", "null", "false", "5", "[]", "<b>x</b>", "%s %1\$s", "b\u00fcro", "\u0431\u044e\u0440\u043e", "\u4e8b\u52a1\u6240",
            "\uD83D\uDD11", "x".repeat(64),
        )
        assertEquals(Groups(names, false), parsed(texts(*names.toTypedArray())))
        assertEquals(Groups(listOf("a\"b", "a\\b", "a/b"), false), parsed(texts("a\\\"b", "a\\\\b", "a\\/b")))
    }

    // --- cleaning

    @Test
    fun invisibleCharactersBecomeASpace() {
        val codes = listOf(
            // Control characters and line breaks
            "0000", "0007", "0009", "000a", "000d", "001b", "007f", "0085", "2028", "2029",
            // Format characters: soft hyphen, zero width, direction, byte order mark
            "00ad", "200b", "200c", "200d", "200e", "200f", "202a", "202b", "202c", "202d", "202e", "2060", "2066", "2067", "2068", "2069", "feff",
        )
        for (code in codes) assertEquals("U+$code", Groups(listOf("ok", "a b"), true), parsed(texts("ok", "a\\u${code}b")))
    }

    /** One space for each character, also at the edges. */
    @Test
    fun eachInvisibleCharacterCounts() {
        assertEquals(Groups(listOf("a  b"), true), parsed(texts("a\\r\\nb")))
        assertEquals(Groups(listOf(" a "), true), parsed(texts("\\ta\\u202e")))
        assertEquals("nothing visible", Groups(listOf(" "), true), parsed(texts("\\u200b")))
    }

    @Test
    fun formatCharactersOutsideTheBasicPlaneAreRemoved() {
        // U+E0041, an invisible tag character.
        val groups = parsed(texts("a\\udb40\\udc41b"))!!
        val text = groups.names.single()
        assertTrue(text, text.startsWith("a ") && text.endsWith(" b") && text.none { it.isSurrogate() })
        assertTrue(groups.cut)
    }

    @Test
    fun longTextsAreCutAfter500Characters() {
        val limit = "x".repeat(500)
        assertEquals(Groups(listOf(limit), false), parsed(texts(limit)))
        for (more in listOf(1, 5000)) {
            val groups = parsed(texts(limit + "y".repeat(more), "last"))!!
            val text = groups.names.first()
            // A mark that something is missing may follow.
            assertTrue(text, text.startsWith(limit) && 'y' !in text && text.length <= 510)
            assertEquals("last", groups.names.last())
            assertTrue("$more more", groups.cut)
        }
    }

    // --- cut

    @Test
    fun onlyFalseMeansNotCut() {
        assertEquals(false, parsed(texts("a"), "false")!!.cut)
        for (cut in listOf(null, "null", "true", "0", "1", "\"false\"", "\"true\"", "\"\"", "[]", "[false]", "{}")) {
            assertEquals("$cut", Groups(listOf("a"), true), parsed(texts("a"), cut))
            assertEquals("$cut, no groups", Groups(emptyList(), true), parsed("[]", cut))
        }
    }

    @Test
    fun entriesThatAreNoTextAreLeftOut() {
        for (wrong in listOf("null", "5", "1.5", "true", "false", "[]", "{}", "[\"b\"]", "{\"a\": \"b\"}")) {
            assertEquals(wrong, Groups(listOf("a", "c"), true), parsed("""["a", $wrong, "c"]"""))
            assertEquals("only $wrong", Groups(emptyList(), true), parsed("[$wrong]"))
        }
    }

    @Test
    fun atMost256Entries() {
        fun names(count: Int) = (1..count).map { "g$it" }
        for (count in listOf(255, 256)) assertEquals(Groups(names(count), false), parsed(texts(*names(count).toTypedArray())))
        for (count in listOf(257, 1000)) assertEquals(Groups(names(256), true), parsed(texts(*names(count).toTypedArray())))
    }

    /** Entries that are no text count for the 256 as well. */
    @Test
    fun onlyTheFirst256EntriesAreLookedAt() {
        fun list(entries: List<String>) = entries.joinToString(", ", "[", "]")
        val names = (1..300).map { "g$it" }
        val quoted = names.map { "\"$it\"" }
        assertEquals(Groups(names.take(255), true), parsed(list(listOf("5") + quoted)))
        assertEquals(Groups(names.take(254), true), parsed(list(quoted.take(100) + listOf("null", "{}") + quoted.drop(100))))
        assertEquals(Groups(emptyList(), true), parsed(list(List(256) { "5" } + quoted)))
    }

    /** The largest answer of the library, section 14.1. */
    @Test
    fun theLimitsOfTheLibraryAreAccepted() {
        val names = (100..355).map { "$it" + "x".repeat(61) }
        assertEquals(64, names.first().length)
        assertEquals(Groups(names, false), parsed(texts(*names.toTypedArray())))
    }

    // --- never an error

    @Test
    fun deepNestingNeverThrows() {
        assertEquals(Groups(emptyList(), true), parsed("[".repeat(100) + "]".repeat(100)))
        val fields = fields("[".repeat(100_000) + "]".repeat(100_000), "false")
        CheckResult.parse(result(fields))
        HostList.parse(answer(entry(""), entry(fields)))
    }

    @Test
    fun anErrorWinsOverGroups() {
        val more = """, "code": "ca", "error": "wrong"}"""
        val fields = fields(texts("a"), "false")
        assertEquals(CheckResult.Invalid("ca", "wrong"), CheckResult.parse(result(fields).dropLast(1) + more))
        assertEquals(HostList.Failed("ca"), HostList.parse(answer(entry(fields)).dropLast(1) + more))
    }

    /** Groups need no confirmation, so they are not a part of what the user agrees to. */
    @Test
    fun theAgreementDoesNotContainGroups() {
        val before = valid(result(fields(texts("a"), "false")))
        for (fields in listOf("", fields("[]", "false"), fields(texts("b"), "true"))) {
            assertEquals(before.agreement(), valid(result(fields)).agreement())
        }
    }

    // --- devices

    private val own = listOf("10.20.30.7")
    private val known = Groups(listOf("servers", "", "servers"), true)

    private fun peer(address: String, name: String? = "nas", pending: Boolean = false) =
        Peer(name, listOf(address), if (pending) null else "203.0.113.5:4242", relayed = false, pending = pending, lighthouse = false)

    private val stored = Groups(listOf("stored"), false)

    @Test
    fun devicesHaveTheGroupsOfTheirHost() {
        val hosts = listOf(
            Host(listOf("nas.bok"), "nas", listOf("10.20.30.5"), null, known),
            Host(listOf("tv.bok"), "tv", listOf("10.20.30.6"), null, none),
            Host(listOf("old.bok"), "old", listOf("10.20.30.8"), null, null),
            Host(listOf("printer.bok"), null, listOf("192.0.2.10"), null, null),
            Host(emptyList(), "bad", listOf("10.20.30.9"), "expired", Groups(listOf("a"), false)),
        )
        val tunnels = listOf(peer("10.20.30.5"), peer("10.20.30.8", "old"), peer("10.20.30.9", null, pending = true))
        for (peers in listOf(emptyList(), tunnels)) {
            for (ownGroups in listOf(null, stored)) {
                assertEquals("$peers, $ownGroups", hosts.map { it.groups }, devices(hosts, peers, own, ownGroups).map { it.groups })
            }
        }
    }

    /** After a renewal, the list can contain the previous certificate of this device for a long time. */
    @Test
    fun thisDeviceHasTheGroupsOfItsStoredCertificate() {
        val nas = Host(listOf("nas.bok"), "nas", listOf("10.20.30.5"), null, known)
        for (listed in listOf(null, none, Groups(listOf("previous"), true))) {
            for (problem in listOf(null, "expired", "ambiguous")) {
                val phone = Host(listOf("phone.bok"), "phone", listOf("2001:db8::7", "10.20.30.7"), problem, listed)
                for (ownGroups in listOf(null, none, stored)) {
                    val devices = devices(listOf(nas, phone), emptyList(), own, ownGroups)
                    val what = "$listed in the list, $problem, $ownGroups stored"
                    assertEquals(what, listOf(false, true), devices.map { it.own })
                    assertEquals(what, listOf(known, ownGroups), devices.map { it.groups })
                }
                assertNull("without the parameter", devices(listOf(phone), emptyList(), own).single().groups)
            }
        }
    }

    /** It has the address of this device, but is another certificate. */
    @Test
    fun aReplacedEntryIsNotThisDevice() {
        val before = Host(emptyList(), "old-phone", own, "replaced", Groups(listOf("previous"), false))
        val phone = Host(listOf("phone.bok"), "phone", own, null, Groups(listOf("listed"), false))
        for (ownGroups in listOf(null, stored)) {
            assertEquals(listOf(before.groups, ownGroups), devices(listOf(before, phone), emptyList(), own, ownGroups).map { it.groups })
            assertEquals(listOf(ownGroups, before.groups), devices(listOf(phone, before), emptyList(), own, ownGroups).map { it.groups })
            assertEquals(listOf(before.groups), devices(listOf(before), emptyList(), own, ownGroups).map { it.groups })
        }
    }

    /** The successor has the same address, but its own certificate. */
    @Test
    fun aReplacedDeviceKeepsItsOwnGroups() {
        val before = Host(emptyList(), "backup", listOf("10.20.30.5"), "replaced", Groups(listOf("old"), false))
        val after = Host(listOf("nas.bok"), "nas", listOf("10.20.30.5"), null, known)
        for (hosts in listOf(listOf(before, after), listOf(after, before))) {
            assertEquals(hosts.map { it.groups }, devices(hosts, listOf(peer("10.20.30.5")), own).map { it.groups })
        }
    }

    @Test
    fun aConnectedDeviceOutsideOfTheListHasNoKnownGroups() {
        val nas = Host(listOf("nas.bok"), "nas", listOf("10.20.30.5"), null, known)
        // The second one has the name of a device in the list, but another address.
        for (peer in listOf(peer("10.20.30.77", "visitor"), peer("10.20.30.77", "nas"), peer("10.20.30.77", null, pending = true))) {
            val devices = devices(listOf(nas), listOf(peer), own, stored)
            assertEquals("$peer", listOf(known, null), devices.map(Device::groups))
            assertEquals(peer, devices.last().peer)
        }
    }

    /** From the texts of the library to the entries on the screen. */
    @Test
    fun fromTheListToTheDevices() {
        val hosts = hosts(
            entry(fields("null", "null"), "printer", "null"), entry(fields(texts("servers"), "false")), entry(fields("[]", "false"), "tv"), entry("", "old"),
        ).mapIndexed { number, host -> host.copy(addresses = listOf("10.20.30.${20 + number}")) }
        assertEquals(listOf(null, Groups(listOf("servers"), false), none, null), devices(hosts, emptyList(), own).map { it.groups })
    }
}
