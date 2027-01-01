package net.tigr.bok.core

import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject

// MOCK-UP, only in the build type "standin". It stands in for the Bok library in the tests of
// test/device/run.py, which need crashes and delays at a chosen moment. It carries no traffic.
// Lines of the configuration that begin with # control it. The same lines in the file files/bok-standin of the app control every
// configuration in :vpn, and are read again and again while a node runs. They come before those of the configuration.
// TODO: delete it together with the build type when these tests can do without it.
fun createBok(): BokCore = FakeBok()

private class FakeBok : BokCore {
    private class Node(val tun: ParcelFileDescriptor, val socket: ParcelFileDescriptor?, val status: String, val config: String) {
        /** What the node knows of the devices, see [names]. */
        @Volatile
        var devices = JSONArray()

        /** The reason, empty for a normal stop. */
        val end = CompletableFuture<String>()
        val closed = CompletableFuture<Unit>()

        @Volatile
        var started = false

        /** For [updateWait]. A text that is empty ends the waiting. */
        val events = LinkedBlockingQueue<String>()

        @Volatile
        var began = false

        /** From the last updateBegin. */
        @Volatile
        var ask = false

        @Volatile
        var seen: String? = null
    }

    private var node: Node? = null
    private var lastReason: String? = null

    /** The node that was the last to run. */
    private var lastNode: Node? = null

    private fun lines(config: String): List<String> {
        val more = try {
            if (isolated) emptyList() else control.readText().lines()
        } catch (ignored: IOException) {  // Usually it does not exist.
            emptyList()
        }
        return more + config.lines()
    }

    private fun instruction(config: String, name: String): String? =
        lines(config).firstOrNull { it.startsWith("#$name ") }?.substringAfter(' ')

    private fun crash(config: String, call: String) {
        if (instruction(config, "crash")?.trim() == call) Process.killProcess(Process.myPid())
    }

    // Android has a function for this only from version 9 on.
    private val isolated = Process.myUid() % 100_000 >= 99_000

    private val control = File("/data/data/net.tigr.bok/files/bok-standin")

    override fun version() = """{"bok":"stand-in","nebula":"none","interface":${BokCore.INTERFACE},"enroll":${BokCore.ENROLL},"invite":${BokCore.INVITE},"names":${BokCore.NAMES},"update":${BokCore.UPDATE}}"""

    // MOCK-UP. The code differs each time, because the app recognises a finished renewal by it.
    // The name "crash" ends the process, a name with a wrong length is refused.
    override fun enrollRequest(name: String): String {
        if (name == "crash") Process.killProcess(Process.myPid())
        if (name.length !in 1..64) return refusal("name")
        val code = List(16) { "0123456789ABCDEFGHJKMNPQRSTVWXYZ".random() }.chunked(4).joinToString("-") { it.joinToString("") }
        return """{"request":"bokreq1:standin","check":"$code","state":"bokstate1:standin"}"""
    }

    // MOCK-UP. Like enrollOpen, with the prefix bokinv1. The field "password" makes a password necessary,
    // and the field "refuse" is the code of an error after the password, or "crash". A test that compares the next
    // invitation with this one has to set the CA in "pki" as well as "signed_by".
    override fun inviteOpen(invitation: String, scanned: Boolean, password: String?, knownCa: String?): String {
        val word = invitation.trim().removePrefix("bokinv1:")
        if (word == invitation.trim()) return refusal("format")
        if (word in setOf("version", "password_needed", "password_wrong")) return refusal(word)
        val own = if (word.startsWith("eyJ")) JSONObject(String(Base64.getDecoder().decode(word))) else JSONObject()
        val wanted = own.optString("password")
        if (wanted.isEmpty() && !scanned) return refusal("not_encrypted")
        if (wanted.isNotEmpty() && password == null) return refusal("password_needed")
        if (wanted.isNotEmpty() && !sameCheck(password.orEmpty(), wanted)) return refusal("password_wrong")
        return enrollOpen("", "bokrep1:" + own.optString("refuse").ifEmpty { word }, knownCa)
    }

    // MOCK-UP. "bokrep1:CODE" is refused with this code, "bokrep1:crash" ends the process, every other
    // text with the prefix is opened. After the prefix, a JSON object in Base64 replaces fields of the
    // result. Its field "signed_by" is the only CA that may be known.
    override fun enrollOpen(state: String, reply: String, knownCa: String?): String {
        val content = reply.trim()
        val word = content.removePrefix("bokrep1:")
        if (word == content) return refusal("format")
        if (word == "crash") Process.killProcess(Process.myPid())
        if (word in setOf("format", "version", "other_device", "other_ca", "ca", "internal")) return refusal(word)
        val result = JSONObject("""{"network":"stand-in-net","ca_check":"7W2T-K3N7-R1QP-EB95","known":${knownCa != null},
            "created":"2026-12-30T00:00:00Z","config":"bok: {}\n","keys":"bok1:standin\n",
            "pki":{"ca":"stand-in ca","cert":"stand-in cert","key":"stand-in key"}}""")
        if (word.startsWith("eyJ")) {  // {" in Base64
            val own = JSONObject(String(Base64.getDecoder().decode(word)))
            for (name in own.keys()) result.put(name, own.get(name))
        }
        if (knownCa != null && result.optString("signed_by", knownCa) != knownCa) return refusal("other_ca")
        return result.toString()
    }

    private fun refusal(code: String) = """{"code":"$code","error":"refused by the stand-in"}"""

    override fun check(config: String, keys: String, pki: String?): String {
        crash(config, "check")
        instruction(config, "check-delay")?.let { Thread.sleep(it.trim().toLong() * 1000) }
        return when {
            "bok:" !in config -> """{"code":"config","error":"no bok section"}"""
            !keys.trimStart().startsWith("bok1:") -> """{"code":"keys","error":"no key"}"""
            // The time is in seconds since 1970.
            (instruction(config, "valid-from")?.trim()?.toLong() ?: 0) > System.currentTimeMillis() / 1000 ->
                refusal("cert_not_yet_valid")
            (instruction(config, "valid-until")?.trim()?.toLong() ?: Long.MAX_VALUE) <= System.currentTimeMillis() / 1000 ->
                refusal("cert_expired")
            else -> result(config)
        }
    }

    // The groups of this device and of the others are "groups" and "groups_cut" in "certificate" of "#check" and in the entries of
    // "#hosts". Without them, the stand-in is like a library before 1.2.0.
    // "#recheck" is the result for the service, and "#recheck-told" as well, but only while the test has set the property.
    private fun result(config: String): String =
        (if (isolated) null else instruction(config, "recheck-told")?.takeIf { told() } ?: instruction(config, "recheck"))
            ?: instruction(config, "check") ?: """{"networks":["10.20.30.3/24"],"unsafe_routes":[],"mtu":1300,
                "dns":null,"certificate":{"name":"stand-in","not_after":"2030-01-01T00:00:00Z"},
                "warnings":["This build contains no Bok library and carries no traffic."]}"""

    /** True after "setprop debug.bok.standin 1". Apps cannot read properties in another way. */
    private fun told(): Boolean = try {
        Runtime.getRuntime().exec(arrayOf("getprop", "debug.bok.standin")).inputStream.bufferedReader().readText().trim() == "1"
    } catch (e: Exception) {
        false
    }

    // MOCK-UP of the names. Zone, fixed names and fingerprint are those of the check. The text for the next start is "boknames1:" with
    // the devices as JSON in Base64. No name is looked up. A node gets its devices from this text and by these lines:
    //     #hosts JSON           the lighthouse sends this list
    //     #hosts-count N        the lighthouse sends h1.ZONE to hN.ZONE
    //     #hosts-grow NAME      one device more than in the text of the last start: NAME1.ZONE, NAME2.ZONE and so on
    //     #hosts-every SECONDS  with #hosts-grow: again and again
    //     #hosts-delay SECONDS  the list comes later. A list that comes later is announced through the socket
    //     #node TEXT            the answers contain this fingerprint instead of that of the check
    //     #query NAME           the node asks the app for this name, and ends with an error if there is no answer
    //     #query-rebind NAME    the node asks the app for this name a second after each rebind, and writes the length of the DNS message that
    //                           answers it to the log, "answer length=12 at=...". The empty answer has 0, and no answer -1
    //     #names JSON           replaces every answer of names()
    override fun names(config: String?, pki: String?, names: String?): String {
        if (config.isNullOrEmpty() && pki.isNullOrEmpty() && names.isNullOrEmpty()) {
            val node = synchronized(this) { node ?: lastNode } ?: return refusal("no_names")
            return answer(node.config, node.devices)
        }
        if (config == null || "bok:" !in config) return refusal("config")
        return answer(config, stored(names))
    }

    /** The answer for these devices. Null stands for a text that could not be used. */
    private fun answer(config: String, devices: JSONArray?): String {
        instruction(config, "names")?.let { return it }
        val check = JSONObject(result(config))
        val names = check.optJSONObject("names")
        val hosts = JSONArray()
        val fixed = names?.optJSONArray("hosts") ?: JSONArray()
        for (i in 0 until fixed.length()) {
            val host = JSONObject(fixed.getJSONObject(i).toString())
            for (name in listOf("certificate", "problem", "groups", "groups_cut")) host.put(name, JSONObject.NULL)
            hosts.put(host)
        }
        if (names != null && devices != null) for (i in 0 until devices.length()) hosts.put(devices.get(i))
        val text = when {
            names == null || devices == null -> JSONObject.NULL
            devices.length() == 0 -> PREFIX + "AA"
            else -> PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(devices.toString().toByteArray())
        }
        return JSONObject()
            .put("node", instruction(config, "node")?.trim() ?: check.getJSONObject("certificate").optString("fingerprint"))
            .put("zones", names?.getJSONArray("zones") ?: JSONArray().put("bok"))
            .put("hosts", hosts).put("lighthouses", JSONArray()).put("stored", text).toString()
    }

    /** The devices in a stored text, or null if it cannot be used. */
    private fun stored(text: String?): JSONArray? = when {
        text.isNullOrEmpty() || text == PREFIX + "AA" -> JSONArray()
        else -> try {
            JSONArray(String(Base64.getUrlDecoder().decode(text.removePrefix(PREFIX))))
        } catch (e: Exception) {
            null
        }
    }

    /** The next list for a node that has this one, or null if the lighthouse sends none. */
    private fun next(config: String, before: JSONArray): JSONArray? {
        val zone = JSONObject(result(config)).optJSONObject("names")?.getJSONArray("zones")?.getString(0) ?: return null
        fun device(name: String, number: Int) = JSONObject().put("names", JSONArray().put("$name$number.$zone")).put("certificate", "$name$number")
            .put("addrs", JSONArray().put("10.20.30.${100 + number % 100}")).put("problem", JSONObject.NULL)
        instruction(config, "hosts")?.let { return JSONArray(it) }
        instruction(config, "hosts-count")?.let { count -> return JSONArray((1..count.trim().toInt()).map { device("h", it) }) }
        return instruction(config, "hosts-grow")?.let { JSONArray(before.toString()).put(device(it.trim(), before.length() + 1)) }
    }

    private fun seconds(config: String, name: String) = instruction(config, name)?.trim()?.toLong()?.times(1000)

    /** Lets the list of the lighthouse arrive, now or later. */
    private fun fetch(node: Node) {
        val delay = seconds(node.config, "hosts-delay")
        val every = seconds(node.config, "hosts-every")
        if (delay == null) next(node.config, node.devices)?.let { node.devices = it }
        if (delay == null && every == null) return
        thread(isDaemon = true) {
            delay?.let {
                Thread.sleep(it)
                announce(node)
            }
            while (every != null && !node.end.isDone) {
                Thread.sleep(every)
                announce(node)
            }
        }
    }

    private fun announce(node: Node) {
        next(node.config, node.devices)?.let { node.devices = it } ?: return
        send(node, byteArrayOf(3, 0, 0, 0, 0))
    }

    private fun send(node: Node, message: ByteArray) = synchronized(node) {
        try {
            if (!node.end.isDone) node.socket?.let { Os.write(it.fileDescriptor, message, 0, message.size) }
        } catch (ignored: ErrnoException) {  // The app has closed its end.
        }
    }

    /** Asks for the type A of a name, with the number 1. Section 13.3: the answer comes after 10 seconds at the latest. */
    private fun query(node: Node, name: String, delay: Long = 0, answered: (length: Int) -> Unit) = thread(isDaemon = true) {
        Thread.sleep(delay)
        val query = ByteArrayOutputStream()
        query.write(byteArrayOf(1, 0, 0, 0, 1, 0x12, 0x34, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        for (label in name.split('.')) {
            query.write(label.length)
            query.write(label.toByteArray())
        }
        query.write(byteArrayOf(0, 0, 1, 0, 1))
        val length = try {
            send(node, query.toByteArray())
            val poll = StructPollfd().apply {
                fd = node.socket!!.fileDescriptor
                events = OsConstants.POLLIN.toShort()
            }
            val answer = ByteArray(9000)
            val read = if (Os.poll(arrayOf(poll), 12_000) == 1) Os.read(poll.fd, answer, 0, answer.size) else 0
            if (read >= 5 && answer[0].toInt() == 2 && answer[4].toInt() == 1) read - 5 else -1
        } catch (e: Exception) {
            -1
        }
        answered(length)
    }

    override fun startNames(config: String, keys: String, pki: String?, names: String?, tunFd: Int, logFd: Int, namesFd: Int): String? {
        // The time keeps Android from joining equal lines.
        Log.i(TAG, "startNames mark=${instruction(config, "mark")?.trim()} at=${SystemClock.elapsedRealtimeNanos()}")
        crash(config, "start")
        val socket = if (namesFd >= 0) ParcelFileDescriptor.adoptFd(namesFd) else null
        val new = Node(ParcelFileDescriptor.adoptFd(tunFd), socket, instruction(config, "status") ?: STATUS, config)
        synchronized(this) {
            if (node != null) {
                new.tun.close()
                new.socket?.close()
                return "a node is already running"
            }
            node = new
            lastNode = new
        }
        new.devices = stored(names) ?: JSONArray()
        val delay = instruction(config, "start-delay")?.trim()?.toLongOrNull() ?: 0
        val stopped = delay > 0 && try {
            new.end.get(delay, TimeUnit.SECONDS)
            true
        } catch (e: TimeoutException) {
            false
        } catch (e: InterruptedException) {
            true
        }
        val error = if (stopped) "stopped during the start" else instruction(config, "start-error")
        if (error != null) {
            finish(new, null)
            return error
        }
        fetch(new)
        new.started = true
        instruction(config, "query")?.let { name ->
            query(new, name.trim()) { if (it < 0) new.end.complete("no answer to a lookup") }
        }
        thread { finish(new, new.end.get().ifEmpty { null }) }
        instruction(config, "end-after")?.split(' ', limit = 2)?.let { (seconds, reason) ->
            thread {
                Thread.sleep(seconds.toLong() * 1000)
                new.end.complete(reason)
            }
        }
        seconds(config, "die-after")?.let {
            thread(isDaemon = true) {
                Thread.sleep(it)
                if (!new.end.isDone) Process.killProcess(Process.myPid())
            }
        }
        return null
    }

    private fun finish(ended: Node, reason: String?) {
        ended.events.put("")
        ended.tun.close()
        synchronized(ended) { ended.socket?.close() }
        synchronized(this) {
            node = null
            lastReason = reason
        }
        ended.closed.complete(Unit)
    }

    override fun await(): String? {
        synchronized(this) { node }?.closed?.get()
        return synchronized(this) { lastReason }
    }

    override fun stop() {
        val running = synchronized(this) { node } ?: return
        running.end.complete("")
        running.closed.get()
    }

    override fun rebind() {
        Log.i(TAG, "rebind at=${SystemClock.elapsedRealtimeNanos()}")
        val running = synchronized(this) { node }?.takeIf { it.started } ?: return
        instruction(running.config, "query-rebind")?.let { name ->
            query(running, name.trim(), 1000) { Log.i(TAG, "answer length=$it at=${SystemClock.elapsedRealtimeNanos()}") }
        }
    }

    // MOCK-UP of the updates. These lines control a node after the first updateBegin:
    //     #mark TEXT              a name for this version, in the log of each start
    //     #reached SECONDS        a lighthouse answers after this time. Without the line, none ever does
    //     #update SECONDS JSON    the event "update" with these fields follows this time after the first updateBegin, but never before
    //                             "reached". Nothing comes while its "created" is not later than "seen", or while ask is false. Each
    //                             line has an effect once in a run. May be repeated
    //     #event SECONDS TEXT     the same with any text and without the conditions, for texts that cannot be read
    //     #die-after SECONDS      the process dies this time after the start of the node
    // Each start and each call is written to the log of Android with the tag BokStandin, without the content of the settings.
    override fun updateBegin(used: String?, seen: String?, ask: Boolean, problem: String?, problemWith: String?): String? {
        Log.i(TAG, "updateBegin used=$used seen=$seen ask=$ask problem=$problem with=$problemWith at=${SystemClock.elapsedRealtimeNanos()}")
        val node = synchronized(this) { node }?.takeIf { it.started } ?: return "no node with names is running"
        node.ask = ask
        node.seen = seen
        if (node.began) return null
        node.began = true
        thread(isDaemon = true) { sendEvents(node) }
        return null
    }

    private fun sendEvents(node: Node) {
        val begin = SystemClock.elapsedRealtime()
        fun passed(seconds: String) = SystemClock.elapsedRealtime() - begin >= seconds.trim().toLong() * 1000
        val sent = mutableSetOf<String>()
        var reached = false
        while (!node.end.isDone) {
            if (!reached) {
                reached = instruction(node.config, "reached")?.let { passed(it) } ?: false
                if (reached) node.events.put("""{"event":"reached"}""")
            } else {
                for (line in lines(node.config).filter { it.startsWith("#update ") || it.startsWith("#event ") }) {
                    val (kind, seconds, content) = line.split(' ', limit = 3)
                    if (line in sent || !passed(seconds)) continue
                    if (kind == "#event") {
                        node.events.put(content)
                    } else {
                        val event = JSONObject(content).put("event", "update")
                        val seen = node.seen
                        if (!node.ask || seen != null && Instant.parse(event.getString("created")) <= Instant.parse(seen)) continue
                        node.events.put(event.toString())
                    }
                    sent += line
                }
            }
            Thread.sleep(200)
        }
    }

    override fun updateWait(): String? {
        val node = synchronized(this) { node } ?: return null
        val event = node.events.take()
        // Every further call returns as well.
        if (event.isEmpty()) node.events.put("")
        return event.ifEmpty { null }
    }

    override fun status(): String {
        val node = synchronized(this) { node } ?: return """{"state":"stopped"}"""
        return if (node.started) node.status else """{"state":"starting"}"""
    }

    private companion object {
        const val TAG = "BokStandin"
        const val PREFIX = "boknames1:"

        const val STATUS = """{"state":"running","peers":[
            {"name":"lighthouse","vpn_addrs":["10.20.30.1"],"remote":"203.0.113.10:23817","relays":[],"pending":false,"lighthouse":true},
            {"name":"laptop","vpn_addrs":["10.20.30.2"],"remote":null,"relays":["10.20.30.1"],"pending":false,"lighthouse":false}]}"""
    }
}
