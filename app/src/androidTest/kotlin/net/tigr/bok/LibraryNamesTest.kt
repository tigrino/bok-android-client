package net.tigr.bok

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.io.FileDescriptor
import java.net.InetAddress
import net.tigr.bok.core.BokCore
import net.tigr.bok.core.FixedName
import net.tigr.bok.core.Host
import net.tigr.bok.core.HostList
import net.tigr.bok.core.Names
import net.tigr.bok.core.Question
import net.tigr.bok.core.StoredNames
import net.tigr.bok.core.createBok
import net.tigr.bok.core.storedNames
import net.tigr.bok.data.Network
import net.tigr.bok.vpn.ForeignNames
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith

/**
 * Sections 3 and 13, and sections 15.4, 15.10, 15.11 and 15.12 of the library: names through JNI, in the process of the tests.
 * How to prepare and run: see the top of LibraryTest.kt.
 */
@RunWith(AndroidJUnit4::class)
class LibraryNamesTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    private val library: BokCore = createBok()
    private val keys by lazy { Material.keys }
    private val pki by lazy { Material.pki() }

    /** As the app passes it, section 13.5. */
    private val publicPki by lazy { Material.pki(key = null) }
    private val resources = mutableListOf<AutoCloseable>()

    private val lighthouse = Host(listOf("lighthouse.bok"), "lighthouse", listOf("10.20.30.1"), null, NO_GROUPS)
    private val phone = Host(listOf("phone.bok"), "phone", listOf("10.20.30.7"), null, NO_GROUPS)
    private val both by lazy { storedList("10.20.30.1" to listOf("lighthouse.crt", "phone.crt")) }

    @Before
    fun clean() {
        Material.requireClock()
        stop()
    }

    @After
    fun cleanUp() {
        try {
            stop()
        } finally {
            resources.forEach { it.close() }
        }
    }

    private fun pair(type: Int = OsConstants.SOCK_SEQPACKET) = SocketPair(type).also { resources += it }

    private fun stop() = within(15, "stop") { library.stop() }

    private fun state(): String = JSONObject(library.status()).getString("state")

    private fun start(tunnel: SocketPair, names: Int, stored: String? = null, config: String = config(), keys: String = this.keys, pki: String? = this.pki) =
        within(30, "start") { library.startNames(config, keys, pki, stored, tunnel.give(), -1, names) }

    /** A node that answers lookups. Returns its tun device and the socket of the app. */
    private fun runNode(stored: String? = null, config: String = config()): Pair<SocketPair, SocketPair> {
        val tunnel = pair()
        val app = pair()
        assertNull(start(tunnel, app.give(), stored, config))
        assertEquals("running", state())
        return tunnel to app
    }

    private fun names(config: String?, pki: String? = publicPki, stored: String? = null): String =
        within(20, "names") { library.names(config, pki, stored) }

    private fun hosts(answer: String): HostList.Hosts =
        HostList.parse(answer) as? HostList.Hosts ?: throw AssertionError("no list: ${answer.take(300)}")

    private fun requireCode(what: String, code: String, answer: String) {
        assertTrue("$what: ${answer.take(300)}", HostList.parse(answer) is HostList.Failed)
        assertEquals(what, code, JSONObject(answer).getString("code"))
    }

    private fun fingerprint(): String = requireValid("check", library.check(config(), keys, pki)).fingerprint
        ?: throw AssertionError("no fingerprint")

    // --- check

    @Test
    fun checkDescribesTheNames() {
        val plain = requireValid("without the section", library.check(config(), keys, pki))
        assertEquals(Names("bok", listOf("10.20.30.1"), listOf("bok"), emptyList()), plain.names)
        assertTrue("${plain.fingerprint}", Regex("[0-9a-f]{64}").matches(plain.fingerprint.orEmpty()))
        val fixed = requireValid("fixed names", library.check(config(extra = FIXED_NAMES), keys, pki)).names!!
        assertEquals(
            setOf(FixedName("camera.bok", listOf("10.20.30.91", "2001:db8::10")), FixedName("printer.bok", listOf("192.0.2.10"))),
            fixed.hosts.toSet(),
        )
        val zone = requireValid("zone", library.check(config(extra = "bok_names: {zone: lan.example.com}"), keys, pki)).names!!
        assertEquals("lan.example.com", zone.zone)
        assertEquals(listOf("lan.example.com"), zone.searchDomains)
    }

    @Test
    fun checkWithDns() {
        val dns = "dns: {enabled: true, nameservers: [10.20.30.5], search_domains: [example.com, sub.bok]}"
        val names = requireValid("dns", library.check(config(extra = dns), keys, pki)).names!!
        assertEquals(listOf("10.20.30.5"), names.servers)
        assertEquals(listOf("bok", "example.com"), names.searchDomains)
    }

    @Test
    fun checkWithNamesSwitchedOff() {
        val result = requireValid("off", library.check(config(extra = "bok_names: {enabled: false}"), keys, pki))
        assertNull(result.names)
        assertEquals(fingerprint(), result.fingerprint)
    }

    // --- names with arguments

    @Test
    fun namesWithoutAList() {
        val answer = names(config())
        assertEquals(HostList.Hosts("bok", emptyList()), HostList.parse(answer))
        assertEquals(StoredNames(fingerprint(), StoredNames.NONE), storedNames(answer))
    }

    @Test
    fun namesOfAStoredList() {
        val answer = names(config(), stored = both)
        assertEquals(HostList.Hosts("bok", listOf(lighthouse, phone)), HostList.parse(answer))
        assertEquals(StoredNames(fingerprint(), both), storedNames(answer))
    }

    /** The test vector in section 15.4 of the library. */
    @Test
    fun anEmptyListIsKept() {
        val vector = "boknames1:AQQKFB4BAAAAAA"
        assertEquals(vector, storedList("10.20.30.1" to emptyList()))
        assertEquals(vector, storedNames(names(config(), stored = vector))!!.text)
    }

    @Test
    fun fixedNamesComeFirst() {
        val list = hosts(names(config(extra = FIXED_NAMES), stored = both)).hosts
        val fixed = listOf(
            Host(listOf("camera.bok"), null, listOf("10.20.30.91", "2001:db8::10"), null),
            Host(listOf("printer.bok"), null, listOf("192.0.2.10"), null),
        )
        assertEquals(fixed + lighthouse + phone, list)
    }

    /** Section 14.1: from a stored list and from a node. Fixed names have no certificate, so nothing is known about them. */
    @Test
    fun everyDeviceHasItsOwnGroups() {
        val expected = mapOf(
            "nas.bok" to Material.groups("nas.crt"), "lighthouse.bok" to NO_GROUPS, "phone.bok" to Material.groups("groups.crt"),
            "camera.bok" to null, "printer.bok" to null,
        )
        fun requireGroups(what: String, answer: String) =
            assertEquals(what, expected, hosts(answer).hosts.associate { it.names.single() to it.groups })
        val stored = storedList("10.20.30.1" to listOf("nas.crt", "lighthouse.crt", "groups.crt"))
        val config = config(extra = FIXED_NAMES)
        requireGroups("a stored list", names(config, stored = stored))
        runNode(stored, config)
        requireGroups("a node", names(null, null, null))
    }

    /** "An entry of hosts describes exactly one certificate": two of the same device, one of them without groups. */
    @Test
    fun groupsOfTwoCertificatesAreNotPutTogether() {
        val stored = storedList("10.20.30.1" to listOf("phone.crt", "groups.crt", "nas.crt"))
        val found = hosts(names(config(), stored = stored)).hosts
        val phones = found.filter { it.certificate == "phone" }
        assertTrue("$found", phones.isNotEmpty() && phones.all { it.groups == NO_GROUPS || it.groups == Material.groups("groups.crt") })
        assertEquals(Material.groups("nas.crt"), found.single { it.certificate == "nas" }.groups)
    }

    /** Characters of two, three and four bytes pass in both directions. */
    @Test
    fun aNameOutsideAscii() {
        val list = hosts(names(config(), stored = storedList("10.20.30.1" to listOf("unicode.crt")))).hosts
        assertEquals(listOf(Host(emptyList(), Material.text("unicode.name"), listOf("10.20.30.7"), "characters", NO_GROUPS)), list)
    }

    /** A list that cannot be used is no error, and the library fetches it again. */
    @Test
    fun anUnusableList() {
        for (text in listOf("x", "boknames1:", "boknames1:A", both + " ", both.dropLast(1), UNICODE, "{}")) {
            val answer = names(config(), stored = text)
            assertEquals(text.take(40), HostList.Hosts("bok", emptyList()), HostList.parse(answer))
            assertNull("no text for the next start", storedNames(answer))
        }
        assertNotNull("an empty text is none", storedNames(names(config(), stored = "")))
    }

    @Test
    fun namesSwitchedOff() {
        val answer = names(config(extra = "bok_names: {enabled: false}"), stored = both)
        assertEquals(emptyList<Host>(), hosts(answer).hosts)
        assertNull("the app keeps its text", storedNames(answer))
        assertEquals(fingerprint(), JSONObject(answer).getString("node"))
    }

    /** The network keys, the private key and the expiry do not count here. All other errors have the codes of a check. */
    @Test
    fun errorsHaveTheCodesOfACheck() {
        // Only Nebula itself finds a wrong rule of the firewall, and bok_names does not ask it.
        for (input in inputs().filter { it.name != "a quoted value" }) {
            val answer = names(input.config, input.pki)
            if (input.code == null || input.code in setOf("keys", "key", "cert_expired")) hosts(answer) else requireCode(input.name, input.code, answer)
        }
    }

    @Test
    fun zeroBytesInNames() {
        val good = config()
        requireCode("configuration", "config", names(good + "\u0000"))
        requireCode("pki", "config", names(good, "$publicPki\u0000"))
        requireCode("list", "config", names(good, stored = "$both\u0000"))
        requireCode("only a zero byte", "config", names("\u0000", null, null))
    }

    @Test
    fun noAnswerContainsAKey() {
        val secrets = Secrets()
        for (input in planted()) secrets.requireNone(input.name, names(input.config, input.pki))
        secrets.requireNone("with the key in pki", names(config(), pki, both))
    }

    /** Section 13.5: the private key leaves pki before the call. */
    @Test
    fun thePublicPkiOfANetworkIsEnough() {
        val network = Network("3f0c2a5e-8b1d-4c6f-9a7e-0123456789ab", "home", config(), keys, pki, "", false, emptyList(), emptyList())
        Secrets().requireNone("publicPki", network.publicPki!!)
        assertEquals(listOf(lighthouse, phone), hosts(names(network.config, network.publicPki, both)).hosts)
    }

    // --- names of the node

    @Test
    fun withoutANodeThereAreNoNames() {
        // A failed start removes the state of earlier tests.
        assertNotNull(start(pair(), -1, config = ""))
        requireCode("null", "no_names", names(null, null, null))
        requireCode("empty", "no_names", names("", "", ""))
        assertNull(storedNames(names(null, null, null)))
    }

    @Test
    fun namesOfTheNode() {
        for (socket in listOf(false, true)) {
            assertNull(start(pair(), if (socket) pair().give() else -1, both))
            for (moment in listOf("while it runs", "after its end")) {
                val answer = names(null, null, null)
                assertEquals(moment, HostList.Hosts("bok", listOf(lighthouse, phone)), HostList.parse(answer))
                assertEquals(moment, StoredNames(fingerprint(), both), storedNames(answer))
                stop()
            }
        }
    }

    /** The text of one node is the beginning of the next one, as the service does it. */
    @Test
    fun theNextNodeUsesTheStoredText() {
        runNode(both)
        val stored = storedNames(names(null, null, null))!!
        stop()
        runNode()
        assertEquals("a node without a text", emptyList<Host>(), hosts(names(null, null, null)).hosts)
        stop()
        runNode(stored.text)
        assertEquals(listOf(lighthouse, phone), hosts(names(null, null, null)).hosts)
        assertEquals(stored, storedNames(names(null, null, null)))
    }

    @Test
    fun anUnusableListDoesNotPreventAStart() {
        for (text in listOf("x", "", "boknames1:", UNICODE, both.dropLast(1))) {
            val (tunnel, app) = runNode(text)
            assertEquals(emptyList<Host>(), hosts(names(null, null, null)).hosts)
            stop()
            assertTrue(tunnel.isClosed(3_000) && app.isClosed(3_000))
        }
    }

    // --- lookups

    @Test
    fun theNodeAnswersNamesOfTheNetwork() {
        val (tunnel, app) = runNode(both, config(extra = FIXED_NAMES))
        for ((name, address) in listOf("lighthouse.bok" to "10.20.30.1", "Phone.BOK" to "10.20.30.7", "printer.bok" to "192.0.2.10")) {
            val query = dnsQuery(name, id = 77)
            tunnel.send(dnsPacket(query))
            val answer = tunnel.receiveDns(5)
            assertEquals(77, answer.id)
            assertEquals(name, 0, answer.code)
            assertTrue(name, answer.isAnswer && answer.hasQuestionOf(query) && answer.contains(address))
        }
        assertNull("such a name never goes outside", app.receive(300))
    }

    @Test
    fun foreignNamesGoToTheApp() {
        val (tunnel, app) = runNode()
        for ((number, name) in listOf("www.example.com", "Printer", "printer.local").withIndex()) {
            val query = dnsQuery(name, id = 500 + number)
            tunnel.send(dnsPacket(query, port = 40_000 + number))
            val message = Message.read(app.receive(5_000) ?: throw AssertionError("no query for $name"))
            assertEquals(1, message.kind)
            assertEquals("numbers begin at 0", number, message.number)
            val question = Question.parse(message.content) ?: throw AssertionError("the app cannot read the query for $name")
            assertEquals(name.lowercase(), question.name.lowercase())
            assertEquals(TYPE_A, question.type)
            assertEquals(number > 0, question.isLocal)
            // The answer that the app makes itself is accepted by the library.
            app.send(Message(2, number, question.answer(listOf(InetAddress.getByName("198.51.100.80")))).bytes())
            val answer = tunnel.receiveDns(5, 40_000 + number)
            assertEquals(500 + number, answer.id)
            assertEquals(0, answer.code)
            assertTrue(answer.hasQuestionOf(query) && answer.contains("198.51.100.80"))
        }
    }

    @Test
    fun theEmptyAnswerIsAFailedLookup() {
        val (tunnel, app) = runNode()
        tunnel.send(dnsPacket(dnsQuery("www.example.com")))
        app.send(Message(2, Message.read(app.receive(5_000)!!).number).bytes())
        assertEquals("SERVFAIL", 2, tunnel.receiveDns(5).code)
    }

    @Test
    fun theNodeGoesOnWithoutTheApp() {
        val (tunnel, app) = runNode(both)
        tunnel.send(dnsPacket(dnsQuery("www.example.com"), port = 40_001))
        assertNotNull(app.receive(5_000))
        app.closeNear()
        assertEquals("a query that waited", 2, tunnel.receiveDns(5, 40_001).code)
        tunnel.send(dnsPacket(dnsQuery("www.example.com"), port = 40_002))
        assertEquals("a later one", 2, tunnel.receiveDns(5, 40_002).code)
        tunnel.send(dnsPacket(dnsQuery("lighthouse.bok"), port = 40_003))
        assertEquals("names of the network", 0, tunnel.receiveDns(5, 40_003).code)
        assertEquals("running", state())
    }

    /** Library and app together, without a network below. */
    @Test
    fun theClassOfTheAppAnswersTheLibrary() {
        val tunnel = pair()
        // The app keeps one end, and the library gets the other.
        val near = FileDescriptor()
        val far = FileDescriptor()
        Os.socketpair(OsConstants.AF_UNIX, OsConstants.SOCK_SEQPACKET, 0, near, far)
        val own = ParcelFileDescriptor.dup(near)
        val other = ParcelFileDescriptor.dup(far)
        Os.close(near)
        Os.close(far)
        assertNull(start(tunnel, other.detachFd()))
        val foreign = ForeignNames(own, { null }, {})
        try {
            tunnel.send(dnsPacket(dnsQuery("www.example.com")))
            assertEquals("SERVFAIL", 2, tunnel.receiveDns(5).code)
        } finally {
            foreign.close()
        }
        assertEquals("the node goes on without the app", "running", state())
    }

    // --- descriptors

    private fun requireClosed(what: String, tunnel: SocketPair, app: SocketPair) {
        assertTrue("$what: tunFd is still open", tunnel.isClosed(3_000))
        assertTrue("$what: namesFd is still open", app.isClosed(3_000))
    }

    @Test
    fun stopClosesBothDescriptors() {
        repeat(3) {
            val (tunnel, app) = runNode()
            assertFalse("the node keeps its tun device", tunnel.isClosed(200))
            assertFalse("the node keeps its socket", app.isClosed(200))
            stop()
            assertTrue("namesFd is open after stop", app.isClosed())
            requireClosed("after the stop", tunnel, app)
        }
    }

    @Test
    fun aNodeThatEndsByItselfClosesTheSocket() {
        val (tunnel, app) = runNode()
        tunnel.closeNear()
        assertNotNull(within(15, "await") { library.await() })
        assertTrue("namesFd is still open", app.isClosed(3_000))
    }

    @Test
    fun everyRefusedStartClosesBothDescriptors() {
        for (input in inputs().filter { it.code != null }) {
            val tunnel = pair()
            val app = pair()
            assertFalse(input.name, start(tunnel, app.give(), both, input.config, input.keys, input.pki).isNullOrBlank())
            requireClosed(input.name, tunnel, app)
            assertEquals("stopped", state())
        }
    }

    @Test
    fun zeroBytesInAStart() {
        val list = Input("in the list", config(), keys, pki, null)
        for (input in zeroInputs() + list) {
            val tunnel = pair()
            val app = pair()
            val stored = if (input === list) "$both\u0000" else both
            assertFalse(input.name, start(tunnel, app.give(), stored, input.config, input.keys, input.pki).isNullOrBlank())
            requireClosed("zero byte ${input.name}", tunnel, app)
            assertEquals("stopped", state())
        }
        val tunnel = pair()
        assertFalse(start(tunnel, -1, "\u0000").isNullOrBlank())
        assertTrue("zero byte without a socket", tunnel.isClosed(3_000))
    }

    @Test
    fun aSecondStartClosesItsOwnDescriptors() {
        val (tunnel, app) = runNode(both)
        for (text in listOf(config(), config() + "\u0000", "")) {
            val second = pair()
            val socket = pair()
            assertNotNull(start(second, socket.give(), config = text))
            requireClosed("second start", second, socket)
        }
        assertFalse("the first node lost a descriptor", tunnel.isClosed(300) || app.isClosed(300))
        assertEquals("running", state())
        assertEquals(listOf(lighthouse, phone), hosts(names(null, null, null)).hosts)
    }

    @Test
    fun aWrongTunDeviceClosesTheSocket() {
        for (number in listOf(-1, 1_000_000)) {
            val app = pair()
            val error = within(10, "start") { library.startNames(config(), keys, pki, null, number, -1, app.give()) }
            assertEquals("tun descriptor: bad file descriptor", error)
            assertTrue("namesFd is still open", app.isClosed(3_000))
        }
    }

    @Test
    fun aWrongLogClosesBothDescriptors() {
        val tunnel = pair()
        val app = pair()
        val error = within(10, "start") { library.startNames(config(), keys, pki, null, tunnel.give(), 1_000_000, app.give()) }
        assertEquals("log descriptor: bad file descriptor", error)
        requireClosed("wrong log", tunnel, app)
    }

    @Test
    fun wrongSockets() {
        val invalid = pair()
        assertEquals("names descriptor: bad file descriptor", start(invalid, 1_000_000))
        assertTrue("an invalid number", invalid.isClosed(3_000))

        val same = pair()
        val number = same.give()
        val error = within(10, "start") { library.startNames(config(), keys, pki, null, number, -1, number) }
        assertEquals("names descriptor: bad file descriptor", error)
        assertTrue("the same number twice", same.isClosed(3_000))

        val tunnel = pair()
        val stream = pair(OsConstants.SOCK_STREAM)
        assertEquals("names descriptor: not a socket for packets", start(tunnel, stream.give()))
        requireClosed("a socket for a stream", tunnel, stream)
        assertEquals("stopped", state())
    }

    /** A second close would hit whatever got the number meanwhile. */
    @Test
    fun theSocketIsClosedOnlyOnce() {
        fun requireOnce(what: String, end: (SocketPair, Int) -> Unit) {
            val tunnel = pair()
            val app = pair()
            val number = app.give()
            end(tunnel, number)
            requireClosed(what, tunnel, app)
            val files = mutableListOf<ParcelFileDescriptor>()
            try {
                // The lowest free number is used first. Another thread may have been faster.
                while (files.size < 200 && files.none { it.fd == number }) {
                    files += ParcelFileDescriptor.open(File("/dev/null"), ParcelFileDescriptor.MODE_READ_ONLY)
                }
                repeat(20) { library.check(config(), keys, pki) }
                Thread.sleep(300)
                for (file in files) Os.fstat(file.fileDescriptor)  // fails if it is closed
            } finally {
                files.forEach { it.close() }
            }
        }
        requireOnce("a refused start") { tunnel, number -> assertNotNull(start(tunnel, number, config = "")) }
        requireOnce("a zero byte") { tunnel, number -> assertNotNull(start(tunnel, number, "\u0000")) }
        requireOnce("a stopped node") { tunnel, number ->
            assertNull(start(tunnel, number))
            stop()
        }
    }

    @Test
    fun startsAndNamesLeaveNothingBehind() {
        fun cycle() {
            SocketPair().use { tunnel ->
                SocketPair().use { app ->
                    assertNull(start(tunnel, app.give(), both))
                    names(null, null, null)
                    names(config(), stored = both)
                    stop()
                    requireClosed("cycle", tunnel, app)
                }
            }
        }
        repeat(3) { cycle() }
        Thread.sleep(500)
        val descriptors = descriptors()
        val threads = threads()
        repeat(20) { cycle() }
        waitUntil(10, "descriptors as before, $descriptors") { descriptors() <= descriptors + 5 }
        waitUntil(10, "threads as before, $threads") { threads() <= threads + 10 }
    }
}
