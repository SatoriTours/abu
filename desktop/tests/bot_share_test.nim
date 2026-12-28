import std/[json, strutils, unittest]
import ../[bot_share, protocol]

const sample = """ABU-BOT-1:{"name":"读书助手","avatar":"leaf","instructions":"请用中文摘要","modelId":""}"""

suite "portable bot sharing":
  test "Android sample and canonical single-line UTF-8 output":
    let bot = parseBotShare(sample)
    check bot == BotShare(name:"读书助手",avatar:"leaf",instructions:"请用中文摘要")
    check shareText(bot) == sample
    let named = BotShare(name:"引号 \" 和 \\",avatar:"fluff",instructions:"第一行\n第二行 📘",modelId:"vision")
    let wire = shareText(named)
    check '\n' notin wire and parseBotShare(wire) == named
    let lineSeparators = BotShare(name:"角色",avatar:"wave",instructions:"一\u0085二\u2028三\u2029四")
    check parseBotShare(shareText(lineSeparators)) == lineSeparators
    check "\\u2028" in shareText(lineSeparators) and "\\u2029" in shareText(lineSeparators)
    check parseBotShare("""ABU-BOT-1:{"modelId":"vision","avatar":"fluff","instructions":"","name":"角色"}""").modelId == "vision"

  test "reject non-bot material and malformed or ambiguous JSON":
    for raw in [
      sample & "\n", sample & "{}", sample & repeat('a',maxBotShareBytes),
      sample.replace("ABU-BOT-1:", "ABU-BOT-2:"),
      sample.replace(":{", ": {"),
      sample.replace("\"modelId\":\"\"", "\"apiKey\":\"opaque\""),
      sample.replace("\"modelId\":\"\"", "\"name\":\"另一个\""),
      sample.replace(",\"modelId\":\"\"", ","),
      sample.replace("\"leaf\"", "\"bad-avatar\""),
      sample.replace("\"请用中文摘要\"", "\"\\v\""),
      sample.replace("\"请用中文摘要\"", "\"\\uD800\""),
      sample.replace("\"请用中文摘要\"", "false"),
      sample.replace("\"请用中文摘要\"", "\"a\t\"")]:
      expect ValueError:
        discard parseBotShare(raw)

  test "reject whitespace-only names including Kotlin's control separators":
    for name in ["\x1c", "\x1d", "\x1e", "\x1f", "\t\n\x1c\u00a0\u3000"]:
      let bot = BotShare(name:name,avatar:"leaf",instructions:"第一行\n第二行")
      expect ValueError:
        discard shareText(bot)
      expect ValueError:
        discard parseBotShare(sample.replace("\"读书助手\"", $(%name)))
    let bot = BotShare(name:"读书\n助手",avatar:"leaf",instructions:"第一行\n第二行")
    check parseBotShare(shareText(bot)) == bot
