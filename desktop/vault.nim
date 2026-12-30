## Only the last explicitly remembered account may resume. No attachment data.
import std/[json, unicode]
when not defined(abuLoopback):
  import std/os
  import ./ownership
import ./protocol

const limit = 2*1024*1024

proc snapshot*(m:Model):string =
  require(m.bound)
  var copy = m
  copy.saveDraft()
  copy.rememberChat()
  var visits = newJArray()
  for item in copy.recents:
    visits.add %*{"bot":item.bot,"session":item.session}
  var drafts = newJArray()
  for d in copy.drafts:
    if d.server == m.server and d.username == m.username and d.text.len > 0:
      require(d.text.runeLen <= 4000 and validateUtf8(d.text) == -1 and '\0' notin d.text)
      drafts.add %*{"bot":d.bot,"session":d.session,"text":d.text}
  var groups = newJArray()
  for item in m.groupComposers:
    groups.add %*{"id":item.id,"draft":item.draft,"pendingId":item.pendingId,"pendingText":item.pendingText,"quote":item.quote,"attachment":item.attachment,"ask":item.ask,"askTarget":item.askTarget}
  result = $(%*{"server":m.server,"username":m.username,"token":m.token,"drafts":drafts,"visits":visits,"groups":groups,
    "dark":m.dark,"bot":m.scope.bot,"session":m.scope.session,"servers":m.servers})
  require(result.len <= limit)

proc decodeSession*(raw:string):Model =
  require(raw.len in 1..limit)
  let j = parseJson(raw)
  result.server = origin(j.field("server"))
  result.username = j.field("username")
  require(result.username.len in 3..32)
  result.bindVerified(identity(j,result.username))
  result.dark = j.flag("dark")
  result.initialBot = j.field("bot")
  result.initialSession = j.field("session")
  if not validId(result.initialBot) or not validId(result.initialSession):
    result.initialBot = ""
    result.initialSession = ""
  let visits=j{"visits"}
  if visits!=nil:
    require(visits.kind==JArray and visits.len<=32)
    for item in visits:
      let visit=Recent(bot:item.field("bot"),session:item.field("session"))
      require(validId(visit.bot) and validId(visit.session))
      result.recents.add visit
  let servers = j{"servers"}
  require(servers != nil and servers.kind == JArray and servers.len <= 8)
  for server in servers: result.servers.add origin(server.getStr)
  let rows = j{"drafts"}
  require(rows != nil and rows.kind == JArray and rows.len <= 1600)
  for row in rows:
    let d = Draft(server:result.server,username:result.username,bot:row.field("bot"),
      session:row.field("session"),text:row.field("text"))
    require(validId(d.bot) and validId(d.session) and d.text.runeLen <= 4000)
    result.drafts.add d
  let groups=j{"groups"}
  if groups!=nil:
    require(groups.kind==JArray)
    for row in groups:
      let item=GroupComposer(id:row.field("id"),draft:row.field("draft"),
        pendingId:row.field("pendingId"),pendingText:row.field("pendingText"),quote:row{"quote"}.getBiggestInt,attachment:row{"attachment"}.getStr,ask:row{"ask"}.getStr,askTarget:row{"askTarget"}.getStr)
      require(validId(item.id) and item.draft.runeLen<=1200 and validateUtf8(item.draft) == -1 and
        item.pendingText.runeLen<=1200 and validateUtf8(item.pendingText) == -1 and
        (if item.pendingId=="": item.pendingText=="" else: validId(item.pendingId) and (item.pendingText!="" or validId(item.attachment))))
      result.groupComposers.add item
  result.remember = true

when defined(abuLoopback):
  proc available*():bool = false
  proc forget*():bool = true
  proc save*(m:Model):bool = false
  proc restore*():Model = discard
else:
  when defined(windows):
    {.passL:"-lcrypt32".}
    type Blob {.bycopy.} = object
      size:uint32
      data:pointer
    proc protect(a:ptr Blob,descr,entropy,reserved,prompt:pointer,flags:uint32,b:ptr Blob):int32
      {.stdcall,importc:"CryptProtectData".}
    proc unprotect(a:ptr Blob,descr,entropy,reserved,prompt:pointer,flags:uint32,b:ptr Blob):int32
      {.stdcall,importc:"CryptUnprotectData".}
    proc localFree(mem:pointer):pointer {.stdcall,importc:"LocalFree".}
    proc crypt(raw:string,encrypt:bool):string =
      require(raw.len in 1..limit+8192)
      var a = Blob(size:raw.len.uint32,data:unsafeAddr raw[0])
      var b:Blob
      let ok = if encrypt: protect(addr a,nil,nil,nil,nil,1,addr b)
               else: unprotect(addr a,nil,nil,nil,nil,1,addr b)
      require(ok != 0)
      defer: discard localFree(b.data)
      result = newString(b.size)
      if b.size > 0: copyMem(addr result[0],b.data,b.size)
    proc location():string = getConfigDir() / "AbuDesktop" / "session.dpapi"
    proc available*():bool = ownsProfile and getConfigDir().isAbsolute
    proc secret(op,value:string):string =
      let path = location()
      require(available())
      case op
      of "load":
        if fileExists(path) and getFileSize(path) <= limit+8192: return crypt(readFile(path),false)
      of "store":
        createDir(parentDir(path))
        let tmp = path & "." & newId()
        defer: removeFile(tmp)
        writeFile(tmp,crypt(value,true))
        moveFile(tmp,path)
      else: removeFile(path)
  else:
    import std/[osproc,streams]
    const tool = "/usr/bin/secret-tool"
    proc available*():bool =
      ownsProfile and fileExists(tool) and fileExists("/usr/bin/timeout") and getEnv("DBUS_SESSION_BUS_ADDRESS") != ""
    proc secret(op,value:string):string =
      require(available())
      var args = @["-k","1","5",tool]
      case op
      of "load": args.add "lookup"
      of "store": args.add @["store","--label=Abu Desktop"]
      else: args.add "clear"
      args.add @["application","local.abu.desktop","slot","active"]
      let p = startProcess("/usr/bin/timeout",args=args,options={})
      defer: p.close()
      if op == "store": p.inputStream.write(value)
      p.inputStream.close()
      if op == "load": result = p.outputStream.readStr(limit+1)
      let status = p.waitForExit(6500)
      require(status == 0 or (op == "load" and status == 1 and result.len == 0))

  proc forget*():bool =
    if not ownsProfile:return false
    try:
      discard secret("clear","")
      return true
    except CatchableError: discard

  proc save*(m:Model):bool =
    if not m.remember or m.token == "" or not available(): return false
    try:
      let data = snapshot(m)
      discard secret("store",data)
      return true
    except CatchableError: discard

  proc restore*():Model =
    if not available(): return
    try:
      let raw = secret("load","")
      if raw.len != 0: result = decodeSession(raw)
    except CatchableError:
      result.note = "系统密钥库不可用，仅限本次会话"
