package net.tigr.bok.core

import org.json.JSONArray
import org.json.JSONObject

/** The groups in a certificate. [cut] says that they are not exactly what the certificate contains. */
data class Groups(val names: List<String>, val cut: Boolean)

private const val MAX_GROUPS = 256

/** Reads the groups of the certificate that [o] describes, or null if they are not known. They are only shown, so odd ones refuse nothing. */
internal fun groups(o: JSONObject): Groups? {
    val list = o.opt("groups") as? JSONArray ?: return null
    val texts = (0 until minOf(list.length(), MAX_GROUPS)).mapNotNull { list.opt(it) as? String }
    val names = texts.map(::clean)
    return Groups(names, cut = o.opt("groups_cut") != false || texts.size < list.length() || names != texts)
}
