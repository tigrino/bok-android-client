package io.github.tigrino.bok.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Keeps the networks encrypted with a key that never leaves the Android Keystore. The screens
 * and the VPN service run in different processes and share these files. Only the screens write.
 */
class NetworkStore(context: Context) {
    private val dir = File(context.noBackupFilesDir, "networks").apply { mkdirs() }
    private val activeFile = AtomicFile(File(context.noBackupFilesDir, "active"))

    /** The network that always-on VPN and the switch in the system settings use. */
    var activeId: String?
        get() = runCatching { activeFile.readFully().decodeToString() }.getOrNull()?.takeIf(::isId)
        set(id) = if (id == null) activeFile.delete() else activeFile.replace(id.encodeToByteArray())

    fun list(): List<Network> = ids().mapNotNull(::load).sortedBy { it.name.lowercase() }

    /** Networks that exist but cannot be decrypted, for example after the Keystore was reset. */
    fun unreadable(): Int = ids().count { load(it) == null }

    fun load(id: String): Network? = runCatching {
        Network.fromJson(id, decrypt(file(id).readFully(), id).decodeToString())
    }.getOrNull()

    fun save(network: Network) =
        file(network.id).replace(encrypt(network.toJson().encodeToByteArray(), network.id))

    fun delete(id: String) {
        if (activeId == id) activeId = null
        file(id).delete()
    }

    private fun ids() = dir.list().orEmpty().filter(::isId)

    private fun file(id: String): AtomicFile {
        require(isId(id))
        return AtomicFile(File(dir, id))
    }

    // The id is authenticated, so that one file cannot take the place of another.
    private fun encrypt(plain: ByteArray, id: String): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(id.encodeToByteArray())
        return cipher.iv + cipher.doFinal(plain)
    }

    private fun decrypt(data: ByteArray, id: String): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, IV_LENGTH))
        cipher.updateAAD(id.encodeToByteArray())
        return cipher.doFinal(data, IV_LENGTH, data.size - IV_LENGTH)
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (store.getKey(ALIAS, null) as SecretKey?)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply { init(spec) }.generateKey()
    }

    private fun AtomicFile.replace(data: ByteArray) {
        val out = startWrite()
        try {
            out.write(data)
            finishWrite(out)
        } catch (e: Exception) {
            failWrite(out)
            throw e
        }
    }

    companion object {
        private const val PROVIDER = "AndroidKeyStore"
        private const val ALIAS = "networks"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH = 12

        fun newId(): String = UUID.randomUUID().toString()

        // Ids become file names.
        private fun isId(text: String) = Regex("[0-9a-f-]{36}").matches(text)
    }
}
