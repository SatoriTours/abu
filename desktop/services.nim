## Only this closed set of operations can reach the account origin.
import std/[strutils,unicode,json,sets,uri,httpcore]
import ./protocol

const
  todoPath* = "apps/personal-todo"
  authBase = "https://accounts.google.com/o/oauth2/v2/auth?"
  safeChars = Letters + Digits + {'_','-'}
  webMonitorContentLimit* = 300
  maxRevision* = 9007199254740991

proc opaque*(s:string,limit:int):bool = s.len in 1..limit and s.allCharsInSet(safeChars)
proc emailOK*(s:string):bool =
  s.len in 3..254 and s.count('@')==1 and s[0]!='@' and s[^1]!='@' and s.allCharsInSet({'!'..'~'})

proc trustedOAuth*(url,server:string):bool =
  if not url.startsWith(authBase) or url.len>4096 or
      not url.allCharsInSet({'!'..'~'} - {'#','\\'}): return false
  try:
    if origin(server) != server: return false
    var args = newJObject()
    for k,v in decodeQuery(url[authBase.len..^1]):
      if args.hasKey(k) or k notin ["client_id","response_type","scope","access_type","prompt",
          "redirect_uri","state","code_challenge","code_challenge_method"]: return false
      args[k] = %v
    let id = args.field("client_id")
    return id.len in 1..512 and id.allCharsInSet(safeChars+{'.'}) and
      args.field("redirect_uri")==server & "/oauth/gmail/callback" and
      args.field("response_type")=="code" and args.field("access_type")=="offline" and
      args.field("scope")=="https://www.googleapis.com/auth/gmail.readonly" and
      args.field("prompt")=="consent select_account" and args.field("code_challenge_method")=="S256" and
      args.field("state").len==43 and validId(args.field("state")) and
      args.field("code_challenge").len==43 and validId(args.field("code_challenge"))
  except CatchableError: return false

proc endpoint*(op:Operation,s:Scope,id,cursor,control:string,scoped=true):tuple[path:string,verb:HttpMethod] =
  require(validId(s.bot) and validId(s.session))
  if id!="": require(validId(id))
  var filter = "?botId=" & s.bot
  let session = filter & "&sessionId=" & s.session
  if scoped: filter = session
  if cursor!="":
    case op
    of mailInbox: require(opaque(cursor,4096))
    of teamRead: require(validId(cursor))
    else: require(cursor.len in 1..19 and cursor.allCharsInSet(Digits))
  let before = if cursor!="": "&before=" & cursor else:""
  let web = "browser/identities/" & id & "/"
  case op
  of roleRead: ("bots",HttpGet)
  of roleWrite: ("bots/" & id,HttpPut)
  of roleDelete: ("bots/" & id,HttpDelete)
  of memoryList: ("chat/memories" & session,HttpGet)
  of memoryAdd: ("chat/memories",HttpPost)
  of memoryEdit: ("chat/memories/" & id,HttpPut)
  of memoryDelete: ("chat/memories/" & id,HttpDelete)
  of memoryMerge: ("chat/memories/" & id & "/merge",HttpPost)
  of memorySource: ("chat/memories/" & id & "/source" & session,HttpGet)
  of autoRead: ("chat/memory-settings?botId=" & s.bot,HttpGet)
  of autoSet: ("chat/memory-settings",HttpPut)
  of teamRead: ("chat/collaboration" & session & before,HttpGet)
  of teamSet: ("chat/collaboration",HttpPut)
  of teamStart: ("chat/collaboration/runs",HttpPost)
  of teamCancel: ("chat/collaboration/runs/" & id & "/cancel",HttpPost)
  of taskList: ("tasks" & filter & before,HttpGet)
  of taskAdd: ("tasks",HttpPost)
  of taskRead: ("tasks/" & id & filter,HttpGet)
  of taskCancel: ("tasks/" & id & "/cancel" & filter,HttpPost)
  of planList: ("task-plans" & filter,HttpGet)
  of planHistory: ("task-plans" & filter & "&history=true" & before,HttpGet)
  of planRead: ("task-plans/" & id & filter,HttpGet)
  of planAdd: ("task-plans",HttpPost)
  of planPause: ("task-plans/" & id & filter,HttpPut)
  of planDelete: ("task-plans/" & id & filter,HttpDelete)
  of reminderDraft: ("chat/reminder-draft",HttpPost)
  of todoRead: (todoPath & "/data",HttpGet)
  of todoSave: (todoPath & "/data",HttpPut)
  of mailStatus: ("gmail/status",HttpGet)
  of mailStart: ("gmail/start",HttpPost)
  of mailConfirm: ("gmail/confirm",HttpPost)
  of mailCancel: ("gmail/cancel",HttpPost)
  of mailInbox: ("gmail/inbox" & (if cursor=="":"" else:"?pageToken=" & cursor),HttpGet)
  of mailRead: ("gmail/messages/" & id,HttpGet)
  of mailDisconnect: ("gmail/disconnect",HttpPost)
  of webStatus: ("browser",HttpGet)
  of webEnsure: ("browser/identities/ensure",HttpPost)
  of webGrant: (web & "grants",HttpPost)
  of webOpen: (web & "sessions",HttpPost)
  of webClaim: (web & "claim",HttpPost)
  of webRelease: (web & "release",HttpPost)
  of webClose: (web & "close",HttpPost)
  of webInput: (web & "input",HttpPost)
  of webScreen:
    require(cursor!="" and (control=="" or opaque(control,512)))
    (web & "screen?generation=" & cursor & (if control=="":"" else:"&token=" & control),HttpGet)
  of webTasks: (web & "tasks",HttpGet)
  of webStart: (web & "tasks",HttpPost)
  of webCancel: ("browser/tasks/" & id & "/cancel",HttpPost)
  of webResume: ("browser/tasks/" & id & "/resume",HttpPost)
  of noOp: raise newException(ValueError,"missing action")

proc opt*(j:JsonNode,k:string):string = j.field(k,optional=true)
proc revision*(j:JsonNode):int =
  result = j{"revision"}.getInt(-1)
  require(result in 0..maxRevision)

proc bounded(j:JsonNode,k:string,max:int) =
  let t = j.field(k)
  require(t.runeLen in 1..max and not t.isSpace)

proc rows(j:JsonNode,k:string,max:int,bySession=false):JsonNode =
  result = j{k}
  require(result!=nil and result.kind==JArray and result.len<=max)
  var ids:HashSet[string]
  for row in result:
    let id=row.field("id")
    let key=if bySession:row.opt("sessionId") & ":" & id else:id
    require(validId(id) and not ids.containsOrIncl(key))

proc checkTodo*(items:JsonNode) =
  let wrapper = %*{"items":items}
  for item in wrapper.rows("items",100):
    item.bounded("text",200)
    discard item.flag("done")
    require(item.len==3)

proc checkSession(j:JsonNode,id:string) =
  require(j.field("identityId")==id and j{"generation"}.getInt(-1)>=0)
  discard j.flag("open")
  discard j.field("holder")
  if j.flag("open"): require(j{"generation"}.getInt>0)
  let token = j.opt("token")
  require(token=="" or opaque(token,512))

proc checkIdentity(j:JsonNode) =
  let id = j.field("id")
  require(validId(id) and j{"grants"}!=nil and j["grants"].kind==JArray)
  j.bounded("name",128)
  discard j.revision
  for grant in j["grants"]: require(validId(grant.getStr))
  if j.hasKey("session"): checkSession(j["session"],id)

proc validate*(op:Operation,s:Scope,id:string,b,j:JsonNode,scoped=true) =
  require(j!=nil and j.kind==JObject)
  proc owner(row:JsonNode) = require(row.field("botId")==s.bot)
  proc session(row:JsonNode,strict=true) =
    owner(row)
    let sid=row.opt("sessionId")
    require((sid=="" or validId(sid)) and (not strict or sid==s.session))
  proc memory(row:JsonNode) =
    owner(row)
    row.bounded("text",512)
    discard row.flag("shared")
    require(row.revision>0 and row.opt("source") in ["","manual","automatic","message"])
  proc run(row:JsonNode) =
    session(row)
    row.bounded("task",1600)
    let steps = row{"steps"}
    require(steps!=nil and steps.kind==JArray and steps.len<=3)
    var chain = @[s.bot]
    for step in steps:
      let to=step.field("toBotId")
      require(step.field("fromBotId")==chain[^1] and validId(to) and to notin chain)
      step.bounded("instruction",1600)
      chain.add to
    if row.opt("targetBotId")!="":
      require(chain.len==2 and row.field("targetBotId")==chain[1] and row.field("sourceMessageId").len in 1..128)
    require(row.field("status") in ["running","completed","failed","cancelled","interrupted"])
    if row.field("status")=="completed":
      require(steps.len>0)
      row.bounded("result",1600)
    else: require(row.opt("result")=="")
  proc task(row:JsonNode) =
    session(row,scoped)
    row.bounded("content",4000)
    require(row.field("status") in ["queued","running","completed","failed","cancelled","interrupted"])
    require(row.opt("result").runeLen<=32768)
  proc plan(row:JsonNode) =
    session(row,scoped)
    row.bounded("content",4000)
    require(row.field("kind") in ["ai_task","reminder","web_monitor"] and
      row.field("status") in ["paused","active","finished"] and row.field("frequency") in ["once","weekly","daily"])
    for field in ["runAt","localTime","timeZone","lastAt","nextAt","lastStatus"]:discard row.opt(field)
    if row.field("kind")=="web_monitor":
      row.bounded("content",webMonitorContentLimit)
      require(row.field("frequency")=="daily" and row.flag("confirmed") and lookupUrl(row.field("targetUrl")))
    if row.opt("lastTaskId")!="": require(validId(row.field("lastTaskId")))
  proc summary(row:JsonNode) =
    require(validId(row.field("id")) and row.field("from").len<=4096 and row.field("subject").len<=8192 and
      row.field("snippet").len<=8192 and row.field("receivedAt").len<=128)
  case op
  of roleRead:
    discard choices(j)
    var found=false
    for role in j["bots"]:
      if role.field("id")==s.bot:
        require(role.revision>0 and role.field("instructions").runeLen<=4000 and
          role.field("avatar") in ["abu","leaf","wave","flame","fluff"])
        found=true
    require(found)
  of roleWrite:
    require(j.choice().id==id and j.revision==b.revision+1 and j.field("name")==b.field("name") and
      j.field("avatar")==b.field("avatar") and j.field("instructions")==b.field("instructions") and j.opt("modelId")==b.opt("modelId"))
  of roleDelete,memoryDelete: require(j.flag("deleted") and j.field("id")==id)
  of memoryList:
    for row in j.rows("memories",64): memory(row)
  of memoryAdd,memoryEdit:
    memory(j)
    require(j.field("id")==id and j.field("text")==b.field("text"))
    if op==memoryEdit: require(j.revision==b.revision+1 and j.flag("shared")==b.flag("shared"))
    else: require(not j.flag("shared"))
  of memoryMerge:
    memory(j)
    require(j.field("id")==id and j.revision==b.revision+1)
  of memorySource:
    owner(j)
    j.bounded("content",4000)
  of autoRead,autoSet:
    owner(j)
    discard j.flag("atCapacity")
    require(j.flag("enabled")==(j.revision mod 2==1))
    if op==autoSet: require(j.flag("enabled")==b.flag("enabled") and j.revision in b.revision..b.revision+1)
  of teamRead,teamSet:
    session(j)
    discard j.flag("enabled")
    discard j.revision
    if op==teamSet: require(j.flag("enabled")==b.flag("enabled") and j.revision in b.revision..b.revision+1)
    for row in j.rows("runs",32): run(row)
  of teamStart,teamCancel:
    run(j)
    require(j.field("id")==id)
    if op==teamStart:
      require(j.field("task")==b.field("task") and j.opt("targetBotId")==b.opt("targetBotId") and
        j.opt("sourceMessageId")==b.opt("sourceMessageId"))
    else: require(j.field("status")!="running")
  of taskList:
    for row in j.rows("tasks",200,bySession=true): task(row)
    discard j.flag("modelConfigured")
    discard j.flag("storageAvailable")
    discard j.opt("nextBefore")
  of taskRead,taskAdd,taskCancel:
    let row=j{"task"}
    task(row)
    require(row.field("id")==id)
    if not scoped: require(row.opt("sessionId")=="")
    if op==taskAdd: require(row.field("content")==b.field("content"))
  of planList,planHistory:
    discard j.opt("nextBefore")
    for row in j.rows("plans",100,bySession=true): plan(row)
  of planRead,planAdd,planPause:
    let row=j{"plan"}
    plan(row)
    require(row.field("id")==id)
    if op==planAdd:
      for key,v in b: require(row{key}==v)
    if op==planPause: require(row.field("status") == (if b.flag("paused"):"paused" else:"active") or row.field("status")=="finished")
  of reminderDraft:
    session(j)
    require(j.field("id")==b.field("id") and j.field("frequency") in ["once","weekly"])
    j.bounded("content",4000)
  of todoRead,todoSave:
    checkTodo(j{"items"})
    require(j.len==2 and (j.revision>0 or j["items"].len==0))
    if op==todoSave:
      require(j.revision==b{"baseRevision"}.getInt(-1)+1 and j["items"]==b{"items"})
  of mailStatus,mailConfirm:
    let state=j.field("state")
    case state
    of "connected","reconnect_required": require(emailOK(j.field("email")) and j.opt("attemptId")=="")
    of "authorizing","awaiting_confirmation":
      require(emailOK(j.field("email")) and j.field("attemptId").len==43 and validId(j.field("attemptId")))
    of "disconnected","unconfigured": require(j.opt("attemptId")=="" and j.opt("email")=="")
    else: require(false)
    if op==mailConfirm: require(state=="connected" and j.field("email").toLowerAscii==b.field("email").toLowerAscii)
  of mailStart: require(j.len==2 and j.field("attemptId").len==43 and validId(j.field("attemptId")))
  of mailInbox:
    for row in j.rows("messages",10): summary(row)
    if j.hasKey("nextPageToken"): require(opaque(j.field("nextPageToken"),4096))
  of mailRead:
    summary(j{"summary"})
    require(j["summary"].field("id")==id and j.field("text").runeLen<=32768)
    discard j.flag("truncated")
  of mailDisconnect: require(j.field("remoteRevocation") in ["confirmed","unknown","not_applicable"])
  of webStatus:
    discard j.flag("enabled")
    for row in j.rows("identities",8): checkIdentity(row)
  of webEnsure,webGrant:
    checkIdentity(j)
    if op==webEnsure: require(j.field("ownerBotId")==s.bot)
    else: require(j.field("id")==id)
  of webClaim,webInput,webOpen,webRelease:
    checkSession(j,id)
    if op in {webOpen,webClaim}: require(j.flag("open") and j.field("holder")=="manual" and j.opt("token")!="")
    if op==webInput: require(j{"generation"}.getInt==b{"generation"}.getInt and j.field("holder")=="manual")
  of webClose: require(j.flag("closed"))
  of webTasks:
    for row in j.rows("tasks",100):
      require(row.field("identityId")==id and validId(row.field("botId")))
      discard row.field("status")
      for field in ["content","kind","result"]:discard row.opt(field)
  of webStart,webCancel,webResume:
    require(j.field("id") == (if op==webStart:b.field("id") else:id))
    if op==webStart: require(j.field("identityId")==id and j.field("botId")==s.bot)
  of mailCancel,planDelete,webScreen,noOp: discard
