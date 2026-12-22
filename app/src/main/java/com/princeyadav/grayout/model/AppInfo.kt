package com.princeyadav.grayout.model

import androidx.compose.runtime.Immutable

@Immutable
data class AppInfo(
    val packageName: String,
    val appName: String,
    /** Android installs every update into a new directory, so a changed path means a possibly new icon. */
    val apkPath: String,
    val isExcluded: Boolean,
    val categories: Set<AppCategory> = emptySet(),
)
