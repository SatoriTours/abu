package local.abu.data

import io.ktor.client.HttpClient
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.readBuffer
import kotlinx.io.readByteArray
import kotlinx.serialization.json.*
import kotlin.coroutines.cancellation.CancellationException

data class BrowserSession(
    val identityId: String,
    val open: Boolean,
    val generation: Long,
    val holder: String,
    val url: String,
    val activeTask: String,
    val queued: Int,
    val temporary: Boolean,
    val token: String,
    val pageError: String = "",
)

data class BrowserIdentity(
    val id: String,
    val name: String,
    val grants: List<String>,
    val session: BrowserSession?,
    val ownerBotId: String = "",
    val revision: Long = 0,
)

data class BrowserStatus(
    val enabled: Boolean,
    val reason: String,
    val maxSteps: Int,
    val identities: List<BrowserIdentity>,
    val modelConfigured: Boolean = false,
)

data class BrowserTaskRecord(
    val id: String,
    val identityId: String,
    val botId: String,
    val content: String,
    val status: String,
    val result: String,
    val error: String,
    val steps: Int,
    val queuePosition: Int,
    val createdAt: String,
    val updatedAt: String,
    val kind: String = "",
    val stage: String = "",
)

data class BrowserCredential(
    val identityId: String,
    val name: String,
    val origin: String,
    val url: String,
    val username: String,
    val bots: List<String>,
)

data class BrowserInput(
    val action: String,
    val x: Int? = null,
    val y: Int? = null,
    val text: String = "",
    val key: String = "",
    val dy: Int? = null,
    val url: String = "",
)

class BrowserException(val code: String, val statusCode: Int? = null) : Exception(code)

interface BrowserService {
    suspend fun status(token: String): BrowserStatus
    suspend fun createIdentity(token: String, id: String, name: String): BrowserIdentity
    suspend fun ensureBotIdentity(token: String, botId: String): BrowserIdentity
    suspend fun setGrant(token: String, identityId: String, botId: String, granted: Boolean, confirmShare: Boolean = false, expectedRevision: Long = 0): BrowserIdentity
    suspend fun openSession(token: String, identityId: String, url: String? = null): BrowserSession
    suspend fun claimSession(token: String, identityId: String, generation: Long, controlToken: String, force: Boolean): BrowserSession
    suspend fun releaseSession(token: String, identityId: String, generation: Long, controlToken: String): BrowserSession
    suspend fun closeSession(token: String, identityId: String, generation: Long, controlToken: String): Unit
    suspend fun screen(token: String, identityId: String, generation: Long, controlToken: String): ByteArray
    suspend fun input(token: String, identityId: String, generation: Long, controlToken: String, input: BrowserInput): BrowserSession
    suspend fun createTask(token: String, identityId: String, id: String, botId: String, content: String, sessionId: String = "", kind: String = ""): BrowserTaskRecord
    suspend fun listTasks(token: String, identityId: String): List<BrowserTaskRecord>
    suspend fun cancelTask(token: String, taskId: String): BrowserTaskRecord
    suspend fun resumeTask(token: String, taskId: String, generation: Long, controlToken: String): BrowserTaskRecord
    suspend fun listCredentials(token: String, identityId: String): List<BrowserCredential>
    suspend fun saveCredential(token: String, identityId: String, name: String, url: String, username: String, password: String, bots: List<String>): BrowserCredential
    suspend fun deleteCredential(token: String, identityId: String, name: String)
    suspend fun submitCredentialLogin(token: String, identityId: String, name: String, generation: Long, controlToken: String, confirm: Boolean)
    suspend fun clearLogin(token: String, identityId: String, generation: Long, controlToken: String): BrowserSession
}

class BrowserClient(
    private val client: HttpClient,
    private val baseUrl: () -> String = { DEFAULT_SERVER_BASE_URL },
) : BrowserService {
    override suspend fun status(token: String): BrowserStatus =
        jsonRequest(token, HttpMethod.Get, "", null, 256L * 1024) { parseStatus(it) }

    override suspend fun createIdentity(token: String, id: String, name: String): BrowserIdentity {
        validateId(id)
        require(name.isNotBlank() && name.length <= 48) { "invalid identity" }
        return jsonRequest(token, HttpMethod.Post, "/identities", buildJsonObject {
            put("id", id); put("name", name)
        }.toString(), 64L * 1024) { parseIdentity(it) }
    }

    override suspend fun ensureBotIdentity(token: String, botId: String): BrowserIdentity {
        validateId(botId)
        val payload = buildJsonObject { put("botId", botId) }.toString()
        return jsonRequest(token, HttpMethod.Post, "/identities/ensure", payload, 64L * 1024) { parseIdentity(it) }
    }

    override suspend fun setGrant(token: String, identityId: String, botId: String, granted: Boolean, confirmShare: Boolean, expectedRevision: Long): BrowserIdentity {
        validateId(identityId); validateId(botId)
        val payload = buildJsonObject {
            put("botId", botId); put("granted", granted); put("confirmShare", confirmShare)
            put("expectedRevision", expectedRevision)
        }.toString()
        return jsonRequest(token, HttpMethod.Post, "/identities/" + identityId + "/grants", payload, 64L * 1024) { parseIdentity(it) }
    }

    override suspend fun openSession(token: String, identityId: String, url: String?): BrowserSession {
        validateId(identityId)
        val payload = buildJsonObject { if (!url.isNullOrBlank()) put("url", url) }.toString()
        return jsonRequest(token, HttpMethod.Post, "/identities/" + identityId + "/sessions", payload, 64L * 1024) { parseSession(it) }
    }

    override suspend fun claimSession(token: String, identityId: String, generation: Long, controlToken: String, force: Boolean): BrowserSession {
        validateId(identityId)
        val payload = buildJsonObject { put("generation", generation); put("token", controlToken); put("force", force) }.toString()
        return jsonRequest(token, HttpMethod.Post, "/identities/" + identityId + "/claim", payload, 64L * 1024) { parseSession(it) }
    }

    override suspend fun releaseSession(token: String, identityId: String, generation: Long, controlToken: String): BrowserSession {
        validateId(identityId)
        val payload = buildJsonObject { put("generation", generation); put("token", controlToken) }.toString()
        return jsonRequest(token, HttpMethod.Post, "/identities/" + identityId + "/release", payload, 64L * 1024) { parseSession(it) }
    }

    override suspend fun closeSession(token: String, identityId: String, generation: Long, controlToken: String) {
        validateId(identityId)
        val payload = buildJsonObject { put("generation", generation); put("token", controlToken) }.toString()
        jsonRequest(token, HttpMethod.Post, "/identities/" + identityId + "/close", payload, 16L * 1024) { Unit }
    }

    override suspend fun screen(token: String, identityId: String, generation: Long, controlToken: String): ByteArray {
        validateId(identityId)
        return try {
            client.prepareRequest(endpoint() + "/identities/" + identityId + "/screen") {
                method = HttpMethod.Get
                expectSuccess = false
                bearerAuth(token)
                parameter("generation", generation)
                if (controlToken.isNotBlank()) parameter("token", controlToken)
                accept(ContentType.Image.JPEG)
            }.execute { response ->
                if (response.status.value != 200) throw errorFrom(response, 4096)
                val contentType = response.contentType()
                if (contentType == null || !contentType.match(ContentType.Image.JPEG)) throw BrowserException("invalid_response", 200)
                val body = response.bodyAsChannel().readBuffer(4L * 1024 * 1024 + 1)
                if (body.size > 4 * 1024 * 1024) throw BrowserException("response_too_large", 200)
                body.readByteArray()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BrowserException) {
            throw failure
        } catch (_: Exception) {
            throw BrowserException("connection_failed")
        }
    }

    override suspend fun input(token: String, identityId: String, generation: Long, controlToken: String, input: BrowserInput): BrowserSession {
        validateId(identityId)
        val payload = buildJsonObject {
            put("generation", generation)
            put("token", controlToken)
            put("action", input.action)
            input.x?.let { put("x", it) }
            input.y?.let { put("y", it) }
            if (input.text.isNotEmpty()) put("text", input.text)
            if (input.key.isNotEmpty()) put("key", input.key)
            input.dy?.let { put("dy", it) }
            if (input.url.isNotEmpty()) put("url", input.url)
        }.toString()
        return jsonRequest(token, HttpMethod.Post, "/identities/" + identityId + "/input", payload, 64L * 1024) { parseSession(it) }
    }

    override suspend fun createTask(token: String, identityId: String, id: String, botId: String, content: String, sessionId: String, kind: String): BrowserTaskRecord {
        validateId(identityId); validateId(id); validateId(botId)
        if (sessionId.isNotBlank()) validateId(sessionId)
        require(kind.isEmpty() || kind == "google_first_result" || kind == "public_page_read") { "invalid task kind" }
        require(content.isNotBlank() && content.length <= 4000) { "invalid task" }
        val payload = buildJsonObject {
            put("id", id); put("botId", botId); put("content", content)
            if (sessionId.isNotBlank()) put("sessionId", sessionId)
            if (kind.isNotEmpty()) put("kind", kind)
        }.toString()
        return jsonRequest(token, HttpMethod.Post, "/identities/" + identityId + "/tasks", payload, 64L * 1024) { parseTask(it) }
    }

    override suspend fun listTasks(token: String, identityId: String): List<BrowserTaskRecord> {
        validateId(identityId)
        return jsonRequest(token, HttpMethod.Get, "/identities/" + identityId + "/tasks", null, 2L * 1024 * 1024) { root ->
            val rows = root.getValue("tasks").jsonArray
            require(rows.size <= 100)
            rows.map { parseTask(it.jsonObject) }
        }
    }

    override suspend fun cancelTask(token: String, taskId: String): BrowserTaskRecord {
        validateId(taskId)
        return jsonRequest(token, HttpMethod.Post, "/tasks/" + taskId + "/cancel", "{}", 64L * 1024) { parseTask(it) }
    }

    override suspend fun resumeTask(token: String, taskId: String, generation: Long, controlToken: String): BrowserTaskRecord {
        validateId(taskId)
        val payload = buildJsonObject { put("generation", generation); put("token", controlToken) }.toString()
        return jsonRequest(token, HttpMethod.Post, "/tasks/" + taskId + "/resume", payload, 64L * 1024) { parseTask(it) }
    }

    override suspend fun listCredentials(token: String, identityId: String): List<BrowserCredential> {
        validateId(identityId)
        return jsonRequest(token, HttpMethod.Get, "/credentials?identityId=" + identityId, null, 256L * 1024) { root ->
            val rows = root.getValue("credentials").jsonArray
            require(rows.size <= 64)
            rows.map { parseCredential(it.jsonObject) }
        }
    }

    override suspend fun saveCredential(token: String, identityId: String, name: String, url: String, username: String, password: String, bots: List<String>): BrowserCredential {
        validateId(identityId)
        require(name.isNotBlank() && password.isNotEmpty()) { "invalid credential" }
        val payload = buildJsonObject {
            put("identityId", identityId); put("name", name); put("url", url)
            put("username", username); put("password", password)
            if (bots.isNotEmpty()) putJsonArray("bots") { bots.forEach { add(it) } }
        }.toString()
        return jsonRequest(token, HttpMethod.Post, "/credentials", payload, 64L * 1024) { parseCredential(it) }
    }

    override suspend fun deleteCredential(token: String, identityId: String, name: String) {
        validateId(identityId)
        jsonRequest(token, HttpMethod.Delete, "/credentials/" + name + "?identityId=" + identityId, null, 16L * 1024) { Unit }
    }

    override suspend fun submitCredentialLogin(token: String, identityId: String, name: String, generation: Long, controlToken: String, confirm: Boolean) {
        validateId(identityId)
        val payload = buildJsonObject {
            put("identityId", identityId); put("generation", generation); put("token", controlToken); put("confirm", confirm)
        }.toString()
        jsonRequest(token, HttpMethod.Post, "/credentials/" + name + "/submit-login", payload, 16L * 1024) { Unit }
    }

    override suspend fun clearLogin(token: String, identityId: String, generation: Long, controlToken: String): BrowserSession {
        validateId(identityId)
        val payload = buildJsonObject { put("generation", generation); put("token", controlToken) }.toString()
        return jsonRequest(token, HttpMethod.Post, "/identities/" + identityId + "/clear-login", payload, 64L * 1024) { parseSession(it) }
    }

    private suspend fun <T> jsonRequest(
        token: String, verb: HttpMethod, path: String, payload: String?, limit: Long, parse: (JsonObject) -> T,
    ): T = try {
        client.prepareRequest(endpoint() + path) {
            method = verb
            expectSuccess = false
            bearerAuth(token)
            accept(ContentType.Application.Json)
            if (payload != null) {
                contentType(ContentType.Application.Json)
                setBody(payload)
            }
        }.execute { response ->
            val status = response.status.value
            val success = status == 200 || status == 201
            val body = response.bodyAsChannel().readBuffer(if (success) limit + 1 else 4096)
            if (body.size > limit) throw BrowserException("response_too_large", status)
            val bytes = body.readByteArray()
            if (!success) throw errorFromBytes(bytes, status)
            val root = try {
                Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)).jsonObject
            } catch (_: Exception) { throw BrowserException("invalid_response", status) }
            try { parse(root) } catch (_: IllegalArgumentException) { throw BrowserException("invalid_response", status) }
                catch (_: NoSuchElementException) { throw BrowserException("invalid_response", status) }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: BrowserException) {
        throw failure
    } catch (_: Exception) {
        throw BrowserException("connection_failed")
    }

    private fun endpoint(): String = baseUrl().trimEnd('/') + "/api/browser"

    private suspend fun errorFrom(response: io.ktor.client.statement.HttpResponse, limit: Long): BrowserException {
        val body = response.bodyAsChannel().readBuffer(limit)
        return errorFromBytes(body.readByteArray(), response.status.value)
    }

    private fun errorFromBytes(bytes: ByteArray, status: Int): BrowserException {
        val code = runCatching {
            Json.parseToJsonElement(bytes.decodeToString()).jsonObject.getValue("error").jsonPrimitive.content
        }.getOrNull()
        return BrowserException(code?.takeIf { it in httpErrors } ?: "http_error", status)
    }

    private fun parseStatus(root: JsonObject): BrowserStatus {
        val enabled = root.flag("enabled")
        val rows = root.getValue("identities").jsonArray
        require(rows.size <= 8)
        val reason = root["reason"]?.let { root.text("reason") } ?: ""
        val maxSteps = root["maxSteps"]?.jsonPrimitive?.int ?: 0
        val modelConfigured = root["modelConfigured"]?.jsonPrimitive?.boolean ?: false
        return BrowserStatus(enabled, reason, maxSteps, rows.map { parseIdentity(it.jsonObject) }, modelConfigured)
    }

    private fun parseIdentity(root: JsonObject): BrowserIdentity =
        BrowserIdentity(
            validateId(root.text("id")),
            root.text("name"),
            root.getValue("grants").jsonArray.map { it.jsonPrimitive.content },
            root["session"]?.let { parseSession(it.jsonObject) },
            root["ownerBotId"]?.let { root.text("ownerBotId") } ?: "",
            root["revision"]?.jsonPrimitive?.long ?: 0,
        )

    private fun parseSession(root: JsonObject): BrowserSession =
        BrowserSession(
            validateId(root.text("identityId")),
            root.flag("open"),
            root.getValue("generation").jsonPrimitive.long,
            root.text("holder"),
            root["url"]?.let { root.text("url") } ?: "",
            root["activeTask"]?.let { root.text("activeTask") } ?: "",
            root["queued"]?.jsonPrimitive?.int ?: 0,
            root["temporary"]?.jsonPrimitive?.boolean ?: false,
            root["token"]?.let { root.text("token") } ?: "",
            root["pageError"]?.let { root.text("pageError") } ?: "",
        )

    private fun parseTask(root: JsonObject): BrowserTaskRecord =
        BrowserTaskRecord(
            validateId(root.text("id")),
            validateId(root.text("identityId")),
            validateId(root.text("botId")),
            root.text("content"),
            root.text("status"),
            root["result"]?.let { root.text("result") } ?: "",
            root["error"]?.let { root.text("error") } ?: "",
            root["steps"]?.jsonPrimitive?.int ?: 0,
            root["queuePosition"]?.jsonPrimitive?.int ?: 0,
            root.text("createdAt"),
            root.text("updatedAt"),
            root["kind"]?.let { root.text("kind") } ?: "",
            root["stage"]?.let { root.text("stage") } ?: "",
        )

    private fun parseCredential(root: JsonObject): BrowserCredential =
        BrowserCredential(
            validateId(root.text("identityId")),
            root.text("name"),
            root.text("origin"),
            root.text("url"),
            root.text("username"),
            root.getValue("bots").jsonArray.map { it.jsonPrimitive.content },
        )

    private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.let { require(it.isString); it.content }
    private fun JsonObject.flag(key: String): Boolean = getValue(key).jsonPrimitive.let { require(!it.isString); it.boolean }
    private fun validateId(id: String): String = id.also { require(idPattern.matches(it)) { "Invalid browser id" } }

    private companion object {
        val idPattern = Regex("[A-Za-z0-9_-]{1,128}")
        val httpErrors = setOf(
            "unauthorized", "invalid_request", "browser_disabled", "browser_bot_not_authorized",
            "browser_queue_full", "browser_identity_not_found", "browser_session_not_found",
            "browser_task_not_found", "browser_task_not_waiting", "browser_credential_not_found",
            "browser_url_not_allowed", "browser_origin_mismatch", "stale_generation", "id_conflict",
            "share_confirmation_required", "stale_identity", "browser_identity_conflict", "browser_identity_limit",
            "bot_not_found", "invalid_bot_id", "storage_unavailable", "browser_handover_timeout",
            "browser_login_failed", "browser_credential_save_failed",
        )
    }
}
