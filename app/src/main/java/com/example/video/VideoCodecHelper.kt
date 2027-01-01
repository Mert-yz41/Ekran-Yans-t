package com.example.video

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import kotlin.math.min
import kotlin.math.roundToInt

data class EncoderProfile(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrate: Int,
    val codecName: String,
    val isHardware: Boolean,
)

object VideoCodecHelper {
    private const val TAG = "VideoCodecHelper"
    const val MIME_AVC = MediaFormat.MIMETYPE_VIDEO_AVC
    const val TARGET_SHORT_EDGE = 1080
    const val TARGET_FPS = 60
    const val TARGET_BITRATE_BPS = 8_000_000 // starting and maximum bitrate
    const val MIN_BITRATE_BPS = 2_000_000
    const val I_FRAME_INTERVAL_SEC = 5 // large keyframes cause latency spikes; requested on demand
    const val REPEAT_PREVIOUS_FRAME_AFTER_US = 100_000L // 100 ms

    private data class FallbackCandidate(val shortEdge: Int, val fps: Int)

    private val CANDIDATES = listOf(
        FallbackCandidate(720, 60),
        FallbackCandidate(720, 30),
        FallbackCandidate(540, 30),
        FallbackCandidate(480, 30),
    )

    fun isHardwareCodec(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return info.isHardwareAccelerated && !info.isSoftwareOnly
        }
        val lower = info.name.lowercase()
        return !lower.startsWith("omx.google.") &&
            !lower.startsWith("c2.android.") &&
            !lower.contains(".sw.")
    }

    /**
     * Picks the best hardware AVC encoder and closest supported resolution/FPS
     * targeting short edge 720p @ 60 FPS while preserving the screen's aspect ratio.
     */
    fun selectBestEncoderProfile(screenWidth: Int, screenHeight: Int): EncoderProfile {
        val safeW = screenWidth.coerceAtLeast(320)
        val safeH = screenHeight.coerceAtLeast(320)
        val actualShort = min(safeW, safeH)
        val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)

        val avcEncoders = codecList.codecInfos
            .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(MIME_AVC, ignoreCase = true) } }
            .sortedByDescending { if (isHardwareCodec(it)) 1 else 0 }

        for (info in avcEncoders) {
            val caps = try {
                info.getCapabilitiesForType(MIME_AVC)
            } catch (_: Exception) {
                continue
            }
            val videoCaps = caps.videoCapabilities ?: continue
            val wAlign = videoCaps.widthAlignment.coerceAtLeast(2)
            val hAlign = videoCaps.heightAlignment.coerceAtLeast(2)
            val maxBitrate = videoCaps.bitrateRange.upper

            for (candidate in CANDIDATES) {
                // Avoid unnecessary upscaling beyond native screen short edge unless native is tiny
                val targetShort = min(candidate.shortEdge, actualShort).coerceAtLeast(360)
                val (w, h) = scaleKeepingAspect(safeW, safeH, targetShort, wAlign, hAlign)

                val supported = try {
                    videoCaps.areSizeAndRateSupported(w, h, candidate.fps.toDouble())
                } catch (_: Exception) {
                    false
                }
                if (supported) {
                    val chosenBitrate = TARGET_BITRATE_BPS.coerceIn(
                        videoCaps.bitrateRange.lower,
                        maxBitrate,
                    )
                    return EncoderProfile(
                        width = w,
                        height = h,
                        fps = candidate.fps,
                        bitrate = chosenBitrate,
                        codecName = info.name,
                        isHardware = isHardwareCodec(info),
                    )
                }
            }

            // Second pass: find any supported size near target ignoring exact FPS check
            for (candidate in CANDIDATES) {
                val targetShort = min(candidate.shortEdge, actualShort).coerceAtLeast(360)
                val (w, h) = scaleKeepingAspect(safeW, safeH, targetShort, wAlign, hAlign)
                if (videoCaps.isSizeSupported(w, h)) {
                    val supportedFps = try {
                        videoCaps.getSupportedFrameRatesFor(w, h).upper.toInt().coerceIn(24, TARGET_FPS)
                    } catch (_: Exception) {
                        30
                    }
                    val chosenBitrate = TARGET_BITRATE_BPS.coerceIn(
                        videoCaps.bitrateRange.lower,
                        maxBitrate,
                    )
                    return EncoderProfile(
                        width = w,
                        height = h,
                        fps = supportedFps,
                        bitrate = chosenBitrate,
                        codecName = info.name,
                        isHardware = isHardwareCodec(info),
                    )
                }
            }
        }

        // Last-resort safe fallback (should never happen on real Android devices)
        val (w, h) = scaleKeepingAspect(safeW, safeH, min(720, actualShort), 16, 16)
        return EncoderProfile(
            width = w,
            height = h,
            fps = 30,
            bitrate = min(8_000_000, TARGET_BITRATE_BPS),
            codecName = "default",
            isHardware = false,
        )
    }

    /**
     * Scales (srcW, srcH) so that the shorter edge equals targetShortEdge,
     * rounding to the encoder's width/height alignment (minimum even).
     */
    fun scaleKeepingAspect(
        srcW: Int,
        srcH: Int,
        targetShortEdge: Int,
        widthAlignment: Int = 16,
        heightAlignment: Int = 16,
    ): Pair<Int, Int> {
        val isPortrait = srcH >= srcW
        val rawW: Int
        val rawH: Int
        if (isPortrait) {
            rawW = targetShortEdge
            rawH = (targetShortEdge.toFloat() * srcH / srcW).roundToInt()
        } else {
            rawH = targetShortEdge
            rawW = (targetShortEdge.toFloat() * srcW / srcH).roundToInt()
        }
        val alignedW = alignDown(rawW, widthAlignment).coerceAtLeast(320)
        val alignedH = alignDown(rawH, heightAlignment).coerceAtLeast(320)
        return Pair(alignedW, alignedH)
    }

    private fun alignDown(value: Int, alignment: Int): Int {
        val step = alignment.coerceAtLeast(2)
        val rounded = (value / step) * step
        return if (rounded >= step) rounded else step
    }

    /**
     * Creates and configures a hardware H.264 encoder with aggressive low-latency settings.
     * Falls back cleanly if a vendor encoder rejects an optional flag.
     */
    fun createAndConfigureEncoder(profile: EncoderProfile): MediaCodec {
        val attempts = listOf(
            buildEncoderFormat(profile, includeCbr = true, includeLowLatency = true, includeRepeat = true, includeNoBFrames = true),
            buildEncoderFormat(profile, includeCbr = true, includeLowLatency = false, includeRepeat = true, includeNoBFrames = true),
            buildEncoderFormat(profile, includeCbr = true, includeLowLatency = false, includeRepeat = true, includeNoBFrames = false),
            buildEncoderFormat(profile, includeCbr = false, includeLowLatency = false, includeRepeat = true, includeNoBFrames = false),
            buildEncoderFormat(profile, includeCbr = false, includeLowLatency = false, includeRepeat = false, includeNoBFrames = false),
        )

        var lastError: Exception? = null
        for ((index, format) in attempts.withIndex()) {
            var codec: MediaCodec? = null
            try {
                codec = if (profile.codecName != "default") {
                    MediaCodec.createByCodecName(profile.codecName)
                } else {
                    MediaCodec.createEncoderByType(MIME_AVC)
                }
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                Log.i(TAG, "Encoder configured on attempt #$index: ${profile.codecName} ${profile.width}x${profile.height}@${profile.fps} (${profile.bitrate / 1_000_000} Mbps)")
                return codec
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "Encoder config attempt #$index failed: ${e.message}")
                try {
                    codec?.release()
                } catch (_: Exception) {
                }
            }
        }

        // Fallback to system default encoder name if named hardware codec rejected everything
        val fallback = MediaCodec.createEncoderByType(MIME_AVC)
        try {
            fallback.configure(
                buildEncoderFormat(profile, includeCbr = false, includeLowLatency = false, includeRepeat = true, includeNoBFrames = false),
                null,
                null,
                MediaCodec.CONFIGURE_FLAG_ENCODE,
            )
            return fallback
        } catch (e: Exception) {
            fallback.release()
            throw lastError ?: e
        }
    }

    private fun buildEncoderFormat(
        profile: EncoderProfile,
        includeCbr: Boolean,
        includeLowLatency: Boolean,
        includeRepeat: Boolean,
        includeNoBFrames: Boolean,
    ): MediaFormat {
        return MediaFormat.createVideoFormat(MIME_AVC, profile.width, profile.height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
            )
            setInteger(MediaFormat.KEY_BIT_RATE, profile.bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, profile.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_SEC)
            setInteger(MediaFormat.KEY_PRIORITY, 0) // Real-time priority
            // 90/120 Hz screens would otherwise feed more frames than the target
            setFloat("max-fps-to-encoder", profile.fps.toFloat())

            if (includeCbr) {
                setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                )
            }
            if (includeNoBFrames && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            if (includeLowLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LATENCY, 1)
            }
            if (includeRepeat) {
                setLong(
                    MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER,
                    REPEAT_PREVIOUS_FRAME_AFTER_US,
                )
            }
        }
    }

    /**
     * Picks the best hardware AVC decoder for zero-buffer SurfaceView rendering.
     */
    fun createAndConfigureDecoder(
        width: Int,
        height: Int,
        sps: ByteArray,
        pps: ByteArray,
        surface: android.view.Surface,
    ): MediaCodec {
        val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val decoders = codecList.codecInfos
            .filter { !it.isEncoder && it.supportedTypes.any { t -> t.equals(MIME_AVC, ignoreCase = true) } }
            .sortedByDescending { if (isHardwareCodec(it)) 1 else 0 }

        val formatWithLowLatency = buildDecoderFormat(width, height, sps, pps, lowLatency = true)
        val formatStandard = buildDecoderFormat(width, height, sps, pps, lowLatency = false)

        for (info in decoders) {
            for (format in listOf(formatWithLowLatency, formatStandard)) {
                var codec: MediaCodec? = null
                try {
                    codec = MediaCodec.createByCodecName(info.name)
                    codec.configure(format, surface, null, 0)
                    Log.i(TAG, "Decoder configured: ${info.name} ${width}x${height} (hw=${isHardwareCodec(info)})")
                    return codec
                } catch (e: Exception) {
                    Log.w(TAG, "Decoder ${info.name} configure failed: ${e.message}")
                    try {
                        codec?.release()
                    } catch (_: Exception) {
                    }
                }
            }
        }

        val fallback = MediaCodec.createDecoderByType(MIME_AVC)
        try {
            fallback.configure(formatStandard, surface, null, 0)
            return fallback
        } catch (e: Exception) {
            fallback.release()
            throw e
        }
    }

    private fun buildDecoderFormat(
        width: Int,
        height: Int,
        sps: ByteArray,
        pps: ByteArray,
        lowLatency: Boolean,
    ): MediaFormat {
        return MediaFormat.createVideoFormat(MIME_AVC, width, height).apply {
            if (sps.isNotEmpty()) {
                setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(sps))
            }
            if (pps.isNotEmpty()) {
                setByteBuffer("csd-1", java.nio.ByteBuffer.wrap(pps))
            }
            setInteger(MediaFormat.KEY_PRIORITY, 0) // Real-time priority
            if (lowLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            if (lowLatency) {
                // Vendor switches; decoders ignore the keys they do not know
                setInteger("vendor.qti-ext-dec-low-latency.enable", 1) // Qualcomm
                setInteger("vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-req", 1) // Kirin
                setInteger("vendor.rtc-ext-dec-low-latency.enable", 1) // Exynos
                setInteger("vendor.low-latency.enable", 1)
                setInteger("vdec-lowlatency", 1) // MediaTek / Amlogic TVs
            }
        }
    }
}
