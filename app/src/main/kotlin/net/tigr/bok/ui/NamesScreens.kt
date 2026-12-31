package net.tigr.bok.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import net.tigr.bok.R
import net.tigr.bok.core.CheckResult
import net.tigr.bok.core.Device
import net.tigr.bok.core.Health
import net.tigr.bok.core.LookupsOff
import net.tigr.bok.core.Peer
import net.tigr.bok.data.Summary
import net.tigr.bok.vpn.Running

/**
 * Which names lead into the network. A zone that can contain public websites has to be confirmed in every case, also if [confirm] is
 * false for everything else.
 */
@Composable
fun NamesStatements(checked: Checked, result: CheckResult.Valid, confirm: Boolean) {
    result.names?.let { names ->
        if (checked.publicZone) {
            Confirmation(stringResource(R.string.public_zone, names.zone), checked.zoneConfirmed) { checked.zoneConfirmed = it }
        } else {
            Text(stringResource(R.string.zone, names.zone))
        }
        if (names.hosts.isNotEmpty()) {
            Text(stringResource(R.string.fixed_names, names.hosts.joinToString("\n") { "${it.name}: ${it.addresses.joinToString()}" }))
        }
    }
    val dns = result.dns ?: return
    if (dns.servers.isNotEmpty()) {
        // Without names in the network, Android sends everything to these servers.
        val domains = if (result.names?.servers.isNullOrEmpty()) emptyList() else dns.matchDomains
        Statement(confirm, dnsText(dns.servers, domains), checked.dnsConfirmed) { checked.dnsConfirmed = it }
    }
}

@Composable
fun dnsText(servers: List<String>, domains: List<String>): String =
    if (domains.isEmpty()) stringResource(R.string.own_dns, servers.joinToString())
    else stringResource(R.string.own_dns_domains, domains.joinToString(), servers.joinToString())

/** Why names do not work in the running connection. [useNames] leads to the question about them. */
@Composable
fun NamesNotice(connection: Connection, network: Summary, useNames: () -> Unit) {
    if (connection.id != network.id || connection.running.id != network.id) return
    when (connection.running.off) {
        LookupsOff.PROVIDER -> Text(
            stringResource(R.string.names_provider, zoneOf(network), connection.provider ?: stringResource(R.string.unknown)),
            style = MaterialTheme.typography.bodySmall,
        )
        LookupsOff.NOT_AGREED -> {
            Text(stringResource(R.string.names_possible), style = MaterialTheme.typography.bodySmall)
            TextButton(useNames) { Text(stringResource(R.string.use_names)) }
        }
        LookupsOff.NO_SERVERS -> Text(stringResource(R.string.names_no_servers), style = MaterialTheme.typography.bodySmall)
        LookupsOff.NO_NAMES, null -> Unit
    }
}

/** Without an agreement, only the default zone is used. */
private fun zoneOf(network: Summary) = network.agreed?.zone ?: "bok"

/** Asks about the names of a network that was stored by a version without them. */
@Composable
fun UseNamesQuestion(checked: Checked, answer: (Boolean) -> Unit) = AlertDialog(
    onDismissRequest = { answer(false) },
    title = { Text(stringResource(R.string.use_names)) },
    text = {
        Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
            (checked.result as? CheckResult.Valid)?.let { NamesStatements(checked, it, confirm = false) }
        }
    },
    confirmButton = {
        TextButton({ answer(true) }, enabled = !checked.publicZone || checked.zoneConfirmed) { Text(stringResource(R.string.use_names)) }
    },
    dismissButton = { TextButton({ answer(false) }) { Text(stringResource(R.string.cancel)) } },
)

@Composable
private fun pathOf(peer: Peer): String {
    val path = stringResource(
        when {
            peer.pending -> R.string.peer_pending
            peer.remote != null -> R.string.peer_direct
            peer.relayed -> R.string.peer_relayed
            else -> R.string.peer_unknown
        }
    )
    return if (peer.lighthouse) stringResource(R.string.peer_lighthouse) + ", " + path else path
}

@Composable
fun DeviceItem(device: Device, open: () -> Unit) = ListItem(
    headlineContent = { Text(device.title) },
    supportingContent = {
        Column {
            Text(device.addresses.joinToString())
            device.problem?.let { Text(stringResource(problemText(it))) }
        }
    },
    trailingContent = {
        when {
            device.own -> Text(stringResource(R.string.this_device))
            device.peer != null -> Text(pathOf(device.peer))
        }
    },
    modifier = Modifier.clickable(onClick = open),
)

private fun problemText(problem: String): Int = when (problem) {
    "expired" -> R.string.device_expired
    "address" -> R.string.device_address
    "replaced" -> R.string.device_replaced
    "characters" -> R.string.device_characters
    "reserved" -> R.string.device_reserved
    "dots" -> R.string.device_dots
    "ambiguous" -> R.string.device_ambiguous
    else -> R.string.device_no_name
}

/** What can be done with a device. */
@Composable
fun DeviceDialog(model: MainViewModel, network: Summary, device: Device, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val obstacle = obstacle(context, network, device, model.connection, model.connection.running)
    AlertDialog(
        onDismissRequest = close,
        title = { Text(device.title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(4.dp)) {
                Text(device.addresses.joinToString())
                device.name?.let { name ->
                    TextButton({ copy(context, name); close() }) { Text(stringResource(R.string.copy_name)) }
                }
                device.addresses.firstOrNull()?.let { address ->
                    TextButton({ copy(context, address); close() }) { Text(stringResource(R.string.copy_address)) }
                }
                if (obstacle == null) {
                    TextButton({
                        scope.launch {
                            // The connection can have ended since it was asked for the last time. Another DNS server could then answer.
                            if (obstacle(context, network, device, model.connection, model.running()) == null) openInBrowser(context, device.name)
                            close()
                        }
                    }) { Text(stringResource(R.string.open_in_browser)) }
                } else {
                    Text(obstacle, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = { TextButton(close) { Text(stringResource(R.string.done)) } },
    )
}

/** The first reason why the page of a device cannot be opened safely, or null. A name that Bok does not answer could lead to a forged page. */
private fun obstacle(context: Context, network: Summary, device: Device, connection: Connection, running: Running): String? {
    if (connection.id != network.id || running.id != network.id || connection.health == Health.CONNECTING) {
        return context.getString(R.string.browser_connect_first)
    }
    when (running.off) {
        null -> Unit
        LookupsOff.PROVIDER -> return context.getString(
            R.string.names_provider, zoneOf(network), connection.provider ?: context.getString(R.string.unknown),
        )
        LookupsOff.NOT_AGREED -> return context.getString(R.string.names_possible)
        LookupsOff.NO_SERVERS -> return context.getString(R.string.names_no_servers)
        LookupsOff.NO_NAMES -> return context.getString(R.string.network_without_names)
    }
    if (device.name == null) return context.getString(problemText(device.problem.orEmpty()))
    val browser = defaultBrowser(context) ?: return context.getString(R.string.browser_none)
    if (browser in running.excludedApps) return context.getString(R.string.browser_outside, appName(context, browser))
    return null
}

/** The package of the default browser in this profile, or null. Without one, Android itself would ask or switch to another profile. */
private fun defaultBrowser(context: Context): String? {
    // Not the name of a device, which would tell other apps about it.
    val view = Intent(Intent.ACTION_VIEW, Uri.parse("http://example.com/")).addCategory(Intent.CATEGORY_BROWSABLE)
    val found = context.packageManager.resolveActivity(view, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo ?: return null
    return found.packageName.takeIf { it != "android" }
}

private fun appName(context: Context, id: String): String = try {
    context.packageManager.run { getApplicationLabel(getApplicationInfo(id, 0)).toString() }
} catch (e: PackageManager.NameNotFoundException) {
    id
}

private fun openInBrowser(context: Context, name: String?) {
    val browser = defaultBrowser(context) ?: return
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("http://$name/")).addCategory(Intent.CATEGORY_BROWSABLE).setPackage(browser))
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(context, R.string.browser_none, Toast.LENGTH_LONG).show()
    }
}

private fun copy(context: Context, text: String) {
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(null, text))
    // Newer versions of Android show it themselves.
    if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
}
