package com.princeyadav.grayout.service

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context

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
}

/**
 * Production [ForegroundAppProvider] backed by [UsageStatsManager.queryEvents].
 *
 * Selects the package of the latest `MOVE_TO_FOREGROUND` event within a
 * [LOOKBACK_MS] window. The first background poll can make one conservative
 * [RECOVERY_LOOKBACK_MS] fallback query, resolving an app left open across process
 * death without repeatedly scanning history. `MOVE_TO_FOREGROUND` (value 1) is used rather than
 * `ACTIVITY_RESUMED` because the latter is API 29+ and would break the
 * minSdk-26 build; `MOVE_TO_FOREGROUND` is available since API 21 and still
 * delivered on newer releases.
 */
class UsageStatsForegroundProvider(
    context: Context,
    nowMs: () -> Long = System::currentTimeMillis,
) : ForegroundAppProvider {

    private val usageStatsManager: UsageStatsManager? =
        context.getSystemService(UsageStatsManager::class.java)

    private val lookup = ForegroundRecoveryLookup(::queryForegroundPackage, nowMs)

    override fun currentForegroundPackage(): String? = lookup.currentForegroundPackage()

    // MOVE_TO_FOREGROUND is @Deprecated since API 29 in favour of ACTIVITY_RESUMED,
    // but ACTIVITY_RESUMED is API 29+ and this app's minSdk is 26. MOVE_TO_FOREGROUND
    // is still delivered on every supported release, so it is the correct choice.
    @Suppress("DEPRECATION")
    private fun queryForegroundPackage(begin: Long, end: Long, validateHistory: Boolean): String? {
        val events = try {
            usageStatsManager?.queryEvents(begin, end)
        } catch (_: SecurityException) {
            null
        } ?: return null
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
        return if (validateHistory) history?.packageName else latestPackage
    }
}
