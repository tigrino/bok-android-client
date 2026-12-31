package net.tigr.bok

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.FileDescriptor
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.Base64

/** A pair of sockets. The test keeps one end, the app or the library gets the other. */
class SocketPair(type: Int = OsConstants.SOCK_SEQPACKET) : AutoCloseable {
    private val near: ParcelFileDescriptor

    /** Belongs to whoever gets it. */
    val far: ParcelFileDescriptor

    init {
        val one = FileDescriptor()
        val other = FileDescriptor()
        Os.socketpair(OsConstants.AF_UNIX, type, 0, one, other)
        near = ParcelFileDescriptor.dup(one)
        far = ParcelFileDescriptor.dup(other)
        Os.close(one)
        Os.close(other)
    }

    fun give(): Int = far.detachFd()

    private fun poll(events: Int, milliseconds: Int): Int {
        val poll = StructPollfd().apply {
            fd = near.fileDescriptor
            this.events = events.toShort()
        }
        Os.poll(arrayOf(poll), milliseconds)
        return poll.revents.toInt()
    }

    /** True if nobody has the other end open any more. */
    fun isClosed(milliseconds: Int = 0): Boolean = poll(0, milliseconds) and OsConstants.POLLHUP != 0

    fun send(packet: ByteArray) {
        Os.write(near.fileDescriptor, packet, 0, packet.size)
    }

    /** The next packet, or null if there is none within this time or the other end is closed. */
    fun receive(milliseconds: Int): ByteArray? {
        if (poll(OsConstants.POLLIN, milliseconds) and OsConstants.POLLIN == 0) return null
        val buffer = ByteArray(65536)
        val size = Os.read(near.fileDescriptor, buffer, 0, buffer.size)
        return if (size == 0) null else buffer.copyOf(size)
    }

    fun closeNear() = near.close()

    override fun close() {
        near.close()
        far.close()
    }
}

/** Section 13.3: kind (1), number (4), content. */
class Message(val kind: Int, val number: Int, val content: ByteArray = ByteArray(0)) {
    fun bytes(): ByteArray = byteArrayOf(kind.toByte()) + ByteBuffer.allocate(4).putInt(number).array() + content

    override fun toString() = "kind $kind, number $number, ${content.size} bytes"

    companion object {
        fun read(packet: ByteArray): Message {
            check(packet.size >= 5) { "a message of ${packet.size} bytes" }
            return Message(packet[0].toInt() and 0xff, ByteBuffer.wrap(packet, 1, 4).int, packet.copyOfRange(5, packet.size))
        }
    }
}

const val TYPE_A = 1
const val TYPE_TXT = 16
const val TYPE_AAAA = 28
const val TYPE_HTTPS = 65

/** A DNS query by RFC 1035. With [padding] it has an OPT record with so many bytes more (RFC 7830). */
fun dnsQuery(name: String, type: Int = TYPE_A, id: Int = 0x1234, padding: Int = -1): ByteArray {
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).run {
        for (value in listOf(id, 0x0100, 1, 0, 0, if (padding < 0) 0 else 1)) writeShort(value)
        for (label in name.split('.')) {
            writeByte(label.length)
            write(label.toByteArray(Charsets.US_ASCII))
        }
        writeByte(0)
        writeShort(type)
        writeShort(1)
        if (padding >= 0) {
            writeByte(0)
            for (value in listOf(41, 4096, 0, 0, padding + 4, 12, padding)) writeShort(value)
            write(ByteArray(padding))
        }
    }
    return bytes.toByteArray()
}

private fun ByteArray.short(at: Int) = (this[at].toInt() and 0xff shl 8) or (this[at + 1].toInt() and 0xff)

/** What the tests need of a DNS answer. */
class DnsAnswer(private val bytes: ByteArray) {
    val id = bytes.short(0)
    val isAnswer = bytes[2].toInt() and 0x80 != 0
    val code = bytes[3].toInt() and 15
    val records = bytes.short(6)

    /** The question of a query with one question and without compression, except for the case of its letters. */
    fun hasQuestionOf(query: ByteArray): Boolean {
        var end = 12
        while (query[end].toInt() != 0) end += query[end] + 1
        end += 5
        fun text(all: ByteArray) = String(all, 12, end - 12, Charsets.ISO_8859_1).lowercase()
        return bytes.size >= end && bytes.short(4) == 1 && text(bytes) == text(query)
    }

    /** The addresses of type A stand in the message as four bytes. */
    fun contains(address: String): Boolean {
        val wanted = InetAddress.getByName(address).address
        return (12..bytes.size - 4).any { start -> wanted.indices.all { bytes[start + it] == wanted[it] } }
    }
}

/** An IPv4 packet with UDP from the phone, 10.20.30.7, to port 53 of the DNS server. The UDP checksum is left out. */
fun dnsPacket(query: ByteArray, server: String = "10.20.30.1", port: Int = 40000): ByteArray {
    val size = 28 + query.size
    val packet = ByteBuffer.allocate(size)
    packet.put(0x45).put(0).putShort(size.toShort()).putInt(0).put(64).put(17).putShort(0)
    packet.put(InetAddress.getByName("10.20.30.7").address).put(InetAddress.getByName(server).address)
    packet.putShort(port.toShort()).putShort(53).putShort((8 + query.size).toShort()).putShort(0).put(query)
    val bytes = packet.array()
    var sum = 0
    for (i in 0 until 20 step 2) sum += bytes.short(i)
    while (sum > 0xffff) sum = (sum and 0xffff) + (sum shr 16)
    packet.putShort(10, sum.inv().toShort())
    return bytes
}

/** The next DNS answer that the node writes to its tun device for this port. Other packets are skipped. */
fun SocketPair.receiveDns(seconds: Long, port: Int = 40000): DnsAnswer {
    val end = System.nanoTime() + seconds * 1_000_000_000
    while (System.nanoTime() < end) {
        val packet = receive(200) ?: continue
        if (packet.size < 40 || packet[0].toInt() != 0x45 || packet[9].toInt() != 17) continue
        if (packet.short(20) == 53 && packet.short(22) == port) return DnsAnswer(packet.copyOfRange(28, packet.size))
    }
    throw AssertionError("no DNS answer within $seconds seconds")
}

/**
 * A stored list by sections 15.3 and 15.4 of the library: lighthouses with the files of their certificates, all of version 2.
 */
fun storedList(vararg lighthouses: Pair<String, List<String>>): String {
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).run {
        writeByte(lighthouses.size)
        for ((address, files) in lighthouses) {
            val list = files.fold(ByteArray(0)) { all, file -> all + certificateEntry(Material.text(file)) }
            val raw = InetAddress.getByName(address).address
            writeByte(raw.size)
            write(raw)
            writeInt(list.size)
            write(list)
        }
    }
    return "boknames1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes.toByteArray())
}

private fun certificateEntry(pem: String): ByteArray {
    val lines = pem.trim().lines()
    check(lines.first() == "-----BEGIN NEBULA CERTIFICATE V2-----") { lines.first() }
    val raw = Base64.getDecoder().decode(lines.drop(1).dropLast(1).joinToString(""))
    return byteArrayOf(2, (raw.size shr 8).toByte(), raw.size.toByte()) + raw
}

/** Fixed names as a section of the configuration. */
const val FIXED_NAMES = "bok_names: {hosts: {printer: 192.0.2.10, camera.bok: [10.20.30.91, \"2001:db8::10\"]}}"
