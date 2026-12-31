package com.ezviz.recorder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.time.ZoneId

object ScheduleManager {
    private const val REQUEST_CODE = 1001
    const val EXTRA_ACTION_TYPE = "schedule_action"

    fun canUseExactAlarms(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        return am.canScheduleExactAlarms()
    }

    fun applySchedule(context: Context, startImmediatelyIfInside: Boolean = true) {
        val settings = RecorderPrefs.load(context)
        cancel(context)

        if (!settings.enabled || settings.rtspUrl.isBlank()) {
            RecorderService.requestStopInEngine(context)
            return
        }

        val nowMs = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val inside = ScheduleCalculator.isWithinWindow(
            java.time.Instant.ofEpochMilli(nowMs).atZone(zone).toLocalTime(),
            settings.startTime,
            settings.endTime,
        )

        if (inside && startImmediatelyIfInside) {
            RecorderService.startService(context)
        } else if (!inside) {
            RecorderService.requestStopInEngine(context)
        }

        val next = ScheduleCalculator.nextTransition(nowMs, settings.startTime, settings.endTime, zone)
            ?: return

        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pendingIntent = buildPendingIntent(context, next.action)
        try {
            if (canUseExactAlarms(context)) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    next.triggerAtEpochMillis,
                    pendingIntent,
                )
            } else {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    next.triggerAtEpochMillis,
                    pendingIntent,
                )
            }
        } catch (_: SecurityException) {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                next.triggerAtEpochMillis,
                pendingIntent,
            )
        }
    }

    fun cancel(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, ScheduleReceiver::class.java)
        val pi = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        am.cancel(pi)
    }

    private fun buildPendingIntent(context: Context, action: ScheduleAction): PendingIntent {
        val intent = Intent(context, ScheduleReceiver::class.java).apply {
            putExtra(EXTRA_ACTION_TYPE, action.name)
        }
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val settings = RecorderPrefs.load(context)
        if (!settings.enabled || settings.rtspUrl.isBlank()) {
            RecorderService.requestStopInEngine(context)
            ScheduleManager.cancel(context)
            return
        }
        val actionName = intent.getStringExtra(ScheduleManager.EXTRA_ACTION_TYPE)
        when (actionName) {
            ScheduleAction.START.name -> RecorderService.startService(context)
            ScheduleAction.STOP.name -> RecorderService.requestStopInEngine(context)
        }
        // Always schedule the next start/stop transition.
        ScheduleManager.applySchedule(context, startImmediatelyIfInside = false)
    }
}
