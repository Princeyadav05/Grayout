package com.princeyadav.grayout.viewmodel

import com.princeyadav.grayout.data.ScheduleDao
import com.princeyadav.grayout.data.ScheduleRepository
import com.princeyadav.grayout.fakes.FakeScheduleAlarmManager
import com.princeyadav.grayout.fakes.FakeScheduleDao
import com.princeyadav.grayout.model.Schedule
import com.princeyadav.grayout.testutil.MainDispatcherRule
import com.princeyadav.grayout.testutil.fixedDateTime
import androidx.lifecycle.viewModelScope
import com.princeyadav.grayout.scheduling.AlarmScheduler
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.time.DayOfWeek
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
class ScheduleViewModelTest {

    @get:Rule val dispatcherRule = MainDispatcherRule()

    private lateinit var dao: FakeScheduleDao
    private lateinit var repository: ScheduleRepository
    private lateinit var alarm: FakeScheduleAlarmManager

    @Before
    fun setUp() {
        dao = FakeScheduleDao()
        repository = ScheduleRepository(dao, dispatcherRule.dispatcher)
        alarm = FakeScheduleAlarmManager()
    }

    private fun TestScope.vm(
        clock: () -> LocalDateTime = { fixedDateTime(DayOfWeek.MONDAY, 12, 0) },
    ): ScheduleViewModel = ScheduleViewModel(repository, alarm, canWriteSecureSettings = { true }) {
        Clock.fixed(clock().toInstant(ZoneOffset.UTC), ZoneOffset.UTC)
    }.also { viewModel ->
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.observeFiringState()
        }
    }

    private fun makeSchedule(
        id: Long = 0L,
        name: String = "Test",
        daysOfWeek: String = "MON,TUE,WED,THU,FRI",
        startHour: Int = 9,
        startMinute: Int = 0,
        endHour: Int = 17,
        endMinute: Int = 0,
        isEnabled: Boolean = true,
    ): Schedule = Schedule(
        id = id,
        name = name,
        daysOfWeek = daysOfWeek,
        startTimeHour = startHour,
        startTimeMinute = startMinute,
        endTimeHour = endHour,
        endTimeMinute = endMinute,
        isEnabled = isEnabled,
    )

    @Test
    fun `observer marks schedule firing when current time within window`() = runTest {
        val id = dao.insert(
            makeSchedule(
                daysOfWeek = "MON,TUE,WED,THU,FRI",
                startHour = 9,
                endHour = 17,
                isEnabled = true,
            )
        )

        val viewModel = vm(clock = { fixedDateTime(DayOfWeek.MONDAY, 12, 0) })
        advanceUntilIdle()

        assertTrue(
            "Expected firingScheduleIds to contain id=$id, was ${viewModel.firingScheduleIds.value}",
            viewModel.firingScheduleIds.value.contains(id),
        )
    }

    @Test
    fun `observer does not mark disabled schedule as firing`() = runTest {
        dao.insert(
            makeSchedule(
                daysOfWeek = "MON,TUE,WED,THU,FRI",
                startHour = 9,
                endHour = 17,
                isEnabled = false,
            )
        )

        val viewModel = vm(clock = { fixedDateTime(DayOfWeek.MONDAY, 12, 0) })
        advanceUntilIdle()

        assertTrue(
            "Expected firingScheduleIds to be empty, was ${viewModel.firingScheduleIds.value}",
            viewModel.firingScheduleIds.value.isEmpty(),
        )
    }

    @Test
    fun `observer does not mark schedule firing when current day not in schedule days`() = runTest {
        dao.insert(
            makeSchedule(
                daysOfWeek = "MON,TUE",
                startHour = 9,
                endHour = 17,
                isEnabled = true,
            )
        )

        val viewModel = vm(clock = { fixedDateTime(DayOfWeek.SATURDAY, 12, 0) })
        advanceUntilIdle()

        assertTrue(
            "Expected firingScheduleIds to be empty on Saturday, was ${viewModel.firingScheduleIds.value}",
            viewModel.firingScheduleIds.value.isEmpty(),
        )
    }

    @Test
    fun `observer handles midnight-crossing window at 23-30`() = runTest {
        val id = dao.insert(
            makeSchedule(
                daysOfWeek = "MON,TUE,WED,THU,FRI,SAT,SUN",
                startHour = 22,
                startMinute = 0,
                endHour = 2,
                endMinute = 0,
                isEnabled = true,
            )
        )

        val viewModel = vm(clock = { fixedDateTime(DayOfWeek.MONDAY, 23, 30) })
        advanceUntilIdle()

        assertTrue(
            "Expected id=$id to be firing at Mon 23:30 inside 22-02 window, was ${viewModel.firingScheduleIds.value}",
            viewModel.firingScheduleIds.value.contains(id),
        )
    }

    @Test
    fun `toggle is visible while validation waits and a second tap on the stale row wins`() = runTest {
        val id = dao.insert(makeSchedule(isEnabled = false))
        val row = dao.getById(id)!!
        val gate = CompletableDeferred<Unit>()
        val slowDao = object : ScheduleDao by dao {
            override suspend fun getEnabledSchedules(): List<Schedule> {
                gate.await()
                return dao.getEnabledSchedules()
            }
        }
        repository = ScheduleRepository(slowDao, dispatcherRule.dispatcher)
        val viewModel = vm()
        backgroundScope.launch { viewModel.schedules.collect {} }
        runCurrent()
        viewModel.toggleEnabled(row)
        runCurrent()
        val optimistic = viewModel.schedules.value!!.single().isEnabled
        val stored = dao.getById(id)!!.isEnabled
        viewModel.toggleEnabled(row)
        runCurrent()
        val reversed = viewModel.schedules.value!!.single().isEnabled
        gate.complete(Unit)
        advanceUntilIdle()

        assertTrue(optimistic)
        assertFalse(stored)
        assertFalse(reversed)
        assertEquals(listOf("invalidate", "reschedule"), alarm.calls)
        assertFalse(dao.getById(id)!!.isEnabled)
        assertFalse(viewModel.schedules.value!!.single().isEnabled)
        assertEquals(null, viewModel.enableError.value)
    }

    @Test
    fun `two concurrent enables cannot both pass an overlap check`() = runTest {
        val a = dao.insert(makeSchedule(name = "First", isEnabled = false))
        val b = dao.insert(makeSchedule(name = "Second", isEnabled = false))
        val gate = CompletableDeferred<Unit>()
        val slowDao = object : ScheduleDao by dao {
            override suspend fun getEnabledSchedules(): List<Schedule> {
                val snapshot = dao.getEnabledSchedules()
                gate.await()
                return snapshot
            }
        }
        repository = ScheduleRepository(slowDao, dispatcherRule.dispatcher)
        val viewModel = vm()
        backgroundScope.launch { viewModel.schedules.collect {} }
        runCurrent()
        viewModel.toggleEnabled(dao.getById(a)!!)
        viewModel.toggleEnabled(dao.getById(b)!!)
        runCurrent()
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf(a), dao.getEnabledSchedules().map { it.id })
        assertFalse(viewModel.schedules.value!!.last().isEnabled)
        assertEquals(b to "Overlaps with \"First\"", viewModel.enableError.value)
    }

    @Test
    fun `failed write rolls back the switch and the next tap retries`() = runTest {
        val id = dao.insert(makeSchedule())
        val row = dao.getById(id)!!
        var fail = true
        val failingDao = object : ScheduleDao by dao {
            override suspend fun setEnabled(id: Long, enabled: Boolean) {
                if (fail) error("Write failed")
                dao.setEnabled(id, enabled)
            }
        }
        repository = ScheduleRepository(failingDao, dispatcherRule.dispatcher)
        val viewModel = vm()
        backgroundScope.launch { viewModel.schedules.collect {} }
        runCurrent()
        viewModel.toggleEnabled(row)
        advanceUntilIdle()
        assertTrue(viewModel.schedules.value!!.single().isEnabled)
        assertEquals(id to "Couldn't change this schedule. Try again.", viewModel.enableError.value)
        assertEquals("coverage is rebuilt after the failed write", listOf("invalidate", "reschedule"), alarm.calls)

        fail = false
        viewModel.toggleEnabled(row)
        advanceUntilIdle()
        assertFalse(viewModel.schedules.value!!.single().isEnabled)
        assertEquals(null, viewModel.enableError.value)
    }

    @Test
    fun `toggleEnabled flips state and triggers alarm manager reschedule`() = runTest {
        val id = dao.insert(
            makeSchedule(
                daysOfWeek = "MON,TUE,WED,THU,FRI",
                startHour = 9,
                endHour = 17,
                isEnabled = false,
            )
        )

        val viewModel = vm()
        advanceUntilIdle()

        val inserted = dao.getById(id)!!
        assertFalse("Precondition: schedule should start disabled", inserted.isEnabled)

        val baselineRescheduleCalls = alarm.rescheduleCallCount

        viewModel.toggleEnabled(inserted)
        advanceUntilIdle()

        val afterToggle = dao.getById(id)!!
        assertTrue("Expected schedule to be enabled after toggle", afterToggle.isEnabled)
        assertTrue(
            "Expected at least one reschedule after toggleEnabled, had ${alarm.rescheduleCallCount} total",
            alarm.rescheduleCallCount > baselineRescheduleCalls,
        )
        assertEquals("A schedule edit must not override a manual color choice", true, alarm.lastKeepManualChoice)
    }

    @Test
    fun `leaving the screen mid-toggle still reschedules the persisted change`() = runTest {
        val id = dao.insert(makeSchedule(isEnabled = false))
        val gate = CompletableDeferred<Unit>()
        var rescheduled = 0
        val slowAlarm = object : AlarmScheduler {
            override suspend fun reschedule(repository: ScheduleRepository, keepManualChoice: Boolean) {
                gate.await()
                rescheduled++
            }
        }
        val vm = ScheduleViewModel(repository, slowAlarm, canWriteSecureSettings = { true })

        vm.toggleEnabled(dao.getAll().first { it.id == id })
        advanceUntilIdle()
        // Back pops the screen after Room committed but before alarms were rebuilt.
        vm.viewModelScope.cancel()
        gate.complete(Unit)
        advanceUntilIdle()

        assertTrue(dao.getAll().first { it.id == id }.isEnabled)
        assertEquals(1, rescheduled)
    }

    @Test
    fun `toggleEnabled refuses to enable a schedule overlapping an enabled one`() = runTest {
        dao.insert(makeSchedule(name = "Live", daysOfWeek = "MON", startHour = 9, endHour = 17))
        val id = dao.insert(
            makeSchedule(name = "Dupe", daysOfWeek = "MON", startHour = 10, endHour = 12, isEnabled = false),
        )

        val viewModel = vm()
        advanceUntilIdle()
        val baselineRescheduleCalls = alarm.rescheduleCallCount

        viewModel.toggleEnabled(dao.getById(id)!!)
        advanceUntilIdle()

        assertFalse("must not enable into an overlap", dao.getById(id)!!.isEnabled)
        assertEquals("no reschedule when the enable is refused", baselineRescheduleCalls, alarm.rescheduleCallCount)
        assertEquals(id to "Overlaps with \"Live\"", viewModel.enableError.value)
    }

    @Test
    fun `missing permission blocks enabling and retries after grant`() = runTest {
        var granted = false
        val id = dao.insert(makeSchedule(isEnabled = false))
        val viewModel = ScheduleViewModel(repository, alarm, canWriteSecureSettings = { granted })
        viewModel.toggleEnabled(dao.getById(id)!!)
        advanceUntilIdle()
        assertFalse(dao.getById(id)!!.isEnabled)
        assertEquals(0, alarm.rescheduleCallCount)
        assertEquals(id to "Turn on the grayscale permission first.", viewModel.enableError.value)

        granted = true
        viewModel.toggleEnabled(dao.getById(id)!!)
        advanceUntilIdle()
        assertEquals(null, viewModel.enableError.value) // The next toggle clears the inline error.
        assertTrue(dao.getById(id)!!.isEnabled)
        assertEquals(1, alarm.rescheduleCallCount)
    }

    @Test
    fun `missing permission does not prevent disabling enabled schedules`() = runTest {
        val id = dao.insert(makeSchedule())
        val viewModel = ScheduleViewModel(repository, alarm, canWriteSecureSettings = { false })
        viewModel.toggleEnabled(dao.getById(id)!!)
        advanceUntilIdle()
        assertFalse(dao.getById(id)!!.isEnabled)
        assertEquals(1, alarm.rescheduleCallCount)
    }

    @Test
    fun `visible badges update at start and end without querying the database again`() = runTest {
        val id = dao.insert(makeSchedule(daysOfWeek = "MON", startHour = 9, endHour = 10))
        val start = fixedDateTime(DayOfWeek.MONDAY, 8, 59)
        var queryCount = 0
        val countingDao = object : ScheduleDao by dao {
            override fun getAllSchedules() = kotlinx.coroutines.flow.flow {
                queryCount++
                dao.getAllSchedules().collect { emit(it) }
            }
        }
        val viewModel = ScheduleViewModel(ScheduleRepository(countingDao), alarm, canWriteSecureSettings = { true }) {
            Clock.fixed(start.toInstant(ZoneOffset.UTC).plusMillis(testScheduler.currentTime), ZoneOffset.UTC)
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.observeFiringState()
        }
        runCurrent()
        assertTrue(viewModel.firingScheduleIds.value.isEmpty())

        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(setOf(id), viewModel.firingScheduleIds.value)

        advanceTimeBy(3_600_000)
        runCurrent()
        assertTrue(viewModel.firingScheduleIds.value.isEmpty())
        assertEquals(1, queryCount)
    }

    @Test
    fun `interior starts update individual badges in overlapping legacy schedules`() = runTest {
        val first = dao.insert(makeSchedule(daysOfWeek = "MON", startHour = 9, endHour = 12))
        val second = dao.insert(makeSchedule(daysOfWeek = "MON", startHour = 10, endHour = 11))
        val start = fixedDateTime(DayOfWeek.MONDAY, 9, 59)
        val viewModel = vm { start.plusNanos(testScheduler.currentTime * 1_000_000) }
        runCurrent()
        assertEquals(setOf(first), viewModel.firingScheduleIds.value)

        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(setOf(first, second), viewModel.firingScheduleIds.value)

        advanceTimeBy(3_600_000)
        runCurrent()
        assertEquals(setOf(first), viewModel.firingScheduleIds.value)
    }

    @Test
    fun `database changes replace the pending boundary`() = runTest {
        val id = dao.insert(makeSchedule(daysOfWeek = "MON", startHour = 9, endHour = 10))
        val start = fixedDateTime(DayOfWeek.MONDAY, 8, 59)
        val viewModel = vm { start.plusNanos(testScheduler.currentTime * 1_000_000) }
        runCurrent()
        dao.setEnabled(id, false)
        runCurrent()

        advanceTimeBy(60_000)
        runCurrent()
        assertTrue(viewModel.firingScheduleIds.value.isEmpty())

        dao.setEnabled(id, true)
        runCurrent()
        assertEquals(setOf(id), viewModel.firingScheduleIds.value)

        dao.delete(dao.getById(id)!!)
        runCurrent()
        assertTrue(viewModel.firingScheduleIds.value.isEmpty())
    }

    @Test
    fun `cancelling observation stops the timer and resume refreshes immediately`() = runTest {
        val id = dao.insert(makeSchedule(daysOfWeek = "MON", startHour = 9, endHour = 10))
        val start = fixedDateTime(DayOfWeek.MONDAY, 8, 59).toInstant(ZoneOffset.UTC)
        var clockReads = 0
        val viewModel = ScheduleViewModel(repository, alarm, canWriteSecureSettings = { true }) {
            clockReads++
            Clock.fixed(start.plusMillis(testScheduler.currentTime), ZoneOffset.UTC)
        }
        val observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.observeFiringState()
        }
        runCurrent()
        observer.cancel()
        runCurrent()
        val beforePause = clockReads

        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(beforePause, clockReads)

        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.observeFiringState()
        }
        runCurrent()
        assertEquals(setOf(id), viewModel.firingScheduleIds.value)
    }

    @Test
    fun `midnight crossing badge ends on the following day`() = runTest {
        val id = dao.insert(makeSchedule(daysOfWeek = "MON", startHour = 22, endHour = 2))
        val start = fixedDateTime(DayOfWeek.TUESDAY, 1, 59)
        val viewModel = vm { start.plusNanos(testScheduler.currentTime * 1_000_000) }
        runCurrent()
        assertEquals(setOf(id), viewModel.firingScheduleIds.value)

        advanceTimeBy(60_000)
        runCurrent()
        assertTrue(viewModel.firingScheduleIds.value.isEmpty())
    }

    @Test
    fun `daylight saving gap uses the same resolved boundary as alarms`() = runTest {
        val id = dao.insert(makeSchedule(daysOfWeek = "SUN", startHour = 2, startMinute = 30, endHour = 4))
        val zone = ZoneId.of("America/New_York")
        val start = Instant.parse("2026-03-08T07:29:00Z")
        val viewModel = ScheduleViewModel(repository, alarm, canWriteSecureSettings = { true }) {
            Clock.fixed(start.plusMillis(testScheduler.currentTime), zone)
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.observeFiringState()
        }
        runCurrent()
        assertTrue(viewModel.firingScheduleIds.value.isEmpty())

        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(setOf(id), viewModel.firingScheduleIds.value)

        advanceTimeBy(30 * 60_000)
        runCurrent()
        assertTrue(viewModel.firingScheduleIds.value.isEmpty())
    }

    @Test
    fun `clock change refreshes badges immediately and replaces their delayed boundary`() = runTest {
        val id = dao.insert(makeSchedule(daysOfWeek = "MON", startHour = 9, endHour = 10))
        var base = Instant.parse("2026-04-13T08:00:00Z")
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val viewModel = ScheduleViewModel(repository, alarm, canWriteSecureSettings = { true }) {
            Clock.fixed(base.plusMillis(testScheduler.currentTime), ZoneOffset.UTC)
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.observeFiringState(changes)
        }
        runCurrent()
        assertTrue(viewModel.firingScheduleIds.value.isEmpty())

        base = Instant.parse("2026-04-13T09:59:00Z")
        changes.emit(Unit)
        runCurrent()
        assertEquals(setOf(id), viewModel.firingScheduleIds.value)
        advanceTimeBy(60_000)
        runCurrent()
        assertTrue(viewModel.firingScheduleIds.value.isEmpty())

        base = Instant.parse("2026-04-13T08:58:00Z")
        changes.emit(Unit)
        runCurrent()
        assertTrue(viewModel.firingScheduleIds.value.isEmpty())
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(setOf(id), viewModel.firingScheduleIds.value)
    }

    @Test
    fun `zone change invalidates badge timer without another schedule query`() = runTest {
        val id = dao.insert(makeSchedule(daysOfWeek = "MON", startHour = 9, endHour = 10))
        val start = Instant.parse("2026-04-13T08:59:00Z")
        var zone: ZoneId = ZoneOffset.UTC
        var subscriptions = 0
        val countingDao = object : ScheduleDao by dao {
            override fun getAllSchedules() = kotlinx.coroutines.flow.flow {
                subscriptions++
                dao.getAllSchedules().collect { emit(it) }
            }
        }
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val viewModel = ScheduleViewModel(ScheduleRepository(countingDao), alarm, canWriteSecureSettings = { true }) {
            Clock.fixed(start.plusMillis(testScheduler.currentTime), zone)
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.observeFiringState(changes)
        }
        runCurrent()
        zone = ZoneOffset.ofHours(1)
        changes.emit(Unit)
        runCurrent()
        assertEquals(setOf(id), viewModel.firingScheduleIds.value)
        advanceTimeBy(60_000)
        runCurrent()
        assertTrue(viewModel.firingScheduleIds.value.isEmpty())
        assertEquals(1, subscriptions)
    }

    @Test
    fun `repeated local time does not revive a badge for an already closed occurrence`() = runTest {
        val id = dao.insert(makeSchedule(daysOfWeek = "SUN", startHour = 1, startMinute = 30, endHour = 1, endMinute = 45))
        val start = Instant.parse("2026-11-01T05:29:00Z")
        val zone = ZoneId.of("America/New_York")
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val viewModel = ScheduleViewModel(repository, alarm, canWriteSecureSettings = { true }) {
            Clock.fixed(start.plusMillis(testScheduler.currentTime), zone)
        }
        val observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.observeFiringState(changes)
        }
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(setOf(id), viewModel.firingScheduleIds.value)
        advanceTimeBy(15 * 60_000)
        runCurrent()
        assertTrue(viewModel.firingScheduleIds.value.isEmpty())
        advanceTimeBy(50 * 60_000) // 01:35 on the second offset.
        changes.emit(Unit)
        runCurrent()
        assertTrue(viewModel.firingScheduleIds.value.isEmpty())

        observer.cancel()
        runCurrent()
        assertEquals(0, changes.subscriptionCount.value)
    }


    @Test
    fun `toggling invalidates coverage before the database write`() = runTest {
        val id = dao.insert(makeSchedule())
        val viewModel = ScheduleViewModel(repository, alarm, canWriteSecureSettings = { true })
        var enabledWhenInvalidated: Boolean? = null
        alarm.onInvalidate = { enabledWhenInvalidated = runBlocking { dao.getById(id)!!.isEnabled } }

        viewModel.toggleEnabled(dao.getById(id)!!)
        advanceUntilIdle()

        assertEquals(listOf("invalidate", "reschedule"), alarm.calls)
        assertEquals(true, enabledWhenInvalidated) // still the old value: invalidated first
        assertFalse(dao.getById(id)!!.isEnabled)
    }

    @Test
    fun `today state stops while hidden and refreshes on resume across midnight`() = runTest {
        dao.insert(makeSchedule(name = "Focus", daysOfWeek = "TUE", startHour = 9, endHour = 10))
        val start = fixedDateTime(DayOfWeek.MONDAY, 23, 58).toInstant(ZoneOffset.UTC)
        var clockReads = 0
        val viewModel = ScheduleViewModel(repository, alarm, canWriteSecureSettings = { true }) {
            clockReads++
            Clock.fixed(start.plusMillis(testScheduler.currentTime), ZoneOffset.UTC)
        }
        val observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.observeFiringState()
        }
        runCurrent()
        val monday = viewModel.today.value!!
        assertEquals(DayOfWeek.MONDAY, monday.date.dayOfWeek)
        assertTrue(monday.segments.isEmpty())

        observer.cancel()
        runCurrent()
        val readsWhileHidden = clockReads
        advanceTimeBy(5 * 60_000) // 00:03 Tuesday, screen not visible
        runCurrent()
        assertEquals(readsWhileHidden, clockReads) // no ticking while inactive

        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.observeFiringState()
        }
        runCurrent() // no minute tick needed: resume refreshes immediately
        val tuesday = viewModel.today.value!!
        assertEquals(DayOfWeek.TUESDAY, tuesday.date.dayOfWeek)
        assertEquals(1, tuesday.segments.size)
        assertEquals("Focus", tuesday.line?.name)
        assertTrue(tuesday.now < 0.01f)
    }

    @Test
    fun `schedules and today stay null until the first rows arrive`() = runTest {
        val rows = MutableSharedFlow<List<Schedule>>(replay = 1)
        repository = ScheduleRepository(object : ScheduleDao by dao {
            override fun getAllSchedules() = rows
        }, dispatcherRule.dispatcher)
        val viewModel = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.schedules.collect {} }
        runCurrent()
        assertNull(viewModel.schedules.value)
        assertNull(viewModel.today.value)

        rows.emit(emptyList())
        runCurrent()
        assertEquals(emptyList<Schedule>(), viewModel.schedules.value)
        assertEquals(DayOfWeek.MONDAY, viewModel.today.value?.date?.dayOfWeek)
    }
}
