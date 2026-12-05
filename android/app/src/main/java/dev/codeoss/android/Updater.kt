package dev.codeoss.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** A newer build published as a GitHub Release. */
data class UpdateInfo(val version: String, val build: Int, val apkUrl: String, val size: Long)

/**
 * Updates the app from the GitHub Releases of [BuildConfig.UPDATE_REPO]. CI publishes every build as the
 * release `vX.Y.Z+N` (N is also the app's versionCode) with the APK attached. Every build is signed with
 * the same key, so Android installs the new APK over the old one and keeps the app's data.
 *
 * All functions except [install] and [openInstallSettings] block: call them off the main thread.
 */
object Updater {

    const val CHECK_EVERY_MS = 6L * 60 * 60 * 1000

    /** Returns the latest release when it is newer than this build, otherwise null. */
    fun check(): UpdateInfo? {
        val json = JSONObject(readText("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest"))
        // Tags look like v1.2.3+57 (version + build number). The older form "build-57" also works.
        val tag = json.optString("tag_name")
        val build = Regex("""(\d+)$""").find(tag)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val version = tag.removePrefix("v").substringBefore('+').takeIf { it.isNotBlank() && it.first().isDigit() }
            ?: BuildConfig.VERSION_NAME
        if (build <= BuildConfig.VERSION_CODE) return null
        val assets = json.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val asset = assets.getJSONObject(i)
            if (asset.optString("name").endsWith(".apk")) {
                return UpdateInfo(version, build, asset.getString("browser_download_url"), asset.optLong("size", 0L))
            }
        }
        return null
    }

    /** Downloads the APK into the app's cache and returns it. [onProgress] gets 0..1 (or -1 if unknown). */
    fun download(context: Context, info: UpdateInfo, onProgress: (Float) -> Unit): File {
        val dir = File(context.cacheDir, "updates")
        dir.deleteRecursively()
        dir.mkdirs()
        val part = File(dir, "CodeOSS-${info.build}.apk.part")
        val conn = open(info.apkUrl)
        try {
            val total = if (conn.contentLengthLong > 0) conn.contentLengthLong else info.size
            var done = 0L
            var lastReport = 0L
            conn.inputStream.use { input ->
                part.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (now - lastReport > 200) {
                            lastReport = now
                            onProgress(if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else -1f)
                        }
                    }
                }
            }
            if (total > 0 && done != total) throw IOException("The download was cut short")
        } finally {
            conn.disconnect()
        }
        val apk = File(dir, "CodeOSS-${info.build}.apk")
        if (!part.renameTo(apk)) throw IOException("Could not save the update")
        return apk
    }

    /** Removes downloaded APKs (they are no longer needed once installed or dismissed). */
    fun cleanup(context: Context) {
        File(context.cacheDir, "updates").deleteRecursively()
    }

    fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    /** Opens the system screen where the user lets this app install packages. */
    fun openInstallSettings(context: Context) {
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
        )
    }

    /** Hands the APK to the system installer. */
    fun install(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(intent)
    }

    private fun open(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.instanceFollowRedirects = true
        if (url.startsWith("https://api.github.com/")) {
            conn.setRequestProperty("Accept", "application/vnd.github+json")
        }
        conn.setRequestProperty("User-Agent", "CodeOSS-Android/${BuildConfig.VERSION_CODE}")
        if (conn.responseCode !in 200..299) {
            val code = conn.responseCode
            conn.disconnect()
            throw IOException("HTTP $code")
        }
        return conn
    }

    private fun readText(url: String): String {
        val conn = open(url)
        try {
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}
