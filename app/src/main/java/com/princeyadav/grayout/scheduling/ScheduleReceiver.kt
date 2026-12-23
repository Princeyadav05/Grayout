package com.princeyadav.grayout.scheduling

import android.app.ForegroundServiceStartNotAllowedException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.princeyadav.grayout.data.GrayoutDatabase
import com.princeyadav.grayout.data.ScheduleRepository
import com.princeyadav.grayout.service.EnforcementPrefs
import com.princeyadav.grayout.service.ExclusionPrefs
import com.princeyadav.grayout.service.GrayoutService
import com.princeyadav.grayout.service.shouldServiceRun
import kotlinx.coroutines.launch

class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ScheduleAlarmManager.ACTION_SCHEDULE_FIRE) return

        val db = GrayoutDatabase.getInstance(context)
        val repository = ScheduleRepository(db.scheduleDao())
        val alarmManager = ScheduleAlarmManager(context)

        val pendingResult = goAsync()
        receiverScope.launch {
            try {
                val generation = intent.getStringExtra(ScheduleAlarmManager.EXTRA_GENERATION)
                val legacyIsStart = if (intent.hasExtra(ScheduleAlarmManager.EXTRA_IS_START)) {
                    intent.getBooleanExtra(ScheduleAlarmManager.EXTRA_IS_START, false)
                } else null
                val handledStart = alarmManager.handleAlarm(repository, generation, legacyIsStart)
                if (handledStart != null) {
                    val prefs = context.getSharedPreferences(EnforcementPrefs.PREFS_NAME, Context.MODE_PRIVATE)
                    val interval = EnforcementPrefs(prefs).getInterval()
                    if (shouldStartServiceForScheduleEvent(handledStart, interval, ExclusionPrefs(prefs).getExcludedCount())) {
                        context.startForegroundServiceSafely(Intent(context, GrayoutService::class.java))
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}

/**
 * A start needs the service when enforcement is on or apps are kept in color, which the phone
 * may have killed; an end always reconciles it.
 */
internal fun shouldStartServiceForScheduleEvent(
    isStart: Boolean,
    persistedInterval: Int,
    excludedCount: Int = 0,
): Boolean = !isStart || shouldServiceRun(persistedInterval, excludedCount)

/**
 * Starts [GrayoutService] when automatic restore is on or an app is kept in color. Some phones
 * kill the service without restarting it, so a grayscale change made outside the app calls this.
 */
internal fun Context.startServiceIfNeeded() {
    val prefs = getSharedPreferences(EnforcementPrefs.PREFS_NAME, Context.MODE_PRIVATE)
    if (shouldServiceRun(EnforcementPrefs(prefs).getInterval(), ExclusionPrefs(prefs).getExcludedCount())) {
        startForegroundServiceSafely(Intent(this, GrayoutService::class.java))
    }
}

/**
 * Starts the foreground service, swallowing only the background-start rejection
 * that a schedule alarm can hit when [SCHEDULE_EXACT_ALARM] is revoked on API
 * 31/32 and the alarm is delivered inexactly while the app is backgrounded.
 *
 * The schedule state is already applied or deferred by the caller, so the dropped
 * start only defers the enforcement/exclusion re-arm to the next app launch —
 * far better than letting [ForegroundServiceStartNotAllowedException] escape and
 * crash the receiver, which would also break the reschedule chain. Any other
 * failure is rethrown so real bugs stay visible.
 */
internal fun Context.startForegroundServiceSafely(intent: Intent) {
    try {
        startForegroundService(intent)
    } catch (e: Exception) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            e is ForegroundServiceStartNotAllowedException
        ) {
            Log.w("ScheduleReceiver", "FGS start rejected from background; deferring service re-arm", e)
        } else {
            throw e
        }
    }
}
