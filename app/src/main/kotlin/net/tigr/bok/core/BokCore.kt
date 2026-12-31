package net.tigr.bok.core

/**
 * The functions of the Bok library that the app uses, from its C interface, version [INTERFACE].
 *
 * All methods can block and must not be called on the main thread. Results are the texts of
 * the library, see [CheckResult] and [NodeStatus]. Errors are texts, null means success.
 */
interface BokCore {
    fun version(): String
    fun check(config: String, keys: String, pki: String?): String

    /**
     * Takes ownership of [tunFd] and [namesFd] in every case, also if it fails. Works on a duplicate of [logFd].
     * [names] is the text of [StoredNames] from an earlier connection. [namesFd] is one end of a pair of sockets for the
     * names that do not belong to the network, or -1 if the node answers no lookups.
     */
    fun startNames(config: String, keys: String, pki: String?, names: String?, tunFd: Int, logFd: Int, namesFd: Int): String?

    /**
     * The devices of the network, see [HostList] and [storedNames]. With arguments they come from [names], and [pki] can be
     * without the key. Without any, they are those of the node that runs or was the last to run.
     */
    fun names(config: String?, pki: String?, names: String?): String

    /** Blocks until the node has stopped and returns the reason, or null after a normal stop. */
    fun await(): String?

    /** Returns when the node has stopped. It also ends a start in progress. */
    fun stop()
    fun rebind()
    fun status(): String

    /** Creates new keys and a request to join a network. See [RequestResult]. */
    fun enrollRequest(name: String): String

    /**
     * Opens the reply to a request. See [ReplyResult]. [knownCa] is null for a new network only: the
     * library cannot know that a request renews a network, and accepts any CA without it.
     */
    fun enrollOpen(state: String, reply: String, knownCa: String?): String

    /**
     * Opens an invitation, which contains the private key of this device. See [ReplyResult]. [knownCa] is
     * null for a new network. [password] is only needed for an encrypted invitation. [scanned] must be true
     * only for a text from the camera of this app: anything else could have been replaced on its way, and the
     * library accepts it only with a password.
     */
    fun inviteOpen(invitation: String, scanned: Boolean, password: String?, knownCa: String?): String

    /**
     * Tells the node that runs which settings it uses, and lets it ask for updates of the network if [ask] is true. [used], [seen] and
     * [problemWith] are times as in a reply. [problem] says why the update of [problemWith] is not in use.
     */
    fun updateBegin(used: String?, seen: String?, ask: Boolean, problem: String?, problemWith: String?): String?

    /**
     * Blocks until the next event and returns it, or null when the node has ended or none runs. See [UpdateEvent]. It can contain
     * private keys.
     */
    fun updateWait(): String?

    companion object {
        const val INTERFACE = 1

        /** The version of the format of invitations. */
        const val INVITE = 1

        /** The version of the functions for names. */
        const val NAMES = 1

        /** The version of the functions for updates of a network. */
        const val UPDATE = 1

        /** The version of the formats of requests and replies. */
        const val ENROLL = 1
    }
}

/** An error if the library does not have the interface that this app was written for. */
fun BokCore.interfaceError(): String? {
    val found = interfaceOf(version())
    return if (found == BokCore.INTERFACE) null else "The library has the interface $found instead of ${BokCore.INTERFACE}"
}

/** An error if the library does not have the functions for names that this app was written for. */
fun BokCore.namesError(): String? {
    interfaceError()?.let { return it }
    val found = namesOf(version())
    return if (found == BokCore.NAMES) null else "The library has the version $found for names instead of ${BokCore.NAMES}"
}

/** An error if the library does not have the functions for updates that this app was written for. */
fun BokCore.updateError(): String? {
    namesError()?.let { return it }
    val found = updateOf(version())
    return if (found == BokCore.UPDATE) null else "The library has the version $found for updates instead of ${BokCore.UPDATE}"
}

/** An error if the library cannot create requests and open replies in the form that this app was written for. */
fun BokCore.enrollError(): String? {
    interfaceError()?.let { return it }
    val found = enrollOf(version())
    return if (found == BokCore.ENROLL) null else "The library has the version $found for joining instead of ${BokCore.ENROLL}"
}

/** An error if the library cannot open invitations in the form that this app was written for. */
fun BokCore.inviteError(): String? {
    interfaceError()?.let { return it }
    val found = inviteOf(version())
    return if (found == BokCore.INVITE) null else "The library has the version $found for invitations instead of ${BokCore.INVITE}"
}
