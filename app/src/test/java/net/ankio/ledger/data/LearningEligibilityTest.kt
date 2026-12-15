package net.ankio.ledger.data

import org.junit.Assert.*
import org.junit.Test

class LearningEligibilityTest {
    @Test fun importMajorityIgnored() {
        val rows = (WriteKind.entries - WriteKind.LOCAL).flatMap { kind ->
            List(20) { Evidence(kind, true, it + 1L) }
        }
        assertEquals(0, rows.count { eligible(it, 0) })
        assertFalse(eligible(Evidence(WriteKind.LOCAL, false, 1), 0))
        assertTrue(eligible(Evidence(WriteKind.LOCAL, true, 1), 0))
    }

    @Test fun forgetSurvivesRebuild() {
        val old = listOf(0L, 1L, 5L).map { Evidence(WriteKind.LOCAL, true, it) }
        assertTrue(old.none { eligible(it, 5) })
        assertTrue(eligible(Evidence(WriteKind.LOCAL, true, 6), 5))
    }
}
