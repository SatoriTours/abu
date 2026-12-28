package local.abu.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BotShareTest {
    private val shared = """ABU-BOT-1:{"name":"读书助手","avatar":"leaf","instructions":"请用中文摘要","modelId":""}"""

    @Test
    fun desktopFixtureIsTheAndroidWireFormat() {
        val decoded = decodeBotShare(shared)
        assertEquals(BotShare("读书助手", BotAvatar.LEAF, "请用中文摘要", ""), decoded)
        assertEquals(shared, encodeBotShare(Bot("local-private-id", decoded.name, decoded.instructions, decoded.avatar, 42)))
    }

    @Test
    fun instructionsStayOnOneLineWithoutChangingTheirContents() {
        val instructions = "前半段\n后半段\r\n引号\"\u2028保留 Unicode 分隔符"
        val bot = Bot("local-only", "示例", instructions, BotAvatar.FLAME, 2, "alt_model")
        val wire = encodeBotShare(bot)
        assertFalse(wire.any { it == '\r' || it == '\n' || it == '\u2028' })
        assertEquals(BotShare(bot.name, bot.avatar, instructions, "alt_model"), decodeBotShare(wire))
        assertEquals(instructions, decodeBotShare(wire.replace("\\u2028", "\u2028")).instructions)
    }

    @Test
    fun rejectsExtraDuplicateMissingAndInvalidFields() {
        val invalid = listOf(
            " " + shared,
            shared.replace(":{", ": {"),
            shared + "\n",
            shared.replace("leaf", "bogus"),
            shared.replace("\"modelId\":\"\"", "\"modelId\":null"),
            shared.replace("\"modelId\":\"\"", "\"modelId\":\"invalid id\""),
            shared.replace(",\"modelId\":\"\"", ""),
            shared.dropLast(1) + ",\"id\":\"existing\"}",
            shared.dropLast(1) + ",\"name\":\"duplicate\"}",
            shared.replace("读书助手", "名".repeat(41)),
            shared.replace("请用中文摘要", "文".repeat(4001)),
            shared.replace("请用中文摘要", "文".repeat(22_000)),
            shared.replace("请用中文摘要", "\\u0000"),
        )
        invalid.forEachIndexed { index, text ->
            assertTrue(runCatching { decodeBotShare(text) }.isFailure, "invalid share $index")
        }
    }
}
