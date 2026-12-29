package io.github.tigrino.bok

import io.github.tigrino.bok.core.Health
import io.github.tigrino.bok.core.HealthTracker
import io.github.tigrino.bok.core.NodeStatus
import io.github.tigrino.bok.core.Peer
import org.junit.Assert.assertEquals
import org.junit.Test

/** Section 7: HealthTracker. All times are relative to a start that is not zero. */
class HealthTrackerTest {

    private val tracker = HealthTracker()
    private val wifi: Long = 101
    private val mobile: Long = 102

    private fun status(state: String, reached: Boolean = false, dropped: Long = 0): NodeStatus {
        val lighthouse = Peer(
            name = "lighthouse",
            addresses = listOf("10.20.30.1"),
            remote = "203.0.113.10:23817",
            relayed = false,
            pending = !reached,
            lighthouse = true,
        )
        return NodeStatus(state, listOf(lighthouse), dropped)
    }

    private fun expect(
        expected: Health,
        at: Long,
        state: String = "running",
        reached: Boolean = false,
        dropped: Long = 0,
        network: Long? = wifi,
    ) = assertEquals("at $at", expected, tracker.update(status(state, reached, dropped), network, 7_000_000L + at))

    // The rows of the table

    @Test
    fun stoppedAndStoppingAreOff() {
        expect(Health.OFF, 0, state = "stopped")
        expect(Health.OFF, 60_000, state = "stopped")
        expect(Health.CONNECTING, 61_000)
        expect(Health.OFF, 62_000, state = "stopping")
        expect(Health.OFF, 90_000, state = "stopping")
    }

    @Test
    fun noNetwork() {
        expect(Health.NO_NETWORK, 0, network = null)
        expect(Health.NO_NETWORK, 60_000, network = null)
    }

    @Test
    fun startingIsConnectingForAnyTime() {
        expect(Health.CONNECTING, 0, state = "starting")
        expect(Health.CONNECTING, 15_000, state = "starting")
        expect(Health.CONNECTING, 600_000, state = "starting")
    }

    @Test
    fun reachedLighthouseIsConnected() {
        expect(Health.CONNECTED, 0, reached = true)
        expect(Health.CONNECTED, 600_000, reached = true)
    }

    @Test
    fun connectingForLessThanFifteenSeconds() {
        expect(Health.CONNECTING, 0)
        expect(Health.CONNECTING, 14_999)
        expect(Health.NO_LIGHTHOUSE, 15_000)
    }

    @Test
    fun updatesInBetweenDoNotExtendTheTime() {
        for (second in 0L..14L) expect(Health.CONNECTING, second * 1000)
        for (second in 15L..40L) expect(Health.NO_LIGHTHOUSE, second * 1000)
    }

    @Test
    fun moreThanTenDropsAreAWrongClock() {
        expect(Health.CONNECTING, 0)
        expect(Health.NO_LIGHTHOUSE, 15_000, dropped = 10)
        expect(Health.WRONG_CLOCK, 15_001, dropped = 11)
        expect(Health.WRONG_CLOCK, 60_000, dropped = 500)
    }

    // The order of the rows

    @Test
    fun offComesBeforeEverything() {
        expect(Health.OFF, 0, state = "stopped", network = null, reached = true, dropped = 100)
        expect(Health.OFF, 1_000, state = "stopping", network = null, reached = true, dropped = 200)
        expect(Health.OFF, 2_000, state = "stopping", reached = true)
    }

    @Test
    fun noNetworkComesBeforeStartingAndConnected() {
        expect(Health.NO_NETWORK, 0, state = "starting", network = null)
        expect(Health.NO_NETWORK, 1_000, reached = true, network = null)
        expect(Health.NO_NETWORK, 60_000, dropped = 100, network = null)
    }

    @Test
    fun startingComesBeforeConnected() {
        expect(Health.CONNECTING, 0, state = "starting", reached = true)
    }

    @Test
    fun connectedComesBeforeDrops() {
        expect(Health.CONNECTING, 0)
        expect(Health.CONNECTED, 20_000, reached = true, dropped = 1000)
    }

    @Test
    fun fifteenSecondsComeBeforeDrops() {
        expect(Health.CONNECTING, 0)
        expect(Health.CONNECTING, 14_999, dropped = 1000)
        expect(Health.WRONG_CLOCK, 15_000, dropped = 1000)
    }

    // The reference: the node was first seen as not stopped

    @Test
    fun referenceIsTheStartAndNotTheEndOfStarting() {
        expect(Health.CONNECTING, 0, state = "starting")
        expect(Health.CONNECTING, 14_999)
        expect(Health.NO_LIGHTHOUSE, 15_000)
    }

    @Test
    fun referenceIsNotTheTimeOfAStoppedNode() {
        expect(Health.OFF, 0, state = "stopped")
        expect(Health.CONNECTING, 50_000)
        expect(Health.CONNECTING, 64_999)
        expect(Health.NO_LIGHTHOUSE, 65_000)
    }

    @Test
    fun secondStartIsANewReference() {
        expect(Health.CONNECTING, 0)
        expect(Health.WRONG_CLOCK, 20_000, dropped = 50)
        expect(Health.OFF, 21_000, state = "stopped")
        expect(Health.CONNECTING, 22_000)
        expect(Health.CONNECTING, 36_999)
        expect(Health.NO_LIGHTHOUSE, 37_000, dropped = 10)
        expect(Health.WRONG_CLOCK, 38_000, dropped = 11)
    }

    @Test
    fun dropsBeforeTheFirstLookDoNotCount() {
        expect(Health.CONNECTING, 0, dropped = 100)
        expect(Health.NO_LIGHTHOUSE, 15_000, dropped = 110)
        expect(Health.WRONG_CLOCK, 16_000, dropped = 111)
    }

    // The reference: a lighthouse was reached

    @Test
    fun lighthouseLostStartsTheTimeAgain() {
        expect(Health.CONNECTING, 0)
        expect(Health.CONNECTED, 40_000, reached = true)
        expect(Health.CONNECTING, 54_999)
        expect(Health.NO_LIGHTHOUSE, 55_000)
    }

    @Test
    fun dropsBeforeALighthouseWasReachedDoNotCount() {
        expect(Health.CONNECTING, 0)
        expect(Health.CONNECTED, 40_000, reached = true, dropped = 100)
        expect(Health.NO_LIGHTHOUSE, 55_000, dropped = 110)
        expect(Health.WRONG_CLOCK, 56_000, dropped = 111)
    }

    // The reference: the network changed

    @Test
    fun anotherNetworkStartsTheTimeAgain() {
        expect(Health.CONNECTING, 0)
        expect(Health.NO_LIGHTHOUSE, 20_000)
        expect(Health.CONNECTING, 21_000, network = mobile)
        expect(Health.CONNECTING, 35_999, network = mobile)
        expect(Health.NO_LIGHTHOUSE, 36_000, network = mobile)
    }

    @Test
    fun dropsBeforeAnotherNetworkDoNotCount() {
        expect(Health.CONNECTING, 0)
        expect(Health.WRONG_CLOCK, 20_000, dropped = 90)
        expect(Health.CONNECTING, 21_000, dropped = 100, network = mobile)
        expect(Health.NO_LIGHTHOUSE, 36_000, dropped = 110, network = mobile)
        expect(Health.WRONG_CLOCK, 37_000, dropped = 111, network = mobile)
    }

    @Test
    fun networkThatComesBackStartsTheTimeAgain() {
        expect(Health.CONNECTING, 0)
        expect(Health.NO_NETWORK, 20_000, network = null)
        expect(Health.CONNECTING, 40_000)
        expect(Health.CONNECTING, 54_999)
        expect(Health.NO_LIGHTHOUSE, 55_000)
    }

    @Test
    fun networkChangeKeepsAReachedLighthouse() {
        expect(Health.CONNECTED, 0, reached = true)
        expect(Health.CONNECTED, 20_000, reached = true, network = mobile)
    }

    // The reference: the counter of drops fell

    @Test
    fun fallingCounterStartsTheTimeAgain() {
        expect(Health.CONNECTING, 0, dropped = 100)
        expect(Health.NO_LIGHTHOUSE, 20_000, dropped = 100)
        expect(Health.CONNECTING, 21_000, dropped = 5)
        expect(Health.CONNECTING, 35_999, dropped = 15)
        expect(Health.NO_LIGHTHOUSE, 36_000, dropped = 15)
        expect(Health.WRONG_CLOCK, 37_000, dropped = 16)
    }

    @Test
    fun latestReferenceCounts() {
        expect(Health.CONNECTING, 0)
        expect(Health.CONNECTED, 5_000, reached = true)
        expect(Health.CONNECTING, 10_000, network = mobile)
        expect(Health.CONNECTING, 24_999, network = mobile)
        expect(Health.NO_LIGHTHOUSE, 25_000, network = mobile)
    }

    @Test
    fun trackersAreIndependent() {
        expect(Health.CONNECTING, 0)
        expect(Health.NO_LIGHTHOUSE, 20_000)
        assertEquals(Health.CONNECTING, HealthTracker().update(status("running"), wifi, 7_020_000L))
    }
}
