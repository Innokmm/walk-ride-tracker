package app.walkride

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * GPS ride recorder. The active ride (start time and distance so far) is kept in the
 * database, so a ride can still be stopped and saved if Android kills the app.
 */
class RideService : Service(), LocationListener {
    private var last: Location? = null
    private var lastSave = 0L
    private var lastNotify = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Notif.ensureChannels(this)
        val db = Db.get(this)
        if (intent?.action == ACTION_STOP) {
            finishRide(this)
            stopEverything()
            return START_NOT_STICKY
        }
        val existingStart = db.getState(K_START)?.toLongOrNull()
        if (intent?.action == ACTION_START && existingStart == null) {
            db.setState(K_START, System.currentTimeMillis().toString())
            db.setState(K_DIST, "0")
        } else if (existingStart == null) {
            // Restarted by the system with no active ride.
            stopSelf()
            return START_NOT_STICKY
        }
        startMs = db.getState(K_START)?.toLongOrNull() ?: System.currentTimeMillis()
        distanceM = db.getState(K_DIST)?.toDoubleOrNull() ?: 0.0

        if (!Perms.hasLocation(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            ServiceCompat.startForeground(
                this, Notif.ID_RIDE, Notif.ride(this, rideText()),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
            )
        } catch (e: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!running) {
            try {
                val lm = getSystemService(LocationManager::class.java)
                lm?.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
                running = true
            } catch (e: SecurityException) {
                stopEverything()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onLocationChanged(loc: Location) {
        gpsFix = true
        if (loc.hasAccuracy() && loc.accuracy > MAX_ACCURACY_M) return
        val prev = last
        if (prev == null) {
            last = loc
            return
        }
        val d = prev.distanceTo(loc)
        val dt = (loc.time - prev.time) / 1000.0
        if (dt <= 0) return
        // Ignore GPS jitter and impossible jumps.
        if (d < MIN_MOVE_M) return
        if (d / dt > MAX_SPEED_MS) {
            last = loc
            return
        }
        distanceM += d
        last = loc
        val now = System.currentTimeMillis()
        if (now - lastSave >= 5_000) {
            lastSave = now
            Db.get(this).setState(K_DIST, distanceM.toString())
        }
        if (now - lastNotify >= 10_000) {
            lastNotify = now
            try {
                getSystemService(NotificationManager::class.java)?.notify(Notif.ID_RIDE, Notif.ride(this, rideText()))
            } catch (e: SecurityException) { }
        }
    }

    @Deprecated("Required on Android versions before 10")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}

    private fun rideText(): String =
        "${Fmt.km(distanceM)} km · ${Fmt.duration((System.currentTimeMillis() - startMs) / 1000)}"

    private fun stopEverything() {
        try { getSystemService(LocationManager::class.java)?.removeUpdates(this) } catch (e: Exception) { }
        running = false
        gpsFix = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (running) {
            Db.get(this).setState(K_DIST, distanceM.toString())
            try { getSystemService(LocationManager::class.java)?.removeUpdates(this) } catch (e: Exception) { }
        }
        running = false
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "app.walkride.START_RIDE"
        const val ACTION_STOP = "app.walkride.STOP_RIDE"
        private const val K_START = "ride_start"
        private const val K_DIST = "ride_dist"
        private const val MAX_ACCURACY_M = 25f
        private const val MIN_MOVE_M = 5f
        private const val MAX_SPEED_MS = 25.0 // 90 km/h

        @Volatile var running = false
        @Volatile var gpsFix = false
        @Volatile var startMs = 0L
        @Volatile var distanceM = 0.0

        fun isActive(ctx: Context): Boolean = Db.get(ctx).getState(K_START) != null

        fun activeStart(ctx: Context): Long? = Db.get(ctx).getState(K_START)?.toLongOrNull()

        fun activeDistance(ctx: Context): Double =
            if (running) distanceM else Db.get(ctx).getState(K_DIST)?.toDoubleOrNull() ?: 0.0

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, RideService::class.java).setAction(ACTION_START))
        }

        fun stop(ctx: Context) {
            if (running) {
                ctx.startService(Intent(ctx, RideService::class.java).setAction(ACTION_STOP))
            } else {
                finishRide(ctx)
            }
        }

        /** Saves the active ride (if any) and clears it. */
        fun finishRide(ctx: Context) {
            val db = Db.get(ctx)
            val start = db.getState(K_START)?.toLongOrNull() ?: return
            val dist = if (running) distanceM else db.getState(K_DIST)?.toDoubleOrNull() ?: 0.0
            val end = System.currentTimeMillis()
            if (end - start >= 10_000) db.addRide(start, end, dist)
            db.clearState(K_START)
            db.clearState(K_DIST)
            distanceM = 0.0
        }
    }
}
