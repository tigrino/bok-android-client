package net.tigr.bok

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import net.tigr.bok.core.HostList
import net.tigr.bok.core.createBok
import net.tigr.bok.core.storedNames
import net.tigr.bok.vpn.ICheck
import net.tigr.bok.vpn.IControl
import net.tigr.bok.vpn.Running
import net.tigr.bok.vpn.receive
import net.tigr.bok.vpn.send
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith

/**
 * Sections 13.5 and 13.7: the list of names from the isolated process, through descriptors, is the same as in a normal one.
 * How to prepare and run: see the top of LibraryTest.kt.
 */
@RunWith(AndroidJUnit4::class)
class LibraryNamesIsolatedTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    private class Connection : ServiceConnection {
        val connected = CountDownLatch(1)

        @Volatile
        var binder: IBinder? = null

        @Volatile
        var lost = false

        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            binder = service
            connected.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            lost = true
        }
    }

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val library = createBok()
    private val check = Connection()
    private val limit = 2 shl 20
    private val pki by lazy { Material.pki(key = null) }
    private val stored by lazy { storedList("10.20.30.1" to listOf("lighthouse.crt", "phone.crt")) }
    private val twoLighthouses = config(
        hosts = "\"10.20.30.1\": [\"203.0.113.10:23817\"], \"10.20.30.2\": [\"203.0.113.11:23817\"]",
        lighthouses = "10.20.30.1, 10.20.30.2",
    )

    private fun bind(name: String, connection: Connection) {
        val intent = Intent().setClassName(context, "net.tigr.bok.vpn.$name")
        assertTrue("$name cannot be bound", context.bindService(intent, connection, Context.BIND_AUTO_CREATE))
        assertTrue("no connection to $name", connection.connected.await(20, TimeUnit.SECONDS))
    }

    @Before
    fun bind() {
        Material.requireClock()
        bind("CheckService", check)
    }

    @After
    fun unbind() = context.unbindService(check)

    private fun requireAlive() = assertTrue("the process has ended", !check.lost && check.binder!!.pingBinder())

    private fun input(config: String?, pki: String?, names: String?): String {
        val o = JSONObject()
        config?.let { o.put("config", it) }
        pki?.let { o.put("pki", it) }
        names?.let { o.put("names", it) }
        return o.toString()
    }

    private fun call(input: ParcelFileDescriptor): ParcelFileDescriptor =
        input.use { ICheck.Stub.asInterface(check.binder!!).names(it) }

    private fun ask(input: String): String = within(20, "names in the isolated process") { call(send(input)).receive(limit) }

    /** Returns the answer. */
    private fun requireSame(what: String, config: String, pki: String? = this.pki, names: String? = null): String {
        val isolated = ask(input(config, pki, names))
        val direct = within(20, "names") { library.names(config, pki, names) }
        assertTrue("$what: ${isolated.take(200)} instead of ${direct.take(200)}", direct == isolated)
        return isolated
    }

    @Test
    fun resultsAreTheSame() {
        val answer = requireSame("a list", config(), names = stored)
        assertEquals(listOf("lighthouse.bok", "phone.bok"), (HostList.parse(answer) as HostList.Hosts).hosts.map { it.names.single() })
        assertEquals(stored, storedNames(answer)!!.text)
        requireSame("no list", config())
        requireSame("fixed names", config(extra = FIXED_NAMES), names = stored)
        requireSame("an unusable list", config(), names = UNICODE)
        requireSame("no pki", config(extra = Material.pkiSection()), pki = null)
        requireSame("a name outside ASCII", config(), names = storedList("10.20.30.1" to listOf("unicode.crt")))
        requireSame("groups", config(), names = storedList("10.20.30.1" to listOf("groups.crt", "nas.crt")))
        requireAlive()
    }

    @Test
    fun errorsAreTheSame() {
        for (input in inputs()) requireSame(input.name, input.config, input.pki)
        requireSame("a zero byte", config() + "\u0000")
        requireSame("a zero byte in the list", config(), names = "$stored\u0000")
        requireAlive()
    }

    /** Android moves about 1 MiB at once. many.names comes from test/device/make-network. */
    @Test
    fun anAnswerLargerThan1MiB() {
        val answer = requireSame("many devices", twoLighthouses, names = Material.text("many.names"))
        assertTrue("only ${answer.length} characters", answer.length > 1 shl 20)
        val hosts = (HostList.parse(answer) as HostList.Hosts).hosts
        assertTrue("${hosts.size} devices", hosts.size > 500)
        requireAlive()
    }

    /** 1 MiB is the most that the library accepts as a configuration. */
    @Test
    fun anInputLargerThan1MiB() {
        val answer = requireSame("1 MiB", padded(config(), 1 shl 20), names = stored)
        assertTrue(HostList.parse(answer) is HostList.Hosts)
        requireAlive()
    }

    /** What the call gives then is not defined, but it is no list, it ends, and the next call works. */
    private fun requireNoList(what: String, input: ParcelFileDescriptor) {
        val answer = within(20, what) { runCatching { call(input).receive(limit) }.getOrDefault("") }
        assertTrue("$what gave ${answer.take(200)}", HostList.parse(answer) is HostList.Failed)
        requireAlive()
        assertTrue("after $what", HostList.parse(ask(input(config(), pki, null))) is HostList.Hosts)
    }

    @Test
    fun brokenInputs() {
        val whole = input(config(), pki, stored)
        val inputs = listOf(
            "", " ", "\u0000", "null", "[]", "42", "{", "{}", "not JSON", "[$whole]", whole.dropLast(1), whole.take(whole.length / 2), whole.drop(1),
            """{"config": 5}""", """{"config": null, "pki": null, "names": null}""", input(null, pki, null), input("", pki, null),
            "[".repeat(100_000), "{\"a\":".repeat(100_000),
        )
        for (text in inputs) requireNoList("\"${text.take(20)}\" with ${text.length} characters", send(text))
    }

    @Test
    fun anInputThatIsNoText() {
        val (from, to) = ParcelFileDescriptor.createPipe()
        ParcelFileDescriptor.AutoCloseOutputStream(to).use { it.write(ByteArray(1000) { i -> (i * 7).toByte() }) }
        requireNoList("no UTF-8", from)
        val (empty, end) = ParcelFileDescriptor.createPipe()
        end.close()
        requireNoList("a closed pipe", empty)
    }

    @Test
    fun anInputThatIsTooLarge() = requireNoList("5 MiB", send(input(padded(config(), 5 shl 20), pki, stored)))

    /** The page was closed before the answer came. */
    @Test
    fun nobodyReadsTheAnswer() {
        val large = input(twoLighthouses, pki, Material.text("many.names"))
        repeat(5) { within(20, "names") { call(send(large)) }.close() }
        requireSame("after answers that nobody read", config(), names = stored)
        requireAlive()
    }

    @Test
    fun severalCallsAtOnce() {
        val text = input(config(), pki, stored)
        val expected = library.names(config(), pki, stored)
        List(4) { background { call(send(text)).receive(limit) } }.forEach { assertEquals(expected, it.within(30, "names")) }
        requireAlive()
    }

    /** The process of the VPN without a connection. The VPN has to be off. */
    @Test
    fun nothingRuns() {
        val control = Connection()
        bind("ControlService", control)
        try {
            val service = IControl.Stub.asInterface(control.binder!!)
            assertNull("switch the VPN off for this test", service.currentId())
            val running = Running.parse(service.running())
            assertNull(running.id)
            assertNull(running.zone)
            assertFalse(service.running().isBlank())
        } finally {
            context.unbindService(control)
        }
    }
}
