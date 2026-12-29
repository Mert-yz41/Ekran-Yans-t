package com.example

import com.example.network.NetworkUtils
import com.example.protocol.StreamProtocol
import com.example.video.VideoCodecHelper
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

class StreamProtocolUnitTest {

    @Test
    fun packetRoundTrip_preservesTypeTimestampAndPayload() {
        val outBytes = ByteArrayOutputStream()
        val out = DataOutputStream(outBytes)
        val payload = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x42)
        val ts = 123_456_789L

        StreamProtocol.writePacket(out, StreamProtocol.TYPE_VIDEO_KEYFRAME, ts, payload)
        StreamProtocol.writePacket(out, StreamProtocol.TYPE_PING, 999L)

        val input = DataInputStream(ByteArrayInputStream(outBytes.toByteArray()))
        val p1 = StreamProtocol.readPacket(input)!!
        assertEquals(StreamProtocol.TYPE_VIDEO_KEYFRAME, p1.type)
        assertEquals(ts, p1.timestampUs)
        assertArrayEquals(payload, p1.payload)

        val p2 = StreamProtocol.readPacket(input)!!
        assertEquals(StreamProtocol.TYPE_PING, p2.type)
        assertEquals(999L, p2.timestampUs)
        assertEquals(0, p2.payload.size)

        assertNull(StreamProtocol.readPacket(input))
    }

    @Test
    fun videoConfigRoundTrip_preservesResolutionFpsAndCsd() {
        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x28)
        val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x38, 0x80.toByte())
        val original = StreamProtocol.VideoConfigPayload(1080, 2400, 60, sps, pps)
        val decoded = StreamProtocol.VideoConfigPayload.decode(original.encode())
        assertEquals(original, decoded)
    }

    @Test
    fun extractSpsPpsFromCombinedAnnexB_splitsCorrectly() {
        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x64, 0x00, 0x29)
        val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0xEE.toByte(), 0x3C, 0xB0.toByte())
        val combined = sps + pps
        val (outSps, outPps) = StreamProtocol.extractSpsPpsFromAnnexB(combined)
        assertArrayEquals(sps, outSps)
        assertArrayEquals(pps, outPps)
    }

    @Test
    fun pinAndNetworkValidators_workCorrectly() {
        assertTrue(StreamProtocol.constantTimePinEquals("4821", "4821"))
        assertFalse(StreamProtocol.constantTimePinEquals("4821", "4820"))
        assertTrue(NetworkUtils.isValidIpv4("192.168.1.42"))
        assertFalse(NetworkUtils.isValidIpv4("999.168.1.1"))
        assertFalse(NetworkUtils.isValidIpv4("abc.def.1.1"))
        assertTrue(NetworkUtils.isValidPort("5000"))
        assertFalse(NetworkUtils.isValidPort("80"))
        assertFalse(NetworkUtils.isValidPort("70000"))
        assertTrue(NetworkUtils.isValidPin(NetworkUtils.generatePin()))
    }

    @Test
    fun scaleKeepingAspect_alignsPortraitAndLandscapeTo1080ShortEdge() {
        val (pw, ph) = VideoCodecHelper.scaleKeepingAspect(1080, 2400, 1080, 16, 16)
        assertTrue(pw in 1072..1080 && pw % 16 == 0)
        assertTrue(ph % 16 == 0 && ph > pw)

        val (lw, lh) = VideoCodecHelper.scaleKeepingAspect(2400, 1080, 1080, 16, 16)
        assertTrue(lh in 1072..1080 && lh % 16 == 0)
        assertTrue(lw % 16 == 0 && lw > lh)
    }

    @Test
    fun fixedPorts_avoidCameraStreamingPorts() {
        val cameraPorts = setOf(554, 1935, 3702, 5000, 8080, 8081, 8554, 8899, 34567)
        assertFalse(StreamProtocol.STREAM_PORT in cameraPorts)
        assertFalse(StreamProtocol.DISCOVERY_PORT in cameraPorts)
        assertFalse(StreamProtocol.PING_PORT in cameraPorts)
        assertTrue(StreamProtocol.STREAM_PORT in 1024..65535)
        assertTrue(StreamProtocol.DISCOVERY_PORT in 1024..65535)
        assertTrue(StreamProtocol.PING_PORT in 1024..65535)
        assertEquals(
            3,
            setOf(StreamProtocol.STREAM_PORT, StreamProtocol.DISCOVERY_PORT, StreamProtocol.PING_PORT).size,
        )
    }

    @Test
    fun audioConfigRoundTrip_preservesRateChannelsAndBitDepth() {
        val original = StreamProtocol.AudioConfigPayload(48_000, 2, 16)
        val decoded = StreamProtocol.AudioConfigPayload.decode(original.encode())
        assertEquals(original, decoded)
    }

    @Test
    fun rollingMedian_rejectsOutlierPingSpikes() {
        val median = com.example.video.RollingMedian(5)
        median.add(4f)
        median.add(5f)
        median.add(180f) // spike
        median.add(4f)
        median.add(6f)
        assertEquals(5f, median.median()!!, 0.01f)
    }

    @Test
    fun discoveryBeaconRoundTrip_parsesDeviceIpPortAndBusyState() {
        val encoded = com.example.network.LanDiscoveryProtocol.encodeBeacon(
            deviceName = "Xiaomi|Phone\nPro",
            ip = "192.168.1.55",
            port = StreamProtocol.STREAM_PORT,
            isBusy = true,
        )
        val decoded = com.example.network.LanDiscoveryProtocol.decodeBeacon(
            rawMessage = encoded,
            fallbackSenderIp = "192.168.1.55",
            nowMs = 1234L,
        )!!
        assertEquals("Xiaomi Phone Pro", decoded.deviceName)
        assertEquals("192.168.1.55", decoded.ip)
        assertEquals(StreamProtocol.STREAM_PORT, decoded.port)
        assertTrue(decoded.isBusy)
        assertEquals(1234L, decoded.lastSeenMs)

        // Fallback IP used when beacon omits valid IP
        val fallback = com.example.network.LanDiscoveryProtocol.decodeBeacon(
            rawMessage = "EKY1|MiBox||42781|0",
            fallbackSenderIp = "192.168.1.90",
            nowMs = 2000L,
        )!!
        assertEquals("192.168.1.90", fallback.ip)
        assertFalse(fallback.isBusy)

        // Reject unrelated UDP packets
        assertNull(com.example.network.LanDiscoveryProtocol.decodeBeacon("NOISE|1|2|3|4", "192.168.1.1", nowMs = 3000L))
    }
}
