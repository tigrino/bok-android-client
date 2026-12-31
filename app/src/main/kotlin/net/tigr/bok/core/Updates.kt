package net.tigr.bok.core

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** What an update of a network can change besides the settings that need a question. */
enum class Part { LIGHTHOUSES, CA }

/** Answer of [BokCore.updateWait]. */
sealed interface UpdateEvent {
    /** A lighthouse has answered with the settings of the node that runs. */
    data object Reached : UpdateEvent

    /** New settings that the library has checked. [config], [keys] and [pki] contain secrets. */
    class Update(val created: String, val changed: Set<Part>, val config: String, val keys: String, val pki: String) : UpdateEvent {
        override fun toString() = "Update($created)"
    }

    /** An event of a later version, or a text that makes no sense. */
    data object Unknown : UpdateEvent

    companion object {
        fun parse(text: String): UpdateEvent = try {
            if (text.length > MAX_ANSWER) throw JSONException("too long")
            val o = JSONObject(text)
            when (o.opt("event")) {
                "reached" -> Reached
                "update" -> Update(
                    created = o.filled("created").also(::requireTime),
                    changed = parts(o.opt("changed") as? JSONArray),
                    config = o.filled("config"),
                    keys = o.filled("keys"),
                    pki = completePki(o),
                )
                else -> Unknown
            }
        } catch (e: JSONException) {
            Unknown
        } catch (e: StackOverflowError) {
            // Android's parser has no limit for nested values.
            Unknown
        }

        private fun parts(list: JSONArray?): Set<Part> = (0 until (list?.length() ?: 0)).mapNotNull {
            when (list?.opt(it)) {
                "lighthouses" -> Part.LIGHTHOUSES
                "ca" -> Part.CA
                else -> null
            }
        }.toSet()

        // The library allows 64 KiB for a package. JSON can make a text up to six times longer.
        private const val MAX_ANSWER = 512 shl 10
    }
}
