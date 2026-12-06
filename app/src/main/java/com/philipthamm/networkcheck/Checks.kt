package com.philipthamm.networkcheck

import android.net.DnsResolver
import android.net.InetAddresses
import android.net.LinkProperties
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
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.NoRouteToHostException
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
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
        val ipv4 = async { publicHttps(network, "1.1.1.1").also { update(Check.IPV4, it) } }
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
                    } ?: Result(Status.FAIL, "Timed out.")
                    result.copy(detail = "${service.label} · ${service.endpoint.summary}\n${result.detail}")
                }
            }.awaitAll()
            update(Check.HOME, homeResult(results))
        }
    }

    private suspend fun publicHttps(network: Network, host: String) = attempt {
        val url = URL("https://$host/")
        val start = SystemClock.elapsedRealtime()
        val code = blocking { httpStatus(network, url, "HEAD") }
        Result(Status.PASS, "$host · HTTPS $code · ${elapsed(start)}")
    }.withFailureTarget(host)

    private suspend fun publicIpv6(network: Network, link: LinkProperties?): Result {
        val failures = mutableListOf<String>()
        for (host in ipv6Probes) {
            val result = publicHttps(network, "[$host]")
            if (result.status == Status.PASS) {
                return result.copy(detail = (failures + result.detail).joinToString("\n"))
            }
            failures.add(result.detail)
        }
        val detail = failures.joinToString("\n")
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

    private suspend fun homeService(network: Network, link: LinkProperties?, service: HomeService) =
        attempt {
            val start = SystemClock.elapsedRealtime()
            when (val endpoint = service.endpoint) {
                is Endpoint.Tcp -> {
                    val address = blocking {
                        val addresses = network.getAllByName(endpoint.host).asList()
                        tcp(network, link, addresses, endpoint.port)
                    }
                    Result(Status.PASS, "TCP · ${address.hostAddress} · ${elapsed(start)}")
                }
                is Endpoint.Http -> {
                    val code = blocking { httpStatus(network, endpoint.url.toURL(), "GET") }
                    Result(if (code in 200..299) Status.PASS else Status.FAIL, "HTTP $code · ${elapsed(start)}")
                }
                is Endpoint.Advertised -> {
                    val info = discovery.resolve(network, endpoint)
                        ?: return@attempt Result(Status.FAIL, "mDNS service not found.")
                    val address = blocking { tcp(network, link, info.hostAddresses, info.port) }
                    Result(Status.PASS, "TCP · ${address.hostAddress} · Port ${info.port} · ${elapsed(start)}")
                }
            }
        }

    private suspend fun systemDns(network: Network, name: String, type: Int): Result = attempt {
        val start = SystemClock.elapsedRealtime()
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
                                else -> Result(Status.PASS, "$name · ${elapsed(start)}\n" +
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
        } ?: Result(Status.FAIL, "$name · Timed out.")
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
        for (server in servers) {
            if (SystemClock.elapsedRealtime() >= deadline || Thread.currentThread().isInterrupted) break
            val attemptDeadline = minOf(deadline, SystemClock.elapsedRealtime() + 1_500)
            try {
                val address = scoped(server, link)
                val request = DnsPacket.query()
                val reply = udpDns(network, address, request, attemptDeadline)
                val truncated = reply.header.getFlag(Flags.TC.toInt())
                val answer = if (truncated) tcpDns(network, address, request, attemptDeadline) else reply
                val protocol = if (truncated) "TCP" else "UDP"
                return Result(Status.PASS, "${address.hostAddress} · $protocol · " +
                    "${Rcode.string(answer.rcode)} · ${elapsed(start)}")
            } catch (_: IOException) {
                // A failed server must not hide another configured IPv6 resolver.
            }
        }
        return Result(Status.FAIL, "No matching DNS reply over IPv6 from " +
            servers.joinToString(", ") { it.hostAddress ?: "?" } + ".")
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

    private fun httpStatus(network: Network, url: URL, method: String): Int {
        val connection = network.openConnection(url, Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = CONNECT_TIMEOUT_MS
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

    private suspend fun attempt(work: suspend () -> Result): Result = try {
        work()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        val description = when (error) {
            is UnknownHostException -> "Could not resolve the hostname."
            is SocketTimeoutException -> "Timed out."
            is NoRouteToHostException -> "No route to the server."
            is SSLException -> "TLS connection failed."
            is SecurityException -> "Android blocked network access."
            else -> "Connection failed."
        }
        Result(Status.FAIL, description)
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
