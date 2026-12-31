package net.tigr.bok.core

import java.util.Locale

/** An entry in the list of devices on the page of a network. [peer] is the connection to it, null without one. */
data class Device(
    /** The complete name in the network, null if it has none. */
    val name: String?,
    /** The name in the certificate, null for a fixed name. */
    val certificate: String?,
    val addresses: List<String>,
    val problem: String?,
    val peer: Peer?,
    val own: Boolean = false,
) {
    val title get() = name ?: certificate ?: addresses.firstOrNull().orEmpty()
}

/**
 * The devices of the list, and then those that are connected without being in it, for example because the lighthouses have an older
 * version. [own] are the addresses of this device.
 */
fun devices(hosts: List<Host>, peers: List<Peer>, own: List<String>): List<Device> {
    val byAddress = HashMap<String, Peer>()
    for (peer in peers) for (address in peer.addresses) byAddress.putIfAbsent(address, peer)
    val listed = hosts.map { host ->
        // A fixed name has no certificate, so nothing says that the device at this address is meant.
        val peer = if (host.certificate == null) null else host.addresses.firstNotNullOfOrNull(byAddress::get)
        val mine = host.certificate != null && host.problem != "replaced" && host.addresses.any { it in own }
        Device(host.names.firstOrNull(), host.certificate, host.addresses, host.problem, peer, mine)
    }
    val shown = listed.mapNotNull { it.peer }.toSet()
    return listed + peers.filter { it !in shown }.map { Device(null, it.name, it.addresses, null, it) }
}

/**
 * Suggests a name for this device that others can use: the ending of the network is added to it, and only lower case letters, digits
 * and hyphens are possible.
 */
fun suggestedName(model: String): String =
    model.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "-").trim('-').take(63).trim('-')
