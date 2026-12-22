package com.princeyadav.grayout.scheduling

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import com.princeyadav.grayout.data.ScheduleRepository
import com.princeyadav.grayout.data.scheduleOperationMutex
import com.princeyadav.grayout.logic.editSynchronizesActiveWindow
import com.princeyadav.grayout.logic.isCurrentlyFiring
import com.princeyadav.grayout.logic.legacyScheduleDeliveryTarget
import com.princeyadav.grayout.logic.nextScheduleEvent
import com.princeyadav.grayout.logic.scheduleDeliveryTarget
import com.princeyadav.grayout.logic.scheduleConfiguration
import com.princeyadav.grayout.logic.scheduleReconciliationTarget
import com.princeyadav.grayout.model.Schedule
import com.princeyadav.grayout.service.EnforcementPrefs
import com.princeyadav.grayout.service.ExclusionPrefs
import com.princeyadav.grayout.service.GrayoutService
import com.princeyadav.grayout.service.GrayscaleManager
import com.princeyadav.grayout.service.GrayscaleController
import com.princeyadav.grayout.service.GrayscaleStateLock
import com.princeyadav.grayout.service.applyScheduleGrayscale
import com.princeyadav.grayout.service.endColorBreakForSchedule
import com.princeyadav.grayout.service.isOnColorBreak
import com.princeyadav.grayout.service.writeRetryDelayMs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

class ScheduleAlarmManager(
    private val context: Context,
    private val clock: Clock? = null,
    private val grayscale: GrayscaleController = GrayscaleManager(context),
) : AlarmScheduler {

    private val alarmManager = context.getSystemService(AlarmManager::class.java)
    private val prefs = context.getSharedPreferences(EnforcementPrefs.PREFS_NAME, Context.MODE_PRIVATE)
    private val state = ScheduleAlarmState(prefs)
    private val reconciliationState = ScheduleReconciliationState(prefs)

    override fun invalidateCoverage() = prefs.clearScheduleCoverage()

    override suspend fun reschedule(
        repository: ScheduleRepository,
        keepManualChoice: Boolean,
    ): Unit = withContext(Dispatchers.IO) {
        scheduleOperationMutex.withLock {
            val enabledSchedules = repository.getEnabledSchedules()
            prefs.saveScheduleCoverage(enabledSchedules)
            val pending = reconciliationState.read()
            // Read before a configuration change clears it: unless the display has
            // changed since (as in reconcileSystemChange), the failed write is still owed.
            val owesRetry = pending != null && synchronized(GrayscaleStateLock) {
                ExclusionPrefs(prefs).isExcludedAppActive() ||
                    grayscale.isGrayscaleEnabled() == pending.observedGray
            }
            if (pending?.configuration?.let {
                    it != scheduleConfiguration(enabledSchedules)
                } == true) clearReconciliation()
            rescheduleAndSynchronizeWindow(enabledSchedules, state.read(), keepManualChoice, owesRetry)
        }
    }

    /** Rebuild OS registrations while preserving manual choices within unchanged coverage. */
    internal suspend fun reconcileSystemChange(
        repository: ScheduleRepository,
        retryOnly: Boolean = false,
    ): Unit = withContext(Dispatchers.IO) {
        scheduleOperationMutex.withLock {
            val schedules = repository.getEnabledSchedules()
            prefs.saveScheduleCoverage(schedules)
            val pending = reconciliationState.read()
            if (retryOnly && pending == null) return@withLock
            val armed = state.read()
            val decision = synchronized(GrayscaleStateLock) {
                val reading = currentClock()
                val now = reading.instant()
                val zone = reading.zone
                val configuration = scheduleConfiguration(schedules)
                val excluded = ExclusionPrefs(prefs).isExcludedAppActive()
                val mayRetry = pending != null && pending.configuration == configuration &&
                    (excluded || grayscale.isGrayscaleEnabled() == pending.observedGray)
                val boundaryTarget = if (retryOnly) {
                    // A retry can race a normal boundary. Consume its current
                    // decision before replacing the alarm, even when the older
                    // failed write was superseded by a manual display choice.
                    armed?.let { scheduleDeliveryTarget(it.event(), schedules, now, zone,
                        Instant.ofEpochMilli(it.startMillis), Instant.ofEpochMilli(it.endMillis)) }
                } else scheduleReconciliationTarget(armed, schedules, now, zone)
                val target = boundaryTarget ?: if (mayRetry) {
                    schedules.any { isCurrentlyFiring(it, now, zone) }
                } else null
                if (target != null) applyWithRecovery(target, schedules) {
                    replaceNextAlarm(schedules, now, zone)
                }
                else if (pending != null) clearReconciliation()
                DeliveryDecision(now, zone, null, rearmed = target == true)
            }
            if (!decision.rearmed) replaceNextAlarm(schedules, decision.at, decision.zone)
            if (reconciliationState.read() != null) scheduleReconciliationRetry()
            // Clock, zone and update changes can move coverage without any grayscale write.
            val restore = EnforcementPrefs(prefs)
            // A running break names the next boundary, so it must hear about them too.
            if ((restore.getInterval() > 0 && restore.isOnlyDuringSchedules()) || context.isOnColorBreak()) {
                context.startForegroundServiceSafely(Intent(context, GrayoutService::class.java))
            }
        }
    }

    /**
     * Consume only the current registration, validate its original occurrence, and
     * rearm without the editor/boot path's active-window display synchronization.
     * Returns the handled boundary kind (start/end), or null for an ignored event.
     */
    internal suspend fun handleAlarm(
        repository: ScheduleRepository,
        generation: String?,
        legacyIsStart: Boolean?,
    ): Boolean? = withContext(Dispatchers.IO) {
        scheduleOperationMutex.withLock {
            val armed = state.read()
            // A canceled/duplicate event must not replace a newer alarm or undo a
            // manual toggle after that registration. This includes legacy intents.
            if (armed != null && armed.generation != generation) {
                // Repair the persist-before-register crash gap without changing
                // generation/deadline or applying the stale delivery's display state.
                setExactAlarm(armed)
                return@withLock null
            }
            val enabledSchedules = repository.getEnabledSchedules()
            val decision = synchronized(GrayscaleStateLock) {
                val reading = currentClock()
                val now = reading.instant()
                val zone = reading.zone
                // Due ends still close after a zone change. Starts must be valid
                // in both the armed absolute interval and current civil window.
                val target = if (armed != null) {
                    scheduleDeliveryTarget(armed.event(), enabledSchedules, now, zone,
                        Instant.ofEpochMilli(armed.startMillis), Instant.ofEpochMilli(armed.endMillis))
                } else if (generation == null && !state.isInitialized()) {
                    legacyScheduleDeliveryTarget(legacyIsStart, enabledSchedules, now, zone)
                } else null
                val handledStart = if (target != null) {
                    applyWithRecovery(target, enabledSchedules) {
                        replaceNextAlarm(enabledSchedules, now, zone)
                    }
                    armed?.isStart ?: legacyIsStart
                } else null
                DeliveryDecision(now, zone, handledStart, rearmed = target == true)
            }
            // Expired, edited, or deleted current boundaries still advance the
            // chain, but never synchronize an active window after being ignored.
            // Keep the decision time: an end crossed during the display write
            // must still be armed, even if Android now needs to deliver it immediately.
            if (!decision.rearmed) replaceNextAlarm(enabledSchedules, decision.at, decision.zone)
            if (reconciliationState.read() != null) scheduleReconciliationRetry()
            decision.handledStart
        }
    }

    private fun replaceNextAlarm(
        schedules: List<Schedule>,
        now: Instant,
        zone: ZoneId,
        previous: ArmedScheduleAlarm? = null,
    ): ArmedScheduleAlarm? {
        val next = nextScheduleEvent(schedules, now, zone)?.let { ArmedScheduleAlarm.create(it, zone) }
        state.save(next)
        // For the same occurrence, UPDATE_CURRENT can refresh the token in place.
        // Always set it again: persisted provenance cannot prove Android registered it.
        // A different occurrence needs a fresh token so an old alarm cannot inherit its extras.
        if (next == null || !next.sameOccurrence(previous)) cancelAll()
        if (next != null) setExactAlarm(next)
        return next
    }

    /** Only boot and coverage-changing schedule edits synchronize an already active window. */
    private fun rescheduleAndSynchronizeWindow(
        enabledSchedules: List<Schedule>,
        priorAlarm: ArmedScheduleAlarm?,
        keepManualChoice: Boolean,
        owesRetry: Boolean,
    ) {
        val isCurrentlyInSchedule = synchronized(GrayscaleStateLock) {
            // Recheck after acquiring the transition lock. A boundary may have
            // passed while an in-flight detector write held it.
            val reading = currentClock()
            var applyTime = reading.instant()
            var zone = reading.zone
            var activeAtWrite: Boolean
            var needsRearm: Boolean
            fun synchronizes(at: Instant, atZone: ZoneId) = !keepManualChoice ||
                editSynchronizesActiveWindow(priorAlarm, enabledSchedules, at, atZone, owesRetry)
            // A record staged for an activation that then never happens must not be
            // read as an unfinished write: it would close unowned manual gray.
            var staged: PendingScheduleReconciliation? = null
            var registered = priorAlarm
            do {
                val active = enabledSchedules.any { isCurrentlyFiring(it, applyTime, zone) }
                if (active) {
                    // Save the retry record, then persist the closing boundary, before
                    // turning gray (see applyActivation).
                    if (staged == null && reconciliationState.read() == null && synchronizes(applyTime, zone)) {
                        staged = saveReconciliation(enabledSchedules)
                    }
                } else {
                    if (staged != null) reconciliationState.save(null)
                    staged = null
                    // Consume old closing evidence (or retain a failed close for retry)
                    // before replacing it. A skipped activation cannot claim manual gray.
                    rescheduleInactiveWindow(enabledSchedules, priorAlarm, applyTime, zone)
                }
                registered = replaceNextAlarm(enabledSchedules, applyTime, zone, registered)

                // Registration can cross either boundary. Refresh coverage and
                // rearm its current boundary before applying an active target;
                // do not depend on delivery of an already-due start to synchronize.
                val writeClock = currentClock()
                applyTime = writeClock.instant()
                zone = writeClock.zone
                activeAtWrite = enabledSchedules.any { isCurrentlyFiring(it, applyTime, zone) }
                needsRearm = active != activeAtWrite ||
                    registered?.event() != nextScheduleEvent(enabledSchedules, applyTime, zone) ||
                    (registered != null && registered.zoneId != zone.id)
            } while (needsRearm)
            if (activeAtWrite && synchronizes(applyTime, zone)) applyWithRecovery(true, enabledSchedules, staged)
            activeAtWrite
        }

        if (reconciliationState.read() != null) scheduleReconciliationRetry()

        val restore = EnforcementPrefs(prefs)
        // Schedule-only restore must re-check a pending countdown whenever coverage may have changed,
        // and a running break names the next boundary.
        if ((restore.getInterval() > 0 && (isCurrentlyInSchedule || restore.isOnlyDuringSchedules())) ||
            context.isOnColorBreak()
        ) {
            context.startForegroundServiceSafely(Intent(context, GrayoutService::class.java))
        }
    }

    /** Called under the transition lock, using evidence from before this reschedule. */
    private fun rescheduleInactiveWindow(
        enabledSchedules: List<Schedule>,
        priorAlarm: ArmedScheduleAlarm?,
        now: Instant,
        zone: ZoneId,
    ) {
        if (scheduleReconciliationTarget(priorAlarm, enabledSchedules, now, zone) == false) {
            // No failed-write record exists after a successful start. A valid
            // prior end still closes an occurrence missed while off.
            applyWithRecovery(false, enabledSchedules)
        } else {
            val pending = reconciliationState.read()
            if (pending != null) {
                if (ExclusionPrefs(prefs).isExcludedAppActive() ||
                    grayscale.isGrayscaleEnabled() == pending.observedGray) {
                    applyWithRecovery(false, enabledSchedules)
                } else clearReconciliation()
            }
        }
    }

    private fun applyWithRecovery(
        target: Boolean,
        schedules: List<Schedule>,
        staged: PendingScheduleReconciliation? = null,
        armClosingBoundary: () -> Unit = {},
    ) {
        val beforeWrite = saveReconciliation(schedules, staged)
        val success = applyActivation(target, armClosingBoundary) {
            applyScheduleGrayscale(
                target, ExclusionPrefs(prefs), grayscale,
                isScreenOn = { context.getSystemService(PowerManager::class.java).isInteractive },
                endColorBreak = { endColorBreakForSchedule(context) },
            )
        }
        if (success) clearReconciliation()
        else saveReconciliation(schedules, beforeWrite)
    }

    private fun saveReconciliation(
        schedules: List<Schedule>,
        staged: PendingScheduleReconciliation? = null,
    ): PendingScheduleReconciliation = stageReconciliation(
        schedules, grayscale.isGrayscaleEnabled(), staged, reconciliationState::save,
    )

    private fun clearReconciliation() {
        if (reconciliationState.read() != null) reconciliationState.save(null)
        val intent = Intent(context, SystemScheduleReceiver::class.java)
            .setAction(SystemScheduleReceiver.ACTION_RETRY)
        PendingIntent.getBroadcast(context, RETRY_REQUEST_CODE, intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)?.let {
            alarmManager.cancel(it)
            it.cancel()
        }
    }

    private fun scheduleReconciliationRetry() {
        val intent = Intent(context, SystemScheduleReceiver::class.java)
            .setAction(SystemScheduleReceiver.ACTION_RETRY)
        val pendingIntent = PendingIntent.getBroadcast(context, RETRY_REQUEST_CODE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        // Recovery is not a user-visible precise boundary and can be batched by Android.
        alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + writeRetryDelayMs(60_000L, grayscale.canWriteSecureSettings()),
            pendingIntent)
    }

    private fun setExactAlarm(alarm: ArmedScheduleAlarm) {
        val intent = Intent(context, ScheduleReceiver::class.java).apply {
            action = ACTION_SCHEDULE_FIRE
            putExtra(EXTRA_IS_START, alarm.isStart)
            putExtra(EXTRA_GENERATION, alarm.generation)
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context, REQUEST_CODE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        try {
            if (canScheduleExact()) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP, alarm.triggerMillis, pendingIntent,
                )
            } else {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP, alarm.triggerMillis, pendingIntent,
                )
            }
        } catch (_: SecurityException) {
            // Permission was revoked between the check and the call. Fall back to inexact.
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP, alarm.triggerMillis, pendingIntent,
            )
        }
    }

    private fun canScheduleExact(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()

    // A retained manager must see later device timezone changes too.
    private fun currentClock(): Clock = clock ?: Clock.systemDefaultZone()

    private data class DeliveryDecision(
        val at: Instant,
        val zone: ZoneId,
        val handledStart: Boolean?,
        val rearmed: Boolean,
    )

    private fun cancelAll() {
        val intent = Intent(context, ScheduleReceiver::class.java).apply {
            action = ACTION_SCHEDULE_FIRE
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context, REQUEST_CODE, intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )
        pendingIntent?.let {
            alarmManager.cancel(it)
            it.cancel()
        }
    }

    companion object {
        const val ACTION_SCHEDULE_FIRE = "com.princeyadav.grayout.SCHEDULE_FIRE"
        const val EXTRA_IS_START = "is_start"
        const val EXTRA_GENERATION = "schedule_generation"
        private const val REQUEST_CODE = 1001
        internal const val RETRY_REQUEST_CODE = 1002
    }
}

// Reuse only a successful commit for these schedules in this locked operation.
// A system setting can change during registration or a partially failed write.
internal fun stageReconciliation(
    schedules: List<Schedule>,
    observedGray: Boolean,
    staged: PendingScheduleReconciliation?,
    save: (PendingScheduleReconciliation) -> Unit,
): PendingScheduleReconciliation {
    if (staged != null && staged.observedGray == observedGray) return staged
    return PendingScheduleReconciliation(
        staged?.configuration ?: scheduleConfiguration(schedules), observedGray,
    ).also(save)
}

internal fun ArmedScheduleAlarm.sameOccurrence(other: ArmedScheduleAlarm?): Boolean =
    other != null && copy(generation = other.generation) == other

/**
 * Arms an activation's closing boundary before its display write. A process death
 * after a gray write but before arming its end would otherwise leave the window
 * gray past its end with no alarm left to close it. The caller saves the retry
 * record first, so a death before the write is retried.
 */
internal inline fun applyActivation(
    target: Boolean,
    armClosingBoundary: () -> Unit,
    write: () -> Boolean,
): Boolean {
    if (target) armClosingBoundary()
    return write()
}

/**
 * Whether Settings should ask for "Alarms & reminders". Only Android 12/12L let the
 * user deny it (33+ holds the non-revocable USE_EXACT_ALARM). Denied, schedules fall
 * back to inexact alarms that can arrive after a short window has already ended.
 */
internal fun needsExactAlarmAccess(sdkInt: Int, canScheduleExact: Boolean): Boolean =
    sdkInt in Build.VERSION_CODES.S..Build.VERSION_CODES.S_V2 && !canScheduleExact
