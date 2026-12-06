package com.philipthamm.networkcheck

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

internal class SettingsStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "settings.json"))

    fun load(): Settings {
        val raw = try {
            file.readFully()
        } catch (_: FileNotFoundException) {
            return Settings()
        }
        val json = JSONObject(raw.toString(Charsets.UTF_8))
        val services = json.getJSONArray("services")
        return Settings(
            json.getString("dnsName"),
            List(services.length()) { index ->
                val item = services.getJSONObject(index)
                val endpoint = when (item.getString("mode")) {
                    "tcp" -> tcpEndpoint(item.getString("host"), item.getInt("port").toString())
                    "http" -> httpEndpoint(item.getString("url"))
                    "mdns" -> advertisedType(item.getString("type"))?.let {
                        Endpoint.Advertised(item.getString("name"), it)
                    }
                    else -> null
                }
                HomeService(item.getString("label"), requireNotNull(endpoint))
            }
        )
    }

    fun save(settings: Settings) {
        val services = JSONArray()
        for (service in settings.services) {
            val item = JSONObject().put("label", service.label)
            when (val endpoint = service.endpoint) {
                is Endpoint.Tcp -> item.put("mode", "tcp").put("host", endpoint.host)
                    .put("port", endpoint.port)
                is Endpoint.Http -> item.put("mode", "http").put("url", endpoint.url.toString())
                is Endpoint.Advertised -> item.put("mode", "mdns").put("name", endpoint.name)
                    .put("type", endpoint.type)
            }
            services.put(item)
        }

        val data = JSONObject().put("dnsName", settings.dnsName).put("services", services)
        val output = file.startWrite()
        try {
            output.write(data.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(output)
        } catch (failure: Exception) {
            file.failWrite(output)
            throw failure
        }
    }
}
