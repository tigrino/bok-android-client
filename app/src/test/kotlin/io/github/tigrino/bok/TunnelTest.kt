package io.github.tigrino.bok

import io.github.tigrino.bok.core.CheckResult
import io.github.tigrino.bok.core.Prefix
import io.github.tigrino.bok.core.isFullTunnel
import io.github.tigrino.bok.core.mtuTooSmall
import io.github.tigrino.bok.core.tunRoutes
import io.github.tigrino.bok.core.uncovered
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Section 5.2: routes, MTU and DNS servers of the tun device. */
class TunnelTest {

    private fun prefixes(vararg texts: String): List<Prefix> =
        texts.map { Prefix(it.substringBefore('/'), it.substringAfter('/').toInt()) }

    private fun full(vararg routes: String) = isFullTunnel(prefixes(*routes))

    private fun routes(networks: List<Prefix>, routes: List<Prefix>, vararg expected: String) =
        assertEquals(prefixes(*expected), tunRoutes(networks, routes))

    private val network = prefixes("10.20.30.3/24")

    /** Routes for all IPv4 addresses except those in the given blocks (address, length). */
    private fun allExcept(blocks: List<Pair<Long, Int>>, address: Long = 0L, length: Int = 0): List<Prefix> {
        fun covers(outer: Long, outerLength: Int, inner: Long): Boolean =
            ((outer xor inner) shr (32 - outerLength)) == 0L
        if (blocks.any { it.second <= length && covers(it.first, it.second, address) }) return emptyList()
        if (blocks.none { it.second > length && covers(address, length, it.first) }) {
            val text = listOf(24, 16, 8, 0).joinToString(".") { ((address shr it) and 255L).toString() }
            return listOf(Prefix(text, length))
        }
        val half = 1L shl (31 - length)
        return allExcept(blocks, address, length + 1) + allExcept(blocks, address + half, length + 1)
    }

    @Test
    fun moreThanHalfOfIpv4IsAFullTunnel() {
        assertTrue(full("0.0.0.0/0"))
        assertTrue(full("0.0.0.0/1", "128.0.0.0/1"))
        assertTrue(full("0.0.0.0/2", "64.0.0.0/2", "128.0.0.0/2", "192.0.0.0/2"))
        assertTrue(full("0.0.0.0/1", "128.0.0.0/2"))
        assertTrue(full("192.0.2.0/24", "2001:db8::/32", "0.0.0.0/0"))
        // One address more than half.
        assertTrue(full("0.0.0.0/1", "192.0.2.1/32"))
    }

    @Test
    fun everythingExceptPrivateNetworksIsAFullTunnel() {
        // The private blocks with the lengths 8, 12 and 16.
        val routes = allExcept(listOf(0x0A000000L to 8, 0xAC100000L to 12, 0xC0A80000L to 16))
        assertTrue("${routes.size}", routes.size > 20)
        assertTrue(isFullTunnel(routes))
        assertEquals(Prefix("::", 0), tunRoutes(network, routes).last())
    }

    @Test
    fun halfOfIpv4IsNoFullTunnel() {
        assertFalse(full())
        assertFalse(full("0.0.0.0/1"))
        assertFalse(full("128.0.0.0/1"))
        assertFalse(full("0.0.0.0/2", "192.0.0.0/2"))
        assertFalse(full("202.0.0.0/7", "192.0.2.0/24", "198.51.100.1/32"))
    }

    @Test
    fun overlappingRoutesCountOnce() {
        assertFalse(full("0.0.0.0/1", "0.0.0.0/1", "0.0.0.0/2", "64.0.0.0/2", "10.20.30.0/24"))
        assertFalse(full("10.20.30.0/24", "0.0.0.0/2", "0.0.0.0/1"))
        assertFalse(full("2000::/4", "2000::/4", "2001:db8::/32"))
    }

    @Test
    fun moreThanHalfOfPublicIpv6IsAFullTunnel() {
        assertTrue(full("::/0"))
        assertTrue(full("::/1", "8000::/1"))
        assertTrue(full("2000::/3"))
        assertTrue(full("2000::/4", "3000::/4"))
        assertTrue(full("2000::/4", "3000::/5"))
        assertTrue(full("2000::/4", "3000::/128"))
    }

    @Test
    fun otherIpv6RoutesAreNoFullTunnel() {
        assertFalse(full("2000::/4"))
        assertFalse(full("3000::/4"))
        assertFalse(full("fc00::/7"))
        assertFalse(full("8000::/1"))
        assertFalse(full("2001:db8::/32"))
        // Addresses outside 2000::/3 do not add up with those inside.
        assertFalse(full("2000::/4", "4000::/2", "8000::/1"))
    }

    @Test
    fun familiesAreNotAddedUp() {
        assertFalse(full("0.0.0.0/1", "2000::/4"))
    }

    @Test
    fun networksComeFirstWithoutHostBits() {
        routes(network, emptyList(), "10.20.30.0/24")
        routes(
            prefixes("10.20.30.3/24", "2001:db8::3/64"),
            prefixes("198.51.100.7/24", "192.0.2.0/24"),
            "10.20.30.0/24", "2001:db8::/64", "198.51.100.0/24", "192.0.2.0/24",
        )
    }

    @Test
    fun duplicatesAreRemoved() {
        routes(
            prefixes("10.20.30.3/24", "10.20.30.4/24"),
            prefixes("192.0.2.5/24", "10.20.30.0/24", "192.0.2.9/24"),
            "10.20.30.0/24", "192.0.2.0/24",
        )
    }

    @Test
    fun sameAddressWithAnotherLengthIsNoDuplicate() {
        routes(network, prefixes("10.20.30.0/25", "10.20.30.0/23"), "10.20.30.0/24", "10.20.30.0/25", "10.20.30.0/23")
    }

    @Test
    fun fullIpv4AddsDefaultRouteOfIpv6AtTheEnd() {
        routes(network, prefixes("0.0.0.0/0", "192.0.2.0/24"), "10.20.30.0/24", "0.0.0.0/0", "192.0.2.0/24", "::/0")
        routes(network, prefixes("0.0.0.0/1", "128.0.0.0/1"), "10.20.30.0/24", "0.0.0.0/1", "128.0.0.0/1", "::/0")
    }

    @Test
    fun fullIpv6AddsDefaultRouteOfIpv4AtTheEnd() {
        routes(network, prefixes("::/0", "192.0.2.0/24"), "10.20.30.0/24", "::/0", "192.0.2.0/24", "0.0.0.0/0")
        routes(network, prefixes("2000::/3"), "10.20.30.0/24", "2000::/3", "0.0.0.0/0")
    }

    @Test
    fun smallRoutesOfTheOtherFamilyDoNotCount() {
        routes(network, prefixes("0.0.0.0/0", "2001:db8::/32"), "10.20.30.0/24", "0.0.0.0/0", "2001:db8::/32", "::/0")
    }

    @Test
    fun nothingIsAddedIfBothFamiliesAreFull() {
        routes(network, prefixes("0.0.0.0/0", "::/0"), "10.20.30.0/24", "0.0.0.0/0", "::/0")
        routes(network, prefixes("2000::/3", "0.0.0.0/0"), "10.20.30.0/24", "2000::/3", "0.0.0.0/0")
    }

    @Test
    fun nothingIsAddedWithoutAFullTunnel() {
        routes(network, prefixes("128.0.0.0/1"), "10.20.30.0/24", "128.0.0.0/1")
        routes(network, prefixes("fc00::/7"), "10.20.30.0/24", "fc00::/7")
    }

    // MTU

    private fun tooSmall(mtu: Int, vararg routes: String) = mtuTooSmall(
        CheckResult.Valid(network, prefixes(*routes), mtu, "phone", "2027-12-01T00:00:00Z", null, emptyList()),
    )

    @Test
    fun fullTunnelNeedsAnMtuOf1280() {
        assertTrue(tooSmall(1279, "0.0.0.0/0"))
        assertTrue(tooSmall(576, "0.0.0.0/1", "128.0.0.0/1"))
        assertTrue(tooSmall(1279, "::/0"))
        assertFalse(tooSmall(1280, "0.0.0.0/0"))
        assertFalse(tooSmall(1280, "::/0"))
    }

    @Test
    fun otherNetworksMayHaveASmallerMtu() {
        assertFalse(tooSmall(1279))
        assertFalse(tooSmall(576, "192.0.2.0/24", "128.0.0.0/1"))
    }

    // DNS servers outside the routes

    private fun outside(servers: List<String>, vararg routes: String) = uncovered(servers, prefixes(*routes))

    @Test
    fun serversOutsideAllRoutesAreFound() {
        val servers = listOf("192.0.2.53", "10.20.30.53", "2001:db8::53", "198.51.100.53")
        assertEquals(servers, outside(servers))
        assertEquals(listOf("192.0.2.53", "2001:db8::53", "198.51.100.53"), outside(servers, "10.20.30.0/24"))
        assertEquals(
            listOf("192.0.2.53"),
            outside(servers, "10.20.30.0/24", "2001:db8::/64", "198.51.100.0/24"),
        )
        assertEquals(emptyList<String>(), outside(servers, "0.0.0.0/0", "::/0"))
        assertEquals(emptyList<String>(), outside(emptyList(), "10.20.30.0/24"))
    }

    @Test
    fun routesCoverOnlyTheirOwnFamily() {
        val servers = listOf("192.0.2.53", "2001:db8::53")
        assertEquals(listOf("2001:db8::53"), outside(servers, "0.0.0.0/0"))
        assertEquals(listOf("192.0.2.53"), outside(servers, "::/0"))
    }

    @Test
    fun edgesOfARoute() {
        val servers = listOf("192.0.2.127", "192.0.2.128", "192.0.2.191", "192.0.2.192")
        assertEquals(listOf("192.0.2.127", "192.0.2.192"), outside(servers, "192.0.2.128/26"))
        assertEquals(listOf("192.0.2.127", "192.0.2.191", "192.0.2.192"), outside(servers, "192.0.2.128/32"))
        assertEquals(
            listOf("2001:db8:0:1::"),
            outside(listOf("2001:db8::", "2001:DB8:0:0:ffff:ffff:ffff:ffff", "2001:db8:0:1::"), "2001:db8::/64"),
        )
    }
}
