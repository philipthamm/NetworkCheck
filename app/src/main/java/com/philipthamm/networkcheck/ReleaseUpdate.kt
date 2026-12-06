package com.philipthamm.networkcheck

import android.content.Context
import android.content.pm.PackageManager
import android.net.Network
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

internal const val REPOSITORY = "https://github.com/philipthamm/NetworkCheck"
internal const val RELEASES = "$REPOSITORY/releases"
private const val RELEASE_API = "https://api.github.com/repos/philipthamm/NetworkCheck/releases/latest"
private const val MAX_APK = 32L * 1024 * 1024
private const val APK_NAME = "NetworkCheck.apk"
private val versionPattern = Regex("(0|[1-9][0-9]{0,7})\\.(0|[1-9][0-9]{0,7})\\.(0|[1-9][0-9]{0,7})")
private val digestPattern = Regex("sha256:[0-9a-f]{64}")
private val downloadHosts = setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com")

internal data class ReleaseUpdate(val version: String, val url: URI, val size: Long, val digest: String)

internal fun newerVersion(candidate: String, installed: String): Boolean {
    val old = installed.split('.').let { if (it.size == 2) "$installed.0" else installed }
    if (!versionPattern.matches(candidate) || !versionPattern.matches(old)) return false
    return candidate.split('.').map(String::toInt).zip(old.split('.').map(String::toInt))
        .firstOrNull { (a, b) -> a != b }?.let { (a, b) -> a > b } ?: false
}

internal fun releaseAsset(
    tag: String, draft: Boolean, prerelease: Boolean, name: String, url: String, size: Long, digest: String,
): ReleaseUpdate? {
    val version = tag.removePrefix("v")
    val expected = "$RELEASES/download/v$version/$APK_NAME"
    if (draft || prerelease || !versionPattern.matches(version) || tag != "v$version" ||
        name != APK_NAME || url != expected || size !in 1..MAX_APK || !digestPattern.matches(digest)
    ) return null
    return ReleaseUpdate(version, URI.create(url), size, digest.removePrefix("sha256:"))
}

internal fun trustedDownloadRedirect(uri: URI): Boolean =
    uri.scheme == "https" && uri.host in downloadHosts && uri.userInfo == null &&
        uri.port in listOf(-1, 443) && uri.fragment == null

internal class ReleaseSource(private val network: Network) {
    fun latest(): ReleaseUpdate? {
        val connection = connect(URI.create(RELEASE_API))
        try {
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            val status = connection.responseCode
            if (status == 404) return null
            checkIo(status == 200)
            val deadline = SystemClock.elapsedRealtime() + 20_000
            val bytes = connection.inputStream.use {
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    checkIo(SystemClock.elapsedRealtime() < deadline)
                    val read = it.read(buffer)
                    if (read < 0) break
                    checkIo(out.size() + read <= 256 * 1024)
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
            val release = JSONObject(bytes.toString(Charsets.UTF_8))
            val assets = release.getJSONArray("assets")
            for (index in 0 until assets.length()) {
                val asset = assets.getJSONObject(index)
                releaseAsset(
                    release.optString("tag_name"), release.optBoolean("draft"), release.optBoolean("prerelease"),
                    asset.optString("name"), asset.optString("browser_download_url"), asset.optLong("size"),
                    asset.optString("digest"),
                )?.let { return it }
            }
            throw IOException("The release has no valid APK.")
        } finally {
            connection.disconnect()
        }
    }

    @OptIn(ExperimentalStdlibApi::class)
    fun download(release: ReleaseUpdate, target: File, keepGoing: () -> Boolean) {
        var connection = connect(release.url)
        try {
            val status = connection.responseCode
            if (status in setOf(301, 302, 303, 307, 308)) {
                val redirect = URI.create(connection.getHeaderField("Location") ?: throw IOException())
                checkIo(trustedDownloadRedirect(redirect))
                connection.disconnect()
                connection = connect(redirect)
            }
            checkIo(connection.responseCode == 200)
            val deadline = SystemClock.elapsedRealtime() + 120_000
            val hash = MessageDigest.getInstance("SHA-256")
            connection.inputStream.use { input ->
                target.outputStream().use { output ->
                    val bytes = ByteArray(32 * 1024)
                    var size = 0L
                    while (true) {
                        checkIo(keepGoing() && SystemClock.elapsedRealtime() < deadline)
                        val read = input.read(bytes)
                        if (read < 0) break
                        size += read
                        checkIo(size <= release.size)
                        hash.update(bytes, 0, read)
                        output.write(bytes, 0, read)
                    }
                    checkIo(size == release.size && hash.digest().toHexString() == release.digest)
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun connect(uri: URI) = (network.openConnection(uri.toURL(), java.net.Proxy.NO_PROXY)
        as HttpURLConnection).apply {
        instanceFollowRedirects = false
        connectTimeout = 8_000
        readTimeout = 12_000
        useCaches = false
        setRequestProperty("User-Agent", "NetworkCheck")
        setRequestProperty("Accept-Encoding", "identity")
    }

    private fun checkIo(valid: Boolean) {
        if (!valid) throw IOException("Invalid update file or connection.")
    }
}

internal fun verifyUpdateApk(context: Context, apk: File, release: ReleaseUpdate) {
    val manager = context.packageManager
    val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
    val installed = manager.getPackageInfo(context.packageName, flags)
    val candidate = manager.getPackageArchiveInfo(apk.absolutePath, flags) ?: throw IOException()
    val candidateSigners = candidate.signingInfo?.apkContentsSigners?.toSet().orEmpty()
    val installedSigners = installed.signingInfo?.apkContentsSigners?.toSet().orEmpty()
    if (candidate.packageName != context.packageName || candidate.versionName != release.version ||
        candidate.longVersionCode <= installed.longVersionCode || candidateSigners.isEmpty() ||
        candidateSigners != installedSigners ||
        candidate.applicationInfo?.let { it.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0 } != true
    ) throw IOException("The APK does not match the installed signed app.")
}
