package com.princeyadav.grayout.service

/**
 * Applies a schedule boundary or active-window resynchronization. While an app
 * exclusion is active, change the state to restore on exit and ensure the display
 * is colored. A failed entry write or a manual toggle may have left it gray.
 * A later boundary replaces the request, so an ended schedule cannot be restored.
 *
 * The independent enforcement interval is deliberately untouched. Returns true
 * when the display write succeeded; failed writes are retained for retry. While
 * the screen is off there is no live exclusion to defer to: apply the requested
 * state and clear the suspended session only after a successful write.
 *
 * [endColorBreak] runs after a successful write: the boundary replaces a running break too, so gray
 * cannot come back after the schedule has ended. A failed write keeps the break's restore armed.
 */
fun applyScheduleGrayscale(
    enabled: Boolean,
    exclusionPrefs: ExclusionPrefs,
    grayscale: GrayscaleController,
    endColorBreak: () -> Unit = {},
    isScreenOn: () -> Boolean = { true },
): Boolean = synchronized(GrayscaleStateLock) {
    val applied = if (exclusionPrefs.isExcludedAppActive()) {
        exclusionPrefs.setWasGrayscaleOnBeforeExclusion(enabled)
        if (isScreenOn()) {
            restoreExclusionColor(exclusionPrefs, grayscale)
        } else {
            // With the screen off, this is a suspended session. Apply the new
            // schedule target so the device wakes in the correct state, then let
            // the detector capture that state on the next screen-on entry.
            val success = if (enabled) {
                grayscale.setGrayscale(true)
            } else {
                restoreExclusionColor(exclusionPrefs, grayscale)
            }
            if (success) exclusionPrefs.clearExclusionState()
            success
        }
    } else {
        grayscale.setGrayscale(enabled)
    }
    if (applied) endColorBreak()
    applied
}

/** Keep failed color writes visible to the detector, including across process death. */
internal fun restoreExclusionColor(
    exclusionPrefs: ExclusionPrefs,
    grayscale: GrayscaleController,
): Boolean {
    exclusionPrefs.setColorRestorePending(true)
    val success = grayscale.setGrayscale(false)
    if (success) exclusionPrefs.setColorRestorePending(false)
    return success
}
