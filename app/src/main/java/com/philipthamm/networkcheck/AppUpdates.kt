package com.philipthamm.networkcheck

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Switch
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object AppUpdates {
    const val INSTALL_RESULT = "com.philipthamm.networkcheck.INSTALL_RESULT"
    const val OPEN_UPDATE = "open_update"
    private const val PERIODIC = 11
    private const val NOW = 12
    const val MANUAL = 14
    private const val PERMISSION = "permission"
    private const val MANUAL_PERMISSION = "manual_permission"
    private const val NOTIFICATION = 11
    private const val CHANNEL = "updates"
    private const val HOUR = 60 * 60 * 1000L

    fun prefs(context: Context): SharedPreferences = context.getSharedPreferences("updates", Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = !BuildConfig.DEBUG && prefs(context).getBoolean("enabled", true)

    fun availableVersion(context: Context): String? =
        prefs(context).getString("available_version", null)?.takeIf { newerVersion(it, BuildConfig.VERSION_NAME) }

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("enabled", enabled).apply()
        if (enabled) {
            schedule(context)
            request(context)
        } else {
            context.getSystemService(JobScheduler::class.java).apply {
                cancel(PERIODIC)
                cancel(NOW)
            }
            val state = prefs(context)
            if (!state.getBoolean("session_manual", false) && state.getString("action", null) != MANUAL_PERMISSION) {
                clearSession(context, abandon = true)
            }
        }
    }

    fun schedule(context: Context) {
        if (!enabled(context)) return
        val scheduler = context.getSystemService(JobScheduler::class.java)
        if (scheduler.getPendingJob(PERIODIC) == null) {
            scheduler.schedule(job(context, PERIODIC).setPeriodic(HOUR).setPersisted(true).build())
        }
    }

    private fun request(context: Context, manual: Boolean = false) {
        if (BuildConfig.DEBUG || (!manual && !enabled(context))) return
        val id = if (manual) MANUAL else NOW
        val scheduler = context.getSystemService(JobScheduler::class.java)
        if (scheduler.getPendingJob(id) == null) {
            scheduler.schedule(job(context, id).setMinimumLatency(0).build())
        }
    }

    fun resumeAfterPermission(context: Context) {
        val action = prefs(context).getString("action", null)
        if ((action == PERMISSION || action == MANUAL_PERMISSION) && context.packageManager.canRequestPackageInstalls()) {
            request(context, manual = action == MANUAL_PERMISSION)
        }
    }

    suspend fun checkOnOpen(context: Context) {
        if (BuildConfig.DEBUG) return
        val network = context.getSystemService(ConnectivityManager::class.java).activeNetwork
        if (network == null) {
            request(context)
            return
        }
        val result = try {
            withContext(Dispatchers.IO) {
                ReleaseSource(network).latest()?.takeIf { newerVersion(it.version, BuildConfig.VERSION_NAME) }
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            return
        }
        val state = prefs(context)
        state.edit().putLong("checked", System.currentTimeMillis())
            .putString("available_version", result?.version).apply()
        if (!enabled(context)) return
        if (result != null) request(context)
        else if (state.getInt("session", -1) < 0) status(context, "The app is up to date.")
    }

    private fun job(context: Context, id: Int): JobInfo.Builder {
        val network = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        if (id != MANUAL) network.addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        return JobInfo.Builder(id, ComponentName(context, UpdateJob::class.java)).setRequiredNetwork(network.build())
    }

    fun run(context: Context, source: ReleaseSource, cancelled: AtomicBoolean, manual: Boolean) {
        val prefs = prefs(context)
        fun active() = !cancelled.get() && !Thread.currentThread().isInterrupted && (manual || enabled(context))
        if (!active() || (!manual && (prefs.getLong("retry_after", 0) > System.currentTimeMillis() ||
                prefs.getString("action", null) == MANUAL_PERMISSION))) return
        val installer = context.packageManager.packageInstaller
        val current = prefs.getInt("session", -1)
        if (current >= 0) {
            val pending = prefs.contains("confirmation")
            val age = System.currentTimeMillis() - prefs.getLong("session_time", 0)
            if (installer.getSessionInfo(current) != null && age in 0 until (if (pending) 24 * HOUR else HOUR)) return
            clearSession(context, abandon = true)
        }
        try {
            if (manual) status(context, "Checking for updates…")
            val result = source.latest()?.takeIf { newerVersion(it.version, BuildConfig.VERSION_NAME) }
            if (!active()) return
            prefs.edit().putLong("checked", System.currentTimeMillis())
                .putString("available_version", result?.version).apply()
            if (result == null) {
                status(context, "The app is up to date.")
                return
            }
            if (!context.packageManager.canRequestPackageInstalls()) {
                status(context, "Version ${result.version} is available. Allow installs from this source.",
                    if (manual) MANUAL_PERMISSION else PERMISSION)
                notifyUpdate(context)
                return
            }
            val apk = File.createTempFile("update-", ".apk", context.cacheDir)
            try {
                status(context, "Downloading version ${result.version}…")
                source.download(result, apk, ::active)
                if (!active()) return
                verifyUpdateApk(context, apk, result)
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(context.packageName)
                params.setSize(apk.length())
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                val id = installer.createSession(params)
                var committed = false
                try {
                    installer.openSession(id).use { session ->
                        session.openWrite("base.apk", 0, apk.length()).use { output ->
                            apk.inputStream().use { input -> input.copyTo(output) }
                            session.fsync(output)
                        }
                        if (!active()) return
                        check(prefs.edit().putInt("session", id).putLong("session_time", System.currentTimeMillis())
                            .putBoolean("session_manual", manual).commit())
                        val resultIntent = Intent(context, UpdateReceiver::class.java)
                            .setAction(INSTALL_RESULT).putExtra("owned_session", id)
                        val callback = PendingIntent.getBroadcast(context, id, resultIntent,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                        if (!active()) return
                        status(context, "Installing version ${result.version}…")
                        session.commit(callback.intentSender)
                        committed = true
                    }
                } finally {
                    if (!committed) {
                        runCatching { installer.abandonSession(id) }
                        if (prefs.getInt("session", -1) == id) clearSession(context)
                    }
                }
            } finally {
                apk.delete()
            }
        } catch (_: Exception) {
            if (active()) status(context, if (manual) "The update could not be completed. You can try again."
                else "The update could not be completed. The app will try again later.")
        }
    }

    fun status(context: Context, message: String, action: String? = null) {
        prefs(context).edit().putString("status", message).putString("action", action).apply()
    }

    fun clearSession(context: Context, abandon: Boolean = false) {
        val prefs = prefs(context)
        val id = prefs.getInt("session", -1)
        if (abandon && id >= 0) runCatching { context.packageManager.packageInstaller.abandonSession(id) }
        prefs.edit().remove("session").remove("session_time").remove("session_manual").remove("confirmation")
            .remove("action").remove("status").remove("retry_after").apply()
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
    }

    fun notifyUpdate(context: Context) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "App updates", NotificationManager.IMPORTANCE_DEFAULT))
        val intent = Intent(context, MainActivity::class.java).putExtra(OPEN_UPDATE, true)
        val open = PendingIntent.getActivity(context, NOTIFICATION, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        manager.notify(NOTIFICATION, Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_update).setContentTitle("NetworkCheck update")
            .setContentText("Tap to allow or confirm the installation.")
            .setContentIntent(open).setAutoCancel(true).build())
    }

    fun show(activity: Activity) {
        val prefs = prefs(activity)
        val message = activity.text("", 15f)
        val toggle = Switch(activity).apply {
            text = "Automatic updates"
            isChecked = enabled(activity)
            isEnabled = !BuildConfig.DEBUG
            setOnCheckedChangeListener { _, checked -> setEnabled(activity, checked) }
        }
        val fields = activity.column().apply {
            padding(22, 12)
            addView(toggle)
            addView(message.apply { setPadding(0, activity.dp(14), 0, 0) })
        }
        val dialog = AlertDialog.Builder(activity).setTitle("App updates · ${BuildConfig.VERSION_NAME}")
            .setView(fields).setNegativeButton("Close", null).setPositiveButton("Check now", null)
            .setNeutralButton("Notifications", null).show()
        val check = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val notifications = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
        fun render() {
            val action = prefs.getString("action", null)
            message.text = if (BuildConfig.DEBUG) "App updates are available in the signed release."
                else prefs.getString("status", if (enabled(activity)) "Automatic downloads use unmetered Wi-Fi."
                    else "You can check and install updates manually using any internet connection.")
            check.isEnabled = !BuildConfig.DEBUG
            check.text = when (action) {
                PERMISSION, MANUAL_PERMISSION -> "Allow"
                "confirmation" -> "Install"
                else -> "Check now"
            }
            notifications.visibility = if (!BuildConfig.DEBUG &&
                activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) android.view.View.VISIBLE else android.view.View.GONE
        }
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> render() }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        dialog.setOnDismissListener { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        check.setOnClickListener {
            when (prefs.getString("action", null)) {
                PERMISSION, MANUAL_PERMISSION -> {
                    prefs.edit().putString("action", MANUAL_PERMISSION).apply()
                    activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}")))
                }
                "confirmation" -> prefs.getString("confirmation", null)?.let {
                    runCatching { activity.startActivity(Intent.parseUri(it, Intent.URI_INTENT_SCHEME)) }
                }
                else -> {
                    prefs.edit().remove("retry_after").apply()
                    status(activity, "Update check scheduled. An internet connection is required.")
                    request(activity, manual = true)
                }
            }
        }
        notifications.setOnClickListener {
            activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 11)
        }
        render()
    }
}

class UpdateJob : JobService() {
    private data class Work(val cancelled: AtomicBoolean, val task: Future<*>) {
        fun cancel() {
            cancelled.set(true)
            task.cancel(true)
        }
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val running = mutableMapOf<Int, Work>()

    override fun onStartJob(params: JobParameters): Boolean {
        val network = params.network ?: return false
        val id = params.jobId
        if (running.containsKey(id) || BuildConfig.DEBUG) return false
        val token = AtomicBoolean()
        val work = worker.submit {
            try {
                AppUpdates.run(applicationContext, ReleaseSource(network), token, manual = id == AppUpdates.MANUAL)
            } finally {
                main.post {
                    if (running[id]?.cancelled === token) {
                        running.remove(id)
                        jobFinished(params, false)
                    }
                }
            }
        }
        running[id] = Work(token, work)
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running.remove(params.jobId)?.cancel()
        return params.jobId == AppUpdates.MANUAL || AppUpdates.enabled(this)
    }

    override fun onDestroy() {
        running.values.forEach { it.cancel() }
        running.clear()
        worker.shutdownNow()
        super.onDestroy()
    }
}

class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            AppUpdates.clearSession(context)
            AppUpdates.schedule(context)
            return
        }
        if (intent.action != AppUpdates.INSTALL_RESULT) return
        val prefs = AppUpdates.prefs(context)
        val id = prefs.getInt("session", -1)
        if (id < 0 || intent.getIntExtra("owned_session", -1) != id ||
            intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != id) return
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_SUCCESS -> AppUpdates.clearSession(context)
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmation = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                if (confirmation == null || (!AppUpdates.enabled(context) && !prefs.getBoolean("session_manual", false))) {
                    AppUpdates.clearSession(context, abandon = true)
                    return
                }
                prefs.edit().putString("confirmation", confirmation.toUri(Intent.URI_INTENT_SCHEME)).apply()
                AppUpdates.status(context, "Android requires confirmation.", "confirmation")
                AppUpdates.notifyUpdate(context)
            }
            else -> {
                AppUpdates.clearSession(context)
                prefs.edit().putLong("retry_after", System.currentTimeMillis() + 24 * 60 * 60 * 1000L).apply()
                AppUpdates.status(context, "The update was not installed. You can try again.")
            }
        }
    }
}
