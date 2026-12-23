package com.princeyadav.grayout.service

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings

/**
 * The only class that touches the system daltonizer (Settings.Secure). Thin
 * Settings.Secure applier over the pure [daltonizerPlan] decision logic, plus:
 *
 * - **Verified writes:** a single `putInt` can be silently dropped or clobbered
 *   by a competing display feature, so [writeDaltonizerState] reads back and retries
 *   once. `setGrayscale` only returns true when the value actually stuck.
 * - **Baseline preservation:** the daltonizer is a shared system facility (a
 *   colour-blind user's correction lives here too), so the user's pre-Grayout
 *   state is snapshotted before the first enable and restored on disable instead
 *   of a hardcoded off. See [DaltonizerPlan].
 *
 * Takes a [Context] (not just a ContentResolver) because the baseline survives
 * process death in [EnforcementPrefs.PREFS_NAME].
 */
class GrayscaleManager internal constructor(
    context: Context,
    private val writeSetting: (ContentResolver, String, Int) -> Boolean,
) : GrayscaleController {

    constructor(context: Context) : this(context, Settings.Secure::putInt)

    private val applicationContext = context.applicationContext
    private val contentResolver = applicationContext.contentResolver
    private val prefs = context.applicationContext
        .getSharedPreferences(EnforcementPrefs.PREFS_NAME, Context.MODE_PRIVATE)

    override fun isGrayscaleEnabled(): Boolean = isGrayscaleOn(readState())

    override fun setGrayscale(enabled: Boolean): Boolean = synchronized(GrayscaleStateLock) {
        val current = readState()
        val plan = daltonizerPlan(
            enable = enabled,
            current = current,
            baseline = readBaseline(),
            activationPending = prefs.getBoolean(KEY_ACTIVATION_PENDING, false),
            flagFirstActivation = !prefs.getBoolean(KEY_ACTIVATION_MODE_FIRST, false),
        )
        if (current == plan.write) {
            return@synchronized clearPendingActivation()
        }
        // Persist ownership and its baseline together before touching the system.
        // A failed enable may change only the mode, losing the user's own one. A
        // recreated manager must recover that exact intermediate state instead of
        // adopting it as a new user setting.
        val success = if (enabled && !savePendingActivation(plan.captureBaseline)) {
            false
        } else {
            try {
                writeDaltonizerState(current, plan.write, ::readSetting) { key, value ->
                    writeSetting(contentResolver, key, value)
                }
            } catch (_: SecurityException) {
                false
            }
        }
        if (success || readState() == readBaseline()) {
            // A wholly rejected activation owns no system change. Retaining its
            // journal would misidentify a later user-enabled correction as our
            // partial activation. A real intermediate state keeps its evidence.
            val retired = clearPendingActivation()
            return@synchronized success && retired
        }
        success
    }

    // Permission checks must not rewrite a value that can change between the read
    // and write. Actual grayscale writes are still verified by setGrayscale().
    override fun canWriteSecureSettings(): Boolean =
        applicationContext.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    private fun readState(): DaltonizerState = DaltonizerState(
        enabled = readSetting(DALTONIZER_ENABLED),
        mode = readSetting(DALTONIZER_MODE),
    )

    private fun readSetting(key: String): Int =
        Settings.Secure.getInt(contentResolver, key, if (key == DALTONIZER_ENABLED) 0 else -1)

    private fun readBaseline(): DaltonizerState? {
        if (!prefs.getBoolean(KEY_BASELINE_CAPTURED, false)) return null
        return DaltonizerState(
            enabled = prefs.getInt(KEY_BASELINE_ENABLED, 0),
            mode = prefs.getInt(KEY_BASELINE_MODE, -1),
        )
    }

    private fun savePendingActivation(baseline: DaltonizerState?): Boolean {
        val editor = prefs.edit().putBoolean(KEY_ACTIVATION_PENDING, true)
        baseline?.let {
            editor.putBoolean(KEY_BASELINE_CAPTURED, true)
                .putInt(KEY_BASELINE_ENABLED, it.enabled)
                .putInt(KEY_BASELINE_MODE, it.mode)
                // Only with a new baseline: a retry of an older build's record keeps its meaning.
                .putBoolean(KEY_ACTIVATION_MODE_FIRST, true)
        }
        return editor.commit()
    }

    // Retirement must be durable too: an asynchronously cleared journal could
    // reappear after process death and claim a later external correction. Do not
    // report success when persistence fails; callers can retry the retirement.
    private fun clearPendingActivation(): Boolean =
        prefs.edit().remove(KEY_ACTIVATION_PENDING).commit()

    companion object {
        private const val KEY_BASELINE_CAPTURED = "daltonizer_baseline_captured"
        private const val KEY_BASELINE_ENABLED = "daltonizer_baseline_enabled"
        private const val KEY_BASELINE_MODE = "daltonizer_baseline_mode"
        private const val KEY_ACTIVATION_PENDING = "daltonizer_activation_pending"
        private const val KEY_ACTIVATION_MODE_FIRST = "daltonizer_activation_mode_first"
        val DALTONIZER_ENABLED_URI: Uri = Settings.Secure.getUriFor(DALTONIZER_ENABLED)
        val DALTONIZER_MODE_URI: Uri = Settings.Secure.getUriFor(DALTONIZER_MODE)
    }
}
