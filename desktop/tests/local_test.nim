import std/[unittest,strutils,base64,json]
import ../[protocol,vault,materials]

suite "local-only state":
  test "only authorized session ids survive; never persist message previews":
    var m=Model(server:"https://home",username:"test")
    m.bindVerified("token")
    m.selectChat("abu","other")
    m.ready=true
    m.page.rows= @[Message(content:"private-preview",created:"2026-01-01T00:00:00Z")]
    m.selectChat("star","default")
    check m.recent("abu").preview=="private-preview"
    let encoded=m.snapshot()
    check "private-preview" notin encoded
    let restored=decodeSession(encoded)
    check restored.recent("abu").session=="other"
    check restored.recent("abu").preview==""
    m.username="changed"
    check m.recent("abu").session==""
    m.bindVerified("different-token")
    check m.recents.len==0
    m.clearAccount()
    check m.recents.len==0
  test "no password, file bytes or unrelated drafts in protected snapshot":
    var m = Model(server:"https://home",username:"test",token:"temporary",password:"never-save")
    m.bindVerified(m.token)
    m.selectChat("abu","default")
    m.draft = "明天"
    m.material = Material(name:"private.txt",data:"file body")
    m.selectChat("star","default")
    m.draft = "周末"
    m.drafts.add Draft(server:"https://different",username:"test",bot:"abu",session:"default",text:"other")
    let encoded = snapshot(m)
    var hijack=m
    hijack.server="https://elsewhere"
    expect ValueError: discard snapshot(hijack)
    for raw in ["never-save","private.txt","file body","other"]: check raw notin encoded
    var restored = decodeSession(encoded)
    check restored.token == "temporary" and restored.password == ""
    restored.selectChat("abu","default")
    check restored.draft == "明天" and restored.material.name == ""
    restored.selectChat("star","default")
    check restored.draft == "周末"
    m.draft = "长".repeat(4001)
    expect ValueError: discard snapshot(m)
    expect ValueError: discard decodeSession(encoded.replace("https://home","http://unsafe"))
  test "group draft vault restores the same pending payload and clears on identity change":
    var m=Model(server:"https://home",username:"test")
    m.bindVerified("token")
    m.groupComposers= @[GroupComposer(id:"red",draft:" original ",pendingId:"send-id",pendingText:"original",
      quote:42,attachment:"file",ask:"abu",askTarget:"original-model"),
      GroupComposer(id:"blue",draft:"another")]
    m.groupRows= @[GroupItem(id:"red",latest:GroupMessage(text:"never-save-preview"),unread:3)]
    let raw=m.snapshot()
    check "never-save-preview" notin raw
    var restored=decodeSession(raw)
    check restored.groupComposers==m.groupComposers
    check restored.groupRows.len==0
    restored.username="other"
    restored.bindVerified("other-token")
    check restored.groupComposers.len==0
  test "PDF renderer only requests the selected page":
    for page in [-1,0,10000]:
      expect ValueError: discard readMaterial("/input.pdf",page)
  test "group PDF requests stay within the confirmed page count":
    for pages in [0, 1, 2]:
      check not groupPdfPageAllowed(0,pages)
      check groupPdfPageAllowed(1,pages)
      check groupPdfPageAllowed(2,pages)==(pages==2)
      check not groupPdfPageAllowed(3,pages)
    check not groupPdfPageAllowed((maxPdfPreviewPage+1).int64,maxPdfPreviewPage+1)
  when not defined(windows):
    test "Poppler metadata must report one valid page count":
      check pdfInfoPageCount("Title: fixture\nPages:            2\nPage size: 480 x 280 pts\n")==2
      check pdfInfoPageCount("Pages: 1\r\n")==1
      for invalid in ["", "Pages: 0", "Pages: -2", "Pages: 2 pages", "Pages: 9999999999",
          "Title: fixture\nPages: 1\nPages: 2", "Pages:\nPages: 2"]:
        check pdfInfoPageCount(invalid)==0
  test "shortcut priority: composition filtered at native boundary; never bypass forms or account checks":
    var m=Model(username:"test",server:"https://home",ready:true)
    m.bindVerified("local")
    m.phase=streaming
    check m.escapeAction(true)==stopGeneration
    check m.escapeAction(false)==returnPanel
    m.panel=reading
    check m.escapeAction(true)==returnPanel
    m.panel=home
    for phase in [posting,editing,checking,stopping,restoring,signingOut]:
      m.phase=phase
      check m.escapeAction(true)==ignoreKey and not m.canShortcut
    m.phase=idle
    check m.canShortcut and m.escapeAction(true)==returnPanel
    for page in [confirmSend,confirmDelete,confirmLink,editForm,servicesPanel,attachment]:
      m.panel=page
      check not m.canShortcut
    m.panel=home
    m.server="https://other"
    check not m.canShortcut
  test "reject invalid material before sending":
    for sample in ["x".repeat(3601),"\xFF","\0","%PDF-1.5","  \n%PDF-1.7\n%%EOF",""]:
      expect ValueError: discard preview("a.txt",sample)
    check preview("a.txt","你好").data == "你好"
    let png = decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVQIHWP4z8DwHwAFAAH/VscvDQAAAABJRU5ErkJggg==")
    check preview("a.png",png).mime == "image/png"
    var disguised = preview("a.png",png)
    disguised.destination = "target"
    let destination = Choice(label:"图片",vision:true,destination:"target")
    check disguised.wire(destination).hasKey("data")
    disguised.data = "pretend"
    expect ValueError: discard disguised.wire(destination)
    var big = png
    big[18] = '\x11'
    expect ValueError: discard preview("a.png",big)
    for name in ["p.pdf","../x.png","C:\\x.png","a.jpg"]:
      expect ValueError: discard preview(name,png)
