package net.tigr.bok.core

import java.time.Instant
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

data class Dns(val servers: List<String>, val searchDomains: List<String>, val matchDomains: List<String>)

/** A name that the configuration itself gives to addresses. */
data class FixedName(val name: String, val addresses: List<String>)

/** What the network does with names. All names that end in [zone] lead into it. */
data class Names(
    val zone: String,
    /** The DNS servers to set if the node answers lookups. Without any, it cannot. */
    val servers: List<String>,
    /** The search domains to set if the node answers lookups. */
    val searchDomains: List<String>,
    val hosts: List<FixedName>,
)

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
        /** Null if names are switched off in the configuration. */
        val names: Names? = null,
        /** The fingerprint of the certificate of this device. */
        val fingerprint: String? = null,
        /** Null if the library does not report them. */
        val groups: Groups? = null,
        /** Whether the settings let the node fetch updates of the network. Null if the library does not report it. */
        val updates: Boolean? = null,
    ) : CheckResult {
        /** The addresses of the device as texts, with their length. */
        val addresses get() = networks.map { "${it.address}/${it.length}" }
    }

    data class Invalid(val code: String, val error: String) : CheckResult

    companion object {
        private val CODES =
            setOf("config", "keys", "ca", "cert", "key", "cert_expired", "cert_not_yet_valid", "internal")

        fun parse(text: String): CheckResult = try {
            if (text.length > MAX_ANSWER) throw JSONException("too long")
            val o = JSONObject(text)
            if (o.has("error")) {
                Invalid((o.opt("code") as? String)?.takeIf { it in CODES } ?: "internal", clean(o.text("error")))
            } else {
                val certificate = o.getJSONObject("certificate")
                Valid(
                    networks = o.getJSONArray("networks").limit(MAX_NETWORKS).texts().map { it.toPrefix() }
                        .ifEmpty { throw JSONException("no network") },
                    routes = o.listOrNull("unsafe_routes").limit(MAX_ROUTES).objects().map { it.text("route").toPrefix() },
                    mtu = (o.get("mtu") as? Int)?.takeIf { it > 0 } ?: throw JSONException("mtu is not a positive number"),
                    deviceName = clean(certificate.text("name")),
                    notAfter = certificate.text("not_after").also(::requireTime),
                    dns = o.objectOrNull("dns")?.let {
                        Dns(
                            it.listOrNull("servers").limit(MAX_DNS).texts().map(::address),
                            it.listOrNull("search_domains").limit(MAX_DNS).texts().map(::clean),
                            it.listOrNull("match_domains").limit(MAX_DNS).texts().map(::clean),
                        )
                    },
                    warnings = o.listOrNull("warnings").limit(MAX_WARNINGS).texts().map(::clean),
                    names = o.objectOrNull("names")?.let(::names),
                    fingerprint = certificate.textOrNull("fingerprint")?.let(::clean),
                    groups = groups(certificate),
                    updates = o.opt("updates") as? Boolean,
                )
            }
        } catch (e: JSONException) {
            unexpected()
        } catch (e: StackOverflowError) {
            // Android's parser has no limit for nested values.
            unexpected()
        }

        private fun names(o: JSONObject) = Names(
            // More than one zone would be more than the user is asked about.
            zone = o.getJSONArray("zones").limit(1).texts().singleOrNull()?.let(::dnsName) ?: throw JSONException("no zone"),
            servers = o.listOrNull("servers").limit(MAX_DNS).texts().map(::address),
            // The zone, and then those of the configuration.
            searchDomains = o.listOrNull("search_domains").limit(1 + MAX_DNS).texts().map(::clean),
            hosts = o.listOrNull("hosts").limit(MAX_FIXED).objects().map {
                FixedName(
                    it.getJSONArray("names").limit(1).texts().singleOrNull()?.let(::dnsName) ?: throw JSONException("no name"),
                    it.getJSONArray("addrs").limit(MAX_DNS).texts().map(::address),
                )
            },
        )

        private fun unexpected() = Invalid("internal", "unexpected answer of the library")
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
                        name = p.textOrNull("name")?.let(::clean),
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
        } catch (e: StackOverflowError) {
            STOPPED
        }

        private val STATES = setOf("stopped", "starting", "running", "stopping")
    }
}

/** The number of the interface in the answer of [BokCore.version], or null. */
fun interfaceOf(version: String): Int? = number(version, "interface")

/** The version of the formats for joining in the answer of [BokCore.version], or null. */
fun enrollOf(version: String): Int? = number(version, "enroll")

/** The version of the format of invitations in the answer of [BokCore.version], or null. */
fun inviteOf(version: String): Int? = number(version, "invite")

/** The version of the functions for names in the answer of [BokCore.version], or null. */
fun namesOf(version: String): Int? = number(version, "names")

/** The version of the functions for updates in the answer of [BokCore.version], or null. */
fun updateOf(version: String): Int? = number(version, "update")

private fun number(version: String, name: String): Int? = try {
    JSONObject(version).opt(name) as? Int
} catch (e: JSONException) {
    null
}

private const val MAX_ANSWER = 256 shl 10
private const val MAX_SHOWN = 500

// Far more than real networks have. They keep a hostile configuration from blocking the app.
private const val MAX_NETWORKS = 100
private const val MAX_ROUTES = 1000
private const val MAX_DNS = 16
private const val MAX_WARNINGS = 100
private const val MAX_FIXED = 256

private fun JSONArray?.limit(most: Int): JSONArray? =
    if (this != null && length() > most) throw JSONException("too many entries") else this

internal fun requireTime(text: String) {
    if (expiry(text, Instant.EPOCH) == Expiry.UNKNOWN) throw JSONException("not a time")
}

/** An address of a server in canonical form. */
private fun address(text: String): String =
    canonicalAddress(text) ?: throw JSONException("not an address")

internal fun canonicalAddress(text: String): String? = (Prefix.parse("$text/128") ?: Prefix.parse("$text/32"))?.address

private fun dnsName(text: String): String = text.takeIf(::isDnsName) ?: throw JSONException("not a DNS name")

private val LABEL = Regex("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")

/**
 * Whether the text is a DNS name as the library writes it. Such a name can become part of a link. If its last label had only digits, it
 * could be an address.
 */
internal fun isDnsName(text: String): Boolean {
    if (text.length > 253) return false
    val labels = text.split('.')
    return labels.all(LABEL::matches) && labels.last().any { it !in '0'..'9' }
}

/**
 * The library can quote a configuration that nobody trusts yet. Line breaks and invisible
 * characters could make its texts look like those of the app.
 */
internal fun clean(text: String): String = buildString {
    var i = 0
    while (i < text.length && length < MAX_SHOWN) {
        val c = text.codePointAt(i)
        i += Character.charCount(c)
        when (Character.getType(c).toByte()) {
            Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
            Character.SURROGATE, Character.UNASSIGNED -> append(' ')
            else -> if (length + Character.charCount(c) <= MAX_SHOWN) appendCodePoint(c) else return@buildString
        }
    }
}

// The getters of org.json convert numbers to texts and differ between Android and the version
// used in tests, therefore these strict ones.

internal fun JSONObject.text(name: String): String = textOrNull(name) ?: throw JSONException("$name is missing")

private fun JSONObject.textOrNull(name: String): String? =
    if (isNull(name)) null else get(name) as? String ?: throw JSONException("$name is not a text")

private fun JSONObject.listOrNull(name: String): JSONArray? = if (isNull(name)) null else getJSONArray(name)

private fun JSONObject.objectOrNull(name: String): JSONObject? = if (isNull(name)) null else getJSONObject(name)

private fun JSONArray?.texts(): List<String> = if (this == null) emptyList() else
    (0 until length()).map { get(it) as? String ?: throw JSONException("not a text") }

private fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }

private fun String.toPrefix() = Prefix.parse(this) ?: throw JSONException("not a prefix")
