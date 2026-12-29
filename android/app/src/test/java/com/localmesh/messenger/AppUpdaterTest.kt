package com.localmesh.messenger

import com.localmesh.messenger.update.AppUpdater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {

    @Test
    fun versionComparisonWorks() {
        assertTrue(AppUpdater.isNewerVersion("1.0.0", "v1.0.1"))
        assertTrue(AppUpdater.isNewerVersion("1.1.9", "v1.2.0"))
        assertTrue(AppUpdater.isNewerVersion("1.9.9", "2.0.0"))
        assertTrue(AppUpdater.isNewerVersion("1.0", "1.0.1"))

        assertFalse(AppUpdater.isNewerVersion("1.0.0", "v1.0.0"))
        assertFalse(AppUpdater.isNewerVersion("1.2.0", "1.1.9"))
        assertFalse(AppUpdater.isNewerVersion("2.0.0", "1.9.9"))
        assertFalse(AppUpdater.isNewerVersion("1.0.0", ""))
    }

    @Test
    fun parseGitHubReleaseWithApkAsset() {
        val sampleJson = """
            {
              "tag_name": "v1.0.1",
              "body": "Исправлены ошибки и добавлено обновление",
              "assets": [
                {
                  "name": "checksums.txt",
                  "browser_download_url": "https://example.com/checksums.txt"
                },
                {
                  "name": "LocalMesh-v1.0.1.apk",
                  "browser_download_url": "https://github.com/user/localmesh/releases/download/v1.0.1/LocalMesh-v1.0.1.apk"
                }
              ]
            }
        """.trimIndent()

        val release = AppUpdater.parseGitHubRelease(sampleJson)
        assertNotNull(release)
        assertEquals("v1.0.1", release!!.tagName)
        assertEquals("Исправлены ошибки и добавлено обновление", release.releaseNotes)
        assertEquals("LocalMesh-v1.0.1.apk", release.assetName)
        assertEquals(
            "https://github.com/user/localmesh/releases/download/v1.0.1/LocalMesh-v1.0.1.apk",
            release.apkUrl,
        )
    }

    @Test
    fun parseGitHubReleaseWithoutApkAsset() {
        val sampleJson = """
            {
              "tag_name": "v1.0.2",
              "body": "Только заметки релиза",
              "assets": []
            }
        """.trimIndent()

        val release = AppUpdater.parseGitHubRelease(sampleJson)
        assertNotNull(release)
        assertEquals("v1.0.2", release!!.tagName)
        assertNull(release.apkUrl)
        assertNull(release.assetName)
    }

    @Test
    fun parseInvalidReleaseJsonReturnsNull() {
        assertNull(AppUpdater.parseGitHubRelease("not-json"))
        assertNull(AppUpdater.parseGitHubRelease("{}"))
    }
}
