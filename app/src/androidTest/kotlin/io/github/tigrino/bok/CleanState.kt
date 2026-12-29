package io.github.tigrino.bok

import android.content.Context
import io.github.tigrino.bok.data.Loaded
import io.github.tigrino.bok.data.Network
import io.github.tigrino.bok.data.NetworkStore
import org.junit.rules.ExternalResource
import java.io.File
import java.security.KeyStore

/**
 * Gives every test an app without stored data, and puts back afterwards what was there.
 * If a test has deleted the key, the networks are saved again with a new one.
 */
class CleanState(private val context: Context) : ExternalResource() {

    private val directory: File get() = context.noBackupFilesDir
    private var files = emptyMap<String, ByteArray>()
    private var networks = emptyList<Network>()
    private var activeId: String? = null
    private var aliases = emptySet<String>()

    override fun before() {
        val store = NetworkStore(context)
        aliases = keyAliases()
        activeId = store.activeId
        networks = store.list().networks.mapNotNull { (store.load(it.id) as? Loaded.Found)?.network }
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
        val unreadable = networks.filter { store.load(it.id) !is Loaded.Found }
        if (unreadable.isNotEmpty()) {
            store.deleteLost()  // Without this, no new key is created.
            unreadable.forEach { store.save(it) }
        }
        if (store.activeId != activeId) store.activeId = activeId
        if (networks.isEmpty()) deleteKeys(keyAliases() - aliases)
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
