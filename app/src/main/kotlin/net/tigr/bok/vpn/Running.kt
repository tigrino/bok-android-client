package net.tigr.bok.vpn

import net.tigr.bok.core.LookupsOff
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** The connection as it was made. The stored settings can be newer. */
data class Running(
    /** Null while no network is connected. */
    val id: String? = null,
    /** Why the node answers no lookups, or null if it does. */
    val off: LookupsOff? = null,
    /** The names that the node answers end in it. Null if it answers none. */
    val zone: String? = null,
    val excludedApps: Set<String> = emptySet(),
    /** Differs after a list of names was stored. */
    val lists: Int = 0,
    /** Differs after an update has changed the stored network. */
    val settings: Int = 0,
    /** Differs after a question about an update has come or gone. */
    val question: Int = 0,
    /** Android blocks everything that does not go through the VPN. */
    val lockdown: Boolean = false,
) {
    fun toJson(): String = JSONObject()
        .put("id", id ?: JSONObject.NULL)
        .put("lookups", off == null)
        .put("off", off?.name ?: JSONObject.NULL)
        .put("zone", zone ?: JSONObject.NULL)
        .put("excluded_apps", JSONArray(excludedApps.sorted()))
        .put("lists", lists)
        .put("settings", settings)
        .put("question", question)
        .put("lockdown", lockdown)
        .toString()

    companion object {
        fun parse(text: String): Running = try {
            val o = JSONObject(text)
            val apps = o.getJSONArray("excluded_apps")
            Running(
                id = if (o.isNull("id")) null else o.getString("id"),
                off = if (o.isNull("off")) null else LookupsOff.valueOf(o.getString("off")),
                zone = if (o.isNull("zone")) null else o.getString("zone"),
                excludedApps = (0 until apps.length()).map(apps::getString).toSet(),
                lists = o.getInt("lists"),
                settings = o.getInt("settings"),
                question = o.getInt("question"),
                lockdown = o.has("lockdown") && o.getBoolean("lockdown"),
            )
        } catch (e: JSONException) {
            Running()
        } catch (e: IllegalArgumentException) {
            Running()
        } catch (e: StackOverflowError) {
            Running()
        }
    }
}
