package com.philipthamm.networkcheck

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.net.URI
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal data class HomeBinding(val ssid: String, val serverId: String) {
    val arguments get() = arrayOf(ssid, serverId)
}

internal data class PendingReport(val id: String, val data: JSONObject)

internal const val CHECK_INTERVAL_MS = 5 * 60 * 1000L

internal fun shouldRecord(now: Long, lastTime: Long, statuses: String, lastStatuses: String): Boolean =
    statuses != lastStatuses || now < lastTime || now - lastTime >= CHECK_INTERVAL_MS

internal class HomeHistory(context: Context) : SQLiteOpenHelper(
    context, File(context.noBackupFilesDir, "home-history.db").absolutePath, null, 2,
) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE networks (ssid TEXT NOT NULL, ap TEXT NOT NULL, server TEXT NOT NULL, endpoint TEXT, PRIMARY KEY (ssid, ap))")
        db.execSQL("CREATE TABLE configs (ssid TEXT NOT NULL, server TEXT NOT NULL, document TEXT NOT NULL, PRIMARY KEY (ssid, server))")
        db.execSQL("CREATE TABLE last_report (ssid TEXT NOT NULL, server TEXT NOT NULL, checked_at INTEGER NOT NULL, statuses TEXT NOT NULL, PRIMARY KEY (ssid, server))")
        db.execSQL("CREATE TABLE pending (id TEXT UNIQUE NOT NULL, ssid TEXT NOT NULL, server TEXT NOT NULL, document TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) db.execSQL("ALTER TABLE networks ADD COLUMN endpoint TEXT")
    }

    fun remember(wifi: WifiIdentity, server: HomeServer) = transaction { db ->
        db.execSQL("INSERT OR REPLACE INTO networks (ssid, ap, server, endpoint) VALUES (?, ?, ?, ?)",
            arrayOf(wifi.ssid, wifi.accessPoint, server.id, server.results.toString()))
        db.execSQL("INSERT OR REPLACE INTO configs VALUES (?, ?, ?)", arrayOf(wifi.ssid, server.id, server.document))
    }

    fun cached(wifi: WifiIdentity): HomeConfiguration? = readableDatabase.rawQuery(
        "SELECT networks.server, configs.document, networks.endpoint FROM networks JOIN configs USING (ssid, server) WHERE ssid=? AND ap=?",
        arrayOf(wifi.ssid, wifi.accessPoint),
    ).use { cursor ->
        if (!cursor.moveToFirst()) null else HomeConfiguration(
            settings = parseHomeConfiguration(cursor.getString(1)),
            status = "Using saved server settings",
            serverId = cursor.getString(0),
            rememberedEndpoint = cursor.getString(2)?.let { URI.create(it) },
        )
    }

    fun record(home: HomeBinding, results: Map<Check, Result>, now: Long, diagnostic: String, force: Boolean = false) = transaction { db ->
        val statuses = Check.entries.joinToString(",") { results.getValue(it).status.name }
        val due = db.rawQuery(
            "SELECT checked_at, statuses FROM last_report WHERE ssid=? AND server=?", home.arguments,
        ).use { !it.moveToFirst() || shouldRecord(now, it.getLong(0), statuses, it.getString(1)) }
        if (!force && !due && !results.hasProbeFailure()) return@transaction
        val checks = JSONObject()
        Check.entries.forEach { checks.put(it.name.lowercase(), results.getValue(it).status.name.lowercase()) }
        val id = UUID.randomUUID().toString()
        val document = JSONObject().put("id", id).put("ssid", home.ssid).put("checkedAt", now).put("checks", checks)
        document.put("diagnostic", diagnostic.take(3000).trimEnd { Character.isHighSurrogate(it) })
        db.execSQL("INSERT INTO pending VALUES (?, ?, ?, ?)", arrayOf(id, home.ssid, home.serverId, document.toString()))
        db.execSQL("INSERT OR REPLACE INTO last_report VALUES (?, ?, ?, ?)", arrayOf<Any>(home.ssid, home.serverId, now, statuses))
        db.execSQL("DELETE FROM pending WHERE rowid IN (SELECT rowid FROM pending ORDER BY rowid DESC LIMIT -1 OFFSET 512)")
    }

    fun pending(home: HomeBinding): List<PendingReport> = readableDatabase.rawQuery(
        "SELECT id, document FROM pending WHERE ssid=? AND server=? ORDER BY rowid LIMIT 32", home.arguments,
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(PendingReport(cursor.getString(0), JSONObject(cursor.getString(1))))
        }
    }

    fun count(home: HomeBinding): Int = readableDatabase.rawQuery(
        "SELECT count(*) FROM pending WHERE ssid=? AND server=?", home.arguments,
    ).use { it.moveToFirst(); it.getInt(0) }

    fun acknowledge(reports: List<PendingReport>) = transaction { db ->
        for (report in reports) db.delete("pending", "id=?", arrayOf(report.id))
    }

    private inline fun transaction(block: (SQLiteDatabase) -> Unit) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            block(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}

internal fun reportBatch(home: HomeBinding, reports: List<PendingReport>, includeDiagnostics: Boolean = true): ByteArray {
    val entries = JSONArray()
    reports.forEach {
        val document = if (includeDiagnostics) it.data else JSONObject(it.data.toString()).apply { remove("diagnostic") }
        entries.put(document)
    }
    return JSONObject().put("version", 1).put("serverId", home.serverId).put("reports", entries)
        .toString().toByteArray(Charsets.UTF_8)
}
