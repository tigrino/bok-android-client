package net.tigr.bok.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONException

internal sealed interface Content<out T> {
    class Found<out T>(val value: T) : Content<T>
    data object Missing : Content<Nothing>

    /** Can never be read again. */
    data object Lost : Content<Nothing>

    /** Cannot be read now, perhaps later. */
    data object Unavailable : Content<Nothing>
}

/**
 * A directory of files with ids as names, encrypted with a key that never leaves the Android
 * Keystore. All directories use the same key.
 *
 * @param purpose authenticated with the content, so that a file of one directory cannot be read in another
 * @param mayCreateKey false in a process or for a content that must never replace the key of the networks
 */
internal class SecretFiles(
    context: Context, directory: String, private val purpose: String, private val mayCreateKey: Boolean = true,
) {
    private val dir = File(context.noBackupFilesDir, directory).apply { mkdirs() }
    private val all = listOf(NETWORKS, REQUESTS).map { File(context.noBackupFilesDir, it) }

    fun ids(): List<String> = idsIn(dir)

    /** [parse] may throw a [JSONException] for a content that makes no sense. */
    fun <T> read(id: String, parse: (String) -> T): Content<T> {
        if (!isId(id)) return Content.Missing
        val data = try {
            file(id).readBytes()
        } catch (e: FileNotFoundException) {
            return Content.Missing
        } catch (e: IOException) {
            return Content.Unavailable
        }
        return try {
            // Never creates the key: after a temporary error, that would destroy everything.
            val key = storedKey() ?: return Content.Lost
            if (data.size < IV_LENGTH + TAG_LENGTH) return Content.Lost
            Content.Found(parse(decrypt(key, data, id).decodeToString()))
        } catch (e: AEADBadTagException) {
            Content.Lost
        } catch (e: KeyPermanentlyInvalidatedException) {
            Content.Lost
        } catch (e: JSONException) {
            Content.Lost
        } catch (e: GeneralSecurityException) {
            Content.Unavailable
        } catch (e: IOException) {
            Content.Unavailable
        } catch (e: ProviderException) {
            // Errors of the Keystore can be unchecked.
            Content.Unavailable
        }
    }

    /** Call it within [locked], except for lists of names, which have only one writer. */
    fun write(id: String, text: String) {
        require(isId(id)) { "not an id" }
        try {
            val key = storedKey() ?: if (mayCreateKey && all.all { idsIn(it).isEmpty() }) createKey() else throw KeyMissingException()
            file(id).replace(encrypt(key, text.encodeToByteArray(), id))
        } catch (e: GeneralSecurityException) {
            throw IOException(e)
        } catch (e: ProviderException) {
            throw IOException(e)
        }
    }

    fun delete(id: String) {
        if (isId(id)) file(id).delete()
    }

    /**
     * If the process dies while a file is written, an unfinished one with keys remains. Call it within [locked].
     */
    fun deleteRemains() = all.flatMap { it.listFiles().orEmpty().asList() }.filter { !isId(it.name) }.forEach { it.delete() }

    // Temporary files have other names.
    private fun idsIn(directory: File) = directory.list().orEmpty().filter(::isId)

    private fun file(id: String) = File(dir, id)

    // The id is authenticated, so that one file cannot take the place of another.
    private fun name(id: String) = (purpose + id).encodeToByteArray()

    private fun encrypt(key: SecretKey, plain: ByteArray, id: String): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(name(id))
        return cipher.iv + cipher.all(plain, 0)
    }

    private fun decrypt(key: SecretKey, data: ByteArray, id: String): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(8 * TAG_LENGTH, data, 0, IV_LENGTH))
        cipher.updateAAD(name(id))
        return cipher.all(data, IV_LENGTH)
    }

    /**
     * Passes [data] from [start] on in pieces. The Keystore of Android 8 and 9 fails with more than about 100 KiB at once, or even returns
     * only a part of the text without an error.
     */
    private fun Cipher.all(data: ByteArray, start: Int): ByteArray {
        val result = ByteArrayOutputStream(data.size + TAG_LENGTH)
        for (i in start until data.size step PIECE) update(data, i, minOf(PIECE, data.size - i))?.let { result.write(it, 0, it.size) }
        doFinal()?.let { result.write(it, 0, it.size) }
        return result.toByteArray()
    }

    private fun storedKey() = KeyStore.getInstance(PROVIDER).apply { load(null) }.getKey(ALIAS, null) as SecretKey?

    // Not bound to a screen lock or an unlocked device: the VPN must return while it is locked.
    private fun createKey(): SecretKey {
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply { init(spec) }.generateKey()
    }

    companion object {
        const val NETWORKS = "networks"
        const val REQUESTS = "requests"

        private val LOCK = Any()

        /** How many calls of [locked] are inside each other. Protected by [LOCK]. */
        private var depth = 0
        private var channel: FileChannel? = null

        /**
         * Changes of all directories happen one after the other, also those of the other process. Android releases the lock when a process
         * ends. Only the outermost call opens and closes the file, because closing it anywhere would release the lock of the whole process.
         */
        fun <T> locked(context: Context, action: () -> T): T = synchronized(LOCK) {
            if (depth == 0) {
                val opened = FileOutputStream(File(context.noBackupFilesDir, "lock")).channel
                try {
                    opened.lock()
                } catch (e: IOException) {
                    opened.close()
                    throw e
                }
                channel = opened
            }
            depth++
            try {
                action()
            } finally {
                if (--depth == 0) {
                    channel?.close()
                    channel = null
                }
            }
        }

        private const val PROVIDER = "AndroidKeyStore"
        private const val ALIAS = "networks"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH = 12
        private const val TAG_LENGTH = 16
        private const val PIECE = 32 shl 10
        private val ID = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

        // Ids become file names.
        fun isId(text: String) = ID.matches(text)
    }
}
