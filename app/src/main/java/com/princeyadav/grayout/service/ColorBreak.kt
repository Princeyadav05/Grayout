package com.princeyadav.grayout.service

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.princeyadav.grayout.scheduling.ArmedScheduleAlarm
import com.princeyadav.grayout.scheduling.ScheduleAlarmState
import com.princeyadav.grayout.scheduling.hasScheduleCoverage
import com.princeyadav.grayout.scheduling.inScheduleWindowAt
import com.princeyadav.grayout.scheduling.startForegroundServiceSafely

/**
 * A color break: the user takes [minutes] of color and gray comes back by itself, also with
 * automatic restore off. It is the enforcement countdown, marked to run once. The alarm alone
 * brings gray back; the service shows the countdown and sees gray come on early.
 * Returns whether the screen is in color now.
 */
internal fun startColorBreak(context: Context, minutes: Int): Boolean {
    val prefs = context.getSharedPreferences(EnforcementPrefs.PREFS_NAME, Context.MODE_PRIVATE)
    val success = applyColorBreak(
        ExclusionPrefs(prefs),
        GrayscaleManager(context),
        arm = {
            scheduleEnforcementAlarmAtElapsed(
                context,
                SystemClock.elapsedRealtime() + minutes * 60_000L,
                EnforcementPrefs(prefs).getInterval(),
                isBreak = true,
            )
            context.isOnColorBreak()
        },
        disarm = { cancelEnforcementCountdown(context) },
    )
    if (context.isOnColorBreak()) context.startForegroundServiceSafely(Intent(context, GrayoutService::class.java))
    return success
}

/**
 * Arms the restore before the color write, so a process death between the two can never leave
 * color with nothing to end it. [arm] returns whether the countdown will be accepted when it is due
 * (it is not without a boot count); if not, the break is refused and gray stays. A write that left
 * gray on takes the restore back.
 */
internal fun applyColorBreak(
    exclusionPrefs: ExclusionPrefs,
    grayscale: GrayscaleController,
    arm: () -> Boolean,
    disarm: () -> Unit,
): Boolean = synchronized(GrayscaleStateLock) {
    if (!arm()) {
        disarm()
        return@synchronized false
    }
    val success = grayscale.setGrayscale(false)
    if (grayscale.isGrayscaleEnabled()) {
        disarm()
    } else if (exclusionPrefs.isExcludedAppActive()) {
        // Home was opened straight from a kept-in-color app. Leaving that app must not end the break.
        exclusionPrefs.setWasGrayscaleOnBeforeExclusion(false)
    }
    success
}

/**
 * Brings gray back like a schedule start does: a kept-in-color app stays in color and gray returns
 * when the user leaves it, also with automatic restore off.
 */
internal fun endOfColorBreak(
    exclusionPrefs: ExclusionPrefs,
    grayscale: GrayscaleController,
    isScreenOn: () -> Boolean,
): EnforcementTickResult {
    val wasGray = grayscale.isGrayscaleEnabled()
    return when {
        !applyScheduleGrayscale(true, exclusionPrefs, grayscale, isScreenOn = isScreenOn) -> EnforcementTickResult.WriteFailed
        !wasGray && grayscale.isGrayscaleEnabled() -> EnforcementTickResult.Applied
        else -> EnforcementTickResult.Skipped
    }
}

internal fun Context.isOnColorBreak(): Boolean = enforcementAlarmState().breakDeadline(bootCount()) != null

/**
 * Gray returns at [wallMillis], or color stays on after it. Only a break has [breakEndMillis].
 * It can end before gray returns if a schedule ends and starts a normal restore countdown.
 * [elapsedDeadline] lets Home refresh a relative time after a clock change. A schedule uses
 * its own fixed wall time instead.
 */
data class ColorEnd(
    val wallMillis: Long,
    val grayReturns: Boolean,
    val breakEndMillis: Long? = null,
    val elapsedDeadline: Long? = null,
)

/**
 * A schedule boundary up to [restoreWallMillis] decides the screen before the countdown does. Gray comes
 * on at a start, and at an end that another schedule still covers. Any other end cancels a break. Then
 * automatic restore starts its own countdown, unless it is off or only works during schedules.
 */
internal fun colorBreakEnd(
    restoreWallMillis: Long,
    elapsedDeadline: Long,
    boundary: ArmedScheduleAlarm?,
    interval: Int,
    onlyDuringSchedules: Boolean,
    inWindowAt: (Long) -> Boolean,
): ColorEnd {
    val boundaryMillis = boundary?.triggerMillis?.takeIf { it <= restoreWallMillis }
    return when {
        boundaryMillis == null -> ColorEnd(
            restoreWallMillis, grayReturns = true,
            breakEndMillis = restoreWallMillis, elapsedDeadline = elapsedDeadline,
        )
        boundary.isStart || inWindowAt(boundaryMillis) ->
            ColorEnd(boundaryMillis, grayReturns = true, breakEndMillis = boundaryMillis)
        interval <= 0 || onlyDuringSchedules ->
            ColorEnd(boundaryMillis, grayReturns = false, breakEndMillis = boundaryMillis)
        else -> {
            val restore = boundaryMillis + interval * 60_000L
            ColorEnd(startBefore(boundaryMillis, restore, inWindowAt) ?: restore, grayReturns = true, breakEndMillis = boundaryMillis)
        }
    }
}

/** The first schedule start in between, to the minute. Gray comes on there, whatever the countdown says. */
internal fun startBefore(fromMillis: Long, untilMillis: Long, inWindowAt: (Long) -> Boolean): Long? =
    (fromMillis + 60_000L..<untilMillis step 60_000L).firstOrNull { inWindowAt(it) && !inWindowAt(it - 60_000L) }

/** A schedule start brings gray back before a normal countdown does. [colorBreakEnd] covers a break. */
internal fun Context.colorEndOf(elapsedDeadline: Long): ColorEnd {
    val targetWall = restoreWallMillis(elapsedDeadline)
    if (!isOnColorBreak()) {
        // Schedules start on whole minutes, so look at whole minutes.
        val thisMinute = System.currentTimeMillis() / 60_000L * 60_000L
        val start = if (hasScheduleCoverage()) startBefore(thisMinute, targetWall, ::inScheduleWindowAt) else null
        return ColorEnd(start ?: targetWall, grayReturns = true, elapsedDeadline = elapsedDeadline.takeIf { start == null })
    }
    val prefs = getSharedPreferences(EnforcementPrefs.PREFS_NAME, Context.MODE_PRIVATE)
    val restore = EnforcementPrefs(prefs)
    return colorBreakEnd(
        targetWall, elapsedDeadline, ScheduleAlarmState(prefs).read(),
        restore.getInterval(), restore.isOnlyDuringSchedules(), ::inScheduleWindowAt,
    )
}

/** A schedule boundary decides the screen again, so it ends a break. */
internal fun endColorBreakForSchedule(context: Context) {
    if (!context.isOnColorBreak()) return
    cancelEnforcementCountdown(context)
    // Android can refuse the service start below, so automatic restore must not depend on it.
    restoreEnforcementAlarm(context)
    context.startForegroundServiceSafely(Intent(context, GrayoutService::class.java))
}

/**
 * A restart loses the alarm and its clock. End the break now: gray a little early is safe, color
 * that never ends is not. The normal alarm path then retries a failed write.
 */
internal fun endColorBreakFromEarlierBoot(context: Context) = synchronized(GrayscaleStateLock) {
    if (!context.enforcementAlarmState().isBreakFromEarlierBoot(context::bootCount)) return@synchronized
    val prefs = context.getSharedPreferences(EnforcementPrefs.PREFS_NAME, Context.MODE_PRIVATE)
    scheduleEnforcementAlarmAtElapsed(
        context, SystemClock.elapsedRealtime(), EnforcementPrefs(prefs).getInterval(), isBreak = true,
    )
}
