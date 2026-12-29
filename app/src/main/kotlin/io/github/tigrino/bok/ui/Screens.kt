package io.github.tigrino.bok.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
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
import androidx.compose.ui.unit.dp
import io.github.tigrino.bok.R
import io.github.tigrino.bok.core.Health
import io.github.tigrino.bok.core.Peer
import io.github.tigrino.bok.core.Prefix
import io.github.tigrino.bok.core.uncovered
import io.github.tigrino.bok.core.Expiry
import io.github.tigrino.bok.core.expiry
import io.github.tigrino.bok.data.Summary
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Page(title: String, back: (() -> Unit)?, actions: @Composable () -> Unit = {}, content: @Composable (PaddingValues) -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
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
fun HomeScreen(model: MainViewModel, connect: (String) -> Unit, open: (String) -> Unit) {
    val connection = model.connection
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
            if (listing.lost > 0) item {
                ErrorText(pluralStringResource(R.plurals.networks_lost, listing.lost, listing.lost))
                TextButton({ removing = true }) { Text(stringResource(R.string.remove_lost)) }
            }
            if (listing.unavailable > 0) item {
                ErrorText(pluralStringResource(R.plurals.networks_unavailable, listing.unavailable, listing.unavailable))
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
                            CertificateHint(network)
                        }
                        NetworkSwitch(network, current, connect, model::disconnect)
                    }
                }
            }
            item { Button({ open("import") }) { Text(stringResource(R.string.add_network)) } }
        }
    }
}

@Composable
fun NetworkScreen(model: MainViewModel, network: Summary, connect: (String) -> Unit, openApps: () -> Unit, back: () -> Unit) {
    val context = LocalContext.current
    val connection = model.connection
    val current = connection.id == network.id
    var deleting by remember { mutableStateOf(false) }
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
                    CertificateHint(network)
                    if (network.allTraffic) {
                        Text(stringResource(R.string.all_traffic))
                        Text(stringResource(R.string.all_traffic_hint), style = MaterialTheme.typography.bodySmall)
                    }
                    Text(stringResource(R.string.carries, network.routes.joinToString()))
                    if (network.dnsServers.isNotEmpty()) Text(stringResource(R.string.own_dns, network.dnsServers.joinToString()))
                    val outside = remember(network) { uncovered(network.dnsServers, network.routes.mapNotNull(Prefix::parse)) }
                    DnsWarning(network.allTraffic && network.dnsServers.isEmpty(), outside)
                }
            }
            if (current) {
                item { Heading(stringResource(R.string.devices)) }
                if (connection.status.peers.isEmpty()) item {
                    Text(stringResource(R.string.no_devices), Modifier.padding(horizontal = 16.dp))
                }
                items(connection.status.peers) { PeerItem(it) }
            }
            item {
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
private fun Question(@StringRes title: Int, @StringRes text: Int, @StringRes yes: Int, answer: (Boolean) -> Unit) = AlertDialog(
    onDismissRequest = { answer(false) },
    title = { Text(stringResource(title)) },
    text = { Text(stringResource(text)) },
    confirmButton = { TextButton({ answer(true) }) { Text(stringResource(yes)) } },
    dismissButton = { TextButton({ answer(false) }) { Text(stringResource(R.string.cancel)) } },
)

/** A point in time as the user knows dates. */
fun localDate(time: String): String = try {
    DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withZone(ZoneId.systemDefault()).format(Instant.parse(time))
} catch (e: DateTimeException) {
    time
}

@Composable
private fun CertificateHint(network: Summary) {
    val text = when (expiry(network.notAfter, Instant.now())) {
        Expiry.SOON -> R.string.certificate_soon
        Expiry.EXPIRED -> R.string.certificate_expired
        else -> return
    }
    Text(stringResource(text, localDate(network.notAfter)), color = MaterialTheme.colorScheme.error)
}

@Composable
private fun Heading(text: String) =
    Text(text, Modifier.padding(16.dp, 16.dp, 16.dp, 4.dp), style = MaterialTheme.typography.titleSmall)

@Composable
private fun PeerItem(peer: Peer) {
    val path = stringResource(
        when {
            peer.pending -> R.string.peer_pending
            peer.remote != null -> R.string.peer_direct
            peer.relayed -> R.string.peer_relayed
            else -> R.string.peer_unknown
        }
    )
    val kind = if (peer.lighthouse) stringResource(R.string.peer_lighthouse) + ", " else ""
    ListItem(
        headlineContent = { Text(peer.name ?: peer.addresses.firstOrNull().orEmpty()) },
        supportingContent = { Text(peer.addresses.joinToString()) },
        trailingContent = { Text(kind + path) },
    )
}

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

/** Keeps a screen with secrets out of screenshots and the list of recent apps. */
@Composable
fun SecureScreen() {
    val activity: Activity? = LocalActivity.current
    DisposableEffect(activity) {
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}
