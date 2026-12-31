package net.tigr.bok

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.ParcelFileDescriptor
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import net.tigr.bok.vpn.ForeignNames
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith

/**
 * Section 13.3: the test stands for the library at the other end of the socket. An exception in any thread of the class ends the
 * process of the tests, so a crash is noticed. Some tests need a network connection of the device, but no particular answer.
 */
@RunWith(AndroidJUnit4::class)
class ForeignNamesTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val pair = SocketPair()
    private var tested: ForeignNames? = null

    private fun start(below: () -> Network?, newList: () -> Unit = {}) =
        ForeignNames(socket = pair.far, below = below, newList = newList).also { tested = it }

    @After
    fun cleanUp() {
        tested?.close()
        pair.close()
    }

    private fun network(): Network = context.getSystemService(ConnectivityManager::class.java).activeNetwork
        ?: throw AssertionError("This test needs a network connection")

    private fun ask(number: Int, query: ByteArray) = pair.send(Message(1, number, query).bytes())

    private fun next(milliseconds: Int): Message? = pair.receive(milliseconds)?.let(Message::read)?.also {
        assertEquals("only answers go to the library: $it", 2, it.kind)
    }

    private fun requireAnswer(number: Int, milliseconds: Int = 12_000): Message {
        val answer = next(milliseconds) ?: throw AssertionError("no answer to query $number")
        assertEquals(number, answer.number)
        return answer
    }

    private fun requireEmpty(number: Int, milliseconds: Int = 2_000) =
        assertEquals("the empty answer", 0, requireAnswer(number, milliseconds).content.size)

    private fun requireSilence(milliseconds: Int = 500) = assertNull("a message without a query", next(milliseconds))

    /** Reads until all numbers have an answer. Fails if one has two. Returns the messages in their order. */
    private fun requireOneAnswerEach(numbers: Collection<Int>, seconds: Long, seen: List<Message> = emptyList()): List<Message> {
        val answers = seen.toMutableList()
        val end = System.nanoTime() + seconds * 1_000_000_000
        while (answers.size < numbers.size && System.nanoTime() < end) next(200)?.let { answers += it }
        val open = numbers - answers.map { it.number }.toSet()
        assertEquals("queries without an answer after $seconds seconds", emptyList<Int>(), open.toList())
        assertEquals("one answer each", numbers.sorted(), answers.map { it.number }.sorted())
        requireSilence()
        return answers
    }

    // --- the messages

    @Test
    fun withoutANetworkTheEmptyAnswerFollowsAtOnce() {
        start({ null })
        // The number has 32 bits without a sign, big endian.
        for (number in listOf(0, 1, 0x01020304, Int.MAX_VALUE, Int.MIN_VALUE, -1)) {
            for ((name, type) in listOf("www.example.com" to TYPE_A, "printer" to TYPE_A, "printer.local" to TYPE_AAAA, "nas.example.com" to TYPE_HTTPS)) {
                ask(number, dnsQuery(name, type))
                requireEmpty(number)
            }
        }
        requireSilence()
    }

    @Test
    fun kind3SaysThatThereIsANewList() {
        val calls = AtomicInteger()
        start({ null }, { calls.incrementAndGet() })
        ask(1, dnsQuery("www.example.com"))
        requireEmpty(1)
        assertEquals(0, calls.get())
        for (count in 1..3) {
            pair.send(Message(3, 0).bytes())
            waitUntil(2, "call $count") { calls.get() == count }
        }
        requireSilence()
        assertEquals(3, calls.get())
    }

    @Test
    fun otherKindsAreIgnored() {
        val calls = AtomicInteger()
        start({ null }, { calls.incrementAndGet() })
        for (kind in listOf(0, 2, 4, 5, 127, 128, 255)) {
            pair.send(Message(kind, 7).bytes())
            pair.send(Message(kind, 7, dnsQuery("www.example.com")).bytes())
        }
        requireSilence()
        ask(8, dnsQuery("www.example.com"))
        requireEmpty(8)
        assertEquals(0, calls.get())
    }

    /** A message has at least five bytes. */
    @Test
    fun shortMessagesAreIgnored() {
        start({ null })
        for (kind in listOf(1, 0, 255)) for (size in 1..4) pair.send(Message(kind, 0).bytes().copyOf(size))
        requireSilence()
        ask(9, dnsQuery("www.example.com"))
        requireEmpty(9)
    }

    /** Every query gets an answer, also one that cannot be read. */
    @Test
    fun unreadableQueriesGetAnAnswer() {
        val network = network()
        start({ network })
        val query = dnsQuery("printer.local")
        val queries = query.indices.map { query.copyOf(it) } +
            listOf(ByteArray(12), ByteArray(1500), ByteArray(1500) { -1 }, ByteArray(300) { (it * 7).toByte() })
        for ((number, content) in queries.withIndex()) {
            ask(number, content)
            requireAnswer(number)
        }
        requireSilence()
    }

    // --- lookups

    /** Whatever this network answers: the message is empty or an answer to this question. */
    @Test
    fun answersBelongToTheirQuery() {
        val network = network()
        start({ network })
        val queries = listOf(
            dnsQuery("www.example.com"), dnsQuery("www.example.com", TYPE_AAAA), dnsQuery("www.example.com", TYPE_HTTPS),
            dnsQuery("Printer.LOCAL"), dnsQuery("printer"), dnsQuery("printer", TYPE_AAAA), dnsQuery("a.invalid"),
        )
        queries.forEachIndexed { number, query -> ask(number, query) }
        for (answer in requireOneAnswerEach(queries.indices.toList(), 12)) {
            if (answer.content.isEmpty()) continue
            assertTrue("$answer is too short", answer.content.size >= 12)
            val message = DnsAnswer(answer.content)
            assertTrue("$answer is a query", message.isAnswer)
            assertTrue("$answer has another question", message.hasQuestionOf(queries[answer.number]))
        }
    }

    /** They need no lookup, so they do not wait for one. Whether such an answer is empty or a message without records is not clear. */
    @Test
    fun otherTypesOfLocalNamesAreAnsweredAtOnce() {
        val network = network()
        start({ network })
        var number = 0
        for (name in listOf("printer", "printer.local")) {
            for (type in listOf(TYPE_HTTPS, TYPE_TXT, 12, 33, 255)) {
                ask(++number, dnsQuery(name, type))
                val content = requireAnswer(number, 2_000).content
                if (content.isNotEmpty()) assertEquals("records of type $type", 0, DnsAnswer(content).records)
            }
        }
    }

    /** The network is asked for at the time of the query. */
    @Test
    fun theNetworkIsThatOfTheMoment() {
        val calls = AtomicInteger()
        start({
            calls.incrementAndGet()
            null
        })
        for (number in 1..3) {
            ask(number, dnsQuery("www.example.com"))
            requireEmpty(number)
            assertTrue("asked ${calls.get()} times for $number queries", calls.get() >= number)
        }
    }

    // --- many queries

    /**
     * Names in .local wait for mDNS, and at most 32 of these lookups run at once, so many stay open. If a network answers them all
     * quickly, only the numbers of the answers are checked.
     */
    private fun askLocal(numbers: Iterable<Int>) = within(20, "sending") {
        for (number in numbers) ask(number, dnsQuery("bok-test-$number.local"))
    }

    @Test
    fun atMost200QueriesAreOpenAndTheOldestGivesWay() {
        val network = network()
        start({ network })
        askLocal(0 until 300)
        val early = mutableListOf<Message>()
        val end = System.nanoTime() + 1_500_000_000
        while (System.nanoTime() < end) next(100)?.let { early += it }
        val open = (0 until 300) - early.map { it.number }.toSet()
        assertTrue("${open.size} queries are open", open.size <= 200)
        // If the new one were refused, the last ones would have been answered first.
        if (open.isNotEmpty()) assertTrue("the last query was ended before $open", 299 in open)
        requireOneAnswerEach((0 until 300).toList(), 13, early)
    }

    /** A number that is used again belongs to a new query. */
    @Test
    fun numbersCanBeUsedAgain() {
        start({ null })
        repeat(1000) {
            ask(5, dnsQuery("www.example.com"))
            requireEmpty(5)
        }
        requireSilence()
    }

    /**
     * Quick answers must not leave anything behind that waits for the 10 seconds of a query. What waits is counted in the executors
     * of the class if there are any, and by the memory: each query has 1200 bytes.
     */
    private fun requireNothingWaits(below: Network?) {
        val foreign = start({ below })
        val query = dnsQuery("printer", TYPE_TXT, padding = 1150)
        fun round(first: Int) {
            for (number in first until first + 20) ask(number, query)
            val answered = List(20) { (next(5_000) ?: throw AssertionError("no answer after query $first")).number }
            assertEquals((first until first + 20).toList(), answered.sorted())
        }
        repeat(100) { round(it * 20) }
        val threads = threads()
        val before = usedMemory()
        repeat(1000) { round(2000 + it * 20) }
        val waiting = waitingTasks(foreign)
        val more = usedMemory() - before
        assertTrue("$waiting tasks wait after 20000 answered queries", waiting <= 250)
        assertTrue("$more bytes more after 20000 answered queries", more < 20_000 * 125)
        assertTrue("from $threads to ${threads()} threads", threads() <= threads + 40)
    }

    private fun usedMemory(): Long = (1..5).minOf {
        Runtime.getRuntime().gc()
        System.runFinalization()
        Thread.sleep(100)
        Runtime.getRuntime().run { totalMemory() - freeMemory() }
    }

    /** The class does not show its executors, so all of its fields are searched. */
    private fun waitingTasks(foreign: ForeignNames): Int = ForeignNames::class.java.declaredFields.sumOf { field ->
        field.isAccessible = true
        (field.get(foreign) as? java.util.concurrent.ThreadPoolExecutor)?.queue?.size ?: 0
    }

    @Test
    fun manyQuickAnswersLeaveNoWaitingTasks() = requireNothingWaits(network())

    @Test
    fun manyAnswersWithoutANetworkLeaveNoWaitingTasks() = requireNothingWaits(null)

    // --- change of the network

    @Test
    fun aChangeOfTheNetworkEndsOpenQueries() {
        val network = network()
        val foreign = start({ network })
        askLocal(0 until 100)
        Thread.sleep(300)
        foreign.networkChanged()
        val answers = requireOneAnswerEach((0 until 100).toList(), 2)
        // Those that were still open got the empty answer. All later ones are lookups of their own.
        assertTrue("$answers", answers.all { it.content.isEmpty() || it.content.size >= 12 })
        ask(100, dnsQuery("www.example.com"))
        requireAnswer(100)
        requireSilence()
    }

    @Test
    fun changesOfTheNetworkWithoutQueriesAreHarmless() {
        val foreign = start({ null })
        repeat(10) { foreign.networkChanged() }
        ask(1, dnsQuery("www.example.com"))
        requireEmpty(1)
        requireSilence()
    }

    @Test
    fun changesDuringQueriesGiveNoSecondAnswer() {
        val network = network()
        val foreign = start({ network })
        val changing = background { repeat(200) { foreign.networkChanged().also { Thread.sleep(2) } } }
        val seen = mutableListOf<Message>()
        for (number in 0 until 400) {
            ask(number, dnsQuery("bok-test-$number.local"))
            while (true) seen += next(0) ?: break
        }
        changing.within(20, "networkChanged")
        requireOneAnswerEach((0 until 400).toList(), 13, seen)
    }

    // --- errors

    @Test
    fun anErrorOfTheNetworkGivesTheEmptyAnswer() {
        start({ throw IllegalStateException("test") })
        for (number in 1..3) {
            for (name in listOf("www.example.com", "printer.local")) {
                ask(number, dnsQuery(name))
                requireEmpty(number)
            }
        }
    }

    @Test
    fun anErrorOfTheNewListEndsNothing() {
        val called = CountDownLatch(2)
        start({ null }, {
            called.countDown()
            throw IllegalStateException("test")
        })
        repeat(2) { pair.send(Message(3, 0).bytes()) }
        assertTrue("newList was not called again after an error", called.await(5, TimeUnit.SECONDS))
        ask(1, dnsQuery("www.example.com"))
        requireEmpty(1)
    }

    // --- end

    @Test
    fun closeClosesTheSocket() {
        val foreign = start({ null })
        assertFalse(pair.isClosed(200))
        within(5, "close") { foreign.close() }
        assertTrue("the socket is still open", pair.isClosed(2_000))
        within(5, "second close") { foreign.close() }
        within(5, "networkChanged after close") { foreign.networkChanged() }
    }

    @Test
    fun closeWithOpenQueries() {
        val network = network()
        val foreign = start({ network })
        askLocal(0 until 150)
        Thread.sleep(200)
        within(5, "close") { foreign.close() }
        val answers = generateSequence { next(0) }.toList()
        assertEquals("one answer each", answers.size, answers.map { it.number }.toSet().size)
        assertTrue("the socket is still open", pair.isClosed(2_000))
        within(5, "second close") { foreign.close() }
        // Late results must not end the process.
        Thread.sleep(3_000)
    }

    @Test
    fun closeFromSeveralThreads() {
        val network = network()
        val foreign = start({ network })
        askLocal(0 until 50)
        List(4) { background { foreign.close() } }.forEach { it.within(5, "close") }
        assertTrue("the socket is still open", pair.isClosed(2_000))
    }

    /** The number of the descriptor can belong to another file after close. Neither a late answer nor a second close may touch it. */
    @Test
    fun lateAnswersDoNotReachAnotherFile() {
        val network = network()
        val number = pair.far.fd
        val foreign = start({ network })
        askLocal(0 until 100)
        Thread.sleep(200)
        within(5, "close") { foreign.close() }
        val file = File.createTempFile("names", ".txt", context.cacheDir)
        val open = mutableListOf<ParcelFileDescriptor>()
        try {
            // The lowest free number is used first. Another thread may have been faster.
            while (open.size < 200 && open.none { it.fd == number }) open += ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE)
            foreign.close()
            // Longer than a query can take.
            Thread.sleep(11_000)
            for (descriptor in open) Os.fstat(descriptor.fileDescriptor)  // fails if it is closed
            assertEquals("something was written into another file", 0L, file.length())
        } finally {
            open.forEach { it.close() }
            file.delete()
        }
    }

    @Test
    fun theLibraryClosesItsEnd() {
        val network = network()
        val foreign = start({ network })
        askLocal(0 until 100)
        pair.closeNear()
        Thread.sleep(3_000)
        foreign.networkChanged()
        within(5, "close") { foreign.close() }
        within(5, "second close") { foreign.close() }
    }

    @Test
    fun nothingIsLeftBehind() {
        fun cycle() = SocketPair().use { other ->
            val foreign = ForeignNames(other.far, { null }, {})
            other.send(Message(1, 1, dnsQuery("www.example.com")).bytes())
            assertTrue("no answer", other.receive(2_000) != null)
            foreign.close()
            assertTrue("the socket is still open", other.isClosed(2_000))
        }
        repeat(3) { cycle() }
        Thread.sleep(500)
        val descriptors = descriptors()
        val threads = threads()
        repeat(30) { cycle() }
        waitUntil(15, "descriptors as before, $descriptors") { descriptors() <= descriptors + 5 }
        waitUntil(15, "threads as before, $threads") { threads() <= threads + 10 }
    }
}
