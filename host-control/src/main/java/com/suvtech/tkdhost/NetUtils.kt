package com.suvtech.tkdhost

import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

data class LanAdapter(
    val ip: String,
    val name: String,
    val broadcast: String,
    val score: Int
)

object NetUtils {
    @Volatile
    private var preferredIp: String? = null

    fun setPreferredIp(ip: String?) {
        val clean = ip?.trim()
        preferredIp = if (clean != null && Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(clean)) clean else null
    }

    private fun scoreIp(ip: String, ifaceName: String): Int {
        if (ip.startsWith("127.") || ip.startsWith("169.254.") || ip == "0.0.0.0") return -1000
        val n = ifaceName.lowercase()
        var s = 0
        if (n.contains("rmnet") || n.contains("ccmni") || n.contains("pdp") || n.contains("tun") || n.contains("ppp") || n.contains("dummy")) {
            return -900
        }
        if (n.contains("ap") || n.contains("swlan") || n.contains("softap") || n.contains("wlan1")) s += 70
        if (n.contains("wlan") || n.contains("wifi")) s += 60
        if (n.contains("eth")) s += 40
        if (ip.startsWith("192.168.43.") || ip.startsWith("192.168.137.") || ip.endsWith(".1")) s += 35
        else if (ip.startsWith("192.168.")) s += 30
        else if (ip.startsWith("10.")) s += 20
        else if (Regex("^172\\.(1[6-9]|2[0-9]|3[0-1])\\.").containsMatchIn(ip)) s += 10
        return s
    }

    fun getAllLanAdapters(): List<LanAdapter> {
        val map = LinkedHashMap<String, LanAdapter>()
        try {
            val ifaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            for (ni in ifaces) {
                if (!ni.isUp || ni.isLoopback) continue
                val n = ni.name ?: ""
                val nLow = n.lowercase()
                if (nLow.contains("rmnet") || nLow.contains("ccmni") || nLow.contains("tun") || nLow.contains("ppp") || nLow.contains("dummy")) {
                    continue
                }
                for (ia in ni.interfaceAddresses) {
                    val addr = ia.address
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("127.") || ip.startsWith("169.254.") || ip == "0.0.0.0") continue
                        val bc = ia.broadcast?.hostAddress ?: run {
                            val parts = ip.split(".")
                            if (parts.size == 4) "${parts[0]}.${parts[1]}.${parts[2]}.255" else "255.255.255.255"
                        }
                        val label = when {
                            nLow.contains("ap") || nLow.contains("swlan") || nLow.contains("wlan1") -> "Hotspot ($n)"
                            nLow.contains("wlan") || nLow.contains("wifi") -> "Wi-Fi ($n)"
                            nLow.contains("eth") -> "Ethernet ($n)"
                            else -> n.ifEmpty { "LAN" }
                        }
                        val sc = scoreIp(ip, n)
                        val prev = map[ip]
                        if (prev == null || sc > prev.score) {
                            map[ip] = LanAdapter(ip, label, bc, sc)
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return map.values.sortedByDescending { it.score }
    }

    fun getLanIp(): String {
        val all = getAllLanAdapters()
        val pref = preferredIp
        if (pref != null && all.any { it.ip == pref }) return pref
        return all.firstOrNull()?.ip ?: "127.0.0.1"
    }

    fun getAllLanIpsJson(): JSONArray {
        val arr = JSONArray()
        for (a in getAllLanAdapters()) {
            arr.put(JSONObject().apply {
                put("ip", a.ip)
                put("name", a.name)
                put("broadcast", a.broadcast)
                put("score", a.score)
            })
        }
        return arr
    }
}
