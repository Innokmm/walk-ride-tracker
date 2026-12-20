package app.walkride

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import java.time.LocalDate
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max

object Fmt {
    private val loc: Locale = Locale.forLanguageTag("en-NZ")
    fun int(n: Long): String = String.format(loc, "%,d", n)
    fun km(m: Double): String = String.format(loc, "%.2f", m / 1000.0)
    fun kmh(v: Double): String = String.format(loc, "%.1f", v)
    fun duration(s: Long): String {
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) String.format(loc, "%d:%02d:%02d", h, m, sec) else String.format(loc, "%d:%02d", m, sec)
    }
    fun compact(v: Float): String = when {
        v >= 10_000 -> String.format(loc, "%.0fk", v / 1000)
        v >= 1_000 -> String.format(loc, "%.1fk", v / 1000).replace(".0k", "k")
        else -> String.format(loc, "%.0f", v)
    }
    fun hhmm(mins: Int): String = String.format(loc, "%02d:%02d", mins / 60, mins % 60)
}

object Prefs {
    private fun p(ctx: Context) = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    fun goal(ctx: Context): Int = p(ctx).getInt("goal", 10_000)
    fun setGoal(ctx: Context, v: Int) = p(ctx).edit().putInt("goal", v).apply()
    fun heightCm(ctx: Context): Int = p(ctx).getInt("height_cm", 170)
    fun setHeightCm(ctx: Context, v: Int) = p(ctx).edit().putInt("height_cm", v).apply()
    fun heightSet(ctx: Context): Boolean = p(ctx).contains("height_cm")

    /** Step length estimate: height × 0.415 (a common rule of thumb for walking). */
    fun stepLengthM(ctx: Context): Double = heightCm(ctx) * 0.415 / 100.0
    fun stepsToM(ctx: Context, steps: Long): Double = steps * stepLengthM(ctx)

    /** 0 = follow system, 1 = light, 2 = dark. */
    fun theme(ctx: Context): Int = p(ctx).getInt("theme", 0)
    fun setTheme(ctx: Context, v: Int) = p(ctx).edit().putInt("theme", v).apply()

    fun reminderOn(ctx: Context, type: Int): Boolean = p(ctx).getBoolean("rem_on_$type", true)
    fun setReminderOn(ctx: Context, type: Int, v: Boolean) = p(ctx).edit().putBoolean("rem_on_$type", v).apply()
    fun reminderMinutes(ctx: Context, type: Int): Int =
        p(ctx).getInt("rem_min_$type", if (type == Reminders.GOAL) 18 * 60 else 21 * 60)
    fun setReminderMinutes(ctx: Context, type: Int, v: Int) = p(ctx).edit().putInt("rem_min_$type", v).apply()
}

/** Colours for light and dark themes. */
class Palette private constructor(val dark: Boolean) {
    private fun c(light: String, dark: String) = Color.parseColor(if (this.dark) dark else light)
    val bg = c("#EAF2EC", "#0F1411")
    val card = c("#FFFFFF", "#1A221D")
    val text = c("#1C2B22", "#E6EEE8")
    val sub = c("#5F7166", "#93A399")
    val accent = c("#2E7D32", "#66BB6A")
    val accentStrong = c("#1B5E20", "#A5D6A7")
    val accentSoft = c("#D3E9D5", "#24392A")
    val onAccent = c("#FFFFFF", "#0F1411")
    val track = c("#DCE7DE", "#2A352D")
    val chip = c("#DCE7DE", "#232D26")
    val warnBg = c("#FFF1DC", "#3A2A12")
    val warnText = c("#9A4A00", "#FFCC80")
    val danger = c("#C62828", "#EF5350")
    val streak = c("#E65100", "#FFB74D")
    val streakBg = c("#FFF3E6", "#33261A")

    companion object {
        fun isDark(ctx: Context): Boolean = when (Prefs.theme(ctx)) {
            1 -> false
            2 -> true
            else -> (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        }
        fun of(ctx: Context) = Palette(isDark(ctx))
    }
}

/** Goal streak: consecutive days at or above the current goal. */
object Streak {
    data class S(val current: Int, val best: Int, val todayMet: Boolean)

    fun compute(ctx: Context): S {
        val goal = Prefs.goal(ctx)
        val today = LocalDate.now()
        val map = Db.get(ctx).stepsBetween(LocalDate.of(2000, 1, 1), today.plusDays(1))
        val todayMet = (map[today] ?: 0L) >= goal
        // Today joins the streak once met; until then the streak runs to yesterday.
        var d = if (todayMet) today else today.minusDays(1)
        var cur = 0
        while ((map[d] ?: 0L) >= goal) {
            cur++
            d = d.minusDays(1)
        }
        var best = 0
        var run = 0
        var prev: LocalDate? = null
        for (day in map.filterValues { it >= goal }.keys.sorted()) {
            run = if (prev != null && prev.plusDays(1) == day) run + 1 else 1
            best = max(best, run)
            prev = day
        }
        return S(cur, max(best, cur), todayMet)
    }
}

/** Progress ring for the daily step goal. */
class RingView(ctx: Context, private val pal: Palette) : View(ctx) {
    var steps: Long = 0
        set(v) { field = v; invalidate() }
    var goal: Int = 10_000
        set(v) { field = v; invalidate() }

    private val d = resources.displayMetrics.density
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 20 * d; color = pal.track
    }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 20 * d; strokeCap = Paint.Cap.ROUND
    }
    private val big = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER; textSize = 44 * d; color = pal.text; isFakeBoldText = true
    }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER; textSize = 15 * d; color = pal.sub
    }
    private val badge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER; textSize = 15 * d; color = pal.accent; isFakeBoldText = true
    }
    private val rect = RectF()

    override fun onDraw(c: Canvas) {
        val size = minOf(width, height).toFloat()
        val pad = 16 * d
        val left = (width - size) / 2 + pad
        val top = (height - size) / 2 + pad
        rect.set(left, top, left + size - 2 * pad, top + size - 2 * pad)
        c.drawArc(rect, 0f, 360f, false, trackPaint)
        val frac = if (goal > 0) steps.toFloat() / goal else 0f
        arc.color = if (frac >= 1f) pal.accentStrong else pal.accent
        if (frac > 0f) c.drawArc(rect, -90f, 360f * frac.coerceAtMost(1f), false, arc)
        val cx = width / 2f
        val cy = height / 2f
        c.drawText(Fmt.int(steps), cx, cy + 10 * d, big)
        c.drawText("of ${Fmt.int(goal.toLong())} steps", cx, cy + 36 * d, small)
        val pct = (frac * 100).toInt()
        c.drawText(if (frac >= 1f) "Goal reached ✓" else "$pct%", cx, cy - 36 * d, badge)
    }
}

/** Simple bar chart with an optional dashed goal line. */
class BarChartView(ctx: Context, private val pal: Palette) : View(ctx) {
    var values: List<Float> = emptyList()
    var labels: List<String> = emptyList()
    var goal: Float? = null
    var onBarClick: ((Int) -> Unit)? = null

    private val d = resources.displayMetrics.density
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = pal.track; strokeWidth = 1 * d
    }
    private val goalPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = pal.streak; strokeWidth = 2 * d; style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(8 * d, 6 * d), 0f)
    }
    private val axisText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = pal.sub; textSize = 11 * d }
    private val goalText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = pal.streak; textSize = 11 * d; isFakeBoldText = true; textAlign = Paint.Align.RIGHT
    }
    private val rect = RectF()
    private val path = Path()
    private val leftPad get() = 36 * d
    private val bottomPad get() = 22 * d
    private val topPad get() = 16 * d

    private fun niceMax(v: Float): Float {
        if (v <= 0f) return 1000f
        val step = when {
            v <= 1_000 -> 250f
            v <= 5_000 -> 1_000f
            v <= 20_000 -> 2_500f
            else -> 5_000f
        }
        return ceil(v * 1.08f / step) * step
    }

    override fun onDraw(c: Canvas) {
        if (values.isEmpty()) return
        val chartW = width - leftPad - 4 * d
        val chartH = height - topPad - bottomPad
        val top = niceMax(max(values.maxOrNull() ?: 0f, goal ?: 0f))
        fun y(v: Float) = topPad + chartH * (1 - v / top)

        // Grid lines with labels
        for (i in 0..2) {
            val v = top * i / 2
            val yy = y(v)
            c.drawLine(leftPad, yy, width - 4 * d, yy, gridPaint)
            c.drawText(Fmt.compact(v), 2 * d, yy + 4 * d, axisText)
        }

        // Bars
        val slot = chartW / values.size
        val bw = slot * 0.62f
        val radius = minOf(bw / 2, 6 * d)
        for ((i, v) in values.withIndex()) {
            if (v <= 0f) continue
            val x = leftPad + slot * i + (slot - bw) / 2
            val met = goal != null && v >= goal!!
            barPaint.color = if (met) pal.accentStrong else pal.accent
            rect.set(x, y(v), x + bw, topPad + chartH)
            c.drawRoundRect(rect, radius, radius, barPaint)
            c.drawRect(x, rect.bottom - radius, x + bw, rect.bottom, barPaint)
        }

        // X labels (skip empty strings)
        axisText.textAlign = Paint.Align.CENTER
        for ((i, l) in labels.withIndex()) {
            if (l.isEmpty()) continue
            c.drawText(l, leftPad + slot * i + slot / 2, height - 6 * d, axisText)
        }
        axisText.textAlign = Paint.Align.LEFT

        // Dashed goal line
        goal?.let { g ->
            val gy = y(g)
            path.reset()
            path.moveTo(leftPad, gy)
            path.lineTo(width - 4 * d, gy)
            c.drawPath(path, goalPaint)
            c.drawText("Goal ${Fmt.compact(g)}", width - 4 * d, gy - 4 * d, goalText)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val cb = onBarClick ?: return false
        if (e.action == MotionEvent.ACTION_DOWN) return true
        if (e.action == MotionEvent.ACTION_UP && values.isNotEmpty()) {
            val slot = (width - leftPad - 4 * d) / values.size
            val i = ((e.x - leftPad) / slot).toInt()
            if (i in values.indices) cb(i)
            performClick()
            return true
        }
        return super.onTouchEvent(e)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
