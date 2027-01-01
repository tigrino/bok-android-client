package net.tigr.bok

import net.tigr.bok.core.Candidate
import net.tigr.bok.core.Medium
import net.tigr.bok.core.bestNetwork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Section 5.4: the network below the VPN if Android does not name it. */
class BestNetworkTest {

    private val bestFirst = listOf(Medium.ETHERNET, Medium.WIFI, Medium.OTHER, Medium.MOBILE)

    private fun checked(network: Long, medium: Medium) = Candidate(network, validated = true, medium = medium)

    private fun unchecked(network: Long, medium: Medium) = Candidate(network, validated = false, medium = medium)

    private fun expect(network: Long, vararg candidates: Candidate) =
        assertEquals(candidates.joinToString(), network, bestNetwork(candidates.toList()))

    /** The function could use the order of the values. */
    @Test
    fun theMediaAreInTheOrderOfTheDesign() {
        assertEquals(bestFirst, Medium.entries.toList())
    }

    @Test
    fun withoutCandidatesThereIsNone() {
        assertNull(bestNetwork(emptyList()))
    }

    /** Also one whose check has not succeeded. */
    @Test
    fun theOnlyOneIsTheBest() {
        for (medium in Medium.entries) {
            expect(7, checked(7, medium))
            expect(7, unchecked(7, medium))
        }
    }

    /** Each pair of media, in both orders, and with the lower number on either side. */
    @Test
    fun theMediumDecidesBetweenEquallyChecked() {
        for ((place, better) in bestFirst.withIndex()) {
            for (worse in bestFirst.drop(place + 1)) {
                for ((first, second) in listOf(1L to 2L, 2L to 1L)) {
                    expect(first, checked(first, better), checked(second, worse))
                    expect(first, checked(second, worse), checked(first, better))
                    expect(first, unchecked(first, better), unchecked(second, worse))
                    expect(first, unchecked(second, worse), unchecked(first, better))
                }
            }
        }
    }

    /** Mobile data with access to the internet is better than any WLAN without it. */
    @Test
    fun theCheckCountsMoreThanTheMedium() {
        for (good in Medium.entries) {
            for (bad in Medium.entries) {
                expect(1, checked(1, good), unchecked(2, bad))
                expect(1, unchecked(2, bad), checked(1, good))
            }
        }
    }

    @Test
    fun theFirstOneOfEqualsIsTaken() {
        for (medium in Medium.entries) {
            expect(5, checked(5, medium), checked(3, medium), checked(9, medium))
            expect(5, unchecked(5, medium), unchecked(3, medium), unchecked(9, medium))
        }
        // The equal ones are neither first nor last.
        expect(5, checked(1, Medium.MOBILE), checked(5, Medium.WIFI), checked(3, Medium.WIFI), unchecked(2, Medium.ETHERNET))
    }

    /** Android gives the networks in any order. */
    @Test
    fun theOrderOfDifferentOnesDoesNotMatter() {
        val sorted = bestFirst.mapIndexed { place, medium -> checked(20L - place, medium) } +
            bestFirst.mapIndexed { place, medium -> unchecked(10L - place, medium) }
        for (first in sorted.indices) {
            val rest = sorted.drop(first)
            for (turn in rest.indices) {
                val turned = rest.drop(turn) + rest.take(turn)
                assertEquals("$turned", rest.first().network, bestNetwork(turned))
                assertEquals("${turned.reversed()}", rest.first().network, bestNetwork(turned.reversed()))
            }
        }
    }

    /** Those of Android differ only in the upper half. */
    @Test
    fun theWholeHandleIsReturned() {
        for (handle in listOf((100L shl 32) or 0xcafed00dL, Long.MAX_VALUE)) {
            expect(handle, checked((101L shl 32) or 0xcafed00dL, Medium.MOBILE), checked(handle, Medium.WIFI))
        }
    }

    // What happens on a device

    @Test
    fun fromWifiToMobileDataAndBack() {
        val mobile = checked(100, Medium.MOBILE)
        expect(101, mobile, checked(101, Medium.WIFI))
        expect(100, mobile)
        expect(100, mobile, unchecked(102, Medium.WIFI))  // The check is not finished.
        expect(102, mobile, checked(102, Medium.WIFI))
        expect(100, mobile, unchecked(102, Medium.WIFI))  // The WLAN has lost its access to the internet.
    }
}
