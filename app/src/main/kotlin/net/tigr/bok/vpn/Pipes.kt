package net.tigr.bok.vpn

import android.os.ParcelFileDescriptor
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.concurrent.thread

/** The largest text that is passed through a pipe, in bytes. */
const val MAX_NAMES = 2 shl 20

/** A text for another process, which can be larger than Android allows in a call. It is written in a thread of its own. */
fun send(text: String): ParcelFileDescriptor {
    val (from, to) = ParcelFileDescriptor.createPipe()
    thread(name = "pipe") {
        try {
            ParcelFileDescriptor.AutoCloseOutputStream(to).use { it.write(text.encodeToByteArray()) }
        } catch (e: IOException) {
            // The other process has ended or does not want it.
        }
    }
    return from
}

/** Reads a text to its end, and closes the pipe. */
fun ParcelFileDescriptor.receive(limit: Int): String = ParcelFileDescriptor.AutoCloseInputStream(this).use { stream ->
    val data = ByteArrayOutputStream()
    val buffer = ByteArray(64 shl 10)
    while (true) {
        val n = stream.read(buffer)
        if (n < 0) break
        if (data.size() + n > limit) throw IOException("too large")
        data.write(buffer, 0, n)
    }
    data.toString("UTF-8")
}
