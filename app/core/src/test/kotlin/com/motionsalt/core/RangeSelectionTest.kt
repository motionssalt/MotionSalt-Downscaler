package com.motionsalt.core

import org.junit.Assert.assertEquals
import org.junit.Test

class RangeSelectionTest {
    private val ids = (0..9).map { "f$it" }
    private fun set(vararg i: Int) = i.map { "f$it" }.toSet()

    @Test fun longPressOnUnselectedRowStartsAdding() {
        val s = RangeSelection(ids, emptySet(), anchor = null, pressed = 3)
        assertEquals(set(3), s.result())
    }

    @Test fun dragDownAddsRowsAndDragBackShrinks() {
        val s = RangeSelection(ids, emptySet(), null, 2)
        assertEquals(set(2, 3, 4, 5), s.moveTo(5))
        assertEquals(set(2, 3), s.moveTo(3))
        assertEquals(set(0, 1, 2), s.moveTo(0))
    }

    @Test fun longPressOnSelectedRowDeselectsWhatTheDragCovers() {
        val s = RangeSelection(ids, set(1, 2, 3, 4, 8), null, 2)
        assertEquals(set(1, 8), s.moveTo(4))
    }

    @Test fun rangeFromAnchorDownwardSelectsEveryRowBetween() {
        val s = RangeSelection(ids, set(2), anchor = 2, pressed = 7)
        assertEquals(set(2, 3, 4, 5, 6, 7), s.result())
    }

    @Test fun rangeFromAnchorUpwardSelectsEveryRowBetween() {
        val s = RangeSelection(ids, set(7), anchor = 7, pressed = 2)
        assertEquals(set(2, 3, 4, 5, 6, 7), s.result())
    }

    @Test fun rangeExtendsAndShrinksWithoutTouchingOtherRows() {
        val s = RangeSelection(ids, set(0, 5), anchor = 5, pressed = 8)
        assertEquals(set(0, 5, 6, 7, 8), s.result())
        assertEquals(set(0, 5, 6), s.moveTo(6))
        assertEquals(set(0, 3, 4, 5), s.moveTo(3))
    }

    @Test fun anchorOnUnselectedRowDeselectsTheRange() {
        val s = RangeSelection(ids, set(1, 2, 3, 4, 5), anchor = 6, pressed = 2)
        assertEquals(set(1), s.result())
    }

    @Test fun staleAnchorOutsideListFallsBackToPlainLongPress() {
        val s = RangeSelection(ids, emptySet(), anchor = 99, pressed = 4)
        assertEquals(set(4), s.result())
    }

    @Test fun indicesAreClampedWhenFingerLeavesTheList() {
        val s = RangeSelection(ids, emptySet(), null, 8)
        assertEquals(set(8, 9), s.moveTo(50))
        assertEquals(set(0, 1, 2, 3, 4, 5, 6, 7, 8), s.moveTo(-5))
    }

    @Test fun pressingTheAnchorItselfActsAsToggleStart() {
        val s = RangeSelection(ids, set(4), anchor = 4, pressed = 4)
        assertEquals(emptySet<String>(), s.result())
    }
}
