package com.wifimapper.app.domain.wifi

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.wifimapper.app.data.model.WifiBand
import com.wifimapper.app.data.model.WifiReading
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class WifiSignalMonitor(context: Context) {

    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val wifiManager =
        appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    private val _latestReading = MutableStateFlow<WifiReading?>(null)
    val latestReading: StateFlow<WifiReading?> = _latestReading.asStateFlow()

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    fun start() {
        if (networkCallback != null) return

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()

        val callback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    val info = caps.transportInfo as? WifiInfo
                    if (info != null) {
                        _latestReading.value = info.toWifiReading()
                    }
                }

                override fun onLost(network: Network) {
                    _latestReading.value = null
                }
            }
        } else {
            object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    pollLegacyWifiInfo()
                }

                override fun onLost(network: Network) {
                    _latestReading.value = null
                }
            }
        }

        networkCallback = callback
        connectivityManager.registerNetworkCallback(request, callback)
        pollCurrentReading()
    }

    fun stop() {
        networkCallback?.let {
            runCatching { connectivityManager.unregisterNetworkCallback(it) }
        }
        networkCallback = null
    }

    fun pollCurrentReading(): WifiReading? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            _latestReading.value ?: pollLegacyWifiInfo()
        } else {
            pollLegacyWifiInfo()
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun pollLegacyWifiInfo(): WifiReading? {
        val info = runCatching { wifiManager.connectionInfo }.getOrNull() ?: return null
        if (info.networkId == -1 && info.rssi <= -127) return null
        val reading = info.toWifiReading()
        _latestReading.value = reading
        return reading
    }

    private fun WifiInfo.toWifiReading(): WifiReading {
        val cleanedSsid = ssid?.removeSurrounding("\"")
            ?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
            ?: "Connected Wi-Fi"
        val safeBssid = bssid ?: "00:00:00:00:00:00"
        return WifiReading(
            rssiDbm = rssi,
            ssid = cleanedSsid,
            bssid = safeBssid,
            frequencyMhz = frequency,
            band = WifiBand.fromFrequencyMhz(frequency),
            linkSpeedMbps = linkSpeed,
            timestampMs = System.currentTimeMillis()
        )
    }
}
