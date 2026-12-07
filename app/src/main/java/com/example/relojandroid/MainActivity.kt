package com.example.relojandroid

import android.Manifest
import android.os.Bundle

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import com.example.relojandroid.ui.PixelClockScreen
import com.example.relojandroid.ui.theme.RelojAndroidTheme
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach

class MainActivity : ComponentActivity() {

    private lateinit var app: RelojApplication

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        app.cameraStreamer.refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge()
        WindowCompat.setDecorFitsSystemWindows(window, false)

        app = applicationContext as? RelojApplication
            ?: throw IllegalStateException("Application must be RelojApplication")

        app.cameraStreamer.attach(this)
        app.settingsRepository.settings
            .map { it.cameraEnabled }
            .distinctUntilChanged()
            .onEach { enabled ->
                if (enabled && !app.cameraStreamer.hasPermission()) cameraPermission.launch(Manifest.permission.CAMERA)
            }
            .launchIn(lifecycleScope)

        setContent {
            RelojAndroidTheme {
                PixelClockScreen(
                    matrixFlow = app.faceEngine.matrix,
                    onSwipeLeft = { app.faceEngine.nextFace() },
                    onSwipeRight = { app.faceEngine.previousFace() },
                    onTap = { app.faceEngine.onTap() }
                )
            }
        }
    }
}
