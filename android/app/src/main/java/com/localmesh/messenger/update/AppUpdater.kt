package com.localmesh.messenger.update

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

data class ReleaseInfo(
    val tagName: String,
    val releaseNotes: String,
    val apkUrl: String?,
    val assetName: String?,
)

sealed interface UpdateCheckResult {
    data class UpdateAvailable(val release: ReleaseInfo) : UpdateCheckResult
    data class UpToDate(val currentVersion: String, val latestTag: String) : UpdateCheckResult
    data class Error(val message: String) : UpdateCheckResult
}

/**
 * Pure-Kotlin version comparator and GitHub Releases JSON parser,
 * plus APK downloader/installer backed by FileProvider.
 */
class AppUpdater(private val context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun getConfiguredRepo(): String = prefs.getString(KEY_REPO, DEFAULT_REPO) ?: DEFAULT_REPO

    fun saveConfiguredRepo(repo: String) {
        val cleaned = repo.trim().removePrefix("https://github.com/").removeSuffix("/").removeSuffix(".git")
        prefs.edit().putString(KEY_REPO, cleaned).apply()
    }

    suspend fun checkForUpdate(currentVersion: String, repoOverride: String? = null): UpdateCheckResult {
        val repo = (repoOverride ?: getConfiguredRepo())
            .trim()
            .removePrefix("https://github.com/")
            .removeSuffix("/")
            .removeSuffix(".git")

        if (!REPO_REGEX.matches(repo)) {
            return UpdateCheckResult.Error("Укажите репозиторий в формате owner/repo")
        }

        return withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url("https://api.github.com/repos/$repo/releases/latest")
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "LocalMesh-Android/$currentVersion")
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    if (response.code == 404) {
                        return@withContext UpdateCheckResult.Error("Релизы не найдены (404). Создайте тег v1.0.x на GitHub.")
                    }
                    if (!response.isSuccessful) {
                        return@withContext UpdateCheckResult.Error("Ошибка GitHub API: HTTP ${response.code}")
                    }
                    val body = response.body?.string()
                        ?: return@withContext UpdateCheckResult.Error("Пустой ответ от GitHub API")
                    val release = parseGitHubRelease(body)
                        ?: return@withContext UpdateCheckResult.Error("Не удалось разобрать ответ релиза")

                    if (isNewerVersion(currentVersion, release.tagName)) {
                        UpdateCheckResult.UpdateAvailable(release)
                    } else {
                        UpdateCheckResult.UpToDate(currentVersion, release.tagName)
                    }
                }
            } catch (e: Exception) {
                UpdateCheckResult.Error("Нет доступа к GitHub: ${e.message ?: "ошибка сети"}")
            }
        }
    }

    suspend fun downloadAndInstall(apkUrl: String, versionTag: String): Result<File> {
        return withContext(Dispatchers.IO) {
            runCatching {
                val updatesDir = File(context.filesDir, "updates").apply { mkdirs() }
                val safeTag = versionTag.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                val targetFile = File(updatesDir, "LocalMesh-$safeTag.apk")

                val request = Request.Builder()
                    .url(apkUrl)
                    .header("User-Agent", "LocalMesh-Android")
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        error("Ошибка загрузки APK: HTTP ${response.code}")
                    }
                    val stream = response.body?.byteStream() ?: error("Пустое тело ответа при загрузке APK")
                    targetFile.outputStream().use { out ->
                        stream.copyTo(out)
                    }
                }

                withContext(Dispatchers.Main) {
                    launchApkInstaller(targetFile)
                }
                targetFile
            }
        }
    }

    private fun launchApkInstaller(apkFile: File) {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile,
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    companion object {
        const val DEFAULT_REPO = "melekhintimofeilive-code/localmesh"
        private const val PREFS_NAME = "localmesh_updates"
        private const val KEY_REPO = "github_repo"
        private val REPO_REGEX = Regex("^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$")

        fun parseVersionParts(version: String): List<Int> {
            val cleaned = version.trim().removePrefix("v").removePrefix("V")
                .substringBefore('-')
                .substringBefore('+')
            if (cleaned.isBlank()) return emptyList()
            return cleaned.split('.').map { it.toIntOrNull() ?: 0 }
        }

        fun isNewerVersion(current: String, latest: String): Boolean {
            val cur = parseVersionParts(current)
            val lat = parseVersionParts(latest)
            if (cur.isEmpty() || lat.isEmpty()) return false
            val maxLen = maxOf(cur.size, lat.size)
            for (i in 0 until maxLen) {
                val c = cur.getOrElse(i) { 0 }
                val l = lat.getOrElse(i) { 0 }
                if (l > c) return true
                if (l < c) return false
            }
            return false
        }

        fun parseGitHubRelease(jsonText: String): ReleaseInfo? {
            return try {
                val root = JSONObject(jsonText)
                val tagName = root.optString("tag_name").trim()
                if (tagName.isBlank()) return null
                val body = root.optString("body", "").trim()
                var apkUrl: String? = null
                var assetName: String? = null

                val assets = root.optJSONArray("assets")
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.optJSONObject(i) ?: continue
                        val name = asset.optString("name")
                        val url = asset.optString("browser_download_url")
                        if (name.endsWith(".apk", ignoreCase = true) && url.isNotBlank()) {
                            assetName = name
                            apkUrl = url
                            break
                        }
                    }
                }
                ReleaseInfo(
                    tagName = tagName,
                    releaseNotes = body,
                    apkUrl = apkUrl,
                    assetName = assetName,
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}
