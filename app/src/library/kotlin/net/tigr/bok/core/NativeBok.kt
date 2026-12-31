package net.tigr.bok.core

import android.os.ParcelFileDescriptor

fun createBok(): BokCore = NativeBok

/** The Bok library. Its state belongs to the process, so there is only one object. */
private object NativeBok : BokCore {
    override fun version() = Native.version().text().orEmpty()

    override fun check(config: String, keys: String, pki: String?) =
        Native.check(config.toByteArray(), keys.toByteArray(), pki?.toByteArray()).text().orEmpty()

    override fun startNames(config: String, keys: String, pki: String?, names: String?, tunFd: Int, logFd: Int, namesFd: Int): String? {
        val texts = try {
            arrayOf(config.toByteArray(), keys.toByteArray(), pki?.toByteArray(), names?.toByteArray())
        } catch (e: OutOfMemoryError) {
            // The library, which would close them, is not reached.
            ParcelFileDescriptor.adoptFd(tunFd).close()
            if (namesFd >= 0) ParcelFileDescriptor.adoptFd(namesFd).close()
            throw e
        }
        return Native.startNames(texts[0]!!, texts[1]!!, texts[2], texts[3], tunFd, logFd, namesFd).text()
    }

    override fun names(config: String?, pki: String?, names: String?) =
        Native.names(config?.toByteArray(), pki?.toByteArray(), names?.toByteArray()).text().orEmpty()

    override fun await() = Native.await().text()
    override fun stop() = Native.stop()
    override fun rebind() = Native.rebind()
    override fun status() = Native.status().text().orEmpty()

    override fun enrollRequest(name: String) = Native.enrollRequest(name.toByteArray()).text().orEmpty()

    override fun enrollOpen(state: String, reply: String, knownCa: String?) =
        Native.enrollOpen(state.toByteArray(), reply.toByteArray(), knownCa?.toByteArray()).text().orEmpty()

    override fun inviteOpen(invitation: String, scanned: Boolean, password: String?, knownCa: String?) =
        Native.inviteOpen(invitation.toByteArray(), scanned, password?.toByteArray(), knownCa?.toByteArray()).text().orEmpty()

    override fun updateBegin(used: String?, seen: String?, ask: Boolean, problem: String?, problemWith: String?) =
        Native.updateBegin(used?.toByteArray(), seen?.toByteArray(), ask, problem?.toByteArray(), problemWith?.toByteArray()).text()

    override fun updateWait() = Native.updateWait().text()

    private fun ByteArray?.text() = this?.toString(Charsets.UTF_8)
}

/** Implemented in bok_jni.c. Texts are UTF-8. */
private object Native {
    init {
        System.loadLibrary("bokjni")
    }

    @JvmStatic external fun version(): ByteArray?
    @JvmStatic external fun check(config: ByteArray, keys: ByteArray, pki: ByteArray?): ByteArray?
    @JvmStatic external fun startNames(
        config: ByteArray, keys: ByteArray, pki: ByteArray?, names: ByteArray?, tunFd: Int, logFd: Int, namesFd: Int,
    ): ByteArray?
    @JvmStatic external fun names(config: ByteArray?, pki: ByteArray?, names: ByteArray?): ByteArray?
    @JvmStatic external fun await(): ByteArray?
    @JvmStatic external fun stop()
    @JvmStatic external fun rebind()
    @JvmStatic external fun status(): ByteArray?
    @JvmStatic external fun enrollRequest(name: ByteArray): ByteArray?
    @JvmStatic external fun enrollOpen(state: ByteArray, reply: ByteArray, knownCa: ByteArray?): ByteArray?
    @JvmStatic external fun inviteOpen(invitation: ByteArray, scanned: Boolean, password: ByteArray?, knownCa: ByteArray?): ByteArray?
    @JvmStatic external fun updateBegin(
        used: ByteArray?, seen: ByteArray?, ask: Boolean, problem: ByteArray?, problemWith: ByteArray?,
    ): ByteArray?
    @JvmStatic external fun updateWait(): ByteArray?
}
