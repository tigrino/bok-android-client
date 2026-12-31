package net.tigr.bok

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.tigr.bok.vpn.receive
import net.tigr.bok.vpn.send
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith

/** Section 13.5: texts through descriptors, at most 2 MiB. */
@RunWith(AndroidJUnit4::class)
class PipesTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val limit = 2 shl 20

    @Test
    fun textsArrive() {
        val texts = listOf("", "x", UNICODE, "a\u0000b\r\n", "x".repeat(65536), UNICODE.repeat(50_000), "x".repeat(limit - 1), "x".repeat(limit))
        for (text in texts) assertEquals("${text.length} characters", text, within(10, "receive") { send(text).receive(limit) })
    }

    /** Whether this is an error or a part of the text is not defined. */
    @Test
    fun aLongerTextIsNotAccepted() {
        for (size in listOf(limit + 1, 3 * limit)) {
            val received = within(10, "receive") { runCatching { send("x".repeat(size)).receive(limit) }.getOrNull() }
            assertTrue("${received?.length} characters", received == null || received.length <= limit)
        }
    }

    /** A crash of the writing thread would end the process of the tests. */
    @Test
    fun aReaderThatGoesAwayIsHarmless() {
        repeat(20) { send("x".repeat(1 shl 20)).close() }
        val pipe = send("x".repeat(1 shl 20))
        ParcelFileDescriptor.AutoCloseInputStream(pipe).use { it.read(ByteArray(10)) }
        Thread.sleep(500)
    }

    @Test
    fun nothingIsLeftBehind() {
        repeat(3) { send("x".repeat(100_000)).receive(limit) }
        Thread.sleep(300)
        val before = descriptors()
        repeat(50) { send("x".repeat(100_000)).receive(limit) }
        waitUntil(5, "descriptors as before, $before") { descriptors() <= before + 5 }
    }
}
