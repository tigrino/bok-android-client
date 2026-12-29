package io.github.tigrino.bok.vpn

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import io.github.tigrino.bok.R
import io.github.tigrino.bok.data.Wish

/**
 * Restarts the VPN after a crash. Android does not do it reliably, not even for always-on VPN:
 * when the process dies, the tunnel disappears first, and Android can lose track of the service
 * while it disconnects from it.
 *
 * The VPN service binds this one, which runs in the process of the screens. When the VPN
 * process has gone, for whatever reason, Android destroys this service.
 */
class GuardService : Service() {
    override fun onBind(intent: Intent): IBinder = Binder()

    override fun onDestroy() {
        super.onDestroy()
        val wish = Wish(this)
        val id = wish.id ?: return
        val delay = wish.nextAttempt(System.currentTimeMillis())
        if (delay != null && BokVpnService.restart(this, id, delay)) return
        wish.clear()
        Notifications(this).ended(getString(R.string.crashed))
    }
}
