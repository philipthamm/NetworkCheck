package com.philipthamm.networkcheck

import android.app.Activity
import android.app.AlertDialog
import android.net.Network
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class SettingsScreen(
    private val context: Activity,
    private val scope: CoroutineScope,
    private val wifi: Wifi,
    private val discovery: Discovery,
    private var settings: Settings,
    private var home: HomeConfiguration,
    private val scanHome: () -> Unit,
    private val save: (Settings) -> Boolean,
    back: () -> Unit,
) : AutoCloseable {
    private val content = context.column()
    private val homeCard = context.line()
    private var search: Job? = null
    private var searchNetwork: Network? = null
    private var dialog: AlertDialog? = null

    val view = context.column().apply {
        setBackgroundColor(BG)
        setPadding(context.dp(20), context.dp(16), context.dp(20), context.dp(14))
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        addView(context.line().apply {
            addView(context.iconButton(R.drawable.ic_back, "Back", back))
            addView(context.text("Settings", 24f, bold = true).apply {
                setPadding(context.dp(14), 0, 0, 0)
                setAccessibilityHeading(true)
            })
        })
        addView(ScrollView(context).apply { addView(content) })
    }

    init {
        render()
    }

    private fun render() {
        content.removeAllViews()
        content.padding(0, 18)
        updateHomeCard()
        content.addView(homeCard, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = context.dp(8) })
        val managed = home.settings != null
        content.addView(card("DNS test hostname", settings.dnsName, action = if (managed) null else ::editDns))
        content.addView(card("App updates", BuildConfig.VERSION_NAME) { AppUpdates.show(context) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = context.dp(8) })

        content.addView(context.line().apply {
            setPadding(0, context.dp(22), 0, context.dp(10))
            addView(context.text("Home services", 20f, bold = true).apply {
                setAccessibilityHeading(true)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (!managed) {
                addView(context.iconButton(R.drawable.ic_search, "Find mDNS services", ::chooseType))
                addView(context.iconButton(R.drawable.ic_add, "Add service") { editService(null) }
                    .apply { (layoutParams as LinearLayout.LayoutParams).marginStart = context.dp(8) })
            }
        })
        if (settings.services.isEmpty()) {
            content.addView(context.text("No services configured.", 15f, MUTED).apply {
                padding(4, 8)
            })
        }

        settings.services.forEachIndexed { index, service ->
            content.addView(card(service.label, service.endpoint.summary,
                action = if (managed) null else { { editService(index) } }),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = context.dp(8) })
        }
    }

    fun showConfiguration(next: Settings, source: HomeConfiguration) {
        val configurationChanged = settings != next || (home.settings == null) != (source.settings == null)
        settings = next
        home = source
        if (configurationChanged) {
            search?.cancel()
            searchNetwork = null
            dialog?.dismiss()
            render()
        } else {
            updateHomeCard()
        }
    }

    private fun updateHomeCard() {
        homeCard.removeAllViews()
        homeCard.addView(card("Home configuration", home.status, R.drawable.ic_search, "Scan home network",
            scanHome), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun card(
        title: String, subtitle: String, icon: Int = R.drawable.ic_edit, hint: String = "Edit",
        action: (() -> Unit)?,
    ) = context.line().apply {
        padding(15, 11)
        background = if (action == null) context.panel(PANEL, 16) else context.ripple(PANEL, 16)
        minimumHeight = context.dp(64)
        isFocusable = true
        contentDescription = if (action == null) "$title, $subtitle" else "$title, $subtitle, $hint"
        addView(context.column().apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(context.text(title, 16f, bold = true))
            addView(context.text(subtitle, 14f, MUTED))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (action != null) {
            addView(android.widget.ImageView(context).apply {
                setImageResource(icon)
                setColorFilter(MINT)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(context.dp(21), context.dp(21)))
            setOnClickListener { action() }
        }
    }

    private fun editDns() {
        val value = field("Hostname", settings.dnsName, InputType.TYPE_TEXT_VARIATION_URI)
        form("DNS test hostname", fields(value)) {
            val name = dnsName(value.text.toString())
            if (name == null) {
                value.error = "Enter a valid hostname."
                false
            } else {
                applySettings(settings.copy(dnsName = name))
            }
        }
    }

    private fun editService(index: Int?) {
        val original = index?.let { settings.services[it] }
        val originalEndpoint = original?.endpoint
        val label = field("Name", original?.label.orEmpty())
        val advertised = originalEndpoint as? Endpoint.Advertised
        val selected = if (originalEndpoint is Endpoint.Http) 1 else 0
        val mode = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, listOf("TCP", "HTTP(S)"))
            setSelection(selected)
            contentDescription = "Check method"
        }
        val host = field("Host or IP address", (originalEndpoint as? Endpoint.Tcp)?.host.orEmpty(),
            InputType.TYPE_TEXT_VARIATION_URI)
        val port = field("Port", (originalEndpoint as? Endpoint.Tcp)?.port?.toString().orEmpty(),
            InputType.TYPE_CLASS_NUMBER)
        val url = field("HTTP(S) URL", (originalEndpoint as? Endpoint.Http)?.summary.orEmpty(),
            InputType.TYPE_TEXT_VARIATION_URI)
        fun showMode(position: Int) {
            host.visibility = if (position == 0) View.VISIBLE else View.GONE
            port.visibility = host.visibility
            url.visibility = if (position == 1) View.VISIBLE else View.GONE
        }
        showMode(selected)
        mode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) =
                showMode(position)

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        val inputs = if (advertised == null) fields(label, mode, host, port, url)
            else fields(label, context.text(advertised.summary, 14f, MUTED))
        form(if (index == null) "Add service" else "Edit service", inputs,
            delete = index?.let { { confirmDelete(it) } }) {
            val name = label.text.toString().trim()
            if (name.isBlank()) {
                label.error = "Enter a name."
                return@form false
            }
            val endpoint = advertised ?: if (mode.selectedItemPosition == 0) {
                tcpEndpoint(host.text.toString(), port.text.toString()).also {
                    if (it == null) port.error = "Enter a valid host and a port from 1 to 65535."
                }
            } else {
                httpEndpoint(url.text.toString()).also {
                    if (it == null) url.error = "Enter an HTTP(S) URL without credentials, a query, or a fragment."
                }
            }
            if (endpoint == null) return@form false
            val list = settings.services.toMutableList()
            val service = HomeService(name, endpoint)
            if (index == null) list.add(service) else list[index] = service
            applySettings(settings.copy(services = list))
        }
    }

    private fun confirmDelete(index: Int) {
        open(AlertDialog.Builder(context).setTitle("Delete service?")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                applySettings(settings.copy(services = settings.services.toMutableList().apply {
                    removeAt(index)
                }))
            })
    }

    private fun chooseType() {
        if (wifi.current() == null) {
            notify("No Wi-Fi connection.")
            return
        }
        if (!discovery.available) {
            notify("mDNS is unavailable on this device.")
            return
        }
        val types = arrayOf("_http._tcp", "_https._tcp", "_ipp._tcp", "_ipps._tcp", "Custom TCP service type")
        open(AlertDialog.Builder(context).setTitle("mDNS service type")
            .setItems(types) { _, selected ->
                if (selected < types.lastIndex) {
                    discover(types[selected])
                } else {
                    val type = field("e.g. _http._tcp")
                    form("Custom TCP service type", fields(type), positive = "Search") {
                        val validated = advertisedType(type.text.toString())
                        if (validated == null) {
                            type.error = "Enter a service type in the form _name._tcp."
                            false
                        } else {
                            discover(validated)
                            true
                        }
                    }
                }
            }.setNegativeButton("Cancel", null))
    }

    private fun discover(type: String) {
        val network = wifi.current() ?: return notify("No Wi-Fi connection.")
        search?.cancel()
        searchNetwork = network
        val progress = open(AlertDialog.Builder(context).setTitle("Find mDNS services")
            .setView(fields(ProgressBar(context).apply {
                contentDescription = "Searching for mDNS services"
            })).setNegativeButton("Cancel", null))
        progress.setOnDismissListener {
            if (dialog == progress) {
                search?.cancel()
                searchNetwork = null
                dialog = null
            }
        }
        search = scope.launch {
            val found = try {
                discovery.find(network, type)
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                dialog = null
                progress.dismiss()
                searchNetwork = null
                notify("mDNS search failed.")
                return@launch
            }
            dialog = null
            progress.dismiss()
            searchNetwork = null
            if (found.isEmpty()) {
                open(AlertDialog.Builder(context).setTitle("Find mDNS services")
                    .setMessage("No services of type $type found.")
                    .setPositiveButton("Close", null))
                return@launch
            }
            open(AlertDialog.Builder(context).setTitle("Select service")
                .setItems(found.map { it.name }.toTypedArray()) { _, index ->
                    val endpoint = found[index]
                    if (settings.services.any { it.endpoint == endpoint }) {
                        notify("This service is already configured.")
                    } else {
                        applySettings(settings.copy(
                            services = settings.services + HomeService(endpoint.name, endpoint)
                        ))
                    }
                }.setNegativeButton("Cancel", null))
        }
    }

    fun networkLost(network: Network) {
        if (searchNetwork != network) return
        search?.cancel()
        searchNetwork = null
        dialog?.dismiss()
        notify("The Wi-Fi connection changed.")
    }

    private fun field(hint: String, value: String = "", variation: Int = 0) = EditText(context).apply {
        setHint(hint)
        setText(value)
        inputType = if (variation == InputType.TYPE_CLASS_NUMBER) variation
            else InputType.TYPE_CLASS_TEXT or variation
        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        setSingleLine()
    }

    private fun fields(vararg views: View) = ScrollView(context).apply {
        addView(context.column().apply {
            padding(22, 8)
            views.forEach { addView(it) }
        })
    }

    private fun form(
        title: String, input: View, positive: String = "Save",
        delete: (() -> Unit)? = null, commit: () -> Boolean,
    ) {
        val builder = AlertDialog.Builder(context).setTitle(title).setView(input)
            .setNegativeButton("Cancel", null).setPositiveButton(positive, null)
        if (delete != null) builder.setNeutralButton("Delete") { _, _ -> delete() }
        val form = open(builder)
        form.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (commit()) form.dismiss()
        }
    }

    private fun open(builder: AlertDialog.Builder): AlertDialog = builder.show().also {
        dialog?.dismiss()
        dialog = it
        it.setOnDismissListener { if (dialog == it) dialog = null }
    }

    private fun applySettings(next: Settings): Boolean {
        if (!save(next)) return false
        settings = next
        render()
        return true
    }

    private fun notify(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    override fun close() {
        search?.cancel()
        searchNetwork = null
        dialog?.dismiss()
    }
}
