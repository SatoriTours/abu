import std/[unittest,strutils]
import ../reading
import ../protocol
import leaf/gallery_document_protocol

suite "native reading":
  test "paragraph, selectable code, table, and plain HTML":
    let doc = parseReading("# 示例\n\n**重点** *斜体*\n- 读书\n> 想法\n```nim\nlet x = 42\n```\n|城市|气温|\n|---|---|\n|苏州|26|\n<script>not code</script>")
    check doc.codes == @["let x = 42"]
    check "苏州" in doc.view.text and "26" in doc.view.text
    check "<script>not code</script>" in doc.view.text
    var seen:set[DocFormat]
    for span in doc.view.spans: seen.incl span.format
    check {DocFormat.heading,DocFormat.strong,DocFormat.emphasis,DocFormat.quote,DocFormat.code,DocFormat.number} <= seen
    validateDocumentProps(doc.view.text,DocumentProps(mode:DocumentMode.text,spans:doc.view.spans))
  test "link allow-list, literal unfinished code and hostile input fallback":
    check externalUrl("https://example.com?a=1&b=2")
    for bad in ["file:///tmp/private","javascript:x","https://u:p@host/path","http://127.0.0.1","https://ok/%0a"]:
      check not externalUrl(bad)
    check parseReading("```python\n**raw**").codes.len == 0
    check parseReading("**x**\n".repeat(5000)).view.text.len > 0
    check parseReading("😀\r\n# 中文").view.text == "😀\n中文"
  test "conversation preview uses the first readable Markdown line":
    check previewText("**轻松的半日路线**\n\n- 10:00 出发") == "轻松的半日路线"
    check previewText(" \r\n# 清单\r\n\n下一行") == "清单"
    check previewText("[行程](https://example.com)") == "行程"
    check previewText("   ") == ""
  test "reply cache matches exact text and keeps only eligible rows":
    var cache: ReplyCache
    cache.resize(pageSize)
    var msg = Message(id:"same-message", status:"completed", reply:"**first answer**")
    let first = cache.replyReading(0,msg)
    check first != nil
    check cache.replyReading(0,msg) == first
    msg.reply = "**selected answer**"
    let selected = cache.replyReading(0,msg)
    check selected != first and selected.view.text == "selected answer"
    msg.status = "running"
    check cache.replyReading(0,msg) == nil
    msg.status = "completed"
    check cache.replyReading(0,msg) != selected
    msg.documentId = "document"
    check cache.replyReading(0,msg) == nil
    msg.documentId = ""
    let restored = cache.replyReading(0,msg)
    cache.resize(0)
    cache.resize(pageSize+1)
    check cache.replyReading(0,msg) != restored
    check cache.replyReading(pageSize,msg) != cache.replyReading(pageSize,msg)
    msg.reply = "**" & "a".repeat(64*1024)
    check cache.replyReading(0,msg) != cache.replyReading(0,msg)
    msg.reply = "incomplete ["
    let literal = cache.replyReading(0,msg)
    check literal.view.spans.len == 0
    check cache.replyReading(0,msg) == literal
  test "15 completed replies remain parsed through 100 input and stream renders":
    var cache: ReplyCache
    var rows: array[pageSize, Message]
    for i in 0..<rows.high:
      rows[i] = Message(status:"completed",reply:"## Reply " & $i & "\n**formatted answer**")
    rows[^1].status = "running"
    var initial: array[pageSize, ref Reading]
    var misses = 0
    for frame in 0..<100:
      cache.resize(rows.len)
      rows[^1].reply.add "*delta* "
      for i,msg in rows:
        let doc=cache.replyReading(i,msg)
        if frame == 0: initial[i] = doc
        if doc != nil and (frame == 0 or doc != initial[i]): inc misses
    check misses == rows.high
    echo "Completed Markdown parse work across 100 renders: before=", 100*rows.high, " after=", misses
