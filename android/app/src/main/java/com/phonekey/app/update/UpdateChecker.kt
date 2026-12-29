package com.phonekey.app.update

import com.phonekey.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class ReleaseInfo(
    val latestVersion: String,
    val downloadUrl: String,
    val releaseNotes: String,
    val isUpdateAvailable: Boolean
)

object UpdateChecker {

    const val DEFAULT_GITHUB_REPO = "imesha10/phone-key"
    const val ANDROID_APK_PREFIX = "phone-key-android-v"

    suspend fun checkForUpdates(
        repo: String = BuildConfig.GITHUB_REPO,
        currentVersion: String = BuildConfig.VERSION_NAME
    ): Result<ReleaseInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val apiUrl = "https://api.github.com/repos/$repo/releases/latest"
            val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 8_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "PhoneKeyAndroid/$currentVersion")
            }
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("GitHub API returned HTTP $code")
                }
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                parseLatestRelease(body, currentVersion)
            } finally {
                conn.disconnect()
            }
        }
    }

    internal fun parseLatestRelease(jsonBody: String, currentVersion: String): ReleaseInfo {
        val json = JSONObject(jsonBody)
        val tag = json.optString("tag_name").removePrefix("v").trim()
        val htmlUrl = json.optString("html_url")
        val notes = json.optString("body", "").trim()
        val downloadUrl = selectApkDownloadUrl(json.optJSONArray("assets"), htmlUrl)

        return ReleaseInfo(
            latestVersion = tag.ifBlank { currentVersion },
            downloadUrl = downloadUrl,
            releaseNotes = notes,
            isUpdateAvailable = isNewerVersion(tag, currentVersion)
        )
    }

    internal fun selectApkDownloadUrl(assets: JSONArray?, fallbackUrl: String): String {
        if (assets == null) return fallbackUrl
        var genericApkUrl: String? = null
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name").trim()
            val candidate = asset.optString("browser_download_url").trim()
            if (candidate.isBlank()) continue

            if (name.startsWith(ANDROID_APK_PREFIX, ignoreCase = true) &&
                name.endsWith(".apk", ignoreCase = true)
            ) {
                return candidate
            }
            if (genericApkUrl == null && name.endsWith(".apk", ignoreCase = true)) {
                genericApkUrl = candidate
            }
        }
        return genericApkUrl ?: fallbackUrl
    }

    internal fun isNewerVersion(latestRaw: String, currentRaw: String): Boolean {
        val latest = parseSemver(latestRaw)
        val current = parseSemver(currentRaw)
        val maxLen = maxOf(latest.size, current.size)
        for (i in 0 until maxLen) {
            val l = latest.getOrElse(i) { 0 }
            val c = current.getOrElse(i) { 0 }
            if (l != c) return l > c
        }
        return false
    }

    private fun parseSemver(raw: String): List<Int> {
        val clean = raw.trim().removePrefix("v").substringBefore('-')
        if (clean.isEmpty()) return emptyList()
        return clean.split('.').map { it.toIntOrNull() ?: 0 }
    }
}
