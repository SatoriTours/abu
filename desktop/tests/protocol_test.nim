import std/[base64, json, strutils, unicode, unittest]
import ../protocol

suite "Abu desktop protocol":
  test "sync rejects duplicate sessions, wrong roles and malformed versions":
    let row = %*{"botId":"abu","sessionId":"default","version":"v1","unread":true}
    let doc = %*{"cursor":"c1","directory":"d1","sessions":[row]}
    check doc.chatSnapshot("abu").revision("default").unread
    expect ValueError: discard doc.chatSnapshot("leaf")
    doc["sessions"].add row
    expect ValueError: discard doc.chatSnapshot("abu")
    doc["sessions"] = %*[row]
    doc["cursor"] = %"x&botId=leaf"
    expect ValueError: discard doc.chatSnapshot("abu")
    doc["cursor"] = %"c1"
    row["version"] = %"v/2"
    expect ValueError: discard doc.chatSnapshot("abu")

  test "sync indexes unordered sessions, compares by content and clears on switch":
    let home = %*{"botId":"abu","sessionId":"default","version":"v1","unread":false}
    let other = %*{"botId":"abu","sessionId":"work","version":"v2","unread":true}
    let doc = %*{"cursor":"c1","directory":"d1","sessions":[other,home]}
    let snapshot = doc.chatSnapshot("abu")
    check snapshot.anyUnread and snapshot.isUnread("work") and not snapshot.isUnread("default")
    check snapshot.revision("work") == ChatRevision(version:"v2",unread:true)
    check snapshot.revision("missing") == ChatRevision()
    check not snapshot.isUnread("missing")
    doc["sessions"] = %*[home,other]
    check snapshot == doc.chatSnapshot("abu")
    other["version"] = %"v3"
    check snapshot != doc.chatSnapshot("abu")
    doc["sessions"] = %*[other]
    expect ValueError: discard doc.chatSnapshot("abu")
    doc["sessions"] = %*[home]
    check not doc.chatSnapshot("abu").anyUnread
    var m = Model(sync:snapshot,scope:Scope(bot:"abu",session:"default"))
    m.selectChat("abu","work")
    check not m.sync.anyUnread and not m.sync.isUnread("work") and m.sync.revision("work") == ChatRevision()
    check snapshot.revision("work").unread

  test "history trims Unicode whitespace, groups stably and clears text separately":
    var m = Model(scope:Scope(session:"b"),sessions: @[
      Choice(id:"a",label:"Plan A"), Choice(id:"b",label:"PLAN B"),
      Choice(id:"c",label:"plan C",pinned:true), Choice(id:"d",label:"Plan D",pinned:true),
      Choice(id:"e",label:"Plan E",archived:true,favorite:true), Choice(id:"f",label:"Other",archived:true),
      Choice(id:"g",label:"Other")])
    m.historyFilter.text="　pLaN \t"
    check m.historySections == (current: @[1],others: @[2,3,0])
    m.historyFilter.text="　 "
    check m.historySections.others == @[2,3,0,6]
    m.historyFilter=HistoryFilter(text:"absent",archived:true,favorites:true)
    check m.historySections.others.len==0 and m.historySections.current.len==0
    m.historyFilter.clear()
    check m.historyFilter == HistoryFilter(reset:1,archived:true,favorites:true)
    check m.historySections.others == @[4]
    m.historyFilter.clear(all=true)
    check m.historyFilter == HistoryFilter(reset:2)
    check m.historySections == (current: @[1],others: @[2,3,0,6])

  test "history trims both Unicode edges and preserves literal internal spaces":
    var m = Model(sessions: @[Choice(id:"a",label:"Plan\u3000Öffnen"),
      Choice(id:"b",label:"Plan Öffnen"), Choice(id:"c",label:"Plan  Öffnen"),
      Choice(id:"d",label:"其他")])
    for query in ["Plan\u3000", "\u3000Plan", " \u00A0pLaN\u2009\t\u3000", "öffNEN\u3000"]:
      m.historyFilter.text=query
      check m.historySections.others == @[0,1,2]
    for query in ["", "\u3000", "\t\u00A0\u2009 \u3000"]:
      m.historyFilter.text=query
      check m.historySections.others == @[0,1,2,3]
    for i,space in ["\u3000"," ","  "]:
      m.historyFilter.text="\u2002PLAN" & space & "öffnen\u3000"
      check m.historySections.others == @[int(i)]

  test "unavailable, failed, older or covered pages never request a native tail check":
    var m=Model(ready:true,scope:Scope(bot:"abu",session:"default"),page:Page(rows: @[Message(id:"m")]))
    m.sync=chatSnapshot(%*{"cursor":"c","directory":"d","sessions":[
      {"botId":"abu","sessionId":"default","version":"v1","unread":true}]},"abu")
    check m.wantsChatReceipt
    m.ready=false
    check not m.wantsChatReceipt
    m.ready=true
    m.pageReadFailed=true
    check not m.wantsChatReceipt
    m.pageReadFailed=false
    m.older=true
    check not m.wantsChatReceipt
    m.older=false
    m.documentReceiptHold=true
    check not m.wantsChatReceipt
    m.documentReceiptHold=false
    m.panel=historyPanel
    check not m.wantsChatReceipt

  test "only a bare HTTPS origin or explicit test loopback":
    check origin("https://family.example:8443/") == "https://family.example:8443"
    for bad in ["http://family.example", "http://127.0.0.1:1", "https://a@evil",
                "https://a/api", "https://a?b", "https://a#b", "https://a\nx"]:
      expect ValueError: discard origin(bad)
    check origin("http://127.0.0.1:1234", true) == "http://127.0.0.1:1234"
    for bad in ["https://family.example","http://localhost", "http://127.0.0.1.evil", "http://127.0.0.1@evil"]:
      expect ValueError: discard origin(bad, true)

  test "identity and bearer must match the login":
    expect ValueError: discard identity(%*{"username":"other","token":"test"}, "abc")
    expect ValueError: discard identity(%*{"username":"abc","token":"test\r\nx"}, "abc")

  test "UTF-8 split at byte boundaries, comments, CRLF, done":
    var s: Events
    var got: seq[Frame]
    for c in ": hello\r\nevent: delta\r\ndata: {\"delta\":\"你好\\n\"}\r\n\r\nevent: done\ndata: {}\n\n":
      got.add s.feed($c)
    check got.len == 2
    check got[0].kind == "delta"
    check got[0].data["delta"].getStr == "你好\n"
    check got[1].kind == "done"

  test "reject wrong role, conversation, message and generation":
    let scope = Scope(bot:"abu", session:"default", message:"m", run:"r")
    let row = %*{"id":"m","botId":"abu","sessionId":"default","runId":"r",
      "content":"问","reply":"答","replyStatus":"completed","createdAt":"2026-01-01"}
    check parseMessage(row, scope).reply == "答"
    for key in ["botId", "sessionId", "id", "runId"]:
      var wrong = row.copy
      wrong[key] = %"other"
      expect ValueError: discard parseMessage(wrong, scope)
    row.delete("runId")
    expect ValueError: discard parseMessage(row, scope)

  test "opaque historical IDs and cursors are byte-bounded, not URL paths":
    let scope = Scope(bot:"abu",session:"default")
    for id in ["old item","/a?b&x=+%#c","..","读\n\0","a".repeat(128)]:
      let row = %*{"id":id,"botId":"abu","content":"old","createdAt":"2026-12-12"}
      let page = history(%*{"sessionId":"default","messages":[row],"modelConfigured":true,
        "hasMore":true,"nextBefore":id}, scope)
      check page.before == id and page.rows[0].id == id
    for id in ["","x".repeat(129),"读".repeat(43)]:
      expect ValueError:
        discard parseMessage(%*{"id":id,"botId":"abu","content":"old","createdAt":"now"}, scope)
    check not validId("old item")
    expect ValueError:
      discard parseMessage(%*{"id":"old item","botId":"other","content":"old","createdAt":"now"}, scope)
    expect ValueError:
      discard parseMessage(%*{"id":"old item","botId":"abu","content":"old","createdAt":"now"},
        Scope(bot:"abu",session:"default",message:"old item"))

  test "large conversation pages keep newest turns and a usable cursor":
    var j = %*{"sessionId":"default","modelConfigured":true,"messages":[],"hasMore":false}
    for i in 0..9:
      j["messages"].add %*{"botId":"abu","id": $i,"content":"问",
        "createdAt":"2026-12-12","reply":repeat("读",16000)}
    let page = history(j, Scope(bot:"abu",session:"default"))
    check page.rows.len in 1..4
    check page.rows[^1].id == "9"
    check page.before == page.rows[0].id

  test "switches ignore late stream data, 401 clears draft and credentials":
    var m = Model(epoch:1, server:"https://home", username:"lee",draft:"private",scope:Scope(bot:"abu",session:"default"))
    m.bindVerified("test")
    m.selectChat("abu", "next")
    check m.draft == ""
    check not m.accepts(1)
    m.draft = "new"
    m.selectChat("star","default")
    check m.draft == ""
    m.selectChat("abu","default")
    check m.draft == "private"
    m.selectChat("abu","next")
    check m.draft == "new"
    m.clearAccount()
    m.selectChat("abu","default")
    check m.token == "" and m.draft == "" and not m.accepts(2)

  test "draft recovery binds both identity and conversation":
    var m = Model(server:"https://home",username:"lee")
    m.bindVerified("test")
    m.selectChat("abu","default")
    m.draft = "待发送"
    m.selectChat("star","default")
    m.username = "other"
    m.selectChat("abu","default")
    check m.draft == ""
    m.username = "lee"
    m.server = "https://other"
    m.selectChat("abu","default")
    check m.draft == ""

  test "session snapshots, model destination and material binding":
    let session = %*{"id":"default","botId":"abu","title":"初见","modelSource":"selected","modelId":"pro"}
    let selected = choice(session,"abu")
    check selected.modelId == "pro"
    session["modelSource"] = %"default"
    expect ValueError: discard choice(session,"abu")
    let item = %*{"id":"pro","name":"图文","vision":true,"destinationId":"bound"}
    let catalog = models(%*{"models":[item]})
    expect ValueError: discard models(%*{"models":[item,item]})
    let mat = Material(name:"笔记.txt",mime:"text/plain",data:"第二行",modelId:"pro",destination:"bound")
    check mat.wire(catalog[0])["destinationId"].getStr == "bound"
    var invalid = mat
    invalid.data = "字".repeat(3601)
    expect ValueError: discard invalid.wire(catalog[0])
    invalid = mat
    invalid.destination = "old"
    expect ValueError: discard invalid.wire(catalog[0])
    invalid = mat
    invalid.name = "C:\\secret.txt"
    expect ValueError: discard invalid.wire(catalog[0])

  test "personal reminders are not ordinary prompts":
    var m=Model(draft:"明天下午三点提醒我喝水")
    check m.reminderIntent
    m.quote="q"
    check not m.reminderIntent
    m.quote=""
    for t in ["谢谢提醒","提醒功能怎么用？","记住：明天提醒我喝水","聊聊定时提醒"]:
      m.draft=t
      check not m.reminderIntent

  test "historical ids never become traversal paths":
    check messagePath("old item &?") == "messages/old%20item%20%26%3F"
    for id in ["..",".","a/b","a\\b","x\n",""]:
      expect ValueError: discard messagePath(id)

  test "quoted excerpt flattens whitespace and cuts on rune boundaries":
    check flattenQuote("  第一行\n\n  第二行\t第三行  ") == "第一行 第二行 第三行"
    check flattenQuote("表情😀\n\n测试") == "表情😀 测试"
    let long = "字".repeat(45)
    let cut = flattenQuote(long)
    check cut.runeLen == quoteLimit + 1 and cut.endsWith("…") and validateUtf8(cut) == -1
    let mixed = "a" & "😀".repeat(quoteLimit + 1)
    let clipped = flattenQuote(mixed)
    check validateUtf8(clipped) == -1 and clipped.runeLen == quoteLimit + 1
    check flattenQuote("line1\r\n\u3000line2") == "line1 line2"

  test "quoted source resolves only from the loaded page by exact id and createdAt":
    let created = "2026-12-12T09:40:00Z"
    let rows = @[
      Message(id: "s1", content: "第一条中文原文，带换行\n  和  空白。", reply: "不应显示的回复正文",
        material: "材料名.md", created: created),
      Message(id: "old item", content: "历史不透明 ID 的原文", created: created)]
    let expected = "引用：第一条中文原文，带换行 和 空白。"
    check flattenQuote(rows[0].content) == "第一条中文原文，带换行 和 空白。"
    check quoteForComposer(rows, "s1") == expected
    check quoteForMessage(rows, "s1", created) == expected
    check quoteForMessage(rows, "old item", created) == "引用：历史不透明 ID 的原文"
    check quoteForComposer(rows, "old item") == "引用：历史不透明 ID 的原文"
    for view in [quoteForComposer(rows, "s1"), quoteForMessage(rows, "s1", created)]:
      check not view.contains("不应显示") and not view.contains("材料名")
    # 时间戳不符、缺失时间戳、源不在当前页都不展示原文
    check quoteForMessage(rows, "s1", "2026-12-12T09:40:01Z") == quoteUnavailable
    check not quoteForMessage(rows, "s1", "2026-12-12T09:40:01Z").contains("第一条")
    check quoteForMessage(rows, "s1", "") == quoteUnavailable
    check not quoteForMessage(rows, "s1", "").contains("第一条")
    check quoteForMessage(rows, "absent", created) == quoteNotInPage
    check quoteForComposer(rows, "absent") == quoteNotInPage
    check quoteForComposer(rows, "") == quoteNotInPage
    # 同 ID 不同 createdAt：只认匹配那条
    let dup = @[Message(id: "d", content: "旧内容", created: "a"),
      Message(id: "d", content: "新内容", created: "b")]
    check quoteForMessage(dup, "d", "a") == "引用：旧内容"
    check quoteForMessage(dup, "d", "b") == "引用：新内容"
    check quoteForMessage(dup, "d", "c") == quoteUnavailable
    check not quoteForMessage(dup, "d", "c").contains("内容")

  test "legacy messages keep quotes readable but need createdAt proof for excerpt":
    let created = "2026-12-12T09:40:00Z"
    let rows = @[Message(id: "s1", content: "中文原文", created: created)]
    let legacy = parseMessage(%*{"id": "m", "botId": "abu", "content": "问", "createdAt": created,
      "quoteId": "s1", "replyStatus": "completed"}, Scope(bot: "abu", session: "default"))
    check legacy.quote == "s1" and legacy.quoteCreated == ""
    check quoteForMessage(rows, legacy.quote, legacy.quoteCreated) == quoteUnavailable
    let current = parseMessage(%*{"id": "m2", "botId": "abu", "content": "问", "createdAt": created,
      "quoteId": "s1", "quoteCreated": created}, Scope(bot: "abu", session: "default"))
    check current.quoteCreated == created
    check quoteForMessage(rows, current.quote, current.quoteCreated) == "引用：中文原文"
    let longCreated = "x".repeat(97)
    expect ValueError:
      discard parseMessage(%*{"id": "m3", "botId": "abu", "content": "问", "createdAt": created,
        "quoteId": "s1", "quoteCreated": longCreated}, Scope(bot: "abu", session: "default"))

  test "quote selection follows current scope and never stores excerpt text":
    var m = Model(server: "https://home", username: "lee")
    m.bindVerified("test")
    m.selectChat("abu", "default")
    m.page.rows = @[Message(id: "s1", content: "当前页原文", created: "t")]
    m.quote = "s1"
    check quoteForComposer(m.page.rows, m.quote) == "引用：当前页原文"
    m.selectChat("star", "default")
    check m.quote == "" and quoteForComposer(m.page.rows, "s1") == quoteNotInPage
    m.selectChat("abu", "default")
    check m.quote == "s1"
    var saved = 0
    for item in m.drafts:
      if item.bot == "abu" and item.session == "default":
        check item.quote == "s1" and item.text == ""
        inc saved
    check saved == 1
    m.page.rows = @[Message(id: "s1", content: "换页后的内容", created: "t2")]
    check quoteForComposer(m.page.rows, m.quote) == "引用：换页后的内容"
    m.quote = ""
    check m.quote == ""

suite "desktop document contract":
  let id = "doc-12345678901234567890123456789012"
  let talk = Scope(bot:"leaf",session:"work")
  let meta = %*{"id":id,"name":"报告.md","format":"pdf","scope":"temporary",
    "createdAt":"2026-12-15","segmentCount":2,"textBytes":22}
  let receipt = %*{"id":id,"mode":"summarize","modelId":"","destinationId":"target",
    "selectionId":"AAEAAgAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}
  let segments = %*[
    {"segment":1,"page":2,"text":"<b>原文</b>"},
    {"segment":2,"page":3,"text":"第二段"}
  ]

  test "scope is explicit, percent encoded, and preview has no query":
    check documentPath(DocumentRequest(kind:docUpload,name:"报告 & a.md",key:"first",raw:"正文"),talk) ==
      "chat/documents?botId=leaf&sessionId=work&name=%E6%8A%A5%E5%91%8A%20%26%20a.md&uploadId=first"
    check documentPath(DocumentRequest(kind:docSearch,area:libraryDocs,query:"甲+乙"),talk) ==
      "chat/documents/search?scope=library&q=%E7%94%B2%2B%E4%B9%99"
    check documentPath(DocumentRequest(kind:docPreview,area:libraryDocs,id:id),talk) ==
      "chat/documents/" & id & "/preview"
    check documentPath(DocumentRequest(kind:docRead,id:id,offset:1,limit:1),talk) ==
      "chat/documents/" & id & "?botId=leaf&sessionId=work&offset=1&limit=1"
    expect ValueError:
      discard documentPath(DocumentRequest(kind:docCopy,area:libraryDocs,id:id,key:"first"),talk)

  test "empty upload bytes are rejected before building a route":
    expect ValueError:
      discard documentPath(DocumentRequest(kind:docUpload,name:"notes.txt",key:"upload",raw:""),talk)

  test "pages cannot skip text and source location must use original scope":
    let first = meta.copy
    first["segments"] = %*[segments[0]]
    first["nextOffset"] = %1
    let call = DocumentRequest(kind:docRead,id:id,limit:1)
    let page = first.documentPage(call)
    check page.next == 1
    check page.parts[0].text == "<b>原文</b>"
    first["nextOffset"] = %2
    expect ValueError: discard first.documentPage(call)
    let source = DocumentSource(id:id,name:"报告.md",segment:2,page:3,bot:"leaf",session:"work")
    check source.sourceRequest(talk).offset == 1
    expect ValueError: discard source.sourceRequest(Scope(bot:"leaf",session:"default"))
    var shared = source
    shared.area = libraryDocs
    check shared.sourceRequest(Scope(bot:"abu",session:"default")).area == libraryDocs

  test "summary preview preserves the complete frozen selection and rejects omissions":
    let call = DocumentRequest(kind:docPreview,id:id,mode:"summarize",question:"全文总结")
    let target = Choice(label:"实际模型",destination:"target")
    let response = %*{"selection":receipt.copy,"document":meta,"segments":segments}
    let preview = response.documentPreview(call,target)
    check parseJson(preview.selection) == receipt
    check preview.parts.len == 2
    check preview.parts[1].page == 3
    response["segments"] = %*[segments[0]]
    expect ValueError: discard response.documentPreview(call,target)
    response["segments"] = segments
    response["selection"]["selectionId"] = %"AAEAAwAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
    expect ValueError: discard response.documentPreview(call,target)
    response["selection"]["selectionId"] = receipt["selectionId"]
    response["selection"]["destinationId"] = %"switched"
    expect ValueError: discard response.documentPreview(call,target)

  test "only a matching bound chat, preview epoch, mode, text and target are authorized":
    var m = Model(server:"https://host",username:"demo",scope:talk,panel:documentsPanel,
      phase:idle,ready:true,page:Page(configured:true),epoch:9,
      sessions: @[Choice(id:"work",source:"default")],
      catalogItems: @[Choice(label:"实际模型",destination:"target")])
    m.bindVerified("synthetic")
    let call = DocumentRequest(kind:docPreview,id:id,mode:"summarize",question:"全文总结")
    m.documents.id = id
    m.documents.mode = call.mode
    m.documents.question = call.question
    let preview = (%*{"selection":receipt,"document":meta,"segments":segments}).documentPreview(call,m.activeModel)
    m.freezeDocument(call,preview)
    check m.documentAuthorized(9)
    check not m.documentAuthorized(8)
    m.draft = "未发送的普通草稿"
    check m.documentAuthorized(9)
    m.quote = "ordinary"
    check not m.documentAuthorized(9)
    m.quote = ""
    m.material.name = "old.txt"
    check not m.documentAuthorized(9)
    m.material = Material()
    m.documents.question = "改过的问题"
    check not m.documentAuthorized(9)
    m.documents.question = call.question
    m.catalogItems[0].destination = "changed"
    check not m.documentAuthorized(9)
    m.catalogItems[0].destination = "target"
    m.scope.session = "other"
    check not m.documentAuthorized(9)
    m.scope = talk
    m.username = "other"
    check not m.documentAuthorized(9)
    m.username = "demo"
    m.discardDocumentPreview()
    check not m.documentAuthorized(9)

  test "history and done keep original coordinates without marking old materials as documents":
    let j = %*{"id":"m","botId":"leaf","sessionId":"work","content":"问","createdAt":"now",
      "runId":"r","reply":"答","replyStatus":"completed","usesSource":true,
      "document":receipt,"documentSources":[{"documentId":id,"name":"报告.md",
        "scope":"temporary","segment":2,"page":3}]}
    var expected = talk
    expected.message = "m"
    expected.run = "r"
    let saved = j.parseMessage(expected)
    check saved.documentId == id
    check saved.documentSources[0].bot == "leaf"
    check saved.documentSources[0].session == "work"
    check saved.documentSources[0].segment == 2
    check saved.documentSources[0].page == 3
    j["documentSources"][0]["documentId"] = %"doc-00000000000000000000000000000000"
    expect ValueError: discard j.parseMessage(expected)
    j.delete("documentSources")
    j.delete("document")
    j["materialName"] = %"legacy.pdf"
    let old = j.parseMessage(expected)
    check old.material == "legacy.pdf"
    check old.documentId == "" and old.documentSources.len == 0

  test "the public source list also identifies document history without exposing its frozen receipt":
    let current = %*{"id":"m","botId":"leaf","sessionId":"work","content":"问","createdAt":"now",
      "usesSource":true,"documentSources":[{"documentId":id,"name":"报告.md",
        "scope":"library","segment":2}]}
    let msg = current.parseMessage(talk)
    check msg.documentId == id
    check msg.documentSources[0].area == libraryDocs
    check msg.documentSources[0].session == ""


  test "ordered mixed previews reject duplicate choices, forged positions and oversized material":
    let library=meta.copy
    let second="doc-98765432109876543210987654321098"
    library["id"] = %second
    library["scope"] = %"library"
    let target=Choice(label:"实际模型",destination:"target")
    var call=DocumentRequest(kind:docPreview,mode:"compare",question:"全文比较",
      selected: @[meta.documentInfo,library.documentInfo])
    var multi= %*{"mode":"compare","documentIds":[id,second],"modelId":"","destinationId":"target",
      "selectionId":encode("\0\2\0\1\0\2\0\2\0\1\0\2" & repeat('\0',32),safe=true).strip(chars={'='})}
    let reply= %*{"selection":multi,"documents":[{"document":meta,"segments":segments.copy},
      {"document":library,"segments":segments.copy}]}
    let preview=reply.documentPreview(call,target)
    check preview.groups.len==2 and preview.groups[1].info.area==libraryDocs
    check parseJson(preview.selection)==multi
    check call.documentPath(talk)=="chat/documents/preview"
    swap(call.selected[0],call.selected[1])
    expect ValueError: discard reply.documentPreview(call,target)
    swap(call.selected[0],call.selected[1])
    call.selected.add call.selected[0]
    expect ValueError: discard call.documentPreviewBody(talk,target)
    call.selected.setLen(2)
    reply["documents"][0]["segments"][0]["text"] = %repeat("长",1001)
    expect ValueError: discard reply.documentPreview(call,target)
    reply["documents"][0]["segments"][0]["text"] = %repeat("长",15)
    expect ValueError: discard reply.documentPreview(call,target)
    reply["documents"][0]["segments"][0]["text"] = segments[0]["text"]
    multi["selectionId"] = %encode("\0\2\0\1\0\3\0\2\0\1\0\2" & repeat('\0',32),safe=true).strip(chars={'='})
    expect ValueError: discard reply.documentPreview(call,target)
