package com.attendance.prototype

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

object AppUpdater {
    private var autoCheckedThisRun = false

    fun currentVersionCode(context: Context): Int {
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        return PackageInfoCompat.getLongVersionCode(pi).toInt()
    }

    fun currentVersionName(context: Context): String {
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        return pi.versionName ?: "1.0.0"
    }

    fun versionLabel(context: Context): String {
        return "Version ${currentVersionName(context)} (Build ${currentVersionCode(context)})"
    }

    fun checkForUpdate(activity: AppCompatActivity, manual: Boolean) {
        if (!manual && autoCheckedThisRun) return
        if (!manual) autoCheckedThisRun = true

        activity.lifecycleScope.launch {
            try {
                val latest = ApiClient.create(activity).getLatestApp()
                val curCode = currentVersionCode(activity)
                if (latest.versionCode <= curCode || latest.apkUrl.isBlank()) {
                    if (manual) {
                        Toast.makeText(
                            activity,
                            "You're on the latest version (${versionLabel(activity)})",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    return@launch
                }

                val forced = latest.minSupportedVersionCode > 0 && curCode < latest.minSupportedVersionCode
                val builder = AlertDialog.Builder(activity)
                    .setTitle("Update available · v${latest.versionName}")
                    .setMessage(latest.releaseNotes.ifBlank { "Bug fixes and improvements." })
                    .setCancelable(!forced)
                    .setPositiveButton("Update now") { _, _ ->
                        downloadAndInstall(activity, latest)
                    }
                if (!forced) {
                    builder.setNegativeButton("Later", null)
                }
                builder.show()
            } catch (_: Exception) {
                if (manual) {
                    Toast.makeText(activity, "Could not check for updates right now", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun downloadAndInstall(activity: AppCompatActivity, latest: AppLatestResponse) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            Toast.makeText(
                activity,
                "Enable 'Allow from this source', then tap Update again",
                Toast.LENGTH_LONG
            ).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${activity.packageName}")
            )
            activity.startActivity(intent)
            return
        }

        val pad = ThemeHelper.dp(activity, 20)
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val statusTv = TextView(activity).apply {
            text = "Downloading AttendLock v${latest.versionName}..."
            textSize = 14f
            setPadding(0, 0, 0, ThemeHelper.dp(activity, 12))
        }
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        container.addView(statusTv)
        container.addView(bar)

        val dlg = AlertDialog.Builder(activity)
            .setTitle("Downloading update")
            .setView(container)
            .setCancelable(false)
            .show()

        activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val dir = File(activity.cacheDir, "updates").apply { mkdirs() }
                    val apkFile = File(dir, "attendlock-update.apk")
                    if (apkFile.exists()) apkFile.delete()

                    var currentUrl = latest.apkUrl
                    var conn: HttpURLConnection? = null
                    for (hop in 0 until 6) {
                        conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                            instanceFollowRedirects = true
                            connectTimeout = 15000
                            readTimeout = 30000
                            connect()
                        }
                        val code = conn.responseCode
                        if (code in listOf(301, 302, 303, 307, 308)) {
                            val next = conn.getHeaderField("Location") ?: break
                            conn.disconnect()
                            currentUrl = next
                            conn = null
                        } else {
                            break
                        }
                    }
                    val activeConn = conn ?: return@withContext Result.failure<File>(Exception("Redirect loop"))
                    if (activeConn.responseCode !in 200..299) {
                        activeConn.disconnect()
                        return@withContext Result.failure<File>(Exception("HTTP ${activeConn.responseCode}"))
                    }

                    val totalBytes = activeConn.contentLengthLong
                    val md = MessageDigest.getInstance("SHA-256")
                    val buf = ByteArray(16 * 1024)
                    var downloaded = 0L

                    activeConn.inputStream.use { input ->
                        FileOutputStream(apkFile).use { output ->
                            while (true) {
                                val read = input.read(buf)
                                if (read <= 0) break
                                output.write(buf, 0, read)
                                md.update(buf, 0, read)
                                downloaded += read
                                if (totalBytes > 0) {
                                    val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                    withContext(Dispatchers.Main) {
                                        bar.isIndeterminate = false
                                        bar.progress = pct
                                        statusTv.text = "Downloading... $pct%"
                                    }
                                }
                            }
                        }
                    }
                    activeConn.disconnect()

                    val actualSha = md.digest().joinToString("") { "%02x".format(it) }.lowercase()
                    val expectedSha = latest.sha256.trim().lowercase()
                    if (expectedSha.isNotEmpty() && actualSha != expectedSha) {
                        apkFile.delete()
                        return@withContext Result.failure<File>(Exception("SHA-256 checksum mismatch"))
                    }
                    Result.success(apkFile)
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }

            dlg.dismiss()
            result.onSuccess { file ->
                val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                activity.startActivity(installIntent)
            }.onFailure { err ->
                Toast.makeText(activity, "Update failed: ${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }
}