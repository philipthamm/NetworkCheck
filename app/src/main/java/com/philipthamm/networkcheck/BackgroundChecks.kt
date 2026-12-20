package com.philipthamm.networkcheck

import android.Manifest
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal object BackgroundChecks {
    private const val JOB_ID = 13
    private const val INTERVAL_MS = 15 * 60 * 1000L
    var openActivities = 0

    private fun prefs(context: Context) = context.getSharedPreferences("background_checks", Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = prefs(context).getBoolean("enabled", true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("enabled", enabled).apply()
        schedule(context)
    }

    fun hasPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun allowed(context: Context): Boolean = enabled(context) && canIdentifyWifi(context) && hasPermission(context)

    fun schedule(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        if (!allowed(context)) {
            scheduler.cancel(JOB_ID)
            return
        }
        if (scheduler.getPendingJob(JOB_ID) != null) return
        val wifi = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        scheduler.schedule(JobInfo.Builder(JOB_ID, ComponentName(context, BackgroundCheckJob::class.java))
            .setRequiredNetwork(wifi)
            .setPeriodic(INTERVAL_MS)
            .setPersisted(true)
            .build())
    }
}

class BackgroundCheckJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var running: JobParameters? = null
    private var work: Job? = null
    private var onNetworkStop: (() -> Unit)? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val network = params.network ?: return false
        if (running != null || BackgroundChecks.openActivities > 0 || !BackgroundChecks.allowed(this)) return false
        running = params
        work = scope.launch {
            try {
                checkWifi(network)
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                Log.w("NetworkCheck", "A background check could not finish.")
            } finally {
                if (running === params) {
                    running = null
                    work = null
                    jobFinished(params, false)
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        if (running === params) {
            running = null
            onNetworkStop?.invoke()
            work?.cancel()
            work = null
        }
        return false
    }

    override fun onDestroy() {
        running = null
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun checkWifi(network: Network) {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return

        val updates = Channel<Unit>(Channel.CONFLATED)
        var onWifiChange: (() -> Unit)? = null
        Wifi(this, connectivity, {
            updates.trySend(Unit)
            onWifiChange?.invoke()
        }, { lost ->
            if (lost == network) onWifiChange?.invoke()
        }).use { wifi ->
            val identity = withTimeoutOrNull(4_000) {
                updates.receiveAsFlow().mapNotNull { wifi.identity(network) }.first()
            } ?: return
            fun isCurrent() = wifi.identity(network) == identity && BackgroundChecks.allowed(this)
            HomeHistory(this).use { history ->
                val cached = history.cached(identity) ?: return
                val binding = HomeBinding(identity.ssid, cached.serverId ?: return)
                val discovery = Discovery(getSystemService(NsdManager::class.java), mainExecutor)
                val source = HomeConfigurationSource(discovery)
                val link = connectivity.getLinkProperties(network)
                val results = Check.entries.associateWith { Result(Status.READY, "Check did not finish.") }.toMutableMap()
                results[Check.WIFI] = Result(Status.PASS, "Wi-Fi is connected.")
                val diagnostics = Diagnostics(this)
                val diagnostic = DiagnosticRun("Background check",
                    diagnostics.snapshot(identity, wifi.signal(network), link, connectivity.activeNetwork == network))
                var recorded = false
                fun recordInterruption() {
                    val next = wifi.identity(network).takeIf { connectivity.getNetworkCapabilities(network) != null }
                    if (recorded || next == identity || !BackgroundChecks.allowed(this@BackgroundCheckJob)) return
                    val event = if (next == null) "Wi-Fi connection lost or no longer identifiable."
                        else "Access point changed to ${diagnostics.accessPoint(next)}."
                    val interrupted = results.mapValues { (check, result) ->
                        when {
                            check == Check.WIFI -> Result(Status.WARNING, event)
                            result.status == Status.READY -> Result(Status.SKIPPED, event)
                            else -> result
                        }
                    }
                    runCatching {
                        history.record(binding, interrupted, System.currentTimeMillis(),
                            diagnostic.report(interrupted, event = event), force = true)
                        recorded = true
                    }.onFailure { Log.w("NetworkCheck", "Could not save the Wi-Fi event.", it) }
                }
                onWifiChange = ::recordInterruption
                onNetworkStop = ::recordInterruption
                try {
                    val live = Checks(discovery, mainExecutor).use { checks ->
                        coroutineScope {
                            val localProbes = async { checks.localProbes(network, link, cached.rememberedEndpoint) }
                            val connectivityChecks = launch {
                                withTimeoutOrNull(RUN_TIMEOUT_MS) {
                                    checks.runConnectivity(network, link) { check, result -> results[check] = result }
                                }
                            }
                            val found = withTimeoutOrNull(RUN_TIMEOUT_MS) {
                                source.reconnect(network, cached, link)
                                    ?: source.find(network) { connectivity.getLinkProperties(network) }
                            }?.takeIf { it.serverId == binding.serverId }
                            val settings = requireNotNull(found?.settings ?: cached.settings)
                            withTimeoutOrNull(RUN_TIMEOUT_MS) {
                                checks.runConfigured(network, connectivity.getLinkProperties(network), settings) { check, result ->
                                    results[check] = result
                                }
                            }
                            connectivityChecks.join()
                            results.replaceAll { _, result ->
                                if (result.status == Status.READY) Result(Status.FAIL, "Timed out.") else result
                            }
                            val local = if (isCurrent() && results.hasProbeFailure()) {
                                if (cached.rememberedEndpoint == null && found?.server != null) {
                                    checks.localProbes(network, link, found.server.results)
                                } else localProbes.await()
                            } else null
                            found?.server to local
                        }
                    }
                    if (recorded || !isCurrent() || history.cached(identity)?.serverId != binding.serverId) return
                    val (server, local) = live
                    if (server != null) history.remember(identity, server)
                    history.record(binding, results, System.currentTimeMillis(), diagnostic.report(results, local))
                    recorded = true
                    if (server != null) withTimeoutOrNull(30_000) {
                        source.sync(network, server, history, binding, ::isCurrent)
                    }
                } finally {
                    onWifiChange = null
                    onNetworkStop = null
                }
            }
        }
    }
}
