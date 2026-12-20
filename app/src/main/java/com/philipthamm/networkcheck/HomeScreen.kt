package com.philipthamm.networkcheck

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.ColorStateList
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.format.DateFormat
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal class HomeScreen(
    private val context: Activity,
    scan: () -> Unit,
    allow: () -> Unit,
    openPermissions: () -> Unit,
    back: () -> Unit,
) {
    private val configuration = context.text("", 15f)
    private val allowButton = Button(context).apply {
        setText(R.string.allow_precise_location)
        isAllCaps = false
        setOnClickListener { allow() }
    }
    private val backgroundStatus = context.text("", 14f, MUTED)
    private val backgroundPermission = Button(context).apply {
        text = "Open app permissions"
        isAllCaps = false
        setOnClickListener { openPermissions() }
    }
    private val backgroundToggle = Switch(context).apply {
        text = "Background checks"
        setTextColor(PAPER)
        minimumHeight = context.dp(48)
        setOnClickListener {
            BackgroundChecks.setEnabled(context, isChecked)
            updateBackground()
        }
    }
    private val history = context.column()
    private val search = EditText(context).apply {
        hint = "Search history"
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_ACTION_SEARCH
        setSingleLine()
        setTextColor(PAPER)
        setHintTextColor(MUTED)
        background = context.panel(PANEL, 12)
        padding(12, 8)
        minimumHeight = context.dp(48)
        setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_SEARCH) return@setOnEditorActionListener false
            context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(windowToken, 0)
            clearFocus()
            true
        }
    }
    private val statuses = listOf(Status.PASS, Status.FAIL, Status.WARNING, Status.SKIPPED)
    private val checkFilter = filter("Check type", listOf("All checks") + Check.entries.map { it.label })
    private val statusFilter = filter("Check status", listOf("Any status") + statuses.map { it.label })
    private var source: HomeServer? = null
    private var reports: List<HomeReport>? = null
    private var emptyMessage = "Server history is unavailable."
    private val dateFormat = SimpleDateFormat("MMM d, yyyy", Locale.ENGLISH)
    private val isoDate = SimpleDateFormat("yyyy-MM-dd", Locale.ENGLISH)
    private val timeFormat = SimpleDateFormat(if (DateFormat.is24HourFormat(context)) "HH:mm:ss" else "h:mm:ss a", Locale.ENGLISH)

    val view = context.column().apply {
        setBackgroundColor(BG)
        setPadding(context.dp(20), context.dp(16), context.dp(20), context.dp(14))
        isFocusableInTouchMode = true
        addView(context.line().apply {
            addView(context.iconButton(R.drawable.ic_back, "Back", back))
            addView(context.text("Home Service", 24f, bold = true).apply {
                setPadding(context.dp(14), 0, 0, 0)
                setAccessibilityHeading(true)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(context.iconButton(R.drawable.ic_search, "Scan home network", scan))
        })
        addView(ScrollView(context).apply {
            addView(context.column().apply {
                setPadding(0, context.dp(16), 0, 0)
                addView(context.column().apply {
                    padding(14, 12)
                    background = context.panel(PANEL, 16)
                    addView(configuration)
                    addView(allowButton)
                })
                addView(context.column().apply {
                    padding(14, 10)
                    background = context.panel(PANEL, 16)
                    addView(backgroundToggle, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                    addView(backgroundStatus)
                    addView(backgroundPermission)
                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    topMargin = context.dp(8)
                })
                addView(context.text("Recent checks · All users", 18f, bold = true).apply {
                    setPadding(0, context.dp(20), 0, context.dp(8))
                    setAccessibilityHeading(true)
                })
                addView(search)
                addView(context.line().apply {
                    setPadding(0, context.dp(5), 0, context.dp(8))
                    addView(checkFilter, LinearLayout.LayoutParams(0, context.dp(48), 1f))
                    addView(statusFilter, LinearLayout.LayoutParams(0, context.dp(48), 1f))
                })
                addView(history)
            })
        }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        requestFocus()
    }

    init {
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) = renderReports()
            override fun afterTextChanged(s: Editable) = Unit
        })
        val listener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, item: View?, position: Int, id: Long) = renderReports()
            override fun onNothingSelected(parent: AdapterView<*>) = Unit
        }
        checkFilter.onItemSelectedListener = listener
        statusFilter.onItemSelectedListener = listener
    }

    private fun filter(label: String, choices: List<String>) = Spinner(context).apply {
        contentDescription = label
        backgroundTintList = ColorStateList.valueOf(MUTED)
        adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item, choices).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
    }

    fun update(home: HomeConfiguration, identify: Boolean, queue: String?) {
        updateBackground()
        allowButton.visibility = if (identify) View.VISIBLE else View.GONE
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
            showEmpty(if (home.online) "This server does not support history." else "Server history is unavailable.")
        } else if (source?.id != home.server.id || source?.results != home.server.results) {
            showEmpty("Loading recent checks…")
        }
        source = home.server
    }

    private fun updateBackground() {
        val enabled = BackgroundChecks.enabled(context)
        val canIdentify = canIdentifyWifi(context)
        val allowed = BackgroundChecks.hasPermission(context)
        backgroundToggle.isChecked = enabled
        backgroundPermission.visibility = if (enabled && canIdentify && !allowed) View.VISIBLE else View.GONE
        backgroundStatus.text = when {
            !enabled -> "Background checks are off."
            !canIdentify -> "Allow precise location to identify Wi-Fi in the background."
            !allowed -> "Choose Location → Allow all the time in Android app permissions. NetworkCheck uses this access to identify Wi-Fi."
            else -> "Checks run about every 15 minutes on saved Wi-Fi networks. Android may delay them."
        }
    }

    fun showReports(next: List<HomeReport>?) {
        if (next.isNullOrEmpty()) {
            showEmpty(if (next == null) "Server history is unavailable." else "No checks have been logged yet.")
        } else if (reports != next) {
            reports = next
            renderReports()
        }
    }

    private fun showEmpty(message: String) {
        if (reports == null && emptyMessage == message && history.childCount > 0) return
        reports = null
        emptyMessage = message
        renderReports()
    }

    private fun renderReports() {
        history.removeAllViews()
        val available = reports
        if (available == null) {
            history.addView(context.text(emptyMessage, 14f, MUTED))
            return
        }
        val query = search.text.toString().trim()
        val check = Check.entries.getOrNull(checkFilter.selectedItemPosition - 1)
        val status = statuses.getOrNull(statusFilter.selectedItemPosition - 1)
        for (report in available) {
            val date = Date(report.checkedAt)
            val heading = "${dateFormat.format(date)} · ${timeFormat.format(date)}"
            if (!matchesHomeReport(report, check, status, query, "$heading ${isoDate.format(date)}")) continue
            history.addView(context.column().apply {
                padding(12, 8)
                background = context.panel(PANEL, 12)
                addView(context.text(heading, 14f, bold = true))
                addView(context.text("", 13f, MUTED).apply {
                    text = SpannableStringBuilder().apply {
                        for ((kind, result) in report.checks) {
                            if (check != null && kind != check) continue
                            if (isNotEmpty()) append(" · ")
                            append(kind.label).append(" ")
                            val tint = when (result) {
                                Status.PASS -> MINT
                                Status.FAIL -> RED
                                Status.WARNING -> AMBER
                                else -> MUTED
                            }
                            val start = length
                            append(result.label)
                            setSpan(ForegroundColorSpan(tint), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                    }
                })
                report.diagnostic?.let { diagnostic ->
                    addView(Button(context).apply {
                        text = "View diagnostics"
                        isAllCaps = false
                        setOnClickListener {
                            AlertDialog.Builder(context)
                                .setTitle(heading)
                                .setMessage(diagnostic)
                                .setNeutralButton("Copy") { _, _ ->
                                    context.getSystemService(ClipboardManager::class.java)
                                        .setPrimaryClip(ClipData.newPlainText("Network diagnostics", diagnostic))
                                }
                                .setPositiveButton("Close", null)
                                .show()
                        }
                    })
                }
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(6) })
        }
        if (history.childCount == 0) history.addView(context.text("No checks match.", 14f, MUTED))
    }
}

internal fun matchesHomeReport(report: HomeReport, check: Check?, status: Status?, query: String, timestamp: String): Boolean {
    if (status != null) {
        val matchesStatus = if (check == null) status in report.checks.values else report.checks[check] == status
        if (!matchesStatus) return false
    }
    if (timestamp.contains(query, ignoreCase = true) || report.diagnostic?.contains(query, ignoreCase = true) == true) return true
    return report.checks.any { (kind, result) ->
        (check == null || kind == check) && "${kind.label} ${result.label}".contains(query, ignoreCase = true)
    }
}
