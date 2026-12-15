package net.ankio.ledger.capture

import org.junit.Assert.*
import org.junit.Test
import net.ankio.ledger.core.Direction

class PopupLayoutTest {
    @Test fun shortOverlayReducesOutsideSpaceBeforeShrinkingThePicker() {
        assertEquals(0, resultVerticalGap(180, 180, 32))
        assertEquals(12, resultVerticalGap(192, 180, 32))
        assertEquals(32, resultVerticalGap(600, 180, 32))
    }

    @Test fun shortPickerKeepsOneScrollableRowAndConfirmationWhenErrorWraps() {
        val content = 180 - 2 * 7
        fun rows(error: Int) = resultPickerHeight(content, error, 48, 52, 144)
        assertEquals(66, rows(0))
        assertEquals(66, rows(48))
        assertEquals(48, rows(76))
        assertEquals(48, rows(120))
        assertEquals(144, resultPickerHeight(500, 76, 48, 52, 144))
    }

    @Test fun categoryChangesRequireMatchingPostedDirectionAndAutomaticSource() {
        assertTrue(canChangeResultCategory(true, Direction.EXPENSE, Direction.EXPENSE))
        assertFalse(canChangeResultCategory(true, Direction.EXPENSE, Direction.INCOME))
        assertFalse(canChangeResultCategory(true, Direction.INCOME, null))
        assertFalse(canChangeResultCategory(false, Direction.EXPENSE, Direction.EXPENSE))
        assertFalse(canChangeResultCategory(true, null, null))
    }

    @Test fun usesSafeWidthAndClampsCornersWithoutChangingStyle() {
        val style = ResultPopupConfig.defaults().b
        assertEquals(850, resultWidth(1000, style, 240))
        assertEquals(300, resultWidth(300, style.copy(textSp = 22), 340))
        assertEquals(240, resultWidth(320, style.copy(widthPercent = 60), 240))
        assertEquals(85, style.widthPercent)
        assertEquals(21f, resultRadius(32, 300, 42), 0f)
        assertEquals(18f, resultRadius(32, 36, 100), 0f)
    }

    @Test fun expansionIsTemporary() {
        val card = ResultExpansion()
        assertFalse(card.expanded)
        card.toggle()
        assertTrue(card.expanded)
        assertFalse(ResultExpansion().expanded)
        card.toggle()
        assertFalse(card.expanded)
    }

    @Test fun repeatedStartPreservesDeadlineAndHeldTime() {
        val timer = ResultCountdown(6000)
        timer.start(100)
        timer.start(1100)
        assertEquals(5000L, timer.remaining(1100))
        timer.touch(true, 2100)
        timer.start(12100)
        assertTrue(timer.paused)
        assertEquals(4000L, timer.remaining(13100))
        timer.touch(false, 13100)
        assertEquals(0L, timer.remaining(17100))
    }

    @Test fun touchReleaseAndCancelResumeWhilePanelCloseRestarts() {
        val timer = ResultCountdown(6000)
        timer.start(100)
        timer.touch(true, 1100)
        assertEquals(5000L, timer.remaining(20000))
        timer.touch(false, 20000)
        assertEquals(4000L, timer.remaining(21000))
        timer.touch(true, 21000)
        timer.panel(true, 22000)
        timer.touch(false, 23000)
        assertTrue(timer.paused)
        assertEquals(4000L, timer.remaining(30000))
        timer.panel(false, 31000)
        assertEquals(6000L, timer.remaining(31000))
        timer.touch(true, 32000)
        timer.panel(true, 32000)
        timer.panel(false, 33000)
        assertTrue(timer.paused)
        timer.touch(false, 34000)
        assertEquals(0L, timer.remaining(40000))
        timer.touch(true, 40001)
        assertEquals(0L, timer.remaining(41000))
    }
}
