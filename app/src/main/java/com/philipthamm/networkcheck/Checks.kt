package com.philipthamm.networkcheck

import android.net.DnsResolver
import android.net.InetAddresses
import android.net.LinkProperties
import android.net.IpPrefix
import android.net.Network
import android.net.RouteInfo
import android.os.CancellationSignal
import android.os.SystemClock
import org.xbill.DNS.Flags
import org.xbill.DNS.Message
import org.xbill.DNS.Rcode
import java.io.EOFException
import java.io.DataOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.ConnectException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.NoRouteToHostException
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

internal const val RUN_TIMEOUT_MS = 15_000L
private const val CONNECT_TIMEOUT_MS = 3_000
private const val DNS_TIMEOUT_MS = 4_500L
private const val SERVICE_TIMEOUT_MS = 10_500L
private val ipv6Probes = listOf("2606:4700:4700::1111", "2001:4860:4860::8888")

internal class Checks(private val discovery: Discovery, private val main: Executor) : AutoCloseable {
    private val worker = ThreadPoolExecutor(6, 6, 0, TimeUnit.SECONDS, LinkedBlockingQueue())
    private val homeSlots = Semaphore(4)

    suspend fun runConnectivity(
        network: Network,
        link: LinkProperties?,
        update: (Check, Result) -> Unit,
    ) = coroutineScope {
        val ipv4 = async { publicFamily(network, "1.1.1.1", "8.8.8.8").also { update(Check.IPV4, it) } }
        val ipv6 = async { publicIpv6(network, link).also { update(Check.IPV6, it) } }
        update(Check.INTERNET, internetResult(ipv4.await(), ipv6.await()))
    }

    suspend fun runConfigured(
        network: Network,
        link: LinkProperties?,
        settings: Settings,
        update: (Check, Result) -> Unit,
    ) = coroutineScope {
        launch { update(Check.DNS, systemDns(network, settings.dnsName, DnsResolver.TYPE_A)) }
        launch {
            val aaaa = async { systemDns(network, settings.dnsName, DnsResolver.TYPE_AAAA) }
            val transport = async { ipv6Dns(network, link) }
            update(Check.DNS_V6, dnsV6Result(aaaa.await(), transport.await()))
        }
        launch {
            val results = settings.services.map { service ->
                async {
                    val result = withTimeoutOrNull(SERVICE_TIMEOUT_MS) {
                        homeSlots.withPermit { homeService(network, link, service) }
                    } ?: Result(Status.FAIL, "Timed out after $SERVICE_TIMEOUT_MS ms.")
                    result.copy(detail = "${service.label} · ${service.endpoint.summary}\n${result.detail}")
                }
            }.awaitAll()
            update(Check.HOME, homeResult(results))
        }
    }

    private suspend fun publicHttps(network: Network, host: String) = attempt {
        val url = URL("https://$host/")
        val code = blocking { httpStatus(network, url, "HEAD", timeoutMs = 2_500) }
        Result(Status.PASS, "$host · HTTPS $code")
    }.withFailureTarget(host)

    private suspend fun publicFamily(network: Network, primary: String, alternate: String): Result = coroutineScope {
        val first = publicHttps(network, primary)
        if (first.status == Status.PASS) return@coroutineScope first
        val second = async { publicHttps(network, alternate) }
        val retry = async {
            delay(2_000)
            publicHttps(network, primary)
        }
        val alternateResult = second.await()
        val retryResult = retry.await()
        val status = if (alternateResult.status == Status.PASS || retryResult.status == Status.PASS) Status.WARNING
            else Status.FAIL
        Result(status, "${first.detail}\nAlternate: ${alternateResult.detail}\nRetry: ${retryResult.detail}")
    }

    private suspend fun publicIpv6(network: Network, link: LinkProperties?): Result {
        val result = publicFamily(network, "[${ipv6Probes[0]}]", "[${ipv6Probes[1]}]")
        if (result.status != Status.FAIL) return result
        val detail = result.detail
        if (link != null) {
            if (link.linkAddresses.none { it.address is Inet6Address && !it.address.isLinkLocalAddress }) {
                return Result(Status.FAIL, "Wi-Fi has no IPv6 address usable beyond the local link.\n\n$detail")
            }
            val hasRoute = ipv6Probes.any { host ->
                val destination = InetAddresses.parseNumericAddress(host)
                link.routes.filter { it.matches(destination) }
                    .maxByOrNull { it.destination.prefixLength }?.type == RouteInfo.RTN_UNICAST
            }
            if (!hasRoute) return Result(Status.FAIL, "Wi-Fi has no route to the IPv6 test destinations.\n\n$detail")
        }
        return Result(Status.FAIL, detail)
    }

    suspend fun localProbes(network: Network, link: LinkProperties?, homeEndpoint: URI?): String = coroutineScope {
        val gateways = link?.routes.orEmpty().filter { it.isDefaultRoute && it.hasGateway() }
            .mapNotNull { it.gateway }.distinct().groupBy { it is Inet4Address }.values.map { it.first() }
        val gatewayProbes = gateways.map { gateway ->
            async { "Gateway: " + tcpProbe(network, scoped(gateway, link), 80).detail }
        }
        val homeProbe = async {
            val target = homeEndpoint?.resolve("config.json")
            val address = target?.host?.let { runCatching { InetAddresses.parseNumericAddress(it) }.getOrNull() }
            if (target == null || address !is Inet4Address || target.scheme != "http") {
                return@async "Home Service by IP: no saved IPv4 endpoint."
            }
            val onLink = link?.linkAddresses.orEmpty().any {
                IpPrefix(it.address, it.prefixLength).contains(address)
            }
            if (!onLink) return@async "Home Service by IP: no on-link route to $address."
            val result = attempt {
                val status = blocking { httpStatus(network, target.toURL(), "GET", timeoutMs = 1_000) }
                Result(if (status == 200) Status.PASS else Status.FAIL, "HTTP $status")
            }
            "Home Service by IP: $target · ${result.detail}"
        }
        (gatewayProbes.awaitAll().ifEmpty { listOf("Gateway: no default route with a gateway.") } +
            homeProbe.await()).joinToString("\n")
    }

    private suspend fun tcpProbe(network: Network, address: InetAddress, port: Int): Result {
        val result = attempt {
            blocking {
                network.socketFactory.createSocket().use { socket ->
                    socket.connect(InetSocketAddress(address, port), 1_000)
                }
            }
            Result(Status.PASS, "Connected")
        }
        return result.copy(detail = "${address.hostAddress} · TCP $port · ${result.detail}")
    }

    private suspend fun homeService(network: Network, link: LinkProperties?, service: HomeService) =
        attempt {
            when (val endpoint = service.endpoint) {
                is Endpoint.Tcp -> {
                    val address = blocking {
                        val addresses = network.getAllByName(endpoint.host).asList()
                        tcp(network, link, addresses, endpoint.port)
                    }
                    Result(Status.PASS, "TCP · ${address.hostAddress}")
                }
                is Endpoint.Http -> {
                    val code = blocking { httpStatus(network, endpoint.url.toURL(), "GET") }
                    Result(if (code in 200..299) Status.PASS else Status.FAIL, "HTTP $code")
                }
                is Endpoint.Advertised -> {
                    val info = discovery.resolve(network, endpoint)
                        ?: return@attempt Result(Status.FAIL, "mDNS service not found.")
                    val address = blocking { tcp(network, link, info.hostAddresses, info.port) }
                    Result(Status.PASS, "TCP · ${address.hostAddress} · Port ${info.port}")
                }
            }
        }

    private suspend fun systemDns(network: Network, name: String, type: Int): Result = attempt {
        withTimeoutOrNull(DNS_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                val cancel = CancellationSignal()
                continuation.invokeOnCancellation { cancel.cancel() }
                DnsResolver.getInstance().query(
                    network, name, type,
                    DnsResolver.FLAG_NO_CACHE_LOOKUP,
                    main, cancel, object : DnsResolver.Callback<List<InetAddress>> {
                        override fun onAnswer(addresses: List<InetAddress>, rcode: Int) {
                            if (!continuation.isActive) return
                            val result = when {
                                rcode != 0 -> Result(Status.FAIL, "$name · ${Rcode.string(rcode)}.")
                                addresses.isEmpty() -> Result(Status.FAIL, "$name · No DNS record.")
                                else -> Result(Status.PASS, "$name\n" +
                                    addresses.joinToString(", ") { it.hostAddress ?: "" })
                            }
                            continuation.resume(result)
                        }

                        override fun onError(error: DnsResolver.DnsException) {
                            if (continuation.isActive) {
                                continuation.resume(Result(Status.FAIL, "$name · DNS error (${error.code})."))
                            }
                        }
                    }
                )
            }
        } ?: Result(Status.FAIL, "$name · Timed out after $DNS_TIMEOUT_MS ms.")
    }

    private suspend fun ipv6Dns(network: Network, link: LinkProperties?): Result {
        if (link == null) return Result(Status.SKIPPED, "Wi-Fi DNS settings are unavailable.")
        if (link.isPrivateDnsActive || link.privateDnsServerName != null) {
            return Result(Status.SKIPPED, "Private DNS is active or configured in strict mode.")
        }
        val servers = link.dnsServers.filterIsInstance<Inet6Address>()
        if (servers.isEmpty()) return Result(Status.SKIPPED, "No IPv6 DNS server is configured on this Wi-Fi network.")
        return attempt {
            withTimeoutOrNull(DNS_TIMEOUT_MS) {
                blocking { probeDnsServers(network, link, servers) }
            } ?: Result(Status.FAIL, "The IPv6 DNS check timed out.")
        }
    }

    private fun probeDnsServers(network: Network, link: LinkProperties, servers: List<Inet6Address>): Result {
        val start = SystemClock.elapsedRealtime()
        val deadline = start + DNS_TIMEOUT_MS
        val failures = mutableListOf<String>()
        for (server in servers) {
            if (SystemClock.elapsedRealtime() >= deadline || Thread.currentThread().isInterrupted) break
            val attemptStart = SystemClock.elapsedRealtime()
            val attemptDeadline = minOf(deadline, attemptStart + 1_500)
            try {
                val address = scoped(server, link)
                val request = DnsPacket.query()
                val reply = udpDns(network, address, request, attemptDeadline)
                val truncated = reply.header.getFlag(Flags.TC.toInt())
                val answer = if (truncated) tcpDns(network, address, request, attemptDeadline) else reply
                val protocol = if (truncated) "TCP" else "UDP"
                val detail = "${address.hostAddress} · $protocol · ${Rcode.string(answer.rcode)} · ${elapsed(attemptStart)}"
                return Result(Status.PASS, (failures + detail).joinToString("\n"))
            } catch (error: IOException) {
                val reason = if (error is SocketTimeoutException) "Timed out" else error.javaClass.simpleName
                failures += "${server.hostAddress} · $reason · ${elapsed(attemptStart)}"
            }
        }
        return Result(Status.FAIL, (listOf("No matching DNS reply over IPv6.") + failures).joinToString("\n"))
    }

    private fun udpDns(network: Network, address: InetAddress, query: Message, deadline: Long): Message {
        DatagramSocket(null).use { socket ->
            network.bindSocket(socket)
            socket.connect(address, 53)
            val wire = query.toWire()
            socket.send(DatagramPacket(wire, wire.size))
            val response = DatagramPacket(ByteArray(4096), 4096)
            while (!Thread.currentThread().isInterrupted) {
                socket.soTimeout = remaining(deadline)
                response.length = response.data.size
                socket.receive(response)
                DnsPacket.response(response.data.copyOf(response.length), query)?.let { return it }
            }
        }
        throw IOException("The DNS check was canceled.")
    }

    private fun tcpDns(network: Network, address: InetAddress, query: Message, deadline: Long): Message {
        network.socketFactory.createSocket().use { socket ->
            socket.connect(InetSocketAddress(address, 53), remaining(deadline))
            val wire = query.toWire()
            DataOutputStream(socket.getOutputStream()).apply {
                writeShort(wire.size)
                write(wire)
                flush()
            }
            val length = socket.readDnsBytes(2, deadline)
            val size = ((length[0].toInt() and 0xff) shl 8) or (length[1].toInt() and 0xff)
            val bytes = socket.readDnsBytes(size, deadline)
            return DnsPacket.response(bytes, query) ?: throw IOException("Invalid DNS response.")
        }
    }

    private fun Socket.readDnsBytes(size: Int, deadline: Long): ByteArray {
        val bytes = ByteArray(size)
        val input = getInputStream()
        var received = 0
        while (received < size) {
            soTimeout = remaining(deadline)
            val count = input.read(bytes, received, size - received)
            if (count < 0) throw EOFException()
            received += count
        }
        return bytes
    }

    private fun tcp(network: Network, link: LinkProperties?, addresses: List<InetAddress>, port: Int): InetAddress {
        var failure: IOException = UnknownHostException()
        val deadline = SystemClock.elapsedRealtime() + CONNECT_TIMEOUT_MS
        for ((index, candidate) in addresses.withIndex()) {
            if (Thread.currentThread().isInterrupted) break
            val timeout = (remaining(deadline) / (addresses.size - index)).coerceAtLeast(1)
            val address = scoped(candidate, link)
            try {
                network.socketFactory.createSocket().use {
                    it.connect(InetSocketAddress(address, port), timeout)
                }
                return address
            } catch (error: IOException) {
                failure = error
            }
        }
        throw failure
    }

    private fun scoped(address: InetAddress, link: LinkProperties?): InetAddress {
        if (address !is Inet6Address || !address.isLinkLocalAddress || address.scopeId != 0) return address
        val networkInterface = link?.interfaceName?.let { NetworkInterface.getByName(it) }
        return if (networkInterface == null) address
        else Inet6Address.getByAddress(null, address.address, networkInterface.index)
    }

    private fun httpStatus(network: Network, url: URL, method: String, timeoutMs: Int = CONNECT_TIMEOUT_MS): Int {
        val connection = network.openConnection(url, Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.requestMethod = method
            val status = connection.responseCode
            if (status !in 100..599) throw IOException("Invalid HTTP response.")
            return status
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun <T> blocking(work: () -> T): T = suspendCancellableCoroutine { continuation ->
        val task = FutureTask {
            continuation.resumeWith(runCatching(work))
        }
        continuation.invokeOnCancellation {
            task.cancel(true)
            worker.remove(task)
        }
        if (continuation.isActive) {
            worker.execute(task)
            // Cancellation can happen just before submission.
            if (task.isCancelled) worker.remove(task)
        }
    }

    override fun close() {
        worker.shutdownNow()
    }

    private suspend fun attempt(work: suspend () -> Result): Result {
        val start = SystemClock.elapsedRealtime()
        val result = try {
            work()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val description = when (error) {
                is UnknownHostException -> "Could not resolve the hostname."
                is SocketTimeoutException -> "Timed out."
                is NoRouteToHostException -> "No route to the server."
                is ConnectException -> if (error.message.orEmpty().contains("ECONNREFUSED")) {
                    "TCP connection refused."
                } else "TCP connection failed."
                is SSLException -> "TLS connection failed."
                is SecurityException -> "Android blocked network access."
                else -> "Connection failed (${error.javaClass.simpleName})."
            }
            Result(Status.FAIL, description)
        }
        return result.copy(detail = "${result.detail} · ${elapsed(start)}")
    }

    private fun Result.withFailureTarget(target: String) =
        if (status == Status.FAIL) copy(detail = "$target · $detail") else this

    private fun remaining(deadline: Long): Int {
        val remaining = deadline - SystemClock.elapsedRealtime()
        if (remaining <= 0) throw SocketTimeoutException()
        return remaining.toInt()
    }

    private fun elapsed(start: Long) = "${SystemClock.elapsedRealtime() - start} ms"
}
