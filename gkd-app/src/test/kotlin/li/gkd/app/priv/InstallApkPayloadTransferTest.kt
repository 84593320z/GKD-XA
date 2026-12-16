package li.gkd.app.priv

import android.content.pm.PackageInstaller
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.security.MessageDigest
import li.gkd.app.platform.InstallReconciliation
import li.gkd.app.platform.canFallbackToSystemInstaller
import li.gkd.app.platform.classifyInstallReconciliation
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class InstallApkPayloadTransferTest {
    @Test
    fun copiesExactApkSizeAndDigest() {
        val apk = "verified-test-apk".toByteArray()
        val output = ByteArrayOutputStream()

        val copied = InstallApkPayloadTransfer.copyAndVerify(
            input = ByteArrayInputStream(apk),
            output = output,
            expectedSize = apk.size.toLong(),
            expectedSha256 = apk.sha256(),
        )

        assertEquals(apk.size.toLong(), copied)
        assertArrayEquals(apk, output.toByteArray())
    }

    @Test
    fun rejectsTruncatedApkStream() {
        val expected = "complete-apk".toByteArray()
        val output = ByteArrayOutputStream()

        try {
            InstallApkPayloadTransfer.copyAndVerify(
                input = ByteArrayInputStream("complete".toByteArray()),
                output = output,
                expectedSize = expected.size.toLong(),
                expectedSha256 = expected.sha256(),
            )
            throw AssertionError("A short APK stream must fail")
        } catch (_: EOFException) {
            // The server must not mark the install session as written.
        }
    }

    @Test
    fun rejectsLongApkStreamAndDigestMismatch() {
        val expected = "apk".toByteArray()
        try {
            InstallApkPayloadTransfer.copyAndVerify(
                input = ByteArrayInputStream("apk-extra".toByteArray()),
                output = ByteArrayOutputStream(),
                expectedSize = expected.size.toLong(),
                expectedSha256 = expected.sha256(),
            )
            throw AssertionError("An oversized APK stream must fail")
        } catch (_: IOException) {
            // Expected.
        }

        try {
            InstallApkPayloadTransfer.copyAndVerify(
                input = ByteArrayInputStream(expected),
                output = ByteArrayOutputStream(),
                expectedSize = expected.size.toLong(),
                expectedSha256 = "0".repeat(64),
            )
            throw AssertionError("A mismatched APK digest must fail")
        } catch (_: IOException) {
            // Expected.
        }
    }

    @Test
    fun onlyKnownCommitAndTerminalStatesResolveAmbiguousInstallSafely() {
        assertEquals(
            InstallReconciliation.Installed,
            classifyInstallReconciliation(
                commitStarted = false,
                installedIdentityMatches = true,
                serverState = InstallSessionServerState.PRE_COMMIT,
            ),
        )
        assertEquals(
            InstallReconciliation.PreCommit,
            classifyInstallReconciliation(
                commitStarted = true,
                installedIdentityMatches = false,
                serverState = InstallSessionServerState.PRE_COMMIT,
            ),
        )
        assertEquals(
            InstallReconciliation.Installed,
            classifyInstallReconciliation(
                commitStarted = true,
                installedIdentityMatches = true,
                serverState = InstallSessionServerState.COMMITTING,
            ),
        )
        assertEquals(
            InstallReconciliation.Pending(InstallSessionServerState.COMMITTING),
            classifyInstallReconciliation(
                commitStarted = true,
                installedIdentityMatches = false,
                serverState = InstallSessionServerState.COMMITTING,
            ),
        )
        assertEquals(
            InstallReconciliation.Pending(null),
            classifyInstallReconciliation(
                commitStarted = true,
                installedIdentityMatches = false,
                serverState = null,
            ),
        )
        assertTrue(canFallbackToSystemInstaller(commitStarted = true, terminalFailure = true, preCommitAbandoned = false))
        assertTrue(canFallbackToSystemInstaller(commitStarted = true, terminalFailure = false, preCommitAbandoned = true))
        assertFalse(canFallbackToSystemInstaller(commitStarted = true, terminalFailure = false, preCommitAbandoned = false))
    }

    @Test
    fun recognizesAndroidPackageInstallerTerminalStatuses() {
        assertTrue(isTerminalInstallStatus(PackageInstaller.STATUS_SUCCESS))
        assertTrue(isTerminalInstallStatus(PackageInstaller.STATUS_FAILURE))
        assertTrue(isTerminalInstallStatus(PackageInstaller.STATUS_FAILURE_TIMEOUT))
        assertFalse(isTerminalInstallStatus(PackageInstaller.STATUS_PENDING_USER_ACTION))
        assertFalse(isTerminalInstallStatus(Int.MIN_VALUE))
    }

    private fun ByteArray.sha256(): String = MessageDigest.getInstance("SHA-256")
        .digest(this)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
