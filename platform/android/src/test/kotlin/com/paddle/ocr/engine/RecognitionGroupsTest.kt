package com.paddle.ocr.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class RecognitionGroupsTest {
    @Test fun aWideLineDoesNotForceUnrelatedShortLinesToRunAlone() {
        val groups = boundedLineGroups(listOf(250L, 1100L, 250L, 250L))
        assertEquals(listOf(listOf(1), listOf(0, 2, 3)), groups)
    }

    @Test fun oversizeLinesRunAloneAndTheExactLimitFits() {
        assertEquals(listOf(listOf(0), listOf(1, 2, 3)), boundedLineGroups(listOf(1201L, 1190L, 9L, 1L)))
        assertEquals(listOf(listOf(0, 1, 2)), boundedLineGroups(listOf(1L, 1190L, 9L)))
    }
}
