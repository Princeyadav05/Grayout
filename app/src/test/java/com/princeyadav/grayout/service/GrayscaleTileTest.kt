package com.princeyadav.grayout.service

import com.princeyadav.grayout.fakes.FakeGrayscaleController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GrayscaleTileTest {

    private val grayscale = FakeGrayscaleController()
    private val shown = mutableListOf<Boolean>()

    @Test
    fun `tile shows the new state before the write`() {
        grayscale.duringWrite = { assertEquals(listOf(true), shown) }

        assertTrue(applyTileTap(grayscale, shown::add))

        assertTrue(grayscale.grayscaleEnabled)
        assertEquals(listOf(true), shown)
    }

    @Test
    fun `tile goes back to the real state when the write fails`() {
        grayscale.failWrites = true

        assertTrue(applyTileTap(grayscale, shown::add))

        assertEquals(listOf(true, false), shown)
    }

    @Test
    fun `without permission the tile shows nothing and asks for setup`() {
        grayscale.canWrite = false

        assertFalse(applyTileTap(grayscale, shown::add))

        assertTrue(shown.isEmpty())
        assertEquals(0, grayscale.setGrayscaleCallCount)
    }
}
