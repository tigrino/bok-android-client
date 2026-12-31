package net.tigr.bok.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import net.tigr.bok.R
import net.tigr.bok.data.LastError
import net.tigr.bok.data.Problem
import net.tigr.bok.data.Wish

/** An update of the app ends all its processes, and Android restarts only always-on VPN. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val wish = Wish(context)
        val id = wish.id ?: return
        if (BokVpnService.restart(context, wish, id, 0, updated = true)) return
        wish.clear()
        val text = context.getString(R.string.error_not_restarted)
        LastError(context).write(Problem(id, text))
        Notifications(context).ended(text)
    }
}
