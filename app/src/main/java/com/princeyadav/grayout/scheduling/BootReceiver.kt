package com.princeyadav.grayout.scheduling

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.princeyadav.grayout.data.GrayoutDatabase
import com.princeyadav.grayout.data.ScheduleRepository
import com.princeyadav.grayout.service.GrayoutService
import com.princeyadav.grayout.service.shouldServiceRun
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val recovery = startupRecoveryFor(intent.action) ?: return

        if (context.shouldServiceRun()) {
            context.startForegroundService(Intent(context, GrayoutService::class.java))
        }

        val db = GrayoutDatabase.getInstance(context)
        val repository = ScheduleRepository(db.scheduleDao())
        val alarmManager = ScheduleAlarmManager(context)

        val pendingResult = goAsync()
        receiverScope.launch {
            try {
                when (recovery) {
                    StartupRecovery.Boot -> alarmManager.reschedule(repository)
                    StartupRecovery.Update -> alarmManager.reconcileSystemChange(repository)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}

/**
 * An update kills the process and its service but keeps OS alarms, the
 * elapsed-time enforcement deadline and the user's manual choices; only a reboot
 * needs the full resync of an active schedule window.
 */
internal enum class StartupRecovery { Boot, Update }

internal fun startupRecoveryFor(action: String?): StartupRecovery? = when (action) {
    Intent.ACTION_BOOT_COMPLETED -> StartupRecovery.Boot
    Intent.ACTION_MY_PACKAGE_REPLACED -> StartupRecovery.Update
    else -> null
}
