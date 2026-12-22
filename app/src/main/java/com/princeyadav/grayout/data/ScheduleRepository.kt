package com.princeyadav.grayout.data

import com.princeyadav.grayout.logic.schedulesOverlap
import com.princeyadav.grayout.model.Schedule
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class ScheduleRepository(
    private val dao: ScheduleDao,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    fun getAllSchedules(): Flow<List<Schedule>> = dao.getAllSchedules()

    suspend fun getEnabledSchedules(): List<Schedule> = dao.getEnabledSchedules()

    // Opening the editor immediately after a switch tap must see the committed choice.
    suspend fun getById(id: Long): Schedule? = scheduleOperationMutex.withLock { dao.getById(id) }

    // Queue on the caller's dispatcher in tap order. Invalidate under the same lock as
    // the write so a concurrent reconcile cannot republish old coverage in between.
    private suspend fun <T> mutate(write: suspend () -> T): T =
        scheduleOperationMutex.withLock { withContext(ioDispatcher) { write() } }

    suspend fun save(schedule: Schedule, invalidateCoverage: () -> Unit = {}): Long = mutate {
        invalidateCoverage()
        if (schedule.id == 0L) {
            dao.insert(schedule)
        } else {
            dao.update(schedule)
            schedule.id
        }
    }

    suspend fun delete(schedule: Schedule, invalidateCoverage: () -> Unit = {}) = mutate {
        invalidateCoverage()
        dao.delete(schedule)
    }

    suspend fun setEnabled(id: Long, enabled: Boolean, beforeWrite: suspend () -> Boolean = { true }): Boolean = mutate {
        if (!beforeWrite()) return@mutate false
        dao.setEnabled(id, enabled)
        true
    }

    /**
     * The first stored schedule whose window overlaps the candidate window in
     * real time, or null. Checks *all* schedules (enabled or not): the editor is
     * the only creation path, so refusing any geometric overlap here keeps the DB
     * free of overlapping pairs.
     */
    suspend fun findOverlap(
        daysOfWeek: String,
        startHour: Int,
        startMinute: Int,
        endHour: Int,
        endMinute: Int,
        excludeId: Long = 0L,
    ): Schedule? {
        val candidate = Schedule(
            name = "",
            daysOfWeek = daysOfWeek,
            startTimeHour = startHour,
            startTimeMinute = startMinute,
            endTimeHour = endHour,
            endTimeMinute = endMinute,
        )
        return dao.getAll().firstOrNull { existing ->
            existing.id != excludeId && schedulesOverlap(candidate, existing)
        }
    }
}
