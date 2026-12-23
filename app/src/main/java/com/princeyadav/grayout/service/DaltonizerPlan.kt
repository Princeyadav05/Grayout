package com.princeyadav.grayout.service

/**
 * Pure, Android-free model + decision logic for the system daltonizer that
 * Grayout drives. Mirrors the [nextExclusionTransition] pattern: the hard part
 * is a pure function unit-tested on the JVM, and [GrayscaleManager] is the thin
 * Settings.Secure applier on top.
 *
 * The daltonizer is a SHARED system facility: mode 0 is full monochromacy (what
 * Grayout uses for "grayscale on"), while modes 11/12/13 are colour-deficiency
 * corrections that a colour-blind user may rely on. Grayout must therefore never
 * blindly stomp it to a hardcoded off — it restores whatever the user had before
 * Grayout first turned grayscale on.
 */

internal const val DALTONIZER_ENABLED = "accessibility_display_daltonizer_enabled"
internal const val DALTONIZER_MODE = "accessibility_display_daltonizer"

/** A daltonizer state as stored in Settings.Secure: the enabled flag + the mode. */
data class DaltonizerState(val enabled: Int, val mode: Int)

/** Grayout's "grayscale on" state: enabled, full monochromacy. */
val GRAYSCALE_ON_STATE = DaltonizerState(enabled = 1, mode = 0)

/** The neutral "off" used only when no user baseline was ever captured. */
val NEUTRAL_OFF_STATE = DaltonizerState(enabled = 0, mode = -1)

/**
 * What [GrayscaleManager] should do for one [setGrayscale] call.
 *
 * @param write the daltonizer state to write to Settings.Secure
 * @param captureBaseline if non-null, persist this as the new restore baseline
 *        first; null means leave the stored baseline untouched
 */
data class DaltonizerPlan(
    val write: DaltonizerState,
    val captureBaseline: DaltonizerState?,
)

/**
 * Whether [state] is Grayout's grayscale: enabled AND full monochromacy (mode 0).
 * A colour-correction mode (11/12/13) has `enabled == 1` but is NOT grayscale, so
 * checking the flag alone would mis-report a colour-blind user's correction as
 * "grayscale on".
 */
fun isGrayscaleOn(state: DaltonizerState): Boolean =
    state.enabled == 1 && state.mode == 0

/**
 * Decides what to write and whether to snapshot a restore baseline.
 *
 * - enable: write [GRAYSCALE_ON_STATE]. Capture [current] as the baseline UNLESS
 *   grayscale is already on (that would snapshot our own monochrome state and make
 *   "off" restore gray — the self-capture trap). Capturing on every enable-from-off
 *   also re-snapshots if the user changed their correction while Grayout was off.
 *   A retry of an incomplete activation must likewise keep its original baseline.
 * - disable: only restore the captured [baseline] (or [NEUTRAL_OFF_STATE]) while
 *   the current mode is Grayout's monochromacy. Preserve any other mode, including
 *   externally disabled correction, because an old baseline does not give us
 *   ownership of the user's newer accessibility settings. Never capture.
 *   Check the mode rather than [isGrayscaleOn]: a partially completed disable
 *   can already have enabled == 0 while its mode still needs restoring.
 * - [activationPending] records an unfinished enable. Mode is written before enabled,
 *   so its only partial state is the baseline with mode 0. That exact state is ours to
 *   restore. Enabled == 1 with the baseline mode is the user's own correction, turned on
 *   after a failed enable, and is preserved.
 * - [flagFirstActivation] marks a record from 1.5.0 or older, which wrote the flag first.
 *   There, enabled == 1 with the baseline mode is the unfinished enable.
 */
fun daltonizerPlan(
    enable: Boolean,
    current: DaltonizerState,
    baseline: DaltonizerState?,
    activationPending: Boolean = false,
    flagFirstActivation: Boolean = false,
): DaltonizerPlan {
    val incompleteActivation = activationPending && baseline != null &&
        (current == baseline.copy(mode = GRAYSCALE_ON_STATE.mode) ||
            (flagFirstActivation && current == baseline.copy(enabled = GRAYSCALE_ON_STATE.enabled)))
    return if (enable) {
        val capture = if (isGrayscaleOn(current) || incompleteActivation) null else current
        DaltonizerPlan(write = GRAYSCALE_ON_STATE, captureBaseline = capture)
    } else {
        val restore = if (current.mode == GRAYSCALE_ON_STATE.mode || incompleteActivation) {
            baseline ?: NEUTRAL_OFF_STATE
        } else {
            current
        }
        DaltonizerPlan(write = restore, captureBaseline = null)
    }
}

/**
 * Moves the daltonizer from [current] to [target], writing only the settings that differ,
 * then reads both back and retries once. Returns whether [target] holds.
 *
 * The order keeps every in-between state free of a wrong color. The system reacts to each
 * write, and an enabled flag beside someone else's mode (or an unset one, which it reads as
 * a deuteranomaly correction) shows that correction for a frame. So mode goes first when
 * the target is enabled, and the flag goes first when it is disabled.
 *
 * A first write that did not stick stops the attempt. Going on would show that same wrong
 * color, or turn a failed restore into (1, correctionMode), which the next disable would
 * preserve as the user's own correction.
 */
internal fun writeDaltonizerState(
    current: DaltonizerState,
    target: DaltonizerState,
    read: (String) -> Int,
    write: (String, Int) -> Unit,
): Boolean {
    val flag = DALTONIZER_ENABLED to target.enabled
    val mode = DALTONIZER_MODE to target.mode
    val ordered = if (target.enabled == 1) listOf(mode, flag) else listOf(flag, mode)
    var state = current
    repeat(2) {
        val changes = ordered.filter { (key, value) ->
            value != if (key == DALTONIZER_ENABLED) state.enabled else state.mode
        }
        for (change in changes) {
            val (key, value) = change
            write(key, value)
            if (change != changes.last() && read(key) != value) break
        }
        state = DaltonizerState(enabled = read(DALTONIZER_ENABLED), mode = read(DALTONIZER_MODE))
        if (state == target) return true
    }
    return false
}
