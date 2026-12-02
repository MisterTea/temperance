package org.temperance.app

import org.json.JSONArray

/** Pure release selection and semantic version comparison shared by the updater and JVM tests. */
data class UpdateRelease(
    val version: String,
    val body: String,
    val url: String,
    val parsed: SemVer,
) {
    data class SemVer(
        val major: Int,
        val minor: Int,
        val patch: Int,
        val beta: Int? = null,
    ) : Comparable<SemVer> {
        val isPrerelease: Boolean get() = beta != null

        override fun compareTo(other: SemVer): Int {
            if (major != other.major) return major.compareTo(other.major)
            if (minor != other.minor) return minor.compareTo(other.minor)
            if (patch != other.patch) return patch.compareTo(other.patch)
            val a = beta ?: Int.MAX_VALUE
            val b = other.beta ?: Int.MAX_VALUE
            return a.compareTo(b)
        }
    }

    companion object {
        private val VERSION_RE = Regex("^(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)(?:-beta\\.(0|[1-9]\\d*))?$")
        private const val REPO_PATH = "mistertea/temperance"

        fun parseVersion(raw: String): SemVer? {
            val match = VERSION_RE.matchEntire(raw.trim()) ?: return null
            return try {
                val major = match.groupValues[1].toInt()
                val minor = match.groupValues[2].toInt()
                val patch = match.groupValues[3].toInt()
                val betaStr = match.groupValues[4]
                val beta = if (betaStr.isEmpty()) null else betaStr.toInt()
                SemVer(major, minor, patch, beta)
            } catch (_: NumberFormatException) {
                null
            }
        }

        fun select(releases: JSONArray, installedVersion: String, best: UpdateRelease? = null): UpdateRelease? {
            val installed = parseVersion(installedVersion) ?: return best
            val allowPrerelease = installed.isPrerelease
            var candidate = best

            for (i in 0 until releases.length()) {
                val release = releases.optJSONObject(i) ?: continue
                if (release.optBoolean("draft")) continue
                val isPrerelease = release.optBoolean("prerelease")
                if (isPrerelease && !allowPrerelease) continue

                val tag = release.optString("tag_name")
                if (!tag.startsWith("v")) continue
                val version = tag.substring(1)
                val parsed = parseVersion(version) ?: continue
                if (parsed.isPrerelease && !allowPrerelease) continue
                if (parsed <= installed) continue
                if (candidate != null && parsed <= candidate.parsed) continue

                val assets = release.optJSONArray("assets") ?: continue
                val expectedPrefix = "https://github.com/$REPO_PATH/releases/download/${tag.lowercase()}/"
                val preferredNames = buildList {
                    add("temperance-$version-android.apk")
                    add("app-release.apk")
                    if (allowPrerelease) add("temperance-$version-android-preview.apk")
                }

                var chosenUrl: String? = null
                for (expectedName in preferredNames) {
                    for (j in 0 until assets.length()) {
                        val asset = assets.optJSONObject(j) ?: continue
                        val name = asset.optString("name")
                        val state = asset.optString("state")
                        val url = asset.optString("browser_download_url")
                        if (name == expectedName && state == "uploaded" && url.lowercase().startsWith(expectedPrefix)) {
                            chosenUrl = url
                            break
                        }
                    }
                    if (chosenUrl != null) break
                }

                if (chosenUrl != null) {
                    candidate = UpdateRelease(
                        version = version,
                        body = release.optString("body", ""),
                        url = chosenUrl,
                        parsed = parsed,
                    )
                }
            }
            return candidate
        }
    }
}
