package net.tigr.bok.core

import java.net.InetAddress

/** The question of a DNS query. [name] is in lower case and has no dot at its end. */
class Question(val name: String, val type: Int, private val query: ByteArray, private val end: Int) {
    /** A name without a dot, or one that is looked up with mDNS. Android's raw lookup finds neither. */
    val isLocal get() = '.' !in name || name.endsWith(".local")

    /** The answer with those of [addresses] that belong to the type, at most [MAX_ADDRESSES]. It can be without content. */
    fun answer(addresses: List<InetAddress>): ByteArray {
        val length = when (type) { A -> 4; AAAA -> 16; else -> 0 }
        val fitting = addresses.map { it.address }.filter { it.size == length }.take(MAX_ADDRESSES)
        val head = query.copyOf(end)
        head[2] = (head[2].toInt() and 1 or 0x80).toByte()  // an answer, "recursion desired" as in the query
        head[3] = 0x80.toByte()                             // recursion available, no error
        for (i in 6..11) head[i] = 0
        head[7] = fitting.size.toByte()
        // 0xc00c refers to the name in the question.
        return fitting.fold(head) { all, a -> all + byteArrayOf(0xc0.toByte(), 12, 0, type.toByte(), 0, 1, 0, 0, 0, TTL, 0, a.size.toByte()) + a }
    }

    companion object {
        const val A = 1
        const val AAAA = 28
        private const val TTL: Byte = 60
        private const val MAX_ADDRESSES = 16

        /** Null if [query] is no query with exactly one question that can be read. */
        fun parse(query: ByteArray): Question? {
            if (query.size < 12 || query[2].toInt() < 0 || query[4].toInt() != 0 || query[5].toInt() != 1) return null
            val labels = mutableListOf<String>()
            var i = 12
            while (true) {
                val length = query.getOrNull(i)?.toInt() ?: return null
                if (length == 0) break
                // Negative and larger values are references, which a question does not have.
                if (length !in 1..63 || i + 1 + length >= query.size) return null
                labels += String(query, i + 1, length, Charsets.ISO_8859_1).lowercase()
                i += length + 1
            }
            // RFC 1035: at most 255 bytes with all lengths.
            if (i + 1 - 12 > 255 || i + 5 > query.size) return null
            val type = (query[i + 1].toInt() and 255 shl 8) or (query[i + 2].toInt() and 255)
            return Question(labels.joinToString("."), type, query, i + 5)
        }
    }
}
