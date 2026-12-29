package io.github.tigrino.bok.data

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Replaces the content so that a reader in any process sees either the old or the new one. Android's
 * AtomicFile does not do that: a reader deletes the unfinished file of a writer.
 *
 * A file must not have two writers at the same time.
 */
fun File.replace(data: ByteArray) {
    val temporary = File("$path.tmp")
    try {
        FileOutputStream(temporary).use {
            it.write(data)
            it.fd.sync()
        }
        if (!temporary.renameTo(this)) throw IOException("cannot replace $name")
    } finally {
        temporary.delete() // Does nothing after the renaming.
    }
}
