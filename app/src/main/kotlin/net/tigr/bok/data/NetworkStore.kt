package net.tigr.bok.data

import android.content.Context
import java.io.File
import java.io.IOException
import java.util.UUID

/** Networks or requests are stored, but the key to them is missing or cannot be found at the moment. */
class KeyMissingException : IOException()

data class Listing(
    val networks: List<Summary>,
    /** Can never be read again. */
    val lost: Int,
    /** Cannot be read now, perhaps later. */
    val unavailable: Int,
)

sealed interface Loaded {
    class Found(val network: Network) : Loaded
    data object Missing : Loaded
    data object Lost : Loaded
    data object Unavailable : Loaded
}

/**
 * Keeps the networks encrypted. The VPN service runs in another process, reads these files, and writes them for updates of a network
 * with [step].
 */
class NetworkStore(private val context: Context) {
    private val files = SecretFiles(context, SecretFiles.NETWORKS, "")
    private val updates = SecretFiles(context, SecretFiles.NETWORKS, "", mayCreateKey = false)
    private val requests = SecretFiles(context, SecretFiles.REQUESTS, RequestStore.PURPOSE)
    private val activeFile = File(context.noBackupFilesDir, "active")

    /** The network that was switched on last. Always-on VPN uses it. */
    var activeId: String?
        get() = try {
            activeFile.readText().takeIf { SecretFiles.isId(it) }
        } catch (e: IOException) {
            null
        }
        set(id) {
            if (id == null) activeFile.delete() else activeFile.replace(id.encodeToByteArray())
        }

    fun list(): Listing {
        val all = files.ids().map(::load)
        return Listing(
            networks = all.filterIsInstance<Loaded.Found>().map { it.network.summary() }.sortedBy { it.name.lowercase() },
            lost = all.count { it == Loaded.Lost },
            unavailable = all.count { it == Loaded.Unavailable },
        )
    }

    fun load(id: String): Loaded = when (val content = files.read(id) { Network.fromJson(id, it) }) {
        is Content.Found -> Loaded.Found(content.value)
        Content.Missing -> Loaded.Missing
        Content.Lost -> Loaded.Lost
        Content.Unavailable -> Loaded.Unavailable
    }

    fun save(network: Network): Unit = SecretFiles.locked(context) {
        files.write(network.id, network.toJson())
    }

    /** Changes a stored network. Does nothing if it is gone or cannot be read. */
    fun change(id: String, edit: (Network) -> Network): Unit = SecretFiles.locked(context) {
        (load(id) as? Loaded.Found)?.let { save(edit(it.network)) }
    }

    /**
     * Stores something that the user has decided about [seen]. Returns false and stores nothing if another version of the network is stored
     * meanwhile, because of an update. Null: the network could not be read when it was shown.
     */
    fun replace(network: Network, seen: Network?): Boolean = SecretFiles.locked(context) {
        val present = (load(network.id) as? Loaded.Found)?.network
        val same = if (present == null || seen == null) present == null && seen == null else present.sameVersion(seen)
        if (same) save(network)
        same
    }

    /**
     * Changes a network if it is still stored in the version [version]. Returns what is stored then, or null if nothing was changed. For the
     * process of the VPN, which never creates the key and never brings a deleted network back. Throws an [IOException] if the network
     * cannot be read now, but perhaps later.
     */
    fun step(version: Network, edit: (Network) -> Network): Network? = SecretFiles.locked(context) {
        val loaded = load(version.id)
        if (loaded == Loaded.Unavailable) throw IOException("cannot be read now")
        val present = (loaded as? Loaded.Found)?.network?.takeIf(version::sameVersion) ?: return@locked null
        edit(present).also { updates.write(it.id, it.toJson()) }
    }

    /** Both networks and requests, because no new key can be created while one of them is left. */
    fun deleteLost(): Unit = SecretFiles.locked(context) {
        files.ids().filter { load(it) == Loaded.Lost }.forEach(::delete)
        requests.ids().filter { id -> requests.read(id) { Request.fromJson(id, it) } == Content.Lost }
            .forEach(requests::delete)
    }

    /** Its request goes first. After a crash in between, it could otherwise appear as an open one again. */
    fun delete(id: String): Unit = SecretFiles.locked(context) {
        requests.delete(id)
        if (activeId == id) activeId = null
        files.delete(id)
    }

    companion object {
        fun newId(): String = UUID.randomUUID().toString()
    }
}
