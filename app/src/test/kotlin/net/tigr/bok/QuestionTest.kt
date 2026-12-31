package net.tigr.bok

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import net.tigr.bok.core.Question
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Section 13.3: queries that the app answers itself. The packets are built and read here by RFC 1035, RFC 3596 (AAAA) and
 * RFC 6891 (EDNS), without the class that is tested.
 */
class QuestionTest {

    private val a = 1
    private val aaaa = 28
    private val https = 65

    private val v4 = listOf("192.0.2.10", "192.0.2.11")
    private val v6 = listOf("2001:db8::10")

    private fun addresses(texts: List<String>) = texts.map { InetAddress.getByName(it) }

    private fun number(value: Int) = byteArrayOf((value shr 8).toByte(), value.toByte())

    private fun label(text: String) = text.toByteArray(Charsets.ISO_8859_1).let { byteArrayOf(it.size.toByte()) + it }

    /** A name without compression. The empty text is the root. */
    private fun name(text: String): ByteArray {
        val out = ByteArrayOutputStream()
        if (text.isNotEmpty()) text.split('.').forEach { out.write(label(it)) }
        out.write(0)
        return out.toByteArray()
    }

    /** RD is set, as Android does it. */
    private fun header(id: Int = 0x1234, flags: Int = 0x0100, questions: Int = 1, more: Int = 0) =
        number(id) + number(flags) + number(questions) + number(0) + number(0) + number(more)

    private fun question(name: ByteArray, type: Int, kind: Int = 1) = name + number(type) + number(kind)

    private fun query(name: String, type: Int = a, id: Int = 0x1234, flags: Int = 0x0100) = header(id, flags) + question(name(name), type)

    /** OPT record: root, type 41, size 4096, no options. */
    private val opt = byteArrayOf(0) + number(41) + number(4096) + byteArrayOf(0, 0, 0, 0, 0, 0)

    private class Resource(val name: String, val type: Int, val kind: Int, val ttl: Long, val data: ByteArray)

    /** Reads a whole message and fails if anything is missing or left over. */
    private inner class Message(val bytes: ByteArray) {
        private var at = 12
        val id = short(0)
        val flags = short(2)
        val names = mutableListOf<String>()
        val questionEnd: Int
        val answers: List<Resource>
        val others: List<Resource>

        init {
            repeat(short(4)) {
                names += readName()
                at += 4
            }
            questionEnd = at
            answers = List(short(6)) { resource() }
            others = List(short(8) + short(10)) { resource() }
            assertEquals("bytes behind the message", bytes.size, at)
        }

        fun short(at: Int) = (bytes[at].toInt() and 0xff shl 8) or (bytes[at + 1].toInt() and 0xff)

        private fun resource(): Resource {
            val name = readName()
            val type = short(at)
            val kind = short(at + 2)
            val ttl = (short(at + 4).toLong() shl 16) or short(at + 6).toLong()
            val size = short(at + 8)
            val data = bytes.copyOfRange(at + 10, at + 10 + size)
            assertTrue("record beyond the end", at + 10 + size <= bytes.size)
            at += 10 + size
            return Resource(name, type, kind, ttl, data)
        }

        private fun readName(): String {
            val labels = mutableListOf<String>()
            var place = at
            var jumps = 0
            while (true) {
                val size = bytes[place].toInt() and 0xff
                if (size and 0xc0 == 0xc0) {
                    if (jumps++ == 0) at = place + 2
                    assertTrue("too many pointers", jumps < 10)
                    place = short(place) and 0x3fff
                } else {
                    assertTrue("label of $size", size < 64)
                    place++
                    if (size == 0) break
                    labels += String(bytes, place, size, Charsets.ISO_8859_1)
                    place += size
                }
            }
            if (jumps == 0) at = place
            return labels.joinToString(".")
        }

        /** RFC 1035, 4.1.1: an answer without error to a standard query, not cut, with RD of the query. */
        fun requireNoError(rd: Boolean = true) {
            assertEquals("QR", 1, flags shr 15)
            assertEquals("opcode", 0, flags shr 11 and 15)
            assertEquals("TC", 0, flags shr 9 and 1)
            assertEquals("RD", if (rd) 1 else 0, flags shr 8 and 1)
            assertEquals("RCODE", 0, flags and 15)
        }
    }

    private fun parse(query: ByteArray): Question = Question.parse(query) ?: throw AssertionError("a valid query was refused")

    private fun requireSame(expected: String, question: Question) = assertEquals(expected.lowercase(), question.name.lowercase())

    @Test
    fun nameAndType() {
        for (name in listOf("printer", "printer.local", "nas.example.com", "a", "1.2.3.4.5.6.7.8", "_http._tcp.local", "x-1.example")) {
            for (type in listOf(a, aaaa, https, 12, 255, 65535)) {
                val question = parse(query(name, type))
                requireSame(name, question)
                assertEquals(type, question.type)
            }
        }
    }

    /** Names in .local and names without a dot, section 13.3. Upper and lower case are the same in DNS. */
    @Test
    fun localNames() {
        for (name in listOf("printer", "PRINTER", "printer.local", "a.b.local", "Printer.LOCAL", "printer.Local", "local")) {
            assertTrue(name, parse(query(name)).isLocal)
        }
        for (name in listOf("nas.example.com", "printer.local.example.com", "printer.notlocal", "local.example", "a.locale", "printer.bok")) {
            assertFalse(name, parse(query(name)).isLocal)
        }
    }

    /** Every prefix of a query is incomplete. */
    @Test
    fun truncatedQueries() {
        for (name in listOf("printer", "printer.local", "")) {
            val query = query(name)
            for (length in query.indices) assertNull("$length bytes of <$name>", Question.parse(query.copyOf(length)))
        }
    }

    /** What follows the question may be cut or damaged, but nothing is thrown. */
    @Test
    fun truncatedEdns() {
        val query = header(more = 1) + question(name("printer.local"), a) + opt
        for (length in query.indices) Question.parse(query.copyOf(length))?.answer(addresses(v4))
    }

    @Test
    fun notExactlyOneQuestion() {
        val one = question(name("printer"), a)
        assertNull("two", Question.parse(header(questions = 2) + one + one))
        assertNull("two, one of them missing", Question.parse(header(questions = 2) + one))
        assertNull("none", Question.parse(header(questions = 0)))
        assertNull("none, but one follows", Question.parse(header(questions = 0) + one))
        assertNull("65535", Question.parse(header(questions = 65535) + one))
    }

    /** The only name in front of the question is the question itself, so a pointer leads nowhere. */
    @Test
    fun pointersInTheQuestion() {
        fun pointer(to: Int) = number(0xc000 or to)
        assertNull("to itself", Question.parse(header() + question(pointer(12), a)))
        assertNull("to the name around it", Question.parse(header() + question(label("a") + pointer(12), a)))
        assertNull("beyond the end", Question.parse(header() + question(pointer(0x3fff), a)))
        assertNull("beyond the end, after a label", Question.parse(header() + question(label("a") + pointer(0x3fff), a)))
        val second = header() + question(pointer(18), a) + pointer(12)
        assertNull("two in a circle", Question.parse(second))
        // Into the header and behind the question: whatever it gives, it ends.
        for (to in 0..40) Question.parse(header() + question(label("a") + pointer(to), a) + ByteArray(20))?.answer(addresses(v4))
    }

    @Test
    fun lengthOfLabels() {
        val longest = "a".repeat(63)
        requireSame("$longest.local", parse(query("$longest.local")))
        requireSame(longest, parse(query(longest)))
        // 64 and more do not exist, these bits have another meaning.
        for (size in listOf(64, 65, 127, 128, 191)) {
            val name = byteArrayOf(size.toByte()) + ByteArray(size) { 'a'.code.toByte() } + 0
            assertNull("label of $size", Question.parse(header() + question(name, a)))
        }
    }

    /** RFC 1035, 2.3.4: 255 bytes with all lengths, which are 253 characters. */
    @Test
    fun lengthOfNames() {
        val longest = "${"a".repeat(63)}.".repeat(3) + "b".repeat(61)
        assertEquals(255, name(longest).size)
        requireSame(longest, parse(query(longest)))
        val answer = Message(parse(query(longest)).answer(addresses(v4)))
        assertEquals(2, answer.answers.size)
    }

    @Test
    fun namesThatAreTooLong() {
        val longest = "${"a".repeat(63)}.".repeat(3) + "b".repeat(61)
        assertNull("256 bytes", Question.parse(query(longest + "b")))
        assertNull("many short labels", Question.parse(query("a.".repeat(400) + "a")))
    }

    /** Such bytes are allowed in DNS. They must not end the thread that reads. */
    @Test
    fun oddBytesInNames() {
        for (byte in 0..255) {
            val query = header() + question(byteArrayOf(3, 'a'.code.toByte(), byte.toByte(), 'b'.code.toByte()) + name("local"), a)
            val question = Question.parse(query) ?: continue
            question.isLocal
            val answer = question.answer(addresses(v4))
            assertArrayEquals("the question is repeated", query.copyOfRange(12, query.size), answer.copyOfRange(12, query.size))
        }
    }

    // --- answers

    private fun requireAnswer(query: ByteArray, given: List<String>, type: Int, expected: List<String>) {
        val question = parse(query)
        val message = Message(question.answer(addresses(given)))
        val asked = Message(query)
        message.requireNoError(rd = asked.flags shr 8 and 1 == 1)
        assertEquals("number", asked.id, message.id)
        assertEquals("one question", 1, message.names.size)
        val end = asked.questionEnd
        assertArrayEquals("the same question, also its case", query.copyOfRange(12, end), message.bytes.copyOfRange(12, message.questionEnd))
        assertEquals(expected, message.answers.map { InetAddress.getByAddress(it.data).hostAddress!! })
        for (record in message.answers) {
            assertEquals(asked.names.single().lowercase(), record.name.lowercase())
            assertEquals(type, record.type)
            assertEquals("class", 1, record.kind)
            assertEquals("TTL", 60L, record.ttl)
        }
    }

    private val v6Text = v6.map { InetAddress.getByName(it).hostAddress!! }

    @Test
    fun answerWithAddresses() {
        for (name in listOf("printer", "Printer.LOCAL", "a.b.local")) {
            requireAnswer(query(name, a), v4, a, v4)
            requireAnswer(query(name, aaaa), v6, aaaa, v6Text)
        }
        requireAnswer(query("printer", a, id = 0), v4, a, v4)
        requireAnswer(query("printer", a, id = 0xffff), v4, a, v4)
        requireAnswer(query("printer", a, flags = 0), v4, a, v4)
    }

    /** Network.getAllByName gives both kinds in one list. */
    @Test
    fun onlyTheAddressesOfTheType() {
        requireAnswer(query("printer", a), v6 + v4, a, v4)
        requireAnswer(query("printer", aaaa), v4 + v6, aaaa, v6Text)
        requireAnswer(query("printer", a), v6, a, emptyList())
        requireAnswer(query("printer", aaaa), v4, aaaa, emptyList())
    }

    /** "Other types get an answer without content." */
    @Test
    fun otherTypesHaveNoContent() {
        for (type in listOf(https, 64, 12, 16, 33, 255, 5)) requireAnswer(query("printer.local", type), v4 + v6, type, emptyList())
    }

    @Test
    fun answerWithoutAddresses() {
        requireAnswer(query("printer", a), emptyList(), a, emptyList())
        requireAnswer(query("printer", aaaa), emptyList(), aaaa, emptyList())
    }

    /** The records of the query are not part of the answer, so its numbers have to be right. Message checks that. */
    @Test
    fun edns() {
        for (type in listOf(a, aaaa, https)) {
            val query = header(more = 1) + question(name("printer.local"), type) + opt
            requireAnswer(query, v4 + v6, type, if (type == a) v4 else if (type == aaaa) v6Text else emptyList())
        }
        val padded = header(more = 1) + question(name("printer.local"), a) + opt.copyOf(9) + number(104) + number(12) + number(100) + ByteArray(100)
        requireAnswer(padded, v4, a, v4)
    }

    /**
     * A device in the network below can announce any number. The library takes up to 8192 bytes, section 15.10 there. The design does
     * not say how many are passed on.
     */
    @Test
    fun manyAddresses() {
        for ((type, all) in listOf(a to listOf("192.0.2", "198.51.100", "203.0.113").flatMap { net -> (0..255).map { "$net.$it" } }, aaaa to (1..2000).map { "2001:db8::$it" })) {
            val answer = Message(parse(query("printer", type)).answer(addresses(all)))
            answer.requireNoError()
            assertTrue("${answer.bytes.size} bytes", answer.bytes.size <= 8192)
            val found = answer.answers.map { InetAddress.getByAddress(it.data) }
            assertTrue("nothing", found.isNotEmpty())
            assertEquals(addresses(all).take(found.size), found)
        }
    }

    /** The query belongs to the caller. An answer can be made more than once. */
    @Test
    fun answersDoNotChangeTheQuery() {
        val query = query("printer.local")
        val copy = query.copyOf()
        val question = Question.parse(query)
        assertNotNull(question)
        val first = question!!.answer(addresses(v4))
        assertArrayEquals(copy, query)
        assertArrayEquals(first, question.answer(addresses(v4)))
    }
}
