package net.tigr.bok.ui

import android.app.Application
import android.os.Build
import androidx.annotation.StringRes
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
import net.tigr.bok.core.suggestedName
import net.tigr.bok.core.ReplyResult
import net.tigr.bok.core.RequestResult
import net.tigr.bok.core.sameCheck
import net.tigr.bok.data.Loaded
import net.tigr.bok.data.Network
import net.tigr.bok.data.NetworkStore
import net.tigr.bok.data.Request
import net.tigr.bok.data.RequestStore
import net.tigr.bok.explain
import net.tigr.bok.vpn.BokVpnService

/**
 * What the pages for joining a network and renewing a certificate show. A reply and everything from it
 * exists only here, until it is stored. Nothing of this is saved by Android.
 */
class Joining(
    private val model: MainViewModel,
    private val app: Application,
    private val scope: CoroutineScope,
    private val networks: NetworkStore,
    private val requests: RequestStore,
) {
    /** The steps from a reply to the stored network. */
    enum class Step { REPLY, CODE, TIME, RESULT }

    class Ready(val id: String, val name: String, val renewal: Boolean)

    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    /** Why a page can only say what is wrong, a text. */
    var blocked by mutableStateOf<Int?>(null)
        private set

    // A new request

    /** The name for the device, null until there is a suggestion. */
    var deviceName by mutableStateOf<String?>(null)

    /** The certificate that contains the present name cannot be used any more. */
    var nameUnknown by mutableStateOf(false)
        private set

    /** The id of a request that was just stored. */
    var created by mutableStateOf<String?>(null)
        private set

    // An open request

    var request by mutableStateOf<Request?>(null)
        private set

    /** Null while the page of the request is shown. */
    var step by mutableStateOf<Step?>(null)
        private set
    var reply by mutableStateOf("")
        private set
    var opened by mutableStateOf<ReplyResult.Opened?>(null)
        private set
    var codeWrong by mutableStateOf(false)
        private set

    /** Something was not taken over into the field for the code. */
    var codeRefused by mutableStateOf(false)
        private set

    /** The time in the reply that the stored network comes from, if it is later than that of this one. */
    var laterTime by mutableStateOf<String?>(null)
        private set
    var checked by mutableStateOf<Checked?>(null)
        private set
    var networkName by mutableStateOf("")
    var ready by mutableStateOf<Ready?>(null)
        private set

    private var task: Job? = null

    /** The network whose settings the reply replaces, as it was when the reply was opened. */
    private var replaced: Network? = null

    /** Leaving the page ends the work, except that storing something is always completed. */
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

    private fun fail(@StringRes text: Int): Unit = fail(app.getString(text))

    private fun fail(text: String) {
        error = text
    }

    /** Called whenever the user goes to another page. */
    fun leave() {
        discardReply()
        blocked = null
        deviceName = null
        nameUnknown = false
        created = null
        request = null
        ready = null
    }

    /** Back to the page of the request, which stays open. */
    fun discardReply() {
        task?.cancel()
        busy = false
        error = null
        forgetReply()
    }

    private fun forgetReply() {
        step = null
        reply = ""
        opened = null
        codeWrong = false
        codeRefused = false
        laterTime = null
        checked = null
        networkName = ""
        replaced = null
    }

    /** Suggests a name. For a renewal it is that in the certificate, because rules of the network can depend on it. */
    fun prepare(renewalOf: String?) {
        if (deviceName != null || blocked != null) return
        if (renewalOf == null) {
            deviceName = suggestedName(Build.MODEL)
            return
        }
        work {
            when (val loaded = withContext(Dispatchers.IO) { networks.load(renewalOf) }) {
                is Loaded.Found -> {
                    val network = loaded.network
                    if (network.ca == null) {
                        blocked = R.string.renewal_without_ca
                    } else {
                        val name = network.deviceName
                            ?: (model.examine(network.config, network.keys, network.pki).result as? CheckResult.Valid)?.deviceName
                        nameUnknown = name == null
                        deviceName = name.orEmpty()
                    }
                }
                Loaded.Missing -> blocked = R.string.error_missing
                Loaded.Lost -> blocked = R.string.error_lost
                Loaded.Unavailable -> blocked = R.string.error_unavailable
            }
        }
    }

    /** The library decides about everything except the length. */
    val deviceNameFits: Boolean
        get() = deviceName.orEmpty().trim().let { it.codePointCount(0, it.length) in 1..64 }

    /** The request is shown only after it was stored. Otherwise the reply to it could be useless. */
    fun create(renewalOf: String?) {
        val name = deviceName?.trim() ?: return
        work {
            when (val result = model.isolated { RequestResult.parse(it.enrollRequest(name)) }) {
                null -> fail(R.string.library_ended)
                is RequestResult.Failed -> fail(result.explain(app))
                is RequestResult.Created -> {
                    val new = Request(
                        renewalOf ?: NetworkStore.newId(), renewalOf != null, name,
                        result.request, result.check, result.state, System.currentTimeMillis(),
                    )
                    val failure = store { requests.save(new); null }
                    if (failure == null) created = new.id else fail(failure)
                }
            }
        }
    }

    /** Stores something also if the page is left meanwhile, and then reads the lists again. */
    private suspend fun CoroutineScope.store(action: () -> Int?): Int? {
        val failure = withContext(NonCancellable) {
            model.attempt(action).also { if (it == null) model.reload().join() }
        }
        ensureActive()
        return failure
    }

    /** Reads the request of a page. */
    suspend fun show(id: String) {
        if (request?.id == id || ready != null) return
        val (found, problem) = withContext(Dispatchers.IO) {
            val found = requests.load(id)
            found to if (found == null) R.string.request_unreadable else obstacle(found)
        }
        request = found
        blocked = problem
    }

    /** Why a request can lead to nothing, at least at the moment. */
    private fun obstacle(request: Request): Int? {
        if (!request.renewal) return null
        return when (val loaded = networks.load(request.id)) {
            is Loaded.Found -> if (loaded.network.ca == null) R.string.renewal_without_ca else null
            Loaded.Unavailable -> R.string.error_unavailable
            Loaded.Missing, Loaded.Lost -> R.string.renewal_gone
        }
    }

    /** The user types the code of the network. It is stored at once, because a call can take time. */
    fun typeCode(text: String) {
        val old = request ?: return
        codeRefused = pasted(old.networkCode.orEmpty(), text)
        if (codeRefused) return
        val code = text.ifEmpty { null }
        request = old.withNetworkCode(code)
        codeWrong = false
        scope.launch {
            val failure = model.attempt {
                requests.change(old.id) { it.withNetworkCode(code) }
                null
            }
            if (failure != null && request?.id == old.id) fail(failure)
        }
    }

    fun startReply() {
        error = null
        step = Step.REPLY
    }

    fun typeReply(text: String) {
        error = null
        reply = text
    }

    val replyTooLarge: Boolean get() = reply.encodeToByteArray().size > ImportForm.MAX_BYTES

    fun open() {
        val asked = request ?: return
        val text = reply
        if (text.isBlank() || replyTooLarge) return
        work {
            var ca: String? = null
            var storedTime: String? = null
            if (asked.renewal) {
                val loaded = withContext(Dispatchers.IO) { networks.load(asked.id) }
                val network = (loaded as? Loaded.Found)?.network
                    ?: return@work fail(if (loaded == Loaded.Unavailable) R.string.error_unavailable else R.string.renewal_gone)
                // Without it, the library would accept a reply from any network.
                ca = network.ca ?: return@work fail(R.string.renewal_without_ca)
                storedTime = network.created
                replaced = network
            }
            val knownCa = ca
            when (val result = model.isolated { ReplyResult.parse(it.enrollOpen(asked.state, text, knownCa)) }) {
                null -> fail(R.string.library_ended)
                is ReplyResult.Failed -> fail(result.explain(app, asked.renewal))
                is ReplyResult.Opened -> when {
                    asked.renewal && !result.known -> fail(R.string.reply_other_network)
                    !asked.renewal && result.known -> fail(R.string.error_internal_hint)
                    else -> accept(asked, result, storedTime)
                }
            }
        }
    }

    private suspend fun accept(asked: Request, result: ReplyResult.Opened, storedTime: String?) {
        opened = result
        networkName = result.network.trim()
        if (!asked.renewal && !codeFits()) {
            codeWrong = !request?.networkCode.isNullOrBlank()
            step = Step.CODE
        } else if (storedTime != null && Instant.parse(storedTime).isAfter(Instant.parse(result.created))) {
            laterTime = storedTime
            step = Step.TIME
        } else {
            check(result)
        }
    }

    /** Uses what is typed now, not what was typed when the reply was opened. */
    private fun codeFits(): Boolean = sameCheck(request?.networkCode.orEmpty(), opened?.caCheck.orEmpty())

    fun compareCode() {
        val result = opened ?: return
        if (codeFits()) work { check(result) } else codeWrong = true
    }

    fun useOlder() {
        val result = opened ?: return
        work { check(result) }
    }

    fun checkAgain() {
        val result = opened ?: return
        work { check(result) }
    }

    private suspend fun check(result: ReplyResult.Opened) {
        step = Step.RESULT
        checked = null
        checked = model.examine(result.config, result.keys, result.pki)
    }

    fun save() {
        val asked = request ?: return
        val from = opened ?: return
        val result = checked ?: return
        val name = networkName.trim()
        if (!asked.renewal && name.isEmpty()) return
        work {
            val failure = store { put(asked, from, result, name) }
            if (failure == null) {
                forgetReply()
                request = null
                ready = Ready(asked.id, name, asked.renewal)
            } else {
                // The reply has to be compared with what is stored now.
                if (failure == R.string.settings_changed) backToReply()
                fail(failure)
            }
        }
    }

    private fun backToReply() {
        opened = null
        checked = null
        laterTime = null
        step = Step.REPLY
    }

    /** Returns a text if nothing was stored. */
    private fun put(asked: Request, from: ReplyResult.Opened, result: Checked, newName: String): Int? {
        // A page can be older than what was done elsewhere in the app.
        if (requests.load(asked.id)?.check != asked.check) return R.string.request_changed
        val old = if (!asked.renewal) null else when (val loaded = networks.load(asked.id)) {
            is Loaded.Found -> loaded.network
            Loaded.Unavailable -> return R.string.error_unavailable
            Loaded.Missing, Loaded.Lost -> return R.string.renewal_gone
        }
        val network = result.network(
            asked.id, old?.name ?: newName, from.config, from.keys, from.pki,
            excludedApps = old?.excludedApps.orEmpty(), created = from.created, renewedBy = asked.check,
            fetch = old?.fetch ?: Fetch.AUTOMATIC,
        ) ?: return R.string.error_internal_hint
        if (!networks.replace(network, replaced)) return R.string.settings_changed
        requests.delete(asked.id)
        if (asked.renewal) BokVpnService.changed(app, asked.id)
        return null
    }
}

/**
 * A key adds one character. More at once comes from the clipboard, whatever way it was pasted, and with
 * it perhaps from the message of an attacker.
 */
private fun pasted(before: String, after: String): Boolean {
    val start = before.commonPrefixWith(after).length
    val end = before.substring(start).commonSuffixWith(after.substring(start)).length
    return after.length - start - end > 1
}
