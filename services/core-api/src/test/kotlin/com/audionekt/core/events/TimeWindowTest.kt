package com.audionekt.core.events

import com.audionekt.core.events.internal.Bound
import com.audionekt.core.events.internal.TimeWindow
import com.audionekt.core.places.api.InvalidParameterException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.LocalDate
import java.time.OffsetDateTime
import kotlin.test.assertEquals

class TimeWindowTest {
    private val now = OffsetDateTime.parse("2027-01-10T12:00:00Z")

    @Test
    fun `defaults to now through 90 days`() {
        assertEquals(TimeWindow(Bound.At(now), Bound.At(now.plusDays(90))), TimeWindow.parse(null, null, now))
    }

    @Test
    fun `parses instants in UTC and dates as local dates`() {
        val window = TimeWindow.parse("2027-01-15T00:00:00-06:00", "2027-01-20", now)
        assertEquals(Bound.At(OffsetDateTime.parse("2027-01-15T06:00:00Z")), window.from)
        assertEquals(Bound.OnDate(LocalDate.parse("2027-01-20")), window.to)
        val params = mutableMapOf<String, Any>()
        assertEquals(listOf(TimeWindow.notBefore("x", "from_at"), "x.local_date <= :to_date"), window.conditions("x", params))
        assertEquals(setOf("from_at", "to_date"), params.keys)
    }

    @Test
    fun `rejects bad and reversed windows`() {
        assertEquals("from", assertThrows<InvalidParameterException> { TimeWindow.parse("tomorrow", null, now) }.parameter)
        assertEquals("to", assertThrows<InvalidParameterException> { TimeWindow.parse(null, "2027-13-01", now) }.parameter)
        assertEquals("to", assertThrows<InvalidParameterException> { TimeWindow.parse(null, "2027-01-15T00:00:00", now) }.parameter)
        assertThrows<InvalidParameterException> { TimeWindow.parse("2027-02-01", "2027-01-01", now) }
        assertThrows<InvalidParameterException> { TimeWindow.parse("2027-02-01T00:00:00Z", "2027-01-01T00:00:00Z", now) }
    }
}
