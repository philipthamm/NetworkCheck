package com.philipthamm.networkcheck

import android.content.Context
import android.net.LinkProperties
import android.os.SystemClock
import java.net.Inet4Address
import java.net.Inet6Address
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

internal class Diagnostics(context: Context) {
    private val installation = context.getSharedPreferences("diagnostics", Context.MODE_PRIVATE).let { prefs ->
        prefs.getString("installation", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("installation", it).apply()
        }
    }

    fun accessPoint(identity: WifiIdentity?): String = identity?.let {
        MessageDigest.getInstance("SHA-256").digest("$installation:${it.accessPoint}".toByteArray())
            .take(6).joinToString("") { byte -> "%02x".format(byte) }
    } ?: "unavailable"

    fun snapshot(identity: WifiIdentity?, signal: WifiSignal?, link: LinkProperties?, defaultWifi: Boolean): String =
        buildString {
            append("Client ").append(installation.take(12)).append(" · Access point ").append(accessPoint(identity))
            signal?.let {
                append(" · ").append(it.rssi).append(" dBm · ").append(it.frequency).append(" MHz")
                append(" · Android validated: ").append(it.validated)
            }
            append(" · Default network: ").append(if (defaultWifi) "Wi-Fi" else "other or unavailable")
            link?.let {
                val v4 = it.linkAddresses.any { address -> address.address is Inet4Address }
                val v6 = it.linkAddresses.any { address ->
                    address.address is Inet6Address && !address.address.isLinkLocalAddress
                }
                append("\nAddresses beyond link-local: IPv4 ").append(v4).append(", IPv6 ").append(v6)
                val families = it.routes.filter { route -> route.isDefaultRoute }
                    .map { route -> if (route.destination.address is Inet4Address) "IPv4" else "IPv6" }.distinct()
                append(" · Default routes: ").append(families.joinToString().ifEmpty { "none" })
                append(" · DNS servers: ").append(it.dnsServers.joinToString { dns -> dns.hostAddress.orEmpty() }
                    .ifEmpty { "none" })
                append(" · Private DNS active: ").append(it.isPrivateDnsActive)
            }
        }
}

internal class DiagnosticRun(private val source: String, private val snapshot: String) {
    private val startedAt = System.currentTimeMillis()
    private val started = SystemClock.elapsedRealtime()

    fun report(results: Map<Check, Result>, local: String? = null, event: String? = null): String = buildString {
        append(source).append(" · Started ").append(Instant.ofEpochMilli(startedAt))
        append(" · ").append(SystemClock.elapsedRealtime() - started).append(" ms\n")
        if (event != null) append(event).append('\n')
        append(snapshot.take(440))
        if (local != null) append("\n\n").append(local.take(400))
        val checks = Check.entries.filter { it != Check.INTERNET && it != Check.WIFI }
            .sortedBy { results.getValue(it).status == Status.PASS }
        val remaining = ((2850 - length) / checks.size - 22).coerceAtLeast(70)
        for (check in checks) {
            val result = results.getValue(check)
            append("\n\n").append(check.label).append(" · ").append(result.status.label).append('\n')
            append(result.detail.take(remaining))
            if (result.detail.length > remaining) append('…')
        }
    }
}

internal fun Map<Check, Result>.hasProbeFailure(): Boolean =
    values.any { it.status == Status.FAIL || it.status == Status.WARNING }
