package local.abu.update

/**
 * 只认固定仓库 SatoriTours/abu 的 GitHub Release：元数据走 API，APK 走 release download 及其 CDN。
 *
 * 重定向不做“原样跟随”：每一跳都要重新校验主机与路径，明文、带用户信息、带端口或其它
 * 仓库/主机一律拒绝。这样应用内不会因为一次 302 就去下载任意地址。
 */
object ReleaseLocator {
    const val REPOSITORY = "SatoriTours/abu"
    const val COMMIT_BUILD_TAG = "commit-build"
    private const val API_HOST = "api.github.com"
    private const val DOWNLOAD_HOST = "github.com"
    private const val MAX_URL_LENGTH = 2048
    private val ASSET_HOSTS = setOf("github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com")

    fun metadataUrl(channel: UpdateChannel): String = when (channel) {
        UpdateChannel.STABLE -> "https://" + API_HOST + "/repos/" + REPOSITORY + "/releases/latest"
        UpdateChannel.COMMIT -> "https://" + API_HOST + "/repos/" + REPOSITORY + "/releases/tags/" + COMMIT_BUILD_TAG
    }

    fun apkUrl(release: UpdateRelease): String = assetUrl(release.tag, release.apkName)

    /** 发布资产地址；Tag 与文件名都来自本仓库生成的约定，不接受外部 URL。 */
    fun assetUrl(tag: String, name: String): String =
        "https://" + DOWNLOAD_HOST + "/" + REPOSITORY + "/releases/download/" + tag + "/" + name

    fun isTrusted(url: String, assetRequest: Boolean): Boolean {
        val parsed = split(url) ?: return false
        if (assetRequest) {
            if (parsed.host !in ASSET_HOSTS) return false
            if (parsed.host == DOWNLOAD_HOST) return parsed.path.startsWith("/" + REPOSITORY + "/releases/download/")
            return parsed.path.startsWith("/")
        }
        if (parsed.host != API_HOST) return false
        return parsed.path.startsWith("/repos/" + REPOSITORY + "/releases/")
    }

    /** 解析重定向目标；返回 null 表示不受信任，调用方必须放弃本次更新。 */
    fun resolveRedirect(location: String?, base: String, assetRequest: Boolean): String? {
        val target = location.orEmpty()
        if (target.isEmpty()) return null
        if (target.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f }) return null
        val absolute = when {
            target.startsWith("https://", ignoreCase = true) -> target
            target.startsWith("/") && !target.startsWith("//") -> {
                val parsed = split(base) ?: return null
                "https://" + parsed.host + target
            }
            else -> return null
        }
        return if (isTrusted(absolute, assetRequest)) absolute else null
    }

    private class Parsed(val host: String, val path: String)

    private fun split(url: String): Parsed? {
        if (url.length > MAX_URL_LENGTH) return null
        if (url.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f }) return null
        if (url.contains('#')) return null
        if (!url.startsWith("https://", ignoreCase = true)) return null
        val rest = url.substring("https://".length)
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' }.let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, authorityEnd)
        if (authority.isEmpty() || authority.contains('@') || authority.contains(':')) return null
        val host = authority.lowercase()
        if (host.any { it == '\\' || it == '[' || it == ']' }) return null
        val path = rest.substring(authorityEnd).substringBefore('?')
        return Parsed(host, path)
    }
}
