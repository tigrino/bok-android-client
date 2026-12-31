package net.tigr.bok.core

/** Whether an update is used without a question. The choice of the user for a network. */
enum class Fetch { AUTOMATIC, ASK, OFF }

/** Why an update is not in use. */
enum class Obstacle {
    ASKING, DECLINED, UNREACHED, STORAGE, ACTIVATION;

    /** The name in the library and in stored networks. */
    val word get() = name.lowercase()
}

/** Why the update of the time [created] is not in use. */
data class Report(val why: Obstacle, val created: String)

/** During a change: the version of the update, and the one before it. */
enum class Version { NEW, OLD }

/** What to store, and what to do then. With [obstacle], the version of the update did not work. */
data class Step(val change: Change?, val action: Action, val obstacle: Obstacle? = null)

enum class Action {
    NONE,

    /** A lighthouse was reached with the update. The change is finished if nothing crashes in the next two minutes. */
    CONFIRM,

    /** The versions change places, and the node starts again. */
    SWITCH,

    /** The update stays, the version before it goes. */
    FINISH,

    /** The version before the update stays, the update goes. */
    GIVE_UP,
}

/**
 * The state between taking over an update and being sure that it works. Two versions of the network are stored meanwhile. The functions
 * return what follows from an event, see section 15.4 of doc/DESIGN.md and section 17.10 of the design of Bok.
 */
data class Change(
    val running: Version = Version.NEW,
    /** The place of the waiting time in [WAITING_MS]. */
    val step: Int = 0,
    /** Milliseconds that count towards the waiting time. */
    val waited: Long = 0,
    /** How often [Version.OLD] was reached after the update had failed. */
    val failures: Int = 0,
    /** Since when nothing is tried, in milliseconds since 1970. Only while [Version.OLD] runs. */
    val restingSince: Long? = null,
    /** What the update changes besides the settings that need a question. */
    val parts: Set<Part> = emptySet(),
) {
    private val resting get() = restingSince != null
    private val over get() = waited >= WAITING_MS[step]
    private val unchanged get() = Step(this, Action.NONE)

    /** No lighthouse has answered for [ms] more milliseconds, in which the device was awake and had a network. */
    fun waiting(ms: Long): Step = if (resting) unchanged else copy(waited = waited + ms).switchIfOver(Obstacle.UNREACHED)

    /** A lighthouse has answered for the first time since the node was started. */
    fun reached(now: Long): Step = when {
        // The crashes go on counting. Otherwise settings that crash after each contact would never lead back.
        running == Version.NEW -> Step(this, Action.CONFIRM)
        resting -> unchanged
        // The network is good now, so the next try means more.
        failures == 0 -> copy(failures = 1).switch(0, null)
        failures == 1 -> Step(copy(failures = 2, step = 0, waited = 0, restingSince = now), Action.NONE)
        else -> Step(null, Action.GIVE_UP)
    }

    /** Two minutes have passed since [reached] without a crash. */
    fun confirmed(): Step = if (running == Version.NEW) Step(null, Action.FINISH) else unchanged

    /** The process or the node has ended without an order, or the node did not start. */
    fun crash(): Step =
        if (resting) unchanged else copy(waited = waited + WAITING_MS[step] * 2 / 5).switchIfOver(Obstacle.ACTIVATION)

    fun networkChanged(): Step = if (resting) switch(0, null) else copy(step = 0).switchIfOver(Obstacle.UNREACHED)

    /** To be called now and then. The rest also ends if the clock was set back. */
    fun rested(now: Long): Step =
        if (restingSince == null || now - restingSince in 0 until REST_MS) unchanged else switch(0, null)

    /** The app refuses the version that should run, but not the other one. */
    fun refused(): Step = switch(0, Obstacle.ACTIVATION)

    /** The app refuses the version that [step] would lead to. [wrongClock] is the present time if only the clock is the reason. */
    fun otherRefused(step: Step, wrongClock: Long? = null): Step = when {
        step.action != Action.SWITCH -> step
        running == Version.NEW -> Step(copy(step = 0, waited = 0), Action.NONE)
        wrongClock != null -> Step(copy(step = 0, waited = 0, restingSince = wrongClock), Action.NONE)
        else -> Step(null, Action.GIVE_UP, Obstacle.ACTIVATION)
    }

    private fun switchIfOver(obstacle: Obstacle): Step =
        if (over) switch(minOf(step + 1, WAITING_MS.lastIndex), obstacle) else unchanged

    private fun switch(step: Int, obstacle: Obstacle?): Step {
        val next = if (running == Version.NEW) Version.OLD else Version.NEW
        return Step(copy(running = next, step = step, waited = 0, restingSince = null), Action.SWITCH, obstacle.takeIf { running == Version.NEW })
    }

    companion object {
        val WAITING_MS = listOf(5L, 10L, 20L, 40L, 60L).map { it * 60_000 }
        private const val REST_MS = 24 * 3_600_000L
        const val MAX_FAILURES = 2
    }
}
