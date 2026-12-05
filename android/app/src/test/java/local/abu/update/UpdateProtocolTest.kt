package local.abu.update

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val A40 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
private val VALID_SHA = "b".repeat(64)

private fun manifestJson(
    channel: String = "commit",
    versionCode: Long = 2400,
    versionName: String = "0.1.0-commit.2400",
    apkName: String = "Abu-commit-2400.apk",
    size: Long = 9,
    sha256: String = VALID_SHA,
    schema: String = "1",
    packageName: String = "local.abu",
    commitSha: String = A40,
): String = "{\"schema\":" + schema + ",\"channel\":\"" + channel + "\",\"versionCode\":" + versionCode +
    ",\"versionName\":\"" + versionName + "\",\"commitSha\":\"" + commitSha +
    "\",\"packageName\":\"" + packageName + "\",\"apkName\":\"" + apkName +
    "\",\"size\":" + size + ",\"sha256\":\"" + sha256 + "\"}"

private fun parse(json: String, channel: UpdateChannel = UpdateChannel.COMMIT): UpdateRelease =
    UpdateProtocol.parse(json.toByteArray(), channel)

class UpdateProtocolTest {
    @Test
    fun commitManifestParsesIntoRelease() {
        val release = parse(manifestJson())
        assertEquals(UpdateChannel.COMMIT, release.channel)
        assertEquals(2400L, release.versionCode)
        assertEquals("0.1.0-commit.2400", release.versionName)
        assertEquals("Abu-commit-2400.apk", release.apkName)
        assertEquals(9L, release.size)
        assertEquals(VALID_SHA, release.sha256)
        assertEquals(ReleaseLocator.COMMIT_BUILD_TAG, release.tag)
    }

    @Test
    fun stableManifestUsesVersionTag() {
        val release = parse(
            manifestJson(
                channel = "stable",
                versionCode = 2401,
                versionName = "0.1.0",
                apkName = "Abu-v0.1.0.apk",
            ),
            UpdateChannel.STABLE,
        )
        assertEquals("v0.1.0", release.tag)
        assertEquals(UpdateChannel.STABLE, release.channel)
    }

    @Test
    fun channelMustMatchTheSelectedOne() {
        val error = assertFailsWith<UpdateException> { parse(manifestJson(), UpdateChannel.STABLE) }
        assertEquals(UpdateFailure.INVALID_METADATA, error.failure)
    }

    @Test
    fun schemaFieldsAreStrictlyFixed() {
        for (json in listOf(
            manifestJson().replace("\"size\":9,", ""),
            manifestJson().replace("{\"schema\":1,", "{\"schema\":1,\"extra\":0,"),
            manifestJson(schema = "2"),
            manifestJson(schema = "\"1\""),
        )) {
            assertFailsWith<UpdateException> { parse(json) }
        }
    }

    @Test
    fun versionNameAndAssetNameMustAgree() {
        for (json in listOf(
            manifestJson(versionName = "0.1.0"),
            manifestJson(versionName = "0.1.0-commit.2398"),
            manifestJson(apkName = "Abu-commit-2398.apk"),
            manifestJson(apkName = "../Abu-commit-2400.apk"),
        )) {
            assertFailsWith<UpdateException> { parse(json) }
        }
        assertFailsWith<UpdateException> { parse(manifestJson(versionName = "0.1.0.0-commit.2400")) }
    }

    @Test
    fun packageCommitAndDigestAreValidated() {
        for (json in listOf(
            manifestJson(packageName = "local.abu.debug"),
            manifestJson(commitSha = "A".repeat(40)),
            manifestJson(commitSha = "a".repeat(39)),
            manifestJson(sha256 = VALID_SHA.uppercase()),
            manifestJson(sha256 = "b".repeat(63)),
        )) {
            assertFailsWith<UpdateException> { parse(json) }
        }
    }

    @Test
    fun sizeBoundsAndVersionCodeRangeAreEnforced() {
        for (json in listOf(
            manifestJson(size = 0),
            manifestJson(size = UpdateProtocol.MAX_APK_BYTES + 1),
            manifestJson(size = -1),
            manifestJson(versionCode = 0),
            manifestJson(versionCode = UpdateProtocol.MAX_VERSION_CODE + 1),
        )) {
            assertFailsWith<UpdateException> { parse(json) }
        }
    }

    @Test
    fun apkSizeLimitIs256MiBOnBothSidesOfTheBoundary() {
        assertEquals(256L * 1024 * 1024, UpdateProtocol.MAX_APK_BYTES)
        val atLimit = parse(manifestJson(size = UpdateProtocol.MAX_APK_BYTES))
        assertEquals(UpdateProtocol.MAX_APK_BYTES, atLimit.size)
        assertFailsWith<UpdateException> { parse(manifestJson(size = UpdateProtocol.MAX_APK_BYTES + 1)) }
    }

    @Test
    fun malformedPayloadsAreRejected() {
        for (bytes in listOf(
            "".toByteArray(),
            "[]".toByteArray(),
            "not json".toByteArray(),
            ByteArray((UpdateProtocol.MAX_MANIFEST_BYTES + 1).toInt()) { 'a'.code.toByte() },
        )) {
            val error = assertFailsWith<UpdateException> { UpdateProtocol.parse(bytes, UpdateChannel.COMMIT) }
            assertEquals(UpdateFailure.INVALID_METADATA, error.failure)
        }
    }

    @Test
    fun failureReasonsAreDistinct() {
        val displays = UpdateFailure.entries.map { it.display }
        assertEquals(displays.size, displays.toSet().size)
        assertTrue(UpdateFailure.NOT_PUBLISHED.display.isNotBlank())
    }
}

class ReleaseLocatorTest {
    @Test
    fun metadataAndAssetUrlsAreDerivedFromTheFixedRepository() {
        assertEquals(
            "https://api.github.com/repos/SatoriTours/abu/releases/latest",
            ReleaseLocator.metadataUrl(UpdateChannel.STABLE),
        )
        assertEquals(
            "https://api.github.com/repos/SatoriTours/abu/releases/tags/commit-build",
            ReleaseLocator.metadataUrl(UpdateChannel.COMMIT),
        )
        val release = parse(manifestJson())
        assertEquals(
            "https://github.com/SatoriTours/abu/releases/download/commit-build/Abu-commit-2400.apk",
            ReleaseLocator.apkUrl(release),
        )
    }

    @Test
    fun trustedHostsAndPathsAreNarrowlyAllowed() {
        assertTrue(ReleaseLocator.isTrusted(ReleaseLocator.metadataUrl(UpdateChannel.STABLE), false))
        assertTrue(
            ReleaseLocator.isTrusted(
                "https://github.com/SatoriTours/abu/releases/download/commit-build/Abu-commit-2400.apk",
                true,
            ),
        )
        assertTrue(
            ReleaseLocator.isTrusted(
                "https://objects.githubusercontent.com/github-production-release-asset/1?X-Amz-Signature=abc",
                true,
            ),
        )
        for (url in listOf(
            "http://api.github.com/repos/SatoriTours/abu/releases/latest",
            "https://api.github.com/repos/other/repo/releases/latest",
            "https://api.github.com.evil.example/repos/SatoriTours/abu/releases/latest",
            "https://user@api.github.com/repos/SatoriTours/abu/releases/latest",
            "https://api.github.com:443/repos/SatoriTours/abu/releases/latest",
            "https://api.github.com/repos/SatoriTours/abu/releases/latest#frag",
            "https://github.com.example/SatoriTours/abu/releases/download/commit-build/x.apk",
            "https://evil.example/SatoriTours/abu/releases/download/commit-build/x.apk",
            "https://api.github.com/repos/SatoriTours/abu/releases/latest",
        )) {
            assertFalse(ReleaseLocator.isTrusted(url, true))
        }
        assertFalse(ReleaseLocator.isTrusted("https://api.github.com/repos/SatoriTours/abu/releases/latest", true))
    }

    @Test
    fun redirectsAreRevalidatedEveryHop() {
        val base = ReleaseLocator.metadataUrl(UpdateChannel.STABLE)
        assertEquals(
            "https://api.github.com/repos/SatoriTours/abu/releases/1",
            ReleaseLocator.resolveRedirect("/repos/SatoriTours/abu/releases/1", base, false),
        )
        for (location in listOf(
            null,
            "",
            "http://api.github.com/repos/SatoriTours/abu/releases/1",
            "//evil.example/repos/SatoriTours/abu/releases/1",
            "https://api.github.com@evil.example/repos/SatoriTours/abu/releases/1",
            "https://evil.example/repos/SatoriTours/abu/releases/1",
            "javascript:alert(1)",
            "https://api.github.com/repos/other/repo/releases/1",
            " /repos/SatoriTours/abu/releases/1",
        )) {
            assertNull(ReleaseLocator.resolveRedirect(location, base, false))
        }
        assertNull(
            ReleaseLocator.resolveRedirect(
                "https://api.github.com/repos/SatoriTours/abu/releases/1",
                base,
                true,
            ),
        )
    }
}
