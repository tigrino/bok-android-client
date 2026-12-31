package net.tigr.bok

import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.DatagramSocket
import java.net.InetSocketAddress
import net.tigr.bok.core.BokCore
import net.tigr.bok.core.NodeStatus
import net.tigr.bok.core.createBok
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith

/**
 * Section 3, and sections 12.4, 12.5, 12.9 and 12.10 of the library: a node in the process of the
 * tests. Its tun device is a [Tunnel]. How to prepare and run: see the top of LibraryTest.kt.
 */
@RunWith(AndroidJUnit4::class)
class LibraryNodeTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val library: BokCore = createBok()
    private val keys by lazy { Material.keys }
    private val pki by lazy { Material.pki() }
    private val resources = mutableListOf<AutoCloseable>()

    /** Every test begins and ends without a node and without the error of an earlier one. */
    @Before
    fun clean() {
        Material.requireClock()
        stop()
        if (await() != null) assertNotNull(start("", tunnel()))
        assertNull(await())
        assertEquals("stopped", state())
    }

    @After
    fun cleanUp() {
        try {
            stop()
        } finally {
            resources.forEach { it.close() }
        }
    }

    private fun tunnel() = Tunnel().also { resources += it }

    private fun log() = LogFile(context.cacheDir).also { resources += it }

    private fun start(
        config: String, tunnel: Tunnel, keys: String = this.keys, pki: String? = this.pki, log: Int = -1,
    ): String? = within(30, "start") { library.startNames(config, keys, pki, null, tunnel.give(), log, -1) }

    /** Starts a node that has to run. */
    private fun runNode(text: String = config(), log: Int = -1): Tunnel {
        val tunnel = tunnel()
        assertNull(start(text, tunnel, log = log))
        assertEquals("running", state())
        return tunnel
    }

    private fun stop() = within(15, "stop") { library.stop() }

    private fun await(): String? = within(10, "await") { library.await() }

    /** Not through NodeStatus, which turns an unreadable text into "stopped". */
    private fun state(): String = JSONObject(library.status()).getString("state")

    private fun requireClosed(what: String, tunnel: Tunnel) =
        assertTrue("$what: tunFd is still open", tunnel.isClosed(3_000))

    /** A refused start leaves nothing behind. */
    private fun requireRefused(what: String, error: String?, tunnel: Tunnel) {
        assertFalse("$what: no error", error.isNullOrBlank())
        requireClosed(what, tunnel)
        assertEquals(what, "stopped", state())
        assertNull("$what: a failed start has no reason", await())
    }

    @Test
    fun statusWithoutANode() {
        val status = JSONObject(library.status())
        assertEquals("stopped", status.getString("state"))
        assertTrue(status.isNull("reason"))
        assertTrue(status.isNull("bok"))
        assertEquals(0, status.getJSONArray("peers").length())
        assertEquals(NodeStatus.STOPPED, NodeStatus.parse(library.status()))
    }

    @Test
    fun startRunsANodeAndStopEndsIt() {
        val tunnel = runNode()
        val status = JSONObject(library.status())
        assertTrue(status.isNull("reason"))
        assertFalse(status.isNull("bok"))
        assertFalse("the node keeps its tun device", tunnel.isClosed(500))
        assertEquals("running", state())
        stop()
        assertEquals("stopped", state())
        requireClosed("after the stop", tunnel)
        assertNull(await())
        runNode()
        stop()
    }

    @Test
    fun certificatesCanBeInTheConfiguration() {
        assertNull(start(config(extra = Material.pkiSection()), tunnel(), pki = null))
        assertEquals("running", state())
    }

    @Test
    fun allObjectsUseTheSameNode() {
        val tunnel = runNode()
        val other = createBok()
        assertEquals("running", JSONObject(other.status()).getString("state"))
        within(15, "stop") { other.stop() }
        assertEquals("stopped", state())
        requireClosed("after the stop", tunnel)
    }

    @Test
    fun statusShowsTheHandshakeWithTheLighthouse() {
        runNode()
        waitUntil(20, "a pending handshake with the lighthouse") {
            NodeStatus.parse(library.status()).peers.any { it.lighthouse && it.pending && it.addresses == listOf("10.20.30.1") }
        }
        assertFalse(NodeStatus.parse(library.status()).lighthouseReached)
    }

    /** The node reads from tunFd: a packet for an unknown device begins a handshake. */
    @Test
    fun packetsFromTheTunDeviceReachTheNode() {
        val tunnel = runNode()
        waitUntil(20, "a pending handshake with 10.20.30.77") {
            tunnel.send(packet(from = 7, to = 77))
            NodeStatus.parse(library.status()).peers.any { "10.20.30.77" in it.addresses && it.pending && !it.lighthouse }
        }
        assertEquals("running", state())
    }

    /** An empty UDP packet from 10.20.30.[from] to 10.20.30.[to]. */
    private fun packet(from: Int, to: Int): ByteArray {
        val packet = byteArrayOf(
            0x45, 0, 0, 28, 0, 0, 0, 0, 64, 17, 0, 0, 10, 20, 30, from.toByte(), 10, 20, 30, to.toByte(),
            0x30, 0x39, 0x30, 0x39, 0, 8, 0, 0,
        )
        var sum = 0
        for (i in 0 until 20 step 2) sum += (packet[i].toInt() and 0xff shl 8) or (packet[i + 1].toInt() and 0xff)
        while (sum > 0xffff) sum = (sum and 0xffff) + (sum shr 16)
        packet[10] = (sum.inv() shr 8).toByte()
        packet[11] = sum.inv().toByte()
        return packet
    }

    @Test
    fun checkDoesNotAffectTheNode() {
        val tunnel = runNode()
        for (input in inputs()) {
            val answer = within(20, "check") { library.check(input.config, input.keys, input.pki) }
            if (input.code == null) requireValid(input.name, answer) else requireInvalid(input.name, input.code, answer)
        }
        assertEquals("running", state())
        assertFalse(tunnel.isClosed())
    }

    // --- errors and tunFd

    @Test
    fun everyRefusedStartClosesTheTunDevice() {
        for (input in inputs().filter { it.code != null }) {
            val tunnel = tunnel()
            requireRefused(input.name, start(input.config, tunnel, input.keys, input.pki), tunnel)
        }
    }

    @Test
    fun zeroBytesAreRefused() {
        for (input in zeroInputs()) {
            val tunnel = tunnel()
            requireRefused("zero byte ${input.name}", start(input.config, tunnel, input.keys, input.pki), tunnel)
        }
    }

    /** Errors that come later than a check could find them, or from other steps. */
    @Test
    fun errorsDuringTheStartCloseTheTunDevice() {
        val routes = tunnel()
        val wrong = config(tun = "unsafe_routes: [{route: 10.20.30.0/25, via: 10.20.30.1}]")
        requireRefused("route inside the VPN", start(wrong, routes), routes)
        DatagramSocket(InetSocketAddress("0.0.0.0", 0)).use {
            val port = tunnel()
            requireRefused("port in use", start(config(listen = "port: ${it.localPort}"), port), port)
        }
    }

    @Test
    fun invalidDescriptorsAreErrors() {
        for (number in listOf(-1, 1_000_000)) {
            val error = within(10, "start") { library.startNames(config(), keys, pki, null, number, -1, -1) }
            assertEquals("tun descriptor: bad file descriptor", error)
            assertEquals("stopped", state())
        }
        val tunnel = tunnel()
        val error = start(config(), tunnel, log = 1_000_000)
        assertEquals("log descriptor: bad file descriptor", error)
        requireRefused("invalid logFd", error, tunnel)
    }

    /** A second close would hit whatever got the number meanwhile. */
    @Test
    fun theTunDeviceIsClosedOnlyOnce() {
        fun requireOnce(what: String, end: (Int) -> Unit) {
            val tunnel = tunnel()
            val number = tunnel.give()
            end(number)
            requireClosed(what, tunnel)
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
        requireOnce("a refused start") { number ->
            assertNotNull(within(30, "start") { library.startNames("", keys, pki, null, number, -1, -1) })
        }
        requireOnce("a stopped node") { number ->
            assertNull(within(30, "start") { library.startNames(config(), keys, pki, null, number, -1, -1) })
            stop()
        }
    }

    @Test
    fun aSecondStartIsRefusedAndTheNodeKeepsRunning() {
        val first = runNode()
        val second = tunnel()
        assertEquals("a node is already running", start(config(), second))
        requireClosed("second start", second)
        val zero = tunnel()
        assertNotNull("zero byte while a node runs", start(config() + "\u0000", zero))
        requireClosed("zero byte while a node runs", zero)
        assertEquals("running", state())
        assertFalse("the first node lost its tun device", first.isClosed(300))
        stop()
        requireClosed("first node", first)
    }

    // --- log

    @Test
    fun logIsWrittenAndStaysOpen() {
        val log = log()
        log.write("before")
        runNode(log = log.number)
        waitUntil(5, "the first lines of the log") { "Disguise is active" in log.text() }
        log.write("during")
        stop()
        log.write("after")
        val lines = log.text().lines()
        assertEquals("before", lines.first())
        assertTrue("the descriptor of the caller works during a run", "during" in lines)
        assertTrue("the descriptor of the caller works after a run", "after" in lines)

        val size = log.text().length
        runNode(log = log.number)
        stop()
        assertTrue("a second run writes into the same file", log.text().length > size)
    }

    @Test
    fun logContainsTheErrorOfAFailedStart() {
        val log = log()
        val tunnel = tunnel()
        val error = start(config(inbound = "{port: any, proto: \"$UNICODE\", host: any}"), tunnel, log = log.number)
        requireRefused("unknown protocol", error, tunnel)
        assertTrue("the error quotes the value: $error", UNICODE in error!!)
        assertTrue("the log quotes the value: ${log.text()}", UNICODE in log.text())
        log.write("after")
        assertTrue(log.text().endsWith("after\n"))
    }

    @Test
    fun negativeLogMeansNoLog() {
        for (number in listOf(-1, -2)) {
            runNode(log = number)
            stop()
        }
    }

    // --- await

    /** In a fresh process this is the case without any earlier node. Run it alone to test that. */
    @Test
    fun awaitWithoutANodeReturnsAtOnce() {
        val begin = System.nanoTime()
        assertNull(await())
        assertTrue(System.nanoTime() - begin < 2_000_000_000)
    }

    @Test
    fun awaitWaitsForTheEndOfTheNode() {
        runNode()
        val waiting = List(2) { background { library.await() } }
        Thread.sleep(500)
        assertTrue("await returned while the node was running", waiting.none { it.isDone })
        stop()
        waiting.forEach { assertNull("a normal stop has no reason", it.within(5, "await")) }
        assertNull(await())
    }

    @Test
    fun awaitBelongsToItsRun() {
        runNode()
        val first = background { library.await() }
        Thread.sleep(300)
        stop()
        runNode()
        assertNull(first.within(5, "await of the first run"))
        val second = background { library.await() }
        Thread.sleep(300)
        assertFalse("await of the second run returned early", second.isDone)
        stop()
        assertNull(second.within(5, "await of the second run"))
    }

    @Test
    fun aNodeThatEndsByItselfHasAReason() {
        val tunnel = runNode()
        val waiting = background { library.await() }
        Thread.sleep(300)
        tunnel.end()
        val reason = waiting.within(10, "await")
        assertFalse("no reason", reason.isNullOrBlank())
        assertEquals("stopped", state())
        requireClosed("node that has ended", tunnel)
        assertEquals("the reason stays", reason, await())
        assertEquals(reason, JSONObject(library.status()).getString("reason"))
        stop()
        assertEquals("stop does not change it", reason, await())
        runNode()
        stop()
        assertNull("a new start clears it", await())
    }

    // --- stop

    @Test
    fun stopWithoutANodeIsHarmless() {
        repeat(3) { stop() }
        assertEquals("stopped", state())
        runNode()
        stop()
        stop()
        assertEquals("stopped", state())
    }

    @Test
    fun stopFromTwoThreads() {
        repeat(5) {
            val tunnel = runNode()
            val states = List(2) {
                background {
                    library.stop()
                    state()
                }
            }.map { it.within(15, "stop") }
            assertEquals("the node has stopped when stop returns", listOf("stopped", "stopped"), states)
            requireClosed("two stops", tunnel)
        }
    }

    /** Many ports make the start long enough to be caught. */
    @Test
    fun stopEndsAStart() {
        val slow = config(inbound = "{port: 1-20000, proto: tcp, host: any}")
        repeat(20) {
            val tunnel = tunnel()
            val starting = background { library.startNames(slow, keys, pki, null, tunnel.give(), -1, -1) }
            var seen = state()
            while (seen == "stopped" && !starting.isDone) seen = state()
            assertTrue("state $seen during a start", seen in setOf("stopped", "starting", "running"))
            stop()
            // A stop before the library has seen the start does not count for it.
            if (seen == "stopped") {
                starting.within(30, "start")
                stop()
                return@repeat
            }
            val error = starting.within(30, "start")
            assertEquals("stopped", state())
            requireClosed("a stopped start", tunnel)
            assertNull(await())
            if (error != null) {
                assertEquals("stopped during the start", error)
                runNode()
                return
            }
        }
        fail("None of 20 starts could be stopped before it was complete")
    }

    // --- rebind

    @Test
    fun rebindIsHarmless() {
        within(5, "rebind") { library.rebind() }
        assertEquals("stopped", state())
        val tunnel = runNode()
        repeat(5) { within(5, "rebind") { library.rebind() } }
        assertFalse(tunnel.isClosed(300))
        assertEquals("running", state())
        stop()
        within(5, "rebind") { library.rebind() }
        assertNull(await())
    }

    // --- repetition

    /** Runs the action 3 times to warm up and 20 times more. Neither number may grow with it. */
    private fun requireNoGrowth(action: () -> Unit) {
        repeat(3) { action() }
        Thread.sleep(500)
        val descriptors = descriptors()
        val threads = threads()
        repeat(20) { action() }
        // Threads of Go and Java stay for a while. A leak in every round would give 20 more.
        val moreDescriptors = settled(descriptors + 5, ::descriptors)
        assertTrue("from $descriptors to $moreDescriptors descriptors", moreDescriptors <= descriptors + 5)
        val moreThreads = settled(threads + 10, ::threads)
        assertTrue("from $threads to $moreThreads threads", moreThreads <= threads + 10)
    }

    /** Waits up to ten seconds until the number is not above the limit, and returns the last one. */
    private fun settled(limit: Int, count: () -> Int): Int {
        repeat(100) {
            if (count() <= limit) return count()
            Thread.sleep(100)
        }
        return count()
    }

    @Test
    fun startsAndStopsLeaveNothingBehind() {
        val log = LogFile(context.cacheDir)
        log.use {
            requireNoGrowth {
                Tunnel().use { tunnel ->
                    assertNull(start(config(), tunnel, log = log.number))
                    val waiting = background { library.await() }
                    library.status()
                    library.rebind()
                    stop()
                    assertNull(waiting.within(5, "await"))
                    requireClosed("cycle", tunnel)
                }
            }
        }
    }

    @Test
    fun refusedStartsLeaveNothingBehind() {
        val log = LogFile(context.cacheDir)
        val refused = inputs().filter { it.code != null }
        log.use {
            var n = 0
            requireNoGrowth {
                val input = refused[n++ % refused.size]
                Tunnel().use { tunnel ->
                    assertNotNull(input.name, start(input.config, tunnel, input.keys, input.pki, log.number))
                    requireClosed(input.name, tunnel)
                }
            }
        }
    }

    // --- secrets

    @Test
    fun noErrorAndNoLogContainsAKey() {
        val secrets = Secrets()
        val log = log()
        var checked = 0
        for (input in planted()) {
            Tunnel().use { tunnel ->
                val error = start(input.config, tunnel, input.keys, input.pki, log.number)
                secrets.requireNone("${input.name}: error", error.orEmpty())
                secrets.requireNone("${input.name}: status", library.status())
                stop()
                val text = log.text()
                secrets.requireNone("${input.name}: log", text.drop(checked))
                checked = maxOf(0, text.length - Secrets.LENGTH)
            }
        }
        runNode(config(logging = "level: debug"), log.number)
        waitUntil(20, "a handshake") { NodeStatus.parse(library.status()).peers.isNotEmpty() }
        secrets.requireNone("status", library.status())
        library.rebind()
        stop()
        secrets.requireNone("log", log.text())
        assertTrue("the log is not empty", log.text().lines().size > 10)
    }
}
