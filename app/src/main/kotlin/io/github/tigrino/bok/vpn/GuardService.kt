package io.github.tigrino.bok.vpn

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import io.github.tigrino.bok.R
import io.github.tigrino.bok.data.LastError
import io.github.tigrino.bok.data.Problem
import io.github.tigrino.bok.data.Wish
import java.io.IOException

/**
 * Restarts the VPN after a crash. Android does not do it reliably, not even for always-on VPN:
 * when the process dies, the tunnel disappears first, and Android can lose track of the service
 * while it disconnects from it.
 *
 * The VPN service binds this one, which runs in the process of the screens. When the VPN
 * process has gone, for whatever reason, Android destroys this service.
 */
class GuardService : Service() {
    private var owner: String? = null

    override fun onBind(intent: Intent): IBinder {
        owner = intent.getStringExtra(EXTRA_OWNER)
        return Binder()
    }

    override fun onDestroy() {
        super.onDestroy()
        val wish = Wish(this)
        val id = wish.id ?: return
        // Another instance of the VPN service has started meanwhile, with a guard of its own.
        if (wish.owner != owner) return
        // The user has given another command since, which Android delivers now.
        if (wish.command < BokVpnService.lastCommand) return
        val delay = try {
            wish.nextAttempt(System.currentTimeMillis())
        } catch (e: IOException) {
            null
        }
        if (delay != null && BokVpnService.restart(this, wish, id, delay)) return
        wish.clear()
        val text = getString(if (delay == null) R.string.crashed_repeatedly else R.string.crashed)
        LastError(this).write(Problem(id, text))
        Notifications(this).ended(text)
    }

    companion object {
        private const val EXTRA_OWNER = "owner"

        fun intent(context: Context, owner: String): Intent =
            Intent(context, GuardService::class.java).putExtra(EXTRA_OWNER, owner)
    }
}
