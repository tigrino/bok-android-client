package io.github.tigrino.bok

import android.content.Context
import androidx.annotation.StringRes
import io.github.tigrino.bok.core.CheckResult

/** Introduces the text of the library, which may be technical. */
fun CheckResult.Invalid.explain(context: Context): String = context.getString(title) + ": " + error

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
