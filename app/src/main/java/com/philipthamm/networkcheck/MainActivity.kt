package com.philipthamm.networkcheck

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.net.ConnectivityManager
import android.net.Network
import android.net.nsd.NsdManager
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val results = Check.entries.associateWith {
        Result(Status.READY, "Noch keine Prüfung.")
    }.toMutableMap()

    private lateinit var connectivity: ConnectivityManager
    private lateinit var wifi: Wifi
    private lateinit var discovery: Discovery
    private lateinit var checks: Checks
    private lateinit var store: SettingsStore
    private lateinit var checkNow: Button
    private lateinit var settingsButton: View
    private var settings = Settings()
    private var settingsScreen: SettingsScreen? = null
    private val back = android.window.OnBackInvokedCallback { showMain() }
    private var checkingNetwork: Network? = null
    private var running: Job? = null
    private val rows = mutableMapOf<Check, CheckRow>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        connectivity = getSystemService(ConnectivityManager::class.java)
        discovery = Discovery(getSystemService(NsdManager::class.java), mainExecutor)
        checks = Checks(discovery, mainExecutor)
        store = SettingsStore(this)
        settings = runCatching { store.load() }.getOrElse {
            Toast.makeText(this, "Einstellungen konnten nicht gelesen werden.", Toast.LENGTH_LONG).show()
            Settings()
        }
        wifi = Wifi(connectivity) { network ->
            settingsScreen?.networkLost(network)
            if (checkingNetwork == network) stopForWifiChange()
        }
        showMain()
        AppUpdates.schedule(this)
        if (intent.getBooleanExtra(AppUpdates.OPEN_UPDATE, false)) AppUpdates.show(this)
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
            settingsButton = iconButton(R.drawable.ic_settings, "Einstellungen", ::showSettings)
            addView(settingsButton)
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
        setContentView(root)
    }

    private fun showSettings() {
        if (running != null) return
        val screen = SettingsScreen(this, scope, wifi, discovery, settings, ::saveSettings, ::showMain)
        settingsScreen = screen
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
        setContentView(screen.view)
    }

    private fun saveSettings(next: Settings): Boolean = try {
        store.save(next)
        settings = next
        update(Check.HOME, Result(Status.READY, "Noch keine Prüfung."))
        update(Check.DNS, Result(Status.READY, "Noch keine Prüfung."))
        update(Check.DNS_V6, Result(Status.READY, "Noch keine Prüfung."))
        true
    } catch (_: Exception) {
        Toast.makeText(this, "Einstellungen konnten nicht gespeichert werden.", Toast.LENGTH_LONG).show()
        false
    }

    private fun startChecks() {
        if (running != null) return
        val network = wifi.current()
        if (network == null) {
            update(Check.WIFI, Result(Status.FAIL, "Kein WLAN verbunden."))
            Check.entries.filter { it != Check.WIFI }.forEach {
                update(it, Result(Status.SKIPPED, "Kein WLAN verbunden."))
            }
            return
        }

        checkingNetwork = network
        val defaultWifi = connectivity.activeNetwork == network
        val wifiDetail = if (defaultWifi) "WLAN ist verbunden und das Android-Standardnetz."
            else "Prüfung über WLAN. Android verwendet ein anderes Standardnetz."
        update(Check.WIFI, Result(Status.PASS, wifiDetail))
        Check.entries.filter { it != Check.WIFI }.forEach { update(it, Result(Status.RUNNING, "Prüfung läuft.")) }
        checkNow.isEnabled = false
        settingsButton.isEnabled = false
        val link = connectivity.getLinkProperties(network)
        running = scope.launch(start = CoroutineStart.LAZY) {
            withTimeoutOrNull(RUN_TIMEOUT_MS) { checks.run(network, link, settings, ::update) }
            Check.entries.filter { results.getValue(it).status == Status.RUNNING }.forEach {
                update(it, Result(Status.FAIL, "Zeitlimit erreicht."))
            }
            endRun()
        }
        running?.start()
    }

    private fun stopForWifiChange() {
        running?.cancel()
        update(Check.WIFI, Result(Status.WARNING, "WLAN-Verbindung verloren oder gewechselt."))
        Check.entries.filter { it != Check.WIFI }.forEach {
            update(it, Result(Status.SKIPPED, "WLAN-Verbindung während der Prüfung gewechselt."))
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
            .setPositiveButton("Schließen", null).show()
    }
}
