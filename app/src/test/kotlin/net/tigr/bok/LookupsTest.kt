package net.tigr.bok

import java.lang.reflect.Proxy
import net.tigr.bok.core.Agreement
import net.tigr.bok.core.BokCore
import net.tigr.bok.core.CheckResult
import net.tigr.bok.core.Dns
import net.tigr.bok.core.FixedName
import net.tigr.bok.core.LookupsOff
import net.tigr.bok.core.Names
import net.tigr.bok.core.Prefix
import net.tigr.bok.core.agreement
import net.tigr.bok.core.isPublicZone
import net.tigr.bok.core.lookupsOff
import net.tigr.bok.core.namesError
import net.tigr.bok.core.namesOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sections 3, 13.1, 13.2 and 13.7: agreement, reasons for lookups that are off, public zones, version of the names. */
class LookupsTest {

    private val hosts = listOf(FixedName("printer.bok", listOf("192.0.2.10", "2001:db8::10")))
    private val names = Names("bok", listOf("10.20.30.1"), listOf("bok", "example.net"), hosts)
    private val dns = Dns(listOf("10.20.30.5"), listOf("example.com"), listOf("a.example.com", "b.example.com"))

    private fun checked(names: Names?, dns: Dns? = null) = CheckResult.Valid(
        networks = listOf(Prefix("10.20.30.7", 24)), routes = emptyList(), mtu = 1300, deviceName = "phone",
        notAfter = "2027-12-01T00:00:00Z", dns = dns, warnings = emptyList(), names = names, fingerprint = "00".repeat(32),
    )

    @Test
    fun agreementContainsZoneFixedNamesAndTheDomainsOfDns() {
        assertEquals(
            Agreement("bok", hosts, listOf("example.com"), listOf("a.example.com", "b.example.com")),
            checked(names, dns).agreement(),
        )
    }

    /** The search domains are those of dns, not those of names. */
    @Test
    fun agreementWithoutDnsHasNoDomains() =
        assertEquals(Agreement("bok", hosts, emptyList(), emptyList()), checked(names).agreement())

    @Test
    fun agreementWithoutNamesHasNoZone() {
        assertEquals(Agreement(null, emptyList(), emptyList(), emptyList()), checked(null).agreement())
        assertEquals(
            Agreement(null, emptyList(), listOf("example.com"), listOf("a.example.com", "b.example.com")),
            checked(null, dns).agreement(),
        )
    }

    /** A start is refused if anything of it differs. */
    @Test
    fun everyChangeGivesAnotherAgreement() {
        val before = checked(names, dns).agreement()
        assertEquals(before, checked(names, dns).agreement())
        val changed = listOf(
            checked(names.copy(zone = "example.com"), dns),
            checked(names.copy(hosts = emptyList()), dns),
            checked(names.copy(hosts = listOf(FixedName("printer.bok", listOf("192.0.2.11", "2001:db8::10")))), dns),
            checked(names.copy(hosts = listOf(FixedName("scanner.bok", listOf("192.0.2.10", "2001:db8::10")))), dns),
            checked(names.copy(hosts = hosts + FixedName("a.bok", listOf("192.0.2.12"))), dns),
            checked(names, dns.copy(searchDomains = emptyList())),
            checked(names, dns.copy(matchDomains = listOf("a.example.com"))),
            checked(names, null),
            checked(null, dns),
        )
        for (other in changed) assertFalse("$other", before == other.agreement())
    }

    /** All combinations. The first reason in the order of the enum applies. */
    @Test
    fun reasonsForLookupsThatAreOff() {
        val withoutServers = names.copy(servers = emptyList())
        for (provider in listOf(false, true)) {
            for (agreed in listOf(null, checked(null).agreement(), checked(names).agreement())) {
                assertEquals(LookupsOff.NO_NAMES, lookupsOff(checked(null), agreed, provider))
            }
            assertEquals(LookupsOff.NOT_AGREED, lookupsOff(checked(names), null, provider))
            assertEquals(LookupsOff.NOT_AGREED, lookupsOff(checked(withoutServers), null, provider))
            assertEquals(LookupsOff.NO_SERVERS, lookupsOff(checked(withoutServers), checked(withoutServers).agreement(), provider))
        }
        assertEquals(LookupsOff.PROVIDER, lookupsOff(checked(names), checked(names).agreement(), true))
        assertNull(lookupsOff(checked(names), checked(names).agreement(), false))
        assertNull("with dns", lookupsOff(checked(names, dns), checked(names, dns).agreement(), false))
    }

    @Test
    fun orderOfTheReasons() = assertEquals(
        listOf(LookupsOff.NO_NAMES, LookupsOff.NOT_AGREED, LookupsOff.NO_SERVERS, LookupsOff.PROVIDER),
        LookupsOff.entries.toList(),
    )

    /** "The user has agreed to the names": to these, not to a network without names or with another zone. */
    @Test
    fun anAgreementWithoutNamesIsNotEnough() {
        assertEquals("no names before", LookupsOff.NOT_AGREED, lookupsOff(checked(names), checked(null).agreement(), false))
    }

    @Test
    fun anAgreementToAnotherZoneIsNotEnough() {
        val other = checked(names.copy(zone = "example.com")).agreement()
        assertEquals("another zone before", LookupsOff.NOT_AGREED, lookupsOff(checked(names), other, false))
    }

    @Test
    fun zonesWithoutACheckBox() {
        for (zone in listOf("bok", "internal", "lan.home.arpa", "a.b.home.arpa")) assertFalse(zone, isPublicZone(zone))
    }

    @Test
    fun zonesWithACheckBox() {
        val zones = listOf(
            "example.com", "com", "dev", "lan", "a.bok", "bok.example.com", "a.internal", "internal.example.com", "bokk", "ebok",
            "myhome.arpa", "my-home.arpa", "home.arpa.example.com", "home.arpa.bok", "xhome.arpa", "arpa",
        )
        for (zone in zones) assertTrue(zone, isPublicZone(zone))
    }

    // --- version of the names

    @Test
    fun namesOfAVersion() {
        assertEquals(1, namesOf("""{"bok": "0.2.0", "nebula": "1.12.0", "interface": 1, "enroll": 1, "invite": 1, "names": 1}"""))
        assertEquals(2, namesOf("""{"interface": 1, "names": 2}"""))
        assertNull("only the interface", namesOf("""{"bok": "0.2.0", "nebula": "1.12.0", "interface": 1}"""))
        listOf("", " ", "null", "[]", "{}", "{", "not JSON", "[".repeat(100_000), """{"names": null}""", """{"names": {}}""")
            .forEach { assertNull(it.take(40), namesOf(it)) }
    }

    /** Only version() can be called. */
    private fun library(version: String): BokCore =
        Proxy.newProxyInstance(BokCore::class.java.classLoader, arrayOf(BokCore::class.java)) { _, method, _ ->
            check(method.name == "version") { method.name }
            version
        } as BokCore

    @Test
    fun aLibraryWithNamesIsAccepted() = assertNull(library("""{"bok": "0.2.0", "interface": 1, "names": 1}""").namesError())

    @Test
    fun aLibraryWithAnotherVersionIsRefused() {
        val error = library("""{"bok": "0.2.0", "interface": 1, "names": 7}""").namesError()
        assertTrue("$error names the wrong version", error != null && "7" in error)
        for (version in listOf("""{"bok": "0.2.0", "interface": 1}""", """{"interface": 1, "names": null}""", "", "not JSON")) {
            assertFalse(version, library(version).namesError().isNullOrBlank())
        }
    }
}
