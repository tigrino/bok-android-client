package net.tigr.bok.core

import java.net.InetAddress

/** Decides whether the library has to know about the network below the VPN. Not for several threads at once. */
class NetworkChanges {
    /** What the last look has found. Null without a network that can be used. */
    private var last: Pair<Long, Set<InetAddress>>? = null

    /**
     * Returns whether there is a network, and it is not the one of the last look with the same addresses.
     *
     * @param network the handle of the network below the VPN, or null if there is none
     */
    fun look(network: Long?, addresses: Collection<InetAddress>): Boolean {
        // Every network has link-local addresses at once, but nothing outside can be reached with them.
        val usable = addresses.filterNot { it.isLinkLocalAddress }.toSet()
        val found = if (network == null || usable.isEmpty()) null else network to usable
        val changed = found != null && found != last
        last = found
        return changed
    }
}

/** The best one first, as Android ranks them. */
enum class Medium { ETHERNET, WIFI, OTHER, MOBILE }

/** A network with internet access that is no VPN. [validated]: Android has checked the access with success. */
data class Candidate(val network: Long, val validated: Boolean, val medium: Medium)

/** The network that Android most likely uses. */
fun bestNetwork(candidates: List<Candidate>): Long? =
    candidates.minWithOrNull(compareBy({ !it.validated }, { it.medium }))?.network
