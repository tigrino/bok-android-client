package net.tigr.bok

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.File
import java.io.FileDescriptor
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import net.tigr.bok.core.CheckResult
import net.tigr.bok.core.Groups
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assert.fail

/** Section 14.1: a certificate without groups. Null would mean that they are not known. */
val NO_GROUPS = Groups(emptyList(), false)

/** The files of test/device/make-network on the device. A missing one is a failure. */
object Material {
    private const val DIRECTORY = "/data/local/tmp/bok-library-test"

    fun text(name: String): String {
        val file = File(DIRECTORY, name)
        if (!file.canRead()) {
            throw AssertionError("$file is missing or not readable. How to create it: see the top of LibraryTest.kt")
        }
        return file.readText()
    }

    val keys: String get() = text("keys")

    fun pki(ca: String? = "ca.crt", cert: String? = "phone.crt", key: String? = "phone.key"): String {
        val o = JSONObject()
        ca?.let { o.put("ca", text(it)) }
        cert?.let { o.put("cert", text(it)) }
        key?.let { o.put("key", text(it)) }
        return o.toString()
    }

    /** What the library reports of the groups in this file, section 14.1: at most 64 characters of each. */
    fun groups(file: String): Groups {
        val list = JSONObject(text("groups.json")).getJSONArray(file)
        val names = List(list.length()) { list.getString(it) }
        val shown = names.map { if (it.codePointCount(0, it.length) <= 64) it else it.substring(0, it.offsetByCodePoints(0, 64)) }
        return Groups(shown, shown != names)
    }

    /** The same texts as a section of the configuration. */
    fun pkiSection(): String = "pki:\n" +
        listOf("ca" to "ca.crt", "cert" to "phone.crt", "key" to "phone.key").joinToString("") { (name, file) ->
            "  $name: |\n" + text(file).trimEnd().lines().joinToString("") { "    $it\n" }
        }

    /** The certificates begin when they are made, so a slow clock of the device breaks everything. */
    fun requireClock() {
        val created = text("created").trim().toLong()
        assertTrue(
            "The clock of the device is behind that of the computer which made the files",
            System.currentTimeMillis() / 1000 > created + 2,
        )
    }
}

/** A configuration in YAML. The parameters are the contents of the sections in flow style. */
fun config(
    hosts: String = "\"10.20.30.1\": [\"203.0.113.10:23817\"]",
    lighthouses: String = "10.20.30.1",
    listen: String = "port: 0",
    tun: String = "mtu: 1300",
    inbound: String = "{port: any, proto: icmp, host: any}",
    logging: String = "level: info",
    bok: String = "",
    extra: String = "",
): String = listOf(
    "static_host_map: {$hosts}",
    "lighthouse: {hosts: [$lighthouses]}",
    "listen: {$listen}",
    "tun: {$tun}",
    "firewall:",
    "  outbound: [{port: any, proto: any, host: any}]",
    "  inbound: [$inbound]",
    "logging: {$logging}",
    "bok: {$bok}",
    extra,
).joinToString("\n", postfix = "\n")

/** Fills a text with comments of characters of four bytes up to exactly this size in UTF-8. */
fun padded(text: String, bytes: Int): String {
    val result = StringBuilder(if (text.endsWith("\n")) text else text + "\n")
    var missing = bytes - result.toString().toByteArray().size
    require(missing > 1000)
    while (missing > 1000) {
        result.append("# ").append("\uD842\uDFB7".repeat(100)).append('\n')
        missing -= 403
    }
    result.append('#').append("x".repeat(missing - 2)).append('\n')
    return result.toString().also { check(it.toByteArray().size == bytes) }
}

/** Arguments of a check, and the code it has to give, null if they are valid. */
class Input(val name: String, val config: String, val keys: String, val pki: String?, val code: String?)

/** Every code of section 12.3 of the library, and valid ones. */
fun inputs(): List<Input> {
    val good = config()
    val keys = Material.keys
    val pki = Material.pki()
    val inline = config(extra = Material.pkiSection())
    fun certificate(name: String, cert: String, code: String?) =
        Input(name, good, keys, Material.pki(cert = cert), code)
    return listOf(
        Input("the configuration of the phone", Material.text("phone.yml"), keys, pki, null),
        Input("certificates in the configuration", inline, keys, null, null),
        Input("a warning", config(listen = "port: 4242"), keys, pki, null),
        certificate("a name outside ASCII", "unicode.crt", null),
        Input("an empty configuration", "", keys, pki, "config"),
        Input("broken YAML", "bok: [", keys, pki, "config"),
        Input("no bok section", "listen: {port: 0}\n", keys, pki, "config"),
        Input("an unknown option", config(bok = "colour: 1"), keys, pki, "config"),
        Input("a quoted value", config(inbound = "{port: any, proto: \"$UNICODE\", host: any}"), keys, pki, "config"),
        Input("not a network key", good, "# comment\nwrong\n", pki, "keys"),
        Input("no network key", good, "", pki, "keys"),
        Input("the same network key twice", good, keys.trimEnd() + "\n" + keys, pki, "keys"),
        Input("no pki at all", good, keys, null, "ca"),
        Input("no CA", good, keys, Material.pki(ca = null), "ca"),
        Input("a file name as CA", good, keys, JSONObject(pki).put("ca", "/etc/bok/ca.crt").toString(), "ca"),
        Input("no certificate", good, keys, Material.pki(cert = null), "cert"),
        certificate("a certificate of another CA", "other.crt", "cert"),
        Input("no private key", good, keys, Material.pki(key = null), "key"),
        Input("the private key of another device", good, keys, Material.pki(key = "lighthouse.key"), "key"),
        certificate("an expired certificate", "expired.crt", "cert_expired"),
        certificate("a certificate for the future", "future.crt", "cert_not_yet_valid"),
        Input("pki is not JSON", good, keys, "hello", "internal"),
        Input("pki with an unknown field", good, keys, JSONObject(pki).put("other", "").toString(), "internal"),
    )
}

/** Two, three and four bytes per character in UTF-8. The last two are outside the basic plane. */
const val UNICODE = "\u00e4\u0436\u20ac\uD842\uDFB7\uD834\uDD1E"

/** Inputs with a zero byte. If the text ended there, most of them would be valid. */
fun zeroInputs(): List<Input> {
    val good = config()
    val keys = Material.keys
    val pki = Material.pki()
    return listOf(
        Input("at the end of the configuration", good + "\u0000", keys, pki, "config"),
        Input("inside the configuration", good + "\u0000sshd: {enabled: true}\n", keys, pki, "config"),
        Input("at the beginning of the configuration", "\u0000" + good, keys, pki, "config"),
        Input("at the end of the keys", good, keys + "\u0000", pki, "config"),
        Input("inside the keys", good, keys + "\u0000wrong\n", pki, "config"),
        Input("at the end of pki", good, keys, pki + "\u0000", "config"),
        Input("inside pki", good, keys, pki + "\u0000{", "config"),
    )
}

/** Finds parts of keys in texts. The library may show up to 7 characters of a key. */
class Secrets {
    private val parts: Set<String>

    init {
        val network = Material.keys.trim().removePrefix("bok1:").trimEnd('=')
        val node = Material.text("phone.key").lines().filterNot { it.startsWith("-") }.joinToString("").trimEnd('=')
        check(network.length == 43 && node.length == 43) { "The key files have an unexpected form" }
        parts = listOf(network, node).flatMap { it.windowed(LENGTH) }.flatMap { listOf(it, it.lowercase()) }.toSet()
    }

    /** The message does not repeat the text, because it contains a key. */
    fun requireNone(what: String, text: String) {
        // Some encoders of JSON write a slash with a backslash.
        val plain = text.replace("\\/", "/")
        assertTrue("$what contains a part of a key", parts.none { it in plain })
    }

    companion object {
        const val LENGTH = 12
    }
}

/** Arguments with a network key or the private key of the device in a wrong place. */
fun planted(): List<Input> {
    val keys = Material.keys
    val key = keys.trim()
    val bare = key.removePrefix("bok1:")
    val nodeKey = Material.text("phone.key")
    val quoted = JSONObject.quote(nodeKey).replace("\\/", "/")
    val pki = Material.pki()
    fun of(name: String, config: String) = Input(name, config, keys, pki, null)
    fun pki(field: String, value: String) =
        Input("pki.$field", config(logging = DEBUG), keys, JSONObject(pki).put(field, value).toString(), null)
    return listOf("network key" to "\"$key\"", "network key without prefix" to "\"$bare\"", "private key" to quoted)
        .flatMap { (what, value) ->
            listOf(
                of("$what as option of bok", config(logging = DEBUG, bok = "padding_max: $value")),
                of("$what as name of an option of bok", config(logging = DEBUG, bok = "$value: 1")),
                of("$what as key_file", config(logging = DEBUG, bok = "key_file: $value")),
                of("$what as public address", config(logging = DEBUG, bok = "public_addrs: [$value]")),
                of("$what as listen.host", config(logging = DEBUG, listen = "port: 0, host: $value")),
                of("$what as listen.port", config(logging = DEBUG, listen = "port: $value")),
                of("$what as lighthouse", config(logging = DEBUG, lighthouses = value)),
                of("$what as address of a host", config(logging = DEBUG, hosts = "\"10.20.30.1\": [$value]")),
                of("$what as host", config(logging = DEBUG, hosts = "$value: [\"203.0.113.10:23817\"]")),
                of("$what as protocol", config(logging = DEBUG, inbound = "{port: any, proto: $value, host: any}")),
                of("$what as port of a rule", config(logging = DEBUG, inbound = "{port: $value, proto: tcp, host: any}")),
                of("$what as rule", config(logging = DEBUG, inbound = value)),
                of("$what as route", config(logging = DEBUG, tun = "unsafe_routes: [{route: $value, via: 10.20.30.1}]")),
                of("$what as router", config(logging = DEBUG, tun = "unsafe_routes: [{route: 192.0.2.0/24, via: $value}]")),
                of("$what as mtu", config(logging = DEBUG, tun = "mtu: $value")),
                of("$what as log level", config(logging = "level: $value")),
                of("$what as section", config(logging = DEBUG, extra = "relay: $value")),
                of("$what as unknown section", config(logging = DEBUG, extra = "$value: 1")),
                of("$what twice as section", config(logging = DEBUG, extra = "$value: 1\n$value: 1")),
                of("$what as the whole configuration", value),
            )
        } + listOf(
        Input("damaged network key", config(logging = DEBUG), key + "x", pki, null),
        Input("network key twice", config(logging = DEBUG), "$key\n$key\n", pki, null),
        Input("private key as network key", config(logging = DEBUG), nodeKey, pki, null),
        Input("network key as pki", config(logging = DEBUG), keys, key, null),
        Input("private key as pki", config(logging = DEBUG), keys, nodeKey, null),
        Input("cut pki", config(logging = DEBUG), keys, pki.dropLast(5), null),
        pki("ca", nodeKey),
        pki("cert", nodeKey),
        pki("ca", key),
        pki("cert", key),
        pki("key", key),
        pki("key", nodeKey.replace("-----END", "-----end")),
        pki("other", nodeKey),
    )
}

private const val DEBUG = "level: debug"

/**
 * Stands for the tun device: a pair of sockets that keep the borders of packets. The library gets
 * one end. When it is closed, the kernel reports this at the other one, whatever happens to the
 * number of the descriptor meanwhile. On Android the node only reads and writes packets.
 */
class Tunnel : AutoCloseable {
    private val near = FileDescriptor()
    private val far: ParcelFileDescriptor

    init {
        val other = FileDescriptor()
        Os.socketpair(OsConstants.AF_UNIX, OsConstants.SOCK_SEQPACKET, 0, near, other)
        far = ParcelFileDescriptor.dup(other)
        Os.close(other)
    }

    /** From now on the end belongs to the caller. */
    fun give(): Int = far.detachFd()

    /** True if nobody has the other end open any more. Waits for this up to the given time. */
    fun isClosed(milliseconds: Int = 0): Boolean {
        val poll = StructPollfd().apply { fd = near }
        Os.poll(arrayOf(poll), milliseconds)
        return (poll.revents.toInt() and OsConstants.POLLHUP) != 0
    }

    fun send(packet: ByteArray) {
        Os.write(near, packet, 0, packet.size)
    }

    /** The node reads the end of the file, as from a device that has disappeared. */
    fun end() = Os.shutdown(near, OsConstants.SHUT_WR)

    override fun close() {
        Os.close(near)
        far.close()
    }
}

/** A file for the log, open as the app does it. */
class LogFile(directory: File) : AutoCloseable {
    private val file = File.createTempFile("library", ".txt", directory)
    private val descriptor = ParcelFileDescriptor.open(
        file, ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_APPEND,
    )
    val number: Int get() = descriptor.fd

    fun text(): String = file.readText()

    fun write(line: String) {
        val bytes = "$line\n".toByteArray()
        Os.write(descriptor.fileDescriptor, bytes, 0, bytes.size)
    }

    override fun close() {
        descriptor.close()
        file.delete()
    }
}

fun <T> background(action: () -> T): FutureTask<T> =
    FutureTask(Callable { action() }).also { Thread(it).apply { isDaemon = true }.start() }

fun <T> FutureTask<T>.within(seconds: Long, what: String): T = try {
    get(seconds, TimeUnit.SECONDS)
} catch (ignored: TimeoutException) {
    throw AssertionError("$what did not return within $seconds seconds")
} catch (e: ExecutionException) {
    throw e.cause ?: e
}

/** Calls the library with an upper limit, because a hanging call cannot be interrupted. */
fun <T> within(seconds: Long, what: String, action: () -> T): T = background(action).within(seconds, what)

fun waitUntil(seconds: Long, what: String, condition: () -> Boolean) {
    val end = System.nanoTime() + seconds * 1_000_000_000
    while (!condition()) {
        if (System.nanoTime() > end) fail("Not within $seconds seconds: $what")
        Thread.sleep(50)
    }
}

fun descriptors(): Int = File("/proc/self/fd").list()!!.size

fun threads(): Int = File("/proc/self/task").list()!!.size

fun requireValid(what: String, answer: String): CheckResult.Valid {
    val result = CheckResult.parse(answer)
    return result as? CheckResult.Valid ?: throw AssertionError("$what: not valid but $result")
}

fun requireInvalid(what: String, code: String?, answer: String): CheckResult.Invalid {
    val result = CheckResult.parse(answer) as? CheckResult.Invalid
        ?: throw AssertionError("$what: valid instead of the code $code")
    // Read from the text itself, because the parser turns an unknown code into "internal".
    val found = JSONObject(answer).optString("code")
    if (found != code) fail("$what: code $found instead of $code, ${result.error}")
    assertTrue("$what: an error without a text", result.error.isNotBlank())
    return result
}
