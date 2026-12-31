package net.tigr.bok.data

import net.tigr.bok.core.Agreement
import net.tigr.bok.core.FixedName
import org.json.JSONArray
import org.json.JSONObject

/**
 * A Bok network with everything that is needed to connect. [keys] and [pki] are secret, and
 * [config] can be, because an imported configuration may contain a private key.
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
) {
    /** The CA certificates in [pki], or null if only [config] has them. */
    val ca: String? get() = pki?.let { JSONObject(it).optString("ca") }?.takeIf { it.isNotBlank() }

    fun withExcludedApps(apps: Set<String>) =
        Network(id, name, config, keys, pki, notAfter, allTraffic, routes, dnsServers, apps, created, renewedBy, deviceName, addresses, agreed)

    fun withAgreement(agreement: Agreement) =
        Network(id, name, config, keys, pki, notAfter, allTraffic, routes, dnsServers, excludedApps, created, renewedBy, deviceName, addresses, agreement)

    /** [pki] without the private key, for a check of the names. */
    val publicPki: String? get() = pki?.let { JSONObject(it).apply { remove("key") }.toString() }

    fun summary() = Summary(id, name, notAfter, allTraffic, routes, dnsServers, excludedApps, addresses, agreed)

    fun toJson(): String = JSONObject()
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
        .toString()

    // No secrets in logs or messages.
    override fun toString() = "Network($id)"

    companion object {
        private fun json(agreed: Agreement) = JSONObject()
            .put("zone", agreed.zone ?: JSONObject.NULL)
            .put("hosts", JSONArray(agreed.hosts.map { JSONObject().put("name", it.name).put("addrs", JSONArray(it.addresses)) }))
            .put("search_domains", JSONArray(agreed.searchDomains))
            .put("match_domains", JSONArray(agreed.matchDomains))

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

        fun fromJson(id: String, text: String): Network {
            val o = JSONObject(text)
            fun textOrNull(name: String) = if (o.isNull(name)) null else o.getString(name)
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
)
