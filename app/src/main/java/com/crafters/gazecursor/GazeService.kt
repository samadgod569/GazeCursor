package com.crafters.gazecursor

import android.accessibilityservice.AccessibilityService
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.hypot

/**
 * Runs eye tracking in the background and draws the gaze cursor over every app.
 * Dwell (hold your gaze still) = tap, performed through GazeAccessibilityService.
 */
class GazeService : LifecycleService(), EyeTrackingEngine.Listener {

    companion object {
        const val ACTION_STOP = "com.crafters.gazecursor.STOP"
        @Volatile var running = false
        private const val CHANNEL = "gaze"
        private const val NOTIF_ID = 1
        private const val DWELL_MS = 900L
        private const val SNAP_DP = 44f
        private const val DRIFT_RATE = 0.2f
        private const val DRIFT_LIMIT = 0.1f
        private const val RECAL_LIMIT = 0.15f
        private const val ZOOM_RADIUS_DP = 90f
        private const val ZOOM_SCALE = 3f
        private const val ZOOM_TIMEOUT_MS = 6000L
        private const val SNAP_RELEASE_DP = 64f
        private const val DWELL_RADIUS_DP = 40f
        private const val LOST_GRACE_MS = 250L
        private const val ZONE_HOLD_MS = 450L
        private const val BLINK_MIN_MS = 230L
        private const val BLINK_MAX_MS = 900L
        private const val GREEN = 0xFF4ADE80.toInt()
        private const val ORANGE = 0xFFFB923C.toInt()
    }

    private lateinit var wm: WindowManager
    private lateinit var cursor: GazeCursorView
    private var bar: View? = null
    private var engine: EyeTrackingEngine? = null
    private var provider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null
    private var mapper: GazeMapper? = null
    private val smoother = FeatureSmoother(3)
    private val handler = Handler(Looper.getMainLooper())

    private val latest = AtomicReference<TrackingFrame?>(null)
    private val posted = AtomicBoolean(false)
    private val frameRunnable = Runnable {
        posted.set(false)
        latest.getAndSet(null)?.let { handleFrame(it) }
    }

    private var lostSince = 0L
    private var paused = false
    private var anchorX = 0f
    private var anchorY = 0f
    private var dwellStart = 0L
    private var cooldownUntil = 0L

    private var blinkEnabled = true
    private val dwellEnabled = false // dwell click removed: blink only
    private var closedSince = 0L
    private class Pos(val t: Long, val x: Float, val y: Float)
    private val history = ArrayDeque<Pos>()

    private val dp by lazy { resources.displayMetrics.density }

    override fun onBind(intent: Intent): IBinder? = super.onBind(intent)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY

        val prefs = getSharedPreferences("gazecursor", Context.MODE_PRIVATE)
        mapper = CalibrationManager(prefs).mapper
        if (mapper == null) {
            Toast.makeText(this, "Calibrate first in the GazeCursor app", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }

        blinkEnabled = prefs.getBoolean("click_blink", true)
        zoomEnabled = prefs.getBoolean("double_dwell", false)
        snapEnabled = prefs.getBoolean("snap_enabled", true)
        startAsForeground()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        addCursorOverlay(prefs.getInt("sensitivity_progress", 50), prefs.getInt("smoothing_progress", 85))
        cursor.driftX = 0f
        cursor.driftY = 0f
        prefs.edit().remove("drift_x").remove("drift_y").apply()
        addControlBar()
        running = true

        val e = EyeTrackingEngine(applicationContext, this)
        engine = e
        e.start()
        bindCamera(e)
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Gaze cursor", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 0, Intent(this, GazeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Gaze cursor is running")
            .setContentText("Hold your gaze still to tap")
            .setOngoing(true)
            .addAction(0, "Stop", stop)
            .build()
        ServiceCompat.startForeground(
            this, NOTIF_ID, n,
            if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0
        )
    }

    private fun overlayParams(w: Int, h: Int, touchable: Boolean): WindowManager.LayoutParams {
        // Overlay windows are software-rendered unless this flag is set: that was the main cause of lag.
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        if (!touchable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        return WindowManager.LayoutParams(
            w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT
        ).apply {
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun addCursorOverlay(sens: Int, smooth: Int) {
        cursor = GazeCursorView(this)
        cursor.sensitivity = 0.5f + sens / 100f
        cursor.smoothing = smooth / 100f
        wm.addView(
            cursor,
            overlayParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, false)
        )
    }

    private fun addControlBar() {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0xCC0F172A.toInt()); cornerRadius = 20 * dp
            }
            setPadding((4 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt())
        }
        val prefs = getSharedPreferences("gazecursor", Context.MODE_PRIVATE)
        fun btn(label: String, onClick: (TextView) -> Unit): TextView {
            val t = TextView(this).apply {
                text = label
                setTextColor(Color.WHITE)
                textSize = 20f
                gravity = Gravity.CENTER
                setOnClickListener { onClick(this as TextView) }
            }
            col.addView(t, LinearLayout.LayoutParams((46 * dp).toInt(), (46 * dp).toInt()))
            return t
        }
        val a = { GazeAccessibilityService.instance }
        btn("⌂") { a()?.global(AccessibilityService.GLOBAL_ACTION_HOME) }
        btn("◀") { a()?.global(AccessibilityService.GLOBAL_ACTION_BACK) }
        btn("▣") { a()?.global(AccessibilityService.GLOBAL_ACTION_RECENTS) }
        btn("▲") { scroll(up = true) }
        btn("▼") { scroll(up = false) }
        btn("◎") { startRecal() }
        btn("⏸") { it.text = if (paused) "⏸" else "▶"; paused = !paused; cursor.paused = paused }
        btn("⚙") {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            stopSelf()
        }
        btn("👁") {
            blinkEnabled = !blinkEnabled
            it.alpha = if (blinkEnabled) 1f else 0.35f
            prefs.edit().putBoolean("click_blink", blinkEnabled).apply()
        }.alpha = if (blinkEnabled) 1f else 0.35f
        btn("🧲") {
            snapEnabled = !snapEnabled
            it.alpha = if (snapEnabled) 1f else 0.35f
            prefs.edit().putBoolean("snap_enabled", snapEnabled).apply()
            if (!snapEnabled) clearSnap()
        }.alpha = if (snapEnabled) 1f else 0.35f
        btn("🔍") {
            zoomEnabled = !zoomEnabled
            it.alpha = if (zoomEnabled) 1f else 0.35f
            prefs.edit().putBoolean("double_dwell", zoomEnabled).apply()
        }.alpha = if (zoomEnabled) 1f else 0.35f
        btn("✕") { stopSelf() }

        val lp = overlayParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, true)
        lp.gravity = Gravity.END or Gravity.CENTER_VERTICAL
        lp.x = (4 * dp).toInt()
        wm.addView(col, lp)
        bar = col
    }

    /** Finger swipe: scrolling "up" content means dragging finger down. */
    private fun scroll(up: Boolean) {
        val w = resources.displayMetrics.widthPixels / 2f
        val h = resources.displayMetrics.heightPixels.toFloat()
        val (y1, y2) = if (up) (h * 0.35f to h * 0.7f) else (h * 0.7f to h * 0.35f)
        GazeAccessibilityService.instance?.swipe(w, y1, w, y2)
    }

    private fun bindCamera(e: EyeTrackingEngine) {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (engine !== e) return@addListener
            try {
                val p = future.get()
                provider = p
                val sel = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                    ).build()
                val an = ImageAnalysis.Builder()
                    .setResolutionSelector(sel)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build().also { it.setAnalyzer(e.analysisExecutor, e.analyzer) }
                analysis = an
                p.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, an)
            } catch (ex: Exception) {
                Toast.makeText(this, "Camera error: ${ex.localizedMessage}", Toast.LENGTH_LONG).show()
                stopSelf()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onEngineReady() {}

    override fun onEngineError(message: String) {
        handler.post {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            stopSelf()
        }
    }

    override fun onFrame(frame: TrackingFrame) {
        latest.set(frame)
        if (posted.compareAndSet(false, true)) handler.post(frameRunnable)
    }

    private fun handleFrame(frame: TrackingFrame) {
        val now = SystemClock.uptimeMillis()
        if (frame.faceFound) {
            lostSince = 0L
            cursor.trackingLost = false
        } else {
            if (lostSince == 0L) lostSince = now
            if (now - lostSince > LOST_GRACE_MS) {
                cursor.trackingLost = true
                cursor.dwellProgress = 0f
                dwellStart = 0L
            }
        }
        handleBlink(frame, now)
        val usable = frame.features?.takeIf { it.usable }
        if (usable == null) { smoother.reset(); dwellStart = 0L; return }
        val m = mapper ?: return
        val p = m.predict(smoother.push(usable.toVector()))
        cursor.updateGaze(p[0], p[1], now)
        if (cursor.hasCursor) {
            history.addLast(Pos(now, cursor.cursorX, cursor.cursorY))
            while (history.isNotEmpty() && now - history.first().t > 1000) history.removeFirst()
        }
        if (recalState != 0) updateRecal(now) else if (zoomRects != null) { if (closedSince == 0L) updateZoom(now) } else if (closedSince == 0L) { cursor.dwellProgress = 0f; updateSnap() }
    }

    /** Long deliberate blink (0.6s+) = tap where you were looking just before closing your eyes. */
    private fun handleBlink(frame: TrackingFrame, now: Long) {
        val f = frame.features
        val closed = f != null && f.openness < GazeCalculator.MIN_OPENNESS
        if (!blinkEnabled || paused || !cursor.hasCursor || cursor.trackingLost) {
            closedSince = 0L
            return
        }
        if (closed) {
            if (closedSince == 0L) closedSince = now
            dwellStart = 0L
            val d = now - closedSince
            cursor.arcColor = if (d >= BLINK_MIN_MS) GREEN else ORANGE
            cursor.dwellProgress = if (d > BLINK_MAX_MS) 0f else (d / BLINK_MIN_MS.toFloat()).coerceIn(0.05f, 1f)
        } else if (closedSince != 0L) {
            val d = now - closedSince
            val start = closedSince
            closedSince = 0L
            cursor.arcColor = GREEN
            cursor.dwellProgress = 0f
            if (d in BLINK_MIN_MS..BLINK_MAX_MS) {
                if (zoomRects != null) {
                    val i = history.lastOrNull { it.t <= start - 100 }?.let { zoomIdxAt(it.x, it.y) } ?: cursor.zoomSel
                    if (i >= 0) pickZoom(i, now) else exitZoom(now)
                    return
                }
                val stable = history.lastOrNull { it.t <= start - 100 }
                var x = stable?.x ?: cursor.cursorX
                var y = stable?.y ?: cursor.cursorY
                zoneAt(x, y)?.let { z ->
                    GazeAccessibilityService.instance?.global(z.action)
                    cooldownUntil = now + 800
                    return
                }
                if (zoomEnabled && enterZoom(x, y, now)) return
                if (snapEnabled) lockedRect?.let { x = it.exactCenterX(); y = it.exactCenterY() }
                val rawX = x; val rawY = y
                if (!(snapEnabled && lockedRect != null)) snap(x, y)?.let { x = it.first; y = it.second }
                GazeAccessibilityService.instance?.tap(x, y)
                cooldownUntil = now + 600
                dwellStart = 0L
            }
        }
    }

    // ---- Two-stage zoom: when a blink is ambiguous (2+ targets nearby) show them enlarged and blink again on the one you want.
    private var zoomRects: List<android.graphics.Rect>? = null
    private var zoomBoxes: List<RectF>? = null
    private var zoomEnabled = false
    private var snapEnabled = true
    private var zoomStartAt = 0L
    private var zoomGaze: Pair<Float, Float>? = null

    private fun zoomIdxAt(x: Float, y: Float): Int {
        val boxes = zoomBoxes ?: return -1
        var best = -1
        var bd = Float.MAX_VALUE
        boxes.forEachIndexed { i, b ->
            val d = hypot(maxOf(b.left - x, 0f, x - b.right), maxOf(b.top - y, 0f, y - b.bottom))
            if (d < bd) { bd = d; best = i }
        }
        return if (bd < 48 * dp) best else -1
    }

    private fun enterZoom(gx: Float, gy: Float, now: Long): Boolean {
        val targets = GazeAccessibilityService.instance?.clickableTargets() ?: return false
        val near = targets.filter {
            hypot(maxOf(it.left - gx, 0f, gx - it.right), maxOf(it.top - gy, 0f, gy - it.bottom)) < ZOOM_RADIUS_DP * dp
        }.sortedBy { it.width() * it.height() }.take(12)
        if (near.size < 2) return false
        val cxs = cursor.width / 2f
        val cys = cursor.height / 2f
        val boxes = near.map {
            RectF(
                cxs + (it.left - gx) * ZOOM_SCALE, cys + (it.top - gy) * ZOOM_SCALE,
                cxs + (it.right - gx) * ZOOM_SCALE, cys + (it.bottom - gy) * ZOOM_SCALE
            )
        }
        zoomRects = near
        zoomBoxes = boxes
        zoomStartAt = now
        zoomGaze = Pair(gx, gy)
        cursor.zoomBoxes = boxes
        cursor.zoomSel = -1
        cursor.snapX = null; cursor.snapY = null
        lockedRect = null
        dwellStart = 0L
        return true
    }

    private fun exitZoom(now: Long) {
        zoomRects = null; zoomBoxes = null
        cursor.zoomBoxes = null; cursor.zoomSel = -1
        clearSnap()
        cursor.dwellProgress = 0f
        dwellStart = 0L
        cooldownUntil = now + 800
    }

    private fun updateZoom(now: Long) {
        if (!cursor.hasCursor || paused || cursor.trackingLost || now - zoomStartAt > ZOOM_TIMEOUT_MS) {
            exitZoom(now); return
        }
        // Selection is by blink only; here we just highlight the box under gaze.
        val idx = zoomIdxAt(cursor.cursorX, cursor.cursorY)
        if (idx != cursor.zoomSel) { cursor.zoomSel = idx; cursor.invalidate() }
    }

    private fun pickZoom(idx: Int, now: Long) {
        val r = zoomRects?.getOrNull(idx)
        exitZoom(now)
        if (r != null) {
            GazeAccessibilityService.instance?.tap(r.exactCenterX(), r.exactCenterY())
        }
    }

    private fun saveDrift() {
        getSharedPreferences("gazecursor", Context.MODE_PRIVATE).edit()
            .putFloat("drift_x", cursor.driftX).putFloat("drift_y", cursor.driftY).apply()
    }

    /** A dwell on a target is evidence of where the user really looked: learn from it slowly. */
    private fun learnFromHit(tx: Float, ty: Float) {
        cursor.nudgeDrift(cursor.cursorX, cursor.cursorY, tx, ty, DRIFT_RATE, DRIFT_LIMIT)
        saveDrift()
    }

    // ---- One-point recalibration: look at the center dot for ~1 s, the cursor offset is corrected.
    private var recalState = 0 // 0 off, 1 settling, 2 collecting
    private var recalAt = 0L
    private var recalSumX = 0f
    private var recalSumY = 0f
    private var recalN = 0

    private fun startRecal() {
        exitZoom(android.os.SystemClock.uptimeMillis())
        recalState = 1
        recalAt = android.os.SystemClock.uptimeMillis()
        recalSumX = 0f; recalSumY = 0f; recalN = 0
        cursor.recalTarget = true
        cursor.snapX = null; cursor.snapY = null
    }

    private fun updateRecal(now: Long) {
        if (!cursor.hasCursor || cursor.trackingLost) return
        if (recalState == 1) {
            if (now - recalAt > 1200) { recalState = 2; recalAt = now }
            return
        }
        recalSumX += cursor.cursorX; recalSumY += cursor.cursorY; recalN++
        cursor.dwellProgress = ((now - recalAt) / 1200f).coerceIn(0f, 1f)
        if (now - recalAt >= 1200 && recalN >= 5) {
            cursor.nudgeDrift(recalSumX / recalN, recalSumY / recalN, cursor.width / 2f, cursor.height / 2f, 1f, RECAL_LIMIT)
            recalState = 0
            cursor.recalTarget = false
            cursor.dwellProgress = 0f
            cooldownUntil = now + 800
            dwellStart = 0L
            saveDrift()
        }
    }

    private fun clearSnap() {
        lockedRect = null
        cursor.snapX = null; cursor.snapY = null; cursor.snapRect = null; cursor.snapLabel = null
    }

    // ---- System-bar zones: apps can't tap the nav bar / status bar, so the screen edges act as buttons.
    private class Zone(val action: Int, val label: String, val rect: RectF)

    private var zoneKey = 0
    private var zoneSince = 0L

    /** Edge zones pull the cursor only after the gaze has rested in them, so passing by the top/bottom doesn't stick. */
    private fun zoneHeld(z: Zone?, now: Long): Zone? {
        val key = z?.action ?: 0
        if (key != zoneKey) { zoneKey = key; zoneSince = now }
        return if (z != null && now - zoneSince >= ZONE_HOLD_MS) z else null
    }

    private fun zoneAt(x: Float, y: Float): Zone? {
        val w = cursor.width.toFloat()
        val h = cursor.height.toFloat()
        if (w == 0f || h == 0f) return null
        if (y > h * 0.93f) {
            val third = w / 3f
            return when {
                x < third -> Zone(AccessibilityService.GLOBAL_ACTION_BACK, "◀ Back", RectF(0f, h * 0.93f, third, h))
                x < 2 * third -> Zone(AccessibilityService.GLOBAL_ACTION_HOME, "⌂ Home", RectF(third, h * 0.93f, 2 * third, h))
                else -> Zone(AccessibilityService.GLOBAL_ACTION_RECENTS, "▣ Recents", RectF(2 * third, h * 0.93f, w, h))
            }
        }
        if (y < h * 0.025f) return Zone(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS, "Notifications", RectF(0f, 0f, w, h * 0.025f))
        return null
    }

    /** Continuous magnet: cursor sticks to the target under gaze and shows a highlight box around it. */
    private fun updateSnap() {
        if (!cursor.hasCursor || cursor.trackingLost || paused) { clearSnap(); return }
        zoneHeld(zoneAt(cursor.cursorX, cursor.cursorY), SystemClock.uptimeMillis())?.let { z ->
            lockedRect = null
            cursor.snapX = z.rect.centerX(); cursor.snapY = z.rect.centerY()
            cursor.snapRect = z.rect; cursor.snapLabel = z.label
            return
        }
        cursor.snapLabel = null
        if (!snapEnabled) { clearSnap(); return }
        val s = snap(cursor.cursorX, cursor.cursorY)
        if (s == null) { clearSnap(); return }
        cursor.snapX = s.first; cursor.snapY = s.second
        lockedRect?.let { cursor.snapRect = RectF(it) }
    }

    private var lockedRect: android.graphics.Rect? = null

    /** Snap gaze to the nearest clickable element; hysteresis keeps the lock until gaze clearly leaves. */
    private fun snap(x: Float, y: Float): Pair<Float, Float>? {
        val targets = GazeAccessibilityService.instance?.clickableTargets() ?: return null
        fun dist(r: android.graphics.Rect): Float {
            val dx = maxOf(r.left - x, 0f, x - r.right)
            val dy = maxOf(r.top - y, 0f, y - r.bottom)
            return hypot(dx, dy)
        }
        val cur = lockedRect
        if (cur != null && targets.any { it == cur } && dist(cur) < SNAP_RELEASE_DP * dp) {
            return Pair(cur.exactCenterX(), cur.exactCenterY())
        }
        // Prefer small (icon/button-sized) targets over huge containers.
        val best = targets.filter { dist(it) < SNAP_DP * dp }
            .minByOrNull { dist(it) + (it.width() * it.height()) / (dp * dp * 400f) }
        lockedRect = best
        return best?.let { Pair(it.exactCenterX(), it.exactCenterY()) }
    }

    private fun updateDwell(now: Long) {
        if (!cursor.hasCursor || paused || cursor.trackingLost) {
            cursor.dwellProgress = 0f
            dwellStart = 0L
            return
        }
        val snapped = snap(cursor.cursorX, cursor.cursorY)
        cursor.snapX = snapped?.first
        cursor.snapY = snapped?.second
        val x = snapped?.first ?: cursor.cursorX
        val y = snapped?.second ?: cursor.cursorY
        if (dwellStart == 0L || hypot(x - anchorX, y - anchorY) > DWELL_RADIUS_DP * dp) {
            anchorX = x; anchorY = y
            dwellStart = now
            cursor.dwellProgress = 0f
            return
        }
        if (now < cooldownUntil) { cursor.dwellProgress = 0f; return }
        val prog = ((now - dwellStart) / DWELL_MS.toFloat()).coerceIn(0f, 1f)
        cursor.dwellProgress = prog
        if (prog >= 1f) {
            if (zoomEnabled && enterZoom(cursor.cursorX, cursor.cursorY, now)) return
            if (snapped != null) learnFromHit(anchorX, anchorY)
            GazeAccessibilityService.instance?.tap(anchorX, anchorY)
            cursor.dwellProgress = 0f
            dwellStart = now
            cooldownUntil = now + 800
        }
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        analysis?.clearAnalyzer()
        analysis?.let { a -> runCatching { provider?.unbind(a) } }
        engine?.stop()
        engine = null
        if (::wm.isInitialized) {
            runCatching { wm.removeView(cursor) }
            bar?.let { runCatching { wm.removeView(it) } }
        }
        super.onDestroy()
    }
}
