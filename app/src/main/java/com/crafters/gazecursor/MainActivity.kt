package com.crafters.gazecursor

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Size
import android.view.View
import android.view.ViewGroup
import android.widget.SeekBar
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import com.crafters.gazecursor.databinding.ActivityMainBinding
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class MainActivity : AppCompatActivity(), EyeTrackingEngine.Listener, CalibrationManager.Listener {

    companion object {
        private const val PREFS = "gazecursor"
        private const val PREF_SENSITIVITY = "sensitivity_progress"
        private const val PREF_SMOOTHING = "smoothing_progress"
        private const val LOST_GRACE_MS = 250L
        private const val DEBUG_INTERVAL_MS = 100L
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: SharedPreferences
    private lateinit var calibration: CalibrationManager

    private var cameraProvider: ProcessCameraProvider? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var previewUseCase: Preview? = null
    private var engine: EyeTrackingEngine? = null

    private var trackingRequested = false
    private var engineReady = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val latestFrame = AtomicReference<TrackingFrame?>(null)
    private val framePosted = AtomicBoolean(false)
    private val frameRunnable = Runnable {
        framePosted.set(false)
        val f = latestFrame.getAndSet(null)
        if (f != null && engine != null) handleFrame(f)
    }

    private var lostSinceMs = 0L
    private var faceLostShown = false
    private var lastDebugMs = 0L
    private var headMoved = false
    private var headMovedReason = ""
    private val smoother = FeatureSmoother(3)

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                showPermissionButton(false)
                startTracking()
            } else {
                trackingRequested = false
                val blocked = !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
                if (blocked) {
                    setStatus(getString(R.string.status_permission_blocked), isError = true)
                    showPermissionButton(true, openSettings = true)
                } else {
                    setStatus(getString(R.string.status_permission_denied), isError = true)
                    showPermissionButton(true, openSettings = false)
                }
                updateButtons(running = false)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        calibration = CalibrationManager(prefs)
        calibration.listener = this

        applyInsets()
        setupSensitivity()
        setupSmoothing()

        binding.startButton.setOnClickListener { onStartClicked() }
        binding.stopButton.setOnClickListener { onStopClicked() }
        binding.calibrateButton.setOnClickListener { onCalibrateClicked() }
        binding.runEverywhereButton.setOnClickListener { onRunEverywhere() }
        binding.cancelCalibrationButton.setOnClickListener {
            calibration.cancel()
            endCalibrationUi()
            refreshStatus()
        }

        if (!hasFrontCameraFeature()) {
            setStatus(getString(R.string.status_no_front_camera), isError = true)
            binding.startButton.isEnabled = false
        }
    }

    override fun onStart() {
        super.onStart()
        if (trackingRequested && hasCameraPermission() && hasFrontCameraFeature()) startTracking()
    }

    override fun onStop() {

        releaseTracking()
        super.onStop()
    }

    override fun onDestroy() {
        releaseTracking()
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (calibration.isActive) {
            calibration.cancel()
            endCalibrationUi()
            refreshStatus()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    private fun applyInsets() {
        val basePad = binding.bottomPanel.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.bottomPanel.updatePadding(bottom = basePad + bars.bottom)
            binding.debugText.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                topMargin = bars.top + dp(8)
            }
            binding.cancelCalibrationButton.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                topMargin = bars.top + dp(8)
            }
            insets
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun setupSmoothing() {
        val saved = prefs.getInt(PREF_SMOOTHING, 70)
        binding.smoothingSeek.progress = saved
        binding.cursorView.smoothing = saved / 100f
        binding.smoothingSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) binding.cursorView.smoothing = progress / 100f
            }

            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {
                prefs.edit().putInt(PREF_SMOOTHING, sb.progress).apply()
            }
        })
    }

    private fun setupSensitivity() {
        val saved = prefs.getInt(PREF_SENSITIVITY, 50)
        binding.sensitivitySeek.progress = saved
        binding.cursorView.sensitivity = 0.5f + saved / 100f
        binding.sensitivitySeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                binding.cursorView.sensitivity = 0.5f + progress / 100f
                binding.sensitivityLabel.text =
                    String.format(Locale.US, "%s %.1f×", getString(R.string.sensitivity_label), 0.5f + progress / 100f)
            }

            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {
                prefs.edit().putInt(PREF_SENSITIVITY, sb.progress).apply()
            }
        })
        binding.sensitivityLabel.text =
            String.format(Locale.US, "%s %.1f×", getString(R.string.sensitivity_label), 0.5f + saved / 100f)
    }

    private fun onStartClicked() {
        if (!hasFrontCameraFeature()) {
            setStatus(getString(R.string.status_no_front_camera), isError = true)
            return
        }
        trackingRequested = true
        if (hasCameraPermission()) {
            showPermissionButton(false)
            startTracking()
        } else {
            requestCameraPermission()
        }
    }

    private fun onRunEverywhere() {
        if (calibration.mapper == null) {
            setStatus(getString(R.string.status_need_calibration), isError = true)
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            setStatus(getString(R.string.status_enable_overlay), isError = true)
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            return
        }
        if (GazeAccessibilityService.instance == null) {
            setStatus(getString(R.string.status_enable_accessibility), isError = true)
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        if (!hasCameraPermission()) {
            requestCameraPermission()
            return
        }
        trackingRequested = false
        releaseTracking()
        ContextCompat.startForegroundService(this, Intent(this, GazeService::class.java))
        moveTaskToBack(true)
    }

    private fun onStopClicked() {
        trackingRequested = false
        releaseTracking()
        setStatus(getString(R.string.status_stopped))
    }

    private fun onCalibrateClicked() {
        if (engine == null) {
            setStatus(getString(R.string.status_need_tracking), isError = true)
            return
        }
        val cv = binding.cursorView
        binding.cursorView.hideCursor()
        binding.cursorView.trackingLost = false
        faceLostShown = false
        binding.bottomPanel.visibility = View.INVISIBLE
        headMoved = false
        smoother.reset()
        binding.calibrationView.visibility = View.VISIBLE
        binding.cancelCalibrationButton.visibility = View.VISIBLE
        calibration.start(cv.width, cv.height, SystemClock.uptimeMillis())
    }

    private fun endCalibrationUi() {
        binding.calibrationView.visibility = View.GONE
        binding.cancelCalibrationButton.visibility = View.GONE
        binding.bottomPanel.visibility = View.VISIBLE
        binding.calibrationProgress.progress = 0
        binding.calibrationLabel.text = getString(R.string.calibration_progress_idle)
    }

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestCameraPermission() {
        setStatus(getString(R.string.status_permission_needed))
        permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    private fun showPermissionButton(show: Boolean, openSettings: Boolean = false) {
        val button = binding.permissionButton
        button.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return
        if (openSettings) {
            button.text = getString(R.string.open_settings)
            button.setOnClickListener {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", packageName, null)
                    }
                )
            }
        } else {
            button.text = getString(R.string.grant_permission)
            button.setOnClickListener {
                trackingRequested = true
                requestCameraPermission()
            }
        }
    }

    private fun hasFrontCameraFeature() =
        packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT)

    private fun startTracking() {
        if (engine != null) return
        val e = EyeTrackingEngine(applicationContext, this)
        engine = e
        engineReady = false
        setStatus(getString(R.string.status_loading))
        e.start()
        bindCamera(e)
    }

    private fun bindCamera(e: EyeTrackingEngine) {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (engine !== e) return@addListener
            try {
                val provider = future.get()
                cameraProvider = provider

                if (!provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)) {
                    failTracking(getString(R.string.status_no_front_camera))
                    return@addListener
                }

                val previewSelector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .build()
                val preview = Preview.Builder()
                    .setResolutionSelector(previewSelector)
                    .build()
                    .also { it.setSurfaceProvider(binding.previewView.surfaceProvider) }

                val analysisSelector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(640, 480),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                        )
                    )
                    .build()
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(analysisSelector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                    .also { it.setAnalyzer(e.analysisExecutor, e.analyzer) }
                imageAnalysis = analysis
                previewUseCase = preview

                provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, preview, analysis)

                binding.previewView.visibility = View.VISIBLE
                binding.placeholderText.visibility = View.GONE
                binding.root.keepScreenOn = true
                updateButtons(running = true)
            } catch (ex: Exception) {
                failTracking(
                    getString(R.string.status_camera_error, ex.localizedMessage ?: ex.javaClass.simpleName)
                )
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun failTracking(message: String) {
        trackingRequested = false
        releaseTracking()
        setStatus(message, isError = true)
    }

    private fun releaseTracking() {
        calibration.cancel()
        endCalibrationUi()
        imageAnalysis?.clearAnalyzer()
        // ProcessCameraProvider is shared by the whole process (GazeService uses it too),
        // so only unbind this activity's own use cases, never unbindAll().
        val own = listOfNotNull(previewUseCase, imageAnalysis).toTypedArray()
        if (own.isNotEmpty()) runCatching { cameraProvider?.unbind(*own) }
        imageAnalysis = null
        previewUseCase = null
        engine?.stop()
        engine = null
        engineReady = false
        latestFrame.set(null)
        mainHandler.removeCallbacks(frameRunnable)
        framePosted.set(false)

        binding.previewView.visibility = View.INVISIBLE
        binding.placeholderText.visibility = View.VISIBLE
        binding.trackingOverlay.clear()
        binding.cursorView.hideCursor()
        binding.cursorView.trackingLost = false
        binding.debugText.text = getString(R.string.debug_idle)
        binding.root.keepScreenOn = false
        faceLostShown = false
        headMoved = false
        smoother.reset()
        lostSinceMs = 0L
        updateButtons(running = false)
    }

    override fun onEngineReady() {
        mainHandler.post {
            if (engine == null) return@post
            engineReady = true
            refreshStatus()
        }
    }

    override fun onEngineError(message: String) {
        mainHandler.post {
            if (engine == null) return@post
            failTracking(getString(R.string.status_engine_error, message))
        }
    }

    override fun onFrame(frame: TrackingFrame) {
        latestFrame.set(frame)
        if (framePosted.compareAndSet(false, true)) mainHandler.post(frameRunnable)
    }

    private fun handleFrame(frame: TrackingFrame) {
        val now = SystemClock.uptimeMillis()
        binding.trackingOverlay.update(frame)
        val usable = frame.features?.takeIf { it.usable }
        updateDebug(frame, now)

        if (calibration.isActive) {
            calibration.onFrame(usable, frame.faceFound, now)
            return
        }

        if (frame.faceFound) {
            lostSinceMs = 0L
            if (faceLostShown) {
                faceLostShown = false
                binding.cursorView.trackingLost = false
                refreshStatus()
            }
        } else {
            if (lostSinceMs == 0L) lostSinceMs = now
            if (!faceLostShown && now - lostSinceMs > LOST_GRACE_MS) {
                faceLostShown = true
                binding.cursorView.trackingLost = true
                refreshStatus()
            }
        }

        val mapper = calibration.mapper
        if (mapper == null) {
            binding.cursorView.hideCursor()
            return
        }

        if (usable == null) {
            smoother.reset()
        } else {
            val dev = calibration.headDeviation(usable)
            if (dev != null) {
                if (!headMoved || dev != headMovedReason) {
                    headMoved = true
                    headMovedReason = dev
                    refreshStatus()
                }
            } else {
                if (headMoved) {
                    headMoved = false
                    refreshStatus()
                }
                val p = mapper.predict(smoother.push(usable.toVector()))
                binding.cursorView.updateGaze(p[0], p[1], now)
            }
        }
    }

    private fun updateDebug(frame: TrackingFrame, now: Long) {
        if (now - lastDebugMs < DEBUG_INTERVAL_MS) return
        lastDebugMs = now
        val f = frame.features
        val sb = StringBuilder()
        sb.append(String.format(Locale.US, "FPS %.1f  lat %d ms\n", frame.fps, frame.latencyMs))
        sb.append("Face: ").append(if (frame.faceFound) "yes" else "NO").append('\n')
        if (f != null) {
            sb.append(String.format(Locale.US, "u %+.3f  v %+.3f  r %.2f\n", f.u, f.v, f.r))
            sb.append(String.format(Locale.US, "yaw %+.3f pitch %+.3f\n", f.yaw, f.pitch))
            sb.append(String.format(Locale.US, "open %.2f  size %.2f\n", f.openness, f.faceSize))
            sb.append(if (f.usable) "sample: OK" else "sample: ${f.reason}")
        } else {
            sb.append("features: none")
        }
        binding.debugText.text = sb.toString()
    }

    override fun onTarget(index: Int, total: Int, nx: Float, ny: Float) {
        binding.calibrationView.setTarget(nx, ny, "${index + 1} / $total")
        binding.calibrationLabel.text = getString(R.string.calibration_progress, index + 1, total)
    }

    override fun onProgress(overall: Float, pointProgress: Float, settling: Boolean, hint: String?) {
        binding.calibrationView.setState(pointProgress, settling, hint)
        binding.calibrationProgress.progress = (overall * 100).toInt()
    }

    override fun onFinished(success: Boolean, message: String) {
        endCalibrationUi()
        var text = message
        val auto = calibration.suggestedSmoothing
        if (success && auto != null) {
            // Per-device auto-tune: 1.0x already means "gaze range covers the whole screen"
            // (the cursor view applies the gain from the calibration dot layout), and smoothing
            // follows how jittery the tracking turned out on this phone and camera.
            binding.sensitivitySeek.progress = 50
            binding.smoothingSeek.progress = auto
            binding.cursorView.smoothing = auto / 100f
            prefs.edit().putInt(PREF_SENSITIVITY, 50).putInt(PREF_SMOOTHING, auto).apply()
            text += " Auto-tuned for this phone: full-screen coverage, smoothing $auto%."
        }
        setStatus(text, isError = !success)
    }

    private fun refreshStatus() {
        if (engine == null) return
        when {
            faceLostShown -> setStatus(getString(R.string.status_face_lost), isError = true)
            headMoved -> setStatus("$headMovedReason. Return to your calibration position or recalibrate.", isError = true)
            !engineReady -> setStatus(getString(R.string.status_loading))
            calibration.mapper == null -> setStatus(getString(R.string.status_tracking_uncalibrated))
            else -> {
                val err = calibration.lastErrorPx
                setStatus(
                    if (err != null) getString(R.string.status_tracking_calibrated, err.toInt())
                    else getString(R.string.status_tracking_calibrated_unknown)
                )
            }
        }
    }

    private fun updateButtons(running: Boolean) {
        val supported = hasFrontCameraFeature()
        binding.startButton.isEnabled = supported && !running
        binding.stopButton.isEnabled = supported && running
        binding.calibrateButton.isEnabled = supported && running
    }

    private fun setStatus(message: String, isError: Boolean = false) {
        binding.statusText.text = message
        binding.statusText.setTextColor(
            ContextCompat.getColor(this, if (isError) R.color.error else R.color.text_muted)
        )
    }
}
