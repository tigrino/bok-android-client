package io.github.tigrino.bok.vpn

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.annotation.StringRes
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
        if (delay == null) {
            giveUp(applicationContext, id, R.string.crashed_repeatedly)
        } else {
            restart(applicationContext, id, delay, ATTEMPTS)
        }
    }

    companion object {
        private const val EXTRA_OWNER = "owner"

        // All checks must be over before Android freezes the process, which it may do after 10 s.
        private const val ATTEMPTS = 3
        private const val CHECK_AFTER_MS = 3_000L

        /**
         * Android can accept a start and lose it, if the process has died while the tunnel was being
         * created. The new service writes the wish again under its own name, so an unchanged wish
         * shows that it has not started, or only very slowly. Then the repetition does no harm.
         */
        private fun restart(context: Context, id: String, delay: Long, attempts: Int) {
            val wish = Wish(context)
            val owner = wish.owner
            if (attempts == 0 || !BokVpnService.restart(context, wish, id, delay)) {
                giveUp(context, id, R.string.crashed)
                return
            }
            Handler(Looper.getMainLooper()).postDelayed({
                val lost = wish.id == id && wish.owner == owner && wish.command >= BokVpnService.lastCommand
                when {
                    !lost -> Unit
                    // The question whether this app may be the VPN would disconnect the other one.
                    vpnExists(context) -> giveUp(context, id, R.string.error_taken_over)
                    else -> restart(context, id, delay, attempts - 1)
                }
            }, CHECK_AFTER_MS)
        }

        /** The own VPN has gone with its process, so it is that of another app. */
        private fun vpnExists(context: Context): Boolean {
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            @Suppress("DEPRECATION") // The alternative reports networks later, not now.
            return connectivity.allNetworks.any {
                connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        }

        private fun giveUp(context: Context, id: String, @StringRes reason: Int) {
            Wish(context).clear()
            val text = context.getString(reason)
            LastError(context).write(Problem(id, text))
            Notifications(context).ended(text)
        }

        fun intent(context: Context, owner: String): Intent =
            Intent(context, GuardService::class.java).putExtra(EXTRA_OWNER, owner)
    }
}
