package org.temperance.app

import android.app.AlertDialog
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Build
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.fakes.RoboMenu
import org.robolectric.shadows.ShadowToast
import org.robolectric.shadows.ShadowVpnService

@RunWith(RobolectricTestRunner::class)
class AppUpdaterTest {
    private val app = TestApp.current

    @Before
    @After
    fun clearUpdaterPrefs() {
        app.getSharedPreferences("app-updater", android.content.Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    private class FakeHttpConnection(
        url: String,
        private val status: Int,
        private val body: ByteArray = ByteArray(0),
        private val headers: Map<String, String> = emptyMap(),
        private val declaredLength: Long = body.size.toLong(),
    ) : HttpURLConnection(URL(url)) {
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getInputStream(): InputStream = ByteArrayInputStream(body)
        override fun getHeaderField(name: String?): String? = headers[name]
        override fun getContentLengthLong(): Long = declaredLength
    }

    private fun releaseJson(version: String): ByteArray = JSONArray().put(
        JSONObject()
            .put("tag_name", "v$version")
            .put("draft", false)
            .put("prerelease", false)
            .put("body", "Bug fixes")
            .put(
                "assets",
                JSONArray().put(
                    JSONObject()
                        .put("name", "temperance-$version-android.apk")
                        .put("state", "uploaded")
                        .put("browser_download_url", "https://github.com/MisterTea/temperance/releases/download/v$version/temperance-$version-android.apk"),
                ),
            ),
    ).toString().toByteArray()

    @Test fun `checks GitHub releases, throttles automatic checks, and handles rate limits`() {
        var now = 10_000L
        var calls = 0
        var status = 200
        var response = releaseJson("0.9.0")
        val updater = AppUpdater(app, clock = { now }) { address ->
            calls++
            FakeHttpConnection(
                url = address,
                status = status,
                body = response,
                headers = if (status == 429) mapOf("Retry-After" to "120") else emptyMap(),
            )
        }
        updater.cleanup()

        fun checkSync(manual: Boolean = false, startup: Boolean = false): Result<UpdateRelease?> {
            var out: Result<UpdateRelease?>? = null
            val latch = CountDownLatch(1)
            updater.check(manual = manual, startup = startup) { out = it; latch.countDown() }
            assertTrue(latch.await(5, TimeUnit.SECONDS))
            return out!!
        }

        // First automatic check queries GitHub and finds 0.9.0.
        val first = checkSync(startup = true)
        assertEquals("0.9.0", first.getOrThrow()?.version)
        assertEquals(1, calls)

        // Second non-manual check within 4 hours reuses cached result without hitting GitHub.
        now += 60_000L
        val throttled = checkSync(manual = false)
        assertEquals("0.9.0", throttled.getOrThrow()?.version)
        assertEquals(1, calls)

        // Manual check bypasses the 4-hour interval.
        val manual = checkSync(manual = true)
        assertEquals("0.9.0", manual.getOrThrow()?.version)
        assertEquals(2, calls)

        // Rate limit sets backoff and fails immediately on subsequent check.
        status = 429
        val limited = checkSync(manual = true)
        assertTrue(limited.isFailure)
        assertEquals(3, calls)

        val backedOff = checkSync(manual = true)
        assertTrue(backedOff.isFailure)
        assertEquals(3, calls)

        // Trusted URL validation.
        assertTrue(AppUpdater.isTrustedUrl(URL("https://api.github.com/repos/MisterTea/temperance/releases")))
        assertTrue(AppUpdater.isTrustedUrl(URL("https://objects.githubusercontent.com/file.apk")))
        assertFalse(AppUpdater.isTrustedUrl(URL("http://github.com/file.apk")))
        assertFalse(AppUpdater.isTrustedUrl(URL("https://evil.example.com/file.apk")))
    }

    @Test fun `verifyApk rejects invalid or mismatched APKs`() {
        val updater = AppUpdater(app)
        val release = UpdateRelease("0.9.0", "", "https://github.com/MisterTea/temperance/releases/download/v0.9.0/temperance-0.9.0-android.apk", UpdateRelease.parseVersion("0.9.0")!!)
        val bogus = File(app.cacheDir, "bogus.apk").apply { writeText("not an apk") }
        val error = runCatching { updater.verifyApk(bogus, release) }.exceptionOrNull()
        assertNotNull(error)
        assertTrue(error!!.message!!.contains("Temperance update"))
        bogus.delete()
    }

    @Test fun `MainActivity check for updates button and menu show update and up-to-date dialogs`() {
        ShadowVpnService.setPrepareResult(null)
        app.transport = FakeServer()
        app.mode = "child"
        app.signIn(FakeServer.HOME, "alex", "correct horse")
        val release = UpdateRelease(
            version = "0.9.0",
            body = "Fresh update notes",
            url = "https://github.com/MisterTea/temperance/releases/download/v0.9.0/temperance-0.9.0-android.apk",
            parsed = UpdateRelease.parseVersion("0.9.0")!!,
        )
        app.fakeUpdater.nextCheck = Result.success(null)

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(activity.dialog)
        assertTrue(app.fakeUpdater.autoChecks >= 1)

        // Tap Check for updates button when already up to date.
        activity.findViewById<Button>(R.id.check_updates).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(ShadowToast.getTextOfLatestToast().contains("Checking for updates"))
        assertNotNull(activity.dialog)
        assertTrue(shadowOf(activity.dialog).message.toString().contains("up to date"))
        activity.dialog?.dismiss()

        // Overflow menu Check for updates when a newer release exists.
        app.fakeUpdater.nextCheck = Result.success(release)
        val menu = RoboMenu(activity).also { activity.onCreateOptionsMenu(it); activity.onPrepareOptionsMenu(it) }
        assertTrue(menu.findItem(R.id.menu_check_updates).isVisible)
        activity.onOptionsItemSelected(menu.findItem(R.id.menu_check_updates))
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(activity.dialog)
        assertEquals(activity.getString(R.string.update_available_title), shadowOf(activity.dialog).title.toString())
        assertTrue(shadowOf(activity.dialog).message.toString().contains("0.9.0"))

        // Tapping Update now triggers downloadAndVerify.
        activity.dialog!!.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("0.9.0", app.fakeUpdater.downloaded?.version)
        controller.pause().stop().destroy()
    }

    @Test fun `ParentActivity menu exposes Check for updates`() {
        app.mode = "parent"
        app.fakeUpdater.nextCheck = Result.failure(IllegalStateException("offline"))
        val controller = Robolectric.buildActivity(ParentActivity::class.java).setup()
        val activity = controller.get()
        shadowOf(Looper.getMainLooper()).idle()
        // Automatic failure stays silent.
        assertNull(activity.dialog)

        // Manual check reports the error.
        val menu = RoboMenu(activity).also { activity.onCreateOptionsMenu(it); activity.onPrepareOptionsMenu(it) }
        assertTrue(menu.findItem(R.id.menu_check_updates).isVisible)
        activity.onOptionsItemSelected(menu.findItem(R.id.menu_check_updates))
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(activity.dialog)
        assertTrue(shadowOf(activity.dialog).message.toString().contains("offline"))
        controller.pause().stop().destroy()
    }

    @Test fun `shouldPromptAutomatically prompts once per version and readLimited enforces size cap`() {
        val updater = AppUpdater(app)
        assertTrue(updater.shouldPromptAutomatically("0.9.0"))
        assertFalse(updater.shouldPromptAutomatically("0.9.0"))
        assertTrue(updater.shouldPromptAutomatically("0.9.1"))

        val small = AppUpdater.readLimited(ByteArrayInputStream("hello".toByteArray()), 10)
        assertEquals("hello", String(small))
        val err = runCatching {
            AppUpdater.readLimited(ByteArrayInputStream("01234567890".toByteArray()), 5)
        }.exceptionOrNull()
        assertNotNull(err)
        assertTrue(err!!.message!!.contains("too large"))
    }

    @Test fun `connect handles redirects, missing location, redirect loops, HTTP errors, and X-RateLimit-Reset`() {
        var now = 1_000_000L
        fun checkOnce(fetcher: (String) -> HttpURLConnection): Result<UpdateRelease?> {
            // Clear rate-limit prefs between cases.
            app.getSharedPreferences("app-updater", android.content.Context.MODE_PRIVATE).edit().clear().commit()
            val updater = AppUpdater(app, clock = { now }, fetcher = fetcher)
            var out: Result<UpdateRelease?>? = null
            val latch = CountDownLatch(1)
            updater.check(manual = true) { out = it; latch.countDown() }
            assertTrue(latch.await(5, TimeUnit.SECONDS))
            return out!!
        }

        // Redirect to trusted URL succeeds.
        var step = 0
        val redirected = checkOnce { addr ->
            step++
            if (step == 1) FakeHttpConnection(addr, 302, headers = mapOf("Location" to "https://github.com/releases.json"))
            else FakeHttpConnection(addr, 200, body = releaseJson("0.9.1"))
        }
        assertEquals("0.9.1", redirected.getOrThrow()?.version)

        // Redirect to untrusted URL fails.
        val untrusted = checkOnce { addr ->
            FakeHttpConnection(addr, 302, headers = mapOf("Location" to "https://evil.example.com/x.json"))
        }
        assertTrue(untrusted.exceptionOrNull()!!.message!!.contains("Untrusted"))

        // Redirect missing Location header fails.
        val missingLoc = checkOnce { addr -> FakeHttpConnection(addr, 302) }
        assertTrue(missingLoc.exceptionOrNull()!!.message!!.contains("Missing update redirect"))

        // Too many redirects fails.
        val loop = checkOnce { addr ->
            FakeHttpConnection(addr, 302, headers = mapOf("Location" to "https://api.github.com/loop"))
        }
        assertTrue(loop.exceptionOrNull()!!.message!!.contains("Too many update redirects"))

        // HTTP 500 fails.
        val serverErr = checkOnce { addr -> FakeHttpConnection(addr, 500) }
        assertTrue(serverErr.exceptionOrNull()!!.message!!.contains("HTTP 500"))

        // HTTP 403 with X-RateLimit-Reset sets rate limit.
        val rateLimited = checkOnce { addr ->
            FakeHttpConnection(addr, 403, headers = mapOf("X-RateLimit-Reset" to "${(now / 1000) + 7200}"))
        }
        assertTrue(rateLimited.exceptionOrNull()!!.message!!.contains("rate limit"))
    }

    @Test fun `downloadAndVerify handles interrupted downloads, verification failures, and install flows`() {
        val release = UpdateRelease(
            version = "0.9.0",
            body = "Notes",
            url = "https://github.com/MisterTea/temperance/releases/download/v0.9.0/temperance-0.9.0-android.apk",
            parsed = UpdateRelease.parseVersion("0.9.0")!!,
        )

        fun downloadSync(updater: AppUpdater, rel: UpdateRelease = release): Result<File> {
            var out: Result<File>? = null
            val latch = CountDownLatch(1)
            updater.downloadAndVerify(rel) { out = it; latch.countDown() }
            assertTrue(latch.await(5, TimeUnit.SECONDS))
            return out!!
        }

        // Interrupted download (declaredLength > actual bytes).
        val interruptedUpdater = AppUpdater(app) { addr ->
            FakeHttpConnection(addr, 200, body = "abc".toByteArray(), declaredLength = 100L)
        }
        val interrupted = downloadSync(interruptedUpdater)
        assertTrue(interrupted.exceptionOrNull()!!.message!!.contains("interrupted"))

        // Untrusted download URL fails.
        val badRelease = release.copy(url = "http://example.com/bad.apk")
        val badRes = downloadSync(interruptedUpdater, badRelease)
        assertTrue(badRes.exceptionOrNull()!!.message!!.contains("Untrusted"))

        // Download reaches verifyApk and fails on bogus APK bytes.
        val bogusUpdater = AppUpdater(app) { addr ->
            FakeHttpConnection(addr, 200, body = "not-an-apk".toByteArray())
        }
        val bogusRes = downloadSync(bogusUpdater)
        assertTrue(bogusRes.exceptionOrNull()!!.message!!.contains("Temperance update"))

        // launchInstall and onInstallPermissionResult flows.
        val controller = Robolectric.buildActivity(ParentActivity::class.java).setup()
        val activity = controller.get()
        val pm = shadowOf(activity.packageManager)

        // When permission is NOT granted: launchInstall opens unknown-app-sources settings.
        pm.setCanRequestPackageInstalls(false)
        bogusUpdater.launchInstall(activity, 1001, 1002)
        val started = shadowOf(activity).nextStartedActivityForResult
        assertNotNull(started)
        assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, started.intent.action)
        assertEquals(1001, started.requestCode)

        // onInstallPermissionResult when still denied returns guidance string.
        val deniedMsg = bogusUpdater.onInstallPermissionResult(activity, 1002)
        assertNotNull(deniedMsg)
        assertTrue(deniedMsg!!.isNotEmpty())

        // When permission IS granted but no verified APK is ready, returns error message.
        pm.setCanRequestPackageInstalls(true)
        val missingMsg = bogusUpdater.onInstallPermissionResult(activity, 1002)
        assertNotNull(missingMsg)
        assertTrue(missingMsg!!.contains("missing"))
        bogusUpdater.onInstallerFinished()
        controller.pause().stop().destroy()
    }

    @Test
    @Config(sdk = [27])
    fun `verifyApk validates version and signing certificates on API 27`() {
        val pm = shadowOf(app.packageManager)
        val sigA = Signature("30820122300d06092a864886f70d01010105000382010f00")
        val sigB = Signature("30820122300d06092a864886f70d01010105000382010f01")
        @Suppress("DEPRECATION")
        val installed = app.packageManager.getPackageInfo(app.packageName, 0).apply {
            versionName = "0.5.6"
            versionCode = 7
            signatures = arrayOf(sigA)
        }
        pm.installPackage(installed)

        val updater = AppUpdater(app)
        val apkFile = File(app.cacheDir, "test-update.apk").apply { writeBytes("apk".toByteArray()) }
        val release = UpdateRelease("0.9.0", "", "https://github.com/MisterTea/temperance/releases/download/v0.9.0/temperance-0.9.0-android.apk", UpdateRelease.parseVersion("0.9.0")!!)

        // Wrong versionCode -> rejected.
        @Suppress("DEPRECATION")
        val lowCode = PackageInfo().apply {
            packageName = app.packageName
            versionName = "0.9.0"
            versionCode = 7
            signatures = arrayOf(sigA)
        }
        pm.setPackageArchiveInfo(apkFile.absolutePath, lowCode)
        val verErr = runCatching { updater.verifyApk(apkFile, release) }.exceptionOrNull()
        assertNotNull(verErr)
        assertTrue(verErr!!.message!!.contains("version"))

        // Wrong signer -> rejected.
        @Suppress("DEPRECATION")
        val wrongSig = PackageInfo().apply {
            packageName = app.packageName
            versionName = "0.9.0"
            versionCode = 8
            signatures = arrayOf(sigB)
        }
        pm.setPackageArchiveInfo(apkFile.absolutePath, wrongSig)
        val sigErr = runCatching { updater.verifyApk(apkFile, release) }.exceptionOrNull()
        assertNotNull(sigErr)
        assertTrue(sigErr!!.message!!.contains("signing certificate"))

        // Matching package, higher versionCode, matching signer -> passes!
        @Suppress("DEPRECATION")
        val good = PackageInfo().apply {
            packageName = app.packageName
            versionName = "0.9.0"
            versionCode = 8
            signatures = arrayOf(sigA)
        }
        pm.setPackageArchiveInfo(apkFile.absolutePath, good)
        updater.verifyApk(apkFile, release)
        apkFile.delete()
    }
}
