package local.abu.data

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRedirect
import kotlin.io.encoding.Base64
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.readBuffer
import kotlinx.io.readByteArray
import kotlinx.serialization.json.*

data class GroupItem(val id: String, val title: String, val owner: String, val inviteId: String, val latest: GroupLine? = null, val unread: Int = 0, val notify: Long = 0, val mention: Long = 0, val muted: Boolean = false)
data class GroupDirectory(val groups: List<GroupItem>, val invitations: List<GroupItem>)
data class GroupBotInfo(val id: String, val name: String, val available: Boolean, val limit: String = "inherit", val modelId: String = "", val modelLabel: String = "", val destination: String = "")
private val groupIdPattern = Regex("[A-Za-z0-9_-]{1,128}")

fun appendGroupBotMention(draft: String, id: String): String? {
    require(groupIdPattern.matches(id))
    val separator = if (draft.isEmpty() || draft.last().isWhitespace()) "" else " "
    return (draft + separator + "@[$id] ").takeIf { botCodePoints(it) <= 1200 }
}
data class GroupInviteInfo(val id: String, val username: String)
data class GroupAttachment(val id: String, val name: String, val mime: String, val size: Int, val promptBytes: Int = 0, val unavailable: Boolean = false)
data class GroupReceipt(val text: String, val revised: Boolean)
data class GroupLine(
    val seq: Long, val kind: String, val author: String, val text: String, val state: String, val role: String, val at: String,
    val revision: Long = 0, val withdrawn: Boolean = false, val quote: Long = 0,
    val quoteText: String = "", val quoteAuthor: String = "", val forwardedBy: String = "",
    val attachment: GroupAttachment? = null,
    val knowledgeSources: List<JsonObject> = emptyList(),
)
data class GroupPage(
    val id: String, val title: String, val owner: String, val members: List<String>, val bots: List<GroupBotInfo>,
    val invitations: List<GroupInviteInfo>, val messages: List<GroupLine>, val cursor: Long, val more: Boolean, val generation: String? = null, val reset: Boolean = false,
    val changes: Long? = null, val patches: List<GroupLine> = emptyList(), val changesMore: Boolean = false,
    val muted: Boolean = false, val mode: String = "", val host: String = "",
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

    suspend fun page(token: String, id: String, after: Long): GroupPage =
        readPage(token, id, "after=$after", after)

    suspend fun timeline(token: String, id: String, generation: String? = null, after: Long = 0, before: Long = 0, changes: Long? = null): GroupPage {
        val query = when {
            generation == null -> "page=latest"
            before > 0 -> "page=before&before=$before&generation=${segmentOrEmpty(generation)}"
            else -> "page=after&after=$after&generation=${segmentOrEmpty(generation)}" + (changes?.let { "&changes=$it" } ?: "")
        }
        return readPage(token, id, query, after = if (before > 0) 0 else after, before = before)
    }

    suspend fun at(token: String, id: String, seq: Long): GroupPage =
        readPage(token, id, "page=at&at=$seq", after = 0)

    private suspend fun readPage(token: String, id: String, query: String, after: Long, before: Long = 0): GroupPage {
        require(after >= 0)
        val root = request(token, "/${segment(id)}?$query", limit = 2L * 1024 * 1024)
        require(root.string("id") == id)
        val messages = root.objects("messages").map(::line)
        val cursor = root.getValue("cursor").jsonPrimitive.long
        val reset = root["reset"]?.jsonPrimitive?.boolean ?: false
        val start = if (reset) 0 else after
        val min = if (before > 0 && !reset) before else Long.MAX_VALUE
        require(messages.size <= 50 && messages.all { it.seq > start && it.seq < min } &&
            messages.zipWithNext().all { (a, b) -> a.seq < b.seq } &&
            (if (messages.isEmpty() && before > 0 && !reset) cursor == before else cursor == (messages.lastOrNull()?.seq ?: start)))
        val more = root.getValue("more").jsonPrimitive.boolean
        require(!more || messages.isNotEmpty())
        return GroupPage(id, root.string("title"), root.string("owner"),
            root.getValue("members").jsonArray.map { it.jsonPrimitive.content },
            root.objects("bots").map { GroupBotInfo(segment(it.string("id")), it.string("name"), it.getValue("available").jsonPrimitive.boolean,
                it.optional("limit").ifBlank { "inherit" }, it.optional("modelId"), it.optional("modelLabel"), it.optional("destination")) },
            root.objects("invitations").map { GroupInviteInfo(segment(it.string("id")), segment(it.string("username"))) },
            messages, cursor, more, root["generation"]?.jsonPrimitive?.content, reset,
            root["changes"]?.jsonPrimitive?.long, (root["patches"] as? JsonArray)?.map { line(it.jsonObject) }.orEmpty(),
            root.flag("changesMore"), root.flag("muted"), root.optional("mode"), root.optional("host"))
    }

    suspend fun searchKnowledge(token: String, group: String, question: String): List<JsonObject> =
        request(token, "/${segment(group)}/knowledge?q=${question.encodeURLParameter()}").objects("hits")

    suspend fun askKnowledge(token: String, group: String, id: String, question: String,
                             files: List<String>, bot: GroupBotInfo, confirm: String = ""): JsonObject =
        request(token, "/${segment(group)}/knowledge", HttpMethod.Post, buildJsonObject {
            put("id", segment(id)); put("question",question); put("ask",segment(bot.id))
            put("destination",bot.destination); put("files",buildJsonArray { files.forEach { add(segment(it)) } })
            if (confirm.isNotEmpty()) put("confirm",confirm)
        })

    suspend fun create(token: String, title: String, botId: String): GroupItem =
        item(request(token, method = HttpMethod.Post, body = objectOf("title" to title, "botId" to segment(botId))))

    suspend fun send(token: String, id: String, messageId: String, text: String,
                     quote: Long = 0, attachment: String = "", ask: String = "", destination: String = "") =
        change(token, "/${segment(id)}/messages", buildJsonObject {
            put("id", segment(messageId))
            originalMessage(text, quote, attachment, ask, destination).forEach { (key, value) -> put(key, value) }
        })

    private fun originalMessage(text: String, quote: Long, attachment: String, ask: String, destination: String) =
        buildJsonObject {
            put("text", text)
            if (quote > 0) put("quote", quote)
            if (attachment.isNotEmpty()) put("attachment", segment(attachment))
            if (ask.isNotEmpty()) put("ask", segment(ask))
            if (destination.isNotEmpty()) put("destination", destination)
        }

    suspend fun verifyReceipt(token: String, id: String, messageId: String, text: String,
                              quote: Long, attachment: String, ask: String, destination: String): Boolean {
        val root = request(token, "/${segment(id)}/messages/${segment(messageId)}", HttpMethod.Post,
            originalMessage(text, quote, attachment, ask, destination))
        require(root.string("id") == messageId)
        return root.getValue("matches").jsonPrimitive.boolean
    }

    suspend fun savedText(token: String, id: String, messageId: String): String? = receipt(token, id, messageId)?.text

    suspend fun receipt(token: String, id: String, messageId: String): GroupReceipt? = try {
        val root = request(token, "/${segment(id)}/messages/${segment(messageId)}")
        require(root.string("id") == messageId)
        GroupReceipt(root.string("text"), root.flag("revised"))
    } catch (e: GroupRequestException) {
        if (e.status == 405 || e.status == 404 && e.code in setOf("", "group_message_not_found")) null else throw e
    }

    suspend fun action(token: String, id: String, body: JsonObject) =
        change(token, "/${segment(id)}/actions", body)

    suspend fun upload(token: String, id: String, uploadId: String, name: String, bytes: ByteArray, ocr: String = ""): GroupAttachment =
        attachment(request(token, "/${segment(id)}/attachments/${segment(uploadId)}?name=${name.encodeURLParameter()}" +
            (if (ocr.isNotEmpty()) "&ocr=${ocr.encodeURLParameter()}" else ""),
            HttpMethod.Post, raw = bytes))

    suspend fun discardAttachment(token: String, id: String, item: GroupAttachment) {
        require(request(token, "/${segment(id)}/attachments/${segment(item.id)}", HttpMethod.Delete).flag("ok"))
    }

    suspend fun file(token: String, id: String, item: GroupAttachment): ByteArray {
        require(!item.unavailable)
        val response = request(token, "/${segment(id)}/attachments/${segment(item.id)}", limit = 6L * 1024 * 1024)
        val actual = attachment(response)
        require(actual.id == item.id && actual.name == item.name && actual.mime == item.mime && actual.size == item.size && !actual.unavailable)
        return Base64.decode(response.string("data")).also { require(it.size == item.size) }
    }

    suspend fun acknowledge(token: String, id: String, seq: Long, generation: String) {
        val body = buildJsonObject { put("seq", seq); put("generation", generation) }
        change(token, "/${segment(id)}/read", body)
    }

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
        raw: ByteArray? = null, limit: Long = 1024L * 1024,
    ): JsonObject {
        require(isValidSessionToken(token))
        return http.prepareRequest(endpoint + path) {
            this.method = method
            expectSuccess = false
            bearerAuth(token)
            if (raw != null) {
                contentType(ContentType.Application.OctetStream)
                setBody(raw)
            } else if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }
        }.execute { response ->
            val status = response.status.value
            val cap = if (status in 200..201) limit else 4096L
            val bytes = response.bodyAsChannel().readBuffer(cap + 1).readByteArray()
            if (status !in 200..201) {
                val code = if (bytes.size <= cap) runCatching { parseAppJson(bytes).optional("error") }.getOrDefault("") else ""
                throw GroupRequestException(status, code)
            }
            require(bytes.size <= cap)
            parseAppJson(bytes)
        }
    }

    private fun item(root: JsonObject): GroupItem {
        val invite = root.optional("inviteId")
        return GroupItem(segment(root.string("id")), root.string("title"), root.string("owner"), invite,
            if (invite.isEmpty()) root["latest"]?.jsonObject?.let(::line) else null,
            if (invite.isEmpty()) root["unread"]?.jsonPrimitive?.int ?: 0 else 0,
            if (invite.isEmpty()) root.number("notify") else 0, if (invite.isEmpty()) root.number("mention") else 0,
            invite.isEmpty() && root.flag("muted"))
    }
    private fun line(root: JsonObject) =
        GroupLine(root.getValue("seq").jsonPrimitive.long, root.string("kind"), root.string("author"), root.string("text"),
            root.optional("state"), root.optional("role"), root.string("at"), root.number("revision"), root.flag("withdrawn"),
            root.number("quote"), root.optional("quoteText"), root.optional("quoteAuthor"), root.optional("forwardedBy"),
            (root["attachment"] as? JsonObject)?.let(::attachment),
            root["knowledgeSources"]?.jsonArray.orEmpty().map { it.jsonObject })
    private fun attachment(root: JsonObject) = GroupAttachment(segment(root.string("id")), root.string("name"),
        root.string("mime"), root.getValue("size").jsonPrimitive.int.also { require(it in 1..4 * 1024 * 1024) }, root.number("promptBytes").toInt(), root.flag("unavailable"))
    private fun JsonObject.flag(key: String) = get(key)?.jsonPrimitive?.boolean ?: false
    private fun JsonObject.number(key: String) = get(key)?.jsonPrimitive?.long ?: 0L
    private fun segmentOrEmpty(value: String) = if (value.isEmpty()) "" else segment(value)
    private fun JsonObject.optional(key: String) = get(key)?.jsonPrimitive?.content ?: ""
    private fun JsonObject.objects(key: String) = getValue(key).jsonArray.map { it.jsonObject }
    private fun objectOf(vararg fields: Pair<String, String>) = buildJsonObject { fields.forEach { (key, value) -> put(key, value) } }
    private fun segment(value: String) = value.also { require(groupIdPattern.matches(it)) }
}
