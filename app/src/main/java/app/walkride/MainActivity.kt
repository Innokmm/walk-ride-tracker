package app.walkride

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.LocationManager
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
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import androidx.health.connect.client.HealthConnectClient
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private val scope = MainScope()
    private var importStatus = ""
    private lateinit var content: FrameLayout
    private val tabButtons = ArrayList<Button>()
    private var tab = 0

    // History state
    private var histMode = 0 // 0 day, 1 week, 2 month, 3 year
    private var histAnchor: LocalDate = LocalDate.now()

    // Today views
    private var ring: RingView? = null
    private var walkText: TextView? = null
    private var warnBox: LinearLayout? = null
    private var rideButton: Button? = null
    private var rideLive: TextView? = null
    private var rideToday: TextView? = null
    private var todayDate: TextView? = null

    private val loc = Locale.forLanguageTag("en-NZ")
    private val tick = object : Runnable {
        override fun run() {
            if (tab == 0) refreshToday()
            handler.postDelayed(this, 1000)
        }
    }

    // ---------- lifecycle ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Notif.ensureChannels(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F5F5F5"))
        }
        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(MATCH, 0, 1f))
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.WHITE)
        }
        listOf("Today", "History", "Settings").forEachIndexed { i, t ->
            val b = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                text = t
                isAllCaps = false
                textSize = 16f
                setOnClickListener { show(i) }
            }
            tabButtons.add(b)
            bar.addView(b, LinearLayout.LayoutParams(0, WRAP, 1f))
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
        show(0)
        askBasicPermissions()
    }

    override fun onResume() {
        super.onResume()
        Starter.startAll(this)
        thread {
            SensorRead.readBlocking(applicationContext, 3_000)?.let { StepRecorder.record(applicationContext, it) }
        }
        handler.removeCallbacks(tick)
        handler.post(tick)
        show(tab)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onPause() {
        handler.removeCallbacks(tick)
        super.onPause()
    }

    private fun show(i: Int) {
        tab = i
        tabButtons.forEachIndexed { j, b ->
            b.setTextColor(Color.parseColor(if (j == i) "#2E7D32" else "#757575"))
            b.setTypeface(null, if (j == i) Typeface.BOLD else Typeface.NORMAL)
        }
        when (i) {
            0 -> showToday()
            1 -> showHistory()
            else -> showSettings()
        }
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
        if (tab == 0) showToday() else if (tab == 2) showSettings()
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
        todayDate = label("", 15f, "#757575").also { col.addView(it) }
        ring = RingView(this).also {
            col.addView(it, LinearLayout.LayoutParams(MATCH, dp(260)).apply { topMargin = dp(8) })
        }
        walkText = label("", 18f, "#212121").apply { gravity = Gravity.CENTER }.also { col.addView(it) }

        warnBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(warnBox)
        buildWarnings()

        col.addView(header("Cycling"))
        val card = card()
        rideButton = Button(this).apply {
            textSize = 18f
            isAllCaps = false
            setOnClickListener { onRideButton() }
        }
        card.addView(rideButton, LinearLayout.LayoutParams(MATCH, dp(64)))
        rideLive = label("", 17f, "#212121").also { card.addView(it) }
        rideToday = label("", 15f, "#757575").also { card.addView(it) }
        col.addView(card)
        setPage(col)
        refreshToday()
    }

    private fun buildWarnings() {
        val box = warnBox ?: return
        box.removeAllViews()
        if (!Perms.hasStepSensor(this)) {
            box.addView(warning("This phone has no step counter sensor, so steps can't be counted.", null, null))
            return
        }
        if (!Perms.hasActivity(this)) {
            box.addView(warning("Step counting needs the Physical activity permission.", "Allow") { askBasicPermissions() })
        }
        if (!ignoringBattery()) {
            box.addView(warning("Battery optimisation can stop step counting in the background.", "Fix") { requestBatteryExemption() })
        }
        if (!Prefs.heightSet(this)) {
            box.addView(warning("Set your height in Settings for accurate walking distance.", "Settings") { show(2) })
        }
    }

    private fun refreshToday() {
        val r = ring ?: return
        val today = LocalDate.now()
        todayDate?.text = today.format(DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", loc))
        val steps = Db.get(this).stepsOn(today)
        r.goal = Prefs.goal(this)
        r.steps = steps
        walkText?.text = "Walking: ${Fmt.km(Prefs.stepsToM(this, steps))} km"

        val active = RideService.isActive(this)
        rideButton?.apply {
            text = if (active) "Stop ride" else "Start ride"
            background = rounded(if (active) "#C62828" else "#2E7D32")
            setTextColor(Color.WHITE)
        }
        if (active) {
            val start = RideService.activeStart(this) ?: System.currentTimeMillis()
            val secs = (System.currentTimeMillis() - start) / 1000
            val dist = RideService.activeDistance(this)
            val avg = if (secs > 0) dist / secs * 3.6 else 0.0
            val gps = if (RideService.running && !RideService.gpsFix) "\nWaiting for GPS signal…" else ""
            rideLive?.text = "Time ${Fmt.duration(secs)}   ·   ${Fmt.km(dist)} km   ·   ${Fmt.kmh(avg)} km/h$gps"
        } else {
            rideLive?.text = ""
        }
        val (from, to) = dayRangeMs(today, today.plusDays(1))
        val rides = Db.get(this).rides(from, to)
        rideToday?.text = if (rides.isEmpty()) "No rides today" else
            "Today: ${rides.size} ride(s), ${Fmt.km(rides.sumOf { it.distanceM })} km, ${Fmt.duration(rides.sumOf { it.durationS })}"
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

    // ---------- History ----------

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
        1 -> {
            val last = end.minusDays(1)
            start.format(DateTimeFormatter.ofPattern("d MMM", loc)) + " – " +
                last.format(DateTimeFormatter.ofPattern("d MMM yyyy", loc))
        }
        2 -> start.format(DateTimeFormatter.ofPattern("MMMM yyyy", loc))
        else -> start.year.toString()
    }

    private fun showHistory() {
        val today = LocalDate.now()
        val col = column()

        val modes = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("Day", "Week", "Month", "Year").forEachIndexed { i, t ->
            modes.addView(Button(this).apply {
                text = t
                isAllCaps = false
                background = rounded(if (i == histMode) "#2E7D32" else "#E0E0E0")
                setTextColor(if (i == histMode) Color.WHITE else Color.parseColor("#212121"))
                setOnClickListener { histMode = i; showHistory() }
            }, LinearLayout.LayoutParams(0, dp(44), 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
        }
        col.addView(modes)

        val start = periodStart(histMode, histAnchor)
        val end = periodEnd(histMode, start)
        val canNext = end <= today

        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(4))
        }
        nav.addView(Button(this).apply {
            text = "◀"
            setOnClickListener { histAnchor = shift(histMode, start, -1); showHistory() }
        }, LinearLayout.LayoutParams(dp(64), dp(48)))
        nav.addView(label(periodLabel(histMode, start, end), 17f, "#212121").apply {
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { histAnchor = today; showHistory() }
        }, LinearLayout.LayoutParams(0, WRAP, 1f))
        nav.addView(Button(this).apply {
            text = "▶"
            isEnabled = canNext
            alpha = if (canNext) 1f else 0.3f
            setOnClickListener { histAnchor = shift(histMode, start, 1); showHistory() }
        }, LinearLayout.LayoutParams(dp(64), dp(48)))
        col.addView(nav)

        val db = Db.get(this)
        val stepsMap = db.stepsBetween(start, end)
        val (fromMs, toMs) = dayRangeMs(start, end)
        val rides = db.rides(fromMs, toMs)

        // Walking summary
        val totalSteps = stepsMap.values.sum()
        val lastCounted = if (end > today) today.plusDays(1) else end
        val days = java.time.temporal.ChronoUnit.DAYS.between(start, lastCounted).coerceAtLeast(1)
        val goal = Prefs.goal(this)
        val goalDays = stepsMap.values.count { it >= goal }
        col.addView(header("Walking"))
        val w = card()
        w.addView(label("${Fmt.int(totalSteps)} steps   ·   ${Fmt.km(Prefs.stepsToM(this, totalSteps))} km", 18f, "#212121"))
        if (histMode != 0) {
            w.addView(label("Average ${Fmt.int(totalSteps / days)} steps/day   ·   goal reached on $goalDays day(s)", 15f, "#757575"))
        } else {
            w.addView(label(if (totalSteps >= goal) "Goal reached" else "Goal: ${Fmt.int(goal.toLong())}", 15f, "#757575"))
        }
        col.addView(w)

        // Cycling summary
        val rideDist = rides.sumOf { it.distanceM }
        val rideSecs = rides.sumOf { it.durationS }
        col.addView(header("Cycling"))
        val c = card()
        if (rides.isEmpty()) {
            c.addView(label("No rides", 16f, "#757575"))
        } else {
            c.addView(label("${rides.size} ride(s)   ·   ${Fmt.km(rideDist)} km", 18f, "#212121"))
            val avg = if (rideSecs > 0) rideDist / rideSecs * 3.6 else 0.0
            c.addView(label("Time ${Fmt.duration(rideSecs)}   ·   average ${Fmt.kmh(avg)} km/h", 15f, "#757575"))
        }
        col.addView(c)

        // Breakdown
        when (histMode) {
            0 -> if (rides.isNotEmpty()) {
                col.addView(header("Rides"))
                val list = card()
                val tf = DateTimeFormatter.ofPattern("HH:mm", loc)
                for (r in rides) {
                    val t = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(r.startMs), ZoneId.systemDefault())
                    list.addView(label("${t.format(tf)}   ${Fmt.km(r.distanceM)} km   ${Fmt.duration(r.durationS)}   ${Fmt.kmh(r.avgKmh)} km/h", 15f, "#212121"))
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
                    val rideTxt = if (km > 0) "   ·   ride ${Fmt.km(km)} km" else ""
                    val day = d
                    list.addView(label("${d.format(df)}   ${Fmt.int(s)} steps$rideTxt", 15f, if (s >= goal) "#1B5E20" else "#212121").apply {
                        setPadding(0, dp(6), 0, dp(6))
                        setOnClickListener { histMode = 0; histAnchor = day; showHistory() }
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
                    val rideTxt = if (km > 0) "   ·   ride ${Fmt.km(km)} km" else ""
                    val month = m
                    list.addView(label("${m.format(mf)}   ${Fmt.int(s)} steps$rideTxt", 15f, "#212121").apply {
                        setPadding(0, dp(6), 0, dp(6))
                        setOnClickListener { histMode = 2; histAnchor = month; showHistory() }
                    })
                    m = mEnd
                }
                col.addView(list)
            }
        }
        setPage(col)
    }

    // ---------- Settings ----------

    private fun showSettings() {
        val col = column()

        col.addView(header("Goal and height"))
        val g = card()
        g.addView(label("Daily step goal", 15f, "#757575"))
        val goalEdit = numberField(Prefs.goal(this).toString())
        g.addView(goalEdit)
        g.addView(label("Height (cm) — used to estimate step length", 15f, "#757575"))
        val heightEdit = numberField(if (Prefs.heightSet(this)) Prefs.heightCm(this).toString() else "")
        heightEdit.hint = "e.g. 170"
        g.addView(heightEdit)
        g.addView(button("Save") {
            val goal = goalEdit.text.toString().toIntOrNull()
            val h = heightEdit.text.toString().toIntOrNull()
            if (goal == null || goal !in 100..100_000) { toast("Goal must be between 100 and 100,000."); return@button }
            if (h == null || h !in 100..250) { toast("Height must be between 100 and 250 cm."); return@button }
            Prefs.setGoal(this, goal)
            Prefs.setHeightCm(this, h)
            toast("Saved")
            showSettings()
        })
        g.addView(label(
            "Estimated step length: ${String.format(loc, "%.0f", Prefs.stepLengthM(this) * 100)} cm (height × 0.415).",
            14f, "#757575"
        ))
        col.addView(g)

        col.addView(header("Reliable step counting"))
        val r = card()
        r.addView(status("Physical activity permission", Perms.hasActivity(this)))
        r.addView(status("Notifications permission", Perms.hasNotifications(this)))
        r.addView(status("Battery optimisation off", ignoringBattery()))
        r.addView(status("Step counting service running", StepService.running))
        r.addView(button("Grant permissions") { askBasicPermissions() })
        r.addView(button("Turn off battery optimisation") { requestBatteryExemption() })
        r.addView(button("Xiaomi: Autostart") { openAutostart() })
        r.addView(button("App info (battery: No restrictions)") { openAppInfo() })
        val last = Db.get(this).getState("last_update")?.toLongOrNull()
        if (last != null) {
            val t = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(last), ZoneId.systemDefault())
            r.addView(label("Last step reading: ${t.format(DateTimeFormatter.ofPattern("d MMM HH:mm:ss", loc))}", 14f, "#757575"))
        }
        col.addView(r)

        col.addView(header("Data"))
        val d = card()
        d.addView(label("All data stays on this phone. Export a CSV to keep a copy.", 15f, "#757575"))
        d.addView(button("Export CSV") { exportCsv() })
        d.addView(label("Import past daily steps from Health Connect. For each day, the larger total is kept, so steps are never counted twice.", 15f, "#757575"))
        d.addView(button("Import from Health Connect") { startHealthImport() })
        if (importStatus.isNotEmpty()) d.addView(label(importStatus, 14f, "#212121"))
        col.addView(d)

        val version = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { "?" }
        col.addView(label("Walk & Ride v$version", 13f, "#9E9E9E").apply { gravity = Gravity.CENTER })
        setPage(col)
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
                toast("Health Connect error: ${e.message}")
            }
        }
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
        if (requestCode == REQ_HEALTH) {
            val granted = HealthImport.contract.parseResult(resultCode, data)
            if (HealthImport.STEPS_READ in granted) runImport()
            else toast("Step access was not allowed in Health Connect.")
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

    // ---------- helpers ----------

    private fun dayRangeMs(from: LocalDate, toExcl: LocalDate): Pair<Long, Long> {
        val z = ZoneId.systemDefault()
        return from.atStartOfDay(z).toInstant().toEpochMilli() to toExcl.atStartOfDay(z).toInstant().toEpochMilli()
    }

    private fun setPage(col: LinearLayout) {
        if (tab != 0) {
            ring = null; walkText = null; warnBox = null; rideButton = null
            rideLive = null; rideToday = null; todayDate = null
        }
        content.removeAllViews()
        content.addView(ScrollView(this).apply { addView(col) })
    }

    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(24))
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(12))
        background = rounded("#FFFFFF")
        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(8) }
    }

    private fun header(t: String) = label(t, 14f, "#2E7D32").apply {
        setTypeface(null, Typeface.BOLD)
        isAllCaps = true
        setPadding(dp(4), dp(16), 0, dp(6))
    }

    private fun label(t: String, size: Float, color: String) = TextView(this).apply {
        text = t
        textSize = size
        setTextColor(Color.parseColor(color))
        setPadding(0, dp(3), 0, dp(3))
    }

    private fun status(t: String, ok: Boolean) =
        label((if (ok) "✓  " else "✗  ") + t, 15f, if (ok) "#1B5E20" else "#C62828")

    private fun button(t: String, onClick: () -> Unit) = Button(this).apply {
        text = t
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun warning(t: String, action: String?, onClick: (() -> Unit)?): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(8), dp(8))
            background = rounded("#FFF3E0")
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) }
        }
        box.addView(label(t, 14f, "#E65100"), LinearLayout.LayoutParams(0, WRAP, 1f))
        if (action != null && onClick != null) {
            box.addView(Button(this).apply {
                text = action
                isAllCaps = false
                setOnClickListener { onClick() }
            })
        }
        return box
    }

    private fun numberField(v: String) = EditText(this).apply {
        setText(v)
        inputType = InputType.TYPE_CLASS_NUMBER
        textSize = 18f
    }

    private fun rounded(color: String) = GradientDrawable().apply {
        setColor(Color.parseColor(color))
        cornerRadius = dp(12).toFloat()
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
    }
}
