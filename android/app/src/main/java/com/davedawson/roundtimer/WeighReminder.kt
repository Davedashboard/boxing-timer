package com.davedawson.roundtimer

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/**
 * Weigh-in reminder. The page hands over the settings and the last weigh-in date; this
 * keeps one alarm set for the next reminder, and sets it again after a restart or update.
 */
class WeighReminder : BroadcastReceiver() {

    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == ACTION) {
            val p = prefs(ctx)
            val today = LocalDate.now().toString()
            if (p.getString("mode", "off") != "off" && p.getString("last", "") != today) notify(ctx)
            p.edit().putString("fired", today).apply()
        }
        schedule(ctx)
    }

    companion object {
        private const val ACTION = "com.davedawson.roundtimer.WEIGH"
        private const val CHANNEL = "weigh"
        private const val NOTE_ID = 44

        private fun prefs(ctx: Context) = ctx.getSharedPreferences("weigh", Context.MODE_PRIVATE)

        /** mode: "week" (day 0 = Sunday), "days" (every n days) or "off"; time "HH:mm"; last "yyyy-MM-dd" or "". */
        fun set(ctx: Context, mode: String, day: Int, n: Int, time: String, last: String) {
            prefs(ctx).edit().putString("mode", mode).putInt("day", day).putInt("n", n)
                .putString("time", time).putString("last", last).apply()
            if (last == LocalDate.now().toString())
                ctx.getSystemService(NotificationManager::class.java).cancel(NOTE_ID)
            schedule(ctx)
        }

        private fun date(s: String?): LocalDate? = try { LocalDate.parse(s ?: "") } catch (e: Exception) { null }

        private fun next(ctx: Context): ZonedDateTime? {
            val p = prefs(ctx)
            val mode = p.getString("mode", "off")
            if (mode != "week" && mode != "days") return null
            val time = try { LocalTime.parse(p.getString("time", "07:00")) } catch (e: Exception) { LocalTime.of(7, 0) }
            val last = date(p.getString("last", ""))
            // "every n days" counts from the last weigh-in or the last reminder, whichever is later
            val from = listOfNotNull(last, date(p.getString("fired", ""))).maxOrNull()
            val now = ZonedDateTime.now()
            for (i in 0L..14L) {
                val d = LocalDate.now().plusDays(i)
                val at = d.atTime(time).atZone(ZoneId.systemDefault())
                if (!at.isAfter(now) || d == last) continue
                val ok = if (mode == "week") d.dayOfWeek.value % 7 == p.getInt("day", 5)
                         else from == null || ChronoUnit.DAYS.between(from, d) >= p.getInt("n", 3)
                if (ok) return at
            }
            return null
        }

        private fun schedule(ctx: Context) {
            val am = ctx.getSystemService(AlarmManager::class.java)
            val pi = PendingIntent.getBroadcast(
                ctx, 2, Intent(ctx, WeighReminder::class.java).setAction(ACTION),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            am.cancel(pi)
            val at = next(ctx) ?: return
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at.toInstant().toEpochMilli(), pi)
        }

        private fun notify(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Weigh-in reminder", NotificationManager.IMPORTANCE_DEFAULT)
            )
            val open = PendingIntent.getActivity(
                ctx, 3,
                Intent(ctx, MainActivity::class.java).putExtra("open", "weight").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            nm.notify(
                NOTE_ID,
                Notification.Builder(ctx, CHANNEL)
                    .setContentTitle("Time to weigh in")
                    .setContentText("Tap to add today's weight")
                    .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                    .setAutoCancel(true)
                    .setContentIntent(open)
                    .build()
            )
        }
    }
}
