package io.github.tigrino.bok.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.tigrino.bok.R
import io.github.tigrino.bok.data.Wish

/** An update of the app ends all its processes, and Android restarts only always-on VPN. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val wish = Wish(context)
        val id = wish.id ?: return
        if (BokVpnService.restart(context, id, 0)) return
        wish.clear()
        Notifications(context).ended(context.getString(R.string.error_not_restarted))
    }
}
