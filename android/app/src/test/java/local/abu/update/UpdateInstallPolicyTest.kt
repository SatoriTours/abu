package local.abu.update

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private fun identity(
    versionCode: Long,
    versionName: String = "0.1.0-commit." + versionCode,
    packageName: String = UpdateProtocol.PACKAGE_NAME,
    signers: List<String> = listOf(TEST_SHA),
) = ApkIdentity(packageName, versionCode, versionName, signers)

class UpdateInstallPolicyTest {
    private val release = release()

    @Test
    fun newerApkWithPinnedCertificateIsInstallable() {
        val decision = UpdateInstallPolicy.evaluate(identity(2398), release, identity(2400))
        assertEquals(InstallDecision.Installable, decision)
    }

    @Test
    fun packageAndVersionMustMatchTheMetadata() {
        for ((installed, apk) in listOf(
            identity(2398) to identity(2400, packageName = "local.abu.debug"),
            identity(2398) to identity(2400, versionName = "0.1.0-commit.2398"),
            identity(2398) to identity(2402),
        )) {
            val decision = assertIs<InstallDecision.Refused>(UpdateInstallPolicy.evaluate(installed, release, apk))
            assertTrue(
                decision.failure in setOf(
                    UpdateFailure.PACKAGE_MISMATCH,
                    UpdateFailure.VERSION_MISMATCH,
                ),
                decision.toString(),
            )
        }
    }

    @Test
    fun certificateMustBeSingleAndPinnedOnBothSides() {
        for ((installed, apk) in listOf(
            identity(2398) to identity(2400, signers = listOf(TEST_SHA, TEST_SHA)),
            identity(2398) to identity(2400, signers = listOf("c".repeat(64))),
            identity(2398) to identity(2400, signers = emptyList()),
            identity(2398, signers = listOf("c".repeat(64))) to identity(2400),
            identity(2398, signers = emptyList()) to identity(2400),
        )) {
            val decision = assertIs<InstallDecision.Refused>(UpdateInstallPolicy.evaluate(installed, release, apk))
            assertEquals(UpdateFailure.SIGNATURE_MISMATCH, decision.failure)
        }
    }

    @Test
    fun debugInstallationCannotJoinTheUpdateChannel() {
        val decision = assertIs<InstallDecision.Refused>(
            UpdateInstallPolicy.evaluate(
                identity(2398, packageName = "local.abu.debug"),
                release,
                identity(2400),
            ),
        )
        assertEquals(UpdateFailure.INSTALL_UNSUPPORTED, decision.failure)
    }

    @Test
    fun equalOrLowerVersionIsRefusedAsDowngrade() {
        for (installedCode in listOf(2400L, 2402L)) {
            val decision = assertIs<InstallDecision.Refused>(
                UpdateInstallPolicy.evaluate(identity(installedCode), release, identity(2400)),
            )
            assertEquals(UpdateFailure.DOWNGRADE, decision.failure)
        }
    }
}
