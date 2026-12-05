package local.abu.update

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * GitHub Release JSON 的最小索引：只读取判断所需字段，并把资产地址钉死成
 * https://github.com/SatoriTours/abu/releases/download/<tag>/<预期文件名>。
 *
 * 更新流程是两步：先取发行索引找到 update.json 资产，再从该固定地址取元数据。
 * 这样既不需要接受发行 JSON 里的任意 URL，也不会把发行说明正文当成元数据解析。
 */
object ReleaseIndex {
    const val MAX_BYTES = 512L * 1024
    /** 正式版元数据资产名；测试版用 update-<versionCode>.json，每版唯一。 */
    const val UPDATE_ASSET = "update.json"
    private val COMMIT_METADATA = Regex("^update-([0-9]+)\\.json$")
    private val COMMIT_APK = Regex("^Abu-commit-([0-9]+)\\.apk$")
    private val STABLE_TAG = Regex("""^v[0-9]+\.[0-9]+\.[0-9]+$""")

    data class Asset(val name: String, val url: String, val size: Long)

    data class Snapshot(val tag: String, val assets: List<Asset>, val commitCode: Long? = null) {
        fun asset(name: String): Asset? = assets.firstOrNull { it.name == name }
    }

    fun parse(payload: ByteArray, channel: UpdateChannel): Snapshot {
        if (payload.size > MAX_BYTES) throw invalid("发行信息超过大小限制")
        val root = try {
            Json.parseToJsonElement(payload.toString(Charsets.UTF_8))
        } catch (error: Exception) {
            throw invalid("发行信息不是合法 JSON")
        }
        val body = root as? JsonObject ?: throw invalid("发行信息必须是 JSON 对象")
        if (bool(body, "draft")) throw invalid("拒绝 draft 发行")
        if (bool(body, "prerelease") != (channel == UpdateChannel.COMMIT)) {
            throw invalid("发行类型与渠道不一致")
        }
        val tag = string(body, "tag_name")
        if (channel == UpdateChannel.STABLE) {
            if (!STABLE_TAG.matches(tag)) throw invalid("正式发行的 Tag 不是 vMAJOR.MINOR.PATCH")
        } else if (tag != ReleaseLocator.COMMIT_BUILD_TAG) {
            throw invalid("测试渠道只接受 " + ReleaseLocator.COMMIT_BUILD_TAG + " Tag")
        }
        val assetsNode = body["assets"] as? JsonArray ?: throw invalid("发行信息缺少 assets")
        val assets = assetsNode.map { element ->
            val asset = element as? JsonObject ?: throw invalid("assets 元素必须是对象")
            Asset(
                name = string(asset, "name"),
                url = string(asset, "browser_download_url"),
                size = number(asset, "size"),
            )
        }
        val names = assets.map { it.name }
        if (names.size != names.toSet().size) throw invalid("assets 名称重复")
        if (channel == UpdateChannel.STABLE) return Snapshot(tag, assets, null)
        val code = commitPairCode(tag, assets)
            ?: throw UpdateException(UpdateFailure.NOT_PUBLISHED, "该测试渠道还没有成对的可用版本")
        return Snapshot(tag, assets, code)
    }

    /**
     * 元数据的可信地址：正式版固定 update.json；测试版由最高的一对资产推导 update-<code>.json。
     * 只接受预期 Tag 与预期文件名，不接受发行 JSON 里的其它地址。
     */
    fun updateUrl(snapshot: Snapshot, channel: UpdateChannel): String {
        val name = when (channel) {
            UpdateChannel.STABLE -> UPDATE_ASSET
            UpdateChannel.COMMIT -> "update-" + codeOrFail(snapshot) + ".json"
        }
        val asset = snapshot.asset(name) ?: throw invalid("发行缺少 " + name + " 资产")
        val expected = ReleaseLocator.assetUrl(snapshot.tag, name)
        if (asset.url != expected) throw invalid(name + " 地址不是预期资产")
        val tag = if (channel == UpdateChannel.STABLE) snapshot.tag else ReleaseLocator.COMMIT_BUILD_TAG
        if (snapshot.tag != tag) throw invalid("发行 Tag 与渠道不一致")
        return expected
    }

    /** 确认发行里确实有元数据声明的那个 APK，且与所选 code 成对、大小一致。 */
    fun requireApk(snapshot: Snapshot, release: UpdateRelease) {
        if (release.channel == UpdateChannel.COMMIT && release.versionCode != codeOrFail(snapshot)) {
            throw invalid("update.json 的 versionCode 与所选资产不成对")
        }
        val asset = snapshot.asset(release.apkName) ?: throw invalid("发行缺少 APK 资产")
        if (asset.url != ReleaseLocator.assetUrl(snapshot.tag, release.apkName)) {
            throw invalid("APK 地址不是预期资产")
        }
        if (asset.size != release.size) throw invalid("APK 资产大小与 update.json 不一致")
    }

    private fun codeOrFail(snapshot: Snapshot): Long =
        snapshot.commitCode ?: throw invalid("缺少成对的测试版资产")

    /**
     * 测试渠道只认成对且地址正确的资产：update-<code>.json 与 Abu-commit-<code>.apk。
     * 取最高的一对，既避开未传完的半成品，也能在上传中断时继续使用上一对。
     */
    private fun commitPairCode(tag: String, assets: List<Asset>): Long? {
        val metadata = mutableSetOf<Long>()
        val apks = mutableSetOf<Long>()
        for (asset in assets) {
            val expectedUrl = ReleaseLocator.assetUrl(tag, asset.name)
            val metaMatch = COMMIT_METADATA.matchEntire(asset.name)
            if (metaMatch != null) {
                val code = metaMatch.groupValues[1].toLongOrNull() ?: continue
                if (asset.url == expectedUrl) metadata += code
                continue
            }
            val apkMatch = COMMIT_APK.matchEntire(asset.name)
            if (apkMatch != null) {
                val code = apkMatch.groupValues[1].toLongOrNull() ?: continue
                if (asset.url == expectedUrl) apks += code
            }
        }
        return (metadata intersect apks).maxOrNull()
    }

    private fun invalid(message: String) = UpdateException(UpdateFailure.INVALID_METADATA, message)

    private fun string(body: JsonObject, key: String): String {
        val value = body[key] as? JsonPrimitive ?: throw invalid("字段 " + key + " 缺失")
        if (!value.isString) throw invalid("字段 " + key + " 必须是字符串")
        return value.content
    }

    private fun number(body: JsonObject, key: String): Long {
        val value = body[key] as? JsonPrimitive ?: throw invalid("字段 " + key + " 缺失")
        if (value.isString) throw invalid("字段 " + key + " 必须是数字")
        return value.content.toLongOrNull() ?: throw invalid("字段 " + key + " 必须是整数")
    }

    private fun bool(body: JsonObject, key: String): Boolean {
        val value = body[key] as? JsonPrimitive ?: throw invalid("字段 " + key + " 缺失")
        if (value.isString) throw invalid("字段 " + key + " 必须是布尔值")
        return when (value.content) {
            "true" -> true
            "false" -> false
            else -> throw invalid("字段 " + key + " 必须是布尔值")
        }
    }
}
