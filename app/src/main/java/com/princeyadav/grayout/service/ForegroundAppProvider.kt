package com.princeyadav.grayout.service

import android.app.usage.UsageEvents
import android.app.usage.UsageEventsQuery
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.SystemClock

/**
 * Reads the package of the current foreground app. This is the seam that lets
 * [ForegroundAppDetector] be unit-tested with a fake (mirrors the
 * [GrayscaleController] pattern); the production implementation talks to
 * [UsageStatsManager].
 */
interface ForegroundAppProvider {

    /**
     * Return the latest foreground package, including our own, or null on an
     * empty or denied read. The detector gates reads on the keyguard, carries
     * the last known package and decides when to end an exclusion.
     */
    fun currentForegroundPackage(): String?

    /** The app resumed since [beginMs] and still in front, for one shown over the lock screen. Null when there is none. */
    fun foregroundPackageSince(beginMs: Long): String? = null

    /** Reset on wake. A usage-access gap also permits one validated history lookup. */
    fun resetWindow(recoverHistory: Boolean = false) {}
}

/**
 * Production [ForegroundAppProvider] backed by [UsageStatsManager.queryEvents].
 *
 * The first poll after process start or an access gap can recover an app
 * that stayed open beyond the recent window. Normal polls need only resumes.
 */
class UsageStatsForegroundProvider(
    context: Context,
    nowMs: () -> Long = System::currentTimeMillis,
) : ForegroundAppProvider {

    private val usageStatsManager: UsageStatsManager? =
        context.getSystemService(UsageStatsManager::class.java)

    private val lookup = ForegroundRecoveryLookup(::queryForegroundPackage, nowMs, SystemClock::elapsedRealtime)

    override fun resetWindow(recoverHistory: Boolean) = lookup.resetWindow(recoverHistory)

    override fun currentForegroundPackage(): String? = lookup.currentForegroundPackage()

    // Validated: closing the app or showing the lock screen again clears it.
    override fun foregroundPackageSince(beginMs: Long): String? =
        queryForegroundPackage(beginMs, System.currentTimeMillis(), validateHistory = true)?.packageName

    // MOVE_TO_FOREGROUND is @Deprecated since API 29 in favour of ACTIVITY_RESUMED,
    // but ACTIVITY_RESUMED is API 29+ and this app's minSdk is 26. MOVE_TO_FOREGROUND
    // is still delivered on every supported release, so it is the correct choice.
    @Suppress("DEPRECATION")
    private fun queryForegroundPackage(begin: Long, end: Long, validateHistory: Boolean): ForegroundSample? {
        val events = try {
            // Filter before crossing Binder where supported. Recovery history
            // also needs pauses, screen-off, keyguard and reboot events.
            if (!validateHistory && Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                usageStatsManager?.queryEvents(
                    UsageEventsQuery.Builder(begin, end)
                        .setEventTypes(UsageEvents.Event.ACTIVITY_RESUMED)
                        .build(),
                )
            } else usageStatsManager?.queryEvents(begin, end)
        } catch (_: SecurityException) {
            null
        } ?: return null
        if (!events.hasNextEvent()) return null
        val event = UsageEvents.Event()
        val history = if (validateHistory) ForegroundHistory() else null
        var latestPackage: String? = null
        var latestTime = Long.MIN_VALUE
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (history != null) {
                val type = when (event.eventType) {
                    UsageEvents.Event.MOVE_TO_FOREGROUND -> ForegroundHistoryEvent.Resumed
                    UsageEvents.Event.MOVE_TO_BACKGROUND,
                    UsageEvents.Event.ACTIVITY_STOPPED -> ForegroundHistoryEvent.Backgrounded
                    UsageEvents.Event.SCREEN_NON_INTERACTIVE,
                    UsageEvents.Event.KEYGUARD_SHOWN,
                    UsageEvents.Event.DEVICE_SHUTDOWN,
                    UsageEvents.Event.DEVICE_STARTUP -> ForegroundHistoryEvent.Reset
                    else -> ForegroundHistoryEvent.Other
                }
                history.record(type, event.packageName, event.className)
            }
            if (event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND &&
                event.timeStamp >= latestTime
            ) {
                latestTime = event.timeStamp
                latestPackage = event.packageName
            }
        }
        val pkg = if (validateHistory) history?.packageName else latestPackage
        return pkg?.let { ForegroundSample(it, latestTime) }
    }
}
