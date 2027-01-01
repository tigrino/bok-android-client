package net.tigr.bok

import net.tigr.bok.core.NetworkChanges
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

/** Section 5.4: when the library is told about the network below the VPN. */
class NetworkChangesTest {

    private val changes = NetworkChanges()

    // Like those of Android: the number of the network is in the upper half, the lower half is always the same.
    private val wifi = handle(100)
    private val mobile = handle(101)
    private val otherWifi = handle(102)

    private val wifi4 = "192.0.2.10"
    private val wifi6 = "2001:db8:1::10"
    private val mobile4 = "198.51.100.20"
    private val mobile6 = "2001:db8:2::20"
    private val local4 = "169.254.7.7"
    private val local6 = "fe80::7"

    private fun handle(number: Long) = (number shl 32) or 0xcafed00dL

    private fun addresses(vararg texts: String): List<InetAddress> = texts.map { InetAddress.getByName(it) }

    private fun look(network: Long?, vararg texts: String) = changes.look(network, addresses(*texts))

    /** One look after the other, each with the answer that it must get. */
    private fun expectLooks(vararg looks: Triple<Long?, List<String>, Boolean>) {
        for ((number, step) in looks.withIndex()) {
            val (network, texts, expected) = step
            assertEquals("look $number: $network $texts", expected, look(network, *texts.toTypedArray()))
        }
    }

    // Each condition

    @Test
    fun theFirstNetworkCounts() {
        assertTrue(look(wifi, wifi4))
    }

    @Test
    fun theSameAgainIsNoChange() {
        look(wifi, wifi4, wifi6)
        repeat(5) { assertFalse("look $it", look(wifi, wifi4, wifi6)) }
    }

    @Test
    fun anotherNetworkCounts() {
        look(wifi, wifi4)
        assertTrue(look(mobile, mobile4))
        assertFalse(look(mobile, mobile4))
    }

    /** Many networks give a device the same address. */
    @Test
    fun anotherNetworkWithTheSameAddressesCounts() {
        look(wifi, wifi4, wifi6)
        assertTrue(look(otherWifi, wifi4, wifi6))
        assertFalse(look(otherWifi, wifi4, wifi6))
    }

    @Test
    fun noNetworkIsNeverToldToTheLibrary() {
        repeat(3) { assertFalse("before the first network, look $it", look(null)) }
        assertTrue(look(wifi, wifi4))
        repeat(3) { assertFalse("after the network, look $it", look(null)) }
    }

    @Test
    fun theFirstNetworkCountsAfterLooksWithoutOne() {
        look(null)
        look(null)
        assertTrue(look(wifi, wifi4))
        assertFalse(look(wifi, wifi4))
    }

    @Test
    fun theSameNetworkCountsAfterATimeWithoutAny() {
        look(wifi, wifi4)
        look(null)
        assertTrue(look(wifi, wifi4))
        assertFalse(look(wifi, wifi4))
    }

    /** Without a network, its addresses say nothing. */
    @Test
    fun addressesWithoutANetworkAreNoNetwork() {
        assertFalse(look(null, wifi4))
        assertTrue(look(wifi, wifi4))
        assertFalse(look(null, wifi4))
        assertFalse(look(null, mobile4))
        assertTrue(look(wifi, wifi4))
    }

    // Addresses

    @Test
    fun anotherAddressCounts() {
        look(wifi, wifi4)
        assertTrue(look(wifi, "192.0.2.11"))
        assertFalse(look(wifi, "192.0.2.11"))
        assertTrue("the former address is another one again", look(wifi, wifi4))
    }

    @Test
    fun anAddedAddressCounts() {
        look(wifi, wifi4)
        assertTrue(look(wifi, wifi4, wifi6))
        assertFalse(look(wifi, wifi4, wifi6))
        assertTrue(look(wifi, wifi4, wifi6, "2001:db8:1::11"))
    }

    @Test
    fun aRemovedAddressCounts() {
        look(wifi, wifi4, wifi6)
        assertTrue(look(wifi, wifi4))
        assertFalse(look(wifi, wifi4))
    }

    /** The number of the addresses stays the same. */
    @Test
    fun oneOfSeveralAddressesIsReplaced() {
        look(wifi, wifi4, wifi6)
        assertTrue(look(wifi, wifi4, "2001:db8:1::11"))
        assertTrue(look(wifi, "192.0.2.11", "2001:db8:1::11"))
    }

    @Test
    fun theOrderDoesNotMatter() {
        look(wifi, wifi4, wifi6, "192.0.2.11")
        assertFalse(look(wifi, "192.0.2.11", wifi4, wifi6))
        assertFalse(look(wifi, wifi6, "192.0.2.11", wifi4))
    }

    @Test
    fun duplicatesDoNotMatter() {
        look(wifi, wifi4, wifi6)
        assertFalse(look(wifi, wifi4, wifi6, wifi4))
        assertFalse(look(wifi, wifi6, wifi6, wifi4))
        assertFalse(look(wifi, wifi4, wifi6))
        // As many entries as before, but one address less.
        assertTrue(look(wifi, wifi4, wifi4))
    }

    /** The same address in another way of writing, in another kind of collection, or with the name of a host. */
    @Test
    fun onlyTheAddressItselfMatters() {
        look(wifi, wifi4, wifi6)
        assertFalse(look(wifi, wifi4, "2001:0DB8:0001:0000:0000:0000:0000:0010"))
        assertFalse(changes.look(wifi, addresses(wifi4, wifi6).toSet()))
        assertFalse(changes.look(wifi, ArrayDeque(addresses(wifi6, wifi4))))
        assertFalse(changes.look(wifi, addresses(wifi4, wifi6).map { InetAddress.getByAddress("host.example", it.address) }))
    }

    /** A look is compared with what the last one has found, not with what has become of its collection. */
    @Test
    fun aLaterChangeOfTheCollectionIsNoticed() {
        val present = addresses(wifi4).toMutableList()
        assertTrue(changes.look(wifi, present))
        present += addresses(wifi6)
        assertTrue(changes.look(wifi, present))
        present.clear()
        assertFalse(changes.look(wifi, present))
        present += addresses(wifi4, wifi6)
        assertTrue(changes.look(wifi, present))
    }

    /** Private addresses are not link-local. */
    @Test
    fun privateAddressesCount() {
        assertTrue(look(wifi, "10.20.30.40"))
        assertTrue(look(wifi, "10.20.30.41"))
        assertFalse(look(wifi, "10.20.30.41"))
    }

    // Link-local addresses

    @Test
    fun linkLocalAddressesAreIgnored() {
        look(wifi, wifi4)
        for (local in listOf(listOf(local6), listOf(local4), listOf(local4, local6), listOf("fe80::8"), listOf("febf::1", "169.254.255.1"), emptyList())) {
            assertFalse("with $local", look(wifi, *local.toTypedArray(), wifi4))
        }
        assertTrue("another address beside a link-local one", look(wifi, local6, "192.0.2.11"))
    }

    @Test
    fun aNetworkWithOnlyLinkLocalAddressesIsNone() {
        for (local in listOf(listOf(local4), listOf(local6), listOf(local4, local6))) {
            val changes = NetworkChanges()
            fun look(vararg texts: String) = changes.look(wifi, addresses(*texts))
            val own = local.toTypedArray()
            assertFalse("$local first", look(*own))
            assertFalse("$local again", look(*own))
            assertTrue("the first real address after $local", look(*own, wifi4))
            assertFalse("$local after a network", look(*own))
            assertTrue("the same address after a time with only $local", look(*own, wifi4))
            assertFalse(look(*own, wifi4))
        }
    }

    @Test
    fun aNetworkWithoutAddressesIsNone() {
        assertFalse(look(wifi))
        assertTrue(look(wifi, wifi4))
        assertFalse(look(wifi))
        assertFalse(look(wifi))
        assertTrue("the same address after a time without any", look(wifi, wifi4))
    }

    /** The former network is back after one that could not be used. */
    @Test
    fun anotherNetworkWithoutAddressesIsATimeWithoutAny() {
        look(wifi, wifi4)
        assertFalse(look(mobile))
        assertTrue(look(wifi, wifi4))
        assertFalse(look(mobile, local6))
        assertTrue(look(mobile, local6, mobile6))
    }

    // What happens on a device

    @Test
    fun fromWifiToMobileData() = expectLooks(
        Triple(wifi, listOf(local6, wifi4, wifi6), true),
        Triple(wifi, listOf(local6, wifi4, wifi6), false),  // after 30 seconds
        Triple(mobile, listOf(mobile4, mobile6), true),
        Triple(mobile, listOf(mobile4, mobile6), false),    // a second later
        Triple(mobile, listOf(mobile6, mobile4), false),    // after 30 seconds
    )

    @Test
    fun aGapBetweenWifiAndMobileData() = expectLooks(
        Triple(wifi, listOf(local6, wifi4), true),
        Triple(null, emptyList(), false),
        Triple(null, emptyList(), false),
        Triple(mobile, emptyList(), false),
        Triple(mobile, listOf(mobile4), true),
        Triple(mobile, listOf(mobile4), false),
    )

    @Test
    fun aNewNetworkGetsItsAddressesOneAfterTheOther() = expectLooks(
        Triple(mobile, listOf(mobile4), true),
        Triple(wifi, listOf(local6), false),
        Triple(wifi, listOf(local6, wifi4), true),
        Triple(wifi, listOf(local6, wifi4), false),
        Triple(wifi, listOf(local6, wifi4, wifi6), true),
        Triple(wifi, listOf(local6, wifi4, wifi6), false),
        Triple(wifi, listOf(local6, wifi4, wifi6, "2001:db8:1::abcd"), true),  // a temporary address
        Triple(wifi, listOf(local6, wifi4, "2001:db8:1::abcd", wifi6), false),
    )

    /** Every change that a look has seen counts, also the way back. */
    @Test
    fun quicklyBackAndForth() {
        look(wifi, wifi4)
        repeat(3) {
            assertTrue("to mobile data, $it", look(mobile, mobile4))
            assertTrue("back, $it", look(wifi, wifi4))
        }
        assertFalse(look(wifi, wifi4))
    }

    /** Flight mode, or a WLAN that is switched off and on again. Android gives it another number. */
    @Test
    fun offAndOnAgain() = expectLooks(
        Triple(wifi, listOf(wifi4, wifi6), true),
        Triple(null, emptyList(), false),
        Triple(otherWifi, listOf(local6), false),
        Triple(otherWifi, listOf(wifi4, local6), true),
        Triple(otherWifi, listOf(wifi4, wifi6, local6), true),
        Triple(otherWifi, listOf(wifi4, wifi6, local6), false),
    )

    /** Each service starts without a memory of the former one. */
    @Test
    fun eachObjectHasAMemoryOfItsOwn() {
        look(wifi, wifi4)
        assertTrue(NetworkChanges().look(wifi, addresses(wifi4)))
        assertFalse(look(wifi, wifi4))
    }
}
