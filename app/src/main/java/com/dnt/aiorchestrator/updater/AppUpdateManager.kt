package com.dnt.aiorchestrator.updater

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class ReleaseInfo(
    val versionName: String,
    val downloadUrl: String,
    val releaseNotes: String
)

class AppUpdateManager(private val context: Context) {

    companion object {
        private const val REPO_OWNER = "ngoctusl"
        private const val REPO_NAME = "Gemini-Flow-DNT"
        private const val APK_PREFIX = "Gemini-Flow-DNT-v"
        private const val API_LATEST_URL = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"
        private const val WEB_LATEST_URL = "https://github.com/$REPO_OWNER/$REPO_NAME/releases/latest"
    }

    fun getCurrentVersionName(): String {
        return try {
            val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            pInfo.versionName ?: "1.0.0"
        } catch (_: Exception) {
            "1.0.0"
        }
    }

    suspend fun checkLatestRelease(): ReleaseInfo? = withContext(Dispatchers.IO) {
        val current = getCurrentVersionName()
        val release = fetchViaGitHubApi() ?: fetchViaRedirectFallback() ?: return@withContext null
        if (compareVersions(release.versionName, current) > 0) {
            release
        } else {
            null
        }
    }

    private fun fetchViaGitHubApi(): ReleaseInfo? {
        return try {
            val conn = (URL(API_LATEST_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 10000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "Gemini-Flow-DNT-Updater")
            }
            if (conn.responseCode != 200) {
                conn.disconnect()
                return null
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()

            val json = JSONObject(body)
            val tag = json.optString("tag_name", "").trim()
            val cleanVer = tag.removePrefix("v").removePrefix("V")
            if (cleanVer.isBlank()) return null

            var apkUrl = ""
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name", "")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apkUrl = a.optString("browser_download_url", "")
                        break
                    }
                }
            }
            if (apkUrl.isBlank()) {
                apkUrl = "https://github.com/$REPO_OWNER/$REPO_NAME/releases/download/v$cleanVer/${APK_PREFIX}${cleanVer}.apk"
            }
            val notes = json.optString("body", "").trim()
            ReleaseInfo(versionName = cleanVer, downloadUrl = apkUrl, releaseNotes = notes)
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchViaRedirectFallback(): ReleaseInfo? {
        return try {
            val conn = (URL(WEB_LATEST_URL).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 10000
                setRequestProperty("User-Agent", "Gemini-Flow-DNT-Updater")
            }
            conn.responseCode
            val finalUrl = conn.url.toString()
            conn.disconnect()

            val marker = "/releases/tag/"
            val idx = finalUrl.indexOf(marker)
            if (idx < 0) return null
            val tag = finalUrl.substring(idx + marker.length).substringBefore("?").substringBefore("#").trim()
            val cleanVer = tag.removePrefix("v").removePrefix("V")
            if (cleanVer.isBlank()) return null

            val apkUrl = "https://github.com/$REPO_OWNER/$REPO_NAME/releases/download/v$cleanVer/${APK_PREFIX}${cleanVer}.apk"
            ReleaseInfo(
                versionName = cleanVer,
                downloadUrl = apkUrl,
                releaseNotes = "Bản cập nhật mới v$cleanVer đã sẵn sàng cài đặt."
            )
        } catch (_: Exception) {
            null
        }
    }

    suspend fun downloadApk(
        release: ReleaseInfo,
        onProgress: ((Int) -> Unit)? = null
    ): File? = withContext(Dispatchers.IO) {
        try {
            val updateDir = File(context.cacheDir, "updates")
            if (!updateDir.exists()) updateDir.mkdirs()

            val targetFile = File(updateDir, "${APK_PREFIX}${release.versionName}.apk")
            if (targetFile.exists() && isValidApkFile(targetFile)) {
                onProgress?.invoke(100)
                return@withContext targetFile
            }

            val tmpFile = File(updateDir, "${APK_PREFIX}${release.versionName}.apk.tmp")
            if (tmpFile.exists()) tmpFile.delete()

            val conn = openFollowingRedirects(release.downloadUrl) ?: return@withContext null
            val totalBytes = conn.contentLengthLong
            var downloaded = 0L

            conn.inputStream.use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val buffer = ByteArray(16384)
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (totalBytes > 0) {
                            val pct = ((downloaded * 100) / totalBytes).toInt().coerceIn(0, 100)
                            onProgress?.invoke(pct)
                        }
                    }
                    output.flush()
                }
            }
            conn.disconnect()

            if (!isValidApkFile(tmpFile)) {
                tmpFile.delete()
                return@withContext null
            }
            if (targetFile.exists()) targetFile.delete()
            tmpFile.renameTo(targetFile)
            onProgress?.invoke(100)
            targetFile
        } catch (_: Exception) {
            null
        }
    }

    private fun openFollowingRedirects(startUrl: String, maxHops: Int = 5): HttpURLConnection? {
        var currentUrl = startUrl
        for (hop in 0 until maxHops) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = "GET"
                connectTimeout = 15000
                readTimeout = 30000
                setRequestProperty("User-Agent", "Gemini-Flow-DNT-Updater")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) return null
                currentUrl = URL(URL(currentUrl), loc).toString()
            } else if (code == 200) {
                return conn
            } else {
                conn.disconnect()
                return null
            }
        }
        return null
    }

    private fun isValidApkFile(file: File): Boolean {
        if (!file.exists() || file.length() < 200_000L) return false
        return try {
            val header = ByteArray(2)
            file.inputStream().use { it.read(header) }
            header[0] == 0x50.toByte() && header[1] == 0x4B.toByte()
        } catch (_: Exception) {
            false
        }
    }

    fun canInstallPackages(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun openInstallPermissionSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun launchApkInstaller(apkFile: File): Boolean {
        return try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun compareVersions(v1: String, v2: String): Int {
        val p1 = v1.replace(Regex("[^0-9.]"), "").split(".").mapNotNull { it.toIntOrNull() }
        val p2 = v2.replace(Regex("[^0-9.]"), "").split(".").mapNotNull { it.toIntOrNull() }
        val maxLen = maxOf(p1.size, p2.size)
        for (i in 0 until maxLen) {
            val a = p1.getOrElse(i) { 0 }
            val b = p2.getOrElse(i) { 0 }
            if (a != b) return a.compareTo(b)
        }
        return 0
    }
}
