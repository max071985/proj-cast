package com.projcast.tv.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.projcast.tv.diag.ActiveLanInterface
import com.projcast.tv.diag.HardwareProbe
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class NetworkMonitor(
    context: Context,
    private val onNetworkChanged: (String?) -> Unit
) {
    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val _activeInterfaces = MutableStateFlow(HardwareProbe.collectLanInterfaces())
    val activeInterfaces: StateFlow<List<ActiveLanInterface>> = _activeInterfaces.asStateFlow()

    private val _currentIpv4 = MutableStateFlow(
        HardwareProbe.selectBestLanIpv4(_activeInterfaces.value.map { it.name to it.ipv4Address })
    )
    val currentIpv4: StateFlow<String?> = _currentIpv4.asStateFlow()

    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            refreshIp()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            refreshIp()
        }

        override fun onLost(network: Network) {
            refreshIp()
        }
    }

    @Synchronized
    fun start() {
        if (registered) return
        val cm = connectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        runCatching {
            cm.registerNetworkCallback(request, callback)
            registered = true
        }
    }

    @Synchronized
    fun stop() {
        if (!registered) return
        registered = false
        runCatching { connectivityManager?.unregisterNetworkCallback(callback) }
    }

    private fun refreshIp() {
        val interfaces = HardwareProbe.collectLanInterfaces()
        _activeInterfaces.value = interfaces
        val nextIp = HardwareProbe.selectBestLanIpv4(interfaces.map { it.name to it.ipv4Address })
        val prevIp = _currentIpv4.value
        if (nextIp != prevIp) {
            _currentIpv4.value = nextIp
            onNetworkChanged(nextIp)
        }
    }
}
