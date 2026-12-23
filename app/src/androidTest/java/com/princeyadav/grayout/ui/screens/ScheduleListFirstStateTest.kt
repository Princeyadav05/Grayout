package com.princeyadav.grayout.ui.screens

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.princeyadav.grayout.model.Schedule
import com.princeyadav.grayout.ui.theme.GrayoutTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScheduleListFirstStateTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun emptyCardShowsOnlyOnceLoaded() {
        var schedules by mutableStateOf<List<Schedule>?>(null)
        composeRule.setContent {
            GrayoutTheme {
                ScheduleListScreen(schedules = schedules, onAddSchedule = {}, onEditSchedule = {}, onToggleEnabled = {})
            }
        }
        composeRule.onNodeWithText("Schedules").assertIsDisplayed()
        composeRule.onNodeWithText("No schedules yet").assertDoesNotExist()

        schedules = emptyList()
        composeRule.onNodeWithText("No schedules yet").assertIsDisplayed()
    }
}
