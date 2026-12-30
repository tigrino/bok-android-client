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

    /** Stores nothing for a network that does not exist any more. */
    fun save(id: String, names: String) {
        if (names.length > MAX_LENGTH || id !in networks.ids()) return
        try {
            files.write(id, names)
        } catch (e: IOException) {
            // The next start fetches it again.
        }
        // The network may have been deleted in the meantime by the main process.
        if (id !in networks.ids()) files.delete(id)
    }

    fun delete(id: String) = files.delete(id)

    /** Removes lists of networks that do not exist any more. */
    fun deleteOrphans() {
        val existing = networks.ids().toSet()
        files.ids().filterNot { it in existing }.forEach(files::delete)
    }

    private companion object {
        const val MAX_LENGTH = 512 shl 10
    }
}
