package net.tigr.bok.core

import org.json.JSONException
import org.json.JSONObject

/** Answer of [BokCore.enrollRequest]. */
sealed interface RequestResult {
    /** [state] contains private keys. */
    data class Created(val request: String, val check: String, val state: String) : RequestResult {
        override fun toString() = "Created"
    }

    data class Failed(val code: String, val error: String) : RequestResult

    companion object {
        private val CODES = setOf("name", "key", "internal")

        fun parse(text: String): RequestResult = read<RequestResult>(text, CODES, { code, error -> Failed(code, error) }) { o ->
            Created(o.filled("request"), o.filled("check"), o.filled("state"))
        }
    }
}

/** Answer of [BokCore.enrollOpen] and [BokCore.inviteOpen]. */
sealed interface ReplyResult {
    /**
     * If [known] is false, nothing here can be trusted before the user has compared [caCheck].
     * [config], [keys] and [pki] are the input for [BokCore.check], and contain secrets.
     */
    data class Opened(
        val network: String,
        val caCheck: String,
        val known: Boolean,
        val created: String,
        val config: String,
        val keys: String,
        val pki: String,
    ) : ReplyResult {
        override fun toString() = "Opened"
    }

    data class Failed(val code: String, val error: String) : ReplyResult

    companion object {
        private val CODES = setOf("format", "version", "other_device", "other_ca", "ca", "internal")

        private val INVITATION_CODES =
            setOf("format", "version", "not_encrypted", "password_needed", "password_wrong", "other_ca", "ca", "internal")

        fun parse(text: String): ReplyResult = parse(text, CODES)
        fun parseInvitation(text: String): ReplyResult = parse(text, INVITATION_CODES)

        private fun parse(text: String, codes: Set<String>): ReplyResult = read<ReplyResult>(text, codes, { code, error -> Failed(code, error) }) { o ->
            Opened(
                network = clean(o.text("network")),
                caCheck = o.filled("ca_check"),
                known = o.opt("known") as? Boolean ?: throw JSONException("known is not a boolean"),
                created = o.filled("created").also(::requireTime),
                config = o.filled("config"),
                keys = o.filled("keys"),
                pki = completePki(o),
            )
        }
    }
}

private fun <T> read(
    text: String, codes: Set<String>, failed: (code: String, error: String) -> T, result: (JSONObject) -> T,
): T = try {
    if (text.length > MAX_ANSWER) throw JSONException("too long")
    val o = JSONObject(text)
    if (o.has("error")) {
        failed((o.opt("code") as? String)?.takeIf { it in codes } ?: "internal", clean(o.text("error")))
    } else {
        result(o)
    }
} catch (e: JSONException) {
    failed("internal", UNEXPECTED)
} catch (e: StackOverflowError) {
    // Android's parser has no limit for nested values.
    failed("internal", UNEXPECTED)
}

/** More than the library returns for a reply of 64 KiB. */
private const val MAX_ANSWER = 512 shl 10
private const val UNEXPECTED = "unexpected answer of the library"

internal fun JSONObject.filled(name: String): String =
    text(name).ifEmpty { throw JSONException("$name is empty") }

/** The field "pki" as text. All three PEM texts have to be there. */
internal fun completePki(o: JSONObject): String = o.getJSONObject("pki").also { pki ->
    for (name in listOf("ca", "cert", "key")) {
        if (pki.text(name).isBlank()) throw JSONException("$name is blank")
    }
}.toString()

/** Compares a code that the user has typed. It tolerates everything that cannot be a mistake in the code. */
fun sameCheck(typed: String, expected: String): Boolean {
    val code = plainCode(typed)
    return code.length == 16 && code == plainCode(expected)
}

private fun plainCode(text: String): String = text.filterNot { it.isWhitespace() || it == '-' }.uppercase()
    .replace('O', '0').replace('I', '1').replace('L', '1')
