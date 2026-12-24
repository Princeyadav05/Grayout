package com.princeyadav.grayout.ui.screens

import androidx.compose.runtime.Composable
import com.princeyadav.grayout.logic.TodayState
import com.princeyadav.grayout.viewmodel.HomeScheduleLine

/** Home after setup, with grayscale off, restore off and no apps kept in color. */
@Composable
internal fun TestHome(scheduleLine: HomeScheduleLine?, today: TodayState?, coveredToday: TodayState) = HomeScreen(
    isGrayscaleOn = false,
    enforcementInterval = 0,
    excludedAppCount = 0,
    isUsageAccessGranted = true,
    onToggle = {},
    onEnforcementIntervalChange = {},
    onNavigateToExclusions = {},
    onNavigateToSchedules = {},
    scheduleLine = scheduleLine,
    today = today,
    coveredToday = coveredToday,
    excludedAppIcons = emptyList(),
    excludedOverflowCount = 0,
    isPermissionGranted = true,
    toggleFailedTarget = null,
    onShowSetup = {},
    onRetryToggle = {},
    onFixUsageAccess = {},
    colorEnd = null,
    onTakeColorBreak = {},
    onlyDuringSchedules = false,
    onOnlyDuringSchedulesChange = {},
    showNotificationPrompt = false,
    onAllowNotifications = {},
    onDismissNotificationPrompt = {},
)
