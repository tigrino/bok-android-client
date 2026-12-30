package io.github.tigrino.bok.vpn

import android.content.Context
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * The log of the library and of the service. It stays on the device. It is not essential, so errors
 * while writing it are ignored.
 */
class LogFile(context: Context) {
    private val file = File(context.noBackupFilesDir, "bok.log")

    /** Opened for appending, so that several writers do not overwrite each other. */
    private fun open() = FileOutputStream(file, true)

    /** For the library. Null if the file cannot be opened. */
    fun descriptor(): ParcelFileDescriptor? = try {
        open().use { ParcelFileDescriptor.dup(it.fd) }
    } catch (e: IOException) {
        null
    }

    fun add(message: String) = try {
        open().use {
            it.write("${Instant.now().truncatedTo(ChronoUnit.SECONDS)} app: $message\n".encodeToByteArray())
        }
    } catch (e: IOException) {
        // See above.
    }

    fun tail(): String {
        if (!file.exists()) return ""
        return RandomAccessFile(file, "r").use { f ->
            f.seek((f.length() - TAIL_BYTES).coerceAtLeast(0))
            val data = ByteArray(TAIL_BYTES)
            var length = 0
            while (length < data.size) {
                val n = f.read(data, length, data.size - length)
                if (n < 0) break
                length += n
            }
            data.decodeToString(0, length)
        }
    }

    /** Cuts the file instead of deleting it, because the library keeps it open. */
    fun clear() = try {
        FileOutputStream(file).close()
    } catch (e: IOException) {
        // See above.
    }

    fun limit() {
        if (file.length() > MAX_BYTES) clear()
    }

    private companion object {
        const val MAX_BYTES = 1L shl 20
        const val TAIL_BYTES = 64 shl 10
    }
}
