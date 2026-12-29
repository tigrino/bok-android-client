package io.github.tigrino.bok.vpn

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.time.Instant
import java.time.temporal.ChronoUnit

/** The log of the library and of the service. It stays on the device. */
class LogFile(context: Context) {
    private val file = File(context.noBackupFilesDir, "bok.log")

    /** Opened for appending, so that two writers do not overwrite each other. */
    fun open(): FileOutputStream {
        if (file.length() > MAX_BYTES) file.delete()
        return FileOutputStream(file, true)
    }

    fun add(message: String) = open().use {
        it.write("${Instant.now().truncatedTo(ChronoUnit.SECONDS)} app: $message\n".encodeToByteArray())
    }

    fun tail(): String {
        if (!file.exists()) return ""
        return RandomAccessFile(file, "r").use { f ->
            f.seek((f.length() - TAIL_BYTES).coerceAtLeast(0))
            ByteArray((f.length() - f.filePointer).toInt()).also(f::readFully).decodeToString()
        }
    }

    fun clear() {
        file.delete()
    }

    private companion object {
        const val MAX_BYTES = 1L shl 20
        const val TAIL_BYTES = 64L shl 10
    }
}
