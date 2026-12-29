package io.github.tigrino.bok.core

/**
 * The Bok library, one method per function of its C interface, version [INTERFACE].
 *
 * All methods can block and must not be called on the main thread. Results are the texts of
 * the library, see [CheckResult] and [NodeStatus]. Errors are texts, null means success.
 */
interface BokCore {
    fun version(): String
    fun check(config: String, keys: String, pki: String?): String

    /** Takes ownership of [tunFd] in every case, also if it fails. */
    fun start(config: String, keys: String, pki: String?, tunFd: Int, logFd: Int): String?

    /** Blocks until the node has stopped and returns the reason, or null after a normal stop. */
    fun await(): String?
    fun stop()
    fun rebind()
    fun status(): String

    companion object {
        const val INTERFACE = 1
    }
}
