import std/[httpcore, json, monotimes, strutils, unicode, uri, base64]

const maxPdfPreviewPage* = 9999

type
  GroupAction* = enum noGroupAction, groupDirectory, groupRead, groupCreate, groupSend,
    groupJoin, groupInvite, groupRevoke, groupRemove, groupAddBot, groupRemoveBot,
    groupStatus, groupAcknowledge, groupDiscard, groupAction, groupLoadFile, groupUpload, groupReadFile, groupDeleteFile
  GroupPageMode* = enum groupLegacy, groupLatest, groupAfter, groupBefore, groupAt
  GroupCall* = object
    action*: GroupAction
    id*, target*: string
    cursor*, changes*: int64
    pdfPages*: int
    mode*: GroupPageMode
    generation*, ticket*, name*, operation*, ocr*: string
    firstSend*, following*: bool
  GroupItem* = object
    id*, title*, owner*, inviteId*: string
    latest*: GroupMessage
    unread*: int
    notify*, mention*: int64
    muted*: bool
  GroupFile* = object
    id*, name*, mime*: string
    size*, promptBytes*: int
    unavailable*: bool
  GroupMessage* = object
    seq*, revision*, quote*: int64
    withdrawn*: bool
    quoteText*, quoteAuthor*, forwardedBy*: string
    knowledge*: seq[string]
    attachment*: GroupFile
    kind*, author*, text*, state*, at*: string
  GroupBotInfo* = object
    id*, name*, limit*, modelId*, modelLabel*, destination*: string
    available*: bool
  GroupInvitation* = object
    id*, username*: string
  GroupResult* = object
    rooms*, invitations*: seq[GroupItem]
    room*: GroupItem
    members*: seq[string]
    bots*: seq[GroupBotInfo]
    invites*: seq[GroupInvitation]
    messages*, patches*: seq[GroupMessage]
    cursor*, changes*: int64
    file*: GroupFile
    pdfPages*: int
    raw*: string
    more*, versioned*, reset*, revised*, matches*, changesMore*: bool
    generation*, savedText*, mode*, host*: string
  GroupComposer* = object
    id*, draft*, pendingId*, pendingText*, attachment*, ask*, askTarget*: string
    quote*: int64
  GroupDesk* = object
    rooms*, invitations*: seq[GroupItem]
    current*: GroupResult
    history*: seq[GroupMessage]
    call*, confirmation*: GroupCall
    retry*, receiptRetry*: MonoTime
    selected*, seed*, title*, draft*, pendingId*, pendingText*, inviteName*, confirmationText*: string
    endAt*: int
    acknowledged*, changes*, quote*: int64
    chooser*: uint64
    managingModes*, memberPicker*, choosingHost*, forwarding*, selecting*, askFollowing*: bool
    modeBot*, forwardedTo*, forwardId*, editText*, pendingAttachment*, pendingAsk*: string
    menuLine*, editLine*, withdrawal*: GroupMessage
    picked*: seq[int64]
    forwardLines*: seq[GroupMessage]
    staged*, uploaded*, preview*: GroupFile
    raw*, previewRaw*, previewImage*, savePath*, ask*, askTarget*, reviewText*, ocr*: string
    previewPage*, previewPages*: int
    previewError*: string
    older*, caughtUp*, checkPending*, fromList*: bool
    tail*: uint64
    creating*, managing*, received*, unavailable*, readFailed*, mentionPicker*: bool

proc groupPdfPageAllowed*(page: int64, pages: int): bool =
  page in 1..maxPdfPreviewPage.int64 and page<=max(1,pages).int64

proc visible*(msg: GroupMessage): bool =
  msg.kind!="decision" or msg.state!="silent"

proc check(condition: bool) =
  if not condition: raise newException(ValueError,"invalid group response")

proc groupId(value: string): bool =
  value.len in 1..128 and value.allCharsInSet({'A'..'Z','a'..'z','0'..'9','_','-'})

proc appendGroupBotMention*(draft, id: string): string =
  if not groupId(id): return ""
  let separator = if draft=="" or unicode.strip(draft,leading=false)!=draft: "" else: " "
  let next = draft & separator & "@[" & id & "] "
  if next.runeLen<=1200: result=next

proc groupRoute*(call: GroupCall): tuple[path:string,verb:HttpMethod] =
  if call.action == groupDirectory: return ("groups",HttpGet)
  if call.action == groupCreate: return ("groups",HttpPost)
  check(groupId(call.id))
  let base = "groups/" & call.id
  case call.action
  of groupRead:
    check(call.cursor>=0)
    if call.mode!=groupLegacy:
      check(call.generation=="" or groupId(call.generation))
    let suffix=case call.mode
      of groupLegacy:"?after=" & $call.cursor
      of groupLatest:"?page=latest"
      of groupAfter:"?page=after&after=" & $call.cursor & "&generation=" & call.generation &
        (if call.changes>=0:"&changes=" & $call.changes else:"")
      of groupBefore:"?page=before&before=" & $call.cursor & "&generation=" & call.generation
      of groupAt:"?page=at&at=" & $call.cursor
    (base & suffix,HttpGet)
  of groupStatus:
    check(groupId(call.ticket))
    (base & "/messages/" & call.ticket,if call.operation=="verify":HttpPost else:HttpGet)
  of groupAcknowledge: (base & "/read",HttpPost)
  of groupSend: (base & "/messages",HttpPost)
  of groupAction: (base & "/actions",HttpPost)
  of groupUpload,groupReadFile,groupDeleteFile:
    check(groupId(call.target))
    let file=base & "/attachments/" & call.target
    if call.action==groupUpload: (file & "?name=" & encodeUrl(call.name,usePlus=false) &
      (if call.ocr!="":"&ocr=" & encodeUrl(call.ocr,usePlus=false) else:""),HttpPost)
    elif call.action==groupDeleteFile:(file,HttpDelete)
    else:(file,HttpGet)
  of groupJoin: (base & "/join",HttpPost)
  of groupInvite: (base & "/invites",HttpPost)
  of groupAddBot: (base & "/bots",HttpPost)
  of groupRevoke,groupRemove,groupRemoveBot:
    check(groupId(call.target))
    let sub = if call.action == groupRevoke: "invites" elif call.action == groupRemove: "members" else: "bots"
    (base & "/" & sub & "/" & call.target,HttpDelete)
  else: raise newException(ValueError,"invalid group operation")

proc stringValue(node:JsonNode,key:string,limit:int,optional=false):string =
  let value=node{key}
  if optional and value==nil:return ""
  check(value!=nil and value.kind==JString and value.getStr.len<=limit and validateUtf8(value.getStr) == -1)
  value.getStr

proc identifier(node:JsonNode,key:string,optional=false):string =
  result=node.stringValue(key,128,optional)
  check((optional and result=="") or groupId(result))

proc groupFile(node:JsonNode):GroupFile =
  result=GroupFile(id:node.identifier("id"),name:node.stringValue("name",480),mime:node.stringValue("mime",60),size:node{"size"}.getInt,
    promptBytes:node{"promptBytes"}.getInt,unavailable:node{"unavailable"}.getBool)
  check(result.size in 1..(4*1024*1024))

proc message(node:JsonNode):GroupMessage =
  let seq=node{"seq"}
  check(seq!=nil and seq.kind==JInt and seq.getBiggestInt>0)
  let kind=node.stringValue("kind",16)
  check(kind in ["human","bot","decision"])
  result=GroupMessage(seq:seq.getBiggestInt,kind:kind,author:node.stringValue("author",512),
    text:node.stringValue("text",4800),state:node.stringValue("state",32,true),at:node.stringValue("at",40,true),revision:node{"revision"}.getBiggestInt,
    quote:node{"quote"}.getBiggestInt,withdrawn:node{"withdrawn"}.getBool,
    quoteText:node.stringValue("quoteText",4800,true),quoteAuthor:node.stringValue("quoteAuthor",512,true),
    forwardedBy:node.stringValue("forwardedBy",512,true))
  for source in node{"knowledgeSources"}.getElems():
    let page=source{"page"}.getInt()
    result.knowledge.add source.stringValue("name",512) &
      (if page>0:" · 第 " & $page & " 页" else:" · 第 " & $source{"segment"}.getInt() & " 段") &
      (if source{"ocr"}.getBool():" · OCR" else:"")

  if node.hasKey("attachment"):result.attachment=node["attachment"].groupFile()

proc item(node:JsonNode):GroupItem =
  result=GroupItem(id:node.identifier("id"),title:node.stringValue("title",320),
    owner:node.identifier("owner"),inviteId:node.identifier("inviteId",true))
  if result.inviteId=="":
    if node.hasKey("latest"):result.latest=node["latest"].message()
    if node.hasKey("unread"):
      check(node["unread"].kind==JInt and node["unread"].getBiggestInt>=0)
      result.unread=node["unread"].getInt
    result.notify=node{"notify"}.getBiggestInt
    result.mention=node{"mention"}.getBiggestInt
    result.muted=node{"muted"}.getBool

proc entries(node:JsonNode,key:string,max:int):seq[JsonNode] =
  let value=node{key}
  check(value!=nil and value.kind==JArray and value.len<=max)
  value.getElems

proc parseGroupResult*(node:JsonNode,call:GroupCall):GroupResult =
  case call.action
  of groupCreate: result.room=node.item()
  of groupDirectory:
    for value in node.entries("groups",128): result.rooms.add value.item()
    for value in node.entries("invitations",128):
      let invite=value.item()
      check(invite.inviteId!="")
      result.invitations.add invite
  of groupRead:
    result.room=node.item()
    check(result.room.id==call.id)
    for member in node.entries("members",32):
      check(member.kind==JString and groupId(member.getStr))
      result.members.add member.getStr
    for bot in node.entries("bots",8):
      check(bot{"available"}!=nil and bot{"available"}.kind==JBool)
      result.bots.add GroupBotInfo(id:bot.identifier("id"),name:bot.stringValue("name",320),
        available:bot{"available"}.getBool, limit:bot.stringValue("limit",16,true),modelId:bot.stringValue("modelId",128,true),
        modelLabel:bot.stringValue("modelLabel",512,true),destination:bot.stringValue("destination",512,true))
    for invite in node.entries("invitations",32):
      result.invites.add GroupInvitation(id:invite.identifier("id"),username:invite.identifier("username"))
    result.versioned=node.hasKey("generation")
    result.generation=node.stringValue("generation",128,true)
    check(result.generation=="" or groupId(result.generation))
    result.reset=node{"reset"}.getBool(false)
    result.mode=node.stringValue("mode",16,true)
    result.host=node.stringValue("host",128,true)
    result.changes=node{"changes"}.getBiggestInt(-1)
    result.changesMore=node{"changesMore"}.getBool(false)
    let patches=node{"patches"}
    if patches!=nil and patches.kind==JArray:
      check(patches.len<=50)
      for patch in patches:result.patches.add patch.message()
    var cursor=if result.reset or call.mode in {groupBefore,groupLatest,groupAt}:0'i64 else:call.cursor
    for row in node.entries("messages",50):
      let msg=row.message()
      check(msg.seq>cursor and (call.mode!=groupBefore or result.reset or msg.seq<call.cursor))
      cursor=msg.seq
      result.messages.add msg
    if cursor==0 and call.mode==groupBefore and not result.reset:cursor=call.cursor
    check(node{"cursor"}!=nil and node{"cursor"}.kind==JInt and node{"cursor"}.getBiggestInt==cursor)
    check(node{"more"}!=nil and node{"more"}.kind==JBool)
    result.cursor=cursor
    result.more=node{"more"}.getBool
    check(not result.more or result.messages.len>0)
  of groupStatus:
    check(node.identifier("id")==call.ticket)
    result.savedText=node.stringValue("text",4800)
    result.revised=node{"revised"}.getBool
    if call.operation=="verify":
      check(node{"matches"}!=nil and node{"matches"}.kind==JBool)
      result.matches=node{"matches"}.getBool
  of groupUpload,groupReadFile:
    result.file=node.groupFile()
    check(result.file.id==call.target)
    if call.action==groupReadFile:
      result.raw=decode(node.stringValue("data",6*1024*1024))
      check(result.raw.len==result.file.size)
  else:
    check(node{"ok"}!=nil and node{"ok"}.kind==JBool and node{"ok"}.getBool)
