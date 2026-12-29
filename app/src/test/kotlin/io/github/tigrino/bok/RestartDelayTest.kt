package io.github.tigrino.bok

import io.github.tigrino.bok.data.restartDelay
import org.junit.Assert.assertEquals
import org.junit.Test

/** Section 6: waiting time before the VPN starts again. */
class RestartDelayTest {

    private val now = 1_800_000_000_000L
    private val tenMinutes = 600_000L

    private fun crashes(count: Int) = List(count) { now - 1000L * (count - it) }

    @Test
    fun delayGrowsWithTheNumberOfCrashes() {
        assertEquals(0L, restartDelay(crashes(0), now))
        assertEquals(1_000L, restartDelay(crashes(1), now))
        assertEquals(5_000L, restartDelay(crashes(2), now))
        assertEquals(30_000L, restartDelay(crashes(3), now))
        assertEquals(60_000L, restartDelay(crashes(4), now))
    }

    @Test
    fun fiveOrMoreCrashesAreTheLimit() {
        assertEquals(null, restartDelay(crashes(5), now))
        assertEquals(null, restartDelay(crashes(6), now))
        assertEquals(null, restartDelay(crashes(100), now))
    }

    @Test
    fun crashExactlyTenMinutesAgoDoesNotCount() {
        assertEquals(0L, restartDelay(listOf(now - tenMinutes), now))
        assertEquals(1_000L, restartDelay(listOf(now - tenMinutes + 1), now))
        assertEquals(0L, restartDelay(listOf(now - tenMinutes - 1), now))
    }

    @Test
    fun timesInTheFutureDoNotCount() {
        assertEquals(0L, restartDelay(listOf(now + 1), now))
        assertEquals(1_000L, restartDelay(listOf(now), now))
        assertEquals(0L, restartDelay(List(10) { now + 1_000L * (it + 1) }, now))
    }

    @Test
    fun onlyTheCrashesThatCountAreCounted() {
        val mixed = listOf(now + 5, now - 10, now - tenMinutes, now - 20, now - 2 * tenMinutes, 0L)
        assertEquals(5_000L, restartDelay(mixed, now))
        assertEquals(60_000L, restartDelay(crashes(4) + List(5) { now - tenMinutes }, now))
    }
}
