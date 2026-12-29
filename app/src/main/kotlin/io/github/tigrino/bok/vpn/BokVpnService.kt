package io.github.tigrino.bok.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Network
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import io.github.tigrino.bok.R
import io.github.tigrino.bok.core.CheckResult
import io.github.tigrino.bok.core.mayBypassUnusedFamily
import io.github.tigrino.bok.core.network
import io.github.tigrino.bok.data.NetworkStore
import io.github.tigrino.bok.data.Wish
import io.github.tigrino.bok.ui.MainActivity
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Runs one node. Android starts it for always-on VPN, the screens start it with the id of a
 * network.
 */
class BokVpnService : VpnService() {
    /** Everything that starts a node or tells it something, one after the other. */
    private val worker = Executors.newSingleThreadExecutor()

    /**
     * Increases with every wish to connect or disconnect. Work that belongs to an older number
     * has been overtaken and must not change anything any more.
     */
    private val generation = AtomicInteger()
    private val log by lazy { LogFile(this) }
    private val wish by lazy { Wish(this) }
    private var watching = false
    private var guarded = false

    private val guard = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) = Unit
        override fun onServiceDisconnected(name: ComponentName) = Unit
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT) {
            stopNode()
            return START_NOT_STICKY
        }
        try {
            showNotification(getString(R.string.connecting))
        } catch (e: SecurityException) {
            // Android allows this only to an app that the user has confirmed as VPN.
            Node.lastError = getString(R.string.error_not_confirmed)
            stopSelf()
            return START_NOT_STICKY
        }
        // Without an id, Android itself starts the VPN. It does so more than once after booting.
        val requested = intent?.getStringExtra(EXTRA_ID)
        if (requested == null && Node.currentId != null) return START_STICKY
        val id = requested ?: wish.id ?: NetworkStore(this).activeId
        if (id == null) {
            Node.lastError = getString(R.string.error_no_network_selected)
            end()
            return START_NOT_STICKY
        }
        wish.set(id)
        Node.currentId = id
        if (!guarded) {
            guarded = bindService(Intent(this, GuardService::class.java), guard, Context.BIND_AUTO_CREATE)
        }
        val delay = intent?.getLongExtra(EXTRA_DELAY, 0) ?: 0
        val number = generation.incrementAndGet()
        worker.execute {
            Thread.sleep(delay)
            if (number == generation.get()) connect(id, number)
        }
        return START_STICKY
    }

    private fun connect(id: String, number: Int) {
        val error = try {
            tryConnect(id, number)
        } catch (e: Exception) {
            // Only the type: the text of an exception could quote a configuration.
            "${getString(R.string.error_internal)} (${e.javaClass.simpleName})"
        }
        if (error != null) finish(number, error)
    }

    /** Returns an error, or null if the node runs or has been overtaken. */
    private fun tryConnect(id: String, number: Int): String? {
        Node.core.stop()
        val network = NetworkStore(this).load(id) ?: return getString(R.string.error_unreadable)
        if (number != generation.get()) return null
        Node.lastError = null

        val checked = when (val r = CheckResult.parse(Node.core.check(network.config, network.keys, network.pki))) {
            is CheckResult.Invalid -> return r.error
            is CheckResult.Valid -> r
        }
        val tun = openTun(network.name, checked, network.excludedApps)
            ?: return getString(R.string.error_not_confirmed)
        val error = log.open().use { out ->
            ParcelFileDescriptor.dup(out.fd).use { logFd ->
                // From here on the library owns the descriptor, also if it fails.
                Node.core.start(network.config, network.keys, network.pki, tun.detachFd(), logFd.fd)
            }
        }
        if (error != null) return error
        if (number != generation.get()) {
            Node.core.stop()
            return null
        }
        log.add("connected")
        watchNetwork()
        showNotification(network.name)
        thread(name = "await") {
            val reason = Node.core.await()
            finish(number, reason)
        }
        return null
    }

    private fun openTun(name: String, checked: CheckResult.Valid, excludedApps: Set<String>): ParcelFileDescriptor? {
        val builder = Builder()
            .setSession(name)
            .setMtu(checked.mtu)
            .setConfigureIntent(openAppIntent())
        checked.networks.forEach { builder.addAddress(it.address, it.length) }
        (checked.networks + checked.routes).map { it.network() }.distinct()
            .forEach { builder.addRoute(it.address, it.length) }
        if (mayBypassUnusedFamily(checked.routes)) {
            builder.allowFamily(OsConstants.AF_INET).allowFamily(OsConstants.AF_INET6)
        }
        checked.dns?.let { dns ->
            dns.servers.forEach(builder::addDnsServer)
            dns.searchDomains.forEach(builder::addSearchDomain)
        }
        // The packets of the node itself must never enter the tunnel.
        builder.addDisallowedApplication(packageName)
        for (app in excludedApps) {
            try {
                builder.addDisallowedApplication(app)
            } catch (e: PackageManager.NameNotFoundException) {
                // It was uninstalled.
            }
        }
        // Without this, Android treats the VPN as metered.
        if (Build.VERSION.SDK_INT >= 29) builder.setMetered(false)
        return builder.establish()
    }

    /** Ends the service, unless a newer wish has taken over. */
    private fun finish(number: Int, reason: String?) {
        if (!generation.compareAndSet(number, number + 1)) return
        wish.clear()
        Node.lastError = reason
        log.add(if (reason == null) "disconnected" else "stopped: $reason")
        end()
    }

    private fun stopNode() {
        wish.clear()
        generation.incrementAndGet()
        // Not on the worker, which may be busy with the start that is to be ended.
        thread(name = "stop") {
            Node.core.stop()
            Node.lastError = null
            log.add("disconnected")
            end()
        }
    }

    private fun end() {
        Node.currentId = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onRevoke() = stopNode()

    override fun onDestroy() {
        instance = null
        generation.incrementAndGet()
        if (guarded) unbindService(guard)
        if (watching) connectivity().unregisterNetworkCallback(networkCallback)
        thread(name = "destroy") { Node.core.stop() }
        worker.shutdown()
        super.onDestroy()
    }

    // This app is excluded from its own VPN, so its default network is the one below the VPN.
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        private var last: Network? = null

        override fun onAvailable(network: Network) {
            val changed = last != null && last != network
            last = network
            if (changed) thread(name = "rebind") { Node.core.rebind() }
        }
    }

    private fun watchNetwork() {
        if (watching) return
        connectivity().registerDefaultNetworkCallback(networkCallback)
        watching = true
    }

    private fun connectivity() = getSystemService(ConnectivityManager::class.java)

    private fun showNotification(text: String) {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel_connection), NotificationManager.IMPORTANCE_LOW)
        )
        val disconnect = PendingIntent.getService(
            this, 1, Intent(this, BokVpnService::class.java).setAction(ACTION_DISCONNECT), PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_vpn)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(openAppIntent())
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_vpn), getString(R.string.disconnect), disconnect,
                ).build()
            )
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        } else {
            startForeground(NOTIFICATION, notification)
        }
    }

    private fun openAppIntent() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
    )

    companion object {
        private const val ACTION_DISCONNECT = "io.github.tigrino.bok.DISCONNECT"
        private const val EXTRA_ID = "id"
        private const val EXTRA_DELAY = "delay"
        const val CHANNEL = "connection"
        private const val NOTIFICATION = 1

        @Volatile
        private var instance: BokVpnService? = null

        /** Only works inside the process of the service. */
        fun disconnect() {
            instance?.stopNode()
        }

        /** Waits [delay] milliseconds before it connects. */
        fun connect(context: Context, id: String, delay: Long = 0) {
            context.startForegroundService(
                Intent(context, BokVpnService::class.java).putExtra(EXTRA_ID, id).putExtra(EXTRA_DELAY, delay)
            )
        }
    }
}
