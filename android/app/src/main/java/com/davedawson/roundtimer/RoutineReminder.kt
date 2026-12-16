package com.davedawson.roundtimer

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Flexibility and workout reminders. The page hands over a JSON list; each item has
 * "days" (0 = Sunday) or a single "date", plus time, start, last (date last done), title,
 * text and the page to open. One alarm is kept per item, set again after it fires,
 * after a restart and after an update.
 */
class RoutineReminder : BroadcastReceiver() {

    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == ACTION) {
            val slot = intent.getIntExtra("slot", -1)
            val today = LocalDate.now()
            items(ctx).getOrNull(slot)?.let { if (isFor(it, today)) notify(ctx, slot, it) }
        }
        schedule(ctx)
    }

    companion object {
        private const val ACTION = "com.davedawson.roundtimer.ROUTINE"
        private const val CHANNEL = "routine"
        private const val SLOTS = 16
        private const val BASE_ID = 200

        private fun prefs(ctx: Context) = ctx.getSharedPreferences("routine", Context.MODE_PRIVATE)

        private fun items(ctx: Context): List<JSONObject> = try {
            val a = JSONArray(prefs(ctx).getString("list", "[]"))
            (0 until minOf(a.length(), SLOTS)).map { a.getJSONObject(it) }
        } catch (e: Exception) { emptyList() }

        fun set(ctx: Context, json: String) {
            prefs(ctx).edit().putString("list", json).apply()
            val today = LocalDate.now().toString()
            val nm = ctx.getSystemService(NotificationManager::class.java)
            items(ctx).forEachIndexed { i, o -> if (o.optString("last") == today) nm.cancel(BASE_ID + i) }
            schedule(ctx)
        }

        fun test(ctx: Context) = notify(
            ctx, SLOTS,
            JSONObject().put("title", "Fight Fit reminders are working").put("text", "Tap to open your routine").put("open", "flex")
        )

        /** Is this reminder wanted on that day (right day, started, not already done)? */
        private fun isFor(o: JSONObject, d: LocalDate): Boolean {
            val day = d.toString()   // yyyy-MM-dd, so text order is date order
            if (o.optString("last") == day || day < o.optString("start")) return false
            if (o.has("date")) return o.optString("date") == day
            val days = o.optJSONArray("days") ?: return false
            return (0 until days.length()).any { days.optInt(it, -1) == d.dayOfWeek.value % 7 }
        }

        private fun next(o: JSONObject): ZonedDateTime? {
            val time = try { LocalTime.parse(o.optString("time")) } catch (e: Exception) { return null }
            val now = ZonedDateTime.now()
            for (i in 0L..400L) {
                val d = LocalDate.now().plusDays(i)
                val at = d.atTime(time).atZone(ZoneId.systemDefault())
                if (at.isAfter(now) && isFor(o, d)) return at
            }
            return null
        }

        private fun schedule(ctx: Context) {
            val am = ctx.getSystemService(AlarmManager::class.java)
            val list = items(ctx)
            for (slot in 0 until SLOTS) {
                val pi = PendingIntent.getBroadcast(
                    ctx, BASE_ID + slot,
                    Intent(ctx, RoutineReminder::class.java).setAction(ACTION).putExtra("slot", slot),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                am.cancel(pi)
                val at = list.getOrNull(slot)?.let { next(it) } ?: continue
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at.toInstant().toEpochMilli(), pi)
            }
        }

        private fun notify(ctx: Context, slot: Int, o: JSONObject) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Stretching and workout reminders", NotificationManager.IMPORTANCE_DEFAULT)
            )
            val open = PendingIntent.getActivity(
                ctx, BASE_ID + slot,
                Intent(ctx, MainActivity::class.java).putExtra("open", o.optString("open")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            nm.notify(
                BASE_ID + slot,
                Notification.Builder(ctx, CHANNEL)
                    .setContentTitle(o.optString("title"))
                    .setContentText(o.optString("text"))
                    .setStyle(Notification.BigTextStyle().bigText(o.optString("text")))
                    .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                    .setAutoCancel(true)
                    .setContentIntent(open)
                    .build()
            )
        }
    }
}
