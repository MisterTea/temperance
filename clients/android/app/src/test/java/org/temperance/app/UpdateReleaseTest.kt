package org.temperance.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class UpdateReleaseTest {
    private fun release(
        version: String,
        assetName: String = "temperance-$version-android.apk",
        prerelease: Boolean = version.contains("-beta."),
        draft: Boolean = false,
        url: String = "https://github.com/MisterTea/temperance/releases/download/v$version/$assetName",
        state: String = "uploaded",
        body: String = "Notes for $version",
    ): JSONObject = JSONObject()
        .put("tag_name", "v$version")
        .put("draft", draft)
        .put("prerelease", prerelease)
        .put("body", body)
        .put(
            "assets",
            JSONArray().put(
                JSONObject()
                    .put("name", assetName)
                    .put("state", state)
                    .put("browser_download_url", url),
            ),
        )

    @Test fun `parses and compares semantic versions including betas`() {
        val v056 = UpdateRelease.parseVersion("0.5.6")!!
        val v060b2 = UpdateRelease.parseVersion("0.6.0-beta.2")!!
        val v060b3 = UpdateRelease.parseVersion("0.6.0-beta.3")!!
        val v060 = UpdateRelease.parseVersion("0.6.0")!!
        val v0100 = UpdateRelease.parseVersion("0.10.0")!!

        assertTrue(v0100 > v060)
        assertTrue(v060 > v060b3)
        assertTrue(v060b3 > v060b2)
        assertTrue(v060b2 > v056)
        assertNull(UpdateRelease.parseVersion("0.2.0-rc.1"))
        assertNull(UpdateRelease.parseVersion("v0.6.0"))
        assertNull(UpdateRelease.parseVersion("01.2.3"))
        assertNull(UpdateRelease.parseVersion("99999999999999999999.0.0"))
    }

    @Test fun `stable build picks highest stable release and ignores drafts and prereleases`() {
        val releases = JSONArray()
            .put(release("0.6.0-beta.3", assetName = "temperance-0.6.0-beta.3-android-preview.apk"))
            .put(release("0.7.0", draft = true))
            .put(release("0.10.0"))
            .put(release("0.6.0"))
        val selected = UpdateRelease.select(releases, "0.5.6")
        assertNotNull(selected)
        assertEquals("0.10.0", selected!!.version)
        assertEquals("Notes for 0.10.0", selected.body)
    }

    @Test fun `beta build accepts newer beta preview and stable releases`() {
        val releases = JSONArray()
            .put(release("0.6.0-beta.2", assetName = "temperance-0.6.0-beta.2-android-preview.apk"))
            .put(release("0.6.0-beta.4", assetName = "temperance-0.6.0-beta.4-android-preview.apk"))
        val betaSelected = UpdateRelease.select(releases, "0.6.0-beta.3")
        assertEquals("0.6.0-beta.4", betaSelected?.version)

        releases.put(release("0.6.0"))
        val stableSelected = UpdateRelease.select(releases, "0.6.0-beta.3")
        assertEquals("0.6.0", stableSelected?.version)
    }

    @Test fun `ignores untrusted URLs, non-uploaded assets, and older versions`() {
        val releases = JSONArray()
            .put(release("0.6.0", url = "https://evil.example.com/temperance-0.6.0-android.apk"))
            .put(release("0.6.1", state = "starter"))
            .put(release("0.5.5"))
            .put(release("0.5.6"))
        assertNull(UpdateRelease.select(releases, "0.5.6"))
    }

    @Test fun `accepts app-release apk fallback and preserves higher candidate across pages`() {
        val page1 = JSONArray().put(release("0.8.0", assetName = "app-release.apk"))
        val best = UpdateRelease.select(page1, "0.5.6")
        assertEquals("0.8.0", best?.version)
        val page2 = JSONArray().put(release("0.7.0"))
        assertSame(best, UpdateRelease.select(page2, "0.5.6", best))
    }
}
