package com.princeyadav.grayout.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ForegroundRecoveryTest {
    @Test
    fun `first empty recent query uses history once then returns to normal polling`() {
        val calls = mutableListOf<Triple<Long, Long, Boolean>>()
        val end = RECOVERY_LOOKBACK_MS * 2
        val lookup = ForegroundRecoveryLookup({ begin, until, history ->
            calls.add(Triple(begin, until, history))
            if (history) ForegroundSample("already.open", 1) else null
        }, { end }, { 0 })

        assertEquals("already.open", lookup.currentForegroundPackage())
        repeat(3) { assertNull(lookup.currentForegroundPackage()) }
        assertEquals(1, calls.count { it.third })
        assertEquals(Triple(end - RECOVERY_LOOKBACK_MS, end, true), calls[1])
        assertEquals(4, calls.count { it == Triple(end - LOOKBACK_MS, end, false) })
    }

    @Test
    fun `only an access gap rearms history recovery for an app which stayed open`() {
        var scans = 0
        val lookup = ForegroundRecoveryLookup({ _, _, history ->
            if (history) {
                scans++
                ForegroundSample("still.open", 1)
            } else null
        }, { 100_000 }, { 0 })
        assertEquals("still.open", lookup.currentForegroundPackage())
        lookup.resetWindow()
        assertNull(lookup.currentForegroundPackage())
        lookup.resetWindow(recoverHistory = true)
        lookup.resetWindow()
        assertEquals("still.open", lookup.currentForegroundPackage())
        assertNull(lookup.currentForegroundPackage())
        assertEquals(2, scans)
    }

    @Test
    fun `fresh own package passes through without recovering older history`() {
        val historyFlags = mutableListOf<Boolean>()
        val lookup = ForegroundRecoveryLookup({ _, _, history ->
            historyFlags.add(history)
            ForegroundSample("own", 99_999)
        }, { 100_000 }, { 0 })
        assertEquals("own", lookup.currentForegroundPackage())
        assertEquals(listOf(false), historyFlags)
    }

    @Test
    fun `empty or denied history remains unknown and is not repeatedly scanned`() {
        var calls = 0
        val lookup = ForegroundRecoveryLookup({ begin, _, _ ->
            check(begin >= 0)
            calls++
            null
        }, { 1_000 }, { 0 })
        repeat(3) { assertNull(lookup.currentForegroundPackage()) }
        assertEquals(4, calls)
    }

    @Test
    fun `an empty poll does not advance past delayed or same millisecond resumes`() {
        var now = 100_000L
        val begins = mutableListOf<Long>()
        var event: ForegroundSample? = ForegroundSample("initial", now - 500)
        val lookup = ForegroundRecoveryLookup({ begin, end, _ ->
            begins += begin
            event?.takeIf { it.timeMs in begin until end }
        }, { now }, { now })

        assertEquals("initial", lookup.currentForegroundPackage())
        event = null
        now += 5_000
        assertNull(lookup.currentForegroundPackage())
        event = ForegroundSample("same.ms", 99_500)
        assertEquals("same.ms", lookup.currentForegroundPackage())
        event = ForegroundSample("late", 100_001)
        assertEquals("late", lookup.currentForegroundPackage())
        assertEquals(listOf(90_000L, 99_500L, 99_500L, 99_500L), begins)
        now += 6_000
        assertNull(lookup.currentForegroundPackage())
        assertEquals(now - LOOKBACK_MS, begins.last())
    }

    @Test
    fun `wake and clock changes force the full recent window without repeating startup history`() {
        var now = 100_000L
        val begins = mutableListOf<Long>()
        val lookup = ForegroundRecoveryLookup({ begin, end, history ->
            check(!history)
            begins += begin
            ForegroundSample("app", end - 50)
        }, { now }, { 1_000L })
        lookup.currentForegroundPackage()
        lookup.currentForegroundPackage()
        lookup.resetWindow()
        lookup.currentForegroundPackage()
        now += 2_000
        lookup.currentForegroundPackage()
        now -= 5_000
        lookup.currentForegroundPackage()
        assertEquals(listOf(90_000L, 99_950L, 90_000L, 92_000L, 87_000L), begins)
    }

    @Test
    fun `historical foreground is invalidated when that activity pauses`() {
        val history = ForegroundHistory()
        history.record(ForegroundHistoryEvent.Resumed, "outside", "Activity")
        assertEquals("outside", history.packageName)
        history.record(ForegroundHistoryEvent.Backgrounded, "outside", "Activity")
        assertNull(history.packageName)
    }

    @Test
    fun `old activity stopping does not erase a newer activity from the same package`() {
        val history = ForegroundHistory()
        history.record(ForegroundHistoryEvent.Resumed, "pkg", "OldActivity")
        history.record(ForegroundHistoryEvent.Resumed, "pkg", "CurrentActivity")
        history.record(ForegroundHistoryEvent.Backgrounded, "pkg", "OldActivity")
        assertEquals("pkg", history.packageName)
    }

    @Test
    fun `lock screen or restart invalidates history and unlock alone does not reestablish it`() {
        val history = ForegroundHistory()
        history.record(ForegroundHistoryEvent.Resumed, "outside", "Activity")
        history.record(ForegroundHistoryEvent.Reset, null, null)
        history.record(ForegroundHistoryEvent.Other, null, null)
        assertNull(history.packageName)
        history.record(ForegroundHistoryEvent.Resumed, "excluded", "Activity")
        assertEquals("excluded", history.packageName)
    }

    @Test
    fun `latest own package replaces previous excluded history verbatim`() {
        val history = ForegroundHistory()
        history.record(ForegroundHistoryEvent.Resumed, "excluded", "Activity")
        history.record(ForegroundHistoryEvent.Resumed, "own", "Activity")
        history.record(ForegroundHistoryEvent.Backgrounded, "excluded", "Activity")
        assertEquals("own", history.packageName)
    }
}
