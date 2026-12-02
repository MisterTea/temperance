package org.temperance.app

import android.app.AlertDialog
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.os.Looper
import android.widget.Button
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    private class FakeHttpConnection(
        url: String,
        private val status: Int,
        private val body: ByteArray = ByteArray(0),
        private val headers: Map<String, String> = emptyMap(),
    ) : HttpURLConnection(URL(url)) {
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getInputStream(): InputStream = ByteArrayInputStream(body)
        override fun getHeaderField(name: String?): String? = headers[name]
        override fun getContentLengthLong(): Long = body.size.toLong()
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
}
