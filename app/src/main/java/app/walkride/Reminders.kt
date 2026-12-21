package app.walkride

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.concurrent.thread

/**
 * Two daily pop-up reminders:
 *  - Goal reminder: if today's goal is not met at the chosen time, shows the steps left.
 *  - Streak alert: if the goal is not met and a streak is running, warns that it will end.
 */
object Reminders {
    const val GOAL = 1
    const val STREAK = 2
    private const val EXTRA_TYPE = "type"

    fun canExact(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        return ctx.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true
    }

    fun scheduleAll(ctx: Context) {
        schedule(ctx, GOAL)
        schedule(ctx, STREAK)
    }

    private fun pending(ctx: Context, type: Int): PendingIntent =
        PendingIntent.getBroadcast(
            ctx, type,
            Intent(ctx, ReminderReceiver::class.java).putExtra(EXTRA_TYPE, type),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    fun schedule(ctx: Context, type: Int) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val pi = pending(ctx, type)
        am.cancel(pi)
        if (!Prefs.reminderOn(ctx, type)) return
        val mins = Prefs.reminderMinutes(ctx, type)
        var t = LocalDate.now().atTime(mins / 60, mins % 60)
        if (!t.isAfter(LocalDateTime.now())) t = t.plusDays(1)
        val ms = t.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        try {
            if (canExact(ctx)) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, ms, pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, ms, pi)
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, ms, pi)
        }
    }

    /** Shows the reminder if it applies right now. force = true shows a sample (for testing). */
    fun fire(ctx: Context, type: Int, force: Boolean = false) {
        val goal = Prefs.goal(ctx)
        val steps = Db.get(ctx).stepsOn(LocalDate.now())
        val left = (goal - steps).coerceAtLeast(0)
        if (left == 0L && !force) return
        val leftKm = Fmt.km(Prefs.stepsToM(ctx, left))
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        Notif.ensureChannels(ctx)
        try {
            when (type) {
                GOAL -> nm.notify(
                    Notif.ID_GOAL_REMINDER,
                    Notif.reminder(
                        ctx, Notif.CH_GOAL_REMINDER,
                        "${Fmt.int(left)} steps left today",
                        "You have ${Fmt.int(steps)} of ${Fmt.int(goal.toLong())} steps. About $leftKm km to go."
                    )
                )
                STREAK -> {
                    val s = Streak.compute(ctx)
                    if ((s.current == 0 || s.todayMet) && !force) return
                    nm.notify(
                        Notif.ID_STREAK_ALERT,
                        Notif.reminder(
                            ctx, Notif.CH_STREAK_ALERT,
                            "Your ${s.current}-day streak ends tonight",
                            "Walk ${Fmt.int(left)} more steps (about $leftKm km) before midnight to keep it."
                        )
                    )
                }
            }
        } catch (e: SecurityException) {
            // Notifications permission not granted.
        }
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val type = intent.getIntExtra("type", 0)
        val result = goAsync()
        thread {
            try {
                // Catch up from the step counter first so "steps left" is current.
                SensorRead.readBlocking(ctx, 3_000)?.let { StepRecorder.record(ctx, it) }
                if (type == Reminders.GOAL || type == Reminders.STREAK) Reminders.fire(ctx, type)
            } catch (e: Exception) {
            } finally {
                if (type != 0) Reminders.schedule(ctx, type)
                result.finish()
            }
        }
    }
}

/** Re-plans reminders after a time change or when exact-alarm access changes. */
class ReminderRescheduler : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        Reminders.scheduleAll(ctx)
        EyeBreak.resume(ctx)
    }
}
