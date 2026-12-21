package app.walkride

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object Perms {
    fun hasActivity(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 29 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACTIVITY_RECOGNITION) ==
            PackageManager.PERMISSION_GRANTED

    fun hasLocation(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    fun hasNotifications(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    fun hasStepSensor(ctx: Context): Boolean =
        ctx.getSystemService(SensorManager::class.java)?.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) != null
}

/**
 * Turns the phone's cumulative step counter (steps since boot) into per-day totals.
 * Only the difference since the last reading is ever added, so a counter reset
 * (reboot) can never lower a day's saved total.
 */
object StepRecorder {
    private const val STALE_TOLERANCE = 500L

    fun record(ctx: Context, counter: Long) = synchronized(this) {
        val db = Db.get(ctx)
        val boot = bootCount(ctx)
        val lastC = db.getState("last_counter")?.toLongOrNull()
        val lastB = db.getState("last_boot")?.toIntOrNull()
        val rebooted = lastB != null && boot != -1 && lastB != boot
        var delta: Long
        var accept = true
        when {
            lastC == null -> delta = 0L                       // first reading: baseline only
            rebooted -> delta = counter                        // counter restarted at boot
            counter >= lastC -> delta = counter - lastC
            counter < lastC - STALE_TOLERANCE -> delta = counter // sensor reset without reboot
            else -> { delta = 0L; accept = false }             // slightly older reading arrived late
        }
        if (!accept) return@synchronized
        if (delta > 200_000) delta = 0L                        // implausible jump: rebase only
        val w = db.writableDatabase
        w.beginTransaction()
        try {
            if (delta > 0) {
                val now = java.time.LocalDateTime.now()
                db.addSteps(w, now.toLocalDate().toString(), delta)
                db.addHourly(w, now.toLocalDate().toString(), now.hour, delta)
            }
            db.setState(w, "last_counter", counter.toString())
            db.setState(w, "last_boot", boot.toString())
            db.setState(w, "last_update", System.currentTimeMillis().toString())
            w.setTransactionSuccessful()
        } finally {
            w.endTransaction()
        }
    }

    private fun bootCount(ctx: Context): Int =
        try { Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT) } catch (e: Exception) { -1 }
}

/** Reads the step counter once, waiting up to timeoutMs. Must not run on the main thread. */
object SensorRead {
    fun readBlocking(ctx: Context, timeoutMs: Long): Long? {
        if (!Perms.hasActivity(ctx)) return null
        val sm = ctx.getSystemService(SensorManager::class.java) ?: return null
        val sensor = sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) ?: return null
        val latch = CountDownLatch(1)
        var value: Long? = null
        val thread = HandlerThread("step-read").apply { start() }
        val listener = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                value = e.values[0].toLong()
                latch.countDown()
            }
            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }
        sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL, Handler(thread.looper))
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        sm.unregisterListener(listener)
        thread.quitSafely()
        return value
    }
}

object Notif {
    const val CH_STEPS = "steps"
    const val CH_RIDE = "ride"
    const val ID_STEPS = 1
    const val ID_RIDE = 2
    const val CH_GOAL_REMINDER = "goal_reminder"
    const val CH_STREAK_ALERT = "streak_alert"
    const val ID_GOAL_REMINDER = 3
    const val ID_STREAK_ALERT = 4
    const val CH_BACKUP = "backup"
    const val ID_BACKUP = 5

    fun reminder(ctx: Context, channel: String, title: String, text: String): Notification =
        NotificationCompat.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(openApp(ctx))
            .build()

    fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel(CH_STEPS, "Step counting", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_RIDE, "Ride in progress", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_GOAL_REMINDER, "Goal reminder", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CH_STREAK_ALERT, "Streak alert", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CH_BACKUP, "Backup", NotificationManager.IMPORTANCE_HIGH))
    }

    private fun openApp(ctx: Context): PendingIntent =
        PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    fun steps(ctx: Context, steps: Long): Notification =
        NotificationCompat.Builder(ctx, CH_STEPS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Counting steps")
            .setContentText("Today: ${Fmt.int(steps)} steps")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(openApp(ctx))
            .build()

    fun ride(ctx: Context, text: String): Notification =
        NotificationCompat.Builder(ctx, CH_RIDE)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Ride in progress")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(openApp(ctx))
            .build()
}

/** Foreground service that keeps listening to the step counter. */
class StepService : Service(), SensorEventListener {
    private var registered = false
    private var latest: Long = -1
    private var lastWrite = 0L
    private var lastNotify = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val flushTask = object : Runnable {
        override fun run() {
            flush()
            handler.postDelayed(this, 60_000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Notif.ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Perms.hasActivity(this) || !Perms.hasStepSensor(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        val today = Db.get(this).stepsOn(LocalDate.now())
        try {
            ServiceCompat.startForeground(
                this, Notif.ID_STEPS, Notif.steps(this, today),
                if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH else 0
            )
        } catch (e: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        if (!registered) {
            val sm = getSystemService(SensorManager::class.java)
            val sensor = sm?.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
            if (sm != null && sensor != null) {
                registered = sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL)
            }
            handler.removeCallbacks(flushTask)
            handler.postDelayed(flushTask, 60_000)
        }
        StepWorker.schedule(this)
        return START_STICKY
    }

    override fun onSensorChanged(e: SensorEvent) {
        latest = e.values[0].toLong()
        if (System.currentTimeMillis() - lastWrite >= 5_000) flush()
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    private fun flush() {
        if (latest < 0) return
        StepRecorder.record(this, latest)
        lastWrite = System.currentTimeMillis()
        if (lastWrite - lastNotify >= 30_000) {
            lastNotify = lastWrite
            val nm = getSystemService(NotificationManager::class.java)
            try {
                nm?.notify(Notif.ID_STEPS, Notif.steps(this, Db.get(this).stepsOn(LocalDate.now())))
            } catch (e: SecurityException) { }
        }
    }

    override fun onDestroy() {
        flush()
        handler.removeCallbacks(flushTask)
        if (registered) getSystemService(SensorManager::class.java)?.unregisterListener(this)
        registered = false
        running = false
        super.onDestroy()
    }

    companion object {
        @Volatile var running = false
    }
}

/** Backup: every 15 minutes, catch up from the hardware counter and restart the service if needed. */
class StepWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val ctx = applicationContext
        if (Perms.hasActivity(ctx)) {
            SensorRead.readBlocking(ctx, 10_000)?.let { StepRecorder.record(ctx, it) }
            if (!StepService.running) Starter.startStepService(ctx)
        }
        return Result.success()
    }

    companion object {
        fun schedule(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
                "step-catchup",
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<StepWorker>(15, TimeUnit.MINUTES).build()
            )
        }
    }
}

object Starter {
    fun startStepService(ctx: Context) {
        if (!Perms.hasActivity(ctx) || !Perms.hasStepSensor(ctx)) return
        try {
            ContextCompat.startForegroundService(ctx, Intent(ctx, StepService::class.java))
        } catch (e: Exception) {
            // Android may refuse a start from the background; the worker will try again.
        }
    }

    fun startAll(ctx: Context) {
        startStepService(ctx)
        StepWorker.schedule(ctx)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        Starter.startAll(ctx)
        Reminders.scheduleAll(ctx)
        EyeBreak.resume(ctx)
        BackupWorker.schedule(ctx)
    }
}
