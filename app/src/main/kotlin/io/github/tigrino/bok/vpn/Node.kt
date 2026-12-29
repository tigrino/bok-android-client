package io.github.tigrino.bok.vpn

import io.github.tigrino.bok.core.BokCore
import io.github.tigrino.bok.core.createBok

/** The library and what both services of this process know about its node. */
object Node {
    val core: BokCore by lazy { createBok() }

    /** The network that is connected or being connected. */
    @Volatile
    var currentId: String? = null

    /** The node of [currentId] does not run yet, but perhaps still that of another network. */
    @Volatile
    var starting = false
}
