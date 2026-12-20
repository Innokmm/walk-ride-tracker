package app.walkride

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Encrypts the GitHub token with a key kept in the Android Keystore (never leaves the phone). */
object Secure {
    private const val ALIAS = "walkride_backup_key"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        kg.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return kg.generateKey()
    }

    fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(c.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP)
    }

    fun decrypt(stored: String): String? = try {
        val parts = stored.split(":")
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
        String(c.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
    } catch (e: Exception) {
        null
    }
}

object BackupPrefs {
    private fun p(ctx: Context) = ctx.getSharedPreferences("backup", Context.MODE_PRIVATE)
    fun enabled(ctx: Context) = p(ctx).getBoolean("on", false)
    fun setEnabled(ctx: Context, v: Boolean) {
        val e = p(ctx).edit().putBoolean("on", v)
        if (v && !p(ctx).contains("enabled_at")) e.putLong("enabled_at", System.currentTimeMillis())
        e.apply()
    }
    fun enabledAt(ctx: Context) = p(ctx).getLong("enabled_at", System.currentTimeMillis())
    fun repo(ctx: Context): String = p(ctx).getString("repo", "") ?: ""
    fun setRepo(ctx: Context, v: String) = p(ctx).edit().putString("repo", v.trim()).apply()
    fun hasToken(ctx: Context) = p(ctx).contains("token")
    fun token(ctx: Context): String? = p(ctx).getString("token", null)?.let { Secure.decrypt(it) }
    fun setToken(ctx: Context, v: String) = p(ctx).edit().putString("token", Secure.encrypt(v.trim())).apply()
    fun lastSuccess(ctx: Context) = p(ctx).getLong("last_ok", 0L)
    fun setLastSuccess(ctx: Context, v: Long) = p(ctx).edit().putLong("last_ok", v).remove("last_error").apply()
    fun lastError(ctx: Context): String? = p(ctx).getString("last_error", null)
    fun setLastError(ctx: Context, v: String) =
        p(ctx).edit().putString("last_error", v).putLong("last_error_at", System.currentTimeMillis()).apply()
    fun lastErrorAt(ctx: Context) = p(ctx).getLong("last_error_at", 0L)
    fun lastResult(ctx: Context): String? = p(ctx).getString("last_result", null)
    fun setLastResult(ctx: Context, v: String) = p(ctx).edit().putString("last_result", v).apply()
    fun lastOverdueNotice(ctx: Context) = p(ctx).getLong("last_notice", 0L)
    fun setLastOverdueNotice(ctx: Context, v: Long) = p(ctx).edit().putLong("last_notice", v).apply()

    /** Days since the last successful backup (or since backup was turned on). */
    fun daysWithout(ctx: Context): Long {
        val since = if (lastSuccess(ctx) > 0) lastSuccess(ctx) else enabledAt(ctx)
        return (System.currentTimeMillis() - since) / 86_400_000L
    }
    fun overdue(ctx: Context) = enabled(ctx) && daysWithout(ctx) >= 3
}

/** Minimal GitHub REST client for the Contents API. */
class GitHub(private val repo: String, private val token: String) {
    private fun call(method: String, url: String, body: String?, accept: String): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 20_000
        c.readTimeout = 30_000
        c.setRequestProperty("Authorization", "Bearer $token")
        c.setRequestProperty("Accept", accept)
        c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        c.setRequestProperty("User-Agent", "walk-ride-tracker")
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val code = c.responseCode
        val stream = if (code < 400) c.inputStream else c.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        c.disconnect()
        return code to text
    }

    private fun contents(path: String) = "https://api.github.com/repos/$repo/contents/$path"

    private fun fail(code: Int, text: String): Nothing {
        val msg = when (code) {
            401 -> "GitHub rejected the token (wrong or expired)."
            403 -> "The token has no write access to this repository."
            404 -> "Repository not found, or the token can't see it."
            else -> "GitHub error $code: " + (try { JSONObject(text).optString("message") } catch (e: Exception) { text.take(100) })
        }
        throw IOException(msg)
    }

    fun check() {
        val (code, text) = call("GET", "https://api.github.com/repos/$repo", null, "application/vnd.github+json")
        if (code != 200) fail(code, text)
        val perms = JSONObject(text).optJSONObject("permissions")
        if (perms != null && !perms.optBoolean("push", true)) throw IOException("The token has no write access to this repository.")
    }

    fun sha(path: String): String? {
        val (code, text) = call("GET", contents(path), null, "application/vnd.github+json")
        return when (code) {
            200 -> JSONObject(text).getString("sha")
            404 -> null
            else -> fail(code, text)
        }
    }

    fun put(path: String, content: String, sha: String?, message: String) {
        val body = JSONObject()
            .put("message", message)
            .put("content", Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
        if (sha != null) body.put("sha", sha)
        val (code, text) = call("PUT", contents(path), body.toString(), "application/vnd.github+json")
        if (code != 200 && code != 201) fail(code, text)
    }

    /** File names in a folder (empty if the folder doesn't exist). */
    fun list(dir: String): List<String> {
        val (code, text) = call("GET", contents(dir), null, "application/vnd.github+json")
        if (code == 404) return emptyList()
        if (code != 200) fail(code, text)
        val arr = JSONArray(text)
        return (0 until arr.length()).map { arr.getJSONObject(it) }.filter { it.optString("type") == "file" }.map { it.getString("name") }
    }

    fun raw(path: String): String {
        val (code, text) = call("GET", contents(path), null, "application/vnd.github.raw+json")
        if (code != 200) fail(code, text)
        return text
    }
}

/**
 * Backup layout in the repository (one CSV per month):
 *   steps/YYYY-MM.csv    date,steps
 *   hourly/YYYY-MM.csv   date,hour,steps
 *   rides/YYYY-MM.csv    start_ms,end_ms,distance_m,start_local,duration_min,distance_km,avg_kmh
 * Only files whose content changed since the last successful upload are sent.
 */
object Backup {
    private fun client(ctx: Context): GitHub {
        val repo = BackupPrefs.repo(ctx)
        val token = BackupPrefs.token(ctx)
        if (!repo.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"))) throw IOException("Set the repository as owner/name.")
        if (token.isNullOrBlank()) throw IOException("No GitHub token saved.")
        return GitHub(repo, token)
    }

    fun check(ctx: Context) = client(ctx).check()

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    fun buildFiles(ctx: Context): Map<String, String> {
        val db = Db.get(ctx)
        val files = sortedMapOf<String, StringBuilder>()
        fun file(path: String, header: String) = files.getOrPut(path) { StringBuilder(header).append('\n') }

        for ((day, steps) in db.allSteps()) {
            if (steps <= 0) continue
            file("steps/${day.take(7)}.csv", "date,steps").append("$day,$steps\n")
        }
        for ((day, hour, steps) in db.allHourly()) {
            file("hourly/${day.take(7)}.csv", "date,hour,steps").append("$day,$hour,$steps\n")
        }
        val zone = ZoneId.systemDefault()
        val tf = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        for (r in db.allRides()) {
            val start = LocalDateTime.ofInstant(Instant.ofEpochMilli(r.startMs), zone)
            val month = start.toLocalDate().toString().take(7)
            file("rides/$month.csv", "start_ms,end_ms,distance_m,start_local,duration_min,distance_km,avg_kmh").append(
                String.format(
                    Locale.US, "%d,%d,%.1f,%s,%.1f,%.2f,%.1f\n",
                    r.startMs, r.endMs, r.distanceM, start.format(tf), r.durationS / 60.0, r.distanceM / 1000, r.avgKmh
                )
            )
        }
        return files.mapValues { it.value.toString() }
    }

    /** Uploads changed months. Returns a short summary. */
    fun run(ctx: Context, force: Boolean = false): String {
        val gh = client(ctx)
        val db = Db.get(ctx)
        val files = buildFiles(ctx)
        var uploaded = 0
        for ((path, text) in files) {
            val hash = sha256(text)
            if (!force && db.getState("bk_$path") == hash) continue
            gh.put(path, text, gh.sha(path), "Backup $path")
            db.setState("bk_$path", hash)
            uploaded++
        }
        val now = System.currentTimeMillis()
        BackupPrefs.setLastSuccess(ctx, now)
        val summary = if (uploaded == 0) "Up to date, nothing new to upload." else "Uploaded $uploaded file(s)."
        BackupPrefs.setLastResult(ctx, summary)
        return summary
    }

    /** Merges data from the repository into the phone. Larger step totals win; rides are added if missing. */
    fun restore(ctx: Context): String {
        val gh = client(ctx)
        val db = Db.get(ctx)
        var days = 0
        var hours = 0
        var rides = 0
        for (name in gh.list("steps").filter { it.endsWith(".csv") }) {
            gh.raw("steps/$name").lineSequence().drop(1).forEach { line ->
                val p = line.split(",")
                if (p.size >= 2) {
                    val n = p[1].trim().toLongOrNull() ?: return@forEach
                    if (db.mergeStepsMax(LocalDate.parse(p[0].trim()), n)) days++
                }
            }
        }
        for (name in gh.list("hourly").filter { it.endsWith(".csv") }) {
            gh.raw("hourly/$name").lineSequence().drop(1).forEach { line ->
                val p = line.split(",")
                if (p.size >= 3) {
                    val h = p[1].trim().toIntOrNull() ?: return@forEach
                    val n = p[2].trim().toLongOrNull() ?: return@forEach
                    db.mergeHourlyMax(LocalDate.parse(p[0].trim()), h, n)
                    hours++
                }
            }
        }
        for (name in gh.list("rides").filter { it.endsWith(".csv") }) {
            gh.raw("rides/$name").lineSequence().drop(1).forEach { line ->
                val p = line.split(",")
                if (p.size >= 3) {
                    val s = p[0].trim().toLongOrNull() ?: return@forEach
                    val e = p[1].trim().toLongOrNull() ?: return@forEach
                    val d = p[2].trim().toDoubleOrNull() ?: return@forEach
                    if (db.addRideIfMissing(s, e, d)) rides++
                }
            }
        }
        return "Restored: $days day(s) updated, $hours hourly row(s) read, $rides ride(s) added."
    }
}

/** Daily backup (Wi-Fi only) and manual backups. */
class BackupWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val ctx = applicationContext
        val manual = inputData.getBoolean("manual", false)
        if (!manual && !BackupPrefs.enabled(ctx)) return Result.success()
        return try {
            Backup.run(ctx, inputData.getBoolean("force", false))
            ctx.getSystemService(NotificationManager::class.java)?.cancel(Notif.ID_BACKUP)
            Result.success()
        } catch (e: Exception) {
            BackupPrefs.setLastError(ctx, e.message ?: e.toString())
            val authProblem = e.message?.contains("token", ignoreCase = true) == true ||
                e.message?.contains("Repository", ignoreCase = true) == true
            if (!authProblem && runAttemptCount < 3) Result.retry() else Result.success()
        }
    }

    companion object {
        private const val DAILY = "backup-daily"
        private const val NOW = "backup-now"
        private const val CHECK = "backup-check"

        fun schedule(ctx: Context) {
            val wm = WorkManager.getInstance(ctx)
            if (!BackupPrefs.enabled(ctx)) {
                wm.cancelUniqueWork(DAILY)
                wm.cancelUniqueWork(CHECK)
                return
            }
            wm.enqueueUniquePeriodicWork(
                DAILY, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<BackupWorker>(1, TimeUnit.DAYS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build())
                    .build()
            )
            wm.enqueueUniquePeriodicWork(
                CHECK, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<BackupCheckWorker>(6, TimeUnit.HOURS).build()
            )
        }

        /**
         * Returns (next daily run time in ms or null, text about a pending manual backup or null).
         * Must be called off the main thread.
         */
        suspend fun status(ctx: Context): Pair<Long?, String?> {
            val wm = WorkManager.getInstance(ctx)
            val daily = try {
                wm.getWorkInfosForUniqueWorkFlow(DAILY).first()
                    .firstOrNull { !it.state.isFinished }?.nextScheduleTimeMillis
                    ?.takeIf { it in 1 until Long.MAX_VALUE }
            } catch (e: Exception) { null }
            val now = try {
                when (wm.getWorkInfosForUniqueWorkFlow(NOW).first().firstOrNull()?.state) {
                    WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> "⏳ Backup queued: waiting for a connection"
                    WorkInfo.State.RUNNING -> "⟳ Backing up…"
                    else -> null
                }
            } catch (e: Exception) { null }
            return daily to now
        }

        /** mobile = true allows any connection (mobile data); false waits for Wi-Fi. */
        fun runNow(ctx: Context, mobile: Boolean, force: Boolean = false) {
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                NOW, ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<BackupWorker>()
                    .setConstraints(
                        Constraints.Builder()
                            .setRequiredNetworkType(if (mobile) NetworkType.CONNECTED else NetworkType.UNMETERED)
                            .build()
                    )
                    .setInputData(workDataOf("manual" to true, "force" to force))
                    .build()
            )
        }
    }
}

/** Shows a reminder when no backup has succeeded for 3 days (at most once a day). */
class BackupCheckWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val ctx = applicationContext
        if (!BackupPrefs.overdue(ctx)) return Result.success()
        if (System.currentTimeMillis() - BackupPrefs.lastOverdueNotice(ctx) < 86_400_000L) return Result.success()
        BackupPrefs.setLastOverdueNotice(ctx, System.currentTimeMillis())
        BackupNotice.show(ctx)
        return Result.success()
    }
}

object BackupNotice {
    fun show(ctx: Context) {
        Notif.ensureChannels(ctx)
        val action = PendingIntent.getBroadcast(
            ctx, 10, Intent(ctx, BackupActionReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val open = PendingIntent.getActivity(
            ctx, 11, Intent(ctx, MainActivity::class.java).putExtra("tab", 2),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val days = BackupPrefs.daysWithout(ctx)
        val n = NotificationCompat.Builder(ctx, Notif.CH_BACKUP)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("No backup for $days days")
            .setContentText("Wi-Fi backup hasn't run. Back up now using mobile data?")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(open)
            .addAction(R.drawable.ic_stat, "Back up using mobile data", action)
            .build()
        try {
            ctx.getSystemService(NotificationManager::class.java)?.notify(Notif.ID_BACKUP, n)
        } catch (e: SecurityException) { }
    }
}

class BackupActionReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        BackupWorker.runNow(ctx, mobile = true)
        ctx.getSystemService(NotificationManager::class.java)?.cancel(Notif.ID_BACKUP)
    }
}
