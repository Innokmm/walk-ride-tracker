package app.walkride

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat

/**
 * Eye-break cycle, started and stopped by the user:
 * work period (chosen length) -> 5-minute break -> work period -> ... until Stop.
 * A pop-up is shown at the start of each break and at the end of each break.
 */
object EyeBreak {
    const val BREAK_MIN = 5
    val WORK_CHOICES = listOf(20, 30, 40, 50, 60, 75, 90)
    const val CH_EYES = "eye_breaks"
    private const val ID_EYES = 6
    private const val REQ_ALARM = 20

    const val PHASE_OFF = 0
    const val PHASE_WORK = 1
    const val PHASE_BREAK = 2

    private fun p(ctx: Context) = ctx.getSharedPreferences("eyes", Context.MODE_PRIVATE)
    fun workMin(ctx: Context) = p(ctx).getInt("work_min", 30)
    fun setWorkMin(ctx: Context, v: Int) = p(ctx).edit().putInt("work_min", v).apply()
    fun phase(ctx: Context) = p(ctx).getInt("phase", PHASE_OFF)
    fun phaseEnd(ctx: Context) = p(ctx).getLong("phase_end", 0L)
    fun cycles(ctx: Context) = p(ctx).getInt("cycles", 0)

    private fun setPhase(ctx: Context, phase: Int, end: Long, cycles: Int) =
        p(ctx).edit().putInt("phase", phase).putLong("phase_end", end).putInt("cycles", cycles).apply()

    fun ensureChannel(ctx: Context) {
        ctx.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            android.app.NotificationChannel(CH_EYES, "Eye breaks", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    fun start(ctx: Context) {
        val end = System.currentTimeMillis() + workMin(ctx) * 60_000L
        setPhase(ctx, PHASE_WORK, end, 0)
        ctx.getSystemService(NotificationManager::class.java)?.cancel(ID_EYES)
        scheduleAlarm(ctx, end)
    }

    fun stop(ctx: Context) {
        setPhase(ctx, PHASE_OFF, 0L, 0)
        ctx.getSystemService(AlarmManager::class.java)?.cancel(pending(ctx))
        ctx.getSystemService(NotificationManager::class.java)?.cancel(ID_EYES)
    }

    private fun pending(ctx: Context): PendingIntent =
        PendingIntent.getBroadcast(
            ctx, REQ_ALARM, Intent(ctx, EyeBreakReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun scheduleAlarm(ctx: Context, at: Long) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val pi = pending(ctx)
        try {
            if (Reminders.canExact(ctx)) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }

    /** Called when a phase ends: switch phase, show the pop-up, plan the next alarm. */
    fun advance(ctx: Context) {
        val now = System.currentTimeMillis()
        when (phase(ctx)) {
            PHASE_WORK -> {
                val end = now + BREAK_MIN * 60_000L
                setPhase(ctx, PHASE_BREAK, end, cycles(ctx))
                scheduleAlarm(ctx, end)
                notify(ctx, "Time for an eye break", "Look away from the screen for $BREAK_MIN minutes. I'll tell you when to come back.")
            }
            PHASE_BREAK -> {
                val end = now + workMin(ctx) * 60_000L
                setPhase(ctx, PHASE_WORK, end, cycles(ctx) + 1)
                scheduleAlarm(ctx, end)
                notify(ctx, "Break over", "Back to work. Next break in ${workMin(ctx)} minutes.")
            }
        }
    }

    /** After a reboot or time change: re-plan, catching up if the phase already ended. */
    fun resume(ctx: Context) {
        if (phase(ctx) == PHASE_OFF) return
        val end = phaseEnd(ctx)
        if (end <= System.currentTimeMillis()) advance(ctx) else scheduleAlarm(ctx, end)
    }

    private fun notify(ctx: Context, title: String, text: String) {
        ensureChannel(ctx)
        val open = PendingIntent.getActivity(
            ctx, 21, Intent(ctx, MainActivity::class.java).putExtra("tab", 3),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getBroadcast(
            ctx, 22, Intent(ctx, EyeBreakReceiver::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(ctx, CH_EYES)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(open)
            .addAction(R.drawable.ic_stat, "Stop eye breaks", stop)
            .build()
        try {
            ctx.getSystemService(NotificationManager::class.java)?.notify(ID_EYES, n)
        } catch (e: SecurityException) { }
    }

    const val ACTION_STOP = "app.walkride.EYES_STOP"
}

class EyeBreakReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == EyeBreak.ACTION_STOP) EyeBreak.stop(ctx) else EyeBreak.advance(ctx)
    }
}
