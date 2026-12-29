package io.github.tigrino.bok.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONException

data class Listing(
    val networks: List<Summary>,
    /** Can never be read again. */
    val lost: Int,
    /** Cannot be read now, perhaps later. */
    val unavailable: Int,
)

sealed interface Loaded {
    class Found(val network: Network) : Loaded
    data object Missing : Loaded
    data object Lost : Loaded
    data object Unavailable : Loaded
}

/**
 * Keeps the networks encrypted with a key that never leaves the Android Keystore. The VPN
 * service runs in another process and reads these files. Only the main process writes them.
 */
class NetworkStore(context: Context) {
    private val dir = File(context.noBackupFilesDir, "networks").apply { mkdirs() }
    private val activeFile = AtomicFile(File(context.noBackupFilesDir, "active"))

    /** The network that was switched on last. Always-on VPN uses it. */
    var activeId: String?
        get() = try {
            activeFile.readFully().decodeToString().takeIf(::isId)
        } catch (e: IOException) {
            null
        }
        set(id) {
            if (id == null) activeFile.delete() else activeFile.replace(id.encodeToByteArray())
        }

    fun list(): Listing {
        val all = ids().map(::load)
        return Listing(
            networks = all.filterIsInstance<Loaded.Found>().map { it.network.summary() }.sortedBy { it.name.lowercase() },
            lost = all.count { it == Loaded.Lost },
            unavailable = all.count { it == Loaded.Unavailable },
        )
    }

    fun load(id: String): Loaded {
        if (!isId(id)) return Loaded.Missing
        val data = try {
            file(id).readFully()
        } catch (e: FileNotFoundException) {
            return Loaded.Missing
        } catch (e: IOException) {
            return Loaded.Unavailable
        }
        return try {
            // Never creates the key: after a temporary error, that would destroy all networks.
            val key = storedKey() ?: return Loaded.Lost
            if (data.size <= IV_LENGTH) return Loaded.Lost
            Loaded.Found(Network.fromJson(id, decrypt(key, data, id).decodeToString()))
        } catch (e: AEADBadTagException) {
            Loaded.Lost
        } catch (e: KeyPermanentlyInvalidatedException) {
            Loaded.Lost
        } catch (e: JSONException) {
            Loaded.Lost
        } catch (e: GeneralSecurityException) {
            Loaded.Unavailable
        } catch (e: IOException) {
            Loaded.Unavailable
        }
    }

    fun save(network: Network) = synchronized(LOCK) {
        require(isId(network.id)) { "not an id" }
        val key = storedKey() ?: createKey()
        file(network.id).replace(encrypt(key, network.toJson().encodeToByteArray(), network.id))
    }

    fun delete(id: String) {
        if (!isId(id)) return
        if (activeId == id) activeId = null
        file(id).delete()
    }

    // AtomicFile keeps an unfinished new version beside the file. It is not an id.
    private fun ids() = dir.list().orEmpty().filter(::isId)

    private fun file(id: String) = AtomicFile(File(dir, id))

    // The id is authenticated, so that one file cannot take the place of another.
    private fun encrypt(key: SecretKey, plain: ByteArray, id: String): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(id.encodeToByteArray())
        return cipher.iv + cipher.doFinal(plain)
    }

    private fun decrypt(key: SecretKey, data: ByteArray, id: String): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 0, IV_LENGTH))
        cipher.updateAAD(id.encodeToByteArray())
        return cipher.doFinal(data, IV_LENGTH, data.size - IV_LENGTH)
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
        private const val PROVIDER = "AndroidKeyStore"
        private const val ALIAS = "networks"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH = 12
        private val LOCK = Any()
        private val ID = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

        fun newId(): String = UUID.randomUUID().toString()

        // Ids become file names.
        private fun isId(text: String) = ID.matches(text)
    }
}

fun AtomicFile.replace(data: ByteArray) {
    val out = startWrite()
    try {
        out.write(data)
        finishWrite(out)
    } catch (e: IOException) {
        failWrite(out)
        throw e
    }
}
