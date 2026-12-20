package app.walkride

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.time.LocalDate

data class Ride(val id: Long, val startMs: Long, val endMs: Long, val distanceM: Double) {
    val durationS: Long get() = ((endMs - startMs) / 1000).coerceAtLeast(0)
    val avgKmh: Double get() = if (durationS > 0) distanceM / durationS * 3.6 else 0.0
}

/** Local SQLite storage. Nothing leaves the phone except through CSV export. */
class Db private constructor(ctx: Context) : SQLiteOpenHelper(ctx, "walkride.db", null, 2) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE steps(day TEXT PRIMARY KEY, steps INTEGER NOT NULL)")
        db.execSQL(
            "CREATE TABLE rides(id INTEGER PRIMARY KEY AUTOINCREMENT, start_ms INTEGER NOT NULL, " +
                "end_ms INTEGER NOT NULL, distance_m REAL NOT NULL)"
        )
        db.execSQL("CREATE TABLE state(k TEXT PRIMARY KEY, v TEXT NOT NULL)")
        createHourly(db)
    }

    private fun createHourly(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS steps_hourly(day TEXT NOT NULL, hour INTEGER NOT NULL, " +
                "steps INTEGER NOT NULL, PRIMARY KEY(day, hour))"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createHourly(db)
    }

    fun addHourly(db: SQLiteDatabase, day: String, hour: Int, n: Long) {
        db.execSQL("INSERT OR IGNORE INTO steps_hourly(day,hour,steps) VALUES(?,?,0)", arrayOf<Any>(day, hour))
        db.execSQL("UPDATE steps_hourly SET steps=steps+? WHERE day=? AND hour=?", arrayOf<Any>(n, day, hour))
    }

    fun mergeHourlyMax(day: LocalDate, hour: Int, n: Long) {
        val w = writableDatabase
        w.execSQL("INSERT OR IGNORE INTO steps_hourly(day,hour,steps) VALUES(?,?,0)", arrayOf<Any>(day.toString(), hour))
        w.execSQL("UPDATE steps_hourly SET steps=MAX(steps,?) WHERE day=? AND hour=?", arrayOf<Any>(n, day.toString(), hour))
    }

    /** Steps for each hour 0..23 of a day (zeros where nothing was recorded). */
    fun hourlyOn(day: LocalDate): LongArray {
        val out = LongArray(24)
        readableDatabase.rawQuery("SELECT hour, steps FROM steps_hourly WHERE day=?", arrayOf(day.toString())).use {
            while (it.moveToNext()) {
                val h = it.getInt(0)
                if (h in 0..23) out[h] = it.getLong(1)
            }
        }
        return out
    }

    fun getState(k: String): String? =
        readableDatabase.rawQuery("SELECT v FROM state WHERE k=?", arrayOf(k)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    fun setState(db: SQLiteDatabase, k: String, v: String) {
        db.execSQL("INSERT OR REPLACE INTO state(k,v) VALUES(?,?)", arrayOf<Any>(k, v))
    }

    fun setState(k: String, v: String) = setState(writableDatabase, k, v)

    fun clearState(k: String) {
        writableDatabase.execSQL("DELETE FROM state WHERE k=?", arrayOf<Any>(k))
    }

    fun addSteps(db: SQLiteDatabase, day: String, n: Long) {
        db.execSQL("INSERT OR IGNORE INTO steps(day,steps) VALUES(?,0)", arrayOf<Any>(day))
        db.execSQL("UPDATE steps SET steps=steps+? WHERE day=?", arrayOf<Any>(n, day))
    }

    /** Keeps the larger of the saved and imported totals, so nothing is counted twice. */
    fun mergeStepsMax(day: LocalDate, n: Long): Boolean {
        val before = stepsOn(day)
        if (n <= before) return false
        val w = writableDatabase
        w.execSQL("INSERT OR IGNORE INTO steps(day,steps) VALUES(?,0)", arrayOf<Any>(day.toString()))
        w.execSQL("UPDATE steps SET steps=? WHERE day=?", arrayOf<Any>(n, day.toString()))
        return true
    }

    fun stepsOn(day: LocalDate): Long =
        readableDatabase.rawQuery("SELECT steps FROM steps WHERE day=?", arrayOf(day.toString())).use {
            if (it.moveToFirst()) it.getLong(0) else 0L
        }

    /** Steps per day for days in [from, toExcl). */
    fun stepsBetween(from: LocalDate, toExcl: LocalDate): Map<LocalDate, Long> {
        val out = HashMap<LocalDate, Long>()
        readableDatabase.rawQuery(
            "SELECT day, steps FROM steps WHERE day>=? AND day<?",
            arrayOf(from.toString(), toExcl.toString())
        ).use {
            while (it.moveToNext()) out[LocalDate.parse(it.getString(0))] = it.getLong(1)
        }
        return out
    }

    fun allSteps(): List<Pair<String, Long>> {
        val out = ArrayList<Pair<String, Long>>()
        readableDatabase.rawQuery("SELECT day, steps FROM steps ORDER BY day", null).use {
            while (it.moveToNext()) out.add(it.getString(0) to it.getLong(1))
        }
        return out
    }

    fun addRide(startMs: Long, endMs: Long, distanceM: Double) {
        writableDatabase.execSQL(
            "INSERT INTO rides(start_ms,end_ms,distance_m) VALUES(?,?,?)",
            arrayOf<Any>(startMs, endMs, distanceM)
        )
    }

    /** Rides that started in [fromMs, toMs). */
    fun rides(fromMs: Long, toMs: Long): List<Ride> {
        val out = ArrayList<Ride>()
        readableDatabase.rawQuery(
            "SELECT id,start_ms,end_ms,distance_m FROM rides WHERE start_ms>=? AND start_ms<? ORDER BY start_ms",
            arrayOf(fromMs.toString(), toMs.toString())
        ).use {
            while (it.moveToNext()) out.add(Ride(it.getLong(0), it.getLong(1), it.getLong(2), it.getDouble(3)))
        }
        return out
    }

    fun allRides(): List<Ride> = rides(0, Long.MAX_VALUE)

    /** Adds a restored ride unless one with the same start time already exists. */
    fun addRideIfMissing(startMs: Long, endMs: Long, distanceM: Double): Boolean {
        val exists = readableDatabase.rawQuery("SELECT 1 FROM rides WHERE start_ms=?", arrayOf(startMs.toString())).use { it.moveToFirst() }
        if (exists) return false
        addRide(startMs, endMs, distanceM)
        return true
    }

    /** All hourly rows as (day, hour, steps). */
    fun allHourly(): List<Triple<String, Int, Long>> {
        val out = ArrayList<Triple<String, Int, Long>>()
        readableDatabase.rawQuery("SELECT day, hour, steps FROM steps_hourly WHERE steps>0 ORDER BY day, hour", null).use {
            while (it.moveToNext()) out.add(Triple(it.getString(0), it.getInt(1), it.getLong(2)))
        }
        return out
    }

    companion object {
        @Volatile private var inst: Db? = null
        fun get(ctx: Context): Db =
            inst ?: synchronized(this) { inst ?: Db(ctx.applicationContext).also { inst = it } }
    }
}
