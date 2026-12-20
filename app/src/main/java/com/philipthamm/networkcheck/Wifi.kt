package com.philipthamm.networkcheck

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.os.Handler
import android.os.Looper

internal data class WifiSignal(val rssi: Int, val frequency: Int, val validated: Boolean)

internal data class WifiIdentity(val ssid: String, val accessPoint: String)

internal fun canIdentifyWifi(context: Context): Boolean =
    context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED && context.getSystemService(LocationManager::class.java).isLocationEnabled

internal class Wifi(
    private val context: Context,
    private val connectivity: ConnectivityManager,
    private val available: () -> Unit,
    private val lost: (Network) -> Unit,
) : AutoCloseable {
    private val networks = linkedSetOf<Network>()
    private val identities = mutableMapOf<Network, WifiIdentity>()
    private val signals = mutableMapOf<Network, WifiSignal>()
    private val callback = object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
        override fun onAvailable(network: Network) {
            networks.add(network)
            available()
        }

        override fun onLost(network: Network) {
            networks.remove(network)
            identities.remove(network)
            signals.remove(network)
            lost(network)
        }

        @SuppressLint("MissingPermission") // The callback redacts Wi-Fi identifiers when access is unavailable.
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val info = capabilities.transportInfo as? WifiInfo
            if (info != null) signals[network] = WifiSignal(info.rssi, info.frequency,
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
            val ssid = info?.ssid?.removeSurrounding("\"")?.takeIf { it.isNotEmpty() && it != "<unknown ssid>" }
            val accessPoint = info?.bssid?.takeIf { it.isNotEmpty() && it != "02:00:00:00:00:00" }
            val previous = identities[network]
            if (ssid == null || accessPoint == null) identities.remove(network)
            else identities[network] = WifiIdentity(ssid, accessPoint)
            if (previous != identities[network]) available()
        }
    }
    private val request = NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        .build()

    init { register() }

    val canIdentify: Boolean get() = canIdentifyWifi(context)

    fun identity(network: Network?): WifiIdentity? = if (canIdentify) identities[network] else null

    fun signal(network: Network): WifiSignal? = signals[network]

    fun refreshIdentity() {
        connectivity.unregisterNetworkCallback(callback)
        networks.clear()
        identities.clear()
        signals.clear()
        register()
    }

    private fun register() = connectivity.registerNetworkCallback(request, callback, Handler(Looper.getMainLooper()))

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
