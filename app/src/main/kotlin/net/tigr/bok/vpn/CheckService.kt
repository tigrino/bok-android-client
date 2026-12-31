package net.tigr.bok.vpn

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import net.tigr.bok.core.createBok
import net.tigr.bok.core.enrollError
import net.tigr.bok.core.inviteError
import net.tigr.bok.core.namesError
import org.json.JSONObject

/** Runs in an isolated process, because nobody has accepted the configuration or the reply yet. */
class CheckService : Service() {
    private val core by lazy { createBok() }

    private val binder = object : ICheck.Stub() {
        override fun names(input: ParcelFileDescriptor): ParcelFileDescriptor {
            // Read before the return, so that the caller can write while it waits.
            val o = JSONObject(input.receive(MAX_NAMES))
            fun text(name: String) = if (o.isNull(name)) null else o.getString(name)
            return send(refused(core.namesError()) ?: core.names(text("config").orEmpty(), text("pki"), text("names")))
        }

        override fun check(config: String, keys: String, pki: String?): String =
            refused(core.namesError()) ?: core.check(config, keys, pki)

        override fun enrollRequest(name: String): String =
            refused(core.enrollError()) ?: core.enrollRequest(name)

        override fun enrollOpen(state: String, reply: String, knownCa: String?): String =
            refused(core.enrollError()) ?: core.enrollOpen(state, reply, knownCa)

        override fun inviteOpen(invitation: String, scanned: Boolean, password: String?, knownCa: String?): String =
            refused(core.inviteError()) ?: core.inviteOpen(invitation, scanned, password, knownCa)
    }

    private fun refused(error: String?): String? =
        error?.let { JSONObject().put("code", "internal").put("error", it).toString() }

    override fun onBind(intent: Intent): IBinder = binder

    /** Ends a call that takes too long, and removes the keys from the memory. */
    override fun onDestroy() = Process.killProcess(Process.myPid())
}
