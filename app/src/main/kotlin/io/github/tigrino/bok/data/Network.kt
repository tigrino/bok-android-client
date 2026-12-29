package io.github.tigrino.bok.data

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
    val ownDns: Boolean,
    val excludedApps: Set<String> = emptySet(),
) {
    fun withExcludedApps(apps: Set<String>) =
        Network(id, name, config, keys, pki, notAfter, allTraffic, ownDns, apps)

    fun summary() = Summary(id, name, notAfter, allTraffic, ownDns, excludedApps)

    fun toJson(): String = JSONObject()
        .put("name", name)
        .put("config", config)
        .put("keys", keys)
        .put("pki", pki ?: JSONObject.NULL)
        .put("not_after", notAfter)
        .put("all_traffic", allTraffic)
        .put("own_dns", ownDns)
        .put("excluded_apps", JSONArray(excludedApps.sorted()))
        .toString()

    // No secrets in logs or messages.
    override fun toString() = "Network($id)"

    companion object {
        fun fromJson(id: String, text: String): Network {
            val o = JSONObject(text)
            val apps = o.getJSONArray("excluded_apps")
            return Network(
                id = id,
                name = o.getString("name"),
                config = o.getString("config"),
                keys = o.getString("keys"),
                pki = if (o.isNull("pki")) null else o.getString("pki"),
                notAfter = o.getString("not_after"),
                allTraffic = o.getBoolean("all_traffic"),
                ownDns = o.getBoolean("own_dns"),
                excludedApps = (0 until apps.length()).map { apps.getString(it) }.toSet(),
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
    val ownDns: Boolean,
    val excludedApps: Set<String>,
)
