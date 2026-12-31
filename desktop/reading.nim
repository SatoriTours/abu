## Markdown is data, never HTML, a URI handler or an executable document.
import std/[strutils, unicode, sequtils]
import leaf/gallery_document_protocol
from ./protocol import Message, pageSize
export gallery_document_protocol

type Reading* = object
  view*:DocumentView
  codes*:seq[string]

type ReplyCache* = object
  rows: seq[tuple[raw: string, doc: ref Reading]]

proc externalUrl*(target:string):bool =
  target.startsWith("https://") and safeDocumentLink(target)

proc cells(line:string):seq[string] =
  var s = strutils.strip(line)
  if s.startsWith("|"): s = s[1..^1]
  if s.endsWith("|"): s.setLen(s.len-1)
  for part in s.split('|'): result.add strutils.strip(part)

proc separator(line:string):bool =
  if '|' notin line: return false
  let parts = cells(line)
  parts.len in 2..24 and parts.allIt(it.count('-') >= 3 and it.allCharsInSet({'-',':'}))

proc columns(s:string):int =
  for r in s.runes: result += (if r.int > 255: 2 else: 1)

proc table(lines:seq[string],i:var int):string =
  var rows = @[cells(lines[i])]
  var widths = rows[0].mapIt(it.columns)
  i += 2
  while i < lines.len and '|' in lines[i] and not lines[i].startsWith("```"):
    let row = cells(lines[i])
    if row.len != widths.len: break
    for n,v in row: widths[n] = max(widths[n], v.columns)
    rows.add row
    inc i
  for n,row in rows:
    if n > 0: result.add "\n"
    for j,v in row:
      if j > 0: result.add " │ "
      result.add v & repeat(" ",min(24,widths[j]-v.columns))
    if n == 0: result.add "\n" & widths.mapIt(repeat("─",min(30,it))).join("─┼─")

proc highlight(doc:var DocumentView,code:string,start:int) =
  let chars = code.toRunes
  var i = 0
  var pos = start
  template advance() =
    pos += (if chars[i].int > 65535: 2 else: 1)
    inc i
  while i < chars.len and doc.spans.len < 1500:
    let first = pos
    let token = i
    let c = chars[i].int
    var kind = DocFormat.literal
    advance()
    if c in [34,39]:
      kind = DocFormat.string
      while i < chars.len and chars[i].int != 10:
        let b = chars[i].int
        advance()
        if b == c: break
        if b == 92 and i < chars.len: advance()
    elif c in 48..57:
      kind = DocFormat.number
      while i < chars.len and chars[i].int in 48..57: advance()
    elif c in 65..90 or c in 97..122:
      while i < chars.len and chars[i].isAlpha: advance()
      if $chars[token..<i] notin ["true","false","null","nil","let","var","const","proc","def",
          "class","fn","func","return","if","else","for","in","import","from","while","function"]: continue
    else: continue
    doc.spans.add TextSpan(first:first,last:pos,format:kind)

proc parseReading*(raw:string):Reading =
  let source = newlineText(raw)
  try:
    let lines = documentText(source).split('\n')
    var i, cursor:int
    while i < lines.len:
      if i != 0:
        result.view.text.add "\n"
        inc cursor
      let line = lines[i]
      if line.startsWith("```") or (i+1 < lines.len and '|' in line and
          separator(lines[i+1]) and cells(line).len == cells(lines[i+1]).len):
        var piece:string
        if line.startsWith("```"):
          var last = i+1
          while last < lines.len and lines[last] != "```": inc last
          if last == lines.len:
            result.view.text.add lines[i..^1].join("\n")
            break
          piece = lines[i+1..<last].join("\n")
          i = last + 1
          if piece.len > 0:
            result.codes.add piece
            result.view.highlight(piece,cursor)
        else: piece = table(lines,i)
        let start = cursor
        cursor += utf16Length(piece)
        result.view.text.add piece
        if cursor > start: result.view.spans.add TextSpan(first:start,last:cursor,format:DocFormat.code)
      else:
        let view = markdownView(line)
        for original in view.spans:
          var span = original
          if span.format == DocFormat.link and not externalUrl(span.target): continue
          span.first += cursor
          span.last += cursor
          result.view.spans.add span
        result.view.text.add view.text
        cursor += utf16Length(view.text)
        inc i
      if result.view.spans.len > 2000 or result.view.text.len > 120*1024:
        raise newException(ValueError,"large document")
    validateDocumentProps(result.view.text,DocumentProps(mode:DocumentMode.text,spans:result.view.spans))
  except ValueError:
    result = Reading(view:DocumentView(text:source))

proc resize*(cache: var ReplyCache, count: int) =
  cache.rows.setLen(min(count, pageSize))

proc replyReading*(cache: var ReplyCache, index: int, msg: Message): ref Reading =
  let retain = index in 0..<cache.rows.len and msg.reply.len <= 64*1024
  if msg.documentId == "" and msg.status == "completed":
    if retain and cache.rows[index].doc != nil and cache.rows[index].raw == msg.reply:
      return cache.rows[index].doc
    if msg.reply.find({'*','`','#','>','[','|','_'}) >= 0:
      new result
      result[] = parseReading(msg.reply)
      if retain:
        cache.rows[index] = (msg.reply, result)
        return
  if index in 0..<cache.rows.len:
    reset cache.rows[index]

proc previewText*(raw:string):string =
  ## The sidebar gets at most 64 runes from recent(). Display only the
  ## first meaningful line; never attach a link or alter the searchable text.
  for line in raw.splitLines:
    let part = strutils.strip(line)
    if part.len == 0 or part.startsWith("```"): continue
    let plain = strutils.strip(parseReading(part).view.text)
    if plain.len > 0: return plain
