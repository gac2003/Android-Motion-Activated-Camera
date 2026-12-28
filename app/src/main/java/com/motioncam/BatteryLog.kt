package com.motioncam

import android.content.Context
import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import android.os.health.HealthStats
import android.os.health.PackageHealthStats
import android.os.health.SystemHealthManager
import android.os.health.UidHealthStats
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * What MotionCam costs while it is closed, for Diagnostics:
 *  - [left] / [back]: each stretch with no MotionCam screen open (how long, processor time, data, pushes, and how long the
 *    live connection was open). Two readings per stretch, taken when a screen closes and opens anyway: nothing runs, and
 *    nothing wakes the phone, in between.
 *  - [android]: Android's own battery bookkeeping for this app (the numbers behind the phone's Battery screen), including
 *    what that screen's "background" time is made of. Read only while Diagnostics is open.
 */
object BatteryLog {
    private const val KEEP = 20
    private fun sp(ctx: Context) = ctx.getSharedPreferences("battery_log", Context.MODE_PRIVATE)

    // ------------------------------------------------------------------ the live connection, while closed

    private var connectedSince = 0L
    private var connectedMs = 0L

    /** The live connection was opened / closed (however often it's told). Counts sleep too: an open one wakes the phone. */
    @Synchronized
    fun connected(on: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (on) { if (connectedSince == 0L) connectedSince = now }
        else if (connectedSince != 0L) { connectedMs += now - connectedSince; connectedSince = 0L }
    }

    /** Total time connected since MotionCam started. */
    @Synchronized
    private fun connectedTotal() = connectedMs + if (connectedSince == 0L) 0L else SystemClock.elapsedRealtime() - connectedSince

    // ------------------------------------------------------------------ stretches with MotionCam closed

    private fun bytes(): Long {
        val uid = Process.myUid()
        return TrafficStats.getUidRxBytes(uid).coerceAtLeast(0) + TrafficStats.getUidTxBytes(uid).coerceAtLeast(0)
    }

    /** No screen is open any more (and the connection was closed). */
    fun left(ctx: Context) {
        try {
            sp(ctx).edit().putLong("at", System.currentTimeMillis()).putLong("real", SystemClock.elapsedRealtime())
                .putLong("cpu", Process.getElapsedCpuTime()).putInt("pid", Process.myPid()).putLong("bytes", bytes())
                .putLong("push", Diagnostics.counted("pushes received")).putLong("conn", connectedTotal()).apply()
        } catch (_: Exception) {}
    }

    /** A screen opens again: the stretch since [left] is one line. */
    fun back(ctx: Context) {
        try {
            val sp = sp(ctx)
            val at = sp.getLong("at", 0L)
            if (at == 0L) return
            val real = SystemClock.elapsedRealtime() - sp.getLong("real", 0L)
            val e = sp.edit().remove("at")
            // shorter than a minute says nothing; after a restart of the phone the readings don't compare
            if (real < 60_000L) { e.apply(); return }
            // Android ended MotionCam meanwhile and a push started it again: its own counts begin there
            val same = sp.getInt("pid", 0) == Process.myPid()
            fun since(key: String, now: Long) = if (same) now - sp.getLong(key, 0L) else now
            val f = SimpleDateFormat("EEE HH:mm", Locale.getDefault())
            val line = "%s–%s (%s)%s: processor %.1f s · data %.2f MB · %d pushes · connected %s".format(
                f.format(Date(at)), SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date()), dur(real), if (same) "" else " *",
                since("cpu", Process.getElapsedCpuTime()) / 1000.0, (bytes() - sp.getLong("bytes", 0L)).coerceAtLeast(0) / 1_000_000.0,
                since("push", Diagnostics.counted("pushes received")), dur(since("conn", connectedTotal())))
            e.putString("lines", ((sp.getString("lines", "") ?: "").lines().filter { it.isNotEmpty() } + line).takeLast(KEEP).joinToString("\n")).apply()
        } catch (_: Exception) {}
    }

    private fun dur(ms: Long): String {
        val s = (ms.coerceAtLeast(0) + 500) / 1000
        return when { s < 60 -> "$s s"; s < 3600 -> "${s / 60} min"; else -> "%d h %02d".format(s / 3600, s / 60 % 60) }
    }

    /** The stretches, newest first. */
    fun text(ctx: Context): String {
        val l = (sp(ctx).getString("lines", "") ?: "").lines().filter { it.isNotEmpty() }.reversed()
        if (l.isEmpty()) return "Nothing yet: close MotionCam for a while, then look here again."
        return l.joinToString("\n") + if (l.any { ") *:" in it }) "\n* Android had ended MotionCam meanwhile (counted from its last start)" else ""
    }

    // ------------------------------------------------------------------ Android's own numbers

    @Volatile private var androidText = "Reading…"
    @Volatile private var readAt = 0L

    /** Android's battery bookkeeping for MotionCam (read in the background, at most every 30 s, while this is asked for). */
    fun android(ctx: Context): String {
        val now = SystemClock.elapsedRealtime()
        if (readAt == 0L || now - readAt > 30_000L) {
            readAt = now
            val app = ctx.applicationContext
            Thread { androidText = try { read(app) } catch (e: Throwable) { "This phone doesn't share them (${e.javaClass.simpleName})" } }.start()
        }
        return androidText
    }

    private fun read(ctx: Context): String {
        val h: HealthStats = ctx.getSystemService(SystemHealthManager::class.java).takeMyUidSnapshot()
        fun m(k: Int) = if (h.hasMeasurement(k)) h.getMeasurement(k) else 0L
        fun t(k: Int) = if (h.hasTimer(k)) h.getTimerTime(k) else 0L
        fun mah(k: Int) = m(k) / 3_600_000.0
        val b = StringBuilder()
        fun line(k: String, v: String) { b.append(k.padEnd(28)).append(v).append('\n') }
        line("Counted over", dur(m(UidHealthStats.MEASUREMENT_REALTIME_BATTERY_MS)) + " on battery (" +
            dur(m(UidHealthStats.MEASUREMENT_REALTIME_SCREEN_OFF_BATTERY_MS)) + " screen off)")
        line("On screen", dur(t(UidHealthStats.TIMER_PROCESS_STATE_TOP_MS)))
        line("Locked with it on screen", dur(t(UidHealthStats.TIMER_PROCESS_STATE_TOP_SLEEPING_MS)))
        line("Service with notification", dur(t(UidHealthStats.TIMER_PROCESS_STATE_FOREGROUND_SERVICE_MS)))
        line("Working in the background", dur(t(UidHealthStats.TIMER_PROCESS_STATE_BACKGROUND_MS)))
        line("Asleep in memory", dur(t(UidHealthStats.TIMER_PROCESS_STATE_CACHED_MS)) + " (costs nothing)")
        line("Processor", dur(m(UidHealthStats.MEASUREMENT_USER_CPU_TIME_MS) + m(UidHealthStats.MEASUREMENT_SYSTEM_CPU_TIME_MS)) +
            " · about %.1f mAh".format(mah(UidHealthStats.MEASUREMENT_CPU_POWER_MAMS)))
        line("Wi-Fi", "↓%.1f ↑%.1f MB · %d packets".format(m(UidHealthStats.MEASUREMENT_WIFI_RX_BYTES) / 1e6, m(UidHealthStats.MEASUREMENT_WIFI_TX_BYTES) / 1e6,
            m(UidHealthStats.MEASUREMENT_WIFI_RX_PACKETS) + m(UidHealthStats.MEASUREMENT_WIFI_TX_PACKETS)) + " · about %.1f mAh".format(mah(UidHealthStats.MEASUREMENT_WIFI_POWER_MAMS)))
        line("Mobile data", "↓%.1f ↑%.1f MB".format(m(UidHealthStats.MEASUREMENT_MOBILE_RX_BYTES) / 1e6, m(UidHealthStats.MEASUREMENT_MOBILE_TX_BYTES) / 1e6) +
            " · radio on ${dur(t(UidHealthStats.TIMER_MOBILE_RADIO_ACTIVE))} · about %.1f mAh".format(mah(UidHealthStats.MEASUREMENT_MOBILE_POWER_MAMS)))
        line("Vibration", dur(t(UidHealthStats.TIMER_VIBRATOR)))
        fun timers(k: Int) = if (!h.hasTimers(k)) "none" else h.getTimers(k).entries.sortedByDescending { it.value.time }.take(6)
            .joinToString { "${it.key.substringAfterLast('/')} ${it.value.count}× ${dur(it.value.time)}" }.ifEmpty { "none" }
        line("Kept the phone awake", timers(UidHealthStats.TIMERS_WAKELOCKS_PARTIAL))
        line("Jobs", timers(UidHealthStats.TIMERS_JOBS))
        val alarms = if (!h.hasStats(UidHealthStats.STATS_PACKAGES)) 0L else h.getStats(UidHealthStats.STATS_PACKAGES).values.sumOf { p ->
            if (p.hasMeasurements(PackageHealthStats.MEASUREMENTS_WAKEUP_ALARMS_COUNT)) p.getMeasurements(PackageHealthStats.MEASUREMENTS_WAKEUP_ALARMS_COUNT).values.sum() else 0L
        }
        line("Alarms that woke the phone", alarms.toString())
        return b.toString().trimEnd()
    }
}
