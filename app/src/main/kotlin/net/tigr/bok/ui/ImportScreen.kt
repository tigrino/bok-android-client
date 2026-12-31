package net.tigr.bok.ui

import android.content.ActivityNotFoundException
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.tigr.bok.R
import net.tigr.bok.core.CheckResult
import net.tigr.bok.core.Fetch
import net.tigr.bok.title

@Composable
fun ImportScreen(model: MainViewModel, home: () -> Unit, back: () -> Unit) {
    SecureScreen()
    val form = model.form
    val scroll = rememberScrollState()
    var saveError by remember(model.checked) { mutableStateOf<Int?>(null) }
    var shown by remember(model.checked) { mutableStateOf(false) }
    // The result and the button to save appear below the fields. The second key matters,
    // because the end moves when they are laid out. Later changes, such as more groups, must not move the page.
    LaunchedEffect(model.checked, scroll.maxValue) {
        if (model.checked == null || shown) return@LaunchedEffect
        withFrameNanos {}
        scroll.animateScrollTo(scroll.maxValue)
        shown = true
    }
    Page(stringResource(R.string.import_title), back) { inner ->
        Column(
            Modifier.fillMaxSize().padding(inner).imePadding().verticalScroll(scroll).padding(16.dp),
            Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(
                form.name, { model.edit(model.form.copy(name = it)) }, Modifier.fillMaxWidth(),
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
            if (!form.complete && !form.tooLarge) Text(stringResource(R.string.required))
            Button({ model.check() }, enabled = form.complete && !model.checking) {
                Text(stringResource(if (model.checking) R.string.checking else R.string.check))
            }
            val checked = model.checked
            if (checked != null) CheckedResult(checked)
            if (checked?.result is CheckResult.Valid) {
                Button(
                    { model.saveImport { error -> if (error == null) home() else saveError = error } },
                    enabled = checked.confirmed && !model.saving,
                ) { Text(stringResource(R.string.save)) }
                saveError?.let { ErrorText(stringResource(it)) }
            }
        }
    }
}

/**
 * Everything that a configuration takes over, or why it is refused. With [confirm], the user has to confirm
 * the most important statements one by one. A zone that can contain public websites is always one of them. [fetch] is the choice of the
 * user that applies to the network.
 */
@Composable
fun CheckedResult(checked: Checked, confirm: Boolean = true, fetch: Fetch = Fetch.AUTOMATIC) {
    val result = when (val r = checked.result) {
        is CheckResult.Invalid -> {
            Text(
                stringResource(r.title), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.titleMedium,
            )
            Text(r.error)
            return
        }
        is CheckResult.Valid -> r
    }
    Text(
        stringResource(R.string.check_ok), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.titleMedium,
    )
    Text(stringResource(R.string.check_summary, result.deviceName, result.addresses.joinToString(), localDate(result.notAfter)))
    result.groups?.let { OwnGroups(it) }
    result.warnings.forEach { Text(it) }
    val takeover = checked.takeover ?: return
    Text(stringResource(R.string.carries, takeover.routes.joinToString()))
    val allTraffic = takeover.allTraffic
    if (allTraffic) {
        Statement(confirm, stringResource(R.string.all_traffic), checked.trafficConfirmed) { checked.trafficConfirmed = it }
        Text(stringResource(R.string.all_traffic_hint), style = MaterialTheme.typography.bodySmall)
    }
    NamesStatements(checked, result, confirm)
    DnsWarning(allTraffic && takeover.dnsServers.isEmpty(), takeover.dnsOutside)
    if (result.updates == true && fetch == Fetch.AUTOMATIC) Text(stringResource(R.string.fetches))
}

@Composable
fun Statement(confirm: Boolean, text: String, checked: Boolean, change: (Boolean) -> Unit) =
    if (confirm) Confirmation(text, checked, change) else Text(text, style = MaterialTheme.typography.titleSmall)

@Composable
fun Confirmation(text: String, checked: Boolean, change: (Boolean) -> Unit) =
    Row(Modifier.toggleable(checked, role = Role.Checkbox, onValueChange = change), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, null, Modifier.padding(12.dp))
        Text(text)
    }

/** Returns a function that lets the user choose a file, and gives its text to [change]. [noApp] is the text if that is not possible. */
@Composable
fun rememberTextFile(@StringRes noApp: Int, change: (String) -> Unit): () -> Unit {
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
            } catch (e: RuntimeException) {
                // Whatever the app that offers the file throws.
                R.string.file_unreadable
            }
            if (problem != null) Toast.makeText(context, problem, Toast.LENGTH_LONG).show()
        }
    }
    return {
        try {
            open.launch("*/*")
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, noApp, Toast.LENGTH_LONG).show()
        }
    }
}

/** A text that can be pasted or read from a file. */
@Composable
fun FileField(@StringRes label: Int, value: String, secret: Boolean = false, change: (String) -> Unit) {
    val pick = rememberTextFile(R.string.no_file_app, change)
    OutlinedTextField(
        value, change, Modifier.fillMaxWidth(),
        label = { Text(stringResource(label)) },
        trailingIcon = {
            val description = stringResource(R.string.open_file_for, stringResource(label))
            TextButton(pick, Modifier.semantics { contentDescription = description }) {
                Text(stringResource(R.string.open_file))
            }
        },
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
