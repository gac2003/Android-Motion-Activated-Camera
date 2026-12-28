package com.motioncam.live

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Base64
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.motioncam.cloud.Device
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Push alerts (Firebase Cloud Messaging): a camera tells your other phones the moment something happens, even with
 * MotionCam closed and without "Stay connected" or the 15-minute check.
 *
 * - Every phone that can receive registers its push address (token) in the network: devices/<phone>/push, sealed
 *   with the network key like everything else.
 * - A camera sends its alert-worthy events (motion, clip saved, too hot, charger unplugged, monitoring stopped)
 *   straight to those addresses through FCM's HTTP API, signed with a service account key that is only in your own
 *   build (MC_FCM_SERVICE_ACCOUNT, see SETUP.md). The event itself travels sealed: Google only sees which camera.
 * - The receiving phone opens it and alerts exactly as if it had been connected (its own alert settings, quiet
 *   hours and mutes apply), once: an event that also arrives over the live connection isn't alerted twice.
 *
 * Rate limits (per camera), so a busy scene can't flood your phones or the free quota: motion and clips at most every
 * 5 s each (the camera counts motion with gaps under 5 s as one) (a clip right after its motion alert always goes, to attach it), other kinds at most every 10 min each,
 * and never more than 240 pushes an hour. Newer pushes of a kind replace older undelivered ones (collapse key), and
 * motion pushes expire after an hour; silent repeats don't wake the phone, so they wait for it: all of them, up to 12 h.
 */
object Push {
    private val main = Handler(Looper.getMainLooper())

    /** Firebase's sender id: the project number inside the app id ("1:<number>:android:…"). */
    private val senderId: String? get() = LiveConfig.APP_ID.split(":").getOrNull(1)?.takeIf { it.all(Char::isDigit) && it.isNotEmpty() }
    val canReceive: Boolean get() = LiveConfig.configured && senderId != null
    val canSend: Boolean get() = canReceive && com.motioncam.BuildConfig.FCM_SERVICE_ACCOUNT.isNotEmpty()

    private fun sp(ctx: Context) = ctx.getSharedPreferences("push", Context.MODE_PRIVATE)
    fun token(ctx: Context): String? = sp(ctx).getString("token", null)

    // ------------------------------------------------------------------ receiving phone: registration

    /** At app start: FCM needs Firebase's default app (the live connection uses its own, named one). */
    fun init(ctx: Context) {
        if (!canReceive) return
        try {
            if (FirebaseApp.getApps(ctx).none { it.name == FirebaseApp.DEFAULT_APP_NAME }) {
                FirebaseApp.initializeApp(ctx.applicationContext, FirebaseOptions.Builder()
                    .setApiKey(LiveConfig.API_KEY).setApplicationId(LiveConfig.APP_ID).setProjectId(LiveConfig.PROJECT_ID)
                    .setDatabaseUrl(LiveConfig.DB_URL).setGcmSenderId(senderId!!).build())
            }
        } catch (_: Exception) {}
    }

    private var registered = false

    /** This phone's push address, once it takes part in a network (asked for once per start; a new one is also announced to us). */
    @Synchronized
    fun register(ctx: Context) {
        if (registered || !canReceive || !LiveNet.ready(ctx)) return
        registered = true
        val app = ctx.applicationContext
        try {
            FirebaseMessaging.getInstance().token
                .addOnSuccessListener { t -> if (!t.isNullOrEmpty()) saveToken(app, t) }
                .addOnFailureListener { registered = false }   // no internet yet: next time
        } catch (_: Exception) { registered = false }
    }

    /** A new push address: kept, and published for the cameras. */
    fun saveToken(ctx: Context, t: String) {
        if (token(ctx) == t) return   // the cameras have it: it is written on every connection
        sp(ctx).edit().putString("token", t).apply()
        if (Live.connected()) publish(ctx) else publishBriefly(ctx)
        AlertCheckJob.schedule(ctx)
    }

    /**
     * devices/<me>/push, only while the live connection is on ([Live.refresh] publishes it on every connection). Not
     * otherwise: MotionCam asks for its push address each time it starts (also when a push wakes it), and writing it
     * then opened a live connection that nothing closed for as long as Android kept MotionCam in memory.
     */
    fun publish(ctx: Context) {
        val t = token(ctx) ?: return
        if (!Live.connected()) return
        try { Live.ref(ctx, "devices/${Device.id(ctx)}/push")?.setValue(LiveNet.seal(ctx, t)) } catch (_: Exception) {}
    }

    /** A new push address while MotionCam is closed (rare): the cameras must learn it, so connect just to write it. */
    private fun publishBriefly(ctx: Context) {
        val app = ctx.applicationContext
        val t = token(app) ?: return
        if (!Live.enabled(app)) return
        fun go() = Live.briefly(app) { Live.ref(app, "devices/${Device.id(app)}/push")?.setValue(LiveNet.seal(app, t)) }
        // FCM tells us on its own thread (and keeps the phone awake until we return); at app start it's the main thread
        if (Looper.myLooper() == Looper.getMainLooper()) Thread { go() }.start() else go()
    }

    /** Every camera in the network pushes, and this phone can receive: the 15-minute check isn't needed. */
    fun covers(ctx: Context): Boolean = token(ctx) != null && sp(ctx).getBoolean("covered", false)

    fun setCovered(ctx: Context, on: Boolean) {
        if (sp(ctx).getBoolean("covered", false) == on) return
        sp(ctx).edit().putBoolean("covered", on).apply()
        AlertCheckJob.schedule(ctx)
    }

    // ------------------------------------------------------------------ receiving phone: a push arrived

    private var appCtx: Context? = null

    fun received(ctx: Context, data: Map<String, String>) {
        appCtx = ctx.applicationContext
        com.motioncam.Diagnostics.count("pushes received")
        if (data["x"] == "start") { remoteStartReceived(ctx, data); return }
        val cam = data["c"] ?: return
        if (cam == Device.id(ctx)) return
        val d = LiveNet.open(ctx, data["e"])?.let { try { JSONObject(it) } catch (_: Exception) { null } } ?: return   // not our network
        val t = data["t"]?.toLongOrNull() ?: return
        val key = data["k"]
        // the camera's decision (cameras that know this phone's "repeats are silent"): this one rings, or a silent repeat
        val ring = data["g"] == "1"; val repeat = data["r"] == "1"
        Live.phones.getOrPut(cam) { Live.Phone(cam) }.let { if (it.name.isEmpty()) it.name = data["n"] ?: "" }
        val type = d.optString("type")
        if (type in ActivityTypes.OVERVIEW && type != "clip") AlertInbox.noteEvent(ctx, cam, t - Live.serverOffset)
        // a repeat only comes as its clip: the motion itself is new in Activity too
        if (repeat) d.optLong("mt").takeIf { it > 0 }?.let { AlertInbox.noteEvent(ctx, cam, it - Live.serverOffset) }
        Live.markHandled(ctx, cam, t)
        // only a clip alert with its picture needs the live connection (to fetch the picture, ~10 KB): online just for that,
        // then offline again unless MotionCam is using it. Other alerts don't connect at all. The fetch happens while this
        // push is being handled (Android keeps the phone awake for that, also when it's locked: work left for later
        // was put on hold with the screen off, so the picture often never came); a picture that doesn't come in time
        // is fetched once more later ([AlertPictureJob]).
        if (type == "clip" && com.motioncam.Prefs(ctx).alertPicture) {
            // the picture came with the push (cameras on this version): shown at once, nothing to connect for
            val inline = data["p"]?.let { ClipThumbStore.openInline(ctx, cam, it, data["pp"] == "1") }
            if (inline != null) com.motioncam.Diagnostics.count("alert pictures in the push") else Live.hold(ctx)
            try { alertNow(Alerts.PIC_WAIT_MS + 1500) { done -> Alerts.onEvent(ctx, cam, t, d, key, inline, repeat = repeat, done = done) } }
            finally { if (inline == null) Live.letGo(ctx) }   // offline again before this push is over
            return
        }
        alertNow(3_000) { done -> Alerts.onEvent(ctx, cam, t, d, key, ring = ring, repeat = repeat, done = done) }
    }

    /**
     * Shows the alert on the main thread and waits for it (at most [maxMs]): the phone is only kept awake until the push
     * handler returns, so nothing may be left for afterwards (it would wait for the next time something wakes the phone).
     */
    private fun alertNow(maxMs: Long, show: (done: () -> Unit) -> Unit) {
        val shown = java.util.concurrent.CountDownLatch(1)
        main.post { try { show { shown.countDown() } } catch (_: Exception) { shown.countDown() } }
        try { shown.await(maxMs, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: Exception) {}
    }

    // ------------------------------------------------------------------ remote start (a failsafe for a camera that isn't running)

    /** This phone can be started by push: allowed here, a PIN, the overlay permission, and a push address. */
    fun remoteStartReady(ctx: Context): Boolean {
        val p = com.motioncam.Prefs(ctx)
        return p.liveCamera && p.liveRemoteStart && canReceive && token(ctx) != null && CameraLink.hasPin(ctx) &&
            android.provider.Settings.canDrawOverlays(ctx)
    }

    /** Another phone asks this camera to start monitoring (signed with its PIN; at most 10 minutes old; once). */
    private fun remoteStartReceived(ctx: Context, data: Map<String, String>) {
        if (data["to"] != Device.id(ctx)) return
        val sealed = data["e"] ?: return
        val d = LiveNet.open(ctx, sealed)?.let { try { JSONObject(it) } catch (_: Exception) { null } } ?: return
        val who = d.optString("byName").ifEmpty { "another phone" }
        fun refuse(why: String) = com.motioncam.Health.log(ctx, "Remote start by $who refused: $why")
        if (!remoteStartReady(ctx)) { refuse("Remote start is off (or not fully set up) on this phone"); return }
        if (!CameraLink.verifyStart(ctx, sealed, data["s"])) { refuse("wrong PIN"); return }
        val at = d.optLong("at")
        if (Math.abs(System.currentTimeMillis() - at) > 10 * 60_000L) { refuse("the request is too old"); return }
        if (at <= sp(ctx).getLong("startAt", 0L)) return   // already done
        sp(ctx).edit().putLong("startAt", at).apply()
        if (com.motioncam.CameraService.watching) { com.motioncam.Health.log(ctx, "Remote start by $who: already monitoring"); return }
        // stopped from another phone with the camera still on: just watch again
        if (com.motioncam.CameraService.resumeHere(ctx)) { com.motioncam.Health.log(ctx, "Remote start by $who: monitoring again"); return }
        com.motioncam.Health.log(ctx, "Remote start by $who")
        main.post {
            try {
                ctx.startActivity(Intent(ctx, com.motioncam.RemoteStartActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION).putExtra("by", who))
            } catch (e: Exception) { refuse("Android didn't let MotionCam open (${e.message})") }
        }
    }

    /**
     * Asks camera [cam] (push address [token]) to start, signed with its [pin]. [done] on the main thread: whether
     * FCM accepted it (delivery to the phone follows, usually within seconds).
     */
    fun sendStart(ctx: Context, cam: String, token: String, pin: String, done: (Boolean) -> Unit) {
        val app = ctx.applicationContext
        val payload = JSONObject().put("type", "start").put("by", Device.id(app)).put("byName", Device.name(app)).put("at", System.currentTimeMillis())
        val sealed = LiveNet.seal(app, payload.toString())
        val data = JSONObject().put("x", "start").put("to", cam).put("e", sealed).put("s", CameraLink.sign(cam, pin, sealed))
        Thread {
            val ok = try {
                val access = accessToken() ?: throw IllegalStateException("no access")
                post(access, JSONObject().put("message", JSONObject().put("token", token).put("data", data)
                    .put("android", JSONObject().put("priority", "HIGH").put("ttl", "600s")))) == 200
            } catch (_: Exception) { false }
            main.post { done(ok) }
        }.start()
    }

    private fun post(access: String, msg: JSONObject): Int {
        val c = URL("https://fcm.googleapis.com/v1/projects/${LiveConfig.PROJECT_ID}/messages:send").openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 10_000; c.readTimeout = 15_000
        c.setRequestProperty("Authorization", "Bearer $access")
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        c.outputStream.use { it.write(msg.toString().toByteArray()) }
        val code = c.responseCode
        c.disconnect()
        return code
    }

    // ------------------------------------------------------------------ camera: sending

    private val PUSHED = setOf("motion", "clip", "hot", "unplugged", "monitor_off", "monitor_paused", "safety_stop")
    private val lastOf = HashMap<String, Long>()
    private var motionSince = false
    private val sent = ArrayDeque<Long>()

    /** Is a push for [type] allowed now? ([noteSent] counts it once it really goes.) */
    @Synchronized
    private fun allow(type: String, now: Long): Boolean {
        while (sent.isNotEmpty() && now - sent.first() > 3_600_000L) sent.removeFirst()
        if (sent.size >= 240) return false
        val last = lastOf[type] ?: 0L
        return when (type) {
            "motion" -> now - last >= 5_000L
            "clip" -> motionSince || waiting.values.any { it.isNotEmpty() } || now - last >= 5_000L
            else -> now - last >= 10 * 60_000L
        }
    }

    @Synchronized
    private fun noteSent(type: String, now: Long) {
        lastOf[type] = now
        motionSince = type == "motion"
        sent.addLast(now)
    }

    /** A camera event was written ([key], at server time [t]): pushed to the other phones when worth it. */
    /** This phone's alert settings, published for the cameras: they push only what this phone will show. */
    fun alertPrefs(ctx: Context): JSONObject {
        val p = com.motioncam.Prefs(ctx)
        return JSONObject()
            // "inside MotionCam only" shows nothing while it's closed: no pushes needed at all
            .put("on", p.alertsOn && !p.alertsInApp)
            .put("motion", p.alertMotion).put("gap", p.alertMotionGapSec).put("ring", p.alertRingMin)
            .put("clip", p.alertClip).put("pic", p.alertPicture)
            .put("hot", p.alertHot).put("power", p.alertCharger).put("mon", p.alertMonitoring)
            .put("mute", JSONObject(Alerts.mutes(ctx)))
            // quiet hours: with mode 0 alerts are shown silently (sent so that they don't wake this phone), else not at all
            .apply { if (p.quietOn) put("quiet", JSONObject().put("from", p.quietFrom).put("to", p.quietTo).put("mode", p.quietMode).put("tz", java.util.TimeZone.getDefault().id)) }
    }

    /**
     * Is it [now] within a viewing phone's quiet hours [q] (minutes of the day in that phone's own time zone)? An unknown
     * time zone counts as no: better an alert the phone drops itself than one that never comes.
     */
    internal fun quiet(q: JSONObject?, now: Long): Boolean {
        if (q == null) return false
        val from = q.optInt("from", -1); val to = q.optInt("to", -1)
        if (from < 0 || to < 0) return false
        val tz = java.util.TimeZone.getTimeZone(q.optString("tz"))
        if (tz.id != q.optString("tz")) return false
        val c = java.util.Calendar.getInstance(tz).apply { timeInMillis = now }
        val m = c.get(java.util.Calendar.HOUR_OF_DAY) * 60 + c.get(java.util.Calendar.MINUTE)
        return if (from <= to) m in from until to else m >= from || m < to
    }

    /** When each phone last got a motion alert ("token|motion"), and last one that rang ("token|ring"). */
    private val lastTo = HashMap<String, Long>()

    /** A motion a phone was (or, [repeat], will be) alerted about, whose clip is still being recorded. [mt] = the event's time. */
    private class Waiting(val mt: Long, val repeat: Boolean)
    private val waiting = HashMap<String, ArrayDeque<Waiting>>()

    /** How a phone gets one event. */
    internal class Send(
        /** At once, waking the phone; else when it next wakes (or right away if it is awake). */
        val high: Boolean,
        /** This motion alert rings (the camera keeps track, so a push that arrives late or early can't change it). */
        val ring: Boolean = false,
        /** A silent alert of its own for a motion that wasn't announced: motion, clip and picture in one push. */
        val repeat: Boolean = false,
        /** It may wait for hours (silent repeats, quiet hours): kept, and every one of them delivered. */
        val keep: Boolean = false)

    /**
     * What a phone with these alert settings ([a]) gets for this event, or null. A phone that would drop it anyway (alerts
     * off, kind off, muted, quiet hours without alerts, or within its "at most one alert every…") isn't woken for nothing.
     *
     * Motion: the first alert goes at once and rings, and its clip follows to add the picture. For the next "ring"
     * minutes further motion only goes out when its clip is saved, as one silent alert with everything in it, and without
     * waking the phone: it is there when the phone is next used (at once if it is awake). Nobody has to jump up for it.
     * Quiet hours with silent alerts: always like that.
     */
    @Synchronized
    internal fun wants(a: JSONObject?, tok: String, me: String, type: String, now: Long, mt: Long): Send? {
        if (a == null) return Send(high = true)   // an older version: everything, as before
        if (!a.optBoolean("on", true)) return null
        if ((a.optJSONObject("mute")?.optLong(me) ?: 0L) > now) return null
        val q = a.optJSONObject("quiet")
        val quiet = quiet(q, now)
        if (quiet && q!!.optInt("mode", 2) != 0) return null   // it would wake up only to drop it
        val high = !quiet
        return when (type) {
            "motion" -> {
                if (!a.optBoolean("motion", true)) return null
                val gap = a.optInt("gap", 300).coerceAtLeast(1) * 1000L
                if (now - (lastTo["$tok|motion"] ?: 0L) < gap) return null
                lastTo["$tok|motion"] = now
                val repeat = quiet || now - (lastTo["$tok|ring"] ?: 0L) < a.optInt("ring", 0) * 60_000L   // (no "ring": an older version)
                waiting.getOrPut(tok) { ArrayDeque() }.let { it.addLast(Waiting(mt, repeat)); while (it.size > 5) it.removeFirst() }
                if (repeat) return null
                lastTo["$tok|ring"] = now
                Send(high = true, ring = true)
            }
            "clip" -> {
                val wantClip = a.optBoolean("clip", false)
                // the motion it was recorded for, if this phone was (or is still to be) told about it
                // (a clip that doesn't say which: the one waiting longest)
                val w = waiting[tok]?.let { l -> l.firstOrNull { mt == 0L || Math.abs(it.mt - mt) < 1_000 }?.also { m -> l.removeAll { it.mt <= m.mt } } }
                when {
                    w?.repeat == true -> Send(high = false, repeat = true, keep = true)
                    // high priority whenever it changes what's shown: a normal one waits while the phone sleeps (often until
                    // it's unlocked), so the motion alert's picture never came while the screen was off
                    w != null -> Send(high && (wantClip || a.optBoolean("pic", true)), keep = quiet)
                    wantClip -> Send(high, keep = quiet)
                    else -> null
                }
            }
            "hot" -> if (a.optBoolean("hot", true)) Send(high) else null
            "unplugged" -> if (a.optBoolean("power", true)) Send(high) else null
            else -> if (a.optBoolean("mon", true)) Send(high) else null   // monitoring stopped / shut off
        }
    }

    private class Target(val token: String, val how: Send, val pic: Boolean)

    fun onEvent(ctx: Context, type: String, d: JSONObject, key: String?, t: Long, to: List<String>? = null) {
        if (!canSend || type !in PUSHED) return
        val me = Device.id(ctx)
        val now = System.currentTimeMillis()
        if (!allow(type, now)) return
        // only the phones that will show it
        val mt = if (type == "motion") t else d.optLong("mt")
        val targets: List<Target> = to?.map { Target(it, Send(high = true), false) }
            ?: Live.phones.values.filter { it.id != me && !it.push.isNullOrEmpty() }.distinctBy { it.push }
                .mapNotNull { p -> wants(p.alerts, p.push!!, me, type, now, mt)?.let { Target(p.push!!, it, p.alerts?.optBoolean("pic", true) ?: true) } }
        if (targets.isEmpty()) { com.motioncam.Diagnostics.count("pushes skipped (no phone wants them)"); return }
        noteSent(type, now)
        val app = ctx.applicationContext
        appCtx = app
        val sealed = LiveNet.seal(app, d.toString())
        val name = Device.name(app)
        Thread {
            val access = try { accessToken() } catch (_: Exception) { null } ?: run { pushFailed("Couldn't get a push access token from Google (check the push key)"); return@Thread }
            // a clip's picture rides along in the push (small, ~2-3 KB) for the phones that show pictures: a locked
            // phone can show it without connecting (the connection it would need is often not allowed while it sleeps)
            val pic = if (type != "clip" || targets.none { it.pic }) null else try {
                val base = JSONObject().put("c", me).put("n", name).put("t", t.toString()).put("e", sealed).put("k", key ?: "").put("pp", "1").put("r", "1").toString().length
                ClipThumbStore.inline(app, d.optString("name"), PUSH_BUDGET - base - 8)
            } catch (_: Exception) { null }
            for (x in targets) try { send(access, x.token, me, name, type, sealed, key, t, x.how, if (x.pic) pic else null, CameraLink.pinFor(app) != null) } catch (_: Exception) {}
        }.start()
    }

    /** What a push's data may take (Google's limit is 4 KB): the clip picture gets what the rest leaves. */
    private const val PUSH_BUDGET = 3800

    private fun send(access: String, token: String, cam: String, name: String, type: String, sealed: String, key: String?, t: Long, how: Send,
                     pic: String? = null, pinned: Boolean = false) {
        val data = JSONObject().put("c", cam).put("n", name).put("t", t.toString()).put("e", sealed)
        if (key != null) data.put("k", key)
        if (how.ring) data.put("g", "1")
        if (how.repeat) data.put("r", "1")
        if (pic != null) { data.put("p", pic); if (pinned) data.put("pp", "1") }
        val msg = JSONObject().put("message", JSONObject()
            .put("token", token)
            .put("data", data)
            .put("android", JSONObject().put("priority", if (how.high) "HIGH" else "NORMAL")
                .put("ttl", if (how.keep) "43200s" else if (type == "motion" || type == "clip") "3600s" else "86400s")
                // (without a key a newer one doesn't replace an older one still waiting: a night's alerts all arrive)
                .apply { if (!how.keep) put("collapse_key", "$cam-$type") }))
        val c = URL("https://fcm.googleapis.com/v1/projects/${LiveConfig.PROJECT_ID}/messages:send").openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 10_000; c.readTimeout = 15_000
        c.setRequestProperty("Authorization", "Bearer $access")
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        c.outputStream.use { it.write(msg.toString().toByteArray()) }
        val code = c.responseCode   // 404 UNREGISTERED: that phone's address is stale (it publishes a new one when it opens)
        c.disconnect()
        if (code == 200) com.motioncam.Diagnostics.count("pushes sent")
        else pushFailed("Google refused a push (HTTP $code)" + when (code) { 401, 403 -> ": check the push key and that the Cloud Messaging API is enabled"; 404 -> ": a phone's push address is out of date"; else -> "" })
    }

    private var lastFailLog = 0L
    /** Counted, and logged at most every 10 minutes (so the camera log shows it without filling up). */
    private fun pushFailed(why: String) {
        com.motioncam.Diagnostics.count("pushes refused")
        val c = appCtx ?: return
        if (System.currentTimeMillis() - lastFailLog > 10 * 60_000L) { lastFailLog = System.currentTimeMillis(); com.motioncam.Health.log(c, why) }
    }

    // ---- the service account: a short-lived access token from a signed JWT (cached ~55 min)

    @Volatile private var access: Pair<String, Long>? = null

    @Synchronized
    private fun accessToken(): String? {
        access?.let { (tok, until) -> if (System.currentTimeMillis() < until) return tok }
        val sa = JSONObject(String(Base64.decode(com.motioncam.BuildConfig.FCM_SERVICE_ACCOUNT, Base64.DEFAULT)))
        val email = sa.getString("client_email")
        val pem = sa.getString("private_key").replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", "").replace(Regex("\\s"), "")
        val key = java.security.KeyFactory.getInstance("RSA").generatePrivate(java.security.spec.PKCS8EncodedKeySpec(Base64.decode(pem, Base64.DEFAULT)))
        fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val now = System.currentTimeMillis() / 1000
        val head = b64("""{"alg":"RS256","typ":"JWT"}""".toByteArray())
        val claims = b64(JSONObject().put("iss", email).put("scope", "https://www.googleapis.com/auth/firebase.messaging")
            .put("aud", "https://oauth2.googleapis.com/token").put("iat", now).put("exp", now + 3600).toString().toByteArray())
        val sig = java.security.Signature.getInstance("SHA256withRSA").run { initSign(key); update("$head.$claims".toByteArray()); sign() }
        val jwt = "$head.$claims.${b64(sig)}"
        val c = URL("https://oauth2.googleapis.com/token").openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 10_000; c.readTimeout = 15_000
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        c.outputStream.use { it.write(("grant_type=" + java.net.URLEncoder.encode("urn:ietf:params:oauth:grant-type:jwt-bearer", "UTF-8") + "&assertion=" + jwt).toByteArray()) }
        if (c.responseCode != 200) { c.disconnect(); return null }
        val r = JSONObject(c.inputStream.bufferedReader().readText())
        c.disconnect()
        val tok = r.getString("access_token")
        access = tok to System.currentTimeMillis() + (r.optLong("expires_in", 3600) - 300) * 1000
        return tok
    }
}

/** Receives push alerts and new push addresses. */
class PushService : FirebaseMessagingService() {
    override fun onNewToken(token: String) { Push.saveToken(applicationContext, token) }
    override fun onMessageReceived(message: RemoteMessage) { Push.received(applicationContext, message.data) }
    /** Over 100 alerts were waiting while this phone slept or was off: Google then drops all of them. */
    override fun onDeletedMessages() { com.motioncam.Diagnostics.count("waiting alerts dropped by Google"); Alerts.dropped(applicationContext) }
}
