package com.example.network

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.core.content.ContextCompat
import com.example.protocol.StreamProtocol
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom

object NetworkUtils {
    const val PERMISSION_ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

    private val secureRandom = SecureRandom()

    fun generatePin(): String {
        val number = secureRandom.nextInt(10000)
        return number.toString().padStart(4, '0')
    }

    fun isValidPort(text: String): Boolean {
        val port = text.toIntOrNull() ?: return false
        return port in 1024..65535
    }

    fun parsePort(text: String): Int? {
        val port = text.toIntOrNull() ?: return null
        return if (port in 1024..65535) port else null
    }

    fun isValidIpv4(ip: String): Boolean {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            if (part.isEmpty() || part.length > 3) return@all false
            if (!part.all { it.isDigit() }) return@all false
            val num = part.toIntOrNull() ?: return@all false
            num in 0..255
        }
    }

    fun isValidPin(pin: String): Boolean {
        return pin.length == 4 && pin.all { it.isDigit() }
    }

    /**
     * On Android 17 (API 37) and above, ACCESS_LOCAL_NETWORK is a mandatory runtime permission
     * for local LAN TCP sockets. On older OS versions it is implicitly allowed via INTERNET.
     */
    fun needsLocalNetworkPermission(): Boolean = Build.VERSION.SDK_INT >= 37

    fun hasLocalNetworkPermission(context: Context): Boolean {
        if (!needsLocalNetworkPermission()) return true
        return ContextCompat.checkSelfPermission(
            context,
            PERMISSION_ACCESS_LOCAL_NETWORK,
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun supportsPlaybackAudioCapture(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    fun hasRecordAudioPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Detects the device's local IPv4 address on Wi-Fi, Ethernet, or hotspot interface.
     */
    fun getLocalIpAddress(context: Context): String? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null) {
            // 1. Prefer active Wi-Fi or Ethernet network
            val activeNet = cm.activeNetwork
            if (activeNet != null) {
                val caps = cm.getNetworkCapabilities(activeNet)
                if (caps != null &&
                    (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
                ) {
                    val ip = findSiteLocalIpv4(cm.getLinkProperties(activeNet)?.linkAddresses?.map { it.address })
                    if (ip != null) return ip
                }
            }

            // 2. Check all connected networks for Wi-Fi / Ethernet
            @Suppress("DEPRECATION")
            for (network in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                ) {
                    val ip = findSiteLocalIpv4(cm.getLinkProperties(network)?.linkAddresses?.map { it.address })
                    if (ip != null) return ip
                }
            }
        }

        // 3. Fallback to network interfaces (covers Wi-Fi Direct / hotspot / AP mode)
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            val preferred = interfaces.sortedBy { iface ->
                val name = iface.name.lowercase()
                when {
                    name.startsWith("wlan") -> 0
                    name.startsWith("ap") || name.startsWith("softap") -> 1
                    name.startsWith("eth") -> 2
                    name.startsWith("rndis") -> 3
                    else -> 4
                }
            }
            for (iface in preferred) {
                if (!iface.isUp || iface.isLoopback) continue
                val ip = findSiteLocalIpv4(iface.inetAddresses.toList())
                if (ip != null) return ip
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun findSiteLocalIpv4(addresses: List<java.net.InetAddress>?): String? {
        if (addresses.isNullOrEmpty()) return null
        return addresses
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
            ?.hostAddress
            ?: addresses
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                ?.hostAddress
    }

    fun getLastReceiverPort(context: Context): String = StreamProtocol.STREAM_PORT.toString()

    fun getSavedSenderPort(context: Context): String = StreamProtocol.STREAM_PORT.toString()

    /** Keeps Wi-Fi out of power save, which otherwise delays packets. */
    fun acquireLowLatencyWifiLock(context: android.content.Context): android.net.wifi.WifiManager.WifiLock? =
        try {
            val wifi = context.applicationContext
                .getSystemService(android.content.Context.WIFI_SERVICE) as android.net.wifi.WifiManager
            val mode = if (android.os.Build.VERSION.SDK_INT >= 34) {
                android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifi.createWifiLock(mode, "EkranYansit").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
            null
        }

    fun releaseWifiLock(lock: android.net.wifi.WifiManager.WifiLock?) {
        try {
            if (lock?.isHeld == true) lock.release()
        } catch (_: Exception) {
        }
    }
}
