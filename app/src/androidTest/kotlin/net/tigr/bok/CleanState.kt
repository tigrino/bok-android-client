package net.tigr.bok

import android.content.Context
import java.io.File
import java.security.KeyStore
import net.tigr.bok.data.Loaded
import net.tigr.bok.data.Network
import net.tigr.bok.data.NetworkStore
import net.tigr.bok.data.Request
import net.tigr.bok.data.RequestStore
import org.junit.rules.ExternalResource

/**
 * Gives every test an app without stored data, and puts back afterwards what was there.
 * If a test has deleted the key, networks and requests are saved again with a new one.
 */
class CleanState(private val context: Context) : ExternalResource() {

    private val directory: File get() = context.noBackupFilesDir
    private var files = emptyMap<String, ByteArray>()
    private var networks = emptyList<Network>()
    private var requests = emptyList<Request>()
    private var activeId: String? = null
    private var aliases = emptySet<String>()

    override fun before() {
        val store = NetworkStore(context)
        aliases = keyAliases()
        activeId = store.activeId
        networks = store.list().networks.mapNotNull { (store.load(it.id) as? Loaded.Found)?.network }
        val requestStore = RequestStore(context)
        requests = requestStore.list().requests.mapNotNull { requestStore.load(it.id) }
        files = directory.walk().filter { it.isFile }
            .associate { it.relativeTo(directory).path to it.readBytes() }
        empty()
    }

    override fun after() {
        empty()
        for ((path, bytes) in files) {
            val file = File(directory, path)
            file.parentFile?.mkdirs()
            file.writeBytes(bytes)
        }
        val store = NetworkStore(context)
        val requestStore = RequestStore(context)
        val lostNetworks = networks.filter { store.load(it.id) !is Loaded.Found }
        val lostRequests = requests.filter { requestStore.load(it.id) == null }
        if (lostNetworks.isNotEmpty() || lostRequests.isNotEmpty()) {
            store.deleteLost()  // Without this, no new key is created.
            requestStore.deleteLost()
            lostNetworks.forEach { store.save(it) }
            lostRequests.forEach { requestStore.save(it) }
        }
        if (store.activeId != activeId) store.activeId = activeId
        if (networks.isEmpty() && requests.isEmpty()) deleteKeys(keyAliases() - aliases)
    }

    private fun empty() {
        directory.listFiles()?.forEach { it.deleteRecursively() }
    }

    companion object {
        private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

        fun keyAliases(): Set<String> = keyStore().aliases().toList().toSet()

        fun deleteKeys(aliases: Set<String> = keyAliases()) {
            val store = keyStore()
            aliases.forEach { store.deleteEntry(it) }
        }

        fun key(alias: String): java.security.Key = keyStore().getKey(alias, null)
    }
}
