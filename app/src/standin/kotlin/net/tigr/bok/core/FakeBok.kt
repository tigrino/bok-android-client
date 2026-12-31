package net.tigr.bok.core

import android.os.ParcelFileDescriptor
import android.os.Process
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import org.json.JSONObject

// MOCK-UP, only in the build type "standin". It stands in for the Bok library in the tests of
// test/device/run.py, which need crashes and delays at a chosen moment. It carries no traffic.
// Lines of the configuration that begin with # control it.
// TODO: delete it together with the build type when these tests can do without it.
fun createBok(): BokCore = FakeBok()

private class FakeBok : BokCore {
    private class Node(val tun: ParcelFileDescriptor, val socket: ParcelFileDescriptor?, val status: String) {
        /** The reason, empty for a normal stop. */
        val end = CompletableFuture<String>()
        val closed = CompletableFuture<Unit>()

        @Volatile
        var started = false
    }

    private var node: Node? = null
    private var lastReason: String? = null

    /** The configuration of the node that was the last to run. */
    private var lastConfig: String? = null

    private fun instruction(config: String, name: String): String? =
        config.lines().firstOrNull { it.startsWith("#$name ") }?.substringAfter(' ')

    private fun crash(config: String, call: String) {
        if (instruction(config, "crash")?.trim() == call) Process.killProcess(Process.myPid())
    }

    // Android has a function for this only from version 9 on.
    private val isolated = Process.myUid() % 100_000 >= 99_000

    override fun version() = """{"bok":"stand-in","nebula":"none","interface":${BokCore.INTERFACE},"enroll":${BokCore.ENROLL},"invite":${BokCore.INVITE},"names":${BokCore.NAMES}}"""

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
            else -> instruction(config, "recheck").takeUnless { isolated } ?: instruction(config, "check") ?: """{"networks":["10.20.30.3/24"],"unsafe_routes":[],"mtu":1300,
                "dns":null,"certificate":{"name":"stand-in","not_after":"2030-01-01T00:00:00Z"},
                "warnings":["This build contains no Bok library and carries no traffic."]}"""
        }
    }

    // MOCK-UP. The line "#names JSON" is the answer, for a node that runs as well as for stored settings. No lookup is answered.
    override fun names(config: String?, pki: String?, names: String?): String =
        (config ?: synchronized(this) { lastConfig })?.let { instruction(it, "names") } ?: refusal("no_names")

    override fun startNames(config: String, keys: String, pki: String?, names: String?, tunFd: Int, logFd: Int, namesFd: Int): String? {
        crash(config, "start")
        val socket = if (namesFd >= 0) ParcelFileDescriptor.adoptFd(namesFd) else null
        val new = Node(ParcelFileDescriptor.adoptFd(tunFd), socket, instruction(config, "status") ?: STATUS)
        synchronized(this) {
            if (node != null) {
                new.tun.close()
                new.socket?.close()
                return "a node is already running"
            }
            node = new
            lastConfig = config
        }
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
        new.started = true
        thread { finish(new, new.end.get().ifEmpty { null }) }
        instruction(config, "end-after")?.split(' ', limit = 2)?.let { (seconds, reason) ->
            thread {
                Thread.sleep(seconds.toLong() * 1000)
                new.end.complete(reason)
            }
        }
        return null
    }

    private fun finish(ended: Node, reason: String?) {
        ended.tun.close()
        ended.socket?.close()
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

    override fun rebind() = Unit

    override fun status(): String {
        val node = synchronized(this) { node } ?: return """{"state":"stopped"}"""
        return if (node.started) node.status else """{"state":"starting"}"""
    }

    private companion object {
        const val STATUS = """{"state":"running","peers":[
            {"name":"lighthouse","vpn_addrs":["10.20.30.1"],"remote":"203.0.113.10:23817","relays":[],"pending":false,"lighthouse":true},
            {"name":"laptop","vpn_addrs":["10.20.30.2"],"remote":null,"relays":["10.20.30.1"],"pending":false,"lighthouse":false}]}"""
    }
}
