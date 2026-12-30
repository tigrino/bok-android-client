package net.tigr.bok

import kotlin.random.Random
import net.tigr.bok.core.Parts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Section 9.7, sequence of codes, and section 14.4 of the library: Parts. */
class PartsTest {

    private fun part(number: Any, of: Any, text: String = "-$number-", id: String = "7W2T") = "bokpart1:$id:$number/$of:$text"

    private fun whole(count: Int) = (1..count).joinToString("") { "-$it-" }

    /** Adds parts of which none may complete the text. */
    private fun Parts.addAll(vararg parts: String) = parts.forEach { assertNull(it.take(80), add(it)) }

    private fun assertProgress(found: Int, count: Int, parts: Parts) =
        assertEquals("found and count", found to count, parts.found to parts.count)

    @Test
    fun theLastMissingPartGivesTheText() {
        val parts = Parts()
        assertProgress(0, 0, parts)
        parts.addAll(part(1, 3))
        assertProgress(1, 3, parts)
        parts.addAll(part(2, 3))
        assertProgress(2, 3, parts)
        assertEquals("-1--2--3-", parts.add(part(3, 3)))
    }

    @Test
    fun theOrderDoesNotMatter() {
        for (order in listOf(listOf(1, 2, 3), listOf(1, 3, 2), listOf(2, 1, 3), listOf(2, 3, 1), listOf(3, 1, 2), listOf(3, 2, 1))) {
            val parts = Parts()
            parts.addAll(part(order[0], 3), part(order[1], 3))
            assertEquals("$order", "-1--2--3-", parts.add(part(order[2], 3)))
        }
        // With more than nine parts, an order by text would be 1, 10, 11, 2.
        val random = Random(1)
        repeat(20) {
            val order = (1..64).shuffled(random)
            val parts = Parts()
            order.dropLast(1).forEach { parts.addAll(part(it, 64)) }
            assertEquals("$order", whole(64), parts.add(part(order.last(), 64)))
        }
    }

    @Test
    fun repeatedPartsCountOnce() {
        val parts = Parts()
        repeat(5) { parts.addAll(part(2, 3)) }
        assertProgress(1, 3, parts)
        parts.addAll(part(1, 3), part(2, 3), part(1, 3))
        assertProgress(2, 3, parts)
        assertEquals("-1--2--3-", parts.add(part(3, 3)))
    }

    /** Section 14.4 of the library: a receiver ignores repeated ones, so the first one stays. */
    @Test
    fun aRepeatedPartReplacesNothing() {
        val parts = Parts()
        parts.addAll(part(1, 2, "first"), part(1, 2, "other"))
        assertEquals("first-2-", parts.add(part(2, 2)))
    }

    @Test
    fun onePartIsEnoughIfThereIsOnlyOne() {
        assertEquals("bokinv1:AAAA", Parts().add(part(1, 1, "bokinv1:AAAA")))
    }

    @Test
    fun anotherIdBeginsAgain() {
        val parts = Parts()
        parts.addAll(part(1, 3), part(2, 3))
        parts.addAll(part(3, 3, id = "K3N7"))
        assertProgress(1, 3, parts)
        // The first collection is forgotten.
        parts.addAll(part(3, 3))
        assertProgress(1, 3, parts)
        parts.addAll(part(1, 3))
        assertEquals("-1--2--3-", parts.add(part(2, 3)))
    }

    @Test
    fun capitalAndSmallLettersAreDifferentIds() {
        val parts = Parts()
        parts.addAll(part(1, 2, id = "ABCD"), part(2, 2, id = "abcd"))
        assertProgress(1, 2, parts)
    }

    @Test
    fun anotherNumberOfPartsBeginsAgain() {
        for (other in listOf(2, 4)) {
            val parts = Parts()
            parts.addAll(part(1, 3), part(2, 3))
            parts.addAll(part(1, other, "new"))
            assertProgress(1, other, parts)
            parts.addAll(part(3, 3))
            assertProgress(1, 3, parts)
        }
    }

    @Test
    fun partsOfTwoCollectionsAreNeverMixed() {
        val parts = Parts()
        repeat(3) { parts.addAll(part(1, 2, "a", "AAAA"), part(2, 2, "b", "BBBB")) }
        assertEquals("cb", parts.add(part(1, 2, "c", "BBBB")))
    }

    @Test
    fun thereCanBe64Parts() {
        val parts = Parts()
        (1..63).forEach { parts.addAll(part(it, 64)) }
        assertProgress(63, 64, parts)
        assertEquals(whole(64), parts.add(part(64, 64)))
    }

    @Test
    fun aPartHas1To1000Characters() {
        assertEquals("x", Parts().add(part(1, 1, "x")))
        assertEquals("x".repeat(1000), Parts().add(part(1, 1, "x".repeat(1000))))
        assertIgnored(part(1, 1, ""), part(1, 1, "x".repeat(1001)), part(1, 1, "x".repeat(1_000_000)))
    }

    /** The first part of an invitation contains a colon. The others consist of the characters of base64url. */
    @Test
    fun theTextIsKeptExactly() {
        for (text in listOf("bokinv1:AB-_", "bokinv1:", "azAZ09-_", "_", "-", "0")) {
            val parts = Parts()
            parts.addAll(part(1, 2, text))
            assertEquals(text + "end", parts.add(part(2, 2, "end")))
        }
    }

    /** Section 9.7: letters, digits, `-`, `_` and `:`, which is everything an invitation consists of. */
    @Test
    fun theTextHasTheCharactersOfAnInvitation() {
        val allowed = (('a'..'z') + ('A'..'Z') + ('0'..'9') + listOf('-', '_', ':')).toSet()
        val accepted = ((' '..'~') + '\u00e4').filter { Parts().add(part(1, 1, "a${it}b")) == "a${it}b" }.toSet()
        assertEquals(allowed, accepted)
    }

    /** Neither alone nor within a collection. All that are not ignored are in the message. */
    private fun assertIgnored(vararg wrong: String) {
        val accepted = wrong.filterNot { text ->
            val empty = Parts()
            val parts = Parts()
            parts.addAll(part(1, 3), part(3, 3))
            empty.add(text) == null && empty.found == 0 &&
                parts.add(text) == null && parts.found == 2 && parts.count == 3 && parts.add(part(2, 3)) == "-1--2--3-"
        }
        assertEquals("not ignored", emptyList<String>(), accepted.map { it.take(80) })
    }

    @Test
    fun numbersOutsideTheLimitsAreIgnored() = assertIgnored(
        part(0, 3, "x"), part(4, 3, "x"), part(0, 0, "x"), part(1, 0, "x"), part(1, 65, "x"), part(65, 65, "x"),
        part(64, 63, "x"), part(2, 1, "x"),
        part(-1, 3, "x"), part(1, -3, "x"), part(1, 1000, "x"), part(1, "9".repeat(30), "x"), part("9".repeat(30), 3, "x"),
        part(4294967298, 3, "x"), part(2, 4294967299, "x"),
    )

    /** Section 14.4 of the library: decimal without leading zeros. */
    @Test
    fun leadingZerosAreIgnored() = assertIgnored(part("02", 3, "x"), part(2, "03", "x"), part("002", "003", "x"))

    @Test
    fun otherFormsOfNumbersAreIgnored() = assertIgnored(
        part("+2", 3, "x"), part(2, "+3", "x"), part(" 2", 3, "x"), part("2 ", 3, "x"), part(2, " 3", "x"),
        part("", 3, "x"), part(2, "", "x"), part("two", 3, "x"), part("0x2", 3, "x"), part("2.0", 3, "x"),
        part("\u0662", 3, "x"), part("\uff12", 3, "x"),
    )

    @Test
    fun otherIdsAreIgnored() = assertIgnored(
        part(2, 3, "x", id = ""), part(2, 3, "x", id = "7W2"), part(2, 3, "x", id = "7W2T7"), part(2, 3, "x", id = "7W-T"),
        part(2, 3, "x", id = "7W T"), part(2, 3, "x", id = "7W_T"), part(2, 3, "x", id = "7W2\n"),
    )

    @Test
    fun otherTextsAreIgnored() = assertIgnored(
        "", " ", "hello", "\u0000", "bokinv1:AAAA", "bokreq1:AAAA", "https://example.com/", "bokpart1", "bokpart1:", "bokpart1:7W2T",
        "bokpart1:7W2T:2/3", "bokpart1:7W2T:2:x", "bokpart1:7W2T:2-3:x", "bokpart1:2/3:x", "bokpart:7W2T:2/3:x", "bokpart2:7W2T:2/3:x",
        "bokpart11:7W2T:2/3:x", "BOKPART1:7W2T:2/3:x", "xbokpart1:7W2T:2/3:x", ":".repeat(100_000), "bokpart1:".repeat(100_000),
    )

    /** If the text of joined parts is refused, the collection begins again. */
    @Test
    fun afterClearAllPartsAreNeededAgain() {
        val parts = Parts()
        parts.addAll(part(1, 2))
        assertEquals("-1--2-", parts.add(part(2, 2)))
        parts.clear()
        assertProgress(0, 0, parts)
        parts.addAll(part(2, 2))
        assertEquals("-1--2-", parts.add(part(1, 2)))
    }

    @Test
    fun aNewCollectionCanFollowACompleteOne() {
        val parts = Parts()
        parts.addAll(part(1, 2))
        assertEquals("-1--2-", parts.add(part(2, 2)))
        parts.addAll(part(1, 2, "a", "K3N7"))
        assertEquals("ab", parts.add(part(2, 2, "b", "K3N7")))
    }
}
