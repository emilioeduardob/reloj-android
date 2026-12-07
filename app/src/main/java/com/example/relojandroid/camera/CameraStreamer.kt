package com.example.relojandroid.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.example.relojandroid.data.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

@Serializable
data class CameraStatus(
    val enabled: Boolean = false,
    val permissionGranted: Boolean = false,
    val running: Boolean = false,
    val width: Int = 0,
    val height: Int = 0
)

class CameraStreamer(
    private val context: Context,
    settings: Flow<Settings>,
    scope: CoroutineScope
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val analysisExecutor = Executors.newSingleThreadExecutor()

    private val _frames = MutableSharedFlow<ByteArray>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val frames: SharedFlow<ByteArray> = _frames

    private val _status = MutableStateFlow(CameraStatus())
    val status: StateFlow<CameraStatus> = _status

    @Volatile private var settings = Settings()
    @Volatile private var lastFrameNanos = 0L

    private var owner: LifecycleOwner? = null
    private var provider: ProcessCameraProvider? = null
    private var boundResolution: String? = null

    init {
        settings.onEach {
            this.settings = it
            refresh()
        }.launchIn(scope)
    }

    fun attach(lifecycleOwner: LifecycleOwner) {
        owner = lifecycleOwner
        lifecycleOwner.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = refresh()

            override fun onStop(owner: LifecycleOwner) = refresh()

            override fun onDestroy(owner: LifecycleOwner) {
                this@CameraStreamer.owner = null
                refresh()
                owner.lifecycle.removeObserver(this)
            }
        })
    }

    fun refresh() {
        mainHandler.post { reconcile() }
    }

    fun hasPermission() =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun reconcile() {
        val s = settings
        val granted = hasPermission()
        _status.update { it.copy(enabled = s.cameraEnabled, permissionGranted = granted) }

        if (!shouldRun()) {
            unbind()
            return
        }
        if (boundResolution == s.cameraResolution && _status.value.running) return

        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                val cameraProvider = future.get()
                provider = cameraProvider
                val latest = settings
                if (!shouldRun()) return@addListener
                cameraProvider.unbindAll()
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(
                                ResolutionStrategy(parseResolution(latest.cameraResolution), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                            )
                            .build()
                    )
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(analysisExecutor, ::onImage)
                cameraProvider.bindToLifecycle(owner ?: return@addListener, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
                boundResolution = latest.cameraResolution
                _status.update { it.copy(running = true) }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to bind camera", e)
                _status.update { it.copy(running = false) }
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun shouldRun(): Boolean {
        val currentOwner = owner ?: return false
        return settings.cameraEnabled && hasPermission() &&
            currentOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    }

    private fun unbind() {
        provider?.unbindAll()
        boundResolution = null
        _frames.resetReplayCache()
        _status.update { it.copy(running = false) }
    }

    private fun onImage(image: ImageProxy) {
        try {
            val s = settings
            val now = System.nanoTime()
            if (_frames.subscriptionCount.value == 0) {
                _frames.resetReplayCache()
                return
            }
            val minInterval = 1_000_000_000L / s.cameraFps
            if (now - lastFrameNanos < minInterval) return
            lastFrameNanos = now

            val rotationDegrees = image.imageInfo.rotationDegrees
            val jpeg = encodeJpeg(image.toBitmap(), rotationDegrees, mirror = true, quality = s.cameraQuality)
            _frames.tryEmit(jpeg)
            val rotated = rotationDegrees % 180 != 0
            val width = if (rotated) image.height else image.width
            val height = if (rotated) image.width else image.height
            _status.update { if (it.width == width && it.height == height) it else it.copy(width = width, height = height) }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to encode frame", e)
        } finally {
            image.close()
        }
    }

    companion object {
        private const val TAG = "CameraStreamer"

        fun parseResolution(value: String): Size {
            val parts = value.lowercase().split("x")
            val w = parts.getOrNull(0)?.toIntOrNull()
            val h = parts.getOrNull(1)?.toIntOrNull()
            return if (w != null && h != null && w > 0 && h > 0) Size(w, h) else Size(640, 480)
        }

        fun encodeJpeg(bitmap: Bitmap, rotationDegrees: Int, mirror: Boolean, quality: Int): ByteArray {
            val matrix = Matrix()
            matrix.postRotate(rotationDegrees.toFloat())
            if (mirror) matrix.postScale(-1f, 1f)
            val out = if (matrix.isIdentity) bitmap else Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, false)
            val stream = ByteArrayOutputStream()
            out.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(10, 100), stream)
            return stream.toByteArray()
        }
    }
}
