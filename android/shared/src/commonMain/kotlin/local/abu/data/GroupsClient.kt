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

data class GroupItem(val id: String, val title: String, val owner: String, val inviteId: String)
data class GroupDirectory(val groups: List<GroupItem>, val invitations: List<GroupItem>)
data class GroupBotInfo(val id: String, val name: String, val available: Boolean)
private val groupIdPattern = Regex("[A-Za-z0-9_-]{1,128}")

fun appendGroupBotMention(draft: String, id: String): String? {
    require(groupIdPattern.matches(id))
    val separator = if (draft.isEmpty() || draft.last().isWhitespace()) "" else " "
    return (draft + separator + "@[$id] ").takeIf { botCodePoints(it) <= 1200 }
}
data class GroupInviteInfo(val id: String, val username: String)
data class GroupLine(
    val seq: Long, val kind: String, val author: String, val text: String, val state: String, val role: String, val at: String,
)
data class GroupPage(
    val id: String, val title: String, val owner: String, val members: List<String>, val bots: List<GroupBotInfo>,
    val invitations: List<GroupInviteInfo>, val messages: List<GroupLine>, val cursor: Long, val more: Boolean,
) {
    // The wire cursor still acknowledges decisions that have no timeline row.
    val visibleMessages: List<GroupLine> get() = messages.filterNot { it.kind == "decision" && it.state == "silent" }
}
class GroupRequestException(val status: Int, val code: String = "") : Exception(code)

class GroupsClient(private val http: HttpClient, server: String, allowCleartext: Boolean) {
    private val endpoint = requireNotNull(normalizeServerBaseUrl(server, allowCleartext)) + "/api/groups"
    init { require(http.pluginOrNull(HttpRedirect) == null) }

    suspend fun directory(token: String): GroupDirectory {
        val root = request(token)
        return GroupDirectory(root.objects("groups").map(::item), root.objects("invitations").map(::item))
    }

    suspend fun page(token: String, id: String, after: Long): GroupPage {
        require(after >= 0)
        val root = request(token, "/${segment(id)}?after=$after")
        require(root.string("id") == id)
        val messages = root.objects("messages").map {
            GroupLine(it.getValue("seq").jsonPrimitive.long, it.string("kind"), it.string("author"), it.string("text"),
                it.optional("state"), it.optional("role"), it.string("at"))
        }
        val cursor = root.getValue("cursor").jsonPrimitive.long
        require(messages.size <= 50 && (messages.firstOrNull()?.seq ?: (after + 1)) > after &&
            messages.zipWithNext().all { (a, b) -> a.seq < b.seq } && cursor == (messages.lastOrNull()?.seq ?: after))
        val more = root.getValue("more").jsonPrimitive.boolean
        require(!more || messages.isNotEmpty())
        return GroupPage(id, root.string("title"), root.string("owner"),
            root.getValue("members").jsonArray.map { it.jsonPrimitive.content },
            root.objects("bots").map { GroupBotInfo(segment(it.string("id")), it.string("name"), it.getValue("available").jsonPrimitive.boolean) },
            root.objects("invitations").map { GroupInviteInfo(segment(it.string("id")), segment(it.string("username"))) },
            messages, cursor, more)
    }

    suspend fun create(token: String, title: String, botId: String): GroupItem =
        item(request(token, method = HttpMethod.Post, body = objectOf("title" to title, "botId" to segment(botId))))

    suspend fun send(token: String, id: String, messageId: String, text: String) =
        change(token, "/${segment(id)}/messages", objectOf("id" to segment(messageId), "text" to text))
    suspend fun join(token: String, invite: GroupItem) =
        change(token, "/${segment(invite.id)}/join", objectOf("inviteId" to segment(invite.inviteId)))
    suspend fun invite(token: String, id: String, username: String) =
        change(token, "/${segment(id)}/invites", objectOf("username" to username))
    suspend fun addBot(token: String, id: String, botId: String) =
        change(token, "/${segment(id)}/bots", objectOf("botId" to segment(botId)))
    suspend fun remove(token: String, id: String, kind: String, target: String) {
        require(kind in setOf("members", "invites", "bots"))
        require(request(token, "/${segment(id)}/$kind/${segment(target)}", HttpMethod.Delete).getValue("ok").jsonPrimitive.boolean)
    }

    private suspend fun change(token: String, path: String, body: JsonObject) {
        require(request(token, path, HttpMethod.Post, body).getValue("ok").jsonPrimitive.boolean)
    }

    private suspend fun request(
        token: String, path: String = "", method: HttpMethod = HttpMethod.Get, body: JsonObject? = null,
    ): JsonObject {
        require(isValidSessionToken(token))
        return http.prepareRequest(endpoint + path) {
            this.method = method
            expectSuccess = false
            bearerAuth(token)
            if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }
        }.execute { response ->
            val status = response.status.value
            val limit = if (status in 200..201) 512L * 1024 else 4096L
            val bytes = response.bodyAsChannel().readBuffer(limit + 1).readByteArray()
            if (status !in 200..201) {
                val code = if (bytes.size <= limit) runCatching { parseAppJson(bytes).optional("error") }.getOrDefault("") else ""
                throw GroupRequestException(status, code)
            }
            require(bytes.size <= limit)
            parseAppJson(bytes)
        }
    }

    private fun item(root: JsonObject) =
        GroupItem(segment(root.string("id")), root.string("title"), root.string("owner"), root.optional("inviteId"))
    private fun JsonObject.optional(key: String) = get(key)?.jsonPrimitive?.content ?: ""
    private fun JsonObject.objects(key: String) = getValue(key).jsonArray.map { it.jsonObject }
    private fun objectOf(vararg fields: Pair<String, String>) = buildJsonObject { fields.forEach { (key, value) -> put(key, value) } }
    private fun segment(value: String) = value.also { require(groupIdPattern.matches(it)) }
}
