package io.github.tigrino.bok.core

import java.math.BigInteger

/** An address with the length of its prefix. The address is in canonical form. */
data class Prefix(val address: String, val length: Int) {
    val isV6 get() = ':' in address

    override fun toString() = "$address/$length"

    companion object {
        fun parse(text: String): Prefix? {
            val slash = text.indexOf('/')
            if (slash < 0) return null
            val digits = text.substring(slash + 1)
            if (digits.length !in 1..3 || digits.any { it !in '0'..'9' } || (digits.length > 1 && digits[0] == '0')) return null
            val bytes = parseAddress(text.substring(0, slash)) ?: return null
            val length = digits.toInt()
            return if (length <= bytes.size * 8) Prefix(formatAddress(bytes), length) else null
        }
    }
}

/** The prefix without host bits, for example 10.20.30.0/24 for 10.20.30.3/24. Android refuses others as routes. */
fun Prefix.network(): Prefix {
    val bytes = parseAddress(address) ?: throw IllegalArgumentException("not an address")
    for (i in bytes.indices) {
        val bits = (length - 8 * i).coerceIn(0, 8)
        bytes[i] = (bytes[i].toInt() and (0xff shl (8 - bits))).toByte()
    }
    return Prefix(formatAddress(bytes), length)
}

/** The public IPv6 addresses. Whoever carries them carries all IPv6 traffic of the internet. */
private val PUBLIC_V6 = Prefix("2000::", 3)

/** How many addresses of the block [whole] the routes cover. Overlapping routes count once. */
private fun covered(routes: List<Prefix>, whole: Prefix): BigInteger {
    val bits = if (whole.isV6) 128 else 32
    val blocks = routes.filter { it.isV6 == whole.isV6 }.map { it.network() }.toSet()
    val lengths = blocks.map { it.length }.distinct()
    fun within(p: Prefix, length: Int) = Prefix(p.address, length).network()
    if (lengths.any { it <= whole.length && within(whole, it) in blocks }) return BigInteger.ONE.shiftLeft(bits - whole.length)
    return blocks.filter { b ->
        b.length > whole.length && within(b, whole.length) == whole &&
            lengths.none { it < b.length && within(b, it) in blocks }
    }.sumOf { BigInteger.ONE.shiftLeft(bits - it.length) }
}

private val ALL_V4 = Prefix("0.0.0.0", 0)
private val ALL_V6 = Prefix("::", 0)

private fun coversMost(routes: List<Prefix>, whole: Prefix): Boolean =
    covered(routes, whole) > BigInteger.ONE.shiftLeft((if (whole.isV6) 127 else 31) - whole.length)

private fun coversV4(routes: List<Prefix>) = coversMost(routes, ALL_V4)

private fun coversV6(routes: List<Prefix>) = coversMost(routes, PUBLIC_V6)

/** Whether the routes are meant to carry all traffic, in however many parts. */
fun isFullTunnel(routes: List<Prefix>): Boolean = coversV4(routes) || coversV6(routes)

fun isFullTunnel(result: CheckResult.Valid): Boolean = isFullTunnel(large(result.networks) + result.routes)

/**
 * The usual networks of the VPN itself must not turn half of all addresses into more than half. If
 * those of a family are together larger than a /8, they count, so that a configuration cannot hide
 * a part of its routes there.
 */
private fun large(networks: List<Prefix>): List<Prefix> = networks.filter { it.isV6 }.unlessSmall(ALL_V6) +
    networks.filterNot { it.isV6 }.unlessSmall(ALL_V4)

private fun List<Prefix>.unlessSmall(whole: Prefix): List<Prefix> =
    if (covered(this, whole) > BigInteger.ONE.shiftLeft((if (whole.isV6) 128 else 32) - 8)) this else emptyList()

/**
 * The routes of the tun device. If only one family has a full tunnel, the other one gets a
 * default route as well. It would otherwise leave beside a VPN that is meant to carry everything.
 */
fun tunRoutes(networks: List<Prefix>, routes: List<Prefix>): List<Prefix> {
    val all = (networks + routes).map { it.network() }.distinct()
    val carried = large(networks) + routes
    val v4 = coversV4(carried)
    val v6 = coversV6(carried)
    return when {
        v4 && !v6 -> all + ALL_V6
        v6 && !v4 -> all + ALL_V4
        else -> all
    }
}

/**
 * Linux removes IPv6 from a device with an MTU below 1280. The default route for IPv6 would then be
 * missing without an error, and IPv6 would leave beside the VPN.
 */
fun mtuTooSmall(result: CheckResult.Valid): Boolean =
    result.mtu < 1280 && isFullTunnel(result)

/** The DNS servers that none of the routes covers. They are reached outside the VPN. */
fun uncovered(servers: List<String>, routes: List<Prefix>): List<String> = servers.filter { server ->
    val host = Prefix.parse(if (':' in server) "$server/128" else "$server/32")
    host == null || routes.none { it.isV6 == host.isV6 && Prefix(host.address, it.length).network() == it.network() }
}

/** What a network takes over on this device. Computed once, because it takes time for many routes. */
class Takeover(result: CheckResult.Valid) {
    val allTraffic = isFullTunnel(result)
    val routes = tunRoutes(result.networks, result.routes)
    val dnsServers = result.dns?.servers.orEmpty()
    val dnsOutside = uncovered(dnsServers, routes)
}

// Not InetAddress: it accepts names and would look them up.
private fun parseAddress(text: String): ByteArray? = if (':' in text) parseV6(text) else parseV4(text)

private fun parseV4(text: String): ByteArray? {
    val parts = text.split('.')
    if (parts.size != 4) return null
    return ByteArray(4) { i ->
        val p = parts[i]
        if (p.length !in 1..3 || p.any { it !in '0'..'9' } || (p.length > 1 && p[0] == '0') || p.toInt() > 255) return null
        p.toInt().toByte()
    }
}

private fun parseV6(text: String): ByteArray? {
    val halves = text.split("::")
    if (halves.size > 2) return null
    val head = groups(halves[0], halves.size == 1) ?: return null
    val tail = if (halves.size == 2) groups(halves[1], true) ?: return null else emptyList()
    val missing = 8 - head.size - tail.size
    // "::" stands for at least one group.
    if (if (halves.size == 2) missing < 1 else missing != 0) return null
    val all = head + List(missing) { 0 } + tail
    if (all.take(5).all { it == 0 } && all[5] == 0xffff) return null
    return ByteArray(16) { i -> (all[i / 2] shr (if (i % 2 == 0) 8 else 0)).toByte() }
}

/** The last group of an address may be written as an IPv4 address. */
private fun groups(text: String, last: Boolean): List<Int>? {
    if (text.isEmpty()) return emptyList()
    val parts = text.split(':')
    return parts.flatMapIndexed { i, p ->
        if (last && i == parts.lastIndex && '.' in p) {
            val b = parseV4(p) ?: return null
            listOf((b[0].toInt() and 255 shl 8) or (b[1].toInt() and 255), (b[2].toInt() and 255 shl 8) or (b[3].toInt() and 255))
        } else {
            if (p.length !in 1..4 || p.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) return null
            listOf(p.toInt(16))
        }
    }
}

/** RFC 5952: lower case, and the first longest run of at least two zero groups as "::". */
private fun formatAddress(bytes: ByteArray): String {
    if (bytes.size == 4) return bytes.joinToString(".") { (it.toInt() and 255).toString() }
    val groups = List(8) { (bytes[2 * it].toInt() and 255 shl 8) or (bytes[2 * it + 1].toInt() and 255) }
    var start = 0
    var longest = 1
    for (i in groups.indices) {
        val run = groups.drop(i).takeWhile { it == 0 }.size
        if (run > longest) {
            longest = run
            start = i
        }
    }
    fun text(part: List<Int>) = part.joinToString(":") { it.toString(16) }
    return if (longest < 2) text(groups) else text(groups.take(start)) + "::" + text(groups.drop(start + longest))
}
