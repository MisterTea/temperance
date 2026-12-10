package org.temperance.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray

/**
 * Checks GitHub Releases for newer signed Temperance Android APKs, verifies package name,
 * version, and signing certificate match against the installed app, and launches Android's
 * package installer via FileProvider.
 */
open class AppUpdater(
    private val context: Context,
    private val clock: () -> Long = System::currentTimeMillis,
    private val fetcher: (String) -> HttpURLConnection = ::openHttpsConnection,
) {
    private val executor = Executors.newSingleThreadExecutor()
    private val checking = AtomicBoolean(false)
    private val installing = AtomicBoolean(false)

    @Volatile var available: UpdateRelease? = null
        private set
    @Volatile private var ready: File? = null
    @Volatile private var promptedVersion: String? = null

    private fun prefs(): SharedPreferences =
        context.getSharedPreferences("app-updater", Context.MODE_PRIVATE)

    private fun cacheDir(): File = File(context.cacheDir, "updates").apply { mkdirs() }

    /** Removes any cached APKs from previous runs so downloads are always freshly verified. */
    fun cleanup() {
        cacheDir().listFiles()?.forEach { it.delete() }
    }

    /** Returns true the first time a given version is shown for an automatic prompt. */
    fun shouldPromptAutomatically(version: String): Boolean {
        if (promptedVersion == version) return false
        promptedVersion = version
        return true
    }

    fun installedVersionName(): String = installedInfo().versionName ?: ""

    /**
     * Checks GitHub Releases for an update.
     * - If [manual] is true, always queries GitHub (unless currently rate-limited).
     * - If [startup] is true, queries GitHub once on app launch.
     * - Otherwise respects the 4-hour check interval.
     */
    open fun check(
        manual: Boolean = false,
        startup: Boolean = false,
        onResult: (Result<UpdateRelease?>) -> Unit,
    ) {
        if (!checking.compareAndSet(false, true)) {
            onResult(Result.failure(IllegalStateException("An update check is already running.")))
            return
        }
        executor.execute {
            val result = try {
                val now = clock()
                if (now < prefs().getLong(KEY_RATE_LIMIT_UNTIL, 0L)) {
                    throw IllegalStateException("GitHub rate limit reached. Try again later.")
                }
                val due = prefs().getLong(KEY_NEXT_CHECK, 0L)
                if (manual || startup || now >= due) {
                    prefs().edit().putLong(KEY_NEXT_CHECK, now + FOUR_HOURS_MS).apply()
                    val currentVersion = installedVersionName()
                    var candidate: UpdateRelease? = null
                    for (page in 1..10) {
                        val connection = connect("$RELEASES_API_URL?per_page=100&page=$page")
                        val releases = try {
                            connection.inputStream.use { input ->
                                JSONArray(String(readLimited(input, MAX_JSON_BYTES), StandardCharsets.UTF_8))
                            }
                        } finally {
                            connection.disconnect()
                        }
                        candidate = UpdateRelease.select(releases, currentVersion, candidate)
                        if (releases.length() < 100) break
                    }
                    available = candidate
                }
                Result.success(available)
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                checking.set(false)
            }
            onResult(result)
        }
    }

    /** Downloads and verifies the APK for [release], then calls [onReady] on a worker thread. */
    open fun downloadAndVerify(
        release: UpdateRelease,
        onResult: (Result<File>) -> Unit,
    ) {
        if (!installing.compareAndSet(false, true)) {
            onResult(Result.failure(IllegalStateException("An update is already being downloaded.")))
            return
        }
        executor.execute {
            val partial = File(cacheDir(), "update.part")
            val apk = File(cacheDir(), "update.apk")
            try {
                val connection = connect(release.url)
                try {
                    connection.inputStream.use { input ->
                        FileOutputStream(partial).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var total = 0L
                            while (true) {
                                val count = input.read(buffer)
                                if (count == -1) break
                                total += count
                                if (total > MAX_APK_BYTES) throw IllegalStateException("APK download is too large.")
                                output.write(buffer, 0, count)
                            }
                            val expectedLength = connection.contentLengthLong
                            if (expectedLength >= 0 && total != expectedLength) {
                                throw IllegalStateException("APK download was interrupted.")
                            }
                        }
                    }
                } finally {
                    connection.disconnect()
                }
                verifyApk(partial, release)
                if (apk.exists() && !apk.delete()) throw IllegalStateException("Cannot replace cached update.")
                if (!partial.renameTo(apk)) throw IllegalStateException("Cannot save downloaded update.")
                ready = apk
                onResult(Result.success(apk))
            } catch (e: Exception) {
                partial.delete()
                apk.delete()
                installing.set(false)
                onResult(Result.failure(e))
            }
        }
    }

    /** Requests unknown-app-sources permission if needed, or launches the system APK installer. */
    fun launchInstall(activity: Activity, requestPermissionCode: Int, requestInstallCode: Int) {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            val settings = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${activity.packageName}"),
            )
            @Suppress("DEPRECATION")
            activity.startActivityForResult(settings, requestPermissionCode)
        } else {
            launchInstaller(activity, requestInstallCode)
        }
    }

    /** Continues launching the installer after returning from unknown-app-sources settings. */
    fun onInstallPermissionResult(activity: Activity, requestInstallCode: Int): String? {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            installing.set(false)
            return activity.getString(R.string.update_permission_needed)
        }
        return try {
            launchInstaller(activity, requestInstallCode)
            null
        } catch (e: Exception) {
            installing.set(false)
            e.message ?: "Cannot launch installer."
        }
    }

    fun onInstallerFinished() {
        installing.set(false)
    }

    private fun launchInstaller(activity: Activity, requestInstallCode: Int) {
        val apk = ready?.takeIf { it.isFile }
            ?: throw IllegalStateException("Downloaded update is missing. Try again.")
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apk)
        @Suppress("DEPRECATION")
        val intent = Intent(Intent.ACTION_INSTALL_PACKAGE)
            .setData(uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .putExtra(Intent.EXTRA_RETURN_RESULT, true)
        @Suppress("DEPRECATION")
        activity.startActivityForResult(intent, requestInstallCode)
    }

    internal fun verifyApk(apk: File, expected: UpdateRelease) {
        val downloaded = context.packageManager.getPackageArchiveInfo(apk.absolutePath, signatureFlags())
        val current = installedInfo()
        if (downloaded == null || current.packageName != downloaded.packageName) {
            throw IllegalStateException("The APK is not a Temperance update.")
        }
        if (downloaded.versionName != expected.version || versionCode(downloaded) <= versionCode(current)) {
            throw IllegalStateException("APK version does not match the newer release.")
        }
        val trusted = signers(current)
        if (trusted.isEmpty() || trusted != signers(downloaded)) {
            throw IllegalStateException("APK signing certificate does not match this installation.")
        }
    }

    private fun connect(initialAddress: String): HttpURLConnection {
        var address = initialAddress
        for (redirects in 0 until 6) {
            val url = URL(address)
            if (!isTrustedUrl(url)) throw IllegalStateException("Untrusted update URL.")
            val connection = fetcher(address)
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 60_000
            connection.setRequestProperty("User-Agent", "Temperance-Android-Updater")
            val status = connection.responseCode
            if (status in 300..399) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location == null) throw IllegalStateException("Missing update redirect.")
                address = URL(url, location).toString()
                continue
            }
            if (status == 403 || status == 429) {
                var retry = clock() + ONE_HOUR_MS
                connection.getHeaderField("X-RateLimit-Reset")?.toLongOrNull()?.let {
                    retry = maxOf(retry, it * 1000L)
                }
                connection.getHeaderField("Retry-After")?.toLongOrNull()?.let {
                    retry = maxOf(retry, clock() + it * 1000L)
                }
                prefs().edit().putLong(KEY_RATE_LIMIT_UNTIL, retry).apply()
                connection.disconnect()
                throw IllegalStateException("GitHub rate limit reached. Try again later.")
            }
            if (status != 200) {
                connection.disconnect()
                throw IllegalStateException("GitHub returned HTTP $status")
            }
            return connection
        }
        throw IllegalStateException("Too many update redirects.")
    }

    @Suppress("DEPRECATION")
    private fun signatureFlags(): Int =
        if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

    private fun installedInfo(): PackageInfo =
        context.packageManager.getPackageInfo(context.packageName, signatureFlags())

    companion object {
        const val FOUR_HOURS_MS = 4 * 60 * 60 * 1000L
        private const val ONE_HOUR_MS = 60 * 60 * 1000L
        private const val MAX_JSON_BYTES = 10 * 1024 * 1024
        private const val MAX_APK_BYTES = 512L * 1024L * 1024L
        private const val KEY_NEXT_CHECK = "next_check"
        private const val KEY_RATE_LIMIT_UNTIL = "rate_limit_until"
        private const val RELEASES_API_URL = "https://api.github.com/repos/MisterTea/temperance/releases"

        internal fun isTrustedUrl(url: URL): Boolean {
            val host = url.host.lowercase()
            return url.protocol == "https" &&
                (host == "api.github.com" || host == "github.com" || host.endsWith(".githubusercontent.com"))
        }

        private fun openHttpsConnection(address: String): HttpURLConnection =
            URL(address).openConnection() as HttpURLConnection

        @Suppress("DEPRECATION")
        internal fun versionCode(info: PackageInfo): Long =
            if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

        @Suppress("DEPRECATION")
        internal fun signers(info: PackageInfo): Set<String> {
            val signatures = if (Build.VERSION.SDK_INT >= 28) {
                info.signingInfo?.apkContentsSigners
            } else {
                info.signatures
            }
            return signatures?.map { it.toCharsString() }?.toSet() ?: emptySet()
        }

        internal fun readLimited(input: InputStream, limit: Int): ByteArray {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                if (output.size() + count > limit) throw IllegalStateException("Release response is too large.")
                output.write(buffer, 0, count)
            }
            return output.toByteArray()
        }
    }
}
