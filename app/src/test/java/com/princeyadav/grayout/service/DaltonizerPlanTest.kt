package com.princeyadav.grayout.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-function coverage of the daltonizer decision logic. Mirrors
 * [ApplyExclusionTransitionTest] / the [nextExclusionTransition] tests: no Android
 * deps, no Settings.Secure. The Settings.Secure round-trip is covered separately
 * by GrayscaleManagerInstrumentationTest.
 */
class DaltonizerPlanTest {

    // --- isGrayscaleOn ---

    @Test
    fun `isGrayscaleOn true only for enabled monochromacy`() {
        assertTrue(isGrayscaleOn(DaltonizerState(enabled = 1, mode = 0)))
    }

    @Test
    fun `isGrayscaleOn false when disabled`() {
        assertFalse(isGrayscaleOn(DaltonizerState(enabled = 0, mode = -1)))
    }

    @Test
    fun `isGrayscaleOn false for an enabled colour-correction mode`() {
        // A colour-blind user's deuteranomaly correction: enabled, but NOT grayscale.
        assertFalse(isGrayscaleOn(DaltonizerState(enabled = 1, mode = 12)))
    }

    @Test
    fun `isGrayscaleOn false when mode 0 but disabled`() {
        assertFalse(isGrayscaleOn(DaltonizerState(enabled = 0, mode = 0)))
    }

    // --- daltonizerPlan: enable ---

    @Test
    fun `enable from off captures off baseline and writes grayscale on`() {
        val plan = daltonizerPlan(
            enable = true,
            current = DaltonizerState(0, -1),
            baseline = null,
        )
        assertEquals(
            DaltonizerPlan(
                write = DaltonizerState(1, 0),
                captureBaseline = DaltonizerState(0, -1),
            ),
            plan,
        )
    }

    @Test
    fun `enable while colour correction active captures the correction as baseline`() {
        val plan = daltonizerPlan(
            enable = true,
            current = DaltonizerState(1, 12),
            baseline = null,
        )
        assertEquals(
            DaltonizerPlan(
                write = DaltonizerState(1, 0),
                captureBaseline = DaltonizerState(1, 12),
            ),
            plan,
        )
    }

    @Test
    fun `enable while already grayscale on does not recapture baseline`() {
        val plan = daltonizerPlan(
            enable = true,
            current = DaltonizerState(1, 0),
            baseline = DaltonizerState(1, 12),
        )
        assertEquals(
            DaltonizerPlan(write = DaltonizerState(1, 0), captureBaseline = null),
            plan,
        )
    }

    @Test
    fun `enable from off re-snapshots a stale baseline`() {
        // User previously had a correction captured, then turned it off; enabling now
        // should snapshot their genuine current (off) state, not keep the stale one.
        val plan = daltonizerPlan(
            enable = true,
            current = DaltonizerState(0, -1),
            baseline = DaltonizerState(1, 12),
        )
        assertEquals(
            DaltonizerPlan(
                write = DaltonizerState(1, 0),
                captureBaseline = DaltonizerState(0, -1),
            ),
            plan,
        )
    }

    // --- daltonizerPlan: disable ---

    @Test
    fun `disable without a baseline preserves existing colour correction`() {
        for (mode in listOf(11, 12, 13)) {
            val correction = DaltonizerState(1, mode)
            assertEquals(
                DaltonizerPlan(write = correction, captureBaseline = null),
                daltonizerPlan(enable = false, current = correction, baseline = null),
            )
        }
    }

    @Test
    fun `disable does not replace newer external correction with a stale baseline`() {
        val previousCorrection = DaltonizerState(1, 12)
        val newerCorrection = DaltonizerState(1, 13)
        assertEquals(
            DaltonizerPlan(write = newerCorrection, captureBaseline = null),
            daltonizerPlan(enable = false, current = newerCorrection, baseline = previousCorrection),
        )
    }

    @Test
    fun `disable preserves an externally disabled correction instead of reenabling baseline`() {
        for (mode in listOf(-1, 11, 12, 13)) {
            val disabled = DaltonizerState(0, mode)
            assertEquals(
                DaltonizerPlan(write = disabled, captureBaseline = null),
                daltonizerPlan(enable = false, current = disabled, baseline = DaltonizerState(1, 12)),
            )
        }
    }

    @Test
    fun `disable retries a partial restore whose enabled write succeeded but mode did not`() {
        // Settings.Secure writes enabled before mode. A failed second write can
        // leave (0, 0), which is not enabled grayscale but still needs restoration.
        for (baseline in listOf(null, DaltonizerState(0, -1), DaltonizerState(0, 12))) {
            assertEquals(
                DaltonizerPlan(write = baseline ?: NEUTRAL_OFF_STATE, captureBaseline = null),
                daltonizerPlan(enable = false, current = DaltonizerState(0, 0), baseline = baseline),
            )
        }
    }

    @Test
    fun `disable restores the captured correction baseline`() {
        val plan = daltonizerPlan(
            enable = false,
            current = DaltonizerState(1, 0),
            baseline = DaltonizerState(1, 12),
        )
        assertEquals(
            DaltonizerPlan(write = DaltonizerState(1, 12), captureBaseline = null),
            plan,
        )
    }

    @Test
    fun `disable with no baseline writes neutral off`() {
        val plan = daltonizerPlan(
            enable = false,
            current = DaltonizerState(1, 0),
            baseline = null,
        )
        assertEquals(
            DaltonizerPlan(write = DaltonizerState(0, -1), captureBaseline = null),
            plan,
        )
    }

    @Test
    fun `disable with a plain off baseline writes off`() {
        val plan = daltonizerPlan(
            enable = false,
            current = DaltonizerState(1, 0),
            baseline = DaltonizerState(0, -1),
        )
        assertEquals(
            DaltonizerPlan(write = DaltonizerState(0, -1), captureBaseline = null),
            plan,
        )
    }

    @Test
    fun `disable restores the owned intermediate state of an incomplete activation`() {
        for (mode in listOf(-1, 11, 12, 13)) {
            val baseline = DaltonizerState(0, mode)
            assertEquals(
                DaltonizerPlan(write = baseline, captureBaseline = null),
                daltonizerPlan(false, DaltonizerState(0, 0), baseline, activationPending = true),
            )
        }
    }

    @Test
    fun `enable retry keeps original baseline instead of capturing its own partial state`() {
        assertEquals(
            DaltonizerPlan(write = GRAYSCALE_ON_STATE, captureBaseline = null),
            daltonizerPlan(true, DaltonizerState(0, 0), DaltonizerState(0, 12), activationPending = true),
        )
    }

    @Test
    fun `a correction the user turns on after a failed enable is theirs`() {
        val correction = DaltonizerState(1, 12)
        assertEquals(
            DaltonizerPlan(write = correction, captureBaseline = null),
            daltonizerPlan(false, correction, DaltonizerState(0, 12), activationPending = true),
        )
    }

    @Test
    fun `an unfinished enable left by a flag-first build keeps its baseline`() {
        val baseline = DaltonizerState(0, 12)
        val partial = DaltonizerState(1, 12)
        assertEquals(
            DaltonizerPlan(write = GRAYSCALE_ON_STATE, captureBaseline = null),
            daltonizerPlan(true, partial, baseline, activationPending = true, flagFirstActivation = true),
        )
        assertEquals(
            DaltonizerPlan(write = baseline, captureBaseline = null),
            daltonizerPlan(false, partial, baseline, activationPending = true, flagFirstActivation = true),
        )
    }

    @Test
    fun `incomplete activation does not own a different external mode`() {
        val external = DaltonizerState(1, 13)
        assertEquals(
            DaltonizerPlan(write = external, captureBaseline = null),
            daltonizerPlan(false, external, DaltonizerState(0, 12), activationPending = true),
        )
    }

    @Test
    fun `enable after an external override captures the newer baseline`() {
        val external = DaltonizerState(1, 13)
        assertEquals(
            DaltonizerPlan(write = GRAYSCALE_ON_STATE, captureBaseline = external),
            daltonizerPlan(true, external, DaltonizerState(0, 12), activationPending = true),
        )
    }

    @Test
    fun `pending activation without a baseline cannot claim an external correction`() {
        val external = DaltonizerState(1, 12)
        assertEquals(
            DaltonizerPlan(write = external, captureBaseline = null),
            daltonizerPlan(false, external, null, activationPending = true),
        )
    }

    // --- writeDaltonizerState ---

    /** In-memory daltonizer that records each write and the state after it. */
    private class FakeSettings(var state: DaltonizerState, val drop: (String) -> Boolean = { false }) {
        val writes = mutableListOf<String>()
        val shown = mutableListOf<DaltonizerState>()

        fun read(key: String) = if (key == DALTONIZER_ENABLED) state.enabled else state.mode

        fun write(key: String, value: Int) {
            writes += key
            if (drop(key)) return
            state = if (key == DALTONIZER_ENABLED) state.copy(enabled = value) else state.copy(mode = value)
            shown += state
        }

        fun moveTo(target: DaltonizerState) = writeDaltonizerState(state, target, ::read, ::write)
    }

    @Test
    fun `turning on and off over an active correction writes only the mode`() {
        val correction = DaltonizerState(1, 12)
        val settings = FakeSettings(correction)

        val on = daltonizerPlan(enable = true, current = settings.state, baseline = null)
        assertTrue(settings.moveTo(on.write))
        assertEquals(GRAYSCALE_ON_STATE, settings.state)

        val off = daltonizerPlan(enable = false, current = settings.state, baseline = on.captureBaseline)
        assertTrue(settings.moveTo(off.write))
        assertEquals(correction, settings.state)
        assertEquals(listOf(DALTONIZER_MODE, DALTONIZER_MODE), settings.writes)
    }

    @Test
    fun `a full toggle never shows a stored correction in between`() {
        for (baseline in listOf(NEUTRAL_OFF_STATE, DaltonizerState(0, 12))) {
            val settings = FakeSettings(baseline)
            assertTrue(settings.moveTo(GRAYSCALE_ON_STATE))
            assertTrue(settings.moveTo(baseline))
            assertEquals(
                listOf(DaltonizerState(0, 0), GRAYSCALE_ON_STATE, DaltonizerState(0, 0), baseline),
                settings.shown,
            )
        }
    }

    @Test
    fun `a dropped first write is retried once and never followed by the second`() {
        val enabling = FakeSettings(DaltonizerState(0, 12), drop = { it == DALTONIZER_MODE })
        assertFalse(enabling.moveTo(GRAYSCALE_ON_STATE))
        assertEquals(listOf(DALTONIZER_MODE, DALTONIZER_MODE), enabling.writes)
        assertEquals(DaltonizerState(0, 12), enabling.state)

        val disabling = FakeSettings(GRAYSCALE_ON_STATE, drop = { it == DALTONIZER_ENABLED })
        assertFalse(disabling.moveTo(DaltonizerState(0, 12)))
        assertEquals(listOf(DALTONIZER_ENABLED, DALTONIZER_ENABLED), disabling.writes)
        assertEquals(GRAYSCALE_ON_STATE, disabling.state)
    }

    @Test
    fun `a write lost once succeeds on the retry`() {
        var drops = 1
        val settings = FakeSettings(NEUTRAL_OFF_STATE, drop = { it == DALTONIZER_ENABLED && drops-- > 0 })
        assertTrue(settings.moveTo(GRAYSCALE_ON_STATE))
        assertEquals(listOf(DALTONIZER_MODE, DALTONIZER_ENABLED, DALTONIZER_ENABLED), settings.writes)
    }
}
