package com.princeyadav.grayout.data

import android.content.Context
import android.content.pm.PackageManager
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import com.princeyadav.grayout.model.AppInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Icons for the app rows, drawn on demand at the row's pixel size. Lives as long as the
 * process, so it is bounded by bytes: the foreground service keeps the process for hours.
 */
class AppIconCache(context: Context) {
    private data class Key(val packageName: String, val apkPath: String, val sizePx: Int)

    private val pm: PackageManager = context.packageManager
    private val dispatcher = Dispatchers.IO.limitedParallelism(4)

    private val icons = object : LruCache<Key, ImageBitmap>(MAX_BYTES) {
        override fun sizeOf(key: Key, value: ImageBitmap): Int = value.asAndroidBitmap().allocationByteCount
    }

    fun cached(app: AppInfo, sizePx: Int): ImageBitmap? = icons[app.iconKey(sizePx)]

    /** Null when the app was uninstalled after the list loaded. */
    suspend fun load(app: AppInfo, sizePx: Int): ImageBitmap? = withContext(dispatcher) {
        try {
            pm.getApplicationIcon(app.packageName)
                .toBitmap(width = sizePx, height = sizePx)
                .asImageBitmap()
                .also {
                    // Upload to the GPU ahead of the first draw, so scrolling does not wait for it.
                    it.prepareToDraw()
                    icons.put(app.iconKey(sizePx), it)
                }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
    }

    private fun AppInfo.iconKey(sizePx: Int) = Key(packageName, apkPath, sizePx)

    private companion object {
        /** About 70 icons at 3x density (120 x 120 px, 4 bytes per pixel). */
        const val MAX_BYTES = 4 * 1024 * 1024
    }
}
