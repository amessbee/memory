package com.mudassir.memory.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TickLabelTest {
    @Test
    fun labelGoesRightOfTickWhenItFits() {
        assertEquals(103f, tickLabelLeft(x = 100f, textWidth = 40f, canvasWidth = 1000f))
    }

    @Test
    fun tickInLastPixelsPutsLabelOnTheLeft() {
        // The crash: a tick 1.5 px from the right edge left negative room for its label.
        assertEquals(955.5f, tickLabelLeft(x = 998.5f, textWidth = 40f, canvasWidth = 1000f))
    }

    @Test
    fun labelIsSkippedWhenNeitherSideFits() {
        assertNull(tickLabelLeft(x = 20f, textWidth = 40f, canvasWidth = 50f))
    }
}
