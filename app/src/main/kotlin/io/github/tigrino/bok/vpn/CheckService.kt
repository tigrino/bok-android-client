package io.github.tigrino.bok.vpn

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Process
import io.github.tigrino.bok.core.createBok
import io.github.tigrino.bok.core.interfaceError
import org.json.JSONObject

/** Runs in an isolated process, because nobody has accepted the configuration yet. */
class CheckService : Service() {
    private val core by lazy { createBok() }

    private val binder = object : ICheck.Stub() {
        override fun check(config: String, keys: String, pki: String?): String {
            val error = core.interfaceError() ?: return core.check(config, keys, pki)
            return JSONObject().put("code", "internal").put("error", error).toString()
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    /** Ends a check that takes too long, and removes the keys from the memory. */
    override fun onDestroy() = Process.killProcess(Process.myPid())
}
