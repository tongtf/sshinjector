package cn.srv0.sshinjector.ui.viewmodel

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface

internal fun MainViewModel.loadNetworkInfo() {
    viewModelScope.launch {
        // F12-k: NetworkInterface/系统服务查询不进 Main
        val (ipv4, ipv6, networkDetailText) =
            withContext(Dispatchers.IO) {
                Triple(getDeviceIpv4(), getDeviceIpv6(), getNetworkDetail())
            }
        val dnsModeValue = settingsDataStore.dnsMode.first()
        val dnsModeText = dnsModeLabel(dnsModeValue, context)

        mutableUiState.update {
            it.copy(
                deviceIpv4 = ipv4,
                deviceIpv6 = ipv6,
                dnsMode = dnsModeText,
                dnsModeValue = dnsModeValue,
                networkDetail = networkDetailText,
            )
        }
    }
}

internal fun MainViewModel.getNetworkDetail(): String {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val activeNetwork = cm.activeNetwork ?: return "-"
    val caps = cm.getNetworkCapabilities(activeNetwork) ?: return "-"

    return when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> {
            try {
                val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

                @Suppress("DEPRECATION")
                val info = wm.connectionInfo
                val ssid = info.ssid?.replace("\"", "") ?: "-"
                val speed = info.linkSpeed
                val freq = info.frequency
                val standard =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        when (info.wifiStandard) {
                            1 -> "Wi-Fi 4"
                            2 -> "Wi-Fi 5"
                            3 -> "Wi-Fi 6"
                            4 -> "Wi-Fi 7"
                            else -> "Wi-Fi"
                        }
                    } else {
                        "Wi-Fi"
                    }
                val parts = mutableListOf(standard)
                if (ssid != "-" && !ssid.contains("unknown")) parts.add(0, ssid)
                if (speed > 0) parts.add("${speed}Mbps")
                parts.add("${freq}MHz")
                parts.joinToString(" · ")
            } catch (_: Exception) {
                "Wi-Fi"
            }
        }
        // T-23: 不再申请 READ_PHONE_STATE 读 4G/5G —— 蜂窝网络统一显示粗粒度标签
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ->
            context.getString(R.string.network_type_mobile)
        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
        else -> "-"
    }
}

internal fun MainViewModel.getDeviceIpv4(): String {
    try {
        val interfaces = NetworkInterface.getNetworkInterfaces()
        while (interfaces.hasMoreElements()) {
            val networkInterface = interfaces.nextElement()
            val name = networkInterface.name
            // 与 getDeviceIpv6 同口径: 排除本 VPN 的 tun/vpn 接口, 否则会回显
            // TUN 的 10.x 地址而不是物理网卡地址
            val virtual = name.startsWith("tun") || name.startsWith("vpn")
            if (networkInterface.isLoopback || !networkInterface.isUp || virtual) continue
            val addresses = networkInterface.inetAddresses
            while (addresses.hasMoreElements()) {
                val address = addresses.nextElement()
                if (address is Inet4Address && !address.isLoopbackAddress) {
                    return address.hostAddress ?: "---"
                }
            }
        }
    } catch (e: Exception) {
        Log.w("MainViewModel", "Failed to get IPv4: ${e.message}")
    }
    return "---"
}

internal fun MainViewModel.getDeviceIpv6(): String {
    try {
        val interfaces = NetworkInterface.getNetworkInterfaces()
        while (interfaces.hasMoreElements()) {
            val networkInterface = interfaces.nextElement()
            val usable =
                !networkInterface.isLoopback &&
                    networkInterface.isUp &&
                    !networkInterface.name.startsWith("tun") &&
                    !networkInterface.name.startsWith("vpn")
            if (!usable) continue
            val addresses = networkInterface.inetAddresses
            while (addresses.hasMoreElements()) {
                val address = addresses.nextElement()
                if (address is Inet6Address && !address.isLoopbackAddress) {
                    val hostAddr = address.hostAddress ?: continue
                    // 取掉 scope id (如 %wlan0)
                    val cleanAddr = hostAddr.substringBefore('%')
                    if (!cleanAddr.startsWith("fe80") && !cleanAddr.startsWith("::")) {
                        return cleanAddr
                    }
                }
            }
        }
    } catch (e: Exception) {
        Log.w("MainViewModel", "Failed to get IPv6: ${e.message}")
    }
    return "---"
}

internal fun MainViewModel.refreshNetworkInfo() {
    viewModelScope.launch {
        // F12-k: NetworkInterface 查询不进 Main
        val (ipv4, ipv6, networkDetailText) =
            withContext(Dispatchers.IO) {
                Triple(getDeviceIpv4(), getDeviceIpv6(), getNetworkDetail())
            }
        val dnsModeValue = settingsDataStore.dnsMode.first()
        val dnsModeText = dnsModeLabel(dnsModeValue, context)

        mutableUiState.update {
            it.copy(
                deviceIpv4 = ipv4,
                deviceIpv6 = ipv6,
                dnsMode = dnsModeText,
                dnsModeValue = dnsModeValue,
                networkDetail = networkDetailText,
            )
        }
        // 同时触发资源监控和 VPN 状态刷新
        val cpuUsage = readProcessCpuUsage()
        mutableUiState.update { it.copy(cpuUsage = cpuUsage) }
        readProcessMemory()
        // 与 observeVpnState 共用同一份映射, 两条路径不许各写一遍。
        applyVpnStateToUi(vpnController.vpnState.first())
    }
}
