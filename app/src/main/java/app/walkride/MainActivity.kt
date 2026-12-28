package app.walkride

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.ComponentName
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.LocationManager
import android.media.RingtoneManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.widget.doAfterTextChanged
import androidx.health.connect.client.HealthConnectClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private val scope = MainScope()
    private lateinit var pal: Palette
    private lateinit var content: FrameLayout
    private val tabViews = ArrayList<TextView>()
    private val tabIds = listOf(0, 1, 3, 2)
    private var tab = 0
    private var importStatus = ""
    private var pageTab = -1
    private var goalDraft: String? = null
    private var heightDraft: String? = null
    private var repoDraft: String? = null
    private var tokenDraft: String? = null

    // Dashboard state
    private var dashMode = 0 // 0 day, 1 week, 2 month, 3 year
    private var dashAnchor: LocalDate = LocalDate.now()

    // Today views (refreshed every second)
    private var ring: RingView? = null
    private var walkKm: TextView? = null
    private var walkLeft: TextView? = null
    private var rideButton: TextView? = null
    private var rideLive: TextView? = null
    private var rideToday: TextView? = null
    private var todayDate: TextView? = null
    private var lastStreakKey = ""
    private var streakBox: LinearLayout? = null

    private val loc = Locale.forLanguageTag("en-NZ")
    private val tick = object : Runnable {
        override fun run() {
            if (tab == 0) refreshToday()
            if (tab == 3) refreshEyes()
            if (tab == 2 && System.currentTimeMillis() / 1000 % 2 == 0L) refreshBackupStatus()
            handler.postDelayed(this, 1000)
        }
    }

    // ---------- lifecycle ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        pal = Palette.of(this)
        setTheme(if (pal.dark) R.style.AppTheme_Dark else R.style.AppTheme_Light)
        super.onCreate(savedInstanceState)
        tab = savedInstanceState?.getInt("tab") ?: intent.getIntExtra("tab", 0).coerceIn(0, 3)
        goalDraft = savedInstanceState?.getString("goalDraft")
        heightDraft = savedInstanceState?.getString("heightDraft")
        repoDraft = savedInstanceState?.getString("repoDraft")
        Notif.ensureChannels(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pal.bg)
        }
        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(MATCH, 0, 1f))

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(pal.card)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        // Tab ids: 0 Today, 1 Dashboard, 3 Eyes, 2 Settings (shown in this order).
        tabIds.forEachIndexed { _, i ->
            val t = when (i) { 0 -> "Today"; 1 -> "Dashboard"; 3 -> "Eyes"; else -> "Settings" }
            val v = TextView(this).apply {
                text = t
                textSize = 15f
                gravity = Gravity.CENTER
                setPadding(0, dp(10), 0, dp(10))
                setOnClickListener { show(i) }
            }
            tabViews.add(v)
            bar.addView(v, LinearLayout.LayoutParams(0, WRAP, 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
        }
        root.addView(bar, LinearLayout.LayoutParams(MATCH, WRAP))
        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener { v, ins ->
                val s = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                v.setPadding(s.left, s.top, s.right, s.bottom)
                WindowInsets.CONSUMED
            }
        }
        setContentView(root)
        styleSystemBars() // must run after setContentView: the window decor exists only then
        askBasicPermissions()
        Reminders.scheduleAll(this)
        BackupWorker.schedule(this)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("tab", tab)
        goalDraft?.let { outState.putString("goalDraft", it) }
        heightDraft?.let { outState.putString("heightDraft", it) }
        repoDraft?.let { outState.putString("repoDraft", it) }
    }

    @Suppress("DEPRECATION")
    private fun styleSystemBars() {
        window.statusBarColor = pal.bg
        window.navigationBarColor = pal.card
        if (Build.VERSION.SDK_INT >= 30) {
            val flags = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (pal.dark) 0 else flags, flags)
        } else {
            var f = window.decorView.systemUiVisibility
            val light = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            f = if (pal.dark) f and light.inv() else f or light
            window.decorView.systemUiVisibility = f
        }
    }

    override fun onResume() {
        super.onResume()
        AlarmRingService.silence(this) // opening the app stops a ringing eye-break alarm
        Starter.startAll(this)
        thread {
            SensorRead.readBlocking(applicationContext, 3_000)?.let { StepRecorder.record(applicationContext, it) }
        }
        handler.removeCallbacks(tick)
        handler.post(tick)
        show(tab)
    }

    override fun onPause() {
        handler.removeCallbacks(tick)
        super.onPause()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun show(i: Int) {
        tab = i
        tabViews.forEachIndexed { j, v ->
            val sel = tabIds[j] == i
            v.setTextColor(if (sel) pal.accentStrong.takeIf { !pal.dark } ?: pal.accent else pal.sub)
            v.setTypeface(null, if (sel) Typeface.BOLD else Typeface.NORMAL)
            v.background = if (sel) rounded(pal.accentSoft, 20) else null
        }
        when (i) {
            0 -> showToday()
            1 -> showDashboard()
            3 -> showEyes()
            else -> showSettings()
        }
    }

    // ---------- Eye breaks ----------

    private var eyesPhase: TextView? = null
    private var eyesTime: TextView? = null
    private var eyesInfo: TextView? = null

    private fun showEyes() {
        val col = column()
        col.addView(header("Eye breaks"))
        val c = card()
        c.addView(label("Start a work period. When it ends, an alarm rings until you press Start break; the ${EyeBreak.BREAK_MIN}-minute break starts then. When the break ends, it rings until you press Back to work, and the next work period starts. Repeats until Stop.", 14f, pal.sub))
        eyesPhase = label("", 16f, pal.sub).apply { gravity = Gravity.CENTER; setPadding(0, dp(16), 0, 0) }
        c.addView(eyesPhase)
        eyesTime = label("", 52f, pal.text).apply { gravity = Gravity.CENTER; setTypeface(null, Typeface.BOLD) }
        c.addView(eyesTime)
        eyesInfo = label("", 14f, pal.sub).apply { gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(12)) }
        c.addView(eyesInfo)

        val running = EyeBreak.phase(this) != EyeBreak.PHASE_OFF
        if (!running) {
            c.addView(label("Work period", 14f, pal.sub))
            val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            EyeBreak.WORK_CHOICES.chunked(4).forEach { rowVals ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(4), 0, dp(4)) }
                rowVals.forEach { m ->
                    row.addView(chip("$m min", EyeBreak.workMin(this) == m) {
                        EyeBreak.setWorkMin(this, m); showEyes()
                    }, LinearLayout.LayoutParams(0, dp(42), 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
                }
                repeat(4 - rowVals.size) { row.addView(View(this), LinearLayout.LayoutParams(0, dp(42), 1f)) }
                grid.addView(row)
            }
            c.addView(grid)
        }
        when (EyeBreak.phase(this)) {
            EyeBreak.PHASE_DUE_BREAK -> c.addView(pill("Start break", true) {
                AlarmRingService.silence(this); EyeBreak.confirmBreak(this); showEyes()
            }.apply { textSize = 18f; background = rounded(pal.streak, 16); setTextColor(Color.WHITE) },
                LinearLayout.LayoutParams(MATCH, dp(60)).apply { topMargin = dp(8) })
            EyeBreak.PHASE_DUE_WORK -> c.addView(pill("Back to work", true) {
                AlarmRingService.silence(this); EyeBreak.confirmWork(this); showEyes()
            }.apply { textSize = 18f },
                LinearLayout.LayoutParams(MATCH, dp(60)).apply { topMargin = dp(8) })
        }
        if (EyeBreak.phase(this) == EyeBreak.PHASE_DUE_BREAK) {
            c.addView(pill("Snooze break ${EyeBreak.SNOOZE_MIN} min", false) {
                AlarmRingService.silence(this)
                EyeBreak.snooze(this)
                toast("Break postponed by ${EyeBreak.SNOOZE_MIN} minutes")
                showEyes()
            }, LinearLayout.LayoutParams(MATCH, dp(52)).apply { topMargin = dp(8) })
        }
        // Alarm sound
        val soundName = EyeBreak.soundUri(this)?.let {
            try { RingtoneManager.getRingtone(this, Uri.parse(it))?.getTitle(this) } catch (e: Exception) { null }
        } ?: "Phone's alarm sound"
        c.addView(label("Alarm sound: $soundName", 14f, pal.sub).apply { setPadding(0, dp(12), 0, 0) })
        val sr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        sr.addView(pill("Choose sound", false) { pickEyeSound() }, LinearLayout.LayoutParams(0, WRAP, 1f).apply { rightMargin = dp(4) })
        sr.addView(pill(if (AlarmRingService.ringing) "Stop test" else "Test sound", false) {
            if (AlarmRingService.ringing) AlarmRingService.silence(this)
            else AlarmRingService.ring(this, "Test eye-break alarm", "Tap OK to stop.", EyeBreak.KIND_TEST)
            handler.postDelayed({ if (tab == 3) showEyes() }, 400)
        }, LinearLayout.LayoutParams(0, WRAP, 1f).apply { leftMargin = dp(4) })
        c.addView(sr)
        c.addView(label("Plays at the phone's alarm volume.", 12f, pal.sub))

        c.addView(pill(if (running) "Stop" else "Start", true) {
            if (running) {
                AlarmRingService.silence(this)
                EyeBreak.stop(this)
                toast("Eye breaks stopped")
            } else {
                EyeBreak.start(this)
                toast("Started: break in ${EyeBreak.workMin(this)} minutes")
            }
            showEyes()
        }.apply {
            textSize = 18f
            if (running) { background = rounded(pal.danger, 16); setTextColor(Color.WHITE) }
        }, LinearLayout.LayoutParams(MATCH, dp(60)).apply { topMargin = dp(12) })
        col.addView(c)
        if (!Reminders.canExact(this)) {
            col.addView(warning("Allow \"Alarms & reminders\" so breaks arrive on time.", "Allow") { requestExactAlarms() })
        }
        if (!Perms.hasNotifications(this)) {
            col.addView(warning("Notifications are off, so break pop-ups can't be shown.", "Allow") { askBasicPermissions() })
        }
        setPage(col)
        refreshEyes()
    }

    private fun pickEyeSound() {
        val i = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
            putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_ALL)
            putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "Eye-break alarm sound")
            putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
            putExtra(RingtoneManager.EXTRA_RINGTONE_DEFAULT_URI, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM))
            putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
            EyeBreak.soundUri(this@MainActivity)?.let { putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, Uri.parse(it)) }
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(i, REQ_SOUND)
        } catch (e: Exception) {
            toast("No sound picker found on this phone.")
        }
    }

    private fun refreshEyes() {
        val t = eyesTime ?: return
        val phase = EyeBreak.phase(this)
        if (phase == EyeBreak.PHASE_OFF) {
            eyesPhase?.text = "Not running"
            t.text = "${EyeBreak.workMin(this)}:00"
            eyesInfo?.text = "Choose a work period and press Start"
            return
        }
        // Catch up if a timed phase ended while the alarm was delayed.
        if (!EyeBreak.waiting(this) && EyeBreak.phaseEnd(this) <= System.currentTimeMillis()) EyeBreak.advance(this)
        val ph = EyeBreak.phase(this)
        val left = if (EyeBreak.waiting(this)) (System.currentTimeMillis() - EyeBreak.phaseEnd(this)) / 1000
            else ((EyeBreak.phaseEnd(this) - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
        val prevBreak = eyesTime?.tag as? Int
        eyesTime?.tag = ph
        if (prevBreak != null && prevBreak != ph) { showEyes(); return }
        eyesPhase?.text = when {
            ph == EyeBreak.PHASE_DUE_BREAK -> "Break due · waiting for you"
            ph == EyeBreak.PHASE_DUE_WORK -> "Break over · waiting for you"
            ph == EyeBreak.PHASE_BREAK -> "Eye break · back in"
            EyeBreak.snoozed(this) -> "Break snoozed · reminder in"
            else -> "Working · break in"
        }
        eyesPhase?.setTextColor(if (EyeBreak.phase(this) == EyeBreak.PHASE_WORK) pal.sub else pal.streak)
        t.text = Fmt.duration(left)
        val done = EyeBreak.cycles(this)
        eyesInfo?.text = "${EyeBreak.workMin(this)} min work / ${EyeBreak.BREAK_MIN} min break · breaks taken: $done"
    }

    // ---------- permissions ----------

    private fun askBasicPermissions() {
        val need = ArrayList<String>()
        if (!Perms.hasActivity(this) && Build.VERSION.SDK_INT >= 29) need.add(Manifest.permission.ACTIVITY_RECOGNITION)
        if (!Perms.hasNotifications(this) && Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), REQ_BASIC)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQ_BASIC -> Starter.startAll(this)
            REQ_LOCATION -> if (Perms.hasLocation(this)) startRide()
                else toast("Location permission is needed to record rides.")
        }
        show(tab)
    }

    private fun ignoringBattery(): Boolean =
        getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true

    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            openAppInfo()
        }
    }

    private fun requestExactAlarms() {
        if (Build.VERSION.SDK_INT < 31) return
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            openAppInfo()
        }
    }

    private fun openAutostart() {
        val candidates = listOf(
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            ComponentName("com.miui.securitycenter", "com.miui.powercenter.PowerSettings")
        )
        for (c in candidates) {
            try {
                startActivity(Intent().setComponent(c))
                return
            } catch (e: Exception) { }
        }
        toast("Autostart screen not found. Opening app info instead.")
        openAppInfo()
    }

    private fun openAppInfo() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    }

    // ---------- Today ----------

    private fun showToday() {
        val col = column()
        todayDate = label("", 15f, pal.sub).also { col.addView(it) }

        val hero = card()
        ring = RingView(this, pal).also { hero.addView(it, LinearLayout.LayoutParams(MATCH, dp(250))) }
        val tiles = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        walkKm = TextView(this)
        walkLeft = TextView(this)
        tiles.addView(tile("Distance", walkKm!!), LinearLayout.LayoutParams(0, WRAP, 1f).apply { rightMargin = dp(6) })
        tiles.addView(tile("To goal", walkLeft!!), LinearLayout.LayoutParams(0, WRAP, 1f).apply { leftMargin = dp(6) })
        hero.addView(tiles)
        col.addView(hero)

        streakBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        lastStreakKey = ""
        col.addView(streakBox)

        buildWarnings(col)

        col.addView(header("Cycling"))
        val ride = card()
        rideButton = pill("", true) { onRideButton() }.apply { textSize = 18f }
        ride.addView(rideButton, LinearLayout.LayoutParams(MATCH, dp(60)))
        rideLive = label("", 17f, pal.text).apply { setPadding(0, dp(10), 0, 0) }.also { ride.addView(it) }
        rideToday = label("", 15f, pal.sub).also { ride.addView(it) }
        col.addView(ride)
        setPage(col)
        refreshToday()
    }

    private fun buildWarnings(col: LinearLayout) {
        if (!Perms.hasStepSensor(this)) {
            col.addView(warning("This phone has no step counter sensor, so steps can't be counted.", null, null))
            return
        }
        if (!Perms.hasActivity(this)) {
            col.addView(warning("Step counting needs the Physical activity permission.", "Allow") { askBasicPermissions() })
        }
        if (!ignoringBattery()) {
            col.addView(warning("Battery optimisation can stop step counting in the background.", "Fix") { requestBatteryExemption() })
        }
        if (BackupPrefs.overdue(this)) {
            col.addView(warning("No backup for ${BackupPrefs.daysWithout(this)} days.", "Use mobile data") {
                BackupWorker.runNow(this, mobile = true)
                toast("Backup started")
            })
        }
        if (!Prefs.heightSet(this)) {
            col.addView(warning("Set your height in Settings for accurate walking distance.", "Settings") { show(2) })
        }
    }

    private fun refreshToday() {
        val r = ring ?: return
        val today = LocalDate.now()
        todayDate?.text = today.format(DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", loc))
        val steps = Db.get(this).stepsOn(today)
        val goal = Prefs.goal(this)
        r.goal = goal
        r.steps = steps
        walkKm?.text = "${Fmt.km(Prefs.stepsToM(this, steps))} km"
        val left = (goal - steps).coerceAtLeast(0)
        walkLeft?.text = if (left == 0L) "Done ✓" else "${Fmt.int(left)} steps"

        // Rebuild the streak pane only when it changes.
        val s = Streak.compute(this)
        val key = "${s.current}-${s.best}-${s.todayMet}-$goal"
        if (key != lastStreakKey) {
            lastStreakKey = key
            streakBox?.removeAllViews()
            streakBox?.addView(streakPane(s))
        }

        val active = RideService.isActive(this)
        rideButton?.apply {
            text = if (active) "Stop ride" else "Start ride"
            background = rounded(if (active) pal.danger else pal.accent, 16)
            setTextColor(if (active) Color.WHITE else pal.onAccent)
        }
        if (active) {
            val start = RideService.activeStart(this) ?: System.currentTimeMillis()
            val secs = (System.currentTimeMillis() - start) / 1000
            val dist = RideService.activeDistance(this)
            val avg = if (secs > 0) dist / secs * 3.6 else 0.0
            val gps = if (RideService.running && !RideService.gpsFix) "\nWaiting for GPS signal…" else ""
            rideLive?.text = "${Fmt.duration(secs)}   ·   ${Fmt.km(dist)} km   ·   ${Fmt.kmh(avg)} km/h$gps"
            rideLive?.visibility = View.VISIBLE
        } else {
            rideLive?.visibility = View.GONE
        }
        val (from, to) = dayRangeMs(today, today.plusDays(1))
        val rides = Db.get(this).rides(from, to)
        rideToday?.text = if (rides.isEmpty()) "No rides today" else
            "Today: ${rides.size} ride(s) · ${Fmt.km(rides.sumOf { it.distanceM })} km · ${Fmt.duration(rides.sumOf { it.durationS })}"
    }

    private fun streakPane(s: Streak.S): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = rounded(pal.streakBg, 16)
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(4); bottomMargin = dp(10) }
        }
        box.addView(TextView(this).apply {
            text = "🔥"
            textSize = 30f
            setPadding(0, 0, dp(12), 0)
        })
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(label(
            if (s.current == 1) "1 day goal streak" else "${s.current} day goal streak",
            19f, pal.streak
        ).apply { setTypeface(null, Typeface.BOLD) })
        val status = when {
            s.todayMet -> "Today's goal met. Best: ${s.best} day(s)."
            s.current > 0 -> "Meet today's goal to keep it going. Best: ${s.best} day(s)."
            else -> "Reach your goal today to start a streak. Best: ${s.best} day(s)."
        }
        texts.addView(label(status, 14f, pal.sub))
        box.addView(texts, LinearLayout.LayoutParams(0, WRAP, 1f))
        return box
    }

    private fun onRideButton() {
        if (RideService.isActive(this)) {
            AlertDialog.Builder(this)
                .setMessage("Stop and save this ride?")
                .setPositiveButton("Stop") { _, _ ->
                    RideService.stop(this)
                    handler.postDelayed({ refreshToday() }, 300)
                }
                .setNegativeButton("Cancel", null)
                .show()
        } else if (!Perms.hasLocation(this)) {
            requestPermissions(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                REQ_LOCATION
            )
        } else {
            startRide()
        }
    }

    private fun startRide() {
        val lm = getSystemService(LocationManager::class.java)
        if (lm != null && !lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            toast("Please turn on Location (GPS).")
            startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            return
        }
        try {
            RideService.start(this)
        } catch (e: Exception) {
            toast("Could not start the ride: ${e.message}")
        }
        handler.postDelayed({ refreshToday() }, 300)
    }

    // ---------- Dashboard ----------

    private fun periodStart(mode: Int, a: LocalDate): LocalDate = when (mode) {
        0 -> a
        1 -> a.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        2 -> a.withDayOfMonth(1)
        else -> a.withDayOfYear(1)
    }

    private fun periodEnd(mode: Int, start: LocalDate): LocalDate = when (mode) {
        0 -> start.plusDays(1)
        1 -> start.plusWeeks(1)
        2 -> start.plusMonths(1)
        else -> start.plusYears(1)
    }

    private fun shift(mode: Int, a: LocalDate, n: Long): LocalDate = when (mode) {
        0 -> a.plusDays(n)
        1 -> a.plusWeeks(n)
        2 -> a.plusMonths(n)
        else -> a.plusYears(n)
    }

    private fun periodLabel(mode: Int, start: LocalDate, end: LocalDate): String = when (mode) {
        0 -> start.format(DateTimeFormatter.ofPattern("EEE d MMM yyyy", loc))
        1 -> start.format(DateTimeFormatter.ofPattern("d MMM", loc)) + " – " +
            end.minusDays(1).format(DateTimeFormatter.ofPattern("d MMM yyyy", loc))
        2 -> start.format(DateTimeFormatter.ofPattern("MMMM yyyy", loc))
        else -> start.year.toString()
    }

    private fun showDashboard() {
        val today = LocalDate.now()
        val col = column()

        // Period type
        val modes = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("Day", "Week", "Month", "Year").forEachIndexed { i, t ->
            modes.addView(chip(t, i == dashMode) { dashMode = i; showDashboard() },
                LinearLayout.LayoutParams(0, dp(42), 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
        }
        col.addView(modes)

        // Period navigation
        val start = periodStart(dashMode, dashAnchor)
        val end = periodEnd(dashMode, start)
        val canNext = end <= today
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
        }
        nav.addView(arrowButton(R.drawable.ic_chevron_left, true) { dashAnchor = shift(dashMode, start, -1); showDashboard() },
            LinearLayout.LayoutParams(dp(56), dp(44)))
        nav.addView(label(periodLabel(dashMode, start, end), 17f, pal.text).apply {
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { dashAnchor = today; showDashboard() }
        }, LinearLayout.LayoutParams(0, WRAP, 1f))
        nav.addView(arrowButton(R.drawable.ic_chevron_right, canNext) { dashAnchor = shift(dashMode, start, 1); showDashboard() },
            LinearLayout.LayoutParams(dp(56), dp(44)))
        col.addView(nav)

        val db = Db.get(this)
        val stepsMap = db.stepsBetween(start, end)
        val (fromMs, toMs) = dayRangeMs(start, end)
        val rides = db.rides(fromMs, toMs)
        val goal = Prefs.goal(this)

        // Chart
        col.addView(chartCard(start, end, today, stepsMap, goal))

        // Streak
        col.addView(streakPane(Streak.compute(this)))

        // Walking summary
        val totalSteps = stepsMap.values.sum()
        val lastCounted = if (end > today) today.plusDays(1) else end
        val days = ChronoUnit.DAYS.between(start, lastCounted).coerceAtLeast(1)
        val goalDays = stepsMap.values.count { it >= goal }
        col.addView(header("Walking"))
        val w = card()
        w.addView(label("${Fmt.int(totalSteps)} steps", 24f, pal.text).apply { setTypeface(null, Typeface.BOLD) })
        w.addView(label("${Fmt.km(Prefs.stepsToM(this, totalSteps))} km", 16f, pal.text))
        if (dashMode != 0) {
            w.addView(label("Average ${Fmt.int(totalSteps / days)} steps/day · goal met on $goalDays day(s)", 15f, pal.sub))
        } else {
            w.addView(label(if (totalSteps >= goal) "Goal reached ✓" else "Goal: ${Fmt.int(goal.toLong())}", 15f, pal.sub))
        }
        col.addView(w)

        // Cycling summary
        val rideDist = rides.sumOf { it.distanceM }
        val rideSecs = rides.sumOf { it.durationS }
        col.addView(header("Cycling"))
        val c = card()
        if (rides.isEmpty()) {
            c.addView(label("No rides", 16f, pal.sub))
        } else {
            c.addView(label("${Fmt.km(rideDist)} km", 24f, pal.text).apply { setTypeface(null, Typeface.BOLD) })
            val avg = if (rideSecs > 0) rideDist / rideSecs * 3.6 else 0.0
            c.addView(label("${rides.size} ride(s) · ${Fmt.duration(rideSecs)} · average ${Fmt.kmh(avg)} km/h", 15f, pal.sub))
        }
        col.addView(c)

        // Breakdown list
        when (dashMode) {
            0 -> if (rides.isNotEmpty()) {
                col.addView(header("Rides"))
                val list = card()
                val tf = DateTimeFormatter.ofPattern("HH:mm", loc)
                for (r in rides) {
                    val t = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(r.startMs), ZoneId.systemDefault())
                    list.addView(row(t.format(tf), "${Fmt.km(r.distanceM)} km · ${Fmt.duration(r.durationS)} · ${Fmt.kmh(r.avgKmh)} km/h", false, null))
                }
                col.addView(list)
            }
            1, 2 -> {
                col.addView(header("By day"))
                val list = card()
                val df = DateTimeFormatter.ofPattern("EEE d MMM", loc)
                var d = start
                while (d < end && d <= today) {
                    val s = stepsMap[d] ?: 0L
                    val (a, b) = dayRangeMs(d, d.plusDays(1))
                    val km = rides.filter { it.startMs in a until b }.sumOf { it.distanceM }
                    val rideTxt = if (km > 0) " · ride ${Fmt.km(km)} km" else ""
                    val day = d
                    list.addView(row(d.format(df), "${Fmt.int(s)} steps$rideTxt", s >= goal) {
                        dashMode = 0; dashAnchor = day; showDashboard()
                    })
                    d = d.plusDays(1)
                }
                col.addView(list)
            }
            else -> {
                col.addView(header("By month"))
                val list = card()
                val mf = DateTimeFormatter.ofPattern("MMMM", loc)
                var m = start
                while (m < end && m <= today) {
                    val mEnd = m.plusMonths(1)
                    val s = stepsMap.filterKeys { it >= m && it < mEnd }.values.sum()
                    val (a, b) = dayRangeMs(m, mEnd)
                    val km = rides.filter { it.startMs in a until b }.sumOf { it.distanceM }
                    val rideTxt = if (km > 0) " · ride ${Fmt.km(km)} km" else ""
                    val month = m
                    list.addView(row(m.format(mf), "${Fmt.int(s)} steps$rideTxt", false) {
                        dashMode = 2; dashAnchor = month; showDashboard()
                    })
                    m = mEnd
                }
                col.addView(list)
            }
        }
        setPage(col)
    }

    private fun chartCard(start: LocalDate, end: LocalDate, today: LocalDate, stepsMap: Map<LocalDate, Long>, goal: Int): View {
        val box = card()
        val chart = BarChartView(this, pal)
        var note: String? = null
        val title: String
        when (dashMode) {
            0 -> {
                title = "Steps by hour"
                val h = Db.get(this).hourlyOn(start)
                chart.values = h.map { it.toFloat() }
                chart.labels = (0..23).map { if (it % 3 == 0) String.format(loc, "%02d", it) else "" }
                chart.goal = null
                if (h.all { it == 0L } && (stepsMap[start] ?: 0L) > 0L) {
                    note = "No hourly detail for this day. Import from Health Connect may add it."
                }
            }
            1 -> {
                title = "Steps by day"
                val days = (0 until 7).map { start.plusDays(it.toLong()) }
                chart.values = days.map { (stepsMap[it] ?: 0L).toFloat() }
                chart.labels = days.map { it.format(DateTimeFormatter.ofPattern("EEE", loc)) }
                chart.goal = goal.toFloat()
                chart.onBarClick = { i -> if (days[i] <= today) { dashMode = 0; dashAnchor = days[i]; showDashboard() } }
            }
            2 -> {
                title = "Steps by day"
                val n = ChronoUnit.DAYS.between(start, end).toInt()
                val days = (0 until n).map { start.plusDays(it.toLong()) }
                chart.values = days.map { (stepsMap[it] ?: 0L).toFloat() }
                chart.labels = days.map { val dm = it.dayOfMonth; if (dm == 1 || dm % 5 == 0) dm.toString() else "" }
                chart.goal = goal.toFloat()
                chart.onBarClick = { i -> if (days[i] <= today) { dashMode = 0; dashAnchor = days[i]; showDashboard() } }
            }
            else -> {
                title = "Average steps per day, by month"
                val months = (0 until 12).map { start.plusMonths(it.toLong()) }
                chart.values = months.map { m ->
                    val mEnd = minOf(m.plusMonths(1), today.plusDays(1))
                    val n = ChronoUnit.DAYS.between(m, mEnd)
                    if (n <= 0) 0f else stepsMap.filterKeys { it >= m && it < mEnd }.values.sum().toFloat() / n
                }
                chart.labels = months.map { it.format(DateTimeFormatter.ofPattern("MMM", loc)).take(1) }
                chart.goal = goal.toFloat()
                chart.onBarClick = { i -> if (months[i] <= today) { dashMode = 2; dashAnchor = months[i]; showDashboard() } }
            }
        }
        box.addView(label(title, 15f, pal.sub).apply { setTypeface(null, Typeface.BOLD) })
        box.addView(chart, LinearLayout.LayoutParams(MATCH, dp(190)).apply { topMargin = dp(6) })
        if (dashMode != 0) box.addView(label("Tap a bar to open it.", 12f, pal.sub))
        note?.let { box.addView(label(it, 13f, pal.sub)) }
        return box
    }

    // ---------- Settings ----------

    private fun showSettings() {
        val col = column()

        col.addView(header("Appearance"))
        val a = card()
        val themes = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("System", "Light", "Dark").forEachIndexed { i, t ->
            themes.addView(chip(t, Prefs.theme(this) == i) {
                if (Prefs.theme(this) != i) {
                    Prefs.setTheme(this, i)
                    tab = 2
                    recreate()
                }
            }, LinearLayout.LayoutParams(0, dp(42), 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
        }
        a.addView(themes)
        col.addView(a)

        col.addView(header("Goal and height"))
        val g = card()
        g.addView(label("Daily step goal", 14f, pal.sub))
        val goalEdit = numberField(goalDraft ?: Prefs.goal(this).toString())
        goalEdit.doAfterTextChanged { goalDraft = it?.toString() }
        g.addView(goalEdit)
        g.addView(label("Height (cm), used to estimate step length", 14f, pal.sub))
        val heightEdit = numberField(heightDraft ?: if (Prefs.heightSet(this)) Prefs.heightCm(this).toString() else "")
        heightEdit.doAfterTextChanged { heightDraft = it?.toString() }
        heightEdit.hint = "e.g. 170"
        g.addView(heightEdit)
        g.addView(pill("Save", true) {
            val goal = goalEdit.text.toString().toIntOrNull()
            val h = heightEdit.text.toString().toIntOrNull()
            if (goal == null || goal !in 100..100_000) { toast("Goal must be between 100 and 100,000."); return@pill }
            if (h == null || h !in 100..250) { toast("Height must be between 100 and 250 cm."); return@pill }
            Prefs.setGoal(this, goal)
            Prefs.setHeightCm(this, h)
            goalDraft = null
            heightDraft = null
            toast("Saved: goal ${Fmt.int(goal.toLong())} steps, height $h cm")
            showSettings()
        }, buttonParams())
        g.addView(label(
            "Estimated step length: ${String.format(loc, "%.0f", Prefs.stepLengthM(this) * 100)} cm (height × 0.415).",
            13f, pal.sub
        ))
        col.addView(g)

        col.addView(header("Reminders"))
        val rm = card()
        rm.addView(reminderRow(Reminders.GOAL, "Goal reminder", "Pop-up with steps left if the goal isn't met."))
        rm.addView(reminderRow(Reminders.STREAK, "Streak alert", "Pop-up if the goal isn't met and a streak would end."))
        if (!Reminders.canExact(this)) {
            rm.addView(warning("Allow \"Alarms & reminders\" so reminders arrive on time.", "Allow") { requestExactAlarms() })
        } else {
            rm.addView(status("Exact reminder times allowed", true))
        }
        if (!Perms.hasNotifications(this)) {
            rm.addView(warning("Notifications are off, so reminders can't be shown.", "Allow") { askBasicPermissions() })
        }
        rm.addView(pill("Show test reminders", false) {
            Reminders.fire(this, Reminders.GOAL, force = true)
            Reminders.fire(this, Reminders.STREAK, force = true)
        }, buttonParams())
        col.addView(rm)

        col.addView(header("Reliable step counting"))
        val r = card()
        r.addView(status("Physical activity permission", Perms.hasActivity(this)))
        r.addView(status("Notifications permission", Perms.hasNotifications(this)))
        r.addView(status("Battery optimisation off", ignoringBattery()))
        r.addView(status("Step counting service running", StepService.running))
        r.addView(pill("Grant permissions", false) { askBasicPermissions() }, buttonParams())
        r.addView(pill("Turn off battery optimisation", false) { requestBatteryExemption() }, buttonParams())
        r.addView(pill("Xiaomi: Autostart", false) { openAutostart() }, buttonParams())
        r.addView(pill("App info (battery: No restrictions)", false) { openAppInfo() }, buttonParams())
        val last = Db.get(this).getState("last_update")?.toLongOrNull()
        if (last != null) {
            val t = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(last), ZoneId.systemDefault())
            r.addView(label("Last step reading: ${t.format(DateTimeFormatter.ofPattern("d MMM HH:mm:ss", loc))}", 13f, pal.sub))
        }
        col.addView(r)

        col.addView(header("GitHub backup"))
        col.addView(backupCard())

        col.addView(header("Data"))
        val d = card()
        d.addView(label("All data stays on this phone. Export a CSV to keep a copy.", 14f, pal.sub))
        d.addView(pill("Export CSV", false) { exportCsv() }, buttonParams())
        d.addView(label("Import past steps (daily and hourly) from Health Connect. For each day, the larger total is kept, so steps are never counted twice.", 14f, pal.sub).apply { setPadding(0, dp(10), 0, 0) })
        d.addView(pill("Import from Health Connect", false) { startHealthImport() }, buttonParams())
        if (importStatus.isNotEmpty()) d.addView(label(importStatus, 14f, pal.text))
        col.addView(d)

        val version = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { "?" }
        col.addView(label("Walk & Ride v$version", 13f, pal.sub).apply { gravity = Gravity.CENTER; setPadding(0, dp(12), 0, 0) })
        setPage(col)
    }

    private fun reminderRow(type: Int, title: String, desc: String): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(label(title, 16f, pal.text).apply { setTypeface(null, Typeface.BOLD) })
        texts.addView(label(desc, 13f, pal.sub))
        row.addView(texts, LinearLayout.LayoutParams(0, WRAP, 1f))
        val mins = Prefs.reminderMinutes(this, type)
        row.addView(pill(Fmt.hhmm(mins), false) {
            TimePickerDialog(this, { _, h, m ->
                Prefs.setReminderMinutes(this, type, h * 60 + m)
                Reminders.schedule(this, type)
                showSettings()
            }, mins / 60, mins % 60, true).show()
        }.apply { textSize = 16f }, LinearLayout.LayoutParams(dp(84), dp(44)).apply { setMargins(dp(8), 0, dp(8), 0) })
        val sw = Switch(this).apply {
            isChecked = Prefs.reminderOn(this@MainActivity, type)
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(pal.accent, pal.sub)
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(pal.accentSoft, pal.track)
            )
            setOnCheckedChangeListener { _, on ->
                Prefs.setReminderOn(this@MainActivity, type, on)
                Reminders.schedule(this@MainActivity, type)
            }
        }
        row.addView(sw)
        return row
    }

    // ---------- GitHub backup ----------

    private var backupBusy = false
    private var backupStatus: TextView? = null
    private var backupError: TextView? = null
    private var lastSeenBackupAt = 0L
    private var lastSeenErrorAt = 0L

    private fun onWifiNow(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private fun backupCard(): View {
        val b = card()
        b.addView(label("Keeps a copy of your steps and rides in your own private GitHub repository, as monthly CSV files. Only changed months are uploaded.", 14f, pal.sub))

        val sw = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }
        sw.addView(label("Daily backup (Wi-Fi only)", 16f, pal.text).apply { setTypeface(null, Typeface.BOLD) }, LinearLayout.LayoutParams(0, WRAP, 1f))
        sw.addView(themedSwitch(BackupPrefs.enabled(this)) { on ->
            if (on && (BackupPrefs.repo(this).isBlank() || !BackupPrefs.hasToken(this))) {
                toast("Save the repository and token first.")
                showSettings()
                return@themedSwitch
            }
            BackupPrefs.setEnabled(this, on)
            BackupWorker.schedule(this)
            toast(if (on) "Daily backup turned on" else "Daily backup turned off")
            refreshBackupStatus()
        })
        b.addView(sw)

        // Live status panel (updated every 2 seconds while Settings is open).
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(pal.accentSoft, 12)
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(4); bottomMargin = dp(4) }
        }
        backupStatus = label("", 14f, pal.text).also { panel.addView(it) }
        backupError = label("", 13f, pal.danger).also { panel.addView(it) }
        b.addView(panel)
        lastSeenBackupAt = BackupPrefs.lastSuccess(this)
        lastSeenErrorAt = BackupPrefs.lastErrorAt(this)
        refreshBackupStatus()

        b.addView(label("Repository (owner/name)", 14f, pal.sub).apply { setPadding(0, dp(10), 0, 0) })
        val repoEdit = EditText(this).apply {
            setText(repoDraft ?: BackupPrefs.repo(this@MainActivity))
            hint = "owner/walk-ride-data"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            textSize = 16f
            setTextColor(pal.text); setHintTextColor(pal.sub)
            backgroundTintList = ColorStateList.valueOf(pal.accent)
            doAfterTextChanged { repoDraft = it?.toString() }
        }
        b.addView(repoEdit)
        b.addView(label(if (BackupPrefs.hasToken(this)) "GitHub token: saved ✓ (leave blank to keep it)" else "GitHub token (fine-grained, this repository only)", 14f, pal.sub))
        val tokenEdit = EditText(this).apply {
            setText(tokenDraft ?: "")
            hint = if (BackupPrefs.hasToken(this@MainActivity)) "••••••••" else "github_pat_…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            textSize = 16f
            setTextColor(pal.text); setHintTextColor(pal.sub)
            backgroundTintList = ColorStateList.valueOf(pal.accent)
            doAfterTextChanged { tokenDraft = it?.toString() }
        }
        b.addView(tokenEdit)
        b.addView(label("The token is stored encrypted on this phone and is only sent to GitHub.", 12f, pal.sub))

        b.addView(pill("Save and test connection", true) {
            val repo = repoEdit.text.toString().trim()
            if (!repo.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"))) {
                toast("Repository must look like owner/name.")
                return@pill
            }
            BackupPrefs.setRepo(this, repo)
            val t = tokenEdit.text.toString()
            if (t.isNotBlank()) BackupPrefs.setToken(this, t)
            if (!BackupPrefs.hasToken(this)) {
                toast("Enter the GitHub token.")
                return@pill
            }
            repoDraft = null
            tokenDraft = null
            runBackupTask("Saved. Testing connection…") {
                Backup.check(applicationContext)
                "Connection OK. Repository and token saved."
            }
        }, buttonParams())
        b.addView(pill("Back up now (Wi-Fi)", false) {
            if (onWifiNow()) {
                runBackupTask("Backing up over Wi-Fi…") { Backup.run(applicationContext) }
            } else {
                BackupWorker.runNow(this, mobile = false)
                toast("Not on Wi-Fi now. Backup will start when Wi-Fi connects.")
                refreshBackupStatus()
            }
        }, buttonParams())
        b.addView(pill("Back up now (mobile data)", false) {
            runBackupTask("Backing up…") { Backup.run(applicationContext) }
        }, buttonParams())
        b.addView(pill("Restore from GitHub", false) {
            AlertDialog.Builder(this)
                .setMessage("Merge the backup into this phone? Larger step totals are kept and missing rides are added. Nothing is deleted.")
                .setPositiveButton("Restore") { _, _ -> runBackupTask("Restoring…") { Backup.restore(applicationContext) } }
                .setNegativeButton("Cancel", null)
                .show()
        }, buttonParams())
        b.addView(pill("Re-upload all months", false) {
            runBackupTask("Uploading all months…") { Backup.run(applicationContext, force = true) }
        }, buttonParams())
        return b
    }

    private fun fmtWhen(ms: Long): String {
        val t = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(ms), ZoneId.systemDefault())
        val d = t.toLocalDate()
        val today = LocalDate.now()
        val day = when (d) {
            today -> "today"
            today.minusDays(1) -> "yesterday"
            today.plusDays(1) -> "tomorrow"
            else -> d.format(DateTimeFormatter.ofPattern("EEE d MMM", loc))
        }
        return "$day at " + t.format(DateTimeFormatter.ofPattern("HH:mm", loc))
    }

    /** Rebuilds only the status text, so the screen doesn't jump. */
    private fun refreshBackupStatus() {
        val view = backupStatus ?: return
        val ctx = applicationContext
        scope.launch {
            val (daily, now) = withContext(Dispatchers.IO) { BackupWorker.status(ctx) }
            if (backupStatus !== view) return@launch
            val lines = ArrayList<String>()
            val last = BackupPrefs.lastSuccess(ctx)
            lines.add(if (last == 0L) "Last backup: never" else
                "✓ Last backup: ${fmtWhen(last)}" + (BackupPrefs.lastResult(ctx)?.let { "\n   $it" } ?: ""))
            when {
                !BackupPrefs.enabled(ctx) -> lines.add("Daily backup: off")
                daily != null && daily > 0L -> lines.add("Next daily backup: ${fmtWhen(daily)} or later, when on Wi-Fi")
                else -> lines.add("Daily backup: on (runs once a day on Wi-Fi)")
            }
            if (backupBusy) lines.add("⟳ Working…")
            else if (now != null) lines.add(now)
            view.text = lines.joinToString("\n")
            val err = BackupPrefs.lastError(ctx)
            backupError?.text = if (err != null) "Last error (${fmtWhen(BackupPrefs.lastErrorAt(ctx))}): $err" else ""
            backupError?.visibility = if (err != null) View.VISIBLE else View.GONE

            // Pop-up when a background backup finishes while this screen is open.
            val ok = BackupPrefs.lastSuccess(ctx)
            val errAt = BackupPrefs.lastErrorAt(ctx)
            if (!backupBusy && ok > lastSeenBackupAt) {
                lastSeenBackupAt = ok
                toast("Backup done. " + (BackupPrefs.lastResult(ctx) ?: ""))
            } else if (!backupBusy && errAt > lastSeenErrorAt) {
                lastSeenErrorAt = errAt
                toast("Backup failed: ${BackupPrefs.lastError(ctx)}")
            }
        }
    }

    private fun runBackupTask(busy: String, task: () -> String) {
        backupBusy = true
        toast(busy)
        refreshBackupStatus()
        scope.launch {
            val msg = try {
                "✓ " + withContext(Dispatchers.IO) { task() }
            } catch (e: Exception) {
                BackupPrefs.setLastError(applicationContext, e.message ?: e.toString())
                "Failed: ${e.message}"
            }
            backupBusy = false
            lastSeenBackupAt = BackupPrefs.lastSuccess(applicationContext)
            lastSeenErrorAt = BackupPrefs.lastErrorAt(applicationContext)
            toast(msg)
            if (tab == 2) showSettings() else refreshBackupStatus()
        }
    }

    private fun themedSwitch(checked: Boolean, onChange: (Boolean) -> Unit) = Switch(this).apply {
        isChecked = checked
        thumbTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(pal.accent, pal.sub)
        )
        trackTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(pal.accentSoft, pal.track)
        )
        setOnCheckedChangeListener { _, on -> onChange(on) }
    }

    // ---------- Health Connect import ----------

    private fun startHealthImport() {
        when (HealthImport.status(this)) {
            HealthConnectClient.SDK_AVAILABLE -> Unit
            HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> {
                toast("Please update Health Connect from Google Play, then try again.")
                return
            }
            else -> {
                toast("Health Connect is not available on this phone.")
                return
            }
        }
        val client = HealthImport.client(this)
        scope.launch {
            try {
                val wanted = HealthImport.permissionsToRequest(client)
                val have = HealthImport.granted(client)
                if (HealthImport.STEPS_READ in have) {
                    runImport()
                } else {
                    @Suppress("DEPRECATION")
                    startActivityForResult(HealthImport.contract.createIntent(this@MainActivity, wanted), REQ_HEALTH)
                }
            } catch (e: Exception) {
                offerHealthConnectSettings("Health Connect error: ${e.message}")
            }
        }
    }

    /** Fallback when the permission prompt doesn't appear (seen on some Xiaomi phones). */
    private fun offerHealthConnectSettings(message: String) {
        AlertDialog.Builder(this)
            .setMessage("$message\n\nYou can allow access in Health Connect: App permissions → Walk & Ride → Steps.")
            .setPositiveButton("Open Health Connect") { _, _ ->
                val actions = listOf(
                    HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS,
                    "android.health.connect.action.HEALTH_HOME_SETTINGS"
                )
                for (a in actions) {
                    try {
                        startActivity(Intent(a))
                        return@setPositiveButton
                    } catch (e: Exception) { }
                }
                toast("Couldn't open Health Connect. Open it from phone Settings.")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun runImport() {
        val client = HealthImport.client(this)
        importStatus = "Importing…"
        if (tab == 2) showSettings()
        scope.launch {
            importStatus = try {
                val r = HealthImport.importSteps(applicationContext, client)
                val since = r.oldest?.format(DateTimeFormatter.ofPattern("d MMM yyyy", loc)) ?: "-"
                val note = if (r.stoppedEarly) "\nHealth Connect did not allow reading older data." else ""
                "Found ${r.daysFound} day(s) with steps, back to $since. Updated ${r.daysUpdated} day(s).$note"
            } catch (e: Exception) {
                "Import failed: ${e.message}"
            }
            if (tab == 2) showSettings()
        }
    }

    // ---------- CSV ----------

    private fun exportCsv() {
        val name = "walk-ride-${LocalDate.now()}.csv"
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/csv"
            putExtra(Intent.EXTRA_TITLE, name)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_EXPORT)
    }

    @Deprecated("Uses the platform Activity API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SOUND) {
            if (resultCode == RESULT_OK) {
                @Suppress("DEPRECATION")
                val uri = data?.getParcelableExtra<Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
                val default = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                EyeBreak.setSoundUri(this, if (uri == null || uri == default) null else uri.toString())
                toast("Alarm sound saved")
                if (tab == 3) showEyes()
            }
            return
        }
        if (requestCode == REQ_HEALTH) {
            val granted = HealthImport.contract.parseResult(resultCode, data)
            if (HealthImport.STEPS_READ in granted) runImport()
            else offerHealthConnectSettings("Step access wasn't granted.")
            return
        }
        if (requestCode != REQ_EXPORT || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            contentResolver.openOutputStream(uri)?.use { it.write(buildCsv().toByteArray()) }
            toast("CSV exported")
        } catch (e: Exception) {
            toast("Export failed: ${e.message}")
        }
    }

    private fun buildCsv(): String {
        val db = Db.get(this)
        val sb = StringBuilder("activity,date,start_time,end_time,steps,distance_km,duration_min,avg_speed_kmh\n")
        val rows = ArrayList<Pair<String, String>>()
        for ((day, steps) in db.allSteps()) {
            rows.add(day + "0" to "walking,$day,,,$steps,${csvNum(Prefs.stepsToM(this, steps) / 1000, 2)},,")
        }
        val zone = ZoneId.systemDefault()
        val tf = DateTimeFormatter.ofPattern("HH:mm:ss")
        for (r in db.allRides()) {
            val s = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(r.startMs), zone)
            val e = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(r.endMs), zone)
            val day = s.toLocalDate().toString()
            rows.add(day + "1" + s.format(tf) to
                "cycling,$day,${s.format(tf)},${e.format(tf)},,${csvNum(r.distanceM / 1000, 2)}," +
                "${csvNum(r.durationS / 60.0, 1)},${csvNum(r.avgKmh, 1)}")
        }
        rows.sortBy { it.first }
        rows.forEach { sb.append(it.second).append('\n') }
        return sb.toString()
    }

    private fun csvNum(v: Double, decimals: Int): String = String.format(Locale.US, "%.${decimals}f", v)

    // ---------- UI helpers ----------

    private fun dayRangeMs(from: LocalDate, toExcl: LocalDate): Pair<Long, Long> {
        val z = ZoneId.systemDefault()
        return from.atStartOfDay(z).toInstant().toEpochMilli() to toExcl.atStartOfDay(z).toInstant().toEpochMilli()
    }

    private fun setPage(col: LinearLayout) {
        // Keep the scroll position when the same tab is rebuilt (e.g. after saving or returning to the app).
        val oldScroll = (content.getChildAt(0) as? ScrollView)?.scrollY ?: 0
        val keepScroll = pageTab == tab
        pageTab = tab
        if (tab != 2) { backupStatus = null; backupError = null }
        if (tab != 3) { eyesPhase = null; eyesTime = null; eyesInfo = null }
        if (tab != 0) {
            ring = null; walkKm = null; walkLeft = null; rideButton = null
            rideLive = null; rideToday = null; todayDate = null; streakBox = null
        }
        content.removeAllViews()
        val sv = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(col)
        }
        content.addView(sv)
        if (keepScroll && oldScroll > 0) sv.post { sv.scrollTo(0, oldScroll) }
    }

    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(24))
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = rounded(pal.card, 18)
        elevation = if (pal.dark) 0f else dp(1).toFloat()
        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(10) }
    }

    private fun tile(title: String, value: TextView): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = rounded(pal.accentSoft, 14)
        }
        box.addView(label(title, 13f, pal.sub).apply { gravity = Gravity.CENTER })
        value.textSize = 18f
        value.setTextColor(pal.text)
        value.setTypeface(null, Typeface.BOLD)
        value.gravity = Gravity.CENTER
        box.addView(value)
        return box
    }

    private fun header(t: String) = label(t, 13f, pal.accent).apply {
        setTypeface(null, Typeface.BOLD)
        isAllCaps = true
        letterSpacing = 0.08f
        setPadding(dp(6), dp(14), 0, dp(6))
    }

    private fun label(t: String, size: Float, color: Int) = TextView(this).apply {
        text = t
        textSize = size
        setTextColor(color)
        setPadding(0, dp(2), 0, dp(2))
    }

    private fun row(left: String, right: String, highlight: Boolean, onClick: (() -> Unit)?): View {
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
            if (onClick != null) setOnClickListener { onClick() }
        }
        r.addView(label(left, 15f, pal.sub), LinearLayout.LayoutParams(dp(110), WRAP))
        r.addView(label(right, 15f, if (highlight) pal.accent else pal.text).apply {
            if (highlight) setTypeface(null, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, WRAP, 1f))
        if (onClick != null) r.addView(label("›", 18f, pal.sub))
        return r
    }

    private fun status(t: String, ok: Boolean) =
        label((if (ok) "✓  " else "✗  ") + t, 15f, if (ok) pal.accent else pal.danger)

    private fun pill(t: String, filled: Boolean, onClick: () -> Unit) = TextView(this).apply {
        text = t
        textSize = 15f
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(10), dp(14), dp(10))
        setTypeface(null, Typeface.BOLD)
        setTextColor(if (filled) pal.onAccent else pal.accent)
        background = rounded(if (filled) pal.accent else pal.accentSoft, 14)
        isClickable = true
        setOnClickListener { onClick() }
    }

    /** Square button with a centred chevron icon (text glyphs sit off-centre). */
    private fun arrowButton(icon: Int, enabled: Boolean, onClick: () -> Unit) = android.widget.ImageView(this).apply {
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(pal.accent)
        scaleType = android.widget.ImageView.ScaleType.CENTER
        background = rounded(pal.accentSoft, 14)
        alpha = if (enabled) 1f else 0.3f
        isClickable = enabled
        if (enabled) setOnClickListener { onClick() }
    }

    private fun chip(t: String, selected: Boolean, onClick: () -> Unit) = TextView(this).apply {
        text = t
        textSize = 14f
        gravity = Gravity.CENTER
        setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        setTextColor(if (selected) pal.onAccent else pal.text)
        background = rounded(if (selected) pal.accent else pal.chip, 21)
        setOnClickListener { onClick() }
    }

    private fun buttonParams() = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) }

    private fun warning(t: String, action: String?, onClick: (() -> Unit)?): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(10), dp(10))
            background = rounded(pal.warnBg, 14)
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(4); bottomMargin = dp(6) }
        }
        box.addView(label(t, 14f, pal.warnText), LinearLayout.LayoutParams(0, WRAP, 1f))
        if (action != null && onClick != null) {
            box.addView(TextView(this).apply {
                text = action
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(pal.warnText)
                setPadding(dp(12), dp(8), dp(4), dp(8))
                setOnClickListener { onClick() }
            })
        }
        return box
    }

    private fun numberField(v: String) = EditText(this).apply {
        setText(v)
        inputType = InputType.TYPE_CLASS_NUMBER
        textSize = 18f
        setTextColor(pal.text)
        setHintTextColor(pal.sub)
        backgroundTintList = ColorStateList.valueOf(pal.accent)
    }

    private fun rounded(color: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
        private const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
        private const val REQ_BASIC = 1
        private const val REQ_LOCATION = 2
        private const val REQ_EXPORT = 3
        private const val REQ_HEALTH = 4
        private const val REQ_SOUND = 5
    }
}
