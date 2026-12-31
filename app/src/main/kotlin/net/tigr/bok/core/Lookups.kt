package net.tigr.bok.core

/** What the user has agreed to about names when the network was stored. The DNS servers are stored apart from it. */
data class Agreement(
    /** Null if names were switched off in the configuration. */
    val zone: String?,
    val hosts: List<FixedName>,
    val searchDomains: List<String>,
    val matchDomains: List<String>,
)

fun CheckResult.Valid.agreement() =
    Agreement(names?.zone, names?.hosts.orEmpty(), dns?.searchDomains.orEmpty(), dns?.matchDomains.orEmpty())

/** Why the node answers no lookups. */
enum class LookupsOff {
    /** Names are switched off in the configuration. */
    NO_NAMES,

    /** The network was stored by a version without names, and the user has to be asked first. */
    NOT_AGREED,

    /** The configuration leaves no address that could be used as DNS server. */
    NO_SERVERS,

    /** The network below has a fixed provider for Private DNS. Android then resolves nothing if a VPN sets a DNS server. */
    PROVIDER,
}

/**
 * Null if the node answers lookups. [agreed] is null for a network that was stored by a version without names. Its names are used
 * without a question only if they cannot take over anything else.
 */
fun lookupsOff(checked: CheckResult.Valid, agreed: Agreement?, provider: Boolean): LookupsOff? {
    val names = checked.names ?: return LookupsOff.NO_NAMES
    return when {
        // The service refuses such a network before.
        agreed != null && (agreed.zone != names.zone || agreed.hosts != names.hosts) -> LookupsOff.NOT_AGREED
        agreed == null && !(names.zone == DEFAULT_ZONE && names.hosts.isEmpty() && checked.dns == null) -> LookupsOff.NOT_AGREED
        names.servers.isEmpty() -> LookupsOff.NO_SERVERS
        provider -> LookupsOff.PROVIDER
        else -> null
    }
}

/** Whether names of public websites can end in [zone]. The user is then asked about it separately. */
fun isPublicZone(zone: String): Boolean = zone != DEFAULT_ZONE && zone != "internal" && zone != "home.arpa" && !zone.endsWith(".home.arpa")

private const val DEFAULT_ZONE = "bok"
