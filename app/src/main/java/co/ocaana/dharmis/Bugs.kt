package co.ocaana.dharmis

import android.Manifest
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.NotificationManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlin.concurrent.thread

/**
 * Silent bug reports to the control site (App bugs tab): crashes and freezes the app catches by itself, with this phone's details.
 * Nothing is shown to the person (shirin, 2026-12-08: no button, no notice).
 * Kept in a small queue on the phone until the control room has it, because the field often has no signal.
 */
object Bugs {
    private lateinit var file: File
    private val started = System.currentTimeMillis()
    private val lock = Any()
    @Volatile private var sending = false

    /** Catches any crash, saves it, then lets Android close the app as usual. It is sent the next time the app opens. */
    fun install(ctx: Context) {
        file = File(ctx.filesDir, "bugs.json")
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val sw = StringWriter(); e.printStackTrace(PrintWriter(sw))
                queue(JSONObject().put("kind", "crash").put("crash", sw.toString().take(8000)).put("screen", "thread " + t.name), ctx)
            } catch (_: Throwable) {}
            prev?.uncaughtException(t, e)
        }
    }

    /** Freezes ("not responding") and native crashes that Android recorded since the last open (Android 11 and later). */
    fun collectExits(ctx: Context) {
        if (Build.VERSION.SDK_INT < 30) return
        try {
            val sp = ctx.getSharedPreferences("dharmis", Context.MODE_PRIVATE)
            val since = sp.getLong("bugs_exit_seen", 0L)
            val list = ctx.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(ctx.packageName, 0, 10)
            for (e in list.filter { it.timestamp > since && it.reason in setOf(ApplicationExitInfo.REASON_ANR, ApplicationExitInfo.REASON_CRASH_NATIVE) }) {
                val what = if (e.reason == ApplicationExitInfo.REASON_ANR) "App not responding (froze)" else "Native crash"
                queue(JSONObject().put("kind", "crash").put("crash", "$what: ${e.description ?: ""}\n" + (e.traceInputStream?.bufferedReader()?.use { it.readText().take(6000) } ?: "")).put("screen", "process exit"), ctx)
            }
            list.maxOfOrNull { it.timestamp }?.let { if (it > since) sp.edit().putLong("bugs_exit_seen", it).apply() }
        } catch (_: Throwable) {}
    }

    /**
     * Silent check-in: this phone's details and what is switched off that alerts need, so the control room can ask for it to be fixed.
     * Sent when something changed (a new build, a setting flipped, login) or after 12 hours; the person sees nothing.
     */
    fun checkIn(ctx: Context) {
        if (!Api.enabled) return
        val now = System.currentTimeMillis()
        if (now - lastCheck < 10 * 60_000L) return   // reopening the app often costs nothing
        lastCheck = now
        thread {   // off the main thread; no timers, services or wake locks: it runs only when the app is opened
            val sp = ctx.getSharedPreferences("dharmis", Context.MODE_PRIVATE)
            val id = sp.getString("install_id", null) ?: UUID.randomUUID().toString().replace("-", "").also { sp.edit().putString("install_id", it).apply() }
            val probs = problems(ctx)
            val key = probs.joinToString("|") + "#" + BuildConfig.BUILD_NUMBER + "#" + Store.token.isNotBlank() + "#" + Store.rank.value
            if (key == sp.getString("checkin_key", "") && now - sp.getLong("checkin_at", 0L) < 12 * 3600_000L) return@thread
            val c = Api.sendPhone(JSONObject().put("install", id).put("device", device(ctx)).put("problems", JSONArray(probs)))
            if (c != null && c in 200..299) sp.edit().putString("checkin_key", key).putLong("checkin_at", now).apply()
        }
    }
    @Volatile private var lastCheck = 0L

    /** Short plain sentences, each something the control room can ask the person to switch on. Alert-related checks apply only to people who get alerts. */
    fun problems(ctx: Context): List<String> {
        val out = ArrayList<String>()
        fun chk(msg: String, bad: () -> Boolean) { try { if (bad()) out.add(msg) } catch (_: Throwable) {} }
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val alerts = Store.alertUser && Store.token.isNotBlank()
        chk("Google Play services is missing or out of date, so the siren push cannot reach this phone") { alerts && com.google.android.gms.common.GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(ctx) != com.google.android.gms.common.ConnectionResult.SUCCESS }
        chk("Notifications are switched off for DharmIS, so no alert can show") { alerts && !nm.areNotificationsEnabled() }
        chk("The High and Medium alert (siren) notification channel is switched off") { alerts && Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel("alert_siren_v1")?.importance == NotificationManager.IMPORTANCE_NONE }
        chk("The siren sound for High and Medium alerts is turned down, so it will not ring loudly") { alerts && Build.VERSION.SDK_INT >= 26 && (nm.getNotificationChannel("alert_siren_v1")?.importance ?: NotificationManager.IMPORTANCE_HIGH) in 1 until NotificationManager.IMPORTANCE_HIGH }
        chk("The Medium alert notification channel is switched off") { alerts && Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel("alert_medium_v1")?.importance == NotificationManager.IMPORTANCE_NONE }
        chk("Do Not Disturb is on, so alerts may be silent") { alerts && nm.currentInterruptionFilter > NotificationManager.INTERRUPTION_FILTER_ALL }
        chk("Battery saver is on for the app: the phone may stop alerts when idle") { alerts && !ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName) }
        chk("Phone power saving mode is on") { alerts && ctx.getSystemService(PowerManager::class.java).isPowerSaveMode }
        chk("Background use of the app is restricted by the phone") { alerts && Build.VERSION.SDK_INT >= 28 && ctx.getSystemService(ActivityManager::class.java).isBackgroundRestricted }
        chk("Data saver is on, so the app may not get alerts in the background") { alerts && ctx.getSystemService(ConnectivityManager::class.java).restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED }
        chk("The phone has put the app in a rarely-run group, so alerts may be delayed") { alerts && Build.VERSION.SDK_INT >= 28 && ctx.getSystemService(UsageStatsManager::class.java).appStandbyBucket >= UsageStatsManager.STANDBY_BUCKET_RARE }
        chk("Location permission is not given, so Go cannot show the way to an alert") { alerts && ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED }
        chk("The app cannot reach the control room") { Store.token.isNotBlank() && !Store.online.value }
        chk("The phone's time zone is not India time, so alert times will look wrong") { TimeZone.getDefault().getOffset(System.currentTimeMillis()) != 19_800_000 }
        chk("Less than 200 MB of storage is free") { ctx.filesDir.usableSpace < 200L * 1048576 }
        return out
    }

    private fun queue(o: JSONObject, ctx: Context) = synchronized(lock) {
        o.put("id", UUID.randomUUID().toString().replace("-", "")).put("at", System.currentTimeMillis()).put("device", device(ctx))
        val a = read(); a.put(o)
        file.writeText(JSONArray((maxOf(0, a.length() - 30) until a.length()).map { a.get(it) }).toString())   // keep the newest 30 if a phone stays offline for long
    }

    private fun read() = try { if (file.exists()) JSONArray(file.readText()) else JSONArray() } catch (_: Exception) { JSONArray() }

    /** Sends whatever is waiting. Safe to call often. */
    fun flush() {
        if (!::file.isInitialized || !Api.enabled || sending || !file.exists() || file.length() < 3) return   // nothing waiting: no thread, no network
        sending = true
        thread {
            try {
                val a = synchronized(lock) { read() }
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i)
                    val code = Api.sendBug(o)
                    // 2xx: the control room has it. 4xx: it will never be taken, so do not try again. No answer or 5xx: keep it for next time.
                    if (code != null && code in 200..499) synchronized(lock) { val left = read(); file.writeText(JSONArray((0 until left.length()).map { left.getJSONObject(it) }.filter { it.optString("id") != o.optString("id") }).toString()) }
                    if (code == null) break
                }
            } catch (_: Exception) { } finally { sending = false }
        }
    }

    /** The phone and app details that help find a bug. No location and no contacts; the person is known from their login. */
    fun device(ctx: Context): JSONObject {
        val o = JSONObject()
        fun put(k: String, v: () -> Any?) { try { v()?.let { o.put(k, it) } } catch (_: Throwable) {} }
        put("manufacturer") { Build.MANUFACTURER }; put("model") { Build.MODEL }; put("brand") { Build.BRAND }; put("device") { Build.DEVICE }
        put("android") { Build.VERSION.RELEASE }; put("sdk") { Build.VERSION.SDK_INT }; put("os_build") { Build.DISPLAY }
        put("security_patch") { Build.VERSION.SECURITY_PATCH }
        put("app_build") { BuildConfig.BUILD_NUMBER }; put("app_version") { BuildConfig.VERSION_NAME }
        val dm = ctx.resources.displayMetrics
        put("screen_px") { "${dm.widthPixels} x ${dm.heightPixels}" }
        put("screen_dp") { "${(dm.widthPixels / dm.density).toInt()} x ${(dm.heightPixels / dm.density).toInt()}" }
        put("density") { "${dm.densityDpi} dpi" }; put("font_scale") { ctx.resources.configuration.fontScale }
        put("language") { Locale.getDefault().toLanguageTag() }; put("time_zone") { TimeZone.getDefault().id }
        put("network") {
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            val c = cm.getNetworkCapabilities(cm.activeNetwork)
            when { c == null -> "None"; c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"; c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile data"; else -> "Other" }
        }
        put("battery") { ctx.getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) }
        put("charging") { ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)?.let { it > 0 } }
        val pm = ctx.getSystemService(PowerManager::class.java)
        put("power_saver") { pm.isPowerSaveMode }
        put("battery_optimised") { !pm.isIgnoringBatteryOptimizations(ctx.packageName) }
        put("notifications") { ctx.getSystemService(NotificationManager::class.java).areNotificationsEnabled() }
        put("location") { ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED }
        val mi = ActivityManager.MemoryInfo().also { ctx.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        put("ram_free_mb") { mi.availMem / 1048576 }; put("ram_total_mb") { mi.totalMem / 1048576 }
        put("storage_free_mb") { ctx.filesDir.usableSpace / 1048576 }
        put("play_services") { com.google.android.gms.common.GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(ctx) == com.google.android.gms.common.ConnectionResult.SUCCESS }
        put("signed_in") { Store.token.isNotBlank() }; put("post") { Store.rank.value }; put("on_duty") { Store.onDuty.value }
        put("server") { Store.serverStatus.value.ifBlank { null } }
        put("last_ok") { Store.lastOk.value.takeIf { it > 0 }?.let { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(it)) } }
        put("theme") { listOf("Auto", "Light", "Dark")[Store.themeMode.value] }
        put("pending_reports") { Store.reports.count { !it.sent } }
        put("uptime_min") { (System.currentTimeMillis() - started) / 60000 }
        return o
    }
}
