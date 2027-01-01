package net.tigr.bok

import android.content.Context
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.BufferedReader
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import net.tigr.bok.data.Loaded
import net.tigr.bok.data.Network
import net.tigr.bok.data.NetworkStore
import net.tigr.bok.data.Request
import net.tigr.bok.data.RequestStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs in a process of its own with the user id of the app, see [SharedLockTest]. Locks the file in the first argument, says so, and
 * holds the lock until the process is killed. With a second argument it only tries once, and says whether the file was free.
 */
object LockHolder {
    @JvmStatic
    fun main(arguments: Array<String>) {
        val channel = RandomAccessFile(arguments[0], "rw").channel
        if (arguments.size > 1) {
            println(if (channel.tryLock() != null) "free" else "taken")
        } else {
            channel.lock()
            println("locked")
            System.out.flush()
            Thread.sleep(120_000)
        }
        System.out.flush()
        Runtime.getRuntime().halt(0)
    }
}

/**
 * Section 15.2: the lock on the file "lock", which holds in both processes that write. The function that takes it has no name in the
 * design, so it is tested through the functions that have to use it.
 */
@RunWith(AndroidJUnit4::class)
class SharedLockTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext

    @get:Rule
    val state = CleanState(context)

    private val idA = "3f0c2a5e-8b1d-4c6f-9a7e-0123456789ab"
    private val idB = "7d1e4b90-2c3f-4a5b-8c6d-ba9876543210"
    private val lock get() = File(context.noBackupFilesDir, "lock")
    private val children = mutableListOf<Process>()

    @After
    fun endChildren() = children.forEach { it.destroyForcibly().waitFor() }

    private fun network(id: String = idA, mark: String = "x") = Network(
        id, "home", "bok: {}\n# $mark\n", "bok1:$mark", null, "2027-12-01T00:00:00Z", false, listOf("10.20.30.0/24"), emptyList(),
    )

    private fun request(id: String, renewal: Boolean = false) =
        Request(id, renewal, "phone", "bokreq1:x", "7W2T-K3N7-R1QP-EB95", "bokstate1:x", 1_798_588_800_123)

    private fun config(id: String = idA) = (NetworkStore(context).load(id) as? Loaded.Found)?.network?.config

    /**
     * Android itself starts its tools in this way. The classes come from the packages of the test and of the app. Android 9 forbids it in
     * an app and kills the process with SIGSYS, so these tests are skipped there.
     */
    private fun child(vararg arguments: String): Pair<Process, BufferedReader> {
        assumeTrue(Build.VERSION.SDK_INT != Build.VERSION_CODES.P)
        val builder = ProcessBuilder("/system/bin/app_process", "/system/bin", LockHolder::class.java.name, *arguments)
        builder.environment()["CLASSPATH"] = "${instrumentation.context.packageCodePath}:${context.packageCodePath}"
        val process = builder.redirectErrorStream(true).start()
        children += process
        return process to process.inputStream.bufferedReader()
    }

    private fun expect(word: String, output: BufferedReader) {
        val seen = mutableListOf<String>()
        while (true) {
            val line = output.readLine() ?: throw AssertionError("the second process ended without <$word>: $seen")
            if (line == word) return
            seen += line
        }
    }

    /** Another process that holds the lock when this returns. */
    private fun holder(): Process = child(lock.path).let { (process, output) ->
        expect("locked", output)
        process
    }

    private fun assertFree() = expect("free", child(lock.path, "try").second)

    /** The action waits for the other process and is finished after that has died. */
    private fun waitsForTheOther(what: String, action: () -> Unit) {
        val other = holder()
        var error: Throwable? = null
        val writer = thread {
            try {
                action()
            } catch (e: Throwable) {
                error = e
            }
        }
        writer.join(700)
        assertTrue("$what does not wait for the lock", writer.isAlive)
        // Like the death of a process that holds the lock, not an orderly end.
        other.destroyForcibly()
        assertTrue("the second process has ended", other.waitFor(5, TimeUnit.SECONDS))
        writer.join(10_000)
        assertFalse("$what still waits after the death of the other process", writer.isAlive)
        error?.let { throw AssertionError("$what failed", it) }
    }

    @Test
    fun everyWriteOfANetworkWaits() {
        NetworkStore(context).save(network(mark = "before"))
        waitsForTheOther("save") { NetworkStore(context).save(network(mark = "after")) }
        assertEquals(network(mark = "after").config, config())
        waitsForTheOther("deleteLost") { NetworkStore(context).deleteLost() }
        assertEquals(network(mark = "after").config, config())
        waitsForTheOther("delete") { NetworkStore(context).delete(idA) }
        assertNull(config())
    }

    @Test
    fun everyWriteOfARequestWaits() {
        waitsForTheOther("save") { RequestStore(context).save(request(idA)) }
        waitsForTheOther("change") {
            RequestStore(context).change(idA) { Request(it.id, it.renewal, "tablet", it.request, it.check, it.state, it.asked) }
        }
        assertEquals("tablet", RequestStore(context).load(idA)?.name)
        waitsForTheOther("deleteLost") { RequestStore(context).deleteLost() }
        waitsForTheOther("delete") { RequestStore(context).delete(idA) }
        assertNull(RequestStore(context).load(idA))
    }

    /** Reading alone does not take the lock. Otherwise a slow writer could stop the screens. */
    @Test
    fun readingDoesNotWait() {
        NetworkStore(context).save(network())
        RequestStore(context).save(request(idB, renewal = true))
        holder()
        val seen = CompletableFuture<Pair<String?, String?>>()
        thread { seen.complete(config() to RequestStore(context).load(idB)?.name) }
        // A TimeoutException here means that load waits for the lock.
        assertEquals(network().config to "phone", seen.get(5, TimeUnit.SECONDS))
    }

    /** Some of these call others that take the lock as well. A lock that is left behind would stop :vpn for ever. */
    @Test
    fun theLockIsFreeAfterEveryWrite() {
        val networks = NetworkStore(context)
        val requests = RequestStore(context)
        fun freeAfter(what: String, write: () -> Unit) {
            write()
            try {
                assertFree()
            } catch (e: AssertionError) {
                throw AssertionError("after: $what", e)
            }
        }
        freeAfter("save a network") { networks.save(network()) }
        freeAfter("save a request") { requests.save(request(idB)) }
        freeAfter("replace a request") { requests.save(request(NetworkStore.newId())) }
        freeAfter("list requests") { requests.list() }
        freeAfter("delete a network") { networks.delete(idA) }
        freeAfter("delete what is lost") { networks.deleteLost() }
        freeAfter("refuse a bad id") { runCatching { networks.save(network("../wish")) } }
    }

    /** Java refuses a second lock on the same file within one process, instead of waiting. */
    @Test
    fun severalThreadsWriteOneAfterTheOther() {
        val errors = mutableListOf<Throwable>()
        val ids = List(4) { NetworkStore.newId() }
        NetworkStore(context).save(network(ids[0]))
        val writers = ids.map { id ->
            thread {
                try {
                    for (i in 1..10) NetworkStore(context).save(network(id, "$i"))
                } catch (e: Throwable) {
                    synchronized(errors) { errors += e }
                }
            }
        }
        writers.forEach { it.join(30_000) }
        assertTrue("a thread hangs", writers.none { it.isAlive })
        assertEquals(emptyList<Throwable>(), errors)
        for (id in ids) assertEquals(network(id, "10").config, config(id))
        assertFree()
    }
}
