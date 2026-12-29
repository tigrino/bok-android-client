package io.github.tigrino.bok.core

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

data class Dns(val servers: List<String>, val searchDomains: List<String>, val matchDomains: List<String>)

/** Result of the check of a network, before anything is started. */
sealed interface CheckResult {
    data class Valid(
        val networks: List<Prefix>,
        val routes: List<Prefix>,
        val mtu: Int,
        val deviceName: String,
        val notAfter: String,
        val dns: Dns?,
        val warnings: List<String>,
    ) : CheckResult

    data class Invalid(val code: String, val error: String) : CheckResult

    companion object {
        private val CODES =
            setOf("config", "keys", "ca", "cert", "key", "cert_expired", "cert_not_yet_valid", "internal")

        fun parse(text: String): CheckResult = try {
            val o = JSONObject(text)
            if (o.has("error")) {
                Invalid((o.opt("code") as? String)?.takeIf { it in CODES } ?: "internal", o.text("error"))
            } else {
                val certificate = o.getJSONObject("certificate")
                Valid(
                    networks = o.getJSONArray("networks").texts().map { it.toPrefix() }
                        .ifEmpty { throw JSONException("no network") },
                    routes = o.listOrNull("unsafe_routes").objects().map { it.text("route").toPrefix() },
                    mtu = o.get("mtu") as? Int ?: throw JSONException("mtu is not a number"),
                    deviceName = certificate.text("name"),
                    notAfter = certificate.text("not_after"),
                    dns = o.objectOrNull("dns")?.let {
                        Dns(
                            it.listOrNull("servers").texts(),
                            it.listOrNull("search_domains").texts(),
                            it.listOrNull("match_domains").texts(),
                        )
                    },
                    warnings = o.listOrNull("warnings").texts(),
                )
            }
        } catch (e: JSONException) {
            Invalid("internal", "unexpected answer of the library")
        }
    }
}

data class Peer(
    /** Null during the first handshake. */
    val name: String?,
    val addresses: List<String>,
    val remote: String?,
    val relayed: Boolean,
    val pending: Boolean,
    val lighthouse: Boolean,
)

data class NodeStatus(val state: String, val peers: List<Peer>, val droppedForTime: Long) {
    val lighthouseReached: Boolean get() = peers.any { it.lighthouse && !it.pending }

    companion object {
        val STOPPED = NodeStatus("stopped", emptyList(), 0)

        fun parse(text: String): NodeStatus = try {
            val o = JSONObject(text)
            NodeStatus(
                state = o.text("state").also { if (it !in STATES) throw JSONException("unknown state") },
                peers = o.listOrNull("peers").objects().map { p ->
                    Peer(
                        name = p.textOrNull("name"),
                        addresses = p.listOrNull("vpn_addrs").texts(),
                        remote = p.textOrNull("remote"),
                        relayed = (p.listOrNull("relays")?.length() ?: 0) > 0,
                        pending = p.optBoolean("pending"),
                        lighthouse = p.optBoolean("lighthouse"),
                    )
                },
                droppedForTime = o.objectOrNull("bok")?.objectOrNull("counters")?.optLong("bok.drop.time") ?: 0,
            )
        } catch (e: JSONException) {
            STOPPED
        }

        private val STATES = setOf("stopped", "starting", "running", "stopping")
    }
}

/** The number of the interface in the answer of [BokCore.version], or null. */
fun interfaceOf(version: String): Int? = try {
    JSONObject(version).opt("interface") as? Int
} catch (e: JSONException) {
    null
}

// The getters of org.json convert numbers to texts and differ between Android and the version
// used in tests, therefore these strict ones.

private fun JSONObject.text(name: String): String = textOrNull(name) ?: throw JSONException("$name is missing")

private fun JSONObject.textOrNull(name: String): String? =
    if (isNull(name)) null else get(name) as? String ?: throw JSONException("$name is not a text")

private fun JSONObject.listOrNull(name: String): JSONArray? = if (isNull(name)) null else getJSONArray(name)

private fun JSONObject.objectOrNull(name: String): JSONObject? = if (isNull(name)) null else getJSONObject(name)

private fun JSONArray?.texts(): List<String> = if (this == null) emptyList() else
    (0 until length()).map { get(it) as? String ?: throw JSONException("not a text") }

private fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }

private fun String.toPrefix() = Prefix.parse(this) ?: throw JSONException("not a prefix")
