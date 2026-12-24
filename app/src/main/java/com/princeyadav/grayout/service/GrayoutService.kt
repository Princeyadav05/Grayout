package com.princeyadav.grayout.service

import android.app.AlarmManager
import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.princeyadav.grayout.GrayoutApp
import com.princeyadav.grayout.MainActivity
import com.princeyadav.grayout.R
import com.princeyadav.grayout.scheduling.hasScheduleCoverage
import com.princeyadav.grayout.ui.theme.BrandAccentArgb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class GrayoutService : Service() {

    private lateinit var grayscaleManager: GrayscaleManager
    private lateinit var enforcementPrefs: EnforcementPrefs
    private lateinit var exclusionPrefs: ExclusionPrefs
    private lateinit var detector: ForegroundAppDetector
    private val handler = Handler(Looper.getMainLooper())
    private val detectorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var currentInterval = 0
    private var hasReceivedStartCommand = false
    private var countdownTargetElapsedMs = 0L
        set(value) {
            field = value
            _colorEnd.value = value.takeIf { it > 0L }?.let { colorEndOf(it) }
        }

    // Read by the detector's background poll thread (isScreenOn), written on the main
    // thread from screenReceiver, so it must be @Volatile for cross-thread visibility.
    @Volatile
    private var isScreenInteractive = true

    // Off the main thread: one pass writes prefs to disk and calls AlarmManager and
    // NotificationManager, and it can wait on GrayscaleStateLock while a write finishes.
    // On the main thread that held up the frame that shows the user's tap.
    private val observerThread = HandlerThread("grayscale-observer").apply { start() }

    /** What the last observer pass acted on and left behind. Guarded by [GrayscaleStateLock]. */
    private var lastObserverPass: ObserverPass? = null

    private val grayscaleObserver = object : ContentObserver(Handler(observerThread.looper)) {
        override fun onChange(selfChange: Boolean) {
            synchronized(GrayscaleStateLock) {
                // Intentional no-op at interval 0: enforcement must never schedule
                // then, and the detector (not the observer) drives all exclusion
                // side-effects in that mode, so there is no observer<->detector
                // write-feedback loop. Consequence: the static "Watching excluded apps"
                // notification is not refreshed on grayscale changes at interval 0,
                // which is acceptable (the copy is static).
                // A color break is the exception: gray came on, so re-run the start path. It
                // cancels what is left of the break and stops the service when nothing needs it.
                if (currentInterval <= 0) {
                    if (countdownTargetElapsedMs > 0L && grayscaleManager.isGrayscaleEnabled()) {
                        startService(Intent(this@GrayoutService, GrayoutService::class.java))
                    }
                    return
                }

                val pass = observerPass()
                if (isRepeatObserverPass(lastObserverPass, pass)) return
                handleGrayscaleChange(pass)
                // Read the alarm again: this pass has just changed it.
                lastObserverPass = pass.copy(alarmGeneration = enforcementAlarmState().generation())
            }
        }
    }

    private val usageListener = AppOpsManager.OnOpChangedListener { op, pkg ->
        if (op == AppOpsManager.OPSTR_GET_USAGE_STATS && pkg == packageName) {
            handler.post { detector.refresh() }
        }
    }

    private fun observerPass() = ObserverPass(
        interval = currentInterval,
        excludedAppActive = exclusionPrefs.isExcludedAppActive(),
        grayscaleOn = grayscaleManager.isGrayscaleEnabled(),
        alarmGeneration = enforcementAlarmState().generation(),
        atElapsedMs = SystemClock.elapsedRealtime(),
    )

    private fun handleGrayscaleChange(pass: ObserverPass) {
        val target = countdownAfterChange(pass, enforcementAlarmState(), bootCount()) {
            autoRestoreAllowedAt(restoreWallMillis(it))
        }
        if (target != null) {
            // Replaces any earlier countdown in one durable step, so no cancel first.
            countdownTargetElapsedMs = target
            scheduleEnforcementAlarmAtElapsed(this, target, pass.interval)
            updateNotification(countdownTarget = target)
        } else {
            cancelEnforcementAlarm()
            countdownTargetElapsedMs = 0L
            // Waiting: schedule-only restore and the window ends first, so off stays off.
            updateNotification(countdownTarget = null, waiting = !pass.excludedAppActive && !pass.grayscaleOn)
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> {
                    isScreenInteractive = true
                    if (exclusionPrefs.getExcludedCount() > 0) detector.start()
                }
                Intent.ACTION_USER_PRESENT -> detector.refresh()
                // Home, recents and the quick-switch gesture send this before the next app shows.
                @Suppress("DEPRECATION") // Deprecated for senders; receiving it needs no permission.
                Intent.ACTION_CLOSE_SYSTEM_DIALOGS -> detector.expectSwitch()
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenInteractive = false
                    // Wake gray, never into colour: if a live exclusion session is
                    // suppressing a previously-on grayscale, re-assert it now and reset
                    // the FSM so it re-enters cleanly on the next screen-on.
                    preGrayOnScreenOff(exclusionPrefs, grayscaleManager)
                    detector.stop(rememberPackage = true)
                }
            }
        }
    }

    // An uninstalled excluded app can't be unticked in the picker (it has no row), and
    // its stale entry would keep this service and the detector alive for nothing.
    // FULLY_REMOVED fires on a real uninstall only, never on an update.
    private val packageRemovedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (exclusionPrefs.removeUninstalledPackages(::isInstalled)) {
                // Re-run the start path: it ends a session left with no exclusions and
                // stops the service when nothing is left to do.
                startService(Intent(this@GrayoutService, GrayoutService::class.java))
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        grayscaleManager = GrayscaleManager(this)
        val prefs = getSharedPreferences(EnforcementPrefs.PREFS_NAME, MODE_PRIVATE)
        enforcementPrefs = EnforcementPrefs(prefs)
        exclusionPrefs = ExclusionPrefs(prefs)
        createNotificationChannel()
        contentResolver.registerContentObserver(
            GrayscaleManager.DALTONIZER_ENABLED_URI, false, grayscaleObserver
        )
        contentResolver.registerContentObserver(
            GrayscaleManager.DALTONIZER_MODE_URI, false, grayscaleObserver
        )

        val keyguard = getSystemService(KeyguardManager::class.java)
        detector = ForegroundAppDetector(
            provider = UsageStatsForegroundProvider(this),
            exclusionPrefs = exclusionPrefs,
            enforcementPrefs = enforcementPrefs,
            grayscale = grayscaleManager,
            ownPackage = packageName,
            // handleExclusionEnded touches startForeground/AlarmManager, which
            // expect the service main thread, so marshal it off the detector's
            // background poll thread onto the main handler.
            onExclusionEnded = { handler.post { handleExclusionEnded() } },
            scope = detectorScope,
            isScreenOn = { isScreenInteractive },
            isKeyguardLocked = { keyguard.isKeyguardLocked },
            hasUsageAccess = { UsageAccess.isGranted(this) },
            elapsedMs = SystemClock::elapsedRealtime,
            resolveLauncher = {
                val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                home.resolveActivity(packageManager)?.packageName
            },
        )
        try {
            getSystemService(AppOpsManager::class.java).startWatchingMode(
                AppOpsManager.OPSTR_GET_USAGE_STATS, packageName, usageListener,
            )
        } catch (_: SecurityException) {
            // The detector also rechecks access periodically.
        }

        isScreenInteractive = getSystemService(PowerManager::class.java).isInteractive
        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
                @Suppress("DEPRECATION")
                addAction(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        ContextCompat.registerReceiver(
            this,
            packageRemovedReceiver,
            IntentFilter(Intent.ACTION_PACKAGE_FULLY_REMOVED).apply { addDataScheme("package") },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        // A sticky restart, boot, tile or schedule start can bring the service back
        // without MainActivity, e.g. after Android 12 kills the app for revoking
        // exact alarms and drops its schedule alarms. Rebuild them here too.
        (application as GrayoutApp).recoverScheduleAlarmsOnce()

        _isRunning.value = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        synchronized(GrayscaleStateLock) {
            val explicitChange = intent?.getBooleanExtra(EXTRA_USER_INTERVAL_CHANGE, false) == true
            val interval = if (explicitChange) {
                intent?.getIntExtra(EXTRA_INTERVAL, -1)?.takeIf { it >= 0 }
                    ?: enforcementPrefs.getInterval()
            } else enforcementPrefs.getInterval()

            val newInterval = enforcementIntervalChanged(
                previousInterval = currentInterval.takeIf { hasReceivedStartCommand },
                interval = interval,
                explicitlyRequested = explicitChange,
            )
            hasReceivedStartCommand = true
            currentInterval = interval

            when (intent?.action) {
                ACTION_RESTORE_NOW -> restoreNow(interval)
                ACTION_EXTEND_COLOR -> extendCountdown(interval)
            }

            // Catches uninstalls that happened while this service wasn't running.
            exclusionPrefs.removeUninstalledPackages(::isInstalled)
            val excludedCount = exclusionPrefs.getExcludedCount()
            reconcileExclusionOnStart(exclusionPrefs, grayscaleManager, isScreenInteractive)

            // Gray came on while no service was watching, so the countdown or break is over.
            if (enforcementAlarmState().hasRecord() && grayscaleManager.isGrayscaleEnabled()) cancelEnforcementAlarm()
            val onBreak = isOnColorBreak()
            // A new interval applies after the break; the break keeps its own end.
            val intervalChanged = newInterval && !onBreak

            // (A) Nothing to do: enforcement off, no excluded apps, no break -> stop fully.
            if (!shouldServiceRun(interval, excludedCount, onBreak)) {
                cancelEnforcementAlarm()
                countdownTargetElapsedMs = 0L
                detector.stop()
                startForeground(NOTIFICATION_ID, buildNotification(interval))
                // Not a bare stopSelf(): that would also drop a start still on its way, like a new break.
                // Stay in the foreground until then: Android 12 can refuse to let that start come back
                // to it. Stopping the service removes its notification.
                stopSelf(startId)
                return START_NOT_STICKY
            }

            // (B) Alive only for exclusions (interval == 0, excludedCount > 0).
            // No enforcement alarm; neutral notification; detector gated on screen.
            if (interval == 0 && !onBreak) {
                cancelEnforcementAlarm()
                countdownTargetElapsedMs = 0L
                startForeground(NOTIFICATION_ID, buildNotification(0, exclusionOnly = true))
                if (isScreenInteractive) detector.start() else detector.stop(rememberPackage = true)
                return START_STICKY
            }

            // (C) interval > 0, or a color break at any interval.
            // Startup reconciliation above also handles removal of the last excluded
            // app before this block decides whether an enforcement alarm is needed.

            if (!intervalChanged) {
                val alarmState = enforcementAlarmState()
                val saved = alarmState.deadline(bootCount(), interval)
                if (saved != null && !autoRestoreAllowedAt(restoreWallMillis(saved))) {
                    // Coverage changed (edit, clock, zone, setting): this restore would
                    // now land outside a schedule window.
                    cancelEnforcementAlarm()
                    countdownTargetElapsedMs = 0L
                } else if (saved != null) {
                    countdownTargetElapsedMs = saved
                    // Permission revocation can remove the OS alarm independently
                    // of its PendingIntent. Re-register the same deadline/token.
                    scheduleEnforcementAlarmAtElapsed(this, saved, interval)
                } else if (alarmState.hasRecord() || (alarmState.isInitialized() && hasPendingEnforcementAlarm())) {
                    cancelEnforcementAlarm()
                    countdownTargetElapsedMs = 0L
                } else {
                    // Every arm persists a deadline, so none means a receiver cancelled it
                    // (e.g. a schedule-only restore landing outside a window).
                    countdownTargetElapsedMs = 0L
                }
            }
            val now = SystemClock.elapsedRealtime()
            val hasActiveCountdown = countdownTargetElapsedMs > now

            if (hasActiveCountdown && !intervalChanged) {
                startForeground(NOTIFICATION_ID, buildNotification(interval, countdownTargetElapsedMs))
            } else if (!intervalChanged && hasPendingEnforcementAlarm()) {
                startForeground(NOTIFICATION_ID, buildNotification(interval))
            } else {
                cancelEnforcementAlarm()
                countdownTargetElapsedMs = 0L

                val target = now + currentInterval * 60_000L
                if (!exclusionPrefs.isExcludedAppActive() && !grayscaleManager.isGrayscaleEnabled() &&
                    autoRestoreAllowedAt(restoreWallMillis(target))
                ) {
                    countdownTargetElapsedMs = target
                    scheduleEnforcementAlarmAtElapsed(this, target, currentInterval)
                    startForeground(NOTIFICATION_ID, buildNotification(interval, countdownTargetElapsedMs))
                } else if (!exclusionPrefs.isExcludedAppActive() && !grayscaleManager.isGrayscaleEnabled()) {
                    startForeground(NOTIFICATION_ID, buildNotification(interval, waiting = true))
                } else {
                    startForeground(NOTIFICATION_ID, buildNotification(interval))
                }
            }

            if (excludedCount > 0 && isScreenInteractive) detector.start()
            else detector.stop(rememberPackage = excludedCount > 0)
            return START_STICKY
        }
    }

    /** A tap can arrive after its countdown ended, so both actions need a live one. */
    private fun restoreNow(interval: Int) {
        if (enforcementAlarmState().deadline(bootCount(), interval) == null) return
        val inKeptApp = exclusionPrefs.isExcludedAppActive()
        // The kept app stays in color; gray comes back when the user leaves it.
        if (inKeptApp) exclusionPrefs.setWasGrayscaleOnBeforeExclusion(true)
        if (inKeptApp || grayscaleManager.setGrayscale(true)) {
            cancelEnforcementAlarm()
            countdownTargetElapsedMs = 0L
        } else {
            // The receiver retries the write and says so when the permission is gone.
            scheduleEnforcementAlarmAtElapsed(this, SystemClock.elapsedRealtime(), interval)
        }
    }

    /** Moves the saved deadline; the rest of onStartCommand re-reads it, re-arms and updates the notification. */
    private fun extendCountdown(interval: Int) {
        val saved = enforcementAlarmState().deadline(bootCount(), interval) ?: return
        val extended = maxOf(saved, SystemClock.elapsedRealtime()) + EXTEND_COLOR_MS
        // Past the end of a schedule-only window there would be no restore at all, so keep the current one.
        if (autoRestoreAllowedAt(restoreWallMillis(extended))) {
            scheduleEnforcementAlarmAtElapsed(this, extended, interval)
        }
    }

    /**
     * Re-applies grayscale when an excluded app closes and a re-enable is needed.
     * Invoked by the detector (via a [handler] post onto the main thread) when an
     * Exit transition has no saved wasOn but enforcement is active.
     */
    private fun handleExclusionEnded() = synchronized(GrayscaleStateLock) {
        // A new exclusion may have started since the worker posted this callback.
        if (exclusionPrefs.isExcludedAppActive()) return@synchronized
        if (currentInterval <= 0) currentInterval = enforcementPrefs.getInterval()
        val now = SystemClock.elapsedRealtime()
        val hasActiveCountdown = countdownTargetElapsedMs > now
        val reEnablePending = hasActiveCountdown || hasPendingEnforcementAlarm()

        val restoreAllowed = autoRestoreAllowedAt(System.currentTimeMillis())
        reEnableOnExclusionEnd(currentInterval, reEnablePending, grayscaleManager, restoreAllowed) {
            // Fire now so the receiver's tick retries each interval and posts
            // "permission lost". Stopping here left enforcement and exclusions dead
            // until the app was reopened, even after the permission came back.
            scheduleEnforcementAlarmAtElapsed(this, now, currentInterval)
        }

        if (hasActiveCountdown) {
            startForeground(NOTIFICATION_ID, buildNotification(currentInterval, countdownTargetElapsedMs))
        } else {
            val waiting = !restoreAllowed && currentInterval > 0 && !grayscaleManager.isGrayscaleEnabled()
            startForeground(NOTIFICATION_ID, buildNotification(currentInterval, waiting = waiting))
        }
    }

    override fun onDestroy() {
        _isRunning.value = false
        contentResolver.unregisterContentObserver(grayscaleObserver)
        // A pass already queued on the observer thread must not arm an alarm or post a
        // notification for a dead service; interval 0 makes it a no-op.
        synchronized(GrayscaleStateLock) {
            currentInterval = 0
            countdownTargetElapsedMs = 0L
        }
        observerThread.quitSafely()
        detector.stop()
        detectorScope.cancel()
        getSystemService(AppOpsManager::class.java).stopWatchingMode(usageListener)
        unregisterReceiver(screenReceiver)
        unregisterReceiver(packageRemovedReceiver)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Grayout Service",
            NotificationManager.IMPORTANCE_LOW,
        )
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(
        interval: Int,
        countdownTarget: Long? = null,
        exclusionOnly: Boolean = false,
        waiting: Boolean = false,
    ): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                this.flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("Grayout")
            .setColor(BrandAccentArgb)
            .setContentIntent(pendingIntent)
            .setOngoing(true)

        if (countdownTarget != null && countdownTarget > SystemClock.elapsedRealtime()) {
            val end = colorEndOf(countdownTarget)
            val endTime = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT)
                .format(java.util.Date(end.wallMillis))
            if (end.grayReturns) {
                // The system draws the running countdown, so it costs the app no updates.
                builder.setContentText("Grayscale comes back around $endTime")
                    .setWhen(end.wallMillis)
                    .setShowWhen(true)
                    .setUsesChronometer(true)
                    .setChronometerCountDown(true)
            } else {
                builder.setContentText("Color stays on after $endTime").setShowWhen(false)
            }
            builder.addAction(0, "Turn on now", serviceAction(ACTION_RESTORE_NOW))
            // More minutes change nothing when a schedule ends the countdown first.
            val scheduleDecides = end.elapsedDeadline == null
            if (!scheduleDecides && autoRestoreAllowedAt(end.wallMillis + EXTEND_COLOR_MS)) {
                builder.addAction(0, "5 more min", serviceAction(ACTION_EXTEND_COLOR))
            }
        } else if (waiting) {
            builder.setContentText(
                if (hasScheduleCoverage()) "Grayscale comes back with the next schedule"
                else "Waiting for a schedule. None are turned on.",
            ).setShowWhen(false)
        } else if (exclusionOnly) {
            builder.setContentText("Keeping chosen apps in color")
                .setShowWhen(false)
        } else {
            builder.setContentText(idleNotificationText(interval, isOnColorBreak()))
                .setShowWhen(false)
        }

        return builder.build()
    }

    private fun serviceAction(action: String): PendingIntent = PendingIntent.getForegroundService(
        this, 0, Intent(this, GrayoutService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE,
    )

    private fun updateNotification(countdownTarget: Long?, waiting: Boolean = false) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(currentInterval, countdownTarget, waiting = waiting))
    }

    private fun cancelEnforcementAlarm() = cancelEnforcementCountdown(this)

    private fun isInstalled(pkg: String): Boolean {
        val info = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                packageManager.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(
                    PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong() or PackageManager.MATCH_ARCHIVED_PACKAGES,
                ))
            } else {
                packageManager.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES)
            }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
        return keepsExclusion(
            info?.flags,
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM && info?.isArchived == true,
        )
    }

    private fun hasPendingEnforcementAlarm(): Boolean {
        val intent = Intent(this, EnforcementAlarmReceiver::class.java)
            .setAction(ACTION_ENFORCEMENT_TICK)
        return PendingIntent.getBroadcast(
            this, ENFORCEMENT_ALARM_REQUEST_CODE, intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        ) != null
    }

    companion object {
        private val _isRunning = MutableStateFlow(false)

        /**
         * Whether a [GrayoutService] instance is alive (onCreate..onDestroy),
         * observed for diagnostics on the Settings screen. Reflects actual liveness
         * — including self-stops when enforcement is off with no exclusions — not
         * just whether the service is configured to run. Emits so the UI updates
         * live, not only on screen resume.
         */
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _colorEnd = MutableStateFlow<ColorEnd?>(null)

        /** How the running countdown ends, or null with no countdown. */
        val colorEnd: StateFlow<ColorEnd?> = _colorEnd.asStateFlow()

        const val CHANNEL_ID = "grayout_service"
        const val NOTIFICATION_ID = 1
        const val EXTRA_INTERVAL = "enforcement_interval_minutes"
        // Only UI/tile intents carry an interval. Other starts read the saved one,
        // so they can't reset a surviving countdown on the first service command.
        const val EXTRA_USER_INTERVAL_CHANGE = "user_interval_change"
        private const val ACTION_RESTORE_NOW = "com.princeyadav.grayout.RESTORE_NOW"
        private const val ACTION_EXTEND_COLOR = "com.princeyadav.grayout.EXTEND_COLOR"
        private const val EXTEND_COLOR_MS = 5 * 60_000L
        const val ACTION_ENFORCEMENT_TICK = "com.princeyadav.grayout.ENFORCEMENT_TICK"
        // internal so EnforcementAlarmReceiver (via scheduleEnforcementAlarm) can
        // reschedule a retry on the same PendingIntent after a failed tick.
        internal const val ENFORCEMENT_ALARM_REQUEST_CODE = 2001
    }
}

/** The notification line when nothing counts down. An overdue break waits for its alarm, or its retry, to turn gray on. */
internal fun idleNotificationText(interval: Int, onBreak: Boolean): String = when {
    interval > 0 -> "Automatic restore every $interval min"
    onBreak -> "Grayscale is coming back"
    else -> "Stopping"
}

/** The inputs of one settings-observer pass, and the countdown that was armed when it ended. */
internal data class ObserverPass(
    val interval: Int,
    val excludedAppActive: Boolean,
    val grayscaleOn: Boolean,
    val alarmGeneration: String?,
    val atElapsedMs: Long,
)

/**
 * Whether [current] is the second callback of a toggle that [last] already handled. One toggle
 * writes up to two settings and each write calls the observer, but [GrayscaleStateLock] is held
 * across both writes, so the first pass already acts on the final state.
 *
 * The first callback is never delayed: waiting for a pair would leave a moment where grayscale
 * is off with no alarm, and a process death there could lose the restore. Any difference in
 * state or in the armed countdown runs a full pass, and so does the same state seen later,
 * which restarts the countdown as before.
 */
internal fun isRepeatObserverPass(last: ObserverPass?, current: ObserverPass): Boolean =
    last != null && current.atElapsedMs - last.atElapsedMs < OBSERVER_REPEAT_MS &&
        current == last.copy(atElapsedMs = current.atElapsedMs)

private const val OBSERVER_REPEAT_MS = 1_000L

/**
 * When a restore should land after the observer saw grayscale off. A [savedDeadline] that is
 * already due is a retry of a failed enable. That enable may have changed the mode, which
 * calls the observer too, so the retry must not be pushed back by a whole interval.
 */
internal fun observerRestoreTarget(savedDeadline: Long?, nowElapsedMs: Long, intervalMinutes: Int): Long =
    savedDeadline?.takeIf { it <= nowElapsedMs } ?: (nowElapsedMs + intervalMinutes * 60_000L)

/**
 * Only gray ends a break here. Keep its deadline even in a kept-in-color app or after an
 * interval change. Outside a break, an already due retry still takes priority over a new timer.
 */
internal fun countdownAfterChange(
    pass: ObserverPass,
    alarm: EnforcementAlarmState,
    boot: Int,
    restoreAllowed: (Long) -> Boolean,
): Long? {
    if (pass.grayscaleOn) return null
    alarm.breakDeadline(boot)?.let { return it }
    if (pass.excludedAppActive || pass.interval <= 0) return null
    val saved = alarm.deadline(boot, pass.interval)
    return observerRestoreTarget(saved, pass.atElapsedMs, pass.interval).takeIf(restoreAllowed)
}

/**
 * Whether a closing excluded app should re-apply grayscale immediately.
 *
 * If a re-enable is already pending we leave it to fire at its scheduled time
 * instead of snapping grayscale on early. The caller must treat a surviving
 * alarm as pending too: the in-memory countdown is lost across a process
 * restart while the OS-level alarm survives.
 */
fun shouldReEnableOnExclusionEnd(
    interval: Int,
    reEnablePending: Boolean,
    grayscaleEnabled: Boolean,
    restoreAllowed: Boolean = true,
): Boolean = interval > 0 && !reEnablePending && !grayscaleEnabled && restoreAllowed

/**
 * Applies [shouldReEnableOnExclusionEnd]. A write that does not stick goes to
 * [onWriteFailed] instead of being dropped, so the enforcement retry can recover it.
 */
fun reEnableOnExclusionEnd(
    interval: Int,
    reEnablePending: Boolean,
    grayscale: GrayscaleController,
    restoreAllowed: Boolean = true,
    onWriteFailed: () -> Unit,
) {
    if (!shouldReEnableOnExclusionEnd(interval, reEnablePending, grayscale.isGrayscaleEnabled(), restoreAllowed)) return
    if (!grayscale.setGrayscale(true)) onWriteFailed()
}

/**
 * Schedules (or reschedules) the enforcement re-enable alarm to fire at
 * [triggerAtMillis] (wall-clock). Shared by [GrayoutService] and
 * [EnforcementAlarmReceiver] (the receiver reschedules a retry when a tick's write
 * fails, so a transient failure resolves on the next attempt and a restored
 * permission auto-recovers, see [writeRetryDelayMs]). Falls back to an inexact
 * alarm when exact alarms are unavailable or revoked, mirroring the
 * countdown-alarm contract.
 */
internal fun scheduleEnforcementAlarm(context: Context, triggerAtMillis: Long, intervalMinutes: Int) {
    scheduleEnforcementAlarmAtElapsed(context, SystemClock.elapsedRealtime() +
        (triggerAtMillis - System.currentTimeMillis()), intervalMinutes)
}

internal fun scheduleEnforcementAlarmAtElapsed(
    context: Context,
    elapsedTarget: Long,
    intervalMinutes: Int,
    isBreak: Boolean = context.isOnColorBreak(),
) {
    synchronized(GrayscaleStateLock) {
        val generation = context.enforcementAlarmState()
            .save(elapsedTarget, context.bootCount(), intervalMinutes, isBreak)
        val intent = Intent(context, EnforcementAlarmReceiver::class.java)
            .setAction(GrayoutService.ACTION_ENFORCEMENT_TICK)
            .putExtra(EnforcementAlarmReceiver.EXTRA_GENERATION, generation)
        val pi = PendingIntent.getBroadcast(
            context, GrayoutService.ENFORCEMENT_ALARM_REQUEST_CODE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val am = context.getSystemService(AlarmManager::class.java)
        val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
        try {
            if (canExact) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, elapsedTarget, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, elapsedTarget, pi)
            }
        } catch (_: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, elapsedTarget, pi)
        }
    }
}

/**
 * Clears a stranded `excludedAppActive` flag, restoring grayscale first if it was
 * on when the excluded app was entered. Shared by [GrayoutService] (warm restart:
 * a screen-off teardown that left the flag set) and [com.princeyadav.grayout.GrayoutApp]
 * (cold start: process death inside an excluded app) so both wake gray, not colour.
 *
 * Writes grayscale BEFORE clearing the flags and clears only if the write stuck —
 * so a revoked WRITE_SECURE_SETTINGS can't strand the FSM with grayscale off and
 * the recovery evidence (`wasOn`) destroyed. Mirrors [preGrayOnScreenOff]. Returns
 * whether it restored grayscale. Testable with fakes.
 */
fun reconcileStrandedExclusion(
    exclusionPrefs: ExclusionPrefs,
    grayscale: GrayscaleController,
): Boolean = synchronized(GrayscaleStateLock) {
    if (!exclusionPrefs.isExcludedAppActive()) return@synchronized false
    val wasOn = exclusionPrefs.wasGrayscaleOnBeforeExclusion()
    if (wasOn && !grayscale.setGrayscale(true)) return@synchronized false
    if (!wasOn && exclusionPrefs.isColorRestorePending() &&
        !restoreExclusionColor(exclusionPrefs, grayscale)
    ) return@synchronized false
    exclusionPrefs.clearExclusionState()
    wasOn
}

/**
 * Whether SCREEN_OFF should pre-assert grayscale so the device wakes gray rather
 * than leaking colour for the UsageStats detection window.
 *
 * Only when a live exclusion session is suppressing grayscale ([excludedAppActive])
 * AND the user's pre-exclusion state was grayscale-on ([wasGrayscaleOnBeforeExclusion]).
 * If they were intentionally in colour before opening the excluded app, forcing gray
 * on screen-off would override their real state, so we leave it.
 */
fun shouldPreGrayOnScreenOff(
    excludedAppActive: Boolean,
    wasGrayscaleOnBeforeExclusion: Boolean,
): Boolean = excludedAppActive && wasGrayscaleOnBeforeExclusion

/**
 * Applies [shouldPreGrayOnScreenOff] on the SCREEN_OFF edge: re-assert grayscale
 * and reset the exclusion FSM so it re-enters cleanly on the next screen-on. The
 * exclusion state is cleared ONLY if the re-gray write actually stuck, so a lost
 * permission can't strand the FSM with grayscale off but the flags reset. Returns
 * whether it pre-grayed. Testable with fakes, mirroring [applyExclusionTransition].
 */
fun preGrayOnScreenOff(
    exclusionPrefs: ExclusionPrefs,
    grayscale: GrayscaleController,
): Boolean = synchronized(GrayscaleStateLock) {
    if (!shouldPreGrayOnScreenOff(
            exclusionPrefs.isExcludedAppActive(),
            exclusionPrefs.wasGrayscaleOnBeforeExclusion(),
        )
    ) {
        return@synchronized false
    }
    if (!grayscale.setGrayscale(true)) return@synchronized false
    exclusionPrefs.clearExclusionState()
    true
}
