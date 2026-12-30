package local.abu.data

import io.ktor.http.HttpMethod
import kotlinx.serialization.json.*

private fun JsonObject.optionalString(key: String) = this[key]?.jsonPrimitive?.contentOrNull

data class BotMemory(
    val id: String, val botId: String, val text: String, val shared: Boolean, val revision: Long,
    val source: String = "manual", val category: String = "", val tags: List<String> = emptyList(),
    val expiresAt: Long = 0, val sourceSession: String = "", val sourceMessage: String = "",
    val sourceCreated: String = "", val conflicts: List<String> = emptyList(),
)
data class AutoMemoryState(val botId: String, val enabled: Boolean, val revision: Long, val atCapacity: Boolean)
data class CollaborationStep(val fromBotId: String, val toBotId: String, val instruction: String)
data class CollaborationRun(
    val id: String, val botId: String, val sessionId: String, val task: String, val status: String,
    val result: String, val error: String, val steps: List<CollaborationStep>,
    val targetBotId:String="", val sourceMessageId:String="",
)
data class CollaborationState(
    val botId: String, val sessionId: String, val enabled: Boolean, val revision: Long, val runs: List<CollaborationRun>,
) { val nextBefore: String? get() = if (runs.size == 32) runs.first().id else null }

private const val maxVersion = 9007199254740991L
private fun validText(text: String, limit: Int) = text.isNotBlank() && botCodePoints(text) in 1..limit
private fun JsonObject.flag(key: String) = getValue(key).jsonPrimitive.let { require(!it.isString); it.boolean }
private fun JsonObject.revision() = getValue("revision").jsonPrimitive.let {
    require(!it.isString && it.long in 0..maxVersion)
    it.long
}
private fun scope(botId: String, sessionId: String) = listOf(
    "botId" to validateBotId(botId), "sessionId" to validateBotId(sessionId),
)
private fun payload(botId: String, sessionId: String, fields: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
    put("botId", validateBotId(botId))
    put("sessionId", validateBotId(sessionId))
    fields()
}

private fun JsonObject.memory(bot: String): BotMemory {
    val source = optionalString("source").orEmpty().ifEmpty { "manual" }
    require(source in setOf("manual", "automatic", "message"))
    require(string("botId") == bot && validText(string("text"), 512) && revision() > 0)
    return BotMemory(validateBotId(string("id")), bot, string("text"), flag("shared"), revision(), source,
        optionalString("category").orEmpty(), this["tags"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content },
        this["expiresAt"]?.jsonPrimitive?.longOrNull ?: 0, optionalString("sourceSession").orEmpty(),
        optionalString("sourceMessage").orEmpty(), optionalString("sourceCreated").orEmpty(),
        this["conflicts"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content })
}

suspend fun ChatClient.listMemories(token: String, botId: String, sessionId: String = ""): List<BotMemory> =
    request(token,HttpMethod.Get,"memories",query=listOf("botId" to validateBotId(botId)) + sessionId.takeIf(String::isNotEmpty)?.let { listOf("sessionId" to validateBotId(it)) }.orEmpty(),limit=256*1024L) {
        it.exact("memories")
        val rows = it.getValue("memories").jsonArray
        require(rows.size <= 64)
        rows.map { row -> row.jsonObject.memory(botId) }.also { items -> require(items.distinctBy { m -> m.id }.size == items.size) }
    }

suspend fun ChatClient.createMemory(token: String, botId: String, id: String, text: String, sessionId: String = "", sourceId: String = ""): BotMemory {
    require(validText(text, 512))
    val body = buildJsonObject { put("botId",validateBotId(botId)); put("id",validateBotId(id)); put("text",text)
        if (sessionId.isNotEmpty()) put("sessionId",sessionId)
        if (sourceId.isNotEmpty()) put("sourceMessageId",sourceId)
    }
    return request(token,HttpMethod.Post,"memories",body,acceptCreated=true) {
        it.memory(botId).also { m -> require(m.id == id && m.source == (if (sourceId.isEmpty()) "manual" else "message") && (m.revision > 1 || (m.text == text && !m.shared))) }
    }
}
suspend fun ChatClient.updateMemory(token: String, memory: BotMemory, sessionId: String = "", metadata: Boolean = false): BotMemory {
    require(validText(memory.text,512) && memory.revision in 1 until maxVersion)
    val body = buildJsonObject {
        put("botId",validateBotId(memory.botId)); put("text",memory.text)
        put("shared",memory.shared); put("revision",memory.revision)
        if (sessionId.isNotEmpty()) put("sessionId",sessionId)
        if (metadata) {
            put("category",memory.category); put("tags",buildJsonArray { memory.tags.forEach { add(it) } })
            put("expiresAt",memory.expiresAt)
        }
    }
    return request(token,HttpMethod.Put,"memories/"+validateBotId(memory.id),body) {
        it.memory(memory.botId).also { m -> require(m == memory.copy(revision=memory.revision+1, conflicts=emptyList())) }
    }
}
suspend fun ChatClient.deleteMemory(token: String, memory: BotMemory, sessionId: String = "") {
    require(memory.revision in 1..maxVersion)
    val body = buildJsonObject { put("botId",validateBotId(memory.botId)); put("revision",memory.revision); if (sessionId.isNotEmpty()) put("sessionId",sessionId) }
    request(token,HttpMethod.Delete,"memories/"+validateBotId(memory.id),body) {
        it.exact("deleted","id")
        require(it.flag("deleted") && it.string("id")==memory.id)
    }
}

private fun JsonObject.autoMemoryState(botId: String): AutoMemoryState {
    exact("botId", "enabled", "revision", "atCapacity")
    val revision = revision()
    val enabled = flag("enabled")
    require(string("botId") == botId && enabled == (revision % 2L == 1L))
    return AutoMemoryState(botId, enabled, revision, flag("atCapacity"))
}

suspend fun ChatClient.autoMemory(token: String, botId: String): AutoMemoryState =
    request(token, HttpMethod.Get, "memory-settings", query = listOf("botId" to validateBotId(botId))) {
        it.autoMemoryState(botId)
    }

suspend fun ChatClient.setAutoMemory(token: String, botId: String, enabled: Boolean, revision: Long): AutoMemoryState {
    require(revision in 0..maxVersion)
    val body = buildJsonObject {
        put("botId", validateBotId(botId))
        put("enabled", enabled)
        put("revision", revision)
    }
    val expected = if (enabled == (revision % 2L == 1L)) revision else revision + 1
    return request(token, HttpMethod.Put, "memory-settings", body) {
        it.autoMemoryState(botId).also { state -> require(state.enabled == enabled && state.revision == expected) }
    }
}

private fun JsonObject.runRecord(bot: String, session: String): CollaborationRun {
    if ("targetBotId" in this) exact("id","botId","sessionId","task","status","result","error","steps","targetBotId","sourceMessageId") else exact("id","botId","sessionId","task","status","result","error","steps")
    require(string("botId")==bot && string("sessionId")==session && validText(string("task"),1600))
    val steps = getValue("steps").jsonArray
    require(steps.size <= 3)
    val visited = mutableSetOf(bot)
    var from = bot
    val chain = steps.map { row ->
        val step = row.jsonObject
        step.exact("fromBotId","toBotId","instruction")
        val to = validateBotId(step.string("toBotId"))
        require(step.string("fromBotId")==from && visited.add(to) && validText(step.string("instruction"),1600))
        CollaborationStep(from,to,step.string("instruction")).also { from = to }
    }
    val result = string("result")
    val error = string("error")
    val status = string("status")
    require(when(status) {
        "completed" -> chain.isNotEmpty() && validText(result,1600) && error.isEmpty()
        "failed" -> result.isEmpty() && error.matches(Regex("[a-z_]{1,48}"))
        "cancelled" -> result.isEmpty() && (error.isEmpty() || error=="grant_revoked")
        "running", "interrupted" -> result.isEmpty() && error.isEmpty()
        else -> false
    })
    val target=this["targetBotId"]?.let { validateBotId(string("targetBotId")) } ?: ""
    val source=this["sourceMessageId"]?.let { string("sourceMessageId").also { id -> require(id.length in 1..128) } } ?: ""
    if(target.isNotEmpty()) require(chain.single().toBotId==target)
    return CollaborationRun(validateBotId(string("id")),bot,session,string("task"),status,result,error,chain,target,source)
}
private fun JsonObject.state(bot: String, session: String): CollaborationState {
    exact("botId","sessionId","enabled","revision","runs")
    require(string("botId")==bot && string("sessionId")==session)
    val rows = getValue("runs").jsonArray
    require(rows.size<=32)
    val runs = rows.map { it.jsonObject.runRecord(bot,session) }
    require(runs.distinctBy { it.id }.size==runs.size)
    return CollaborationState(bot,session,flag("enabled"),revision(),runs)
}
suspend fun ChatClient.collaboration(token: String, botId: String, sessionId: String, before: String? = null): CollaborationState =
    request(token,HttpMethod.Get,"collaboration",query=scope(botId,sessionId) + listOfNotNull(before?.let { "before" to validateBotId(it) }),limit=2*1024*1024L) { it.state(botId,sessionId) }

suspend fun ChatClient.setCollaboration(
    token: String, botId: String, sessionId: String, enabled: Boolean, revision: Long,
): CollaborationState {
    require(revision in 0..maxVersion)
    val body = payload(botId,sessionId) { put("enabled",enabled); put("revision",revision) }
    return request(token,HttpMethod.Put,"collaboration",body,limit=2*1024*1024L) {
        it.state(botId,sessionId).also { s -> require(s.enabled==enabled && s.revision in revision..revision+1) }
    }
}
suspend fun ChatClient.startCollaboration(
    token: String, botId: String, sessionId: String, id: String, task: String, revision: Long, targetBotId:String?=null,sourceMessageId:String?=null,targetModelId:String="",targetDestinationId:String="",
): CollaborationRun {
    require(revision in 0..maxVersion && validText(task,1600))
    require((targetBotId==null)==(sourceMessageId==null))
    val body = payload(botId,sessionId) {
        put("id", validateBotId(id)); put("task", task); put("revision", revision)
        if (targetBotId != null && sourceMessageId != null) {
            requirePreviewDestination(targetDestinationId)
            require(sourceMessageId.length in 1..128)
            put("targetBotId", validateBotId(targetBotId))
            put("targetModelId", targetModelId.also { if (it.isNotEmpty()) validateBotId(it) })
            put("targetDestinationId", targetDestinationId)
            put("sourceMessageId", sourceMessageId)
        }
    }
    return request(token,HttpMethod.Post,"collaboration/runs",body,acceptCreated=true) {
        it.runRecord(botId,sessionId).also { r -> require(r.id==id && r.task==task && r.targetBotId==targetBotId.orEmpty() && r.sourceMessageId==sourceMessageId.orEmpty()) }
    }
}
suspend fun ChatClient.cancelCollaboration(token: String, botId: String, sessionId: String, id: String): CollaborationRun =
    request(token,HttpMethod.Post,"collaboration/runs/"+validateBotId(id)+"/cancel",payload(botId,sessionId)) {
        it.runRecord(botId,sessionId).also { r -> require(r.id==id && r.status!="running") }
    }

suspend fun ChatClient.mergeMemories(token: String, session: String, target: BotMemory, source: BotMemory, text: String) =
    request(token, HttpMethod.Post, "memories/${validateBotId(target.id)}/merge", payload(target.botId, session) {
        put("sourceId", source.id); put("text", text)
        put("revision", target.revision); put("sourceRevision", source.revision)
    }) { it.memory(target.botId) }

suspend fun ChatClient.memorySource(token: String, session: String, memory: BotMemory): ChatMessage =
    request(token, HttpMethod.Get, "memories/${validateBotId(memory.id)}/source", query = scope(memory.botId, session)) {
        require(it.string("id") == memory.sourceMessage && it.string("sessionId") == memory.sourceSession)
        ChatMessage(memory.sourceMessage, it.string("content"), it.string("createdAt"),
            reply = it.optionalString("reply").orEmpty(), botId = memory.botId, sessionId = memory.sourceSession)
    }
