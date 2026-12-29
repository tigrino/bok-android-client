package io.github.tigrino.bok.core

import android.os.ParcelFileDescriptor
import java.util.concurrent.CountDownLatch

// MOCK-UP. Stands in for the Bok library, which does not exist yet. It carries no traffic and
// only looks at a few words of the configuration.
// TODO: replace it by the JNI layer and delete this file when the library is included.
fun createBok(): BokCore = FakeBok()

private class FakeBok : BokCore {
    private var tun: ParcelFileDescriptor? = null
    private var stopped = CountDownLatch(0)

    override fun version() = """{"bok":"stand-in","nebula":"none","interface":${BokCore.INTERFACE}}"""

    override fun check(config: String, keys: String, pki: String?): String = when {
        "bok:" !in config -> """{"code":"config","error":"no bok section"}"""
        !keys.trimStart().startsWith("bok1:") -> """{"code":"keys","error":"no key"}"""
        else -> """{"networks":["10.20.30.3/24"],"unsafe_routes":[],"mtu":1300,"dns":null,
            "certificate":{"name":"stand-in","not_after":"2030-01-01T00:00:00Z"},
            "warnings":["This build contains no Bok library and carries no traffic."]}"""
    }

    @Synchronized
    override fun start(config: String, keys: String, pki: String?, tunFd: Int, logFd: Int): String? {
        val fd = ParcelFileDescriptor.adoptFd(tunFd)
        if (tun != null) {
            fd.close()
            return "a node is already running"
        }
        tun = fd
        stopped = CountDownLatch(1)
        return null
    }

    override fun await(): String? {
        synchronized(this) { stopped }.await()
        return null
    }

    @Synchronized
    override fun stop() {
        tun?.close()
        tun = null
        stopped.countDown()
    }

    override fun rebind() = Unit

    @Synchronized
    override fun status() = if (tun == null) """{"state":"stopped"}""" else
        """{"state":"running","peers":[
            {"name":"lighthouse","vpn_addrs":["10.20.30.1"],"remote":"203.0.113.10:23817","relays":[],"pending":false,"lighthouse":true},
            {"name":"laptop","vpn_addrs":["10.20.30.2"],"remote":null,"relays":["10.20.30.1"],"pending":false,"lighthouse":false}]}"""
}
