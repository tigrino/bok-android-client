package net.tigr.bok

import java.util.Locale
import net.tigr.bok.core.sameCheck
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Section 9.1: comparison of a typed code. */
class SameCheckTest {

    private val code = "7W2T-K3N7-R1QP-0B95"
    private val bare = code.replace("-", "")

    private fun same(typed: String, expected: String = code) = assertTrue("<$typed> <$expected>", sameCheck(typed, expected))

    private fun different(typed: String, expected: String = code) =
        assertFalse("<${typed.take(100)}> <${expected.take(100)}>", sameCheck(typed, expected))

    @Test
    fun theSameCode() {
        same(code)
        same(bare)
        same(code, bare)
        same(bare, bare)
    }

    @Test
    fun hyphensAreIgnoredEverywhere() {
        same(bare.toList().joinToString("-"))
        same("--$bare--")
        same("7W-2TK3-N7R1Q--P0B95")
        same(bare, "-$code-")
    }

    @Test
    fun whiteSpaceIsIgnoredEverywhere() {
        same(code.replace('-', ' '))
        same("  $code\n")
        same(bare.toList().joinToString(" "))
        for (space in listOf("\t", "\n", "\r\n", "\u000b", "\u000c", "\u00a0", "\u2003", "\u2028", "\u3000")) {
            same("$space${code.replace("-", space)}$space")
            same(bare, code.replace("-", space))
        }
    }

    @Test
    fun caseIsIgnored() {
        same(code.lowercase())
        same("7w2T-k3N7-r1Qp-0b95")
        same(code, code.lowercase())
    }

    @Test
    fun similarLettersAreReadAsDigits() {
        same("7W2T-K3N7-R1QP-OB95")
        same("7W2T-K3N7-R1QP-oB95")
        for (one in "IiLl") same("7W2T-K3N7-R${one}QP-0B95")
        same("7w2t k3n7 rlqp ob95")
        // In both texts.
        same(code, "7W2T-K3N7-RIQP-OB95")
        same("7W2T-K3N7-RLQP-0B95", "7W2T-K3N7-RiQP-oB95")
        same("OOOO-IIII-LLLL-0101", "0000-1111-1111-OIOL")
    }

    /** In Turkish, the capital letter of i is another one than I. */
    @Test
    fun theLanguageOfTheDeviceDoesNotMatter() {
        val before = Locale.getDefault()
        try {
            for (language in listOf("tr", "az", "lt", "ar")) {
                Locale.setDefault(Locale.forLanguageTag(language))
                same("7w2t-k3n7-riqp-0b95")
                same(code, "7w2t-k3n7-riqp-0b95")
            }
        } finally {
            Locale.setDefault(before)
        }
    }

    @Test
    fun everyCharacterCounts() {
        for (position in bare.indices) {
            val other = if (bare[position] == 'X') 'Y' else 'X'
            different(bare.replaceRange(position, position + 1, "$other"))
        }
        different("K3N7-7W2T-R1QP-0B95")
        different(bare.reversed())
    }

    @Test
    fun otherLettersAreNotConverted() {
        val pairs = listOf("U" to "V", "S" to "5", "B" to "8", "Z" to "2", "G" to "6", "Q" to "0", "D" to "0", "7" to "1")
        for ((a, b) in pairs) different(a + bare.drop(1), b + bare.drop(1))
    }

    @Test
    fun otherLengthsAreRefused() {
        for (length in 0..15) {
            different(bare.take(length))
            different(code, bare.take(length))
            // Also if both texts are equal.
            different(bare.take(length), bare.take(length))
        }
        for (more in listOf("0", "X", bare)) {
            different(bare + more)
            different(code, bare + more)
            different(bare + more, bare + more)
        }
    }

    /** The expected text would come from a reply that lacks it. */
    @Test
    fun emptyTextsAreNeverEqual() {
        for (a in listOf("", " ", "-", "----", " - \n")) {
            for (b in listOf("", " ", "-", "----", "\t")) different(a, b)
            different(a)
            different(code, a)
        }
    }

    @Test
    fun otherCharactersAreNotIgnored() {
        for (mark in listOf(".", ",", "_", ":", "/", "\u0000", "'")) {
            different(code + mark)
            different(code.replace("-", mark))
        }
        // Cyrillic letter that looks like B.
        different(code.replace('B', '\u0412'))
    }

    @Test
    fun hugeTexts() {
        different("7".repeat(3_000_000))
        different(code, "7".repeat(3_000_000))
        same(" ".repeat(1_000_000) + code + "-".repeat(1_000_000))
    }
}
