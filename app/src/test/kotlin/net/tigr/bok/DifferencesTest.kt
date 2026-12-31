package net.tigr.bok

import net.tigr.bok.core.Both
import net.tigr.bok.core.CheckResult
import net.tigr.bok.core.Differences
import net.tigr.bok.core.Dns
import net.tigr.bok.core.FixedName
import net.tigr.bok.core.Groups
import net.tigr.bok.core.Names
import net.tigr.bok.core.Prefix
import net.tigr.bok.core.differences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Section 15.3: which differences between two versions need a question. */
class DifferencesTest {

    private val dns = Dns(
        listOf("10.20.30.5", "192.0.2.53"), listOf("a.example.com", "b.example.com"), listOf("c.example.com", "d.example.com"),
    )
    private val names = Names(
        "bok", listOf("10.20.30.1", "10.20.30.2"), listOf("bok", "example.net"),
        listOf(FixedName("printer.bok", listOf("192.0.2.10")), FixedName("nas.bok", listOf("10.20.30.5"))),
    )

    private fun prefixes(vararg texts: String) = texts.map { Prefix.parse(it)!! }

    private fun result(
        networks: List<Prefix> = prefixes("10.20.30.7/24"),
        routes: List<Prefix> = prefixes("192.0.2.0/24", "198.51.100.0/24"),
        dns: Dns? = this.dns,
        names: Names? = this.names,
    ) = CheckResult.Valid(
        networks, routes, 1300, "phone", "2027-12-01T00:00:00Z", dns, emptyList(), names, "77aa", Groups(listOf("a"), false), true,
    )

    private fun <T> swapped(both: Both<T>?): Both<T>? = both?.let { Both(it.next, it.present) }

    /** Compares in both directions. */
    private fun check(expected: Differences, present: CheckResult.Valid, next: CheckResult.Valid, what: String = "") {
        assertEquals(what, expected, differences(present, next))
        val back = Differences(
            swapped(expected.allTraffic), swapped(expected.routes), swapped(expected.dns), swapped(expected.zone),
            swapped(expected.searchDomains),
        )
        assertEquals("$what, the other way round", back, differences(next, present))
        assertEquals(what, expected == Differences(), differences(present, next).none)
    }

    private fun same(what: String, next: CheckResult.Valid, present: CheckResult.Valid = result()) =
        check(Differences(), present, next, what)

    @Test
    fun noneMeansNoDifferenceAtAll() {
        assertTrue(Differences().none)
        val single = listOf(
            Differences(allTraffic = Both(false, true)),
            Differences(routes = Both(emptyList(), listOf("192.0.2.0/24"))),
            Differences(dns = Both(null, dns)),
            Differences(zone = Both("bok", null)),
            Differences(searchDomains = Both(emptyList(), listOf("bok"))),
        )
        for (one in single) assertFalse("$one", one.none)
    }

    @Test
    fun equalResults() {
        same("equal", result())
        same("without dns and names", result(dns = null, names = null), result(dns = null, names = null))
    }

    // --- each kind of difference alone

    @Test
    fun differentRoutes() {
        val present = listOf("10.20.30.0/24", "192.0.2.0/24", "198.51.100.0/24")
        val cases = listOf(
            result(routes = emptyList()) to listOf("10.20.30.0/24"),
            result(routes = prefixes("192.0.2.0/24")) to listOf("10.20.30.0/24", "192.0.2.0/24"),
            result(routes = prefixes("192.0.2.0/24", "198.51.100.0/25")) to listOf("10.20.30.0/24", "192.0.2.0/24", "198.51.100.0/25"),
            result(routes = prefixes("192.0.2.0/24", "198.51.100.0/24", "203.0.113.0/24")) to present + "203.0.113.0/24",
            // The networks of the VPN are routes as well.
            result(networks = prefixes("10.20.30.7/25")) to listOf("10.20.30.0/25", "192.0.2.0/24", "198.51.100.0/24"),
        )
        for ((next, expected) in cases) check(Differences(routes = Both(present, expected)), result(), next, "$expected")
    }

    /** Then the routes always differ as well, and tunRoutes adds the default route of the other family. */
    @Test
    fun allTraffic() {
        val some = result(routes = emptyList())
        val all = listOf("10.20.30.0/24", "0.0.0.0/0", "::/0")
        val expected = Differences(allTraffic = Both(false, true), routes = Both(listOf("10.20.30.0/24"), all))
        check(expected, some, result(routes = prefixes("0.0.0.0/0")))
        check(expected, some, result(routes = prefixes("0.0.0.0/0", "::/0")))
    }

    @Test
    fun allTrafficInAnotherForm() {
        val whole = result(routes = prefixes("0.0.0.0/0"))
        val halves = result(routes = prefixes("0.0.0.0/1", "128.0.0.0/1"))
        val expected = Both(listOf("10.20.30.0/24", "0.0.0.0/0", "::/0"), listOf("10.20.30.0/24", "0.0.0.0/1", "128.0.0.0/1", "::/0"))
        check(Differences(routes = expected), whole, halves)
        // The routes as tunRoutes returns them, not as they are written.
        same("the added default route", result(routes = prefixes("0.0.0.0/0", "::/0")), whole)
    }

    @Test
    fun differentDns() {
        val others = listOf(
            dns.copy(servers = listOf("10.20.30.5")),
            dns.copy(servers = listOf("10.20.30.5", "203.0.113.53")),
            dns.copy(servers = emptyList()),
            dns.copy(searchDomains = listOf("a.example.com")),
            dns.copy(searchDomains = listOf("a.example.com", "x.example.com")),
            dns.copy(matchDomains = listOf("c.example.com")),
            // Without match domains, all lookups go there.
            dns.copy(matchDomains = emptyList()),
            // The same domains with another meaning.
            dns.copy(searchDomains = dns.matchDomains, matchDomains = dns.searchDomains),
            null,
        )
        for (other in others) check(Differences(dns = Both(dns, other)), result(), result(dns = other), "$other")
    }

    @Test
    fun anotherZone() {
        for (zone in listOf("example.com", "lan.bok", "bo")) {
            check(Differences(zone = Both("bok", zone)), result(), result(names = names.copy(zone = zone)), zone)
        }
    }

    @Test
    fun searchDomainsOfTheNames() {
        for (domains in listOf(emptyList(), listOf("bok"), listOf("bok", "example.org"), listOf("bok", "example.net", "example.org"))) {
            val expected = Differences(searchDomains = Both(names.searchDomains, domains))
            check(expected, result(), result(names = names.copy(searchDomains = domains)), "$domains")
        }
    }

    @Test
    fun namesOnOneSideOnly() {
        val expected = Differences(zone = Both("bok", null), searchDomains = Both(listOf("bok", "example.net"), emptyList()))
        check(expected, result(), result(names = null))
        val bare = names.copy(searchDomains = emptyList())
        check(Differences(zone = Both("bok", null)), result(names = bare), result(names = null), "no search domains on both sides")
    }

    @Test
    fun severalAtOnce() {
        val other = Names("example.com", emptyList(), listOf("example.com"), emptyList())
        val next = result(routes = prefixes("0.0.0.0/0"), dns = null, names = other)
        val expected = Differences(
            Both(false, true),
            Both(listOf("10.20.30.0/24", "192.0.2.0/24", "198.51.100.0/24"), listOf("10.20.30.0/24", "0.0.0.0/0", "::/0")),
            Both(dns, null),
            Both("bok", "example.com"),
            Both(listOf("bok", "example.net"), listOf("example.com")),
        )
        check(expected, result(), next)
    }

    // --- what needs no question

    @Test
    fun theOrderNeverCounts() {
        same("routes", result(routes = prefixes("198.51.100.0/24", "192.0.2.0/24")))
        same("DNS servers", result(dns = dns.copy(servers = dns.servers.reversed())))
        same("search domains", result(dns = dns.copy(searchDomains = dns.searchDomains.reversed())))
        same("match domains", result(dns = dns.copy(matchDomains = dns.matchDomains.reversed())))
        same("search domains of the names", result(names = names.copy(searchDomains = names.searchDomains.reversed())))
        val two = prefixes("10.20.30.7/25", "10.20.30.200/25")
        same("networks", result(networks = two.reversed()), result(networks = two))
    }

    /** The administrator decides about these alone. */
    @Test
    fun everythingElseIsNoDifference() {
        val r = result()
        val moved = listOf(names.hosts[0].copy(addresses = listOf("203.0.113.10")), names.hosts[1])
        val others = mapOf(
            "groups" to r.copy(groups = Groups(listOf("b", "c"), true)),
            "unknown groups" to r.copy(groups = null),
            "expiry" to r.copy(notAfter = "2028-12-01T00:00:00Z"),
            "warnings" to r.copy(warnings = listOf("a warning")),
            "name of the device" to r.copy(deviceName = "tablet"),
            "address in the same network" to r.copy(networks = prefixes("10.20.30.8/24")),
            "MTU" to r.copy(mtu = 1400),
            "fingerprint" to r.copy(fingerprint = "88bb"),
            "updates" to r.copy(updates = false),
            "fixed names" to r.copy(names = names.copy(hosts = listOf(FixedName("desk.bok", listOf("10.20.30.8"))))),
            "address of a fixed name" to r.copy(names = names.copy(hosts = moved)),
            "no fixed names" to r.copy(names = names.copy(hosts = emptyList())),
            "name servers" to r.copy(names = names.copy(servers = listOf("10.20.30.3"))),
        )
        for ((what, next) in others) same(what, next)
    }

    /** What does not count must not get into the differences that are shown. */
    @Test
    fun otherChangesBesideADifference() {
        val next = result(names = names.copy(zone = "example.com", hosts = emptyList()))
            .copy(groups = null, warnings = listOf("x"), notAfter = "2028-12-01T00:00:00Z")
        check(Differences(zone = Both("bok", "example.com")), result(), next)
    }

    /** As many routes as a check can return, section 3.1. */
    @Test(timeout = 20_000)
    fun manyRoutes() {
        val routes = List(1000) { Prefix.parse("192.0.2.${it % 256}/${32 - it / 256}")!! }
        same("the other way round", result(routes = routes.reversed()), result(routes = routes))
        val fewer = differences(result(routes = routes), result(routes = routes.drop(1)))
        assertFalse(fewer.none)
        assertEquals("only the routes", Differences(routes = fewer.routes), fewer)
    }
}
