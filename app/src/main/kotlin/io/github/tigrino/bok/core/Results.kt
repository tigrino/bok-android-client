package io.github.tigrino.bok.core

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** An address with the length of its prefix. */
data class Prefix(val address: String, val length: Int) {
    companion object {
        fun parse(text: String): Prefix? {
            val length = text.substringAfter('/', "").toIntOrNull() ?: return null
            val address = text.substringBefore('/')
            val highest = if (':' in address) 128 else 32
            return if (address.isNotEmpty() && length in 0..highest) Prefix(address, length) else null
        }
    }
}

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

    /** [code] is one of the codes of the library. Unknown ones count as "internal". */
    data class Invalid(val code: String, val error: String) : CheckResult

    companion object {
        fun parse(text: String): CheckResult = try {
            val o = JSONObject(text)
            if (o.has("error")) {
                Invalid(o.optString("code", "internal"), o.getString("error"))
            } else {
                val certificate = o.getJSONObject("certificate")
                Valid(
                    networks = o.optJSONArray("networks").texts().map { it.toPrefix() },
                    routes = o.optJSONArray("unsafe_routes").objects().map { it.getString("route").toPrefix() },
                    mtu = o.getInt("mtu"),
                    deviceName = certificate.getString("name"),
                    notAfter = certificate.getString("not_after"),
                    dns = o.optJSONObject("dns")?.let {
                        Dns(
                            it.optJSONArray("servers").texts(),
                            it.optJSONArray("search_domains").texts(),
                            it.optJSONArray("match_domains").texts(),
                        )
                    },
                    warnings = o.optJSONArray("warnings").texts(),
                )
            }
        } catch (e: JSONException) {
            Invalid("internal", "unexpected answer of the library")
        }
    }
}

data class Peer(
    /** Null while the first handshake is in progress. */
    val name: String?,
    val addresses: List<String>,
    val remote: String?,
    val relayed: Boolean,
    val pending: Boolean,
    val lighthouse: Boolean,
)

data class NodeStatus(val state: String, val peers: List<Peer>, val droppedForTime: Long) {
    val lighthouseReached get() = peers.any { it.lighthouse && !it.pending }

    companion object {
        val STOPPED = NodeStatus("stopped", emptyList(), 0)

        fun parse(text: String): NodeStatus = try {
            val o = JSONObject(text)
            NodeStatus(
                state = o.getString("state"),
                peers = o.optJSONArray("peers").objects().map { p ->
                    Peer(
                        name = p.textOrNull("name"),
                        addresses = p.optJSONArray("vpn_addrs").texts(),
                        remote = p.textOrNull("remote"),
                        relayed = (p.optJSONArray("relays")?.length() ?: 0) > 0,
                        pending = p.optBoolean("pending"),
                        lighthouse = p.optBoolean("lighthouse"),
                    )
                },
                droppedForTime = o.optJSONObject("bok")?.optJSONObject("counters")?.optLong("bok.drop.time") ?: 0,
            )
        } catch (e: JSONException) {
            STOPPED
        }
    }
}

private fun JSONArray?.texts(): List<String> =
    if (this == null) emptyList() else (0 until length()).map { getString(it) }

private fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }

private fun JSONObject.textOrNull(name: String): String? = if (isNull(name)) null else getString(name)

private fun String.toPrefix() = Prefix.parse(this) ?: throw JSONException("not a prefix")
