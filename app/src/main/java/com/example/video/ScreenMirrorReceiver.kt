package com.example.video

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.example.R
import com.example.network.NetworkUtils
import com.example.protocol.StreamProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

enum class ReceiverPhase {
    IDLE,
    CONNECTING,
    WAITING_FRAME,
    STREAMING,
    ERROR,
}

data class ReceiverState(
    val phase: ReceiverPhase = ReceiverPhase.IDLE,
    val hostName: String = "",
    val hostIp: String = "",
    val port: Int = StreamProtocol.STREAM_PORT,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val rotationSeq: Int = 0,
    val targetFps: Int = 0,
    val fps: Float = 0f,
    val mbps: Float = 0f,
    val pingMs: Int = 0,
    val decodeMs: Int = 0,
    val latencyMs: Int = 0,
    val droppedFrames: Long = 0L,
    val errorMessage: String? = null,
) {
    val isActive: Boolean
        get() = phase == ReceiverPhase.CONNECTING ||
            phase == ReceiverPhase.WAITING_FRAME ||
            phase == ReceiverPhase.STREAMING

    val aspectRatio: Float
        get() = if (videoWidth > 0 && videoHeight > 0) {
            videoWidth.toFloat() / videoHeight.toFloat()
        } else {
            9f / 16f
        }

    val resolutionLabel: String
        get() = if (videoWidth > 0 && videoHeight > 0) "${videoWidth}×${videoHeight}" else "—"
}

/**
 * Rolling median helper to reject single Wi-Fi beacon spikes in ping readings.
 */
class RollingMedian(private val maxSize: Int = 5) {
    private val samples = ArrayDeque<Float>(maxSize)

    @Synchronized
    fun add(value: Float) {
        if (samples.size >= maxSize) {
            samples.removeFirst()
        }
        samples.addLast(value)
    }

    @Synchronized
    fun clear() {
        samples.clear()
    }

    @Synchronized
    fun median(): Float? {
        if (samples.isEmpty()) return null
        val sorted = samples.toList().sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2f
    }
}

class ScreenMirrorReceiver(private val context: Context) {

    companion object {
        private const val TAG = "ScreenMirrorReceiver"
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val AUTH_TIMEOUT_MS = 5_000
        private const val STREAM_READ_TIMEOUT_MS = 8_000
        private const val KEYFRAME_REQ_COOLDOWN_MS = 300L
        private const val INPUT_DEQUEUE_TIMEOUT_US = 15_000L
        private const val UDP_PING_INTERVAL_MS = 500L
        private const val TCP_KEEPALIVE_PING_MS = 2_000L
        private const val STATS_PUBLISH_INTERVAL_MS = 1_000L
        private const val MAX_AUDIO_QUEUE_CHUNKS = 3
        private const val MAX_SUBMIT_TRACKED = 64
    }

    private val _state = MutableStateFlow(ReceiverState())
    val state: StateFlow<ReceiverState> = _state.asStateFlow()

    private val running = AtomicBoolean(false)
    private val waitingForKeyframe = AtomicBoolean(true)
    private val droppedFrames = AtomicLong(0L)
    private val lastKeyframeReqMs = AtomicLong(0L)
    private val firstFrameRendered = AtomicBoolean(false)
    private val rotationSeq = AtomicInteger(0)

    @Volatile
    private var socket: Socket? = null
    @Volatile
    private var outputStream: DataOutputStream? = null
    private val writeLock = Any()

    private val decoderLock = Any()
    @Volatile
    private var decoder: MediaCodec? = null
    @Volatile
    private var currentSurface: Surface? = null
    @Volatile
    private var pendingConfig: StreamProtocol.VideoConfigPayload? = null

    // Real-time audio playback (PCM16 stereo)
    private val audioLock = Object()
    private val audioQueue = ArrayDeque<ByteArray>()
    @Volatile
    private var audioTrack: AudioTrack? = null
    @Volatile
    private var audioPlayActive = false
    private var audioPlayThread: Thread? = null

    // Dedicated out-of-band UDP ping probe (immune to TCP video queue blocking)
    @Volatile
    private var udpPingSocket: DatagramSocket? = null
    private var udpPingTxThread: Thread? = null
    private var udpPingRxThread: Thread? = null
    private val pingMedian = RollingMedian(5)
    private val tcpPingSamples = ArrayDeque<Float>(5)
    @Volatile
    private var lastUdpPongElapsedMs = 0L

    private var networkThread: Thread? = null
    private var drainThread: Thread? = null
    private var tcpPingThread: Thread? = null

    // Accurate telemetry counters
    private val bytesInWindow = AtomicLong(0L)
    private val renderedInWindow = AtomicLong(0L)
    private val frameSubmitTimeNs = ConcurrentHashMap<Long, Long>()
    @Volatile
    private var statsWindowStartMs = 0L
    @Volatile
    private var smoothedDecodeMs = 0f
    @Volatile
    private var lastStatsPublishMs = 0L

    fun attachSurface(surface: Surface) {
        val configToApply: StreamProtocol.VideoConfigPayload?
        synchronized(decoderLock) {
            currentSurface = surface
            configToApply = pendingConfig
        }
        if (running.get() && configToApply != null) {
            configureDecoder(configToApply, surface)
            requestKeyframe(force = true)
        }
    }

    fun detachSurface() {
        synchronized(decoderLock) {
            currentSurface = null
            releaseDecoderLocked()
        }
    }

    fun connect(ip: String, port: Int, pin: String, deviceName: String = "") {
        disconnect()
        val cleanIp = ip.trim()
        running.set(true)
        waitingForKeyframe.set(true)
        firstFrameRendered.set(false)
        droppedFrames.set(0L)
        bytesInWindow.set(0L)
        renderedInWindow.set(0L)
        frameSubmitTimeNs.clear()
        pingMedian.clear()
        synchronized(tcpPingSamples) { tcpPingSamples.clear() }
        lastUdpPongElapsedMs = 0L
        smoothedDecodeMs = 0f
        pendingConfig = null

        _state.value = ReceiverState(
            phase = ReceiverPhase.CONNECTING,
            hostName = deviceName,
            hostIp = cleanIp,
            port = port,
            errorMessage = null,
        )

        networkThread = Thread({
            runReceiverSession(cleanIp, port, pin)
        }, "MirrorReceiver-Net").apply {
            priority = Thread.MAX_PRIORITY - 1
            start()
        }
    }

    fun disconnect(clearError: Boolean = true) {
        val wasRunning = running.getAndSet(false)
        if (wasRunning) {
            sendControlPacketAsync(StreamProtocol.TYPE_BYE)
        }
        stopAudioPlayback()
        stopUdpPing()
        safeCloseSocket(socket)
        socket = null
        outputStream = null

        synchronized(decoderLock) {
            releaseDecoderLocked()
        }
        frameSubmitTimeNs.clear()

        tcpPingThread?.interrupt()
        drainThread?.interrupt()
        networkThread?.interrupt()
        tcpPingThread = null
        drainThread = null
        networkThread = null

        if (clearError) {
            _state.update {
                ReceiverState(
                    phase = ReceiverPhase.IDLE,
                    hostName = it.hostName,
                    hostIp = it.hostIp,
                    port = it.port,
                )
            }
        }
    }

    private fun runReceiverSession(ip: String, port: Int, pin: String) {
        var s: Socket? = null
        val wifiLock = NetworkUtils.acquireLowLatencyWifiLock(context)
        try {
            s = Socket()
            s.tcpNoDelay = true
            s.receiveBufferSize = StreamProtocol.SOCKET_BUFFER_BYTES
            s.sendBufferSize = 64 * 1024
            s.connect(InetSocketAddress(ip, port), CONNECT_TIMEOUT_MS)
            s.soTimeout = AUTH_TIMEOUT_MS

            if (!running.get()) {
                safeCloseSocket(s)
                return
            }

            socket = s
            val input = DataInputStream(BufferedInputStream(s.getInputStream(), 64 * 1024))
            val output = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 32 * 1024))
            outputStream = output

            // Step 1: Send 4-digit PIN and verify response
            synchronized(writeLock) {
                StreamProtocol.writePacket(
                    out = output,
                    type = StreamProtocol.TYPE_PIN_AUTH,
                    timestampUs = System.nanoTime() / 1000L,
                    payload = pin.toByteArray(Charsets.UTF_8),
                )
            }

            val authResp = StreamProtocol.readPacket(input)
                ?: throw IOException(context.getString(R.string.err_connection_lost))
            if (authResp.type != StreamProtocol.TYPE_AUTH_RESULT || authResp.payload.isEmpty()) {
                throw IOException(context.getString(R.string.err_connection_lost))
            }
            if (authResp.payload[0] != StreamProtocol.AUTH_OK) {
                failWithError(context.getString(R.string.err_wrong_pin))
                return
            }

            // Authenticated! Switch to streaming mode
            s.soTimeout = STREAM_READ_TIMEOUT_MS
            val nowMs = SystemClock.elapsedRealtime()
            statsWindowStartMs = nowMs
            lastStatsPublishMs = nowMs
            _state.update {
                it.copy(phase = ReceiverPhase.WAITING_FRAME, errorMessage = null)
            }

            startUdpPing(ip)
            startTcpKeepalivePingThread()
            startDrainThread()

            requestKeyframe(force = true)

            // Step 2: Receive audio/video config and live frames
            while (running.get()) {
                val packet = StreamProtocol.readPacket(input) ?: break
                when (packet.type) {
                    StreamProtocol.TYPE_AUDIO_CONFIG -> {
                        val audioConfig = StreamProtocol.AudioConfigPayload.decode(packet.payload)
                        startAudioPlayback(audioConfig)
                    }

                    StreamProtocol.TYPE_AUDIO_FRAME -> {
                        bytesInWindow.addAndGet((packet.payload.size + StreamProtocol.HEADER_SIZE).toLong())
                        enqueueAudioChunk(packet.payload)
                    }

                    StreamProtocol.TYPE_VIDEO_CONFIG -> {
                        val config = StreamProtocol.VideoConfigPayload.decode(packet.payload)
                        handleVideoConfig(config)
                    }

                    StreamProtocol.TYPE_VIDEO_KEYFRAME -> {
                        bytesInWindow.addAndGet((packet.payload.size + StreamProtocol.HEADER_SIZE).toLong())
                        feedFrameToDecoder(packet.payload, packet.timestampUs, isKeyFrame = true)
                    }

                    StreamProtocol.TYPE_VIDEO_FRAME -> {
                        bytesInWindow.addAndGet((packet.payload.size + StreamProtocol.HEADER_SIZE).toLong())
                        feedFrameToDecoder(packet.payload, packet.timestampUs, isKeyFrame = false)
                    }

                    StreamProtocol.TYPE_PONG -> {
                        val rttMs = (System.nanoTime() / 1000L - packet.timestampUs) / 1000f
                        if (rttMs in 0f..2000f) {
                            synchronized(tcpPingSamples) {
                                if (tcpPingSamples.size >= 5) tcpPingSamples.removeFirst()
                                tcpPingSamples.addLast(rttMs)
                            }
                        }
                    }

                    StreamProtocol.TYPE_BYE -> break
                }
            }

            if (running.get()) {
                failWithError(context.getString(R.string.err_connection_lost))
            }
        } catch (_: UnknownHostException) {
            if (running.get()) failWithError(context.getString(R.string.err_unreachable_ip))
        } catch (_: NoRouteToHostException) {
            if (running.get()) failWithError(context.getString(R.string.err_unreachable_ip))
        } catch (_: ConnectException) {
            if (running.get()) failWithError(context.getString(R.string.err_unreachable_ip))
        } catch (_: SocketTimeoutException) {
            if (running.get()) {
                val msg = if (_state.value.phase == ReceiverPhase.CONNECTING) {
                    context.getString(R.string.err_unreachable_ip)
                } else {
                    context.getString(R.string.err_connection_lost)
                }
                failWithError(msg)
            }
        } catch (e: IOException) {
            Log.i(TAG, "Receiver network IO ended: ${e.message}")
            if (running.get()) failWithError(context.getString(R.string.err_connection_lost))
        } catch (e: Exception) {
            Log.e(TAG, "Receiver unexpected error: ${e.message}", e)
            if (running.get()) failWithError(context.getString(R.string.err_decoder_init))
        } finally {
            NetworkUtils.releaseWifiLock(wifiLock)
            stopAudioPlayback()
            stopUdpPing()
            safeCloseSocket(s)
            if (socket === s) {
                socket = null
                outputStream = null
            }
        }
    }

    private fun startAudioPlayback(config: StreamProtocol.AudioConfigPayload) {
        stopAudioPlayback()

        val channelOut = if (config.channelCount == 1) {
            AudioFormat.CHANNEL_OUT_MONO
        } else {
            AudioFormat.CHANNEL_OUT_STEREO
        }
        val minBuf = AudioTrack.getMinBufferSize(
            config.sampleRate,
            channelOut,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) return

        val chunkBytes = (config.sampleRate / 50) * config.channelCount * 2
        val bufSize = max(minBuf, chunkBytes * 4)

        val track = try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
            val format = AudioFormat.Builder()
                .setSampleRate(config.sampleRate)
                .setChannelMask(channelOut)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build()

            val builder = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }
            builder.build()
        } catch (e: Exception) {
            Log.w(TAG, "AudioTrack init failed: ${e.message}")
            return
        }

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            try {
                track.release()
            } catch (_: Exception) {
            }
            return
        }

        try {
            track.play()
        } catch (e: Exception) {
            Log.w(TAG, "AudioTrack play failed: ${e.message}")
            track.release()
            return
        }

        audioTrack = track
        audioPlayActive = true
        synchronized(audioLock) { audioQueue.clear() }

        audioPlayThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            while (audioPlayActive && running.get()) {
                val chunk = synchronized(audioLock) {
                    while (audioQueue.isEmpty() && audioPlayActive && running.get()) {
                        try {
                            audioLock.wait(100L)
                        } catch (_: InterruptedException) {
                            return@Thread
                        }
                    }
                    if (!audioQueue.isEmpty()) audioQueue.removeFirst() else null
                }
                if (chunk == null) continue
                try {
                    track.write(chunk, 0, chunk.size)
                } catch (_: IllegalStateException) {
                    break
                } catch (e: Exception) {
                    Log.w(TAG, "AudioTrack write error: ${e.message}")
                }
            }
        }, "MirrorReceiver-AudioPlay").apply { start() }
    }

    private fun enqueueAudioChunk(data: ByteArray) {
        if (!audioPlayActive) return
        synchronized(audioLock) {
            while (audioQueue.size >= MAX_AUDIO_QUEUE_CHUNKS) {
                audioQueue.removeFirst() // Drop oldest audio to prevent sync drift
            }
            audioQueue.addLast(data)
            audioLock.notifyAll()
        }
    }

    private fun stopAudioPlayback() {
        audioPlayActive = false
        synchronized(audioLock) {
            audioQueue.clear()
            audioLock.notifyAll()
        }
        val track = audioTrack
        audioTrack = null
        if (track != null) {
            try {
                track.pause()
                track.flush()
            } catch (_: Exception) {
            }
            try {
                track.release()
            } catch (_: Exception) {
            }
        }
        audioPlayThread?.interrupt()
        audioPlayThread = null
    }

    private fun startUdpPing(hostIp: String) {
        stopUdpPing()
        val socket = try {
            DatagramSocket().apply {
                soTimeout = 1_000
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed opening UDP ping socket: ${e.message}")
            return
        }
        val targetAddr = try {
            InetAddress.getByName(hostIp)
        } catch (_: Exception) {
            socket.close()
            return
        }
        udpPingSocket = socket

        udpPingRxThread = Thread({
            val buf = ByteArray(128)
            while (running.get() && udpPingSocket === socket) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                    if (text.startsWith(StreamProtocol.UDP_PING_PREFIX)) {
                        val parts = text.split('|')
                        val sentNs = parts.getOrNull(2)?.toLongOrNull() ?: continue
                        val rttMs = (System.nanoTime() - sentNs) / 1_000_000f
                        if (rttMs in 0f..2_000f) {
                            pingMedian.add(rttMs)
                            lastUdpPongElapsedMs = SystemClock.elapsedRealtime()
                        }
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: SocketException) {
                    break
                } catch (_: Exception) {
                }
            }
        }, "MirrorReceiver-UdpPingRx").apply {
            priority = Thread.MAX_PRIORITY - 1
            start()
        }

        udpPingTxThread = Thread({
            var seq = 0L
            while (running.get() && udpPingSocket === socket) {
                try {
                    val msg = "${StreamProtocol.UDP_PING_PREFIX}${seq++}|${System.nanoTime()}"
                        .toByteArray(Charsets.UTF_8)
                    val packet = DatagramPacket(msg, msg.size, targetAddr, StreamProtocol.PING_PORT)
                    socket.send(packet)
                } catch (_: Exception) {
                }
                maybePublishStats()
                try {
                    Thread.sleep(UDP_PING_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "MirrorReceiver-UdpPingTx").apply { start() }
    }

    private fun stopUdpPing() {
        val s = udpPingSocket
        udpPingSocket = null
        try {
            s?.close()
        } catch (_: Exception) {
        }
        udpPingTxThread?.interrupt()
        udpPingRxThread?.interrupt()
        udpPingTxThread = null
        udpPingRxThread = null
    }

    private fun handleVideoConfig(config: StreamProtocol.VideoConfigPayload) {
        Log.i(TAG, "Received VIDEO_CONFIG ${config.width}x${config.height}@${config.fps}")
        pendingConfig = config
        waitingForKeyframe.set(true)
        frameSubmitTimeNs.clear()
        val seq = rotationSeq.incrementAndGet()
        _state.update {
            it.copy(
                videoWidth = config.width,
                videoHeight = config.height,
                rotationSeq = seq,
                targetFps = config.fps,
            )
        }
        val surface = synchronized(decoderLock) { currentSurface }
        if (surface != null && surface.isValid) {
            configureDecoder(config, surface)
            requestKeyframe(force = true)
        }
    }

    private fun configureDecoder(config: StreamProtocol.VideoConfigPayload, surface: Surface) {
        synchronized(decoderLock) {
            releaseDecoderLocked()
            if (!surface.isValid) return
            try {
                val codec = VideoCodecHelper.createAndConfigureDecoder(
                    width = config.width,
                    height = config.height,
                    sps = config.sps,
                    pps = config.pps,
                    surface = surface,
                )
                codec.start()
                decoder = codec
                waitingForKeyframe.set(true)
                frameSubmitTimeNs.clear()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to configure decoder: ${e.message}", e)
                failWithError(context.getString(R.string.err_decoder_init))
            }
        }
    }

    private fun feedFrameToDecoder(data: ByteArray, timestampUs: Long, isKeyFrame: Boolean) {
        if (waitingForKeyframe.get()) {
            if (!isKeyFrame) {
                droppedFrames.incrementAndGet()
                return
            }
            waitingForKeyframe.set(false)
        }

        val codec = synchronized(decoderLock) { decoder } ?: return
        val inputIndex = try {
            codec.dequeueInputBuffer(INPUT_DEQUEUE_TIMEOUT_US)
        } catch (_: IllegalStateException) {
            return
        } catch (e: Exception) {
            Log.w(TAG, "dequeueInputBuffer failed: ${e.message}")
            return
        }

        if (inputIndex < 0) {
            droppedFrames.incrementAndGet()
            waitingForKeyframe.set(true)
            requestKeyframe(force = false)
            return
        }

        try {
            val inputBuffer = codec.getInputBuffer(inputIndex) ?: return
            inputBuffer.clear()
            if (data.size > inputBuffer.capacity()) {
                codec.queueInputBuffer(inputIndex, 0, 0, 0L, 0)
                droppedFrames.incrementAndGet()
                waitingForKeyframe.set(true)
                requestKeyframe(force = false)
                return
            }
            inputBuffer.put(data)

            // Record exact submit time keyed by PTS for truthful per-frame decode latency
            if (frameSubmitTimeNs.size >= MAX_SUBMIT_TRACKED) {
                frameSubmitTimeNs.clear()
            }
            frameSubmitTimeNs[timestampUs] = System.nanoTime()

            val flags = if (isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            codec.queueInputBuffer(inputIndex, 0, data.size, timestampUs, flags)
        } catch (_: IllegalStateException) {
        } catch (e: Exception) {
            Log.w(TAG, "queueInputBuffer failed: ${e.message}")
        }
    }

    private fun startDrainThread() {
        drainThread = Thread({
            val info = MediaCodec.BufferInfo()
            while (running.get()) {
                val codec = synchronized(decoderLock) { decoder }
                if (codec == null) {
                    SystemClock.sleep(10)
                    continue
                }

                try {
                    val outIndex = codec.dequeueOutputBuffer(info, 15_000L)
                    when {
                        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            updateRealOutputDimensions(codec.outputFormat)
                        }

                        outIndex >= 0 -> {
                            // Zero-buffer policy: discard older ready frames and render newest immediately
                            var latestIndex = outIndex
                            var latestPtsUs = info.presentationTimeUs
                            var droppedBurst = 0
                            while (true) {
                                val nextIndex = try {
                                    codec.dequeueOutputBuffer(info, 0L)
                                } catch (_: Exception) {
                                    -1
                                }
                                if (nextIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                    updateRealOutputDimensions(codec.outputFormat)
                                } else if (nextIndex >= 0) {
                                    frameSubmitTimeNs.remove(latestPtsUs)
                                    try {
                                        codec.releaseOutputBuffer(latestIndex, false)
                                    } catch (_: Exception) {
                                    }
                                    latestIndex = nextIndex
                                    latestPtsUs = info.presentationTimeUs
                                    droppedBurst++
                                } else {
                                    break
                                }
                            }
                            if (droppedBurst > 0) {
                                droppedFrames.addAndGet(droppedBurst.toLong())
                            }

                            val renderNowNs = System.nanoTime()
                            val submittedNs = frameSubmitTimeNs.remove(latestPtsUs)
                            if (submittedNs != null) {
                                val decodeMs = (renderNowNs - submittedNs) / 1_000_000f
                                if (decodeMs in 0.1f..250f) {
                                    smoothedDecodeMs = if (smoothedDecodeMs <= 0f) {
                                        decodeMs
                                    } else {
                                        smoothedDecodeMs * 0.75f + decodeMs * 0.25f
                                    }
                                }
                            }

                            codec.releaseOutputBuffer(latestIndex, true)
                            renderedInWindow.incrementAndGet()

                            if (firstFrameRendered.compareAndSet(false, true)) {
                                // Reset measurement window right when first real frame hits screen
                                val nowMs = SystemClock.elapsedRealtime()
                                statsWindowStartMs = nowMs
                                lastStatsPublishMs = nowMs
                                renderedInWindow.set(1L)
                                bytesInWindow.set(0L)
                                _state.update { it.copy(phase = ReceiverPhase.STREAMING) }
                            }
                        }
                    }
                } catch (_: IllegalStateException) {
                    SystemClock.sleep(10)
                } catch (e: Exception) {
                    if (running.get()) {
                        Log.w(TAG, "Output drain error: ${e.message}")
                        SystemClock.sleep(15)
                    }
                }

                maybePublishStats()
            }
        }, "MirrorReceiver-Drain").apply {
            priority = Thread.MAX_PRIORITY - 1
            start()
        }
    }

    private fun updateRealOutputDimensions(format: MediaFormat) {
        val rawW = if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else 0
        val rawH = if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else 0
        val cropW = if (format.containsKey("crop-right") && format.containsKey("crop-left")) {
            format.getInteger("crop-right") - format.getInteger("crop-left") + 1
        } else {
            rawW
        }
        val cropH = if (format.containsKey("crop-bottom") && format.containsKey("crop-top")) {
            format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1
        } else {
            rawH
        }
        if (cropW > 0 && cropH > 0) {
            val prev = _state.value
            if (prev.videoWidth != cropW || prev.videoHeight != cropH) {
                val seq = rotationSeq.incrementAndGet()
                _state.update {
                    it.copy(videoWidth = cropW, videoHeight = cropH, rotationSeq = seq)
                }
            }
        }
    }

    private fun startTcpKeepalivePingThread() {
        tcpPingThread = Thread({
            while (running.get()) {
                sendControlPacket(StreamProtocol.TYPE_PING, System.nanoTime() / 1000L)
                try {
                    Thread.sleep(TCP_KEEPALIVE_PING_MS)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "MirrorReceiver-TcpPing").apply { start() }
    }

    private fun maybePublishStats() {
        val nowMs = SystemClock.elapsedRealtime()
        val elapsed = nowMs - statsWindowStartMs
        if (elapsed < STATS_PUBLISH_INTERVAL_MS || nowMs - lastStatsPublishMs < STATS_PUBLISH_INTERVAL_MS) {
            return
        }
        lastStatsPublishMs = nowMs

        val frames = renderedInWindow.getAndSet(0L)
        val bytes = bytesInWindow.getAndSet(0L)
        statsWindowStartMs = nowMs

        val fps = frames * 1000f / elapsed
        val mbps = (bytes * 8f) / (elapsed * 1000f)

        val udpFresh = (nowMs - lastUdpPongElapsedMs) <= 2_500L
        val pingFloat: Float? = if (udpFresh) {
            pingMedian.median()
        } else {
            synchronized(tcpPingSamples) { tcpPingSamples.minOrNull() }
        }
        val pingInt = pingFloat?.let { kotlin.math.round(it).toInt().coerceAtLeast(1) } ?: 0
        val decodeInt = if (smoothedDecodeMs > 0f) kotlin.math.round(smoothedDecodeMs).toInt().coerceAtLeast(1) else 0
        val estLatency = when {
            pingFloat != null && smoothedDecodeMs > 0f -> kotlin.math.round((pingFloat / 2f) + smoothedDecodeMs).toInt().coerceAtLeast(1)
            pingFloat != null -> kotlin.math.round(pingFloat / 2f).toInt().coerceAtLeast(1)
            else -> decodeInt
        }

        _state.update {
            it.copy(
                fps = fps,
                mbps = mbps,
                pingMs = pingInt,
                decodeMs = decodeInt,
                latencyMs = estLatency,
                droppedFrames = droppedFrames.get(),
            )
        }
    }

    private fun requestKeyframe(force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val prev = lastKeyframeReqMs.get()
        if (!force && now - prev < KEYFRAME_REQ_COOLDOWN_MS) return
        if (lastKeyframeReqMs.compareAndSet(prev, now)) {
            sendControlPacketAsync(StreamProtocol.TYPE_REQUEST_KEYFRAME)
        }
    }

    private fun sendControlPacketAsync(type: Byte) {
        if (outputStream == null) return
        Thread({
            sendControlPacket(type, System.nanoTime() / 1000L)
        }, "MirrorReceiver-Ctrl").start()
    }

    private fun sendControlPacket(type: Byte, timestampUs: Long) {
        val out = outputStream ?: return
        try {
            synchronized(writeLock) {
                StreamProtocol.writePacket(out, type, timestampUs, StreamProtocol.EMPTY_BYTES)
            }
        } catch (_: IOException) {
        }
    }

    private fun failWithError(message: String) {
        running.set(false)
        stopAudioPlayback()
        stopUdpPing()
        safeCloseSocket(socket)
        socket = null
        outputStream = null
        synchronized(decoderLock) {
            releaseDecoderLocked()
        }
        frameSubmitTimeNs.clear()
        _state.update {
            it.copy(
                phase = ReceiverPhase.ERROR,
                fps = 0f,
                mbps = 0f,
                pingMs = 0,
                decodeMs = 0,
                latencyMs = 0,
                errorMessage = message,
            )
        }
    }

    private fun releaseDecoderLocked() {
        val codec = decoder
        decoder = null
        if (codec != null) {
            try {
                codec.stop()
            } catch (_: Exception) {
            }
            try {
                codec.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun safeCloseSocket(s: Socket?) {
        if (s == null) return
        try {
            s.close()
        } catch (_: Exception) {
        }
    }
}
