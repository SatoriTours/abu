package local.abu.ui.model

// Go's strings.TrimSpace uses Unicode White_Space (includes NEL, excludes U+001C..001F).
internal fun String.trimChatSpace(): String =
    trim { it in '\t'..'\r' || it == '\u0085' || Character.isSpaceChar(it) }

private val memoryPrefixes = listOf("记住这个：", "记住这个:", "记住：", "记住:")

// Null means ordinary message; an empty body is still a server command, and is invalid.
internal fun memoryCommandBody(raw: String): String? {
    val trimmed = raw.trimChatSpace()
    val prefix = memoryPrefixes.firstOrNull(trimmed::startsWith) ?: return null
    return trimmed.substring(prefix.length).trimChatSpace()
}

internal fun chatMessageError(value: String): String? = when {
    value.trimChatSpace().isEmpty() -> "请输入消息内容。"
    value.codePoints().anyMatch { it in 0xd800..0xdfff } -> "消息包含不完整的字符，请修改后发送。"
    value.codePointCount(0, value.length) > 4000 -> "消息最多 4000 个字符，请缩短后发送。"
    else -> null
}

internal fun newChatTextError(value: String): String? = chatMessageError(value) ?: memoryCommandBody(value)?.let { body ->
    when {
        body.isEmpty() -> "请在冒号后输入要记住的内容，或发送「记住这个」选择聊天原文。"
        body.codePointCount(0, body.length) > MAX_MEMORY_CODE_POINTS ->
            "记忆正文最多 $MAX_MEMORY_CODE_POINTS 个字符，请缩短后发送。"
        else -> null
    }
}

internal fun sendableChatText(value: String, busy: Boolean): String? =
    value.takeIf { !busy && newChatTextError(it) == null }
