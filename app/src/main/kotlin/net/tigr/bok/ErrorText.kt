package net.tigr.bok

import android.content.Context
import androidx.annotation.StringRes
import net.tigr.bok.core.CheckResult
import net.tigr.bok.core.ReplyResult
import net.tigr.bok.core.RequestResult

/** Introduces the text of the library, which may be technical. */
fun CheckResult.Invalid.explain(context: Context): String = context.getString(title) + ": " + error

fun RequestResult.Failed.explain(context: Context): String =
    if (code == "name") context.getString(R.string.device_name_refused) else internalError(context, error)

fun ReplyResult.Failed.explain(context: Context, renewal: Boolean): String = when (code) {
    "format" -> context.getString(R.string.reply_format)
    "version" -> context.getString(R.string.reply_version)
    "other_device" -> context.getString(R.string.reply_other_device)
    "other_ca" -> context.getString(if (renewal) R.string.reply_other_network else R.string.reply_signature)
    "ca" -> context.getString(R.string.reply_ca)
    else -> internalError(context, error)
}

/** Not for the code password_needed, which is no error. */
fun ReplyResult.Failed.explainInvitation(context: Context): String = when (code) {
    "format" -> context.getString(R.string.invitation_format)
    "version" -> context.getString(R.string.reply_version)
    "not_encrypted" -> context.getString(R.string.invitation_open)
    "password_wrong" -> context.getString(R.string.invitation_password_wrong)
    "other_ca" -> context.getString(R.string.invitation_signature)
    else -> internalError(context, error)
}

private fun internalError(context: Context, error: String) = context.getString(R.string.error_internal_details, error)

@get:StringRes
val CheckResult.Invalid.title: Int
    get() = when (code) {
        "config" -> R.string.code_config
        "keys" -> R.string.code_keys
        "ca" -> R.string.code_ca
        "cert" -> R.string.code_cert
        "key" -> R.string.code_key
        "cert_expired" -> R.string.code_cert_expired
        "cert_not_yet_valid" -> R.string.code_cert_not_yet_valid
        else -> R.string.error_internal
    }
