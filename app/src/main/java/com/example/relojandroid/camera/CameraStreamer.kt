package com.example.relojandroid.camera

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Range
import android.util.Size
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.AspectRatio
import androidx.camera.core.resolutionselector.AspectRatioStrategy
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
    val supportedResolutions: List<String> = emptyList(),
    val batteryTempC: Float = 0f,
    val thermalPaused: Boolean = false,
    val h264Supported: Boolean = false,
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

    val h264 = H264Stream()

    private val _status = MutableStateFlow(CameraStatus(h264Supported = H264Stream.isSupported()))
    val status: StateFlow<CameraStatus> = _status

    @Volatile private var settings = Settings()
    @Volatile private var lastFrameNanos = 0L

    private var owner: LifecycleOwner? = null
    private var provider: ProcessCameraProvider? = null
    private var boundConfig: Pair<String, Int>? = null

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = onBatteryChanged(intent)
    }

    init {
        loadSupportedResolutions()
        ContextCompat.registerReceiver(
            context, batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED
        )?.let(::onBatteryChanged)
        settings.onEach {
            this.settings = it
            refresh()
        }.launchIn(scope)
    }

    private fun onBatteryChanged(intent: Intent) {
        val raw = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        if (raw == Int.MIN_VALUE) return
        val tempC = raw / 10f
        val paused = nextThermalPaused(_status.value.thermalPaused, tempC)
        val changed = paused != _status.value.thermalPaused
        _status.update { it.copy(batteryTempC = tempC, thermalPaused = paused) }
        if (changed) {
            Log.w(TAG, if (paused) "Battery at $tempC C, pausing camera" else "Battery cooled to $tempC C, resuming camera")
            refresh()
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun loadSupportedResolutions() {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                val frontCamera = CameraSelector.DEFAULT_FRONT_CAMERA.filter(future.get().availableCameraInfos).firstOrNull()
                val sizes = frontCamera?.let {
                    Camera2CameraInfo.from(it)
                        .getCameraCharacteristic(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                        ?.getOutputSizes(ImageFormat.YUV_420_888)
                }
                _status.update { it.copy(supportedResolutions = filterResolutions(sizes?.toList().orEmpty())) }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to query supported resolutions", e)
            }
        }, ContextCompat.getMainExecutor(context))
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
        if (boundConfig == configOf(s) && _status.value.running) return

        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                val cameraProvider = future.get()
                provider = cameraProvider
                val latest = settings
                if (!shouldRun()) return@addListener
                cameraProvider.unbindAll()
                val size = parseResolution(latest.cameraResolution)
                val resolutionSelector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy(aspectRatioFor(size), AspectRatioStrategy.FALLBACK_RULE_AUTO))
                    .setResolutionStrategy(ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                    .build()
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(resolutionSelector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(analysisExecutor, ::onImage)
                val preview = Preview.Builder()
                    .setResolutionSelector(resolutionSelector)
                    .setTargetFrameRate(Range(latest.cameraFps, latest.cameraFps))
                    .build()
                preview.setSurfaceProvider(ContextCompat.getMainExecutor(context)) { request ->
                    h264.onSurfaceRequest(request, ContextCompat.getMainExecutor(context))
                }
                cameraProvider.bindToLifecycle(owner ?: return@addListener, CameraSelector.DEFAULT_FRONT_CAMERA, analysis, preview)
                boundConfig = configOf(latest)
                _status.update { it.copy(running = true) }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to bind camera", e)
                _status.update { it.copy(running = false) }
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun configOf(s: Settings) = s.cameraResolution to s.cameraFps

    private fun shouldRun(): Boolean {
        val currentOwner = owner ?: return false
        return settings.cameraEnabled && !_status.value.thermalPaused && hasPermission() &&
            currentOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    }

    private fun unbind() {
        provider?.unbindAll()
        h264.reset()
        boundConfig = null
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

        // Preview + ImageAnalysis can only both run up to roughly the screen size on limited-level devices.
        private const val MAX_STREAM_PIXELS = 1280 * 720
        const val PAUSE_AT_BATTERY_C = 42f
        const val RESUME_AT_BATTERY_C = 40f

        fun nextThermalPaused(paused: Boolean, tempC: Float): Boolean = when {
            tempC >= PAUSE_AT_BATTERY_C -> true
            tempC <= RESUME_AT_BATTERY_C -> false
            else -> paused
        }

        private fun isRatio(size: Size, w: Int, h: Int) = size.width * h == size.height * w

        // CameraX only honors an exact size when its aspect ratio is 4:3 or 16:9.
        fun aspectRatioFor(size: Size): Int =
            if (isRatio(size, 16, 9)) AspectRatio.RATIO_16_9 else AspectRatio.RATIO_4_3

        fun filterResolutions(sizes: List<Size>, maxPixels: Int = MAX_STREAM_PIXELS): List<String> =
            sizes.filter { it.width * it.height <= maxPixels && (isRatio(it, 4, 3) || isRatio(it, 16, 9)) }
                .distinct()
                .sortedWith(compareByDescending<Size> { it.width * it.height }.thenByDescending { it.width })
                .map { "${it.width}x${it.height}" }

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
