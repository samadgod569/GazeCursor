package com.crafters.gazecursor

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import com.crafters.gazecursor.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var cameraProvider: ProcessCameraProvider? = null

    /** True when the user wants the camera running (survives pause/resume). */
    private var cameraRequested = false
    private var permissionRequestedOnce = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                showPermissionButton(false)
                startCamera()
            } else {
                cameraRequested = false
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
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.startButton.setOnClickListener { onStartClicked() }
        binding.stopButton.setOnClickListener { onStopClicked() }

        if (!hasFrontCameraFeature()) {
            setStatus(getString(R.string.status_no_front_camera), isError = true)
            binding.startButton.isEnabled = false
            binding.stopButton.isEnabled = false
        }
    }

    override fun onStart() {
        super.onStart()
        // Resume the camera if the user had it running before the app was paused.
        if (cameraRequested && hasCameraPermission() && hasFrontCameraFeature()) {
            startCamera()
        }
    }

    override fun onStop() {
        // Release the camera whenever the app is no longer visible.
        releaseCamera()
        super.onStop()
    }

    override fun onDestroy() {
        releaseCamera()
        super.onDestroy()
    }

    // ---- Button handlers ----

    private fun onStartClicked() {
        if (!hasFrontCameraFeature()) {
            setStatus(getString(R.string.status_no_front_camera), isError = true)
            return
        }
        cameraRequested = true
        if (hasCameraPermission()) {
            showPermissionButton(false)
            startCamera()
        } else {
            requestCameraPermission()
        }
    }

    private fun onStopClicked() {
        cameraRequested = false
        releaseCamera()
        setStatus(getString(R.string.status_stopped))
    }

    // ---- Permission ----

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestCameraPermission() {
        permissionRequestedOnce = true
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
                cameraRequested = true
                requestCameraPermission()
            }
        }
    }

    // ---- Camera ----

    private fun hasFrontCameraFeature() =
        packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT)

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider

                if (!provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)) {
                    cameraRequested = false
                    setStatus(getString(R.string.status_no_front_camera), isError = true)
                    updateButtons(running = false)
                    return@addListener
                }

                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(binding.previewView.surfaceProvider)
                }

                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, preview)

                binding.previewView.visibility = View.VISIBLE
                binding.placeholderText.visibility = View.GONE
                setStatus(getString(R.string.status_running))
                updateButtons(running = true)
            } catch (e: Exception) {
                cameraRequested = false
                releaseCamera()
                setStatus(
                    getString(R.string.status_camera_error, e.localizedMessage ?: e.javaClass.simpleName),
                    isError = true
                )
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun releaseCamera() {
        cameraProvider?.unbindAll()
        binding.previewView.visibility = View.INVISIBLE
        binding.placeholderText.visibility = View.VISIBLE
        updateButtons(running = false)
    }

    // ---- UI helpers ----

    private fun updateButtons(running: Boolean) {
        val supported = hasFrontCameraFeature()
        binding.startButton.isEnabled = supported && !running
        binding.stopButton.isEnabled = supported && running
    }

    private fun setStatus(message: String, isError: Boolean = false) {
        binding.statusText.text = message
        binding.statusText.setTextColor(
            ContextCompat.getColor(this, if (isError) R.color.error else R.color.text_muted)
        )
    }
}
