package com.dawnyew.core

import kotlin.test.*

class CaptureTimeCompletionTest {
    private val anchor = "2024-03-01T00:00:37"
    private fun reading(date: String?, time: String?) = CaptureTimeCandidate(date, time, CaptureTimeSource.GALLERY)

    @Test fun currentClockIsAnOptionalShortcutForMissingOldOrFutureEvidence() {
        val now = "2026-12-05T10:30:00"
        val old = reading("2026-12-04", "10:30:00")
        val near = reading("2026-12-04", "10:30:01")
        val future = reading("2026-12-05", "11:00:00")
        assertEquals(listOf(currentTimeChoice(now)), emptyList<CaptureTimeCandidate>().withCurrentTimeChoice(now))
        assertEquals(listOf(old, currentTimeChoice(now)), listOf(old).withCurrentTimeChoice(now))
        assertEquals(listOf(near), listOf(near).withCurrentTimeChoice(now))
        assertEquals(listOf(future, currentTimeChoice(now)), listOf(future).withCurrentTimeChoice(now))
        assertEquals(listOf(old, near), listOf(old, near).withCurrentTimeChoice(now))
    }

    @Test fun minutePrecisionOnLabelledReceiptUsesZeroSecondsEvenIfOpenedLater() {
        val item = CaptureTimeCandidate("2024-02-28", "09:15", CaptureTimeSource.ORDER)
        val completion = assertNotNull(item.complete(anchor))
        assertEquals("2024-02-28T09:15:00", completion.occurrence)
        assertEquals(listOf(17..18), completion.generatedRanges)
        assertTrue(completion.hint.orEmpty().contains("00"))
    }

    @Test fun fillingAClockPreservesItsOriginalEvidenceAndMarksOnlyMissingDigits() {
        val item = reading(null, "00:00")
        val completion = assertNotNull(item.complete(anchor))
        assertEquals("00:00", item.value)
        assertEquals(item, completion.candidate)
        assertEquals(anchor, completion.occurrence)
        assertEquals(listOf(0..3, 5..6, 8..9, 17..18), completion.generatedRanges)
        assertNotNull(completion.hint)
    }

    @Test fun onlyMissingComponentsComeFromTheSameLocalAnchor() {
        val partial = assertNotNull(reading("02-29", "22:45:56").complete(anchor))
        assertEquals("2024-02-29T22:45:56", partial.occurrence)
        assertEquals(listOf(0..3), partial.generatedRanges)
        val day = assertNotNull(reading("2024-02-28", null).complete(anchor))
        assertEquals("2024-02-28T00:00:37", day.occurrence)
        assertEquals(listOf(11..12, 14..15, 17..18), day.generatedRanges)
        val exact = assertNotNull(reading("2023-02-15", "06:15:25").complete(anchor))
        assertEquals("2023-02-15T06:15:25", exact.occurrence)
        assertTrue(exact.generatedRanges.isEmpty())
        assertNull(exact.hint)
    }

    @Test fun impossibleDatesMissingEvidenceAndNoncanonicalTokensCannotProduceAnOccurrence() {
        assertNull(reading("02-29", "12:20").complete("2023-01-01T03:04:05"))
        assertNull(reading(null, null).complete(anchor))
        for (date in listOf("2024-04-31", "00-12", "", "2024-2-03"))
            assertNull(reading(date, "12:20").complete(anchor))
        for (time in listOf("24:00", "07:12:67", "", "2:16"))
            assertNull(reading("2024-02-29", time).complete(anchor))
        assertNull(reading(null, "12:20").complete("not a timestamp"))
    }

    @Test fun anEveningClockAfterMidnightUsesTheShownDateAndWarnsAgainstSavingAFutureTime() {
        val proposed = assertNotNull(reading(null, "23:58").complete(anchor))
        assertEquals("2024-03-01T23:58:37", proposed.occurrence)
        assertTrue(assertNotNull(proposed.hint).contains("晚于"))
    }
}
