package com.princeyadav.grayout.fakes

import com.princeyadav.grayout.service.GrayscaleController

/**
 * Fake implementation of [GrayscaleController] for JVM unit tests.
 *
 * Production short-circuits NOT modeled here (by design):
 * - Real GrayscaleManager catches SecurityException silently; this fake
 *   models the same via the `canWrite` flag, but does NOT simulate partial
 *   failure modes (e.g., writing daltonizer_enabled but not daltonizer).
 * - Real isGrayscaleEnabled reads Settings.Secure every call; this fake
 *   returns in-memory state, so stale system reads are not reproducible.
 *
 * If a test needs production parity on either of these, use instrumentation.
 */
class FakeGrayscaleController : GrayscaleController {
    var grayscaleEnabled = false
    var canWrite = true
    var setGrayscaleCallCount = 0
    /** Simulates a rejected or unverified write while the permission is granted. */
    var failWrites = false
    /** Runs at the end of each write, still inside it: a tap or an outside change mid-write. */
    var duringWrite: () -> Unit = {}

    override fun isGrayscaleEnabled() = grayscaleEnabled

    override fun setGrayscale(enabled: Boolean): Boolean {
        setGrayscaleCallCount++
        val success = canWrite && !failWrites
        if (success) grayscaleEnabled = enabled
        duringWrite()
        return success
    }

    override fun canWriteSecureSettings() = canWrite
}
