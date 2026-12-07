package com.example.relojandroid.camera

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom

data class RtspConfig(val port: Int, val user: String, val password: String)

/**
 * Minimal RTSP server that republishes the hardware H.264 encoder as `rtsp://<host>:<port>/live`.
 * RTP is always interleaved over the RTSP TCP connection (the transport NVRs such as Frigate
 * and ffmpeg use), and every request needs Digest or Basic credentials.
 */
class RtspServer(private val h264: H264Stream, parent: CoroutineScope) {
    private val scope = CoroutineScope(parent.coroutineContext + Job(parent.coroutineContext[Job]) + Dispatchers.IO)
    private var server: ServerSocket? = null
    private var acceptJob: Job? = null
    private val clients = MutableStateFlow(0)
    private val random = SecureRandom()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running

    /** Number of clients that are currently playing. */
    val playing: StateFlow<Int> = clients

    @Synchronized
    fun start(config: RtspConfig) {
        stop()
        if (config.user.isBlank() || config.password.isBlank()) {
            Log.w(TAG, "RTSP needs a username and password; not starting")
            return
        }
        val socket = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(config.port))
            }
        } catch (e: IOException) {
            Log.e(TAG, "Cannot listen on RTSP port ${config.port}", e)
            return
        }
        server = socket
        _running.value = true
        acceptJob = scope.launch {
            while (isActive) {
                val client = try { socket.accept() } catch (_: IOException) { break }
                if (clients.value >= MAX_CLIENTS) { client.close(); continue }
                launch { Connection(client, config).run() }
            }
        }
    }

    @Synchronized
    fun stop() {
        server?.close()
        server = null
        acceptJob?.cancel()
        acceptJob = null
        _running.value = false
    }

    private inner class Connection(private val socket: Socket, private val config: RtspConfig) {
        private val input = BufferedInputStream(socket.getInputStream())
        private val output: OutputStream = socket.getOutputStream()
        private val nonce = ByteArray(8).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        private val session = ByteArray(6).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        private var channel: Int? = null
        private var player: Job? = null
        private var counted = false

        suspend fun run() {
            try {
                socket.soTimeout = IDLE_TIMEOUT_MS
                socket.tcpNoDelay = true
                coroutineScope {
                    while (isActive) {
                        val first = input.read()
                        if (first < 0) break
                        if (first == '$'.code) { // interleaved RTCP from the client: ignore
                            val ch = input.read()
                            val len = (input.read() shl 8) or input.read()
                            input.skip(len.toLong())
                            continue
                        }
                        val request = readRequest(first) ?: break
                        if (!handle(request, this)) break
                    }
                    player?.cancel()
                }
            } catch (_: IOException) {
            } finally {
                if (counted) clients.update { it - 1 }
                try { socket.close() } catch (_: IOException) {}
            }
        }

        private fun readRequest(first: Int): RtspRequest? {
            val head = StringBuilder().append(first.toChar())
            while (!head.endsWith("\r\n\r\n") && !head.endsWith("\n\n")) {
                val b = input.read()
                if (b < 0 || head.length > MAX_REQUEST) return null
                head.append(b.toChar())
            }
            val request = RtspProtocol.parseRequest(head.toString()) ?: return null
            request.headers["content-length"]?.toIntOrNull()?.takeIf { it > 0 }?.let { input.skip(it.toLong()) }
            return request
        }

        private fun reply(request: RtspRequest, status: String, headers: List<String> = emptyList(), body: String = "") {
            val sb = StringBuilder("RTSP/1.0 $status\r\nCSeq: ${request.cseq}\r\n")
            headers.forEach { sb.append(it).append("\r\n") }
            if (body.isNotEmpty()) sb.append("Content-Length: ${body.toByteArray().size}\r\n")
            sb.append("\r\n").append(body)
            synchronized(output) { output.write(sb.toString().toByteArray()); output.flush() }
        }

        /** Returns false when the connection should close. */
        private suspend fun handle(request: RtspRequest, scope: CoroutineScope): Boolean {
            if (request.method != "OPTIONS" &&
                !RtspProtocol.isAuthorized(request.headers["authorization"], config.user, config.password, nonce, request.method)
            ) {
                reply(request, "401 Unauthorized", listOf("WWW-Authenticate: Digest realm=\"${RtspProtocol.REALM}\", nonce=\"$nonce\""))
                return true
            }
            when (request.method) {
                "OPTIONS" -> reply(request, "200 OK", listOf("Public: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN, GET_PARAMETER"))
                "DESCRIBE" -> {
                    val init = if (h264.isReady()) withTimeoutOrNull(3000) { h264.init.filterNotNull().first() } else null
                    if (init == null) {
                        reply(request, "503 Service Unavailable")
                    } else {
                        val host = socket.localAddress.hostAddress ?: "0.0.0.0"
                        reply(
                            request, "200 OK",
                            listOf("Content-Type: application/sdp", "Content-Base: rtsp://$host:${config.port}/live/"),
                            RtspProtocol.sdp(host, init)
                        )
                    }
                }
                "SETUP" -> {
                    val ch = RtspProtocol.interleavedChannel(request.headers["transport"])
                    if (ch == null) {
                        reply(request, "461 Unsupported Transport")
                    } else {
                        channel = ch
                        reply(request, "200 OK", listOf("Transport: RTP/AVP/TCP;unicast;interleaved=$ch-${ch + 1}", "Session: $session;timeout=60"))
                    }
                }
                "PLAY" -> {
                    val ch = channel
                    val init = h264.init.value
                    if (ch == null || init == null || !h264.isReady()) {
                        reply(request, "455 Method Not Valid in This State")
                    } else {
                        reply(request, "200 OK", listOf("Session: $session", "Range: npt=0.000-"))
                        if (player == null) {
                            counted = true
                            clients.update { it + 1 }
                            player = scope.launch { play(ch, init) }
                        }
                    }
                }
                "GET_PARAMETER" -> reply(request, "200 OK", listOf("Session: $session"))
                "TEARDOWN" -> {
                    reply(request, "200 OK", listOf("Session: $session"))
                    return false
                }
                else -> reply(request, "405 Method Not Allowed")
            }
            return true
        }

        private suspend fun play(ch: Int, init: H264Init) = coroutineScope {
            val packetizer = RtpH264Packetizer(ssrc = random.nextInt())
            val watcher = launch {
                h264.generation.first { it != init.generation }
                try { socket.close() } catch (_: IOException) {}
            }
            try {
                var started = false
                h264.samples
                    .onSubscription { h264.requestKeyFrame() }
                    .takeWhile { it.generation == init.generation }
                    .collect { sample ->
                        if (!started && !sample.keyframe) return@collect
                        started = true
                        val packets = packetizer.packetize(sample.nals, sample.ptsUs, sample.keyframe, init.sps, init.pps)
                        synchronized(output) {
                            packets.forEach {
                                output.write(byteArrayOf('$'.code.toByte(), ch.toByte(), (it.size shr 8).toByte(), it.size.toByte()))
                                output.write(it)
                            }
                            output.flush()
                        }
                    }
            } catch (_: IOException) {
            } finally {
                watcher.cancel()
                try { socket.close() } catch (_: IOException) {}
            }
        }
    }

    companion object {
        private const val TAG = "RtspServer"
        private const val MAX_CLIENTS = 4
        private const val MAX_REQUEST = 16 * 1024
        private const val IDLE_TIMEOUT_MS = 90_000
    }
}
