package net.tigr.bok.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.tigr.bok.R
import net.tigr.bok.core.CheckResult
import net.tigr.bok.core.Fetch
import net.tigr.bok.core.Parts
import net.tigr.bok.core.ReplyResult
import net.tigr.bok.data.Loaded
import net.tigr.bok.data.Network
import net.tigr.bok.data.NetworkStore
import net.tigr.bok.explainInvitation
import net.tigr.bok.vpn.BokVpnService

/**
 * What the pages for an invitation show. It contains the private key of this device and exists only
 * here, until the network is stored. Nothing of this is saved by Android.
 */
class Inviting(
    private val model: MainViewModel,
    private val app: Application,
    private val scope: CoroutineScope,
    private val networks: NetworkStore,
) {
    enum class Step { SCAN, PASSWORD, RESULT }

    /** A stored network of the CA that has signed the invitation. */
    class Known(
        val id: String, val name: String, val deviceName: String?, val addresses: List<String>?, val created: String?,
        /** As it was when the invitation was compared with it. */
        val stored: Network,
    )

    /** What to do with the invitation: replace the settings of [network], or add a new one if it is null. */
    class Target(val network: Known?)

    /** The stored network. [added] is false if it existed before. */
    class Done(val id: String, val name: String, val added: Boolean)

    var step by mutableStateOf(Step.SCAN)
        private set

    /**
     * Whether the camera is wanted. It stops as soon as a text was read, and starts again only when the user asks for
     * it: the same code is mostly still in view, and would replace the message about it at once.
     */
    var scanning by mutableStateOf(false)
        private set

    /** The user has answered the question for the camera. Android never asks again after a second refusal. */
    var cameraAsked by mutableStateOf(false)

    /** Something is being stored, which cannot be stopped any more. */
    var saving by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var password by mutableStateOf("")
        private set
    var opened by mutableStateOf<ReplyResult.Opened?>(null)
        private set
    var checked by mutableStateOf<Checked?>(null)
        private set

    /** Empty for a network that this device does not have yet. */
    var known by mutableStateOf<List<Known>>(emptyList())
        private set

    /** Some stored networks could not be compared with the invitation, which could belong to one of them. */
    var incomparable by mutableStateOf(false)
        private set

    /** Null as long as the user has to choose. */
    var target by mutableStateOf<Target?>(null)
        private set

    /** The user has confirmed that settings are replaced although they are newer or for another device. */
    var replaceConfirmed by mutableStateOf(false)

    /** Only asked for if the invitation has no name for the network, or one that is in use. */
    var askName by mutableStateOf(false)
        private set

    /** The name in the invitation if another network has it. */
    var takenName by mutableStateOf<String?>(null)
        private set
    var name by mutableStateOf("")
    var done by mutableStateOf<Done?>(null)
        private set

    /** How many parts of a sequence of codes were found, and how many there are. Null without a sequence. */
    var progress by mutableStateOf<Pair<Int, Int>?>(null)
        private set

    private val parts = Parts()
    private var invitation = ""
    private var fromCamera = false
    private var entered = false
    private var task: Job? = null

    private fun work(action: suspend CoroutineScope.() -> Unit) {
        if (busy) return
        busy = true
        error = null
        task = scope.launch {
            action()
            ensureActive()
            busy = false
        }
    }

    /** Called when the page appears, also after a rotation. */
    fun enter() {
        if (!entered) scanning = true
        entered = true
    }

    /** Called whenever the user goes to another page. */
    fun leave() {
        discard()
        done = null
        entered = false
    }

    /** Back to the first page, with the camera off. */
    fun discard() {
        task?.cancel()
        busy = false
        saving = false
        scanning = false
        error = null
        forget()
    }

    /** While the user chooses a file, and while it is read. A code in view must not get ahead of it. */
    fun stopScanning() {
        scanning = false
    }

    fun scanAgain() {
        discard()
        scanning = true
    }

    private fun forget() {
        step = Step.SCAN
        parts.clear()
        progress = null
        invitation = ""
        password = ""
        opened = null
        checked = null
        known = emptyList()
        incomparable = false
        target = null
        replaceConfirmed = false
        askName = false
        takenName = null
        name = ""
    }

    /** The camera reports the same code again and again. */
    fun scanned(text: String) {
        // A picture can still arrive after the page was left.
        if (!scanning || busy) return
        if (Parts.isPart(text)) {
            val whole = parts.add(text)
            if (parts.count > 0) {
                error = null
                progress = parts.found to parts.count
            } else {
                error = app.getString(R.string.reply_version)
            }
            if (whole != null) read(whole, scanned = true)
        } else if (WORD.containsMatchIn(text)) {
            read(text, scanned = true)
        } else {
            error = app.getString(
                if (OTHER_WORD.containsMatchIn(text)) R.string.invitation_is_request else R.string.invitation_other_code
            )
        }
    }

    fun readFile(text: String) {
        // The page may have been left while the file was read.
        if (!entered || saving) return
        discard()
        if (OTHER_WORD.containsMatchIn(text)) error = app.getString(R.string.invitation_is_request) else read(text, scanned = false)
    }

    private fun read(text: String, scanned: Boolean) {
        scanning = false
        forget()
        invitation = text
        fromCamera = scanned
        open()
    }

    fun typePassword(text: String) {
        password = text
        error = null
    }

    fun open() {
        val text = invitation
        val scanned = fromCamera
        val typed = password.ifBlank { null }
        work {
            val (stored, unknown) = withContext(Dispatchers.IO) {
                val listing = networks.list()
                val found = listing.networks.mapNotNull { (networks.load(it.id) as? Loaded.Found)?.network }
                found to (listing.unavailable > 0 || listing.lost > 0 || found.size < listing.networks.size || found.any { it.ca == null })
            }
            // This way a network is found also if its certificate has expired.
            val answer = model.isolated { library ->
                val first = ReplyResult.parseInvitation(library.inviteOpen(text, scanned, typed, null))
                val signers = if (first !is ReplyResult.Opened) emptyList() else stored.mapNotNull { it.ca }.distinct().filter {
                    (ReplyResult.parseInvitation(library.inviteOpen(text, scanned, typed, it)) as? ReplyResult.Opened)?.known == true
                }
                first to signers
            }
            val result = answer?.first
            when {
                result == null -> refuse(app.getString(R.string.library_ended))
                result is ReplyResult.Opened && !result.known -> {
                    incomparable = unknown
                    accept(result, stored.filter { it.ca in answer.second })
                }
                result is ReplyResult.Failed && result.code == "password_needed" -> step = Step.PASSWORD
                result is ReplyResult.Failed && result.code == "password_wrong" -> {
                    step = Step.PASSWORD
                    error = result.explainInvitation(app)
                }
                result is ReplyResult.Failed -> refuse(result.explainInvitation(app))
                else -> refuse(app.getString(R.string.error_internal_hint))
            }
        }
    }

    private fun refuse(text: String) {
        forget()
        error = text
    }

    private suspend fun accept(result: ReplyResult.Opened, same: List<Network>) {
        opened = result
        step = Step.RESULT
        known = same.map { known(it) }
        val sent = result.network.trim()
        takenName = sent.takeIf { inUse(it) }
        askName = sent.isEmpty() || takenName != null
        // The user has to find another name, and sees that this is another network.
        name = if (takenName == null) sent else ""
        check(result)
    }

    private suspend fun known(network: Network): Known {
        // Networks that were stored by an older version. An expired certificate cannot be read any more.
        val read = if (network.deviceName != null && network.addresses != null) null else
            model.examine(network.config, network.keys, network.pki).result as? CheckResult.Valid
        return Known(
            network.id, network.name, network.deviceName ?: read?.deviceName, network.addresses ?: read?.addresses, network.created, network,
        )
    }

    /** An update has changed a network while the page was open. The user has to see the present one before it is replaced. */
    private suspend fun readAgain(id: String) {
        val network = withContext(Dispatchers.IO) { (networks.load(id) as? Loaded.Found)?.network }
        val fresh = network?.let { known(it) }
        known = known.mapNotNull { if (it.id == id) fresh else it }
        choose(if (fresh != null || known.isEmpty()) Target(fresh) else null)
    }

    private suspend fun check(result: ReplyResult.Opened) {
        checked = null
        val examined = model.examine(result.config, result.keys, result.pki)
        val device = (examined.result as? CheckResult.Valid)?.deviceName
        choose(
            when {
                known.isEmpty() -> Target(null)
                known.size == 1 -> Target(known.single())
                else -> known.filter { it.deviceName == device }.singleOrNull()?.let(::Target)
            }
        )
        checked = examined
    }

    /** For example after the clock was set. */
    fun checkAgain() {
        val result = opened ?: return
        work { check(result) }
    }

    fun inUse(name: String) = model.listing?.networks.orEmpty().any { it.name.equals(name.trim(), ignoreCase = true) }

    /** The name of the network that a new one replaces as the VPN of this device. */
    val disconnected: String?
        get() = model.connection.id?.takeIf { target?.network == null }?.let { id -> model.listing?.networks?.find { it.id == id }?.name }

    fun choose(next: Target?) {
        target = next
        replaceConfirmed = false
    }

    /**
     * The invitation is for another device than the stored settings, or this cannot be found out. Every member of
     * the network could pass on an invitation of their own, and would then know the key of this device.
     */
    val otherDevice: Boolean
        get() {
            val stored = target?.network ?: return false
            val new = checked?.result as? CheckResult.Valid ?: return false
            return stored.deviceName != new.deviceName || stored.addresses?.toSet() != new.addresses.toSet()
        }

    /** The present settings of the network are newer than those in the invitation. */
    val older: Boolean
        get() {
            val stored = target?.network?.created ?: return false
            return opened?.let { Instant.parse(stored).isAfter(Instant.parse(it.created)) } == true
        }

    val complete: Boolean
        get() = checked?.takeover != null && target.let { it != null && (it.network != null || name.isNotBlank() && !inUse(name)) } &&
            (replaceConfirmed || !older && !otherDevice) && checked?.let { !it.publicZone || it.zoneConfirmed } == true

    /** The page says what the network takes over, right above the button that calls this. */
    fun join() {
        val from = opened ?: return
        val result = checked ?: return
        val into = target ?: return
        if (!complete) return
        result.trafficConfirmed = true
        result.dnsConfirmed = true
        val newName = name.trim()
        if (busy) return
        saving = true
        work {
            val id = into.network?.id ?: NetworkStore.newId()
            val failure = withContext(NonCancellable) {
                model.attempt { put(id, into.network?.stored, newName, from, result) }.also { if (it == null) model.reload().join() }
            }
            saving = false
            ensureActive()
            if (failure == null) {
                forget()
                done = Done(id, into.network?.name ?: newName, into.network == null)
            } else {
                if (failure == R.string.settings_changed) readAgain(id)
                error = app.getString(failure)
            }
        }
    }

    /** Returns a text if nothing was stored. [compared] is the network that is replaced, null for a new one. */
    private fun put(id: String, compared: Network?, newName: String, from: ReplyResult.Opened, result: Checked): Int? {
        val old = if (compared == null) null else when (val loaded = networks.load(id)) {
            is Loaded.Found -> loaded.network
            Loaded.Unavailable -> return R.string.error_unavailable
            Loaded.Missing, Loaded.Lost -> return R.string.error_missing
        }
        val network = result.network(
            id, old?.name ?: newName, from.config, from.keys, from.pki,
            excludedApps = old?.excludedApps.orEmpty(), created = from.created, fetch = old?.fetch ?: Fetch.AUTOMATIC,
        ) ?: return R.string.error_internal_hint
        if (!networks.replace(network, compared)) return R.string.settings_changed
        if (old != null) BokVpnService.changed(app, id)
        return null
    }

    private companion object {
        val WORD = Regex("^\\s*bokinv[0-9]{1,9}:")
        val OTHER_WORD = Regex("^\\s*bokre[qp][0-9]{1,9}:")
    }
}
