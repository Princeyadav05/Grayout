package com.princeyadav.grayout.data

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build
import android.provider.MediaStore
import com.princeyadav.grayout.model.AppCategory
import com.princeyadav.grayout.model.AppInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

// Each label opens its app's resources, so reading them one by one is the slow part of the list.
private val labelDispatcher = Dispatchers.IO.limitedParallelism(4)

/**
 * Launchable apps other than Grayout, sorted by name and tagged with [AppCategory].
 * Icons are not part of it: rows load them through [AppIconCache] as they appear.
 * [AppInfo.isExcluded] is left false: the exclusion screen applies the current
 * preferences when it publishes the list.
 */
suspend fun loadInstalledApps(context: Context): List<AppInfo> = coroutineScope {
    val pm = context.packageManager
    // Not ACTION_IMAGE_CAPTURE or ACTION_VIEW image/* / video/*: those also match
    // capture helpers, browsers, file managers and messengers. Maps uses only the
    // APP_MAPS launcher category: ride-hailing and delivery apps (Uber, Rapido, Zomato)
    // both handle geo: links and declare appCategory="maps".
    val camera = pm.handlers(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)) +
        pm.handlers(Intent(MediaStore.INTENT_ACTION_VIDEO_CAMERA))
    val gallery = pm.handlers(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_GALLERY))
    val maps = pm.handlers(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MAPS))

    // The apps getLaunchIntentForPackage would accept (it tries INFO, then LAUNCHER),
    // in two queries instead of one call per installed package.
    val launchable = (
        pm.activities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_INFO)) +
            pm.activities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER))
        )
        .map { it.activityInfo.applicationInfo }
        .distinctBy { it.packageName }
        .filter { it.packageName != context.packageName }

    launchable
        .map { info ->
            async(labelDispatcher) {
                AppInfo(
                    packageName = info.packageName,
                    appName = info.loadLabel(pm).toString(),
                    apkPath = info.sourceDir.orEmpty(),
                    isExcluded = false,
                    categories = buildSet {
                        if (info.packageName in camera) add(AppCategory.CAMERA)
                        if (info.packageName in gallery || info.category == ApplicationInfo.CATEGORY_IMAGE) {
                            add(AppCategory.PHOTOS)
                        }
                        if (info.packageName in maps) add(AppCategory.MAPS)
                    },
                )
            }
        }
        .awaitAll()
        .sortedBy { it.appName.lowercase() }
}

private fun PackageManager.handlers(intent: Intent): Set<String> =
    activities(intent).mapTo(HashSet()) { it.activityInfo.packageName }

private fun PackageManager.activities(intent: Intent): List<ResolveInfo> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
    } else {
        @Suppress("DEPRECATION")
        queryIntentActivities(intent, 0)
    }
