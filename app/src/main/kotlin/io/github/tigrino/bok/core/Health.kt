package io.github.tigrino.bok.core

import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException

/** What the user is told about a connection. */
enum class Health { OFF, CONNECTING, CONNECTED, NO_NETWORK, WRONG_CLOCK, NO_LIGHTHOUSE }

/**
 * Finds the likely cause from what can be observed. A lighthouse that is down, a network that
 * blocks the VPN and often also a wrong clock look the same from here.
 */
class HealthTracker {
    // The last moment at which a new waiting time began.
    private var reference: Long? = null
    private var dropsThen = 0L
    private var lastNetwork: Long? = null

    /**
     * @param network identifies the network below the VPN, null without one
     * @param now a monotonic time in milliseconds
     */
    fun update(status: NodeStatus, network: Long?, now: Long): Health {
        if (status.state == "stopped" || status.state == "stopping") {
            reference = null
            return Health.OFF
        }
        // The counter only falls if another node has taken over between two calls.
        val renewed = status.lighthouseReached || network != lastNetwork || status.droppedForTime < dropsThen
        val since = reference.takeUnless { renewed }
            ?: now.also { dropsThen = status.droppedForTime }
        reference = since
        lastNetwork = network
        return when {
            network == null -> Health.NO_NETWORK
            status.state == "starting" -> Health.CONNECTING
            status.lighthouseReached -> Health.CONNECTED
            now - since < PATIENCE_MS -> Health.CONNECTING
            status.droppedForTime - dropsThen > NORMAL_DROPS -> Health.WRONG_CLOCK
            else -> Health.NO_LIGHTHOUSE
        }
    }

    private companion object {
        const val PATIENCE_MS = 15_000L
        const val NORMAL_DROPS = 10
    }
}

enum class Expiry { VALID, SOON, EXPIRED, UNKNOWN }

fun expiry(notAfter: String, now: Instant): Expiry {
    val end = try {
        Instant.parse(notAfter)
    } catch (e: DateTimeParseException) {
        return Expiry.UNKNOWN
    }
    return when {
        !now.isBefore(end) -> Expiry.EXPIRED
        !now.isBefore(end - Duration.ofDays(14)) -> Expiry.SOON
        else -> Expiry.VALID
    }
}
