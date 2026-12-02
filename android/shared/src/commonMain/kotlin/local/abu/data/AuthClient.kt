package local.abu.data

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.readBuffer
import kotlinx.io.readByteArray
import kotlinx.serialization.json.*
import kotlin.time.Instant
import kotlin.coroutines.cancellation.CancellationException

const val AUTH_USERNAME_MIN_LENGTH = 3
const val AUTH_USERNAME_MAX_LENGTH = 32
const val AUTH_PASSWORD_MIN_BYTES = 8
const val AUTH_PASSWORD_MAX_BYTES = 128

private val authUsernamePattern = Regex("[a-z0-9_-]{3,32}")

/**
 * Normalizes a family account username by trimming outer whitespace and lowercasing ASCII letters.
 * Returns null if the result is outside 3..32 characters or contains characters outside `[a-z0-9_-]`.
 */
fun normalizeAuthUsername(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.length !in AUTH_USERNAME_MIN_LENGTH..AUTH_USERNAME_MAX_LENGTH) return null
    val lower = buildString(trimmed.length) {
        for (ch in trimmed) {
            when (ch) {
                in 'A'..'Z' -> append((ch.code + 32).toChar())
                in 'a'..'z', in '0'..'9', '_', '-' -> append(ch)
                else -> return null
            }
        }
    }
    return lower.takeIf { authUsernamePattern.matches(it) }
}

/**
 * Validates a raw password without trimming whitespace.
 * Requires 8..128 UTF-8 bytes and valid UTF-16 scalar sequences.
 */
fun isValidAuthPassword(raw: String): Boolean {
    if (!hasValidUtf16(raw)) return false
    val bytes = raw.encodeToByteArray().size
    return bytes in AUTH_PASSWORD_MIN_BYTES..AUTH_PASSWORD_MAX_BYTES
}

/** Trims an invite code and verifies it is non-empty without control characters. */
fun normalizeInviteCode(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || !hasValidUtf16(trimmed)) return null
    if (trimmed.any { it.code < 0x20 || it.code == 0x7f }) return null
    if (trimmed.encodeToByteArray().size > 256) return null
    return trimmed
}

/** Validates a bearer session token returned by the server or restored from encrypted storage. */
fun isValidSessionToken(raw: String): Boolean =
    raw.isNotEmpty() && raw.length <= 1024 && raw.none { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f }

private fun hasValidUtf16(text: String): Boolean {
    var i = 0
    while (i < text.length) {
        val c = text[i++]
        if (c.isHighSurrogate()) {
            if (i == text.length || !text[i++].isLowSurrogate()) return false
        } else if (c.isLowSurrogate()) {
            return false
        }
    }
    return true
}

data class AuthSessionResult(
    val token: String,
    val username: String,
) {
    override fun toString(): String = "AuthSessionResult(username=$username)"
}

data class AuthIdentity(val username: String)

enum class AccountDeletionResult { DELETED, PENDING }

data class AuthSessionInfo(val id: String, val current: Boolean, val createdAt: String, val expiresAt: String)

private val publicSessionId = Regex("[a-zA-Z0-9_-]{1,128}")

class AuthException(
    message: String,
    val code: String,
    val statusCode: Int? = null,
) : Exception(message)

/**
 * Family account authentication client over the shared redirect-disabled HTTP client.
 * Never persists or logs passwords, invite codes, or tokens.
 */
class AuthClient(
    private val http: HttpClient,
    private val baseUrl: () -> String = { DEFAULT_SERVER_BASE_URL },
) {
    init {
        require(http.pluginOrNull(HttpRedirect) == null) { "Auth HTTP client must disable redirects" }
    }

    suspend fun register(
        username: String,
        password: String,
        inviteCode: String,
        overrideBaseUrl: String? = null,
    ): AuthSessionResult {
        val normalizedUser = normalizeAuthUsername(username)
            ?: throw AuthException("账号名需为 3–32 位小写字母、数字、下划线或短横线", "invalid_username")
        if (!isValidAuthPassword(password)) {
            throw AuthException("密码长度需为 8–128 字节", "invalid_password")
        }
        val normalizedInvite = normalizeInviteCode(inviteCode)
            ?: throw AuthException("请输入家庭管理员提供的邀请码", "invalid_invite_code")
        val body = buildJsonObject {
            put("username", normalizedUser)
            put("password", password)
            put("inviteCode", normalizedInvite)
        }
        return requestJson(
            method = HttpMethod.Post,
            path = "/api/auth/register",
            expectedStatus = 201,
            body = body,
            overrideBaseUrl = overrideBaseUrl,
            failureMapper = ::mapRegisterFailure,
            parse = ::parseAuthSession,
        )
    }

    suspend fun login(
        username: String,
        password: String,
        overrideBaseUrl: String? = null,
    ): AuthSessionResult {
        val normalizedUser = normalizeAuthUsername(username)
            ?: throw AuthException("账号名需为 3–32 位小写字母、数字、下划线或短横线", "invalid_username")
        if (!isValidAuthPassword(password)) {
            throw AuthException("密码长度需为 8–128 字节", "invalid_password")
        }
        val body = buildJsonObject {
            put("username", normalizedUser)
            put("password", password)
        }
        return requestJson(
            method = HttpMethod.Post,
            path = "/api/auth/login",
            expectedStatus = 200,
            body = body,
            overrideBaseUrl = overrideBaseUrl,
            failureMapper = ::mapLoginFailure,
            parse = ::parseAuthSession,
        )
    }

    suspend fun me(
        token: String,
        overrideBaseUrl: String? = null,
    ): AuthIdentity {
        return requestJson(
            method = HttpMethod.Get,
            path = "/api/auth/me",
            expectedStatus = 200,
            token = token,
            overrideBaseUrl = overrideBaseUrl,
            failureMapper = ::mapSessionFailure,
        ) { root ->
            val username = root.string("username")
            require(normalizeAuthUsername(username) == username)
            AuthIdentity(username)
        }
    }

    suspend fun logout(
        token: String,
        overrideBaseUrl: String? = null,
    ) {
        requestNoContent(HttpMethod.Post, "/api/auth/logout", token, overrideBaseUrl)
    }

    suspend fun changePassword(
        token: String, currentPassword: String, newPassword: String, overrideBaseUrl: String? = null,
    ) {
        if (!isValidAuthPassword(currentPassword)) throw AuthException("当前密码不正确", "invalid_credentials")
        if (!isValidAuthPassword(newPassword)) throw AuthException("新密码长度需为 8–128 字节", "invalid_password")
        val body = buildJsonObject {
            put("currentPassword", currentPassword)
            put("newPassword", newPassword)
        }
        requestNoContent(HttpMethod.Post, "/api/auth/password", token, overrideBaseUrl, body)
    }

    suspend fun listSessions(token: String, overrideBaseUrl: String? = null): List<AuthSessionInfo> =
        requestJson(HttpMethod.Get, "/api/auth/sessions", 200, token = token, overrideBaseUrl = overrideBaseUrl,
            failureMapper = ::mapSessionFailure) { root ->
            val sessions = root.getValue("sessions").jsonArray.map { element ->
                val item = element.jsonObject
                val id = item.string("id")
                val current = item.getValue("current").jsonPrimitive.let { require(!it.isString); it.boolean }
                val created = item.string("createdAt")
                val expires = item.string("expiresAt")
                require(publicSessionId.matches(id) && Instant.parse(created) < Instant.parse(expires))
                AuthSessionInfo(id, current, created, expires)
            }
            require(sessions.count { it.current } == 1 && sessions.distinctBy { it.id }.size == sessions.size)
            sessions
        }

    suspend fun revokeSession(token: String, sessionId: String, overrideBaseUrl: String? = null) {
        if (!publicSessionId.matches(sessionId)) throw AuthException("会话标识无效", "invalid_session_id")
        requestNoContent(HttpMethod.Delete, "/api/auth/sessions/$sessionId", token, overrideBaseUrl)
    }

    suspend fun deleteAccount(
        token: String, currentPassword: String, confirmUsername: String, overrideBaseUrl: String? = null,
    ): AccountDeletionResult {
        if (!isValidAuthPassword(currentPassword)) throw AuthException("当前密码不正确", "invalid_credentials")
        if (normalizeAuthUsername(confirmUsername) != confirmUsername) throw AuthException("请准确输入本人账号名", "confirmation_mismatch")
        val body = buildJsonObject {
            put("currentPassword", currentPassword)
            put("confirmUsername", confirmUsername)
        }
        return send(HttpMethod.Post, "/api/auth/delete-account", token, body, overrideBaseUrl) { status, bytes ->
            if ((status == 202 || status == 204) && bytes.isNotEmpty()) {
                throw AuthException("注销回执不符合协议，结果未知", "invalid_response", status)
            }
            when (status) {
                204 -> AccountDeletionResult.DELETED
                202 -> AccountDeletionResult.PENDING
                else -> throw mapSessionFailure(status, parseErrorCode(bytes))
            }
        }
    }

    private suspend fun requestNoContent(
        method: HttpMethod, path: String, token: String, overrideBaseUrl: String?, body: JsonObject? = null,
    ) {
        send(method, path, token, body, overrideBaseUrl) { status, bytes ->
            if (status != 204) throw mapSessionFailure(status, parseErrorCode(bytes))
        }
    }

    private suspend fun <T> requestJson(
        method: HttpMethod,
        path: String,
        expectedStatus: Int,
        token: String? = null,
        body: JsonObject? = null,
        overrideBaseUrl: String? = null,
        failureMapper: (Int, String?) -> AuthException,
        parse: (JsonObject) -> T,
    ): T = send(method, path, token, body, overrideBaseUrl) { status, bytes ->
        if (status != expectedStatus) throw failureMapper(status, parseErrorCode(bytes))
        try {
            parse(parseAppJson(bytes))
        } catch (_: Exception) {
            throw AuthException("认证响应不符合协议", "invalid_response", status)
        }
    }

    private suspend fun <T> send(
        method: HttpMethod, path: String, token: String?, body: JsonObject?, overrideBaseUrl: String?,
        consume: (Int, ByteArray) -> T,
    ): T {
        if (token != null && !isValidSessionToken(token)) throw AuthException("登录已失效，请重新登录", "unauthorized", 401)
        val origin = (overrideBaseUrl ?: baseUrl()).trimEnd('/')
        if (origin.isEmpty()) throw AuthException("请先填写有效的服务地址", "invalid_server_url")
        return try {
            http.prepareRequest(origin + path) {
                this.method = method
                expectSuccess = false
                if (token != null) bearerAuth(token)
                if (body != null) {
                    contentType(ContentType.Application.Json)
                    setBody(body.toString())
                }
            }.execute { response ->
                val status = response.status.value
                val packet = response.bodyAsChannel().readBuffer(AUTH_BODY_LIMIT + 1)
                if (packet.size > AUTH_BODY_LIMIT) {
                    throw AuthException("服务响应过大", "response_too_large", status)
                }
                consume(status, packet.readByteArray())
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: AuthException) {
            throw failure
        } catch (_: Exception) {
            throw AuthException("无法连接服务器，请检查服务地址和网络", "connection_failed")
        }
    }

    private fun parseAuthSession(root: JsonObject): AuthSessionResult {
        val token = root.string("token")
        val username = root.string("username")
        require(isValidSessionToken(token))
        require(normalizeAuthUsername(username) == username)
        return AuthSessionResult(token = token, username = username)
    }

    private fun parseErrorCode(bytes: ByteArray): String? =
        runCatching { parseAppJson(bytes).string("error") }.getOrNull()?.takeIf { it.length in 1..64 }

    private fun mapRegisterFailure(status: Int, serverCode: String?): AuthException = when (status) {
        409 -> AuthException("该账号名已被注册，请换一个或直接登录", serverCode ?: "username_taken", status)
        403 -> AuthException("邀请码无效，请向家庭管理员确认", serverCode ?: "invalid_invite_code", status)
        429 -> AuthException("注册尝试过于频繁，请稍后再试", serverCode ?: "rate_limited", status)
        400 -> AuthException("注册信息格式有误，请检查账号名、密码和邀请码", serverCode ?: "invalid_request", status)
        404 -> AuthException("当前服务器未启用家庭账号注册", serverCode ?: "auth_unavailable", status)
        else -> AuthException("注册暂不可用（HTTP $status），请稍后重试", serverCode ?: "http_error", status)
    }

    private fun mapLoginFailure(status: Int, serverCode: String?): AuthException = when (status) {
        401 -> AuthException("账号名或密码不正确", serverCode ?: "invalid_credentials", status)
        429 -> AuthException("登录尝试过于频繁，请稍后再试", serverCode ?: "rate_limited", status)
        400 -> AuthException("登录信息格式有误，请检查账号名和密码", serverCode ?: "invalid_request", status)
        404 -> AuthException("当前服务器未启用家庭账号登录", serverCode ?: "auth_unavailable", status)
        else -> AuthException("登录暂不可用（HTTP $status），请稍后重试", serverCode ?: "http_error", status)
    }

    private fun mapSessionFailure(status: Int, serverCode: String?): AuthException = when (status) {
        400 -> if (serverCode == "confirmation_mismatch") AuthException("请准确输入本人账号名", serverCode, status)
            else AuthException("请求格式有误", serverCode ?: "invalid_request", status)
        401 -> if (serverCode == "invalid_credentials") AuthException("当前密码不正确", serverCode, status)
            else AuthException("登录已失效，请重新登录", serverCode ?: "unauthorized", status)
        429 -> AuthException("请求过于频繁，请稍后再试", serverCode ?: "rate_limited", status)
        404 -> if (serverCode == "session_not_found") AuthException("会话已失效，请刷新列表", serverCode, status)
            else AuthException("当前服务器未启用账号会话接口", serverCode ?: "auth_unavailable", status)
        else -> AuthException("服务暂不可用（HTTP $status），请稍后重试", serverCode ?: "http_error", status)
    }

    private companion object {
        const val AUTH_BODY_LIMIT = 8192L
    }
}
