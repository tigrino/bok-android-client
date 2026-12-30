package net.tigr.bok.ui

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
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.tigr.bok.R
import net.tigr.bok.core.CheckResult
import net.tigr.bok.core.Health
import net.tigr.bok.core.HealthTracker
import net.tigr.bok.core.NodeStatus
import net.tigr.bok.core.Takeover
import net.tigr.bok.core.mtuTooSmall
import net.tigr.bok.data.KeyMissingException
import net.tigr.bok.data.LastError
import net.tigr.bok.data.Listing
import net.tigr.bok.data.Network
import net.tigr.bok.data.NetworkStore
import net.tigr.bok.data.Problem
import net.tigr.bok.data.RequestListing
import net.tigr.bok.data.RequestStore
import net.tigr.bok.data.Summary
import net.tigr.bok.data.Wish
import net.tigr.bok.vpn.BokVpnService
import net.tigr.bok.vpn.CheckService
import net.tigr.bok.vpn.ControlService
import net.tigr.bok.vpn.ICheck
import net.tigr.bok.vpn.IControl
import net.tigr.bok.vpn.LogFile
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

/** The result of a check. The confirmations belong to this result only. */
class Checked(val result: CheckResult, val takeover: Takeover?) {
    var trafficConfirmed by mutableStateOf(false)
    var dnsConfirmed by mutableStateOf(false)
    val confirmed: Boolean
        get() = takeover != null && (!takeover.allTraffic || trafficConfirmed) &&
            (takeover.dnsServers.isEmpty() || dnsConfirmed)

    /** The network to store, or null if it was refused or not confirmed. */
    fun network(
        id: String, name: String, config: String, keys: String, pki: String?,
        excludedApps: Set<String> = emptySet(), created: String? = null, renewedBy: String? = null,
    ): Network? {
        val valid = result as? CheckResult.Valid ?: return null
        if (takeover == null || !confirmed) return null
        return Network(
            id, name, config, keys, pki,
            notAfter = valid.notAfter, allTraffic = takeover.allTraffic,
            routes = takeover.routes.map { it.toString() }, dnsServers = takeover.dnsServers,
            excludedApps = excludedApps, created = created, renewedBy = renewedBy, deviceName = valid.deviceName,
            addresses = valid.addresses,
        )
    }
}

class MainViewModel(private val app: Application) : AndroidViewModel(app) {
    private val store = NetworkStore(app)
    private val requestStore = RequestStore(app)
    private val log = LogFile(app)
    private val tracker = HealthTracker()

    val joining = Joining(this, app, viewModelScope, store, requestStore)
    val inviting = Inviting(this, app, viewModelScope, store)

    /** Null until the networks have been read. */
    var listing by mutableStateOf<Listing?>(null)
        private set
    var requests by mutableStateOf<RequestListing?>(null)
        private set
    var connection by mutableStateOf(Connection())
        private set
    var form by mutableStateOf(ImportForm())
        private set
    var checked by mutableStateOf<Checked?>(null)
        private set
    var checking by mutableStateOf(false)
        private set
    var saving by mutableStateOf(false)
        private set
    var version by mutableStateOf("")
        private set

    private val lastError = LastError(app)

    /** Changes of networks and requests happen one after the other. */
    private val changes = Mutex()

    /**
     * The service needs a moment to receive a command. Until its answer differs from [before], or
     * for a few seconds, [shown] is shown.
     */
    private class Command(val shown: Connection, val before: String?) {
        val until = SystemClock.elapsedRealtime() + START_MS
    }

    private var command: Command? = null

    /** The network that the service named last. */
    private var reportedId: String? = null

    private var control: IControl? = null

    private val binding = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            control = IControl.Stub.asInterface(service)
        }

        // The process of the VPN has ended. Android would connect again by itself, but after several
        // crashes only after minutes. The screens would show "Off" meanwhile, although the VPN runs.
        override fun onServiceDisconnected(name: ComponentName) = unbind()
    }

    private var bound = false

    /** Called once per second while the app is visible, so a process that dies again does no harm. */
    private fun bind() {
        if (!bound) bound = app.bindService(Intent(app, ControlService::class.java), binding, Context.BIND_AUTO_CREATE)
    }

    private fun unbind() {
        control = null
        if (bound) app.unbindService(binding)
        bound = false
    }

    override fun onCleared() = unbind()

    /** In the same order as the changes, so that an older list never replaces a newer one. */
    fun reload() = viewModelScope.launch {
        changes.withLock {
            val (networks, open) = withContext(Dispatchers.IO) { store.list() to requestStore.list() }
            listing = networks
            requests = open
        }
    }

    /** Runs while the app is visible. */
    suspend fun watch() {
        reload()
        while (true) {
            bind()
            refresh()
            delay(1000)
        }
    }

    private suspend fun refresh() {
        val c = control
        val asked = command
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
        if (asked !== command) return
        reportedId = id
        // This app is outside its own VPN, so this is the network below it.
        val network = app.getSystemService(ConnectivityManager::class.java).activeNetwork?.networkHandle
        val health = tracker.update(status, network, SystemClock.elapsedRealtime())
        val waiting = command?.takeIf {
            id == it.before && SystemClock.elapsedRealtime() < it.until && (problem == null || problem == it.shown.problem)
        }
        if (waiting == null) command = null
        // Between two steps of a start, the library can be without a node.
        connection = waiting?.shown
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
        expect(Connection(id, Health.CONNECTING, problem = connection.problem))
        BokVpnService.connect(app, id)
        viewModelScope.launch(Dispatchers.IO) {
            try {
                changes.withLock { store.activeId = id }
            } catch (e: IOException) {
                // Always-on VPN would use the previous network.
                withContext(Dispatchers.Main) { showStorageError() }
            }
        }
    }

    fun disconnect() {
        expect(Connection(problem = connection.problem))
        BokVpnService.disconnect(app)
    }

    private fun expect(shown: Connection) {
        command = Command(shown, reportedId)
        connection = shown
    }

    private fun showStorageError() = Toast.makeText(app, R.string.error_storage, Toast.LENGTH_LONG).show()

    fun dismissProblem() = viewModelScope.launch {
        withContext(Dispatchers.IO) { lastError.clear() }
        connection = connection.copy(problem = null)
    }

    fun edit(next: ImportForm) {
        form = next
        checked = null
    }

    private var checkTask: Job? = null

    fun check() {
        val input = form
        checking = true
        checkTask = viewModelScope.launch {
            val result = examine(input.config, input.keys, input.pki)
            checking = false
            // The input may have changed meanwhile, then the result means nothing.
            if (form == input) checked = result
        }
    }

    /** Everything that a configuration has to pass before it may be stored. */
    suspend fun examine(config: String, keys: String, pki: String?): Checked {
        val result = isolated { CheckResult.parse(it.check(config, keys, pki)) }
            ?: CheckResult.Invalid("internal", app.getString(R.string.check_crashed))
        val refused = withContext(Dispatchers.Default) { result is CheckResult.Valid && mtuTooSmall(result) }
        val next = if (refused) CheckResult.Invalid("config", app.getString(R.string.mtu_too_small)) else result
        return Checked(next, withContext(Dispatchers.Default) { (next as? CheckResult.Valid)?.let(::Takeover) })
    }

    /** Calls the library in the isolated process. Returns null if that has ended or does not answer. */
    suspend fun <T : Any> isolated(call: (ICheck) -> T): T? {
        val connected = CompletableDeferred<ICheck>()
        val answer = CompletableDeferred<T?>()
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
                            call(service)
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
        if (saving) return
        val f = form
        val network = checked?.network(NetworkStore.newId(), f.name.trim(), f.config, f.keys, f.pki) ?: return
        saving = true
        viewModelScope.launch {
            val error = attempt {
                store.save(network)
                null
            }
            saving = false
            if (error == null) reload()
            // The page may have been left and used for something else meanwhile.
            if (form != f) return@launch
            if (error == null) discardImport()
            done(error)
        }
    }

    /** Stores something. Returns null, or a text if it failed. [action] can return a text of its own. */
    suspend fun attempt(action: () -> Int?): Int? = try {
        changes.withLock { withContext(Dispatchers.IO) { action() } }
    } catch (e: KeyMissingException) {
        R.string.error_key_missing
    } catch (e: IOException) {
        R.string.error_not_saved
    }

    /** Also ends a check, because its process must not create keys for a request while it works on a hostile input. */
    fun discardImport() {
        checkTask?.cancel()
        checking = false
        edit(ImportForm())
    }

    fun excludeApp(id: String, app: String, excluded: Boolean) = change {
        store.change(id) { it.withExcludedApps(if (excluded) it.excludedApps + app else it.excludedApps - app) }
    }

    fun delete(network: Summary) {
        if (connection.id == network.id) disconnect()
        change {
            // After a crash, the network is not connected at the moment but would be again.
            if (Wish(app).id == network.id) BokVpnService.disconnect(app)
            store.delete(network.id)
        }
    }

    fun discardRequest(id: String) = change { requestStore.delete(id) }

    fun removeLost() = change {
        store.deleteLost()
    }

    private fun change(action: () -> Unit) = viewModelScope.launch {
        try {
            withContext(Dispatchers.IO) { changes.withLock { action() } }
        } catch (e: IOException) {
            showStorageError()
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
