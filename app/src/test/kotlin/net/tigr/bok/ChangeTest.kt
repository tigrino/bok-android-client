package net.tigr.bok

import java.util.Random
import net.tigr.bok.core.Action
import net.tigr.bok.core.Change
import net.tigr.bok.core.Obstacle
import net.tigr.bok.core.Part
import net.tigr.bok.core.Step
import net.tigr.bok.core.Version
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Section 15.4: the change from one version of a network to another. */
class ChangeTest {

    private val now = 1_800_000_000_000L
    private val day = 24 * 60 * 60_000L

    /** The waiting time of each step, in milliseconds. */
    private val limits = listOf(5L, 10L, 20L, 40L, 60L).map { it * 60_000 }
    private val both = setOf(Part.LIGHTHOUSES, Part.CA)
    private val partSets = listOf(emptySet<Part>(), setOf(Part.CA), both)

    /** Every state that does not rest, with nothing waited. */
    private val active = Version.entries.flatMap { running ->
        (0..4).flatMap { step ->
            (0..2).flatMap { failures -> partSets.map { Change(running, step, 0, failures, null, it) } }
        }
    }
    private val new = active.filter { it.running == Version.NEW }
    private val old = active.filter { it.running == Version.OLD }

    /** After two failures, or with any number of them if NEW was refused because of the clock. */
    private val resting = (0..2).flatMap { failures -> partSets.map { Change(Version.OLD, 0, 0, failures, now, it) } }

    /** Moments between two looks, so that the tests see states with time that counts already. */
    private fun Change.withTimes() = limits[step].let { limit -> listOf(0L, 1L, limit / 2, limit - 1).map { copy(waited = it) } }

    /** What every SWITCH does. Only one from NEW has an obstacle. */
    private fun switched(from: Change, step: Int, why: Obstacle, failures: Int = from.failures): Step {
        val leavesNew = from.running == Version.NEW
        val change = Change(if (leavesNew) Version.OLD else Version.NEW, step, 0, failures, null, from.parts)
        return Step(change, Action.SWITCH, why.takeIf { leavesNew })
    }

    private fun unchanged(change: Change, action: Action = Action.NONE) = Step(change, action)

    private fun higher(step: Int) = minOf(step + 1, 4)

    @Test
    fun aChangeBeginsWithNew() {
        assertEquals(Change(Version.NEW, 0, 0, 0, null, emptySet()), Change())
        assertEquals(Change(Version.NEW, 0, 0, 0, null, both), Change(parts = both))
        assertNull(Step(null, Action.FINISH).obstacle)
    }

    // --- the rows of the table

    @Test
    fun waitingUntilTheTimeIsOver() {
        for (state in active) {
            val limit = limits[state.step]
            for (waited in listOf(0L, 1L, limit / 2)) {
                val c = state.copy(waited = waited)
                val rest = limit - waited
                assertEquals("$c", unchanged(c), c.waiting(0))
                assertEquals("$c", unchanged(c.copy(waited = waited + 1)), c.waiting(1))
                assertEquals("$c, a millisecond before", unchanged(c.copy(waited = limit - 1)), c.waiting(rest - 1))
                for (ms in listOf(rest, rest + 1, rest + day)) {
                    assertEquals("$c, $ms more", switched(c, higher(c.step), Obstacle.UNREACHED), c.waiting(ms))
                }
            }
        }
    }

    @Test
    fun crashesCountForFortyPercent() {
        for (state in active) {
            val limit = limits[state.step]
            val crash = limit / 10 * 4
            for (waited in listOf(0L, 1L, crash, limit - crash - 1)) {
                val c = state.copy(waited = waited)
                assertEquals("$c", unchanged(c.copy(waited = waited + crash)), c.crash())
            }
            for (waited in listOf(limit - crash, limit - crash + 1, 2 * crash, limit - 1)) {
                val c = state.copy(waited = waited)
                assertEquals("$c", switched(c, higher(c.step), Obstacle.ACTIVATION), c.crash())
            }
        }
    }

    @Test
    fun reachedChangesNothingForNew() {
        for (c in new.flatMap { it.withTimes() }) assertEquals("$c", unchanged(c, Action.CONFIRM), c.reached(now))
    }

    @Test
    fun reachedCountsAFailureForOld() {
        for (c in old.flatMap { it.withTimes() }) {
            val expected = when (c.failures) {
                0 -> switched(c, 0, Obstacle.UNREACHED, failures = 1)
                1 -> Step(Change(Version.OLD, 0, 0, 2, now, c.parts), Action.NONE)
                else -> Step(null, Action.GIVE_UP)
            }
            assertEquals("$c", expected, c.reached(now))
        }
    }

    @Test
    fun confirmed() {
        for (c in new.flatMap { it.withTimes() }) assertEquals("$c", Step(null, Action.FINISH), c.confirmed())
        for (c in old.flatMap { it.withTimes() } + resting) assertEquals("$c", unchanged(c), c.confirmed())
    }

    @Test
    fun aChangeOfTheNetworkShortensTheWaitingTime() {
        for (state in active) {
            for (waited in listOf(0L, 1L, limits[0] - 1)) {
                val c = state.copy(waited = waited)
                assertEquals("$c", unchanged(c.copy(step = 0)), c.networkChanged())
            }
            // As for waiting, now with step 0. This is only possible if the step was higher.
            if (state.step > 0) for (waited in listOf(limits[0], limits[0] + 1, limits[state.step] - 1)) {
                val c = state.copy(waited = waited)
                assertEquals("$c", switched(c, 1, Obstacle.UNREACHED), c.networkChanged())
            }
        }
    }

    @Test
    fun onlyThreeCallsEndTheRest() {
        for (c in resting) {
            for (ms in listOf(0L, 1L, limits[0], limits[4], 100 * day)) assertEquals("$c", unchanged(c), c.waiting(ms))
            for (time in listOf(now - 1, now, now + day)) assertEquals("$c", unchanged(c), c.reached(time))
            assertEquals("$c", unchanged(c), c.crash())
            assertEquals("$c", switched(c, 0, Obstacle.UNREACHED), c.networkChanged())
            assertEquals("$c", switched(c, 0, Obstacle.UNREACHED), c.rested(now + day))
            assertEquals("$c", switched(c, 0, Obstacle.UNREACHED), c.refused())
        }
    }

    @Test
    fun theRestEndsAfterADayOrIfTheClockWasSetBack() {
        for (c in resting) {
            for (time in listOf(now, now + 1, now + day / 2, now + day - 1)) assertEquals("$time", unchanged(c), c.rested(time))
            for (time in listOf(now + day, now + day + 1, now + 100 * day, now - 1, now - day, 0L)) {
                assertEquals("$time", switched(c, 0, Obstacle.UNREACHED), c.rested(time))
            }
        }
    }

    @Test
    fun restedDoesNothingWithoutARest() {
        for (c in active.flatMap { it.withTimes() }) {
            for (time in listOf(0L, now, now + 100 * day)) assertEquals("$c", unchanged(c), c.rested(time))
        }
    }

    @Test
    fun refused() {
        for (c in active.flatMap { it.withTimes() }) assertEquals("$c", switched(c, 0, Obstacle.ACTIVATION), c.refused())
    }

    /** NEW goes on if OLD is refused, for whatever reason. */
    @Test
    fun otherRefusedWhileNewRuns() {
        for (c in new.map { it.copy(waited = limits[it.step] - 1) }) {
            for (step in listOf(c.waiting(1), c.crash())) {
                assertEquals("$c", Action.SWITCH, step.action)
                for (clock in listOf(null, now)) {
                    assertEquals("$c, $clock", unchanged(c.copy(step = 0, waited = 0)), c.otherRefused(step, clock))
                }
            }
        }
    }

    /** Every state of OLD with each SWITCH that it can lead to. */
    private fun switchesOfOld(): List<Pair<Change, Step>> {
        val counting = old.map { it.copy(waited = limits[it.step] - 1) }.flatMap { c ->
            listOfNotNull(c.waiting(1), c.crash(), c.reached(now).takeIf { c.failures == 0 }).map { c to it }
        }
        val all = counting + resting.flatMap { c -> listOf(c.networkChanged(), c.rested(now + day)).map { c to it } }
        for ((c, step) in all) assertEquals("$c", Action.SWITCH, step.action)
        return all
    }

    @Test
    fun otherRefusedWhileOldRuns() {
        val giveUp = Step(null, Action.GIVE_UP, Obstacle.ACTIVATION)
        for ((c, step) in switchesOfOld()) {
            assertEquals("$c", giveUp, c.otherRefused(step))
            assertEquals("$c", giveUp, c.otherRefused(step, null))
        }
    }

    /** The clock may be wrong and not the update, so OLD rests. The present time can be anything then. */
    @Test
    fun otherRefusedBecauseOfTheClockWhileOldRuns() {
        for ((c, step) in switchesOfOld()) {
            for (clock in listOf(0L, 1L, now - day, now, now + day)) {
                val expected = Change(Version.OLD, 0, 0, c.failures, clock, c.parts)
                assertEquals("$c, $clock", unchanged(expected), c.otherRefused(step, clock))
            }
        }
    }

    @Test
    fun otherRefusedChangesOnlyASwitch() {
        for (c in active.flatMap { it.withTimes() } + resting) {
            val steps = listOf(c.waiting(0), c.waiting(1), c.reached(now), c.confirmed(), c.crash(), c.networkChanged(), c.rested(now))
            for (step in steps.filter { it.action != Action.SWITCH }) {
                for (clock in listOf(null, now)) assertEquals("$c, $clock", step, c.otherRefused(step, clock))
            }
        }
    }

    // --- sequences

    /** The state after a step that did not end the change. */
    private fun Step.goesOn(action: Action): Change {
        assertEquals("$this", action, this.action)
        return change ?: throw AssertionError("$this ends the change")
    }

    @Test
    fun threeCrashesLeadAwayFromNew() {
        val between = listOf(
            "nothing" to { c: Change -> Step(c, Action.NONE) },
            "reached" to { c: Change -> c.reached(now) },
            "a moment" to { c: Change -> c.waiting(1) },
            "another network" to { c: Change -> c.networkChanged() },
        )
        for (start in new) for (first in between) for (second in between) for (third in between) {
            val name = "$start: ${first.first}, ${second.first}, ${third.first}"
            var change = start
            var crashes = 0
            for (before in listOf(first, second, third)) {
                if (change.running == Version.OLD) break
                change = before.second(change).change!!
                if (change.running == Version.OLD) break
                crashes++
                change = change.crash().change!!
            }
            assertEquals(name, Version.OLD, change.running)
            // Contacts alone do not make it fewer.
            if (listOf(first, second, third).all { it.first == "nothing" || it.first == "reached" }) assertEquals(name, 3, crashes)
        }
    }

    /** Settings that crash some seconds after each contact. */
    @Test
    fun crashesAfterEachContactLeadToOld() {
        var change = Change(parts = both)
        for (crash in 1..2) {
            change = change.reached(now + crash).goesOn(Action.CONFIRM)
            change = change.crash().goesOn(Action.NONE)
            assertEquals(crash * 2 * 60_000L, change.waited)
        }
        change = change.reached(now + 3).goesOn(Action.CONFIRM)
        assertEquals(Step(Change(Version.OLD, 1, 0, 0, null, both), Action.SWITCH, Obstacle.ACTIVATION), change.crash())
    }

    @Test
    fun threeFailuresGiveUp() {
        // The rest can end by its time, by a clock set back or by another network.
        val ends = listOf<(Change) -> Step>({ it.rested(now + day) }, { it.rested(now - 1) }, { it.networkChanged() })
        for (end in ends) {
            var change = Change(parts = both)
            // First failure: NEW reaches nothing, OLD does.
            change = change.waiting(limits[0]).goesOn(Action.SWITCH)
            assertEquals(Change(Version.OLD, 1, 0, 0, null, both), change)
            change = change.reached(now).goesOn(Action.SWITCH)
            assertEquals(Change(Version.NEW, 0, 0, 1, null, both), change)
            // Second one: NEW crashes.
            repeat(2) { change = change.crash().goesOn(Action.NONE) }
            change = change.crash().goesOn(Action.SWITCH)
            assertEquals(Change(Version.OLD, 1, 0, 1, null, both), change)
            change = change.reached(now).goesOn(Action.NONE)
            assertEquals(Change(Version.OLD, 0, 0, 2, now, both), change)
            change = end(change).goesOn(Action.SWITCH)
            assertEquals(Change(Version.NEW, 0, 0, 2, null, both), change)
            // Third one: NEW is refused.
            change = change.refused().goesOn(Action.SWITCH)
            assertEquals(Change(Version.OLD, 0, 0, 2, null, both), change)
            assertEquals(Step(null, Action.GIVE_UP), change.reached(now + 2 * day))
        }
    }

    /** A network that blocks both versions must neither end the change nor count as a failure of NEW. */
    @Test
    fun twoVersionsThatReachNothingAlternate() {
        var change = Change(parts = both)
        val expected = limits + List(20) { limits[4] }
        expected.forEachIndexed { i, limit ->
            val running = if (i % 2 == 0) Version.NEW else Version.OLD
            assertEquals("round $i", Change(running, minOf(i, 4), 0, 0, null, both), change)
            // In looks of 30 seconds.
            repeat((limit / 30_000).toInt() - 1) { change = change.waiting(30_000).goesOn(Action.NONE) }
            change = change.waiting(29_999).goesOn(Action.NONE)
            val step = change.waiting(1)
            assertEquals("round $i", Obstacle.UNREACHED.takeIf { running == Version.NEW }, step.obstacle)
            change = step.goesOn(Action.SWITCH)
        }
    }

    /** Two versions that both crash alternate as well. */
    @Test
    fun twoVersionsThatCrashAlternate() {
        var change = Change()
        for (i in 0..20) {
            assertEquals(Change(if (i % 2 == 0) Version.NEW else Version.OLD, minOf(i, 4)), change)
            repeat(2) { change = change.crash().goesOn(Action.NONE) }
            change = change.crash().goesOn(Action.SWITCH)
        }
    }

    /** A clock that is behind must not have a good update given up, however long it takes. */
    @Test
    fun aWrongClockNeverGivesUp() {
        var time = now - 1000 * day
        var change = Change(Version.OLD, 0, 0, 1, null, both)
        change = change.otherRefused(change.waiting(limits[0]), time).goesOn(Action.NONE)
        repeat(50) { round ->
            assertEquals("round $round", Change(Version.OLD, 0, 0, 1, time, both), change)
            assertEquals("round $round", unchanged(change), change.rested(time + day - 1))
            time += day
            val step = if (round % 2 == 0) change.rested(time) else change.networkChanged()
            change = change.otherRefused(step, time).goesOn(Action.NONE)
        }
        // The clock was set right: the rest is over at once, and NEW gets its turn.
        assertEquals(Step(Change(Version.NEW, 0, 0, 1, null, both), Action.SWITCH), change.rested(now))
    }

    // --- invariants

    private class Walk(seed: Long) {
        val random = Random(seed)
        var time = 1_800_000_000_000L

        fun call(change: Change): Pair<String, Step> = when (random.nextInt(12)) {
            0, 1, 2 -> "waiting" to change.waiting(random.nextInt(20 * 60_000).toLong())
            3 -> "waiting long" to change.waiting(random.nextInt(2 * 3_600_000).toLong())
            4, 5 -> "reached" to change.reached(time)
            6, 7 -> "crash" to change.crash()
            8 -> "networkChanged" to change.networkChanged()
            9 -> "rested" to change.rested(time)
            10 -> "refused" to change.refused()
            else -> if (random.nextInt(4) == 0) "confirmed" to change.confirmed() else "reached" to change.reached(time)
        }.let { (name, step) ->
            if (step.action == Action.SWITCH && random.nextInt(20) == 0) {
                val clock = time.takeIf { random.nextBoolean() }
                "$name, other refused" to change.otherRefused(step, clock)
            } else {
                name to step
            }
        }

        /** Mostly forward, sometimes the clock is set back. */
        fun pass() {
            time += if (random.nextInt(20) == 0) -random.nextInt(100_000_000).toLong() else random.nextInt(20_000_000).toLong()
        }
    }

    private fun violated(before: Change, call: String, step: Step, crashes: Int): String? {
        val after = step.change
        val ended = step.action == Action.FINISH || step.action == Action.GIVE_UP
        if ((after == null) != ended) return "change is null exactly after FINISH and GIVE_UP"
        if (step.action == Action.GIVE_UP && before.running != Version.OLD) return "GIVE_UP comes only from OLD"
        if (step.action == Action.GIVE_UP && call == "reached" && before.failures != 2) return "the third failure gives up"
        if (step.action == Action.FINISH && (before.running != Version.NEW || call != "confirmed")) return "FINISH follows confirmed"
        if (step.action == Action.CONFIRM && (before.running != Version.NEW || after != before)) return "CONFIRM changes nothing"
        if (step.action == Action.SWITCH && (step.obstacle != null) != (before.running == Version.NEW)) return "obstacle only from NEW"
        if (after == null) return null
        return when {
            after.step !in 0..4 -> "range of step"
            after.failures !in 0..2 -> "range of failures"
            after.waited !in 0 until limits[after.step] -> "range of waited"
            after.parts != before.parts -> "parts stay"
            after.failures < before.failures -> "failures are never forgotten"
            after.failures != before.failures && (before.running != Version.OLD || call != "reached") -> "only OLD counts failures"
            (after.running != before.running) != (step.action == Action.SWITCH) -> "exactly SWITCH changes the version"
            step.action == Action.SWITCH && (after.waited != 0L || after.restingSince != null) -> "SWITCH begins again"
            after.restingSince != null && after.running != Version.OLD -> "only OLD rests"
            after.restingSince != null && before.restingSince == null && after.failures != 2 && "refused" !in call ->
                "a rest follows two failures or a refusal"
            after.restingSince != null && (after.step != 0 || after.waited != 0L) -> "nothing counts during the rest"
            crashes > 2 -> "three crashes lead to the other version"
            else -> null
        }
    }

    @Test
    fun invariantsOfRandomSequences() {
        val walk = Walk(20270105)
        val seen = mutableMapOf<Action, Int>()
        var rests = 0
        repeat(20_000) { sequence ->
            var change: Change? = Change(parts = partSets[sequence % partSets.size])
            var crashes = 0
            var calls = 0
            while (change != null && calls < 60) {
                val before: Change = change
                walk.pass()
                val (call, step) = walk.call(before)
                calls++
                // Since the version began to run. A refusal of the other one begins again as well.
                crashes = when {
                    step.action == Action.SWITCH || "refused" in call -> 0
                    call == "crash" && before.restingSince == null -> crashes + 1
                    step.change?.restingSince != null -> 0
                    else -> crashes
                }
                violated(before, call, step, crashes)?.let { throw AssertionError("$it: sequence $sequence, $call: $before gave $step") }
                seen[step.action] = (seen[step.action] ?: 0) + 1
                if (before.restingSince == null && step.change?.restingSince != null) rests++
                change = step.change
            }
        }
        // The walk has to come everywhere, or it proves nothing.
        for (action in Action.entries) assertTrue("$action: ${seen[action]}", (seen[action] ?: 0) > 100)
        assertTrue("rests: $rests", rests > 100)
    }

    /** From every state that does not rest, the VPN tries the other version after a limited time. */
    @Test
    fun noStateWaitsForever() {
        for (c in active.flatMap { it.withTimes() }) {
            val step = c.waiting(limits[4])
            assertEquals("$c", Action.SWITCH, step.action)
            assertNotNull("$c", step.change)
        }
    }
}
