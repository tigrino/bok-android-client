package io.github.tigrino.bok.vpn

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import io.github.tigrino.bok.R
import io.github.tigrino.bok.core.CheckResult
import io.github.tigrino.bok.core.interfaceError
import io.github.tigrino.bok.core.isFullTunnel
import io.github.tigrino.bok.core.tunRoutes
import io.github.tigrino.bok.data.Loaded
import io.github.tigrino.bok.data.NetworkStore
import io.github.tigrino.bok.data.Wish
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Runs one node. Android starts it for always-on VPN, the screens start it with the id of a
 * network.
 *
 * [lock] protects the fields below it. The library is never called while it is held, because its
 * functions can block. Starts run on [starter], one after the other, and stops on [stopper], so
 * that a stop can end a start in progress. A start first waits for the stops that were ordered
 * before it.
 */
class BokVpnService : VpnService() {
    private class Run(val id: String, val name: String)

    private val starter = Executors.newSingleThreadScheduledExecutor()
    private val stopper = Executors.newSingleThreadExecutor()
    private val log by lazy { LogFile(this) }
    private val wish by lazy { Wish(this) }
    private val notifications by lazy { Notifications(this) }

    private val lock = Any()

    /** Increases with every wish to connect or disconnect. Work for an older one is void. */
    private var generation = 0

    /** The node that is meant to run. It is null before an intended end. */
    private var current: Run? = null
    private var starting = false
    private var lastStartId = 0

    private var guarded = false
    private val guard = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) = Unit
        override fun onServiceDisconnected(name: ComponentName) = Unit
    }

    // This app is excluded from its own VPN, so its default network is the one below the VPN.
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            thread(name = "rebind") { Node.core.rebind() }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networkCallback)
        starter.scheduleWithFixedDelay(log::limit, 0, 1, TimeUnit.MINUTES)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = synchronized(lock) {
        lastStartId = startId
        if (intent?.action == ACTION_DISCONNECT) {
            disconnectNode()
            return START_NOT_STICKY
        }
        val requested = intent?.getStringExtra(EXTRA_ID)
        val delay = intent?.getLongExtra(EXTRA_DELAY, 0) ?: 0
        // Without an id, Android itself starts the VPN. It does so more than once after booting.
        val again = requested == null && (starting || current != null)
        val text = if (delay > 0) R.string.reconnecting else R.string.connecting
        try {
            showNotification(if (again) current?.name ?: getString(text) else getString(text))
        } catch (e: SecurityException) {
            // Android allows the type of this service only to the app that is confirmed as VPN.
            failed(++generation, getString(R.string.error_taken_over))
            return START_NOT_STICKY
        }
        if (again) return START_NOT_STICKY
        val number = ++generation
        val id = requested ?: NetworkStore(this).activeId
        if (id == null) {
            failed(number, getString(R.string.error_no_network_selected))
            return START_NOT_STICKY
        }
        starting = true
        wish.set(id)
        Node.currentId = id
        Node.lastError = null
        notifications.clearEnded()
        if (!guarded) guarded = bindService(Intent(this, GuardService::class.java), guard, Context.BIND_AUTO_CREATE)
        starter.schedule({ connect(id, number) }, delay, TimeUnit.MILLISECONDS)
        START_NOT_STICKY
    }

    private fun overtaken(number: Int) = synchronized(lock) { number != generation }

    private fun connect(id: String, number: Int) {
        if (overtaken(number)) return
        val error = try {
            tryConnect(id, number)
        } catch (e: Exception) {
            // Only the type: the text of an exception could quote a configuration.
            "${getString(R.string.error_internal)} (${e.javaClass.simpleName})"
        }
        if (error != null) failed(number, error)
    }

    /** Returns an error, or null if the node runs or the work has become void. */
    private fun tryConnect(id: String, number: Int): String? {
        Node.core.interfaceError()?.let { return it }
        val network = when (val loaded = NetworkStore(this).load(id)) {
            is Loaded.Found -> loaded.network
            Loaded.Unavailable -> return getString(R.string.error_unavailable)
            Loaded.Missing, Loaded.Lost -> return getString(R.string.error_lost)
        }
        val checked = when (val r = CheckResult.parse(Node.core.check(network.config, network.keys, network.pki))) {
            is CheckResult.Invalid -> return r.error
            is CheckResult.Valid -> r
        }
        synchronized(lock) {
            if (number != generation) return null
            current = null // Its end is intended from now on.
        }
        stopper.submit { Node.core.stop() }.get()
        if (overtaken(number)) return null
        val tun = openTun(network.name, checked, network.excludedApps) ?: return getString(R.string.error_taken_over)
        val error = log.open().use { out ->
            ParcelFileDescriptor.dup(out.fd).use { logFd ->
                // From here on the library owns the descriptor, also if it fails.
                Node.core.start(network.config, network.keys, network.pki, tun.detachFd(), logFd.fd)
            }
        }
        if (error != null) return error
        val run = Run(id, network.name)
        val mine = synchronized(lock) {
            (number == generation).also {
                if (it) {
                    current = run
                    starting = false
                    showNotification(run.name)
                }
            }
        }
        if (!mine) {
            // The stop that belongs to the newer wish may have come before the node ran.
            Node.core.stop()
            return null
        }
        log.add("connected")
        thread(name = "await") { ended(run, Node.core.await()) }
        return null
    }

    private fun openTun(name: String, checked: CheckResult.Valid, excludedApps: Set<String>): ParcelFileDescriptor? {
        val builder = Builder()
            .setSession(name)
            .setMtu(checked.mtu)
            .setConfigureIntent(Notifications.openApp(this))
        checked.networks.forEach { builder.addAddress(it.address, it.length) }
        tunRoutes(checked.networks, checked.routes).forEach { builder.addRoute(it.address, it.length) }
        // Android would otherwise block a family that the VPN does not use at all.
        if (!isFullTunnel(checked.networks + checked.routes)) {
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

    /** A start has failed. The previous node goes on if it still runs. */
    private fun failed(number: Int, error: String): Unit = synchronized(lock) {
        if (number != generation) return
        starting = false
        log.add("start failed: $error")
        val previous = current
        if (previous == null) {
            end(error)
        } else {
            Node.lastError = error
            Node.currentId = previous.id
            wish.set(previous.id)
            showNotification(previous.name)
        }
    }

    /** A node has stopped. */
    private fun ended(run: Run, reason: String?): Unit = synchronized(lock) {
        if (current !== run) return
        current = null
        log.add(if (reason == null) "stopped" else "stopped: $reason")
        // If a start is in progress, it decides how this goes on.
        if (!starting) end(reason ?: getString(R.string.error_stopped))
    }

    private fun disconnectNode(): Unit = synchronized(lock) {
        val number = ++generation
        starting = false
        current = null
        wish.clear()
        stopper.execute {
            Node.core.stop()
            synchronized(lock) {
                if (number == generation) {
                    log.add("disconnected")
                    end(null)
                }
            }
        }
    }

    /** Ends the service. With [lock] held. */
    private fun end(error: String?) {
        wish.clear()
        Node.currentId = null
        Node.lastError = error
        if (error != null) notifications.ended(error)
        stopForeground(STOP_FOREGROUND_REMOVE)
        // Does nothing if Android has already accepted another start.
        stopSelf(lastStartId)
    }

    override fun onRevoke() = disconnectNode()

    override fun onDestroy() {
        instance = null
        synchronized(lock) {
            generation++
            current = null
            wish.clear()
        }
        // Only after the wish is gone, because the guard would restart the VPN otherwise.
        if (guarded) unbindService(guard)
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback)
        stopper.execute { Node.core.stop() }
        stopper.shutdown()
        starter.shutdownNow()
        super.onDestroy()
    }

    private fun showNotification(text: String) {
        val notification = notifications.connection(text)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(Notifications.FOREGROUND, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        } else {
            startForeground(Notifications.FOREGROUND, notification)
        }
    }

    companion object {
        private const val ACTION_DISCONNECT = "io.github.tigrino.bok.DISCONNECT"
        private const val EXTRA_ID = "id"
        private const val EXTRA_DELAY = "delay"

        @Volatile
        private var instance: BokVpnService? = null

        /** Only works inside the process of the service. */
        fun disconnect() {
            instance?.disconnectNode()
        }

        fun disconnectIntent(context: Context): Intent =
            Intent(context, BokVpnService::class.java).setAction(ACTION_DISCONNECT)

        /**
         * Starts the VPN without the user, if Android allows it and the app is still confirmed as
         * VPN. Returns whether that was the case.
         */
        fun restart(context: Context, id: String, delay: Long): Boolean = try {
            (prepare(context) == null).also { if (it) connect(context, id, delay) }
        } catch (e: IllegalStateException) {
            false
        }

        /** Waits [delay] milliseconds in the service before it connects. */
        fun connect(context: Context, id: String, delay: Long = 0) {
            context.startForegroundService(
                Intent(context, BokVpnService::class.java).putExtra(EXTRA_ID, id).putExtra(EXTRA_DELAY, delay)
            )
        }
    }
}
