package net.tigr.bok.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import net.tigr.bok.R
import net.tigr.bok.core.CheckResult
import net.tigr.bok.core.Fetch
import net.tigr.bok.core.sameCheck
import net.tigr.bok.data.Request

@Composable
fun FormPage(title: String, back: () -> Unit, content: @Composable ColumnScope.() -> Unit) = Page(title, back) { inner ->
    Column(
        Modifier.fillMaxSize().padding(inner).imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
        Arrangement.spacedBy(12.dp), content = content,
    )
}

/** Asks for the name of the device and creates a request, for a new network if [renewalOf] is null. */
@Composable
fun JoinScreen(model: MainViewModel, renewalOf: String?, joinNew: () -> Unit, open: (String) -> Unit, back: () -> Unit) {
    SecureScreen()
    val joining = model.joining
    var asking by remember { mutableStateOf(false) }
    LaunchedEffect(renewalOf) { joining.prepare(renewalOf) }
    LaunchedEffect(joining.created) { joining.created?.let(open) }
    val requests = model.requests
    // One that cannot be read at the moment could be replaced, too.
    val replaces = requests != null && (requests.unavailable > 0 ||
        requests.requests.any { if (renewalOf == null) !it.renewal else it.id == renewalOf })
    if (asking) Question(R.string.replace_question, R.string.replace_hint, R.string.replace) { yes ->
        asking = false
        if (yes) joining.create(renewalOf)
    }
    FormPage(stringResource(if (renewalOf == null) R.string.join_network else R.string.renew), back) {
        val blocked = joining.blocked
        if (blocked != null) {
            ErrorText(stringResource(blocked))
            if (blocked == R.string.renewal_without_ca) Button(joinNew) { Text(stringResource(R.string.join_network)) }
            return@FormPage
        }
        Text(stringResource(if (renewalOf == null) R.string.join_hint else R.string.renewal_hint))
        OutlinedTextField(
            joining.deviceName.orEmpty(), { joining.deviceName = it }, Modifier.fillMaxWidth(), enabled = !joining.busy,
            label = { Text(stringResource(R.string.field_device_name)) }, singleLine = true,
        )
        Text(stringResource(R.string.device_name_hint), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.device_name_letters), style = MaterialTheme.typography.bodySmall)
        if (joining.nameUnknown) ErrorText(stringResource(R.string.device_name_unknown))
        Button({ if (replaces) asking = true else joining.create(renewalOf) }, enabled = requests != null && joining.deviceNameFits && !joining.busy) {
            Text(stringResource(if (joining.busy) R.string.checking else R.string.create_request))
        }
        joining.error?.let { ErrorText(it) }
    }
}

/** An open request, from showing it to the stored network. */
@Composable
fun OpenRequestScreen(model: MainViewModel, id: String, connect: (String) -> Unit, home: () -> Unit, back: () -> Unit) {
    SecureScreen()
    val joining = model.joining
    val ready = joining.ready
    val step = joining.step
    val request = joining.request
    LaunchedEffect(id) { joining.show(id) }
    when {
        ready != null -> ReadyPage(ready, { connect(ready.id); home() }, home)
        step != null && request != null -> ReplyPage(model, request, step, back)
        else -> RequestPage(joining, request, { model.discardRequest(id); home() }, back)
    }
}

@Composable
private fun RequestPage(joining: Joining, request: Request?, discard: () -> Unit, back: () -> Unit) {
    var discarding by remember { mutableStateOf(false) }
    if (discarding) Question(R.string.discard_question, R.string.discard_hint, R.string.discard) { yes ->
        discarding = false
        if (yes) discard()
    }
    val title = if (request?.renewal == true) R.string.renew else R.string.join_network
    FormPage(stringResource(title), back) {
        val blocked = joining.blocked
        if (blocked != null) {
            ErrorText(stringResource(blocked))
        } else if (request != null) {
            Text(stringResource(R.string.request_device, request.name))
            Text(stringResource(if (request.renewal) R.string.renewal_steps else R.string.request_steps))
            QrCode(request.request)
            ShareAndCopy(request.request)
            Text(stringResource(R.string.request_mail_hint), style = MaterialTheme.typography.bodySmall)
            DeviceCode(request.check)
            if (!request.renewal) CodeField(joining, request)
            Button({ joining.startReply() }) { Text(stringResource(R.string.open_reply)) }
            joining.error?.let { ErrorText(it) }
        }
        // If the network is only unavailable at the moment, the request must not be lost for it.
        if (blocked != R.string.error_unavailable && (blocked != null || request != null)) TextButton({ discarding = true }) {
            Text(stringResource(R.string.discard), color = MaterialTheme.colorScheme.error)
        }
    }
}

/** Both only with the request. Whoever could replace it on its way could replace the code in the same message. */
@Composable
private fun ShareAndCopy(request: String) {
    val context = LocalContext.current
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button({
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, request)
            context.startActivity(Intent.createChooser(send, null))
        }) { Text(stringResource(R.string.share)) }
        Button({ copy(context, request) }) { Text(stringResource(R.string.copy)) }
    }
}

private fun copy(context: Context, request: String) {
    val label = context.getString(R.string.request_label)
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, request))
    // Newer versions of Android show it themselves.
    if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
}

/** It can only be read out: no selection, no button to copy or share it. */
@Composable
private fun DeviceCode(code: String) {
    val label = stringResource(R.string.code_of_device)
    // Screen readers would otherwise try to pronounce it as words.
    val spoken = label + ": " + code.replace("-", "").toList().joinToString(" ")
    Text(label, style = MaterialTheme.typography.titleSmall)
    Text(
        code, Modifier.semantics { contentDescription = spoken },
        fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.headlineSmall,
    )
    Text(stringResource(R.string.code_of_device_hint), style = MaterialTheme.typography.bodySmall)
}

/** No paste: a code from a message is worth nothing. [Joining.typeCode] refuses what arrives in another way. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CodeField(joining: Joining, request: Request) {
    val typed = request.networkCode.orEmpty()
    OutlinedTextField(
        typed, joining::typeCode,
        Modifier.fillMaxWidth().filterTextContextMenuComponents { it.key != TextContextMenuKeys.PasteKey },
        label = { Text(stringResource(R.string.code_of_network)) },
        supportingText = { Text(stringResource(R.string.code_no_paste)) },
        textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
        singleLine = true,
        // Keeps keyboards from learning the content.
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false, keyboardType = KeyboardType.Password,
        ),
    )
    if (joining.codeRefused) ErrorText(stringResource(R.string.code_refused))
    if (typed.any { it.code > 127 }) ErrorText(stringResource(R.string.code_letters))
    if (sameCheck(typed, request.check)) ErrorText(stringResource(R.string.code_is_of_device))
    Text(stringResource(R.string.code_call), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun ReplyPage(model: MainViewModel, request: Request, step: Joining.Step, back: () -> Unit) {
    val joining = model.joining
    FormPage(stringResource(R.string.open_reply), back) {
        when (step) {
            Joining.Step.REPLY -> {
                Text(stringResource(R.string.reply_hint))
                FileField(R.string.field_reply, joining.reply, change = joining::typeReply)
                if (joining.reply.isNotEmpty() && !joining.busy) TextButton({ joining.typeReply("") }) { Text(stringResource(R.string.clear)) }
                val tooLarge = joining.replyTooLarge
                if (tooLarge) ErrorText(stringResource(R.string.reply_too_large))
                Button({ joining.open() }, enabled = joining.reply.isNotBlank() && !tooLarge && !joining.busy) {
                    Text(stringResource(if (joining.busy) R.string.checking else R.string.open_reply))
                }
            }
            Joining.Step.CODE -> {
                Announced(R.string.code_needed)
                CodeField(joining, request)
                if (joining.codeWrong) {
                    ErrorText(stringResource(R.string.code_wrong))
                    Text(stringResource(R.string.code_still_wrong))
                }
                Button({ joining.compareCode() }, enabled = !request.networkCode.isNullOrBlank() && !joining.busy) {
                    Text(stringResource(R.string.compare))
                }
            }
            Joining.Step.TIME -> {
                val time = joining.opened?.created.orEmpty()
                Text(stringResource(R.string.reply_older, localTime(time), localTime(joining.laterTime.orEmpty())))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button({ joining.discardReply() }) { Text(stringResource(R.string.no)) }
                    TextButton({ joining.useOlder() }) { Text(stringResource(R.string.reply_use_older)) }
                }
            }
            Joining.Step.RESULT -> ReplyResultFields(model, request)
        }
        joining.error?.let { ErrorText(it) }
    }
}

@Composable
private fun ReplyResultFields(model: MainViewModel, request: Request) {
    val joining = model.joining
    val opened = joining.opened ?: return
    val name = opened.network.trim()
    if (!request.renewal && name.isNotEmpty()) Text(stringResource(R.string.reply_network, name))
    Text(stringResource(R.string.reply_time, localTime(opened.created)))
    val checked = joining.checked
    if (checked == null) {
        Text(stringResource(R.string.checking))
        return
    }
    CheckedResult(checked, fetch = model.listing?.networks?.find { it.id == request.id }?.fetch ?: Fetch.AUTOMATIC)
    if (checked.result !is CheckResult.Valid) {
        Text(stringResource(R.string.reply_not_stored))
        Button({ joining.checkAgain() }, enabled = !joining.busy) { Text(stringResource(R.string.check_again)) }
        return
    }
    if (!request.renewal) {
        OutlinedTextField(
            joining.networkName, { joining.networkName = it }, Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.field_network_name)) }, singleLine = true,
        )
        val wanted = joining.networkName.trim()
        if (model.listing?.networks.orEmpty().any { it.name == wanted }) ErrorText(stringResource(R.string.same_name))
    }
    val complete = request.renewal || joining.networkName.isNotBlank()
    Button({ joining.save() }, enabled = checked.confirmed && complete && !joining.busy) { Text(stringResource(R.string.save)) }
}

/** A screen reader reads it when the step begins. */
@Composable
fun Announced(@StringRes text: Int) =
    Text(stringResource(text), Modifier.semantics { liveRegion = LiveRegionMode.Polite })

@Composable
private fun ReadyPage(ready: Joining.Ready, switchOn: () -> Unit, home: () -> Unit) {
    FormPage(stringResource(if (ready.renewal) R.string.renew else R.string.join_network), home) {
        if (ready.renewal) {
            Announced(R.string.renewed)
        } else {
            Text(stringResource(R.string.ready, ready.name), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            Button(switchOn) { Text(stringResource(R.string.switch_on)) }
        }
        TextButton(home) { Text(stringResource(R.string.done)) }
    }
}

@Composable
private fun QrCode(text: String) {
    val image = remember(text) { qrCode(text) }
    // It has to be visible as a whole, also on a phone in landscape below the title.
    val height = (LocalConfiguration.current.screenHeightDp - 140).coerceIn(160, 400)
    Image(
        image, stringResource(R.string.qr_description), Modifier.widthIn(max = height.dp).fillMaxWidth().aspectRatio(1f),
        filterQuality = FilterQuality.None,
    )
}

/** One pixel for each module, black on white in every theme, with the border of 4 modules that scanners need. */
private fun qrCode(text: String): ImageBitmap {
    val hints = mapOf(EncodeHintType.MARGIN to 4, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M)
    val modules = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints)
    val pixels = IntArray(modules.width * modules.height) {
        if (modules[it % modules.width, it / modules.width]) Color.BLACK else Color.WHITE
    }
    return Bitmap.createBitmap(pixels, modules.width, modules.height, Bitmap.Config.ARGB_8888).asImageBitmap()
}
