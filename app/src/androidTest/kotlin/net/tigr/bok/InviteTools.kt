package net.tigr.bok

import java.security.SecureRandom
import net.tigr.bok.core.ReplyResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/*
 * Invitations for the tests, also wrong ones, written from section 14.2 of bok/doc/DESIGN.md. The keys,
 * certificates and the plaintext come from EnrollTools.kt. For tests only.
 */

/** The content of an invitation that is signed by this CA. */
fun Administrator.invitationContent(
    nodeKey: ByteArray,
    settings: ByteArray = config().toByteArray(),
    keys: List<ByteArray> = listOf(Vectors.networkKey),
    created: Long = Vectors.CREATED,
    cas: List<Certificate> = listOf(ca),
    certificate: Certificate = certificate("phone", x25519(nodeKey)),
    context: String? = "bok invite 1",
): ByteArray = sign(content(nodeKey, cas, certificate, keys, settings, created), context)

/** Form 0, for the screen. */
fun openInvitation(content: ByteArray): String = toText("bokinv1", byteArrayOf(0) + content)

/** Form 1, a protected file. */
fun protectedInvitation(
    content: ByteArray,
    password: String = PASSWORD,
    salt: ByteArray = ByteArray(16).also { SecureRandom().nextBytes(it) },
): String {
    val form = byteArrayOf(1)
    val key = pbkdf2(password.replace("-", "").toByteArray(), "bok invite file 1".toByteArray() + salt)
    return toText("bokinv1", form + salt + chachaPolySeal(key, ByteArray(12), content, form))
}

/** It contains characters that people confuse. */
const val PASSWORD = "7W2T-K3N0-R1QP-E0B1"

/** Arguments of inviteOpen, and the code of the error, null if the invitation can be opened. */
class Invited(
    val name: String,
    val invitation: String,
    val scanned: Boolean,
    val password: String?,
    val knownCa: String?,
    val code: String?,
    val known: Boolean = false,
)

/** What all invitations of a test have in common. Making one takes a moment. */
class Inviter {
    val ca = Administrator()

    /** Another administrator who has chosen the same name for the network. */
    val twin = Administrator()
    val nodeKey = randomKey()

    /** Its length leaves two characters for the last byte in base64, so a text without its last one is never valid. */
    val settings = config().let { it + "#".repeat((3 - ca.invitationContent(nodeKey, it.toByteArray()).size % 3) % 3) }
    val content = ca.invitationContent(nodeKey, settings.toByteArray())
    val open = openInvitation(content)
    val file = protectedInvitation(content)

    /** Every row of the tables in section 14.2, and the known CA of section 14.5. */
    fun all(): List<Invited> = valid() + refused()

    fun valid(): List<Invited> {
        fun shown(name: String, text: String = open, password: String? = null, knownCa: String? = null, known: Boolean = false) =
            Invited(name, text, true, password, knownCa, null, known)
        fun file(name: String, password: String = PASSWORD, scanned: Boolean = false, knownCa: String? = null, known: Boolean = false) =
            Invited(name, file, scanned, password, knownCa, null, known)
        val past = Administrator(start = 1_600_000_000, end = 1_700_000_000)
        return listOf(
            shown("from the camera"),
            shown("from the camera, with a password that nobody needs", password = PASSWORD),
            shown("from the camera, line breaks", open.chunked(60).joinToString("\r\n", "\n", " \n")),
            shown("from the camera, 64 KiB", open + " ".repeat(65536 - open.length)),
            shown("from the camera, empty known CA", knownCa = ""),
            shown("from the camera, known CA", knownCa = ca.ca.pem, known = true),
            shown("from the camera, known CA behind its twin", knownCa = twin.ca.pem + ca.ca.pem, known = true),
            shown("a foreign CA of the same name, nothing known", openInvitation(twin.invitationContent(nodeKey))),
            // Networks whose certificates have expired can be updated, section 9.7.
            shown("a known CA that has expired", openInvitation(past.invitationContent(nodeKey)), knownCa = past.ca.pem, known = true),
            file("a protected file"),
            file("a protected invitation from the camera", scanned = true),
            file("a protected file, known CA", knownCa = ca.ca.pem, known = true),
            file("password without hyphens", "7W2TK3N0R1QPE0B1"),
            file("password in small letters with spaces", " 7w2t k3n0 r1qp e0b1\n"),
            file("password with O for 0, I and L for 1", "7W2T-K3NO-RIQP-EoBl"),
        )
    }

    fun refused(): List<Invited> {
        fun shown(name: String, code: String, text: String = open, knownCa: String? = null) =
            Invited(name, text, true, null, knownCa, code)
        fun file(name: String, code: String, password: String?, text: String = file, scanned: Boolean = false, knownCa: String? = null) =
            Invited(name, text, scanned, password, knownCa, code)
        // A signed content that is wrong in one point.
        fun wrong(name: String, content: ByteArray, code: String = "format") = shown(name, code, openInvitation(content))
        val raw = fromText("bokinv1", file)
        val key = pbkdf2("7W2TK3N0R1QPE0B1".toByteArray(), "bok invite file 1".toByteArray() + raw.copyOfRange(1, 17))
        val foreign = twin.invitationContent(nodeKey)
        return listOf(
            shown("nothing", "format", ""),
            shown("white space only", "format", " \n"),
            shown("another text", "format", "hello"),
            shown("a request", "format", Vectors.REQUEST),
            shown("a reply", "format", Vectors.REPLY),
            shown("a reply with the prefix of an invitation", "format", Vectors.REPLY.replaceFirst("bokrep1", "bokinv1")),
            shown("a part", "format", "bokpart1:7W2T:1/1:$open"),
            shown("only the prefix", "format", "bokinv1:"),
            shown("no number", "format", open.replaceFirst("bokinv1", "bokinv")),
            shown("capital letters", "format", open.replaceFirst("bokinv1", "BOKINV1")),
            shown("one character missing", "format", open.dropLast(1)),
            shown("cut in the first certificate", "format", open.take(200)),
            shown("the beginning missing", "format", open.drop(1)),
            shown("a text behind it", "format", "$open.regards"),
            shown("twice", "format", open + "\n" + open),
            shown("padding", "format", "$open="),
            shown("more than 64 KiB", "format", open + " ".repeat(65537 - open.length)),
            shown("only the form", "format", toText("bokinv1", byteArrayOf(0))),
            shown("form 2", "format", toText("bokinv1", byteArrayOf(2) + content)),
            shown("form 255", "format", toText("bokinv1", byteArrayOf(-1) + content)),
            file("form 1 with 32 bytes", "format", PASSWORD, toText("bokinv1", raw.copyOf(32))),
            file("form 1 with 32 bytes, no password", "format", null, toText("bokinv1", raw.copyOf(32))),
            wrong("no CA", ca.invitationContent(nodeKey, cas = emptyList())),
            wrong("five CAs", ca.invitationContent(nodeKey, cas = listOf(ca.ca) + List(4) { Administrator().ca })),
            wrong("the same CA twice", ca.invitationContent(nodeKey, cas = listOf(ca.ca, ca.ca))),
            wrong("without the CA of the certificate", ca.invitationContent(nodeKey, cas = listOf(twin.ca))),
            wrong("the private key of another device",
                ca.invitationContent(randomKey(), certificate = ca.certificate("phone", x25519(nodeKey)))),
            wrong("the CA as certificate of the device", ca.invitationContent(nodeKey, certificate = ca.ca)),
            wrong("no network key", ca.invitationContent(nodeKey, keys = emptyList())),
            wrong("the same network key twice", ca.invitationContent(nodeKey, keys = List(2) { Vectors.networkKey })),
            wrong("a zero byte in the configuration", ca.invitationContent(nodeKey, "bok: {}\n\u0000".toByteArray())),
            wrong("a configuration that is not UTF-8", ca.invitationContent(nodeKey, byteArrayOf(-1, -2))),
            wrong("a cut content", content.copyOf(100)),
            // The file is protected with the right password, and its content is wrong.
            file("a cut content in a file", "format", PASSWORD, protectedInvitation(content.copyOf(100))),

            shown("version 2", "version", open.replaceFirst("bokinv1", "bokinv2")),
            shown("version 0", "version", open.replaceFirst("bokinv1", "bokinv0")),
            shown("version 01", "version", open.replaceFirst("bokinv1", "bokinv01")),

            file("an open file", "not_encrypted", null, open),
            file("an open file with a password", "not_encrypted", PASSWORD, open),
            file("an open file with the known CA", "not_encrypted", null, open, knownCa = ca.ca.pem),
            // Nothing in it is looked at.
            file("an open file with a wrong content", "not_encrypted", null, toText("bokinv1", ByteArray(50))),

            file("no password", "password_needed", null),
            file("no password, from the camera", "password_needed", null, scanned = true),
            file("no password, known CA", "password_needed", null, knownCa = ca.ca.pem),

            file("one character wrong", "password_wrong", "7W2T-K3N0-R1QP-E0B2"),
            file("one character wrong, from the camera", "password_wrong", "7W2T-K3N0-R1QP-E0B2", scanned = true),
            file("one character missing", "password_wrong", PASSWORD.dropLast(1)),
            file("one character more", "password_wrong", PASSWORD + "1"),
            file("U is not in the alphabet", "password_wrong", "7W2T-K3N0-R1QP-U0B1"),
            file("another password", "password_wrong", "hello"),
            file("a long password", "password_wrong", "x".repeat(100_000)),
            file("a password outside ASCII", "password_wrong", UNICODE),
            file("33 bytes", "password_wrong", PASSWORD, toText("bokinv1", raw.copyOf(33))),
            // The form is authenticated.
            file("sealed without the form", "password_wrong", PASSWORD,
                toText("bokinv1", raw.copyOf(17) + chachaPolySeal(key, ByteArray(12), content))),

            shown("a foreign CA of the same name", "other_ca", openInvitation(foreign), ca.ca.pem),
            file("a foreign CA of the same name in a file", "other_ca", PASSWORD, protectedInvitation(foreign), knownCa = ca.ca.pem),
            shown("a foreign CA, and the known one beside it", "other_ca",
                openInvitation(twin.invitationContent(nodeKey, cas = listOf(ca.ca, twin.ca))), ca.ca.pem),
            shown("another CA is known", "other_ca", knownCa = twin.ca.pem),
            wrong("no signature", content.copyOf(content.size - 64) + ByteArray(64), "other_ca"),
            wrong("the signature of another CA", twin.sign(content.copyOf(content.size - 64), "bok invite 1"), "other_ca"),
            wrong("a signature without context", ca.invitationContent(nodeKey, context = null), "other_ca"),
            wrong("the signature of a reply", ca.invitationContent(nodeKey, context = "bok enroll reply 1"), "other_ca"),

            shown("a text as known CA", "ca", knownCa = "hello"),
            shown("a cut known CA", "ca", knownCa = ca.ca.pem.take(80)),
        )
    }

    /**
     * Section 9.1: a text with a zero byte is refused before the library sees it, because the library would read only
     * what is before it. The design does not name the code for the invitation itself, so it is null here.
     */
    fun zeros(): List<Invited> {
        val known = ca.ca.pem
        return listOf(
            Invited("zero byte at the end", open + "\u0000", true, null, null, null),
            Invited("zero byte and text at the end", open + "\u0000regards", true, null, null, null),
            Invited("zero byte before it", "\u0000" + open, true, null, null, null),
            Invited("zero byte behind the password", file, false, PASSWORD + "\u0000", null, "internal"),
            Invited("zero byte as password", file, false, "\u0000", null, "internal"),
            Invited("zero byte behind the known CA", open, true, null, known + "\u0000", "internal"),
            // An empty text would mean that no CA is known.
            Invited("zero byte before the known CA", open, true, null, "\u0000" + known, "internal"),
        )
    }
}

fun requireInvited(what: String, answer: String): ReplyResult.Opened {
    val result = ReplyResult.parseInvitation(answer)
    return result as? ReplyResult.Opened ?: throw AssertionError("$what: not opened but $result")
}

fun requireNotInvited(what: String, code: String, answer: String) {
    requireRefused(what, code, answer)
    val result = ReplyResult.parseInvitation(answer)
    assertTrue("$what: $result", result is ReplyResult.Failed && result.code == code)
}

fun requireResult(invited: Invited, answer: String) {
    if (invited.code != null) return requireNotInvited(invited.name, invited.code, answer)
    val opened = requireInvited(invited.name, answer)
    assertEquals("${invited.name}: known", invited.known, opened.known)
    assertEquals("${invited.name}: network", NETWORK, opened.network)
}
