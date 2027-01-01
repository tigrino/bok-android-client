package net.tigr.bok.vpn

import android.app.Service
import android.content.Intent
import android.os.IBinder

class ControlService : Service() {
    private val binder = object : IControl.Stub() {
        override fun status() = if (Node.starting) """{"state":"starting"}""" else Node.core.status()
        override fun currentId() = Node.currentId
        override fun running() = 
            Node.running.copy(
                lists = Node.lists.get(), settings = Node.settings.get(), question = Node.questions.get(), lockdown = Node.lockdown(),
            ).toJson()

        override fun fetchNames() = Node.core.rebind()
        override fun updatesChanged(id: String) {
            Node.updates?.choiceChanged(id)
        }

        override fun question() = Node.question?.toJson()
        override fun answer(id: String, created: String, present: String?, use: Boolean) {
            Node.updates?.answer(id, created, present, use)
        }

        override fun version() = Node.core.version()
    }

    override fun onBind(intent: Intent): IBinder = binder
}
