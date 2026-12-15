package com.crafters.gazecursor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

class TrackingFrame(
    val faceFound: Boolean,

    val points: FloatArray?,
    val imageWidth: Int,
    val imageHeight: Int,
    val features: GazeFeatures?,
    val fps: Float,
    val latencyMs: Long,
    val timestampMs: Long
)

class EyeTrackingEngine(
    private val context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onEngineReady()
        fun onEngineError(message: String)
        fun onFrame(frame: TrackingFrame)
    }

    companion object {
        private const val TAG = "EyeTrackingEngine"
        const val MODEL_ASSET = "face_landmarker.task"
        const val MIN_FRAME_INTERVAL_MS = 33L
        private const val STALL_TIMEOUT_MS = 700L
    }

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "GazeAnalysis")
    }

    val analysisExecutor: Executor = Executor { r ->
        try {
            executor.execute(r)
        } catch (_: RejectedExecutionException) {

        }
    }

    val analyzer = ImageAnalysis.Analyzer { image -> analyze(image) }

    private val calculator = GazeCalculator()

    @Volatile private var landmarker: FaceLandmarker? = null
    @Volatile private var running = false
    private val pending = AtomicBoolean(false)
    private var lastSubmitMs = 0L
    private var lastAcceptedMs = 0L
    private var lastTimestamp = 0L

    private var fpsFrames = 0
    private var fpsWindowStart = 0L
    private var fps = 0f

    fun start() {
        running = true
        executor.execute { createLandmarker() }
    }

    fun stop() {
        running = false
        try {
            executor.execute {
                try {
                    landmarker?.close()
                } catch (e: Exception) {
                    Log.w(TAG, "close failed", e)
                }
                landmarker = null
            }
        } catch (_: RejectedExecutionException) {
        }
        executor.shutdown()
    }

    private fun createLandmarker() {
        try {
            val base = BaseOptions.builder()
                .setModelAssetPath(MODEL_ASSET)
                .setDelegate(Delegate.CPU)
                .build()
            val options = FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(base)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumFaces(1)
                .setMinFaceDetectionConfidence(0.5f)
                .setMinFacePresenceConfidence(0.5f)
                .setMinTrackingConfidence(0.5f)
                .setOutputFaceBlendshapes(false)
                .setOutputFacialTransformationMatrixes(false)
                .setResultListener(this::onResult)
                .setErrorListener(this::onError)
                .build()
            val created = FaceLandmarker.createFromOptions(context, options)
            if (!running) {
                created.close()
                return
            }
            landmarker = created
            listener.onEngineReady()
        } catch (t: Throwable) {
            Log.e(TAG, "Face Landmarker init failed", t)
            listener.onEngineError(
                "Could not load $MODEL_ASSET: ${t.localizedMessage ?: t.javaClass.simpleName}"
            )
        }
    }

    private fun analyze(image: ImageProxy) {
        try {
            val lm = landmarker
            val now = SystemClock.uptimeMillis()
            if (!running || lm == null) return
            if (now - lastAcceptedMs < MIN_FRAME_INTERVAL_MS) return
            if (pending.get()) {
                if (now - lastSubmitMs < STALL_TIMEOUT_MS) return
                pending.set(false)
            }

            val upright = toUprightBitmap(image)
            val mpImage = BitmapImageBuilder(upright).build()
            val ts = maxOf(now, lastTimestamp + 1)
            lastTimestamp = ts
            lastAcceptedMs = now
            lastSubmitMs = now
            pending.set(true)
            lm.detectAsync(mpImage, ts)
        } catch (e: Exception) {
            pending.set(false)
            Log.w(TAG, "analyze failed", e)
        } finally {
            image.close()
        }
    }

    private fun toUprightBitmap(image: ImageProxy): Bitmap {
        val raw = image.toBitmap()
        val rotation = image.imageInfo.rotationDegrees
        if (rotation == 0) return raw
        val m = Matrix().apply { postRotate(rotation.toFloat()) }
        val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, false)
        if (rotated !== raw) raw.recycle()
        return rotated
    }

    private fun onResult(result: FaceLandmarkerResult, input: MPImage) {
        pending.set(false)
        if (!running) return

        val now = SystemClock.uptimeMillis()
        fpsFrames++
        if (fpsWindowStart == 0L) fpsWindowStart = now
        if (now - fpsWindowStart >= 1000) {
            fps = fpsFrames * 1000f / (now - fpsWindowStart)
            fpsFrames = 0
            fpsWindowStart = now
        }
        val latency = now - result.timestampMs()
        val w = input.width
        val h = input.height

        val faces = result.faceLandmarks()
        if (faces.isEmpty()) {
            listener.onFrame(TrackingFrame(false, null, w, h, null, fps, latency, now))
            return
        }
        val lm = faces[0]
        val pts = FloatArray(lm.size * 2)
        for (i in lm.indices) {
            pts[i * 2] = lm[i].x()
            pts[i * 2 + 1] = lm[i].y()
        }
        val features = calculator.compute(lm, w, h)
        listener.onFrame(TrackingFrame(true, pts, w, h, features, fps, latency, now))
    }

    private fun onError(e: RuntimeException) {
        pending.set(false)
        Log.w(TAG, "MediaPipe error", e)
    }
}
