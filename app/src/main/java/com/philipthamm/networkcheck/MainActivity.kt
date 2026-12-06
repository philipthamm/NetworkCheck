package com.philipthamm.networkcheck

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.net.nsd.NsdManager
import android.os.Bundle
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
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
    private lateinit var checkNow: Button
    private lateinit var settingsButton: View
    private lateinit var homeButton: View
    private lateinit var homeDot: View
    private lateinit var githubButton: View
    private lateinit var updateDot: View
    private var homeDialog: AlertDialog? = null
    private val updateListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> showUpdateDot() }
    private var localSettings = Settings()
    private var home = HomeConfiguration(status = "No server found")
    private val effectiveSettings get() = home.settings ?: localSettings
    private var homeNetwork: Network? = null
    private var homeRefresh: Job? = null
    private var foreground = false
    private var settingsScreen: SettingsScreen? = null
    private val back = android.window.OnBackInvokedCallback { showMain() }
    private var checkingNetwork: Network? = null
    private var running: Job? = null
    private val rows = mutableMapOf<Check, CheckRow>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        connectivity = getSystemService(ConnectivityManager::class.java)
        discovery = Discovery(getSystemService(NsdManager::class.java), mainExecutor)
        homeSource = HomeConfigurationSource(discovery)
        checks = Checks(discovery, mainExecutor)
        store = SettingsStore(this)
        localSettings = runCatching { store.load() }.getOrElse {
            Toast.makeText(this, "Could not read settings.", Toast.LENGTH_LONG).show()
            Settings()
        }
        wifi = Wifi(connectivity, ::wifiChanged) { network ->
            settingsScreen?.networkLost(network)
            if (checkingNetwork == network) stopForWifiChange()
            wifiChanged()
        }
        showMain()
        AppUpdates.schedule(this)
        if (intent.getBooleanExtra(AppUpdates.OPEN_UPDATE, false)) AppUpdates.show(this)
    }

    override fun onStart() {
        super.onStart()
        foreground = true
        refreshHome()
        AppUpdates.prefs(this).registerOnSharedPreferenceChangeListener(updateListener)
        showUpdateDot()
    }

    override fun onStop() {
        foreground = false
        homeRefresh?.cancel()
        AppUpdates.prefs(this).unregisterOnSharedPreferenceChangeListener(updateListener)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        val requestedPermission = AppUpdates.prefs(this).getString("action", null) == "permission"
        AppUpdates.request(this, force = requestedPermission && packageManager.canRequestPackageInstalls())
    }

    private fun showMain() {
        if (settingsScreen != null) {
            settingsScreen?.close()
            settingsScreen = null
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
            homeButton = addHeaderButton(R.drawable.ic_home_service, "Home configuration", homeDot, ::showHomeDialog)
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
        homeDot.background = panel(if (home.settings == null) BADGE_RED else BADGE_GREEN, 5)
        homeButton.contentDescription = "Home configuration, ${home.status}"
        homeDialog?.setMessage(home.status)
    }

    private fun showHomeDialog() {
        val dialog = AlertDialog.Builder(this).setTitle("Home configuration")
            .setMessage(home.status)
            .setNeutralButton("Scan", null)
            .setPositiveButton("Close", null)
            .show()
        homeDialog = dialog
        dialog.setOnDismissListener { homeDialog = null }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { refreshHome() }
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
        if (homeNetwork != wifi.current()) refreshHome()
    }

    private fun refreshHome() {
        homeRefresh?.cancel()
        val network = wifi.current()
        val networkChanged = homeNetwork != network
        homeNetwork = network
        if (network == null) {
            showHomeConfiguration(HomeConfiguration(status = "No Wi-Fi connection"))
            return
        }
        val cached = if (networkChanged) null else home.settings
        if (!foreground) {
            if (networkChanged) showHomeConfiguration(HomeConfiguration(status = "No server found"))
            return
        }
        showHomeConfiguration(HomeConfiguration(cached, "Searching…"))
        homeRefresh = scope.launch {
            while (true) {
                val found = homeSource.find(network) { connectivity.getLinkProperties(network) }
                if (wifi.current() != network) {
                    refreshHome()
                    return@launch
                }
                showHomeConfiguration(found)
                delay(30_000)
            }
        }
    }

    private fun showHomeConfiguration(next: HomeConfiguration) {
        if (home == next) return
        val previous = effectiveSettings
        home = next
        showHomeDot()
        settingsScreen?.showConfiguration(effectiveSettings, next)
        if (running == null && previous != effectiveSettings) clearConfigurationResults()
    }

    private fun showSettings() {
        if (running != null) return
        val screen = SettingsScreen(
            this, scope, wifi, discovery, effectiveSettings, home, ::refreshHome, ::saveSettings, ::showMain,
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

    private fun startChecks() {
        if (running != null) return
        val network = wifi.current()
        if (network == null) {
            update(Check.WIFI, Result(Status.FAIL, "No Wi-Fi connection."))
            Check.entries.filter { it != Check.WIFI }.forEach {
                update(it, Result(Status.SKIPPED, "No Wi-Fi connection."))
            }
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
        val snapshot = effectiveSettings
        running = scope.launch(start = CoroutineStart.LAZY) {
            withTimeoutOrNull(RUN_TIMEOUT_MS) { checks.run(network, link, snapshot, ::update) }
            Check.entries.filter { results.getValue(it).status == Status.RUNNING }.forEach {
                update(it, Result(Status.FAIL, "Timed out."))
            }
            if (snapshot != effectiveSettings) clearConfigurationResults()
            endRun()
        }
        running?.start()
    }

    private fun stopForWifiChange() {
        running?.cancel()
        update(Check.WIFI, Result(Status.WARNING, "The Wi-Fi connection was lost or changed."))
        Check.entries.filter { it != Check.WIFI }.forEach {
            update(it, Result(Status.SKIPPED, "The Wi-Fi connection changed during the check."))
        }
        endRun()
    }

    private fun endRun() {
        running = null
        checkingNetwork = null
        checkNow.isEnabled = true
        settingsButton.isEnabled = true
    }

    private fun update(check: Check, result: Result) {
        results[check] = result
        rows[check]?.show(result)
    }

    override fun onDestroy() {
        homeDialog?.dismiss()
        settingsScreen?.close()
        scope.cancel()
        wifi.close()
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
        AlertDialog.Builder(this).setTitle(check.label)
            .setMessage("${result.status.label}\n\n${result.detail}")
            .setPositiveButton("Close", null).show()
    }
}

private const val BADGE_GREEN = 0xff35a85c.toInt()
private const val BADGE_RED = 0xffcf524c.toInt()
