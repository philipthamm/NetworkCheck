package com.philipthamm.networkcheck

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper

internal class Wifi(
    private val connectivity: ConnectivityManager,
    private val available: () -> Unit,
    private val lost: (Network) -> Unit,
) : AutoCloseable {
    private val networks = linkedSetOf<Network>()
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            networks.add(network)
            available()
        }

        override fun onLost(network: Network) {
            networks.remove(network)
            lost(network)
        }
    }

    init {
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        connectivity.registerNetworkCallback(request, callback, Handler(Looper.getMainLooper()))
    }

    fun current(): Network? {
        val active = connectivity.activeNetwork
        if (active != null) {
            val capabilities = connectivity.getNetworkCapabilities(active)
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            ) return active
        }
        // Wi-Fi can still be connected when Android prefers mobile data.
        return networks.firstOrNull()
    }

    override fun close() {
        connectivity.unregisterNetworkCallback(callback)
    }
}
