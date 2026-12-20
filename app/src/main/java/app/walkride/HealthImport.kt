package app.walkride

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.widget.ScrollView
import android.widget.TextView
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.LocalDate
import java.time.Period

/**
 * One-way import of daily step totals from Health Connect.
 * Walk & Ride only reads steps; it never writes to Health Connect.
 */
object HealthImport {
    const val HISTORY_PERMISSION = "android.permission.health.READ_HEALTH_DATA_HISTORY"
    val STEPS_READ: String = HealthPermission.getReadPermission(StepsRecord::class)

    data class Result(val daysUpdated: Int, val daysFound: Int, val oldest: LocalDate?, val stoppedEarly: Boolean)

    fun status(ctx: Context): Int = HealthConnectClient.getSdkStatus(ctx)

    fun client(ctx: Context): HealthConnectClient = HealthConnectClient.getOrCreate(ctx)

    val contract = PermissionController.createRequestPermissionResultContract()

    fun historyAvailable(client: HealthConnectClient): Boolean =
        try {
            client.features.getFeatureStatus(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY) ==
                HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
        } catch (e: Exception) {
            false
        }

    fun permissionsToRequest(client: HealthConnectClient): Set<String> =
        if (historyAvailable(client)) setOf(STEPS_READ, HISTORY_PERMISSION) else setOf(STEPS_READ)

    suspend fun granted(client: HealthConnectClient): Set<String> =
        client.permissionController.getGrantedPermissions()

    /**
     * Reads daily totals, newest first, in 90-day chunks, going back up to 5 years.
     * Stops at the first chunk Health Connect refuses (e.g. older than its read limit).
     */
    suspend fun importSteps(ctx: Context, client: HealthConnectClient): Result {
        val db = Db.get(ctx)
        var end = LocalDate.now().plusDays(1)
        val limit = LocalDate.now().minusYears(5)
        var updated = 0
        var found = 0
        var oldest: LocalDate? = null
        var stoppedEarly = false
        var emptyChunks = 0
        while (end > limit) {
            val start = maxOf(end.minusDays(90), limit)
            val groups = try {
                client.aggregateGroupByPeriod(
                    AggregateGroupByPeriodRequest(
                        metrics = setOf(StepsRecord.COUNT_TOTAL),
                        timeRangeFilter = TimeRangeFilter.between(start.atStartOfDay(), end.atStartOfDay()),
                        timeRangeSlicer = Period.ofDays(1)
                    )
                )
            } catch (e: Exception) {
                stoppedEarly = true
                break
            }
            var any = false
            for (g in groups) {
                val n = g.result[StepsRecord.COUNT_TOTAL] ?: continue
                if (n <= 0) continue
                any = true
                found++
                val day = g.startTime.toLocalDate()
                if (oldest == null || day < oldest) oldest = day
                if (db.mergeStepsMax(day, n)) updated++
            }
            emptyChunks = if (any) 0 else emptyChunks + 1
            if (emptyChunks >= 4) break // a year with no data: assume nothing older
            end = start
        }
        return Result(updated, found, oldest, stoppedEarly)
    }
}

/** Shown by Health Connect when the user asks why Walk & Ride wants access. */
class PermissionsRationaleActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        val t = TextView(this).apply {
            textSize = 17f
            setTextColor(Color.parseColor("#212121"))
            setPadding((24 * d).toInt(), (48 * d).toInt(), (24 * d).toInt(), (24 * d).toInt())
            text = "Walk & Ride and Health Connect\n\n" +
                "Walk & Ride reads your daily step counts from Health Connect only when you tap " +
                "\"Import from Health Connect\", to add your past step history to the app.\n\n" +
                "It does not write anything to Health Connect and does not read any other health data.\n\n" +
                "All data stays on this phone. Walk & Ride has no accounts, no ads and no internet access. " +
                "You can remove this access at any time in Health Connect settings."
        }
        setContentView(ScrollView(this).apply { addView(t) })
    }
}
