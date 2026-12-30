package net.tigr.bok

import net.tigr.bok.core.RequestResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Section 9.1: RequestResult. */
class RequestResultTest {

    /** A result made of JSON fragments. A fragment that is null is left out. */
    private fun result(
        request: String? = "\"bokreq1:AAAA\"",
        check: String? = "\"WFQG-WM6W-TZKC-FPQQ\"",
        state: String? = "\"bokstate1:BBBB\"",
        extra: String? = null,
    ): String = listOfNotNull(
        request?.let { "\"request\": $it" },
        check?.let { "\"check\": $it" },
        state?.let { "\"state\": $it" },
        extra,
    ).joinToString(", ", "{", "}")

    private fun created(text: String): RequestResult.Created {
        val parsed = RequestResult.parse(text)
        assertTrue("${text.take(500)} gave $parsed", parsed is RequestResult.Created)
        return parsed as RequestResult.Created
    }

    private fun internal(vararg texts: String) = texts.forEach { text ->
        val parsed = RequestResult.parse(text)
        assertTrue("${text.take(500)} gave $parsed", parsed is RequestResult.Failed && parsed.code == "internal")
    }

    @Test
    fun validResult() {
        val expected = RequestResult.Created("bokreq1:AAAA", "WFQG-WM6W-TZKC-FPQQ", "bokstate1:BBBB")
        assertEquals(expected, RequestResult.parse(result()))
        assertEquals(expected, RequestResult.parse(result(extra = """"future": {"state": 5}, "x": null""")))
    }

    @Test
    fun everyFieldIsRequiredAsAText() {
        for (bad in listOf(null, "null", "\"\"", "5", "0", "true", "1.5", "{}", "[]", "[\"text\"]")) {
            internal(result(request = bad), result(check = bad), result(state = bad))
        }
        internal("{}")
    }

    @Test
    fun textsAreKeptExactly() {
        val text = " a\\u000a\\r\\n\\t\\u0000\\u200b\\u202e\\u00fc\\ud83d\\udd11 \\\"\\\\ "
        val expected = " a\n\r\n\t\u0000\u200b\u202e\u00fc\uD83D\uDD11 \"\\ "
        val parsed = created(result("\"$text\"", "\"$text\"", "\"$text\""))
        assertEquals(RequestResult.Created(expected, expected, expected), parsed)
        val long = "x".repeat(2000)
        assertEquals(RequestResult.Created(long, long, long), created(result("\"$long\"", "\"$long\"", "\"$long\"")))
    }

    @Test
    fun knownCodesAreKept() {
        for (code in listOf("name", "key", "internal")) {
            assertEquals(
                RequestResult.Failed(code, "text of the error"),
                RequestResult.parse("""{"code": "$code", "error": "text of the error"}"""),
            )
        }
    }

    @Test
    fun otherCodesBecomeInternal() {
        val expected = RequestResult.Failed("internal", "text of the error")
        // The second row belongs to other functions of the library.
        val codes = listOf("null", "\"\"", "\"NAME\"", "\" name\"", "\"disk\"", "7", "[]", "{}", "true") +
            listOf("format", "version", "other_device", "other_ca", "ca", "config", "keys", "cert").map { "\"$it\"" }
        for (code in codes) {
            assertEquals(code, expected, RequestResult.parse("""{"code": $code, "error": "text of the error"}"""))
        }
        assertEquals(expected, RequestResult.parse("""{"error": "text of the error"}"""))
    }

    @Test
    fun errorIsCleaned() {
        for (code in listOf("0000", "0009", "000a", "000d", "001b", "007f", "0085", "00ad", "200b", "2028", "202e", "feff")) {
            val parsed = RequestResult.parse("""{"code": "name", "error": "a\u${code}b"}""")
            assertEquals("U+$code", RequestResult.Failed("name", "a b"), parsed)
        }
        val parsed = RequestResult.parse("""{"code": "name", "error": "${"x".repeat(500)}${"y".repeat(500)}"}""")
        val error = (parsed as RequestResult.Failed).error
        assertTrue(error, error.startsWith("x".repeat(500)) && !error.contains('y') && error.length <= 510)
    }

    @Test
    fun errorWinsOverAResult() {
        assertEquals(
            RequestResult.Failed("name", "wrong"),
            RequestResult.parse(result(extra = """"code": "name", "error": "wrong"""")),
        )
    }

    @Test
    fun codeWithoutErrorIsInternal() = internal("""{"code": "name"}""")

    @Test
    fun errorOfAWrongTypeIsNoResult() {
        for (error in listOf("5", "true", "[]", "{}")) {
            val text = """{"code": "name", "error": $error}"""
            assertTrue(text, RequestResult.parse(text) is RequestResult.Failed)
        }
    }

    @Test
    fun toStringContainsNoSecret() {
        val parsed = created(result(state = "\"bokstate1:secret-of-the-device\""))
        assertFalse("$parsed", "$parsed".contains("secret"))
        assertFalse("$parsed", "${parsed.copy(check = "x")}".contains("secret"))
    }

    @Test
    fun garbageIsInternal() {
        internal(
            "", " ", "\u0000", "null", "true", "42", "\"text\"", "[]", "[${result()}]", "{", "}", "{]", "not JSON",
            "bokreq1:AAAA", "{\"request\"", "<html></html>", result().dropLast(1), result().drop(1),
        )
    }

    @Test
    fun hostileInputNeverThrows() {
        val deep = "[".repeat(100_000)
        internal(deep, "{\"a\":".repeat(100_000), "x".repeat(5_000_000), "\"".repeat(1_000_000))
        internal(result(state = deep), result(state = deep + "]".repeat(100_000)))
        internal(result(state = "1" + "0".repeat(100_000)), result(state = "1e999999999"))
        // Whether results of this size are accepted is not defined.
        RequestResult.parse(result(state = "\"${"x".repeat(5_000_000)}\""))
        RequestResult.parse("""{"code": "name", "error": "${"\\u0000".repeat(500_000)}"}""")
    }
}
