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
    /** Null if they are not known. */
    val groups: Groups? = null,
) {
    val title get() = name ?: certificate ?: addresses.firstOrNull().orEmpty()
}

/**
 * The devices of the list, and then those that are connected without being in it, for example because the lighthouses have an older
 * version. [own] are the addresses of this device, and [ownGroups] the groups in its certificate: the list can still have the previous one.
 */
fun devices(hosts: List<Host>, peers: List<Peer>, own: List<String>, ownGroups: Groups? = null): List<Device> {
    val byAddress = HashMap<String, Peer>()
    // A device can have a tunnel and a new handshake at the same time. The tunnel counts.
    for (peer in peers.sortedBy { it.pending }) for (address in peer.addresses) byAddress.putIfAbsent(address, peer)
    val covered = HashSet<String>()
    val listed = hosts.map { host ->
        // A fixed name has no certificate, so nothing says that the device at this address is meant.
        // The connection to a replaced device is that of its successor.
        val present = host.certificate != null && host.problem != "replaced"
        if (present) covered += host.addresses
        val isOwn = present && host.addresses.any { it in own }
        Device(
            host.names.firstOrNull(), host.certificate, host.addresses, host.problem,
            peer = if (present) host.addresses.firstNotNullOfOrNull(byAddress::get) else null,
            own = isOwn,
            groups = if (isOwn) ownGroups else host.groups,
        )
    }
    val others = peers.filter { peer -> peer.addresses.none { it in covered } }
    return listed + others.map { Device(null, it.name, it.addresses, null, it) }
}

/**
 * Suggests a name for this device that others can use: the ending of the network is added to it, and only lower case letters, digits
 * and hyphens are possible. A name of digits only is none. The result is empty if nothing usable is left.
 */
fun suggestedName(model: String): String {
    val name = model.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "-").trim('-').take(63).trim('-')
    return if (name.isNotEmpty() && name.all { it in '0'..'9' }) "device-$name".take(63) else name
}
