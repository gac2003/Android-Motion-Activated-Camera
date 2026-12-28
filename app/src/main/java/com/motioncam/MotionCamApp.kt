package com.motioncam

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import com.motioncam.live.Live
import com.motioncam.live.LiveService

/** Knows whether any MotionCam screen is open: the live connection (viewer side) only runs then, or in "Stay connected". */
class MotionCamApp : Application() {
    companion object {
        /** A MotionCam screen is open (started). */
        @Volatile var foreground = false

        /**
         * Keeps the phone awake for a short piece of work that must finish (at most [maxMs]; Android ends it by itself
         * then): disconnecting, or one small write. Without it the phone can fall asleep half-way, still connected.
         */
        fun awake(ctx: Context, maxMs: Long, work: () -> Unit) {
            val lock = lock(ctx, maxMs)
            try { work() } finally { unlock(lock) }
        }

        private fun lock(ctx: Context, maxMs: Long): PowerManager.WakeLock? = try {
            ctx.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "motioncam:finish")
                .apply { setReferenceCounted(false); acquire(maxMs) }
        } catch (_: Exception) { null }

        private fun unlock(l: PowerManager.WakeLock?) { try { if (l?.isHeld == true) l.release() } catch (_: Exception) {} }

        /** Somebody is using MotionCam (a screen is open), or this phone is a camera at work: reading folders is worth it. */
        val inUse: Boolean get() = foreground || CameraService.instance != null

        /** Switching to another app for a moment keeps the connection this long. */
        private const val SWITCH_MS = 5_000L
        /** The screen went off: only long enough for what was just sent (a setting, "stopped watching") to get out. */
        private const val SCREEN_OFF_MS = 1_500L
    }
    private var started = 0
    /** A screen was opened since MotionCam started (not only a push or a job). */
    private var opened = false
    private val ui = Handler(Looper.getMainLooper())
    private var lastTrimLog = 0L

    /** Android is short of memory: worth knowing if MotionCam is then stopped. */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW && level != TRIM_MEMORY_UI_HIDDEN && System.currentTimeMillis() - lastTrimLog > 10 * 60_000L) {
            lastTrimLog = System.currentTimeMillis()
            Health.log(this, "Android is low on memory (level $level)")
        }
    }
    private var leaving: PowerManager.WakeLock? = null
    private val idle = Runnable {
        if (started == 0 && !LiveService.running) { Live.viewerActive = false; Live.refresh(this) }
        // in the background while monitoring: camera duty (Stay connected stops following the other cameras)
        else if (started == 0 && CameraService.watching) { Live.cameraDuty = true; Live.refresh(this) }
        if (started == 0) {
            try { com.motioncam.remote.StreamCache.leave() } catch (_: Exception) {}   // clips fetched in advance: not any more
            com.motioncam.cloud.Recent.changed()   // (frees its lists)
            BatteryLog.left(this)
        }
        // the disconnect goes out on the connection's own thread
        ui.postDelayed({ if (started == 0) { unlock(leaving); leaving = null } }, 500)
    }

    /**
     * The last MotionCam screen closed, or the phone was locked with one open: disconnect soon, while the phone is still
     * awake. Android's timers stand still while the phone sleeps, so the 20 s it used to wait here could take far longer
     * after locking the phone, and all that time the open connection woke it for everything the cameras sent (which also makes
     * them send more: they report every minute instead of every five while a phone is connected).
     */
    private fun left() {
        ui.removeCallbacks(idle)
        val screenOn = try { getSystemService(PowerManager::class.java).isInteractive } catch (_: Exception) { true }
        val wait = if (screenOn) SWITCH_MS else SCREEN_OFF_MS
        unlock(leaving); leaving = lock(this, wait + 3_000)
        ui.postDelayed(idle, wait)
    }

    override fun onCreate() {
        super.onCreate()
        Health.install(this)
        // TODO-REMOVE (AI leftovers): dead weight once every phone runs 1.1.87 or later and the camera has uploaded a clip. See TODO-REMOVE.md in the project folder for the full list and how to remove it.
        Leftovers.clean(this)   // once: what the removed AI builds left on this phone
        Recorder.resume(this)   // a diagnostics recording under way carries on
        // worth logging on a camera phone (an unexpected restart matters there); a viewer phone starts often (each push)
        if (Health.wanted(this) || Prefs(this).liveCamera) Health.log(this, "MotionCam started" + if (Health.wanted(this)) " (monitoring was on)" else "")
        else Diagnostics.count("app process started")
        // push alerts (own build with a push key). Only what receiving one needs: on a phone short of memory a push often
        // has to start MotionCam first; signing in, the push address and the 15-minute check wait until it is really used
        try { com.motioncam.live.Push.init(this) } catch (_: Exception) {}
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(a: Activity) {
                started++
                foreground = true
                ui.removeCallbacks(idle)
                unlock(leaving); leaving = null
                if (started == 1) {
                    BatteryLog.back(this@MotionCamApp)
                    if (!opened) { opened = true; try { com.motioncam.live.AlertCheckJob.schedule(a) } catch (_: Exception) {} }   // 15-minute alert check
                    Live.viewerActive = true
                    try { Live.refresh(this@MotionCamApp) } catch (_: Exception) {}
                    if (Prefs(a).liveOn && Prefs(a).liveStay) LiveService.start(a)
                    com.motioncam.remote.TransferQueue.start(a)   // moves / copies left from before continue
                }
            }
            override fun onActivityStopped(a: Activity) {
                started = (started - 1).coerceAtLeast(0)
                foreground = started > 0
                if (started == 0) left()
            }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityResumed(a: Activity) {
                // any screen but camera mode: this phone is being used as a viewer again
                if (a !is MainActivity && Live.cameraDuty) { Live.cameraDuty = false; try { Live.refresh(a) } catch (_: Exception) {} }
                com.motioncam.live.AlertInbox.front = java.lang.ref.WeakReference(a)
                Ui.statusBarForOrientation(a)
            }
            override fun onActivityPaused(a: Activity) { if (com.motioncam.live.AlertInbox.front?.get() === a) com.motioncam.live.AlertInbox.front = null }
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
    }
}
