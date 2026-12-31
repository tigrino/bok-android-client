package net.tigr.bok

import android.content.Context
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import net.tigr.bok.core.Agreement
import net.tigr.bok.core.FixedName
import net.tigr.bok.data.KeyMissingException
import net.tigr.bok.data.Listing
import net.tigr.bok.data.Loaded
import net.tigr.bok.data.Network
import net.tigr.bok.data.NetworkStore
import net.tigr.bok.data.Summary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Section 4: storage of networks, with the real Keystore. */
@RunWith(AndroidJUnit4::class)
class NetworkStoreTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    @get:Rule
    val state = CleanState(context)

    private val idA = "3f0c2a5e-8b1d-4c6f-9a7e-0123456789ab"
    private val idB = "7d1e4b90-2c3f-4a5b-8c6d-ba9876543210"
    private val badIds = listOf(
        "", " ", ".", "..", "wish", "../wish", "1-1-1-1-1", idA.uppercase(), idA.replace("-", ""),
        "$idA ", " $idA", "$idA\n", "$idA/", "../$idA", "{$idA}", idA.replace('f', 'g'), idA + "0",
    )

    /** A new instance for each access, so that nothing comes from memory. */
    private fun store() = NetworkStore(context)

    private fun network(id: String = idA, name: String = "home", mark: String = "x") = Network(
        id = id,
        name = name,
        config = "bok: {}\n# $mark config\n",
        keys = "bok1:$mark",
        pki = Network.pki("$mark ca", "$mark cert", "$mark key"),
        notAfter = "2027-12-01T00:00:00Z",
        allTraffic = true,
        routes = listOf("10.20.30.0/24", "0.0.0.0/0", "::/0"),
        dnsServers = listOf("192.0.2.53"),
        excludedApps = setOf("com.example.a"),
    )

    private fun assertFound(expected: Network) {
        val loaded = store().load(expected.id)
        assertTrue("$loaded", loaded is Loaded.Found)
        val network = (loaded as Loaded.Found).network
        assertEquals(expected.id, network.id)
        assertEquals(expected.name, network.name)
        assertEquals(expected.config, network.config)
        assertEquals(expected.keys, network.keys)
        assertEquals(expected.pki, network.pki)
        assertEquals(expected.notAfter, network.notAfter)
        assertEquals(expected.allTraffic, network.allTraffic)
        assertEquals(expected.routes, network.routes)
        assertEquals(expected.dnsServers, network.dnsServers)
        assertEquals(expected.excludedApps, network.excludedApps)
    }

    private fun files(directory: File): List<File> = directory.walk().filter { it.isFile }.toList()

    /** All files except caches and those that the system libraries write about code profiles. */
    private fun storedFiles(): Set<File> = files(context.dataDir).filterNot {
        it.startsWith(context.cacheDir) || it.startsWith(context.codeCacheDir) || it.name.contains("profile")
    }.toSet()

    private fun filesOf(id: String) = files(context.noBackupFilesDir).filter { it.name.contains(id) }

    private fun fileOf(id: String): File = filesOf(id).single()

    private fun ByteArray.contains(part: ByteArray): Boolean =
        (0..size - part.size).any { start -> part.indices.all { this[start + it] == part[it] } }

    @Test
    fun savedNetworkCanBeLoaded() {
        store().save(network(idA, "home", "a"))
        store().save(network(idB, "work", "b"))
        assertFound(network(idA, "home", "a"))
        assertFound(network(idB, "work", "b"))
    }

    @Test
    fun saveReplacesTheNetwork() {
        store().save(network(mark = "old"))
        store().save(network(name = "new name", mark = "new"))
        assertFound(network(name = "new name", mark = "new"))
        assertEquals(1, filesOf(idA).size)
        assertEquals(1, store().list().networks.size)
    }

    @Test
    fun changedExcludedAppsAreStored() {
        store().save(network())
        store().save(network().withExcludedApps(setOf("com.example.b", "com.example.c")))
        val loaded = store().load(idA) as Loaded.Found
        assertEquals(setOf("com.example.b", "com.example.c"), loaded.network.excludedApps)
    }

    /** Section 9.2: the fields for a renewal and for the comparison with an invitation. */
    @Test
    fun originAndDeviceAreStored() {
        fun joined(addresses: List<String>?) = network().let {
            Network(
                it.id, it.name, it.config, it.keys, it.pki, it.notAfter, it.allTraffic, it.routes, it.dnsServers, it.excludedApps,
                created = "2026-12-30T00:00:00Z", renewedBy = null, deviceName = "phone", addresses = addresses,
            )
        }
        for (addresses in listOf(listOf("10.20.30.7/24", "2001:db8::7/64"), null)) {
            store().save(joined(addresses))
            for (network in listOf(joined(addresses), joined(addresses).withExcludedApps(setOf("com.example.b")))) {
                store().save(network)
                assertFound(network)
                val loaded = (store().load(idA) as Loaded.Found).network
                assertEquals("2026-12-30T00:00:00Z", loaded.created)
                assertEquals(null, loaded.renewedBy)
                assertEquals("phone", loaded.deviceName)
                assertEquals(addresses, loaded.addresses)
            }
        }
    }

    /** Sections 4 and 13.2: what the user has agreed to is stored, and the screens get it. */
    @Test
    fun theAgreementIsStored() {
        val agreement = Agreement(
            "example.com", listOf(FixedName("printer.example.com", listOf("192.0.2.10", "2001:db8::10"))), listOf("example.net"), listOf("example.org"),
        )
        store().save(network())
        assertNull((store().load(idA) as Loaded.Found).network.agreed)
        assertNull(store().list().networks.single().agreed)
        store().save(network().withAgreement(agreement))
        assertFound(network())
        assertEquals(agreement, (store().load(idA) as Loaded.Found).network.agreed)
        assertEquals(agreement, store().list().networks.single().agreed)
    }

    @Test
    fun noPlainTextInAnyFile() {
        val mark = "mark" + UUID.randomUUID().toString().replace("-", "")
        store().save(network(name = "$mark name", mark = mark))
        store().activeId = idA
        assertTrue(files(context.dataDir).isNotEmpty())
        assertEquals(1, filesOf(idA).size)
        for (file in files(context.dataDir)) {
            val bytes = file.readBytes()
            assertFalse("UTF-8 in ${file.name}", bytes.contains(mark.toByteArray(Charsets.UTF_8)))
            assertFalse("UTF-16 in ${file.name}", bytes.contains(mark.toByteArray(Charsets.UTF_16LE)))
        }
    }

    @Test
    fun filesAreOnlyInTheDirectoryWithoutBackup() {
        val before = storedFiles()
        store().save(network())
        store().activeId = idA
        val created = storedFiles() - before
        assertTrue(created.isNotEmpty())
        assertEquals(emptyList<File>(), created.filterNot { it.startsWith(context.noBackupFilesDir) })
    }

    @Test
    fun sameContentIsEncryptedDifferentlyEachTime() {
        store().save(network())
        val first = fileOf(idA).readBytes()
        store().save(network())
        assertFalse(first.contentEquals(fileOf(idA).readBytes()))
    }

    @Test
    fun keyIsAesWith256BitsAndCannotBeExported() {
        CleanState.deleteKeys()
        store().save(network())
        val key = CleanState.key(CleanState.keyAliases().single()) as SecretKey
        assertNull(key.encoded)
        assertEquals("AES", key.algorithm)
        val info = SecretKeyFactory.getInstance(key.algorithm, "AndroidKeyStore")
            .getKeySpec(key, KeyInfo::class.java) as KeyInfo
        assertEquals(256, info.keySize)
        assertEquals(listOf(KeyProperties.BLOCK_MODE_GCM), info.blockModes.toList())
        assertFalse(info.isUserAuthenticationRequired)
    }

    @Test
    fun onlySaveCreatesTheKey() {
        CleanState.deleteKeys()
        val store = store()
        store.load(idA)
        store.list()
        store.activeId = idA
        store.delete(idA)
        assertEquals(emptySet<String>(), CleanState.keyAliases())
        store.save(network())
        assertNotEquals(emptySet<String>(), CleanState.keyAliases())
    }

    @Test
    fun unknownNetworkIsMissing() {
        assertEquals(Loaded.Missing, store().load(idA))
        store().save(network(idA))
        assertEquals(Loaded.Missing, store().load(idB))
    }

    @Test
    fun renamedFileIsLost() {
        store().save(network(idA))
        val file = fileOf(idA)
        assertTrue(file.renameTo(File(file.parentFile, file.name.replace(idA, idB))))
        assertEquals(Loaded.Lost, store().load(idB))
        assertEquals(Loaded.Missing, store().load(idA))
        assertEquals(Listing(emptyList(), lost = 1, unavailable = 0), store().list())
    }

    @Test
    fun fileOfAnotherNetworkIsLost() {
        store().save(network(idA, "home"))
        store().save(network(idB, "work"))
        fileOf(idA).copyTo(fileOf(idB), overwrite = true)
        assertEquals(Loaded.Lost, store().load(idB))
        assertFound(network(idA, "home"))
    }

    @Test
    fun damagedFileIsLost() {
        store().save(network())
        val file = fileOf(idA)
        val good = file.readBytes()
        for (position in listOf(0, 1, 12, good.size / 2, good.size - 1)) {
            val bad = good.copyOf()
            bad[position] = (bad[position].toInt() xor 1).toByte()
            file.writeBytes(bad)
            assertEquals("changed at $position", Loaded.Lost, store().load(idA))
        }
        for (length in listOf(0, 1, 12, 20, good.size / 2, good.size - 1)) {
            file.writeBytes(good.copyOf(length))
            assertEquals("cut to $length", Loaded.Lost, store().load(idA))
        }
        file.writeBytes(good + 0.toByte())
        assertEquals("one more byte", Loaded.Lost, store().load(idA))
        file.writeBytes(good)
        assertFound(network())
    }

    @Test
    fun networksAreLostWithTheKey() {
        store().save(network(idA, "home"))
        store().save(network(idB, "work"))
        assertNotEquals(emptySet<String>(), CleanState.keyAliases())
        CleanState.deleteKeys()
        assertEquals(Loaded.Lost, store().load(idA))
        assertEquals(Listing(emptyList(), lost = 2, unavailable = 0), store().list())
        // Reading does not create a new key.
        assertEquals(emptySet<String>(), CleanState.keyAliases())
    }

    @Test
    fun saveFailsWithoutTheKeyAndChangesNothing() {
        store().save(network(idA, "home"))
        store().activeId = idA
        CleanState.deleteKeys()
        val before = storedFiles().associateWith { it.readBytes().toList() }
        for (network in listOf(network(idB, "work"), network(idA, "new"))) {
            var failed = false
            try {
                store().save(network)
            } catch (e: KeyMissingException) {
                failed = true
            }
            assertTrue("saved ${network.name}", failed)
        }
        assertEquals(emptySet<String>(), CleanState.keyAliases())
        assertEquals(before, storedFiles().associateWith { it.readBytes().toList() })
    }

    @Test
    fun importWorksAgainAfterDeleteLost() {
        store().save(network(idA, "home"))
        CleanState.deleteKeys()
        store().deleteLost()
        assertEquals(Loaded.Missing, store().load(idA))
        assertEquals(Listing(emptyList(), lost = 0, unavailable = 0), store().list())
        store().save(network(idB, "work"))
        assertFound(network(idB, "work"))
    }

    @Test
    fun deleteLostKeepsReadableNetworks() {
        store().save(network(idA, "home"))
        store().save(network(idB, "work"))
        store().activeId = idA
        fileOf(idB).writeBytes(byteArrayOf(1, 2, 3))
        assertEquals(1, store().list().lost)
        store().deleteLost()
        assertFound(network(idA, "home"))
        assertEquals(idA, store().activeId)
        assertEquals(Loaded.Missing, store().load(idB))
        assertEquals(0, store().list().lost)
        store().deleteLost()
        assertFound(network(idA, "home"))
    }

    @Test
    fun readerSeesTheOldOrTheNewContent() {
        store().save(network(mark = "0"))
        val writer = Thread { for (i in 1..30) store().save(network(mark = "$i")) }
        writer.start()
        val seen = mutableListOf<Loaded>()
        while (writer.isAlive) seen += store().load(idA)
        writer.join()
        assertEquals(emptyList<Loaded>(), seen.filter { it !is Loaded.Found })
        assertFound(network(mark = "30"))
    }

    @Test
    fun listOfNoNetworksIsEmpty() {
        assertEquals(Listing(emptyList(), lost = 0, unavailable = 0), store().list())
    }

    @Test
    fun listIsSortedWithoutRegardToCase() {
        for (name in listOf("delta", "Bravo", "alpha", "Echo", "charlie")) {
            store().save(network(NetworkStore.newId(), name))
        }
        assertEquals(listOf("alpha", "Bravo", "charlie", "delta", "Echo"), store().list().networks.map { it.name })
    }

    @Test
    fun listContainsTheFactsOfTheNetwork() {
        store().save(network())
        assertEquals(
            Summary(
                id = idA,
                name = "home",
                notAfter = "2027-12-01T00:00:00Z",
                allTraffic = true,
                routes = listOf("10.20.30.0/24", "0.0.0.0/0", "::/0"),
                dnsServers = listOf("192.0.2.53"),
                excludedApps = setOf("com.example.a"),
            ),
            store().list().networks.single(),
        )
    }

    @Test
    fun deletedNetworkIsMissing() {
        store().save(network(idA, "home"))
        store().save(network(idB, "work"))
        store().delete(idA)
        assertEquals(Loaded.Missing, store().load(idA))
        assertEquals(emptyList<File>(), filesOf(idA))
        assertEquals(listOf("work"), store().list().networks.map { it.name })
        assertFound(network(idB, "work"))
    }

    @Test
    fun activeIdIsStored() {
        assertNull(store().activeId)
        store().save(network(idA))
        store().activeId = idA
        assertEquals(idA, store().activeId)
        store().activeId = null
        assertNull(store().activeId)
    }

    @Test
    fun deletingTheActiveNetworkResetsActiveId() {
        store().save(network(idA))
        store().save(network(idB))
        store().activeId = idA
        store().delete(idB)
        assertEquals(idA, store().activeId)
        store().delete(idA)
        assertNull(store().activeId)
    }

    @Test
    fun newIdsAreDifferentUuidsInLowerCase() {
        val ids = List(50) { NetworkStore.newId() }
        assertEquals(50, ids.toSet().size)
        val form = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        ids.forEach { assertTrue(it, form.matches(it)) }
        store().save(network(ids[0]))
        assertFound(network(ids[0]))
    }

    @Test
    fun badIdIsMissing() {
        badIds.forEach { assertEquals("<$it>", Loaded.Missing, store().load(it)) }
    }

    @Test
    fun badIdIsMissingEvenIfThereIsAFile() {
        store().save(network(idA))
        val file = fileOf(idA)
        val upper = idA.uppercase()
        file.copyTo(File(file.parentFile, file.name.replace(idA, upper)))
        assertEquals(Loaded.Missing, store().load(upper))
    }

    @Test
    fun badIdCannotBeSaved() {
        store().save(network(idA))
        val before = storedFiles()
        for (id in badIds) {
            var failed = false
            try {
                store().save(network(id))
            } catch (e: Exception) {
                failed = true
            }
            assertTrue("saved <$id>", failed)
        }
        assertEquals(before, storedFiles())
        assertFound(network(idA))
    }

    @Test
    fun badIdDeletesNothing() {
        store().save(network(idA))
        val file = fileOf(idA)
        val victim = File(file.parentFile!!.parentFile, file.name.replace(idA, "victim"))
        assertTrue(victim.createNewFile())
        try {
            // Whether this fails or is ignored is not defined.
            for (id in badIds + "../victim") runCatching { store().delete(id) }
            assertTrue(victim.exists())
            assertFound(network(idA))
        } finally {
            victim.delete()
        }
    }
}
