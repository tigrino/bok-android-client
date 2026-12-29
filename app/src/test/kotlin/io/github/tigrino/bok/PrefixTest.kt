package io.github.tigrino.bok

import io.github.tigrino.bok.core.Prefix
import io.github.tigrino.bok.core.network
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Section 3.1: Prefix. */
class PrefixTest {

    private fun accepted(text: String, address: String, length: Int) =
        assertEquals(text, Prefix(address, length), Prefix.parse(text))

    private fun refused(vararg texts: String) =
        texts.forEach { assertNull("accepted: <$it>", Prefix.parse(it)) }

    private fun network(text: String, address: String, length: Int) =
        assertEquals(text, Prefix(address, length), Prefix.parse(text)!!.network())

    @Test
    fun ipv4IsAccepted() {
        accepted("10.20.30.3/24", "10.20.30.3", 24)
        accepted("0.0.0.0/0", "0.0.0.0", 0)
        accepted("255.255.255.255/32", "255.255.255.255", 32)
    }

    @Test
    fun everyLengthInRangeIsAccepted() {
        for (length in 0..32) assertNotNull("$length", Prefix.parse("192.0.2.1/$length"))
        for (length in 0..128) assertNotNull("$length", Prefix.parse("2001:db8::1/$length"))
    }

    @Test
    fun lengthOutOfRangeIsRefused() {
        refused("192.0.2.1/33", "192.0.2.1/128", "2001:db8::1/129", "2001:db8::1/1000")
        refused("192.0.2.1/4294967296", "192.0.2.1/99999999999999999999")
    }

    @Test
    fun lengthMustBeADecimalNumberWithoutSign() {
        refused("192.0.2.1/", "192.0.2.1", "192.0.2.1/-1", "192.0.2.1/+24", "192.0.2.1/-0")
        refused("192.0.2.1/a", "192.0.2.1/0x18", "192.0.2.1/2.4", "192.0.2.1/24/24")
        refused("192.0.2.1/255.255.255.0", "2001:db8::1", "2001:db8::1/", "2001:db8::1/+64")
        // Digits of another script.
        refused("192.0.2.1/\u0662\u0664")
    }

    @Test
    fun ipv4MustBeFourDecimalNumbers() {
        refused("10.20/16", "10.20.30/24", "10.20.30.3.4/24", "169090563/24", "10.20..3/24")
        refused(".10.20.30.3/24", "10.20.30.3./24", "10.20.30.256/24", "256.20.30.3/24", "10.20.30.-3/24")
        refused("10.20.30.0x3/24", "10.20.30.+3/24", "10.20.30.a/24", "10.20.30.99999999999/24")
        refused("10.20.30.\u0663/24")
    }

    @Test
    fun ipv4WithLeadingZerosIsRefused() {
        refused("010.20.30.3/24", "10.20.030.3/24", "10.20.30.03/24", "10.20.30.003/24")
    }

    @Test
    fun spacesAreRefused() {
        refused(" 10.20.30.3/24", "10.20.30.3/24 ", "10.20.30.3 /24", "10.20.30.3/ 24", "10.20.30.3/24\n")
        refused("\t10.20.30.3/24", "10.20. 30.3/24", " 2001:db8::1/64", "2001:db8::1/64 ", "2001:db8:: 1/64")
    }

    @Test
    fun namesAndOtherTextsAreRefused() {
        refused("", "/", "/24", "example.com/24", "localhost/8", "example.com", "default", "any/0")
        refused("null", "a/b/c", "0/0")
    }

    @Test
    fun ipv6BecomesCanonical() {
        accepted("2001:db8::1/64", "2001:db8::1", 64)
        accepted("2001:DB8:0:0::1/64", "2001:db8::1", 64)
        accepted("2001:0db8:0000:0000:0000:0000:0000:000A/128", "2001:db8::a", 128)
        accepted("::/0", "::", 0)
        accepted("0:0:0:0:0:0:0:0/0", "::", 0)
        accepted("::1/128", "::1", 128)
        accepted("0:0:0:0:0:0:0:1/128", "::1", 128)
        accepted("2001:db8:0:0:0:0:0:0/32", "2001:db8::", 32)
    }

    @Test
    fun ipv6ZerosAreShortenedAsInRfc5952() {
        // The longest run is shortened.
        accepted("2001:db8:0:0:1:0:0:0/64", "2001:db8:0:0:1::", 64)
        accepted("2001:db8:0:1:0:0:0:1/64", "2001:db8:0:1::1", 64)
        // Of two runs with the same length the first is shortened.
        accepted("2001:db8:0:0:1:0:0:1/64", "2001:db8::1:0:0:1", 64)
        accepted("2001:db8:0:0:1::1/64", "2001:db8::1:0:0:1", 64)
        // A single group of zeros is not shortened.
        accepted("2001:db8:0:1:1:1:1:1/64", "2001:db8:0:1:1:1:1:1", 64)
        accepted("2001:db8::1:1:1:1:1/64", "2001:db8:0:1:1:1:1:1", 64)
        accepted("2001:db8:1:1:1:1:1::/112", "2001:db8:1:1:1:1:1:0", 112)
    }

    @Test
    fun equalIpv6PrefixesAreEqualObjects() {
        val forms = listOf("2001:db8::1/64", "2001:DB8::1/64", "2001:db8:0:0:0:0:0:1/64", "2001:0db8::0001/64")
        assertEquals(1, forms.map { Prefix.parse(it) }.toSet().size)
    }

    @Test
    fun wrongIpv6IsRefused() {
        refused("2001:db8/32", "2001:db8:1:2:3:4:5/64", "2001:db8:1:2:3:4:5:6:7/64", "2001:db8::1::2/64")
        refused("2001:db8:::1/64", ":2001:db8::1/64", "2001:db8::1:/64", "2001:db8::g/64", ":/0", ":::/0")
        refused("2001:db8::12345/64", "2001:db8:1:2:3:4:5:6::/64", "2001:db8::-1/64")
    }

    @Test
    fun ipv6WithBracketsOrZoneIsRefused() {
        refused("[2001:db8::1]/64", "[2001:db8::1/64]", "[::]/0")
        refused("2001:db8::1%eth0/64", "2001:db8::1%1/64", "2001:db8::1%/64", "2001:db8::1/64%eth0")
    }

    @Test
    fun ipv4MappedIntoIpv6IsRefused() {
        refused("::ffff:192.0.2.1/120", "::FFFF:192.0.2.1/128", "::ffff:c000:201/120")
        refused("0:0:0:0:0:ffff:c000:0201/120", "0:0:0:0:0:ffff:192.0.2.1/128")
    }

    @Test
    fun networkClearsHostBitsOfIpv4() {
        network("10.20.30.3/24", "10.20.30.0", 24)
        network("192.0.2.255/32", "192.0.2.255", 32)
        network("192.0.2.255/31", "192.0.2.254", 31)
        network("192.0.2.200/25", "192.0.2.128", 25)
        network("203.0.113.255/7", "202.0.0.0", 7)
        network("203.0.113.255/1", "128.0.0.0", 1)
        network("203.0.113.255/0", "0.0.0.0", 0)
        network("10.20.30.0/24", "10.20.30.0", 24)
    }

    @Test
    fun networkClearsHostBitsOfIpv6() {
        network("2001:db8::1/64", "2001:db8::", 64)
        network("2001:db8::1/128", "2001:db8::1", 128)
        network("2001:db8::ff/121", "2001:db8::80", 121)
        network("2001:db8:ffff:ffff::1/33", "2001:db8:8000::", 33)
        network("2001:db8::1/16", "2001::", 16)
        network("2001:db8::1/3", "2000::", 3)
        network("2001:db8::1/0", "::", 0)
    }

    @Test
    fun networkIsCanonical() {
        // Clearing bits creates a longer run of zeros.
        network("2001:db8:0:0:1:0:0:1/64", "2001:db8::", 64)
        assertEquals(Prefix("2001:db8::", 64), Prefix("2001:DB8:0:0::1", 64).network())
    }

    @Test
    fun networkOfANetworkIsTheSame() {
        for (length in 0..32) {
            val once = Prefix("203.0.113.255", length).network()
            assertEquals(once, once.network())
        }
        for (length in 0..128) {
            val once = Prefix("2001:db8:ffff:ffff:ffff:ffff:ffff:ffff", length).network()
            assertEquals(once, once.network())
            assertEquals(once, Prefix.parse("${once.address}/${once.length}"))
        }
    }
}
