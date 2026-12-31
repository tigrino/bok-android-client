package net.tigr.bok.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import androidx.annotation.StringRes
import net.tigr.bok.R
import net.tigr.bok.ui.MainActivity

class Notifications(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    init {
        manager.createNotificationChannel(
            NotificationChannel(CONNECTION, context.getString(R.string.channel_connection), NotificationManager.IMPORTANCE_LOW)
        )
        manager.createNotificationChannel(
            NotificationChannel(PROBLEMS, context.getString(R.string.channel_problems), NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    fun connection(text: String): Notification {
        val disconnect = PendingIntent.getService(
            context, 1, BokVpnService.disconnectIntent(context), PendingIntent.FLAG_IMMUTABLE,
        )
        return builder(CONNECTION, text, R.string.lock_screen_active)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, R.drawable.ic_vpn), context.getString(R.string.disconnect), disconnect,
                ).build()
            )
            .build()
    }

    /** The VPN has ended although the user did not want it. */
    fun ended(reason: String) {
        val text = context.getString(R.string.ended, reason)
        manager.notify(
            ENDED,
            builder(PROBLEMS, text, R.string.lock_screen_ended).setStyle(Notification.BigTextStyle().bigText(text)).setAutoCancel(true).build(),
        )
    }

    fun clearEnded() = manager.cancel(ENDED)

    /** An update of a network needs a decision. The name of the network is not mentioned. Without [aloud], it only appears in the list. */
    fun question(aloud: Boolean) = manager.notify(
        QUESTION,
        plain(if (aloud) PROBLEMS else CONNECTION).setContentText(context.getString(R.string.question)).setContentIntent(openQuestion(context)).setAutoCancel(true).build(),
    )

    fun noQuestion() = manager.cancel(QUESTION)

    // The lock screen gets a version without the name of the network and the reason.
    private fun builder(channel: String, text: String, @StringRes public: Int) = plain(channel)
        .setContentText(text)
        .setContentIntent(openApp(context))
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .setPublicVersion(plain(channel).setContentText(context.getString(public)).build())

    private fun plain(channel: String) = Notification.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_vpn)
        .setContentTitle(context.getString(R.string.app_name))

    companion object {
        const val FOREGROUND = 1
        private const val ENDED = 2
        private const val QUESTION = 3
        private const val CONNECTION = "connection"
        private const val PROBLEMS = "problems"

        private fun openQuestion(context: Context): PendingIntent = PendingIntent.getActivity(
            context, 0, Intent().setClassName(context, MainActivity.QUESTION), PendingIntent.FLAG_IMMUTABLE,
        )

        fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
