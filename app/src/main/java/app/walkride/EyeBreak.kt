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
    /** Alarm rang for a break; waiting for the user to press "Start break". */
    const val PHASE_DUE_BREAK = 3
    /** Alarm rang at the end of a break; waiting for "Back to work". */
    const val PHASE_DUE_WORK = 4

    fun waiting(ctx: Context) = phase(ctx) == PHASE_DUE_BREAK || phase(ctx) == PHASE_DUE_WORK

    private fun p(ctx: Context) = ctx.getSharedPreferences("eyes", Context.MODE_PRIVATE)
    // New key so the default becomes 40 minutes for everyone.
    fun workMin(ctx: Context) = p(ctx).getInt("work_minutes", 40)
    fun setWorkMin(ctx: Context, v: Int) = p(ctx).edit().putInt("work_minutes", v).apply()

    /** Chosen alarm sound (content URI), or null for the phone's default alarm sound. */
    fun soundUri(ctx: Context): String? = p(ctx).getString("sound_uri", null)
    fun setSoundUri(ctx: Context, v: String?) = p(ctx).edit().putString("sound_uri", v).apply()
    fun phase(ctx: Context) = p(ctx).getInt("phase", PHASE_OFF)
    fun phaseEnd(ctx: Context) = p(ctx).getLong("phase_end", 0L)
    fun cycles(ctx: Context) = p(ctx).getInt("cycles", 0)

    private fun setPhase(ctx: Context, phase: Int, end: Long, cycles: Int) =
        p(ctx).edit().also { if (phase != PHASE_WORK || cycles == 0 && end == 0L) it.putBoolean("snoozed", false) }.putInt("phase", phase).putLong("phase_end", end).putInt("cycles", cycles).apply()

    fun ensureChannel(ctx: Context) {
        ctx.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            android.app.NotificationChannel(CH_EYES, "Eye breaks", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    fun start(ctx: Context) {
        val end = System.currentTimeMillis() + workMin(ctx) * 60_000L
        setPhase(ctx, PHASE_WORK, end, 0)
        p(ctx).edit().putBoolean("snoozed", false).apply()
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

    /** Called when a timed phase ends: ring and wait for the user's confirmation. */
    fun advance(ctx: Context) {
        when (phase(ctx)) {
            PHASE_WORK -> {
                p(ctx).edit().putBoolean("snoozed", false).apply()
                setPhase(ctx, PHASE_DUE_BREAK, System.currentTimeMillis(), cycles(ctx))
                notify(ctx, "Time for an eye break", "Press \"Start break\" when you leave the screen. The $BREAK_MIN-minute timer starts then.", KIND_BREAK_DUE)
            }
            PHASE_BREAK -> {
                setPhase(ctx, PHASE_DUE_WORK, System.currentTimeMillis(), cycles(ctx))
                notify(ctx, "Break over", "Press \"Back to work\" when you're back. The ${workMin(ctx)}-minute timer starts then.", KIND_WORK_DUE)
            }
        }
    }

    /** User confirmed the break: silence and start the 5-minute break timer. */
    fun confirmBreak(ctx: Context) {
        if (phase(ctx) == PHASE_OFF) return
        val end = System.currentTimeMillis() + BREAK_MIN * 60_000L
        setPhase(ctx, PHASE_BREAK, end, cycles(ctx))
        scheduleAlarm(ctx, end)
        ctx.getSystemService(NotificationManager::class.java)?.cancel(ID_EYES)
    }

    /** User is back: silence and start the next work period. */
    fun confirmWork(ctx: Context) {
        if (phase(ctx) == PHASE_OFF) return
        val end = System.currentTimeMillis() + workMin(ctx) * 60_000L
        setPhase(ctx, PHASE_WORK, end, cycles(ctx) + 1)
        scheduleAlarm(ctx, end)
        ctx.getSystemService(NotificationManager::class.java)?.cancel(ID_EYES)
    }

    /** Postpones the current break by SNOOZE_MIN minutes; the break reminder then comes again. */
    fun snooze(ctx: Context) {
        if (phase(ctx) == PHASE_OFF) return
        val end = System.currentTimeMillis() + SNOOZE_MIN * 60_000L
        setPhase(ctx, PHASE_WORK, end, cycles(ctx))
        p(ctx).edit().putBoolean("snoozed", true).apply()
        scheduleAlarm(ctx, end)
        ctx.getSystemService(NotificationManager::class.java)?.cancel(ID_EYES)
    }

    fun snoozed(ctx: Context) = p(ctx).getBoolean("snoozed", false)

    /** After a reboot or time change: re-plan, catching up if the phase already ended. */
    fun resume(ctx: Context) {
        if (phase(ctx) == PHASE_OFF || waiting(ctx)) return
        val end = phaseEnd(ctx)
        if (end <= System.currentTimeMillis()) advance(ctx) else scheduleAlarm(ctx, end)
    }

    const val KIND_TEST = 0
    const val KIND_BREAK_DUE = 1
    const val KIND_WORK_DUE = 2

    private fun notify(ctx: Context, title: String, text: String, kind: Int) {
        // Ring like an alarm clock; fall back to a normal pop-up if Android refuses.
        if (AlarmRingService.ring(ctx, title, text, kind)) return
        val snooze = kind == KIND_BREAK_DUE
        ensureChannel(ctx)
        val open = PendingIntent.getActivity(
            ctx, 21, Intent(ctx, MainActivity::class.java).putExtra("tab", 3),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getBroadcast(
            ctx, 22, Intent(ctx, EyeBreakReceiver::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = NotificationCompat.Builder(ctx, CH_EYES)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(open)
        if (snooze) {
            val sn = PendingIntent.getBroadcast(
                ctx, 23, Intent(ctx, EyeBreakReceiver::class.java).setAction(ACTION_SNOOZE),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            b.addAction(R.drawable.ic_stat, "Snooze $SNOOZE_MIN min", sn)
        }
        val confirm = if (kind == KIND_BREAK_DUE) ACTION_CONFIRM_BREAK else ACTION_CONFIRM_WORK
        b.addAction(R.drawable.ic_stat, if (kind == KIND_BREAK_DUE) "Start break" else "Back to work",
            PendingIntent.getBroadcast(ctx, 24, Intent(ctx, EyeBreakReceiver::class.java).setAction(confirm),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        b.setAutoCancel(false).setOngoing(true)
        b.addAction(R.drawable.ic_stat, "Stop eye breaks", stop)
        val n = b.build()
        try {
            ctx.getSystemService(NotificationManager::class.java)?.notify(ID_EYES, n)
        } catch (e: SecurityException) { }
    }

    const val ACTION_STOP = "app.walkride.EYES_STOP"
    const val ACTION_SNOOZE = "app.walkride.EYES_SNOOZE"
    const val ACTION_CONFIRM_BREAK = "app.walkride.EYES_CONFIRM_BREAK"
    const val ACTION_CONFIRM_WORK = "app.walkride.EYES_CONFIRM_WORK"
    const val SNOOZE_MIN = 5
}

class EyeBreakReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            AlarmRingService.ACTION_SILENCE -> AlarmRingService.silence(ctx)
            EyeBreak.ACTION_STOP -> { AlarmRingService.silence(ctx); EyeBreak.stop(ctx) }
            EyeBreak.ACTION_SNOOZE -> { AlarmRingService.silence(ctx); EyeBreak.snooze(ctx) }
            EyeBreak.ACTION_CONFIRM_BREAK -> { AlarmRingService.silence(ctx); EyeBreak.confirmBreak(ctx) }
            EyeBreak.ACTION_CONFIRM_WORK -> { AlarmRingService.silence(ctx); EyeBreak.confirmWork(ctx) }
            else -> EyeBreak.advance(ctx)
        }
    }
}
