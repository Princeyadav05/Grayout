package com.princeyadav.grayout.service

import com.princeyadav.grayout.fakes.FakeGrayscaleController
import com.princeyadav.grayout.fakes.FakeSharedPreferences
import com.princeyadav.grayout.scheduling.ArmedScheduleAlarm
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The break on the real countdown record, tick, observer and exclusion functions. */
class ColorBreakTest {
    private val prefs = FakeSharedPreferences()
    private val restore = EnforcementPrefs(prefs)
    private val exclusions = ExclusionPrefs(prefs)
    private val grayscale = FakeGrayscaleController().apply { grayscaleEnabled = true }
    private val alarm = EnforcementAlarmState(prefs)
    private var now = 1_000_000L
    private var screenOn = true

    /** What the OS would deliver, or null once cancelled. */
    private var generation: String? = null

    private fun takeBreak(minutes: Int, boot: Int = BOOT): Boolean = applyColorBreak(
        exclusions, grayscale,
        arm = {
            generation = alarm.save(now + minutes * MINUTE, boot, restore.getInterval(), isBreak = true)
            alarm.breakDeadline(boot) != null
        },
        disarm = ::cancel,
    )

    private fun cancel() {
        alarm.clear()
        generation = null
    }

    /** EnforcementAlarmReceiver's path: accept the delivery, tick, and spend the alarm unless the write failed. */
    private fun fireAlarm(inWindow: Boolean = false): EnforcementTickResult? {
        if (!alarm.acceptsDelivery(generation, BOOT, restore.getInterval(), now)) return null
        val result = applyEnforcementTick(
            restore, exclusions, grayscale, inWindow, alarm.breakDeadline(BOOT) != null, { screenOn },
        )
        if (result != EnforcementTickResult.WriteFailed) cancel()
        return result
    }

    private fun changeSeen(restoreAllowed: Boolean = true): Long? = countdownAfterChange(
        ObserverPass(restore.getInterval(), exclusions.isExcludedAppActive(), grayscale.grayscaleEnabled, null, now),
        alarm, BOOT,
    ) { restoreAllowed }

    private fun foreground(kept: Boolean) = applyExclusionTransition(
        nextExclusionTransition(
            "app", "own", kept, exclusions.isExcludedAppActive(), grayscale.grayscaleEnabled,
            exclusions.wasGrayscaleOnBeforeExclusion(),
        ),
        exclusions, grayscale, restore.getInterval(),
    ) {}

    private fun serviceRuns(excludedCount: Int = 0) =
        shouldServiceRun(restore.getInterval(), excludedCount, alarm.breakDeadline(BOOT) != null)

    @Test
    fun `restore off - one restore, the service lives until it is done, nothing recurs`() {
        assertFalse(serviceRuns())
        assertTrue(takeBreak(15))
        assertFalse(grayscale.grayscaleEnabled)
        assertTrue(serviceRuns())

        now += 15 * MINUTE - 1
        assertNull(fireAlarm())
        now += 1
        assertEquals(EnforcementTickResult.Applied, fireAlarm())
        assertTrue(grayscale.grayscaleEnabled)
        assertFalse(serviceRuns())
        assertFalse(alarm.hasRecord())

        // A later switch to color is not a break: with restore off it stays off.
        grayscale.setGrayscale(false)
        assertNull(alarm.breakDeadline(BOOT))
        assertEquals(EnforcementTickResult.Skipped, applyEnforcementTick(restore, exclusions, grayscale))
    }

    @Test
    fun `restore on - the break replaces the interval once`() {
        restore.setInterval(5)
        val end = now + 30 * MINUTE
        takeBreak(30)
        // The settings observer sees the switch to color, and later a repeat of it.
        assertEquals(end, changeSeen())
        now += 6 * MINUTE
        assertEquals(end, changeSeen())
        // A new interval, or turning restore off, applies after the break.
        restore.setInterval(0)
        assertEquals(end, alarm.deadline(BOOT, 0))
        restore.setInterval(1)
        assertEquals(end, alarm.deadline(BOOT, 1))

        now = end
        assertEquals(EnforcementTickResult.Applied, fireAlarm())
        grayscale.setGrayscale(false)
        assertEquals(now + MINUTE, changeSeen())
        alarm.save(now + MINUTE, BOOT, 1)
        assertNull(alarm.breakDeadline(BOOT))
    }

    @Test
    fun `observer after a partial enable keeps a due retry outside a break`() {
        restore.setInterval(5)
        grayscale.grayscaleEnabled = false
        val retry = now - 20
        alarm.save(retry, BOOT, 5)
        assertEquals(retry, changeSeen())
        assertNull(changeSeen(restoreAllowed = false))
        alarm.save(now + MINUTE, BOOT, 5)
        assertEquals(now + 5 * MINUTE, changeSeen())
    }

    @Test
    fun `unrelated callbacks and a partial enable keep the exact break alarm with restore on or off`() {
        for (interval in listOf(0, 5)) {
            restore.setInterval(interval)
            val end = now + 15 * MINUTE
            assertTrue(takeBreak(15))
            val original = generation
            foreground(kept = true)
            now += MINUTE
            assertEquals(end, changeSeen(restoreAllowed = false))
            foreground(kept = false)

            // Let the mode write through but drop both attempts to set the enabled flag.
            var settings = NEUTRAL_OFF_STATE
            val success = writeDaltonizerState(
                settings, GRAYSCALE_ON_STATE,
                read = { if (it == DALTONIZER_MODE) settings.mode else settings.enabled },
                write = { key, value -> if (key == DALTONIZER_MODE) settings = settings.copy(mode = value) },
            )
            assertFalse(success)
            assertEquals(DaltonizerState(0, 0), settings)
            grayscale.grayscaleEnabled = isGrayscaleOn(settings)
            assertEquals(end, changeSeen())

            // A callback after the deadline must still leave the original alarm due.
            now = end + 20
            val retry = requireNotNull(changeSeen(restoreAllowed = false))
            assertEquals(end, retry)
            assertEquals(original, alarm.save(retry, BOOT, interval))
            assertEquals(end, alarm.breakDeadline(BOOT))
            assertEquals(EnforcementTickResult.Applied, fireAlarm())
            assertFalse(alarm.hasRecord())
        }
    }

    @Test
    fun `only during schedules - a break still ends outside a schedule`() {
        restore.setInterval(5)
        restore.setOnlyDuringSchedules(true)
        takeBreak(5)
        assertNotNull(changeSeen(restoreAllowed = false))
        now += 5 * MINUTE
        assertEquals(EnforcementTickResult.Applied, fireAlarm(inWindow = false))
        assertTrue(grayscale.grayscaleEnabled)

        // The next switch to color follows the setting again.
        grayscale.setGrayscale(false)
        assertNull(changeSeen(restoreAllowed = false))
    }

    @Test
    fun `gray turned on early ends the break and its old alarm cannot act`() {
        restore.setInterval(5)
        takeBreak(15)
        val old = generation
        grayscale.setGrayscale(true)
        assertNull(changeSeen())
        cancel()
        assertNull(alarm.breakDeadline(BOOT))

        grayscale.setGrayscale(false)
        now += 15 * MINUTE
        assertFalse(alarm.acceptsDelivery(old, BOOT, 5, now))
        restore.setInterval(0)
        assertFalse(alarm.acceptsDelivery(old, BOOT, 0, now))
    }

    @Test
    fun `an alarm that finds gray already on changes nothing`() {
        takeBreak(5)
        grayscale.grayscaleEnabled = true
        now += 5 * MINUTE
        assertEquals(EnforcementTickResult.Skipped, fireAlarm())
        assertFalse(alarm.hasRecord())
    }

    @Test
    fun `a schedule start or end replaces the break`() {
        for (scheduleOn in listOf(true, false)) {
            grayscale.grayscaleEnabled = true
            takeBreak(30)
            applyScheduleGrayscale(scheduleOn, exclusions, grayscale, endColorBreak = ::cancel)
            assertEquals(scheduleOn, grayscale.grayscaleEnabled)
            assertFalse(alarm.hasRecord())
            assertFalse(serviceRuns())
        }
    }

    @Test
    fun `a schedule write that fails keeps the break's restore`() {
        takeBreak(5)
        grayscale.failWrites = true
        assertFalse(applyScheduleGrayscale(true, exclusions, grayscale, endColorBreak = ::cancel))
        assertNotNull(alarm.breakDeadline(BOOT))
    }

    @Test
    fun `break ends in a kept-in-color app - gray comes back on leaving it, also with restore off`() {
        takeBreak(5)
        foreground(kept = true)
        now += 5 * MINUTE
        assertEquals(EnforcementTickResult.Skipped, fireAlarm())
        assertFalse(grayscale.grayscaleEnabled)
        assertFalse(alarm.hasRecord())

        foreground(kept = false)
        assertTrue(grayscale.grayscaleEnabled)
    }

    @Test
    fun `leaving a kept-in-color app during the break keeps color`() {
        takeBreak(15)
        foreground(kept = true)
        foreground(kept = false)
        assertFalse(grayscale.grayscaleEnabled)
        assertNotNull(alarm.breakDeadline(BOOT))
    }

    @Test
    fun `a break taken straight after a kept-in-color app is not cut short by leaving that app`() {
        foreground(kept = true)
        assertTrue(exclusions.wasGrayscaleOnBeforeExclusion())
        grayscale.grayscaleEnabled = true // Turned on from Home, which is not an exit.
        takeBreak(15)
        foreground(kept = false)
        assertFalse(grayscale.grayscaleEnabled)
    }

    @Test
    fun `break ends with the screen off in a kept-in-color app - the phone wakes gray`() {
        takeBreak(5)
        foreground(kept = true)
        screenOn = false
        now += 5 * MINUTE
        assertEquals(EnforcementTickResult.Applied, fireAlarm())
        assertTrue(grayscale.grayscaleEnabled)
        assertFalse(exclusions.isExcludedAppActive())
    }

    @Test
    fun `process death or a service restart keeps the same break`() {
        takeBreak(15)
        val restarted = EnforcementAlarmState(prefs)
        assertEquals(now + 15 * MINUTE, restarted.breakDeadline(BOOT))
        assertTrue(serviceRuns())
        // The start path registers the saved deadline again: same alarm, still a break.
        assertEquals(generation, restarted.save(now + 15 * MINUTE, BOOT, 0))
        assertNotNull(restarted.breakDeadline(BOOT))
        // "5 more min" moves the end and keeps it a break.
        restarted.save(now + 20 * MINUTE, BOOT, 0)
        assertEquals(now + 20 * MINUTE, restarted.breakDeadline(BOOT))
    }

    @Test
    fun `a reboot ends the break at once`() {
        takeBreak(15)
        assertFalse(alarm.isBreakFromEarlierBoot { BOOT })
        assertFalse(alarm.isBreakFromEarlierBoot { -1 })
        assertTrue(alarm.isBreakFromEarlierBoot { BOOT + 1 })
        assertNull(alarm.breakDeadline(BOOT + 1))

        val due = alarm.save(500L, BOOT + 1, 0, isBreak = true)
        assertTrue(alarm.acceptsDelivery(due, BOOT + 1, 0, 500L))
        assertFalse(alarm.isBreakFromEarlierBoot { BOOT + 1 })
    }

    @Test
    fun `an old break never turns a new countdown into a break`() {
        takeBreak(15)
        alarm.save(500L, BOOT + 1, 5)
        assertNull(alarm.breakDeadline(BOOT + 1))
        // Without a break there is nothing to check, so the boot count is not even read.
        assertFalse(alarm.isBreakFromEarlierBoot { error("read") })
    }

    @Test
    fun `permission lost at the end - the break stays armed and recovers`() {
        takeBreak(5)
        grayscale.canWrite = false
        now += 5 * MINUTE
        assertEquals(EnforcementTickResult.WriteFailed, fireAlarm())
        // The receiver's retry moves the same break.
        val retry = now + writeRetryDelayMs(MINUTE, canWriteSecureSettings = false)
        generation = alarm.save(retry, BOOT, restore.getInterval())
        assertTrue(serviceRuns())

        grayscale.canWrite = true
        now = retry
        assertEquals(EnforcementTickResult.Applied, fireAlarm())
        assertFalse(serviceRuns())
    }

    @Test
    fun `the restore is armed before the color write and taken back when gray stays on`() {
        var armedDuringWrite = false
        grayscale.duringWrite = { armedDuringWrite = alarm.breakDeadline(BOOT) != null }
        grayscale.failWrites = true
        assertFalse(takeBreak(5))
        assertTrue(armedDuringWrite)
        assertTrue(grayscale.grayscaleEnabled)
        assertFalse(alarm.hasRecord())
    }

    @Test
    fun `without a boot count the break is refused and gray stays`() {
        assertFalse(takeBreak(5, boot = -1))
        assertTrue(grayscale.grayscaleEnabled)
        assertEquals(0, grayscale.setGrayscaleCallCount)
        assertFalse(alarm.hasRecord())
    }

    @Test
    fun `an overdue break never says the service is stopping`() {
        assertEquals("Grayscale is coming back", idleNotificationText(interval = 0, onBreak = true))
        assertEquals("Stopping", idleNotificationText(interval = 0, onBreak = false))
        assertEquals("Automatic restore every 5 min", idleNotificationText(interval = 5, onBreak = true))
    }

    private val fullBreak = ColorEnd(1_000, grayReturns = true, breakEndMillis = 1_000, elapsedDeadline = 800)

    /** A countdown due at 1000, with the next schedule boundary at [at]. */
    private fun endWith(at: Long, isStart: Boolean, interval: Int = 0, covered: Boolean = false, onlyDuring: Boolean = false): ColorEnd {
        val local = LocalDateTime.parse("2026-04-13T09:00")
        val boundary = ArmedScheduleAlarm(
            "g", 1, if (isStart) at else 0, if (isStart) at + 1 else at, isStart, local, local.plusHours(1), "UTC",
        )
        return colorBreakEnd(1_000, 800, boundary, interval, onlyDuring) { covered }
    }

    @Test
    fun `restore off - color stays on when the schedule ends before the break`() {
        assertEquals(ColorEnd(900, grayReturns = false, breakEndMillis = 900), endWith(900, isStart = false))
        // At the same moment the schedule end wins, whichever alarm comes first.
        assertEquals(ColorEnd(1_000, grayReturns = false, breakEndMillis = 1_000), endWith(1_000, isStart = false))
        assertEquals(fullBreak, endWith(1_001, isStart = false))
        assertEquals(fullBreak, colorBreakEnd(1_000, 800, null, 0, false) { false })
    }

    @Test
    fun `gray comes back at a schedule start before the break ends, and at an end into another schedule`() {
        for (interval in listOf(0, 5)) {
            assertEquals(ColorEnd(900, grayReturns = true, breakEndMillis = 900), endWith(900, isStart = true, interval))
            assertEquals(ColorEnd(900, grayReturns = true, breakEndMillis = 900), endWith(900, isStart = false, interval, covered = true))
            assertEquals(fullBreak, endWith(1_001, isStart = true, interval))
        }
    }

    @Test
    fun `restore on - its own countdown starts at the schedule end, unless it needs a schedule`() {
        assertEquals(ColorEnd(900 + 5 * MINUTE, grayReturns = true, breakEndMillis = 900), endWith(900, isStart = false, interval = 5))
        assertEquals(ColorEnd(900, grayReturns = false, breakEndMillis = 900), endWith(900, isStart = false, interval = 5, onlyDuring = true))
    }

    @Test
    fun `another schedule that starts before the restore countdown ends brings gray back first`() {
        val local = LocalDateTime.parse("2026-04-13T09:00")
        val end = ArmedScheduleAlarm("g", 1, 0, 900, false, local, local.plusHours(1), "UTC")
        val nextStart = 900 + 5 * MINUTE
        assertEquals(
            ColorEnd(nextStart, grayReturns = true, breakEndMillis = 900),
            colorBreakEnd(1_000, 800, end, interval = 30, onlyDuringSchedules = false) { it >= nextStart },
        )
    }

    @Test
    fun `only a schedule start before the restore moves the promised time`() {
        val start = 5 * MINUTE
        fun starts(until: Long, covered: (Long) -> Boolean) = startBefore(0, until, covered)
        assertEquals(start, starts(30 * MINUTE) { it >= start })
        assertEquals(null, starts(5 * MINUTE) { it >= start })
        // Color inside a running schedule: that schedule has already started.
        assertEquals(null, starts(30 * MINUTE) { true })
        assertEquals(10 * MINUTE, starts(30 * MINUTE) { it < start || it >= 10 * MINUTE })
        assertEquals(null, starts(MINUTE) { it >= start })
    }

    private companion object {
        const val BOOT = 7
        const val MINUTE = 60_000L
    }
}
