package io.github.tigrino.bok

import io.github.tigrino.bok.core.CheckResult
import io.github.tigrino.bok.core.Health
import io.github.tigrino.bok.core.NodeStatus
import io.github.tigrino.bok.core.Prefix
import io.github.tigrino.bok.core.health
import io.github.tigrino.bok.core.mayBypassUnusedFamily
import io.github.tigrino.bok.core.network
import io.github.tigrino.bok.data.Network
import io.github.tigrino.bok.data.restartDelay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreTest {
    @Test
    fun prefixes() {
        assertEquals(Prefix("10.20.30.3", 24), Prefix.parse("10.20.30.3/24"))
        for (bad in listOf("", "10.20.30.3", "10.20.30.3/33", "10.20.30.3/x", "/24", "2001:db8::1/129", "10.0.0.0/-1")) {
            assertNull(bad, Prefix.parse(bad))
        }
        assertEquals(Prefix("10.20.30.0", 24), Prefix("10.20.30.3", 24).network())
        assertEquals(Prefix("10.16.0.0", 13), Prefix("10.20.255.3", 13).network())
        assertEquals(Prefix("0.0.0.0", 0), Prefix("192.0.2.1", 0).network())
        assertEquals(Prefix("192.0.2.1", 32), Prefix("192.0.2.1", 32).network())
        assertEquals(Prefix("2001:db8:0:0:0:0:0:0", 33), Prefix("2001:db8:7fff::1", 33).network())
    }

    @Test
    fun bypassEndsWithADefaultRoute() {
        assertTrue(mayBypassUnusedFamily(listOf(Prefix("192.0.2.0", 24))))
        assertFalse(mayBypassUnusedFamily(listOf(Prefix("0.0.0.0", 0))))
        assertFalse(mayBypassUnusedFamily(listOf(Prefix("0.0.0.0", 1), Prefix("128.0.0.0", 1))))
    }

    @Test
    fun checkResults() {
        val valid = CheckResult.parse(
            """{"networks":["10.20.30.3/24"],"unsafe_routes":[{"route":"192.0.2.0/24","new_field":1}],"mtu":1300,"new_field":1,
            "certificate":{"name":"phone","not_after":"2027-12-29T20:26:15Z"},"warnings":["w"],
            "dns":{"servers":["10.20.30.1"],"search_domains":["example.com"],"match_domains":[]}}"""
        ) as CheckResult.Valid
        assertEquals(listOf(Prefix("192.0.2.0", 24)), valid.routes)
        assertEquals(listOf("10.20.30.1"), valid.dns!!.servers)
        assertEquals(CheckResult.Invalid("keys", "no key"), CheckResult.parse("""{"code":"keys","error":"no key"}"""))
        for (bad in listOf("", "[]", "{}", """{"networks":["x"],"mtu":1,"certificate":{"name":"","not_after":""}}""")) {
            assertEquals("internal", (CheckResult.parse(bad) as CheckResult.Invalid).code)
        }
    }

    private fun status(pending: Boolean, drops: Long = 0) = NodeStatus.parse(
        """{"state":"running","bok":{"counters":{"bok.drop.time":$drops}},"peers":[
        {"name":"l","vpn_addrs":["10.20.30.1"],"remote":null,"relays":[],"pending":$pending,"lighthouse":true}]}"""
    )

    @Test
    fun statusOfTheLibrary() {
        val stopped = NodeStatus.parse("""{"state":"stopped","reason":"x","bok":null,"peers":[]}""")
        assertEquals(NodeStatus.STOPPED, stopped)
        val peer = NodeStatus.parse(
            """{"state":"running","peers":[{"name":null,"vpn_addrs":["10.20.30.2"],"remote":null,"relays":["10.20.30.1"],
            "pending":true,"lighthouse":false}]}"""
        ).peers.single()
        assertNull(peer.name)
        assertNull(peer.remote)
        assertTrue(peer.relayed && peer.pending)
    }

    @Test
    fun healthNamesTheCause() {
        assertEquals(Health.OFF, health(NodeStatus.parse("""{"state":"stopped"}"""), true, 0, 0))
        assertEquals(Health.OFF, health(NodeStatus.parse("garbage"), true, 0, 0))
        assertEquals(Health.CONNECTED, health(status(false), true, 0, 0))
        assertEquals(Health.NO_NETWORK, health(status(false), false, 99, 0))
        assertEquals(Health.CONNECTING, health(status(true, 50), true, 14, 0))
        assertEquals(Health.NO_LIGHTHOUSE, health(status(true), true, 15, 0))
        assertEquals(Health.NO_LIGHTHOUSE, health(status(true, 55), true, 60, 50))
        assertEquals(Health.WRONG_CLOCK, health(status(true, 61), true, 60, 50))
    }

    @Test
    fun restartsAreLimited() {
        val now = 100 * 60_000L
        assertEquals(listOf(0L, 750L, 3750L, 15750L, 63750L, null), (0..5).map { n -> restartDelay(List(n) { now - 1000 }, now) })
        assertEquals(0L, restartDelay(List(5) { now - 10 * 60_000 }, now))
        assertEquals("a clock that was set back", 0L, restartDelay(List(5) { now + 1000 }, now))
    }

    @Test
    fun networksKeepTheirContent() {
        val pki = Network.pki("CA", "", "KEY")
        val n = Network("id", "Home \"1\"", "bok: {}\n", "bok1:x", pki, setOf("b", "a"))
        val copy = Network.fromJson("id", n.toJson())
        assertEquals(n.toJson(), copy.toJson())
        assertEquals(setOf("a", "b"), copy.excludedApps)
        assertFalse("cert" in pki!!)
        assertNull(Network.pki(" ", "", "\n"))
        assertNull(Network.fromJson("id", Network("id", "n", "c", "k", null).toJson()).pki)
        assertEquals("Network(id)", n.toString())
    }
}
