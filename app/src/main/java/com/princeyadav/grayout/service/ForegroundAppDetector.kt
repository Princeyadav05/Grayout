package com.princeyadav.grayout.service

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

const val POLL_INTERVAL_MS = 1_000L
private const val ACCESS_CHECK_MS = 5_000L
private const val COVERING_RECHECK_MS = 300L

/**
 * Short bursts cover unlock, app switching and choosing an app from Home.
 * Don't poll at 4 Hz indefinitely on an idle launcher. At 600 ms a minute
 * costs at most 100 usage queries + 12 access checks after the burst, vs
 * 60 queries + 60 access checks with an empty window in the old loop.
 *
 * [sinceSignalMs] is the time since the user pressed Home or opened recents. The next app
 * is then only moments away, so look closely for a second.
 */
internal fun foregroundPollDelayMs(
    sinceChangeMs: Long,
    onLauncher: Boolean,
    inColor: Boolean,
    sinceSignalMs: Long = Long.MAX_VALUE,
): Long = when {
    sinceSignalMs < 1_000 -> 100
    sinceChangeMs < 2_000 || (onLauncher && sinceChangeMs < 8_000) -> 250
    // Leaving a kept app must bring gray back soon, and newer Android versions deliver the
    // Home signal late. The screen is on here, so 240 short queries a minute are cheap.
    inColor -> 250
    onLauncher -> 600
    else -> POLL_INTERVAL_MS
}

/** How far back [UsageStatsForegroundProvider] looks for foreground events. */
const val LOOKBACK_MS = 10_000L

/** Outcome of one foreground-app poll for the exclusion state machine. */
sealed interface ExclusionTransition {
    /** Outside -> inside an excluded app. Save prior grayscale state, turn grayscale OFF. */
    data class Enter(val wasGrayscaleOn: Boolean) : ExclusionTransition

    /** Inside -> outside. [wasGrayscaleOn] is the latest state to restore, including schedule changes. */
    data class Exit(val wasGrayscaleOn: Boolean) : ExclusionTransition

    /** No edge this tick (inside->inside, outside->outside, own package, or undetermined). */
    data object None : ExclusionTransition
}

/**
 * Pure exclusion-state-machine step. No Android deps, no side effects.
 *
 * Evaluates the exclusion edge for one foreground-app poll. The caller performs
 * side effects via [applyExclusionTransition].
 *
 * @param foregroundPackage current foreground app, or `null` if undetermined -> [ExclusionTransition.None]
 * @param ownPackage this app's package; never ENTER/EXIT on our own UI (literal parity with the old `if (pkg == ownPkg) return`)
 * @param isExcluded whether [foregroundPackage] is in the user's exclusion set
 * @param excludedAppActive persisted FSM state ([ExclusionPrefs.isExcludedAppActive])
 * @param grayscaleEnabled current grayscale state, needed only when entering an exclusion
 * @param wasGrayscaleOnBeforeExclusion latest restoration state, echoed back on Exit
 */
fun nextExclusionTransition(
    foregroundPackage: String?,
    ownPackage: String,
    isExcluded: Boolean,
    excludedAppActive: Boolean,
    grayscaleEnabled: Boolean,
    wasGrayscaleOnBeforeExclusion: Boolean,
): ExclusionTransition {
    if (foregroundPackage == null) return ExclusionTransition.None
    if (foregroundPackage == ownPackage) return ExclusionTransition.None
    return when {
        isExcluded && !excludedAppActive -> ExclusionTransition.Enter(grayscaleEnabled)
        !isExcluded && excludedAppActive -> ExclusionTransition.Exit(wasGrayscaleOnBeforeExclusion)
        else -> ExclusionTransition.None
    }
}

/**
 * Applies one [ExclusionTransition]'s side effects in a fixed, well-tested
 * write order. Pure-ish: only touches the injected prefs +
 * grayscale controller + [onExclusionEnded] lambda, so it is unit-testable with
 * fakes (mirrors [applyEnforcementTick]).
 *
 * - Enter: save restoration state -> mark active -> turn grayscale off, retaining failed writes.
 * - Exit : if (wasOn) restore grayscale first; retain flags on failure for the next poll.
 *          Clear flags after success, then signal enforcement if there was no saved wasOn.
 * - None : no transition; tickOnce retries a pending color write separately.
 */
fun applyExclusionTransition(
    transition: ExclusionTransition,
    exclusionPrefs: ExclusionPrefs,
    grayscale: GrayscaleController,
    enforcementInterval: Int,
    onExclusionEnded: () -> Unit,
): Unit = synchronized(GrayscaleStateLock) {
    when (transition) {
        is ExclusionTransition.Enter -> {
            // Order matters: setExcludedAppActive(true) MUST precede setGrayscale(false).
            // setGrayscale(false) fires GrayoutService's ContentObserver on its own
            // thread, which reads isExcludedAppActive() to skip enforcement; the flag
            // must already be visible. SharedPreferences.apply() updates the in-memory
            // map synchronously, so the observer's callback sees it.
            exclusionPrefs.setWasGrayscaleOnBeforeExclusion(transition.wasGrayscaleOn)
            exclusionPrefs.setExcludedAppActive(true)
            restoreExclusionColor(exclusionPrefs, grayscale)
        }

        is ExclusionTransition.Exit -> {
            // Preserve the saved state until restoration succeeds. Otherwise a
            // rejected write loses the only evidence that grayscale needs restoring,
            // and every later non-excluded poll becomes None instead of retrying Exit.
            if (transition.wasGrayscaleOn &&
                !grayscale.setGrayscale(true)
            ) return@synchronized
            if (!transition.wasGrayscaleOn && exclusionPrefs.isColorRestorePending() &&
                !restoreExclusionColor(exclusionPrefs, grayscale)
            ) return@synchronized
            exclusionPrefs.clearExclusionState()
            if (!transition.wasGrayscaleOn && enforcementInterval > 0) {
                onExclusionEnded()
            }
        }

        ExclusionTransition.None -> Unit
    }
}

/**
 * Whether [GrayoutService] should stay alive. Exclusion must work even when
 * enforcement is off (interval 0), so the service stays up while any app is
 * excluded. A color break keeps it up until gray is back.
 */
fun shouldServiceRun(interval: Int, excludedCount: Int, onBreak: Boolean = false): Boolean =
    interval > 0 || excludedCount > 0 || onBreak

/** [shouldServiceRun] from the saved state, for the places that start the service. */
internal fun Context.shouldServiceRun(): Boolean {
    val prefs = getSharedPreferences(EnforcementPrefs.PREFS_NAME, Context.MODE_PRIVATE)
    return shouldServiceRun(
        EnforcementPrefs(prefs).getInterval(), ExclusionPrefs(prefs).getExcludedCount(), isOnColorBreak(),
    )
}

/**
 * Polls the foreground app and drives the exclusion state machine. Hosted by
 * [GrayoutService]; it is the foreground-app event source for exclusions. The
 * grayscale/enforcement contracts ([shouldReEnableOnExclusionEnd],
 * [applyEnforcementTick], the countdown/alarm machinery) are untouched.
 *
 * Check the keyguard on start and wake before reading usage history. A recent
 * resume can predate screen-off, and the lock screen need not emit a resume.
 */
class ForegroundAppDetector(
    private val provider: ForegroundAppProvider,
    private val exclusionPrefs: ExclusionPrefs,
    private val enforcementPrefs: EnforcementPrefs,
    private val grayscale: GrayscaleController,
    private val ownPackage: String,
    private val onExclusionEnded: () -> Unit,
    private val scope: CoroutineScope,
    private val isScreenOn: () -> Boolean = { true },
    private val hasUsageAccess: () -> Boolean = { true },
    private val isKeyguardLocked: () -> Boolean = { false },
    private val resolveLauncher: () -> String? = { null },
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val wallMs: () -> Long = System::currentTimeMillis,
) {
    private var loopJob: Job? = null
    private val switchSignal = Channel<Unit>(Channel.CONFLATED)

    // Worker-only state, serialized by tickOnce.
    private var launcher: String? = null
    private var changedAt = 0L
    private var signalAt: Long? = null
    private var accessGeneration = -1
    private var checkAccessAt = 0L

    // Guarded by GrayscaleStateLock. A screen-off candidate is only usable
    // after the keyguard has gone away, and a newer foreground always wins.
    private var lastKnownPkg: String? = null
    private var waitingForUnlock = true

    /**
     * Where to start looking for an app over the lock screen, guarded by [GrayscaleStateLock]: just
     * before the last wake. A service restarted while locked never saw the wake, so it looks further
     * back. Either way the history check drops anything from before the lock.
     */
    private var lockedSearchFrom = wallMs() - RECOVERY_LOOKBACK_MS
    private var screenWasOff = false

    /** The app seen over the lock screen, and whether the last read missed it. Guarded by [GrayscaleStateLock]. */
    private var coveringApp: String? = null
    private var coveringMissed = false

    /** Bumped by [stop] under [GrayscaleStateLock]; a read from an older generation is discarded. */
    private var generation = 0

    /** Starts the poll loop. Idempotent. */
    fun start() {
        if (loopJob?.isActive == true) return
        val loopGeneration = synchronized(GrayscaleStateLock) {
            if (screenWasOff) lockedSearchFrom = wallMs() - LOOKBACK_MS
            screenWasOff = false
            generation
        }
        loopJob = scope.launch {
            var signalled = false
            while (isActive) {
                val waitMs = tickOnce(loopGeneration, signalled)
                signalled = withTimeoutOrNull(waitMs) { switchSignal.receive() } != null
            }
        }
    }

    /** The user pressed Home or opened recents: sample now instead of after the current delay. */
    fun expectSwitch() {
        switchSignal.trySend(Unit)
    }

    /** Interrupt a pending delay without arming a stopped detector. Called on main. */
    fun refresh() {
        if (loopJob?.isActive != true) return
        stop(rememberPackage = true)
        start()
    }

    fun stop(rememberPackage: Boolean = false) {
        loopJob?.cancel()
        loopJob = null
        // A read still in flight can't publish after this, even if the screen is on again.
        synchronized(GrayscaleStateLock) {
            generation++
            waitingForUnlock = true
            if (!isScreenOn()) {
                screenWasOff = true
                coveringApp = null
                coveringMissed = false
            }
            if (!rememberPackage) lastKnownPkg = null
        }
    }

    /**
     * Resolve one sample and return the delay to the next. Serialize workers
     * across stop/start without holding GrayscaleStateLock during Binder reads.
     */
    @Synchronized
    internal fun tickOnce(expectedGeneration: Int? = null, switchExpected: Boolean = false): Long {
        val readGeneration: Int
        val checkKeyguard: Boolean
        val lockedSince: Long
        synchronized(GrayscaleStateLock) {
            if (expectedGeneration != null && expectedGeneration != generation) return POLL_INTERVAL_MS
            if (!isScreenOn() || exclusionPrefs.getExcludedCount() == 0) return POLL_INTERVAL_MS
            readGeneration = generation
            checkKeyguard = waitingForUnlock
            lockedSince = lockedSearchFrom
        }

        val now = elapsedMs()
        if (switchExpected) {
            signalAt = now
            changedAt = now
        }
        // AppOps changes restart the loop. Also recheck periodically if a
        // device drops the callback. Never query usage while access is denied.
        if (accessGeneration != readGeneration || now >= checkAccessAt) {
            if (!hasUsageAccess()) {
                provider.resetWindow(recoverHistory = true)
                return endDeniedSession(readGeneration)
            }
            if (accessGeneration != readGeneration) changedAt = now
            accessGeneration = readGeneration
            checkAccessAt = now + ACCESS_CHECK_MS
        }

        // isKeyguardLocked includes swipe locks. A phone with no lock can
        // resume immediately, even without USER_PRESENT or a new app event.
        if (checkKeyguard) {
            if (isKeyguardLocked()) return sampleOverLockScreen(readGeneration, lockedSince, now)
            provider.resetWindow()
            launcher = resolveLauncher()
        }
        val read = provider.currentForegroundPackage()
        synchronized(GrayscaleStateLock) {
            // A Binder read can outlive cancellation and even a full lock/wake.
            if (!isScreenOn() || readGeneration != generation) {
                // The dropped read may have used up the one history lookup.
                provider.resetWindow(recoverHistory = true)
                return POLL_INTERVAL_MS
            }
            if (checkKeyguard || (read != null && read != lastKnownPkg)) changedAt = now
            waitingForUnlock = false
            // Unlocking under the covering app sends no new resume for it.
            if (!coveringMissed) coveringApp?.let { lastKnownPkg = it }
            coveringApp = null
            if (read != null) lastKnownPkg = read
            val pkg = lastKnownPkg
            val isExcluded = pkg != null && pkg != ownPackage && exclusionPrefs.isExcluded(pkg)
            if (pkg != null && pkg != ownPackage) applySample(pkg, isExcluded)
            return foregroundPollDelayMs(
                sinceChangeMs = now - changedAt,
                onLauncher = pkg != null && (pkg == launcher || pkg == "com.android.systemui"),
                inColor = isExcluded,
                sinceSignalMs = signalAt?.let { now - it } ?: Long.MAX_VALUE,
            )
        }
    }

    /** A camera or call can open over the lock screen. Without one, the lock screen itself stays gray. */
    private fun sampleOverLockScreen(readGeneration: Int, lockedSince: Long, now: Long): Long {
        val covering = provider.foregroundPackageSince(lockedSince)
        synchronized(GrayscaleStateLock) {
            if (!isScreenOn() || readGeneration != generation) return POLL_INTERVAL_MS
            val isExcluded = covering != null && covering != ownPackage && exclusionPrefs.isExcluded(covering)
            if (covering == null && coveringApp != null && !coveringMissed) {
                // An app that switches between its own screens is briefly not in front. Ask once more.
                coveringMissed = true
                return COVERING_RECHECK_MS
            }
            coveringMissed = false
            if (covering == null) {
                // Only the lock screen shows, so any session is over, also one from before a screen-off.
                endSession()
            } else if (covering != ownPackage) {
                applySample(covering, isExcluded)
            }
            coveringApp = covering
            // This query can read a day of history, so an app that stays open here is checked less often.
            return if (isExcluded && now - changedAt >= 2_000) 600
            else foregroundPollDelayMs(now - changedAt, onLauncher = false, inColor = isExcluded)
        }
    }

    private fun endDeniedSession(readGeneration: Int): Long = synchronized(GrayscaleStateLock) {
        if (readGeneration != generation || !isScreenOn()) return POLL_INTERVAL_MS
        lastKnownPkg = null
        waitingForUnlock = true
        endSession()
        // A failed restore retains the session. Keep retrying at the normal rate.
        if (exclusionPrefs.isExcludedAppActive()) POLL_INTERVAL_MS else ACCESS_CHECK_MS
    }

    private fun endSession() {
        if (!exclusionPrefs.isExcludedAppActive()) return
        applyExclusionTransition(
            transition = ExclusionTransition.Exit(exclusionPrefs.wasGrayscaleOnBeforeExclusion()),
            exclusionPrefs = exclusionPrefs,
            grayscale = grayscale,
            enforcementInterval = enforcementPrefs.getInterval(),
            onExclusionEnded = onExclusionEnded,
        )
    }

    private fun applySample(pkg: String, isExcluded: Boolean) {
        val excludedAppActive = exclusionPrefs.isExcludedAppActive()
        // Stable polls and exits do not depend on the current system setting.
        // Only an entry needs a fresh value to save for restoration on exit.
        val grayscaleEnabled = if (isExcluded && !excludedAppActive) {
            grayscale.isGrayscaleEnabled()
        } else {
            false
        }
        val transition = nextExclusionTransition(
            foregroundPackage = pkg,
            ownPackage = ownPackage,
            isExcluded = isExcluded,
            excludedAppActive = excludedAppActive,
            grayscaleEnabled = grayscaleEnabled,
            wasGrayscaleOnBeforeExclusion = exclusionPrefs.wasGrayscaleOnBeforeExclusion(),
        )
        if (transition == ExclusionTransition.None) {
            if (isExcluded && exclusionPrefs.isColorRestorePending()) {
                restoreExclusionColor(exclusionPrefs, grayscale)
            }
            return
        }
        applyExclusionTransition(
            transition = transition,
            exclusionPrefs = exclusionPrefs,
            grayscale = grayscale,
            enforcementInterval = enforcementPrefs.getInterval(),
            onExclusionEnded = onExclusionEnded,
        )
    }
}
