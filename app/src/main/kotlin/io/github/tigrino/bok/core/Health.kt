package io.github.tigrino.bok.core

/** What the user is told about a connection. */
enum class Health { OFF, CONNECTING, CONNECTED, NO_NETWORK, WRONG_CLOCK, NO_LIGHTHOUSE }

/**
 * Finds the likely cause from what can be observed. A blocked network and a lighthouse that is
 * down look the same from here, so both are [Health.NO_LIGHTHOUSE].
 *
 * @param seconds since the node was first seen running
 * @param earlierTimeDrops packets dropped for a wrong time when the node was first seen. A few
 *   are normal after a start, so only a growing number counts.
 */
fun health(status: NodeStatus, online: Boolean, seconds: Long, earlierTimeDrops: Long): Health = when {
    status.state == "stopped" -> Health.OFF
    !online -> Health.NO_NETWORK
    status.lighthouseReached -> Health.CONNECTED
    seconds < PATIENCE_SECONDS -> Health.CONNECTING
    status.droppedForTime > earlierTimeDrops + NORMAL_TIME_DROPS -> Health.WRONG_CLOCK
    else -> Health.NO_LIGHTHOUSE
}

const val PATIENCE_SECONDS = 15L
private const val NORMAL_TIME_DROPS = 10
