package com.coach.desktop.books

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LiteratureRunningHeaderTest {
    @Test fun runningHeadersAndPageCountersNeverBecomeGuideSentences() {
        for (line in listOf(
            "JOURNAL ONE | https://doi.org/10.0000/journal.example.1 May 3, 2021 4 / 19",
            "a1111111111",
            "Page 4 of 19",
            "4 / 19",
            "p. 12",
        )) assertTrue(LiteratureScaffoldNoise.rejectsSentence(line), line)
    }

    @Test fun ordinaryProseThatMentionsPagesOrNumbersStays() {
        for (line in listOf(
            "The survey reached 4 of 19 districts in the first month of the study.",
            "Readers on page 4 of the report will find the same pattern in the harbour data.",
        )) assertFalse(LiteratureScaffoldNoise.rejectsSentence(line), line)
    }
}
