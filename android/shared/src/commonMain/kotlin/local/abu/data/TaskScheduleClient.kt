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
import kotlin.time.Instant

data class TaskPlanInput(
    val id: String, val botId: String, val content: String, val kind: String, val frequency: String,
    val timeZone: String, val runAt: String? = null, val weekday: Int? = null, val localTime: String? = null,
    /** Conversation that requested the plan; the finished AI result is delivered back here. */
    val sessionId: String? = null,
    val targetUrl: String? = null,
)
data class TaskPlan(
    val input: TaskPlanInput, val status: String, val nextAt: String?, val lastAt: String?,
    val lastStatus: String?, val lastTaskId: String?,
)
data class TaskPlanHistory(val plans: List<TaskPlan>, val nextBefore: String?)
data class TaskEvent(
    val cursor: String, val id: String, val botId: String, val kind: String, val status: String,
    val at: String, val content: String?, val taskId: String?, val planId: String?,
)
data class TaskEventPage(val events: List<TaskEvent>, val nextCursor: String, val hasMore: Boolean)

class TaskScheduleClient(
    private val http: HttpClient, private val baseUrl: () -> String = { DEFAULT_SERVER_BASE_URL },
) {
    init { require(http.pluginOrNull(HttpRedirect) == null) { "Schedule client must disable redirects" } }

    suspend fun list(
        token: String, botId: String, sessionId: String? = null, legacy: Boolean = false,
    ): List<TaskPlan> {
        val query = mutableMapOf("botId" to validateBotId(botId))
        sessionId?.let { query["sessionId"] = validId(it) }
        if (legacy) query["legacy"] = "true"
        require(!(sessionId != null && legacy))
        return request(token, HttpMethod.Get, plans, query = query) {
            val rows = it.getValue("plans").jsonArray
            require(rows.size <= 100)
            rows.map { row -> plan(row.jsonObject, botId).also { p -> require(p.status != "finished") } }
        }
    }

    suspend fun get(token: String, botId: String, id: String, sessionId: String? = null): TaskPlan? = try {
        val query = buildMap {
            put("botId", validateBotId(botId))
            sessionId?.let { put("sessionId", validId(it)) }
        }
        request(token, HttpMethod.Get, "$plans/${validId(id)}", query = query) {
            plan(it.getValue("plan").jsonObject, botId).also { p ->
                require(p.input.id == id && (sessionId == null || p.input.sessionId == sessionId))
            }
        }
    } catch (e: TaskException) {
        if (e.code == "plan_not_found" && e.statusCode == 404) null else throw e
    }

    suspend fun history(
        token: String, botId: String, before: String? = null,
        sessionId: String? = null, legacy: Boolean = false,
    ): TaskPlanHistory {
        val query = mutableMapOf("botId" to validateBotId(botId), "history" to "true")
        before?.let { require(number(it) > 0); query["before"] = it }
        sessionId?.let { query["sessionId"] = validId(it) }
        if (legacy) query["legacy"] = "true"
        require(!(sessionId != null && legacy))
        return request(token, HttpMethod.Get, plans, query = query) {
            val rows = it.getValue("plans").jsonArray
            require(rows.size <= 50)
            val next = it.optional("nextBefore")?.also { n -> require(number(n) > 0 && (before == null || number(n) < number(before))) }
            TaskPlanHistory(rows.map { row -> plan(row.jsonObject, botId).also { p -> require(p.status == "finished") } }, next)
        }
    }

    suspend fun create(token: String, input: TaskPlanInput): TaskPlan {
        validate(input)
        val body = buildJsonObject {
            put("botId",input.botId); put("id",input.id); put("content",input.content); put("kind",input.kind)
            put("frequency",input.frequency); put("timeZone",input.timeZone)
            input.runAt?.let { put("runAt",it) }; input.weekday?.let { put("weekday",it) }; input.localTime?.let { put("localTime",it) }
            input.sessionId?.let { put("sessionId", it) }
            input.targetUrl?.let { put("targetUrl", it); put("confirmed", true) }
        }
        return request(token, HttpMethod.Post, plans, body = body) {
            plan(it.getValue("plan").jsonObject, input.botId).also { result -> require(result.input == input) }
        }
    }

    suspend fun setPaused(token: String, botId: String, id: String, paused: Boolean, sessionId: String? = null): TaskPlan =
        request(token,HttpMethod.Put,"$plans/${validId(id)}", query = buildMap { put("botId", validateBotId(botId)); sessionId?.let { put("sessionId", validId(it)) } },
            body = buildJsonObject { put("paused",paused) }) {
            plan(it.getValue("plan").jsonObject, botId).also { p ->
                val stoppedOnce = paused && p.status == "finished" && p.lastStatus == "cancelled"
                require(p.input.id == id && (sessionId == null || p.input.sessionId == sessionId) && (stoppedOnce || p.status == if (paused) "paused" else "active"))
            }
        }

    suspend fun delete(token: String, botId: String, id: String, sessionId: String? = null) {
        request(token,HttpMethod.Delete,"$plans/${validId(id)}", query = buildMap { put("botId", validateBotId(botId)); sessionId?.let { put("sessionId", validId(it)) } }) { Unit }
    }

    suspend fun events(token: String, after: String, limit: Int = 50): TaskEventPage {
        val anchor = if (after == "latest") 0 else number(after)
        require(limit in 1..50)
        return request(token,HttpMethod.Get,"/api/task-events",query = mapOf("after" to after,"limit" to limit.toString())) { root ->
            val rows = root.getValue("events").jsonArray
            require(rows.size <= limit)
            var previous = anchor
            val events = rows.map { row ->
                val obj = row.jsonObject
                val cursor = obj.string("cursor")
                val next = number(cursor); require(next > previous); previous = next
                val kind = obj.string("kind")
                val status = obj.string("status")
                val taskId = obj.optional("taskId")?.let(::validId)
                val planId = obj.optional("planId")?.let(::validId)
                val content = obj.optional("content")
                require(when(kind) {
                    "task" -> taskId != null && status in terminal
                    "reminder" -> planId != null && status == "reminded" && !content.isNullOrBlank()
                    "plan" -> planId != null && status in skipped
                    else -> false
                })
                TaskEvent(cursor,validId(obj.string("id")),validateBotId(obj.string("botId")),kind,status,
                    obj.string("at").also { Instant.parse(it) },content,taskId,planId)
            }
            val cursor = root.string("nextCursor")
            val more = root.getValue("hasMore").jsonPrimitive.let { require(!it.isString); it.boolean }
            require(if (after == "latest") events.isEmpty() && !more && number(cursor) >= 0 else number(cursor) == previous)
            require(!more || events.size == limit)
            TaskEventPage(events,cursor,more)
        }
    }

    private fun validate(p: TaskPlanInput) {
        validId(p.id); validateBotId(p.botId)
        require(p.kind in setOf("reminder","ai_task","web_monitor") && p.content.isNotBlank() && botCodePoints(p.content) in 1..4000)
        require(p.timeZone.isNotBlank() && p.timeZone.length <= 128 && p.timeZone != "Local")
        p.sessionId?.let { validId(it) }
        if (p.kind == "web_monitor") {
            require(p.frequency == "daily" && p.sessionId != null && botCodePoints(p.content) <= 300)
            publicSource(requireNotNull(p.targetUrl))
        } else require(p.frequency != "daily" && p.targetUrl == null)
        require(when (p.frequency) {
            "daily" -> p.weekday == null && p.runAt == null && p.localTime?.matches(wallTime) == true
            "once" -> p.runAt != null && Instant.parse(p.runAt).nanosecondsOfSecond == 0 && p.weekday == null && p.localTime == null
            "weekly" -> p.runAt == null && p.weekday in 1..7 && p.localTime?.matches(wallTime) == true
            else -> false
        })
    }

    private fun plan(obj: JsonObject, bot: String): TaskPlan {
        val input = TaskPlanInput(obj.string("id"),validateBotId(obj.string("botId")).also { require(it == bot) },obj.string("content"),obj.string("kind"),
            obj.string("frequency"),obj.string("timeZone"),obj.optional("runAt"),
            obj["weekday"]?.jsonPrimitive?.let { require(!it.isString); it.int },obj.optional("localTime"),
            obj.optional("sessionId")?.let(::validId), obj.optional("targetUrl"))
        if (input.kind == "web_monitor") require(obj.getValue("confirmed") == JsonPrimitive(true))
        validate(input)
        val status = obj.string("status")
        val next = obj.optional("nextAt")?.also { Instant.parse(it) }
        val last = obj.optional("lastAt")?.also { Instant.parse(it) }
        val outcome = obj.optional("lastStatus")
        val task = obj.optional("lastTaskId")?.let(::validId)
        require(status in setOf("active","paused","finished") && (next != null) == (status == "active"))
        require((last == null) == (outcome == null) && (outcome == null || outcome in skipped || outcome in setOf("reminded","queued","cancelled") ||
            input.kind == "web_monitor" && outcome in setOf("baseline","changed","unchanged","verification","failed","stopped","interrupted")))
        require((outcome == "queued" || outcome == "cancelled") == (task != null))
        require(outcome != "cancelled" || (status == "finished" && input.frequency == "once" && input.kind == "ai_task"))
        return TaskPlan(input,status,next,last,outcome,task)
    }

    private suspend fun <T> request(
        token: String, verb: HttpMethod, path: String, query: Map<String,String> = emptyMap(),
        body: JsonObject? = null, parse: (JsonObject) -> T,
    ): T {
        if (!isValidSessionToken(token)) throw TaskException("unauthorized",401)
        return try {
            http.prepareRequest(baseUrl().trimEnd('/') + path) {
                method = verb; expectSuccess = false; bearerAuth(token)
                query.forEach { (k,v) -> parameter(k,v) }
                if (body != null) { contentType(ContentType.Application.Json); setBody(body.toString()) }
            }.execute { response ->
                val status = response.status.value
                val ok = when(verb) {
                    HttpMethod.Delete -> status == 204
                    HttpMethod.Post -> status == 200 || status == 201
                    else -> status == 200
                }
                val bound = if (ok) 4L * 1024 * 1024 else 4096L
                val packet = response.bodyAsChannel().readBuffer(bound + 1)
                if (packet.size > bound) throw TaskException("response_too_large",status)
                val bytes = packet.readByteArray()
                if (!ok) {
                    val code = runCatching { parseAppJson(bytes).string("error") }.getOrNull()
                    throw TaskException(code?.takeIf { it in errors } ?: "http_error",status)
                }
                try {
                    parse(if (status == 204 && bytes.isEmpty()) JsonObject(emptyMap()) else parseAppJson(bytes))
                } catch (_: Exception) { throw TaskException("invalid_response",status) }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: TaskException) { throw failure }
        catch (_: Exception) { throw TaskException("connection_failed") }
    }

    private fun JsonObject.optional(key:String):String? = if (containsKey(key)) string(key) else null
    private fun validId(s:String):String = s.also { require(id.matches(it)) }
    private fun number(s:String):Long = s.toLong().also { require(it >= 0 && it.toString() == s) }
    private companion object {
        const val plans = "/api/task-plans"
        val id = Regex("[A-Za-z0-9_-]{1,128}")
        val wallTime = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]")
        val terminal = setOf("completed","cancelled","failed","interrupted")
        val skipped = setOf("missed","model_not_configured","task_limit","id_conflict")
        val errors = setOf("browser_disabled","browser_url_not_allowed","browser_not_authorized","plan_deleted","unauthorized","invalid_plan","invalid_cursor","invalid_bot_id","plan_not_found","bot_not_found",
            "id_conflict","plan_limit","plan_finished","model_not_configured","storage_unavailable","body_too_large","method_not_allowed")
    }
}
