package io.github.tigrino.bok.core

import java.net.InetAddress

/**
 * The network that contains this address, for example 10.20.30.0/24 for 10.20.30.3/24. Android
 * refuses routes with host bits.
 */
fun Prefix.network(): Prefix {
    val bytes = InetAddress.getByName(address).address
    for (i in bytes.indices) {
        val bits = (length - 8 * i).coerceIn(0, 8)
        bytes[i] = (bytes[i].toInt() and (0xff shl (8 - bits))).toByte()
    }
    return Prefix(InetAddress.getByAddress(bytes).hostAddress!!, length)
}

/**
 * Whether traffic may bypass the VPN if it carries no address of a protocol family. Android
 * blocks such a family otherwise. With a default route, blocking is right: a user who sends
 * everything through the VPN does not expect IPv6 to leave beside it.
 */
fun mayBypassUnusedFamily(routes: List<Prefix>): Boolean = routes.none { it.length <= 1 }
