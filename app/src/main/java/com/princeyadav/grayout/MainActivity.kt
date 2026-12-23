package com.princeyadav.grayout

import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.format.DateFormat
import androidx.core.app.NotificationManagerCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.princeyadav.grayout.scheduling.startForegroundServiceSafely
import com.princeyadav.grayout.service.EnforcementPrefs
import com.princeyadav.grayout.service.ExclusionPrefs
import com.princeyadav.grayout.service.GrayscaleManager
import com.princeyadav.grayout.service.GrayoutService
import com.princeyadav.grayout.service.shouldServiceRun
import com.princeyadav.grayout.ui.components.BottomNavBar
import com.princeyadav.grayout.ui.navigation.GrayoutNavGraph
import com.princeyadav.grayout.ui.navigation.Routes
import com.princeyadav.grayout.ui.theme.Bg
import com.princeyadav.grayout.ui.theme.GrayoutTheme
import com.princeyadav.grayout.viewmodel.HomeViewModel
import com.princeyadav.grayout.viewmodel.HomeViewModelFactory
import kotlinx.coroutines.Dispatchers

class MainActivity : ComponentActivity() {

    private val enforcementPrefs by lazy {
        EnforcementPrefs(getSharedPreferences(EnforcementPrefs.PREFS_NAME, MODE_PRIVATE))
    }

    private val exclusionPrefs by lazy {
        ExclusionPrefs(getSharedPreferences(EnforcementPrefs.PREFS_NAME, MODE_PRIVATE))
    }

    private val grayscaleManager by lazy { GrayscaleManager(applicationContext) }

    private val homeViewModel: HomeViewModel by viewModels {
        HomeViewModelFactory(
            grayscaleManager = grayscaleManager,
            enforcementPrefs = enforcementPrefs,
            exclusionPrefs = exclusionPrefs,
            loadExcludedIcons = { packages ->
                val pm = applicationContext.packageManager
                val icons = mutableListOf<Bitmap>()
                var installedCount = 0
                for (pkg in packages) {
                    // Cheap ApplicationInfo lookup (no bitmap) counts every installed
                    // excluded app for the "+N" badge; only the first 3 are decoded.
                    val info = try {
                        pm.getApplicationInfo(pkg, 0)
                    } catch (_: PackageManager.NameNotFoundException) {
                        continue
                    }
                    installedCount++
                    if (icons.size < 3) {
                        icons.add(pm.getApplicationIcon(info).toBitmap(width = 64, height = 64))
                    }
                }
                icons to (installedCount - icons.size).coerceAtLeast(0)
            },
            ioDispatcher = Dispatchers.IO,
            serviceRunning = GrayoutService.isRunning,
            restoreAtElapsed = GrayoutService.restoreAtElapsed,
            onEnforcementIntervalChanged = { interval ->
                applicationContext.startForegroundService(
                    Intent(applicationContext, GrayoutService::class.java)
                        .putExtra(GrayoutService.EXTRA_INTERVAL, interval)
                        .putExtra(GrayoutService.EXTRA_USER_INTERVAL_CHANGE, true)
                )
            },
            is24HourFormat = { DateFormat.is24HourFormat(applicationContext) },
            notificationsAllowed = { NotificationManagerCompat.from(applicationContext).areNotificationsEnabled() },
            onRestoreSettingsChanged = {
                if (enforcementPrefs.getInterval() > 0) {
                    applicationContext.startForegroundService(Intent(applicationContext, GrayoutService::class.java))
                }
            },
        )
    }

    private val grayscaleObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            homeViewModel.refreshGrayscaleStateFromSystem()
        }
    }

    private var backgroundWorkStarted = false

    private var isBatteryUnrestricted by mutableStateOf(false)

    private fun refreshSystemChecks() {
        homeViewModel.refreshSystemState()
        isBatteryUnrestricted = getSystemService(PowerManager::class.java)
            .isIgnoringBatteryOptimizations(packageName)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Bg.toArgb()),
            navigationBarStyle = SystemBarStyle.dark(Bg.toArgb()),
        )

        setContent {
            // The service and alarm recovery share the main thread and disk with the first
            // frame, so they start right after it is drawn. No frame comes when the launch
            // stops first (screen off, another app on top); onStop starts them then.
            LaunchedEffect(Unit) {
                withFrameNanos {}
                startBackgroundWork()
            }
            GrayoutTheme {
                val navController = rememberNavController()
                val navBackStackEntry by navController.currentBackStackEntryAsState()
                val currentRoute = navBackStackEntry?.destination?.route

                LaunchedEffect(Unit) {
                    // Not on recreation: the restored back stack already has the list.
                    if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_OPEN_KEPT_IN_COLOR, false)) {
                        navController.navigate(Routes.EXCLUSION_LIST)
                    }
                }

                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    containerColor = GrayoutTheme.colors.bg,
                    bottomBar = {
                        if (currentRoute?.startsWith("schedule_editor") != true && currentRoute != Routes.EXCLUSION_LIST) {
                            BottomNavBar(
                                currentRoute = currentRoute ?: Routes.HOME,
                                onNavigate = { route ->
                                    navController.navigate(route) {
                                        popUpTo(Routes.HOME) { saveState = true }
                                        restoreState = true
                                        launchSingleTop = true
                                    }
                                },
                            )
                        }
                    },
                ) { innerPadding ->
                    GrayoutNavGraph(
                        navController = navController,
                        homeViewModel = homeViewModel,
                        isBatteryUnrestricted = isBatteryUnrestricted,
                        onBatteryOptimizationClick = {
                            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                data = Uri.parse("package:$packageName")
                            }
                            startActivity(intent)
                        },
                        // The bottom bar already covers part of the keyboard's height.
                        modifier = Modifier.padding(innerPadding).consumeWindowInsets(innerPadding).imePadding(),
                    )
                }
            }
        }
    }

    private fun startBackgroundWork() {
        if (backgroundWorkStarted) return
        backgroundWorkStarted = true
        // With restore off and no app kept in color, the service would only start to stop itself.
        if (shouldServiceRun(enforcementPrefs.getInterval(), exclusionPrefs.getExcludedCount())) {
            // Notifications are asked for in context (first time automatic restore is turned on), not here.
            startForegroundServiceSafely(Intent(this, GrayoutService::class.java))
        }
        (application as GrayoutApp).recoverScheduleAlarms()
    }

    override fun onStart() {
        super.onStart()
        contentResolver.registerContentObserver(
            GrayscaleManager.DALTONIZER_ENABLED_URI,
            false,
            grayscaleObserver,
        )
        contentResolver.registerContentObserver(
            GrayscaleManager.DALTONIZER_MODE_URI,
            false,
            grayscaleObserver,
        )
    }

    override fun onResume() {
        super.onResume()
        refreshSystemChecks()
    }

    override fun onStop() {
        super.onStop()
        startBackgroundWork()
        contentResolver.unregisterContentObserver(grayscaleObserver)
    }

    private companion object {
        /** Set by the "Kept in color" launcher shortcut in res/xml/shortcuts.xml. */
        const val EXTRA_OPEN_KEPT_IN_COLOR = "open_kept_in_color"
    }
}
