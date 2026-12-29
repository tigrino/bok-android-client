package io.github.tigrino.bok.vpn

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import io.github.tigrino.bok.R
import io.github.tigrino.bok.data.Wish
import io.github.tigrino.bok.ui.MainActivity

/**
 * Restarts the VPN after a crash. Android does not do it, not even for always-on VPN: when the
 * process dies, the tunnel disappears first, and Android forgets the service while it tries to
 * disconnect from it.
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
        try {
            if (delay != null) {
                BokVpnService.connect(this, id, delay)
                return
            }
        } catch (e: IllegalStateException) {
            // Android does not allow the start from the background.
            wish.clear()
        }
        tellUser()
    }

    private fun tellUser() {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        getSystemService(NotificationManager::class.java).notify(
            NOTIFICATION,
            Notification.Builder(this, BokVpnService.CHANNEL)
                .setSmallIcon(R.drawable.ic_vpn)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getString(R.string.crashed))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
    }

    private companion object {
        const val NOTIFICATION = 2
    }
}
