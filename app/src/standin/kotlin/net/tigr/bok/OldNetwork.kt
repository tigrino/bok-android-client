package net.tigr.bok

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import net.tigr.bok.data.Loaded
import net.tigr.bok.data.Network
import net.tigr.bok.data.NetworkStore

/**
 * MOCK-UP, only in the build type "standin", for test/device/run.py. It turns a stored network into one from version 1.0.0, which has no
 * agreement about names (doc/DESIGN.md, sections 4 and 13.2). The file is encrypted, so this cannot be done from outside.
 * TODO: delete it together with the build type.
 */
class OldNetwork : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val store = NetworkStore(context)
        val network = (store.load(intent.getStringExtra("id").orEmpty()) as? Loaded.Found)?.network
        if (network != null) {
            store.save(
                Network(
                    id = network.id, name = network.name, config = network.config, keys = network.keys, pki = network.pki,
                    notAfter = network.notAfter, allTraffic = network.allTraffic, routes = network.routes, dnsServers = network.dnsServers,
                    excludedApps = network.excludedApps, created = network.created, renewedBy = network.renewedBy,
                    deviceName = network.deviceName, addresses = network.addresses,
                ),
            )
        }
        resultData = if (network != null) "changed" else "missing"
    }
}
