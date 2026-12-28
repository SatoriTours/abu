import std/[json, strutils, unicode]
import ./protocol

const
  botSharePrefix* = "ABU-BOT-1:"
  maxBotShareBytes* = 64 * 1024

proc hasNonblankName(name: string): bool =
  for rune in name.runes:
    # Kotlin Char.isWhitespace also treats U+001C–U+001F as whitespace.
    if not rune.isWhiteSpace and int(rune) notin 0x1c..0x1f: return true

proc valid*(bot: BotShare): bool =
  bot.name.runeLen in 1..40 and bot.instructions.runeLen <= 4000 and
    validateUtf8(bot.name) == -1 and hasNonblankName(bot.name) and validateUtf8(bot.instructions) == -1 and
    '\0' notin bot.name and '\0' notin bot.instructions and
    bot.avatar in ["abu","fluff","leaf","flame","wave"] and (bot.modelId == "" or validId(bot.modelId))

proc botShare*(data: JsonNode): BotShare =
  result = BotShare(name:data.field("name"),avatar:data.field("avatar"),
    instructions:data.field("instructions"),modelId:data.field("modelId",optional=true))
  require(result.valid)

proc shareText*(bot: BotShare): string =
  require(bot.valid)
  result = botSharePrefix & $(%*{"name":bot.name,"avatar":bot.avatar,
    "instructions":bot.instructions,"modelId":bot.modelId})
  result = result.replace("\u0085","\\u0085").replace("\u2028","\\u2028").replace("\u2029","\\u2029")
  require(result.len <= maxBotShareBytes)

# A flat object of four strings. Nim's JSON reader accepts some non-JSON
# extensions and drops duplicate fields, so check the shape before decoding strings.
proc quoted(raw: string, pos: var int): string =
  require(pos < raw.len and raw[pos] == '"')
  let start = pos
  inc pos
  while pos < raw.len and raw[pos] != '"':
    require(raw[pos] >= ' ')
    if raw[pos] == '\\':
      inc pos
      require(pos < raw.len and raw[pos] in {'"','\\','/','b','f','n','r','t','u'})
      if raw[pos] == 'u':
        require(pos+4 < raw.len and raw[pos+1..pos+4].allCharsInSet(HexDigits))
        inc pos, 4
    inc pos
  require(pos < raw.len)
  inc pos
  result = parseJson(raw[start..<pos]).getStr
  require(validateUtf8(result) == -1 and '\0' notin result)
  for rune in result.runes: require(int(rune) notin 0xd800..0xdfff)

proc parseBotShare*(raw: string): BotShare =
  require(raw.len <= maxBotShareBytes and raw.startsWith(botSharePrefix & "{") and
    raw.find({'\0','\r','\n'}) < 0 and validateUtf8(raw) == -1)
  var pos = botSharePrefix.len+1
  var fields = newJObject()
  template skipSpaces() =
    while pos < raw.len and raw[pos] in {' ','\t'}: inc pos
  for i in 0..3:
    skipSpaces()
    let key = quoted(raw,pos)
    require(key in ["name","avatar","instructions","modelId"] and not fields.hasKey(key))
    skipSpaces()
    require(pos < raw.len and raw[pos] == ':')
    inc pos
    skipSpaces()
    fields[key] = %quoted(raw,pos)
    skipSpaces()
    require(pos < raw.len and raw[pos] == (if i == 3: '}' else: ','))
    inc pos
  require(pos == raw.len)
  result = botShare(fields)
