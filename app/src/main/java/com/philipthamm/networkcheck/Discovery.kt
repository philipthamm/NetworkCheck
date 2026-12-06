package com.philipthamm.networkcheck

import android.annotation.SuppressLint
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.ext.SdkExtensions
import java.io.IOException
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

internal class Discovery(private val nsd: NsdManager, private val main: Executor) {
    val available: Boolean
        get() = SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) >= 7

    @SuppressLint("NewApi") // The T extension check guards Android's network-scoped NSD APIs.
    suspend fun find(network: Network, type: String): List<Endpoint.Advertised> {
        check(available)
        val services = linkedMapOf<String, Endpoint.Advertised>()
        var listener: NsdManager.DiscoveryListener? = null
        try {
            withTimeoutOrNull(5_000) {
                suspendCancellableCoroutine<Unit> { continuation ->
                    val callback = object : NsdManager.DiscoveryListener {
                        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(IOException("mDNS-Fehler ($errorCode)."))
                            }
                        }

                        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                        override fun onDiscoveryStarted(serviceType: String) = Unit
                        override fun onDiscoveryStopped(serviceType: String) {
                            if (continuation.isActive) continuation.resume(Unit)
                        }

                        override fun onServiceFound(info: NsdServiceInfo) {
                            val name = info.serviceName
                            if (continuation.isActive && !name.isNullOrBlank()) {
                                services[name] = Endpoint.Advertised(name, type)
                            }
                        }

                        override fun onServiceLost(info: NsdServiceInfo) {
                            if (continuation.isActive) services.remove(info.serviceName)
                        }
                    }
                    nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, network, main, callback)
                    listener = callback
                }
            }
        } finally {
            listener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        }
        return services.values.sortedBy { it.name.lowercase() }
    }

    @SuppressLint("NewApi") // See the extension check above.
    suspend fun resolve(network: Network, endpoint: Endpoint.Advertised): NsdServiceInfo? {
        if (!available) throw IOException("mDNS ist auf diesem Gerät nicht verfügbar.")
        var registered: NsdManager.ServiceInfoCallback? = null
        try {
            return withTimeoutOrNull(5_000) {
                suspendCancellableCoroutine { continuation ->
                    val request = NsdServiceInfo().apply {
                        serviceName = endpoint.name
                        serviceType = endpoint.type
                        setNetwork(network)
                    }
                    val callback = object : NsdManager.ServiceInfoCallback {
                        override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(IOException("mDNS-Fehler ($errorCode)."))
                            }
                        }

                        override fun onServiceUpdated(info: NsdServiceInfo) {
                            if (continuation.isActive && info.hostAddresses.isNotEmpty() &&
                                info.port in 1..65535
                            ) continuation.resume(info)
                        }

                        override fun onServiceLost() = Unit
                        override fun onServiceInfoCallbackUnregistered() = Unit
                    }
                    nsd.registerServiceInfoCallback(request, main, callback)
                    registered = callback
                }
            }
        } finally {
            registered?.let { runCatching { nsd.unregisterServiceInfoCallback(it) } }
        }
    }
}
