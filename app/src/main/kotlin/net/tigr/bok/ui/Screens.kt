package net.tigr.bok.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.tigr.bok.R
import net.tigr.bok.core.Device
import net.tigr.bok.core.Expiry
import net.tigr.bok.core.Health
import net.tigr.bok.core.Prefix
import net.tigr.bok.core.devices
import net.tigr.bok.core.expiry
import net.tigr.bok.core.uncovered
import net.tigr.bok.data.RequestListing
import net.tigr.bok.data.Summary

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Page(title: String, back: (() -> Unit)?, actions: @Composable () -> Unit = {}, content: @Composable (PaddingValues) -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { if (back != null) TextButton(back) { Text(stringResource(R.string.back)) } },
                actions = { actions() },
            )
        },
        content = content,
    )
}

@Composable
private fun healthText(health: Health) = stringResource(
    when (health) {
        Health.OFF -> R.string.off
        Health.CONNECTING -> R.string.connecting
        Health.CONNECTED -> R.string.connected
        Health.NO_NETWORK -> R.string.health_no_network
        Health.WRONG_CLOCK -> R.string.health_clock
        Health.NO_LIGHTHOUSE -> R.string.health_no_lighthouse
    }
)

@Composable
fun HomeScreen(model: MainViewModel, connect: (String) -> Unit, renew: (String) -> Unit, open: (String) -> Unit) {
    val connection = model.connection
    val requests = model.requests ?: RequestListing(emptyList(), 0, 0)
    var removing by remember { mutableStateOf(false) }
    if (removing) Question(
        R.string.remove_lost_question, R.string.remove_lost_hint, R.string.delete,
    ) { yes ->
        removing = false
        if (yes) model.removeLost()
    }
    Page(
        stringResource(R.string.app_name), null,
        actions = { TextButton({ open("log") }) { Text(stringResource(R.string.log)) } },
    ) { inner ->
        LazyColumn(
            Modifier.fillMaxSize().padding(inner).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val listing = model.listing ?: return@LazyColumn
            connection.problem?.let { problem ->
                item {
                    val name = listing.networks.find { it.id == problem.id }?.name
                    ErrorText(if (name == null) problem.text else "$name: ${problem.text}")
                    TextButton({ model.dismissProblem() }) { Text(stringResource(R.string.dismiss)) }
                }
            }
            model.question?.let { question ->
                item("question") {
                    QuestionCard(listing.networks.find { it.id == question.id }?.name) { open("question:" + question.id) }
                }
            }
            if (listing.lost > 0 || requests.lost > 0) item {
                if (listing.lost > 0) ErrorText(pluralStringResource(R.plurals.networks_lost, listing.lost, listing.lost))
                if (requests.lost > 0) ErrorText(pluralStringResource(R.plurals.requests_lost, requests.lost, requests.lost))
                TextButton({ removing = true }) {
                    Text(stringResource(R.string.remove_lost))
                }
            }
            if (listing.unavailable > 0) item {
                ErrorText(pluralStringResource(R.plurals.networks_unavailable, listing.unavailable, listing.unavailable))
            }
            if (requests.unavailable > 0) item {
                ErrorText(pluralStringResource(R.plurals.requests_unavailable, requests.unavailable, requests.unavailable))
            }
            // The id of a renewal is that of its network, and keys must differ.
            items(requests.requests, key = { "request:" + it.id }) { request ->
                Card(Modifier.fillMaxWidth().clickable { open("request:" + request.id) }) {
                    Column(Modifier.padding(16.dp)) {
                        val network = listing.networks.find { it.id == request.id }?.name
                        Text(
                            when {
                                !request.renewal -> stringResource(R.string.request_open)
                                network != null -> stringResource(R.string.renewal_open, network)
                                else -> stringResource(R.string.renewal_open_unknown)
                            },
                            style = MaterialTheme.typography.titleMedium,
                        )
                        val asked = localDate(Instant.ofEpochMilli(request.asked).toString())
                        Text(stringResource(R.string.request_summary, request.name, asked))
                    }
                }
            }
            if (listing.networks.isEmpty()) item {
                Column(Modifier.padding(vertical = 24.dp), Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.networks_empty), style = MaterialTheme.typography.headlineSmall)
                    Text(stringResource(R.string.networks_empty_hint))
                }
            }
            items(listing.networks, key = { it.id }) { network ->
                val current = connection.id == network.id
                Card(Modifier.fillMaxWidth().clickable { open("network:" + network.id) }) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(network.name, style = MaterialTheme.typography.titleMedium)
                            Text(healthText(if (current) connection.health else Health.OFF))
                            NamesNotice(connection, network) { open("network:" + network.id) }
                            CertificateHint(network) { renew(network.id) }
                        }
                        NetworkSwitch(network, current, connect, model::disconnect)
                    }
                }
            }
            item {
                Button({ open("join") }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.join_network)) }
            }
        }
    }
}

@Composable
fun NetworkScreen(
    model: MainViewModel, network: Summary, connect: (String) -> Unit, renew: () -> Unit, openApps: () -> Unit, openQuestion: () -> Unit,
    back: () -> Unit,
) {
    val context = LocalContext.current
    val connection = model.connection
    val current = connection.id == network.id
    var deleting by remember { mutableStateOf(false) }
    var list by remember(network.id) { mutableStateOf<DeviceList?>(null) }
    var examined by remember(network) { mutableStateOf<Examined?>(null) }
    var asking by remember { mutableStateOf<Checked?>(null) }
    var selected by remember { mutableStateOf<Device?>(null) }
    LaunchedEffect(network, connection.running.lists) {
        model.devices(network.id)?.let { list = it }
        // Once is enough, because a new list changes nothing in the stored network.
        if (examined == null) examined = model.examineStored(network.id)
    }
    val hasNames = list?.hasNames ?: examined?.hasNames
    val missing = current && connection.health == Health.CONNECTED && hasNames == true && list?.let { it.hosts.isNullOrEmpty() } == true
    LaunchedEffect(missing) { if (missing) model.fetchNames() }
    val status = connection.status
    val devices = remember(list, examined, status, current) {
        val own = network.addresses.orEmpty().map { it.substringBefore('/') }
        devices(list?.hosts.orEmpty(), if (current) status.peers else emptyList(), own, examined?.groups)
    }
    asking?.let { checked ->
        UseNamesQuestion(checked) { yes ->
            asking = null
            val compared = examined?.takeIf { it.offer === checked }?.network
            if (yes && compared != null) model.useNames(compared, checked) else checked.zoneConfirmed = false
        }
    }
    selected?.let { DeviceDialog(model, network, it) { selected = null } }
    Page(network.name, back) { inner ->
        LazyColumn(Modifier.fillMaxSize().padding(inner)) {
            item {
                ListItem(
                    headlineContent = { Text(healthText(if (current) connection.health else Health.OFF)) },
                    trailingContent = {
                        NetworkSwitch(network, current, connect, model::disconnect)
                    },
                )
                Column(Modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
                    connection.problem?.takeIf { it.id == network.id }?.let { ErrorText(it.text) }
                    if (model.question?.id == network.id) QuestionCard(null, openQuestion)
                    NamesNotice(connection, network, examined?.offer?.let { offer -> { asking = offer } })
                    // Otherwise the notice offers it.
                    if (!current) examined?.offer?.let { offer ->
                        Text(stringResource(R.string.names_possible))
                        TextButton({ asking = offer }) { Text(stringResource(R.string.use_names)) }
                    }
                    CertificateHint(network, renew)
                    if (network.allTraffic) {
                        Text(stringResource(R.string.all_traffic))
                        Text(stringResource(R.string.all_traffic_hint), style = MaterialTheme.typography.bodySmall)
                    }
                    Text(stringResource(R.string.carries, network.routes.joinToString()))
                    if (current && connection.running.lockdown && !network.allTraffic) Text(stringResource(R.string.lockdown_hint))
                    if (current && connection.running.lockdown && connection.running.excludedApps.isNotEmpty()) {
                        Text(stringResource(R.string.lockdown_apps_hint))
                    }
                    examined?.groups?.let { OwnGroups(it) }
                    // The notice says why it is not so at the moment.
                    if (!current || connection.running.off == null) network.agreed?.zone?.let { Text(stringResource(R.string.zone, it)) }
                    // With a fixed provider for Private DNS, these servers are not used.
                    if (network.dnsServers.isNotEmpty() && connection.provider == null) {
                        // Without lookups, Android sends everything to these servers.
                        val lookups = if (current) connection.running.off == null else network.agreed?.zone != null
                        Text(dnsText(network.dnsServers, if (lookups) network.agreed?.matchDomains.orEmpty() else emptyList()))
                    }
                    val outside = remember(network) { uncovered(network.dnsServers, network.routes.mapNotNull(Prefix::parse)) }
                    DnsWarning(network.allTraffic && network.dnsServers.isEmpty(), outside)
                }
            }
            item {
                Heading(stringResource(R.string.devices))
                list?.let { known ->
                    val text = when {
                        hasNames == false -> R.string.network_without_names
                        hasNames == true && known.hosts.isNullOrEmpty() -> R.string.names_from_lighthouse
                        else -> null
                    }
                    text?.let { Text(stringResource(it), Modifier.padding(horizontal = 16.dp)) }
                }
                if (current && devices.isEmpty()) Text(stringResource(R.string.no_devices), Modifier.padding(horizontal = 16.dp))
            }
            items(devices) { device -> DeviceItem(device) { selected = device } }
            item {
                if (examined?.updates == true) FetchChoice(network) { model.choose(network.id, it) }
                Column(Modifier.padding(horizontal = 16.dp)) { SettingsHistory(network) }
            }
            item {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.renew)) },
                    supportingContent = { Text(stringResource(R.string.renew_hint)) },
                    modifier = Modifier.clickable(onClick = renew),
                )
                ListItem(
                    headlineContent = { Text(stringResource(R.string.excluded_apps)) },
                    supportingContent = { Text(stringResource(R.string.excluded_apps_hint)) },
                    trailingContent = { Text(network.excludedApps.size.toString()) },
                    modifier = Modifier.clickable(onClick = openApps),
                )
                ListItem(
                    headlineContent = { Text(stringResource(R.string.always_on)) },
                    supportingContent = { Text(stringResource(R.string.always_on_hint)) },
                    modifier = Modifier.clickable {
                        try {
                            context.startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
                        } catch (e: ActivityNotFoundException) {
                            Toast.makeText(context, R.string.no_settings, Toast.LENGTH_LONG).show()
                        }
                    },
                )
                TextButton({ deleting = true }, Modifier.padding(8.dp)) {
                    Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
    if (deleting) Question(R.string.delete_question, R.string.delete_hint, R.string.delete) { yes ->
        deleting = false
        if (yes) {
            model.delete(network)
            back()
        }
    }
}

@Composable
private fun NetworkSwitch(network: Summary, on: Boolean, connect: (String) -> Unit, disconnect: () -> Unit) =
    Switch(on, { if (it) connect(network.id) else disconnect() }, Modifier.semantics { contentDescription = network.name })

@Composable
fun ErrorText(text: String) =
    Text(text, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)

/** Warns if names are looked up outside the VPN although the user may not expect it. */
@Composable
fun DnsWarning(noServers: Boolean, outside: List<String>) {
    if (outside.isNotEmpty()) ErrorText(stringResource(R.string.dns_outside, outside.joinToString()))
    if (noServers) ErrorText(stringResource(R.string.names_outside))
}

@Composable
fun Question(@StringRes title: Int, @StringRes text: Int, @StringRes yes: Int, answer: (Boolean) -> Unit) = AlertDialog(
    onDismissRequest = { answer(false) },
    title = { Text(stringResource(title)) },
    text = { Text(stringResource(text)) },
    confirmButton = { TextButton({ answer(true) }) { Text(stringResource(yes)) } },
    dismissButton = { TextButton({ answer(false) }) { Text(stringResource(R.string.cancel)) } },
)

/** A point in time as the user knows dates. */
fun localDate(time: String): String = local(time, DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))

/** With seconds, because the times of two replies are compared. */
fun localTime(time: String): String = local(time, DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM))

private fun local(time: String, form: DateTimeFormatter): String = try {
    form.withZone(ZoneId.systemDefault()).format(Instant.parse(time))
} catch (e: DateTimeException) {
    time
}

/** Leads to the renewal, or to the request for it that is already open. */
@Composable
private fun CertificateHint(network: Summary, renew: () -> Unit) {
    val text = when (expiry(network.notAfter, Instant.now())) {
        Expiry.SOON -> R.string.certificate_soon
        Expiry.EXPIRED -> R.string.certificate_expired
        else -> return
    }
    Text(stringResource(text, localDate(network.notAfter)), color = MaterialTheme.colorScheme.error)
    TextButton(renew) { Text(stringResource(R.string.renew)) }
}

@Composable
private fun Heading(text: String) =
    Text(text, Modifier.padding(16.dp, 16.dp, 16.dp, 4.dp), style = MaterialTheme.typography.titleSmall)

@Composable
fun AppsScreen(network: Summary, change: (String, Boolean) -> Unit, back: () -> Unit) {
    val packages = LocalContext.current.packageManager
    val own = LocalContext.current.packageName
    val apps by produceState(emptyList<Pair<String, String>>()) {
        value = withContext(Dispatchers.IO) {
            packages.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .map { it.activityInfo.packageName to it.loadLabel(packages).toString() }
                .filter { it.first != own }.distinctBy { it.first }.sortedBy { it.second.lowercase() }
        }
    }
    Page(stringResource(R.string.excluded_apps), back) { inner ->
        LazyColumn(Modifier.fillMaxSize().padding(inner)) {
            item { Text(stringResource(R.string.excluded_apps_hint), Modifier.padding(16.dp)) }
            items(apps, key = { it.first }) { (id, label) ->
                val excluded = id in network.excludedApps
                ListItem(
                    headlineContent = { Text(label) },
                    supportingContent = { Text(id) },
                    trailingContent = { Checkbox(excluded, null) },
                    modifier = Modifier.toggleable(excluded, role = Role.Checkbox) { change(id, it) },
                )
            }
        }
    }
}

@Composable
fun LogScreen(model: MainViewModel, back: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var sharing by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (true) {
            text = model.readLog()
            delay(2000)
        }
    }
    if (sharing) Question(R.string.log_share_question, R.string.log_share_hint, R.string.share) { yes ->
        sharing = false
        if (yes) {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
            context.startActivity(Intent.createChooser(send, null))
        }
    }
    Page(stringResource(R.string.log), back, actions = {
        TextButton({ sharing = true }, enabled = text.isNotEmpty()) { Text(stringResource(R.string.share)) }
        TextButton({ scope.launch { model.clearLog(); text = "" } }) { Text(stringResource(R.string.clear)) }
    }) { inner ->
        val scroll = rememberScrollState()
        LaunchedEffect(scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
        Column(Modifier.fillMaxSize().padding(inner).padding(16.dp).verticalScroll(scroll)) {
            Text(stringResource(R.string.version, model.version), style = MaterialTheme.typography.bodySmall)
            Text(
                text.ifEmpty { stringResource(R.string.log_empty) }, Modifier.horizontalScroll(rememberScrollState()),
                fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/**
 * Keeps a screen with secrets out of screenshots and the list of recent apps, and keeps other apps from
 * covering it, for example with another code.
 */
@Composable
fun SecureScreen() {
    val activity: Activity? = LocalActivity.current
    DisposableEffect(activity) {
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 31) activity?.window?.setHideOverlayWindows(true)
        onDispose {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            if (Build.VERSION.SDK_INT >= 31) activity?.window?.setHideOverlayWindows(false)
        }
    }
}
