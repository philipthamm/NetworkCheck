package com.philipthamm.networkcheck

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.net.nsd.NsdManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
import android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val results = Check.entries.associateWith {
        Result(Status.READY, "No results yet.")
    }.toMutableMap()

    private lateinit var connectivity: ConnectivityManager
    private lateinit var wifi: Wifi
    private lateinit var discovery: Discovery
    private lateinit var homeSource: HomeConfigurationSource
    private lateinit var checks: Checks
    private lateinit var store: SettingsStore
    private lateinit var history: HomeHistory
    private lateinit var diagnostics: Diagnostics
    private var measurement: DiagnosticRun? = null
    private lateinit var checkNow: Button
    private lateinit var settingsButton: View
    private lateinit var homeButton: View
    private lateinit var homeDot: View
    private lateinit var githubButton: View
    private lateinit var updateDot: View
    private var homeScreen: HomeScreen? = null
    private var reportLoad: Job? = null
    private var releaseCheck: Job? = null
    private val updateListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> showUpdateDot() }
    private var localSettings = Settings()
    private val homeState = MutableStateFlow(HomeConfiguration(status = HOME_SEARCHING))
    private val home get() = homeState.value
    private val effectiveSettings get() = home.settings ?: localSettings
    private var homeNetwork: Network? = null
    private var homeWifi: WifiIdentity? = null
    private var homeRefresh: Job? = null
    private var homeSync: Job? = null
    private var identificationEnabled = false
    private var foreground = false
    private var settingsScreen: SettingsScreen? = null
    private val back = android.window.OnBackInvokedCallback { showMain() }
    private var checkingNetwork: Network? = null
    private var running: Job? = null
    private val handler = Handler(Looper.getMainLooper())
    private val autoCheck = Runnable { startChecks() }
    private var lastCheckAt: Long? = null
    private val rows = mutableMapOf<Check, CheckRow>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        connectivity = getSystemService(ConnectivityManager::class.java)
        discovery = Discovery(getSystemService(NsdManager::class.java), mainExecutor)
        homeSource = HomeConfigurationSource(discovery)
        checks = Checks(discovery, mainExecutor)
        store = SettingsStore(this)
        history = HomeHistory(this)
        diagnostics = Diagnostics(this)
        localSettings = runCatching { store.load() }.getOrElse {
            Toast.makeText(this, "Could not read settings.", Toast.LENGTH_LONG).show()
            Settings()
        }
        wifi = Wifi(this, connectivity, ::wifiChanged) { network ->
            settingsScreen?.networkLost(network)
            if (homeNetwork == network || checkingNetwork == network) recordWifiChange(network, null)
            wifiChanged()
        }
        identificationEnabled = wifi.canIdentify
        showMain()
        AppUpdates.schedule(this)
        if (intent.getBooleanExtra(AppUpdates.OPEN_UPDATE, false)) AppUpdates.show(this)
    }

    override fun onStart() {
        super.onStart()
        BackgroundChecks.openActivities++
        foreground = true
        refreshHome()
        scheduleCheck()
        AppUpdates.prefs(this).registerOnSharedPreferenceChangeListener(updateListener)
        showUpdateDot()
        releaseCheck = scope.launch { AppUpdates.checkOnOpen(applicationContext) }
    }

    override fun onStop() {
        BackgroundChecks.openActivities--
        foreground = false
        handler.removeCallbacks(autoCheck)
        homeRefresh?.cancel()
        homeSync?.cancel()
        reportLoad?.cancel()
        releaseCheck?.cancel()
        AppUpdates.prefs(this).unregisterOnSharedPreferenceChangeListener(updateListener)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        BackgroundChecks.schedule(this)
        updateWifiIdentification()
        AppUpdates.resumeAfterPermission(this)
    }

    private fun showMain() {
        if (settingsScreen != null || homeScreen != null) {
            settingsScreen?.close()
            settingsScreen = null
            homeScreen = null
            reportLoad?.cancel()
            onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back)
        }

        val root = column().apply {
            setBackgroundColor(BG)
            setPadding(dp(20), dp(16), dp(20), dp(14))
        }
        root.addView(line().apply {
            addView(text(getString(R.string.app_name), 29f, bold = true).apply {
                setAccessibilityHeading(true)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            homeDot = View(this@MainActivity)
            updateDot = View(this@MainActivity).apply { background = panel(BADGE_GREEN, 5) }
            homeButton = addHeaderButton(R.drawable.ic_home_service, "Home Service", homeDot, ::showHomeScreen)
            settingsButton = addHeaderButton(R.drawable.ic_settings, "Settings", action = ::showSettings)
            githubButton = addHeaderButton(R.drawable.ic_github, "GitHub repository", updateDot, ::openGithub)
            showHomeDot()
            showUpdateDot()
        })

        val list = column().apply { setPadding(0, dp(18), 0, dp(12)) }
        rows.clear()
        for (check in Check.entries) {
            val row = CheckRow(check)
            rows[check] = row
            list.addView(row.view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = dp(7)
            })
            row.show(results.getValue(check))
        }
        root.addView(ScrollView(this).apply {
            isFillViewport = true
            addView(list)
        }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        checkNow = Button(this).apply {
            setText(R.string.check_now)
            textSize = 16f
            isAllCaps = false
            isEnabled = running == null
            setTextColor(ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(MUTED, BG)
            ))
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(-android.R.attr.state_enabled), panel(PANEL, 24))
                addState(intArrayOf(), ripple(MINT, 24))
            }
            setOnClickListener { startChecks() }
        }
        root.addView(checkNow, LinearLayout.LayoutParams(dp(196), dp(52)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })
        settingsButton.isEnabled = running == null
        setContentView(root)
    }

    private fun LinearLayout.addHeaderButton(
        icon: Int, label: String, badge: View? = null, action: () -> Unit,
    ): ImageButton {
        val button = iconButton(icon, label, action).apply {
            imageTintList = ColorStateList.valueOf(MUTED)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(12), dp(12), dp(12), dp(12))
            val backgroundValue = TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, backgroundValue, true)
            setBackgroundResource(backgroundValue.resourceId)
        }
        addView(FrameLayout(this@MainActivity).apply {
            addView(button, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            if (badge != null) {
                badge.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                addView(badge, FrameLayout.LayoutParams(dp(9), dp(9), Gravity.TOP or Gravity.END).apply {
                    topMargin = dp(7)
                    marginEnd = dp(7)
                })
            }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        return button
    }

    private fun showHomeDot() {
        val color = when {
            home.online -> BADGE_GREEN
            home.status == HOME_SEARCHING || homeNetwork == null -> MUTED
            else -> BADGE_RED
        }
        homeDot.background = panel(color, 5)
        homeButton.contentDescription = "Home Service, ${home.status}"
        homeScreen?.let(::updateHomeScreen)
    }

    private fun showHomeScreen() {
        val screen = HomeScreen(
            this, { refreshHome(forceDiscovery = true) }, ::requestWifiIdentification,
            ::openAppPermissions, ::showMain,
        )
        homeScreen = screen
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
        setContentView(screen.view)
        updateHomeScreen(screen)
        refreshReports()
    }

    private fun updateHomeScreen(screen: HomeScreen) {
        val queue = homeBinding()?.let { binding ->
            when (val count = runCatching { history.count(binding) }.getOrNull()) {
                null -> "Could not read the result queue."
                0 -> "No results waiting to sync."
                else -> "Results waiting to sync: $count"
            }
        }
        screen.update(home, !wifi.canIdentify, queue)
    }

    private fun refreshReports() {
        reportLoad?.cancel()
        val screen = homeScreen ?: return
        val network = homeNetwork ?: return
        val server = home.server ?: return
        if (!foreground || network != wifi.current()) return
        reportLoad = scope.launch {
            val reports = homeSource.recent(network, server)
            if (network == wifi.current() && server == home.server) screen.showReports(reports)
        }
    }

    private fun requestWifiIdentification() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            startActivity(Intent(ACTION_LOCATION_SOURCE_SETTINGS))
        } else {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), WIFI_PERMISSION)
        }
    }

    private fun openAppPermissions() {
        startActivity(Intent(ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }

    private fun updateWifiIdentification() {
        val enabled = wifi.canIdentify
        if (identificationEnabled != enabled) {
            identificationEnabled = enabled
            wifi.refreshIdentity()
            wifiChanged()
        }
        homeScreen?.let(::updateHomeScreen)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, permissions, grants)
        if (code == WIFI_PERMISSION) {
            BackgroundChecks.schedule(this)
            updateWifiIdentification()
        }
    }

    private fun showUpdateDot() {
        val version = AppUpdates.availableVersion(this)
        updateDot.visibility = if (version == null) View.GONE else View.VISIBLE
        githubButton.contentDescription =
            if (version == null) "GitHub repository" else "Open version $version on GitHub"
    }

    private fun openGithub() {
        val version = AppUpdates.availableVersion(this)
        val url = if (version == null) REPOSITORY else "$RELEASES/tag/v$version"
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "No app can open the GitHub link.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun wifiChanged() {
        val network = wifi.current()
        val identity = wifi.identity(network)
        val previousNetwork = checkingNetwork
        if (previousNetwork != null && network != previousNetwork) {
            recordWifiChange(previousNetwork, null)
        } else if (network != null && network == homeNetwork && homeWifi != null &&
            identity != null && identity != homeWifi) {
            recordWifiChange(network, identity)
        }
        if (homeNetwork != network || homeWifi != identity) refreshHome()
        scheduleCheck()
    }

    private fun refreshHome(forceDiscovery: Boolean = false) {
        homeRefresh?.cancel()
        homeSync?.cancel()
        reportLoad?.cancel()
        val network = wifi.current()
        val identity = wifi.identity(network)
        val networkChanged = homeNetwork != network || homeWifi != identity
        homeNetwork = network
        homeWifi = identity
        if (network == null) {
            showHomeConfiguration(HomeConfiguration(status = "No Wi-Fi connection"))
            return
        }
        val cached = cachedHome(identity)
        if (!foreground) {
            if (networkChanged) showHomeConfiguration(cached ?: HomeConfiguration(status = "No server found"))
            return
        }
        val initial = if (!networkChanged && home.online) home else cached
        showHomeConfiguration(initial?.copy(status = HOME_SEARCHING) ?: HomeConfiguration(status = HOME_SEARCHING))
        homeRefresh = scope.launch {
            var preferred = if (forceDiscovery) null else initial
            while (true) {
                val found = homeSource.reconnect(network, preferred, connectivity.getLinkProperties(network))
                    ?: homeSource.find(network) { connectivity.getLinkProperties(network) }
                if (wifi.current() != network || wifi.identity(network) != identity) {
                    refreshHome()
                    return@launch
                }
                val server = found.server
                preferred = found.takeIf { it.online }
                if (server != null && identity != null && (home.server != server || !home.online)) {
                    runCatching { history.remember(identity, server) }
                }
                val configuration = if (found.settings == null) cachedHome(identity) else null
                showHomeConfiguration(configuration ?: found)
                if (!found.online) homeSync?.cancel()
                syncHome()
                refreshReports()
                delay(30_000)
            }
        }
    }

    private fun cachedHome(identity: WifiIdentity?): HomeConfiguration? =
        identity?.let { runCatching { history.cached(it) }.getOrNull() }

    private fun homeBinding(): HomeBinding? {
        val network = homeNetwork ?: return null
        val id = home.serverId ?: return null
        val identity = wifi.identity(network) ?: return null
        return if (network == wifi.current() && identity == homeWifi) HomeBinding(identity.ssid, id) else null
    }

    private fun syncHome() {
        if (!foreground || homeSync?.isActive == true || !home.online) return
        val network = homeNetwork ?: return
        val server = home.server ?: return
        val binding = homeBinding() ?: return
        homeSync = scope.launch {
            val synced = homeSource.sync(network, server, history, binding) {
                wifi.current() == network && homeBinding() == binding && home.server?.results == server.results
            }
            if (synced) {
                homeScreen?.let(::updateHomeScreen)
                refreshReports()
            }
        }
    }

    private fun showHomeConfiguration(next: HomeConfiguration) {
        if (home == next) return
        val previous = effectiveSettings
        homeState.value = next
        showHomeDot()
        settingsScreen?.showConfiguration(effectiveSettings, next)
        if (running == null && previous != effectiveSettings) lastCheckAt = null
        scheduleCheck()
    }

    private fun showSettings() {
        if (running != null) return
        val screen = SettingsScreen(
            this, scope, wifi, discovery, effectiveSettings, home, { refreshHome(forceDiscovery = true) }, ::saveSettings, ::showMain,
        )
        settingsScreen = screen
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
        setContentView(screen.view)
    }

    private fun saveSettings(next: Settings): Boolean {
        if (home.settings != null) return false
        return try {
            store.save(next)
            localSettings = next
            clearConfigurationResults()
            true
        } catch (_: Exception) {
            Toast.makeText(this, "Could not save settings.", Toast.LENGTH_LONG).show()
            false
        }
    }

    private fun clearConfigurationResults() {
        for (check in listOf(Check.HOME, Check.DNS, Check.DNS_V6)) {
            update(check, Result(Status.READY, "No results yet."))
        }
    }

    private fun scheduleCheck() {
        handler.removeCallbacks(autoCheck)
        if (!foreground || running != null) return
        val wifiRestored = results.getValue(Check.WIFI).status == Status.FAIL && wifi.current() != null
        val previous = lastCheckAt.takeUnless { wifiRestored }
        val delay = previous?.let { (it + CHECK_INTERVAL_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0) } ?: 0
        handler.postDelayed(autoCheck, delay)
    }

    private fun startChecks() {
        if (running != null) return
        handler.removeCallbacks(autoCheck)
        val network = wifi.current()
        if (network == null) {
            update(Check.WIFI, Result(Status.FAIL, "No Wi-Fi connection."))
            Check.entries.filter { it != Check.WIFI }.forEach {
                update(it, Result(Status.SKIPPED, "No Wi-Fi connection."))
            }
            lastCheckAt = SystemClock.elapsedRealtime()
            scheduleCheck()
            return
        }

        checkingNetwork = network
        val defaultWifi = connectivity.activeNetwork == network
        val wifiDetail = if (defaultWifi) "Wi-Fi is connected and is the Android default network."
            else "Checks use Wi-Fi. Android has a different default network."
        update(Check.WIFI, Result(Status.PASS, wifiDetail))
        Check.entries.filter { it != Check.WIFI }.forEach { update(it, Result(Status.RUNNING, "Check in progress.")) }
        checkNow.isEnabled = false
        settingsButton.isEnabled = false
        val link = connectivity.getLinkProperties(network)
        val diagnostic = DiagnosticRun("Foreground check",
            diagnostics.snapshot(wifi.identity(network), wifi.signal(network), link, defaultWifi))
        measurement = diagnostic
        running = scope.launch(start = CoroutineStart.LAZY) {
            val initialEndpoint = home.server?.results ?: home.rememberedEndpoint
            val initialLocal = initialEndpoint?.let { async { checks.localProbes(network, link, it) } }
            val connectivityChecks = launch {
                withTimeoutOrNull(RUN_TIMEOUT_MS) { checks.runConnectivity(network, link, ::update) }
            }
            withTimeoutOrNull(RUN_TIMEOUT_MS) { homeState.first { it.status != HOME_SEARCHING } }
            val snapshot = effectiveSettings
            val binding = homeBinding()
            withTimeoutOrNull(RUN_TIMEOUT_MS) {
                checks.runConfigured(network, connectivity.getLinkProperties(network), snapshot, ::update)
            }
            connectivityChecks.join()
            Check.entries.filter { results.getValue(it).status == Status.RUNNING }.forEach {
                update(it, Result(Status.FAIL, "Timed out."))
            }
            if (snapshot != effectiveSettings) {
                lastCheckAt = null
                endRun()
                return@launch
            }
            if (binding != null && checkingNetwork == wifi.current() && wifi.identity(network)?.ssid == binding.ssid) {
                val endpoint = home.server?.results ?: home.rememberedEndpoint
                val local = if (results.hasProbeFailure()) {
                    initialLocal?.await() ?: checks.localProbes(network, link, endpoint)
                } else null
                if (runCatching {
                        history.record(binding, results, System.currentTimeMillis(), diagnostic.report(results, local))
                    }.isFailure) {
                    Toast.makeText(this@MainActivity, "Could not save the test results.", Toast.LENGTH_SHORT).show()
                }
                homeScreen?.let(::updateHomeScreen)
                syncHome()
            }
            lastCheckAt = SystemClock.elapsedRealtime()
            endRun()
        }
        running?.start()
    }

    private fun recordWifiChange(network: Network, next: WifiIdentity?) {
        val event = if (next == null) "Wi-Fi connection lost."
            else "Access point changed to ${diagnostics.accessPoint(next)}."
        val interrupted = checkingNetwork == network
        val snapshot = if (interrupted) results.toMutableMap() else
            Check.entries.associateWith { Result(Status.SKIPPED, event) }.toMutableMap()
        snapshot[Check.WIFI] = Result(Status.WARNING, event)
        snapshot.replaceAll { _, result ->
            if (result.status == Status.RUNNING || result.status == Status.READY) Result(Status.SKIPPED, event) else result
        }
        val previous = homeWifi
        val serverId = home.serverId
        if (previous != null && serverId != null && homeNetwork == network && (foreground || interrupted)) {
            val diagnostic = measurement ?: DiagnosticRun("Wi-Fi event",
                "Previous access point: ${diagnostics.accessPoint(previous)}")
            runCatching {
                history.record(HomeBinding(previous.ssid, serverId), snapshot, System.currentTimeMillis(),
                    diagnostic.report(snapshot, event = event), force = true)
            }.onFailure {
                Toast.makeText(this, "Could not save the Wi-Fi event.", Toast.LENGTH_SHORT).show()
            }
        }
        if (interrupted) {
            running?.cancel()
            snapshot.forEach(::update)
            endRun()
        }
        lastCheckAt = null
    }

    private fun endRun() {
        running = null
        checkingNetwork = null
        measurement = null
        checkNow.isEnabled = true
        settingsButton.isEnabled = true
        scheduleCheck()
    }

    private fun update(check: Check, result: Result) {
        results[check] = result
        rows[check]?.show(result)
    }

    override fun onDestroy() {
        settingsScreen?.close()
        scope.cancel()
        wifi.close()
        history.close()
        checks.close()
        super.onDestroy()
    }

    private inner class CheckRow(private val check: Check) {
        private val icon = ImageView(this@MainActivity)
        private val spinner = ProgressBar(this@MainActivity).apply {
            indeterminateTintList = ColorStateList.valueOf(MINT)
        }
        val view = line().apply {
            minimumHeight = dp(54)
            padding(15, 8)
            background = ripple(PANEL, 16)
            isFocusable = true
            addView(FrameLayout(this@MainActivity).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                addView(icon, FrameLayout.LayoutParams(dp(23), dp(23), Gravity.CENTER))
                addView(spinner, FrameLayout.LayoutParams(dp(21), dp(21), Gravity.CENTER))
            }, LinearLayout.LayoutParams(dp(25), dp(25)))
            addView(text(check.label, 17f).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(13) })
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_chevron)
                imageTintList = ColorStateList.valueOf(MUTED)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(18), dp(18)))
            setOnClickListener { showDetail(check) }
        }

        fun show(result: Result) {
            val (drawable, tint) = when (result.status) {
                Status.READY, Status.RUNNING -> R.drawable.ic_ready to MUTED
                Status.PASS -> R.drawable.ic_pass to MINT
                Status.FAIL -> R.drawable.ic_fail to RED
                Status.WARNING -> R.drawable.ic_warning to AMBER
                Status.SKIPPED -> R.drawable.ic_skip to MUTED
            }
            icon.setImageResource(drawable)
            icon.imageTintList = ColorStateList.valueOf(tint)
            icon.visibility = if (result.status == Status.RUNNING) View.GONE else View.VISIBLE
            spinner.visibility = if (result.status == Status.RUNNING) View.VISIBLE else View.GONE
            view.contentDescription = "${check.label}, ${result.status.label}"
        }
    }

    private fun showDetail(check: Check) {
        val result = results.getValue(check)
        val message = "${result.status.label}\n\n${result.detail}"
        val dialog = AlertDialog.Builder(this).setTitle(check.label)
            .setMessage(message)
            .setNeutralButton("Copy", null)
            .setPositiveButton("Close", null).show()
        dialog.findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText(check.label, "${check.label}\n\n$message"))
        }
    }
}

private const val BADGE_GREEN = 0xff35a85c.toInt()
private const val BADGE_RED = 0xffcf524c.toInt()
private const val WIFI_PERMISSION = 61
private const val HOME_SEARCHING = "Searching…"
