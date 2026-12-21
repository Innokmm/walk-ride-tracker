package app.walkride

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Rings like an alarm clock (alarm sound, looping, with vibration) until the user
 * taps Dismiss / Snooze / Stop, opens the app, or 3 minutes pass.
 */
class AlarmRingService : Service() {
    private var player: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private val handler = Handler(Looper.getMainLooper())
    private val timeout = Runnable { stopRinging(keepNotification = true) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_SILENCE) {
            stopRinging()
            return START_NOT_STICKY
        }
        val title = intent?.getStringExtra("title") ?: "Eye break"
        val text = intent?.getStringExtra("text") ?: ""
        val kind = intent?.getIntExtra("kind", EyeBreak.KIND_TEST) ?: EyeBreak.KIND_TEST
        ensureChannel(this)
        try {
            ServiceCompat.startForeground(
                this, ID_RING, buildNotification(this, title, text, kind),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
            )
        } catch (e: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        ringing = true
        startSound()
        startVibration()
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, MAX_RING_MS)
        return START_NOT_STICKY
    }

    private fun startSound() {
        if (player != null) return
        val chosen = EyeBreak.soundUri(this)?.let { android.net.Uri.parse(it) }
        val fallback = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        for (uri in listOfNotNull(chosen, fallback)) {
            if (tryPlay(uri)) return
        }
    }

    private fun tryPlay(uri: android.net.Uri): Boolean {
        return try {
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(this@AlarmRingService, uri)
                isLooping = true
                prepare()
                start()
            }
            true
        } catch (e: Exception) {
            player?.release()
            player = null
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun startVibration() {
        vibrator = if (Build.VERSION.SDK_INT >= 31) {
            getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            getSystemService(Vibrator::class.java)
        }
        val pattern = longArrayOf(0, 800, 600)
        try {
            vibrator?.vibrate(
                VibrationEffect.createWaveform(pattern, 0),
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
            )
        } catch (e: Exception) { }
    }

    private fun stopRinging(keepNotification: Boolean = false) {
        ringing = false
        handler.removeCallbacks(timeout)
        try { player?.stop() } catch (e: Exception) { }
        player?.release()
        player = null
        try { vibrator?.cancel() } catch (e: Exception) { }
        ServiceCompat.stopForeground(
            this,
            if (keepNotification) ServiceCompat.STOP_FOREGROUND_DETACH else ServiceCompat.STOP_FOREGROUND_REMOVE
        )
        stopSelf()
    }

    override fun onDestroy() {
        ringing = false
        handler.removeCallbacks(timeout)
        try { player?.stop() } catch (e: Exception) { }
        player?.release()
        player = null
        try { vibrator?.cancel() } catch (e: Exception) { }
        super.onDestroy()
    }

    companion object {
        @Volatile var ringing = false
        const val CH_RING = "eye_alarm"
        const val ID_RING = 7
        const val ACTION_SILENCE = "app.walkride.SILENCE"
        private const val MAX_RING_MS = 3 * 60_000L

        fun ensureChannel(ctx: Context) {
            val ch = NotificationChannel(CH_RING, "Eye break alarm", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null) // the service plays the alarm sound itself
                enableVibration(false)
            }
            ctx.getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }

        private fun buildNotification(ctx: Context, title: String, text: String, kind: Int) =
            NotificationCompat.Builder(ctx, CH_RING)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setOngoing(true)
                .setContentIntent(
                    PendingIntent.getActivity(
                        ctx, 30, Intent(ctx, MainActivity::class.java).putExtra("tab", 3),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                )
                .apply {
                    when (kind) {
                        EyeBreak.KIND_BREAK_DUE -> {
                            addAction(R.drawable.ic_stat, "Start break", action(ctx, 34, EyeBreak.ACTION_CONFIRM_BREAK))
                            addAction(R.drawable.ic_stat, "Snooze ${EyeBreak.SNOOZE_MIN} min", action(ctx, 32, EyeBreak.ACTION_SNOOZE))
                            addAction(R.drawable.ic_stat, "Stop", action(ctx, 33, EyeBreak.ACTION_STOP))
                        }
                        EyeBreak.KIND_WORK_DUE -> {
                            addAction(R.drawable.ic_stat, "Back to work", action(ctx, 35, EyeBreak.ACTION_CONFIRM_WORK))
                            addAction(R.drawable.ic_stat, "Stop", action(ctx, 33, EyeBreak.ACTION_STOP))
                        }
                        else -> addAction(R.drawable.ic_stat, "OK", action(ctx, 31, ACTION_SILENCE))
                    }
                }
                .build()

        private fun action(ctx: Context, req: Int, act: String) =
            PendingIntent.getBroadcast(
                ctx, req, Intent(ctx, EyeBreakReceiver::class.java).setAction(act),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

        /** Starts ringing. Returns false if Android refused to start it. */
        fun ring(ctx: Context, title: String, text: String, kind: Int): Boolean = try {
            ContextCompat.startForegroundService(
                ctx,
                Intent(ctx, AlarmRingService::class.java)
                    .putExtra("title", title).putExtra("text", text).putExtra("kind", kind)
            )
            true
        } catch (e: Exception) {
            false
        }

        fun silence(ctx: Context) {
            if (ringing) {
                try {
                    ctx.startService(Intent(ctx, AlarmRingService::class.java).setAction(ACTION_SILENCE))
                } catch (e: Exception) { }
            }
            ctx.getSystemService(NotificationManager::class.java)?.cancel(ID_RING)
        }
    }
}
