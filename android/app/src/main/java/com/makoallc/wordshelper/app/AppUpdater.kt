package com.makoallc.wordshelper.app

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.makoallc.wordshelper.core.ReleaseInfo
import com.makoallc.wordshelper.core.pickLatestRelease
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

enum class UpdateChannel { STABLE, BETA }

sealed class UpdateStatus {
    data class Checking(val message: String = "Checking for updates") : UpdateStatus()
    data class UpToDate(val message: String) : UpdateStatus()
    data class Downloading(val version: String, val percent: Int) : UpdateStatus()
    data class ReadyToInstall(val version: String, val notes: String, val apk: File) : UpdateStatus()
    data class Failed(val message: String) : UpdateStatus()
}

/**
 * In-app auto-update (same pattern as the established release flow):
 * - Checks GitHub Releases of brandonmathew/Words-Helper itself and
 *   downloads the APK in-app with its own downloader. NOT Android
 *   DownloadManager, no browser.
 * - SHA-256 verified against the .sha256 asset published with the
 *   release (asset name + ".sha256").
 * - Channel switch: STABLE = latest non-prerelease, BETA = latest
 *   prerelease.
 * - Once a download is verified, the activity launches the system
 *   installer immediately — there is no in-app Install button
 *   (issue #60). The only tap left is the Android installer's own;
 *   a sideloaded app cannot install silently.
 */
object AppUpdater {

    private const val RELEASES_API =
        "https://api.github.com/repos/brandonmathew/Words-Helper/releases?per_page=30"
    private val executor = Executors.newSingleThreadExecutor()

    fun installedVersion(context: Context): String =
        try {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.0.0"
        } catch (_: Exception) {
            "0.0.0"
        }

    /** Compare semver-ish names: "1.0.0-beta.2" > "1.0.0-beta.1", release > its betas. */
    fun compareVersions(a: String, b: String): Int =
        com.makoallc.wordshelper.core.compareVersions(a, b)

    fun check(
        context: Context,
        channel: UpdateChannel,
        autoDownload: Boolean = true,
        callback: (UpdateStatus) -> Unit,
    ) {
        val appContext = context.applicationContext
        executor.execute {
            callback(UpdateStatus.Checking())
            try {
                val releases = JSONArray(get(RELEASES_API))
                val release = pickRelease(releases, channel)
                    ?: run {
                        callback(
                            UpdateStatus.UpToDate(
                                "No ${channel.name.lowercase()} release published yet",
                            ),
                        )
                        return@execute
                    }
                val tag = release.optString("tag_name")
                val latest = tag.removePrefix("v")
                val current = installedVersion(appContext)
                when (val cmp = compareVersions(latest, current)) {
                    0 -> callback(UpdateStatus.UpToDate("Up to date ($current)"))
                    else -> if (cmp < 0) {
                        callback(
                            UpdateStatus.UpToDate(
                                if (channel == UpdateChannel.STABLE) {
                                    "Installed $current is newer than the latest stable " +
                                        "$latest. A beta cannot be replaced by an older " +
                                        "stable; the next stable will install normally."
                                } else {
                                    "Installed $current is newer than the latest beta $latest"
                                },
                            ),
                        )
                    } else {
                        if (!autoDownload) {
                            callback(UpdateStatus.UpToDate("Update available: $latest"))
                            return@execute
                        }
                        val assets = release.optJSONArray("assets") ?: JSONArray()
                        var apkName: String? = null
                        var apkUrl: String? = null
                        var shaUrl: String? = null
                        for (i in 0 until assets.length()) {
                            val asset = assets.getJSONObject(i)
                            val name = asset.optString("name")
                            if (name.startsWith("WordsHelper-") && name.endsWith(".apk")) {
                                apkName = name
                                apkUrl = asset.optString("browser_download_url")
                            }
                            if (apkName != null && name == apkName + ".sha256") {
                                shaUrl = asset.optString("browser_download_url")
                            }
                        }
                        // Second pass in case the .sha256 asset was listed first.
                        if (shaUrl == null && apkName != null) {
                            for (i in 0 until assets.length()) {
                                val asset = assets.getJSONObject(i)
                                if (asset.optString("name") == apkName + ".sha256") {
                                    shaUrl = asset.optString("browser_download_url")
                                }
                            }
                        }
                        if (apkUrl == null || apkName == null) {
                            callback(UpdateStatus.Failed("Release $tag has no APK asset"))
                            return@execute
                        }
                        val dir = File(appContext.cacheDir, "updates").also { it.mkdirs() }
                        val apkFile = File(dir, apkName)
                        download(apkUrl, apkFile) { pct ->
                            callback(UpdateStatus.Downloading(latest, pct))
                        }
                        if (shaUrl == null) {
                            apkFile.delete()
                            callback(
                                UpdateStatus.Failed(
                                    "Release $tag has no .sha256 asset for $apkName; " +
                                        "download discarded",
                                ),
                            )
                            return@execute
                        }
                        val expected = get(shaUrl).trim()
                            .split(Regex("\\s+")).firstOrNull()?.lowercase()
                        val actual = sha256(apkFile)
                        if (expected == null || expected != actual) {
                            apkFile.delete()
                            callback(
                                UpdateStatus.Failed(
                                    "SHA-256 mismatch for $latest; download discarded",
                                ),
                            )
                            return@execute
                        }
                        callback(
                            UpdateStatus.ReadyToInstall(
                                latest,
                                release.optString("body").take(2000),
                                apkFile,
                            ),
                        )
                    }
                }
            } catch (e: Exception) {
                callback(UpdateStatus.Failed("Update check failed: ${e.message}"))
            }
        }
    }

    /**
     * Issue #53: do NOT take the first array match — the releases API
     * does not return this repo's releases in version order (the array
     * currently starts with v1.0.0-beta.9). Pick the channel's release
     * with the highest version via the core picker.
     */
    private fun pickRelease(releases: JSONArray, channel: UpdateChannel): JSONObject? {
        val infos = ArrayList<ReleaseInfo>(releases.length())
        for (i in 0 until releases.length()) {
            val r = releases.getJSONObject(i)
            infos.add(
                ReleaseInfo(
                    tag = r.optString("tag_name"),
                    prerelease = r.optBoolean("prerelease"),
                    draft = r.optBoolean("draft"),
                ),
            )
        }
        val picked = pickLatestRelease(infos, betaChannel = channel == UpdateChannel.BETA)
            ?: return null
        for (i in 0 until releases.length()) {
            val r = releases.getJSONObject(i)
            if (r.optString("tag_name") == picked.tag) return r
        }
        return null
    }

    fun installIntent(context: Context, apk: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            context.packageName + ".fileprovider",
            apk,
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun get(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("User-Agent", "WordsHelper-Updater")
        conn.connectTimeout = 15000
        conn.readTimeout = 30000
        return conn.inputStream.bufferedReader().use { it.readText() }
    }

    private fun download(url: String, dest: File, progress: (Int) -> Unit) {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.setRequestProperty("User-Agent", "WordsHelper-Updater")
        conn.connectTimeout = 15000
        conn.readTimeout = 60000
        val total = conn.contentLengthLong
        conn.inputStream.use { input ->
            dest.outputStream().use { output ->
                val buf = ByteArray(64 * 1024)
                var readTotal = 0L
                var n: Int
                var lastPct = -1
                while (input.read(buf).also { n = it } >= 0) {
                    if (n == 0) continue
                    output.write(buf, 0, n)
                    readTotal += n
                    if (total > 0) {
                        val pct = (readTotal * 100 / total).toInt()
                        if (pct != lastPct) {
                            lastPct = pct
                            progress(pct)
                        }
                    }
                }
            }
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            var n: Int
            while (input.read(buf).also { n = it } >= 0) {
                if (n > 0) digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
