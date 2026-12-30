package io.github.tigrino.bok

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.tigrino.bok.core.createBok
import io.github.tigrino.bok.vpn.ICheck
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Sections 2 and 8.1: the library in the isolated process gives the same results as in a normal one.
 * How to prepare and run: see the top of LibraryTest.kt.
 */
@RunWith(AndroidJUnit4::class)
class LibraryIsolatedTest : ServiceConnection {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val library = createBok()
    private val connected = CountDownLatch(1)

    @Volatile
    private var binder: IBinder? = null

    @Volatile
    private var lost = false

    private val service: ICheck get() = ICheck.Stub.asInterface(binder!!)

    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        binder = service
        connected.countDown()
    }

    override fun onServiceDisconnected(name: ComponentName) {
        lost = true
    }

    @Before
    fun bind() {
        Material.requireClock()
        val intent = Intent().setClassName(context, "io.github.tigrino.bok.vpn.CheckService")
        assertTrue("the service cannot be bound", context.bindService(intent, this, Context.BIND_AUTO_CREATE))
        assertTrue("no connection to the service", connected.await(20, TimeUnit.SECONDS))
    }

    @After
    fun unbind() = context.unbindService(this)

    private fun requireSame(input: Input) {
        val isolated = within(20, "check in the isolated process") { service.check(input.config, input.keys, input.pki) }
        val direct = within(20, "check") { library.check(input.config, input.keys, input.pki) }
        assertEquals(input.name, direct, isolated)
        if (input.code == null) requireValid(input.name, isolated) else requireInvalid(input.name, input.code, isolated)
    }

    private fun requireAlive() = assertTrue("the process has ended", !lost && binder!!.pingBinder())

    @Test
    fun theServiceIsInAnotherProcess() {
        val remote = binder!!
        assertNull(remote.queryLocalInterface(remote.interfaceDescriptor!!))
    }

    @Test
    fun resultsAreTheSame() {
        inputs().forEach(::requireSame)
        requireAlive()
    }

    @Test
    fun zeroBytesAreRefused() {
        zeroInputs().forEach(::requireSame)
        requireAlive()
    }

    /** The largest input of the import page has 64 KiB in all fields together. */
    @Test
    fun theLargestImportIsChecked() {
        val keys = Material.keys
        val pki = Material.pki()
        val rest = 64 * 1024 - keys.toByteArray().size - pki.toByteArray().size
        requireSame(Input("64 KiB", padded(config(), rest), keys, pki, null))
        requireAlive()
    }

    /** Nobody has accepted such a configuration yet, so its names must not be looked up. */
    @Test
    fun hostNamesGiveAWarningOnly() {
        val named = config(hosts = "\"10.20.30.1\": [\"node.example.com:23817\"]")
        requireSame(Input("host name", named, Material.keys, Material.pki(), null))
    }

    @Test
    fun noAnswerContainsAKey() {
        val secrets = Secrets()
        for (input in planted()) {
            val answer = within(20, "check") { service.check(input.config, input.keys, input.pki) }
            secrets.requireNone(input.name, answer)
        }
        requireAlive()
    }
}
