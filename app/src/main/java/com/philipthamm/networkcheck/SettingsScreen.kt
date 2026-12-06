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
    private val save: (Settings) -> Boolean,
    back: () -> Unit,
) : AutoCloseable {
    private val content = context.column()
    private var search: Job? = null
    private var searchNetwork: Network? = null
    private var dialog: AlertDialog? = null

    val view = context.column().apply {
        setBackgroundColor(BG)
        setPadding(context.dp(20), context.dp(16), context.dp(20), context.dp(14))
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        addView(context.line().apply {
            addView(context.iconButton(R.drawable.ic_back, "Zurück", back))
            addView(context.text("Einstellungen", 24f, bold = true).apply {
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
        content.addView(card("DNS-Prüfhostname", settings.dnsName, ::editDns))
        content.addView(card("App-Updates", BuildConfig.VERSION_NAME) { AppUpdates.show(context) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = context.dp(8) })

        content.addView(context.line().apply {
            setPadding(0, context.dp(22), 0, context.dp(10))
            addView(context.text("Heimdienste", 20f, bold = true).apply {
                setAccessibilityHeading(true)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(context.iconButton(R.drawable.ic_search, "mDNS-Suche", ::chooseType))
            addView(context.iconButton(R.drawable.ic_add, "Dienst hinzufügen") { editService(null) }
                .apply { (layoutParams as LinearLayout.LayoutParams).marginStart = context.dp(8) })
        })
        if (settings.services.isEmpty()) {
            content.addView(context.text("Keine Dienste eingerichtet.", 15f, MUTED).apply {
                padding(4, 8)
            })
        }

        settings.services.forEachIndexed { index, service ->
            content.addView(card(service.label, service.endpoint.summary) { editService(index) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = context.dp(8) })
        }
    }

    private fun card(title: String, subtitle: String, action: () -> Unit) = context.line().apply {
        padding(15, 11)
        background = context.ripple(PANEL, 16)
        minimumHeight = context.dp(64)
        isFocusable = true
        contentDescription = "$title, $subtitle, Bearbeiten"
        addView(context.column().apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(context.text(title, 16f, bold = true))
            addView(context.text(subtitle, 14f, MUTED))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(android.widget.ImageView(context).apply {
            setImageResource(R.drawable.ic_edit)
            setColorFilter(MINT)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(context.dp(21), context.dp(21)))
        setOnClickListener { action() }
    }

    private fun editDns() {
        val value = field("Hostname", settings.dnsName, InputType.TYPE_TEXT_VARIATION_URI)
        form("DNS-Prüfhostname", fields(value)) {
            val name = dnsName(value.text.toString())
            if (name == null) {
                value.error = "Gültigen Hostnamen eingeben."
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
            contentDescription = "Prüfmethode"
        }
        val host = field("Host oder IP", (originalEndpoint as? Endpoint.Tcp)?.host.orEmpty(),
            InputType.TYPE_TEXT_VARIATION_URI)
        val port = field("Port", (originalEndpoint as? Endpoint.Tcp)?.port?.toString().orEmpty(),
            InputType.TYPE_CLASS_NUMBER)
        val url = field("HTTP(S)-URL", (originalEndpoint as? Endpoint.Http)?.summary.orEmpty(),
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
        form(if (index == null) "Dienst hinzufügen" else "Dienst bearbeiten", inputs,
            delete = index?.let { { confirmDelete(it) } }) {
            val name = label.text.toString().trim()
            if (name.isBlank()) {
                label.error = "Namen eingeben."
                return@form false
            }
            val endpoint = advertised ?: if (mode.selectedItemPosition == 0) {
                tcpEndpoint(host.text.toString(), port.text.toString()).also {
                    if (it == null) port.error = "Gültigen Host und Port von 1 bis 65535 eingeben."
                }
            } else {
                httpEndpoint(url.text.toString()).also {
                    if (it == null) url.error = "HTTP(S)-URL ohne Anmeldung, Query oder Fragment eingeben."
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
        open(AlertDialog.Builder(context).setTitle("Dienst löschen?")
            .setNegativeButton("Abbrechen", null)
            .setPositiveButton("Löschen") { _, _ ->
                applySettings(settings.copy(services = settings.services.toMutableList().apply {
                    removeAt(index)
                }))
            })
    }

    private fun chooseType() {
        if (wifi.current() == null) {
            notify("Kein WLAN verbunden.")
            return
        }
        if (!discovery.available) {
            notify("mDNS ist auf diesem Gerät nicht verfügbar.")
            return
        }
        val types = arrayOf("_http._tcp", "_https._tcp", "_ipp._tcp", "_ipps._tcp", "Eigener TCP-Diensttyp")
        open(AlertDialog.Builder(context).setTitle("mDNS-Diensttyp")
            .setItems(types) { _, selected ->
                if (selected < types.lastIndex) {
                    discover(types[selected])
                } else {
                    val type = field("z. B. _http._tcp")
                    form("Eigener TCP-Diensttyp", fields(type), positive = "Suchen") {
                        val validated = advertisedType(type.text.toString())
                        if (validated == null) {
                            type.error = "Diensttyp im Format _name._tcp eingeben."
                            false
                        } else {
                            discover(validated)
                            true
                        }
                    }
                }
            }.setNegativeButton("Abbrechen", null))
    }

    private fun discover(type: String) {
        val network = wifi.current() ?: return notify("Kein WLAN verbunden.")
        search?.cancel()
        searchNetwork = network
        val progress = open(AlertDialog.Builder(context).setTitle("mDNS-Suche")
            .setView(fields(ProgressBar(context).apply {
                contentDescription = "mDNS-Suche läuft"
            })).setNegativeButton("Abbrechen", null))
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
                notify("mDNS-Suche fehlgeschlagen.")
                return@launch
            }
            dialog = null
            progress.dismiss()
            searchNetwork = null
            if (found.isEmpty()) {
                open(AlertDialog.Builder(context).setTitle("mDNS-Suche")
                    .setMessage("Keine Dienste vom Typ $type gefunden.")
                    .setPositiveButton("Schließen", null))
                return@launch
            }
            open(AlertDialog.Builder(context).setTitle("Dienst auswählen")
                .setItems(found.map { it.name }.toTypedArray()) { _, index ->
                    val endpoint = found[index]
                    if (settings.services.any { it.endpoint == endpoint }) {
                        notify("Dieser Dienst ist bereits eingerichtet.")
                    } else {
                        applySettings(settings.copy(
                            services = settings.services + HomeService(endpoint.name, endpoint)
                        ))
                    }
                }.setNegativeButton("Abbrechen", null))
        }
    }

    fun networkLost(network: Network) {
        if (searchNetwork != network) return
        search?.cancel()
        searchNetwork = null
        dialog?.dismiss()
        notify("WLAN-Verbindung gewechselt.")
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
        title: String, input: View, positive: String = "Speichern",
        delete: (() -> Unit)? = null, commit: () -> Boolean,
    ) {
        val builder = AlertDialog.Builder(context).setTitle(title).setView(input)
            .setNegativeButton("Abbrechen", null).setPositiveButton(positive, null)
        if (delete != null) builder.setNeutralButton("Löschen") { _, _ -> delete() }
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
