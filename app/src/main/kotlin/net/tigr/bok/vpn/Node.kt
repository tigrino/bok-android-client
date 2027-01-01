package net.tigr.bok.vpn

import java.util.concurrent.atomic.AtomicInteger
import net.tigr.bok.core.BokCore
import net.tigr.bok.core.UpdateQuestion
import net.tigr.bok.core.createBok

/** The library and what both services of this process know about its node. */
object Node {
    val core: BokCore by lazy { createBok() }

    /** The network that is connected or being connected. */
    @Volatile
    var currentId: String? = null

    /** The node of [currentId] does not run yet, but perhaps still that of another network. */
    @Volatile
    var starting = false

    /** The connection of the node that runs. */
    @Volatile
    var running = Running()

    /** Changes after a list of names was stored. */
    val lists = AtomicInteger()

    /** Changes after an update of a network has changed what is stored. */
    val settings = AtomicInteger()

    /** Changes with [question]. */
    val questions = AtomicInteger()

    /** The update that waits for a decision of the user. */
    @Volatile
    var question: UpdateQuestion? = null

    /** Whether Android blocks connections without VPN. */
    @Volatile
    var lockdown: () -> Boolean = { false }

    /** Null while the service of the VPN does not exist. */
    @Volatile
    var updates: Updates? = null
}
