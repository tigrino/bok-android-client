package net.tigr.bok.core

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** The same thing in the version in use and in an update. */
data class Both<T>(val present: T, val next: T)

/** What the user has to decide about before an update is used. Null means that it stays the same. See section 15.3 of doc/DESIGN.md. */
data class Differences(
    val allTraffic: Both<Boolean>? = null,
    val routes: Both<List<String>>? = null,
    val dns: Both<Dns?>? = null,
    /** Null in a pair: names are switched off. */
    val zone: Both<String?>? = null,
    val searchDomains: Both<List<String>>? = null,
) {
    val none: Boolean get() = this == Differences()

    fun toJson(): JSONObject {
        fun <T> JSONObject.pair(name: String, pair: Both<T>?, json: (T) -> Any?) = put(
            name,
            pair?.let { JSONObject().put("present", json(it.present) ?: JSONObject.NULL).put("next", json(it.next) ?: JSONObject.NULL) }
                ?: JSONObject.NULL,
        )
        return JSONObject()
            .pair("all_traffic", allTraffic) { it }
            .pair("routes", routes) { JSONArray(it) }
            .pair("dns", dns) { dns ->
                dns?.let {
                    JSONObject().put("servers", JSONArray(it.servers)).put("search_domains", JSONArray(it.searchDomains))
                        .put("match_domains", JSONArray(it.matchDomains))
                }
            }
            .pair("zone", zone) { it }
            .pair("search_domains", searchDomains) { JSONArray(it) }
    }

    companion object {
        /** Reads the result of [toJson]. */
        fun fromJson(o: JSONObject): Differences {
            fun <T> pair(name: String, read: (JSONObject, String) -> T): Both<T>? =
                if (o.isNull(name)) null else o.getJSONObject(name).let { Both(read(it, "present"), read(it, "next")) }
            fun texts(o: JSONObject, name: String): List<String> = o.getJSONArray(name).let { a -> (0 until a.length()).map(a::getString) }
            return Differences(
                allTraffic = pair("all_traffic", JSONObject::getBoolean),
                routes = pair("routes", ::texts),
                dns = pair("dns") { both, name ->
                    if (both.isNull(name)) null else both.getJSONObject(name).let {
                        Dns(texts(it, "servers"), texts(it, "search_domains"), texts(it, "match_domains"))
                    }
                },
                zone = pair("zone") { both, name -> if (both.isNull(name)) null else both.getString(name) },
                searchDomains = pair("search_domains", ::texts),
            )
        }
    }
}

fun differences(present: CheckResult.Valid, next: CheckResult.Valid): Differences {
    // The order never counts.
    fun <T, K> both(value: (CheckResult.Valid) -> T, key: (T) -> K): Both<T>? =
        Both(value(present), value(next)).takeIf { key(it.present) != key(it.next) }
    return Differences(
        allTraffic = both(::isFullTunnel) { it },
        routes = both({ v -> tunRoutes(v.networks, v.routes).map { it.toString() } }) { it.toSet() },
        dns = both({ it.dns }) { dns -> dns?.let { listOf(it.servers.toSet(), it.searchDomains.toSet(), it.matchDomains.toSet()) } },
        zone = both({ it.names?.zone }) { it },
        searchDomains = both({ it.names?.searchDomains.orEmpty() }) { it.toSet() },
    )
}

/** An update that waits for the decision of the user. [created] and [present] are the times of both versions. */
data class UpdateQuestion(val id: String, val created: String, val present: String?, val differences: Differences) {
    fun toJson(): String = JSONObject().put("id", id).put("created", created).put("present", present ?: JSONObject.NULL)
        .put("differences", differences.toJson()).toString()

    companion object {
        fun parse(text: String?): UpdateQuestion? = try {
            text?.let { JSONObject(it) }?.let { o ->
                UpdateQuestion(
                    o.getString("id"), o.getString("created"), if (o.isNull("present")) null else o.getString("present"),
                    Differences.fromJson(o.getJSONObject("differences")),
                )
            }
        } catch (e: JSONException) {
            null
        }
    }
}
