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
import kotlin.coroutines.cancellation.CancellationException

enum class TaskStatus { QUEUED, RUNNING, COMPLETED, FAILED, INTERRUPTED, CANCELLED }

data class TaskRecord(
    val id: String,
    val content: String,
    val status: TaskStatus,
    val createdAt: String,
    val updatedAt: String,
    val result: String?,
    val errorCode: String?,
    val botId: String = DEFAULT_BOT_ID,
    /** Conversation that requested this occurrence; empty for legacy/unowned tasks. */
    val sessionId: String = "",
    val webMonitor: Boolean = false,
)

data class TaskDetail(val task: TaskRecord, val modelConfigured: Boolean, val storageAvailable: Boolean)
data class TaskList(val tasks: List<TaskRecord>, val modelConfigured: Boolean, val storageAvailable: Boolean, val nextBefore: String? = null)

class TaskException(val code: String, val statusCode: Int? = null) : Exception(code)

// The caller owns the redirect-disabled HTTP client (e.g. createHealthHttpClient on Android).
class TaskClient(
    private val client: HttpClient,
    // Resolved per request so a changed setting reaches the client that already exists.
    private val baseUrl: () -> String = { DEFAULT_SERVER_BASE_URL },
) {
    init {
        require(client.pluginOrNull(HttpRedirect) == null) { "Task HTTP client must disable redirects" }
    }

    // Callers retain id and content while submission is unconfirmed. Explicit reruns use a new id.
    suspend fun create(
        token: String, id: String, content: String, botId: String? = null, sessionId: String? = null,
    ): TaskDetail {
        validateId(id)
        val scope = botId?.let(::validateBotId) ?: DEFAULT_BOT_ID
        if (content.length > 8_000) throw TaskException("invalid_task")
        val payload = buildJsonObject {
            put("id", id)
            put("content", content)
            if (botId != null) put("botId", scope)
            if (sessionId != null) put("sessionId", validateId(sessionId))
        }.toString()
        return fetch(token, HttpMethod.Post, "", detailLimit, payload) { parseDetail(it, scope) }
    }

    suspend fun list(token: String, botId: String? = null): TaskList = listPage(token, botId, null)

    suspend fun listPage(
        token: String, botId: String?, before: String?, sessionId: String? = null, legacy: Boolean = false,
    ): TaskList {
        val scope = botId?.let(::validateBotId) ?: DEFAULT_BOT_ID
        if (sessionId != null) validateId(sessionId)
        require(!(sessionId != null && legacy))
        return fetch(
            token, HttpMethod.Get, "", listLimit, queryBot = botId, before = before,
            sessionId = sessionId, legacy = legacy,
        ) { parseList(it, scope) }
    }

    suspend fun listAll(token: String): TaskList = listAllPage(token, null)

    suspend fun listAllPage(token: String, before: String?): TaskList =
        fetch(token, HttpMethod.Get, "", listLimit, allBots = true, before = before) { parseList(it, null) }

    suspend fun detail(token: String, id: String, botId: String? = null, sessionId: String? = null): TaskDetail {
        val scope = botId?.let(::validateBotId) ?: DEFAULT_BOT_ID
        return fetch(token, HttpMethod.Get, "/${validateId(id)}", detailLimit,
            queryBot = botId, sessionId = sessionId?.let(::validateId)) { root ->
            parseDetail(root, scope).also { require(sessionId == null || it.task.sessionId == sessionId) }
        }
    }

    suspend fun cancel(token: String, id: String, botId: String? = null): TaskDetail {
        val scope = botId?.let(::validateBotId) ?: DEFAULT_BOT_ID
        return fetch(token, HttpMethod.Post, "/${validateId(id)}/cancel", detailLimit, queryBot = botId) { parseDetail(it, scope) }
    }

    private suspend fun <T> fetch(
        token: String,
        verb: HttpMethod,
        path: String,
        limit: Long,
        payload: String? = null,
        queryBot: String? = null,
        allBots: Boolean = false,
        before: String? = null,
        sessionId: String? = null,
        legacy: Boolean = false,
        parse: (JsonObject) -> T,
    ): T = try {
        client.prepareRequest(endpoint() + path) {
            method = verb
            expectSuccess = false
            bearerAuth(token)
            if (queryBot != null) parameter("botId", queryBot)
            if (before != null) parameter("before", validateCursor(before))
            if (allBots) parameter("allBots", "true")
            if (sessionId != null) parameter("sessionId", sessionId)
            if (legacy) parameter("legacy", "true")
            accept(ContentType.Application.Json)
            if (payload != null) {
                contentType(ContentType.Application.Json)
                setBody(payload)
            }
        }.execute { response ->
            val status = response.status.value
            val success = status == 200 || (payload != null && status == 201)
            val bound = if (success) limit else 4096L
            val body = response.bodyAsChannel().readBuffer(bound + 1)
            if (body.size > bound) throw TaskException("response_too_large", status)
            val bytes = body.readByteArray()
            if (!success) {
                val error = runCatching {
                    Json.parseToJsonElement(bytes.decodeToString()).jsonObject.getValue("error").jsonPrimitive.content
                }.getOrNull()
                throw TaskException(error?.takeIf { it in httpErrors } ?: "http_error", status)
            }
            try {
                parse(Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)).jsonObject)
            } catch (_: IllegalArgumentException) {
                throw TaskException("invalid_response", status)
            } catch (_: NoSuchElementException) {
                throw TaskException("invalid_response", status)
            } catch (_: CharacterCodingException) {
                throw TaskException("invalid_response", status)
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: TaskException) {
        throw failure
    } catch (_: Exception) {
        throw TaskException("connection_failed")
    }

    private fun endpoint(): String = baseUrl().trimEnd('/') + endpointPath

    private fun parseDetail(root: JsonObject, scope: String): TaskDetail =
        TaskDetail(parseRecord(root.getValue("task").jsonObject, scope), root.flag("modelConfigured"), root.flag("storageAvailable"))

    private fun parseList(root: JsonObject, scope: String?): TaskList {
        val tasks = root.getValue("tasks").jsonArray
        require(tasks.size <= 200)
        val cursor = root["nextBefore"]?.let { validateCursor(root.text("nextBefore")) }
        return TaskList(tasks.map { parseRecord(it.jsonObject, scope) }, root.flag("modelConfigured"), root.flag("storageAvailable"), cursor)
    }

    private fun parseRecord(task: JsonObject, scope: String?): TaskRecord {
        val status = TaskStatus.valueOf(task.text("status").uppercase())
        val code = task["error"]?.let { task.text("error") }
        require(code == null || code in taskErrors)
        val sessionId = task["sessionId"]?.jsonPrimitive?.let {
            require(it.isString)
            validateId(it.content)
        } ?: ""
        return TaskRecord(validateId(task.text("id")), task.text("content"), status,
            task.text("createdAt"), task.text("updatedAt"), task["result"]?.let { task.text("result") }, code,
            task.responseBotId(scope), sessionId, "webMonitor" in task && task.flag("webMonitor"))
    }

    private fun JsonObject.text(key: String): String =
        getValue(key).jsonPrimitive.let { require(it.isString); it.content }

    private fun JsonObject.flag(key: String): Boolean =
        getValue(key).jsonPrimitive.let { require(!it.isString); it.boolean }

    private fun validateCursor(value: String) = value.also { require(it.toLongOrNull()?.let { n -> n > 0 && n.toString() == value } == true) }

    private fun validateId(id: String): String = id.also { require(idPattern.matches(it)) { "Invalid task id" } }

    private companion object {
        const val endpointPath = "/api/tasks"
        const val detailLimit = 64L * 1024
        const val listLimit = 10L * 1024 * 1024
        val idPattern = Regex("[A-Za-z0-9_-]{1,128}")
        val httpErrors = setOf("unauthorized", "invalid_task", "body_too_large", "task_not_found", "invalid_bot_id", "bot_not_found",
            "id_conflict", "task_limit", "model_not_configured", "storage_unavailable", "shutting_down")
        val taskErrors = setOf("monitor_failed", "monitor_verification", "model_failed", "model_timeout", "interrupted", "storage_uncertain")
    }
}
