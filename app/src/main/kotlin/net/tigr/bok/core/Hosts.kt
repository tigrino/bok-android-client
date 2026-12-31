package net.tigr.bok.core

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * A device of the network, or a fixed name if [certificate] is null. [names] has at most one entry today, the complete name. [groups] is
 * null if they are not known.
 */
data class Host(
    val names: List<String>,
    val certificate: String?,
    val addresses: List<String>,
    val problem: String?,
    val groups: Groups? = null,
)

/** The devices from the answer of the library. */
sealed interface HostList {
    data class Hosts(val zone: String?, val hosts: List<Host>) : HostList
    data class Failed(val code: String) : HostList

    companion object {
        private const val MAX_HOSTS = 2000
        private const val MAX_ENTRIES = 16

        /** Long lists are cut and strange entries left out: one odd certificate must not hide all others. */
        fun parse(text: String): HostList = try {
            val o = JSONObject(text)
            if (o.has("error")) Failed(clean(o.optString("code", "internal")))
            else Hosts(o.optJSONArray("zones").texts(1).firstOrNull(), o.getJSONArray("hosts").objects().mapNotNull(::host))
        } catch (e: JSONException) {
            Failed("internal")
        } catch (e: StackOverflowError) {
            // Android's parser has no limit for nested values.
            Failed("internal")
        }

        private fun host(o: JSONObject): Host? {
            val certificate = (o.opt("certificate") as? String)?.let(::clean)
            val names = o.optJSONArray("names").texts(MAX_ENTRIES).filter(::isDnsName)
            if (certificate == null && names.isEmpty()) return null
            val addresses = o.optJSONArray("addrs").texts(MAX_ENTRIES).mapNotNull(::canonicalAddress)
            return Host(names, certificate, addresses, (o.opt("problem") as? String)?.let(::clean), certificate?.let { groups(o) })
        }

        private fun JSONArray?.texts(limit: Int): List<String> =
            if (this == null) emptyList() else (0 until minOf(length(), limit)).mapNotNull { opt(it) as? String }

        private fun JSONArray.objects(): List<JSONObject> = (0 until minOf(length(), MAX_HOSTS)).mapNotNull { optJSONObject(it) }
    }
}

/** The list as the library wants it back at the next start. [node] is the fingerprint of the certificate that it belongs to. */
data class StoredNames(val node: String, val text: String) {
    companion object {
        /** The text without any list. */
        const val NONE = "boknames1:AA"
    }
}

/** Reading more could need more memory than the process of the VPN has. Names go on working, only the stored list stays old. */
private const val MAX_ANSWER_WITH_LIST = 4 shl 20

/** Reads only the two fields, so that nothing in the list of devices can prevent that it is kept. */
fun storedNames(answer: String): StoredNames? = if (answer.length > MAX_ANSWER_WITH_LIST) null else try {
    val o = JSONObject(answer)
    val node = o.opt("node") as? String
    val text = o.opt("stored") as? String
    if (node.isNullOrEmpty() || text.isNullOrEmpty()) null else StoredNames(node, text)
} catch (e: JSONException) {
    null
} catch (e: StackOverflowError) {
    null
}
