package com.philipthamm.networkcheck

import android.app.Activity
import android.app.AlertDialog
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.format.DateFormat
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal class HomeDialog(
    private val context: Activity,
    scan: () -> Unit,
    allow: () -> Unit,
    closed: () -> Unit,
) {
    private val configuration = context.text("", 15f)
    private val history = context.column()
    private var source: HomeServer? = null
    private var displayedReports: List<HomeReport>? = null
    private val dialog = AlertDialog.Builder(context)
        .setTitle("Home configuration")
        .setView(ScrollView(context).apply {
            addView(context.column().apply {
                padding(24, 10)
                addView(configuration)
                addView(context.text("Recent checks · All users", 16f, bold = true).apply {
                    setPadding(0, context.dp(20), 0, context.dp(6))
                    setAccessibilityHeading(true)
                })
                addView(history)
            })
        })
        .setNeutralButton("Scan", null)
        .setNegativeButton("Allow", null)
        .setPositiveButton("Close", null)
        .show()

    init {
        dialog.setOnDismissListener { closed() }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { scan() }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { allow() }
    }

    fun update(home: HomeConfiguration, identify: Boolean, queue: String?) {
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).visibility = if (identify) View.VISIBLE else View.GONE
        configuration.text = buildString {
            append(home.status)
            home.settings?.let { settings ->
                append("\n\nDNS test hostname: ").append(settings.dnsName)
                if (settings.services.isEmpty()) append("\nNo services configured.")
                for (service in settings.services) {
                    append("\n").append(service.label).append(" · ").append(service.endpoint.summary)
                }
            }
            if (identify) append("\n\nAllow precise location to remember this Wi-Fi and sync results.")
            if (queue != null) append("\n\n").append(queue)
        }
        if (home.server == null) {
            showMessage(if (home.online) "This server does not support history." else "Server history is unavailable.")
        } else if (source?.id != home.server.id || source?.results != home.server.results) {
            showMessage("Loading recent checks…")
        }
        source = home.server
    }

    fun showReports(reports: List<HomeReport>?) {
        if (reports.isNullOrEmpty()) {
            showMessage(if (reports == null) "Server history is unavailable." else "No checks have been logged yet.")
            return
        }
        if (displayedReports == reports) return
        displayedReports = reports
        history.removeAllViews()
        val dateFormat = SimpleDateFormat("MMM d, yyyy", Locale.ENGLISH)
        val timeFormat = SimpleDateFormat(if (DateFormat.is24HourFormat(context)) "HH:mm" else "h:mm a", Locale.ENGLISH)
        for (report in reports) {
            val date = Date(report.checkedAt)
            history.addView(context.column().apply {
                padding(12, 8)
                background = context.panel(PANEL, 12)
                addView(context.text("${dateFormat.format(date)} · ${timeFormat.format(date)}", 14f, bold = true))
                addView(context.text("", 13f, MUTED).apply {
                    text = SpannableStringBuilder().apply {
                        for ((check, status) in report.checks) {
                            if (isNotEmpty()) append(" · ")
                            append(check.label).append(" ")
                            val tint = when (status) {
                                Status.PASS -> MINT
                                Status.FAIL -> RED
                                Status.WARNING -> AMBER
                                else -> MUTED
                            }
                            val start = length
                            append(status.label)
                            setSpan(ForegroundColorSpan(tint), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                    }
                })
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(6) })
        }
    }

    private fun showMessage(message: String) {
        displayedReports = null
        history.removeAllViews()
        history.addView(context.text(message, 14f, MUTED))
    }

    fun dismiss() = dialog.dismiss()
}
