package local.abu.update

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 应用内更新的两个渠道；与发布脚本 update.json 的 channel 字段一一对应。 */
enum class UpdateChannel(val key: String, val label: String) {
    STABLE("stable", "正式版"),
    COMMIT("commit", "测试版");

    companion object {
        fun fromKey(key: String?): UpdateChannel? = entries.firstOrNull { it.key == key }
    }
}

/** update.json 中描述一个可用版本；APK 地址由 [ReleaseLocator] 从固定仓库推导，不接受外部 URL。 */
data class UpdateRelease(
    val channel: UpdateChannel,
    val versionCode: Long,
    val versionName: String,
    val commitSha: String,
    val apkName: String,
    val size: Long,
    val sha256: String,
) {
    val tag: String
        get() = if (channel == UpdateChannel.STABLE) "v" + versionName else ReleaseLocator.COMMIT_BUILD_TAG
}

/** 可展示给用户的失败原因；detail 只用于诊断，不承载令牌或地址。 */
enum class UpdateFailure(val display: String) {
    NOT_PUBLISHED("该渠道还没有可用版本"),
    NETWORK("网络不可用或请求超时"),
    HTTP_STATUS("更新服务器返回异常状态"),
    INVALID_METADATA("更新信息无效"),
    TOO_LARGE("更新包超出大小限制"),
    TRUNCATED("更新包下载不完整"),
    CHECKSUM_MISMATCH("更新包校验失败"),
    SIGNATURE_MISMATCH("签名或证书校验失败"),
    DOWNGRADE("该版本低于当前安装版本"),
    PACKAGE_MISMATCH("包名不匹配"),
    VERSION_MISMATCH("版本号不匹配"),
    STORAGE("无法写入应用缓存"),
    INSTALL_UNSUPPORTED("当前安装不支持应用内更新"),
    INSTALL_PERMISSION("系统未允许安装未知来源应用"),
    INSTALL_START_FAILED("无法启动系统安装程序"),
    CANCELLED("已取消"),
}

class UpdateException(
    val failure: UpdateFailure,
    val detail: String,
    cause: Throwable? = null,
) : Exception(failure.display + "：" + detail, cause)

/**
 * update.json 的固定 schema（schema = 1）。
 *
 * 字段集合严格相等：既拒绝缺字段，也拒绝多字段，避免把未来格式当成当前格式解析。
 * 包名、资产名、版本号与渠道必须彼此一致，任何一个对不上都按无效信息拒绝。
 */
object UpdateProtocol {
    const val SCHEMA = 1
    const val PACKAGE_NAME = "local.abu"
    /** 固定发布证书的 SHA-256（小写、无冒号），与 scripts/ci_release.py 同一份。 */
    const val CERT_SHA256 = "b659514d7810a3473c909e815d11db769a0a2068c6e408538c9222432af93fe6"
    const val MAX_MANIFEST_BYTES = 64L * 1024
    const val MAX_APK_BYTES = 256L * 1024 * 1024
    const val MAX_VERSION_CODE = 2_100_000_000L

    private val FIELDS = setOf(
        "schema", "channel", "versionCode", "versionName", "commitSha",
        "packageName", "apkName", "size", "sha256",
    )
    private val STABLE_VERSION = Regex("""^[0-9]+\.[0-9]+\.[0-9]+$""")
    private val COMMIT_VERSION = Regex("""^[0-9]+\.[0-9]+\.[0-9]+-commit\.[0-9]+$""")
    private val COMMIT_SHA = Regex("^[0-9a-f]{40}$")
    private val SHA256 = Regex("^[0-9a-f]{64}$")

    fun expectedApkName(channel: UpdateChannel, versionName: String, versionCode: Long): String =
        if (channel == UpdateChannel.STABLE) "Abu-v" + versionName + ".apk" else "Abu-commit-" + versionCode + ".apk"

    fun parse(payload: ByteArray, expectedChannel: UpdateChannel): UpdateRelease {
        if (payload.size > MAX_MANIFEST_BYTES) throw invalid("更新信息超过大小限制")
        val text = payload.toString(Charsets.UTF_8)
        val root = try {
            Json.parseToJsonElement(text)
        } catch (error: Exception) {
            throw invalid("更新信息不是合法 JSON")
        }
        val body = root as? JsonObject ?: throw invalid("更新信息必须是 JSON 对象")
        if (body.keys != FIELDS) throw invalid("更新信息字段与 schema " + SCHEMA + " 不一致")
        if (long(body, "schema") != SCHEMA.toLong()) throw invalid("更新信息 schema 不受支持")
        val channel = UpdateChannel.fromKey(string(body, "channel")) ?: throw invalid("更新信息渠道未知")
        if (channel != expectedChannel) throw invalid("更新信息渠道与当前选择不一致")
        val versionCode = long(body, "versionCode")
        if (versionCode < 1 || versionCode > MAX_VERSION_CODE) throw invalid("versionCode 超出范围")
        val versionName = string(body, "versionName")
        val versionPattern = if (channel == UpdateChannel.STABLE) STABLE_VERSION else COMMIT_VERSION
        if (!versionPattern.matches(versionName)) throw invalid("versionName 与渠道不符")
        if (channel == UpdateChannel.COMMIT && !versionName.endsWith("." + versionCode)) {
            throw invalid("测试版 versionName 必须带上 versionCode")
        }
        val commitSha = string(body, "commitSha")
        if (!COMMIT_SHA.matches(commitSha)) throw invalid("commitSha 必须是 40 位小写十六进制")
        if (string(body, "packageName") != PACKAGE_NAME) throw invalid("包名不是 " + PACKAGE_NAME)
        val apkName = string(body, "apkName")
        if (apkName != expectedApkName(channel, versionName, versionCode)) throw invalid("APK 资产名与版本不符")
        val size = long(body, "size")
        if (size < 1 || size > MAX_APK_BYTES) throw invalid("APK 大小超出范围")
        val sha256 = string(body, "sha256")
        if (!SHA256.matches(sha256)) throw invalid("sha256 必须是 64 位小写十六进制")
        return UpdateRelease(channel, versionCode, versionName, commitSha, apkName, size, sha256)
    }

    private fun invalid(message: String) = UpdateException(UpdateFailure.INVALID_METADATA, message)

    private fun string(body: JsonObject, key: String): String {
        val value = body[key] as? JsonPrimitive ?: throw invalid("字段 " + key + " 缺失")
        if (!value.isString) throw invalid("字段 " + key + " 必须是字符串")
        return value.content
    }

    private fun long(body: JsonObject, key: String): Long {
        val value = body[key] as? JsonPrimitive ?: throw invalid("字段 " + key + " 缺失")
        if (value.isString) throw invalid("字段 " + key + " 必须是数字")
        return value.content.toLongOrNull() ?: throw invalid("字段 " + key + " 必须是整数")
    }
}
