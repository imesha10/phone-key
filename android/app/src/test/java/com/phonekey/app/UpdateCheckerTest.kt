package com.phonekey.app

import com.phonekey.app.update.UpdateChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {

    @Test
    fun comparesSemanticVersionsCorrectly() {
        assertTrue(UpdateChecker.isNewerVersion("v1.0.1", "1.0.0"))
        assertTrue(UpdateChecker.isNewerVersion("1.1.0", "1.0.9"))
        assertTrue(UpdateChecker.isNewerVersion("2.0.0", "1.9.9"))
        assertFalse(UpdateChecker.isNewerVersion("1.0.0", "1.0.0"))
        assertFalse(UpdateChecker.isNewerVersion("v1.0.0", "1.0.1"))
        assertFalse(UpdateChecker.isNewerVersion("1.0.0", "1.0.0-debug"))
    }

    @Test
    fun selectsPhoneKeyAndroidApkAssetFromMultiPlatformRelease() {
        val releaseJson = """
            {
              "tag_name": "v1.2.0",
              "html_url": "https://github.com/imesha10/phone-key/releases/tag/v1.2.0",
              "body": "Improved Neovim controls and USB reconnect.",
              "assets": [
                {
                  "name": "phone-key-windows-v1.2.0.exe",
                  "browser_download_url": "https://github.com/imesha10/phone-key/releases/download/v1.2.0/phone-key-windows-v1.2.0.exe"
                },
                {
                  "name": "SHA256SUMS.txt",
                  "browser_download_url": "https://github.com/imesha10/phone-key/releases/download/v1.2.0/SHA256SUMS.txt"
                },
                {
                  "name": "other-debug.apk",
                  "browser_download_url": "https://github.com/imesha10/phone-key/releases/download/v1.2.0/other-debug.apk"
                },
                {
                  "name": "phone-key-android-v1.2.0.apk",
                  "browser_download_url": "https://github.com/imesha10/phone-key/releases/download/v1.2.0/phone-key-android-v1.2.0.apk"
                }
              ]
            }
        """.trimIndent()

        val info = UpdateChecker.parseLatestRelease(releaseJson, currentVersion = "1.0.0")
        assertEquals("1.2.0", info.latestVersion)
        assertEquals(
            "https://github.com/imesha10/phone-key/releases/download/v1.2.0/phone-key-android-v1.2.0.apk",
            info.downloadUrl
        )
        assertTrue(info.isUpdateAvailable)
        assertEquals("Improved Neovim controls and USB reconnect.", info.releaseNotes)
    }

    @Test
    fun fallsBackToReleaseHtmlUrlWhenNoApkAssetPresent() {
        val releaseJson = """
            {
              "tag_name": "v1.0.0",
              "html_url": "https://github.com/imesha10/phone-key/releases/tag/v1.0.0",
              "body": "",
              "assets": [
                {
                  "name": "phone-key-windows-v1.0.0.exe",
                  "browser_download_url": "https://example.com/phone-key-windows-v1.0.0.exe"
                }
              ]
            }
        """.trimIndent()

        val info = UpdateChecker.parseLatestRelease(releaseJson, currentVersion = "1.0.0")
        assertEquals("https://github.com/imesha10/phone-key/releases/tag/v1.0.0", info.downloadUrl)
        assertFalse(info.isUpdateAvailable)
    }
}
