package com.princeyadav.grayout.service

import android.content.Context
import android.content.Intent
import android.os.SystemClock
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

/** A schedule boundary decides the screen again, so it ends a break. */
internal fun endColorBreakForSchedule(context: Context) {
    if (!context.isOnColorBreak()) return
    cancelEnforcementCountdown(context)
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
