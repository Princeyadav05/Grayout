package com.princeyadav.grayout.service

import org.junit.Assert.assertEquals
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
    fun `a due retry is kept while any other change starts a full countdown`() {
        assertEquals(10_000L, observerRestoreTarget(savedDeadline = 10_000L, nowElapsedMs = 10_020L, intervalMinutes = 5))
        assertEquals(310_020L, observerRestoreTarget(savedDeadline = null, nowElapsedMs = 10_020L, intervalMinutes = 5))
        assertEquals(310_020L, observerRestoreTarget(savedDeadline = 60_000L, nowElapsedMs = 10_020L, intervalMinutes = 5))
    }

    @Test
    fun `the same state seen later restarts the countdown`() {
        assertFalse(isRepeatObserverPass(handled, handled.copy(atElapsedMs = 11_000L)))
    }
}
