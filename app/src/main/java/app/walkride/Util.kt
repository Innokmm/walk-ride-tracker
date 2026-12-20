package app.walkride

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import java.util.Locale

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
}

/** Progress ring for the daily step goal. */
class RingView(ctx: Context) : View(ctx) {
    var steps: Long = 0
        set(v) { field = v; invalidate() }
    var goal: Int = 10_000
        set(v) { field = v; invalidate() }

    private val d = resources.displayMetrics.density
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 18 * d; color = Color.parseColor("#E0E0E0")
    }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 18 * d; strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#2E7D32")
    }
    private val big = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER; textSize = 40 * d; color = Color.parseColor("#212121")
        isFakeBoldText = true
    }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER; textSize = 15 * d; color = Color.parseColor("#757575")
    }
    private val rect = RectF()

    override fun onDraw(c: Canvas) {
        val size = minOf(width, height).toFloat()
        val pad = 14 * d
        val left = (width - size) / 2 + pad
        val top = (height - size) / 2 + pad
        rect.set(left, top, left + size - 2 * pad, top + size - 2 * pad)
        c.drawArc(rect, 0f, 360f, false, track)
        val frac = if (goal > 0) steps.toFloat() / goal else 0f
        arc.color = Color.parseColor(if (frac >= 1f) "#1B5E20" else "#2E7D32")
        if (frac > 0f) c.drawArc(rect, -90f, 360f * frac.coerceAtMost(1f), false, arc)
        val cx = width / 2f
        val cy = height / 2f
        c.drawText(Fmt.int(steps), cx, cy + 8 * d, big)
        c.drawText("of ${Fmt.int(goal.toLong())} steps", cx, cy + 34 * d, small)
        if (frac >= 1f) c.drawText("Goal reached", cx, cy - 34 * d, small)
    }
}
