package com.princeyadav.grayout.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.princeyadav.grayout.logic.TodayState
import com.princeyadav.grayout.logic.activeSchedulesText
import com.princeyadav.grayout.logic.daysInWords
import com.princeyadav.grayout.logic.endsNextDay
import com.princeyadav.grayout.logic.scheduleColorIndex
import com.princeyadav.grayout.model.Schedule
import com.princeyadav.grayout.model.daysOfWeekList
import com.princeyadav.grayout.model.formatTime
import com.princeyadav.grayout.ui.components.GrayoutCard
import com.princeyadav.grayout.ui.components.GrayoutToggle
import com.princeyadav.grayout.ui.components.HapticAction
import com.princeyadav.grayout.ui.components.SectionLabel
import com.princeyadav.grayout.ui.components.TodayStrip
import com.princeyadav.grayout.ui.components.performHaptic
import com.princeyadav.grayout.ui.rememberIs24HourFormat
import com.princeyadav.grayout.ui.theme.GrayoutTheme

@Composable
internal fun ScheduleListScreen(
    /** Null until the first rows are loaded: the screen then shows only its header. */
    schedules: List<Schedule>?,
    onAddSchedule: () -> Unit,
    onEditSchedule: (Long) -> Unit,
    onToggleEnabled: (Schedule) -> Unit,
    modifier: Modifier = Modifier,
    firingScheduleIds: Set<Long> = emptySet(),
    isPermissionGranted: Boolean = true,
    onSetupPermission: () -> Unit = {},
    today: TodayState? = null,
    enableError: Pair<Long, String>? = null,
    needsExactAlarms: Boolean = false,
    onAllowExactAlarms: () -> Unit = {},
) {
    val colors = GrayoutTheme.colors
    val typography = GrayoutTheme.typography
    val dimens = GrayoutTheme.dimens
    val is24Hour = rememberIs24HourFormat()

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(colors.bg)
            .padding(horizontal = dimens.screenPad),
    ) {
        item {
            Spacer(modifier = Modifier.height(dimens.sectionGap))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Schedules",
                    style = typography.headingMedium,
                    color = colors.text,
                    modifier = Modifier.semantics { heading() },
                )

                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .heightIn(min = dimens.minTouch)
                        .clip(RoundedCornerShape(dimens.radiusFull))
                        .clickable(role = Role.Button, onClick = onAddSchedule),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(dimens.microGap),
                        modifier = Modifier
                            .background(colors.text, RoundedCornerShape(dimens.radiusFull))
                            .padding(horizontal = dimens.sectionGap, vertical = dimens.tightGap),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Add,
                            contentDescription = null,
                            tint = colors.bg,
                            modifier = Modifier.size(dimens.iconSm),
                        )
                        Text(
                            text = "Add",
                            style = typography.bodyMedium.copy(fontWeight = FontWeight.ExtraBold),
                            color = colors.bg,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(dimens.sectionGap))
        }

        if (schedules?.isEmpty() == true) {
            item {
                GrayoutCard(wash = true) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(dimens.cardPad),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Spacer(modifier = Modifier.height(dimens.sectionGap))
                        Text(
                            text = "No schedules yet",
                            style = typography.bodyMedium,
                            color = colors.textMuted,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(modifier = Modifier.height(dimens.tightGap))
                        Text(
                            text = "Tap Add to turn grayscale on at set times",
                            style = typography.bodyMedium,
                            color = colors.textMuted,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(modifier = Modifier.height(dimens.sectionGap))
                    }
                }
            }
        } else if (schedules != null) {
            if (today != null) {
                item {
                    TodayCard(today = today, is24Hour = is24Hour, isPermissionGranted = isPermissionGranted)
                    Spacer(modifier = Modifier.height(dimens.cardGap))
                }
            }

            item {
                GrayoutCard {
                    Column(modifier = Modifier.padding(horizontal = dimens.cardPad)) {
                        schedules.forEachIndexed { index, schedule ->
                            if (index > 0) HorizontalDivider(thickness = 1.dp, color = colors.border)
                            ScheduleRow(
                                schedule = schedule,
                                is24Hour = is24Hour,
                                isFiringNow = isPermissionGranted && schedule.id in firingScheduleIds,
                                needsPermission = !isPermissionGranted && schedule.isEnabled,
                                mayRunLate = isPermissionGranted && needsExactAlarms && schedule.isEnabled,
                                error = enableError?.takeIf { it.first == schedule.id }?.second,
                                onEdit = { onEditSchedule(schedule.id) },
                                onToggle = { onToggleEnabled(schedule) },
                                onSetupPermission = onSetupPermission,
                                onAllowExactAlarms = onAllowExactAlarms,
                            )
                        }
                    }
                }
            }
        }

        item {
            Spacer(modifier = Modifier.height(dimens.sectionGap))
        }
    }
}

/** The Today strip, then one line per running schedule (like Home), or one sentence when none runs. */
@Composable
private fun TodayCard(today: TodayState, is24Hour: Boolean, isPermissionGranted: Boolean) {
    val colors = GrayoutTheme.colors
    val typography = GrayoutTheme.typography
    val dimens = GrayoutTheme.dimens
    val line = today.line
    val running = if (isPermissionGranted) today.active else emptyList()
    val sentence = when {
        !isPermissionGranted -> "Schedules need the grayscale permission to run"
        line == null -> "Nothing scheduled"
        running.isNotEmpty() -> "On now: " + activeSchedulesText(
            running.map { it.name to formatTime(it.at.hour, it.at.minute, is24Hour) },
        )
        line.at.toLocalDate() == today.date -> "Next: ${line.name} at ${formatTime(line.at.hour, line.at.minute, is24Hour)}"
        else -> "Nothing else scheduled today"
    }

    GrayoutCard(
        modifier = Modifier.clearAndSetSemantics {
            contentDescription = "Today. $sentence"
            heading()
        },
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(dimens.cardPad)) {
            SectionLabel("Today")
            Spacer(modifier = Modifier.height(dimens.tightGap))
            TodayStrip(today = today, is24Hour = is24Hour)
            Spacer(modifier = Modifier.height(dimens.tightGap))
            if (running.isEmpty()) {
                Text(text = sentence, style = typography.bodyRegular, color = colors.text)
            } else {
                running.forEach {
                    RunningScheduleLine(
                        name = it.name,
                        end = formatTime(it.at.hour, it.at.minute, is24Hour),
                        colorIndex = scheduleColorIndex(it.scheduleId),
                        style = typography.bodyRegular,
                    )
                }
            }
        }
    }
}

@Composable
private fun ScheduleRow(
    schedule: Schedule,
    is24Hour: Boolean,
    isFiringNow: Boolean,
    needsPermission: Boolean,
    mayRunLate: Boolean,
    error: String?,
    onEdit: () -> Unit,
    onToggle: () -> Unit,
    onSetupPermission: () -> Unit,
    onAllowExactAlarms: () -> Unit,
) {
    val colors = GrayoutTheme.colors
    val typography = GrayoutTheme.typography
    val dimens = GrayoutTheme.dimens
    val view = LocalView.current
    val overnight = endsNextDay(
        schedule.startTimeHour, schedule.startTimeMinute, schedule.endTimeHour, schedule.endTimeMinute,
    )
    val times = "${formatTime(schedule.startTimeHour, schedule.startTimeMinute, is24Hour)} → " +
        formatTime(schedule.endTimeHour, schedule.endTimeMinute, is24Hour)
    // An overnight end goes on the repeat line, so the time line holds only the two times.
    val days = daysInWords(schedule.daysOfWeekList) + if (overnight) " · ends next day" else ""

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = "Edit ${schedule.name}", onClick = onEdit)
            .padding(vertical = dimens.cardGap),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(dimens.cardGap),
    ) {
        Box(
            modifier = Modifier
                .size(dimens.dotSize)
                .background(colors.schedulePalette[scheduleColorIndex(schedule.id)], CircleShape),
        )
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(dimens.tightGap),
            ) {
                Text(
                    text = schedule.name,
                    style = typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                    color = colors.text,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (isFiringNow) NowPill()
            }
            Text(text = times, style = typography.monoSmall, color = colors.text)
            Text(text = days, style = typography.caption, color = colors.textMuted)
            when {
                error != null -> ProblemLine(Icons.Filled.Warning, error, colors.warning, live = true)
                needsPermission -> ProblemLine(
                    Icons.Filled.Warning, "Needs the grayscale permission", colors.warning,
                    action = "Fix", onAction = onSetupPermission,
                )
                mayRunLate -> ProblemLine(
                    Icons.Filled.Info, "Might start a few minutes late", colors.textMuted,
                    action = "Allow", onAction = onAllowExactAlarms,
                )
            }
        }
        GrayoutToggle(
            checked = schedule.isEnabled,
            onCheckedChange = {
                view.performHaptic(HapticAction.Toggle)
                onToggle()
            },
            contentDescription = "Schedule ${schedule.name}",
        )
    }
}

@Composable
private fun ProblemLine(
    icon: ImageVector,
    text: String,
    color: androidx.compose.ui.graphics.Color,
    live: Boolean = false,
    action: String? = null,
    onAction: () -> Unit = {},
) {
    val dimens = GrayoutTheme.dimens
    Row(
        modifier = if (live) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(dimens.tightGap),
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = color, modifier = Modifier.size(dimens.iconSm))
        Text(
            text = text,
            style = GrayoutTheme.typography.bodyRegular,
            color = color,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (action != null) TextAction(label = action, onClick = onAction)
    }
}
