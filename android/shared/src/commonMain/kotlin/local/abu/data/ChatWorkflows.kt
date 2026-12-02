package local.abu.data

import io.ktor.http.HttpMethod
import kotlinx.serialization.json.*
import kotlin.time.Instant

/** Exactly one previewed item; PDF pages are rendered locally, never a PDF URL. */
data class ChatMaterial(val name: String, val mime: String, val data: String, val modelId: String, val destinationId: String = "")
data class ReminderDraft(val content: String, val frequency: String, val runAt: String?, val weekday: Int?, val localTime: String?)

internal fun ChatMaterial.wire(): JsonObject {
    require(name.isNotBlank() && botCodePoints(name) in 1..120)
    require(if (mime == "text/plain") data.isNotBlank() && botCodePoints(data) in 1..3600
        else mime in setOf("image/jpeg", "image/png") && data.length in 1..699052)
    if (modelId.isNotEmpty()) validateBotId(modelId)
    requirePreviewDestination(destinationId)
    return buildJsonObject {
        put("name",name); put("mime",mime); put("data",data); put("modelId",modelId); put("destinationId",destinationId)
    }
}

suspend fun ChatClient.reminderDraft(token:String, botId:String, sessionId:String, messageId:String, timeZone:String): ReminderDraft {
    val body = buildJsonObject {
        put("botId",validateBotId(botId)); put("sessionId",validateBotId(sessionId)); put("id",messageId); put("timeZone",timeZone)
    }
    return request(token,HttpMethod.Post,"reminder-draft",body) { o ->
        require(o.string("botId")==botId && o.string("sessionId")==sessionId && o.string("id")==messageId)
        val freq = o.string("frequency").also { require(it in setOf("once","weekly")) }
        ReminderDraft(o.string("content"),freq,o["runAt"]?.let { o.string("runAt").also { t -> Instant.parse(t) } },
            o["weekday"]?.jsonPrimitive?.let { require(!it.isString && it.int in 1..7); it.int },
            o["localTime"]?.let { o.string("localTime").also { t -> require(t.matches(Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]"))) } })
    }
}

suspend fun ChatClient.summary(token:String,botId:String,sessionId:String):String =
    request(token,HttpMethod.Get,"summary",query=listOf("botId" to validateBotId(botId),"sessionId" to validateBotId(sessionId))) {
        require(it.string("botId")==botId && it.string("sessionId")==sessionId)
        it.string("summary").also { s -> require(botCodePoints(s) in 0..1600) }
    }


internal fun requirePreviewDestination(id: String) {
    if (id.isBlank() || id.length > 128) throw ChatException("请刷新模型目录并重新确认发送目标", "material_model_changed")
}
