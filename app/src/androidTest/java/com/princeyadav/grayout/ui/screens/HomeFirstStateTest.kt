package com.princeyadav.grayout.ui.screens

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.princeyadav.grayout.logic.TodayState
import com.princeyadav.grayout.logic.decodeCoverage
import com.princeyadav.grayout.logic.encodeCoverage
import com.princeyadav.grayout.logic.todayState
import com.princeyadav.grayout.model.Schedule
import com.princeyadav.grayout.ui.theme.GrayoutTheme
import com.princeyadav.grayout.viewmodel.HomeActiveSchedule
import com.princeyadav.grayout.viewmodel.HomeScheduleLine
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.ZoneOffset

@RunWith(AndroidJUnit4::class)
class HomeFirstStateTest {
    @get:Rule val composeRule = createComposeRule()

    private var today by mutableStateOf<TodayState?>(null)
    private var line by mutableStateOf<HomeScheduleLine?>(null)

    @Test
    fun noSchedulesIsSaidOnlyOnceLoaded() {
        showHome(coveredToday = stateOf(emptyList()))
        composeRule.onNodeWithText("No upcoming schedules").assertDoesNotExist()

        today = stateOf(emptyList())
        composeRule.onNodeWithText("No upcoming schedules").assertIsDisplayed()
    }

    @Test
    fun cardsBelowStayPutWhenTodaysSchedulesLoad() {
        // Two overlapping windows: two lines and a taller, two-lane strip.
        val schedules = listOf(schedule(1, "Focus", 9, 17), schedule(2, "Deep work", 10, 14))
        showHome(coveredToday = stateOf(decodeCoverage(encodeCoverage(schedules))))
        val before = composeRule.onNodeWithText("AUTOMATIC RESTORE").getUnclippedBoundsInRoot().top

        line = HomeScheduleLine(
            name = "Focus", colorIndex = 0, time = "5:00 PM", isActive = true, dayPrefix = null,
            active = listOf(HomeActiveSchedule("Focus", 0, "5:00 PM"), HomeActiveSchedule("Deep work", 1, "2:00 PM")),
        )
        today = stateOf(schedules)
        composeRule.onNodeWithText("Deep work", useUnmergedTree = true).assertExists()
        val after = composeRule.onNodeWithText("AUTOMATIC RESTORE").getUnclippedBoundsInRoot().top
        assertEquals(before.value, after.value, 1f)
    }

    private fun stateOf(schedules: List<Schedule>) =
        todayState(schedules, Instant.parse("2026-04-13T12:00:00Z"), ZoneOffset.UTC)

    private fun schedule(id: Long, name: String, start: Int, end: Int) = Schedule(
        id = id, name = name, daysOfWeek = "MON",
        startTimeHour = start, startTimeMinute = 0, endTimeHour = end, endTimeMinute = 0,
    )

    private fun showHome(coveredToday: TodayState) = composeRule.setContent {
        GrayoutTheme { TestHome(scheduleLine = line, today = today, coveredToday = coveredToday) }
    }
}
