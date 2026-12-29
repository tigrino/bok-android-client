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
import android.widget.Toast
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
import io.github.tigrino.bok.core.mtuTooSmall
import io.github.tigrino.bok.core.tunRoutes
import io.github.tigrino.bok.data.KeyMissingException
import io.github.tigrino.bok.data.LastError
import io.github.tigrino.bok.data.Listing
import io.github.tigrino.bok.data.Network
import io.github.tigrino.bok.data.NetworkStore
import io.github.tigrino.bok.data.Problem
import io.github.tigrino.bok.data.Summary
import io.github.tigrino.bok.vpn.BokVpnService
import io.github.tigrino.bok.vpn.CheckService
import io.github.tigrino.bok.vpn.ControlService
import io.github.tigrino.bok.vpn.ICheck
import io.github.tigrino.bok.vpn.IControl
import io.github.tigrino.bok.vpn.LogFile
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import org.json.JSONObject

/** What the screens show about the VPN. */
data class Connection(
    val id: String? = null,
    val health: Health = Health.OFF,
    val status: NodeStatus = NodeStatus.STOPPED,
    val problem: Problem? = null,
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

    /** Null until the networks have been read. */
    var listing by mutableStateOf<Listing?>(null)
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

    private val lastError = LastError(app)

    /** Changes of networks happen one after the other. */
    private val changes = Mutex()

    /** Increases with every use of a switch, so that an older answer is recognised. */
    private var wishes = 0

    /** The service needs a moment to start. Until then, this network is shown as connecting. */
    private var expected: Connection? = null
    private var expectedUntil = 0L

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
    }

    override fun onCleared() = app.unbindService(binding)

    private fun reload() = viewModelScope.launch {
        listing = withContext(Dispatchers.IO) { store.list() }
    }

    /** Runs while the app is visible. */
    suspend fun watch() {
        reload()
        while (true) {
            refresh()
            delay(1000)
        }
    }

    private suspend fun refresh() {
        val c = control
        val asked = wishes
        val (id, status, problem) = withContext(Dispatchers.IO) {
            val problem = lastError.read()
            try {
                // Without an id, the node may still be busy stopping, which is of no interest.
                val id = c?.currentId()
                Triple(id, if (id == null) NodeStatus.STOPPED else NodeStatus.parse(c.status()), problem)
            } catch (e: RemoteException) {
                Triple(null, NodeStatus.STOPPED, problem)
            }
        }
        if (asked != wishes) return
        // This app is outside its own VPN, so this is the network below it.
        val network = app.getSystemService(ConnectivityManager::class.java).activeNetwork?.networkHandle
        val health = tracker.update(status, network, SystemClock.elapsedRealtime())
        val waiting = expected?.takeIf {
            id == null && SystemClock.elapsedRealtime() < expectedUntil && (problem == null || problem == it.problem)
        }
        if (waiting == null) expected = null
        // Between two steps of a start, the library can be without a node.
        connection = waiting
            ?: Connection(id, if (id != null && health == Health.OFF) Health.CONNECTING else health, status, problem)
        if (version.isEmpty() && c != null) {
            version = withContext(Dispatchers.IO) {
                try {
                    JSONObject(c.version()).run { "${optString("bok")} (Nebula ${optString("nebula")})" }
                } catch (e: RemoteException) {
                    ""
                } catch (e: JSONException) {
                    ""
                }
            }
        }
    }

    /** The caller has made sure that Android accepts this app as VPN. */
    fun connect(id: String) {
        wishes++
        connection = Connection(id, Health.CONNECTING, problem = connection.problem)
        expected = connection
        expectedUntil = SystemClock.elapsedRealtime() + START_MS
        BokVpnService.connect(app, id)
        viewModelScope.launch(Dispatchers.IO) {
            try {
                changes.withLock { store.activeId = id }
            } catch (e: IOException) {
                // Only always-on VPN needs it.
            }
        }
    }

    /** Sent like a start, because Android keeps the order of both. */
    fun disconnect() {
        wishes++
        expected = null
        connection = Connection(problem = connection.problem)
        app.startService(BokVpnService.disconnectIntent(app))
    }

    fun dismissProblem() = viewModelScope.launch {
        withContext(Dispatchers.IO) { lastError.clear() }
        connection = connection.copy(problem = null)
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
        if (form == input) {
            checked = if (result is CheckResult.Valid && mtuTooSmall(result)) {
                CheckResult.Invalid("config", app.getString(R.string.mtu_too_small))
            } else {
                result
            }
        }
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
                        } catch (e: RuntimeException) {
                            // Android passes some exceptions of the other process on.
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

    /** Calls [done] with null, or with a text if it failed. The input is kept in this case. */
    fun saveImport(done: (error: Int?) -> Unit) {
        val result = checked as? CheckResult.Valid ?: return
        val f = form
        val network = Network(
            NetworkStore.newId(), f.name.trim(), f.config, f.keys, f.pki,
            notAfter = result.notAfter, allTraffic = isFullTunnel(result.networks + result.routes),
            routes = tunRoutes(result.networks, result.routes).map { it.toString() },
            dnsServers = result.dns?.servers.orEmpty(),
        )
        viewModelScope.launch {
            val error = try {
                withContext(Dispatchers.IO) { changes.withLock { store.save(network) } }
                null
            } catch (e: KeyMissingException) {
                R.string.error_key_missing
            } catch (e: IOException) {
                R.string.error_not_saved
            }
            if (error == null) {
                discardImport()
                reload()
            }
            done(error)
        }
    }

    fun discardImport() = edit(ImportForm())

    fun excludeApp(id: String, app: String, excluded: Boolean) = change {
        store.change(id) { it.withExcludedApps(if (excluded) it.excludedApps + app else it.excludedApps - app) }
    }

    fun delete(network: Summary) {
        if (connection.id == network.id) disconnect()
        change { store.delete(network.id) }
    }

    fun removeLost() = change { store.deleteLost() }

    private fun change(action: () -> Unit) = viewModelScope.launch {
        try {
            withContext(Dispatchers.IO) { changes.withLock { action() } }
        } catch (e: IOException) {
            Toast.makeText(app, R.string.error_storage, Toast.LENGTH_LONG).show()
        }
        reload()
    }

    suspend fun readLog() = withContext(Dispatchers.IO) { log.tail() }

    suspend fun clearLog() = withContext(Dispatchers.IO) { log.clear() }

    private companion object {
        const val CHECK_TIMEOUT_MS = 20_000L
        const val START_MS = 5_000L
    }
}
