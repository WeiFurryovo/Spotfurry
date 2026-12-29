package com.weifurry.spotfurry.presentation.components

import org.junit.Assert.*
import org.junit.Test

class PlayerGesturesTest {
    @Test fun onlyDominantLeftSwipesOpenSongMenu() {
        assertFalse(isMenuDirection(85f, 0f))
        assertFalse(isMenuDirection(-3f, -55f))
        assertFalse(isMenuDirection(-55f, 55f))
        assertTrue(isMenuDirection(-55f, 15f))
    }

    @Test fun finalUpCanBeTheFirstLargeMovementButATapPassesThrough() {
        val down = menuDrag(MenuDrag.Pending, -2f, 2f, 16f, 454, false)
        assertEquals(MenuDrag.Pending, down)
        assertEquals(MenuDrag.Open, menuDrag(down, -95f, 2f, 16f, 454, true))
        assertEquals(MenuDrag.PassThrough, menuDrag(down, -5f, 2f, 16f, 454, true))
    }

    @Test fun aPagerOrDismissDragCannotBeRecapturedAndShortSwipesAreNotTaps() {
        for ((dx, dy) in listOf(21f to 0f, -3f to -24f, -3f to 24f)) {
            val other = menuDrag(MenuDrag.Pending, dx, dy, 16f, 454, false)
            assertEquals(MenuDrag.PassThrough, other)
            assertEquals(other, menuDrag(other, -150f, 1f, 16f, 454, true))
        }
        val drag = menuDrag(MenuDrag.Pending, -46f, 1f, 16f, 454, false)
        assertEquals(MenuDrag.Captured, drag)
        assertEquals(MenuDrag.Captured, menuDrag(drag, 0f, 0f, 16f, 454, true))
        assertEquals(MenuDrag.Open, menuDrag(drag, -91f, 0f, 16f, 454, true))
    }

    @Test fun smallMovementAndReversalsDoNotOpenMenu() {
        assertFalse(opensSongMenu(-10f, 3f, 454))
        assertFalse(opensSongMenu(25f, 0f, 454))
        assertFalse(opensSongMenu(-100f, 150f, 454))
        assertFalse(opensSongMenu(-100f, 0f, 0))
        assertTrue(opensSongMenu(-105f, -10f, 454))
        assertTrue(opensSongMenu(-73f, 0f, 320))
    }
}
