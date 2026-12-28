package local.abu.data

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val BOT_SHARE_PREFIX = "ABU-BOT-1:"
const val MAX_BOT_SHARE_BYTES = 64 * 1024
private val botShareLineBreaks = charArrayOf('\r', '\n')

data class BotShare(val name: String, val avatar: BotAvatar, val instructions: String, val modelId: String)

fun encodeBotShare(bot: Bot): String {
    validateShare(BotShare(bot.name, bot.avatar, bot.instructions, bot.modelId))
    val json = buildJsonObject {
        put("name", bot.name)
        put("avatar", bot.avatar.wire)
        put("instructions", bot.instructions)
        put("modelId", bot.modelId)
    }.toString().replace("\u0085", "\\u0085").replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
    return (BOT_SHARE_PREFIX + json).also { require(it.encodeToByteArray().size <= MAX_BOT_SHARE_BYTES) }
}

fun decodeBotShare(text: String): BotShare {
    require(text.length <= MAX_BOT_SHARE_BYTES && text.startsWith(BOT_SHARE_PREFIX) &&
        text.indexOfAny(botShareLineBreaks) == -1)
    require(text.encodeToByteArray().size <= MAX_BOT_SHARE_BYTES)
    val json = text.removePrefix(BOT_SHARE_PREFIX)
    require(json.startsWith('{') && json.endsWith('}'))
    val objectValue = parseAppJson(json.encodeToByteArray(throwOnInvalidSequence = true))
    objectValue.exact("name", "avatar", "instructions", "modelId")
    val avatar = BotAvatar.entries.firstOrNull { it.wire == objectValue.string("avatar") }
    return BotShare(
        objectValue.string("name"), requireNotNull(avatar), objectValue.string("instructions"), objectValue.string("modelId"),
    ).also(::validateShare)
}

private fun validateShare(share: BotShare) {
    require(validBotText(share.name, share.instructions) && '\u0000' !in share.name && '\u0000' !in share.instructions)
    if (share.modelId.isNotEmpty()) validateBotId(share.modelId)
}
