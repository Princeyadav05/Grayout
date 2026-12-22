package com.princeyadav.grayout.scheduling

import com.princeyadav.grayout.data.ScheduleRepository
import kotlin.coroutines.cancellation.CancellationException

/**
 * Abstraction over the alarm-rescheduling surface used by [ScheduleAlarmManager].
 *
 * Extracted so ViewModels and other injected callers depend on an interface
 * rather than the concrete, context-bound manager — which enables JVM-only
 * fakes to record [reschedule] invocations without touching [android.app.AlarmManager].
 */
interface AlarmScheduler {
    /**
     * [keepManualChoice] is for schedule edits: an active window whose coverage the
     * edit did not change keeps the user's manual colour choice. Boot resyncs it.
     */
    suspend fun reschedule(repository: ScheduleRepository, keepManualChoice: Boolean = false)

    /**
     * Call before writing schedules. Drops the persisted coverage snapshot so a process
     * death between the database write and [reschedule] can never leave stale coverage
     * behind: an empty snapshot only withholds schedule-only restores (the safe side)
     * until the next reschedule or reconcile rebuilds it.
     */
    fun invalidateCoverage() {}

    /**
     * After a failed schedule write: [invalidateCoverage] already dropped the snapshot, so rebuild
     * it from the rows that are still there. Best effort; the next launch rebuilds it as well.
     */
    suspend fun recoverFromFailedWrite(repository: ScheduleRepository) {
        try {
            reschedule(repository, keepManualChoice = true)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // The write error is what the user sees and can retry.
        }
    }
}
