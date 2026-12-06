package com.philipthamm.networkcheck

import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Proxy
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class HomeConfiguration(val settings: Settings? = null, val status: String)

internal class HomeConfigurationSource(private val discovery: Discovery) {
    suspend fun find(network: Network, link: () -> LinkProperties?): HomeConfiguration {
        return try {
            val providers = discovery.find(network, "_networkcheck._tcp")
            when (providers.size) {
                0 -> HomeConfiguration(status = "No server found")
                1 -> {
                    val provider = requireNotNull(discovery.resolve(network, providers.single()))
                    val prefixes = link()?.linkAddresses.orEmpty().filter { it.address is Inet4Address }
                        .map { IpPrefix(it.address, it.prefixLength) }
                    val address = provider.hostAddresses.filterIsInstance<Inet4Address>().firstOrNull { address ->
                        !address.isLoopbackAddress && !address.isAnyLocalAddress && !address.isMulticastAddress &&
                            prefixes.any { it.contains(address) }
                    }
                    val host = requireNotNull(address).hostAddress
                    val url = URI("http://$host:${provider.port}/config.json").toURL()
                    val settings = withContext(Dispatchers.IO) {
                        val connection = network.openConnection(url, Proxy.NO_PROXY) as HttpURLConnection
                        try {
                            connection.instanceFollowRedirects = false
                            connection.useCaches = false
                            connection.connectTimeout = 2_500
                            connection.readTimeout = 2_500
                            val deadline = SystemClock.elapsedRealtime() + 5_000
                            check(connection.responseCode == HttpURLConnection.HTTP_OK)
                            check(connection.contentType?.substringBefore(';')?.trim() == "application/json")
                            check(connection.contentLength <= MAX_CONFIG_BYTES)
                            val bytes = ByteArrayOutputStream()
                            connection.inputStream.use { input ->
                                val buffer = ByteArray(4096)
                                while (true) {
                                    if (SystemClock.elapsedRealtime() >= deadline) throw IOException("Download timed out")
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    check(bytes.size() + count <= MAX_CONFIG_BYTES)
                                    bytes.write(buffer, 0, count)
                                }
                            }
                            parseHomeConfiguration(bytes.toString(Charsets.UTF_8.name()))
                        } finally {
                            connection.disconnect()
                        }
                    }
                    HomeConfiguration(settings, "Managed by the server")
                }
                else -> HomeConfiguration(status = "Multiple servers found")
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            HomeConfiguration(status = "Could not load configuration")
        }
    }
}

private const val MAX_CONFIG_BYTES = 64 * 1024

internal fun parseHomeConfiguration(text: String): Settings {
    val json = JSONObject(text)
    require(json.keys().asSequence().toSet() == setOf("version", "dnsName", "services"))
    require(json.get("version") == 1)
    val hostname = requireNotNull(dnsName(json.get("dnsName") as String))
    val services = json.getJSONArray("services")
    require(services.length() <= 64)
    return Settings(hostname, List(services.length()) { index ->
        val item = services.getJSONObject(index)
        val label = configLabel(item, "label")
        val fields = item.keys().asSequence().toSet() - setOf("label", "mode")
        val endpoint = when (item.get("mode")) {
            "tcp" -> {
                require(fields == setOf("host", "port"))
                val port = item.get("port") as Int
                tcpEndpoint(item.get("host") as String, port.toString())
            }
            "http" -> {
                require(fields == setOf("url"))
                httpEndpoint(item.get("url") as String)
            }
            "mdns" -> {
                require(fields == setOf("name", "type"))
                val type = requireNotNull(advertisedType(item.get("type") as String))
                Endpoint.Advertised(configLabel(item, "name"), type)
            }
            else -> null
        }
        HomeService(label, requireNotNull(endpoint))
    })
}

private fun configLabel(item: JSONObject, field: String): String {
    val value = item.get(field) as String
    require(value.isNotBlank() && value.length <= 64 && value.none(Char::isISOControl))
    return value
}
