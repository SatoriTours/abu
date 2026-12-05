package local.abu.update

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

private fun asset(name: String, tag: String, url: String? = null, size: Long = 9): String =
    "{\"name\":\"" + name + "\",\"browser_download_url\":\"" + (url ?: ReleaseLocator.assetUrl(tag, name)) +
        "\",\"size\":" + size + "}"

private fun indexJson(
    tag: String = "commit-build",
    draft: Boolean = false,
    prerelease: Boolean = true,
    assets: List<String> = commitPair(2400),
): String = "{\"draft\":" + draft + ",\"prerelease\":" + prerelease + ",\"tag_name\":\"" + tag +
    "\",\"assets\":[" + assets.joinToString(",") + "]}"

private fun commitPair(code: Long, tag: String = "commit-build", size: Long = 9): List<String> = listOf(
    asset("Abu-commit-" + code + ".apk", tag, size = size),
    asset("update-" + code + ".json", tag),
)

private fun parseIndex(json: String, channel: UpdateChannel = UpdateChannel.COMMIT) =
    ReleaseIndex.parse(json.toByteArray(), channel)

private fun failureOf(block: () -> Unit): UpdateFailure =
    assertFailsWith<UpdateException> { block() }.failure

class ReleaseIndexTest {
    @Test
    fun commitRollingReleaseUsesTheVersionedPair() {
        val snapshot = parseIndex(indexJson())
        assertEquals(ReleaseLocator.COMMIT_BUILD_TAG, snapshot.tag)
        assertEquals(2400L, snapshot.commitCode)
        assertNull(parseIndex(stableIndex(), UpdateChannel.STABLE).commitCode)
        assertEquals(
            "https://github.com/SatoriTours/abu/releases/download/commit-build/update-2400.json",
            ReleaseIndex.updateUrl(snapshot, UpdateChannel.COMMIT),
        )
    }

    @Test
    fun highestCompletePairWinsAndUnpairedAssetsAreIgnored() {
        val assets = commitPair(2400) + listOf(asset("Abu-commit-2402.apk", "commit-build")) +
            listOf(asset("update-2398.json", "commit-build"))
        assertEquals(2400L, parseIndex(indexJson(assets = assets)).commitCode)
        assertEquals(2404L, parseIndex(indexJson(assets = commitPair(2402) + commitPair(2404))).commitCode)
    }

    @Test
    fun legacyPointerOrAppNamedAssetsDoNotCount() {
        for (assets in listOf(
            listOf(asset("update.json", "commit-build")),
            listOf(asset("update.json", "commit-build"), asset("Abu-commit-2400.apk", "commit-build")),
            listOf(asset("Abu-commit-2400.apk", "commit-build")),
            listOf(asset("update-2400.json", "commit-build")),
            listOf(asset("Abu-v0.1.0.apk", "v0.1.0")),
        )) {
            assertEquals(
                UpdateFailure.NOT_PUBLISHED,
                failureOf { parseIndex(indexJson(assets = assets)) },
            )
        }
    }

    @Test
    fun pairAssetsMustSitAtTheExpectedRepositoryLocation() {
        val evilMeta = commitPair(2400).map { line ->
            if (line.contains("update-2400.json")) asset("update-2400.json", "commit-build", url = "https://evil.example/u.json") else line
        }
        assertEquals(UpdateFailure.NOT_PUBLISHED, failureOf { parseIndex(indexJson(assets = evilMeta)) })
        val evilApk = commitPair(2400).map { line ->
            if (line.contains("Abu-commit-2400.apk")) {
                asset("Abu-commit-2400.apk", "commit-build", url = "https://evil.example/a.apk")
            } else {
                line
            }
        }
        assertEquals(UpdateFailure.NOT_PUBLISHED, failureOf { parseIndex(indexJson(assets = evilApk)) })
    }

    @Test
    fun duplicateAssetNamesAreRejected() {
        val assets = commitPair(2400) + listOf(asset("update-2400.json", "commit-build"))
        assertEquals(UpdateFailure.INVALID_METADATA, failureOf { parseIndex(indexJson(assets = assets)) })
    }

    @Test
    fun stableReleaseMustBeNonPrereleaseWithAVersionTagAndPlainUpdateAsset() {
        val stable = stableIndex()
        assertEquals("v0.1.0", parseIndex(stable, UpdateChannel.STABLE).tag)
        assertEquals(
            "https://github.com/SatoriTours/abu/releases/download/v0.1.0/update.json",
            ReleaseIndex.updateUrl(parseIndex(stable, UpdateChannel.STABLE), UpdateChannel.STABLE),
        )
        for (broken in listOf(
            stableIndex(prerelease = true),
            stableIndex(tag = "0.1.0"),
            stableIndex(tag = "commit-build"),
            stableIndex(draft = true),
        )) {
            assertFailsWith<UpdateException> { parseIndex(broken, UpdateChannel.STABLE) }
        }
        assertFailsWith<UpdateException> { parseIndex(indexJson(prerelease = false), UpdateChannel.COMMIT) }
        assertFailsWith<UpdateException> { parseIndex(indexJson(tag = "v0.1.0"), UpdateChannel.COMMIT) }
    }

    @Test
    fun declaredApkMustBindToTheSelectedCode() {
        val release = UpdateRelease(
            channel = UpdateChannel.COMMIT,
            versionCode = 2400,
            versionName = "0.1.0-commit.2400",
            commitSha = "a".repeat(40),
            apkName = "Abu-commit-2400.apk",
            size = 9,
            sha256 = "b".repeat(64),
        )
        ReleaseIndex.requireApk(parseIndex(indexJson()), release)
        assertFailsWith<UpdateException> {
            ReleaseIndex.requireApk(parseIndex(indexJson()), release.copy(versionCode = 2402))
        }
        assertFailsWith<UpdateException> {
            ReleaseIndex.requireApk(parseIndex(indexJson(assets = commitPair(2400, size = 10))), release)
        }
    }

    @Test
    fun malformedIndexesAreRejected() {
        for (json in listOf(
            "",
            "[]",
            "{\"tag_name\":\"commit-build\"}",
            "{\"draft\":false,\"prerelease\":true,\"tag_name\":\"commit-build\",\"assets\":{}}",
            indexJson().replace("\"size\":9", "\"size\":\"9\""),
            indexJson().replace("\"prerelease\":true", "\"prerelease\":\"true\""),
        )) {
            assertFailsWith<UpdateException> { parseIndex(json) }
        }
        val oversized = ByteArray((ReleaseIndex.MAX_BYTES + 1).toInt()) { 32 }
        assertFailsWith<UpdateException> { ReleaseIndex.parse(oversized, UpdateChannel.COMMIT) }
    }

    private fun stableIndex(
        tag: String = "v0.1.0",
        draft: Boolean = false,
        prerelease: Boolean = false,
        assets: List<String> = listOf(asset("update.json", tag), asset("Abu-v0.1.0.apk", tag)),
    ): String = indexJson(tag = tag, draft = draft, prerelease = prerelease, assets = assets)
}
