package io.github.tigrino.bok.core

/**
 * The functions of the Bok library that the app uses, from its C interface, version [INTERFACE].
 *
 * All methods can block and must not be called on the main thread. Results are the texts of
 * the library, see [CheckResult] and [NodeStatus]. Errors are texts, null means success.
 */
interface BokCore {
    fun version(): String
    fun check(config: String, keys: String, pki: String?): String

    /** Takes ownership of [tunFd] in every case, also if it fails. Works on a duplicate of [logFd]. */
    fun start(config: String, keys: String, pki: String?, tunFd: Int, logFd: Int): String?

    /** Blocks until the node has stopped and returns the reason, or null after a normal stop. */
    fun await(): String?

    /** Returns when the node has stopped. It also ends a start in progress. */
    fun stop()
    fun rebind()
    fun status(): String

    companion object {
        const val INTERFACE = 1
    }
}

/** An error if the library does not have the interface that this app was written for. */
fun BokCore.interfaceError(): String? {
    val found = interfaceOf(version())
    return if (found == BokCore.INTERFACE) null else "The library has the interface $found instead of ${BokCore.INTERFACE}"
}
