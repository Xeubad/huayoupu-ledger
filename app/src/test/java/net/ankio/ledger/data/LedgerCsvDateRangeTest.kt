package net.ankio.ledger.data

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class LedgerCsvDateRangeTest {
    @Test fun localCalendarRangeIncludesBothDatesAndHandlesOffsetTransitions() {
        val range = LedgerCsvDateRange(LocalDate.parse("2026-03-08"), LocalDate.parse("2026-03-08"))
        val bounds = range.epochMillis(ZoneId.of("America/Los_Angeles"))

        assertEquals(LocalDate.parse("2026-03-08").atStartOfDay(ZoneId.of("America/Los_Angeles")).toInstant().toEpochMilli(), bounds.first)
        assertEquals(LocalDate.parse("2026-03-09").atStartOfDay(ZoneId.of("America/Los_Angeles")).toInstant().toEpochMilli(), bounds.second)
        assertEquals(23 * 60 * 60 * 1000L, bounds.second - bounds.first)
    }

    @Test fun rejectsReversedDateRange() {
        try {
            LedgerCsvDateRange(LocalDate.parse("2026-03-09"), LocalDate.parse("2026-03-08"))
            throw AssertionError("reversed range accepted")
        } catch (_: IllegalArgumentException) { }
    }
}
