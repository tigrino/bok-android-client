package net.tigr.bok

import android.os.Debug
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.util.Base64
import net.tigr.bok.core.BokCore
import net.tigr.bok.core.Groups
import net.tigr.bok.core.Prefix
import net.tigr.bok.core.ReplyResult
import net.tigr.bok.core.RequestResult
import net.tigr.bok.core.createBok
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith

/*
 * Section 9.1, and sections 13.3 to 13.10 of the library: requests and replies with the real library
 * through JNI, and through the isolated process. Unlike the other tests of the library these need no
 * files. The answers of the administrator come from EnrollTools.kt.
 */

/** Values that must not appear in the text of an error. */
private fun secretsOf(device: Device): List<String> {
    fun forms(raw: ByteArray) = listOf(
        Base64.getEncoder().encodeToString(raw), Base64.getUrlEncoder().encodeToString(raw),
        raw.joinToString("") { "%02x".format(it) },
    )
    return (forms(device.nodeKey) + forms(device.encryptionKey) + forms(Vectors.networkKey) +
        device.state.substringAfter(':').take(86)).flatMap { it.trimEnd('=').windowed(12) }.distinct()
}

private val CODE = Regex("([0-9A-HJKMNP-TV-Z]{4}-){3}[0-9A-HJKMNP-TV-Z]{4}")

/** Compares everything with the request that the library has made. */
private fun requireRequest(name: String, created: RequestResult.Created): Device {
    val received = Received(created.request)
    val device = Device.fromState(created.state)
    assertEquals("name in the request", name, received.name)
    assertEquals("name in the state", name, device.name)
    assertEquals("the state belongs to the request", device.request, created.request)
    assertTrue(created.check, CODE.matches(created.check))
    return device
}

private fun requireResult(opening: Opening, answer: String) {
    if (opening.code == null) requireOpened(opening.name, answer) else requireNotOpened(opening.name, opening.code, answer)
}

/** Section 9.1: enrollRequest and enrollOpen through JNI. */
@RunWith(AndroidJUnit4::class)
class LibraryEnrollTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(180)

    private val library: BokCore = createBok()

    @Before
    fun clock() = requireClockForVectors()

    private fun request(name: String): String = within(20, "enrollRequest") { library.enrollRequest(name) }

    private fun open(state: String, reply: String, knownCa: String? = null): String =
        within(20, "enrollOpen") { library.enrollOpen(state, reply, knownCa) }

    private fun check(opened: ReplyResult.Opened): String =
        within(20, "check") { library.check(opened.config, opened.keys, opened.pki) }

    /** If this fails, the error is in EnrollTools.kt and not in the app. */
    @Test
    fun theToolsOfTheseTestsReproduceTheVectors() {
        val device = Device.ofTheVectors
        val ca = Administrator.ofTheVectors
        assertEquals(Vectors.REQUEST, device.request)
        assertEquals(Vectors.STATE, device.state)
        val request = Received(Vectors.REQUEST)
        assertEquals(Vectors.REQUEST_CODE, request.code)
        assertEquals(Vectors.CA_CODE, ca.code)
        val certificate = ca.certificate("phone", request.nodeKey)
        val plain = content(
            request.hash, listOf(ca.ca), certificate, listOf(Vectors.networkKey), Vectors.CONFIG.toByteArray(),
        )
        assertEquals(Vectors.REPLY, seal(request, ca.sign(plain), Vectors.ephemeralKey))
    }

    // --- requests

    @Test
    fun validNamesAreAccepted() {
        for (name in VALID_NAMES) requireRequest(name, requireCreated("<$name>", request(name)))
    }

    @Test
    fun namesThatAreNotAllowedAreRefused() {
        for (name in REFUSED_NAMES) {
            val shown = name.take(70).map { if (it in ' '..'~') "$it" else "\\u%04x".format(it.code) }.joinToString("")
            requireNotCreated("<$shown>", request(name))
        }
    }

    /** Without the refusal, the library would see only the text before the zero byte. */
    @Test
    fun zeroBytesInNamesAreRefused() {
        for (name in listOf("\u0000", "phone\u0000", "\u0000phone", "pho\u0000ne")) {
            requireNotCreated(name.replace("\u0000", "<0>"), request(name))
        }
    }

    /** Such a text has no UTF-8 form. The design does not say what happens, but there must be an answer. */
    @Test
    fun halfOfACharacterGivesAnAnswer() {
        for (half in listOf("\uD842", "a\uDFB7", "\uDFB7\uD842")) {
            JSONObject(request(half))
            JSONObject(open(Vectors.STATE + half, Vectors.REPLY))
            JSONObject(open(Vectors.STATE, Vectors.REPLY + half))
            JSONObject(open(Vectors.STATE, Vectors.REPLY, half))
        }
    }

    @Test
    fun theCodeBelongsToTheRequest() {
        for (name in listOf("phone", "\u96fb\u8a71 $UNICODE")) {
            val created = requireCreated(name, request(name))
            assertEquals(Received(created.request).code, created.check)
        }
    }

    @Test
    fun twoRequestsDiffer() {
        val created = List(5) { requireCreated("request $it", request("phone")) }
        assertEquals(5, created.map { it.request }.toSet().size)
        assertEquals(5, created.map { it.check }.toSet().size)
        assertEquals(5, created.map { it.state }.toSet().size)
        val devices = created.map { requireRequest("phone", it) }
        val keys = devices.flatMap { listOf(it.nodeKey.toList(), it.encryptionKey.toList()) }
        assertEquals("all keys are new", 10, keys.toSet().size)
    }

    // --- replies

    private fun requireVector(knownCa: String?, known: Boolean) {
        val opened = requireOpened("the vector", open(Vectors.STATE, Vectors.REPLY, knownCa))
        assertEquals(NETWORK, opened.network)
        assertEquals(Vectors.CA_CODE, opened.caCheck)
        assertEquals(known, opened.known)
        assertEquals("2026-12-30T00:00:00Z", opened.created)
        assertEquals(Vectors.CONFIG, opened.config)
        assertEquals(keyLine(Vectors.networkKey), opened.keys)
        val pki = JSONObject(opened.pki)
        assertEquals(setOf("ca", "cert", "key"), pki.keys().asSequence().toSet())
        val ca = Administrator.ofTheVectors
        val certificate = ca.certificate("phone", Received(Vectors.REQUEST).nodeKey)
        assertEquals(ca.ca.raw.toList(), fromPem(CERTIFICATE, pki.getString("ca")).toList())
        assertEquals(certificate.raw.toList(), fromPem(CERTIFICATE, pki.getString("cert")).toList())
        assertEquals(Vectors.nodeKey.toList(), fromPem(PRIVATE_KEY, pki.getString("key")).toList())
        val valid = requireValid("the vector", check(opened))
        assertEquals("phone", valid.deviceName)
        assertEquals(listOf(Prefix("10.20.30.7", 24)), valid.networks)
        assertEquals(Instant.ofEpochSecond(2_082_758_399), Instant.parse(valid.notAfter))
    }

    @Test
    fun vectorForANewNetwork() {
        requireVector(null, false)
        requireVector("", false)
    }

    @Test
    fun vectorWithTheKnownCa() {
        val known = Administrator.ofTheVectors.ca.pem
        requireVector(known, true)
        requireVector(Administrator().ca.pem + known, true)
    }

    /** The CA that the app has stored from the first reply is accepted for a renewal. */
    @Test
    fun theStoredCaIsKnownInARenewal() {
        val ca = Administrator()
        fun join(name: String, knownCa: String?): ReplyResult.Opened {
            val created = requireCreated(name, request(name))
            return requireOpened(name, open(created.state, ca.reply(Received(created.request), config()), knownCa))
        }
        val first = join("phone", null)
        assertEquals(false, first.known)
        val stored = JSONObject(first.pki).getString("ca")
        val second = join("phone", stored)
        assertEquals(true, second.known)
        assertEquals(first.caCheck, second.caCheck)
        assertEquals(stored, JSONObject(second.pki).getString("ca"))
        requireValid("renewal", check(second))
        // Another administrator with a CA of the same name.
        val created = requireCreated("phone", request("phone"))
        val reply = Administrator().reply(Received(created.request), config())
        requireNotOpened("another CA", "other_ca", open(created.state, reply, stored))
    }

    @Test
    fun everyCodeIsReported() {
        val all = openings()
        for (opening in all) {
            val answer = open(opening.state, opening.reply, opening.knownCa)
            requireResult(opening, answer)
        }
        assertEquals(
            setOf("format", "version", "other_device", "other_ca", "ca", "internal"),
            all.mapNotNull { it.code }.toSet(),
        )
    }

    @Test
    fun errorsHaveTheTextsOfTheLibrary() {
        fun error(reply: String = Vectors.REPLY, state: String = Vectors.STATE, knownCa: String? = null) =
            JSONObject(open(state, reply, knownCa)).getString("error")
        assertEquals("not a reply of Bok", error("hello"))
        assertEquals("damaged", error(Vectors.REPLY.dropLast(5)))
        assertEquals("longer than 64 KiB", error(Vectors.REPLY + " ".repeat(65536)))
        assertEquals("made for another version of Bok", error(Vectors.REPLY.replaceFirst("bokrep1", "bokrep2")))
        assertEquals("made for another request", error(state = Device("phone").state))
        assertEquals("not signed by a CA of this network", error(knownCa = Administrator().ca.pem))
        assertEquals("known_ca: not usable", error(knownCa = "hello"))
        assertEquals("state: damaged", error(state = "hello"))
        assertEquals("name: not allowed", JSONObject(request("")).getString("error"))
    }

    @Test
    fun zeroBytesAreRefused() {
        for (opening in zeroOpenings()) {
            requireNotOpened(opening.name, opening.code!!, open(opening.state, opening.reply, opening.knownCa))
        }
    }

    /** Also a cut that ends between two groups of four characters. */
    @Test
    fun cutRepliesAreDamaged() {
        val reply = Vectors.REPLY
        val lengths = (8 until reply.length step 23) + (reply.length - 8 until reply.length)
        for (length in lengths) {
            requireNotOpened("cut to $length", "format", open(Vectors.STATE, reply.take(length)))
        }
    }

    @Test
    fun changedRepliesAreRefused() {
        val reply = Vectors.REPLY
        val start = reply.indexOf(':') + 1
        for (at in start until reply.length step 29) {
            val changed = reply.replaceRange(at, at + 1, if (reply[at] == 'A') "B" else "A")
            // The first 8 bytes name the request.
            val code = if (at == start) "other_device" else "format"
            requireNotOpened("changed at $at", code, open(Vectors.STATE, changed))
        }
    }

    @Test
    fun aReplyBelongsToOneRequestOnly() {
        val first = requireCreated("first", request("phone"))
        val second = requireCreated("second", request("phone"))
        val ca = Administrator()
        val reply = ca.reply(Received(first.request))
        requireNotOpened("the other request", "other_device", open(second.state, reply))
        requireNotOpened("the other request, known CA", "other_device", open(second.state, reply, ca.ca.pem))
        requireOpened("its own request", open(first.state, reply))
    }

    /** After every error the request stays open: the same state opens the right reply later, and again. */
    @Test
    fun aStateCanBeUsedAgain() {
        val created = requireCreated("phone", request("phone"))
        val ca = Administrator()
        val reply = ca.reply(Received(created.request), config())
        requireNotOpened("damaged", "format", open(created.state, reply.dropLast(9)))
        requireNotOpened("another CA", "other_ca", open(created.state, reply, Administrator().ca.pem))
        val answer = open(created.state, reply)
        requireOpened("after errors", answer)
        assertEquals(JSONObject(answer).toString(), JSONObject(open(created.state, reply)).toString())
        val newer = ca.reply(Received(created.request), config(), created = Vectors.CREATED + 60)
        assertEquals("2026-12-30T00:01:00Z", requireOpened("a second reply", open(created.state, newer)).created)
    }

    // --- content of a reply

    private fun join(
        name: String = "phone",
        ca: Administrator = Administrator(),
        reply: (Received) -> String = { ca.reply(it, config()) },
    ): ReplyResult.Opened {
        val created = requireCreated(name, request(name))
        return requireOpened(name, open(created.state, reply(Received(created.request))))
    }

    /** From the request to the check of the settings, as the app does it. */
    @Test
    fun theResultGoesIntoTheCheckUnchanged() {
        for (name in listOf("phone", "\u96fb\u8a71 $UNICODE", "a".repeat(64))) {
            val ca = Administrator()
            val opened = join(name, ca)
            assertEquals(ca.code, opened.caCheck)
            assertEquals(false, opened.known)
            val valid = requireValid(name, check(opened))
            assertEquals(name, valid.deviceName)
            assertEquals("the group in EnrollTools.kt", Groups(listOf("phones"), false), valid.groups)
            assertEquals(listOf(Prefix("10.20.30.7", 24)), valid.networks)
            assertEquals(1300, valid.mtu)
        }
    }

    @Test
    fun theConfigurationIsKeptExactly() {
        val texts = listOf(
            "# $UNICODE\r\n" + config() + "\n\n",
            config() + "# \"quoted\" \\ </x> & ' \u007f \u0085 \u2028 \u200b \ufeff",
            "\t\u0001 not YAML",
            padded(config(), 40 * 1024),
        )
        for (text in texts) {
            val ca = Administrator()
            assertEquals(text, join(ca = ca) { ca.reply(it, text) }.config)
        }
        val ca = Administrator()
        requireValid("40 KiB", check(join(ca = ca) { ca.reply(it, texts.last()) }))
        requireValid("other characters", check(join(ca = ca) { ca.reply(it, texts.first()) }))
    }

    /** The content is not checked before this step, so the app must do it. */
    @Test
    fun theCheckRefusesWhatTheReplyMayContain() {
        val ca = Administrator()
        val now = System.currentTimeMillis() / 1000
        val expired = join(ca = ca) {
            ca.reply(it, config(), certificate = ca.certificate("phone", it.nodeKey, end = now - 3600))
        }
        requireInvalid("expired", "cert_expired", check(expired))
        val future = join(ca = ca) {
            ca.reply(it, config(), certificate = ca.certificate("phone", it.nodeKey, start = now + 30 * 86400))
        }
        requireInvalid("not valid yet", "cert_not_yet_valid", check(future))
        requireInvalid("configuration", "config", check(join(ca = ca) { ca.reply(it, "hello") }))
        val empty = open(Vectors.STATE, Administrator().reply(Received(Vectors.REQUEST), ""))
        // The library accepts an empty configuration, the app does not.
        assertEquals("", JSONObject(empty).getString("config"))
        val result = ReplyResult.parse(empty)
        assertTrue("$result", result is ReplyResult.Failed && result.code == "internal")
    }

    @Test
    fun severalCasAndKeysKeepTheirOrder() {
        val signer = Administrator(network = "new-net")
        val old = Administrator(network = "old-net")
        val keys = List(4) { randomKey() }
        val opened = join(ca = signer) { signer.reply(it, config(), keys, cas = listOf(old.ca, signer.ca)) }
        assertEquals("the network is that of the signer", "new-net", opened.network)
        assertEquals(signer.code, opened.caCheck)
        assertEquals(old.ca.pem + signer.ca.pem, JSONObject(opened.pki).getString("ca"))
        assertEquals(keys.joinToString("") { keyLine(it) }, opened.keys)
        requireValid("two CAs and four keys", check(opened))
    }

    /** The time is a statement of the administrator, so any value can arrive. */
    @Test
    fun theTimeOfTheReplyIsReported() {
        val ca = Administrator()
        val times = mapOf(
            0L to "1970-01-01T00:00:00Z",
            1_709_251_199L to "2024-02-29T23:59:59Z",
            2_147_483_648L to "2038-01-19T03:14:08Z",
            4_294_967_295L to "2106-02-07T06:28:15Z",
        )
        for ((seconds, text) in times) {
            assertEquals(text, join(ca = ca) { ca.reply(it, created = seconds) }.created)
        }
    }

    /** The sender of a reply chooses the name of the network. The page must not show more than one line. */
    @Test
    fun theNameOfTheNetworkIsHarmless() {
        val ca = Administrator(network = "a\nb\u202ec")
        val network = join(ca = ca).network
        assertTrue(network, network.startsWith("a") && network.none { it == '\n' || it == '\u202e' })
        val long = Administrator(network = "n".repeat(200))
        assertTrue(join(ca = long).network.length <= 64)
    }

    // --- the layer between app and library

    @Test
    fun noErrorContainsASecret() {
        val device = Device.ofTheVectors
        val secrets = secretsOf(device)
        val key = keyLine(Vectors.networkKey).trim()
        val pem = toPem(PRIVATE_KEY, Vectors.nodeKey)
        val misplaced = listOf(
            Opening("state as reply", device.state, device.state, null, "format"),
            Opening("state as known CA", device.state, Vectors.REPLY, device.state, "ca"),
            Opening("network key as known CA", device.state, Vectors.REPLY, key, "ca"),
            Opening("private key as known CA", device.state, Vectors.REPLY, pem, "ca"),
            Opening("network key as reply", device.state, key, null, "format"),
            Opening("private key as reply", device.state, pem, null, "format"),
            Opening("private key as state", pem, Vectors.REPLY, null, "internal"),
        )
        for (opening in misplaced + openings().filter { it.code != null } + zeroOpenings()) {
            val answer = open(opening.state, opening.reply, opening.knownCa)
            requireNotOpened(opening.name, opening.code!!, answer)
            // The message does not repeat the text, because it contains a key.
            val plain = answer.replace("\\/", "/")
            assertTrue("${opening.name}: a part of a key in the answer", secrets.none { it in plain })
        }
        // Too long for a name.
        val answer = request(device.state)
        requireNotCreated("state as name", answer)
        assertTrue("state as name: a part of a key in the answer", secrets.none { it in answer })
    }

    @Test
    fun callsInSeveralThreadsDoNotMix() {
        val ca = Administrator()
        val tasks = List(4) { number ->
            background {
                List(5) {
                    val name = "device $number-$it"
                    val created = requireCreated(name, library.enrollRequest(name))
                    val reply = ca.reply(Received(created.request), config())
                    val opened = requireOpened(name, library.enrollOpen(created.state, reply, null))
                    val valid = requireValid(name, library.check(opened.config, opened.keys, opened.pki))
                    name to valid.deviceName
                }
            }
        }
        for (task in tasks) task.within(120, "parallel calls").forEach { (name, found) -> assertEquals(name, found) }
    }

    /** Texts in both directions are released: 60 replies move more than 5 MB. */
    @Test
    fun callsLeaveNoMemoryBehind() {
        val reply = Administrator().reply(Received(Vectors.REQUEST), padded(config(), 40 * 1024))
        val known = "x".repeat(200_000)
        fun calls() {
            requireOpened("a large reply", open(Vectors.STATE, reply))
            requireNotOpened("a large known CA", "ca", open(Vectors.STATE, reply, known))
            requireCreated("phone", request("phone"))
        }
        repeat(5) { calls() }
        val before = Debug.getNativeHeapAllocatedSize()
        repeat(60) { calls() }
        val growth = Debug.getNativeHeapAllocatedSize() - before
        assertTrue("native memory grew by $growth bytes", growth < 1_000_000)
    }
}

/** Sections 2 and 9.1: the same through ICheck in the isolated process. */
@RunWith(AndroidJUnit4::class)
class LibraryEnrollIsolatedTest {

    @get:Rule(order = 0)
    val timeout: Timeout = Timeout.seconds(180)

    @get:Rule(order = 1)
    val isolated = IsolatedCheck(InstrumentationRegistry.getInstrumentation().targetContext)

    private val library: BokCore = createBok()

    @Before
    fun clock() = requireClockForVectors()

    private fun request(name: String): String =
        within(20, "enrollRequest in the isolated process") { isolated.service.enrollRequest(name) }

    private fun open(state: String, reply: String, knownCa: String? = null): String =
        within(20, "enrollOpen in the isolated process") { isolated.service.enrollOpen(state, reply, knownCa) }

    private fun requireSame(opening: Opening) {
        val answer = open(opening.state, opening.reply, opening.knownCa)
        val direct = within(20, "enrollOpen") { library.enrollOpen(opening.state, opening.reply, opening.knownCa) }
        assertEquals(opening.name, direct, answer)
        requireResult(opening, answer)
    }

    @Test
    fun requestsAreCreated() {
        for (name in VALID_NAMES) requireRequest(name, requireCreated("<$name>", request(name)))
        assertEquals(2, List(2) { requireCreated("phone", request("phone")).state }.toSet().size)
        isolated.requireAlive()
    }

    @Test
    fun namesThatAreNotAllowedAreRefused() {
        for (name in REFUSED_NAMES + listOf("\u0000", "phone\u0000")) requireNotCreated("a name", request(name))
        isolated.requireAlive()
    }

    @Test
    fun resultsOfRepliesAreTheSame() {
        openings().forEach(::requireSame)
        zeroOpenings().forEach(::requireSame)
        isolated.requireAlive()
    }

    /** The app stores the state and passes it to a new process later. */
    @Test
    fun aRequestCanBeAnsweredInAnotherProcess() {
        val ca = Administrator()
        val here = requireCreated("here", within(20, "enrollRequest") { library.enrollRequest("here") })
        val there = requireCreated("there", request("there"))
        val openedThere = requireOpened("here", open(here.state, ca.reply(Received(here.request), config())))
        val reply = ca.reply(Received(there.request), config())
        val answer = within(20, "enrollOpen") { library.enrollOpen(there.state, reply, ca.ca.pem) }
        val openedHere = requireOpened("there", answer)
        assertEquals(true, openedHere.known)
        for ((name, opened) in listOf("here" to openedThere, "there" to openedHere)) {
            val checked = within(20, "check") { isolated.service.check(opened.config, opened.keys, opened.pki) }
            assertEquals(name, requireValid(name, checked).deviceName)
        }
    }

    /** Close to the limit of a reply, 60000 characters. */
    @Test
    fun aLargeReplyIsOpened() {
        val config = padded(config(), 44 * 1024 - 700)
        val reply = Administrator().reply(Received(Vectors.REQUEST), config)
        assertTrue("${reply.length} characters", reply.length in 59_000..60_000)
        requireSame(Opening("a large reply", Vectors.STATE, reply, null, null))
        val opened = requireOpened("a large reply", open(Vectors.STATE, reply))
        assertEquals(config, opened.config)
        val checked = within(20, "check") { isolated.service.check(opened.config, opened.keys, opened.pki) }
        requireValid("a large reply", checked)
        isolated.requireAlive()
    }

    /** Everybody who has the request can encrypt something for it. The process must stay usable. */
    @Test
    fun senselessContentsAreRefused() {
        val request = Received(Vectors.REQUEST)
        for (size in listOf(0, 1, 31, 32, 36, 37, 40, 200, 1000, 20_000)) {
            val plain = ByteArray(size) { (it * 7 + size).toByte() }
            requireNotOpened("$size bytes", "format", open(Vectors.STATE, seal(request, plain)))
        }
        requireOpened("the vector", open(Vectors.STATE, Vectors.REPLY))
        isolated.requireAlive()
    }
}
