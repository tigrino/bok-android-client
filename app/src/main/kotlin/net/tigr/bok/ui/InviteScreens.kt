package net.tigr.bok.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import net.tigr.bok.R
import net.tigr.bok.core.CheckResult
import net.tigr.bok.core.Fetch

/** The ways to a new network. */
@Composable
fun JoinChoiceScreen(open: (String) -> Unit, back: () -> Unit) = FormPage(stringResource(R.string.join_network), back) {
    Choice(R.string.scan_invitation, R.string.scan_invitation_hint, first = true) { open("invite") }
    Choice(R.string.create_a_request, R.string.create_a_request_hint, first = false) { open("ask") }
    TextButton({ open("import") }) { Text(stringResource(R.string.add_network)) }
}

@Composable
private fun Choice(@StringRes title: Int, @StringRes text: Int, first: Boolean, action: () -> Unit) {
    val colors = if (first) CardDefaults.cardColors(MaterialTheme.colorScheme.primaryContainer) else CardDefaults.cardColors()
    Card(action, Modifier.fillMaxWidth(), colors = colors) {
        Column(Modifier.padding(20.dp), Arrangement.spacedBy(4.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(text))
        }
    }
}

/** From the scanner to the stored network. */
@Composable
fun InviteScreen(model: MainViewModel, connect: (String) -> Unit, home: () -> Unit, back: () -> Unit) {
    SecureScreen()
    val context = LocalContext.current
    val inviting = model.inviting
    val done = inviting.done
    LaunchedEffect(Unit) { inviting.enter() }
    val updated = stringResource(R.string.invitation_updated, done?.name.orEmpty())
    LaunchedEffect(done) {
        if (done == null) return@LaunchedEffect
        if (done.added) connect(done.id) else Toast.makeText(context, updated, Toast.LENGTH_LONG).show()
        home()
    }
    FormPage(stringResource(if (inviting.step == Inviting.Step.SCAN) R.string.scan_invitation else R.string.join_network), back) {
        when (inviting.step) {
            Inviting.Step.SCAN -> if (done == null) ScanFields(inviting)
            Inviting.Step.PASSWORD -> PasswordFields(inviting)
            Inviting.Step.RESULT -> ResultFields(inviting)
        }
    }
}

@Composable
private fun ScanFields(inviting: Inviting) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    fun isAllowed() = context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    val hasCamera = remember { context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) }
    var allowed by remember { mutableStateOf(isAllowed()) }
    var broken by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        allowed = it
        inviting.cameraAsked = true
    }
    LaunchedEffect(Unit) { if (hasCamera && !allowed && !inviting.cameraAsked) ask.launch(Manifest.permission.CAMERA) }
    // The user can come back from Android's settings, or from an app that has used the camera.
    LifecycleResumeEffect(Unit) {
        allowed = isAllowed()
        broken = false
        onPauseOrDispose { }
    }
    when {
        !hasCamera -> Text(stringResource(R.string.camera_missing))
        broken -> {
            Text(stringResource(R.string.camera_missing))
            Button({ broken = false }) { Text(stringResource(R.string.try_again)) }
        }
        allowed && !inviting.scanning -> Unit
        allowed -> {
            Text(stringResource(R.string.scan_hint))
            // Visible as a whole, also in landscape.
            val side = (LocalConfiguration.current.screenHeightDp - 200).coerceIn(200, 560)
            QrScanner(
                Modifier.widthIn(max = side.dp).fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(16.dp)),
                inviting::scanned,
            ) { broken = true }
        }
        inviting.cameraAsked -> {
            Text(stringResource(R.string.camera_refused))
            Button({
                // Android does not ask again after a second refusal.
                if (activity?.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) == true) {
                    ask.launch(Manifest.permission.CAMERA)
                } else try {
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                    )
                } catch (e: ActivityNotFoundException) {
                    Toast.makeText(context, R.string.camera_refused, Toast.LENGTH_LONG).show()
                }
            }) { Text(stringResource(R.string.camera_allow)) }
        }
    }
    inviting.progress?.let { (found, count) ->
        Text(stringResource(R.string.scan_progress, found, count))
        LinearProgressIndicator({ found.toFloat() / count }, Modifier.fillMaxWidth())
    }
    if (inviting.busy) Announced(R.string.checking)
    inviting.error?.let { ErrorText(it) }
    if (hasCamera && allowed && !broken && !inviting.scanning && !inviting.busy) {
        Button({ inviting.scanAgain() }) { Text(stringResource(R.string.scan_again)) }
    }
    val chooseFile = rememberTextFile(R.string.no_file_app_invitation, inviting::readFile)
    OutlinedButton({ inviting.stopScanning(); chooseFile() }, enabled = !inviting.busy) { Text(stringResource(R.string.open_invitation_file)) }
    Text(stringResource(R.string.invitation_origin), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun PasswordFields(inviting: Inviting) {
    Announced(R.string.invitation_password_hint)
    OutlinedTextField(
        inviting.password, inviting::typePassword, Modifier.fillMaxWidth(), enabled = !inviting.busy,
        label = { Text(stringResource(R.string.invitation_password)) },
        textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
        singleLine = true,
        // Keeps keyboards from learning the content.
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false, keyboardType = KeyboardType.Password,
        ),
    )
    if (inviting.password.any { it.code > 127 }) ErrorText(stringResource(R.string.code_letters))
    Text(stringResource(R.string.invitation_password_origin), style = MaterialTheme.typography.bodySmall)
    inviting.error?.let { ErrorText(it) }
    Button({ inviting.open() }, enabled = inviting.password.isNotBlank() && !inviting.busy) {
        Text(stringResource(if (inviting.busy) R.string.checking else R.string.continue_))
    }
}

@Composable
private fun ResultFields(inviting: Inviting) {
    val opened = inviting.opened ?: return
    val checked = inviting.checked
    if (checked == null) {
        Announced(R.string.checking)
        return
    }
    val target = inviting.target
    val update = target?.network
    val title = when {
        update != null -> stringResource(R.string.invitation_update_question, update.name)
        opened.network.isBlank() -> stringResource(R.string.invitation_join_unnamed)
        else -> stringResource(R.string.invitation_join_question, opened.network.trim())
    }
    if (checked.result is CheckResult.Valid) {
        Text(title, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.headlineSmall)
    }
    CheckedResult(checked, confirm = false, fetch = update?.stored?.fetch ?: Fetch.AUTOMATIC)
    if (checked.result !is CheckResult.Valid) {
        Button({ inviting.checkAgain() }, enabled = !inviting.busy) { Text(stringResource(R.string.check_again)) }
        OutlinedButton({ inviting.scanAgain() }) { Text(stringResource(R.string.scan_again)) }
        return
    }
    if (inviting.known.isNotEmpty()) {
        Text(stringResource(R.string.invitation_known), style = MaterialTheme.typography.titleSmall)
        Column {
            for (network in inviting.known) Option(stringResource(R.string.invitation_update, network.name), update?.id == network.id) {
                inviting.choose(Inviting.Target(network))
            }
            Option(stringResource(R.string.invitation_add), target != null && update == null) { inviting.choose(Inviting.Target(null)) }
        }
    }
    if (inviting.incomparable) Text(stringResource(R.string.invitation_incomparable))
    if (target != null && update == null && inviting.askName) {
        inviting.takenName?.let { ErrorText(stringResource(R.string.invitation_same_name, it)) }
        OutlinedTextField(
            inviting.name, { inviting.name = it }, Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.field_network_name)) }, singleLine = true,
        )
        if (inviting.name.isNotBlank() && inviting.inUse(inviting.name)) ErrorText(stringResource(R.string.name_in_use))
    }
    val result = checked.result
    if (inviting.otherDevice && update != null) {
        val unknown = stringResource(R.string.unknown)
        ErrorText(stringResource(
            R.string.invitation_other_device, result.deviceName, result.addresses.joinToString(),
            update.deviceName ?: unknown, update.addresses?.joinToString() ?: unknown,
        ))
        Text(stringResource(R.string.invitation_other_device_hint), style = MaterialTheme.typography.bodySmall)
    }
    if (inviting.older) ErrorText(
        stringResource(R.string.invitation_older, localTime(opened.created), localTime(update?.created.orEmpty()))
    )
    if (inviting.otherDevice || inviting.older) {
        Confirmation(stringResource(R.string.invitation_replace_anyway), inviting.replaceConfirmed) { inviting.replaceConfirmed = it }
    }
    if (target != null) inviting.disconnected?.let { Text(stringResource(R.string.invitation_disconnects, it)) }
    Text(stringResource(R.string.invitation_origin), style = MaterialTheme.typography.bodySmall)
    inviting.error?.let { ErrorText(it) }
    Button({ inviting.join() }, Modifier.fillMaxWidth(), enabled = inviting.complete && !inviting.busy) {
        Text(stringResource(if (update != null) R.string.update else R.string.join))
    }
}

@Composable
private fun Option(text: String, selected: Boolean, select: () -> Unit) =
    Row(Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = select), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, null, Modifier.padding(12.dp))
        Text(text)
    }
