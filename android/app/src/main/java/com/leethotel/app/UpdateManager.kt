package com.leethotel.app

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class UpdateManager(
    private val activity: AppCompatActivity,
    private val installPermissionLauncher: ActivityResultLauncher<Intent>,
    private val onDialogClosed: () -> Unit
) {

    private companion object {
        const val GITHUB_OWNER = "leetmobil"
        const val GITHUB_REPO = "kaynakkodu"
        const val LATEST_RELEASE_API_URL =
            "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
        const val CONNECT_TIMEOUT_MS = 10_000
        const val READ_TIMEOUT_MS = 15_000
        const val MAX_REDIRECTS = 5
        const val UPDATE_DIR_NAME = "updates"
        const val UPDATE_APK_NAME = "leethotel-latest.apk"
    }

    data class ReleaseInfo(
        val versionName: String,
        val apkDownloadUrl: String,
        val expectedBytes: Long
    )

    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val isDownloadCancelled = AtomicBoolean(false)
    private val isDestroyed = AtomicBoolean(false)

    private var activeDialog: AlertDialog? = null
    private var pendingInstallApk: File? = null

    fun checkForUpdates() {
        if (isDestroyed.get()) return
        executor.execute {
            val release = fetchLatestRelease() ?: return@execute
            val currentVersion = getInstalledVersionName() ?: return@execute
            if (!isNewerVersion(release.versionName, currentVersion)) {
                return@execute
            }
            mainHandler.post {
                if (!isDestroyed.get() && !activity.isFinishing && !activity.isDestroyed) {
                    showUpdatePrompt(release)
                }
            }
        }
    }

    fun onInstallPermissionResult() {
        val apkFile = pendingInstallApk ?: return
        if (!apkFile.exists()) {
            pendingInstallApk = null
            return
        }
        if (activity.packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = null
            launchPackageInstaller(apkFile)
        } else {
            pendingInstallApk = null
            onDialogClosed()
        }
    }

    fun destroy() {
        isDestroyed.set(true)
        isDownloadCancelled.set(true)
        mainHandler.post {
            activeDialog?.dismiss()
            activeDialog = null
        }
        executor.shutdownNow()
    }

    private fun fetchLatestRelease(): ReleaseInfo? {
        var connection: HttpURLConnection? = null
        return try {
            val url = URL(LATEST_RELEASE_API_URL)
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                setRequestProperty("User-Agent", "LeetHotel-Android")
            }

            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                return null
            }

            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            if (json.optBoolean("draft", false) || json.optBoolean("prerelease", false)) {
                return null
            }

            val rawTag = json.optString("tag_name", "").trim()
            val normalizedVersion = normalizeVersionDisplay(rawTag)
            if (normalizedVersion.isEmpty()) {
                return null
            }

            val assets = json.optJSONArray("assets") ?: return null
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val assetName = asset.optString("name", "")
                val downloadUrl = asset.optString("browser_download_url", "")
                val size = asset.optLong("size", -1L)

                if (assetName.endsWith(".apk", ignoreCase = true) &&
                    isTrustedGitHubAssetUrl(downloadUrl)
                ) {
                    return ReleaseInfo(
                        versionName = normalizedVersion,
                        apkDownloadUrl = downloadUrl,
                        expectedBytes = size
                    )
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun isTrustedGitHubAssetUrl(rawUrl: String): Boolean {
        return try {
            val uri = Uri.parse(rawUrl)
            val scheme = uri.scheme?.lowercase() ?: return false
            val host = uri.host?.lowercase() ?: return false
            scheme == "https" && (
                host == "github.com" ||
                    host.endsWith(".github.com") ||
                    host.endsWith(".githubusercontent.com")
                )
        } catch (_: Exception) {
            false
        }
    }

    private fun getInstalledVersionName(): String? {
        return try {
            val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                activity.packageManager.getPackageInfo(
                    activity.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                activity.packageManager.getPackageInfo(activity.packageName, 0)
            }
            packageInfo.versionName
        } catch (_: Exception) {
            null
        }
    }

    private fun normalizeVersionDisplay(tag: String): String {
        return tag.trim().removePrefix("v").removePrefix("V")
    }

    private fun parseNumericParts(version: String): List<Int> {
        val core = normalizeVersionDisplay(version)
            .substringBefore('-')
            .substringBefore('+')
        if (core.isBlank()) return emptyList()
        return core.split('.').map { segment ->
            segment.filter { it.isDigit() }.toIntOrNull() ?: 0
        }
    }

    private fun isNewerVersion(remoteTag: String, currentVersion: String): Boolean {
        val remoteParts = parseNumericParts(remoteTag)
        val currentParts = parseNumericParts(currentVersion)
        if (remoteParts.isEmpty() || currentParts.isEmpty()) return false

        val maxLen = maxOf(remoteParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val remote = remoteParts.getOrElse(i) { 0 }
            val current = currentParts.getOrElse(i) { 0 }
            if (remote > current) return true
            if (remote < current) return false
        }
        return false
    }

    private fun showUpdatePrompt(release: ReleaseInfo) {
        activeDialog?.dismiss()
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.update_available_title))
            .setMessage(activity.getString(R.string.update_available_message, release.versionName))
            .setCancelable(true)
            .setPositiveButton(activity.getString(R.string.update_action)) { _, _ ->
                startDownload(release)
            }
            .setNegativeButton(activity.getString(R.string.update_later)) { d, _ ->
                d.dismiss()
            }
            .setOnDismissListener {
                onDialogClosed()
            }
            .create()
        activeDialog = dialog
        dialog.show()
    }

    private fun startDownload(release: ReleaseInfo) {
        isDownloadCancelled.set(false)

        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = release.expectedBytes <= 0L
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val statusText = TextView(activity).apply {
            text = activity.getString(R.string.update_downloading_unknown)
            textSize = 14f
            setPadding(0, 0, 0, 24)
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(64, 36, 64, 16)
            addView(statusText)
            addView(progressBar)
        }

        val downloadDialog = MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.update_downloading_title))
            .setView(container)
            .setCancelable(false)
            .setNegativeButton(activity.getString(R.string.update_cancel)) { d, _ ->
                isDownloadCancelled.set(true)
                d.dismiss()
            }
            .setOnDismissListener {
                onDialogClosed()
            }
            .create()

        activeDialog?.dismiss()
        activeDialog = downloadDialog
        downloadDialog.show()

        executor.execute {
            val apkFile = downloadApkFile(release) { percent ->
                mainHandler.post {
                    if (!isDestroyed.get() && downloadDialog.isShowing) {
                        if (percent >= 0) {
                            progressBar.isIndeterminate = false
                            progressBar.progress = percent
                            statusText.text = activity.getString(
                                R.string.update_downloading_progress,
                                percent
                            )
                        }
                    }
                }
            }

            mainHandler.post {
                if (isDestroyed.get()) return@post
                downloadDialog.dismiss()
                if (isDownloadCancelled.get()) {
                    return@post
                }
                if (apkFile == null) {
                    Toast.makeText(
                        activity,
                        activity.getString(R.string.update_failed_toast),
                        Toast.LENGTH_SHORT
                    ).show()
                    return@post
                }
                if (!verifyDownloadedApk(apkFile)) {
                    apkFile.delete()
                    Toast.makeText(
                        activity,
                        activity.getString(R.string.update_invalid_apk_toast),
                        Toast.LENGTH_SHORT
                    ).show()
                    return@post
                }
                installDownloadedApk(apkFile)
            }
        }
    }

    private fun downloadApkFile(
        release: ReleaseInfo,
        onProgress: (Int) -> Unit
    ): File? {
        val updatesDir = File(activity.cacheDir, UPDATE_DIR_NAME)
        if (!updatesDir.exists()) {
            updatesDir.mkdirs()
        } else {
            updatesDir.listFiles()?.forEach { it.delete() }
        }

        val targetFile = File(updatesDir, UPDATE_APK_NAME)
        var currentUrl = release.apkDownloadUrl
        var connection: HttpURLConnection? = null

        return try {
            for (hop in 0..MAX_REDIRECTS) {
                if (!isTrustedGitHubAssetUrl(currentUrl)) {
                    return null
                }
                connection = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "LeetHotel-Android")
                }

                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location") ?: return null
                    connection.disconnect()
                    connection = null
                    currentUrl = URL(URL(currentUrl), location).toString()
                    continue
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    return null
                }

                val totalBytes = connection.contentLengthLong.let {
                    if (it > 0L) it else release.expectedBytes
                }

                BufferedInputStream(connection.inputStream).use { input ->
                    FileOutputStream(targetFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        var downloaded = 0L
                        var lastPercent = -1
                        while (true) {
                            if (isDownloadCancelled.get() || isDestroyed.get()) {
                                targetFile.delete()
                                return null
                            }
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (totalBytes > 0L) {
                                val percent = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                if (percent != lastPercent) {
                                    lastPercent = percent
                                    onProgress(percent)
                                }
                            }
                        }
                        output.flush()
                    }
                }

                return if (targetFile.exists() && targetFile.length() > 0L) targetFile else null
            }
            null
        } catch (_: Exception) {
            targetFile.delete()
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun verifyDownloadedApk(apkFile: File): Boolean {
        return try {
            val archiveInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                activity.packageManager.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                activity.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
            }
            archiveInfo != null && archiveInfo.packageName == activity.packageName
        } catch (_: Exception) {
            false
        }
    }

    private fun installDownloadedApk(apkFile: File) {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = apkFile
            val permissionDialog = MaterialAlertDialogBuilder(activity)
                .setTitle(activity.getString(R.string.update_permission_title))
                .setMessage(activity.getString(R.string.update_permission_message))
                .setCancelable(true)
                .setPositiveButton(activity.getString(R.string.update_permission_action)) { _, _ ->
                    val settingsIntent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}")
                    )
                    installPermissionLauncher.launch(settingsIntent)
                }
                .setNegativeButton(activity.getString(R.string.update_later)) { d, _ ->
                    pendingInstallApk = null
                    d.dismiss()
                }
                .setOnDismissListener {
                    onDialogClosed()
                }
                .create()
            activeDialog?.dismiss()
            activeDialog = permissionDialog
            permissionDialog.show()
            return
        }

        launchPackageInstaller(apkFile)
    }

    private fun launchPackageInstaller(apkFile: File) {
        val apkUri = FileProvider.getUriForFile(
            activity,
            "${activity.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            activity.startActivity(installIntent)
        } catch (_: android.content.ActivityNotFoundException) {
            Toast.makeText(
                activity,
                activity.getString(R.string.update_failed_toast),
                Toast.LENGTH_SHORT
            ).show()
        }
    }
}
