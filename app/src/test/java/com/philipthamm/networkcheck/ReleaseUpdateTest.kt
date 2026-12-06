package com.philipthamm.networkcheck

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class ReleaseUpdateTest {
    @Test
    fun onlyNewStableVersionsAreDownloaded() {
        assertTrue(newerVersion("1.10.0", "1.9.9"))
        assertTrue(newerVersion("1.1.0", "1.0"))
        assertFalse(newerVersion("1.1.0", "1.1.0"))
        assertFalse(newerVersion("1.0.0", "1.1.0"))
        assertFalse(newerVersion("1.2.0-test", "1.1.0"))
    }

    @Test
    fun metadataRequiresAnExactPublicApkAndDigest() {
        val url = "$RELEASES/download/v1.1.0/NetworkCheck.apk"
        val digest = "sha256:" + "a".repeat(64)
        fun candidate(location: String = url, hash: String = digest, size: Long = 1024, preview: Boolean = false) =
            releaseAsset("v1.1.0", false, preview, "NetworkCheck.apk", location, size, hash)
        assertNotNull(candidate())
        assertNull(candidate(location = "$url?unexpected=true"))
        assertNull(candidate(hash = ""))
        assertNull(candidate(size = 64L * 1024 * 1024))
        assertNull(candidate(preview = true))
    }

    @Test
    fun onlyExpectedHttpsDownloadHostsCanRedirect() {
        assertTrue(trustedDownloadRedirect(URI("https://release-assets.githubusercontent.com/path?q=1")))
        assertFalse(trustedDownloadRedirect(URI("http://release-assets.githubusercontent.com/path")))
        assertFalse(trustedDownloadRedirect(URI("https://release-assets.githubusercontent.com.example/path")))
        assertFalse(trustedDownloadRedirect(URI("https://release-assets.githubusercontent.com:8443/path")))
        assertFalse(trustedDownloadRedirect(URI("https://account@objects.githubusercontent.com/path")))
    }
}
