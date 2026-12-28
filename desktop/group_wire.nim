import std/[httpcore, json, monotimes, strutils, unicode]

type
  GroupAction* = enum noGroupAction, groupDirectory, groupRead, groupCreate, groupSend,
    groupJoin, groupInvite, groupRevoke, groupRemove, groupAddBot, groupRemoveBot
  GroupCall* = object
    action*: GroupAction
    id*, target*: string
    cursor*: int64
  GroupItem* = object
    id*, title*, owner*, inviteId*: string
  GroupMessage* = object
    seq*: int64
    kind*, author*, text*, state*: string
  GroupBotInfo* = object
    id*, name*: string
    available*: bool
  GroupInvitation* = object
    id*, username*: string
  GroupResult* = object
    rooms*, invitations*: seq[GroupItem]
    room*: GroupItem
    members*: seq[string]
    bots*: seq[GroupBotInfo]
    invites*: seq[GroupInvitation]
    messages*: seq[GroupMessage]
    cursor*: int64
    more*: bool
  GroupDesk* = object
    rooms*, invitations*: seq[GroupItem]
    current*: GroupResult
    history*: seq[GroupMessage]
    call*, confirmation*: GroupCall
    retry*: MonoTime
    selected*, seed*, title*, draft*, pendingId*, pendingText*, inviteName*, confirmationText*: string
    endAt*: int
    tail*: uint64
    creating*, managing*, received*, unavailable*, readFailed*, mentionPicker*: bool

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
    (base & "?after=" & $call.cursor,HttpGet)
  of groupSend: (base & "/messages",HttpPost)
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

proc item(node:JsonNode):GroupItem =
  GroupItem(id:node.identifier("id"),title:node.stringValue("title",320),
    owner:node.identifier("owner"),inviteId:node.identifier("inviteId",true))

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
        available:bot{"available"}.getBool)
    for invite in node.entries("invitations",32):
      result.invites.add GroupInvitation(id:invite.identifier("id"),username:invite.identifier("username"))
    var cursor=call.cursor
    for msg in node.entries("messages",50):
      let seq=msg{"seq"}
      check(seq!=nil and seq.kind==JInt and seq.getBiggestInt>cursor)
      cursor=seq.getBiggestInt
      let kind=msg.stringValue("kind",16)
      check(kind in ["human","bot","decision"])
      result.messages.add GroupMessage(seq:cursor,kind:kind,author:msg.stringValue("author",512),
        text:msg.stringValue("text",4800),state:msg.stringValue("state",32,true))
    check(node{"cursor"}!=nil and node{"cursor"}.kind==JInt and node{"cursor"}.getBiggestInt==cursor)
    check(node{"more"}!=nil and node{"more"}.kind==JBool)
    result.cursor=cursor
    result.more=node{"more"}.getBool
    check(not result.more or result.messages.len>0)
  else:
    check(node{"ok"}!=nil and node{"ok"}.kind==JBool and node{"ok"}.getBool)
