package io.github.tigrino.bok.vpn

import android.app.Service
import android.content.Intent
import android.os.IBinder

class ControlService : Service() {
    private val binder = object : IControl.Stub() {
        override fun check(config: String, keys: String, pki: String?) = Node.core.check(config, keys, pki)
        override fun status() = Node.core.status()
        override fun lastError() = Node.lastError
        override fun currentId() = Node.currentId
        override fun version() = Node.core.version()
        override fun disconnect() = BokVpnService.disconnect()
    }

    override fun onBind(intent: Intent): IBinder = binder
}
