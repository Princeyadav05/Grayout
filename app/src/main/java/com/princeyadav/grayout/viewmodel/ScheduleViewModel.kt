package com.princeyadav.grayout.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.princeyadav.grayout.data.ScheduleRepository
import com.princeyadav.grayout.logic.TodayState
import com.princeyadav.grayout.logic.nextScheduleLineChange
import com.princeyadav.grayout.logic.schedulesOverlap
import com.princeyadav.grayout.logic.todayState
import com.princeyadav.grayout.model.Schedule
import com.princeyadav.grayout.scheduling.AlarmScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Clock
import java.time.Duration
import java.time.temporal.ChronoUnit

class ScheduleViewModel(
    private val repository: ScheduleRepository,
    private val alarmManager: AlarmScheduler,
    private val canWriteSecureSettings: () -> Boolean,
    private val clock: () -> Clock = { Clock.systemDefaultZone() },
) : ViewModel() {

    // Null until the first rows arrive, so an unloaded list never looks like an empty one.
    private val stored: StateFlow<List<Schedule>?> = repository.getAllSchedules()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), null)

    // Only the switch previews the tap. Badges and the Today strip use committed rows.
    private val pending = MutableStateFlow<Map<Long, Schedule>>(emptyMap())
    val schedules: StateFlow<List<Schedule>?> = combine(stored, pending) { rows, changes ->
        if (changes.isEmpty()) rows else rows?.map { row ->
            changes[row.id]?.let { row.copy(isEnabled = it.isEnabled) } ?: row
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val _firingScheduleIds = MutableStateFlow<Set<Long>>(emptySet())
    val firingScheduleIds: StateFlow<Set<Long>> = _firingScheduleIds.asStateFlow()

    /** Why the last enable was refused, shown inline under that schedule's row. Cleared on the next toggle. */
    private val _enableError = MutableStateFlow<Pair<Long, String>?>(null)
    val enableError: StateFlow<Pair<Long, String>?> = _enableError.asStateFlow()

    private val _today = MutableStateFlow<TodayState?>(null)
    internal val today: StateFlow<TodayState?> = _today.asStateFlow()

    /** Collect only while the screen is visible; cancellation stops the boundary timer. */
    suspend fun observeFiringState(timeChanges: Flow<Unit> = emptyFlow()) {
        combine(stored.filterNotNull(), timeChanges.onStart { emit(Unit) }) { currentSchedules, _ ->
            currentSchedules
        }.collectLatest { currentSchedules ->
            while (true) {
                val reading = clock()
                val now = reading.instant()
                val zone = reading.zone
                val today = todayState(currentSchedules, now, zone)
                _firingScheduleIds.value = today.active.mapTo(mutableSetOf()) { it.scheduleId }
                _today.value = today

                // Each row needs its own boundary (per-schedule, instant-based), and the
                // Today strip's now marker and date move every minute while visible.
                val nextMinute = now.truncatedTo(ChronoUnit.MINUTES).plus(1, ChronoUnit.MINUTES)
                val nextBoundary = nextScheduleLineChange(currentSchedules, now, zone)
                val wake = if (nextBoundary != null && nextBoundary.isBefore(nextMinute)) nextBoundary else nextMinute
                delay(Duration.between(now, wake).toMillis().coerceAtLeast(1L))
            }
        }
    }

    fun toggleEnabled(schedule: Schedule) {
        val id = schedule.id
        // Two taps can arrive before Compose has drawn the first change.
        val current = pending.value[id] ?: stored.value?.firstOrNull { it.id == id } ?: schedule
        val target = current.copy(isEnabled = !current.isEnabled)
        pending.value += id to target
        _enableError.value = null
        viewModelScope.launch {
            var persisted = false
            var refusal: String? = null
            try {
                // Finish accepted taps in order even if the screen goes away.
                withContext(NonCancellable) {
                    persisted = repository.setEnabled(id, target.isEnabled) {
                        if (pending.value[id] !== target) return@setEnabled false
                        refusal = enableRefusal(target)
                        if (refusal != null || pending.value[id] !== target) return@setEnabled false
                        alarmManager.invalidateCoverage()
                        true
                    }
                    if (persisted) alarmManager.reschedule(repository, keepManualChoice = true)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                refusal = if (persisted) {
                    "Schedule changed, but alarms couldn't be updated."
                } else {
                    withContext(NonCancellable) { alarmManager.recoverFromFailedWrite(repository) }
                    "Couldn't change this schedule. Try again."
                }
            }
            if (pending.value[id] !== target) return@launch
            if (persisted) {
                // Room can publish after the write returns. Don't flash the old value.
                combine(stored, pending) { rows, changes ->
                    changes[id] !== target || rows.orEmpty().none { it.id == id && it.isEnabled != target.isEnabled }
                }.first { it }
            }
            if (pending.value[id] === target) {
                pending.value -= id
                refusal?.let { _enableError.value = id to it }
            }
        }
    }

    // Runs inside the mutation lock. A second enable must see the first one's write.
    private suspend fun enableRefusal(target: Schedule): String? {
        if (!target.isEnabled) return null
        if (!canWriteSecureSettings()) return "Turn on the grayscale permission first."
        val conflict = repository.getEnabledSchedules()
            .firstOrNull { it.id != target.id && schedulesOverlap(target, it) }
        return conflict?.let { "Overlaps with \"${it.name}\"" }
    }
}

class ScheduleViewModelFactory(
    private val repository: ScheduleRepository,
    private val alarmManager: AlarmScheduler,
    private val canWriteSecureSettings: () -> Boolean,
    private val clock: () -> Clock = { Clock.systemDefaultZone() },
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        return ScheduleViewModel(repository, alarmManager, canWriteSecureSettings, clock) as T
    }
}
