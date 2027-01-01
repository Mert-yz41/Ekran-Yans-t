package com.example.protocol

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * Low-latency binary framing protocol over TCP (TCP_NODELAY enabled).
 *
 * Frame layout (13-byte big-endian header + payload):
 *   [0]     type        : Byte (1 byte)
 *   [1..4]  length      : Int  (4 bytes, payload byte length)
 *   [5..12] timestampUs : Long (8 bytes, microseconds)
 *   [13..]  payload     : ByteArray[length]
 */
object StreamProtocol {
    const val HEADER_SIZE = 13
    const val MAX_PACKET_SIZE = 16 * 1024 * 1024 // 16 MB safety cap
    // Fixed non-camera ports (avoids RTSP 554/8554, RTMP 1935, ONVIF 3702, HTTP/IP-cam 5000/8080)
    const val STREAM_PORT = 42781
    const val DISCOVERY_PORT = 42782
    const val PING_PORT = 42783
    const val NSD_SERVICE_TYPE = "_ekranyansit._tcp."
    const val DISCOVERY_BEACON_PREFIX = "EKY1"
    const val DISCOVERY_PROBE_MSG = "EKY1_DISCOVER"
    const val UDP_PING_PREFIX = "EKY_PING|"
    const val SOCKET_BUFFER_BYTES = 128 * 1024 // small on purpose: big buffers add latency

    const val AUDIO_SAMPLE_RATE = 48_000
    const val AUDIO_CHANNELS = 2
    const val AUDIO_BITS_PER_SAMPLE = 16

    const val TYPE_PIN_AUTH: Byte = 0x01
    const val TYPE_AUTH_RESULT: Byte = 0x02
    const val TYPE_VIDEO_CONFIG: Byte = 0x03
    const val TYPE_VIDEO_KEYFRAME: Byte = 0x04
    const val TYPE_VIDEO_FRAME: Byte = 0x05
    const val TYPE_REQUEST_KEYFRAME: Byte = 0x06
    const val TYPE_PING: Byte = 0x07
    const val TYPE_PONG: Byte = 0x08
    const val TYPE_BYE: Byte = 0x09
    const val TYPE_AUDIO_CONFIG: Byte = 0x0A
    const val TYPE_AUDIO_FRAME: Byte = 0x0B

    const val AUTH_OK: Byte = 0x01
    const val AUTH_WRONG_PIN: Byte = 0x00

    data class Packet(
        val type: Byte,
        val timestampUs: Long,
        val payload: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Packet) return false
            return type == other.type &&
                timestampUs == other.timestampUs &&
                payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            var result = type.hashCode()
            result = 31 * result + timestampUs.hashCode()
            result = 31 * result + payload.contentHashCode()
            return result
        }
    }

    data class VideoConfigPayload(
        val width: Int,
        val height: Int,
        val fps: Int,
        val sps: ByteArray,
        val pps: ByteArray,
    ) {
        fun encode(): ByteArray {
            val totalSize = 12 + 4 + sps.size + 4 + pps.size
            val buf = ByteBuffer.allocate(totalSize)
            buf.putInt(width)
            buf.putInt(height)
            buf.putInt(fps)
            buf.putInt(sps.size)
            buf.put(sps)
            buf.putInt(pps.size)
            buf.put(pps)
            return buf.array()
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is VideoConfigPayload) return false
            return width == other.width &&
                height == other.height &&
                fps == other.fps &&
                sps.contentEquals(other.sps) &&
                pps.contentEquals(other.pps)
        }

        override fun hashCode(): Int {
            var result = width
            result = 31 * result + height
            result = 31 * result + fps
            result = 31 * result + sps.contentHashCode()
            result = 31 * result + pps.contentHashCode()
            return result
        }

        companion object {
            fun decode(bytes: ByteArray): VideoConfigPayload {
                if (bytes.size < 20) {
                    throw IOException("Geçersiz video yapılandırma paketi")
                }
                val buf = ByteBuffer.wrap(bytes)
                val width = buf.int
                val height = buf.int
                val fps = buf.int
                val spsLen = buf.int
                if (width <= 0 || height <= 0 || spsLen < 0 || spsLen > buf.remaining()) {
                    throw IOException("Bozuk SPS verisi")
                }
                val sps = ByteArray(spsLen)
                buf.get(sps)
                if (buf.remaining() < 4) {
                    throw IOException("Eksik PPS uzunluğu")
                }
                val ppsLen = buf.int
                if (ppsLen < 0 || ppsLen > buf.remaining()) {
                    throw IOException("Bozuk PPS verisi")
                }
                val pps = ByteArray(ppsLen)
                buf.get(pps)
                return VideoConfigPayload(width, height, fps, sps, pps)
            }
        }
    }

    data class AudioConfigPayload(
        val sampleRate: Int,
        val channelCount: Int,
        val bitsPerSample: Int,
    ) {
        fun encode(): ByteArray {
            val buf = ByteBuffer.allocate(12)
            buf.putInt(sampleRate)
            buf.putInt(channelCount)
            buf.putInt(bitsPerSample)
            return buf.array()
        }

        companion object {
            fun decode(bytes: ByteArray): AudioConfigPayload {
                if (bytes.size < 12) {
                    throw IOException("Geçersiz ses yapılandırma paketi")
                }
                val buf = ByteBuffer.wrap(bytes)
                val sampleRate = buf.int
                val channelCount = buf.int
                val bitsPerSample = buf.int
                if (sampleRate !in 8_000..192_000 || channelCount !in 1..2 || bitsPerSample != 16) {
                    throw IOException("Desteklenmeyen ses formatı")
                }
                return AudioConfigPayload(sampleRate, channelCount, bitsPerSample)
            }
        }
    }

    @Throws(IOException::class)
    fun writePacket(
        out: DataOutputStream,
        type: Byte,
        timestampUs: Long,
        payload: ByteArray = EMPTY_BYTES,
        length: Int = payload.size,
    ) {
        out.writeByte(type.toInt())
        out.writeInt(length)
        out.writeLong(timestampUs)
        if (length > 0) {
            out.write(payload, 0, length)
        }
        out.flush()
    }

    @Throws(IOException::class)
    fun readPacket(input: DataInputStream): Packet? {
        val type = try {
            input.readByte()
        } catch (_: EOFException) {
            return null
        }
        val length = input.readInt()
        if (length < 0 || length > MAX_PACKET_SIZE) {
            throw IOException("Geçersiz paket boyutu: $length")
        }
        val timestampUs = input.readLong()
        val payload = if (length == 0) {
            EMPTY_BYTES
        } else {
            ByteArray(length).also { input.readFully(it) }
        }
        return Packet(type, timestampUs, payload)
    }

    fun constantTimePinEquals(expected: String, received: String): Boolean {
        val a = expected.trim().toByteArray(Charsets.UTF_8)
        val b = received.trim().toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(a, b)
    }

    /**
     * Splits combined Annex-B codec-specific data (e.g., csd-0 containing both SPS and PPS)
     * into individual (sps, pps) byte arrays each prefixed with 0x00 0x00 0x00 0x01.
     */
    fun extractSpsPpsFromAnnexB(data: ByteArray): Pair<ByteArray, ByteArray> {
        val nalStarts = mutableListOf<Int>()
        var i = 0
        while (i + 3 < data.size) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                if (data[i + 2] == 1.toByte()) {
                    nalStarts.add(i)
                    i += 3
                    continue
                } else if (i + 4 < data.size && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) {
                    nalStarts.add(i)
                    i += 4
                    continue
                }
            }
            i++
        }

        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for (idx in nalStarts.indices) {
            val start = nalStarts[idx]
            val end = if (idx + 1 < nalStarts.size) nalStarts[idx + 1] else data.size
            val prefixLen = if (start + 2 < data.size && data[start + 2] == 1.toByte()) 3 else 4
            if (start + prefixLen >= end) continue
            val nalType = data[start + prefixLen].toInt() and 0x1F
            val chunk = data.copyOfRange(start, end)
            when (nalType) {
                7 -> sps = chunk
                8 -> pps = chunk
            }
        }
        return Pair(sps ?: data, pps ?: EMPTY_BYTES)
    }

    val EMPTY_BYTES = ByteArray(0)
}
