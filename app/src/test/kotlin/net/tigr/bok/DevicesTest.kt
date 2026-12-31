package net.tigr.bok

import java.util.Locale
import net.tigr.bok.core.Device
import net.tigr.bok.core.Host
import net.tigr.bok.core.Peer
import net.tigr.bok.core.devices
import net.tigr.bok.core.suggestedName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sections 13.5 and 13.7: the list on the screen, and the suggested name of this device. */
class DevicesTest {

    private val own = listOf("10.20.30.7")
    private val nas = Host(listOf("nas.bok"), "nas", listOf("10.20.30.5"), null)
    private val printer = Host(listOf("printer.bok"), null, listOf("192.0.2.10"), null)

    private fun peer(vararg addresses: String, name: String? = "nas", pending: Boolean = false, relayed: Boolean = false) =
        Peer(name, addresses.toList(), if (relayed || pending) null else "203.0.113.5:4242", relayed, pending, lighthouse = false)

    private fun device(host: Host, peer: Peer? = null, own: Boolean = false) =
        Device(host.names.firstOrNull(), host.certificate, host.addresses, host.problem, peer, own)

    @Test
    fun nothing() = assertEquals(emptyList<Device>(), devices(emptyList(), emptyList(), own))

    @Test
    fun withoutATunnel() = assertEquals(listOf(device(printer), device(nas)), devices(listOf(printer, nas), emptyList(), own))

    /** Compared by address, not by name. */
    @Test
    fun aTunnelBelongsToTheDeviceWithItsAddress() {
        val desk = Host(emptyList(), "desk.lab", listOf("10.20.30.8"), "dots")
        val toNas = peer("10.20.30.5", name = "desk.lab", relayed = true)
        val toDesk = peer("10.20.30.8", name = "nas")
        assertEquals(listOf(device(nas, toNas), device(desk, toDesk)), devices(listOf(nas, desk), listOf(toDesk, toNas), own))
    }

    @Test
    fun oneCommonAddressIsEnough() {
        val both = Host(listOf("nas.bok"), "nas", listOf("10.20.30.5", "2001:db8::5"), null)
        for (peer in listOf(peer("2001:db8::5"), peer("10.20.30.5"), peer("10.20.30.99", "2001:db8::5"), peer("2001:db8::5", "10.20.30.5"))) {
            assertEquals("$peer", listOf(device(both, peer)), devices(listOf(both), listOf(peer), own))
        }
    }

    /** "Connected devices that are not in the list are shown as well, with the name in their certificate." */
    @Test
    fun aPeerThatIsNotInTheListFollows() {
        val others = listOf(peer("10.20.30.9", "2001:db8::9", name = "tv"), peer("10.20.30.8", name = "desk.lab", relayed = true))
        val expected = others.map { Device(null, it.name, it.addresses, null, it) }
        assertEquals(expected, devices(emptyList(), others, own))
        assertEquals(listOf(device(printer), device(nas)) + expected, devices(listOf(printer, nas), others, own))
    }

    /** A complete name for the browser comes from the list only. */
    @Test
    fun aPeerThatIsNotInTheListHasNoName() =
        assertNull(devices(emptyList(), listOf(peer("10.20.30.9", name = "tv.bok")), own).single().name)

    /** "A fixed name has no certificate, so nothing is said about a connection to it", and "nothing is missing". */
    @Test
    fun aFixedNameHasNoTunnel() {
        val fixed = Host(listOf("camera.bok"), null, listOf("10.20.30.5"), null)
        val peer = peer("10.20.30.5")
        val alone = devices(listOf(fixed), listOf(peer), own)
        assertEquals(device(fixed), alone.first())
        assertTrue("the connected device is missing: $alone", alone.any { it.peer == peer && it.certificate == "nas" })
        for (hosts in listOf(listOf(fixed, nas), listOf(nas, fixed))) {
            assertEquals(hosts.map { device(it, peer.takeIf { _ -> it == nas }) }, devices(hosts, listOf(peer), own))
        }
    }

    @Test
    fun ownDeviceIsMarked() {
        val phone = Host(listOf("phone.bok"), "phone", listOf("10.20.30.7", "2001:db8::7"), null)
        assertEquals(listOf(device(nas), device(phone, own = true)), devices(listOf(nas, phone), emptyList(), own))
        assertEquals(listOf(device(phone, own = true)), devices(listOf(phone), emptyList(), listOf("10.20.30.70", "2001:db8::7")))
        assertEquals(listOf(device(phone)), devices(listOf(phone), emptyList(), emptyList()))
        assertEquals("not the beginning of an address", listOf(device(phone)), devices(listOf(phone), emptyList(), listOf("10.20.30.70")))
    }

    /** The connection belongs to its successor. The old certificate still contains the address, section 15.5 of the library. */
    @Test
    fun aReplacedDeviceHasNoTunnel() {
        val backup = Host(emptyList(), "backup", listOf("10.20.30.5"), "replaced")
        val peer = peer("10.20.30.5")
        for (hosts in listOf(listOf(backup, nas), listOf(nas, backup))) {
            assertEquals(hosts.map { device(it, peer.takeIf { _ -> it == nas }) }, devices(hosts, listOf(peer), own))
        }
    }

    @Test
    fun aReplacedDeviceIsNotThisOne() {
        val phone = Host(listOf("phone.bok"), "phone", own, null)
        val before = Host(emptyList(), "old-phone", own, "replaced")
        for (hosts in listOf(listOf(before, phone), listOf(phone, before))) {
            assertEquals(hosts.map { device(it, own = it == phone) }, devices(hosts, emptyList(), own))
        }
    }

    /** Other problems do not mean that there is no tunnel. */
    @Test
    fun aDeviceWithoutANameCanBeConnected() {
        for (problem in listOf("expired", "characters", "reserved", "dots", "ambiguous", "future")) {
            val host = Host(emptyList(), "nas", listOf("10.20.30.5"), problem)
            assertEquals(problem, listOf(device(host, peer("10.20.30.5"))), devices(listOf(host), listOf(peer("10.20.30.5")), own))
        }
    }

    /** Status can contain a peer twice: a tunnel, and later a handshake in progress. It is connected then. */
    @Test
    fun aTunnelCountsMoreThanAHandshake() {
        val tunnel = peer("10.20.30.5")
        val handshake = peer("10.20.30.5", name = null, pending = true)
        for (peers in listOf(listOf(tunnel, handshake), listOf(handshake, tunnel))) {
            assertEquals("$peers", device(nas, tunnel), devices(listOf(nas), peers, own).first())
        }
        assertEquals(listOf(device(nas, handshake)), devices(listOf(nas), listOf(handshake), own))
    }

    /** What follows are the peers that are not among the devices. This one is, by its address. */
    @Test
    fun aHandshakeWithAConnectedDeviceIsNoOtherDevice() {
        val peers = listOf(peer("10.20.30.5"), peer("10.20.30.5", name = null, pending = true))
        assertEquals(1, devices(listOf(nas), peers, own).size)
    }

    // --- suggestedName

    /** What section 15.2 of the library calls a DNS name, here with one label. */
    private fun requireUsable(model: String): String {
        val name = suggestedName(model)
        val what = "\"${model.take(80)}\" gave \"$name\""
        assertTrue(what, Regex("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?").matches(name))
        return name
    }

    @Test
    fun suggestedNames() {
        val names = mapOf(
            "Pixel 8" to "pixel-8", "Pixel 8 Pro" to "pixel-8-pro", "SM-G991B" to "sm-g991b", "moto g(60)s" to "moto-g-60-s", "KB2003" to "kb2003",
            "2201117TG" to "2201117tg", "LG_H870" to "lg-h870",
        )
        for ((model, name) in names) assertEquals(model, name, requireUsable(model))
    }

    /** A name neither begins nor ends with a hyphen. */
    @Test
    fun noHyphenAtTheEdges() {
        assertEquals("galaxy-s10", requireUsable("Galaxy S10+"))
        assertEquals("a", requireUsable("  a  "))
        assertEquals("x-1", requireUsable("(x 1)"))
        assertEquals("x", requireUsable("\"x\"\n"))
    }

    @Test
    fun otherScripts() {
        val models = listOf(
            "Ger\u00e4t", "\u00dcber 5", "\u5c0f\u7c73 14", "\u5c0f\u7c73", "\u0422\u0435\u043b\u0435\u0444\u043e\u043d", "\u0647\u0627\u062a\u0641",
            "\u0665\u0666", "\uff21\uff22", "\uD83D\uDCF1", "\u212a", "\u00b2",
        )
        models.forEach(::requireUsableOrEmpty)
        for (model in listOf("\uD83D\uDCF1 phone", "stra\u00dfe", "a\u0301")) requireUsable(model)
    }

    /** The design does not say what is suggested if nothing usable is left. */
    private fun requireUsableOrEmpty(model: String) {
        if (suggestedName(model).isNotEmpty()) requireUsable(model)
    }

    @Test
    fun emptyModels() = listOf("", " ", "-", "---", "\n\t", "\u0000", "...").forEach(::requireUsableOrEmpty)

    /** "A form that can be used as a name": section 15.2 of the library reads a name of digits only as no DNS name. */
    @Test
    fun modelsOfDigits() {
        for (model in listOf("3310", "2014811", "\u5c0f\u7c73 14")) {
            val name = suggestedName(model)
            assertTrue("\"$model\" gave \"$name\"", name.any { it !in '0'..'9' })
        }
    }

    @Test
    fun atMost63Characters() {
        assertEquals("x".repeat(63), requireUsable("X".repeat(63)))
        assertEquals("x".repeat(63), requireUsable("X".repeat(64)))
        requireUsable("x".repeat(100_000))
        requireUsable("x ".repeat(500))
        // The hyphen would be the last of 63.
        requireUsable("x".repeat(62) + " yz")
        requireUsable(" ".repeat(100) + "x")
    }

    /** In Turkish, the small form of I has no dot. */
    @Test
    fun theLanguageOfTheDeviceDoesNotMatter() {
        val before = Locale.getDefault()
        try {
            for (language in listOf("tr-TR", "az-AZ", "lt-LT", "ar-EG", "en-US")) {
                Locale.setDefault(Locale.forLanguageTag(language))
                assertEquals(language, "pixel-i9", requireUsable("PIXEL I9"))
                requireUsable("P\u0130XEL")
                requireUsable("p\u0131xel")
            }
        } finally {
            Locale.setDefault(before)
        }
    }
}
