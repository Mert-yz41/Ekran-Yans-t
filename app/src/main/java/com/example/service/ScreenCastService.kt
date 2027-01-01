package com.example.service

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
import com.example.network.LanDiscoveryProtocol
import com.example.network.NetworkUtils
import com.example.network.SenderDiscoveryAdvertiser
import com.example.protocol.StreamProtocol
import com.example.video.EncoderProfile
import com.example.video.VideoCodecHelper
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.BindException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

class ScreenCastService : Service() {

    companion object {
        private const val TAG = "ScreenCastService"
        private const val CHANNEL_ID = "screen_cast_channel"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.example.action.START_CAST"
        const val ACTION_STOP = "com.example.action.STOP_CAST"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_PIN = "extra_pin"

        private const val VIRTUAL_DISPLAY_NAME = "EkranYansitVirtualDisplay"
        private const val MAX_QUEUED_VIDEO_FRAMES = 6
        private const val MAX_QUEUED_VIDEO_BYTES = 1_000_000 // anti-bloat cap
        private const val MAX_QUEUED_AUDIO_FRAMES = 3 // ~60 ms max audio queue

        fun buildStartIntent(
            context: Context,
            resultCode: Int,
            resultData: Intent,
            port: Int,
            pin: String,
        ): Intent = Intent(context, ScreenCastService::class.java).apply {
            action = ACTION_START
            putExtra(EXTRA_RESULT_CODE, resultCode)
            putExtra(EXTRA_RESULT_DATA, resultData)
            putExtra(EXTRA_PORT, port)
            putExtra(EXTRA_PIN, pin)
        }

        fun buildStopIntent(context: Context): Intent =
            Intent(context, ScreenCastService::class.java).apply {
                action = ACTION_STOP
            }
    }

    private data class QueuedPacket(
        val type: Byte,
        val timestampUs: Long,
        val data: ByteArray,
    )

    private val isRunning = AtomicBoolean(false)
    private val isClientConnected = AtomicBoolean(false)
    private val awaitingKeyframeAfterDrop = AtomicBoolean(false)
    private val droppedFrames = AtomicLong(0L)

    private var wifiLock: WifiManager.WifiLock? = null

    // Adaptive bitrate: back off when the network can't keep up, recover slowly
    @Volatile
    private var liveBitrate = VideoCodecHelper.TARGET_BITRATE_BPS
    @Volatile
    private var lastBitrateChangeMs = 0L
    private var serverPort: Int = StreamProtocol.STREAM_PORT
    private var sessionPin: String = ""
    private var discoveryAdvertiser: SenderDiscoveryAdvertiser? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var currentProfile: EncoderProfile? = null
    private var lastDisplayDensityDpi: Int = 320
    private var lastCaptureWidth: Int = 0
    private var lastCaptureHeight: Int = 0
    private var lastDisplayRotation: Int = -1

    // Internal playback audio capture (API 29+ AudioPlaybackCaptureConfiguration)
    private var audioRecord: AudioRecord? = null
    private var audioCaptureThread: Thread? = null
    @Volatile
    private var audioCaptureActive = false
    @Volatile
    private var activeAudioSampleRate = StreamProtocol.AUDIO_SAMPLE_RATE

    // Out-of-band UDP echo socket for true, unblocked network ping RTT
    private var pingEchoSocket: DatagramSocket? = null
    private var pingEchoThread: Thread? = null

    private var displayManager: DisplayManager? = null
    private var callbackThread: HandlerThread? = null
    private var callbackHandler: Handler? = null
    private var encoderThread: Thread? = null
    private var serverThread: Thread? = null
    private var writerThread: Thread? = null

    @Volatile
    private var encoderLoopActive = false
    private val encoderLock = Any()

    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var clientSocket: Socket? = null
    @Volatile
    private var clientOut: DataOutputStream? = null
    private val writeLock = Any()

    private val sendQueueLock = Object()
    private val videoQueue = ArrayDeque<QueuedPacket>()
    private val audioQueue = ArrayDeque<QueuedPacket>()
    @Volatile
    private var queuedVideoBytes = 0

    @Volatile
    private var latestSps: ByteArray = StreamProtocol.EMPTY_BYTES
    @Volatile
    private var latestPps: ByteArray = StreamProtocol.EMPTY_BYTES
    @Volatile
    private var pendingResizeRunnable: Runnable? = null
    @Volatile
    private var followUpResizeRunnable: Runnable? = null

    // Bandwidth/FPS accounting (sender video frames + total bytes)
    private var statsWindowStartMs = 0L
    private var statsFramesSent = 0
    private var statsBytesSent = 0L

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system/user")
            stopCastAndShutdown(errorMsg = null)
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            if (width <= 0 || height <= 0 || !isRunning.get()) return
            scheduleResize(width, height)
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (!isRunning.get() || displayId != Display.DEFAULT_DISPLAY) return
            val rotation = readCurrentRotation()
            val (w, h, _) = readCurrentDisplayMetrics()
            if (rotation != lastDisplayRotation || w != lastCaptureWidth || h != lastCaptureHeight) {
                lastDisplayRotation = rotation
                scheduleResize(w, h)
                scheduleFollowUpResizeCheck()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        callbackThread = HandlerThread("MediaProjectionCallbacks").apply { start() }
        callbackHandler = Handler(callbackThread!!.looper)
        discoveryAdvertiser = SenderDiscoveryAdvertiser(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCastAndShutdown(errorMsg = null)
                return START_NOT_STICKY
            }

            ACTION_START -> {
                if (isRunning.get()) {
                    Log.w(TAG, "Service already running; ignoring duplicate START")
                    return START_NOT_STICKY
                }
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                serverPort = StreamProtocol.STREAM_PORT
                sessionPin = intent.getStringExtra(EXTRA_PIN).orEmpty()

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    ScreenCastStateHolder.update {
                        it.copy(
                            phase = CastPhase.ERROR,
                            errorMessage = getString(R.string.err_projection_denied),
                        )
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }

                // Mandatory Android 14+ ordering:
                // 1) Start foreground with mediaProjection (+ microphone ONLY if RECORD_AUDIO granted)
                startForegroundWithType(
                    buildNotification(
                        getString(
                            R.string.notif_waiting_auto,
                            LanDiscoveryProtocol.getDeviceDisplayName(),
                        ),
                    ),
                )

                startProjectionAndServer(resultCode, resultData)
            }
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!isRunning.get()) return
        val (w, h, _) = readCurrentDisplayMetrics()
        if (w > 0 && h > 0) {
            scheduleResize(w, h)
            scheduleFollowUpResizeCheck()
        }
    }

    private fun scheduleResize(newWidth: Int, newHeight: Int) {
        val handler = callbackHandler ?: return
        pendingResizeRunnable?.let { handler.removeCallbacks(it) }
        val runnable = Runnable {
            if (!isRunning.get()) return@Runnable
            val (actualW, actualH, _) = readCurrentDisplayMetrics()
            val targetW = if (actualW > 0) actualW else newWidth
            val targetH = if (actualH > 0) actualH else newHeight
            if (targetW == lastCaptureWidth && targetH == lastCaptureHeight) return@Runnable
            handleDisplayResize(targetW, targetH)
        }
        pendingResizeRunnable = runnable
        handler.postDelayed(runnable, 140L)
    }

    private fun scheduleFollowUpResizeCheck() {
        val handler = callbackHandler ?: return
        followUpResizeRunnable?.let { handler.removeCallbacks(it) }
        val runnable = Runnable {
            if (!isRunning.get()) return@Runnable
            val (actualW, actualH, _) = readCurrentDisplayMetrics()
            if (actualW > 0 && actualH > 0 &&
                (actualW != lastCaptureWidth || actualH != lastCaptureHeight)
            ) {
                handleDisplayResize(actualW, actualH)
            }
        }
        followUpResizeRunnable = runnable
        handler.postDelayed(runnable, 480L)
    }

    private fun startProjectionAndServer(resultCode: Int, resultData: Intent) {
        val localIp = NetworkUtils.getLocalIpAddress(this)
        isRunning.set(true)
        wifiLock = NetworkUtils.acquireLowLatencyWifiLock(this)
        droppedFrames.set(0L)
        latestSps = StreamProtocol.EMPTY_BYTES
        latestPps = StreamProtocol.EMPTY_BYTES

        try {
            // 2) Obtain MediaProjection AFTER startForeground()
            val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = projectionManager.getMediaProjection(resultCode, resultData)
                ?: throw IllegalStateException("MediaProjection null döndü")
            mediaProjection = projection

            // 3) Register callback BEFORE createVirtualDisplay()
            projection.registerCallback(projectionCallback, callbackHandler)
            displayManager?.registerDisplayListener(displayListener, callbackHandler)

            // 4) Configure hardware H.264 encoder & input surface
            val (screenW, screenH, densityDpi) = readCurrentDisplayMetrics()
            lastCaptureWidth = screenW
            lastCaptureHeight = screenH
            lastDisplayDensityDpi = densityDpi
            lastDisplayRotation = readCurrentRotation()

            val profile = VideoCodecHelper.selectBestEncoderProfile(screenW, screenH)
            currentProfile = profile

            val codec = VideoCodecHelper.createAndConfigureEncoder(profile)
            val surface = codec.createInputSurface()
            codec.start()

            synchronized(encoderLock) {
                encoder = codec
                inputSurface = surface
            }

            // 5) Call createVirtualDisplay() EXACTLY ONCE for the session
            virtualDisplay = projection.createVirtualDisplay(
                VIRTUAL_DISPLAY_NAME,
                profile.width,
                profile.height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                callbackHandler,
            )

            // 6) Start internal playback audio capture (Android 10+ when RECORD_AUDIO is granted)
            val audioActive = startAudioCapture(projection)

            ScreenCastStateHolder.update {
                it.copy(
                    phase = CastPhase.WAITING,
                    localIp = localIp,
                    deviceName = LanDiscoveryProtocol.getDeviceDisplayName(),
                    port = serverPort,
                    pin = sessionPin,
                    clientIp = null,
                    width = profile.width,
                    height = profile.height,
                    targetFps = profile.fps,
                    actualFps = 0f,
                    sendMbps = 0f,
                    droppedFrames = 0L,
                    audioEnabled = audioActive,
                    codecName = profile.codecName,
                    isHardwareCodec = profile.isHardware,
                    errorMessage = null,
                )
            }

            startPingEchoThread()
            startEncoderDrainThread()
            startTcpServerThread()
            discoveryAdvertiser?.start(serverPort)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start projection/encoder: ${e.message}", e)
            stopCastAndShutdown(errorMsg = getString(R.string.err_encoder_init))
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioCapture(projection: MediaProjection): Boolean {
        if (!NetworkUtils.supportsPlaybackAudioCapture()) {
            Log.i(TAG, "AudioPlaybackCapture requires Android 10+")
            return false
        }
        if (!NetworkUtils.hasRecordAudioPermission(this)) {
            Log.i(TAG, "RECORD_AUDIO not granted; continuing video-only")
            return false
        }

        val captureConfig = try {
            AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
        } catch (e: Exception) {
            Log.w(TAG, "Failed creating AudioPlaybackCaptureConfiguration: ${e.message}")
            return false
        }

        // Try 48 kHz first, fall back to 44.1 kHz if vendor HAL rejects 48 kHz
        val candidateRates = listOf(48_000, 44_100)
        var chosenRecord: AudioRecord? = null
        var chosenRate = 48_000

        for (rate in candidateRates) {
            val minBuf = AudioRecord.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) continue

            val chunkBytes = (rate / 50) * StreamProtocol.AUDIO_CHANNELS * 2 // 20 ms PCM
            val bufferSize = max(minBuf, chunkBytes * 4)

            val record = try {
                val format = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build()

                AudioRecord.Builder()
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferSize)
                    .setAudioPlaybackCaptureConfig(captureConfig)
                    .build()
            } catch (e: Exception) {
                Log.w(TAG, "AudioRecord build failed at $rate Hz: ${e.message}")
                null
            }

            if (record != null && record.state == AudioRecord.STATE_INITIALIZED) {
                chosenRecord = record
                chosenRate = rate
                break
            } else {
                try {
                    record?.release()
                } catch (_: Exception) {
                }
            }
        }

        val record = chosenRecord ?: return false
        return try {
            record.startRecording()
            audioRecord = record
            activeAudioSampleRate = chosenRate
            audioCaptureActive = true

            val chunkBytes = (chosenRate / 50) * StreamProtocol.AUDIO_CHANNELS * 2 // 20 ms
            audioCaptureThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                val readBuffer = ByteArray(chunkBytes)
                while (audioCaptureActive && isRunning.get()) {
                    val read = try {
                        record.read(readBuffer, 0, readBuffer.size, AudioRecord.READ_BLOCKING)
                    } catch (_: IllegalStateException) {
                        break
                    } catch (e: Exception) {
                        Log.w(TAG, "AudioRecord.read error: ${e.message}")
                        break
                    }
                    if (read > 0 && isClientConnected.get()) {
                        val copy = readBuffer.copyOf(read)
                        enqueueAudioFrame(System.nanoTime() / 1000L, copy)
                    } else if (read < 0) {
                        SystemClock.sleep(5)
                    }
                }
            }, "ScreenCast-AudioCapture").apply { start() }

            Log.i(TAG, "Internal playback audio capture started at $chosenRate Hz stereo PCM16")
            true
        } catch (e: Exception) {
            Log.w(TAG, "AudioRecord startRecording failed: ${e.message}")
            try {
                record.release()
            } catch (_: Exception) {
            }
            false
        }
    }

    private fun stopAudioCapture() {
        audioCaptureActive = false
        val rec = audioRecord
        audioRecord = null
        if (rec != null) {
            try {
                rec.stop()
            } catch (_: Exception) {
            }
            try {
                rec.release()
            } catch (_: Exception) {
            }
        }
        try {
            audioCaptureThread?.join(300)
        } catch (_: InterruptedException) {
        }
        audioCaptureThread = null
    }

    private fun sendCurrentAudioConfigIfConnected() {
        if (!audioCaptureActive || !isClientConnected.get()) return
        val out = clientOut ?: return
        val payload = StreamProtocol.AudioConfigPayload(
            sampleRate = activeAudioSampleRate,
            channelCount = StreamProtocol.AUDIO_CHANNELS,
            bitsPerSample = StreamProtocol.AUDIO_BITS_PER_SAMPLE,
        ).encode()

        synchronized(writeLock) {
            try {
                StreamProtocol.writePacket(
                    out = out,
                    type = StreamProtocol.TYPE_AUDIO_CONFIG,
                    timestampUs = System.nanoTime() / 1000L,
                    payload = payload,
                )
            } catch (e: IOException) {
                Log.w(TAG, "Failed sending audio config: ${e.message}")
            }
        }
    }

    private fun enqueueAudioFrame(timestampUs: Long, data: ByteArray) {
        synchronized(sendQueueLock) {
            while (audioQueue.size >= MAX_QUEUED_AUDIO_FRAMES) {
                audioQueue.removeFirst() // Keep audio real-time; drop oldest chunk on stall
            }
            audioQueue.addLast(QueuedPacket(StreamProtocol.TYPE_AUDIO_FRAME, timestampUs, data))
            sendQueueLock.notifyAll()
        }
    }

    private fun startPingEchoThread() {
        val socket = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                soTimeout = 1_000
                bind(InetSocketAddress(StreamProtocol.PING_PORT))
            }
        } catch (e: Exception) {
            Log.w(TAG, "UDP ping echo port ${StreamProtocol.PING_PORT} unavailable: ${e.message}")
            return
        }
        pingEchoSocket = socket

        pingEchoThread = Thread({
            val buf = ByteArray(128)
            val prefixBytes = StreamProtocol.UDP_PING_PREFIX.toByteArray(Charsets.UTF_8)
            while (isRunning.get()) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    if (packet.length >= prefixBytes.size && startsWith(packet.data, packet.offset, packet.length, prefixBytes)) {
                        val reply = DatagramPacket(packet.data, packet.offset, packet.length, packet.address, packet.port)
                        socket.send(reply)
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: SocketException) {
                    break
                } catch (_: Exception) {
                }
            }
        }, "ScreenCast-PingEcho").apply {
            priority = Thread.MAX_PRIORITY - 1
            start()
        }
    }

    private fun startsWith(data: ByteArray, offset: Int, length: Int, prefix: ByteArray): Boolean {
        if (length < prefix.size) return false
        for (i in prefix.indices) {
            if (data[offset + i] != prefix[i]) return false
        }
        return true
    }

    private fun handleDisplayResize(rawWidth: Int, rawHeight: Int) {
        val vd = virtualDisplay ?: return
        val newProfile = VideoCodecHelper.selectBestEncoderProfile(rawWidth, rawHeight)
        val oldProfile = currentProfile
        if (oldProfile != null &&
            oldProfile.width == newProfile.width &&
            oldProfile.height == newProfile.height
        ) {
            lastCaptureWidth = rawWidth
            lastCaptureHeight = rawHeight
            return
        }

        Log.i(TAG, "Resizing VirtualDisplay & encoder: ${oldProfile?.width}x${oldProfile?.height} -> ${newProfile.width}x${newProfile.height}@${newProfile.fps}")
        lastCaptureWidth = rawWidth
        lastCaptureHeight = rawHeight

        var newCodec: MediaCodec? = null
        var newSurface: Surface? = null
        try {
            newCodec = VideoCodecHelper.createAndConfigureEncoder(newProfile)
            newSurface = newCodec.createInputSurface()
            newCodec.start()

            val oldCodec: MediaCodec?
            val oldSurface: Surface?
            synchronized(encoderLock) {
                oldCodec = encoder
                oldSurface = inputSurface
                encoder = newCodec
                inputSurface = newSurface
                currentProfile = newProfile
                latestSps = StreamProtocol.EMPTY_BYTES
                latestPps = StreamProtocol.EMPTY_BYTES
            }

            // Reuse the SINGLE VirtualDisplay (Android 14+ forbids calling createVirtualDisplay twice)
            vd.resize(newProfile.width, newProfile.height, lastDisplayDensityDpi)
            vd.setSurface(newSurface)

            clearVideoQueue()
            awaitingKeyframeAfterDrop.set(true)

            safeReleaseCodec(oldCodec)
            safeReleaseSurface(oldSurface)

            ScreenCastStateHolder.update {
                it.copy(
                    width = newProfile.width,
                    height = newProfile.height,
                    targetFps = newProfile.fps,
                    codecName = newProfile.codecName,
                    isHardwareCodec = newProfile.isHardware,
                )
            }

            applyBitrate()
            requestSyncFrame()
        } catch (e: Exception) {
            Log.e(TAG, "Resize failed: ${e.message}", e)
            safeReleaseCodec(newCodec)
            safeReleaseSurface(newSurface)
        }
    }

    private fun startEncoderDrainThread() {
        encoderLoopActive = true
        encoderThread = Thread({
            val info = MediaCodec.BufferInfo()
            while (encoderLoopActive && isRunning.get()) {
                val activeCodec = synchronized(encoderLock) { encoder }
                if (activeCodec == null) {
                    SystemClock.sleep(10)
                    continue
                }
                val outputIndex = try {
                    activeCodec.dequeueOutputBuffer(info, 25_000L)
                } catch (_: IllegalStateException) {
                    SystemClock.sleep(10)
                    continue
                } catch (e: Exception) {
                    Log.w(TAG, "dequeueOutputBuffer error: ${e.message}")
                    SystemClock.sleep(15)
                    continue
                }

                when {
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        try {
                            extractAndBroadcastConfig(activeCodec.outputFormat)
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to extract SPS/PPS: ${e.message}")
                        }
                    }

                    outputIndex >= 0 -> {
                        try {
                            val outBuf = activeCodec.getOutputBuffer(outputIndex)
                            if (outBuf != null && info.size > 0) {
                                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                val isKeyFrame = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                val bytes = ByteArray(info.size)
                                outBuf.get(bytes)

                                if (isConfig) {
                                    val (sps, pps) = StreamProtocol.extractSpsPpsFromAnnexB(bytes)
                                    if (sps.isNotEmpty()) latestSps = sps
                                    if (pps.isNotEmpty()) latestPps = pps
                                    sendCurrentVideoConfigIfConnected()
                                } else if (isClientConnected.get()) {
                                    if (latestSps.isEmpty()) {
                                        val (sps, pps) = StreamProtocol.extractSpsPpsFromAnnexB(bytes)
                                        if (sps.isNotEmpty()) {
                                            latestSps = sps
                                            if (pps.isNotEmpty()) latestPps = pps
                                            sendCurrentVideoConfigIfConnected()
                                        }
                                    }
                                    enqueueVideoFrame(
                                        isKeyFrame = isKeyFrame,
                                        timestampUs = info.presentationTimeUs,
                                        data = bytes,
                                    )
                                }
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Error handling encoded buffer: ${e.message}")
                        } finally {
                            try {
                                activeCodec.releaseOutputBuffer(outputIndex, false)
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
            }
        }, "ScreenCast-EncoderDrain").apply {
            priority = Thread.MAX_PRIORITY - 1
            start()
        }
    }

    private fun extractAndBroadcastConfig(format: MediaFormat) {
        val csd0 = format.getByteBuffer("csd-0")?.let { buf ->
            val dup = buf.duplicate()
            ByteArray(dup.remaining()).also { dup.get(it) }
        }
        val csd1 = format.getByteBuffer("csd-1")?.let { buf ->
            val dup = buf.duplicate()
            ByteArray(dup.remaining()).also { dup.get(it) }
        }
        if (csd0 != null) {
            if (csd1 != null && csd1.isNotEmpty()) {
                latestSps = csd0
                latestPps = csd1
            } else {
                val (sps, pps) = StreamProtocol.extractSpsPpsFromAnnexB(csd0)
                latestSps = sps
                latestPps = pps
            }
            sendCurrentVideoConfigIfConnected()
        }
    }

    private fun sendCurrentVideoConfigIfConnected() {
        val out = clientOut ?: return
        val profile = currentProfile ?: return
        if (!isClientConnected.get() || latestSps.isEmpty()) return

        val config = StreamProtocol.VideoConfigPayload(
            width = profile.width,
            height = profile.height,
            fps = profile.fps,
            sps = latestSps,
            pps = latestPps,
        ).encode()

        synchronized(writeLock) {
            try {
                StreamProtocol.writePacket(
                    out = out,
                    type = StreamProtocol.TYPE_VIDEO_CONFIG,
                    timestampUs = System.nanoTime() / 1000L,
                    payload = config,
                )
            } catch (e: IOException) {
                Log.w(TAG, "Failed sending video config: ${e.message}")
            }
        }
    }

    private fun enqueueVideoFrame(isKeyFrame: Boolean, timestampUs: Long, data: ByteArray) {
        if (awaitingKeyframeAfterDrop.get()) {
            if (!isKeyFrame) {
                droppedFrames.incrementAndGet()
                return
            }
            awaitingKeyframeAfterDrop.set(false)
        }

        val frameType = if (isKeyFrame) StreamProtocol.TYPE_VIDEO_KEYFRAME else StreamProtocol.TYPE_VIDEO_FRAME
        var shouldRequestSync = false
        synchronized(sendQueueLock) {
            val wouldOverflow = videoQueue.size >= MAX_QUEUED_VIDEO_FRAMES ||
                (queuedVideoBytes + data.size) > MAX_QUEUED_VIDEO_BYTES
            if (wouldOverflow) {
                adjustBitrate(congested = true)
                val purged = videoQueue.size
                videoQueue.clear()
                queuedVideoBytes = 0
                droppedFrames.addAndGet(purged.toLong())
                if (isKeyFrame) {
                    videoQueue.addLast(QueuedPacket(frameType, timestampUs, data))
                    queuedVideoBytes = data.size
                    awaitingKeyframeAfterDrop.set(false)
                } else {
                    droppedFrames.incrementAndGet()
                    awaitingKeyframeAfterDrop.set(true)
                    shouldRequestSync = true
                }
                sendQueueLock.notifyAll()
            } else {
                videoQueue.addLast(QueuedPacket(frameType, timestampUs, data))
                queuedVideoBytes += data.size
                sendQueueLock.notifyAll()
            }
        }
        if (shouldRequestSync) {
            requestSyncFrame()
        }
    }

    private fun adjustBitrate(congested: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val waitMs = if (congested) 1_000L else 5_000L
        if (now - lastBitrateChangeMs < waitMs) return
        val next = (if (congested) liveBitrate * 7 / 10 else liveBitrate + 500_000)
            .coerceIn(VideoCodecHelper.MIN_BITRATE_BPS, VideoCodecHelper.TARGET_BITRATE_BPS)
        lastBitrateChangeMs = now
        if (next == liveBitrate) return
        liveBitrate = next
        applyBitrate()
    }

    private fun applyBitrate() {
        val activeCodec = synchronized(encoderLock) { encoder } ?: return
        try {
            activeCodec.setParameters(
                Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, liveBitrate) },
            )
        } catch (e: Exception) {
            Log.w(TAG, "Bitrate change failed: ${e.message}")
        }
    }

    private fun clearVideoQueue() {
        synchronized(sendQueueLock) {
            videoQueue.clear()
            queuedVideoBytes = 0
            sendQueueLock.notifyAll()
        }
    }

    private fun clearAllSendQueues() {
        synchronized(sendQueueLock) {
            videoQueue.clear()
            audioQueue.clear()
            queuedVideoBytes = 0
            sendQueueLock.notifyAll()
        }
    }

    private fun requestSyncFrame() {
        val activeCodec = synchronized(encoderLock) { encoder } ?: return
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            activeCodec.setParameters(params)
        } catch (e: Exception) {
            Log.w(TAG, "requestSyncFrame failed: ${e.message}")
        }
    }

    private fun startTcpServerThread() {
        serverThread = Thread({
            val server = try {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(serverPort))
                }
            } catch (e: BindException) {
                Log.e(TAG, "Port $serverPort already in use", e)
                stopCastAndShutdown(errorMsg = getString(R.string.err_port_in_use))
                return@Thread
            } catch (e: Exception) {
                Log.e(TAG, "ServerSocket bind error", e)
                stopCastAndShutdown(errorMsg = getString(R.string.err_unreachable_ip))
                return@Thread
            }
            serverSocket = server

            while (isRunning.get()) {
                val socket = try {
                    server.accept()
                } catch (_: SocketException) {
                    break
                } catch (e: IOException) {
                    if (!isRunning.get()) break
                    Log.w(TAG, "accept() error: ${e.message}")
                    continue
                }

                handleClientSession(socket)

                if (isRunning.get()) {
                    val ip = NetworkUtils.getLocalIpAddress(this)
                    discoveryAdvertiser?.updateBusy(false)
                    updateNotification(
                        getString(
                            R.string.notif_waiting_auto,
                            LanDiscoveryProtocol.getDeviceDisplayName(),
                        ),
                    )
                    ScreenCastStateHolder.update {
                        it.copy(
                            phase = CastPhase.WAITING,
                            localIp = ip,
                            clientIp = null,
                            actualFps = 0f,
                            sendMbps = 0f,
                        )
                    }
                }
            }
        }, "ScreenCast-TcpServer").apply { start() }
    }

    private fun handleClientSession(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.sendBufferSize = StreamProtocol.SOCKET_BUFFER_BYTES
            socket.receiveBufferSize = 64 * 1024
            socket.soTimeout = 5_000

            val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 32 * 1024))
            val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 64 * 1024))

            // Step 1: Verify 4-digit PIN
            val authPacket = try {
                StreamProtocol.readPacket(input)
            } catch (_: SocketTimeoutException) {
                null
            }
            if (authPacket == null || authPacket.type != StreamProtocol.TYPE_PIN_AUTH) {
                safeCloseSocket(socket)
                return
            }

            val receivedPin = String(authPacket.payload, Charsets.UTF_8)
            val pinValid = StreamProtocol.constantTimePinEquals(sessionPin, receivedPin)
            synchronized(writeLock) {
                StreamProtocol.writePacket(
                    out = output,
                    type = StreamProtocol.TYPE_AUTH_RESULT,
                    timestampUs = System.nanoTime() / 1000L,
                    payload = byteArrayOf(if (pinValid) StreamProtocol.AUTH_OK else StreamProtocol.AUTH_WRONG_PIN),
                )
            }
            if (!pinValid) {
                safeCloseSocket(socket)
                return
            }

            // Authenticated!
            socket.soTimeout = 0
            clientSocket = socket
            clientOut = output
            isClientConnected.set(true)
            awaitingKeyframeAfterDrop.set(true)
            clearAllSendQueues()
            statsWindowStartMs = SystemClock.elapsedRealtime()
            statsFramesSent = 0
            statsBytesSent = 0L
            liveBitrate = VideoCodecHelper.TARGET_BITRATE_BPS
            applyBitrate()

            val remoteIp = socket.inetAddress.hostAddress ?: "Alıcı"
            discoveryAdvertiser?.updateBusy(true)
            updateNotification(getString(R.string.notif_streaming, remoteIp))
            ScreenCastStateHolder.update {
                it.copy(
                    phase = CastPhase.CONNECTED,
                    clientIp = remoteIp,
                    errorMessage = null,
                )
            }

            // Step 2: Send audio config, current video config, and request immediate keyframe
            sendCurrentAudioConfigIfConnected()
            sendCurrentVideoConfigIfConnected()
            requestSyncFrame()

            // Step 3: Start prioritized writer thread + run control reader
            startFrameWriterThread(output)
            runControlReaderLoop(input, output)
        } catch (e: IOException) {
            Log.i(TAG, "Client disconnected: ${e.message}")
        } finally {
            isClientConnected.set(false)
            clearAllSendQueues()
            clientOut = null
            safeCloseSocket(socket)
            if (clientSocket === socket) {
                clientSocket = null
            }
            try {
                writerThread?.join(300)
            } catch (_: InterruptedException) {
            }
            writerThread = null
        }
    }

    private fun startFrameWriterThread(output: DataOutputStream) {
        writerThread = Thread({
            while (isRunning.get() && isClientConnected.get()) {
                val packet: QueuedPacket? = synchronized(sendQueueLock) {
                    while (audioQueue.isEmpty() && videoQueue.isEmpty() && isRunning.get() && isClientConnected.get()) {
                        try {
                            sendQueueLock.wait(200L)
                        } catch (_: InterruptedException) {
                            return@Thread
                        }
                    }
                    when {
                        // Prioritize audio so sound never stutters behind video bursts
                        !audioQueue.isEmpty() -> audioQueue.removeFirst()
                        !videoQueue.isEmpty() -> {
                            val f = videoQueue.removeFirst()
                            queuedVideoBytes = max(0, queuedVideoBytes - f.data.size)
                            f
                        }
                        else -> null
                    }
                }
                if (packet == null) continue

                try {
                    synchronized(writeLock) {
                        StreamProtocol.writePacket(
                            out = output,
                            type = packet.type,
                            timestampUs = packet.timestampUs,
                            payload = packet.data,
                        )
                    }
                    val isVideo = packet.type == StreamProtocol.TYPE_VIDEO_KEYFRAME ||
                        packet.type == StreamProtocol.TYPE_VIDEO_FRAME
                    if (isVideo) {
                        statsFramesSent++
                    }
                    statsBytesSent += (packet.data.size + StreamProtocol.HEADER_SIZE)
                    val nowMs = SystemClock.elapsedRealtime()
                    val elapsed = nowMs - statsWindowStartMs
                    if (elapsed >= 1_000L) {
                        val fps = statsFramesSent * 1000f / elapsed
                        val mbps = (statsBytesSent * 8f) / (elapsed * 1000f)
                        statsWindowStartMs = nowMs
                        statsFramesSent = 0
                        statsBytesSent = 0L
                        adjustBitrate(congested = false)
                        ScreenCastStateHolder.update {
                            it.copy(
                                actualFps = fps,
                                sendMbps = mbps,
                                droppedFrames = droppedFrames.get(),
                            )
                        }
                    }
                } catch (e: IOException) {
                    Log.i(TAG, "Frame send failed: ${e.message}")
                    isClientConnected.set(false)
                    safeCloseSocket(clientSocket)
                    break
                }
            }
        }, "ScreenCast-FrameWriter").apply {
            priority = Thread.MAX_PRIORITY - 1
            start()
        }
    }

    private fun runControlReaderLoop(input: DataInputStream, output: DataOutputStream) {
        while (isRunning.get() && isClientConnected.get()) {
            val packet = StreamProtocol.readPacket(input) ?: break
            when (packet.type) {
                StreamProtocol.TYPE_REQUEST_KEYFRAME -> {
                    awaitingKeyframeAfterDrop.set(false)
                    requestSyncFrame()
                }

                StreamProtocol.TYPE_PING -> {
                    synchronized(writeLock) {
                        StreamProtocol.writePacket(
                            out = output,
                            type = StreamProtocol.TYPE_PONG,
                            timestampUs = packet.timestampUs,
                            payload = StreamProtocol.EMPTY_BYTES,
                        )
                    }
                }

                StreamProtocol.TYPE_BYE -> break
            }
        }
    }

    private fun readCurrentRotation(): Int {
        val dm = displayManager ?: getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        return dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
    }

    private fun readCurrentDisplayMetrics(): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = displayManager ?: getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY)

        val densityDpi = resources.displayMetrics.densityDpi.coerceAtLeast(160)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            if (bounds.width() > 0 && bounds.height() > 0) {
                return Triple(bounds.width(), bounds.height(), densityDpi)
            }
        }

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        if (display != null) {
            display.getRealMetrics(metrics)
        } else {
            metrics.setTo(resources.displayMetrics)
        }
        return Triple(
            metrics.widthPixels.coerceAtLeast(720),
            metrics.heightPixels.coerceAtLeast(1280),
            metrics.densityDpi.coerceAtLeast(160),
        )
    }

    private fun stopCastAndShutdown(errorMsg: String?) {
        if (!isRunning.compareAndSet(true, false)) {
            if (errorMsg != null) {
                ScreenCastStateHolder.update {
                    it.copy(phase = CastPhase.ERROR, errorMessage = errorMsg)
                }
            }
            stopForegroundCompat()
            stopSelf()
            return
        }

        encoderLoopActive = false
        NetworkUtils.releaseWifiLock(wifiLock)
        wifiLock = null
        isClientConnected.set(false)
        discoveryAdvertiser?.stop()
        clearAllSendQueues()

        try {
            displayManager?.unregisterDisplayListener(displayListener)
        } catch (_: Exception) {
        }

        stopAudioCapture()
        safeCloseDatagramSocket(pingEchoSocket)
        pingEchoSocket = null
        pingEchoThread?.interrupt()
        pingEchoThread = null

        safeCloseSocket(clientSocket)
        clientSocket = null
        clientOut = null
        safeCloseServerSocket(serverSocket)
        serverSocket = null

        pendingResizeRunnable?.let { callbackHandler?.removeCallbacks(it) }
        pendingResizeRunnable = null
        followUpResizeRunnable?.let { callbackHandler?.removeCallbacks(it) }
        followUpResizeRunnable = null

        try {
            encoderThread?.join(500)
        } catch (_: InterruptedException) {
        }
        encoderThread = null

        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        synchronized(encoderLock) {
            safeReleaseCodec(encoder)
            encoder = null
            safeReleaseSurface(inputSurface)
            inputSurface = null
        }

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
        } catch (_: Exception) {
        }
        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null

        try {
            serverThread?.join(300)
        } catch (_: InterruptedException) {
        }
        serverThread = null

        val localIp = NetworkUtils.getLocalIpAddress(this)
        if (errorMsg != null) {
            ScreenCastStateHolder.update {
                it.copy(
                    phase = CastPhase.ERROR,
                    localIp = localIp,
                    clientIp = null,
                    actualFps = 0f,
                    sendMbps = 0f,
                    audioEnabled = false,
                    errorMessage = errorMsg,
                )
            }
        } else {
            ScreenCastStateHolder.reset(
                localIp = localIp,
                port = serverPort,
                pin = sessionPin,
            )
        }

        stopForegroundCompat()
        stopSelf()
    }

    private fun startForegroundWithType(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                NetworkUtils.hasRecordAudioPermission(this)
            ) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            try {
                startForeground(NOTIFICATION_ID, notification, type)
            } catch (e: SecurityException) {
                // Fallback to mediaProjection-only if OS restricts microphone FGS in current state
                Log.w(TAG, "Falling back to mediaProjection FGS type: ${e.message}")
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                )
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.notif_channel_desc)
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            buildStopIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_cast)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(contentText)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.notif_action_stop), stopIntent)
            .build()
    }

    private fun updateNotification(contentText: String) {
        if (!isRunning.get()) return
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification(contentText))
        } catch (_: Exception) {
        }
    }

    private fun safeReleaseCodec(codec: MediaCodec?) {
        if (codec == null) return
        try {
            codec.stop()
        } catch (_: Exception) {
        }
        try {
            codec.release()
        } catch (_: Exception) {
        }
    }

    private fun safeReleaseSurface(surface: Surface?) {
        if (surface == null) return
        try {
            surface.release()
        } catch (_: Exception) {
        }
    }

    private fun safeCloseSocket(socket: Socket?) {
        if (socket == null) return
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }

    private fun safeCloseServerSocket(server: ServerSocket?) {
        if (server == null) return
        try {
            server.close()
        } catch (_: Exception) {
        }
    }

    private fun safeCloseDatagramSocket(s: DatagramSocket?) {
        if (s == null) return
        try {
            s.close()
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        stopCastAndShutdown(errorMsg = null)
        try {
            callbackThread?.quitSafely()
        } catch (_: Exception) {
        }
        callbackThread = null
        callbackHandler = null
        super.onDestroy()
    }
}
