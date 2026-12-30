package io.github.tigrino.bok.core

import android.os.ParcelFileDescriptor
import android.os.Process
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

// MOCK-UP, only in the build type "standin". It stands in for the Bok library in the tests of
// test/device/run.py, which need crashes and delays at a chosen moment. It carries no traffic.
// Lines of the configuration that begin with # control it.
// TODO: delete it together with the build type when these tests can do without it.
fun createBok(): BokCore = FakeBok()

private class FakeBok : BokCore {
    private class Node(val tun: ParcelFileDescriptor, val status: String) {
        /** The reason, empty for a normal stop. */
        val end = CompletableFuture<String>()
        val closed = CompletableFuture<Unit>()

        @Volatile
        var started = false
    }

    private var node: Node? = null
    private var lastReason: String? = null

    private fun instruction(config: String, name: String): String? =
        config.lines().firstOrNull { it.startsWith("#$name ") }?.substringAfter(' ')

    private fun crash(config: String, call: String) {
        if (instruction(config, "crash")?.trim() == call) Process.killProcess(Process.myPid())
    }

    // Android has a function for this only from version 9 on.
    private val isolated = Process.myUid() % 100_000 >= 99_000

    override fun version() = """{"bok":"stand-in","nebula":"none","interface":${BokCore.INTERFACE}}"""

    override fun check(config: String, keys: String, pki: String?): String {
        crash(config, "check")
        instruction(config, "check-delay")?.let { Thread.sleep(it.trim().toLong() * 1000) }
        return when {
            "bok:" !in config -> """{"code":"config","error":"no bok section"}"""
            !keys.trimStart().startsWith("bok1:") -> """{"code":"keys","error":"no key"}"""
            else -> instruction(config, "recheck").takeUnless { isolated } ?: instruction(config, "check") ?: """{"networks":["10.20.30.3/24"],"unsafe_routes":[],"mtu":1300,
                "dns":null,"certificate":{"name":"stand-in","not_after":"2030-01-01T00:00:00Z"},
                "warnings":["This build contains no Bok library and carries no traffic."]}"""
        }
    }

    override fun start(config: String, keys: String, pki: String?, tunFd: Int, logFd: Int): String? {
        crash(config, "start")
        val new = Node(ParcelFileDescriptor.adoptFd(tunFd), instruction(config, "status") ?: STATUS)
        synchronized(this) {
            if (node != null) {
                new.tun.close()
                return "a node is already running"
            }
            node = new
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
