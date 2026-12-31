package net.tigr.bok

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import net.tigr.bok.data.Loaded
import net.tigr.bok.data.NamesStore
import net.tigr.bok.data.Network
import net.tigr.bok.data.NetworkStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Section 13.4: storage of the lists of names, with the real Keystore. */
@RunWith(AndroidJUnit4::class)
class NamesStoreTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    @get:Rule
    val state = CleanState(context)

    private val idA = "3f0c2a5e-8b1d-4c6f-9a7e-0123456789ab"
    private val idB = "7d1e4b90-2c3f-4a5b-8c6d-ba9876543210"
    private val text = "boknames1:AQQKFB4BAAAAAA"
    private val directory = File(context.noBackupFilesDir, "names")

    /** New instances for each access, so that nothing comes from memory. */
    private fun names() = NamesStore(context)

    private fun networks() = NetworkStore(context)

    private fun network(id: String = idA) = Network(
        id, "home", "bok: {}\n", "bok1:x", null, "2027-12-01T00:00:00Z", false, listOf("10.20.30.0/24"), emptyList(),
    )

    private fun lists(): List<File> = directory.listFiles().orEmpty().toList()

    private fun listFile(id: String): File = lists().single { id in it.name }

    private fun networkFile(id: String): File =
        context.noBackupFilesDir.walk().single { it.isFile && id in it.name && it.parentFile != directory }

    private fun ByteArray.contains(part: ByteArray): Boolean =
        (0..size - part.size).any { start -> part.indices.all { this[start + it] == part[it] } }

    private fun saveBoth() {
        networks().save(network(idA))
        networks().save(network(idB))
        names().save(idA, text)
        names().save(idB, text + "b")
    }

    @Test
    fun aListIsKeptForEachNetwork() {
        saveBoth()
        assertEquals(text, names().load(idA))
        assertEquals(text + "b", names().load(idB))
        assertEquals("a file of its own", 2, lists().size)
    }

    @Test
    fun aListIsReplaced() {
        saveBoth()
        for (next in listOf("boknames1:AA", text + "c", text)) {
            names().save(idA, next)
            assertEquals(next, names().load(idA))
        }
        assertEquals(text + "b", names().load(idB))
        assertEquals(2, lists().size)
    }

    @Test
    fun aMissingListIsNoError() {
        assertNull(names().load(idA))
        networks().save(network(idA))
        assertNull(names().load(idA))
    }

    /** The largest text of the library, section 15.4 there. */
    @Test
    fun theLargestListIsKept() {
        networks().save(network(idA))
        val largest = "boknames1:" + "Az0-_".repeat(69906).take(349526)
        assertEquals(349536, largest.length)
        names().save(idA, largest)
        assertEquals(largest, names().load(idA))
    }

    @Test
    fun aListIsDeleted() {
        saveBoth()
        names().delete(idA)
        assertNull(names().load(idA))
        assertEquals(1, lists().size)
        assertEquals(text + "b", names().load(idB))
        assertTrue("the network stays", networks().load(idA) is Loaded.Found)
        names().delete(idA)
        names().save(idA, text)
        assertEquals(text, names().load(idA))
    }

    /** A renewal saves the network again under its id. */
    @Test
    fun aRenewalKeepsTheList() {
        saveBoth()
        networks().save(network(idA))
        assertEquals(text, names().load(idA))
    }

    @Test
    fun nothingIsStoredForAMissingNetwork() {
        networks().save(network(idA))
        // Whether this fails or is ignored is not defined.
        runCatching { names().save(idB, text) }
        assertNull(names().load(idB))
        assertEquals(emptyList<File>(), lists())
        // Also if it existed before.
        names().save(idA, text)
        networks().delete(idA)
        names().delete(idA)
        runCatching { names().save(idA, text) }
        assertEquals(emptyList<File>(), lists())
    }

    @Test
    fun badIdsHaveNoList() {
        networks().save(network(idA))
        val before = context.noBackupFilesDir.walk().toSet() - directory
        for (id in listOf("", ".", "..", "../wish", "../$idA", idA.uppercase(), "$idA ", "$idA/", "names:$idA")) {
            runCatching { names().save(id, text) }
            assertNull("<$id>", names().load(id))
            runCatching { names().delete(id) }
        }
        assertEquals("files", before, context.noBackupFilesDir.walk().toSet() - directory)
        assertTrue(networks().load(idA) is Loaded.Found)
    }

    // --- encryption

    /** Position of the nonce of 12 bytes, which the design does not define, and the decrypted content. */
    private fun decrypt(file: File, authenticated: String): Pair<Int, String>? {
        val key = CleanState.key(CleanState.keyAliases().single())
        val bytes = file.readBytes()
        for (start in 0..8) {
            val content = runCatching {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, start, 12))
                cipher.updateAAD(authenticated.toByteArray())
                cipher.pieces(bytes, start + 12)
            }.getOrNull()
            if (content != null) return start to String(content, Charsets.UTF_8)
        }
        return null
    }

    private fun encrypt(file: File, start: Int, content: String, authenticated: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, CleanState.key(CleanState.keyAliases().single()))
        cipher.updateAAD(authenticated.toByteArray())
        val sealed = cipher.pieces(content.toByteArray(), 0)
        file.writeBytes(file.readBytes().copyOf(start) + cipher.iv + sealed)
    }

    @Test
    fun theKindAndTheIdAreAuthenticated() {
        CleanState.deleteKeys()
        saveBoth()
        assertEquals(text, decrypt(listFile(idA), "names:$idA")?.second)
        for (other in listOf(idA, "names:$idB", "request:$idA", "names:", "")) assertNull(other, decrypt(listFile(idA), other))
    }

    @Test
    fun aListLargerThan512KiBIsNotUsed() {
        CleanState.deleteKeys()
        saveBoth()
        val file = listFile(idA)
        val (start, _) = decrypt(file, "names:$idA") ?: throw AssertionError("the file cannot be decrypted")
        val limit = "x".repeat(512 * 1024)
        encrypt(file, start, limit, "names:$idA")
        assertEquals("exactly 512 KiB", true, names().load(idA) == limit)
        encrypt(file, start, limit + "x", "names:$idA")
        assertNull("one byte more", names().load(idA))
        // Nor does such a text come back after it was saved.
        runCatching { names().save(idA, limit + "x") }
        assertFalse(names().load(idA) == limit + "x")
        names().save(idA, text)
        assertEquals("the next one", text, names().load(idA))
    }

    @Test
    fun aFileOfAnotherNetworkIsNoList() {
        saveBoth()
        val good = listFile(idA).readBytes()
        listFile(idB).copyTo(listFile(idA), overwrite = true)
        assertNull(names().load(idA))
        assertEquals(text + "b", names().load(idB))
        listFile(idA).writeBytes(good)
        assertEquals(text, names().load(idA))
    }

    @Test
    fun aFileOfAnotherDirectoryIsNoList() {
        saveBoth()
        val list = listFile(idA)
        val network = networkFile(idA)
        val before = list.readBytes()
        network.copyTo(list, overwrite = true)
        assertNull("a network as a list", names().load(idA))
        network.writeBytes(before)
        assertEquals("a list as a network", Loaded.Lost, networks().load(idA))
    }

    @Test
    fun noPlainTextInAnyFile() {
        val mark = "mark" + UUID.randomUUID().toString().replace("-", "")
        networks().save(network(idA))
        names().save(idA, "boknames1:$mark")
        assertEquals(1, lists().size)
        for (file in context.dataDir.walk().filter { it.isFile }) {
            assertFalse("${file.name}", file.readBytes().contains(mark.toByteArray()))
        }
    }

    /** "A list that cannot be read is no error", and the next one replaces it. */
    @Test
    fun aDamagedListIsNoError() {
        saveBoth()
        val file = listFile(idA)
        val good = file.readBytes()
        val damaged = listOf(0, 1, 12, good.size / 2, good.size - 1).map { at -> good.copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() } } +
            listOf(0, 1, 12, 20, good.size - 1).map { good.copyOf(it) } + listOf(good + 0, ByteArray(3 shl 20))
        for (bytes in damaged) {
            file.writeBytes(bytes)
            assertNull("${bytes.size} bytes", names().load(idA))
        }
        names().save(idA, text)
        assertEquals(text, names().load(idA))
    }

    // --- the key

    @Test
    fun theKeyIsNeverCreated() {
        CleanState.deleteKeys()
        names().load(idA)
        names().delete(idA)
        names().deleteOrphans()
        runCatching { names().save(idA, text) }
        assertEquals("without a network", emptySet<String>(), CleanState.keyAliases())
        networks().save(network(idA))
        names().save(idA, text)
        CleanState.deleteKeys()
        assertNull("the key is gone", names().load(idA))
        runCatching { names().save(idA, text) }
        names().deleteOrphans()
        assertEquals("with a network", emptySet<String>(), CleanState.keyAliases())
        assertNull(names().load(idA))
    }

    /** A list that was left over must not prevent a new import. */
    @Test
    fun listsDoNotCountForTheCreationOfTheKey() {
        saveBoth()
        val file = listFile(idA)
        val bytes = file.readBytes()
        networks().delete(idA)
        networks().delete(idB)
        directory.mkdirs()
        file.writeBytes(bytes)
        CleanState.deleteKeys()
        networks().save(network(idB))
        assertTrue(networks().load(idB) is Loaded.Found)
    }

    @Test
    fun listsDoNotCountAsLostNetworks() {
        saveBoth()
        listFile(idA).writeBytes(byteArrayOf(1, 2, 3))
        val listing = networks().list()
        assertEquals(0, listing.lost)
        assertEquals(0, listing.unavailable)
        assertEquals(2, listing.networks.size)
    }

    // --- lists without a network

    @Test
    fun listsWithoutANetworkAreRemoved() {
        saveBoth()
        val file = listFile(idB)
        val bytes = file.readBytes()
        networks().delete(idB)
        file.writeBytes(bytes)
        names().deleteOrphans()
        assertFalse("the list without a network", file.exists())
        assertEquals(text, names().load(idA))
        names().deleteOrphans()
        assertEquals(text, names().load(idA))
    }

    /** Only the file of the network counts, not whether it can be read. */
    @Test
    fun theListOfALostNetworkStays() {
        saveBoth()
        val network = networkFile(idA)
        val good = network.readBytes()
        network.writeBytes(byteArrayOf(1, 2, 3))
        names().deleteOrphans()
        network.writeBytes(good)
        assertEquals(text, names().load(idA))
    }

    /** The main process removes lists while the process of the VPN writes one. The reader sees an old or a new list. */
    @Test
    fun removingDoesNotDisturbWriting() {
        saveBoth()
        val writer = background { for (i in 1..50) names().save(idA, "$text$i") }
        val seen = mutableListOf<String?>()
        while (!writer.isDone) {
            names().deleteOrphans()
            seen += names().load(idA)
        }
        writer.within(5, "save")
        assertTrue("$seen", seen.all { it != null && it.startsWith(text) })
        assertEquals("${text}50", names().load(idA))
        assertNotNull(names().load(idB))
    }

    /** The Keystore of Android 8 and 9 cannot take a large text at once. */
    private fun Cipher.pieces(data: ByteArray, start: Int): ByteArray {
        val result = ByteArrayOutputStream()
        for (i in start until data.size step 4096) update(data, i, minOf(4096, data.size - i))?.let { result.write(it, 0, it.size) }
        return result.toByteArray() + doFinal()
    }
}
