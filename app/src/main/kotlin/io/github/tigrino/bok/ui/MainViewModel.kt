package io.github.tigrino.bok.ui

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.ConnectivityManager
import android.os.IBinder
import android.os.RemoteException
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.tigrino.bok.R
import io.github.tigrino.bok.core.CheckResult
import io.github.tigrino.bok.core.Health
import io.github.tigrino.bok.core.HealthTracker
import io.github.tigrino.bok.core.NodeStatus
import io.github.tigrino.bok.core.isFullTunnel
import io.github.tigrino.bok.data.Listing
import io.github.tigrino.bok.data.Loaded
import io.github.tigrino.bok.data.Network
import io.github.tigrino.bok.data.NetworkStore
import io.github.tigrino.bok.data.Summary
import io.github.tigrino.bok.vpn.BokVpnService
import io.github.tigrino.bok.vpn.CheckService
import io.github.tigrino.bok.vpn.ControlService
import io.github.tigrino.bok.vpn.ICheck
import io.github.tigrino.bok.vpn.IControl
import io.github.tigrino.bok.vpn.LogFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What the screens show about the VPN. */
data class Connection(
    val id: String? = null,
    val health: Health = Health.OFF,
    val status: NodeStatus = NodeStatus.STOPPED,
    val error: String? = null,
)

/** The input of the import page. It is never saved by Android, because it contains secrets. */
data class ImportForm(
    val name: String = "",
    val config: String = "",
    val keys: String = "",
    val ca: String = "",
    val cert: String = "",
    val key: String = "",
) {
    val pki get() = Network.pki(ca, cert, key)
    val tooLarge get() = listOf(name, config, keys, ca, cert, key).sumOf { it.encodeToByteArray().size } > MAX_BYTES
    val complete get() = name.isNotBlank() && config.isNotBlank() && keys.isNotBlank() && !tooLarge

    // No secrets in logs or messages.
    override fun toString() = "ImportForm"

    companion object {
        /** Android transfers at most 1 MiB between processes, with two bytes per character. */
        const val MAX_BYTES = 64 shl 10
    }
}

class MainViewModel(private val app: Application) : AndroidViewModel(app) {
    private val store = NetworkStore(app)
    private val log = LogFile(app)
    private val tracker = HealthTracker()

    var listing by mutableStateOf(Listing(emptyList(), 0, 0))
        private set
    var connection by mutableStateOf(Connection())
        private set
    var form by mutableStateOf(ImportForm())
        private set
    var checked by mutableStateOf<CheckResult?>(null)
        private set
    var checking by mutableStateOf(false)
        private set
    var trafficConfirmed by mutableStateOf(false)
    var dnsConfirmed by mutableStateOf(false)
    var version by mutableStateOf("")
        private set

    private var control: IControl? = null

    private val binding = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            control = IControl.Stub.asInterface(service)
        }

        // The process of the VPN has ended. Android binds again when it is back.
        override fun onServiceDisconnected(name: ComponentName) {
            control = null
        }
    }

    init {
        app.bindService(Intent(app, ControlService::class.java), binding, Context.BIND_AUTO_CREATE)
        reload()
    }

    override fun onCleared() = app.unbindService(binding)

    private fun reload() = viewModelScope.launch {
        listing = withContext(Dispatchers.IO) { store.list() }
    }

    /** Runs while the app is visible. */
    suspend fun watch() {
        while (true) {
            refresh()
            delay(1000)
        }
    }

    private suspend fun refresh() {
        val c = control
        val (id, status, error) = withContext(Dispatchers.IO) {
            try {
                if (c == null) null else Triple(c.currentId(), NodeStatus.parse(c.status()), c.lastError())
            } catch (e: RemoteException) {
                null
            }
        } ?: Triple(null, NodeStatus.STOPPED, null)
        // This app is outside its own VPN, so this is the network below it.
        val network = app.getSystemService(ConnectivityManager::class.java).activeNetwork?.networkHandle
        val health = tracker.update(status, network, SystemClock.elapsedRealtime())
        // Before the node exists, only the service knows that it is on its way.
        connection = Connection(id, if (id != null && health == Health.OFF) Health.CONNECTING else health, status, error)
        if (version.isEmpty() && c != null) {
            version = withContext(Dispatchers.IO) {
                try {
                    c.version()
                } catch (e: RemoteException) {
                    ""
                }
            }
        }
    }

    /** The caller has made sure that Android accepts this app as VPN. */
    fun connect(id: String) = viewModelScope.launch {
        withContext(Dispatchers.IO) { store.activeId = id }
        BokVpnService.connect(app, id)
        connection = Connection(id, Health.CONNECTING)
    }

    fun disconnect() = viewModelScope.launch {
        withContext(Dispatchers.IO) { disconnectNow() }
        refresh()
    }

    private fun disconnectNow() {
        try {
            control?.disconnect()
        } catch (e: RemoteException) {
            // The process has ended, and the VPN with it.
        }
    }

    fun edit(next: ImportForm) {
        form = next
        checked = null
        trafficConfirmed = false
        dnsConfirmed = false
    }

    fun check() = viewModelScope.launch {
        val input = form
        checking = true
        val result = checkIsolated(input) ?: CheckResult.Invalid("internal", app.getString(R.string.check_crashed))
        checking = false
        // The input may have changed meanwhile, then the result means nothing.
        if (form == input) checked = result
    }

    /** Returns null if the process of the check has ended or does not answer. */
    private suspend fun checkIsolated(input: ImportForm): CheckResult? {
        val connected = CompletableDeferred<ICheck>()
        val answer = CompletableDeferred<CheckResult?>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                connected.complete(ICheck.Stub.asInterface(service))
            }

            override fun onServiceDisconnected(name: ComponentName) {
                answer.complete(null)
            }
        }
        app.bindService(Intent(app, CheckService::class.java), connection, Context.BIND_AUTO_CREATE)
        try {
            return withTimeoutOrNull(CHECK_TIMEOUT_MS) {
                val service = connected.await()
                viewModelScope.launch(Dispatchers.IO) {
                    answer.complete(
                        try {
                            CheckResult.parse(service.check(input.config, input.keys, input.pki))
                        } catch (e: RemoteException) {
                            null
                        }
                    )
                }
                answer.await()
            }
        } finally {
            app.unbindService(connection)
        }
    }

    fun saveImport(done: () -> Unit) {
        val result = checked as? CheckResult.Valid ?: return
        val f = form
        val network = Network(
            NetworkStore.newId(), f.name.trim(), f.config, f.keys, f.pki,
            notAfter = result.notAfter, allTraffic = isFullTunnel(result.networks + result.routes),
            ownDns = !result.dns?.servers.isNullOrEmpty(),
        )
        discardImport()
        viewModelScope.launch {
            withContext(Dispatchers.IO) { store.save(network) }
            reload()
            done()
        }
    }

    fun discardImport() = edit(ImportForm())

    fun excludeApps(id: String, apps: Set<String>) = viewModelScope.launch {
        withContext(Dispatchers.IO) {
            (store.load(id) as? Loaded.Found)?.let { store.save(it.network.withExcludedApps(apps)) }
        }
        reload()
    }

    fun delete(network: Summary) = viewModelScope.launch {
        withContext(Dispatchers.IO) {
            if (connection.id == network.id) disconnectNow()
            store.delete(network.id)
        }
        reload()
    }

    suspend fun readLog() = withContext(Dispatchers.IO) { log.tail() }

    suspend fun clearLog() = withContext(Dispatchers.IO) { log.clear() }

    private companion object {
        const val CHECK_TIMEOUT_MS = 20_000L
    }
}
