package com.princeyadav.grayout.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ObserverPassTest {

    private val handled = ObserverPass(
        interval = 5,
        excludedAppActive = false,
        grayscaleOn = false,
        alarmGeneration = "a",
        atElapsedMs = 10_000L,
    )

    @Test
    fun `second callback of one toggle is a repeat`() {
        assertFalse(isRepeatObserverPass(last = null, current = handled))
        assertTrue(isRepeatObserverPass(handled, handled.copy(atElapsedMs = 10_020L)))
    }

    @Test
    fun `any real change runs a full pass`() {
        val next = handled.copy(atElapsedMs = 10_020L)
        assertFalse(isRepeatObserverPass(handled, next.copy(grayscaleOn = true)))
        assertFalse(isRepeatObserverPass(handled, next.copy(excludedAppActive = true)))
        assertFalse(isRepeatObserverPass(handled, next.copy(interval = 10)))
        // The countdown was cancelled or replaced since: arm it again.
        assertFalse(isRepeatObserverPass(handled, next.copy(alarmGeneration = null)))
        assertFalse(isRepeatObserverPass(handled, next.copy(alarmGeneration = "b")))
    }

    @Test
    fun `the same state seen later restarts the countdown`() {
        assertFalse(isRepeatObserverPass(handled, handled.copy(atElapsedMs = 11_000L)))
    }
}
