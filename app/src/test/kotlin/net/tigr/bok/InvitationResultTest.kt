package net.tigr.bok

import net.tigr.bok.core.BokCore
import net.tigr.bok.core.ReplyResult
import net.tigr.bok.core.inviteError
import net.tigr.bok.core.inviteOf
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Section 9.7, and sections 14.2 and 14.5 of the library: ReplyResult.parseInvitation, inviteOf and inviteError. */
class InvitationResultTest {

    /** Every code that the library has for an invitation. */
    private val codes = listOf(
        "format", "version", "not_encrypted", "password_needed", "password_wrong", "other_ca", "ca", "internal",
    )

    private fun result(change: JSONObject.() -> Unit = {}): String = JSONObject()
        .put("network", "example-net").put("ca_check", "7W2T-K3N7-R1QP-EB95").put("known", false)
        .put("created", "2026-12-30T00:00:00Z").put("config", "bok: {}\n").put("keys", "bok1:AAAA\n")
        .put("pki", JSONObject().put("ca", "CA\n").put("cert", "CERT\n").put("key", "KEY\n"))
        .apply(change).toString()

    private fun error(code: Any?, text: Any? = "text of the error") = JSONObject().put("code", code).put("error", text).toString()

    private fun opened(text: String): ReplyResult.Opened {
        val parsed = ReplyResult.parseInvitation(text)
        return parsed as? ReplyResult.Opened ?: throw AssertionError("${text.take(300)} gave $parsed")
    }

    private fun internal(vararg texts: String) = texts.forEach { text ->
        val parsed = ReplyResult.parseInvitation(text)
        assertTrue("${text.take(300)} gave $parsed", parsed is ReplyResult.Failed && parsed.code == "internal")
    }

    @Test
    fun aValidResultHasEveryField() {
        val parsed = opened(result())
        assertEquals("example-net", parsed.network)
        assertEquals("7W2T-K3N7-R1QP-EB95", parsed.caCheck)
        assertEquals(false, parsed.known)
        assertEquals("2026-12-30T00:00:00Z", parsed.created)
        assertEquals("bok: {}\n", parsed.config)
        assertEquals("bok1:AAAA\n", parsed.keys)
        val pki = JSONObject(parsed.pki)
        assertEquals(listOf("CA\n", "CERT\n", "KEY\n"), listOf("ca", "cert", "key").map { pki.getString(it) })
        assertEquals(true, opened(result { put("known", true) }).known)
    }

    /** It has the same result as enrollOpen, section 9.7. */
    @Test
    fun resultsAreReadLikeThoseOfReplies() {
        for (text in listOf(result(), result { put("known", true) }, result { put("network", "") }, result { put("later", 1) })) {
            assertEquals(ReplyResult.parse(text), ReplyResult.parseInvitation(text))
        }
    }

    @Test
    fun everyCodeIsKept() {
        for (code in codes) {
            assertEquals(ReplyResult.Failed(code, "text of the error"), ReplyResult.parseInvitation(error(code)))
        }
    }

    /** The first ones belong to other functions of the library. */
    @Test
    fun otherCodesBecomeInternal() {
        val others = listOf(
            "other_device", "name", "key", "config", "keys", "cert", "cert_expired", "cert_not_yet_valid",
            "", " ", "CA", "ca ", "Format", "password", "password-wrong", "not_encrypted\n", "disk", 7, true, JSONObject(), JSONObject.NULL,
        )
        for (code in others) {
            assertEquals("<$code>", ReplyResult.Failed("internal", "text of the error"), ReplyResult.parseInvitation(error(code)))
        }
        assertEquals(ReplyResult.Failed("internal", "alone"), ReplyResult.parseInvitation("""{"error": "alone"}"""))
    }

    /** A reply is never answered with these, section 9.1. */
    @Test
    fun codesOfInvitationsAreUnknownInReplies() {
        for (code in listOf("not_encrypted", "password_needed", "password_wrong")) {
            assertEquals(ReplyResult.Failed("internal", "text of the error"), ReplyResult.parse(error(code)))
        }
    }

    @Test
    fun anErrorWinsOverAResult() {
        val text = result { put("known", true).put("code", "password_wrong").put("error", "wrong") }
        assertEquals(ReplyResult.Failed("password_wrong", "wrong"), ReplyResult.parseInvitation(text))
    }

    @Test
    fun missingFieldsAndWrongTypesAreInternal() {
        for (name in listOf("network", "ca_check", "known", "created", "config", "keys", "pki")) {
            internal(result { remove(name) }, result { put(name, JSONObject.NULL) }, result { put(name, 5) })
            if (name != "network") internal(result { put(name, "") })
        }
        for (name in listOf("ca", "cert", "key")) {
            for (bad in listOf(null, "", " \n", 5, JSONObject.NULL)) internal(result { getJSONObject("pki").put(name, bad) })
        }
        internal(result { put("known", "true") }, result { put("created", "today") }, """{"code": "format"}""")
    }

    @Test
    fun brokenAnswersAreInternal() {
        internal(
            "", " ", "null", "true", "42", "[]", "{}", "{", "not JSON", "bokinv1:AAAA", result().dropLast(1), result().drop(1),
            "[".repeat(100_000), "{\"a\":".repeat(100_000), "x".repeat(3_000_000),
            // More than 512 Ki characters.
            result { put("config", "x".repeat(512 shl 10)) },
        )
        for (wrong in listOf(5, true, JSONObject(), JSONObject.NULL)) {
            val parsed = ReplyResult.parseInvitation(error("format", wrong))
            assertTrue("$wrong gave $parsed", parsed is ReplyResult.Failed)
        }
    }

    /** Whoever makes an invitation chooses the name. */
    @Test
    fun textsForTheScreenAreCleaned() {
        assertEquals("a b", opened(result { put("network", "a\u202eb") }).network)
        assertEquals("a b", opened(result { put("network", "a\nb") }).network)
        assertEquals(ReplyResult.Failed("ca", "a b"), ReplyResult.parseInvitation(error("ca", "a\nb")))
    }

    @Test
    fun toStringContainsNoSecret() {
        val parsed = opened(result { put("keys", "secret").put("config", "secret").getJSONObject("pki").put("key", "secret") })
        assertFalse("$parsed", "$parsed".contains("secret"))
    }

    // --- the version of the library

    private fun version(invite: String?, number: Int = 1) =
        """{"bok": "0.2.0", "nebula": "1.12.0", "interface": $number, "enroll": 1${invite?.let { ", \"invite\": $it" }.orEmpty()}}"""

    private fun inviteError(version: String): String? = object : BokCore {
        private fun unused(): Nothing = throw AssertionError("only the version is needed")
        override fun version() = version
        override fun check(config: String, keys: String, pki: String?) = unused()
        override fun startNames(config: String, keys: String, pki: String?, names: String?, tunFd: Int, logFd: Int, namesFd: Int) = unused()
        override fun names(config: String?, pki: String?, names: String?) = unused()
        override fun await() = unused()
        override fun stop() = unused()
        override fun rebind() = unused()
        override fun status() = unused()
        override fun enrollRequest(name: String) = unused()
        override fun enrollOpen(state: String, reply: String, knownCa: String?) = unused()
        override fun inviteOpen(invitation: String, scanned: Boolean, password: String?, knownCa: String?) = unused()
        override fun updateBegin(used: String?, seen: String?, ask: Boolean, problem: String?, problemWith: String?) = unused()
        override fun updateWait() = unused()
    }.inviteError()

    @Test
    fun inviteOfReadsTheNumber() {
        assertEquals(1, inviteOf(version("1")))
        assertEquals(2, inviteOf(version("2")))
        assertNull("a library without invitations", inviteOf(version(null)))
        for (wrong in listOf("null", "[]", "{}", "\"one\"", "true")) assertNull(wrong, inviteOf(version(wrong)))
        for (text in listOf("", " ", "null", "[]", "{}", "{", "not JSON")) assertNull("<$text>", inviteOf(text))
    }

    @Test
    fun invitationsNeedVersion1() {
        assertNull(inviteError(version("1")))
        for (wrong in listOf(null, "0", "2", "null", "[]", "\"one\"")) {
            assertTrue("invite: $wrong", inviteError(version(wrong)).orEmpty().isNotBlank())
        }
        for (text in listOf("", "{}", "not JSON")) assertNotNull("<$text>", inviteError(text))
    }

    /** Section 3: every check is refused if the number of the interface is not 1, and the message names it. */
    @Test
    fun invitationsNeedTheRightInterface() {
        val error = inviteError(version("1", number = 73)).orEmpty()
        assertTrue(error, "73" in error)
    }
}
