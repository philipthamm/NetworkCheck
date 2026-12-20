package com.philipthamm.networkcheck

import java.net.IDN
import java.net.URI

internal enum class Check(val label: String) {
    WIFI("Wi-Fi"), INTERNET("Internet"), IPV4("IPv4"), IPV6("IPv6"),
    HOME("Home services"), DNS("DNS"), DNS_V6("DNSv6")
}

internal enum class Status(val label: String) {
    READY("Unchecked"), RUNNING("Running"), PASS("Passed"),
    FAIL("Failed"), WARNING("Warning"), SKIPPED("Skipped")
}

internal data class Result(val status: Status, val detail: String)

internal fun internetResult(ipv4: Result, ipv6: Result) = Result(
    when {
        ipv4.status == Status.PASS || ipv6.status == Status.PASS -> Status.PASS
        ipv4.status == Status.WARNING || ipv6.status == Status.WARNING -> Status.WARNING
        else -> Status.FAIL
    },
    "IPv4 · ${ipv4.detail}\nIPv6 · ${ipv6.detail}"
)

internal fun homeResult(results: List<Result>): Result {
    if (results.isEmpty()) return Result(Status.SKIPPED, "No services configured.")
    val passed = results.count { it.status == Status.PASS }
    val status = when (passed) {
        results.size -> Status.PASS
        0 -> Status.FAIL
        else -> Status.WARNING
    }
    return Result(status, "$passed of ${results.size} services reachable.\n\n" +
        results.joinToString("\n\n") { it.detail })
}

internal fun dnsV6Result(aaaa: Result, transport: Result) = Result(
    if (aaaa.status == Status.PASS && transport.status == Status.FAIL) Status.WARNING else aaaa.status,
    "AAAA · ${aaaa.detail}\n\nIPv6 DNS transport · ${transport.detail}"
)

internal const val DEFAULT_DNS_NAME = "example.com"

internal data class Settings(
    val dnsName: String = DEFAULT_DNS_NAME,
    val services: List<HomeService> = emptyList(),
)

internal data class HomeService(val label: String, val endpoint: Endpoint)

internal sealed interface Endpoint {
    val summary: String

    data class Tcp(val host: String, val port: Int) : Endpoint {
        override val summary get() = if (':' in host) "[$host]:$port" else "$host:$port"
    }

    data class Http(val url: URI) : Endpoint {
        override val summary get() = url.toString()
    }

    data class Advertised(val name: String, val type: String) : Endpoint {
        override val summary get() = "$name · $type"
    }
}

private val hostLabel = Regex("[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?")
private val tcpServiceType = Regex("_[a-zA-Z0-9][a-zA-Z0-9-]{0,14}\\._tcp")

internal fun dnsName(value: String): String? {
    val name = value.trim()
    val ascii = runCatching { IDN.toASCII(name, IDN.USE_STD3_ASCII_RULES) }.getOrNull()
        ?: return null
    val withoutRoot = ascii.removeSuffix(".")
    return ascii.takeIf {
        withoutRoot.length in 1..253 && withoutRoot.split('.').all(hostLabel::matches)
    }
}

internal fun tcpEndpoint(host: String, port: String): Endpoint.Tcp? {
    val number = port.trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
    val plain = host.trim().removeSurrounding("[", "]")
    val validHost = if (':' in plain) {
        runCatching { URI("http://[$plain]/").host }
            .getOrNull()?.takeIf { it == "[$plain]" }?.let { plain }
    } else {
        dnsName(plain)
    } ?: return null
    return Endpoint.Tcp(validHost, number)
}

internal fun httpEndpoint(value: String): Endpoint.Http? {
    val uri = runCatching { URI(value.trim()) }.getOrNull() ?: return null
    if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host == null ||
        uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
        uri.rawAuthority.endsWith(':') || (uri.port != -1 && uri.port !in 1..65535)
    ) return null
    return Endpoint.Http(uri)
}

internal fun advertisedType(value: String): String? = value.trim().lowercase()
    .removeSuffix(".").takeIf(tcpServiceType::matches)
