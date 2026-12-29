package io.github.tigrino.bok

import io.github.tigrino.bok.core.Expiry
import io.github.tigrino.bok.core.expiry
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Duration
import java.time.Instant

/** Section 7: expiry of a certificate. */
class ExpiryTest {

    private val text = "2027-12-01T00:00:00Z"
    private val end = Instant.parse(text)

    @Test
    fun expiredFromTheMomentOn() {
        assertEquals(Expiry.EXPIRED, expiry(text, end))
        assertEquals(Expiry.EXPIRED, expiry(text, end.plusNanos(1)))
        assertEquals(Expiry.EXPIRED, expiry(text, end.plus(Duration.ofDays(1000))))
        assertEquals(Expiry.SOON, expiry(text, end.minusNanos(1)))
        assertEquals(Expiry.SOON, expiry(text, end.minusSeconds(1)))
    }

    @Test
    fun soonFromFourteenDaysBefore() {
        val start = end.minus(Duration.ofDays(14))
        assertEquals(Expiry.SOON, expiry(text, start))
        assertEquals(Expiry.SOON, expiry(text, start.plusSeconds(1)))
        assertEquals(Expiry.VALID, expiry(text, start.minusNanos(1)))
        assertEquals(Expiry.VALID, expiry(text, start.minus(Duration.ofDays(1000))))
    }

    @Test
    fun otherTextsAreUnknown() {
        val texts = listOf(
            "", " ", "null", "soon", "2027-12-01", "2027-12-01T00:00:00", "2027-12-01 00:00:00Z",
            "01.12.2027", "1827619200", "2027-13-01T00:00:00Z", "2027-02-30T00:00:00Z", "T00:00:00Z",
        )
        texts.forEach { assertEquals("<$it>", Expiry.UNKNOWN, expiry(it, end)) }
    }
}
