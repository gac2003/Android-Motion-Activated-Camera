package com.motioncam

import android.graphics.Bitmap

/** Shares frames/flags between the camera engine, the on-screen UI and the web server. */
object FrameHub {
    /** Set by the UI while visible. Receives overlay bitmaps (null = clear the overlay). */
    @Volatile var overlaySink: ((Bitmap?) -> Unit)? = null
    /** UI wants focus peaking (FOCUS control open). */
    @Volatile var peaking = false
    /** UI wants the zone/motion view (ZONES control open). */
    @Volatile var showMotion = false
    /** UI wants the clip-picture area shown (THUMB control open). */
    @Volatile var showThumb = false

    /**
     * Smooth live video (WebRTC) wants frames: (width, height, fill an I420 buffer, rotation, timestamp ns). Called
     * on the analysis thread with every camera frame while someone watches; it takes at most 15 a second.
     */
    @Volatile var rtcSink: ((Int, Int, (org.webrtc.JavaI420Buffer) -> Unit, Int, Long) -> Unit)? = null

    private val clientCount = java.util.concurrent.atomic.AtomicInteger()
    private val hqCount = java.util.concurrent.atomic.AtomicInteger()
    /** Number of connected picture viewers (counted safely: they come and go on threads of their own). */
    val clients: Int get() = clientCount.get()
    /** A high-quality frame was asked for (live connection): full analysis resolution, high JPEG quality. */
    val hq: Int get() = hqCount.get()

    /** Counted as a viewer while [work] runs. */
    fun <T> asClient(highQuality: Boolean = false, work: () -> T): T {
        if (highQuality) hqCount.incrementAndGet()
        clientCount.incrementAndGet()
        try { return work() } finally { clientCount.decrementAndGet(); if (highQuality) hqCount.decrementAndGet() }
    }

    /**
     * Someone is waiting for the next picture right now: only then is one made. A phone watching over the live
     * connection takes one every 2 seconds, so making 5 a second for it was mostly for nobody.
     */
    @Volatile var wanted = false; private set
    private var waiting = 0   // guarded by lock

    private val lock = Object()
    private var jpeg: ByteArray? = null
    private var seq = 0L

    fun publishJpeg(bytes: ByteArray) {
        synchronized(lock) { jpeg = bytes; seq++; lock.notifyAll() }
    }

    fun latest(): ByteArray? = synchronized(lock) { jpeg }

    fun waitNext(after: Long, timeoutMs: Long): Pair<Long, ByteArray>? {
        val end = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            waiting++; wanted = true
            try {
                while (seq <= after || jpeg == null) {
                    val left = end - System.currentTimeMillis()
                    if (left <= 0) return null
                    lock.wait(left)
                }
                return Pair(seq, jpeg!!)
            } finally { waiting--; wanted = waiting > 0 }
        }
    }

    fun currentSeq(): Long = synchronized(lock) { seq }

    /** A picture taken from now on (never one from before), or null when the camera gives none in time. */
    fun fresh(timeoutMs: Long): ByteArray? = asClient { waitNext(currentSeq(), timeoutMs)?.second }
}
