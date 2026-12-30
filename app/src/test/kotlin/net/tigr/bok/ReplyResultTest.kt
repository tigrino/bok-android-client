package net.tigr.bok

import net.tigr.bok.core.ReplyResult
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Section 9.1: ReplyResult. */
class ReplyResultTest {

    /** A result made of JSON fragments. A fragment that is null is left out. */
    private fun result(
        network: String? = "\"example-net\"",
        caCheck: String? = "\"7W2T-K3N7-R1QP-EB95\"",
        known: String? = "false",
        created: String? = "\"2026-12-30T00:00:00Z\"",
        config: String? = "\"bok: {}\\n\"",
        keys: String? = "\"bok1:AAAA\\n\"",
        pki: String? = pki(),
        extra: String? = null,
    ): String = listOfNotNull(
        network?.let { "\"network\": $it" },
        caCheck?.let { "\"ca_check\": $it" },
        known?.let { "\"known\": $it" },
        created?.let { "\"created\": $it" },
        config?.let { "\"config\": $it" },
        keys?.let { "\"keys\": $it" },
        pki?.let { "\"pki\": $it" },
        extra,
    ).joinToString(", ", "{", "}")

    private fun pki(ca: String? = "\"CA\\n\"", cert: String? = "\"CERT\\n\"", key: String? = "\"KEY\\n\""): String =
        listOfNotNull(ca?.let { "\"ca\": $it" }, cert?.let { "\"cert\": $it" }, key?.let { "\"key\": $it" })
            .joinToString(", ", "{", "}")

    private fun opened(text: String): ReplyResult.Opened {
        val parsed = ReplyResult.parse(text)
        assertTrue("${text.take(500)} gave $parsed", parsed is ReplyResult.Opened)
        return parsed as ReplyResult.Opened
    }

    private fun internal(vararg texts: String) = texts.forEach { text ->
        val parsed = ReplyResult.parse(text)
        assertTrue("${text.take(500)} gave $parsed", parsed is ReplyResult.Failed && parsed.code == "internal")
    }

    private fun fields(json: String) = JSONObject(json).let { o -> o.keys().asSequence().toSet().associateWith { o.get(it) } }

    @Test
    fun validResult() {
        val parsed = opened(result())
        assertEquals("example-net", parsed.network)
        assertEquals("7W2T-K3N7-R1QP-EB95", parsed.caCheck)
        assertEquals(false, parsed.known)
        assertEquals("2026-12-30T00:00:00Z", parsed.created)
        assertEquals("bok: {}\n", parsed.config)
        assertEquals("bok1:AAAA\n", parsed.keys)
        assertEquals(mapOf("ca" to "CA\n", "cert" to "CERT\n", "key" to "KEY\n"), fields(parsed.pki))
        assertEquals(true, opened(result(known = "true")).known)
    }

    @Test
    fun unknownFieldsAreIgnored() {
        assertEquals(opened(result()), opened(result(extra = """"future": {"known": 1}, "x": null""")))
    }

    @Test
    fun everyTextIsRequired() {
        for (bad in listOf(null, "null", "5", "0", "true", "1.5", "{}", "[]", "[\"text\"]")) {
            internal(
                result(network = bad), result(caCheck = bad), result(created = bad),
                result(config = bad), result(keys = bad),
            )
        }
        internal("{}")
    }

    @Test
    fun onlyTheNetworkCanBeEmpty() {
        assertEquals("", opened(result(network = "\"\"")).network)
        val empty = "\"\""
        internal(result(caCheck = empty), result(created = empty), result(config = empty), result(keys = empty))
    }

    /** A wrong reading as true would skip the comparison of the code. */
    @Test
    fun knownMustBeABoolean() {
        for (bad in listOf(null, "null", "\"true\"", "\"false\"", "\"TRUE\"", "\"\"", "1", "0", "1.0", "[true]", "{}")) {
            internal(result(known = bad))
        }
    }

    @Test
    fun createdMustBeATime() {
        for (time in listOf("2026-12-30T00:00:00Z", "1970-01-01T00:00:00Z", "2028-02-29T23:59:59Z", "2106-02-07T06:28:15Z")) {
            assertEquals(time, opened(result(created = "\"$time\"")).created)
        }
        val wrong = listOf(
            " ", "null", "today", "2026-12-30", "2026-12-30T00:00:00", "2026-12-30 00:00:00Z", "30.12.2026", "1798588800",
            "2026-13-30T00:00:00Z", "2026-02-30T00:00:00Z", "2027-02-29T00:00:00Z", "2026-12-30T25:00:00Z", "T00:00:00Z",
            "2026-12-30T00:00:00Z x", "2026-12-30T00:00:00Z\\n",
        )
        for (time in wrong) internal(result(created = "\"$time\""))
        internal(result(created = "1798588800"))
    }

    @Test
    fun pkiMustBeAnObjectWithThreeTexts() {
        for (bad in listOf(null, "null", "\"\"", "\"text\"", "\"{}\"", "5", "true", "[]", "{}")) internal(result(pki = bad))
        // The object as a text is another type.
        internal(result(pki = JSONObject.quote(pki())))
        for (bad in listOf(null, "null", "\"\"", "\" \"", "\"\\n\\t \\r\\n\"", "5", "true", "{}", "[]", "[\"text\"]")) {
            internal(result(pki = pki(ca = bad)), result(pki = pki(cert = bad)), result(pki = pki(key = bad)))
        }
    }

    @Test
    fun textsAreKeptExactly() {
        val text = " a\\u000a\\r\\n\\t\\u0000\\u200b\\u202e\\ufeff\\u00fc\\ud83d\\udd11 \\\"\\\\ </x> "
        val expected = " a\n\r\n\t\u0000\u200b\u202e\ufeff\u00fc\uD83D\uDD11 \"\\ </x> "
        val quoted = "\"$text\""
        val parsed = opened(result(caCheck = quoted, config = quoted, keys = quoted, pki = pki(quoted, quoted, quoted)))
        assertEquals(expected, parsed.caCheck)
        assertEquals(expected, parsed.config)
        assertEquals(expected, parsed.keys)
        assertEquals(mapOf("ca" to expected, "cert" to expected, "key" to expected), fields(parsed.pki))
    }

    @Test
    fun longTextsAreKept() {
        // A reply has at most 64 KiB, and three quarters of it are left after the decoding.
        val config = "# line with \"quotes\"\n".repeat(2300)
        val ca = "-----BEGIN EXAMPLE-----\nQUJD\n".repeat(100)
        val parsed = opened(result(config = JSONObject.quote(config), pki = pki(ca = JSONObject.quote(ca))))
        assertEquals(config, parsed.config)
        assertEquals(ca, fields(parsed.pki)["ca"])
    }

    /** The sender of the reply chooses the name. */
    @Test
    fun networkIsCleaned() {
        val codes = listOf(
            "0000", "0007", "0009", "000a", "000d", "001b", "007f", "0085", "2028", "2029",
            "00ad", "200b", "200e", "202e", "2066", "2069", "feff",
        )
        for (code in codes) assertEquals("U+$code", "a b", opened(result(network = "\"a\\u${code}b\"")).network)
        assertEquals("x".repeat(500), opened(result(network = "\"${"x".repeat(500)}\"")).network)
        val cut = opened(result(network = "\"${"x".repeat(500)}${"y".repeat(500)}\"")).network
        assertTrue(cut, cut.startsWith("x".repeat(500)) && !cut.contains('y') && cut.length <= 510)
        assertEquals("B\u00fcro \"5\" \u96fb", opened(result(network = "\"B\\u00fcro \\\"5\\\" \\u96fb\"")).network)
    }

    @Test
    fun errorIsCleaned() {
        for (code in listOf("0000", "0009", "000a", "000d", "001b", "007f", "0085", "00ad", "200b", "2028", "202e", "feff")) {
            val parsed = ReplyResult.parse("""{"code": "format", "error": "a\u${code}b"}""")
            assertEquals("U+$code", ReplyResult.Failed("format", "a b"), parsed)
        }
        val parsed = ReplyResult.parse("""{"code": "format", "error": "${"x".repeat(500)}${"y".repeat(500)}"}""")
        val error = (parsed as ReplyResult.Failed).error
        assertTrue(error, error.startsWith("x".repeat(500)) && !error.contains('y') && error.length <= 510)
    }

    @Test
    fun knownCodesAreKept() {
        for (code in listOf("format", "version", "other_device", "other_ca", "ca", "internal")) {
            assertEquals(
                ReplyResult.Failed(code, "text of the error"),
                ReplyResult.parse("""{"code": "$code", "error": "text of the error"}"""),
            )
        }
    }

    @Test
    fun otherCodesBecomeInternal() {
        val expected = ReplyResult.Failed("internal", "text of the error")
        // The second row belongs to other functions of the library.
        val codes = listOf("null", "\"\"", "\"CA\"", "\"ca \"", "\"other-ca\"", "\"disk\"", "7", "[]", "{}", "true") +
            listOf("name", "key", "config", "keys", "cert", "cert_expired", "cert_not_yet_valid").map { "\"$it\"" }
        for (code in codes) {
            assertEquals(code, expected, ReplyResult.parse("""{"code": $code, "error": "text of the error"}"""))
        }
        assertEquals(expected, ReplyResult.parse("""{"error": "text of the error"}"""))
    }

    @Test
    fun errorWinsOverAResult() {
        assertEquals(
            ReplyResult.Failed("other_ca", "wrong"),
            ReplyResult.parse(result(known = "true", extra = """"code": "other_ca", "error": "wrong"""")),
        )
    }

    @Test
    fun codeWithoutErrorIsInternal() = internal("""{"code": "format"}""")

    @Test
    fun errorOfAWrongTypeIsNoResult() {
        for (error in listOf("5", "true", "[]", "{}")) {
            val text = """{"code": "format", "error": $error}"""
            assertTrue(text, ReplyResult.parse(text) is ReplyResult.Failed)
        }
    }

    @Test
    fun toStringContainsNoSecret() {
        val parsed = opened(result(keys = "\"bok1:secret-of-the-network\"", pki = pki(key = "\"secret-of-the-device\"")))
        assertFalse("$parsed", "$parsed".contains("secret"))
        assertFalse("$parsed", "${parsed.copy(known = true)}".contains("secret"))
    }

    @Test
    fun garbageIsInternal() {
        internal(
            "", " ", "\u0000", "null", "true", "42", "\"text\"", "[]", "[${result()}]", "{", "}", "{]", "not JSON",
            "bokrep1:AAAA", "{\"network\"", "<html></html>", result().dropLast(1), result().drop(1),
        )
    }

    @Test
    fun hostileInputNeverThrows() {
        val deep = "[".repeat(100_000)
        val closed = deep + "]".repeat(100_000)
        internal(deep, "{\"a\":".repeat(100_000), "x".repeat(5_000_000), "\"".repeat(1_000_000))
        internal(result(config = closed), result(pki = closed), result(pki = pki(key = closed)), result(known = closed))
        internal(result(known = "1" + "0".repeat(100_000)), result(created = "1e999999999"))
        internal(result(created = "\"${"9".repeat(200_000)}\""))
        // Longer than 512 Ki characters.
        internal(result(config = "\"${"x".repeat(512 shl 10)}\""), result(network = "\"${"\\u202e".repeat(500_000)}\""))
        internal("""{"code": "format", "error": "${"\\u0000".repeat(500_000)}"}""")
        assertTrue(ReplyResult.parse(result(config = "\"${"x".repeat(500_000)}\"")) is ReplyResult.Opened)
    }
}
