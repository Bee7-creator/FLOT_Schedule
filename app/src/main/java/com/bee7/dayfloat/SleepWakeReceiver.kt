package com.bee7.dayfloat

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Lightweight manifest-registered receiver for the v2.1.5 Scheduled
 * Sleep / Auto-Wake feature (background quiet hours).
 *
 * [scheduleAlarms] arms two one-shot daily alarms from the stored
 * schedule ([Prefs.isSleepScheduleEnabled],
 * [Prefs.getSleepMinutesFromMidnight], [Prefs.getWakeMinutesFromMidnight]):
 *
 *  - [ACTION_SLEEP] at the sleep time: forwarded to the running
 *    [OverlayService], which removes the floating window and stops all
 *    of its timers and sync work.
 *  - [ACTION_WAKE] at the wake time: forwarded to the running
 *    [OverlayService], which rebuilds the floating window.
 *
 * The receiver never touches views or notifications - it only routes to
 * the service and re-arms the alarms. When the overlay service is not
 * running (master switch off, or the system killed the process), sleep
 * and wake are no-ops and nothing is ever started in the background.
 *
 * Re-arming: AlarmManager alarms are one-shot and do not survive a
 * reboot, so after every fire both alarms are re-armed for their next
 * occurrence, and the manifest-declared system broadcasts
 * BOOT_COMPLETED / TIME_SET / TIMEZONE_CHANGED re-arm them too. Those
 * three are also the moments where a manual clock jump can move the
 * device in or out of the quiet window without either alarm firing, so
 * the current quiet-hours state is reconciled directly.
 *
 * Exact-alarm degradation: SCHEDULE_EXACT_ALARM is used when granted;
 * when it is not (Android 14+ denies it by default for new installs),
 * the same alarms are armed with [AlarmManager.setWindow] instead and
 * may fire a few minutes late. The schedule keeps working either way.
 */
class SleepWakeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_SLEEP -> {
                forwardToService(context, OverlayService.ACTION_SLEEP, "sleep")
                scheduleAlarms(context)
            }

            ACTION_WAKE -> {
                forwardToService(context, OverlayService.ACTION_WAKE, "wake")
                scheduleAlarms(context)
            }

            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED -> {
                Log.d(TAG, "Re-arming sleep/wake alarms after ${intent.action}")
                scheduleAlarms(context)
                reconcileQuietHours(context)
            }
        }
    }

    companion object {
        private const val TAG = "DayFloat"

        /** Receiver-side actions; forwarded to the service as its own actions. */
        const val ACTION_SLEEP = "com.bee7.dayfloat.action.SLEEP"
        const val ACTION_WAKE = "com.bee7.dayfloat.action.WAKE"

        private const val REQUEST_CODE_SLEEP = 2001
        private const val REQUEST_CODE_WAKE = 2002

        /** Fallback window for degraded (non-exact) alarms, in millis. */
        private const val INEXACT_WINDOW_MS = 10 * 60_000L

        private const val MINUTES_PER_DAY = 24 * 60

        /**
         * Arms (or re-arms) both daily alarms from the stored schedule;
         * cancels both when the schedule is disabled. Safe to call any
         * time - each call overwrites the pending intents.
         */
        fun scheduleAlarms(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            if (!Prefs.isSleepScheduleEnabled(context)) {
                cancelAlarms(context)
                return
            }
            val now = Calendar.getInstance()
            armAlarm(
                context,
                am,
                ACTION_SLEEP,
                REQUEST_CODE_SLEEP,
                nextOccurrence(Prefs.getSleepMinutesFromMidnight(context), now)
            )
            armAlarm(
                context,
                am,
                ACTION_WAKE,
                REQUEST_CODE_WAKE,
                nextOccurrence(Prefs.getWakeMinutesFromMidnight(context), now)
            )
        }

        /** Cancels both pending alarms (used when the schedule is disabled). */
        fun cancelAlarms(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(pendingBroadcast(context, ACTION_SLEEP, REQUEST_CODE_SLEEP))
            am.cancel(pendingBroadcast(context, ACTION_WAKE, REQUEST_CODE_WAKE))
        }

        /**
         * Applies the current quiet-window state right away. Called from
         * the settings screen after every schedule change and after the
         * re-arm broadcasts: a manual clock jump can move the device in
         * or out of the window without either daily alarm firing, so the
         * running overlay is slept or woken directly. Does nothing when
         * the overlay service is not running.
         */
        fun reconcileQuietHours(context: Context) {
            if (!OverlayService.isRunning) return
            if (isQuietTimeNow(context)) {
                if (!OverlayService.isSleeping) {
                    forwardToService(context, OverlayService.ACTION_SLEEP, "sleep (clock jump)")
                }
            } else if (OverlayService.isSleeping) {
                forwardToService(context, OverlayService.ACTION_WAKE, "wake (clock jump)")
            }
        }

        /** True when the device is inside the configured quiet window right now. */
        fun isQuietTimeNow(context: Context): Boolean {
            if (!Prefs.isSleepScheduleEnabled(context)) return false
            val now = Calendar.getInstance()
            val minuteOfDay = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
            return isInsideQuietWindow(
                minuteOfDay,
                Prefs.getSleepMinutesFromMidnight(context),
                Prefs.getWakeMinutesFromMidnight(context)
            )
        }

        /**
         * Window membership for minutes-from-midnight values: the quiet
         * window is [sleep, wake). A cross-midnight window (sleep > wake,
         * e.g. 23:30 to 06:30) wraps around midnight; equal values mean a
         * zero-length window (never quiet).
         */
        fun isInsideQuietWindow(minuteOfDay: Int, sleepMinutes: Int, wakeMinutes: Int): Boolean =
            when {
                sleepMinutes == wakeMinutes -> false
                sleepMinutes < wakeMinutes ->
                    minuteOfDay >= sleepMinutes && minuteOfDay < wakeMinutes
                else ->
                    minuteOfDay >= sleepMinutes || minuteOfDay < wakeMinutes
            }

        /**
         * The next wall-clock occurrence of minutes-from-midnight after
         * [now]: today if the time has not passed yet, otherwise tomorrow.
         */
        private fun nextOccurrence(minutesFromMidnight: Int, now: Calendar): Long {
            val clamped = minutesFromMidnight.coerceIn(0, MINUTES_PER_DAY - 1)
            val cal = (now.clone() as Calendar).apply {
                set(Calendar.HOUR_OF_DAY, clamped / 60)
                set(Calendar.MINUTE, clamped % 60)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            if (!cal.after(now)) cal.add(Calendar.DAY_OF_YEAR, 1)
            return cal.timeInMillis
        }

        private fun armAlarm(
            context: Context,
            am: AlarmManager,
            action: String,
            requestCode: Int,
            triggerAtMillis: Long
        ) {
            val pi = pendingBroadcast(context, action, requestCode)
            val exactAllowed = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
            if (exactAllowed) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
                Log.d(TAG, "$action alarm armed (exact) at ${formatTime(triggerAtMillis)}")
            } else {
                am.setWindow(AlarmManager.RTC_WAKEUP, triggerAtMillis, INEXACT_WINDOW_MS, pi)
                Log.d(
                    TAG,
                    "$action alarm armed (windowed, exact alarms not granted) around " +
                        formatTime(triggerAtMillis)
                )
            }
        }

        private fun pendingBroadcast(context: Context, action: String, requestCode: Int): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                requestCode,
                Intent(context, SleepWakeReceiver::class.java).setAction(action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

        /**
         * Routes a quiet-hours action to the already-running overlay
         * service with a plain startService call: the process holds a
         * running foreground service, so it is never in the background
         * state and no background foreground-service start is needed.
         */
        private fun forwardToService(context: Context, serviceAction: String, what: String) {
            if (!OverlayService.isRunning) {
                Log.d(TAG, "Quiet-hours $what skipped: overlay service is not running")
                return
            }
            try {
                context.startService(
                    Intent(context, OverlayService::class.java).setAction(serviceAction)
                )
                Log.d(TAG, "Quiet-hours $what forwarded to OverlayService")
            } catch (t: Throwable) {
                Log.w(TAG, "Could not forward quiet-hours $what to OverlayService", t)
            }
        }

        private fun formatTime(millis: Long): String =
            SimpleDateFormat("HH:mm", Locale.US).format(Date(millis))
    }
}
