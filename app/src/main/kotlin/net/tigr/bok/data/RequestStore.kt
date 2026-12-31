package net.tigr.bok.data

import android.content.Context
import org.json.JSONObject

/**
 * An open request to join a network, or to renew the certificate of the network with the same id.
 * [state] contains private keys.
 */
class Request(
    val id: String,
    val renewal: Boolean,
    /** Of the device. */
    val name: String,
    val request: String,
    /** The code of the device. */
    val check: String,
    val state: String,
    /** Milliseconds since 1970. */
    val asked: Long,
    /** The code of the network as the user has typed it, null if nothing was typed yet. */
    val networkCode: String? = null,
) {
    fun withNetworkCode(code: String?) = Request(id, renewal, name, request, check, state, asked, code)

    fun summary() = RequestSummary(id, renewal, name, asked)

    fun toJson(): String = JSONObject()
        .put("renewal", renewal)
        .put("name", name)
        .put("request", request)
        .put("check", check)
        .put("state", state)
        .put("asked", asked)
        .put("network_code", networkCode ?: JSONObject.NULL)
        .toString()

    // No secrets in logs or messages.
    override fun toString() = "Request($id)"

    companion object {
        fun fromJson(id: String, text: String): Request {
            val o = JSONObject(text)
            return Request(
                id = id,
                renewal = o.getBoolean("renewal"),
                name = o.getString("name"),
                request = o.getString("request"),
                check = o.getString("check"),
                state = o.getString("state"),
                asked = o.getLong("asked"),
                networkCode = if (o.isNull("network_code")) null else o.getString("network_code"),
            )
        }
    }
}

/** What the screens need. It contains no secret. */
data class RequestSummary(val id: String, val renewal: Boolean, val name: String, val asked: Long)

data class RequestListing(val requests: List<RequestSummary>, val lost: Int, val unavailable: Int)

/** Keeps the open requests, encrypted like the networks. Only the main process uses it. */
class RequestStore(private val context: Context) {
    private val files = SecretFiles(context, SecretFiles.REQUESTS, PURPOSE)
    private val networks = NetworkStore(context)

    /** Also removes requests whose result was stored, but which a crash has kept from being deleted. */
    fun list(): RequestListing = SecretFiles.locked(context) {
        files.deleteRemains()
        val all = files.ids().map(::read)
        val (finished, open) = all.mapNotNull { (it as? Content.Found)?.value }.partition(::isFinished)
        finished.forEach { files.delete(it.id) }
        RequestListing(
            requests = open.map { it.summary() }.sortedBy { it.asked },
            lost = all.count { it == Content.Lost },
            unavailable = all.count { it == Content.Unavailable },
        )
    }

    /** Null if it is missing or cannot be read. */
    fun load(id: String): Request? = (read(id) as? Content.Found)?.value

    /** There is only one request for a new network, so another one is deleted after this one is stored. */
    fun save(request: Request): Unit = SecretFiles.locked(context) {
        files.write(request.id, request.toJson())
        if (!request.renewal) {
            files.ids().filter { it != request.id && load(it)?.renewal == false }.forEach(files::delete)
        }
    }

    /** Changes a stored request. Does nothing if it is gone or cannot be read. */
    fun change(id: String, edit: (Request) -> Request): Unit = SecretFiles.locked(context) {
        load(id)?.let { files.write(id, edit(it).toJson()) }
    }

    fun delete(id: String): Unit = SecretFiles.locked(context) { files.delete(id) }

    /** See [NetworkStore.deleteLost]. */
    fun deleteLost() = networks.deleteLost()

    private fun read(id: String): Content<Request> = files.read(id) { Request.fromJson(id, it) }

    private fun isFinished(request: Request): Boolean {
        val network = networks.load(request.id)
        return if (request.renewal) {
            (network as? Loaded.Found)?.network?.renewedBy == request.check
        } else {
            network != Loaded.Missing
        }
    }

    internal companion object {
        /** Keeps a request from being read as a network. */
        const val PURPOSE = "request:"
    }
}
