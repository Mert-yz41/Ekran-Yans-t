package com.example.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.example.protocol.StreamProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class DiscoveredSender(
    val deviceName: String,
    val ip: String,
    val port: Int,
    val isBusy: Boolean,
    val lastSeenMs: Long,
    val viaNsd: Boolean = false,
)

object LanDiscoveryProtocol {
    const val BEACON_INTERVAL_MS = 1_000L
    const val PROBE_INTERVAL_MS = 1_500L
    const val STALE_TIMEOUT_MS = 6_000L

    fun getDeviceDisplayName(): String {
        val manufacturer = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        val pretty = when {
            model.isEmpty() && manufacturer.isEmpty() -> "Android Cihaz"
            model.isEmpty() -> manufacturer
            manufacturer.isEmpty() -> model
            model.startsWith(manufacturer, ignoreCase = true) -> model
            else -> "${manufacturer.replaceFirstChar { it.titlecase(Locale.getDefault()) }} $model"
        }
        return sanitizeName(pretty).ifBlank { "Android Cihaz" }
    }

    fun sanitizeName(raw: String): String {
        return raw
            .replace('|', ' ')
            .replace('\n', ' ')
            .replace('\r', ' ')
            .trim()
            .take(40)
    }

    fun encodeBeacon(
        deviceName: String,
        ip: String,
        port: Int,
        isBusy: Boolean,
    ): String {
        val safeName = sanitizeName(deviceName).ifBlank { "Android Cihaz" }
        val busyFlag = if (isBusy) "1" else "0"
        return "${StreamProtocol.DISCOVERY_BEACON_PREFIX}|$safeName|${ip.trim()}|$port|$busyFlag"
    }

    fun decodeBeacon(
        rawMessage: String,
        fallbackSenderIp: String,
        nowMs: Long = SystemClock.elapsedRealtime(),
    ): DiscoveredSender? {
        val parts = rawMessage.trim().split('|')
        if (parts.size < 5) return null
        if (parts[0] != StreamProtocol.DISCOVERY_BEACON_PREFIX) return null

        val name = sanitizeName(parts[1]).ifBlank { "Android Cihaz" }
        val declaredIp = parts[2].trim()
        val ip = when {
            NetworkUtils.isValidIpv4(declaredIp) -> declaredIp
            NetworkUtils.isValidIpv4(fallbackSenderIp) -> fallbackSenderIp.trim()
            else -> return null
        }
        val port = parts[3].toIntOrNull() ?: return null
        if (port !in 1024..65535) return null
        val isBusy = parts[4] == "1"

        return DiscoveredSender(
            deviceName = name,
            ip = ip,
            port = port,
            isBusy = isBusy,
            lastSeenMs = nowMs,
            viaNsd = false,
        )
    }

    fun getBroadcastTargets(): List<InetAddress> {
        val targets = LinkedHashMap<String, InetAddress>()
        try {
            val limited = InetAddress.getByName("255.255.255.255")
            targets[limited.hostAddress ?: "255.255.255.255"] = limited
        } catch (_: Exception) {
        }
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (ifaceAddr in iface.interfaceAddresses) {
                    val broadcast = ifaceAddr.broadcast ?: continue
                    if (broadcast is Inet4Address) {
                        val key = broadcast.hostAddress ?: continue
                        targets[key] = broadcast
                    }
                }
            }
        } catch (_: Exception) {
        }
        return targets.values.toList()
    }
}

/**
 * Advertises an active ScreenCastService over BOTH:
 * 1) UDP broadcast beacons + unicast probe responses (port 42782)
 * 2) Android NSD / mDNS (_ekranyansit._tcp. -> port 42781)
 */
class SenderDiscoveryAdvertiser(context: Context) {

    companion object {
        private const val TAG = "SenderDiscovery"
    }

    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private val running = AtomicBoolean(false)
    @Volatile
    private var busy = false
    @Volatile
    private var advertisedPort = StreamProtocol.STREAM_PORT
    @Volatile
    private var deviceName = LanDiscoveryProtocol.getDeviceDisplayName()

    private var udpSocket: DatagramSocket? = null
    private var beaconThread: Thread? = null
    private var responderThread: Thread? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var registrationListener: NsdManager.RegistrationListener? = null

    fun start(port: Int = StreamProtocol.STREAM_PORT) {
        if (!running.compareAndSet(false, true)) return
        advertisedPort = port
        deviceName = LanDiscoveryProtocol.getDeviceDisplayName()
        busy = false

        acquireMulticastLock()
        registerNsdService()
        startUdpAdvertiser()
    }

    fun updateBusy(isBusy: Boolean) {
        busy = isBusy
        if (running.get()) {
            sendBeaconWave()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        unregisterNsdService()
        safeCloseSocket(udpSocket)
        udpSocket = null
        beaconThread?.interrupt()
        responderThread?.interrupt()
        beaconThread = null
        responderThread = null
        releaseMulticastLock()
    }

    private fun registerNsdService() {
        val manager = nsdManager ?: return
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.i(TAG, "NSD registered: ${info.serviceName} port=${info.port}")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD registration failed: code=$errorCode")
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                Log.i(TAG, "NSD unregistered: ${info.serviceName}")
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD unregister failed: code=$errorCode")
            }
        }
        registrationListener = listener

        try {
            val shortSuffix = deviceName.replace(Regex("[^A-Za-z0-9]"), "").take(14).ifBlank { "Cihaz" }
            val serviceInfo = NsdServiceInfo().apply {
                serviceName = "EkranYansit-$shortSuffix"
                serviceType = StreamProtocol.NSD_SERVICE_TYPE
                port = advertisedPort
                setAttribute("name", deviceName)
                setAttribute("busy", if (busy) "1" else "0")
            }
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Log.w(TAG, "Could not register NSD service: ${e.message}")
            registrationListener = null
        }
    }

    private fun unregisterNsdService() {
        val manager = nsdManager ?: return
        val listener = registrationListener ?: return
        registrationListener = null
        try {
            manager.unregisterService(listener)
        } catch (_: Exception) {
        }
    }

    private fun startUdpAdvertiser() {
        val socket = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = 1_000
                bind(InetSocketAddress(StreamProtocol.DISCOVERY_PORT))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to bind UDP discovery port ${StreamProtocol.DISCOVERY_PORT}: ${e.message}")
            try {
                DatagramSocket().apply {
                    broadcast = true
                    soTimeout = 1_000
                }
            } catch (_: Exception) {
                return
            }
        }
        udpSocket = socket

        beaconThread = Thread({
            while (running.get()) {
                sendBeaconWave()
                try {
                    Thread.sleep(LanDiscoveryProtocol.BEACON_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "SenderDiscovery-Beacon").apply { start() }

        responderThread = Thread({
            val buf = ByteArray(512)
            while (running.get()) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8).trim()
                    if (text == StreamProtocol.DISCOVERY_PROBE_MSG) {
                        val localIp = NetworkUtils.getLocalIpAddress(appContext) ?: continue
                        val beacon = LanDiscoveryProtocol.encodeBeacon(
                            deviceName = deviceName,
                            ip = localIp,
                            port = advertisedPort,
                            isBusy = busy,
                        ).toByteArray(Charsets.UTF_8)
                        val reply = DatagramPacket(beacon, beacon.size, packet.address, packet.port)
                        socket.send(reply)
                    }
                } catch (_: SocketTimeoutException) {
                    // Normal periodic check for running flag
                } catch (_: SocketException) {
                    break
                } catch (e: Exception) {
                    Log.w(TAG, "Discovery responder error: ${e.message}")
                }
            }
        }, "SenderDiscovery-Responder").apply { start() }
    }

    private fun sendBeaconWave() {
        val socket = udpSocket ?: return
        val localIp = NetworkUtils.getLocalIpAddress(appContext) ?: return
        val payload = LanDiscoveryProtocol.encodeBeacon(
            deviceName = deviceName,
            ip = localIp,
            port = advertisedPort,
            isBusy = busy,
        ).toByteArray(Charsets.UTF_8)

        for (target in LanDiscoveryProtocol.getBroadcastTargets()) {
            try {
                val packet = DatagramPacket(payload, payload.size, target, StreamProtocol.DISCOVERY_PORT)
                socket.send(packet)
            } catch (_: Exception) {
            }
        }
    }

    private fun acquireMulticastLock() {
        try {
            val lock = wifiManager?.createMulticastLock("EkranYansit-SenderLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
        } catch (e: Exception) {
            Log.w(TAG, "MulticastLock unavailable: ${e.message}")
        }
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Exception) {
        }
        multicastLock = null
    }

    private fun safeCloseSocket(s: DatagramSocket?) {
        try {
            s?.close()
        } catch (_: Exception) {
        }
    }
}

/**
 * Discovers active senders on the same LAN using BOTH:
 * 1) UDP broadcast probes + beacon listener (port 42782)
 * 2) Android NSD / mDNS (_ekranyansit._tcp.)
 */
class ReceiverDiscoveryClient(context: Context) {

    companion object {
        private const val TAG = "ReceiverDiscovery"
    }

    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private val _senders = MutableStateFlow<List<DiscoveredSender>>(emptyList())
    val senders: StateFlow<List<DiscoveredSender>> = _senders.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val running = AtomicBoolean(false)
    private val senderMap = ConcurrentHashMap<String, DiscoveredSender>()
    private val nsdServiceNamesToIp = ConcurrentHashMap<String, String>()
    private val nsdCallbackExecutor = Executors.newSingleThreadExecutor()
    private val activeInfoCallbacks = ConcurrentHashMap<String, NsdManager.ServiceInfoCallback>()
    private val resolveLock = Object()

    private var udpSocket: DatagramSocket? = null
    private var listenerThread: Thread? = null
    private var probeThread: Thread? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        _isScanning.value = true
        acquireMulticastLock()
        startUdpDiscovery()
        startNsdDiscovery()
    }

    fun restartScan() {
        senderMap.clear()
        nsdServiceNamesToIp.clear()
        publishSenders()
        if (!running.get()) {
            start()
            return
        }
        stopNsdDiscovery()
        startNsdDiscovery()
        Thread({ sendProbeWave() }, "ReceiverDiscovery-ManualProbe").start()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        _isScanning.value = false
        stopNsdDiscovery()
        safeCloseSocket(udpSocket)
        udpSocket = null
        listenerThread?.interrupt()
        probeThread?.interrupt()
        listenerThread = null
        probeThread = null
        releaseMulticastLock()
    }

    fun release() {
        stop()
        try {
            nsdCallbackExecutor.shutdownNow()
        } catch (_: Exception) {
        }
    }

    private fun startUdpDiscovery() {
        val socket = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = 1_000
                bind(InetSocketAddress(StreamProtocol.DISCOVERY_PORT))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Port ${StreamProtocol.DISCOVERY_PORT} busy for receiver, falling back to ephemeral port")
            try {
                DatagramSocket().apply {
                    broadcast = true
                    soTimeout = 1_000
                }
            } catch (ex: Exception) {
                Log.w(TAG, "Failed to open UDP discovery socket: ${ex.message}")
                return
            }
        }
        udpSocket = socket

        listenerThread = Thread({
            val buf = ByteArray(512)
            while (running.get()) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                    val senderIp = packet.address?.hostAddress.orEmpty()
                    val parsed = LanDiscoveryProtocol.decodeBeacon(text, senderIp) ?: continue
                    recordSender(parsed)
                } catch (_: SocketTimeoutException) {
                    pruneStaleSenders()
                } catch (_: SocketException) {
                    break
                } catch (e: Exception) {
                    Log.w(TAG, "UDP receive error: ${e.message}")
                }
            }
        }, "ReceiverDiscovery-UdpRx").apply { start() }

        probeThread = Thread({
            while (running.get()) {
                sendProbeWave()
                pruneStaleSenders()
                try {
                    Thread.sleep(LanDiscoveryProtocol.PROBE_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "ReceiverDiscovery-Probe").apply { start() }
    }

    private fun sendProbeWave() {
        val socket = udpSocket ?: return
        val probeBytes = StreamProtocol.DISCOVERY_PROBE_MSG.toByteArray(Charsets.UTF_8)
        for (target in LanDiscoveryProtocol.getBroadcastTargets()) {
            try {
                val packet = DatagramPacket(probeBytes, probeBytes.size, target, StreamProtocol.DISCOVERY_PORT)
                socket.send(packet)
            } catch (_: Exception) {
            }
        }
    }

    private fun startNsdDiscovery() {
        val manager = nsdManager ?: return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                Log.i(TAG, "NSD discovery started for $serviceType")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!running.get()) return
                if (!serviceInfo.serviceType.contains("_ekranyansit")) return
                resolveNsdService(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val ip = nsdServiceNamesToIp.remove(serviceInfo.serviceName)
                if (ip != null) {
                    senderMap[ip]?.let { existing ->
                        if (existing.viaNsd) {
                            senderMap.remove(ip)
                            publishSenders()
                        }
                    }
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Log.i(TAG, "NSD discovery stopped")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD start discovery failed: $errorCode")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD stop discovery failed: $errorCode")
            }
        }
        discoveryListener = listener
        try {
            manager.discoverServices(StreamProtocol.NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Log.w(TAG, "Could not start NSD discovery: ${e.message}")
            discoveryListener = null
        }
    }

    private fun resolveNsdService(serviceInfo: NsdServiceInfo) {
        val manager = nsdManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val existing = activeInfoCallbacks.remove(serviceInfo.serviceName)
            if (existing != null) {
                try {
                    manager.unregisterServiceInfoCallback(existing)
                } catch (_: Exception) {
                }
            }
            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}

                override fun onServiceUpdated(updated: NsdServiceInfo) {
                    val ipv4 = updated.hostAddresses
                        .filterIsInstance<Inet4Address>()
                        .firstOrNull { !it.isLoopbackAddress }
                        ?.hostAddress ?: return
                    recordNsdResult(updated, ipv4)
                }

                override fun onServiceLost() {
                    val ip = nsdServiceNamesToIp.remove(serviceInfo.serviceName)
                    if (ip != null) {
                        senderMap.remove(ip)
                        publishSenders()
                    }
                }

                override fun onServiceInfoCallbackUnregistered() {}
            }
            activeInfoCallbacks[serviceInfo.serviceName] = callback
            try {
                manager.registerServiceInfoCallback(serviceInfo, nsdCallbackExecutor, callback)
            } catch (e: Exception) {
                activeInfoCallbacks.remove(serviceInfo.serviceName)
                Log.w(TAG, "registerServiceInfoCallback failed: ${e.message}")
            }
        } else {
            @Suppress("DEPRECATION")
            Thread({
                synchronized(resolveLock) {
                    if (!running.get()) return@synchronized
                    try {
                        manager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                                Log.w(TAG, "NSD resolve failed: $errorCode")
                            }

                            override fun onServiceResolved(info: NsdServiceInfo) {
                                val host = info.host?.hostAddress ?: return
                                if (!NetworkUtils.isValidIpv4(host)) return
                                recordNsdResult(info, host)
                            }
                        })
                    } catch (e: Exception) {
                        Log.w(TAG, "NSD resolve threw: ${e.message}")
                    }
                }
            }, "ReceiverDiscovery-NsdResolve").start()
        }
    }

    private fun recordNsdResult(info: NsdServiceInfo, ip: String) {
        val nameAttr = info.attributes["name"]?.let { String(it, Charsets.UTF_8) }
        val busyAttr = info.attributes["busy"]?.let { String(it, Charsets.UTF_8) } == "1"
        val displayName = LanDiscoveryProtocol.sanitizeName(
            nameAttr ?: info.serviceName.removePrefix("EkranYansit-"),
        ).ifBlank { "Android Cihaz" }
        val port = if (info.port in 1024..65535) info.port else StreamProtocol.STREAM_PORT

        nsdServiceNamesToIp[info.serviceName] = ip
        recordSender(
            DiscoveredSender(
                deviceName = displayName,
                ip = ip,
                port = port,
                isBusy = busyAttr,
                lastSeenMs = SystemClock.elapsedRealtime(),
                viaNsd = true,
            ),
        )
    }

    private fun recordSender(sender: DiscoveredSender) {
        val myIp = NetworkUtils.getLocalIpAddress(appContext)
        if (myIp != null && sender.ip == myIp) return

        val previous = senderMap[sender.ip]
        val merged = if (previous != null) {
            sender.copy(
                deviceName = if (sender.deviceName != "Android Cihaz") sender.deviceName else previous.deviceName,
                viaNsd = sender.viaNsd || previous.viaNsd,
                // Prefer fresh UDP busy flag over cached NSD attribute
                isBusy = if (!sender.viaNsd) sender.isBusy else previous.isBusy,
            )
        } else {
            sender
        }
        senderMap[sender.ip] = merged
        publishSenders()
    }

    private fun pruneStaleSenders() {
        val now = SystemClock.elapsedRealtime()
        var removedAny = false
        for ((ip, entry) in senderMap.entries) {
            if (!entry.viaNsd && now - entry.lastSeenMs > LanDiscoveryProtocol.STALE_TIMEOUT_MS) {
                senderMap.remove(ip)
                removedAny = true
            }
        }
        if (removedAny) {
            publishSenders()
        }
    }

    private fun publishSenders() {
        _senders.value = senderMap.values.sortedWith(
            compareBy<DiscoveredSender> { it.isBusy }
                .thenBy { it.deviceName.lowercase(Locale.getDefault()) }
                .thenBy { it.ip },
        )
    }

    private fun stopNsdDiscovery() {
        val manager = nsdManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            for ((_, cb) in activeInfoCallbacks) {
                try {
                    manager.unregisterServiceInfoCallback(cb)
                } catch (_: Exception) {
                }
            }
            activeInfoCallbacks.clear()
        }
        val listener = discoveryListener ?: return
        discoveryListener = null
        try {
            manager.stopServiceDiscovery(listener)
        } catch (_: Exception) {
        }
    }

    private fun acquireMulticastLock() {
        try {
            val lock = wifiManager?.createMulticastLock("EkranYansit-ReceiverLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
        } catch (e: Exception) {
            Log.w(TAG, "MulticastLock unavailable: ${e.message}")
        }
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Exception) {
        }
        multicastLock = null
    }

    private fun safeCloseSocket(s: DatagramSocket?) {
        try {
            s?.close()
        } catch (_: Exception) {
        }
    }
}
