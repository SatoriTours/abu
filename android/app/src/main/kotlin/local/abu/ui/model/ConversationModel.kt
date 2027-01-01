package local.abu.ui.model

import local.abu.data.Bot
import local.abu.data.ChatMessage
import local.abu.data.DEFAULT_BOT_ID
import local.abu.data.GroupItem
import local.abu.ui.ChatSession
import local.abu.ui.ChatState
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

internal sealed class ConversationItem(val key: String, val activity: Instant?, val isPinned: Boolean = false) {
    class Private(
        val bot: Bot,
        val chat: ChatState,
        val preview: String = formatPreview(chat.messages),
        activity: Instant? = parseInstantOrNull(chat.messages.lastOrNull()?.createdAt),
    ) : ConversationItem("private:${bot.id}", activity, bot.id == DEFAULT_BOT_ID)

    class Group(val group: GroupItem) : ConversationItem("group:${group.id}", parseInstantOrNull(group.latest?.at)) {
        val preview = groupPreview(group)
    }

    fun match(chats: ChatSession, query: String): ConversationItem? {
        if (query.isEmpty()) return this
        return when (this) {
            is Group -> takeIf { group.title.contains(query, true) || preview.contains(query, true) }
            is Private -> {
                val snippet = chats.findLoadedSnippet(bot.id, query)
                if (snippet != null) Private(bot, chat, searchPreview(snippet, query), activity)
                else takeIf {
                    bot.name.contains(query, true) || preview.contains(query, true) ||
                        bot.instructions.contains(query, true) || (isPinned && query.equals("Abu", true))
                }
            }
        }
    }
}

internal fun sortConversations(
    privateRows: List<ConversationItem.Private>,
    groups: List<GroupItem>,
): List<ConversationItem> = buildList(privateRows.size + groups.size) {
    addAll(privateRows)
    // Group directories may repeat an ID. Keep the last row under its original key.
    groups.associateBy { it.id }.values.mapTo(this, ConversationItem::Group)
    sortWith(compareByDescending<ConversationItem> { it.isPinned }.thenByDescending { it.activity })
}

private fun groupPreview(group: GroupItem): String = group.latest?.let { line ->
    val content = if (line.kind == "decision") when (line.state) {
        "busy" -> "模型繁忙，本条未生成"
        "interrupted" -> "本条模型处理已中断"
        else -> "本条模型处理失败"
    } else line.text.lineSequence().firstOrNull().orEmpty().ifBlank { line.attachment?.name.orEmpty() }
    "${line.author} · $content"
} ?: "暂无消息"

private val whitespace = Regex("\\s+")

internal fun findMessageSnippet(
    messages: List<ChatMessage>,
    query: String,
    maxLength: Int = 44,
): String? {
    val needle = query.trim()
    if (needle.isEmpty() || maxLength <= 0) return null
    val required = needle.substringAfterLast(' ')
    fun snippet(source: String): String? {
        if (source.length < needle.length) return null
        // A phrase keeps its last word across whitespace folding. Avoid a second scan for single words.
        val exactSuffix = required.length < needle.length && source.contains(required)
        if (!exactSuffix && !source.contains(required, ignoreCase = true)) return null
        val normalized = source.replace(whitespace, " ").trim()
        val hit = normalized.indexOf(needle, ignoreCase = true)
        if (hit < 0) return null
        val length = normalized.codePointCount(0, normalized.length)
        if (length <= maxLength) return normalized
        val hitPoint = normalized.codePointCount(0, hit)
        val context = (maxLength - needle.codePointCount(0, needle.length)).coerceAtLeast(0) / 2
        val start = (hitPoint - context).coerceIn(0, length - maxLength)
        val from = normalized.offsetByCodePoints(0, start)
        val to = normalized.offsetByCodePoints(from, maxLength)
        val prefix = if (from > 0) "…" else ""
        val suffix = if (to < normalized.length) "…" else ""
        return prefix + normalized.substring(from, to) + suffix
    }
    for (msg in messages.asReversed()) {
        val result = snippet(msg.reply) ?: snippet(msg.content) ?: snippet(msg.materialName)
        if (result != null) return result
    }
    return null
}

private val FullTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm")
private val ClockFormatter = DateTimeFormatter.ofPattern("HH:mm")
private val DayFormatter = DateTimeFormatter.ofPattern("MM-dd")

internal fun formatTimeGreeting(hour: Int = LocalTime.now().hour): String = when (hour) {
    in 5..11 -> "早上好，今天从哪件事开始？"
    in 12..13 -> "中午好，今天从哪件事开始？"
    in 14..17 -> "下午好，今天从哪件事开始？"
    in 18..22 -> "晚上好，今天从哪件事开始？"
    else -> "夜深了，今天从哪件事开始？"
}

// Instant spans a wider range than a local calendar date.
private fun Instant?.atZoneOrNull(zone: ZoneId): ZonedDateTime? = try {
    this?.atZone(zone)
} catch (_: DateTimeException) {
    null
}

internal fun formatChatTime(value: String?): String =
    parseInstantOrNull(value).atZoneOrNull(ZoneId.systemDefault())?.format(FullTimeFormatter).orEmpty()

internal fun formatRelativeChatTime(
    value: String?,
    now: Instant = Instant.now(),
    zone: ZoneId = ZoneId.systemDefault(),
): String {
    return parseInstantOrNull(value).relativeChatTime(now, zone)
}

internal fun Instant?.relativeChatTime(now: Instant, zone: ZoneId): String {
    val local = atZoneOrNull(zone) ?: return ""
    val today = now.atZoneOrNull(zone)?.toLocalDate() ?: return ""
    val diffSeconds = Duration.between(this, now).seconds
    if (diffSeconds in 0..59) return "刚刚"
    return when (today.toEpochDay() - local.toLocalDate().toEpochDay()) {
        0L -> local.format(ClockFormatter)
        1L -> "昨天"
        else -> local.format(DayFormatter)
    }
}

internal fun formatShortClock(
    value: String?,
    zone: ZoneId = ZoneId.systemDefault(),
): String = parseInstantOrNull(value).atZoneOrNull(zone)?.format(ClockFormatter).orEmpty()

internal fun formatChatDayHeader(
    value: String?,
    now: Instant = Instant.now(),
    zone: ZoneId = ZoneId.systemDefault(),
): String {
    val local = parseInstantOrNull(value).atZoneOrNull(zone) ?: return ""
    val today = now.atZoneOrNull(zone)?.toLocalDate() ?: return ""
    val clock = local.format(ClockFormatter)
    return when (today.toEpochDay() - local.toLocalDate().toEpochDay()) {
        0L -> "今天 $clock"
        1L -> "昨天 $clock"
        else -> "${local.format(DayFormatter)} $clock"
    }
}

internal fun shouldShowTimeHeader(
    previousCreatedAt: String?,
    currentCreatedAt: String?,
    zone: ZoneId = ZoneId.systemDefault(),
): Boolean {
    val current = parseInstantOrNull(currentCreatedAt).atZoneOrNull(zone) ?: return false
    val previous = parseInstantOrNull(previousCreatedAt).atZoneOrNull(zone) ?: return true
    if (previous.toLocalDate() != current.toLocalDate()) return true
    return Duration.between(previous, current).abs() >= Duration.ofMinutes(5)
}

private fun parseInstantOrNull(value: String?): Instant? {
    if (value.isNullOrBlank()) return null
    return try {
        Instant.parse(value)
    } catch (_: DateTimeException) {
        null
    }
}

fun formatPreview(messages: List<ChatMessage>): String {
    if (messages.isEmpty()) {
        return ""
    }
    val last = messages.last()
    val answered = last.reply.isNotBlank() &&
        (last.replyStatus == "completed" || last.replyStatus == "interrupted")
    val raw = when {
        answered -> last.reply
        last.materialName.isNotBlank() -> "附件 · " + last.materialName
        else -> last.content
    }
    val firstLine = raw.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotEmpty() }
        .orEmpty()
    val preview = plainPreview(firstLine)
    val short = truncateCodePoints(preview, 80)
    return if (short.length < preview.length) "$short…" else short
}

internal fun searchPreview(snippet: String, query: String): String =
    plainPreview(snippet).takeIf { it.contains(query, ignoreCase = true) } ?: snippet

private val quotePrefix = Regex("^>+\\s+")
private val headingPrefix = Regex("^#{1,6}\\s+")
private val listPrefix = Regex("^(?:[-*+]|\\d+[.)])\\s+")
private val asteriskEmphasis = Regex("\\*([^*]+)\\*")
private val underscoreEmphasis = Regex("(?<![\\w])_([^_]+)_(?![\\w])")

private fun plainPreview(firstLine: String): String =
    firstLine
        .replace(quotePrefix, "")
        .replace(headingPrefix, "")
        .replace(listPrefix, "")
        .replace("**", "")
        .replace("~~", "")
        .replace("`", "")
        .replace(asteriskEmphasis, "$1")
        .replace(underscoreEmphasis, "$1")
        .trim()
        .ifEmpty { firstLine }
