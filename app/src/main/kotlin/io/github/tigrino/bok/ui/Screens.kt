package io.github.tigrino.bok.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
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
import androidx.compose.foundation.text.selection.SelectionContainer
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.tigrino.bok.R
import io.github.tigrino.bok.core.Health
import io.github.tigrino.bok.core.Peer
import io.github.tigrino.bok.core.Expiry
import io.github.tigrino.bok.core.expiry
import io.github.tigrino.bok.data.Summary
import java.time.Instant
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
    Page(
        stringResource(R.string.app_name), null,
        actions = { TextButton({ open("log") }) { Text(stringResource(R.string.log)) } },
    ) { inner ->
        LazyColumn(
            Modifier.fillMaxSize().padding(inner).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (connection.error != null) item {
                Text(connection.error, color = MaterialTheme.colorScheme.error)
            }
            val listing = model.listing
            if (listing.lost > 0) item {
                Text(pluralStringResource(R.plurals.networks_lost, listing.lost, listing.lost), color = MaterialTheme.colorScheme.error)
            }
            if (listing.unavailable > 0) item {
                Text(
                    pluralStringResource(R.plurals.networks_unavailable, listing.unavailable, listing.unavailable),
                    color = MaterialTheme.colorScheme.error,
                )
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
                        Switch(current, { on -> if (on) connect(network.id) else model.disconnect() })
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
                        Switch(current, { on -> if (on) connect(network.id) else model.disconnect() })
                    },
                )
                Column(Modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
                    CertificateHint(network)
                    if (network.allTraffic) {
                        Text(stringResource(R.string.all_traffic))
                        Text(stringResource(R.string.all_traffic_hint), style = MaterialTheme.typography.bodySmall)
                        if (!network.ownDns) Text(stringResource(R.string.names_outside))
                    }
                    if (network.ownDns) Text(stringResource(R.string.own_dns))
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
                            // Some devices have no such page.
                        }
                    },
                )
                TextButton({ deleting = true }, Modifier.padding(8.dp)) {
                    Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
    if (deleting) AlertDialog(
        onDismissRequest = { deleting = false },
        title = { Text(stringResource(R.string.delete_question)) },
        text = { Text(stringResource(R.string.delete_hint)) },
        confirmButton = {
            TextButton({ deleting = false; model.delete(network); back() }) { Text(stringResource(R.string.delete)) }
        },
        dismissButton = { TextButton({ deleting = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun CertificateHint(network: Summary) {
    val text = when (expiry(network.notAfter, Instant.now())) {
        Expiry.SOON -> R.string.certificate_soon
        Expiry.EXPIRED -> R.string.certificate_expired
        else -> return
    }
    Text(stringResource(text, network.notAfter.take(10)), color = MaterialTheme.colorScheme.error)
}

@Composable
private fun Heading(text: String) =
    Text(text, Modifier.padding(16.dp, 16.dp, 16.dp, 4.dp), style = MaterialTheme.typography.titleSmall)

@Composable
private fun PeerItem(peer: Peer) {
    val path = stringResource(
        when {
            peer.pending -> R.string.peer_pending
            peer.remote == null && peer.relayed -> R.string.peer_relayed
            else -> R.string.peer_direct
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
fun AppsScreen(network: Summary, change: (Set<String>) -> Unit, back: () -> Unit) {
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
            items(apps, key = { it.first }) { (id, label) ->
                val excluded = id in network.excludedApps
                val toggle = { change(if (excluded) network.excludedApps - id else network.excludedApps + id) }
                ListItem(
                    headlineContent = { Text(label) },
                    supportingContent = { Text(id) },
                    trailingContent = { Checkbox(excluded, { toggle() }) },
                    modifier = Modifier.clickable(onClick = toggle),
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
    if (sharing) ShareQuestion { yes ->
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
        Column(Modifier.fillMaxSize().padding(inner).padding(16.dp).verticalScroll(rememberScrollState())) {
            Text(stringResource(R.string.version, model.version), style = MaterialTheme.typography.bodySmall)
            SelectionContainer(Modifier.horizontalScroll(rememberScrollState())) {
                Text(
                    text.ifEmpty { stringResource(R.string.log_empty) },
                    fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun ShareQuestion(answer: (Boolean) -> Unit) = AlertDialog(
    onDismissRequest = { answer(false) },
    title = { Text(stringResource(R.string.log_share_question)) },
    text = { Text(stringResource(R.string.log_share_hint)) },
    confirmButton = { TextButton({ answer(true) }) { Text(stringResource(R.string.share)) } },
    dismissButton = { TextButton({ answer(false) }) { Text(stringResource(R.string.cancel)) } },
)

/** Keeps a screen with secrets out of screenshots and the list of recent apps. */
@Composable
fun SecureScreen() {
    val activity: Activity? = LocalActivity.current
    DisposableEffect(activity) {
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}
