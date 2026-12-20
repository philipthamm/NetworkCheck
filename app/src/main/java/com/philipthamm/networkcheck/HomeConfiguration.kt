package com.philipthamm.networkcheck

import android.net.IpPrefix
import android.net.InetAddresses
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
    val rememberedEndpoint: URI? = null,
)

internal data class HomeServer(val id: String, val results: URI, val document: String, val diagnostics: Boolean = false)

internal data class HomeReport(val checkedAt: Long, val checks: Map<Check, Status>, val diagnostic: String? = null)

internal class HomeConfigurationSource(private val discovery: Discovery) {
    suspend fun reconnect(network: Network, previous: HomeConfiguration?, link: LinkProperties?): HomeConfiguration? {
        val expected = previous?.serverId ?: return null
        val endpoint = previous.server?.results ?: previous.rememberedEndpoint ?: return null
        if (endpoint.scheme != "http" || endpoint.port !in 1..65535 || endpoint.rawUserInfo != null) return null
        val address = runCatching { InetAddresses.parseNumericAddress(endpoint.host) }.getOrNull()
        if (address !is Inet4Address || !isOnLink(address, prefixes(link))) return null
        return try {
            val base = URI("http", null, address.hostAddress, endpoint.port, "/", null, null)
            load(network, base, 1_000).takeIf { it.serverId == expected }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            null
        }
    }

    suspend fun find(network: Network, link: () -> LinkProperties?): HomeConfiguration {
        return try {
            val providers = discovery.find(network, "_networkcheck._tcp")
            if (providers.size > 16) return HomeConfiguration(status = "Multiple servers found")
            val prefixes = prefixes(link())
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
        val address = info.hostAddresses.filterIsInstance<Inet4Address>()
            .firstOrNull { isOnLink(it, prefixes) } ?: return null
        return URI("http", null, address.hostAddress, info.port, "/", null, null)
    }

    private fun prefixes(link: LinkProperties?) = link?.linkAddresses.orEmpty()
        .filter { it.address is Inet4Address }.map { IpPrefix(it.address, it.prefixLength) }

    private fun isOnLink(address: Inet4Address, prefixes: List<IpPrefix>) =
        !address.isLoopbackAddress && !address.isAnyLocalAddress && !address.isMulticastAddress &&
            prefixes.any { it.contains(address) }

    private suspend fun load(network: Network, base: URI, timeout: Int = 2_500): HomeConfiguration = withContext(Dispatchers.IO) {
        val connection = connect(network, base.resolve("config.json").toURL())
        connection.connectTimeout = timeout
        connection.readTimeout = timeout
        try {
            val document = connection.readJson()
            val id = connection.getHeaderField(SERVER_ID_HEADER)?.takeIf {
                runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false)
            }
            val server = id?.let { HomeServer(it, base.resolve("results"), document,
                connection.getHeaderField("X-NetworkCheck-Diagnostics") == "1") }
            HomeConfiguration(parseHomeConfiguration(document), "Managed by the server", true, id, server)
        } finally {
            connection.disconnect()
        }
    }

    suspend fun recent(network: Network, server: HomeServer): List<HomeReport>? = withContext(Dispatchers.IO) {
        try {
            val connection = connect(network, server.results.toURL())
            try {
                connection.setRequestProperty("X-NetworkCheck-Diagnostics", "1")
                if (connection.responseCode != HttpURLConnection.HTTP_OK ||
                    connection.getHeaderField(SERVER_ID_HEADER) != server.id
                ) return@withContext null
                parseHomeReports(connection.readJson(MAX_HISTORY_BYTES))
            } finally {
                connection.disconnect()
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            null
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

    suspend fun sync(
        network: Network,
        server: HomeServer,
        history: HomeHistory,
        binding: HomeBinding,
        isCurrent: () -> Boolean,
    ): Boolean {
        var synced = false
        while (isCurrent()) {
            val reports = runCatching { history.pending(binding) }.getOrNull() ?: break
            if (reports.isEmpty() || !send(network, server, reportBatch(binding, reports, server.diagnostics))) break
            if (runCatching { history.acknowledge(reports) }.isFailure) break
            synced = true
        }
        return synced
    }

    private fun HttpURLConnection.readJson(limit: Int = MAX_JSON_BYTES): String {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        check(responseCode == HttpURLConnection.HTTP_OK)
        check(contentType?.substringBefore(';')?.trim() == "application/json")
        check(contentLength <= limit)
        val bytes = ByteArrayOutputStream()
        inputStream.use { input ->
            val buffer = ByteArray(4096)
            while (true) {
                if (SystemClock.elapsedRealtime() >= deadline) throw IOException("Download timed out")
                val count = input.read(buffer)
                if (count < 0) break
                check(bytes.size() + count <= limit)
                bytes.write(buffer, 0, count)
            }
        }
        return bytes.toString(Charsets.UTF_8.name())
    }

    private fun connect(network: Network, url: URL) =
        (network.openConnection(url, Proxy.NO_PROXY) as HttpURLConnection).apply {
            instanceFollowRedirects = false
            useCaches = false
            connectTimeout = 2_500
            readTimeout = 2_500
        }
}

private const val SERVER_ID_HEADER = "X-NetworkCheck-Server-Id"
private const val MAX_HISTORY_BYTES = 384 * 1024
private const val MAX_JSON_BYTES = 64 * 1024

internal fun parseHomeReports(text: String): List<HomeReport> {
    val json = JSONObject(text)
    require(json.get("version") == 1)
    val reports = json.getJSONArray("reports")
    require(reports.length() <= 20)
    return List(reports.length()) { index ->
        val report = reports.getJSONObject(index)
        val timestamp = report.get("checkedAt")
        require(timestamp is Int || timestamp is Long)
        val checkedAt = (timestamp as Number).toLong()
        require(checkedAt in 0 until 253402300800000L)
        val checks = report.getJSONObject("checks")
        HomeReport(checkedAt, Check.entries.associateWith { check ->
            when (checks.get(check.name.lowercase())) {
                "pass" -> Status.PASS
                "fail" -> Status.FAIL
                "warning" -> Status.WARNING
                "skipped" -> Status.SKIPPED
                else -> throw IllegalArgumentException("Invalid check status")
            }
        }, report.opt("diagnostic") as? String)
    }
}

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
