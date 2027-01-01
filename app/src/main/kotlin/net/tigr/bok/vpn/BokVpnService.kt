package net.tigr.bok.vpn

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import java.io.FileDescriptor
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import net.tigr.bok.R
import net.tigr.bok.core.CheckResult
import net.tigr.bok.core.LookupsOff
import net.tigr.bok.core.NetworkChanges
import net.tigr.bok.core.StoredNames
import net.tigr.bok.core.agreement
import net.tigr.bok.core.clean
import net.tigr.bok.core.isFullTunnel
import net.tigr.bok.core.lookupsOff
import net.tigr.bok.core.mtuTooSmall
import net.tigr.bok.core.storedNames
import net.tigr.bok.core.tunRoutes
import net.tigr.bok.core.updateError
import net.tigr.bok.data.LastError
import net.tigr.bok.data.Loaded
import net.tigr.bok.data.NamesStore
import net.tigr.bok.data.NetworkStore
import net.tigr.bok.data.Problem
import net.tigr.bok.data.Wish
import net.tigr.bok.explain
import net.tigr.bok.data.Network as StoredNetwork

/**
 * Runs one node. Android starts it for always-on VPN, the screens start it with the id of a
 * network.
 *
 * [lock] protects the fields below it. The library is never called while it is held, because its
 * functions can block. Starts run on [starter], one after the other, and stops on [stopper], so
 * that a stop can end a start in progress. Before the library starts a node, all stops that were
 * ordered earlier are finished.
 */
class BokVpnService : VpnService() {
    private class Run(
        val id: String, val name: String, val off: LookupsOff?, val zone: String?, val excludedApps: Set<String>,
        /** Whether there was a fixed provider for Private DNS, or null if the connection does not depend on it. */
        val provider: Boolean?,
    ) {
        /** The network was stored with other settings while another one was being connected. */
        var outdated = false

        /** There was an attempt to connect again because of the provider. The next one needs another change. */
        var adapted = false
    }

    /** The network and the certificate of the node that ran last. [text] is what was stored of its names. */
    private class Launched(val id: String, val fingerprint: String?, var text: String?)

    private val starter = Executors.newSingleThreadScheduledExecutor()
    private val stopper = Executors.newSingleThreadExecutor()
    private val log by lazy { LogFile(this) }
    private val wish by lazy { Wish(this) }
    private val notifications by lazy { Notifications(this) }
    private val lastError by lazy { LastError(this) }

    /** Distinguishes this instance in the wish. */
    private val owner = UUID.randomUUID().toString()

    private val lock = Any()

    /** Increases with every wish to connect or disconnect. Work for an older one is void. */
    private var generation = 0

    /** The node that is meant to run. It is null before an intended end. */
    private var current: Run? = null
        set(value) {
            field = value
            Node.running = Running(value?.id, value?.off, value?.zone, value?.excludedApps.orEmpty())
        }
    private var starting = false
        set(value) {
            field = value
            Node.starting = value
        }

    /** The library is starting a node or is about to. A stop has to be repeated until this is over. */
    private var launching = false
    private var lastStartId = 0

    /** Whether the network below has a fixed provider for Private DNS. Without a network, the last known value. */
    private var provider = false
    private var providerSince = 0L

    /** The network whose connection an earlier process has left without an order. */
    private var crashedId: String? = null

    /** The list of names is going to be stored. */
    private var storing = false

    /** Only used in [starter], and after its end in [stopper]. */
    private val updates by lazy {
        Updates(this, log, notifications, object : Updates.Host {
            override fun post(action: () -> Unit) = this@BokVpnService.post(action)
            override fun examine(version: StoredNetwork, confirmed: Boolean) = this@BokVpnService.examine(version, confirmed)
            override fun forgetCrashes(id: String) = this@BokVpnService.forgetCrashes(id)
            override fun restart(id: String) = again(id)
        })
    }
    private var launched: Launched? = null
    private var lastStored = -STORE_INTERVAL_MS

    @Volatile
    private var foreignNames: ForeignNames? = null

    private var guarded = false
    private val guardReady = CountDownLatch(1)
    private val guard = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) = guardReady.countDown()
        override fun onServiceDisconnected(name: ComponentName) = Unit
    }

    /**
     * Tells when something has changed with the networks below the VPN, but not which of them is in use. Android's other callbacks
     * cannot be trusted with that either, see section 5.4 of doc/DESIGN.md.
     */
    private val outsideCallback = object : ConnectivityManager.NetworkCallback() {
        /** The networks whose access to the internet Android has checked with success. */
        private val validated = mutableSetOf<Network>()

        // The link properties always follow.
        override fun onAvailable(network: Network) = Unit

        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = lookSoon()

        // Another network has become the better one. Sometimes there is no other report.
        override fun onLosing(network: Network, maxMsToLive: Int) = lookSoon()

        // It also comes with each change of the signal strength.
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val valid = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (if (valid) validated.add(network) else validated.remove(network)) lookSoon()
        }

        override fun onLost(network: Network) {
            validated.remove(network)
            // Android changes to another network only after this. A look in the middle of it would call the library too early.
            lookSoon(200)
        }

        private fun lookSoon(first: Long = 0) {
            try {
                for (delay in longArrayOf(first, 1000)) starter.schedule({ safely(::look) }, delay, TimeUnit.MILLISECONDS)
            } catch (e: RejectedExecutionException) {
                // The service has ended.
            }
        }
    }

    /** The network below the VPN. */
    private fun below(): Network? {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        return connectivity.activeNetwork?.takeIf {
            connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false
        }
    }

    /** Both are only used in [starter]. */
    private val changes = NetworkChanges()
    private var lastBelow: Network? = null

    private fun look() {
        val found = below()
        val properties = found?.let(getSystemService(ConnectivityManager::class.java)::getLinkProperties)
        val addresses = properties?.linkAddresses.orEmpty().map { it.address }.filterNot { it.isLinkLocalAddress }
        val below = found?.takeIf { addresses.isNotEmpty() }
        if (below != lastBelow) foreignNames?.networkChanged(below)
        lastBelow = below
        if (changes.look(below?.networkHandle, addresses)) thread(name = "rebind") { Node.core.rebind() }
        properties?.let { providerIs(hasProvider(it)) }
        updates.look(below)
    }

    override fun onCreate() {
        super.onCreate()
        // A request without other wishes leaves out every VPN.
        val outside = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        getSystemService(ConnectivityManager::class.java).registerNetworkCallback(outside, outsideCallback)
        starter.scheduleWithFixedDelay(::everyMinute, 0, 1, TimeUnit.MINUTES)
        starter.scheduleWithFixedDelay({ safely(::look) }, 0, LOOK_S, TimeUnit.SECONDS)
        Node.updates = updates
        if (Build.VERSION.SDK_INT >= 29) Node.lockdown = ::isLockdownEnabled
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = synchronized(lock) {
        lastStartId = startId
        if (intent?.action == ACTION_DISCONNECT) {
            disconnectNode()
            return START_NOT_STICKY
        }
        val requested = intent?.getStringExtra(EXTRA_ID)
        val changed = intent?.action == ACTION_CHANGED
        // A new instance knows only from the wish of a crashed one what is meant to be connected.
        val meant = Node.currentId ?: wish.id
        if (changed && meant != requested) {
            // The user has disconnected or switched to another network meanwhile. If that one fails, the
            // node of this network goes on, see failed().
            current?.let { if (it.id == requested) it.outdated = true }
            if (meant == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        val delay = intent?.getLongExtra(EXTRA_DELAY, 0) ?: 0
        // Without an id, Android itself starts the VPN. It does so more than once after booting.
        val again = requested == null && (starting || current != null)
        val text = if (delay > 0) R.string.reconnecting else R.string.connecting
        try {
            showNotification(if (again && !starting) current?.name ?: getString(text) else getString(text))
        } catch (e: SecurityException) {
            // Android allows the type of this service only to the app that is confirmed as VPN.
            failed(++generation, requested, getString(R.string.error_taken_over))
            return START_NOT_STICKY
        }
        if (again) return START_NOT_STICKY
        val number = ++generation
        val id = requested ?: NetworkStore(this).activeId
        if (id == null) {
            failed(number, null, getString(R.string.error_no_network_selected))
            return START_NOT_STICKY
        }
        if (launching) stopper.execute(::stopNode) // Ends the start of the overtaken wish.
        // A change of the network is no new command of the user, who may have given one since.
        // Everything that ends a connection on purpose removes the wish.
        if (wish.id == id && wish.owner != owner) crashedId = id
        if (intent?.hasExtra(EXTRA_UPDATED) == true) crashedId = null
        val given = if (changed) wish.command else intent?.getLongExtra(EXTRA_COMMAND, command()) ?: command()
        try {
            wish.set(id, owner, given)
        } catch (e: IOException) {
            failed(number, id, getString(R.string.error_storage))
            return START_NOT_STICKY
        }
        starting = true
        Node.currentId = id
        if (intent?.hasExtra(EXTRA_KEEP_ERROR) != true) lastError.clear()
        notifications.clearEnded()
        if (!guarded) guarded = bindService(GuardService.intent(this, owner), guard, Context.BIND_AUTO_CREATE)
        val quiet = intent?.hasExtra(EXTRA_QUIET) == true
        starter.schedule({ connect(id, number, quiet) }, delay, TimeUnit.MILLISECONDS)
        START_NOT_STICKY
    }

    private fun overtaken(number: Int) = synchronized(lock) { number != generation }

    private fun connect(id: String, number: Int, quiet: Boolean) {
        if (overtaken(number)) return
        val error = try {
            tryConnect(id, number)
        } catch (e: Throwable) {
            // Everything, because the executor would swallow it and "Connecting" would never end.
            // Only the type: the text of an exception could quote a configuration.
            "${getString(R.string.error_internal)} (${e.javaClass.simpleName})"
        }
        if (error != null) failed(number, id, error, quiet)
    }

    /** Stops the node, also one that the library is just starting. Runs on [stopper]. */
    private fun stopNode() {
        Node.core.stop()
        while (synchronized(lock) { launching }) {
            Thread.sleep(50)
            Node.core.stop()
        }
    }

    /** Returns an error, or null if the node runs or the work has become void. */
    private fun tryConnect(id: String, number: Int): String? {
        log.limit()
        // A crash before the guard exists would go unnoticed.
        guardReady.await(5, TimeUnit.SECONDS)
        Node.core.updateError()?.let { return it }
        updates.starting()
        var network = when (val loaded = NetworkStore(this).load(id)) {
            is Loaded.Found -> loaded.network
            Loaded.Unavailable -> return getString(R.string.error_unavailable)
            Loaded.Missing -> return getString(R.string.error_missing)
            Loaded.Lost -> return getString(R.string.error_lost)
        }
        if (synchronized(lock) { (crashedId == id).also { crashedId = null } }) network = updates.crashed(network)
        var examined = examine(network)
        if (examined.error != null) updates.instead(network)?.let {
            network = it
            examined = examine(it)
        }
        val checked = examined.checked
        if (checked == null || examined.error != null) return examined.error ?: getString(R.string.error_internal)
        network = updates.withAgreement(network, checked)
        val provider = currentProvider()
        val off = lookupsOff(checked, network.agreed, provider)
        // What the tun device would get without a provider.
        val dependent = lookupsOff(checked, network.agreed, false) == null || network.dnsServers.isNotEmpty()
        synchronized(lock) {
            if (number != generation) return null
            current = null // Its end is intended from now on.
        }
        // The new device replaces the old one, so that no traffic leaves in between.
        var tun: ParcelFileDescriptor? = null
        try {
            tun = openTun(network, checked, off, provider)
        } finally {
            try {
                stopper.submit(::stopNode).get()
            } catch (e: Exception) {
                // The service has ended meanwhile.
                tun?.close()
                throw e
            }
        }
        // The library keeps the names of the previous node only until it starts the next one.
        storeNames()
        updates.ended(settled = true)
        if (tun == null) return getString(R.string.error_taken_over)
        val error = tun.use { launch(network, checked.fingerprint, it, off == null, number) ?: return null }
        if (error.isNotEmpty()) {
            if (network.change == null || overtaken(number) || !crashed(network, number)) return error
            return null
        }
        val run = Run(
            id, network.name, off, checked.names?.zone.takeIf { off == null }, network.excludedApps, provider.takeIf { dependent },
        )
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
        storeNames()
        updates.started(network, checked)
        adaptLater()
        thread(name = "await") { ended(run, Node.core.await()?.let(::clean)) }
        return null
    }

    /** What a start would refuse. The check at the import or of the library was made in another process or at another time. */
    private fun examine(network: StoredNetwork, confirmed: Boolean = true): Updates.Examined =
        when (val r = CheckResult.parse(Node.core.check(network.config, network.keys, network.pki))) {
            is CheckResult.Invalid -> {
                // Only the code: the text can quote the configuration.
                log.add("check: ${r.code}")
                Updates.Examined(null, r.explain(this), clock = r.code == "cert_not_yet_valid")
            }
            is CheckResult.Valid -> Updates.Examined(
                r,
                when {
                    confirmed && !confirmed(network, r) -> getString(R.string.error_changed)
                    mtuTooSmall(r) -> getString(R.string.mtu_too_small)
                    else -> null
                },
            )
        }

    /**
     * The node of a network with a change has not started or has ended without an order. It counts like a crash of the process. Returns
     * false if the network is not started again.
     */
    private fun crashed(network: StoredNetwork, number: Int): Boolean {
        updates.crashed(network)
        return synchronized(lock) {
            if (number != generation) return@synchronized true
            val delay = try {
                wish.nextAttempt(System.currentTimeMillis())
            } catch (e: IOException) {
                null
            } ?: return@synchronized false
            startService(changedIntent(this, network.id).putExtra(EXTRA_KEEP_ERROR, true).putExtra(EXTRA_DELAY, delay))
            true
        }
    }

    /** With [lock], because the wish must not have two writers. */
    private fun forgetCrashes(id: String): Unit = synchronized(lock) {
        try {
            if (wish.id == id) wish.forgetCrashes()
        } catch (e: IOException) {
            // They only make the app give up earlier.
        }
    }

    /** Starts the network again without the user. */
    private fun again(id: String): Unit = synchronized(lock) {
        if (!starting && current?.id == id) startService(changedIntent(this, id).putExtra(EXTRA_KEEP_ERROR, true).putExtra(EXTRA_QUIET, true))
    }

    private fun post(action: () -> Unit) {
        try {
            starter.execute { safely(action) }
        } catch (e: RejectedExecutionException) {
            // The service has ended.
        }
    }

    /** An exception would end the process, and its text could quote settings. */
    private fun safely(action: () -> Unit) = try {
        action()
    } catch (e: Throwable) {
        log.add("updates: ${e.javaClass.simpleName}")
    }

    /** Returns an error, an empty text if the node runs, or null if it was overtaken before. */
    private fun launch(network: StoredNetwork, fingerprint: String?, tun: ParcelFileDescriptor, lookups: Boolean, number: Int): String? {
        synchronized(lock) {
            if (number != generation) return null
            launching = true
        }
        try {
            val names = NamesStore(this).load(network.id)
            log.descriptor().use { logFd ->
                (if (lookups) answerForeignNames() else null).use { socket ->
                    launched = Launched(network.id, fingerprint, names)
                    // From detachFd on, the library owns the descriptors, also if it fails. It closes its end of the socket, which
                    // ends ForeignNames.
                    val error = Node.core.startNames(
                        network.config, network.keys, network.pki, names, tun.detachFd(), logFd?.fd ?: -1, socket?.detachFd() ?: -1,
                    )
                    if (error != null) foreignNames?.close()
                    return error?.let(::clean).orEmpty()
                }
            }
        } finally {
            synchronized(lock) { launching = false }
        }
    }

    /** Returns the end of the socket for the library. */
    private fun answerForeignNames(): ParcelFileDescriptor {
        val mine = FileDescriptor()
        val other = FileDescriptor()
        Os.socketpair(OsConstants.AF_UNIX, OsConstants.SOCK_SEQPACKET, 0, mine, other)
        val socket = try {
            own(mine)
        } catch (e: Throwable) {
            Os.close(other)
            throw e
        }
        try {
            return own(other).also { foreignNames = ForeignNames(socket, ::below, ::newList) }
        } catch (e: Throwable) {
            socket.close()
            throw e
        }
    }

    private fun own(descriptor: FileDescriptor): ParcelFileDescriptor = try {
        ParcelFileDescriptor.dup(descriptor)
    } finally {
        Os.close(descriptor)
    }

    /** The library has a new list of names. */
    private fun newList(): Unit = synchronized(lock) {
        if (storing) return
        storing = true
        val delay = (lastStored + STORE_INTERVAL_MS - SystemClock.elapsedRealtime()).coerceIn(0, STORE_INTERVAL_MS)
        starter.schedule({
            synchronized(lock) { storing = false }
            storeNames()
        }, delay, TimeUnit.MILLISECONDS)
    }

    private fun everyMinute() {
        log.limit()
        // Without lookups there is no socket on which the library could announce a new list.
        if (synchronized(lock) { current?.off } != null) storeNames()
    }

    /** Stores the names of the node that runs or was the last to run. See [launched] for the threads that may call it. */
    private fun storeNames() {
        val last = launched ?: return
        try {
            val names = storedNames(Node.core.names(null, null, null)) ?: return
            // The list of one network must never be stored for another.
            if (names.node != last.fingerprint || names.text == last.text) return
            // Nothing was fetched yet. It would replace a list that could only not be read at the start.
            if (last.text == null && names.text == StoredNames.NONE) return
            if (!NamesStore(this).save(last.id, names.text)) return
            last.text = names.text
            synchronized(lock) { lastStored = SystemClock.elapsedRealtime() }
            Node.lists.incrementAndGet()
        } catch (e: Exception) {
            // The list is fetched again. It must not end a connection.
        }
    }

    private fun hasProvider(properties: LinkProperties) = Build.VERSION.SDK_INT >= 28 && properties.privateDnsServerName != null

    /** The last look can be too old at a start of the connection. */
    private fun currentProvider(): Boolean {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        below()?.let(connectivity::getLinkProperties)?.let { providerIs(hasProvider(it)) }
        return synchronized(lock) { provider }
    }

    private fun providerIs(value: Boolean): Unit = synchronized(lock) {
        if (value == provider) return
        provider = value
        providerSince = SystemClock.elapsedRealtime()
        current?.adapted = false
        adaptLater()
    }

    private fun adaptLater() {
        try {
            starter.schedule(::adapt, PROVIDER_DELAY_MS, TimeUnit.MILLISECONDS)
        } catch (e: RejectedExecutionException) {
            // The service has ended.
        }
    }

    /** Connects again if a provider for Private DNS has appeared or gone, because the tun device needs other DNS servers then. */
    private fun adapt(): Unit = synchronized(lock) {
        val run = current ?: return
        if (starting || run.provider == null || run.provider == provider || run.adapted) return
        // A later change has its own call.
        if (SystemClock.elapsedRealtime() - providerSince < PROVIDER_DELAY_MS) return
        run.adapted = true
        startService(changedIntent(this, run.id).putExtra(EXTRA_KEEP_ERROR, true).putExtra(EXTRA_QUIET, true))
    }

    /**
     * Whether the check returns what the user has seen and confirmed at the import. That check ran in
     * another process, with a configuration that nobody trusted yet.
     */
    private fun confirmed(network: StoredNetwork, checked: CheckResult.Valid): Boolean =
        network.allTraffic == isFullTunnel(checked) &&
            network.routes.toSet() == tunRoutes(checked.networks, checked.routes).map { it.toString() }.toSet() &&
            network.dnsServers.toSet() == checked.dns?.servers.orEmpty().toSet() &&
            (network.agreed == null || network.agreed == checked.agreement())

    private fun openTun(network: StoredNetwork, checked: CheckResult.Valid, off: LookupsOff?, provider: Boolean): ParcelFileDescriptor? {
        val builder = Builder()
            .setSession(network.name)
            .setMtu(checked.mtu)
            .setConfigureIntent(Notifications.openApp(this))
        checked.networks.forEach { builder.addAddress(it.address, it.length) }
        tunRoutes(checked.networks, checked.routes).forEach { builder.addRoute(it.address, it.length) }
        // Android would otherwise block a family that the VPN does not use at all.
        if (!isFullTunnel(checked)) {
            builder.allowFamily(OsConstants.AF_INET).allowFamily(OsConstants.AF_INET6)
        }
        val names = checked.names
        val dns = checked.dns
        if (off == null && names != null) {
            names.servers.forEach(builder::addDnsServer)
            names.searchDomains.forEach(builder::addSearchDomain)
        } else if (dns != null && !provider) {
            dns.servers.forEach(builder::addDnsServer)
            dns.searchDomains.forEach(builder::addSearchDomain)
        }
        // The packets of the node itself must never enter the tunnel.
        builder.addDisallowedApplication(packageName)
        for (app in network.excludedApps) {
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

    /**
     * A start has failed. The previous node goes on if it still runs, and the user is not told if the start was [quiet]. They are told if
     * a provider for Private DNS has appeared: with the DNS servers of the previous node, nothing can be looked up then.
     */
    private fun failed(number: Int, id: String?, error: String, quiet: Boolean = false): Unit = synchronized(lock) {
        if (number != generation) return
        starting = false
        log.add("start failed")
        val previous = current
        if (previous == null) {
            end(Problem(id, error))
        } else {
            // In this order, so that the screens never show the error beside "Connecting".
            Node.currentId = previous.id
            if (!quiet || provider) lastError.write(Problem(id, error))
            adaptLater()
            try {
                wish.set(previous.id, owner, command())
                showNotification(previous.name)
                // Not after a refusal of the new settings themselves, that would never end.
                if (previous.outdated && previous.id != id) startService(changedIntent(this, previous.id).putExtra(EXTRA_KEEP_ERROR, true))
            } catch (e: IOException) {
                // The node goes on, but is not restarted after a crash.
                wish.clear()
            } catch (e: SecurityException) {
                // Another VPN app has taken over, onRevoke follows.
            }
        }
    }

    /** A node has stopped. */
    private fun ended(run: Run, reason: String?): Unit = synchronized(lock) {
        if (current !== run) return
        current = null
        log.add(if (reason == null) "stopped" else "stopped with an error")
        // If a start is in progress, it decides how this goes on.
        if (starting) return
        val problem = Problem(run.id, reason ?: getString(R.string.error_stopped))
        val number = generation
        post {
            val again = try {
                updates.ended()
                changing(run.id) != null
            } catch (e: Throwable) {
                false
            }
            if (again) starter.schedule({ endedInChange(problem, number) }, TAKEN_OVER_MS, TimeUnit.MILLISECONDS) else endUnlessOvertaken(problem, number)
        }
    }

    /** The stored network if it is not sure yet that the settings of an update work. */
    private fun changing(id: String) = (NetworkStore(this).load(id) as? Loaded.Found)?.network?.takeIf { it.change != null }

    /**
     * The tun device can close before Android says in [onRevoke] that another VPN app has taken over, so this runs a moment after the end of
     * the node. A new start cannot disconnect the other app, because Android gives this one no tun device then.
     */
    private fun endedInChange(problem: Problem, number: Int) {
        val again = try {
            val network = changing(problem.id!!)
            overtaken(number) || network != null && crashed(network, number)
        } catch (e: Throwable) {
            // Otherwise "Connecting" would never end.
            false
        }
        if (!again) endUnlessOvertaken(problem, number)
    }

    private fun endUnlessOvertaken(problem: Problem, number: Int): Unit = synchronized(lock) { if (number == generation) end(problem) }

    private fun disconnectNode(): Unit = synchronized(lock) {
        val number = ++generation
        starting = false
        current = null
        Node.currentId = null
        wish.clear()
        stopper.execute {
            stopNode()
            synchronized(lock) {
                if (number == generation) {
                    log.add("disconnected")
                    end(null)
                }
            }
        }
    }

    /** Ends the service. With [lock] held. */
    private fun end(problem: Problem?) {
        wish.clear()
        Node.currentId = null
        if (problem != null) {
            lastError.write(problem)
            notifications.ended(problem.text)
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        // Does nothing if Android has already accepted another start.
        stopSelf(lastStartId)
    }

    override fun onRevoke() = disconnectNode()

    override fun onDestroy() {
        synchronized(lock) {
            generation++
            starting = false
            current = null
            Node.currentId = null
            wish.clear()
        }
        // Only after the wish is gone, because the guard would restart the VPN otherwise.
        if (guarded) unbindService(guard)
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(outsideCallback)
        Node.updates = null
        Node.lockdown = { false }
        starter.shutdownNow()
        stopper.execute {
            stopNode()
            if (starter.awaitTermination(5, TimeUnit.SECONDS)) {
                storeNames()
                updates.ended()
            }
        }
        stopper.shutdown()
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
        private const val ACTION_DISCONNECT = "net.tigr.bok.DISCONNECT"
        private const val ACTION_CHANGED = "net.tigr.bok.CHANGED"
        private const val EXTRA_KEEP_ERROR = "keep_error"
        private const val EXTRA_QUIET = "quiet"
        private const val EXTRA_ID = "id"
        private const val EXTRA_DELAY = "delay"
        private const val EXTRA_COMMAND = "command"
        private const val EXTRA_UPDATED = "updated"

        private const val STORE_INTERVAL_MS = 10_000L
        private const val PROVIDER_DELAY_MS = 2_000L
        private const val LOOK_S = 30L
        private const val TAKEN_OVER_MS = 2_000L

        /**
         * The time of the last command of the user, in the process of the screens. The guard compares it
         * with the wish: a newer command is on its way to the service and must not be overtaken.
         */
        @Volatile
        var lastCommand = 0L
            private set

        private fun command() = SystemClock.elapsedRealtimeNanos()

        fun disconnectIntent(context: Context): Intent =
            Intent(context, BokVpnService::class.java).setAction(ACTION_DISCONNECT)

        /** Sent like a start, because Android keeps the order of both. */
        fun disconnect(context: Context) {
            lastCommand = command()
            context.startService(disconnectIntent(context))
        }

        /** The user wants this network. */
        fun connect(context: Context, id: String) {
            lastCommand = command()
            start(context, id, 0, lastCommand)
        }

        /**
         * The network was stored with other settings. If it is meant to be connected, the service
         * connects it again. Without a wish there is no need to start the service: a start that is
         * still on its way loads the new settings.
         */
        fun changed(context: Context, id: String) {
            if (Wish(context).id != null) context.startService(changedIntent(context, id))
        }

        private fun changedIntent(context: Context, id: String) =
            Intent(context, BokVpnService::class.java).setAction(ACTION_CHANGED).putExtra(EXTRA_ID, id)

        /**
         * Starts the VPN without the user, if Android allows it and the app is still confirmed as
         * VPN. Returns whether that was the case. [updated]: the process has ended because of an update of the app, not of a crash.
         */
        fun restart(context: Context, wish: Wish, id: String, delay: Long, updated: Boolean = false): Boolean = try {
            (prepare(context) == null).also { if (it) start(context, id, delay, wish.command, updated) }
        } catch (e: IllegalStateException) {
            false
        }

        /** Waits [delay] milliseconds in the service before it connects. */
        private fun start(context: Context, id: String, delay: Long, command: Long, updated: Boolean = false) {
            context.startForegroundService(
                Intent(context, BokVpnService::class.java)
                    .putExtra(EXTRA_ID, id).putExtra(EXTRA_DELAY, delay).putExtra(EXTRA_COMMAND, command)
                    .apply { if (updated) putExtra(EXTRA_UPDATED, true) }
            )
        }
    }
}
