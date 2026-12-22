package com.princeyadav.grayout.scheduling

import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApplyActivationTest {

    @Test
    fun `reuse only the current operation's durable observation until the display changes`() {
        val writes = mutableListOf<Boolean>()
        fun stage(gray: Boolean, prior: PendingScheduleReconciliation?) =
            stageReconciliation(emptyList(), gray, prior) { writes += it.observedGray }

        val staged = stage(false, null)
        val beforeWrite = stage(false, staged)
        stage(true, beforeWrite)
        assertEquals(listOf(false, true), writes)
        stage(true, null)
        assertEquals(listOf(false, true, true), writes)
    }

    @Test
    fun `only a generation change can reuse an existing alarm token`() {
        val start = LocalDateTime.parse("2026-04-13T09:00")
        val alarm = ArmedScheduleAlarm("a", 7, 100, 200, true, start, start.plusHours(1), "UTC")
        assertTrue(alarm.sameOccurrence(alarm.copy(generation = "b")))
        assertFalse(alarm.sameOccurrence(null))
        assertFalse(alarm.sameOccurrence(alarm.copy(scheduleId = 8)))
        assertFalse(alarm.sameOccurrence(alarm.copy(isStart = false)))
        assertFalse(alarm.sameOccurrence(alarm.copy(zoneId = "Europe/London")))
        assertFalse(alarm.sameOccurrence(alarm.copy(endMillis = 201)))
        assertFalse(alarm.sameOccurrence(alarm.copy(windowStart = start.plusMinutes(1))))
    }

    @Test
    fun `an activation arms its closing boundary before the display write`() {
        val calls = mutableListOf<String>()

        applyActivation(true, armClosingBoundary = { calls += "arm" }) { calls += "write"; true }
        assertEquals(listOf("arm", "write"), calls)

        calls.clear()
        applyActivation(false, armClosingBoundary = { calls += "arm" }) { calls += "write"; true }
        assertEquals(listOf("write"), calls)
    }
}
