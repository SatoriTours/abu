package local.abu.data

import io.ktor.http.HttpMethod
import kotlinx.serialization.json.*

suspend fun ChatClient.chatPrompts(token: String): List<JsonObject> = request(token, HttpMethod.Get, "prompts") {
    it.getValue("prompts").jsonArray.map { row -> row.jsonObject }
}

suspend fun ChatClient.writeChatPrompt(token: String, id: String, name: String, text: String, revision: Long, delete: Boolean) {
    val method = if (delete) HttpMethod.Delete else if (revision == 0L) HttpMethod.Post else HttpMethod.Put
    request(token, method, if (method == HttpMethod.Post) "prompts" else "prompts/" + validateBotId(id),
        buildJsonObject { put("id",id); put("name",name); put("text",text); put("revision",revision) }) { Unit }
}
