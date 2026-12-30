package net.tigr.bok

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import net.tigr.bok.data.KeyMissingException
import net.tigr.bok.data.Loaded
import net.tigr.bok.data.Network
import net.tigr.bok.data.NetworkStore
import net.tigr.bok.data.Request
import net.tigr.bok.data.RequestListing
import net.tigr.bok.data.RequestStore
import net.tigr.bok.data.RequestSummary
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Section 9.2: storage of requests, and what it means for networks, with the real Keystore. */
@RunWith(AndroidJUnit4::class)
class RequestStoreTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    @get:Rule
    val state = CleanState(context)

    private val idA = "3f0c2a5e-8b1d-4c6f-9a7e-0123456789ab"
    private val idB = "7d1e4b90-2c3f-4a5b-8c6d-ba9876543210"
    private val idC = "0a1b2c3d-4e5f-4061-8273-8495a6b7c8d9"
    private val badIds = listOf(
        "", " ", ".", "..", "wish", "../wish", "1-1-1-1-1", idA.uppercase(), idA.replace("-", ""),
        "$idA ", " $idA", "$idA\n", "$idA/", "../$idA", "{$idA}", idA.replace('f', 'g'), idA + "0", "request:$idA",
    )
    private val empty = RequestListing(emptyList(), lost = 0, unavailable = 0)

    /** New instances for each access, so that nothing comes from memory. */
    private fun requests() = RequestStore(context)

    private fun networks() = NetworkStore(context)

    private fun request(
        id: String = idA,
        renewal: Boolean = false,
        name: String = "phone",
        mark: String = "x",
        asked: Long = 1_798_588_800_123,
        networkCode: String? = null,
    ) = Request(
        id = id,
        renewal = renewal,
        name = name,
        request = "bokreq1:$mark-request",
        check = "$mark-check",
        state = "bokstate1:$mark-state",
        asked = asked,
        networkCode = networkCode,
    )

    private fun network(id: String = idA, mark: String = "x", created: String? = null, renewedBy: String? = null) = Network(
        id = id,
        name = "home",
        config = "bok: {}\n# $mark config\n",
        keys = "bok1:$mark",
        pki = Network.pki("$mark ca", "$mark cert", "$mark key"),
        notAfter = "2027-12-01T00:00:00Z",
        allTraffic = false,
        routes = listOf("10.20.30.0/24"),
        dnsServers = emptyList(),
        created = created,
        renewedBy = renewedBy,
    )

    private fun assertStored(expected: Request) {
        val found = requests().load(expected.id) ?: throw AssertionError("${expected.id} is missing")
        assertEquals(expected.id, found.id)
        assertEquals(expected.renewal, found.renewal)
        assertEquals(expected.name, found.name)
        assertEquals(expected.request, found.request)
        assertEquals(expected.check, found.check)
        assertEquals(expected.state, found.state)
        assertEquals(expected.asked, found.asked)
        assertEquals(expected.networkCode, found.networkCode)
    }

    private fun assertStored(expected: Network) {
        val loaded = networks().load(expected.id)
        assertTrue("$loaded", loaded is Loaded.Found)
        val network = (loaded as Loaded.Found).network
        assertEquals(expected.name, network.name)
        assertEquals(expected.config, network.config)
        assertEquals(expected.keys, network.keys)
        assertEquals(expected.pki, network.pki)
        assertEquals(expected.created, network.created)
        assertEquals(expected.renewedBy, network.renewedBy)
    }

    private fun ids() = requests().list().requests.map { it.id }

    private fun files(directory: File): List<File> = directory.walk().filter { it.isFile }.toList()

    private fun storedFiles(): Set<File> = files(context.dataDir).filterNot {
        it.startsWith(context.cacheDir) || it.startsWith(context.codeCacheDir) || it.name.contains("profile")
    }.toSet()

    private fun contents() = storedFiles().associateWith { it.readBytes().toList() }

    /** A request and a network with the same id have a file each. */
    private fun filesOf(id: String) = files(context.noBackupFilesDir).filter { it.name.contains(id) }

    /** Saves and returns the file that is new or has changed. */
    private fun saved(request: Request): File = changed(request.id) { requests().save(request) }

    private fun saved(network: Network): File = changed(network.id) { networks().save(network) }

    private fun changed(id: String, action: () -> Unit): File {
        val before = filesOf(id).associateWith { it.readBytes().toList() }
        action()
        return filesOf(id).single { before[it] != it.readBytes().toList() }
    }

    private fun ByteArray.contains(part: ByteArray): Boolean =
        (0..size - part.size).any { start -> part.indices.all { this[start + it] == part[it] } }

    private fun requireKeyMissing(what: String, action: () -> Unit) {
        try {
            action()
        } catch (ignored: KeyMissingException) {
            return
        }
        fail("$what: saved without the key")
    }

    // --- one request

    @Test
    fun savedRequestCanBeLoaded() {
        val new = request(idA, networkCode = "7W2T-K3N7-R1QP-EB95")
        val renewal = request(idB, renewal = true, name = "tablet", mark = "b", asked = 5)
        requests().save(new)
        requests().save(renewal)
        assertStored(new)
        assertStored(renewal)
    }

    @Test
    fun textsAreKeptExactly() {
        val text = "\"'\\/ \n\r\t\u0000\u0001\u2028\ufeff </x> \\n \u00fc\u4e2d \uD83D\uDD11 null"
        for (code in listOf(text, "", " ", "null", null)) {
            val request = Request(idA, false, text, text, text, text, Long.MAX_VALUE, code)
            requests().save(request)
            assertStored(request)
        }
    }

    @Test
    fun codeOfTheNetworkIsMissingByDefault() {
        assertNull(Request(idA, false, "phone", "a", "b", "c", 1).networkCode)
        requests().save(request())
        assertNull(requests().load(idA)!!.networkCode)
    }

    /** The code is typed during the call, after the request was stored. */
    @Test
    fun codeOfTheNetworkCanBeAddedLater() {
        requests().save(request())
        requests().save(request(networkCode = "7w2t k3n7"))
        assertStored(request(networkCode = "7w2t k3n7"))
        assertEquals(listOf(idA), ids())
    }

    @Test
    fun unknownRequestIsMissing() {
        assertNull(requests().load(idA))
        requests().save(request(idA))
        assertNull(requests().load(idB))
        networks().save(network(idC))
        assertNull(requests().load(idC))
    }

    @Test
    fun deletedRequestIsMissing() {
        requests().save(request(idA))
        requests().save(request(idB, renewal = true))
        requests().delete(idA)
        assertNull(requests().load(idA))
        assertEquals(emptyList<File>(), filesOf(idA))
        assertEquals(listOf(idB), ids())
        requests().delete(idA)
        requests().delete(idC)
        assertEquals(listOf(idB), ids())
    }

    // --- at most one request for each purpose

    @Test
    fun aNewRequestReplacesTheOneForAnotherNewNetwork() {
        requests().save(request(idA, mark = "a", asked = 1))
        requests().save(request(idB, mark = "b", asked = 2))
        assertNull(requests().load(idA))
        assertEquals(emptyList<File>(), filesOf(idA))
        assertStored(request(idB, mark = "b", asked = 2))
        assertEquals(listOf(idB), ids())
        // Also if the clock was set back meanwhile.
        requests().save(request(idC, mark = "c", asked = 0))
        assertEquals(listOf(idC), ids())
    }

    @Test
    fun aNewRequestDoesNotTouchRenewals() {
        networks().save(network(idB))
        requests().save(request(idB, renewal = true, mark = "b"))
        requests().save(request(idA, mark = "a"))
        requests().save(request(idC, mark = "c"))
        assertStored(request(idB, renewal = true, mark = "b"))
        assertStored(request(idC, mark = "c"))
        assertNull(requests().load(idA))
    }

    @Test
    fun aRenewalReplacesOnlyTheOneOfItsNetwork() {
        requests().save(request(idA, mark = "new"))
        requests().save(request(idB, renewal = true, mark = "b"))
        requests().save(request(idC, renewal = true, mark = "old"))
        requests().save(request(idC, renewal = true, mark = "c"))
        assertStored(request(idA, mark = "new"))
        assertStored(request(idB, renewal = true, mark = "b"))
        assertStored(request(idC, renewal = true, mark = "c"))
        assertEquals(1, filesOf(idC).size)
        assertEquals(3, ids().size)
    }

    /** The old request is only deleted after the new one was stored. */
    @Test
    fun aFailedSaveKeepsTheOldRequest() {
        requests().save(request(idA))
        val before = contents()
        for (id in badIds) {
            var failed = false
            try {
                requests().save(request(id, mark = "bad"))
            } catch (e: Exception) {
                failed = true
            }
            assertTrue("saved <$id>", failed)
        }
        assertEquals(before, contents())
        assertStored(request(idA))
    }

    // --- list

    @Test
    fun listOfNoRequestsIsEmpty() {
        assertEquals(empty, requests().list())
        networks().save(network())
        assertEquals(empty, requests().list())
    }

    @Test
    fun listIsSortedByTime() {
        val times = mapOf(idA to 3_000_000_000_000, idB to 20L, idC to 1_798_588_800_000)
        requests().save(request(idA, asked = times.getValue(idA)))
        requests().save(request(idB, renewal = true, asked = times.getValue(idB)))
        requests().save(request(idC, renewal = true, asked = times.getValue(idC)))
        assertEquals(listOf(idB, idC, idA), ids())
    }

    @Test
    fun listContainsNoSecret() {
        requests().save(request(idA, name = "phone", mark = "secret", asked = 1, networkCode = "secret"))
        requests().save(request(idB, renewal = true, name = "tablet", mark = "secret", asked = 2))
        val listing = requests().list()
        assertEquals(
            RequestListing(
                listOf(RequestSummary(idA, false, "phone", 1), RequestSummary(idB, true, "tablet", 2)),
                lost = 0,
                unavailable = 0,
            ),
            listing,
        )
        assertFalse("$listing", "$listing".contains("secret"))
        assertFalse("${requests().load(idA)}".contains("secret"))
    }

    // --- remains after a crash

    @Test
    fun aStoredResultRemovesTheRequestForANewNetwork() {
        requests().save(request(idA))
        networks().save(network(idA, created = "2026-12-30T00:00:00Z", renewedBy = "x-check"))
        assertEquals(empty, requests().list())
        assertNull(requests().load(idA))
        assertEquals("only the network is left", 1, filesOf(idA).size)
        assertStored(network(idA, created = "2026-12-30T00:00:00Z", renewedBy = "x-check"))
    }

    /** For a new network the id decides. */
    @Test
    fun anyNetworkWithTheIdOfANewRequestRemovesIt() {
        requests().save(request(idA))
        networks().save(network(idA))
        assertEquals(empty, requests().list())
        assertNull(requests().load(idA))
    }

    @Test
    fun aStoredResultRemovesTheRenewal() {
        networks().save(network(idA, created = "2026-12-30T00:00:00Z", renewedBy = "x-check"))
        requests().save(request(idA, renewal = true, mark = "x"))
        assertEquals(empty, requests().list())
        assertNull(requests().load(idA))
        assertEquals("only the network is left", 1, filesOf(idA).size)
        assertStored(network(idA, created = "2026-12-30T00:00:00Z", renewedBy = "x-check"))
    }

    @Test
    fun openRequestsAreNotRemains() {
        // Never renewed, renewed by an earlier request, and a new network beside another one.
        networks().save(network(idA, created = "2026-12-30T00:00:00Z"))
        networks().save(network(idB, renewedBy = "earlier-check"))
        requests().save(request(idA, renewal = true, mark = "a", asked = 1))
        requests().save(request(idB, renewal = true, mark = "b", asked = 2))
        requests().save(request(idC, mark = "earlier", asked = 3))
        assertEquals(listOf(idA, idB, idC), ids())
        assertEquals(listOf(idA, idB, idC), ids())
        assertStored(request(idA, renewal = true, mark = "a", asked = 1))
        assertStored(request(idB, renewal = true, mark = "b", asked = 2))
        assertStored(request(idC, mark = "earlier", asked = 3))
    }

    /** It can only be discarded, and stays a renewal. */
    @Test
    fun aRenewalWithoutItsNetworkStays() {
        requests().save(request(idA, renewal = true))
        assertEquals(listOf(RequestSummary(idA, true, "phone", 1_798_588_800_123)), requests().list().requests)
        assertStored(request(idA, renewal = true))
        saved(network(idA, renewedBy = "x-check")).writeBytes(byteArrayOf(1, 2, 3))
        assertEquals(Loaded.Lost, networks().load(idA))
        assertEquals(listOf(RequestSummary(idA, true, "phone", 1_798_588_800_123)), requests().list().requests)
        // A request for a new network does not take its place.
        requests().save(request(idB, asked = 5))
        assertEquals(listOf(idB, idA), ids())
    }

    @Test
    fun deletingANetworkDeletesItsRequestOnly() {
        networks().save(network(idA))
        networks().save(network(idB))
        requests().save(request(idA, renewal = true, asked = 1))
        requests().save(request(idB, renewal = true, asked = 2))
        requests().save(request(idC, asked = 3))
        networks().delete(idA)
        assertEquals(Loaded.Missing, networks().load(idA))
        assertNull(requests().load(idA))
        assertEquals(emptyList<File>(), filesOf(idA))
        assertEquals(listOf(idB, idC), ids())
        assertStored(network(idB))
    }

    // --- files

    @Test
    fun noPlainTextInAnyFile() {
        val mark = "mark" + UUID.randomUUID().toString().replace("-", "")
        val new = saved(request(idA, name = "$mark name", mark = mark, networkCode = "$mark code"))
        val renewal = saved(request(idB, renewal = true, name = "$mark name", mark = mark))
        assertTrue(new.isFile && renewal.isFile)
        for (file in files(context.dataDir)) {
            val bytes = file.readBytes()
            assertFalse("UTF-8 in ${file.name}", bytes.contains(mark.toByteArray(Charsets.UTF_8)))
            assertFalse("UTF-16 in ${file.name}", bytes.contains(mark.toByteArray(Charsets.UTF_16LE)))
        }
    }

    @Test
    fun filesAreInADirectoryOfTheirOwnWithoutBackup() {
        val before = storedFiles()
        val request = saved(request(idA))
        val network = saved(network(idB))
        val created = storedFiles() - before
        assertEquals(emptyList<File>(), created.filterNot { it.startsWith(context.noBackupFilesDir) })
        assertNotEquals(network.parentFile, request.parentFile)
    }

    @Test
    fun sameContentIsEncryptedDifferentlyEachTime() {
        val first = saved(request()).readBytes()
        assertFalse(first.contentEquals(saved(request()).readBytes()))
    }

    @Test
    fun aRequestIsNeverReadAsANetwork() {
        val networkFile = saved(network(idA))
        val requestFile = saved(request(idA, renewal = true))
        requestFile.copyTo(networkFile, overwrite = true)
        assertEquals(Loaded.Lost, networks().load(idA))
        assertEquals(1, networks().list().lost)
        // The request itself is still in its place.
        assertStored(request(idA, renewal = true))
        assertTrue(requestFile.renameTo(networkFile))
        assertEquals(Loaded.Lost, networks().load(idA))
        assertNull(requests().load(idA))
    }

    @Test
    fun aNetworkIsNeverReadAsARequest() {
        val networkFile = saved(network(idA))
        val requestFile = saved(request(idA, renewal = true))
        networkFile.copyTo(requestFile, overwrite = true)
        assertNull(requests().load(idA))
        assertEquals(RequestListing(emptyList(), lost = 1, unavailable = 0), requests().list())
        assertStored(network(idA))
    }

    @Test
    fun aRenamedRequestIsLost() {
        val file = saved(request(idA))
        assertTrue(file.renameTo(File(file.parentFile, file.name.replace(idA, idB))))
        assertNull(requests().load(idA))
        assertNull(requests().load(idB))
        assertEquals(RequestListing(emptyList(), lost = 1, unavailable = 0), requests().list())
    }

    @Test
    fun aDamagedRequestIsLostAndTheOthersAreNot() {
        requests().save(request(idB, renewal = true))
        val file = saved(request(idA))
        val good = file.readBytes()
        val bad = listOf(0, 1, 12, good.size / 2, good.size - 1).map { position ->
            good.copyOf().also { it[position] = (it[position].toInt() xor 1).toByte() }
        } + listOf(0, 1, 12, 20, good.size / 2, good.size - 1).map { good.copyOf(it) } + listOf(good + 0.toByte())
        bad.forEachIndexed { number, bytes ->
            file.writeBytes(bytes)
            assertNull("damage $number", requests().load(idA))
            val listing = requests().list()
            assertEquals("damage $number", 1, listing.lost)
            assertEquals("damage $number", listOf(idB), listing.requests.map { it.id })
        }
        file.writeBytes(good)
        assertStored(request(idA))
    }

    @Test
    fun aReaderSeesTheOldOrTheNewRequest() {
        requests().save(request(mark = "0"))
        val writer = Thread { for (i in 1..30) requests().save(request(mark = "$i")) }
        writer.start()
        var missing = 0
        while (writer.isAlive) if (requests().load(idA) == null) missing++
        writer.join()
        assertEquals(0, missing)
        assertStored(request(mark = "30"))
    }

    @Test
    fun badIdsAreMissing() {
        requests().save(request(idA))
        for (id in badIds) assertNull("<$id>", requests().load(id))
    }

    @Test
    fun badIdsDeleteNothing() {
        val file = saved(request(idA))
        val network = saved(network(idB))
        val victim = File(file.parentFile!!.parentFile, file.name.replace(idA, "victim"))
        assertTrue(victim.createNewFile())
        try {
            // Whether this fails or is ignored is not defined.
            val paths = listOf("../victim", "../${network.parentFile!!.name}/$idB")
            for (id in badIds + paths) runCatching { requests().delete(id) }
            assertTrue(victim.exists())
            assertStored(request(idA))
            assertStored(network(idB))
        } finally {
            victim.delete()
        }
    }

    // --- the key

    @Test
    fun requestsAndNetworksUseTheSameKey() {
        CleanState.deleteKeys()
        requests().save(request(idA))
        val keys = CleanState.keyAliases()
        assertEquals(1, keys.size)
        networks().save(network(idB))
        assertEquals(keys, CleanState.keyAliases())
        assertStored(request(idA))
        assertStored(network(idB))
    }

    @Test
    fun onlySaveCreatesTheKey() {
        CleanState.deleteKeys()
        requests().load(idA)
        requests().list()
        requests().delete(idA)
        requests().deleteLost()
        assertEquals(emptySet<String>(), CleanState.keyAliases())
        requests().save(request())
        assertNotEquals(emptySet<String>(), CleanState.keyAliases())
    }

    @Test
    fun requestsAreLostWithTheKey() {
        requests().save(request(idA))
        requests().save(request(idB, renewal = true))
        CleanState.deleteKeys()
        assertNull(requests().load(idA))
        assertEquals(RequestListing(emptyList(), lost = 2, unavailable = 0), requests().list())
        assertEquals(emptySet<String>(), CleanState.keyAliases())
    }

    /** No new key as long as a file of either kind exists. */
    @Test
    fun saveFailsWithoutTheKeyAndChangesNothing() {
        fun requireRefused(what: String) {
            CleanState.deleteKeys()
            val before = contents()
            requireKeyMissing("$what, network") { networks().save(network(idC)) }
            requireKeyMissing("$what, new request") { requests().save(request(idC)) }
            requireKeyMissing("$what, renewal") { requests().save(request(idC, renewal = true)) }
            requireKeyMissing("$what, same id") { requests().save(request(idA)) }
            assertEquals(emptySet<String>(), CleanState.keyAliases())
            assertEquals(what, before, contents())
        }
        requests().save(request(idA))
        requireRefused("only a request is stored")
        requests().deleteLost()
        networks().save(network(idA))
        requireRefused("only a network is stored")
    }

    @Test
    fun eachDeleteLostRemovesBothKinds() {
        val removals = listOf<Pair<String, () -> Unit>>(
            "of the networks" to { networks().deleteLost() },
            "of the requests" to { requests().deleteLost() },
        )
        for ((what, deleteLost) in removals) {
            networks().save(network(idA))
            requests().save(request(idA, renewal = true))
            requests().save(request(idB))
            CleanState.deleteKeys()
            deleteLost()
            assertEquals(what, emptyList<File>(), filesOf(idA) + filesOf(idB))
            assertEquals(what, empty, requests().list())
            assertEquals(what, 0, networks().list().lost)
            requests().save(request(idC))
            assertStored(request(idC))
            networks().save(network(idB))
            assertStored(network(idB))
            requests().delete(idC)
            networks().delete(idB)
        }
    }

    @Test
    fun deleteLostKeepsWhatCanBeRead() {
        networks().save(network(idA))
        requests().save(request(idA, renewal = true, asked = 1))
        saved(network(idB)).writeBytes(byteArrayOf(1, 2, 3))
        saved(request(idC)).writeBytes(byteArrayOf(1, 2, 3))
        assertEquals(1, requests().list().lost)
        requests().deleteLost()
        assertEquals(listOf(RequestSummary(idA, true, "phone", 1)), requests().list().requests)
        assertEquals(0, requests().list().lost)
        assertStored(request(idA, renewal = true, asked = 1))
        assertStored(network(idA))
        assertEquals(emptyList<File>(), filesOf(idB) + filesOf(idC))
        requests().deleteLost()
        assertStored(request(idA, renewal = true, asked = 1))
    }

    // --- networks of an earlier version, and the authenticated texts

    /** Position of the nonce of 12 bytes, and the decrypted content. */
    private class Plain(val start: Int, val content: ByteArray)

    /** The design does not define what precedes the nonce, so some positions are tried. */
    private fun decrypt(file: File, authenticated: String): Plain? {
        val key = CleanState.key(CleanState.keyAliases().single())
        val bytes = file.readBytes()
        for (start in 0..8) {
            val content = runCatching {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, start, 12))
                cipher.updateAAD(authenticated.toByteArray())
                cipher.doFinal(bytes, start + 12, bytes.size - start - 12)
            }.getOrNull()
            if (content != null) return Plain(start, content)
        }
        return null
    }

    private fun encrypt(file: File, start: Int, content: ByteArray, authenticated: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, CleanState.key(CleanState.keyAliases().single()))
        cipher.updateAAD(authenticated.toByteArray())
        val sealed = cipher.doFinal(content)
        file.writeBytes(file.readBytes().copyOf(start) + cipher.iv + sealed)
    }

    @Test
    fun theKindIsAuthenticatedWithTheContent() {
        CleanState.deleteKeys()
        val network = saved(network(idA))
        val request = saved(request(idA, renewal = true))
        assertNotNull("network with its id alone", decrypt(network, idA))
        assertNotNull("request with its kind and id", decrypt(request, "request:$idA"))
        assertNull(decrypt(network, "request:$idA"))
        assertNull(decrypt(request, idA))
    }

    /** Networks stored before the fields created and renewedBy existed. */
    @Test
    fun networksWithoutTheNewFieldsStayReadable() {
        CleanState.deleteKeys()
        val file = saved(network(idA, created = "created-mark", renewedBy = "renewed-mark"))
        val plain = decrypt(file, idA)
            ?: throw AssertionError("The file cannot be decrypted: another form, or not the id alone authenticated")
        val json = JSONObject(String(plain.content, Charsets.UTF_8))
        val added = json.keys().asSequence().toList().filter { json.get(it) in listOf("created-mark", "renewed-mark") }
        assertEquals("the new fields in the file", 2, added.size)
        added.forEach { json.remove(it) }
        encrypt(file, plain.start, json.toString().toByteArray(), idA)
        assertStored(network(idA))
        assertEquals(0, networks().list().lost)
        // Such a network can be renewed.
        requests().save(request(idA, renewal = true))
        assertEquals(listOf(idA), ids())
        networks().save(network(idA, created = "2026-12-30T00:00:00Z", renewedBy = "x-check"))
        assertStored(network(idA, created = "2026-12-30T00:00:00Z", renewedBy = "x-check"))
        assertEquals(empty, requests().list())
    }
}
