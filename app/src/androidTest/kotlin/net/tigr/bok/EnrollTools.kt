package net.tigr.bok

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import java.math.BigInteger
import java.math.BigInteger.ONE
import java.math.BigInteger.ZERO
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import net.tigr.bok.core.ReplyResult
import net.tigr.bok.core.RequestResult
import net.tigr.bok.vpn.ICheck
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.rules.ExternalResource

/*
 * The other side of an enrolment, written from section 13 of bok/doc/DESIGN.md: it reads requests and
 * creates replies, also wrong ones. Slow and not constant in time, for tests only.
 */

/** The published test vectors of section 13.10. All keys are counting patterns and protect nothing. */
object Vectors {
    val nodeKey = pattern(0x00)
    val encryptionKey = pattern(0x20)
    val caSeed = pattern(0x40)
    val ephemeralKey = pattern(0x60)
    val networkKey = pattern(0x80)
    const val CREATED = 1_798_588_800L
    const val CONFIG = "bok: {}\n"
    const val REQUEST_CODE = "WFQG-WM6W-TZKC-FPQQ"
    const val CA_CODE = "7W2T-K3N7-R1QP-EB95"
    const val REQUEST = "bokreq1:j0DFrbaPJWJK5bIU6nZ6bslNgp09e14a0bpvPiE4KF81gHLWNliA0a7qMprfkSE4OFHtIaKOO3XpZdDS" +
        "zRZiVAVwaG9uZQ"
    const val STATE = "bokstate1:AAABAgMEBQYHCAkKCwwNDg8QERITFBUWFxgZGhscHR4fICEiIyQlJicoKSorLC0uLzAxMjM0NTY3OD" +
        "k6Ozw9Pj8FcGhvbmU"
    const val REPLY = "bokrep1:Ow5Wf28pvtxnXdV07XeJMQs9LnaB83kLRmx3OxUh_s82V3lYNx6lLzWJkZPzh5TvBOuUk8BAUZTPeSUz" +
        "dqVf7pjG9suVC-fwWCNx_r52S_unDtzbmbVoHfaTklXcnZW6IIjqQFtT4HOyuV-HkAXiwKQoSVfqp3JYpknv9H3N" +
        "dvGVH8A0u2pIuGW6MC086oeh8wO635O32iQSUzfXz2Y44F7MCAuF7cg_O-rRdjIYpmclpCoP0dyqLMJ73H3UAgE1" +
        "C1JyOrINpccj_KZA6cbEkBhJVdw9hnx0CKd72iG3G9wpHAp4Jckw-RPekF1PuUIepiB3ku5QzSrkVr9wNdqcp3Eo" +
        "rCtJCzM4cpFbnMXp6eK66T7hHFBpJ9P1Z-pCZ_7h9JXD7eHT09PAmIhP_a1DJ9vZ8dGazLkrc3gz78ArdxLE9HwG" +
        "_6YY81ogJP6ZzPuqKZtzJVDBCwoZvmqBt1ZzzETwMMAjCOJBAmAk4fJHc0wRskJ6j-3GbB_f2Qd2m7YGy3GYr5sJ" +
        "b45BGVy2fjvmZg7zFhuTFwTeT3MXl8-mgBdVv-9xE3bzu90ZCENSBf5uMFzbFKs5PbNZNfSU2l9zjTYeAxyJ9luD" +
        "6QdrrZalbaWS2898VvxLIDJ_jKyySFSXULVBlKQOwuqwByU7xpxMq6UxPMPzaUTQt-5AOlmTS2eZoQ"

    private fun pattern(first: Int) = ByteArray(32) { (first + it).toByte() }
}

fun randomKey(): ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }

// --- X25519, RFC 7748, and Ed25519, RFC 8032

private val P = ONE.shiftLeft(255) - BigInteger.valueOf(19)
private val ORDER = ONE.shiftLeft(252) + BigInteger("27742317777372353535851937790883648493")
private val D = (BigInteger.valueOf(-121665) * BigInteger.valueOf(121666).modInverse(P)).mod(P)
private val A24 = BigInteger.valueOf(121665)

private fun little(bytes: ByteArray) = BigInteger(1, bytes.reversedArray())

/** The lowest 32 bytes. */
private fun BigInteger.toLittle(): ByteArray {
    val big = toByteArray()
    return ByteArray(32) { if (it < big.size) big[big.size - 1 - it] else 0.toByte() }
}

private fun clamp(bytes: ByteArray): BigInteger {
    val copy = bytes.copyOf(32)
    copy[0] = (copy[0].toInt() and 248).toByte()
    copy[31] = ((copy[31].toInt() and 127) or 64).toByte()
    return little(copy)
}

fun x25519(key: ByteArray, point: ByteArray = ByteArray(32).also { it[0] = 9 }): ByteArray {
    val scalar = clamp(key)
    val x1 = little(point).clearBit(255)
    var x2 = ONE
    var z2 = ZERO
    var x3 = x1
    var z3 = ONE
    fun swap() {
        x2 = x3.also { x3 = x2 }
        z2 = z3.also { z3 = z2 }
    }
    for (bit in 254 downTo 0) {
        if (scalar.testBit(bit)) swap()
        val a = x2 + z2
        val b = x2 - z2
        val da = (x3 - z3) * a
        val cb = (x3 + z3) * b
        val aa = (a * a).mod(P)
        val bb = (b * b).mod(P)
        val e = aa - bb
        x3 = ((da + cb) * (da + cb)).mod(P)
        z3 = (x1 * ((da - cb) * (da - cb)).mod(P)).mod(P)
        x2 = (aa * bb).mod(P)
        z2 = (e * (aa + A24 * e)).mod(P)
        if (scalar.testBit(bit)) swap()
    }
    return (x2 * z2.modPow(P - BigInteger.valueOf(2), P)).mod(P).toLittle()
}

private class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger) {
    operator fun plus(other: Point): Point {
        val a = (y - x) * (other.y - other.x)
        val b = (y + x) * (other.y + other.x)
        val c = (t * other.t).mod(P) * D.shiftLeft(1)
        val d = (z * other.z).shiftLeft(1)
        val e = (b - a).mod(P)
        val f = (d - c).mod(P)
        val g = (d + c).mod(P)
        val h = (b + a).mod(P)
        return Point((e * f).mod(P), (g * h).mod(P), (f * g).mod(P), (e * h).mod(P))
    }

    fun encoded(): ByteArray {
        val inverse = z.modInverse(P)
        val even = !(x * inverse).mod(P).testBit(0)
        return (y * inverse).mod(P).let { if (even) it else it.setBit(255) }.toLittle()
    }
}

private val BASE: Point = run {
    val x = BigInteger("15112221349535400772501151409588531511454012693041857206046113283949847762202")
    val y = (BigInteger.valueOf(4) * BigInteger.valueOf(5).modInverse(P)).mod(P)
    Point(x, y, ONE, (x * y).mod(P))
}

private fun multiple(scalar: BigInteger): Point {
    var result = Point(ZERO, ONE, ONE, ZERO)
    for (bit in scalar.bitLength() - 1 downTo 0) {
        result += result
        if (scalar.testBit(bit)) result += BASE
    }
    return result
}

private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

private fun sha512(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-512").digest(bytes)

fun ed25519Public(seed: ByteArray): ByteArray = multiple(clamp(sha512(seed))).encoded()

/** With a context it is Ed25519ctx. */
fun ed25519Sign(seed: ByteArray, message: ByteArray, context: String? = null): ByteArray {
    val hash = sha512(seed)
    val secret = clamp(hash)
    val public = multiple(secret).encoded()
    val domain = if (context == null) {
        ByteArray(0)
    } else {
        "SigEd25519 no Ed25519 collisions".toByteArray() + byteArrayOf(0, context.length.toByte()) + context.toByteArray()
    }
    val nonce = little(sha512(domain + hash.copyOfRange(32, 64) + message)).mod(ORDER)
    val point = multiple(nonce).encoded()
    val challenge = little(sha512(domain + point + public + message)).mod(ORDER)
    return point + (nonce + challenge * secret).mod(ORDER).toLittle()
}

// --- ChaCha20-Poly1305, RFC 8439. Android has it only since version 9

private fun chachaBlock(key: ByteArray, counter: Int, nonce: ByteArray): ByteArray {
    val input = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
    input.put("expand 32-byte k".toByteArray()).put(key).putInt(counter).put(nonce)
    val s = IntArray(16) { input.getInt(4 * it) }
    fun quarter(a: Int, b: Int, c: Int, d: Int) {
        s[a] += s[b]
        s[d] = (s[d] xor s[a]).rotateLeft(16)
        s[c] += s[d]
        s[b] = (s[b] xor s[c]).rotateLeft(12)
        s[a] += s[b]
        s[d] = (s[d] xor s[a]).rotateLeft(8)
        s[c] += s[d]
        s[b] = (s[b] xor s[c]).rotateLeft(7)
    }
    repeat(10) {
        for (i in 0..3) quarter(i, 4 + i, 8 + i, 12 + i)
        for (i in 0..3) quarter(i, 4 + (i + 1) % 4, 8 + (i + 2) % 4, 12 + (i + 3) % 4)
    }
    val output = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
    for (i in 0..15) output.putInt(s[i] + input.getInt(4 * i))
    return output.array()
}

fun chachaPolySeal(key: ByteArray, nonce: ByteArray, plain: ByteArray, additional: ByteArray = ByteArray(0)): ByteArray {
    val cipher = plain.copyOf()
    for (start in plain.indices step 64) {
        val stream = chachaBlock(key, 1 + start / 64, nonce)
        for (i in start until minOf(start + 64, plain.size)) {
            cipher[i] = (cipher[i].toInt() xor stream[i - start].toInt()).toByte()
        }
    }
    fun filled(part: ByteArray) = part + ByteArray((16 - part.size % 16) % 16)
    val lengths = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        .putLong(additional.size.toLong()).putLong(cipher.size.toLong()).array()
    val authenticated = filled(additional) + filled(cipher) + lengths
    val once = chachaBlock(key, 0, nonce)
    val r = little(once.copyOf(16)).and(BigInteger("0ffffffc0ffffffc0ffffffc0fffffff", 16))
    val prime = ONE.shiftLeft(130) - BigInteger.valueOf(5)
    var sum = ZERO
    for (start in authenticated.indices step 16) {
        val block = little(authenticated.copyOfRange(start, start + 16)).setBit(128)
        sum = ((sum + block) * r).mod(prime)
    }
    return cipher + (sum + little(once.copyOfRange(16, 32))).toLittle().copyOf(16)
}

// --- HPKE, RFC 9180, base mode with the suite of section 13.5

/** HMAC-SHA256 fills a short key with zeros, and Java refuses an empty one. */
private fun hmac(key: ByteArray): Mac =
    Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(if (key.isEmpty()) ByteArray(32) else key, "HmacSHA256")) }

private fun extract(suite: ByteArray, salt: ByteArray, label: String, input: ByteArray): ByteArray =
    hmac(salt).doFinal("HPKE-v1".toByteArray() + suite + label.toByteArray() + input)

/** At most 32 bytes, so one round is enough. */
private fun expand(suite: ByteArray, key: ByteArray, label: String, info: ByteArray, length: Int): ByteArray =
    hmac(key).doFinal(
        byteArrayOf(0, length.toByte()) + "HPKE-v1".toByteArray() + suite + label.toByteArray() + info + byteArrayOf(1),
    ).copyOf(length)

private fun hpkeSeal(receiver: ByteArray, info: ByteArray, plain: ByteArray, ephemeral: ByteArray): ByteArray {
    val none = ByteArray(0)
    val kem = "KEM".toByteArray() + byteArrayOf(0, 0x20)
    val suite = "HPKE".toByteArray() + byteArrayOf(0, 0x20, 0, 1, 0, 3)
    val public = x25519(ephemeral)
    val exchange = extract(kem, none, "eae_prk", x25519(ephemeral, receiver))
    val shared = expand(kem, exchange, "shared_secret", public + receiver, 32)
    val context = byteArrayOf(0) + extract(suite, none, "psk_id_hash", none) + extract(suite, none, "info_hash", info)
    val secret = extract(suite, shared, "secret", none)
    val key = expand(suite, secret, "key", context, 32)
    return public + chachaPolySeal(key, expand(suite, secret, "base_nonce", context, 12), plain)
}

// --- texts and codes, sections 13.2 and 13.4

fun toText(word: String, raw: ByteArray): String = "$word:" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw)

fun fromText(word: String, text: String): ByteArray {
    assertTrue("a text that begins with $word", text.startsWith("$word:"))
    return Base64.getUrlDecoder().decode(text.substringAfter(':'))
}

private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

private val pbkdf2Lock = Any()

/**
 * PBKDF2-HMAC-SHA256 with 65536 iterations, 32 bytes. Android's own function takes only text. For other values, each step
 * leaves native memory behind that is freed late. In several threads at once that was more than 1 GB, and Android ended the
 * process of the tests. So only one thread calculates at a time.
 */
fun pbkdf2(value: ByteArray, salt: ByteArray): ByteArray {
    if (value.isNotEmpty() && value.all { it in 1..126 }) {
        val text = String(value, Charsets.US_ASCII).toCharArray()
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(text, salt, 65536, 256)).encoded
    }
    return synchronized(pbkdf2Lock) { pbkdf2InSteps(value, salt) }
}

private fun pbkdf2InSteps(value: ByteArray, salt: ByteArray): ByteArray {
    val mac = hmac(value)
    var block = mac.doFinal(salt + byteArrayOf(0, 0, 0, 1))
    val sum = block.copyOf()
    repeat(65535) {
        block = mac.doFinal(block)
        for (i in sum.indices) sum[i] = (sum[i].toInt() xor block[i].toInt()).toByte()
    }
    return sum
}

private fun enrollCode(value: ByteArray, salt: String): String {
    val number = BigInteger(1, pbkdf2(value, salt.toByteArray()).copyOf(10))
    return (75 downTo 0 step 5).map { ALPHABET[number.shiftRight(it).toInt() and 31] }
        .joinToString("").chunked(4).joinToString("-")
}

// --- certificates of version 2

private fun der(tag: Int, content: ByteArray): ByteArray {
    val size = content.size
    val length = when {
        size < 0x80 -> byteArrayOf(size.toByte())
        size < 0x100 -> byteArrayOf(0x81.toByte(), size.toByte())
        else -> byteArrayOf(0x82.toByte(), (size shr 8).toByte(), size.toByte())
    }
    return byteArrayOf(tag.toByte()) + length + content
}

private fun time(tag: Int, seconds: Long) = der(tag, BigInteger.valueOf(seconds).toByteArray())

fun toPem(label: String, raw: ByteArray): String =
    "-----BEGIN $label-----\n" + Base64.getEncoder().encodeToString(raw).chunked(64).joinToString("") { "$it\n" } +
        "-----END $label-----\n"

/** The content of the only block in a text. */
fun fromPem(label: String, text: String): ByteArray {
    val lines = text.trim().lines()
    assertEquals("-----BEGIN $label-----", lines.first())
    assertEquals("-----END $label-----", lines.last())
    return Base64.getDecoder().decode(lines.drop(1).dropLast(1).joinToString(""))
}

const val CERTIFICATE = "NEBULA CERTIFICATE V2"
const val PRIVATE_KEY = "NEBULA X25519 PRIVATE KEY"

class Certificate(details: ByteArray, publicKey: ByteArray, signer: ByteArray) {
    private val body = der(0xA0, details)
    private val signed = body + byteArrayOf(0) + publicKey
    private val signature = ed25519Sign(signer, signed)
    val raw = der(0x30, body + der(0x82, publicKey) + der(0x83, signature))
    val fingerprint = sha256(signed + signature)
    val pem: String get() = toPem(CERTIFICATE, raw)
}

// --- the parties

/** A device whose private keys are known. */
class Device(
    val name: String = "phone",
    val nodeKey: ByteArray = randomKey(),
    val encryptionKey: ByteArray = randomKey(),
) {
    private val end = byteArrayOf(name.toByteArray().size.toByte()) + name.toByteArray()
    val state = toText("bokstate1", byteArrayOf(0) + nodeKey + encryptionKey + end)
    val request = toText("bokreq1", x25519(nodeKey) + x25519(encryptionKey) + end)

    companion object {
        val ofTheVectors = Device("phone", Vectors.nodeKey, Vectors.encryptionKey)

        fun fromState(state: String): Device {
            val raw = fromText("bokstate1", state)
            assertEquals("made without an existing node key", 0, raw[0].toInt())
            assertEquals("length of the state", 66 + (raw[65].toInt() and 255), raw.size)
            return Device(String(raw, 66, raw.size - 66), raw.copyOfRange(1, 33), raw.copyOfRange(33, 65))
        }
    }
}

/** What the administrator sees. */
class Received(text: String) {
    private val raw = fromText("bokreq1", text)
    val nodeKey = raw.copyOfRange(0, 32)
    val encryptionKey = raw.copyOfRange(32, 64)
    val name = String(raw, 65, raw.size - 65)
    val hash = sha256("bok enroll request 1".toByteArray() + raw)
    val code: String get() = enrollCode(hash, "bok enroll request check 1")

    init {
        assertEquals("length of the request", 65 + (raw[64].toInt() and 255), raw.size)
    }
}

const val NETWORK = "example-net"

class Administrator(
    private val seed: ByteArray = randomKey(),
    private val start: Long = 1_767_225_600,
    private val end: Long = 2_082_758_400,
    network: String = NETWORK,
) {
    val ca = Certificate(
        der(0x80, network.toByteArray()) + der(0x84, byteArrayOf(-1)) + time(0x85, start) + time(0x86, end),
        ed25519Public(seed), seed,
    )
    val code: String by lazy { enrollCode(ca.fingerprint, "bok enroll ca check 1") }

    /** For 10.20.30.7/24 and the group phones. */
    fun certificate(name: String, nodeKey: ByteArray, start: Long = this.start, end: Long = this.end - 1) = Certificate(
        der(0x80, name.toByteArray()) + der(0xA1, der(4, byteArrayOf(10, 20, 30, 7, 24))) +
            der(0xA3, der(0x0C, "phones".toByteArray())) + time(0x85, start) + time(0x86, end) +
            der(0x87, ca.fingerprint),
        nodeKey, seed,
    )

    fun sign(content: ByteArray, context: String? = "bok enroll reply 1"): ByteArray =
        content + ed25519Sign(seed, content, context)

    fun reply(
        request: Received,
        config: String = Vectors.CONFIG,
        keys: List<ByteArray> = listOf(Vectors.networkKey),
        created: Long = Vectors.CREATED,
        cas: List<Certificate> = listOf(ca),
        certificate: Certificate = certificate(request.name, request.nodeKey),
    ): String = seal(request, sign(content(request.hash, cas, certificate, keys, config.toByteArray(), created)))

    companion object {
        val ofTheVectors by lazy { Administrator(Vectors.caSeed) }
    }
}

/** The plaintext of a reply up to the signature. */
fun content(
    hash: ByteArray,
    cas: List<Certificate>,
    certificate: Certificate,
    keys: List<ByteArray>,
    config: ByteArray,
    created: Long = Vectors.CREATED,
): ByteArray {
    fun written(c: Certificate) = byteArrayOf(2, (c.raw.size shr 8).toByte(), c.raw.size.toByte()) + c.raw
    var result = hash + ByteBuffer.allocate(4).putInt(created.toInt()).array() + cas.size.toByte()
    cas.forEach { result += written(it) }
    result += written(certificate) + keys.size.toByte()
    keys.forEach { result += it }
    return result + config
}

/** Encrypts a plaintext, whatever it is, as everybody can do who has the request. */
fun seal(request: Received, plain: ByteArray, ephemeral: ByteArray = randomKey()): String {
    val info = "bok enroll reply 1".toByteArray() + request.hash
    return toText("bokrep1", request.hash.copyOf(8) + hpkeSeal(request.encryptionKey, info, plain, ephemeral))
}

/** A network key as a line of a key file. */
fun keyLine(key: ByteArray): String = "bok1:" + Base64.getEncoder().encodeToString(key) + "\n"

// --- names, section 13.6

val VALID_NAMES = listOf(
    "a", "phone", "phone 7", "a/b\\c", "../../etc", "\"quoted\"", "$(id)", "%s%n", "-name",
    "B\u00fcro", "\u0422\u0435\u043b\u0435\u0444\u043e\u043d", "\u96fb\u8a71", "\u0627\u0644", "e\u0301", UNICODE,
    "a".repeat(64), "\u0436".repeat(64), "\u96fb".repeat(64), "\uD842\uDFB7".repeat(63),
)

val REFUSED_NAMES = listOf(
    "", " ", " phone", "phone ", "a".repeat(65), "\u0436".repeat(65), "a".repeat(100_000),
    // 64 characters, but 256 bytes instead of at most 253
    "\uD842\uDFB7".repeat(64),
    // Control characters and line breaks
    "a\nb", "a\tb", "a\rb", "a\u001bb", "a\u007fb", "a\u0085b", "a\u2028b", "phone\n",
    // Spaces other than the usual one
    "a\u00a0b", "a\u2003b", "a\u3000b",
    // Invisible ones: soft hyphen, zero width, direction, byte order mark, fillers, variation, tag
    "a\u00adb", "a\u200bb", "a\u200db", "a\u202eb", "a\u2066b", "a\ufeffb", "a\u115fb", "a\u3164b", "a\u2800b",
    "a\ufe0fb", "a\u034fb", "a\uDB40\uDC41b",
    // Combining mark at the beginning, private and unassigned characters
    "\u0301a", "a\ue000b", "a\u0378b",
)

// --- replies with the result that they have to give

/** Arguments of enrollOpen, and the code of the error, null if the reply can be opened. */
class Opening(val name: String, val state: String, val reply: String, val knownCa: String?, val code: String?)

/** Every code of section 13.9. */
fun openings(): List<Opening> {
    val device = Device.ofTheVectors
    val request = Received(Vectors.REQUEST)
    val ca = Administrator.ofTheVectors
    val other = Administrator()
    val good = Vectors.REPLY
    val known = ca.ca.pem
    val body = good.indexOf(':') + 1
    val certificate = ca.certificate("phone", request.nodeKey)
    val keys = listOf(Vectors.networkKey)
    val config = Vectors.CONFIG.toByteArray()
    val plain = content(request.hash, listOf(ca.ca), certificate, keys, config)
    fun changed(at: Int) = good.replaceRange(at, at + 1, if (good[at] == 'A') "B" else "A")
    fun of(name: String, code: String?, reply: String = good, knownCa: String? = null, state: String = device.state) =
        Opening(name, state, reply, knownCa, code)
    // A signed content that is wrong in one point.
    fun wrong(
        name: String,
        cas: List<Certificate> = listOf(ca.ca),
        phone: Certificate = certificate,
        networkKeys: List<ByteArray> = keys,
        text: ByteArray = config,
    ) = of(name, "format", seal(request, ca.sign(content(request.hash, cas, phone, networkKeys, text))))

    val stranger = other.reply(request)
    return listOf(
        of("the vector", null),
        of("an empty known CA", null, knownCa = ""),
        of("the known CA", null, knownCa = known),
        of("the known CA behind another one", null, knownCa = other.ca.pem + known),
        of("a reply of another administrator to a new device", null, stranger),
        of("line breaks", null, good.chunked(70).joinToString("\n", "\n", "\n")),
        of("line breaks and spaces", null, good.chunked(3).joinToString("\r\n\t \u00a0", " ", "\r\n\r\n")),
        of("white space in the prefix", null, "bok rep\n1 :" + good.substring(body)),
        of("64 KiB", null, good + " ".repeat(65536 - good.length)),

        of("nothing", "format", ""),
        of("white space only", "format", " \n"),
        of("another text", "format", "hello"),
        of("the request", "format", Vectors.REQUEST),
        of("the state", "format", device.state),
        of("only the prefix", "format", "bokrep1:"),
        of("a short reply", "format", "bokrep1:AAAA"),
        of("no number", "format", good.replaceFirst("bokrep1", "bokrep")),
        of("ten digits", "format", good.replaceFirst("bokrep1", "bokrep1234567890")),
        of("capital letters", "format", good.replaceFirst("bokrep1", "BOKREP1")),
        of("one character missing", "format", good.dropLast(1)),
        of("the last line missing", "format", good.dropLast(70)),
        of("half of the reply", "format", good.take(good.length / 2)),
        of("the beginning missing", "format", good.drop(1)),
        of("a hole", "format", good.removeRange(200, 204)),
        of("padding", "format", "$good="),
        of("the usual alphabet of base64", "format", good.replace('-', '+').replace('_', '/')),
        of("a text behind it", "format", "$good\nregards"),
        of("a text before it", "format", "Hello, $good"),
        of("the reply twice", "format", "$good\n$good"),
        of("changed encapsulated key", "format", changed(body + 20)),
        of("changed content", "format", changed(body + 300)),
        of("changed tag", "format", changed(good.length - 5)),
        of("a character outside ASCII", "format", good.replaceRange(300, 301, "\u0410")),
        of("more than 64 KiB", "format", good + " ".repeat(65537 - good.length)),
        of("more than 64 KiB in UTF-8", "format", good + "\u00a0".repeat(32768)),
        wrong("no CA", cas = emptyList()),
        wrong("five CAs", cas = listOf(ca.ca) + List(4) { Administrator().ca }),
        wrong("the same CA twice", cas = listOf(ca.ca, ca.ca)),
        wrong("without the CA of the certificate", cas = listOf(other.ca)),
        wrong("a certificate for another device", phone = ca.certificate("phone", x25519(randomKey()))),
        wrong("the CA as certificate of the device", phone = ca.ca),
        wrong("no network key", networkKeys = emptyList()),
        wrong("the same network key twice", networkKeys = keys + keys),
        wrong("a zero byte in the configuration", text = "bok: {}\n\u0000".toByteArray()),
        wrong("a configuration that is not UTF-8", text = byteArrayOf(-1, -2)),
        of("an empty content", "format", seal(request, ByteArray(0))),
        of("a cut content", "format", seal(request, plain.copyOf(100))),

        of("version 2", "version", good.replaceFirst("bokrep1", "bokrep2")),
        of("version 0", "version", good.replaceFirst("bokrep1", "bokrep0")),
        of("version 01", "version", good.replaceFirst("bokrep1", "bokrep01")),
        of("version 999999999", "version", good.replaceFirst("bokrep1", "bokrep999999999")),

        of("another request", "other_device", state = Device("phone").state),
        of("another name with the same keys", "other_device",
            state = Device("tablet", device.nodeKey, device.encryptionKey).state),
        of("changed beginning", "other_device", changed(body)),
        of("another request in the content", "other_device",
            seal(request, ca.sign(content(ByteArray(32), listOf(ca.ca), certificate, keys, config)))),

        // Another CA with the same name and times
        of("another CA than the known one", "other_ca", stranger, known),
        of("a known CA that is not that of the reply", "other_ca", knownCa = other.ca.pem),
        of("another CA, and the known one beside it", "other_ca",
            other.reply(request, cas = listOf(ca.ca, other.ca)), known),
        of("no signature", "other_ca", seal(request, plain + ByteArray(64))),
        of("the signature of another CA", "other_ca", seal(request, other.sign(plain))),
        of("the signature of another CA, known CA", "other_ca", seal(request, other.sign(plain)), known),
        of("a signature without context", "other_ca", seal(request, ca.sign(plain, null))),

        of("a text as known CA", "ca", knownCa = "hello"),
        of("a cut known CA", "ca", knownCa = known.take(80)),

        of("no state", "internal", state = ""),
        of("a text as state", "internal", state = "hello"),
        of("the request as state", "internal", state = Vectors.REQUEST),
        of("a cut state", "internal", state = device.state.dropLast(3)),
        of("a state of version 2", "internal", state = device.state.replaceFirst("bokstate1", "bokstate2")),
    )
}

/** Section 9.1. If the text ended at the zero byte, most of them could be opened. */
fun zeroOpenings(): List<Opening> {
    val state = Device.ofTheVectors.state
    val good = Vectors.REPLY
    val known = Administrator.ofTheVectors.ca.pem
    return listOf(
        Opening("zero byte at the end of the reply", state, good + "\u0000", null, "format"),
        Opening("zero byte and text behind the reply", state, good + "\u0000regards", null, "format"),
        Opening("zero byte before the reply", state, "\u0000" + good, null, "format"),
        Opening("zero byte in the reply", state, good.replaceRange(200, 200, "\u0000"), null, "format"),
        Opening("zero byte at the end of the state", state + "\u0000", good, null, "internal"),
        Opening("zero byte before the state", "\u0000" + state, good, null, "internal"),
        Opening("zero byte behind the known CA", state, good, known + "\u0000", "internal"),
        // An empty text would mean that no CA is known.
        Opening("zero byte before the known CA", state, good, "\u0000" + known, "internal"),
        Opening("zero byte as known CA", state, good, "\u0000", "internal"),
    )
}

// --- results

fun requireCreated(what: String, answer: String): RequestResult.Created {
    val result = RequestResult.parse(answer)
    return result as? RequestResult.Created ?: throw AssertionError("$what: not created but $result")
}

fun requireOpened(what: String, answer: String): ReplyResult.Opened {
    val result = ReplyResult.parse(answer)
    return result as? ReplyResult.Opened ?: throw AssertionError("$what: not opened but $result")
}

/** The code is also read from the text itself, because the parsers turn an unknown one into "internal". */
fun requireRefused(what: String, code: String, answer: String) {
    val json = JSONObject(answer)
    assertEquals("$what: fields", setOf("code", "error"), json.keys().asSequence().toSet())
    assertEquals("$what: ${json.optString("error")}", code, json.optString("code"))
    assertTrue("$what: an error without a text", json.getString("error").isNotBlank())
}

fun requireNotCreated(what: String, answer: String) {
    requireRefused(what, "name", answer)
    val result = RequestResult.parse(answer)
    assertTrue("$what: $result", result is RequestResult.Failed && result.code == "name")
}

fun requireNotOpened(what: String, code: String, answer: String) {
    requireRefused(what, code, answer)
    val result = ReplyResult.parse(answer)
    assertTrue("$what: $result", result is ReplyResult.Failed && result.code == code)
}

/** The certificates of the vectors are valid from 2026 to 2035. */
fun requireClockForVectors() {
    val now = System.currentTimeMillis() / 1000
    assertTrue("The clock of the device is wrong", now in 1_767_225_600L until 2_082_758_399L)
}

/** The isolated process of the app that checks foreign input. */
class IsolatedCheck(private val context: Context) : ExternalResource(), ServiceConnection {
    private val connected = CountDownLatch(1)

    @Volatile
    private var binder: IBinder? = null

    @Volatile
    private var lost = false

    val service: ICheck get() = ICheck.Stub.asInterface(binder!!)

    fun requireAlive() = assertTrue("the process has ended", !lost && binder!!.pingBinder())

    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        binder = service
        connected.countDown()
    }

    override fun onServiceDisconnected(name: ComponentName) {
        lost = true
    }

    override fun before() {
        val intent = Intent().setClassName(context, "net.tigr.bok.vpn.CheckService")
        assertTrue("the service cannot be bound", context.bindService(intent, this, Context.BIND_AUTO_CREATE))
        if (!connected.await(20, TimeUnit.SECONDS)) {
            context.unbindService(this)
            throw AssertionError("no connection to the service")
        }
    }

    override fun after() = context.unbindService(this)
}
