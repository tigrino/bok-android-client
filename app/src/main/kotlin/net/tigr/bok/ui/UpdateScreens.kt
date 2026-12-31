package net.tigr.bok.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.time.Instant
import net.tigr.bok.R
import net.tigr.bok.core.Both
import net.tigr.bok.core.Fetch
import net.tigr.bok.core.Obstacle
import net.tigr.bok.core.Part
import net.tigr.bok.core.Prefix
import net.tigr.bok.core.UpdateQuestion
import net.tigr.bok.core.isPublicZone
import net.tigr.bok.core.uncovered
import net.tigr.bok.data.Summary

/** Whether the network uses new settings of its administrator without a question. */
@Composable
fun FetchChoice(network: Summary, choose: (Fetch) -> Unit) = Column {
    Text(stringResource(R.string.new_settings), Modifier.padding(16.dp, 16.dp, 16.dp, 4.dp).semantics { heading() }, style = MaterialTheme.typography.titleSmall)
    for (choice in Fetch.entries) {
        Row(
            Modifier.fillMaxWidth().selectable(network.fetch == choice, role = Role.RadioButton) { if (network.fetch != choice) choose(choice) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(network.fetch == choice, null, Modifier.padding(12.dp))
            Text(stringResource(choice.text))
        }
    }
}

private val Fetch.text: Int
    @StringRes get() = when (this) {
        Fetch.AUTOMATIC -> R.string.fetch_automatic
        Fetch.ASK -> R.string.fetch_ask
        Fetch.OFF -> R.string.fetch_off
    }

/** Where the settings come from. This is information, never a warning: the administrator decides about them. */
@Composable
fun SettingsHistory(network: Summary) {
    network.created?.let { Text(stringResource(R.string.settings_from, localDate(it)), style = MaterialTheme.typography.bodySmall) }
    network.report?.takeIf { it.why == Obstacle.UNREACHED || it.why == Obstacle.ACTIVATION }?.let { report ->
        val inUse = network.created?.let(Instant::parse)
        if (inUse == null || inUse < Instant.parse(report.created)) {
            Text(stringResource(R.string.settings_failed, localDate(report.created)), style = MaterialTheme.typography.bodySmall)
        }
    }
    for ((part, text) in listOf(Part.LIGHTHOUSES to R.string.lighthouses_changed, Part.CA to R.string.authority_changed)) {
        network.changedAt[part]?.let {
            Text(stringResource(text, localDate(Instant.ofEpochMilli(it).toString())), style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** Leads to the question about an update. */
@Composable
fun QuestionCard(name: String?, open: () -> Unit) = Card(Modifier.fillMaxWidth().clickable(onClick = open)) {
    Column(Modifier.padding(16.dp)) {
        if (name != null) Text(name, style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.question))
    }
}

@Composable
fun QuestionScreen(network: Summary, question: UpdateQuestion, answer: (Boolean) -> Unit, back: () -> Unit) = FormPage(network.name, back) {
    val differences = question.differences
    val servers = differences.dns?.next?.servers.orEmpty()
    val zone = differences.zone?.next?.takeIf(::isPublicZone)
    var trafficConfirmed by remember(question) { mutableStateOf(false) }
    var dnsConfirmed by remember(question) { mutableStateOf(false) }
    var zoneConfirmed by remember(question) { mutableStateOf(false) }
    Text(stringResource(R.string.question_time, localTime(question.created)), style = MaterialTheme.typography.titleMedium)
    if (differences.none) Text(stringResource(R.string.question_same))
    differences.routes?.let { Changed(R.string.question_routes, it) { routes -> routes.joinToString() } }
    differences.zone?.let { Changed(R.string.question_zone, it) { zone -> zone?.let { name -> ".$name" }.orEmpty() } }
    differences.searchDomains?.let { Changed(R.string.question_search_domains, it) { domains -> domains.joinToString() } }
    differences.dns?.let { both ->
        Changed(R.string.question_dns, both) { dns ->
            listOf(dns?.servers.orEmpty(), dns?.matchDomains.orEmpty(), dns?.searchDomains.orEmpty()).filter { it.isNotEmpty() }
                .joinToString("\n") { it.joinToString() }
        }
    }
    if (differences.allTraffic?.next == true) {
        Confirmation(stringResource(R.string.all_traffic), trafficConfirmed) { trafficConfirmed = it }
        Text(stringResource(R.string.all_traffic_hint), style = MaterialTheme.typography.bodySmall)
    }
    if (differences.allTraffic?.next == false) Text(stringResource(R.string.question_not_all_traffic))
    if (servers.isNotEmpty()) {
        Confirmation(dnsText(servers, differences.dns?.next?.matchDomains.orEmpty()), dnsConfirmed) { dnsConfirmed = it }
    }
    if (differences.dns != null || differences.routes != null || differences.allTraffic != null) {
        val used = if (differences.dns == null) network.dnsServers else servers
        val routes = differences.routes?.next ?: network.routes
        DnsWarning((differences.allTraffic?.next ?: network.allTraffic) && used.isEmpty(), uncovered(used, routes.mapNotNull(Prefix::parse)))
    }
    if (zone != null) Confirmation(stringResource(R.string.public_zone, zone), zoneConfirmed) { zoneConfirmed = it }
    differences.zone?.next?.let { name ->
        if (zone == null) Text(stringResource(R.string.zone, name))
        Text(stringResource(R.string.bare_names, name), style = MaterialTheme.typography.bodySmall)
    }
    val confirmed = (differences.allTraffic?.next != true || trafficConfirmed) && (servers.isEmpty() || dnsConfirmed) && (zone == null || zoneConfirmed)
    Button({ answer(true) }, Modifier.fillMaxWidth(), enabled = confirmed) { Text(stringResource(R.string.use_settings)) }
    OutlinedButton({ answer(false) }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.decline)) }
}

@Composable
private fun <T> Changed(@StringRes title: Int, both: Both<T>, text: (T) -> String) = Column {
    val nothing = stringResource(R.string.question_nothing)
    Text(stringResource(title), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
    Text(stringResource(R.string.question_present, text(both.present).ifEmpty { nothing }))
    Text(stringResource(R.string.question_next, text(both.next).ifEmpty { nothing }))
}
