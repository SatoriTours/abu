package local.abu.update

import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val APK_TEXT = "apk-bytes"
private const val BIG_APK_SIZE = 200_000
private const val WAIT_SECONDS = 5L

private fun releaseFor(channel: UpdateChannel, code: Long, body: ByteArray): UpdateRelease {
    val versionName = if (channel == UpdateChannel.STABLE) "0.1.0" else "0.1.0-commit." + code
    return UpdateRelease(
        channel = channel,
        versionCode = code,
        versionName = versionName,
        commitSha = TEST_COMMIT,
        apkName = UpdateProtocol.expectedApkName(channel, versionName, code),
        size = body.size.toLong(),
        sha256 = sha256Of(body),
    )
}

private fun metadataNameFor(release: UpdateRelease): String =
    if (release.channel == UpdateChannel.STABLE) "update.json" else "update-" + release.versionCode + ".json"

private fun metadataJson(release: UpdateRelease): ByteArray =
    ("{\"schema\":1,\"channel\":\"" + release.channel.key + "\",\"versionCode\":" + release.versionCode +
        ",\"versionName\":\"" + release.versionName + "\",\"commitSha\":\"" + release.commitSha +
        "\",\"packageName\":\"local.abu\",\"apkName\":\"" + release.apkName +
        "\",\"size\":" + release.size + ",\"sha256\":\"" + release.sha256 + "\"}").toByteArray()

private fun indexJson(release: UpdateRelease): ByteArray {
    val metadata = metadataJson(release)
    val metadataName = metadataNameFor(release)
    val updateAsset = "{\"name\":\"" + metadataName + "\",\"browser_download_url\":\"" +
        ReleaseLocator.assetUrl(release.tag, metadataName) + "\",\"size\":" + metadata.size + "}"
    val apkAsset = "{\"name\":\"" + release.apkName + "\",\"browser_download_url\":\"" +
        ReleaseLocator.assetUrl(release.tag, release.apkName) + "\",\"size\":" + release.size + "}"
    return ("{\"draft\":false,\"prerelease\":" + (release.channel == UpdateChannel.COMMIT) +
        ",\"tag_name\":\"" + release.tag + "\",\"assets\":[" + updateAsset + "," + apkAsset + "]}").toByteArray()
}

/** 一个合成发行的句柄：显式放行 gate 与“真的读完/关闭”的完成闩。 */
private class ReleaseHandle(
    val release: UpdateRelease,
    val indexUrl: String,
    val metadataUrl: String,
    val apkUrl: String,
    val metadataGate: CountDownLatch?,
    val apkEofGate: CountDownLatch?,
) {
    val metadataStarted = CountDownLatch(1)
    val metadataFinished = CountDownLatch(1)
    val apkStarted = CountDownLatch(1)
    val apkClosed = CountDownLatch(1)

    fun awaitMetadataStarted(): Boolean = metadataStarted.await(WAIT_SECONDS, TimeUnit.SECONDS)
    fun awaitMetadataFinished(): Boolean = metadataFinished.await(WAIT_SECONDS, TimeUnit.SECONDS)
    fun awaitApkStarted(): Boolean = apkStarted.await(WAIT_SECONDS, TimeUnit.SECONDS)
    fun awaitApkClosed(): Boolean = apkClosed.await(WAIT_SECONDS, TimeUnit.SECONDS)
}

private class GatedTransport : UpdateTransport {
    private val bodies = ConcurrentHashMap<String, ByteArray>()
    private val handles = ConcurrentHashMap<String, ReleaseHandle>()
    @Volatile var failMetadata: UpdateException? = null

    fun register(
        channel: UpdateChannel,
        code: Long,
        body: ByteArray = APK_TEXT.toByteArray(),
        metadataGate: CountDownLatch? = null,
        apkEofGate: CountDownLatch? = null,
    ): ReleaseHandle {
        val release = releaseFor(channel, code, body)
        val handle = ReleaseHandle(
            release = release,
            indexUrl = ReleaseLocator.metadataUrl(channel),
            metadataUrl = ReleaseLocator.assetUrl(release.tag, metadataNameFor(release)),
            apkUrl = ReleaseLocator.apkUrl(release),
            metadataGate = metadataGate,
            apkEofGate = apkEofGate,
        )
        bodies[handle.indexUrl] = indexJson(release)
        bodies[handle.metadataUrl] = metadataJson(release)
        bodies[handle.apkUrl] = body
        handles[handle.metadataUrl] = handle
        handles[handle.apkUrl] = handle
        return handle
    }

    override fun open(url: String, assetRequest: Boolean, maxBytes: Long): TransportResponse {
        val body = bodies[url] ?: throw UpdateException(UpdateFailure.NOT_PUBLISHED, "no fixture for " + url)
        val handle = handles[url] ?: return FakeBody(body)
        return when (url) {
            handle.metadataUrl -> {
                handle.metadataStarted.countDown()
                handle.metadataGate?.await(WAIT_SECONDS, TimeUnit.SECONDS)
                failMetadata?.let {
                    // 失败同样是“旧结果已经到达”，放行闩后调用方无需固定延时。
                    handle.metadataFinished.countDown()
                    throw it
                }
                FakeBody(body) { handle.metadataFinished.countDown() }
            }
            handle.apkUrl -> {
                handle.apkStarted.countDown()
                FakeBody(body, handle.apkEofGate) { handle.apkClosed.countDown() }
            }
            else -> FakeBody(body, null)
        }
    }

    private class FakeBody(
        private val body: ByteArray,
        private val eofGate: CountDownLatch? = null,
        private val onClose: () -> Unit = {},
    ) : TransportResponse {
        private var offset = 0
        override val status = 200
        override val contentLength: Long = body.size.toLong()
        override val finalUrl = "https://example.invalid/gated"

        override fun read(buffer: ByteArray): Int {
            if (offset >= body.size) {
                // 所有字节都已交付，但仍卡在 EOF 之前：用于复现“阻塞在 EOF 时取消”。
                eofGate?.await(WAIT_SECONDS, TimeUnit.SECONDS)
                return -1
            }
            val count = minOf(buffer.size, body.size - offset)
            body.copyInto(buffer, 0, offset, offset + count)
            offset += count
            return count
        }

        override fun close() = onClose()
    }
}

/** 由测试手动决定何时运行父调度器的续体，用来精确制造“IO 已返回、父协程尚未被唤醒”的窗口。 */
private class QueueDispatcher : CoroutineDispatcher() {
    private val queue = ArrayDeque<Runnable>()

    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
        synchronized(queue) { queue.addLast(block) }
    }

    fun runAll() {
        while (true) {
            val task = synchronized(queue) { queue.removeFirstOrNull() } ?: return
            task.run()
        }
    }
}

class UpdateControllerTimingTest {
    private val root: File = Files.createTempDirectory("abu-update-timing").toFile()

    @AfterTest
    fun cleanup() {
        root.deleteRecursively()
    }

    private class FakeGateway : UpdateInstallGateway {
        override fun canRequestPackageInstalls(): Boolean = true
        override fun requestInstallPermission() = Unit
        override fun launchInstaller(apk: File): Boolean = true
    }

    private fun cash(): File = File(root, "cache/update")

    private fun files(): List<String> = cash().listFiles().orEmpty().map { it.name }.sorted()

    private fun controller(scope: CoroutineScope, transport: UpdateTransport, store: InMemoryPreferenceStore = InMemoryPreferenceStore()) =
        UpdateController(
            scope = scope,
            installed = { ApkIdentity(UpdateProtocol.PACKAGE_NAME, 2398, "0.1.0-commit.2398", listOf(TEST_SHA)) },
            installedChannel = { UpdateChannel.COMMIT },
            inspectApk = { ApkIdentity(UpdateProtocol.PACKAGE_NAME, 2400, "0.1.0-commit.2400", listOf(TEST_SHA)) },
            settings = UpdateSettings(store).also { it.saveChannel(UpdateChannel.COMMIT) },
            transport = transport,
            downloader = UpdateDownloader(transport, cash()),
            gateway = FakeGateway(),
            supported = true,
            ioDispatcher = Dispatchers.IO,
            clock = { 1_000_000L },
        )

    private suspend fun awaitPhase(controller: UpdateController, predicate: (UpdatePhase) -> Boolean) {
        withTimeout(WAIT_SECONDS * 1000) {
            while (!predicate(controller.state.value.phase)) delay(10)
        }
    }

    @Test
    fun staleCheckSuccessAfterExplicitReleaseIsDropped() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val gate = CountDownLatch(1)
            val transport = GatedTransport()
            val handle = transport.register(UpdateChannel.COMMIT, 2400, metadataGate = gate)
            val store = InMemoryPreferenceStore()
            val controller = controller(scope, transport, store)
            controller.checkNow()
            assertTrue(handle.awaitMetadataStarted())
            controller.selectChannel(UpdateChannel.STABLE)
            gate.countDown()
            // 放行后等旧响应真的被读完，再断言：只在 started 处等待不足以证明结果已到达。
            assertTrue(handle.awaitMetadataFinished())
            delay(150)
            assertEquals(UpdatePhase.Idle, controller.state.value.phase)
            assertEquals(UpdateChannel.STABLE, controller.state.value.selectedChannel)
            assertNull(UpdateSettings(store).load().lastCheckAtMillis)
            assertNull(UpdateSettings(store).load().lastCheckSucceeded)
            assertEquals(0, UpdateSettings(store).load().consecutiveFailures)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun staleCheckFailureAfterExplicitReleaseIsDropped() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val gate = CountDownLatch(1)
            val transport = GatedTransport()
            transport.failMetadata = UpdateException(UpdateFailure.NETWORK, "offline")
            val handle = transport.register(UpdateChannel.COMMIT, 2400, metadataGate = gate)
            val store = InMemoryPreferenceStore()
            val controller = controller(scope, transport, store)
            controller.checkNow()
            assertTrue(handle.awaitMetadataStarted())
            controller.selectChannel(UpdateChannel.STABLE)
            gate.countDown()
            assertTrue(handle.awaitMetadataFinished())
            delay(50)
            assertEquals(UpdatePhase.Idle, controller.state.value.phase)
            assertNull(UpdateSettings(store).load().lastCheckSucceeded)
            assertEquals(0, UpdateSettings(store).load().consecutiveFailures)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun promptCancellationInTheDispatcherWindowKeepsNoTempFile() = runBlocking<Unit> {
        val parent = QueueDispatcher()
        val ioExecutor = Executors.newSingleThreadExecutor()
        val io = ioExecutor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + parent)
        try {
            val eofGate = CountDownLatch(1)
            val transport = GatedTransport()
            val handle = transport.register(UpdateChannel.COMMIT, 2400, apkEofGate = eofGate)
            val controller = UpdateController(
                scope = scope,
                installed = { ApkIdentity(UpdateProtocol.PACKAGE_NAME, 2398, "0.1.0-commit.2398", listOf(TEST_SHA)) },
                installedChannel = { UpdateChannel.COMMIT },
                inspectApk = { ApkIdentity(UpdateProtocol.PACKAGE_NAME, 2400, "0.1.0-commit.2400", listOf(TEST_SHA)) },
                settings = UpdateSettings(InMemoryPreferenceStore()).also { it.saveChannel(UpdateChannel.COMMIT) },
                transport = transport,
                downloader = UpdateDownloader(transport, cash()),
                gateway = FakeGateway(),
                supported = true,
                ioDispatcher = io,
                clock = { 1_000_000L },
            )
            controller.checkNow()
            parent.runAll()              // 启动检查 → 派发索引 IO
            withContext(io) { }          // 单线程 IO 的 FIFO 屏障：索引 IO 已结束
            parent.runAll()              // 父协程恢复 → 派发元数据 IO
            assertTrue(handle.awaitMetadataFinished())
            withContext(io) { }          // 元数据 IO 已结束
            parent.runAll()              // 父协程恢复 → 校验 + 提交 → Available
            awaitPhase(controller) { it is UpdatePhase.Available }

            controller.download()
            parent.runAll()              // 下载协程开始 → withContext(io) 后挂起
            assertTrue(handle.awaitApkStarted())
            awaitPhase(controller) { it is UpdatePhase.Downloading }
            eofGate.countDown()          // 让 IO 段把 stage 跑完
            assertTrue(handle.awaitApkClosed())
            withContext(io) { }          // IO 段已结束：结果已入队父调度器，但父协程还没被唤醒
            // 恰在这个窗口取消：旧实现会把 Staged 的资源所有权丢在 withContext 边界上。
            controller.cancelDownload()
            parent.runAll()              // 取消后的父续体（如果有）
            assertEquals(
                emptyList(),
                files().filter { it.contains(".part") },
                "窗口内取消不能留下本次私有的临时文件",
            )
        } finally {
            scope.cancel()
            io.close()
            ioExecutor.shutdown()
        }
    }

    @Test
    fun cancelledAtEofLeavesNoArtifactAndNoTempFile() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val eofGate = CountDownLatch(1)
            val transport = GatedTransport()
            val handle = transport.register(UpdateChannel.COMMIT, 2400, apkEofGate = eofGate)
            val controller = controller(scope, transport)
            controller.checkNow()
            awaitPhase(controller) { it is UpdatePhase.Available }
            controller.download()
            assertTrue(handle.awaitApkStarted())
            awaitPhase(controller) { it is UpdatePhase.Downloading }
            controller.cancelDownload()
            eofGate.countDown()
            assertTrue(handle.awaitApkClosed())
            delay(150)
            assertIs<UpdatePhase.Available>(controller.state.value.phase)
            assertEquals(emptyList(), files(), "取消后不能留下成品或临时文件")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun oldCancelledDownloadCannotDeleteOrOverrideTheNewOne() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val eofGate = CountDownLatch(1)
            val transport = GatedTransport()
            val old = transport.register(UpdateChannel.COMMIT, 2400, apkEofGate = eofGate)
            val controller = controller(scope, transport)
            controller.checkNow()
            awaitPhase(controller) { it is UpdatePhase.Available }
            controller.download()
            assertTrue(old.awaitApkStarted())
            controller.cancelDownload()

            // 旧下载仍阻塞在 EOF 时，新版本完成下载并提升为成品。
            val newer = transport.register(UpdateChannel.COMMIT, 2402, body = ByteArray(BIG_APK_SIZE) { 9 })
            controller.checkNow()
            awaitPhase(controller) { (it as? UpdatePhase.Available)?.release?.versionCode == 2402L }
            controller.download()
            awaitPhase(controller) { it is UpdatePhase.ReadyToInstall }
            assertTrue(files().contains(newer.release.apkName))

            eofGate.countDown()
            assertTrue(old.awaitApkClosed())
            delay(200)
            val phase = assertIs<UpdatePhase.ReadyToInstall>(controller.state.value.phase)
            assertEquals(2402L, phase.release.versionCode)
            assertTrue(files().contains(newer.release.apkName), files().toString())
            assertTrue(files().none { it == old.release.apkName }, files().toString())
            assertTrue(files().none { it.contains(".part") }, files().toString())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun finalArtifactAppearsOnlyAfterPromotion() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val eofGate = CountDownLatch(1)
            val transport = GatedTransport()
            val handle = transport.register(UpdateChannel.COMMIT, 2400, apkEofGate = eofGate)
            val controller = controller(scope, transport)
            controller.checkNow()
            awaitPhase(controller) { it is UpdatePhase.Available }
            controller.download()
            assertTrue(handle.awaitApkStarted())
            awaitPhase(controller) { it is UpdatePhase.Downloading }
            assertTrue(files().none { it.endsWith(".apk") }, files().toString())
            eofGate.countDown()
            awaitPhase(controller) { it is UpdatePhase.ReadyToInstall }
            assertTrue(files().contains(handle.release.apkName), files().toString())
            assertTrue(files().none { it.contains(".part") }, files().toString())
        } finally {
            scope.cancel()
        }
    }
}
