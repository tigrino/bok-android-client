package net.tigr.bok

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.tigr.bok.data.Wish
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Section 6: the wish and the stored crashes. */
@RunWith(AndroidJUnit4::class)
class WishTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    @get:Rule
    val state = CleanState(context)

    private val idA = "3f0c2a5e-8b1d-4c6f-9a7e-0123456789ab"
    private val idB = "7d1e4b90-2c3f-4a5b-8c6d-ba9876543210"
    private val now = System.currentTimeMillis()

    /** A new instance for each access, as in another process. */
    private fun wish() = Wish(context)

    private fun wishFiles() = context.dataDir.walk().filter { it.isFile && it.name == "wish" }.toList()

    @Test
    fun wishIsStoredAndDeleted() {
        assertNull(wish().id)
        wish().set(idA)
        assertEquals(idA, wish().id)
        wish().set(idB)
        assertEquals(idB, wish().id)
        wish().clear()
        assertNull(wish().id)
        wish().clear()
        assertNull(wish().id)
    }

    @Test
    fun wishIsAFileInTheDirectoryWithoutBackup() {
        wish().set(idA)
        assertTrue(wishFiles().single().startsWith(context.noBackupFilesDir))
        wish().clear()
        assertEquals(0, wishFiles().size)
    }

    @Test
    fun attemptsWaitLongerUntilTheLimit() {
        wish().set(idA)
        val delays = List(5) { wish().nextAttempt(now + it) }
        assertEquals(listOf<Long?>(0L, 1_000L, 5_000L, 30_000L, 60_000L), delays)
        assertEquals(idA, wish().id)
        assertNull(wish().nextAttempt(now + 5))
        assertNull(wish().id)
        assertEquals(0, wishFiles().size)
    }

    @Test
    fun oldCrashesAreForgotten() {
        wish().set(idA)
        assertEquals(0L, wish().nextAttempt(now))
        assertEquals(1_000L, wish().nextAttempt(now + 599_999))
        // The first one is exactly ten minutes old, the second one still counts.
        assertEquals(1_000L, wish().nextAttempt(now + 600_000))
        assertEquals(0L, wish().nextAttempt(now + 1_300_000))
    }

    @Test
    fun noAttemptWithoutAWish() {
        assertNull(wish().nextAttempt(now))
        assertNull(wish().id)
        wish().set(idA)
        wish().clear()
        assertNull(wish().nextAttempt(now))
        assertNull(wish().id)
    }

    @Test
    fun sameIdKeepsTheCrashes() {
        wish().set(idA)
        wish().nextAttempt(now)
        wish().nextAttempt(now + 1)
        wish().set(idA)
        assertEquals(5_000L, wish().nextAttempt(now + 2))
    }

    @Test
    fun anotherOwnerKeepsTheCrashes() {
        wish().set(idA, "first")
        assertEquals(idA, wish().id)
        assertEquals(0L, wish().nextAttempt(now))
        wish().set(idA, "second")
        assertEquals(idA, wish().id)
        assertEquals(1_000L, wish().nextAttempt(now + 1))
        assertEquals(idA, wish().id)
    }

    /** Section 15.5: another version of the network does not inherit the crashes, but is still to be connected. */
    @Test
    fun crashesCanBeForgottenAlone() {
        wish().forgetCrashes()
        assertNull("without a wish", wish().id)
        wish().set(idA, "first")
        for (i in 0L..3L) wish().nextAttempt(now + i)
        wish().forgetCrashes()
        assertEquals(idA, wish().id)
        assertEquals(listOf<Long?>(0L, 1_000L), List(2) { wish().nextAttempt(now + 4 + it) })
        assertEquals(idA, wish().id)
    }

    @Test
    fun readerSeesTheOldOrTheNewContent() {
        wish().set(idA)
        val writer = Thread { for (i in 1..50) wish().set(if (i % 2 == 0) idA else idB, "owner$i") }
        writer.start()
        val seen = mutableSetOf<String?>()
        while (writer.isAlive) seen += wish().id
        writer.join()
        assertEquals(emptySet<String?>(), seen - setOf<String?>(idA, idB))
        assertEquals(idA, wish().id)
    }

    @Test
    fun anotherIdStartsAtZero() {
        wish().set(idA)
        wish().nextAttempt(now)
        wish().nextAttempt(now + 1)
        wish().set(idB)
        assertEquals(0L, wish().nextAttempt(now + 2))
        // The crashes of the first one do not come back.
        wish().set(idA)
        assertEquals(0L, wish().nextAttempt(now + 3))
    }
}
