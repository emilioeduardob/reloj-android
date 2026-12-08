package com.example.relojandroid.camera

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.camera.core.SurfaceRequest
import androidx.core.util.Consumer
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.Executor

class H264Init(
    val generation: Int,
    val codec: String,
    val width: Int,
    val height: Int,
    val segment: ByteArray,
    /** Raw parameter sets (NAL units without start code), used by the RTSP SDP. */
    val sps: ByteArray = ByteArray(0),
    val pps: ByteArray = ByteArray(0)
)

class H264Fragment(val generation: Int, val keyframe: Boolean, val data: ByteArray)

/** One encoded access unit as raw NAL units (no start codes) with its presentation time. */
class H264Sample(val generation: Int, val keyframe: Boolean, val ptsUs: Long, val nals: List<ByteArray>)

/**
 * Hardware H.264 encoder fed straight from the camera through the encoder's input surface.
 *
 * The camera sizes its stream from the surface it is given, so the encoder is created when
 * CameraX asks for a Preview surface and lives as long as the camera stays bound. Frames are
 * only packaged into fMP4 fragments while somebody is subscribed.
 */
class H264Stream {
    private val Session.frameDuration get() = Fmp4.TIMESCALE / fps

    private class Session(val generation: Int, val codec: MediaCodec, val surface: Surface, val size: Size, val fps: Int) {
        @Volatile var running = true
        var thread: Thread? = null
    }

    private val _init = MutableStateFlow<H264Init?>(null)
    val init: StateFlow<H264Init?> = _init

    private val _fragments = MutableSharedFlow<H264Fragment>(extraBufferCapacity = 150, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val fragments: SharedFlow<H264Fragment> = _fragments

    private val _samples = MutableSharedFlow<H264Sample>(extraBufferCapacity = 150, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Raw access units for packetizers that do not want fMP4 (RTSP/RTP). Filled only while subscribed. */
    val samples: SharedFlow<H264Sample> = _samples

    private val _generation = MutableStateFlow(0)

    /** Changes every time the encoder is restarted or stopped, which invalidates open sessions. */
    val generation: StateFlow<Int> = _generation

    private var session: Session? = null

    @Volatile var rotationDegrees = 0
        private set
    @Volatile var mirrored = false
        private set

    /** Called by CameraX when the Preview use case needs a surface to render into. */
    @Synchronized
    fun onSurfaceRequest(request: SurfaceRequest, executor: Executor) {
        stopSession()
        val created = try {
            createSession(request.resolution, request.expectedFrameRate.upper.takeIf { it > 0 } ?: DEFAULT_FPS)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start the H.264 encoder", e)
            request.willNotProvideSurface()
            return
        }
        request.setTransformationInfoListener(executor) { info ->
            rotationDegrees = info.rotationDegrees
            mirrored = info.isMirroring
        }
        request.provideSurface(created.surface, executor, Consumer { onSurfaceReleased(created) })
    }

    /** True while an encoder is running, i.e. the camera is bound with its Preview surface. */
    @Synchronized
    fun isReady(): Boolean = session?.running == true

    @Synchronized
    fun requestKeyFrame() {
        try {
            session?.codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (e: Exception) {
            Log.w(TAG, "Keyframe request failed", e)
        }
    }

    /** Stops the encoder and invalidates every open session (the camera was unbound). */
    @Synchronized
    fun reset() = stopSession()

    @Synchronized
    private fun onSurfaceReleased(released: Session) {
        if (session === released) stopSession() else stop(released)
    }

    private fun createSession(size: Size, fps: Int): Session {
        val codec = configureEncoder(size, fps)
        try {
            val surface = codec.createInputSurface()
            codec.start()
            val created = Session(nextGeneration(), codec, surface, size, fps)
            created.thread = Thread({ drain(created) }, "h264-drain").also { it.start() }
            session = created
            return created
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    /**
     * Some encoders (MediaTek on Android 9, e.g. Fire tablets) reject the optional tuning keys,
     * so retry with fewer of them until one configuration is accepted.
     */
    private fun configureEncoder(size: Size, fps: Int): MediaCodec {
        var failure: Exception? = null
        for (tuning in Tuning.entries) {
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                codec.configure(encoderFormat(size, fps, tuning), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                if (tuning != Tuning.FULL) Log.w(TAG, "Encoder configured with $tuning tuning")
                return codec
            } catch (e: Exception) {
                codec.release()
                failure = e
            }
        }
        throw failure!!
    }

    private enum class Tuning { FULL, NO_PROFILE, MINIMAL }

    private fun encoderFormat(size: Size, fps: Int, tuning: Tuning) =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateFor(size, fps))
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            if (tuning == Tuning.MINIMAL) return@apply
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LATENCY, 1)
            if (tuning == Tuning.FULL) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            }
        }

    private fun nextGeneration(): Int {
        _generation.update { it + 1 }
        return _generation.value
    }

    private fun stopSession() {
        session?.let { stop(it) }
        session = null
        _generation.update { it + 1 }
        _init.value = null
    }

    private fun stop(target: Session) {
        target.running = false
        target.thread?.join(1000)
        try { target.codec.stop() } catch (_: Exception) {}
        target.codec.release()
        target.surface.release()
    }

    private fun drain(s: Session) {
        val info = MediaCodec.BufferInfo()
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        var sequence = 0
        var firstPtsUs = -1L
        var lastPtsUs = -1L

        fun learn(nals: List<ByteArray>) {
            nals.forEach {
                when (Fmp4.nalType(it)) { 7 -> sps = it; 8 -> pps = it }
            }
            val sp = sps
            val pp = pps
            if (_init.value == null && sp != null && pp != null) {
                _init.value = H264Init(s.generation, Fmp4.codecString(sp), s.size.width, s.size.height, Fmp4.initSegment(sp, pp, s.size.width, s.size.height), sp, pp)
            }
        }

        try {
            while (s.running) {
                val index = s.codec.dequeueOutputBuffer(info, 100_000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val format = s.codec.outputFormat
                    learn(listOf("csd-0", "csd-1").mapNotNull { key ->
                        format.getByteBuffer(key)?.let { bb -> ByteArray(bb.remaining()).also { bb.duplicate().get(it) } }
                    }.flatMap { Fmp4.splitNalUnits(it) })
                    continue
                }
                if (index < 0) continue
                val buffer = s.codec.getOutputBuffer(index)
                if (buffer != null && info.size > 0) {
                    val needsInit = _init.value == null
                    val wantFragments = _fragments.subscriptionCount.value > 0
                    val wantSamples = _samples.subscriptionCount.value > 0
                    val wanted = wantFragments || wantSamples
                    val data = if (needsInit || wanted) ByteArray(info.size).also { buffer.position(info.offset); buffer.get(it) } else null
                    if (data != null && needsInit) learn(Fmp4.splitNalUnits(data))
                    val isMedia = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                    if (data != null && isMedia && wanted && _init.value != null) {
                        if (firstPtsUs < 0) firstPtsUs = info.presentationTimeUs
                        val duration = if (lastPtsUs < 0) s.frameDuration else
                            ((info.presentationTimeUs - lastPtsUs) * Fmp4.TIMESCALE / 1_000_000).toInt().coerceAtLeast(1)
                        lastPtsUs = info.presentationTimeUs
                        val decodeTime = (info.presentationTimeUs - firstPtsUs) * Fmp4.TIMESCALE / 1_000_000
                        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        if (wantFragments) {
                            _fragments.tryEmit(
                                H264Fragment(s.generation, key, Fmp4.fragment(++sequence, decodeTime, duration, key, Fmp4.annexBToAvcc(data)))
                            )
                        }
                        if (wantSamples) {
                            _samples.tryEmit(H264Sample(s.generation, key, info.presentationTimeUs, Fmp4.splitNalUnits(data)))
                        }
                    }
                }
                s.codec.releaseOutputBuffer(index, false)
            }
        } catch (e: Exception) {
            if (s.running) Log.e(TAG, "H.264 drain loop failed", e)
        }
    }

    companion object {
        private const val TAG = "H264Stream"
        private const val DEFAULT_FPS = 30

        fun bitrateFor(size: Size, fps: Int): Int =
            (size.width * size.height * fps * 0.1).toInt().coerceIn(300_000, 6_000_000)

        fun isSupported(): Boolean =
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any {
                it.isEncoder && it.supportedTypes.any { type -> type.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }
            }
    }
}
