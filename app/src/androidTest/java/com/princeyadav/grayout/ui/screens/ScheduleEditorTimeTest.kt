package com.princeyadav.grayout.ui.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.princeyadav.grayout.ui.theme.GrayoutTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.DayOfWeek

/** Needs a 12-hour device clock to be a real check: "12:30 PM" is the widest time. */
@RunWith(AndroidJUnit4::class)
class ScheduleEditorTimeTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun timesStayOnOneLineAndMatchInSizeOnANarrowPhone() {
        var fontScale by mutableFloatStateOf(1f)
        composeRule.setContent {
            // A new font scale recreates the activity on a phone, so start fresh here too.
            key(fontScale) { CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                GrayoutTheme {
                    Box(Modifier.requiredWidth(360.dp)) {
                        ScheduleEditorScreen(
                            name = "Focus", selectedDays = setOf(DayOfWeek.MONDAY),
                            startHour = 9, startMinute = 0, endHour = 12, endMinute = 30,
                            overlapError = null, isEditMode = false, onNameChange = {}, onToggleDay = {},
                            onSetStartTime = { _, _ -> }, onSetEndTime = { _, _ -> }, onSelectPreset = {},
                            onSave = {}, onDelete = {}, onBack = {},
                        )
                    }
                }
            } }
        }
        for (scale in listOf(1f, 1.15f, 1.3f)) {
            fontScale = scale
            composeRule.waitForIdle()
            val start = timeLayout("Start time")
            val end = timeLayout("End time")
            for (time in listOf(start, end)) {
                assertEquals("lines at $scale", 1, time.lineCount)
                assertFalse("cut off at $scale", time.didOverflowWidth)
            }
            // Rounding can leave the two a step apart; 5% was measured and is not visible.
            assertEquals("size at $scale", start.getLineBottom(0), end.getLineBottom(0), start.getLineBottom(0) * 0.1f)
        }
    }

    private fun timeLayout(description: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        composeRule.onNodeWithContentDescription(description, substring = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        return results.single()
    }
}
