package com.princeyadav.grayout.ui.screens

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.princeyadav.grayout.logic.todayState
import com.princeyadav.grayout.ui.theme.GrayoutTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.ZoneOffset

@RunWith(AndroidJUnit4::class)
class ScreenAccessibilityTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun restoreSheetScrollsToItsLastSwitch() {
        showHome()
        composeRule.onNodeWithText("Change").performScrollTo().performClick()

        // Fails when the sheet has no scroll container, whatever the screen height.
        composeRule.onNodeWithContentDescription("Only during schedules").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun homeTitleAndSectionLabelsAreHeadings() {
        showHome()
        composeRule.onNodeWithText("Grayout").assert(isHeading())
        composeRule.onNodeWithText("AUTOMATIC RESTORE").assert(isHeading())
    }

    @Test
    fun editorTitleIsAHeadingAndItsErrorIsAnnounced() {
        composeRule.setContent {
            GrayoutTheme {
                ScheduleEditorScreen(
                    name = "Focus", selectedDays = emptySet(),
                    startHour = 9, startMinute = 0, endHour = 17, endMinute = 0,
                    overlapError = "Pick at least one day", isEditMode = false, onNameChange = {}, onToggleDay = {},
                    onSetStartTime = { _, _ -> }, onSetEndTime = { _, _ -> }, onSelectPreset = {},
                    onSave = {}, onDelete = {}, onBack = {},
                )
            }
        }
        composeRule.onNodeWithText("New schedule").assert(isHeading())
        composeRule.onNodeWithText("Pick at least one day")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
    }

    private fun showHome() {
        val today = todayState(emptyList(), Instant.EPOCH, ZoneOffset.UTC)
        composeRule.setContent {
            GrayoutTheme { TestHome(scheduleLine = null, today = today, coveredToday = today) }
        }
    }
}
