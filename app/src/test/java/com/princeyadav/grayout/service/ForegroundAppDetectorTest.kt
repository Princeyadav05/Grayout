package com.princeyadav.grayout.service

import com.princeyadav.grayout.fakes.FakeForegroundAppProvider
import com.princeyadav.grayout.fakes.FakeGrayscaleController
import com.princeyadav.grayout.fakes.FakeSharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Direct [ForegroundAppDetector.tickOnce] coverage — the glue the pure-function
 * tests structurally cannot reach: [ForegroundAppDetector.lastKnownPkg]
 * carry-forward across empty reads, own-package handling, the no-op-when-zero-
 * exclusions guard, and grayscale reads only on entry. No Robolectric; the scope
 * uses virtual time for the permission callback test.
 */
class ForegroundAppDetectorTest {

    private val own = "com.princeyadav.grayout"

    private lateinit var prefs: FakeSharedPreferences
    private lateinit var exclusionPrefs: ExclusionPrefs
    private lateinit var enforcementPrefs: EnforcementPrefs
    private lateinit var grayscale: FakeGrayscaleController
    private lateinit var provider: FakeForegroundAppProvider
    private var now = 0L
    private var endedCount = 0
    private var grayscaleReadCount = 0

    private fun detector(
        isScreenOn: () -> Boolean = { true },
        hasUsageAccess: () -> Boolean = { true },
        isKeyguardLocked: () -> Boolean = { false },
    ): ForegroundAppDetector =
        ForegroundAppDetector(
            provider = provider,
            exclusionPrefs = exclusionPrefs,
            enforcementPrefs = enforcementPrefs,
            grayscale = object : GrayscaleController by grayscale {
                override fun isGrayscaleEnabled(): Boolean {
                    grayscaleReadCount++
                    return grayscale.isGrayscaleEnabled()
                }
            },
            ownPackage = own,
            onExclusionEnded = { endedCount++ },
            scope = CoroutineScope(Dispatchers.Unconfined),
            isScreenOn = isScreenOn,
            hasUsageAccess = hasUsageAccess,
            isKeyguardLocked = isKeyguardLocked,
            elapsedMs = { now },
        )

    @Before
    fun setUp() {
        prefs = FakeSharedPreferences()
        exclusionPrefs = ExclusionPrefs(prefs)
        enforcementPrefs = EnforcementPrefs(prefs)
        grayscale = FakeGrayscaleController()
        provider = FakeForegroundAppProvider()
        endedCount = 0
        grayscaleReadCount = 0
    }

    @Test
    fun `fast polling is bounded even on Home and steady apps never wait over a second`() {
        assertEquals(250L, foregroundPollDelayMs(1_999, onLauncher = false, inColor = false))
        assertEquals(1_000L, foregroundPollDelayMs(2_000, onLauncher = false, inColor = false))
        assertEquals(250L, foregroundPollDelayMs(2_000, onLauncher = false, inColor = true))
        assertEquals(250L, foregroundPollDelayMs(7_999, onLauncher = true, inColor = false))
        assertEquals(600L, foregroundPollDelayMs(8_000, onLauncher = true, inColor = false))
        assertEquals(100L, foregroundPollDelayMs(5_000, onLauncher = false, inColor = true, sinceSignalMs = 999))
        assertEquals(250L, foregroundPollDelayMs(5_000, onLauncher = false, inColor = true, sinceSignalMs = 1_000))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a switch signal samples at once and looks closely for one second only`() = runTest {
        exclusionPrefs.addExcludedPackage("color")
        grayscale.grayscaleEnabled = true
        var queries = 0
        val countingProvider = object : ForegroundAppProvider {
            override fun currentForegroundPackage(): String? {
                queries++
                return provider.foregroundPackage
            }
        }
        val detector = ForegroundAppDetector(
            countingProvider, exclusionPrefs, enforcementPrefs, grayscale, own, {}, backgroundScope,
            elapsedMs = { testScheduler.currentTime },
        )
        provider.foregroundPackage = "color"
        detector.start()
        testScheduler.advanceTimeBy(10_050)
        assertFalse(grayscale.grayscaleEnabled)

        // Home pressed: the launcher shows up 80 ms later and gray must follow within 100 ms.
        val before = queries
        detector.expectSwitch()
        testScheduler.runCurrent()
        assertEquals(before + 1, queries)
        testScheduler.advanceTimeBy(80)
        provider.foregroundPackage = "other"
        testScheduler.advanceTimeBy(21)
        assertTrue(grayscale.grayscaleEnabled)

        // Steady again: one query per second, however many signals came before.
        testScheduler.advanceTimeBy(10_000)
        val steady = queries
        testScheduler.advanceTimeBy(5_000)
        assertEquals(steady + 5, queries)

        // A signal while stopped must not start sampling.
        detector.stop()
        detector.expectSwitch()
        testScheduler.advanceTimeBy(5_000)
        assertEquals(steady + 5, queries)
    }

    @Test
    fun `replayed events do not extend the burst and Home is resolved once per wake`() {
        exclusionPrefs.addExcludedPackage("color")
        var resolutions = 0
        val detector = ForegroundAppDetector(
            provider, exclusionPrefs, enforcementPrefs, grayscale, own, {}, CoroutineScope(Dispatchers.Unconfined),
            resolveLauncher = { resolutions++; "home" }, elapsedMs = { now },
        )
        provider.foregroundPackage = "home"
        assertEquals(250L, detector.tickOnce())
        now = 5_000
        assertEquals(250L, detector.tickOnce())
        now = 8_000
        assertEquals(600L, detector.tickOnce())
        provider.foregroundPackage = "other"
        assertEquals(250L, detector.tickOnce())
        now = 10_000
        provider.foregroundPackage = null
        assertEquals(1_000L, detector.tickOnce())
        assertEquals(1, resolutions)
        detector.stop(rememberPackage = true)
        assertEquals(250L, detector.tickOnce())
        assertEquals(2, resolutions)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `denial retries a failed restore then suspends queries until grant`() = runTest {
        exclusionPrefs.addExcludedPackage("color")
        grayscale.grayscaleEnabled = true
        var granted = true
        var queries = 0
        var checks = 0
        val countingProvider = object : ForegroundAppProvider {
            override fun currentForegroundPackage(): String {
                queries++
                return "color"
            }
        }
        val detector = ForegroundAppDetector(
            countingProvider, exclusionPrefs, enforcementPrefs, grayscale, own, {}, backgroundScope,
            hasUsageAccess = { checks++; granted }, elapsedMs = { testScheduler.currentTime },
        )
        detector.start()
        testScheduler.runCurrent()
        assertFalse(grayscale.grayscaleEnabled)

        granted = false
        grayscale.canWrite = false
        detector.refresh()
        testScheduler.runCurrent()
        assertTrue(exclusionPrefs.isExcludedAppActive())
        assertTrue(exclusionPrefs.wasGrayscaleOnBeforeExclusion())
        assertEquals(2, grayscale.setGrayscaleCallCount)

        grayscale.canWrite = true
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        assertTrue(grayscale.grayscaleEnabled)
        assertFalse(exclusionPrefs.isExcludedAppActive())
        testScheduler.advanceTimeBy(4_999)
        assertEquals(3, checks)
        assertEquals(1, queries)

        granted = true
        detector.refresh()
        testScheduler.runCurrent()
        assertFalse(grayscale.grayscaleEnabled)
        assertEquals(2, queries)
        detector.stop()
        detector.refresh()
        testScheduler.runCurrent()
        assertEquals(2, queries)
    }

    @Test
    fun `lastKnownPkg carry-forward across empty read does not flap`() {
        exclusionPrefs.addExcludedPackage("com.excluded")
        grayscale.grayscaleEnabled = false
        val detector = detector()

        // Enter the excluded app.
        provider.foregroundPackage = "com.excluded"
        detector.tickOnce()
        assertTrue(exclusionPrefs.isExcludedAppActive())
        assertFalse(grayscale.isGrayscaleEnabled())

        // Empty read: must retain lastKnownPkg and NOT Exit.
        provider.foregroundPackage = null
        detector.tickOnce()
        assertTrue(exclusionPrefs.isExcludedAppActive())
        assertEquals(0, endedCount)

        // Genuine move to a non-excluded app: Exit now fires.
        provider.foregroundPackage = "com.other"
        detector.tickOnce()
        assertFalse(exclusionPrefs.isExcludedAppActive())
    }

    @Test
    fun `stop forgets the last package so an empty read after wake does not re-enter`() {
        exclusionPrefs.addExcludedPackage("com.excluded")
        grayscale.grayscaleEnabled = true
        val detector = detector()

        provider.foregroundPackage = "com.excluded"
        detector.tickOnce()
        assertTrue(exclusionPrefs.isExcludedAppActive())

        // SCREEN_OFF: pre-gray resets the session, then the detector stops.
        assertTrue(preGrayOnScreenOff(exclusionPrefs, grayscale))
        detector.stop()

        // SCREEN_ON on the keyguard after the lookback window: nothing to read.
        provider.foregroundPackage = null
        detector.tickOnce()

        assertFalse(exclusionPrefs.isExcludedAppActive())
        assertTrue(grayscale.isGrayscaleEnabled())
    }

    @Test
    fun `quick wake on keyguard cannot replay the excluded app still in the recent window`() {
        exclusionPrefs.addExcludedPackage("com.excluded")
        grayscale.grayscaleEnabled = true
        var locked = false
        val detector = detector(isKeyguardLocked = { locked })
        provider.foregroundPackage = "com.excluded"
        detector.tickOnce()
        assertTrue(preGrayOnScreenOff(exclusionPrefs, grayscale))
        detector.stop(rememberPackage = true)
        locked = true

        // SCREEN_ON within ten seconds. No unlock and no newer foreground event.
        detector.tickOnce()
        assertTrue(grayscale.grayscaleEnabled)
        assertFalse(exclusionPrefs.isExcludedAppActive())

        locked = false
        provider.foregroundPackage = null
        detector.tickOnce()
        assertTrue(exclusionPrefs.isExcludedAppActive())
        assertFalse(grayscale.grayscaleEnabled)
    }

    @Test
    fun `an excluded app opened over the lock screen gets color and closing it brings gray back`() {
        exclusionPrefs.addExcludedPackage("com.camera")
        grayscale.grayscaleEnabled = true
        val detector = detector(isKeyguardLocked = { true })
        provider.foregroundPackage = "com.camera" // from before the lock, must be ignored
        detector.tickOnce()
        assertTrue(grayscale.grayscaleEnabled)

        provider.overLockScreen = "com.camera"
        detector.tickOnce()
        assertFalse(grayscale.grayscaleEnabled)
        assertTrue(exclusionPrefs.isExcludedAppActive())

        provider.overLockScreen = null
        repeat(2) { detector.tickOnce() }
        assertTrue(grayscale.grayscaleEnabled)
        assertFalse(exclusionPrefs.isExcludedAppActive())
    }

    @Test
    fun `closing an app over the lock screen after an ended countdown still restores gray`() {
        exclusionPrefs.addExcludedPackage("com.camera")
        enforcementPrefs.setInterval(5)
        grayscale.grayscaleEnabled = false
        val detector = detector(isKeyguardLocked = { true })
        provider.overLockScreen = "com.camera"
        detector.tickOnce()
        assertTrue(exclusionPrefs.isExcludedAppActive())

        provider.overLockScreen = null
        repeat(2) { detector.tickOnce() }
        assertFalse(exclusionPrefs.isExcludedAppActive())
        assertEquals(1, endedCount)
    }

    @Test
    fun `the lock screen ends a session that started in color, also after a screen-off`() {
        exclusionPrefs.addExcludedPackage("com.excluded")
        enforcementPrefs.setInterval(5)
        exclusionPrefs.setExcludedAppActive(true)
        val detector = detector(isKeyguardLocked = { true })

        detector.tickOnce()

        assertFalse(exclusionPrefs.isExcludedAppActive())
        assertEquals(1, endedCount)
    }

    @Test
    fun `an app over the lock screen keeps color while it switches its own screens`() {
        exclusionPrefs.addExcludedPackage("com.camera")
        grayscale.grayscaleEnabled = true
        val detector = detector(isKeyguardLocked = { true })
        for (seen in listOf("com.camera", null, "com.camera", null, "com.camera")) {
            provider.overLockScreen = seen
            detector.tickOnce()
            assertFalse(grayscale.grayscaleEnabled)
        }
    }

    @Test
    fun `after unlock only an app that still covers the lock screen counts as in front`() {
        exclusionPrefs.addExcludedPackage("com.camera")
        grayscale.grayscaleEnabled = true
        for (closedFirst in listOf(true, false)) {
            var locked = true
            val detector = detector(isKeyguardLocked = { locked })
            provider.foregroundPackage = null
            provider.overLockScreen = "com.camera"
            detector.tickOnce()
            if (closedFirst) {
                provider.overLockScreen = null
                repeat(2) { detector.tickOnce() }
            }
            locked = false
            detector.tickOnce()
            assertEquals(!closedFirst, exclusionPrefs.isExcludedAppActive())
        }
    }

    @Test
    fun `a read dropped by a refresh keeps the history lookup for the next one`() {
        exclusionPrefs.addExcludedPackage("com.excluded")
        grayscale.grayscaleEnabled = true
        lateinit var detector: ForegroundAppDetector
        var refreshDuringRead = true
        // Only a history lookup finds this app: it was opened long before the detector started.
        var mayRecover = true
        val history = object : ForegroundAppProvider {
            override fun currentForegroundPackage(): String? {
                val found = "com.excluded".takeIf { mayRecover }
                mayRecover = false
                if (refreshDuringRead) {
                    refreshDuringRead = false
                    detector.stop(rememberPackage = true)
                }
                return found
            }
            override fun resetWindow(recoverHistory: Boolean) {
                if (recoverHistory) mayRecover = true
            }
        }
        detector = ForegroundAppDetector(
            provider = history,
            exclusionPrefs = exclusionPrefs,
            enforcementPrefs = enforcementPrefs,
            grayscale = grayscale,
            ownPackage = own,
            onExclusionEnded = { endedCount++ },
            scope = CoroutineScope(Dispatchers.Unconfined),
        )

        detector.tickOnce()
        detector.tickOnce()

        assertTrue(exclusionPrefs.isExcludedAppActive())
        assertFalse(grayscale.grayscaleEnabled)
    }

    @Test
    fun `wake without a lock resumes the previous app unless a newer one takes precedence`() {
        exclusionPrefs.addExcludedPackage("com.excluded")
        grayscale.grayscaleEnabled = true
        val detector = detector()
        provider.foregroundPackage = "com.excluded"
        detector.tickOnce()

        assertTrue(preGrayOnScreenOff(exclusionPrefs, grayscale))
        detector.stop(rememberPackage = true)
        provider.foregroundPackage = null
        detector.tickOnce()
        assertFalse(grayscale.grayscaleEnabled)

        assertTrue(preGrayOnScreenOff(exclusionPrefs, grayscale))
        detector.stop(rememberPackage = true)
        provider.foregroundPackage = "com.other"
        detector.tickOnce()
        assertTrue(grayscale.grayscaleEnabled)
        assertFalse(exclusionPrefs.isExcludedAppActive())
    }

    @Test
    fun `a read in flight across a screen-off and back on cannot revive the forgotten package`() {
        exclusionPrefs.addExcludedPackage("com.excluded")
        grayscale.grayscaleEnabled = true
        var screenOn = true
        lateinit var detector: ForegroundAppDetector
        var raceLock = false
        val racingProvider = object : ForegroundAppProvider {
            override fun currentForegroundPackage(): String? {
                if (raceLock) {
                    // A quick lock and wake both land while this query is still running.
                    screenOn = false
                    detector.stop()
                    screenOn = true
                    raceLock = false
                    return "com.excluded"
                }
                return provider.currentForegroundPackage()
            }
        }
        detector = ForegroundAppDetector(
            provider = racingProvider,
            exclusionPrefs = exclusionPrefs,
            enforcementPrefs = enforcementPrefs,
            grayscale = grayscale,
            ownPackage = own,
            onExclusionEnded = { endedCount++ },
            scope = CoroutineScope(Dispatchers.Unconfined),
            isScreenOn = { screenOn },
        )

        raceLock = true
        detector.tickOnce()
        provider.foregroundPackage = null
        detector.tickOnce()

        assertFalse(exclusionPrefs.isExcludedAppActive())
        assertTrue(grayscale.isGrayscaleEnabled())
    }

    @Test
    fun `a read in flight across screen-off cannot revive the forgotten package`() {
        exclusionPrefs.addExcludedPackage("com.excluded")
        grayscale.grayscaleEnabled = true
        var screenOn = true
        lateinit var detector: ForegroundAppDetector
        var raceScreenOff = false
        val racingProvider = object : ForegroundAppProvider {
            override fun currentForegroundPackage(): String? {
                if (raceScreenOff) {
                    // SCREEN_OFF lands while this query is still running.
                    screenOn = false
                    detector.stop()
                    raceScreenOff = false
                    return "com.excluded"
                }
                return provider.currentForegroundPackage()
            }
        }
        detector = ForegroundAppDetector(
            provider = racingProvider,
            exclusionPrefs = exclusionPrefs,
            enforcementPrefs = enforcementPrefs,
            grayscale = grayscale,
            ownPackage = own,
            onExclusionEnded = { endedCount++ },
            scope = CoroutineScope(Dispatchers.Unconfined),
            isScreenOn = { screenOn },
        )

        raceScreenOff = true
        detector.tickOnce()

        // Wake on the keyguard: nothing to read.
        screenOn = true
        provider.foregroundPackage = null
        detector.tickOnce()

        assertFalse(exclusionPrefs.isExcludedAppActive())
        assertTrue(grayscale.isGrayscaleEnabled())
    }

    @Test
    fun `revoked usage access ends the active session instead of carrying it forward`() {
        exclusionPrefs.addExcludedPackage("com.excluded")
        grayscale.grayscaleEnabled = true
        var hasAccess = true
        val detector = detector(hasUsageAccess = { hasAccess })

        provider.foregroundPackage = "com.excluded"
        detector.tickOnce()
        assertTrue(exclusionPrefs.isExcludedAppActive())
        assertFalse(grayscale.isGrayscaleEnabled())

        // Access revoked: every read is now empty, so the excluded app can't be seen.
        hasAccess = false
        now += 5_000 // Safety check if the AppOps callback is lost.
        provider.foregroundPackage = null
        detector.tickOnce()

        assertFalse(exclusionPrefs.isExcludedAppActive())
        assertTrue(grayscale.isGrayscaleEnabled())
    }

    @Test
    fun `own package read does not clear active and does not Exit`() {
        exclusionPrefs.addExcludedPackage("com.excluded")
        // Simulate already inside an excluded app.
        exclusionPrefs.setExcludedAppActive(true)
        exclusionPrefs.setWasGrayscaleOnBeforeExclusion(false)
        grayscale.grayscaleEnabled = false
        val detector = detector()

        provider.foregroundPackage = own
        detector.tickOnce()

        assertTrue(exclusionPrefs.isExcludedAppActive())
        assertFalse(grayscale.isGrayscaleEnabled())
        assertEquals(0, endedCount)
        assertEquals(0, grayscaleReadCount)
    }

    @Test
    fun `tickOnce no-ops when no excluded apps configured`() {
        // Empty exclusion set.
        grayscale.grayscaleEnabled = true
        val detector = detector()

        provider.foregroundPackage = "com.anything"
        detector.tickOnce()

        assertFalse(exclusionPrefs.isExcludedAppActive())
        assertEquals(0, grayscale.setGrayscaleCallCount)
        assertEquals(0, endedCount)
        assertEquals(0, grayscaleReadCount)
        assertTrue(grayscale.isGrayscaleEnabled()) // untouched
    }

    @Test
    fun `tickOnce does not apply a transition when the screen is off`() {
        exclusionPrefs.addExcludedPackage("com.excluded")
        grayscale.grayscaleEnabled = true
        // Screen has gone off; an in-flight tick must not mutate the FSM, or it could
        // re-Enter and undo a SCREEN_OFF pre-gray (the detector/receiver race).
        val detector = detector(isScreenOn = { false })

        provider.foregroundPackage = "com.excluded" // would otherwise Enter
        detector.tickOnce()

        assertFalse(exclusionPrefs.isExcludedAppActive())
        assertEquals(0, grayscale.setGrayscaleCallCount)
        assertTrue(grayscale.isGrayscaleEnabled()) // untouched
    }

    @Test
    fun `Enter reads grayscale state exactly once and threads it`() {
        exclusionPrefs.addExcludedPackage("com.excluded")
        grayscale.grayscaleEnabled = true
        val detector = detector()

        provider.foregroundPackage = "com.excluded"
        detector.tickOnce()

        assertTrue(exclusionPrefs.wasGrayscaleOnBeforeExclusion())
        assertTrue(exclusionPrefs.isExcludedAppActive())
        assertFalse(grayscale.isGrayscaleEnabled())
        assertEquals(1, grayscaleReadCount)
    }

    @Test
    fun `stable foreground polls and exit do not read grayscale again`() {
        exclusionPrefs.addExcludedPackage("com.excluded")
        grayscale.grayscaleEnabled = true
        val detector = detector()

        provider.foregroundPackage = "com.other"
        repeat(3) { detector.tickOnce() }
        assertEquals(0, grayscaleReadCount)

        provider.foregroundPackage = "com.excluded"
        detector.tickOnce()
        assertEquals(1, grayscaleReadCount)
        assertFalse(grayscale.grayscaleEnabled)

        repeat(3) { detector.tickOnce() }
        provider.foregroundPackage = null
        repeat(3) { detector.tickOnce() }
        assertEquals(1, grayscaleReadCount)
        assertTrue(exclusionPrefs.isExcludedAppActive())

        provider.foregroundPackage = "com.other"
        detector.tickOnce()
        assertEquals(1, grayscaleReadCount)
        assertFalse(exclusionPrefs.isExcludedAppActive())
        assertTrue(grayscale.grayscaleEnabled)

        // Every new entry captures the latest state, even when it changed outside
        // the detector while the user was in a non-excluded app.
        grayscale.grayscaleEnabled = false
        provider.foregroundPackage = "com.excluded"
        detector.tickOnce()
        assertEquals(2, grayscaleReadCount)
        assertFalse(exclusionPrefs.wasGrayscaleOnBeforeExclusion())
    }

    @Test
    fun `failed exit restoration is retried on the next poll`() {
        exclusionPrefs.addExcludedPackage("com.excluded")
        grayscale.grayscaleEnabled = true
        val detector = detector()

        provider.foregroundPackage = "com.excluded"
        detector.tickOnce()

        grayscale.canWrite = false
        provider.foregroundPackage = "com.other"
        detector.tickOnce()
        assertTrue(exclusionPrefs.isExcludedAppActive())
        assertTrue(exclusionPrefs.wasGrayscaleOnBeforeExclusion())
        assertFalse(grayscale.grayscaleEnabled)

        grayscale.canWrite = true
        detector.tickOnce()
        assertFalse(exclusionPrefs.isExcludedAppActive())
        assertFalse(exclusionPrefs.wasGrayscaleOnBeforeExclusion())
        assertTrue(grayscale.grayscaleEnabled)
        assertEquals(3, grayscale.setGrayscaleCallCount)
        assertEquals(1, grayscaleReadCount)
        assertEquals(0, endedCount)
    }
}
