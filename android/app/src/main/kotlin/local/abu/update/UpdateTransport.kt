package local.abu.update

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** 一次 HTTP 响应；`contentLength` 未知时为 -1。 */
interface TransportResponse : Closeable {
    val status: Int
    val contentLength: Long
    val finalUrl: String

    /** 读取一段数据；实现方负责把底层 IO 异常映射成 [UpdateFailure.NETWORK]。 */
    fun read(buffer: ByteArray): Int
}

/** HTTP 抽象，便于用固定响应测试协议与下载校验，不在测试里访问网络。 */
interface UpdateTransport {
    /**
     * 打开受限 HTTPS 响应。
     *
     * @param assetRequest true 表示下载 APK（允许 GitHub 资产 CDN 重定向），false 表示取元数据。
     * @param maxBytes 允许的最大响应体；超过即失败。
     */
    fun open(url: String, assetRequest: Boolean, maxBytes: Long): TransportResponse
}

/** 真实实现：限时连接、显式校验每一跳重定向、只允许固定仓库。 */
class HttpsUpdateTransport(
    private val connectTimeoutMillis: Int = 15_000,
    private val readTimeoutMillis: Int = 30_000,
    private val maxRedirects: Int = 5,
) : UpdateTransport {

    override fun open(url: String, assetRequest: Boolean, maxBytes: Long): TransportResponse {
        if (!ReleaseLocator.isTrusted(url, assetRequest)) {
            throw UpdateException(UpdateFailure.INVALID_METADATA, "更新地址不受信任")
        }
        var current = url
        for (hop in 0..maxRedirects) {
            if (hop > 0 && !ReleaseLocator.isTrusted(current, assetRequest)) {
                throw UpdateException(UpdateFailure.INVALID_METADATA, "重定向目标不受信任")
            }
            val connection = openConnection(current)
            connection.instanceFollowRedirects = false
            connection.requestMethod = "GET"
            connection.setRequestProperty(
                "Accept",
                if (assetRequest) "application/octet-stream" else "application/vnd.github+json",
            )
            connection.setRequestProperty("User-Agent", "Abu-Android-Updater")
            val status = try {
                connection.responseCode
            } catch (error: IOException) {
                connection.disconnect()
                throw UpdateException(UpdateFailure.NETWORK, "无法连接更新服务器", error)
            }
            if (status in 300..399) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                current = ReleaseLocator.resolveRedirect(location, current, assetRequest)
                    ?: throw UpdateException(UpdateFailure.INVALID_METADATA, "重定向目标不受信任")
                continue
            }
            if (status == 404) {
                connection.disconnect()
                throw UpdateException(UpdateFailure.NOT_PUBLISHED, "该渠道还没有发布版本")
            }
            if (status != 200) {
                connection.disconnect()
                throw UpdateException(UpdateFailure.HTTP_STATUS, "更新服务器返回 " + status)
            }
            val length = connection.contentLengthLong
            if (length > maxBytes) {
                connection.disconnect()
                throw UpdateException(UpdateFailure.TOO_LARGE, "响应大小 " + length + " 超出限制")
            }
            val stream = try {
                connection.inputStream
            } catch (error: IOException) {
                connection.disconnect()
                throw UpdateException(UpdateFailure.NETWORK, "无法读取更新响应", error)
            }
            return HttpUrlResponse(connection, current, length, stream)
        }
        throw UpdateException(UpdateFailure.INVALID_METADATA, "重定向次数过多")
    }

    private fun openConnection(url: String): HttpURLConnection {
        val connection = try {
            URL(url).openConnection() as? HttpURLConnection
        } catch (error: Exception) {
            null
        } ?: throw UpdateException(UpdateFailure.INVALID_METADATA, "更新地址无法解析")
        connection.connectTimeout = connectTimeoutMillis
        connection.readTimeout = readTimeoutMillis
        connection.useCaches = false
        return connection
    }

    private class HttpUrlResponse(
        private val connection: HttpURLConnection,
        override val finalUrl: String,
        override val contentLength: Long,
        private val stream: InputStream,
    ) : TransportResponse {
        override val status: Int = 200

        override fun read(buffer: ByteArray): Int = try {
            stream.read(buffer)
        } catch (error: IOException) {
            throw UpdateException(UpdateFailure.NETWORK, "读取更新数据失败", error)
        }

        override fun close() {
            try {
                stream.close()
            } catch (ignored: IOException) {
                // 关闭失败不影响已完成的校验结论。
            } finally {
                connection.disconnect()
            }
        }
    }
}

/** 有界读取：无论是元数据还是 APK，都不允许把对方声明的上限当真。 */
object BoundedReader {
    fun readBytes(response: TransportResponse, maxBytes: Long): ByteArray {
        response.use { stream ->
            val buffer = ByteArray(16 * 1024)
            val sink = java.io.ByteArrayOutputStream()
            var total = 0L
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    throw UpdateException(UpdateFailure.TOO_LARGE, "响应超过 " + maxBytes + " 字节")
                }
                sink.write(buffer, 0, read)
            }
            return sink.toByteArray()
        }
    }
}
