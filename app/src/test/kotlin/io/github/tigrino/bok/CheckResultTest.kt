package io.github.tigrino.bok

import io.github.tigrino.bok.core.CheckResult
import io.github.tigrino.bok.core.Dns
import io.github.tigrino.bok.core.Prefix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Section 3.1: CheckResult. */
class CheckResultTest {

    private val certificate = """{"name": "phone", "not_after": "2027-12-01T00:00:00Z"}"""

    /** A result made of JSON fragments. A fragment that is null is left out. */
    private fun result(
        certificate: String? = this.certificate,
        networks: String? = """["10.20.30.7/24"]""",
        routes: String? = """[{"route": "192.0.2.0/24"}]""",
        mtu: String? = "1300",
        dns: String? = """{"servers": [], "search_domains": [], "match_domains": []}""",
        warnings: String? = "[]",
        extra: String? = null,
    ): String = listOfNotNull(
        certificate?.let { "\"certificate\": $it" },
        networks?.let { "\"networks\": $it" },
        routes?.let { "\"unsafe_routes\": $it" },
        mtu?.let { "\"mtu\": $it" },
        dns?.let { "\"dns\": $it" },
        warnings?.let { "\"warnings\": $it" },
        extra,
    ).joinToString(", ", "{", "}")

    private fun valid(text: String): CheckResult.Valid {
        val parsed = CheckResult.parse(text)
        assertTrue("${text.take(500)} gave $parsed", parsed is CheckResult.Valid)
        return parsed as CheckResult.Valid
    }

    private fun internal(vararg texts: String) = texts.forEach { text ->
        val parsed = CheckResult.parse(text)
        assertTrue("${text.take(500)} gave $parsed", parsed is CheckResult.Invalid && parsed.code == "internal")
    }

    @Test
    fun exampleOfTheDesign() {
        val text = """
            {"certificate": {"name": "phone", "not_before": "2026-12-01T00:00:00Z", "not_after": "2027-12-01T00:00:00Z"},
             "networks": ["10.20.30.7/24"], "unsafe_routes": [{"route": "192.0.2.0/24"}], "mtu": 1300,
             "dns": {"servers": [], "search_domains": [], "match_domains": []}, "warnings": ["first"]}
        """.trimIndent()
        val expected = CheckResult.Valid(
            networks = listOf(Prefix("10.20.30.7", 24)),
            routes = listOf(Prefix("192.0.2.0", 24)),
            mtu = 1300,
            deviceName = "phone",
            notAfter = "2027-12-01T00:00:00Z",
            dns = Dns(emptyList(), emptyList(), emptyList()),
            warnings = listOf("first"),
        )
        assertEquals(expected, CheckResult.parse(text))
    }

    @Test
    fun severalValuesKeepTheirOrder() {
        val parsed = valid(
            result(
                networks = """["10.20.30.7/24", "2001:DB8:0:0::7/64"]""",
                routes = """[{"route": "0.0.0.0/0"}, {"route": "::/0"}, {"route": "198.51.100.0/24"}]""",
                dns = """{"servers": ["192.0.2.53", "2001:db8::53"], "search_domains": ["example.com"],
                    "match_domains": ["a.example.com", "b.example.com"]}""",
                warnings = """["first", "second"]""",
            ),
        )
        assertEquals(listOf(Prefix("10.20.30.7", 24), Prefix("2001:db8::7", 64)), parsed.networks)
        assertEquals(listOf(Prefix("0.0.0.0", 0), Prefix("::", 0), Prefix("198.51.100.0", 24)), parsed.routes)
        assertEquals(
            Dns(listOf("192.0.2.53", "2001:db8::53"), listOf("example.com"), listOf("a.example.com", "b.example.com")),
            parsed.dns,
        )
        assertEquals(listOf("first", "second"), parsed.warnings)
    }

    @Test
    fun requiredFieldsMissing() {
        internal(
            result(certificate = null),
            result(certificate = """{"not_after": "2027-12-01T00:00:00Z"}"""),
            result(certificate = """{"name": "phone"}"""),
            result(certificate = "{}"),
            result(networks = null),
            result(networks = "[]"),
            result(mtu = null),
            "{}",
        )
    }

    @Test
    fun requiredFieldsNull() {
        internal(
            result(certificate = "null"),
            result(certificate = """{"name": null, "not_after": "2027-12-01T00:00:00Z"}"""),
            result(certificate = """{"name": "phone", "not_after": null}"""),
            result(networks = "null"),
            result(mtu = "null"),
        )
    }

    @Test
    fun optionalFieldsMissing() {
        assertEquals(emptyList<Prefix>(), valid(result(routes = null)).routes)
        assertEquals(null, valid(result(dns = null)).dns)
        assertEquals(emptyList<String>(), valid(result(warnings = null)).warnings)
        valid(result(routes = null, dns = null, warnings = null))
    }

    @Test
    fun optionalFieldsNull() {
        assertEquals(emptyList<Prefix>(), valid(result(routes = "null")).routes)
        assertEquals(null, valid(result(dns = "null")).dns)
        assertEquals(emptyList<String>(), valid(result(warnings = "null")).warnings)
    }

    @Test
    fun listsOfDnsCanBeMissingOrNull() {
        val expected = Dns(listOf("192.0.2.53"), emptyList(), emptyList())
        assertEquals(expected, valid(result(dns = """{"servers": ["192.0.2.53"]}""")).dns)
        assertEquals(
            expected,
            valid(result(dns = """{"servers": ["192.0.2.53"], "search_domains": null, "match_domains": null}""")).dns,
        )
        assertEquals(
            Dns(emptyList(), listOf("example.com"), emptyList()),
            valid(result(dns = """{"servers": null, "search_domains": ["example.com"]}""")).dns,
        )
    }

    @Test
    fun wrongTypesOfCertificate() {
        internal(
            result(certificate = "\"phone\""),
            result(certificate = "[]"),
            result(certificate = "1"),
            result(certificate = """{"name": 5, "not_after": "2027-12-01T00:00:00Z"}"""),
            result(certificate = """{"name": ["phone"], "not_after": "2027-12-01T00:00:00Z"}"""),
            result(certificate = """{"name": "phone", "not_after": 1827532800}"""),
            result(certificate = """{"name": "phone", "not_after": {}}"""),
        )
    }

    @Test
    fun wrongFormsOfNetworks() {
        internal(
            result(networks = "\"10.20.30.7/24\""),
            result(networks = "{}"),
            result(networks = "[1]"),
            result(networks = "[null]"),
            result(networks = """["10.20.30.7"]"""),
            result(networks = """["10.20.30.7/33"]"""),
            result(networks = """["example.com/24"]"""),
            // One wrong entry is enough.
            result(networks = """["10.20.30.7/24", "x"]"""),
            result(networks = """["10.20.30.7/24", null]"""),
            result(networks = """["::ffff:192.0.2.1/120"]"""),
        )
    }

    @Test
    fun wrongFormsOfRoutes() {
        internal(
            result(routes = "\"192.0.2.0/24\""),
            result(routes = "{}"),
            result(routes = """["192.0.2.0/24"]"""),
            result(routes = "[null]"),
            result(routes = "[{}]"),
            result(routes = """[{"route": null}]"""),
            result(routes = """[{"route": 5}]"""),
            result(routes = """[{"route": "192.0.2.0"}]"""),
            result(routes = """[{"route": "192.0.2.0/24"}, {"route": "x"}]"""),
        )
    }

    @Test
    fun wrongFormsOfMtu() {
        internal(
            result(mtu = "\"1300\""),
            result(mtu = "\"big\""),
            result(mtu = "1300.5"),
            result(mtu = "true"),
            result(mtu = "[1300]"),
            result(mtu = "{}"),
            // Does not fit. 4294968596 would be 1300 if it were cut to 32 bits.
            result(mtu = "4294968596"),
            result(mtu = "1e30"),
        )
    }

    @Test
    fun wrongFormsOfDns() {
        internal(
            result(dns = "\"192.0.2.53\""),
            result(dns = """["192.0.2.53"]"""),
            result(dns = "true"),
            result(dns = """{"servers": "192.0.2.53"}"""),
            result(dns = """{"servers": [53]}"""),
            result(dns = """{"servers": [null]}"""),
            result(dns = """{"servers": [], "search_domains": "example.com"}"""),
            result(dns = """{"servers": [], "search_domains": [1]}"""),
            result(dns = """{"servers": [], "match_domains": {}}"""),
            result(dns = """{"servers": [], "match_domains": [[]]}"""),
        )
    }

    @Test
    fun wrongFormsOfWarnings() {
        internal(
            result(warnings = "\"careful\""),
            result(warnings = "{}"),
            result(warnings = "[1]"),
            result(warnings = "[null]"),
            result(warnings = """["careful", {}]"""),
        )
    }

    @Test
    fun unknownFieldsAreIgnored() {
        val parsed = valid(
            result(
                certificate = """{"name": "phone", "not_after": "2027-12-01T00:00:00Z", "groups": ["a"], "x": null}""",
                routes = """[{"route": "192.0.2.0/24", "via": "10.20.30.1", "mtu": "x"}]""",
                dns = """{"servers": [], "port": 53}""",
                extra = """"future": {"networks": 5}""",
            ),
        )
        assertEquals(valid(result()), parsed)
    }

    @Test
    fun knownCodesAreKept() {
        for (code in listOf("config", "keys", "ca", "cert", "key", "cert_expired", "cert_not_yet_valid", "internal")) {
            assertEquals(
                CheckResult.Invalid(code, "text of the error"),
                CheckResult.parse("""{"code": "$code", "error": "text of the error"}"""),
            )
        }
    }

    @Test
    fun missingOrUnknownCodeBecomesInternal() {
        val expected = CheckResult.Invalid("internal", "text of the error")
        assertEquals(expected, CheckResult.parse("""{"error": "text of the error"}"""))
        assertEquals(expected, CheckResult.parse("""{"code": null, "error": "text of the error"}"""))
        assertEquals(expected, CheckResult.parse("""{"code": "", "error": "text of the error"}"""))
        assertEquals(expected, CheckResult.parse("""{"code": "disk", "error": "text of the error"}"""))
        assertEquals(expected, CheckResult.parse("""{"code": "KEYS", "error": "text of the error"}"""))
        assertEquals(expected, CheckResult.parse("""{"code": 7, "error": "text of the error"}"""))
    }

    @Test
    fun ordinaryTextOfTheErrorIsKept() {
        val parsed = CheckResult.parse("""{"code": "config", "error": "line 1: \"x\" \u00fc \\ <y>", "line": 1}""")
        assertEquals(CheckResult.Invalid("config", "line 1: \"x\" \u00fc \\ <y>"), parsed)
    }

    /** The same text in all places where a text of the library gets into a result. */
    private fun cleaned(json: String): List<String> = listOf(
        (CheckResult.parse("""{"code": "config", "error": "$json"}""") as CheckResult.Invalid).error,
        valid(result(warnings = """["$json"]""")).warnings.single(),
        valid(result(certificate = """{"name": "$json", "not_after": "2027-12-01T00:00:00Z"}""")).deviceName,
    )

    @Test
    fun invisibleCharactersBecomeASpace() {
        val codes = listOf(
            // Control characters and line breaks
            "0000", "0007", "0009", "000a", "000d", "001b", "007f", "0085", "2028", "2029",
            // Format characters: soft hyphen, zero width, direction, byte order mark
            "00ad", "200b", "200e", "202e", "2066", "2069", "feff",
        )
        for (code in codes) cleaned("a\\u${code}b").forEach { assertEquals("U+$code", "a b", it) }
    }

    @Test
    fun formatCharactersOutsideTheBasicPlaneAreRemoved() {
        // U+E0041, an invisible tag character.
        for (text in cleaned("a\\udb40\\udc41b")) {
            assertTrue(text, text.startsWith("a ") && text.endsWith(" b"))
            assertEquals("", text.filter { it.isSurrogate() })
        }
    }

    @Test
    fun longTextsAreCutAfter500Characters() {
        val limit = "x".repeat(500)
        cleaned(limit).forEach { assertEquals(limit, it) }
        // A mark that something is missing may follow.
        for (text in cleaned(limit + "y".repeat(500))) {
            assertTrue(text, text.startsWith(limit) && !text.contains('y') && text.length <= 510)
        }
    }

    @Test
    fun answersOverTheLimitAreInternal() {
        val limit = 256 * 1024
        val text = result()
        assertEquals(valid(text), valid("{" + " ".repeat(limit - text.length) + text.drop(1)))
        internal("{" + " ".repeat(limit + 1 - text.length) + text.drop(1))
        val error = """{"code": "keys", "error": "wrong"}"""
        internal("{" + " ".repeat(limit + 1 - error.length) + error.drop(1))
    }

    @Test
    fun errorWinsOverAValidResult() {
        assertEquals(
            CheckResult.Invalid("ca", "wrong"),
            CheckResult.parse(result(extra = """"code": "ca", "error": "wrong"""")),
        )
    }

    @Test
    fun codeWithoutErrorIsNotAKnownError() {
        internal("""{"code": "config"}""")
    }

    @Test
    fun garbageIsInternal() {
        internal(
            "", " ", "\u0000", "null", "true", "42", "\"text\"", "[]", "[{}]", "{", "}", "{]", "not JSON",
            "{\"certificate\"", "<html></html>", result().dropLast(1), result().drop(1), "[".repeat(100_000),
        )
    }
}
