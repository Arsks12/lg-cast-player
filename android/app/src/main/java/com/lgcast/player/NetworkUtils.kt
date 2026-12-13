package com.lgcast.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.wifi.WifiManager
import java.io.File
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

data class LanInterface(
    val iface: NetworkInterface,
    val ip: String,
    val address: Inet4Address,
    val prefixLength: Int,
)

object NetworkUtils {
    private val ignoredPrefixes = listOf("rmnet", "ccmni", "pdp", "tun", "ppp", "dummy", "clat", "v4-rmnet", "lo")
    private val preferredPrefixes = listOf("ap", "swlan", "softap", "wlan", "wifi", "p2p", "eth", "rndis")

    fun getLanInterfaces(): List<LanInterface> {
        val result = mutableListOf<LanInterface>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.lowercase()
                if (ignoredPrefixes.any { name.startsWith(it) }) continue

                for (ia in nif.interfaceAddresses) {
                    val addr = ia.address
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        val prefix = ia.networkPrefixLength.toInt().coerceIn(8, 30)
                        result.add(LanInterface(nif, ip, addr, prefix))
                    }
                }
            }
        } catch (_: Exception) {
        }

        // Sort preferred Wi-Fi / Hotspot interfaces first
        return result.sortedBy { li ->
            val name = li.iface.name.lowercase()
            val idx = preferredPrefixes.indexOfFirst { name.startsWith(it) }
            val rfc1918 = if (li.ip.startsWith("192.168.")) 0 else if (li.ip.startsWith("10.") || li.ip.startsWith("172.")) 1 else 2
            (if (idx >= 0) idx else 50) * 10 + rfc1918
        }
    }

    fun getBestLanIp(context: Context, targetIp: String? = null): String {
        val ifaces = getLanInterfaces()
        if (!targetIp.isNullOrBlank()) {
            // 1. Exact subnet match
            val targetInt = ipToInt(targetIp)
            if (targetInt != null) {
                for (li in ifaces) {
                    val liInt = ipToInt(li.ip) ?: continue
                    val mask = if (li.prefixLength == 0) 0 else (-1 shl (32 - li.prefixLength))
                    if ((liInt and mask) == (targetInt and mask)) return li.ip
                }
            }
            // 2. OS route lookup fallback
            runCatching {
                DatagramSocket().use { s ->
                    s.connect(InetAddress.getByName(targetIp), 1900)
                    val addr = s.localAddress
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return addr.hostAddress ?: ifaces.firstOrNull()?.ip ?: "127.0.0.1"
                    }
                }
            }
        }

        if (ifaces.isNotEmpty()) return ifaces.first().ip

        // Legacy WifiManager / ConnectivityManager fallback
        runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val ipInt = wm?.connectionInfo?.ipAddress ?: 0
            if (ipInt != 0) {
                return "${ipInt and 0xff}.${ipInt shr 8 and 0xff}.${ipInt shr 16 and 0xff}.${ipInt shr 24 and 0xff}"
            }
        }
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val lp: LinkProperties? = cm?.getLinkProperties(cm.activeNetwork)
            lp?.linkAddresses?.forEach { la ->
                val a = la.address
                if (a is Inet4Address && !a.isLoopbackAddress) return a.hostAddress ?: "127.0.0.1"
            }
        }
        return "127.0.0.1"
    }

    fun readArpIps(): List<String> {
        val ips = mutableListOf<String>()
        runCatching {
            val file = File("/proc/net/arp")
            if (file.canRead()) {
                file.readLines().drop(1).forEach { line ->
                    val parts = line.trim().split(Regex("\\s+"))
                    if (parts.size >= 4 && parts[3] != "00:00:00:00:00:00") {
                        val ip = parts[0]
                        if (ip.count { it == '.' } == 3) ips.add(ip)
                    }
                }
            }
        }
        return ips
    }

    fun subnetHosts24(localIp: String): List<String> {
        val parts = localIp.split(".")
        if (parts.size != 4) return emptyList()
        val prefix = "${parts[0]}.${parts[1]}.${parts[2]}"
        val selfHost = parts[3].toIntOrNull() ?: -1
        return (1..254).filter { it != selfHost }.map { "$prefix.$it" }
    }

    private fun ipToInt(ip: String): Int? {
        val p = ip.split(".")
        if (p.size != 4) return null
        return try {
            (p[0].toInt() shl 24) or (p[1].toInt() shl 16) or (p[2].toInt() shl 8) or p[3].toInt()
        } catch (_: Exception) {
            null
        }
    }
}
