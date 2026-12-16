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
        private const val DWELL_MS = 1200L
        private const val DWELL_RADIUS_DP = 40f
        private const val LOST_GRACE_MS = 250L
        private const val BLINK_MIN_MS = 600L
        private const val BLINK_MAX_MS = 2500L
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
    private val smoother = FeatureSmoother(5)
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
    private var dwellEnabled = true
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
        dwellEnabled = prefs.getBoolean("click_dwell", true)
        startAsForeground()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        addCursorOverlay(prefs.getInt("sensitivity_progress", 50), prefs.getInt("smoothing_progress", 70))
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
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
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
        btn("⏱") {
            dwellEnabled = !dwellEnabled
            it.alpha = if (dwellEnabled) 1f else 0.35f
            prefs.edit().putBoolean("click_dwell", dwellEnabled).apply()
        }.alpha = if (dwellEnabled) 1f else 0.35f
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
                        ResolutionStrategy(Size(960, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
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
        if (dwellEnabled && closedSince == 0L) updateDwell(now) else if (closedSince == 0L) cursor.dwellProgress = 0f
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
                val stable = history.lastOrNull { it.t <= start - 150 }
                val x = stable?.x ?: cursor.cursorX
                val y = stable?.y ?: cursor.cursorY
                GazeAccessibilityService.instance?.tap(x, y)
                cooldownUntil = now + 800
                dwellStart = 0L
            }
        }
    }

    private fun updateDwell(now: Long) {
        if (!cursor.hasCursor || paused || cursor.trackingLost) {
            cursor.dwellProgress = 0f
            dwellStart = 0L
            return
        }
        val x = cursor.cursorX
        val y = cursor.cursorY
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
