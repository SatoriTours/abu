package local.abu.data

import io.ktor.client.HttpClient
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import kotlin.coroutines.cancellation.CancellationException

sealed interface HealthResult {
    data object Connected : HealthResult
    data class Failed(val message: String) : HealthResult
}

// The caller owns the HTTP client. This initial endpoint is development-only.
class HealthClient(
    private val client: HttpClient,
    // Resolved per request so a changed setting reaches the client that already exists.
    private val baseUrl: () -> String = { DEFAULT_SERVER_BASE_URL },
) {
    suspend fun check(overrideBaseUrl: String? = null): HealthResult = try {
        val origin = (overrideBaseUrl ?: baseUrl()).trimEnd('/')
        if (origin.isEmpty()) return HealthResult.Failed("请先填写有效的服务地址")
        withTimeout(8_000) {
            client.prepareGet(origin + "/healthz").execute { response ->
                if (response.status != HttpStatusCode.OK) {
                    return@execute HealthResult.Failed("服务返回 HTTP ${response.status.value}")
                }
                val channel = response.bodyAsChannel()
                val buffer = ByteArray(4097)
                var size = 0
                while (size < buffer.size) {
                    val count = channel.readAvailable(buffer, size, buffer.size - size)
                    if (count == -1) break
                    size += count
                }
                if (size > 4096) return@execute HealthResult.Failed("服务响应过大")
                val body = Json.parseToJsonElement(buffer.decodeToString(0, size)) as? JsonObject
                val status = body?.get("status") as? JsonPrimitive
                if (status?.isString == true && status.content == "ok") HealthResult.Connected
                else HealthResult.Failed("服务响应不符合健康检查协议")
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        HealthResult.Failed("无法连接服务器，请检查服务地址和网络")
    }
}
