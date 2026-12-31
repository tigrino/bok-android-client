package net.tigr.bok

import android.os.Debug
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.util.Base64
import net.tigr.bok.core.BokCore
import net.tigr.bok.core.Groups
import net.tigr.bok.core.Parts
import net.tigr.bok.core.Prefix
import net.tigr.bok.core.ReplyResult
import net.tigr.bok.core.createBok
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith

/*
 * Section 9.7, and sections 14.2, 14.4 and 14.5 of the library: invitations with the real library through JNI,
 * and through the isolated process. Real invitations come from test/device/make-network, see the top of
 * LibraryTest.kt, all others from InviteTools.kt.
 */

/** Invitations of the real program. */
private object Real {
    val shown: String get() = Material.text("invite.txt")
    val parts: List<String> get() = Material.text("invite.parts").trim().lines()
    val file: String get() = Material.text("invite.file")
    val password: String get() = Material.text("invite.password")
    val twin: String get() = Material.text("twin.txt")
    val ca: String get() = Material.text("ca.crt")
    val twinCa: String get() = Material.text("twin-ca.crt")

    fun all(): List<Invited> {
        val wrong = password.dropLast(1) + if (password.last() == '7') "8" else "7"
        val careless = password.lowercase().replace("-", " ").replace('0', 'o').replace('1', 'l')
        return listOf(
            Invited("the QR codes", shown, true, null, null, null),
            Invited("the QR codes, known CA", shown, true, null, ca, null, true),
            Invited("the QR codes as a file", shown, false, null, null, "not_encrypted"),
            Invited("the QR codes as a file with a password", shown, false, password, null, "not_encrypted"),
            Invited("the QR codes, another CA of the same name is known", shown, true, null, twinCa, "other_ca"),
            Invited("another CA of the same name, nothing known", twin, true, null, null, null),
            Invited("another CA of the same name", twin, true, null, ca, "other_ca"),
            Invited("both CAs are known", twin, true, null, ca + twinCa, null, true),
            Invited("the file", file, false, password, null, null),
            Invited("the file, known CA", file, false, password, ca, null, true),
            Invited("the file, another CA of the same name is known", file, false, password, twinCa, "other_ca"),
            Invited("the file, typed carelessly", file, false, careless, null, null),
            Invited("the file without a password", file, false, null, null, "password_needed"),
            Invited("the file with a wrong password", file, false, wrong, null, "password_wrong"),
        )
    }
}

/** The name of the CA of the real network and of its twin. */
private const val REAL_NAME = "ca"

private fun requireReal(invited: Invited, answer: String) {
    if (invited.code != null) return requireNotInvited(invited.name, invited.code, answer)
    val opened = requireInvited(invited.name, answer)
    assertEquals("${invited.name}: known", invited.known, opened.known)
    assertEquals("${invited.name}: network", REAL_NAME, opened.network)
}

/** Without a code in [Invited], every refusal is right. */
private fun requireZero(invited: Invited, answer: String) {
    val code = JSONObject(answer).optString("code")
    if (invited.code == null) assertTrue("${invited.name}: $code", code in setOf("format", "internal"))
    requireNotInvited(invited.name, invited.code ?: code, answer)
}

@RunWith(AndroidJUnit4::class)
class LibraryInviteTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(180)

    private val library: BokCore = createBok()

    @Before
    fun clock() {
        Material.requireClock()
        requireClockForVectors()
    }

    private fun open(text: String, scanned: Boolean = true, password: String? = null, knownCa: String? = null): String =
        within(20, "inviteOpen") { library.inviteOpen(text, scanned, password, knownCa) }

    private fun open(invited: Invited) = open(invited.invitation, invited.scanned, invited.password, invited.knownCa)

    private fun check(opened: ReplyResult.Opened): String =
        within(20, "check") { library.check(opened.config, opened.keys, opened.pki) }

    // --- invitations of the real program

    @Test
    fun realInvitations() = Real.all().forEach { requireReal(it, open(it)) }

    /** From the parts on the screen of the administrator to the check of the settings, as the app does it. */
    @Test
    fun thePartsOnTheScreenLeadIntoTheNetwork() {
        val parts = Parts()
        val shown = Real.parts
        assertTrue("${shown.size} parts", shown.size > 1)
        // Some codes are missed in the first round, and others are read twice.
        for (part in shown.filterIndexed { index, _ -> index % 3 != 1 } + shown.first()) assertNull(parts.add(part))
        val text = shown.firstNotNullOf { parts.add(it) }
        assertEquals(Real.shown, text)
        val opened = requireInvited("the joined parts", open(text))
        requireContent(opened, "invited", "10.20.30.9", NO_GROUPS)
    }

    @Test
    fun theFileLeadsIntoTheNetwork() {
        val opened = requireInvited("the file", open(Real.file, scanned = false, password = Real.password))
        requireContent(opened, "invited-file", "10.20.30.10", Material.groups("invite.file"))
    }

    private fun requireContent(opened: ReplyResult.Opened, device: String, address: String, groups: Groups) {
        assertEquals("the template is sent unchanged", Material.text("phone.yml"), opened.config)
        assertEquals(keyLine(Base64.getDecoder().decode(Material.keys.trim().removePrefix("bok1:"))), opened.keys)
        assertEquals(Real.ca.trim(), JSONObject(opened.pki).getString("ca").trim())
        val made = Material.text("created").trim().toLong()
        val created = Instant.parse(opened.created).epochSecond
        assertTrue("created ${opened.created}", created in made - 1..made + 600)
        val valid = requireValid(device, check(opened))
        assertEquals(device, valid.deviceName)
        assertEquals(listOf(Prefix(address, 24)), valid.networks)
        assertEquals(listOf(Prefix("192.0.2.0", 24)), valid.routes)
        assertEquals(1300, valid.mtu)
        assertEquals(groups, valid.groups)
    }

    /** Step 3 of section 9.7: the CA that came with the first invitation is known in the next one. */
    @Test
    fun theStoredCaRecognisesTheNextInvitation() {
        val first = requireInvited("the first one", open(Real.shown))
        assertEquals(false, first.known)
        val stored = JSONObject(first.pki).getString("ca")
        val next = requireInvited("the next one", open(Real.file, scanned = false, password = Real.password, knownCa = stored))
        assertEquals(true, next.known)
        assertEquals(first.caCheck, next.caCheck)
        // The other network has the same name, and only the CA tells them apart.
        val twin = requireInvited("the other network", open(Real.twin))
        assertEquals(first.network, twin.network)
        assertNotEquals(first.caCheck, twin.caCheck)
        requireNotInvited("the other network, stored CA", "other_ca", open(Real.twin, knownCa = stored))
    }

    @Test
    fun aChangedCharacterIsRefused() {
        val shown = Real.shown
        for (at in shown.indices step 17) {
            val text = shown.replaceRange(at, at + 1, if (shown[at] == 'A') "B" else "A")
            val code = JSONObject(open(text)).optString("code")
            // What the form of the content does not show, the signature does.
            assertTrue("changed at $at: <$code>", code in setOf("format", "version", "other_ca"))
        }
        val file = Real.file.trim()
        // From the third character on it is the salt or the ciphertext. The last one can have unused bits.
        for (at in (file.indexOf(':') + 3 until file.length - 2 step 17) + (file.length - 2)) {
            val text = file.replaceRange(at, at + 1, if (file[at] == 'A') "B" else "A")
            requireNotInvited("changed at $at", "password_wrong", open(text, scanned = false, password = Real.password))
        }
    }

    @Test
    fun aCutInvitationIsRefused() {
        val shown = Real.shown
        for (length in (0 until shown.length step 23) + (shown.length - 8 until shown.length)) {
            val code = JSONObject(open(shown.take(length))).optString("code")
            assertTrue("cut to $length: <$code>", code in setOf("format", "other_ca"))
        }
        val file = Real.file.trim()
        for (length in (0 until file.length step 23) + (file.length - 8 until file.length)) {
            val code = JSONObject(open(file.take(length), scanned = false, password = Real.password)).optString("code")
            assertTrue("file cut to $length: <$code>", code in setOf("format", "password_wrong"))
        }
    }

    // --- invitations of InviteTools.kt

    @Test
    fun everyCheckHasItsCode() {
        val all = Inviter().all()
        for (invited in all) requireResult(invited, open(invited))
        assertEquals(
            setOf("format", "version", "not_encrypted", "password_needed", "password_wrong", "other_ca", "ca"),
            all.mapNotNull { it.code }.toSet(),
        )
    }

    @Test
    fun errorsHaveTheTextsOfTheLibrary() {
        val inviter = Inviter()
        fun error(text: String, scanned: Boolean = true, password: String? = null) =
            JSONObject(open(text, scanned, password)).getString("error")
        assertEquals("not an invitation of Bok", error("hello"))
        assertEquals("not an invitation of Bok", error(Vectors.REPLY))
        assertEquals("damaged", error(toText("bokinv1", byteArrayOf(2) + inviter.content)))
        assertEquals("the invitation is not encrypted, it must be scanned from the screen", error(inviter.open, scanned = false))
        assertEquals("the invitation needs a password", error(inviter.file))
        assertEquals("wrong password, or the invitation is damaged", error(inviter.file, password = "hello"))
    }

    /** An empty password is none or a wrong one, the design does not say which. */
    @Test
    fun anEmptyPasswordOpensNothing() {
        val code = JSONObject(open(Inviter().file, scanned = false, password = "")).optString("code")
        assertTrue(code, code in setOf("password_needed", "password_wrong"))
    }

    @Test
    fun zeroBytesAreRefused() = Inviter().zeros().forEach { requireZero(it, open(it)) }

    /** A reply is no invitation, and the reverse, although both have nearly the same content. */
    @Test
    fun anInvitationIsNoReply() {
        val inviter = Inviter()
        for (text in listOf(inviter.open, inviter.file)) {
            val answer = within(20, "enrollOpen") { library.enrollOpen(Vectors.STATE, text, null) }
            requireNotOpened("an invitation as reply", "format", answer)
        }
    }

    @Test
    fun theContentIsReportedExactly() {
        val inviter = Inviter()
        val text = "# $UNICODE\r\n" + config() + "# \"quoted\" \\ </x>\n\n"
        val keys = List(4) { randomKey() }
        val content = inviter.ca.invitationContent(
            inviter.nodeKey, text.toByteArray(), keys, created = 1_709_251_199, cas = listOf(inviter.twin.ca, inviter.ca.ca),
        )
        for (answer in listOf(open(openInvitation(content)), open(protectedInvitation(content), false, PASSWORD))) {
            val opened = requireInvited("two CAs and four keys", answer)
            assertEquals(text, opened.config)
            assertEquals(keys.joinToString("") { keyLine(it) }, opened.keys)
            assertEquals("2024-02-29T23:59:59Z", opened.created)
            assertEquals("the code of the signer", inviter.ca.code, opened.caCheck)
            val pki = JSONObject(opened.pki)
            assertEquals(inviter.twin.ca.pem + inviter.ca.ca.pem, pki.getString("ca"))
            assertEquals(inviter.nodeKey.toList(), fromPem(PRIVATE_KEY, pki.getString("key")).toList())
            assertEquals("phone", requireValid("two CAs and four keys", check(opened)).deviceName)
        }
    }

    /** The settings are not looked at before the check, so the app has to do it. */
    @Test
    fun theCheckRefusesWhatAnInvitationMayContain() {
        val ca = Administrator()
        val key = randomKey()
        val now = System.currentTimeMillis() / 1000
        fun opened(settings: String = config(), start: Long = now - 86400, end: Long = now + 86400): ReplyResult.Opened {
            val certificate = ca.certificate("phone", x25519(key), start, end)
            val content = ca.invitationContent(key, settings.toByteArray(), certificate = certificate)
            return requireInvited("settings", open(openInvitation(content)))
        }
        requireValid("good settings", check(opened()))
        requireInvalid("expired", "cert_expired", check(opened(end = now - 3600)))
        requireInvalid("not valid yet", "cert_not_yet_valid", check(opened(start = now + 3600)))
        requireInvalid("settings", "config", check(opened("hello")))
    }

    // --- the layer between app and library

    @Test
    fun noErrorContainsASecret() {
        val inviter = Inviter()
        val password = PASSWORD.replace("-", "")
        val secrets = listOf(inviter.nodeKey, Vectors.networkKey).flatMap { raw ->
            listOf(
                Base64.getEncoder().encodeToString(raw), Base64.getUrlEncoder().encodeToString(raw),
                raw.joinToString("") { "%02x".format(it) },
            )
        }.flatMap { it.trimEnd('=').windowed(12) } + PASSWORD.windowed(9) + password.windowed(8) +
            inviter.open.substringAfter(':').windowed(12, 12) + inviter.file.substringAfter(':').windowed(12, 12)
        val key = toPem(PRIVATE_KEY, inviter.nodeKey)
        val misplaced = listOf(
            Invited("private key as invitation", key, true, null, null, "format"),
            Invited("network key as invitation", keyLine(Vectors.networkKey), true, null, null, "format"),
            Invited("password as invitation", PASSWORD, true, null, null, "format"),
            Invited("private key as password", inviter.file, false, key, null, "password_wrong"),
            Invited("invitation as password", inviter.file, false, inviter.open, null, "password_wrong"),
            Invited("invitation as known CA", inviter.open, true, null, inviter.open, "ca"),
            Invited("private key as known CA", inviter.open, true, null, key, "ca"),
        )
        for (invited in misplaced + inviter.refused() + inviter.zeros()) {
            val answer = open(invited)
            if (invited.code != null) requireNotInvited(invited.name, invited.code, answer)
            // The message does not repeat the text, because it contains a key.
            val plain = answer.replace("\\/", "/")
            assertTrue("${invited.name}: a part of a secret in the answer", secrets.none { it in plain })
        }
    }

    @Test
    fun callsInSeveralThreadsDoNotMix() {
        val tasks = List(4) { number ->
            background {
                val inviter = Inviter()
                List(5) {
                    val name = "device $number-$it"
                    val certificate = inviter.ca.certificate(name, x25519(inviter.nodeKey))
                    val text = protectedInvitation(inviter.ca.invitationContent(inviter.nodeKey, certificate = certificate))
                    val opened = requireInvited(name, library.inviteOpen(text, false, PASSWORD, inviter.ca.ca.pem))
                    name to requireValid(name, library.check(opened.config, opened.keys, opened.pki)).deviceName
                }
            }
        }
        for (task in tasks) task.within(120, "parallel calls").forEach { (name, found) -> assertEquals(name, found) }
    }

    /** Texts in both directions are released. */
    @Test
    fun callsLeaveNoMemoryBehind() {
        val inviter = Inviter()
        val large = openInvitation(inviter.ca.invitationContent(inviter.nodeKey, padded(config(), 40 * 1024).toByteArray()))
        val waste = "x".repeat(200_000)
        fun calls() {
            requireInvited("a large invitation", open(large))
            requireNotInvited("a large known CA", "ca", open(large, knownCa = waste))
            requireNotInvited("a large password", "password_wrong", open(inviter.file, false, waste))
        }
        repeat(5) { calls() }
        val before = Debug.getNativeHeapAllocatedSize()
        repeat(60) { calls() }
        val growth = Debug.getNativeHeapAllocatedSize() - before
        assertTrue("native memory grew by $growth bytes", growth < 1_000_000)
    }
}

/** Sections 2 and 9.7: the same through ICheck in the isolated process, where the app opens invitations. */
@RunWith(AndroidJUnit4::class)
class LibraryInviteIsolatedTest {

    @get:Rule(order = 0)
    val timeout: Timeout = Timeout.seconds(180)

    @get:Rule(order = 1)
    val isolated = IsolatedCheck(InstrumentationRegistry.getInstrumentation().targetContext)

    private val library: BokCore = createBok()

    @Before
    fun clock() {
        Material.requireClock()
        requireClockForVectors()
    }

    /** The answer of the isolated process, which has to be that of a direct call. */
    private fun open(invited: Invited): String = with(invited) {
        val answer = within(20, "inviteOpen in the isolated process") {
            isolated.service.inviteOpen(invitation, scanned, password, knownCa)
        }
        val direct = within(20, "inviteOpen") { library.inviteOpen(invitation, scanned, password, knownCa) }
        assertEquals(name, direct, answer)
        answer
    }

    @Test
    fun realInvitations() {
        Real.all().forEach { requireReal(it, open(it)) }
        isolated.requireAlive()
    }

    @Test
    fun everyCheckHasItsCode() {
        val inviter = Inviter()
        inviter.all().forEach { requireResult(it, open(it)) }
        inviter.zeros().forEach { requireZero(it, open(it)) }
        isolated.requireAlive()
    }

    /** From the invitation to the check, both in the isolated process. */
    @Test
    fun theResultGoesIntoTheCheck() {
        val opened = requireInvited("the file", open(Invited("the file", Real.file, false, Real.password, null, null)))
        val checked = within(20, "check in the isolated process") { isolated.service.check(opened.config, opened.keys, opened.pki) }
        val valid = requireValid("the file", checked)
        assertEquals("invited-file", valid.deviceName)
        assertEquals(Material.groups("invite.file"), valid.groups)
    }

    /** Close to the limit, 60000 characters. */
    @Test
    fun aLargeInvitationIsOpened() {
        val ca = Administrator()
        val key = randomKey()
        val settings = padded(config(), 44 * 1024 - 700)
        val text = protectedInvitation(ca.invitationContent(key, settings.toByteArray()))
        assertTrue("${text.length} characters", text.length in 59_000..60_000)
        val opened = requireInvited("a large file", open(Invited("a large file", text, false, PASSWORD, null, null)))
        assertEquals(settings, opened.config)
        isolated.requireAlive()
    }

    /** Whoever shows a QR code decides what is in it. The process must stay usable. */
    @Test
    fun senselessContentsAreRefused() {
        for (size in listOf(0, 1, 31, 32, 36, 37, 40, 200, 1000, 20_000)) {
            val content = ByteArray(size) { (it * 7 + size).toByte() }
            requireNotInvited("$size bytes", "format", open(Invited("$size bytes", openInvitation(content), true, null, null, "format")))
            val file = protectedInvitation(content)
            requireNotInvited("$size bytes, file", "format", open(Invited("$size bytes, file", file, false, PASSWORD, null, "format")))
        }
        isolated.requireAlive()
    }
}
