package net.tigr.bok.vpn

import android.app.Service
import android.content.Intent
import android.os.IBinder

class ControlService : Service() {
    private val binder = object : IControl.Stub() {
        override fun status() = if (Node.starting) """{"state":"starting"}""" else Node.core.status()
        override fun currentId() = Node.currentId
        override fun running() = Node.running.copy(lists = Node.lists.get()).toJson()
        override fun fetchNames() = Node.core.rebind()
        override fun version() = Node.core.version()
    }

    override fun onBind(intent: Intent): IBinder = binder
}
