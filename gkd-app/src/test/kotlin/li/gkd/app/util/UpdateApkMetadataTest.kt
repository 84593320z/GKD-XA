package li.gkd.app.util

import org.junit.Assert.*
import org.junit.Test

class UpdateApkMetadataTest {
    private val installed = UpdateApkIdentity("li.gkd.app", 152, "1.5.1", setOf("trusted signer"))
    private val archive = installed.copy(versionCode = 153, versionName = "1.5.2")

    @Test fun githubTagsNeverInventAndroidVersionCode() {
        val release = GitHubRelease(
            tagName = "v1.5.2", body = "changes",
            assets = listOf(
                GitHubReleaseAsset("GKD-XA-v1.5.2.apk", 123, "https://example.invalid/update.apk"),
            ),
        ).toNewVersion()
        assertNull(release.versionCode)
        assertEquals("1.5.2", release.versionName)
        assertEquals("changes", release.releaseNotes)
        assertEquals(archive, validateUpdateApkIdentity(archive, installed, release.versionCode, release.versionName))
    }

    @Test fun verifiedApkVersionMustMatchExplicitChannelCode() {
        assertEquals(archive, validateUpdateApkIdentity(archive, installed, 153, "1.5.2"))
        assertRejected(archive, 10502)
    }

    @Test fun rejectsWrongPackageSignerEmptySignerAndDowngrade() {
        listOf(
            archive.copy(packageName = "other.package"),
            archive.copy(signerSha256 = setOf("untrusted signer")),
            archive.copy(signerSha256 = emptySet()),
            archive.copy(versionCode = 152),
            archive.copy(versionCode = 151),
            archive.copy(versionName = "1.5.3"),
            archive.copy(versionName = null),
        ).forEach { assertRejected(it) }
    }

    @Test fun githubDigestIsOptionalAndOnlySha256IsForwarded() {
        val asset = GitHubReleaseAsset(
            "GKD-XA-v1.5.2.apk", 123, "https://example.invalid/app.apk", "sha256:" + "ab".repeat(32),
        )
        assertEquals("ab".repeat(32), GitHubRelease("v1.5.2", assets = listOf(asset)).toNewVersion().sha256)
        assertNull(GitHubRelease("v1.5.2", assets = listOf(asset.copy(digest = "sha512:other"))).toNewVersion().sha256)
    }

    @Test fun githubReleaseSelectsOnlyTheExactCurrentTagApk() {
        val obsolete = GitHubReleaseAsset("GKD-XA-v1.5.1.apk", 111, "https://example.invalid/old.apk")
        val playStore = GitHubReleaseAsset("Play-v1.5.2.apk", 222, "https://example.invalid/play.apk")
        val current = GitHubReleaseAsset("GKD-XA-v1.5.2.apk", 333, "https://example.invalid/current.apk")

        val version = GitHubRelease(
            "v1.5.2",
            assets = listOf(obsolete, playStore, current),
        ).toNewVersion()

        assertEquals(current.browserDownloadUrl, version.downloadUrl)
        assertEquals(current.size, version.fileSize)
    }

    @Test fun githubReleaseRejectsMissingOrAmbiguousCurrentTagApk() {
        val other = GitHubReleaseAsset("GKD-XA-v1.5.1.apk", 123, "https://example.invalid/old.apk")
        val current = GitHubReleaseAsset("GKD-XA-v1.5.2.apk", 123, "https://example.invalid/current.apk")

        listOf(
            listOf(other),
            listOf(current, current.copy(browserDownloadUrl = "https://example.invalid/duplicate.apk")),
        ).forEach { assets ->
            try {
                GitHubRelease("v1.5.2", assets = assets).toNewVersion()
                fail("Release with missing or duplicate current APK was accepted")
            } catch (_: IllegalStateException) {
                // A published release must provide exactly one APK for its tag.
            }
        }
    }

    @Test fun semanticTagsCompareThreeComponentsAndPrereleaseBoundaries() {
        assertEquals(1, compareSemanticVersionTags("v1.5.10", "1.5.9"))
        assertEquals(1, compareSemanticVersionTags("9223372036854775808.0.0", "9223372036854775807.0.0"))
        assertEquals(1, compareSemanticVersionTags("1.6.0", "1.5.99"))
        assertEquals(1, compareSemanticVersionTags("1.5.2", "1.5.2-rc.9"))
        assertEquals(-1, compareSemanticVersionTags("1.5.2-rc.1", "1.5.2"))
        assertEquals(1, compareSemanticVersionTags("1.5.2-rc.2", "1.5.2-rc.1"))
        assertEquals(1, compareSemanticVersionTags("1.5.2-rc.10", "1.5.2-rc.2"))
        assertEquals(1, compareSemanticVersionTags("1.5.2-rc.999999999999999999999999999999999999999999999999999999999999", "1.5.2-rc.999999999999999999999999999999999999999999999999999999999998"))
        assertEquals(-1, compareSemanticVersionTags("1.5.2-rc.999999999999999999999999999999999999999999999999999999999998", "1.5.2-rc.1000000000000000000000000000000000000000000000000000000000000"))
        assertEquals(0, compareSemanticVersionTags("v1.5.2", "1.5.2"))
        assertEquals(0, compareSemanticVersionTags("v1.5.2+build", "1.5.2"))
        assertEquals(0, compareSemanticVersionTags("v1.5.2+build.7", "1.5.2+build.8"))
        assertEquals(1, compareSemanticVersionTags("1.5.2-rc.2+build.1", "1.5.2-rc.1+build.99"))
    }

    @Test fun stableReleasesCompareAgainstInstalledAppVersionName() {
        val currentCommitTime = 1_600_000_000_000L
        assertFalse(isNewerGitHubRelease("v1.5.8", "1.5.9", "2026-01-01T00:00:00Z", currentCommitTime))
        assertTrue(isNewerGitHubRelease("v1.5.10", "1.5.9", "2020-01-01T00:00:00Z", currentCommitTime))
        assertTrue(isNewerGitHubRelease("v9223372036854775808.0.0", "9223372036854775807.0.0", "2020-01-01T00:00:00Z", currentCommitTime))
        assertFalse(isNewerGitHubRelease("v1.5.9", "1.5.9", "2026-01-01T00:00:00Z", currentCommitTime))
        assertFalse(isNewerGitHubRelease("v1.5.9+build.2", "1.5.9+build.1", "2026-01-01T00:00:00Z", currentCommitTime))
    }

    @Test fun malformedTagsFallBackToTimestampComparison() {
        val currentCommitTime = 1_600_000_000_000L
        assertNull(compareSemanticVersionTags("v1.5.2-beta+", "v1.5.2"))
        assertNull(compareSemanticVersionTags("not-a-version", "v1.5.2"))
        listOf(
            "1.5.2-01", "1.5.2-rc.01", "1.5.2-00.1", "1.5.2-rc..1",
            "1.5.2+", "1.5.2+build..1", "1.5.2+build+other", "01.5.2",
        ).forEach { assertNull("Expected malformed SemVer tag to be rejected: $it", compareSemanticVersionTags(it, "1.5.2")) }
        assertTrue(isNewerGitHubRelease("v1.5.2-beta+", "1.5.2", "2021-01-01T00:00:00Z", currentCommitTime))
        assertTrue(isNewerGitHubRelease("v1.5.3", "1.5.2-beta+", "2021-01-01T00:00:00Z", currentCommitTime))
        assertTrue(isNewerGitHubRelease("1.5.2-rc.01", "1.5.2-rc.1", "2021-01-01T00:00:00Z", currentCommitTime))
        assertFalse(isNewerGitHubRelease("not-a-version", "1.5.2", "2020-01-01T00:00:00Z", currentCommitTime))
        assertFalse(isNewerGitHubRelease("not-a-version", "1.5.2", "2021-01-01T00:00:00Zgarbage", currentCommitTime))
        assertFalse(isNewerGitHubRelease("not-a-version", "1.5.2", "2020-13-01T00:00:00Z", currentCommitTime))
    }

    private fun assertRejected(candidate: UpdateApkIdentity, code: Int? = null) {
        try { validateUpdateApkIdentity(candidate, installed, code, "1.5.2"); fail("Untrusted APK accepted: $candidate") }
        catch (_: IllegalArgumentException) { }
    }
}
