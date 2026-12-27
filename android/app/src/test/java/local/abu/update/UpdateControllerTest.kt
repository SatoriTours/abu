package local.abu.update

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import local.abu.ui.components.updateStatus
import kotlin.test.AfterTest
import kotlin.test.assertContains
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val APK_TEXT = "apk-bytes"

private fun identityOf(
    versionCode: Long,
    versionName: String = "0.1.0-commit." + versionCode,
    packageName: String = UpdateProtocol.PACKAGE_NAME,
    signers: List<String> = listOf(TEST_SHA),
) = ApkIdentity(packageName, versionCode, versionName, signers)

@OptIn(ExperimentalCoroutinesApi::class)
class UpdateControllerTest {
    private val root: File = Files.createTempDirectory("abu-update-controller").toFile()

    @AfterTest
    fun cleanup() {
        root.deleteRecursively()
    }

    private class FakeGateway(
        var permission: Boolean = true,
        private val launchOk: Boolean = true,
        private val permissionSettingsAvailable: Boolean = true,
    ) : UpdateInstallGateway {
        var permissionRequests = 0
        val launches = mutableListOf<File>()

        override fun canRequestPackageInstalls(): Boolean = permission

        override fun requestInstallPermission() {
            permissionRequests += 1
            check(permissionSettingsAvailable)
        }

        override fun launchInstaller(apk: File): Boolean {
            launches += apk
            return launchOk
        }
    }

    private fun metadata(channel: UpdateChannel, code: Long): ByteArray {
        val versionName = if (channel == UpdateChannel.STABLE) "0.1.0" else "0.1.0-commit." + code
        val apk = UpdateProtocol.expectedApkName(channel, versionName, code)
        return ("{\"schema\":1,\"channel\":\"" + channel.key + "\",\"versionCode\":" + code +
            ",\"versionName\":\"" + versionName + "\",\"commitSha\":\"" + TEST_COMMIT +
            "\",\"packageName\":\"local.abu\",\"apkName\":\"" + apk +
            "\",\"size\":" + APK_TEXT.toByteArray().size + ",\"sha256\":\"" + sha256Of(APK_TEXT.toByteArray()) + "\"}")
            .toByteArray()
    }

    private fun TestScope.newController(
        installed: ApkIdentity = identityOf(2398),
        installedChannel: UpdateChannel? = UpdateChannel.COMMIT,
        supported: Boolean = true,
        transport: FakeTransport = FakeTransport(),
        gateway: FakeGateway = FakeGateway(),
        inspect: (File) -> ApkIdentity? = { identityOf(2400) },
        store: InMemoryPreferenceStore = InMemoryPreferenceStore(),
        channel: UpdateChannel = UpdateChannel.STABLE,
        now: () -> Long = { 1_000_000L },
    ): UpdateController = UpdateController(
        scope = this,
        installed = { installed },
        installedChannel = { installedChannel },
        inspectApk = inspect,
        settings = UpdateSettings(store).also { it.saveChannel(channel) },
        transport = transport,
        downloader = UpdateDownloader(transport, File(root, "cache/update")),
        gateway = gateway,
        supported = supported,
        ioDispatcher = StandardTestDispatcher(testScheduler),
        clock = now,
    )

    private fun FakeTransport.serveRelease(channel: UpdateChannel, code: Long) {
        val body = metadata(channel, code)
        val versionName = if (channel == UpdateChannel.STABLE) "0.1.0" else "0.1.0-commit." + code
        val apkName = UpdateProtocol.expectedApkName(channel, versionName, code)
        val tag = if (channel == UpdateChannel.STABLE) "v0.1.0" else ReleaseLocator.COMMIT_BUILD_TAG
        val size = APK_TEXT.toByteArray().size
        val metadataName = if (channel == UpdateChannel.STABLE) "update.json" else "update-" + code + ".json"
        val updateAsset = "{\"name\":\"" + metadataName + "\",\"browser_download_url\":\"" +
            ReleaseLocator.assetUrl(tag, metadataName) + "\",\"size\":" + body.size + "}"
        val apkAsset = "{\"name\":\"" + apkName + "\",\"browser_download_url\":\"" +
            ReleaseLocator.assetUrl(tag, apkName) + "\",\"size\":" + size + "}"
        val index = "{\"draft\":false,\"prerelease\":" + (channel == UpdateChannel.COMMIT) +
            ",\"tag_name\":\"" + tag + "\",\"assets\":[" + updateAsset + "," + apkAsset + "]}"
        responses[ReleaseLocator.metadataUrl(channel)] = index.toByteArray()
        responses[ReleaseLocator.assetUrl(tag, metadataName)] = body
    }

    private fun FakeTransport.serveApk(release: UpdateRelease, body: String = APK_TEXT) {
        responses[ReleaseLocator.apkUrl(release)] = body.toByteArray()
    }

    @Test
    fun foregroundUiCancelsOnlyTheAutomaticCheckOnBackground() = runTest {
        val transport = FakeTransport()
        transport.serveRelease(UpdateChannel.COMMIT, 2400)
        val controller = newController(transport = transport, channel = UpdateChannel.COMMIT)
        controller.onAppForeground()
        assertEquals(UpdatePhase.Checking, controller.state.value.phase)
        controller.onAppBackground()
        advanceUntilIdle()
        assertEquals(UpdatePhase.Idle, controller.state.value.phase)
        assertTrue(transport.opened.isEmpty())

        controller.checkNow()
        controller.onAppBackground()
        advanceUntilIdle()
        assertIs<UpdatePhase.Available>(controller.state.value.phase)
    }

    @Test
    fun newerCommitBuildBecomesAvailableOnForeground() = runTest {
        val transport = FakeTransport()
        transport.serveRelease(UpdateChannel.COMMIT, 2400)
        val controller = newController(transport = transport, channel = UpdateChannel.COMMIT)
        controller.onAppForeground()
        advanceUntilIdle()
        val phase = assertIs<UpdatePhase.Available>(controller.state.value.phase)
        assertEquals(2400L, phase.release.versionCode)
        // 一次检查依次请求发行索引与 update.json。
        assertEquals(2, transport.opened.size)
        assertEquals(UpdateChannel.COMMIT, controller.state.value.selectedChannel)
        assertEquals(UpdateChannel.COMMIT, controller.state.value.installedChannel)
    }

    @Test
    fun automaticCheckIsThrottledButManualCheckIsNot() = runTest {
        val transport = FakeTransport()
        transport.serveRelease(UpdateChannel.COMMIT, 2400)
        val controller = newController(transport = transport, channel = UpdateChannel.COMMIT)
        controller.onAppForeground()
        advanceUntilIdle()
        controller.onAppForeground()
        advanceUntilIdle()
        assertEquals(2, transport.opened.size)
        controller.checkNow()
        advanceUntilIdle()
        assertEquals(4, transport.opened.size)
    }

    @Test
    fun autoCheckCanBeDisabled() = runTest {
        val transport = FakeTransport()
        val controller = newController(transport = transport, channel = UpdateChannel.COMMIT)
        controller.setAutoCheck(false)
        controller.onAppForeground()
        advanceUntilIdle()
        assertEquals(0, transport.opened.size)
        assertIs<UpdatePhase.Idle>(controller.state.value.phase)
        assertFalse(controller.state.value.autoCheckEnabled)
    }

    @Test
    fun channelWithoutReleaseShowsNotPublished() = runTest {
        val transport = FakeTransport()
        transport.failure = UpdateException(UpdateFailure.NOT_PUBLISHED, "no release")
        val controller = newController(transport = transport, channel = UpdateChannel.COMMIT)
        controller.checkNow()
        advanceUntilIdle()
        assertEquals(UpdatePhase.NotPublished, controller.state.value.phase)
    }

    @Test
    fun networkFailureIsShownAndRecordedForBackoff() = runTest {
        val transport = FakeTransport()
        transport.failure = UpdateException(UpdateFailure.NETWORK, "offline")
        val store = InMemoryPreferenceStore()
        val controller = newController(transport = transport, store = store, channel = UpdateChannel.COMMIT)
        controller.checkNow()
        advanceUntilIdle()
        val phase = assertIs<UpdatePhase.Failed>(controller.state.value.phase)
        assertEquals(UpdateFailure.NETWORK, phase.failure)
        assertEquals(false, UpdateSettings(store).load().lastCheckSucceeded)
    }

    @Test
    fun switchingChannelDropsTheInFlightCheckResult() = runTest {
        val transport = FakeTransport()
        transport.serveRelease(UpdateChannel.COMMIT, 2400)
        transport.serveRelease(UpdateChannel.STABLE, 2301)
        val controller = newController(transport = transport, channel = UpdateChannel.COMMIT)
        controller.checkNow()
        controller.selectChannel(UpdateChannel.STABLE)
        advanceUntilIdle()
        assertEquals(UpdateChannel.STABLE, controller.state.value.selectedChannel)
        assertEquals(UpdatePhase.Idle, controller.state.value.phase)
    }

    @Test
    fun stableChannelWaitsWhenInstalledCommitBuildIsNewer() = runTest {
        val transport = FakeTransport()
        transport.serveRelease(UpdateChannel.STABLE, 2301)
        val controller = newController(
            transport = transport,
            installed = identityOf(2398),
            installedChannel = UpdateChannel.COMMIT,
            channel = UpdateChannel.STABLE,
        )
        controller.checkNow()
        advanceUntilIdle()
        val phase = assertIs<UpdatePhase.WaitingForStable>(controller.state.value.phase)
        assertEquals(2301L, phase.latest.versionCode)
        assertEquals(2398L, phase.installedVersionCode)
    }

    @Test
    fun sameVersionIsUpToDate() = runTest {
        val transport = FakeTransport()
        transport.serveRelease(UpdateChannel.COMMIT, 2398)
        val controller = newController(transport = transport, channel = UpdateChannel.COMMIT)
        controller.checkNow()
        advanceUntilIdle()
        assertEquals(UpdatePhase.UpToDate, controller.state.value.phase)
    }

    @Test
    fun downloadReportsProgressThenReadyToInstall() = runTest {
        val transport = FakeTransport()
        val release = release()
        transport.serveRelease(UpdateChannel.COMMIT, 2400)
        transport.serveApk(release)
        val controller = newController(transport = transport, channel = UpdateChannel.COMMIT)
        controller.checkNow()
        advanceUntilIdle()
        controller.download()
        advanceUntilIdle()
        val phase = assertIs<UpdatePhase.ReadyToInstall>(controller.state.value.phase)
        assertEquals(2400L, phase.release.versionCode)
        assertTrue(File(phase.filePath).isFile)
        assertEquals(2398L, controller.state.value.installedVersionCode)
    }

    @Test
    fun cancelledDownloadReturnsToAvailable() = runTest {
        val transport = FakeTransport()
        transport.serveRelease(UpdateChannel.COMMIT, 2400)
        transport.serveApk(release())
        val controller = newController(transport = transport, channel = UpdateChannel.COMMIT)
        controller.checkNow()
        advanceUntilIdle()
        controller.download()
        controller.cancelDownload()
        advanceUntilIdle()
        assertIs<UpdatePhase.Available>(controller.state.value.phase)
    }

    @Test
    fun corruptDownloadFailsWithChecksumMismatch() = runTest {
        val transport = FakeTransport()
        transport.serveRelease(UpdateChannel.COMMIT, 2400)
        transport.serveApk(release(), body = "apk-bytez")
        val controller = newController(transport = transport, channel = UpdateChannel.COMMIT)
        controller.checkNow()
        advanceUntilIdle()
        controller.download()
        advanceUntilIdle()
        val phase = assertIs<UpdatePhase.Failed>(controller.state.value.phase)
        assertEquals(UpdateFailure.CHECKSUM_MISMATCH, phase.failure)
    }

    @Test
    fun installAsksForPermissionThenLaunchesSystemInstaller() = runTest {
        val transport = FakeTransport()
        val gateway = FakeGateway(permission = false)
        transport.serveRelease(UpdateChannel.COMMIT, 2400)
        transport.serveApk(release())
        val controller = newController(transport = transport, gateway = gateway, channel = UpdateChannel.COMMIT)
        controller.checkNow()
        advanceUntilIdle()
        controller.download()
        advanceUntilIdle()
        controller.install()
        assertIs<UpdatePhase.AwaitingInstallPermission>(controller.state.value.phase)
        assertEquals(1, gateway.permissionRequests)
        assertTrue(gateway.launches.isEmpty())

        gateway.permission = true
        controller.install()
        assertIs<UpdatePhase.ReadyToInstall>(controller.state.value.phase)
        assertEquals(1, gateway.launches.size)
    }

    @Test
    fun settingsReportsUnavailableSystemPermissionAndInstallerWithoutFalseSuccess() = runTest {
        for (gateway in listOf(FakeGateway(permission = false, permissionSettingsAvailable = false),
            FakeGateway(launchOk = false))) {
            val transport = FakeTransport()
            transport.serveRelease(UpdateChannel.COMMIT, 2400)
            transport.serveApk(release())
            val controller = newController(transport = transport, gateway = gateway, channel = UpdateChannel.COMMIT)
            controller.checkNow()
            advanceUntilIdle()
            assertContains(updateStatus(controller.state.value.phase), "可更新")
            controller.download()
            advanceUntilIdle()
            assertContains(updateStatus(controller.state.value.phase), "系统安装器")
            controller.install()
            val failed = assertIs<UpdatePhase.Failed>(controller.state.value.phase)
            if (gateway.permission) {
                assertEquals(UpdateFailure.INSTALL_START_FAILED, failed.failure)
                assertContains(updateStatus(failed), "无法启动")
            } else {
                assertEquals(UpdateFailure.INSTALL_PERMISSION, failed.failure)
                assertContains(updateStatus(failed), "系统权限设置")
                assertTrue(gateway.launches.isEmpty())
            }
        }
    }

    @Test
    fun installRefusesAnApkWithAnotherCertificate() = runTest {
        val transport = FakeTransport()
        transport.serveRelease(UpdateChannel.COMMIT, 2400)
        transport.serveApk(release())
        val controller = newController(
            transport = transport,
            inspect = { identityOf(2400, signers = listOf("c".repeat(64))) },
            channel = UpdateChannel.COMMIT,
        )
        controller.checkNow()
        advanceUntilIdle()
        controller.download()
        advanceUntilIdle()
        controller.install()
        val phase = assertIs<UpdatePhase.Failed>(controller.state.value.phase)
        assertEquals(UpdateFailure.SIGNATURE_MISMATCH, phase.failure)
    }

    @Test
    fun unstableInstallationRefusesToCheckForUpdates() = runTest {
        val transport = FakeTransport()
        val controller = newController(
            transport = transport,
            installed = identityOf(2398, packageName = "local.abu.debug"),
            installedChannel = null,
            supported = false,
            channel = UpdateChannel.COMMIT,
        )
        assertFalse(controller.state.value.supported)
        controller.checkNow()
        advanceUntilIdle()
        val phase = assertIs<UpdatePhase.Failed>(controller.state.value.phase)
        assertEquals(UpdateFailure.INSTALL_UNSUPPORTED, phase.failure)
        assertEquals(0, transport.opened.size)
    }

    @Test
    fun dismissClearsTheFailureAndChannelPersists() = runTest {
        val transport = FakeTransport()
        transport.failure = UpdateException(UpdateFailure.NETWORK, "offline")
        val store = InMemoryPreferenceStore()
        val controller = newController(transport = transport, store = store, channel = UpdateChannel.COMMIT)
        controller.checkNow()
        advanceUntilIdle()
        assertIs<UpdatePhase.Failed>(controller.state.value.phase)
        controller.dismiss()
        assertEquals(UpdatePhase.Idle, controller.state.value.phase)

        controller.selectChannel(UpdateChannel.STABLE)
        assertEquals(UpdateChannel.STABLE, UpdateSettings(store).load().channel)
        assertEquals(UpdateChannel.STABLE, controller.state.value.selectedChannel)
    }
}
