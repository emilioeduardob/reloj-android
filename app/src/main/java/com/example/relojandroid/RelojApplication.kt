package com.example.relojandroid

import android.app.Application
import android.util.Log
import com.example.relojandroid.awtrix.AwtrixSync
import com.example.relojandroid.camera.CameraStreamer
import com.example.relojandroid.camera.RtspConfig
import com.example.relojandroid.camera.RtspServer
import com.example.relojandroid.data.SettingsRepository
import com.example.relojandroid.engine.FaceEngine
import com.example.relojandroid.server.WebServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

class RelojApplication : Application() {

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    lateinit var settingsRepository: SettingsRepository
        private set
    lateinit var faceEngine: FaceEngine
        private set
    lateinit var cameraStreamer: CameraStreamer
        private set
    lateinit var rtspServer: RtspServer
        private set
    lateinit var webServer: WebServer
        private set
    lateinit var awtrixSync: AwtrixSync
        private set

    override fun onCreate() {
        super.onCreate()

        settingsRepository = SettingsRepository(this)
        val iconRepository = AppModule.provideIconRepository(this)
        val faces = AppModule.provideFaces(iconRepository)
        faceEngine = FaceEngine(faces, settingsRepository.settings, applicationScope)
        cameraStreamer = CameraStreamer(this, settingsRepository.settings, applicationScope)
        rtspServer = RtspServer(cameraStreamer.h264, applicationScope)
        awtrixSync = AwtrixSync(settingsRepository.settings)
        webServer = WebServer(this, settingsRepository, iconRepository, faces, faceEngine, cameraStreamer, rtspServer, awtrixSync)

        applicationScope.launch { awtrixSync.run() }

        applicationScope.launch {
            try {
                faceEngine.run()
            } catch (e: Exception) {
                Log.e(TAG, "Face engine crashed", e)
            }
        }

        // Restart the web server whenever the configured port changes.
        settingsRepository.settings
            .map { it.serverPort }
            .distinctUntilChanged()
            .onEach { port ->
                try {
                    webServer.start(port)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start web server on port $port", e)
                }
            }
            .launchIn(applicationScope)

        // The RTSP server follows its settings; it never listens without credentials.
        settingsRepository.settings
            .map { if (it.rtspEnabled) RtspConfig(it.rtspPort, it.rtspUser, it.rtspPassword) else null }
            .distinctUntilChanged()
            .onEach { config -> if (config != null) rtspServer.start(config) else rtspServer.stop() }
            .launchIn(applicationScope)
    }

    companion object {
        private const val TAG = "RelojApplication"
    }
}
