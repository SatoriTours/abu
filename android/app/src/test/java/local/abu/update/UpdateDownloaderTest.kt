package local.abu.update

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

const val TEST_SHA = "b659514d7810a3473c909e815d11db769a0a2068c6e408538c9222432af93fe6"
const val TEST_COMMIT = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

fun release(
    channel: UpdateChannel = UpdateChannel.COMMIT,
    versionCode: Long = 2400,
    body: ByteArray = "apk-bytes".toByteArray(),
    size: Long = body.size.toLong(),
    sha256: String = sha256Of(body),
): UpdateRelease {
    val versionName = if (channel == UpdateChannel.STABLE) "0.1.0" else "0.1.0-commit." + versionCode
    return UpdateRelease(
        channel = channel,
        versionCode = versionCode,
        versionName = versionName,
        commitSha = TEST_COMMIT,
        apkName = UpdateProtocol.expectedApkName(channel, versionName, versionCode),
        size = size,
        sha256 = sha256,
    )
}

fun sha256Of(body: ByteArray): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { byte -> "%02x".format(byte) }

class FakeTransport : UpdateTransport {
    val responses = mutableMapOf<String, ByteArray>()
    val opened = mutableListOf<String>()
    var failure: UpdateException? = null
    var contentLength: Long? = null

    override fun open(url: String, assetRequest: Boolean, maxBytes: Long): TransportResponse {
        opened += url
        failure?.let { throw it }
        val body = responses[url] ?: throw UpdateException(UpdateFailure.NOT_PUBLISHED, "no fixture for " + url)
        return FakeResponse(body, contentLength)
    }
}

class FakeResponse(
    private val body: ByteArray,
    declaredLength: Long? = null,
) : TransportResponse {
    private var offset = 0
    override val status = 200
    override val contentLength: Long = declaredLength ?: body.size.toLong()
    override val finalUrl = "https://example.invalid/fixture"

    override fun read(buffer: ByteArray): Int {
        if (offset >= body.size) return -1
        val count = minOf(buffer.size, body.size - offset)
        body.copyInto(buffer, 0, offset, offset + count)
        offset += count
        return count
    }

    override fun close() = Unit
}

class UpdateDownloaderTest {
    private val root: File = Files.createTempDirectory("abu-update-test").toFile()

    @AfterTest
    fun cleanup() {
        root.deleteRecursively()
    }

    private fun cache() = File(root, "cache/update")

    private fun downloader(transport: UpdateTransport) = UpdateDownloader(transport, cache())

    private fun stageAndPromote(transport: FakeTransport, release: UpdateRelease): File {
        transport.responses[ReleaseLocator.apkUrl(release)] = "apk-bytes".toByteArray()
        val staged = downloader(transport).stage(release)
        return downloader(transport).promote(staged)
    }

    private fun files(): List<String> = cache().listFiles().orEmpty().map { it.name }.sorted()

    @Test
    fun matchingApkIsStagedThenPromotedAndProgressReachesOneHundred() {
        val transport = FakeTransport()
        val release = release()
        transport.responses[ReleaseLocator.apkUrl(release)] = "apk-bytes".toByteArray()
        val progress = mutableListOf<Int>()
        val downloader = downloader(transport)
        val staged = downloader.stage(release, onProgress = { progress += it })
        assertEquals(100, progress.last())
        assertTrue(files().none { it.endsWith(".apk") }, "校验通过前不能出现任何最终成品")
        assertTrue(staged.file.name.contains(".part"))
        val file = downloader.promote(staged)
        assertEquals("apk-bytes", file.readText())
        assertEquals(listOf(release.apkName), files())
        assertTrue(transport.opened.single().startsWith("https://github.com/SatoriTours/abu/releases/download/"))
    }

    @Test
    fun declaredLengthMismatchIsRejectedBeforeWriting() {
        val transport = FakeTransport()
        val release = release()
        transport.responses[ReleaseLocator.apkUrl(release)] = "apk-bytes".toByteArray()
        transport.contentLength = release.size + 1
        val error = assertFailsWith<UpdateException> { downloader(transport).stage(release) }
        assertEquals(UpdateFailure.TRUNCATED, error.failure)
        assertEquals(emptyList(), files())
    }

    @Test
    fun truncatedOversizedAndCorruptedDownloadsLeaveNoFiles() {
        for (case in listOf(
            Triple("short", "apkb", UpdateFailure.TRUNCATED),
            Triple("long", "apk-bytes-extra", UpdateFailure.TOO_LARGE),
            Triple("corrupt", "apk-bitez", UpdateFailure.CHECKSUM_MISMATCH),
        )) {
            val transport = FakeTransport()
            val release = release()
            transport.responses[ReleaseLocator.apkUrl(release)] = case.second.toByteArray()
            if (case.first == "long") transport.contentLength = release.size
            val error = assertFailsWith<UpdateException> { downloader(transport).stage(release) }
            assertEquals(case.third, error.failure, case.first)
            assertEquals(emptyList(), files(), case.first)
        }
    }

    @Test
    fun cancelledDownloadLeavesNothingBehind() {
        val transport = FakeTransport()
        val release = release(body = ByteArray(200_000) { 7 })
        transport.responses[ReleaseLocator.apkUrl(release)] = ByteArray(200_000) { 7 }
        val error = assertFailsWith<UpdateException> {
            downloader(transport).stage(release, isCancelled = { true })
        }
        assertEquals(UpdateFailure.CANCELLED, error.failure)
        assertEquals(emptyList(), files())
    }

    @Test
    fun stagingNeverTouchesOtherRequestsOrArtifacts() {
        val cache = cache().apply { mkdirs() }
        File(cache, "Abu-commit-2402.apk").writeText("newer")
        File(cache, "Abu-commit-2398.apk").writeText("older")
        File(cache, "abu-update-orphan.part").writeText("someone else")
        File(cache, "keep.txt").writeText("keep")
        val transport = FakeTransport()
        val old = release(versionCode = 2400)
        stageAndPromote(transport, old)
        assertEquals(
            listOf("Abu-commit-2398.apk", "Abu-commit-2402.apk", "abu-update-orphan.part", "keep.txt", "Abu-commit-2400.apk").sorted(),
            files(),
        )
    }

    @Test
    fun failedDownloadOnlyDeletesItsOwnTempFile() {
        val cache = cache().apply { mkdirs() }
        File(cache, "abu-update-other.part").writeText("other request")
        val transport = FakeTransport()
        val release = release()
        transport.responses[ReleaseLocator.apkUrl(release)] = "apk-bite".toByteArray()
        assertFailsWith<UpdateException> { downloader(transport).stage(release) }
        assertEquals(listOf("abu-update-other.part"), files())
    }

    @Test
    fun promoteReplacesTheSameTargetWithoutAnEmptyWindow() {
        val transport = FakeTransport()
        val release = release()
        transport.responses[ReleaseLocator.apkUrl(release)] = "apk-bytes".toByteArray()
        val downloader = downloader(transport)
        val first = downloader.stage(release)
        downloader.promote(first)
        val second = downloader.stage(release)
        val promoted = downloader.promote(second)
        assertEquals("apk-bytes", promoted.readText())
        assertEquals(listOf(release.apkName), files())
    }

    @Test
    fun notPublishedResponseIsPropagated() {
        val error = assertFailsWith<UpdateException> { downloader(FakeTransport()).stage(release()) }
        assertEquals(UpdateFailure.NOT_PUBLISHED, error.failure)
    }
}
