package net.tigr.bok.data

import net.tigr.bok.core.Action
import net.tigr.bok.core.Agreement
import net.tigr.bok.core.Change
import net.tigr.bok.core.Fetch
import net.tigr.bok.core.FixedName
import net.tigr.bok.core.Obstacle
import net.tigr.bok.core.Part
import net.tigr.bok.core.Report
import net.tigr.bok.core.Step
import net.tigr.bok.core.Version
import net.tigr.bok.core.requireTime
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * A Bok network with everything that is needed to connect. [keys] and [pki] are secret, and
 * [config] can be, because an imported configuration may contain a private key.
 *
 * The administrator can send updates (section 15 of doc/DESIGN.md). While it is not sure that one works, the version before it is kept in
 * [other]. This object is always the version in use. Name, [excludedApps], [renewedBy], [fetch], [seen], [report] and [changedAt] belong to
 * the network, everything else to the version.
 */
class Network(
    val id: String,
    val name: String,
    val config: String,
    val keys: String,
    /** JSON with ca, cert and key as the library expects it, or null if [config] has them. */
    val pki: String?,
    val notAfter: String,
    val allTraffic: Boolean,
    val routes: List<String>,
    val dnsServers: List<String>,
    val excludedApps: Set<String> = emptySet(),
    /** The time in the reply that this network comes from, null after an import. */
    val created: String? = null,
    /** The code of the request that this network comes from, null after an import. */
    val renewedBy: String? = null,
    /** The name in the certificate, null for networks that were stored before this field existed. */
    val deviceName: String? = null,
    /** The VPN addresses in the certificate with their length, null like [deviceName]. */
    val addresses: List<String>? = null,
    /** Null for networks that were stored by a version without names. */
    val agreed: Agreement? = null,
    val fetch: Fetch = Fetch.AUTOMATIC,
    /** The greatest time of an update that needs no further attention. Null: the same as [created]. */
    val seen: String? = null,
    val report: Report? = null,
    /** When an update has changed something last, in milliseconds since 1970. */
    val changedAt: Map<Part, Long> = emptyMap(),
    /** The other version during a [change]. */
    val other: Network? = null,
    val change: Change? = null,
) {
    /** The CA certificates in [pki], or null if only [config] has them. */
    val ca: String? get() = pki?.let { JSONObject(it).optString("ca") }?.takeIf { it.isNotBlank() }

    /** Everything of the version is that of [version], everything else can be given. */
    private fun with(
        version: Network = this, excludedApps: Set<String> = this.excludedApps, agreed: Agreement? = version.agreed, fetch: Fetch = this.fetch,
        seen: String? = this.seen, report: Report? = this.report, changedAt: Map<Part, Long> = this.changedAt,
        other: Network? = this.other, change: Change? = this.change,
    ) = Network(
        id, name, version.config, version.keys, version.pki, version.notAfter, version.allTraffic, version.routes, version.dnsServers,
        excludedApps, version.created, renewedBy, version.deviceName, version.addresses, agreed, fetch, seen, report, changedAt, other, change,
    )

    fun withExcludedApps(apps: Set<String>) = with(excludedApps = apps)
    fun withAgreement(agreement: Agreement) = with(agreed = agreement)
    fun withFetch(choice: Fetch) = with(fetch = choice)
    fun withReport(report: Report?, seen: String? = this.seen) = with(report = report, seen = seen)

    fun sameVersion(other: Network) = created == other.created && config == other.config && keys == other.keys && pki == other.pki

    /** Uses the version in [update] and keeps the present one. Not while the version of an earlier update runs and is not confirmed. */
    fun take(update: Network, parts: Set<Part>): Network =
        with(version = update, seen = update.created, other = plain(), change = Change(parts = parts))

    /** The network after a step of its [change]. [now] is in milliseconds since 1970. */
    fun after(step: Step, now: Long): Network {
        val before = change ?: return this
        val old = other ?: return this
        val update = if (before.running == Version.NEW) this else old
        val told = step.obstacle?.let { why -> update.created?.let { Report(why, it) } } ?: report
        return when (step.action) {
            Action.NONE, Action.CONFIRM -> with(report = told, change = step.change)
            Action.SWITCH -> with(version = old, report = told, other = plain(), change = step.change)
            Action.FINISH -> with(report = null, changedAt = changedAt + before.parts.associateWith { now }, other = null, change = null)
            Action.GIVE_UP -> with(report = told, other = null, change = null)
        }
    }

    /** Only the version, to be kept as [other]. */
    private fun plain() = Network(
        id, name, config, keys, pki, notAfter, allTraffic, routes, dnsServers, created = created, deviceName = deviceName, addresses = addresses,
        agreed = agreed,
    )

    /** [pki] without the private key, for a check of the names. */
    val publicPki: String? get() = pki?.let { JSONObject(it).apply { remove("key") }.toString() }

    fun summary() =
        Summary(id, name, notAfter, allTraffic, routes, dnsServers, excludedApps, addresses, agreed, created, fetch, report, changedAt)

    fun toJson(): String = json().toString()

    private fun json(): JSONObject = JSONObject()
        .put("name", name)
        .put("config", config)
        .put("keys", keys)
        .put("pki", pki ?: JSONObject.NULL)
        .put("not_after", notAfter)
        .put("all_traffic", allTraffic)
        .put("routes", JSONArray(routes))
        .put("dns_servers", JSONArray(dnsServers))
        .put("excluded_apps", JSONArray(excludedApps.sorted()))
        .put("created", created ?: JSONObject.NULL)
        .put("renewed_by", renewedBy ?: JSONObject.NULL)
        .put("device_name", deviceName ?: JSONObject.NULL)
        .put("addresses", addresses?.let { JSONArray(it) } ?: JSONObject.NULL)
        .put("names", agreed?.let(::json) ?: JSONObject.NULL)
        .put("updates", fetch.name.lowercase())
        .put("seen", seen ?: JSONObject.NULL)
        .put("report", report?.let { JSONObject().put("why", it.why.word).put("created", it.created) } ?: JSONObject.NULL)
        .put("changed", JSONObject().apply { changedAt.forEach { (part, at) -> put(word(part), at) } })
        .put("other", other?.json() ?: JSONObject.NULL)
        .put("change", change?.let(::json) ?: JSONObject.NULL)

    // No secrets in logs or messages.
    override fun toString() = "Network($id)"

    companion object {
        private fun json(agreed: Agreement) = JSONObject()
            .put("zone", agreed.zone ?: JSONObject.NULL)
            .put("hosts", JSONArray(agreed.hosts.map { JSONObject().put("name", it.name).put("addrs", JSONArray(it.addresses)) }))
            .put("search_domains", JSONArray(agreed.searchDomains))
            .put("match_domains", JSONArray(agreed.matchDomains))

        private fun word(part: Part) = part.name.lowercase()

        private fun json(change: Change) = JSONObject()
            .put("running", change.running.name.lowercase())
            .put("step", change.step)
            .put("waited", change.waited)
            .put("failures", change.failures)
            .put("resting_since", change.restingSince ?: JSONObject.NULL)
            .put("parts", JSONArray(change.parts.map(::word)))

        // Everything about updates is less important than the version in use, so what cannot be read counts as missing.
        private fun <T> orNull(read: () -> T?): T? = try {
            read()
        } catch (e: JSONException) {
            null
        }

        private fun number(value: Any?): Long? = (value as? Int)?.toLong() ?: value as? Long

        private fun report(o: JSONObject): Report? {
            val why = Obstacle.entries.find { it.word == o.opt("why") } ?: return null
            return Report(why, (o.opt("created") as? String ?: return null).also(::requireTime))
        }

        private fun change(o: JSONObject): Change? {
            val running = Version.entries.find { it.name.lowercase() == o.opt("running") } ?: return null
            val step = number(o.opt("step"))?.takeIf { it in Change.WAITING_MS.indices } ?: return null
            val waited = number(o.opt("waited"))?.takeIf { it >= 0 } ?: return null
            val failures = number(o.opt("failures"))?.takeIf { it in 0..Change.MAX_FAILURES } ?: return null
            val resting = if (o.isNull("resting_since")) null else number(o.opt("resting_since")) ?: return null
            if (resting != null && running == Version.NEW) return null
            val parts = o.optJSONArray("parts")?.let { a -> (0 until a.length()).map(a::opt) }.orEmpty()
            return Change(running, step.toInt(), waited, failures.toInt(), resting, Part.entries.filter { word(it) in parts }.toSet())
        }

        private fun agreement(o: JSONObject): Agreement {
            val hosts = o.getJSONArray("hosts")
            return Agreement(
                zone = if (o.isNull("zone")) null else o.getString("zone"),
                hosts = (0 until hosts.length()).map { hosts.getJSONObject(it) }.map { FixedName(it.getString("name"), it.list("addrs")) },
                searchDomains = o.list("search_domains"),
                matchDomains = o.list("match_domains"),
            )
        }

        private fun JSONObject.list(name: String) = getJSONArray(name).let { a -> (0 until a.length()).map { a.getString(it) } }

        fun fromJson(id: String, text: String): Network = fromJson(id, JSONObject(text), true)

        private fun fromJson(id: String, o: JSONObject, outer: Boolean): Network {
            fun textOrNull(name: String) = if (o.isNull(name)) null else o.getString(name)
            val change = if (outer) orNull { o.optJSONObject("change")?.let(::change) } else null
            val other = if (change == null) null else orNull { o.optJSONObject("other")?.let { fromJson(id, it, false) } }
            return Network(
                id = id,
                name = o.getString("name"),
                config = o.getString("config"),
                keys = o.getString("keys"),
                pki = textOrNull("pki"),
                notAfter = o.getString("not_after"),
                allTraffic = o.getBoolean("all_traffic"),
                routes = o.list("routes"),
                dnsServers = o.list("dns_servers"),
                excludedApps = o.list("excluded_apps").toSet(),
                created = textOrNull("created"),
                renewedBy = textOrNull("renewed_by"),
                deviceName = textOrNull("device_name"),
                addresses = if (o.isNull("addresses")) null else o.list("addresses"),
                agreed = if (o.isNull("names")) null else agreement(o.getJSONObject("names")),
                fetch = Fetch.entries.find { it.name.lowercase() == o.opt("updates") } ?: Fetch.AUTOMATIC,
                seen = orNull { (o.opt("seen") as? String)?.also(::requireTime) },
                report = orNull { o.optJSONObject("report")?.let(::report) },
                changedAt = o.optJSONObject("changed").let { at ->
                    Part.entries.mapNotNull { part -> number(at?.opt(word(part)))?.let { part to it } }.toMap()
                },
                other = other,
                change = change.takeIf { other != null },
            )
        }

        /** Combines PEM texts for the library. Blank ones are left to the configuration. */
        fun pki(ca: String, cert: String, key: String): String? {
            val given = mapOf("ca" to ca, "cert" to cert, "key" to key).filterValues { it.isNotBlank() }
            return if (given.isEmpty()) null else JSONObject(given).toString()
        }
    }
}

/** What the screens need. It contains no secret. */
data class Summary(
    val id: String,
    val name: String,
    val notAfter: String,
    val allTraffic: Boolean,
    val routes: List<String>,
    val dnsServers: List<String>,
    val excludedApps: Set<String>,
    val addresses: List<String>? = null,
    val agreed: Agreement? = null,
    val created: String? = null,
    val fetch: Fetch = Fetch.AUTOMATIC,
    val report: Report? = null,
    val changedAt: Map<Part, Long> = emptyMap(),
)
