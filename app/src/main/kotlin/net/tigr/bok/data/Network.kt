package net.tigr.bok.data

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
) {
    /** The CA certificates in [pki], or null if only [config] has them. */
    val ca: String? get() = pki?.let { JSONObject(it).optString("ca") }?.takeIf { it.isNotBlank() }

    fun withExcludedApps(apps: Set<String>) =
        Network(id, name, config, keys, pki, notAfter, allTraffic, routes, dnsServers, apps, created, renewedBy, deviceName, addresses)

    fun summary() = Summary(id, name, notAfter, allTraffic, routes, dnsServers, excludedApps)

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
        .toString()

    // No secrets in logs or messages.
    override fun toString() = "Network($id)"

    companion object {
        fun fromJson(id: String, text: String): Network {
            val o = JSONObject(text)
            fun texts(name: String) = o.getJSONArray(name).let { a -> (0 until a.length()).map { a.getString(it) } }
            fun textOrNull(name: String) = if (o.isNull(name)) null else o.getString(name)
            return Network(
                id = id,
                name = o.getString("name"),
                config = o.getString("config"),
                keys = o.getString("keys"),
                pki = textOrNull("pki"),
                notAfter = o.getString("not_after"),
                allTraffic = o.getBoolean("all_traffic"),
                routes = texts("routes"),
                dnsServers = texts("dns_servers"),
                excludedApps = texts("excluded_apps").toSet(),
                created = textOrNull("created"),
                renewedBy = textOrNull("renewed_by"),
                deviceName = textOrNull("device_name"),
                addresses = if (o.isNull("addresses")) null else texts("addresses"),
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
)
