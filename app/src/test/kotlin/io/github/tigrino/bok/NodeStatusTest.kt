package io.github.tigrino.bok

import io.github.tigrino.bok.core.NodeStatus
import io.github.tigrino.bok.core.Peer
import io.github.tigrino.bok.core.interfaceOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sections 3 and 3.1: NodeStatus and interfaceOf. */
class NodeStatusTest {

    private fun running(peers: String): NodeStatus {
        val status = NodeStatus.parse("""{"state": "running", "peers": $peers}""")
        assertEquals("running", status.state)
        return status
    }

    private fun dropped(bok: String): Long {
        val status = NodeStatus.parse("""{"state": "running", "bok": $bok}""")
        assertEquals("running", status.state)
        return status.droppedForTime
    }

    private fun peer(lighthouse: Boolean, pending: Boolean) =
        Peer("x", listOf("10.20.30.1"), null, relayed = false, pending = pending, lighthouse = lighthouse)

    @Test
    fun exampleOfTheDesign() {
        val text = """
            {"state": "running", "reason": null, "bok": {"counters": {"bok.drop.time": 0}},
             "peers": [{"name": "lighthouse", "vpn_addrs": ["10.20.30.1"], "remote": "203.0.113.10:23817",
                        "relays": [], "pending": false, "lighthouse": true}]}
        """.trimIndent()
        val expected = NodeStatus(
            state = "running",
            peers = listOf(
                Peer(
                    name = "lighthouse",
                    addresses = listOf("10.20.30.1"),
                    remote = "203.0.113.10:23817",
                    relayed = false,
                    pending = false,
                    lighthouse = true,
                ),
            ),
            droppedForTime = 0,
        )
        assertEquals(expected, NodeStatus.parse(text))
        assertTrue(NodeStatus.parse(text).lighthouseReached)
    }

    @Test
    fun everyState() {
        for (state in listOf("stopped", "starting", "running", "stopping")) {
            assertEquals(NodeStatus(state, emptyList(), 0), NodeStatus.parse("""{"state": "$state"}"""))
        }
    }

    @Test
    fun nullFields() {
        val text = """{"state": "starting", "reason": null, "bok": null, "peers": null}"""
        assertEquals(NodeStatus("starting", emptyList(), 0), NodeStatus.parse(text))
    }

    @Test
    fun peerDuringTheFirstHandshake() {
        val peer = running(
            """[{"name": null, "vpn_addrs": ["10.20.30.9", "2001:db8::9"], "remote": null, "relays": [],
                "pending": true, "lighthouse": false}]""",
        ).peers.single()
        assertEquals(Peer(null, listOf("10.20.30.9", "2001:db8::9"), null, false, true, false), peer)
    }

    @Test
    fun peerIsRelayedIfThereAreRelays() {
        val peers = running(
            """[{"name": "a", "vpn_addrs": [], "relays": ["10.20.30.1"], "pending": false, "lighthouse": false},
                {"name": "b", "vpn_addrs": [], "relays": [], "pending": false, "lighthouse": false},
                {"name": "c", "vpn_addrs": [], "relays": null, "pending": false, "lighthouse": false},
                {"name": "d", "vpn_addrs": [], "pending": false, "lighthouse": false}]""",
        ).peers
        assertEquals(listOf("a", "b", "c", "d"), peers.map { it.name })
        assertEquals(listOf(true, false, false, false), peers.map { it.relayed })
    }

    @Test
    fun nameOfAPeerIsCleaned() {
        val peers = running("""[{"name": "a\nb"}, {"name": "a\u202eb"}, {"name": "${"x".repeat(600)}"}]""").peers
        assertEquals("a b", peers[0].name)
        assertEquals("a b", peers[1].name)
        assertTrue(peers[2].name!!.length <= 510)
    }

    @Test
    fun nothingButTheStateIsRequired() {
        val peer = running("[{}]").peers.single()
        assertNull(peer.name)
        assertNull(peer.remote)
        assertEquals(emptyList<String>(), peer.addresses)
        assertFalse(peer.relayed)
        assertFalse(peer.lighthouse)
    }

    @Test
    fun counterOfDrops() {
        assertEquals(17L, dropped("""{"counters": {"bok.drop.time": 17, "bok.drop.replay": 3}}"""))
        assertEquals(5_000_000_000L, dropped("""{"counters": {"bok.drop.time": 5000000000}}"""))
        assertEquals(0L, dropped("""{"counters": {"bok.drop.replay": 3}}"""))
        assertEquals(0L, dropped("""{"counters": {}}"""))
        assertEquals(0L, dropped("{}"))
        assertEquals(0L, dropped("null"))
    }

    @Test
    fun unknownFieldsAreIgnored() {
        val status = NodeStatus.parse("""{"state": "running", "future": [1], "peers": [{"name": "a", "future": {}}]}""")
        assertEquals("running", status.state)
        assertEquals("a", status.peers.single().name)
    }

    @Test
    fun unreadableTextCountsAsStopped() {
        assertEquals("stopped", NodeStatus.STOPPED.state)
        assertFalse(NodeStatus.STOPPED.lighthouseReached)
        val texts = listOf(
            "", " ", "null", "[]", "42", "{", "{}", "not JSON", """{"peers": []}""",
            """{"state": null}""", """{"state": 1}""", """{"state": ["running"]}""", """{"state": "running"""",
        )
        texts.forEach { assertEquals("<$it>", NodeStatus.STOPPED, NodeStatus.parse(it)) }
    }

    @Test
    fun wrongTypesNeverThrowAndNeverReachALighthouse() {
        val texts = listOf(
            """{"state": "running", "peers": "x"}""",
            """{"state": "running", "peers": {}}""",
            """{"state": "running", "peers": [1]}""",
            """{"state": "running", "peers": [null]}""",
            """{"state": "running", "peers": [{"vpn_addrs": 1}]}""",
            """{"state": "running", "peers": [{"relays": "x", "lighthouse": "maybe"}]}""",
            """{"state": "running", "bok": 1}""",
            """{"state": "running", "bok": {"counters": []}}""",
            """{"state": "running", "bok": {"counters": {"bok.drop.time": "x"}}}""",
        )
        texts.forEach { assertFalse(it, NodeStatus.parse(it).lighthouseReached) }
    }

    @Test
    fun lighthouseIsReachedIfNotPending() {
        fun reached(vararg peers: Peer) = NodeStatus("running", peers.toList(), 0).lighthouseReached
        assertFalse(reached())
        assertTrue(reached(peer(lighthouse = true, pending = false)))
        assertFalse(reached(peer(lighthouse = true, pending = true)))
        assertFalse(reached(peer(lighthouse = false, pending = false)))
        // Not the same peer.
        assertFalse(reached(peer(lighthouse = true, pending = true), peer(lighthouse = false, pending = false)))
        // One is enough.
        assertTrue(reached(peer(lighthouse = true, pending = true), peer(lighthouse = true, pending = false)))
    }

    @Test
    fun interfaceOfUnreadableTextIsNull() {
        listOf("", " ", "null", "[]", "{}", "{", "not JSON").forEach { assertNull("<$it>", interfaceOf(it)) }
    }
}
