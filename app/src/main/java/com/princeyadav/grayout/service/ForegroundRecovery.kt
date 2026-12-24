package com.princeyadav.grayout.service

internal const val RECOVERY_LOOKBACK_MS = 24 * 60 * 60 * 1_000L

internal data class ForegroundSample(val packageName: String, val timeMs: Long)

/** One bounded history fallback after cold start or an access gap. */
internal class ForegroundRecoveryLookup(
    private val query: (begin: Long, end: Long, validateHistory: Boolean) -> ForegroundSample?,
    private val nowMs: () -> Long,
    private val elapsedMs: () -> Long,
) : ForegroundAppProvider {
    private var mayRecover = true
    private var cursor = 0L
    private var previousEnd = 0L
    private var clockOffset = 0L

    override fun resetWindow(recoverHistory: Boolean) {
        cursor = 0L
        if (recoverHistory) mayRecover = true
    }

    override fun currentForegroundPackage(): String? {
        val end = nowMs()
        val offset = end - elapsedMs()
        if (end < previousEnd || kotlin.math.abs(offset - clockOffset) > 100) resetWindow()
        previousEnd = end
        clockOffset = offset

        // queryEvents includes begin. Retain the last resume's millisecond for
        // ties. Advancing to the poll time (even with a fixed overlap) could
        // skip a delayed resume still inside the original ten-second window.
        val recent = query(maxOf(end - LOOKBACK_MS, cursor), end, false)
        val recover = mayRecover && recent == null
        mayRecover = false
        if (recent != null) cursor = recent.timeMs
        return if (recover) {
            query((end - RECOVERY_LOOKBACK_MS).coerceAtLeast(0), end, true)?.packageName
        } else recent?.packageName
    }
}

internal enum class ForegroundHistoryEvent { Resumed, Backgrounded, Reset, Other }

/**
 * Consumes chronological usage history. An old resume is usable only if no later
 * matching activity departure, lock/screen-off, or device restart contradicts it.
 * Unlock alone cannot establish a foreground app. This is deliberately used only
 * for the wider recovery fallback; unknown history never means exclusion exit.
 */
internal class ForegroundHistory {
    var packageName: String? = null
        private set
    private var activityName: String? = null

    fun record(type: ForegroundHistoryEvent, pkg: String?, activity: String?) {
        when (type) {
            ForegroundHistoryEvent.Resumed -> {
                packageName = pkg
                activityName = activity
            }
            ForegroundHistoryEvent.Backgrounded -> {
                if (pkg == packageName &&
                    (activity == null || activityName == null || activity == activityName)
                ) clear()
            }
            ForegroundHistoryEvent.Reset -> clear()
            ForegroundHistoryEvent.Other -> Unit
        }
    }

    private fun clear() {
        packageName = null
        activityName = null
    }
}
