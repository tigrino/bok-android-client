package io.github.tigrino.bok.ui

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.IBinder
import android.os.RemoteException
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.tigrino.bok.core.CheckResult
import io.github.tigrino.bok.core.Health
import io.github.tigrino.bok.core.NodeStatus
import io.github.tigrino.bok.core.health
import io.github.tigrino.bok.data.Network
import io.github.tigrino.bok.data.NetworkStore
import io.github.tigrino.bok.vpn.BokVpnService
import io.github.tigrino.bok.vpn.ControlService
import io.github.tigrino.bok.vpn.IControl
import io.github.tigrino.bok.vpn.LogFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the screens show about the VPN. */
data class Connection(
    val id: String? = null,
    val health: Health = Health.OFF,
    val status: NodeStatus = NodeStatus.STOPPED,
    val error: String? = null,
)

/** The input of the import screen. It is never saved, because it contains secrets. */
data class ImportForm(
    val name: String = "",
    val config: String = "",
    val keys: String = "",
    val ca: String = "",
    val cert: String = "",
    val key: String = "",
) {
    val pki get() = Network.pki(ca, cert, key)
    val complete get() = name.isNotBlank() && config.isNotBlank() && keys.isNotBlank()
}

class MainViewModel(private val app: Application) : AndroidViewModel(app) {
    private val store = NetworkStore(app)
    private val log = LogFile(app)

    var networks by mutableStateOf<List<Network>>(emptyList())
        private set
    var unreadable by mutableStateOf(0)
        private set
    var connection by mutableStateOf(Connection())
        private set
    var form by mutableStateOf(ImportForm())
        private set
    var checked by mutableStateOf<CheckResult?>(null)
        private set
    var checking by mutableStateOf(false)
        private set
    var version by mutableStateOf("")
        private set

    private var control: IControl? = null
    private var runningSince: Long? = null
    private var firstTimeDrops = 0L

    private val binding = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            control = IControl.Stub.asInterface(service)
        }

        // The process of the library has ended. Android binds again when it is back.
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
        val (list, broken) = withContext(Dispatchers.IO) { store.list() to store.unreadable() }
        networks = list
        unreadable = broken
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
        val next = withContext(Dispatchers.IO) {
            try {
                if (c == null) null else Triple(c.currentId(), NodeStatus.parse(c.status()), c.lastError())
            } catch (e: RemoteException) {
                null
            }
        } ?: Triple(null, NodeStatus.STOPPED, null)
        val (id, status, error) = next
        val now = SystemClock.elapsedRealtime()
        if (status.state == "stopped") {
            runningSince = null
        } else if (runningSince == null) {
            runningSince = now
            firstTimeDrops = status.droppedForTime
        }
        val seconds = runningSince?.let { (now - it) / 1000 } ?: 0
        val health = health(status, online(), seconds, firstTimeDrops)
        connection = Connection(id, if (id != null && health == Health.OFF) Health.CONNECTING else health, status, error)
        if (version.isEmpty() && c != null) {
            version = withContext(Dispatchers.IO) { runCatching { c.version() }.getOrDefault("") }
        }
    }

    // This app is outside its own VPN, so this is the network below it.
    private fun online(): Boolean {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        return cm.getNetworkCapabilities(cm.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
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
    }

    fun check() = viewModelScope.launch {
        val input = form
        checking = true
        val result = withContext(Dispatchers.IO) {
            try {
                control?.let { CheckResult.parse(it.check(input.config, input.keys, input.pki)) }
            } catch (e: RemoteException) {
                null
            }
        }
        checking = false
        // The input may have changed meanwhile, then the result means nothing.
        if (form == input) checked = result ?: CheckResult.Invalid("internal", "")
    }

    fun saveImport(done: () -> Unit) = viewModelScope.launch {
        val f = form
        withContext(Dispatchers.IO) { store.save(Network(NetworkStore.newId(), f.name.trim(), f.config, f.keys, f.pki)) }
        discardImport()
        reload()
        done()
    }

    fun discardImport() {
        form = ImportForm()
        checked = null
    }

    fun update(network: Network) = viewModelScope.launch {
        withContext(Dispatchers.IO) { store.save(network) }
        reload()
    }

    fun delete(id: String) = viewModelScope.launch {
        withContext(Dispatchers.IO) {
            if (connection.id == id) disconnectNow()
            store.delete(id)
        }
        reload()
    }

    suspend fun readLog() = withContext(Dispatchers.IO) { log.tail() }

    suspend fun clearLog() = withContext(Dispatchers.IO) { log.clear() }
}
