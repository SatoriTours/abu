import std/[unittest,strutils]
import ../reading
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
