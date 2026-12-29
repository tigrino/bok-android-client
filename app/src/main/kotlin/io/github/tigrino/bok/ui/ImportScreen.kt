package io.github.tigrino.bok.ui

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import io.github.tigrino.bok.R
import io.github.tigrino.bok.core.CheckResult
import io.github.tigrino.bok.core.isFullTunnel
import io.github.tigrino.bok.core.network
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ImportScreen(model: MainViewModel, back: () -> Unit) {
    SecureScreen()
    val form = model.form
    val scroll = rememberScrollState()
    // The result and the button to save appear below the fields. The second key matters,
    // because the end moves when they are laid out.
    LaunchedEffect(model.checked, scroll.maxValue) {
        if (model.checked != null) scroll.animateScrollTo(scroll.maxValue)
    }
    Page(stringResource(R.string.import_title), back) { inner ->
        Column(
            Modifier.fillMaxSize().padding(inner).imePadding().verticalScroll(scroll).padding(16.dp),
            Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(
                form.name, { model.edit(form.copy(name = it)) }, Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.field_name)) }, singleLine = true,
            )
            FileField(R.string.field_config, form.config) { model.edit(model.form.copy(config = it)) }
            FileField(R.string.field_keys, form.keys, secret = true) { model.edit(model.form.copy(keys = it)) }
            Text(stringResource(R.string.files_hint), style = MaterialTheme.typography.bodySmall)
            Text(stringResource(R.string.field_pki_hint))
            FileField(R.string.field_ca, form.ca) { model.edit(model.form.copy(ca = it)) }
            FileField(R.string.field_cert, form.cert) { model.edit(model.form.copy(cert = it)) }
            FileField(R.string.field_key, form.key, secret = true) { model.edit(model.form.copy(key = it)) }

            if (form.tooLarge) Text(stringResource(R.string.input_too_large), color = MaterialTheme.colorScheme.error)
            when (val result = model.checked) {
                null -> Button({ model.check() }, enabled = form.complete && !model.checking) {
                    Text(stringResource(if (model.checking) R.string.checking else R.string.check))
                }
                is CheckResult.Invalid -> {
                    Text(
                        stringResource(errorTitle(result.code)),
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.titleMedium,
                    )
                    Text(result.error)
                }
                is CheckResult.Valid -> {
                    Text(stringResource(R.string.check_ok), style = MaterialTheme.typography.titleMedium)
                    val addresses = result.networks.joinToString { "${it.address}/${it.length}" }
                    Text(stringResource(R.string.check_summary, result.deviceName, addresses, result.notAfter.take(10)))
                    result.warnings.forEach { Text(it) }
                    val routes = (result.networks.map { it.network() } + result.routes).distinct()
                    Text(stringResource(R.string.check_routes, routes.joinToString { "${it.address}/${it.length}" }))
                    val allTraffic = isFullTunnel(result.networks + result.routes)
                    val servers = result.dns?.servers.orEmpty()
                    if (allTraffic) {
                        Confirmation(stringResource(R.string.all_traffic), model.trafficConfirmed) { model.trafficConfirmed = it }
                        Text(stringResource(R.string.all_traffic_hint), style = MaterialTheme.typography.bodySmall)
                        if (servers.isEmpty()) Text(stringResource(R.string.names_outside), color = MaterialTheme.colorScheme.error)
                    }
                    if (servers.isNotEmpty()) {
                        Confirmation(stringResource(R.string.all_names, servers.joinToString()), model.dnsConfirmed) { model.dnsConfirmed = it }
                    }
                    val confirmed = (!allTraffic || model.trafficConfirmed) && (servers.isEmpty() || model.dnsConfirmed)
                    Button({ model.saveImport(back) }, enabled = confirmed) { Text(stringResource(R.string.save)) }
                }
            }
        }
    }
}

@Composable
private fun Confirmation(text: String, checked: Boolean, change: (Boolean) -> Unit) =
    Row(Modifier.toggleable(checked, role = Role.Checkbox, onValueChange = change), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, null, Modifier.padding(12.dp))
        Text(text)
    }

@StringRes
private fun errorTitle(code: String) = when (code) {
    "config" -> R.string.code_config
    "keys" -> R.string.code_keys
    "ca" -> R.string.code_ca
    "cert" -> R.string.code_cert
    "key" -> R.string.code_key
    "cert_expired" -> R.string.code_cert_expired
    "cert_not_yet_valid" -> R.string.code_cert_not_yet_valid
    else -> R.string.error_internal
}

/** A text that can be pasted or read from a file. */
@Composable
private fun FileField(@StringRes label: Int, value: String, secret: Boolean = false, change: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentChange by rememberUpdatedState(change)
    val open = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) scope.launch {
            val problem = try {
                val text = withContext(Dispatchers.IO) { readText(context, uri) }
                if (text != null) currentChange(text)
                if (text == null) R.string.file_too_large else null
            } catch (e: IOException) {
                R.string.file_unreadable
            } catch (e: SecurityException) {
                R.string.file_unreadable
            }
            if (problem != null) Toast.makeText(context, problem, Toast.LENGTH_LONG).show()
        }
    }
    OutlinedTextField(
        value, change, Modifier.fillMaxWidth(),
        label = { Text(stringResource(label)) },
        trailingIcon = { TextButton({ open.launch("*/*") }) { Text(stringResource(R.string.open_file)) } },
        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        maxLines = 6,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        // Keeps keyboards from learning the content.
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
    )
}

/** Returns null if the file is larger than any real configuration. */
private fun readText(context: Context, uri: Uri): String? {
    val limit = ImportForm.MAX_BYTES
    val stream = context.contentResolver.openInputStream(uri) ?: throw IOException()
    val data = ByteArray(limit + 1)
    var length = 0
    stream.use {
        while (length < data.size) {
            val n = it.read(data, length, data.size - length)
            if (n < 0) break
            length += n
        }
    }
    return if (length > limit) null else data.decodeToString(0, length)
}
