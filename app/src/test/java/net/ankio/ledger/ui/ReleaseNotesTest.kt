package net.ankio.ledger.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ReleaseNotesTest {
    @Test fun splitsBundledNotesInOrder() {
        assertEquals(listOf("第一条", "第二条"), ReleaseNotes.parse("第一条\u001F第二条"))
    }

    @Test fun blankInputProducesNoNotes() {
        assertEquals(emptyList<String>(), ReleaseNotes.parse(null))
        assertEquals(emptyList<String>(), ReleaseNotes.parse(""))
        assertEquals(emptyList<String>(), ReleaseNotes.parse("\u001F \u001F"))
    }

    @Test fun malformedEntriesAreDroppedAndLongListsCapped() {
        val notes = ReleaseNotes.sanitize(
            listOf("  第一条  ", "", "\n ", "第二条", "第三条", "第四条", "第五条", "第六条", "第七条")
        )
        assertEquals(listOf("第一条", "第二条", "第三条", "第四条", "第五条", "第六条"), notes)
    }

    @Test fun longNotesAreTruncated() {
        assertEquals(ReleaseNotes.MAX_LENGTH, ReleaseNotes.sanitize(listOf("字".repeat(300))).single().length)
    }
}
