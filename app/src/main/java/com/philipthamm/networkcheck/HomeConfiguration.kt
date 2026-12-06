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
import java.net.URL
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class HomeConfiguration(
    val settings: Settings? = null,
    val status: String,
    val online: Boolean = false,
    val serverId: String? = null,
    val server: HomeServer? = null,
)

internal data class HomeServer(val id: String, val results: URI, val document: String)

internal class HomeConfigurationSource(private val discovery: Discovery) {
    suspend fun find(network: Network, link: () -> LinkProperties?): HomeConfiguration {
        return try {
            val providers = discovery.find(network, "_networkcheck._tcp")
            if (providers.size > 16) return HomeConfiguration(status = "Multiple servers found")
            val prefixes = link()?.linkAddresses.orEmpty().filter { it.address is Inet4Address }
                .map { IpPrefix(it.address, it.prefixLength) }
            val candidates = coroutineScope {
                providers.map { provider -> async { resolve(network, provider, prefixes) } }
                    .awaitAll().filterNotNull().distinct()
            }
            when (candidates.size) {
                0 -> HomeConfiguration(status = "No server found")
                1 -> load(network, candidates.single())
                else -> HomeConfiguration(status = "Multiple servers found")
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            HomeConfiguration(status = "Could not load configuration")
        }
    }

    private suspend fun resolve(network: Network, provider: Endpoint.Advertised, prefixes: List<IpPrefix>): URI? {
        val info = try {
            discovery.resolve(network, provider)
        } catch (_: IOException) {
            null
        } ?: return null
        val address = info.hostAddresses.filterIsInstance<Inet4Address>().firstOrNull { address ->
            !address.isLoopbackAddress && !address.isAnyLocalAddress && !address.isMulticastAddress &&
                prefixes.any { it.contains(address) }
        } ?: return null
        return URI("http", null, address.hostAddress, info.port, "/", null, null)
    }

    private suspend fun load(network: Network, base: URI): HomeConfiguration = withContext(Dispatchers.IO) {
        val connection = connect(network, base.resolve("config.json").toURL())
        try {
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
            val document = bytes.toString(Charsets.UTF_8.name())
            val id = connection.getHeaderField("X-NetworkCheck-Server-Id")?.takeIf {
                runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false)
            }
            val server = id?.let { HomeServer(it, base.resolve("results"), document) }
            HomeConfiguration(parseHomeConfiguration(document), "Managed by the server", true, id, server)
        } finally {
            connection.disconnect()
        }
    }

    suspend fun send(network: Network, server: HomeServer, body: ByteArray): Boolean = withContext(Dispatchers.IO) {
        val connection = try {
            connect(network, server.results.toURL())
        } catch (_: IOException) {
            return@withContext false
        }
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
            connection.responseCode == HttpURLConnection.HTTP_NO_CONTENT
        } catch (_: IOException) {
            false
        } finally {
            connection.disconnect()
        }
    }

    private fun connect(network: Network, url: URL) =
        (network.openConnection(url, Proxy.NO_PROXY) as HttpURLConnection).apply {
            instanceFollowRedirects = false
            useCaches = false
            connectTimeout = 2_500
            readTimeout = 2_500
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
