package net.tigr.bok.data

import android.content.Context
import java.io.IOException

/**
 * Keeps the list of names of each network encrypted. Only the process of the VPN writes, in one thread. The main process reads
 * and removes. A list that is lost is no error, the library fetches it again.
 */
class NamesStore(context: Context) {
    private val files = SecretFiles(context, "names", "names:", mayCreateKey = false)
    private val networks = SecretFiles(context, SecretFiles.NETWORKS, "")

    fun load(id: String): String? = (files.read(id) { it } as? Content.Found)?.value?.takeIf { it.length <= MAX_LENGTH }

    /** Returns whether it was stored. Stores nothing for a network that does not exist any more. */
    fun save(id: String, names: String): Boolean {
        if (names.length > MAX_LENGTH || id !in networks.ids()) return false
        try {
            files.write(id, names)
        } catch (e: IOException) {
            // The next start fetches it again.
            return false
        }
        // The network may have been deleted in the meantime by the main process.
        return (id in networks.ids()).also { if (!it) files.delete(id) }
    }

    fun delete(id: String) = files.delete(id)

    /** Removes lists of networks that do not exist any more. */
    fun deleteOrphans() {
        // In this order, because a new network can get its list in between.
        val lists = files.ids()
        val existing = networks.ids().toSet()
        lists.filterNot { it in existing }.forEach(files::delete)
    }

    private companion object {
        const val MAX_LENGTH = 512 shl 10
    }
}
