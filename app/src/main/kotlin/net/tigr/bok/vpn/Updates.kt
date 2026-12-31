package net.tigr.bok.vpn

import android.content.Context
import android.os.SystemClock
import java.io.IOException
import kotlin.concurrent.thread
import net.tigr.bok.core.Action
import net.tigr.bok.core.Change
import net.tigr.bok.core.CheckResult
import net.tigr.bok.core.Differences
import net.tigr.bok.core.Fetch
import net.tigr.bok.core.Obstacle
import net.tigr.bok.core.Report
import net.tigr.bok.core.Step
import net.tigr.bok.core.UpdateEvent
import net.tigr.bok.core.UpdateQuestion
import net.tigr.bok.core.Version
import net.tigr.bok.core.agreement
import net.tigr.bok.core.differences
import net.tigr.bok.core.isFullTunnel
import net.tigr.bok.core.tunRoutes
import net.tigr.bok.data.Loaded
import net.tigr.bok.data.Network
import net.tigr.bok.data.NetworkStore

/**
 * New settings from the administrator, and the way back if they do not work. See section 15 of doc/DESIGN.md.
 *
 * Every function runs on the thread that starts and ends nodes, except those that say otherwise. Texts of the library and of exceptions
 * are never logged here, because they could quote settings.
 */
class Updates(context: Context, private val log: LogFile, private val notifications: Notifications, private val host: Host) {
    interface Host {
        /** Runs it on the thread that starts and ends nodes. Does nothing if the service has ended. */
        fun post(action: () -> Unit)

        /** What a start of this version would refuse, or its settings. [confirmed]: also whether the user has confirmed them. */
        fun examine(version: Network, confirmed: Boolean = true): Examined

        /** The crashes of the network so far belong to a version that does not run any more. */
        fun forgetCrashes(id: String)

        /** Starts the network again with what is stored. If that fails, the node that runs goes on. */
        fun restart(id: String)
    }

    /** [error] is null if the version can be started. [clock]: the certificate is not valid yet, perhaps because the clock is wrong. */
    class Examined(val checked: CheckResult.Valid?, val error: String?, val clock: Boolean = false)

    /** A node that runs. */
    private inner class Run(var network: Network, val checked: CheckResult.Valid) {
        /** A lighthouse has answered. */
        var reached = false

        /** Whether the library could say that a lighthouse was reached. */
        var counts = false

        /** The time awake until the change is finished. */
        var confirmIn: Long? = null
        var looked = SystemClock.uptimeMillis()

        /** Time that counts and is not stored yet. */
        var uncounted = 0L

        /** The update that the library has delivered in this run, and whether the user has agreed to it. */
        var update: UpdateEvent.Update? = null
        var accepted = false
        var notStored = false

        /** The version that is stored and has to be started. */
        var next: Network? = null

        /** What could not be stored, for the next look. */
        var retry: (() -> Unit)? = null
    }

    private val store = NetworkStore(context)
    private var run: Run? = null
    private var waiter: Thread? = null

    /** The default network below the VPN, and the last one there was. */
    private var below: android.net.Network? = null
    private var known: android.net.Network? = null

    // --- a start

    /** Counts a crash of the version in use. Returns what is stored then. */
    fun crashed(network: Network): Network {
        val change = network.change ?: return network
        return try {
            store(network, change.crash(), byCrash = true) ?: network
        } catch (e: IOException) {
            network
        }
    }

    /** The other version if only that one can be started, otherwise null. */
    fun instead(network: Network): Network? {
        val change = network.change ?: return null
        if (network.other?.let(host::examine)?.error != null) return null
        return try {
            store.step(network) { it.after(change.refused(), System.currentTimeMillis()) }?.also { stored() }
        } catch (e: IOException) {
            null
        }?.also { host.forgetCrashes(it.id) }
    }

    /** The user can have agreed to names while the other version ran. */
    fun withAgreement(network: Network, checked: CheckResult.Valid): Network {
        val agreed = network.other?.agreed ?: return network
        val own = checked.agreement()
        val same = own.zone == agreed.zone && own.searchDomains.toSet() == agreed.searchDomains.toSet() &&
            own.matchDomains.toSet() == agreed.matchDomains.toSet()
        if (network.agreed != null || !same) return network
        return try {
            store.step(network) { it.withAgreement(own) }?.also { stored() } ?: network
        } catch (e: IOException) {
            network
        }
    }

    /** The node runs with this version. */
    fun started(network: Network, checked: CheckResult.Valid) {
        val new = Run(network, checked)
        run = new
        begin(new)
        waiter = thread(name = "updates") {
            try {
                while (true) {
                    val event = UpdateEvent.parse(Node.core.updateWait() ?: break)
                    host.post { if (run === new) happened(new, event) }
                }
            } catch (e: Throwable) {
                log.add("updates: ${e.javaClass.simpleName}")
            }
        }
    }

    /** A start begins. What the node before it has waited is stored first, because the start reads the network. */
    fun starting() {
        run?.let(::settle)
    }

    /**
     * The node was stopped or has ended. The next one must not start before this returns. [settled]: [starting] was called, and the network
     * can have been changed since.
     */
    fun ended(settled: Boolean = false) {
        waiter?.join()
        waiter = null
        val last = run ?: return
        run = null
        ask(null)
        if (!settled) settle(last)
    }

    // --- a node that runs

    /** Tells the library which settings are in use, and what became of an update. */
    private fun begin(run: Run) {
        val network = run.network
        val allowed = network.fetch != Fetch.OFF
        val report = run.update?.takeIf { run.notStored }?.let { Report(Obstacle.STORAGE, it.created) } ?: network.report
        val error = Node.core.updateBegin(network.created, network.seen ?: network.created, allowed, report?.why?.word, report?.created)
        // Without this call, no lighthouse would ever count as reached.
        run.counts = error == null || Node.core.updateBegin(null, null, allowed, null, null) == null
        if (error != null) log.add("updates: refused by the library")
    }

    private fun happened(run: Run, event: UpdateEvent) {
        when (event) {
            UpdateEvent.Reached -> {
                run.reached = true
                run.looked = SystemClock.uptimeMillis()
                val change = run.network.change
                if (change == null || run.next != null) return
                // What could not be stored came from a time without an answer.
                run.retry = null
                apply(run, change.reached(System.currentTimeMillis()))
            }
            is UpdateEvent.Update -> {
                run.update = event
                run.accepted = false
                run.notStored = false
                decide(run)
            }
            UpdateEvent.Unknown -> Unit
        }
    }

    /** To be called every 30 seconds, and before a change of the network is handled. */
    fun look() {
        run?.let(::look)
    }

    private fun look(run: Run) {
        val now = SystemClock.uptimeMillis()
        val passed = now - run.looked
        run.looked = now
        run.next?.let { next ->
            // Something else can be stored meanwhile, which has a start of its own.
            if ((store.load(next.id) as? Loaded.Found)?.network?.sameVersion(next) != false) host.restart(next.id) else run.next = null
            return
        }
        run.retry?.let {
            run.retry = null
            it()
            return
        }
        val change = run.network.change ?: return
        val left = run.confirmIn
        when {
            left != null -> {
                run.confirmIn = left - passed
                if (left <= passed) apply(run, change.confirmed())
            }
            change.restingSince != null -> change.rested(System.currentTimeMillis()).let { if (it.action != Action.NONE) apply(run, it) }
            waits(run) -> {
                run.uncounted += passed
                val step = change.waiting(run.uncounted)
                if (step.action != Action.NONE || run.uncounted >= STORE_AFTER_MS) apply(run, step)
            }
        }
    }

    /** Whether time without an answer counts. */
    private fun waits(run: Run) = run.counts && !run.reached && below != null

    /** Stores the time that a node has waited at its end. */
    private fun settle(run: Run) {
        val change = run.network.change ?: return
        if (run.next != null || change.restingSince != null) return
        val now = SystemClock.uptimeMillis()
        if (waits(run)) run.uncounted += now - run.looked
        run.looked = now
        if (run.uncounted == 0L) return
        try {
            val stored = store(run.network, change.waiting(run.uncounted)) ?: return
            run.uncounted = 0
            if (stored.sameVersion(run.network)) run.network = stored else run.next = stored
        } catch (e: IOException) {
            // It stays in memory if the node goes on, otherwise the next run counts again.
        }
    }

    /** The default network below the VPN is another one, or null if there is none. */
    fun belowIs(network: android.net.Network?) {
        look()
        below = network
        if (network == null || network == known) return
        val first = known == null
        known = network
        log.add("network below the VPN: $network")
        val run = run ?: return
        val change = run.network.change ?: return
        if (first || run.next != null || run.reached && change.running == Version.NEW) return
        // What could not be stored is tried again anyway, but a rest ends only now.
        if (run.retry != null && change.restingSince == null) return
        val step = change.copy(waited = change.waited + run.uncounted).networkChanged()
        if (step.action != Action.NONE || step.change != change) apply(run, step)
    }

    /** Stores a step, and starts the network again if it leads to the other version. */
    private fun apply(run: Run, step: Step) {
        run.confirmIn = CONFIRM_MS.takeIf { step.action == Action.CONFIRM }
        if (step.action == Action.CONFIRM) return
        val network = run.network
        val stored = try {
            store(network, step)
        } catch (e: IOException) {
            run.retry = { apply(run, step) }
            return
        }
        run.uncounted = 0
        when {
            stored == null -> Unit // Another version is stored meanwhile, which has a start of its own.
            stored.sameVersion(network) -> {
                run.network = stored
                if (stored.report != network.report) begin(run)
                if (stored.change == null) {
                    log.add(if (step.action == Action.FINISH) "new settings confirmed" else "new settings given up")
                    decide(run)
                }
            }
            else -> restart(run, stored)
        }
    }

    /** Returns null if another version of the network is stored meanwhile. */
    private fun store(network: Network, wanted: Step, byCrash: Boolean = false): Network? {
        val change = network.change ?: return null
        val now = System.currentTimeMillis()
        val refused = if (wanted.action == Action.SWITCH) network.other?.let(host::examine)?.takeIf { it.error != null } else null
        val step = if (refused != null) change.otherRefused(wanted, now.takeIf { refused.clock }) else wanted
        val stored = store.step(network) { it.after(step, now) } ?: return null
        stored()
        if (step.action == Action.SWITCH) {
            log.add(if (change.running == Version.NEW) "back to the previous settings" else "another try with the new settings")
            // Two versions that both crash have to reach the limit of the app.
            if (!byCrash || change.running == Version.NEW) host.forgetCrashes(stored.id)
        }
        return stored
    }

    private fun restart(run: Run, stored: Network) {
        run.next = stored
        ask(null)
        host.restart(stored.id)
    }

    private fun stored() {
        Node.settings.incrementAndGet()
    }

    // --- an update

    /** What to do with the update that waits. */
    private fun decide(run: Run) {
        val update = run.update
        // The version that runs has to be confirmed first.
        if (update == null || run.next != null || run.network.change?.running == Version.NEW) return
        if (run.network.fetch == Fetch.OFF && !run.accepted) return ask(null)
        val examined = host.examine(version(run.network, update, null), confirmed = false)
        val checked = examined.checked
        if (checked == null || examined.error != null) return refuse(run, update, Obstacle.ACTIVATION)
        val differences = differences(run.checked, checked)
        if (run.accepted || differences.none && run.network.fetch == Fetch.AUTOMATIC) return takeOver(run, update, checked)
        val report = Report(Obstacle.ASKING, update.created)
        // The user hears it once for each update, not after every start.
        val new = run.network.report != report
        if (new && !report(run, report, run.network.seen) { decide(run) }) return
        val question = UpdateQuestion(run.network.id, update.created, run.network.created, differences)
        if (Node.question != question) notifications.question(aloud = new)
        ask(question)
    }

    private fun takeOver(run: Run, update: UpdateEvent.Update, checked: CheckResult.Valid) {
        val stored = try {
            store.step(run.network) { it.take(version(it, update, checked), update.changed) }
        } catch (e: IOException) {
            run.retry = { decide(run) }
            if (!run.notStored) {
                run.notStored = true
                begin(run)
            }
            return
        } ?: return
        stored()
        host.forgetCrashes(stored.id)
        log.add("new settings of ${update.created}")
        run.update = null
        restart(run, stored)
    }

    private fun refuse(run: Run, update: UpdateEvent.Update, why: Obstacle) {
        if (!report(run, Report(why, update.created), update.created) { refuse(run, update, why) }) return
        run.update = null
        ask(null)
    }

    /** Returns false if it could not be stored. Then [again] is called later. */
    private fun report(run: Run, report: Report, seen: String?, again: () -> Unit): Boolean {
        val stored = try {
            store.step(run.network) { it.withReport(report, seen) }
        } catch (e: IOException) {
            run.retry = again
            return false
        } ?: return false
        stored()
        run.network = stored
        begin(run)
        return true
    }

    private fun ask(question: UpdateQuestion?) {
        if (Node.question == question) return
        Node.question = question
        Node.questions.incrementAndGet()
        if (question == null) notifications.noQuestion()
    }

    /** From any thread. The user has decided about the update of the time [created], compared with the version of the time [present]. */
    fun answer(id: String, created: String, present: String?, use: Boolean) = host.post {
        val run = run
        val update = run?.update
        val asked = Node.question
        if (run == null || update == null || asked == null || asked.id != id || asked.created != created || asked.present != present) return@post
        if (use) {
            run.accepted = true
            decide(run)
        } else {
            refuse(run, update, Obstacle.DECLINED)
        }
        // The screens do not show the question any more. It is still open if something could not be stored.
        Node.questions.incrementAndGet()
    }

    /** From any thread. The user has chosen something else for the network. */
    fun choiceChanged(id: String) = host.post {
        val run = run?.takeIf { it.network.id == id && it.next == null } ?: return@post
        val stored = (store.load(id) as? Loaded.Found)?.network?.takeIf(run.network::sameVersion) ?: return@post
        run.network = stored
        begin(run)
        decide(run)
    }

    /** The update as a network. [checked] is null before it was examined. */
    private fun version(present: Network, update: UpdateEvent.Update, checked: CheckResult.Valid?) = Network(
        present.id, present.name, update.config, update.keys, update.pki,
        notAfter = checked?.notAfter.orEmpty(), allTraffic = checked?.let(::isFullTunnel) == true,
        routes = checked?.let { v -> tunRoutes(v.networks, v.routes).map { it.toString() } }.orEmpty(),
        dnsServers = checked?.dns?.servers.orEmpty(), created = update.created, deviceName = checked?.deviceName,
        addresses = checked?.addresses, agreed = if (present.agreed == null) null else checked?.agreement(),
    )

    private companion object {
        const val CONFIRM_MS = 120_000L
        const val STORE_AFTER_MS = 60_000L
    }
}
