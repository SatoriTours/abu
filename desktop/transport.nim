## Only the network thread touches sockets. Jobs contain immutable snapshots,
## never a reference to the window or the UI model.
import std/[atomics, json, monotimes, strutils, times, uri, unicode, os, tempfiles, locks, sets]
import ./[protocol,services,materials,document_file,model_config]
when defined(windows):
  import std/httpcore
  # WinHTTP already handles asynchronous I/O. On the network worker the
  # shared request/dispatch code consumes each result synchronously.
  type Future[T] = T
  template await(value: untyped): untyped = value
  {.pragma: async.}
  {.compile: "winhttp.c".}
  {.passL: "-lwinhttp".}
  when defined(ssl):
    {.error: "Windows uses WinHTTP; remove -d:ssl".}
else:
  import std/[asyncdispatch, asyncstreams, httpclient, net, openssl]
  when not defined(ssl) or defined(nimDisableCertificateValidation):
    {.error: "Build with -d:ssl and certificate validation enabled".}

type
  Job* = object
    phase*: Phase
    epoch*: uint64
    server*, token*, username*, body*, before*: string
    scope*: Scope
    pdfPath*: string
    pageNumber*: int
    area*: SearchRange
    target*: Hit
    op*: Operation
    binding*:Binding
    cursor*, control*:string
    scoped*:bool
    directory*:string
    document*: DocumentRequest
    documentTurn*: string
    documentIds*: seq[string]
    retryDocument*: Message
    remoteSearch*: bool
    exportPath*: string
    lookupTicket*: LookupTicket
    group*: GroupCall
  ExportOutput = ref object
    file: File
  MissingChat* = enum noMissingChat, missingBot, missingSession, missingSyncRoute
  Update* = object
    missing*:MissingChat
    phase*: Phase
    epoch*: uint64
    status*, exported*: int
    snapshot*:ChatSnapshot
    hasPage*:bool
    delta*, token*, searchCursor*: string
    lookup*: seq[LookupStep]
    browser*, browserIdentity*: string
    list*: seq[Choice]
    page*: Page
    material*:Material
    message*: Message
    unbound*, partial*: bool
    resource*, image*: string
    origin*, account*: string
    hits*: seq[Hit]
    roles*: seq[Choice]
    target*: Hit
    document*: DocumentResult
    config*: ModelConfig
    group*: GroupResult
    groupsLoaded*: bool
    code*, forwardContent*: string
  Unauthorized = object of CatchableError
  Conflict = object of CatchableError
  ServiceError = object of CatchableError
    status:int
    code:string
    missing:MissingChat

var
  exportLock: Lock
  committedExport:uint64
  jobs: Channel[Job]
  updates: Channel[Update]
  current: Atomic[uint64]
  worker, syncWorker: Thread[void]
  syncJobs:Channel[Job]
  syncUpdates:Channel[Update]
  syncCurrent:Atomic[uint64]
  syncThread {.threadvar.}:bool

initLock(exportLock)

proc abandonExport*(epoch:uint64):bool =
  withLock exportLock:
    if committedExport==epoch:return false
    current.store(epoch+1)
    return true

proc activeEpoch():uint64 =
  if syncThread:syncCurrent.load() else:current.load()

when defined(windows):
  type NativeClient = object
    deadline: MonoTime

  proc abuHttpStart(host:WideCString, port, tls:cint, verb, path, headers:WideCString,
                    body:cstring, size:cint):pointer {.importc.}
  proc abuHttpNext(p:pointer, value:var cint, data:var pointer):cint {.importc.}
  proc abuHttpRead(p:pointer):cint {.importc.}
  proc abuHttpClose(p:pointer) {.importc.}

  proc next(client:NativeClient, request:pointer, epoch:uint64, expected:cint):tuple[value:cint,data:pointer] =
    while activeEpoch() == epoch and getMonoTime() < client.deadline:
      let state = abuHttpNext(request, result.value, result.data)
      if state == 0: continue
      if state != expected: raise newException(IOError,"WinHTTP request failed")
      return
    raise newException(IOError,"obsolete or timed out")
else:
  type NativeClient = AsyncHttpClient
  # Nim 2.2.6 asyncnet sets SNI but does not bind the certificate to that
  # name. Set OpenSSL verification parameters BEFORE sending any HTTP data.
  proc SSL_CTX_get0_param(ctx: SslCtx): pointer {.cdecl, importc, dynlib:DLLSSLName.}
  proc X509_VERIFY_PARAM_set1_host(p: pointer, host: cstring, n: csize_t): cint
    {.cdecl, importc, dynlib:DLLUtilName.}
  proc X509_VERIFY_PARAM_set1_ip_asc(p: pointer, ip: cstring): cint
    {.cdecl, importc, dynlib:DLLUtilName.}

  proc context(server: string): SslContext =
    let host = parseUri(server).hostname
    when defined(abuLoopback):
      result = newContext(verifyMode=CVerifyPeerUseEnvVars)
    else:
      result = newContext(verifyMode=CVerifyPeer)
    let params = SSL_CTX_get0_param(result.context)
    let ok = if isIpAddress(host): X509_VERIFY_PARAM_set1_ip_asc(params, host.cstring)
             else: X509_VERIFY_PARAM_set1_host(params, host.cstring, host.len.csize_t)
    if ok != 1:
      result.destroyContext()
      raise newException(IOError, "certificate configuration failed")

const
  # Four 512-segment documents can repeat a 120-rune filename per citation.
  # Go can JSON-escape each rune to six bytes, even for ASCII such as '<'.
  chatMessageBytes = 3 * 1024 * 1024
  documentFrameBytes = chatMessageBytes + 64
  # Go may send one delta frame per rune as well as the terminal message.
  documentStreamBytes = documentFrameBytes + 16000 * (6 + "event: delta\ndata: {\"delta\":\"\"}\n\n".len)

proc credentialPath(phase: Phase): string =
  if phase == registering: "auth/register" else: "auth/login"

proc exchange(client: NativeClient, job: Job, path, token: string,
              body = "", post = false, verb=HttpGet, binary=false, messageRows=0): Future[JsonNode] {.async.} =
  require(activeEpoch() == job.epoch)
  # Endpoint and authentication are a single immutable job snapshot. Only
  # A credential POST and its same-origin /auth/me can run before a binding exists.
  if job.phase in {signingIn,registering}:
    require((path == credentialPath(job.phase) and post and token == "") or
      (path == "auth/me" and not post and verb == HttpGet and token != ""))
  else:
    require(job.binding.matches(job.server,job.username,job.token))
    if path==todoPath & "/data": require(token!=job.token and opaque(token,140))
    else: require(token==job.token)
  if path == modelConfigPath:
    require(not post and not binary and origin(job.server,defined(abuLoopback)) == job.server and
      ((job.phase == readingModelConfig and verb == HttpGet and body == "") or
       (job.phase == savingModelConfig and verb == HttpPut and body != "")))
  let stream = job.phase == streaming and path=="chat/replies/stream"
  let picture = job.phase==business and job.op==webScreen
  let accept = if stream: "text/event-stream" elif picture: "image/jpeg" else: "application/json"
  let httpVerb = if post: HttpPost else: verb
  let content = if binary: "application/octet-stream" else: "application/json"
  when defined(windows):
    let server = parseUri(origin(job.server, defined(abuLoopback)))
    let tls = server.scheme == "https"
    let port = if server.port != "": parseInt(server.port) elif tls: 443 else: 80
    require(token.allCharsInSet({'!'..'~'}) and path.allCharsInSet({'!'..'~'}))
    var headers = "Accept: " & accept & "\r\nContent-Type: " & content & "\r\nAbu-Chat-Workflows: 1\r\nAbu-Chat-Organization: 1\r\nAbu-Chat-Knowledge: 1\r\n"
    if token != "": headers.add "Authorization: Bearer " & token & "\r\n"
    let request = abuHttpStart(newWideCString(server.hostname), port.cint, cint(tls),
      newWideCString($httpVerb), newWideCString("/api/" & path), newWideCString(headers), body.cstring, body.len.cint)
    if request == nil: raise newException(IOError, "WinHTTP unavailable")
    defer: abuHttpClose(request)
    let head = client.next(request, job.epoch, 1)
    let code = head.value.int
    let contentType = $cast[WideCString](head.data)
  else:
    var headers = newHttpHeaders({"Accept":accept, "Content-Type":content, "Abu-Chat-Workflows":"1", "Abu-Chat-Organization":"1","Abu-Chat-Knowledge":"1"})
    if token != "": headers["Authorization"] = "Bearer " & token
    let response = await client.request(job.server & "/api/" & path, httpVerb, body, headers)
    let code = response.code.int
    let contentType = response.headers.getOrDefault("Content-Type")
  if job.phase==business:
    if code==204 and job.op in {planDelete,mailCancel}: return newJObject()
    if code notin [200,201] or (job.op in {planDelete,mailCancel} and code!=204):
      var error = newException(ServiceError,"service")
      error.status = if code==401 and path==todoPath & "/data": 419 else: code
      raise error
  let lookupStream = stream and parseJson(job.body){"autoLookup"}.getBool
  let lookupRead = (job.phase in {searching,locating} and (job.remoteSearch or job.target.remote)) or
    job.phase in {exporting,loadingSummary,handoffWork} or lookupStream
  let missing = lookupRead and code in [400,403,404,405,501] or job.phase in {following,loadingSessions,loadingPage} and code in [404,405]
  if job.phase == registering and path == "auth/me": require(code == 200)
  if code == 401: raise newException(Unauthorized, "unauthorized")
  let docExchange = job.phase == documentWork or job.documentTurn != ""
  let docError = docExchange and code notin [200,201]
  let registerPost = job.phase == registering and path == "auth/register"
  let registerError = registerPost and code in [400,403,404,405,409,413,429]
  let configError = path == modelConfigPath and code != 200
  let groupError = (job.phase == groupWork or job.phase==observing and path=="groups") and code notin [200,201]
  let createConflict = job.phase in {creating,creatingRole} and code == 409
  let chatActionError = job.phase in {chatAction, changingModel,modelTool} and code notin [200,201]
  let codedError = registerError or configError or createConflict or groupError or chatActionError
  if code == 409 and not (docError or codedError): raise newException(Conflict,"conflict")
  if job.phase == signingOut:
    require(code == 204)
    return nil
  if registerPost:
    require(code == 201 or registerError)
  else:
    require(missing or docError or codedError or code == 200 or (code == 201 and
      (job.phase in {posting,creating,creatingRole,business,handoffWork,groupWork,chatAction} or
       (job.phase == documentWork and job.document.kind in {docUpload,docCopy}))))
  let mime=contentType.split(';',1)[0].toLowerAscii
  if codedError and (mime != accept or (not (groupError or chatActionError) and code notin [400,403,409])):
    var error = newException(ServiceError,"request rejected")
    error.status = code
    raise error
  require(missing or docError or mime == accept)
  if docError and mime != "application/json":
    var error = newException(ServiceError,"document request failed")
    error.status = code
    raise error
  let documentStream = stream and job.documentTurn != ""
  let byteLimit =
    if docError or missing or codedError: 4096
    elif path == modelConfigPath: 96 * 1024
    elif job.phase == groupWork: (if job.group.action==groupReadFile:6*1024*1024 else:2*1024*1024)
    elif documentStream: documentStreamBytes
    elif messageRows > 0: messageRows * chatMessageBytes + 1024
    elif path.startsWith("chat/messages/") or (docExchange and job.phase in {posting,editing}):
      chatMessageBytes
    elif job.phase == documentWork and job.document.kind == docPreview: 8 * 1024 * 1024
    elif job.phase == business: 4 * 1024 * 1024
    else: 2 * 1024 * 1024
  var data: string
  var parser: Events
  var received, characters: int
  while true:
    when defined(windows):
      if abuHttpRead(request) == 0: raise newException(IOError,"WinHTTP read failed")
      let part = client.next(request, job.epoch, 2)
      if part.value == 0: break
      var chunk = newString(part.value)
      copyMem(addr chunk[0], part.data, chunk.len)
    else:
      let (more, chunk) = await response.bodyStream.read()
      if not more: break
    require(activeEpoch() == job.epoch)
    received += chunk.len
    if (docError or codedError) and received > byteLimit:
      var error = newException(ServiceError,"request rejected")
      error.status = code
      raise error
    require(received <= byteLimit)
    if stream and not docError:
      for event in parser.feed(chunk,if documentStream: documentFrameBytes else: 512*1024):
        case event.kind
        of "delta":
          let delta = event.data.field("delta")
          characters += delta.runeLen
          require(characters <= 16000 and delta.len > 0)
          updates.send Update(epoch:job.epoch, phase:streaming, delta:delta)
        of "lookup":
          require(lookupStream)
          let steps=event.data.lookupSteps()
          require(steps.len>0)
          updates.send Update(epoch:job.epoch,phase:streaming,lookup:steps)
        of "done": return event.data
        else: raise newException(IOError, "stream error")
    else: data.add chunk
  if codedError:
    var error = newException(ServiceError,"request rejected")
    error.status = code
    try:
      let reason = parseJson(data){"error"}.getStr
      if reason in ["invalid_username","invalid_password","registration_closed","space_reserved",
                    "invalid_request","invalid_model_config","model_key_required","model_config_changed",
                    "model_unavailable","group_not_found","group_invite_not_found","group_recipient_not_found",
                    "group_owner_required","group_member_limit","group_bot_limit","group_limit","group_history_full",
                    "group_message_changed","group_roster_changed","bot_not_found",
                    "chat_forward_changed","chat_forward_too_long","message_cannot_be_bookmarked",
                    "message_cannot_be_forwarded","session_archived","session_model_changed","comparison_target_changed","invalid_inference"]:
        error.code = reason
    except CatchableError: discard
    raise error
  if docError:
    var error = newException(ServiceError,"document request failed")
    error.status = code
    try:
      let reason = parseJson(data){"error"}.getStr
      # Do not pass arbitrary server strings to the UI, diagnostics or logs.
      if reason in ["document_not_found","bot_not_found","session_not_found","document_in_use",
          "document_scope_changed","document_selection_changed","material_model_changed",
          "session_model_unavailable","document_repreview_required","document_upload_conflict",
          "document_quota","document_busy","document_no_match","document_summary_limit",
          "invalid_document_name","invalid_document","empty_document","unsafe_document",
          "document_limit","unsupported_document_format","pdf_extraction_unavailable",
          "pdf_encrypted","pdf_no_text","pdf_extraction_timeout",
          "invalid_document_query","invalid_document_scope","invalid_document_selection",
          "invalid_document_preview","document_source_conflict","reply_in_progress"]:
        error.code = reason
    except CatchableError: discard
    raise error
  if missing:
    # A chat resource can disappear between the poll, history and receipt.
    # Only a route miss on /sync itself is evidence for a legacy service.
    var error=newException(ServiceError,"missing chat")
    error.status=code
    let reason=if mime=="application/json" and data.len>0:parseJson(data){"error"}.getStr else:""
    if code==404 and reason=="bot_not_found":error.missing=missingBot
    elif code==404 and reason=="session_not_found":error.missing=missingSession
    elif lookupRead:
      if path == "chat/search" and code in [404,405,501] and reason in ["","not_found","method_not_allowed"]:
        error.code = "legacy_search"
      elif path.startsWith("chat/messages/") and code in [404,405,501]:
        error.code = if reason == "message_not_found": "stale_hit" else: "missing_message"
    elif path.startsWith("chat/sync?") and reason in ["","not_found","method_not_allowed"]:
      error.missing=missingSyncRoute
    raise error
  if picture:
    require(dimensions(data,"image/jpeg",4*1024*1024)==(720,1280))
    return %data
  require(not stream and validateUtf8(data) == -1)
  return parseJson(data)

proc readPage(client:NativeClient, job:Job, scope:Scope, before:string,retryCheck=false):Future[Page] {.async.} =
  require(validId(scope.bot) and validId(scope.session))
  let count = if retryCheck: 1 else: pageSize
  var path = "chat/messages?botId=" & scope.bot & "&sessionId=" & scope.session & "&limit=" & $count
  if before != "": path.add "&before=" & encodeUrl(before)
  return history(await client.exchange(job,path,job.token,messageRows=count), scope)

proc readMessage(client: NativeClient, job: Job, scope: Scope, id:string):Future[Message] {.async.} =
  let path = "chat/" & messagePath(id) & "?botId=" & scope.bot & "&sessionId=" & scope.session
  result = (await client.exchange(job,path,job.token)).parseMessage(
    Scope(bot:scope.bot,session:scope.session))
  require(result.id==id)

proc exportSources(client:NativeClient,job:Job,row:Message):Future[JsonNode] {.async.} =
  result = newJArray()
  var previous:DocumentPage
  for citation in row.documentSources:
    var refInfo = %*{"documentId":citation.id,"name":citation.name,"segment":citation.segment,
      "scope":(if citation.area==libraryDocs: "library" else: "temporary")}
    if citation.page!=0: refInfo["page"] = %citation.page
    var call=citation.sourceRequest(job.scope)
    call.offset=((citation.segment-1) div 50)*50
    call.limit=50
    try:
      if previous.info.id!=call.id or previous.parts.len==0 or
          previous.parts[0].segment!=call.offset+1:
        previous = DocumentPage()
        let j = await client.exchange(job,documentPath(call,job.scope),job.token)
        previous = j.documentPage(call)
      let position=citation.segment-call.offset-1
      require(position in 0..previous.parts.high)
      let part=previous.parts[position]
      require(previous.info.name==citation.name and part.page==citation.page)
      refInfo["text"] = %part.text
    except ServiceError as error:
      if error.status notin [403,404,405,501]:raise
      refInfo["note"] = %"原段落目前不可读取，保留历史来源位置"
    result.add refInfo

proc execute(client: NativeClient, job: Job, exportFile:ExportOutput=nil): Future[Update] {.async.} =
  let scope = job.scope
  result = Update(epoch:job.epoch, phase:job.phase, status:200)
  case job.phase
  of groupWork:
    let route=job.group.groupRoute()
    let data=await client.exchange(job,route.path,job.token,job.body,verb=route.verb,binary=job.group.action==groupUpload)
    result.group=parseGroupResult(data,job.group)
  of following:
    require(validId(scope.bot) and validId(scope.session))
    if job.control!="":
      require(validId(job.control))
      let receipt = %*{"botId":scope.bot,"sessionId":scope.session,"version":job.control}
      let accepted=await client.exchange(job,"chat/read",job.token,$receipt,true)
      require(accepted.flag("read"))
    var path="chat/sync?botId=" & scope.bot
    if job.cursor!="" and job.control=="":
      require(validId(job.cursor))
      path.add "&cursor=" & job.cursor
    let snapshot=chatSnapshot(await client.exchange(job,path,job.token),scope.bot)
    result.snapshot=snapshot
    if snapshot.directory!=job.directory:
      result.list=choices(await client.exchange(job,"chat/sessions?botId=" & scope.bot,job.token),scope.bot)
    let version=snapshot.revision(scope.session).version
    if job.scoped and version!="" and version!=job.before:
      result.page=await client.readPage(job,scope,"")
      result.hasPage=true
  of observing:
    try:
      result.resource = $(await client.exchange(job,endpoint(taskList,scope,"","","",false).path,job.token))
    except Unauthorized: raise
    except CatchableError: discard
    if job.username!="":
      try:
        let directory=await client.exchange(job,"groups",job.token)
        result.group=parseGroupResult(directory,GroupCall(action:groupDirectory))
        result.groupsLoaded=true
      except Unauthorized: raise
      except CatchableError: discard
  of business:
    let op = job.op
    let id = job.before
    let route = endpoint(op,scope,id,job.cursor,job.control,job.scoped)
    var bearer = job.token
    if op in {todoRead,todoSave}:
      # The app session never leaves this job. No fallback to an account bearer.
      let session = await client.exchange(job,todoPath & "/session",job.token,post=true)
      bearer = session.field("appToken")
      require(session.len==2 and opaque(bearer,140) and bearer!=job.token and session.field("expiresAt").len in 10..48)
    var doc:JsonNode
    try:
      doc = await client.exchange(job,route.path,bearer,job.body,verb=route.verb)
    except ServiceError as error:
      # The transitioning Go store's detail query only sees legacy rows. Read
      # the same scoped list for a matching receipt, never retry a mutation.
      if op!=taskRead or error.status notin [400,404] or not job.scoped: raise
      var cursor=""
      for page in 0..4:
        let path=endpoint(taskList,scope,"",cursor,"").path
        let list=await client.exchange(job,path,bearer)
        validate(taskList,scope,"",nil,list)
        for row in list["tasks"]:
          if row.field("id")==id: doc= %*{"task":row,"fromList":true}
        cursor=list.opt("nextBefore")
        if doc!=nil or cursor=="":break
      if doc==nil: raise error
    if op==webScreen:
      result.image=doc.getStr
      return
    let body = if job.body=="":nil else:parseJson(job.body)
    validate(op,scope,id,body,doc,job.scoped)
    if op==mailStart: require(trustedOAuth(doc.field("authorizationUrl"),job.server))
    if op==memoryList:
      let state = await client.exchange(job,endpoint(autoRead,scope,"","","").path,job.token)
      validate(autoRead,scope,"",nil,state)
      doc["auto"]=state
    if op in {roleRead,teamRead}:
      result.list = models(await client.exchange(job,"bots/models",job.token))
    result.resource = $doc
  of documentWork:
    let call = job.document
    let collections = "chat/documents/folders"
    let route = if call.kind in {docFolderWrite,docMove} or call.kind==docUpload and call.batch.len>0:
      "" else:documentPath(call,scope)
    case call.kind
    of docList:
      let j = await client.exchange(job,route,job.token)
      result.document.list = j.documentListResult(call.area)
      if call.area==libraryDocs:
        try:
          let folders=await client.exchange(job,collections,job.token)
          require(folders{"folders"}.kind==JArray and folders["folders"].len<=32)
          result.document.folders=folders["folders"]
        except ServiceError as e:
          if e.status notin [404,405]:raise
    of docRead:
      let j = await client.exchange(job,route,job.token)
      result.document.page = j.documentPage(call)
      if call.limit == 1:
        require(result.document.page.parts.len == 1 and
          (call.page == 0 or call.page == result.document.page.parts[0].page))
    of docSearch:
      let j = await client.exchange(job,route,job.token)
      result.document.hits = j.documentHits(call,scope)
      result.document.more = j.flag("more")
    of docUpload:
      if call.batch.len==0:
        let j=await client.exchange(job,route,job.token,call.raw,post=true,binary=true)
        result.document.info=j.documentInfo()
      else:
        require(call.batch.len<=8)
        for file in call.batch:
          let item=DocumentRequest(kind:docUpload,area:call.area,name:file.name,raw:file.raw,key:file.key,
            folder:call.folder,ocr:(if file.name.toLowerAscii.endsWith(".pdf"):call.ocr else:""))
          try:
            let j=await client.exchange(job,documentPath(item,scope),job.token,item.raw,post=true,binary=true)
            require(j.documentInfo().name==file.name)
            result.document.report.add file.name & " · 已导入"
          except Unauthorized: raise
          except ServiceError as e:
            let reason = case e.code
              of "invalid_document","empty_document": "文档无法解析或没有正文，请核对文件后重选"
              of "pdf_no_text": "PDF 有扫描或空白页，可重新选择本地 OCR"
              of "pdf_ocr_unavailable": "服务器缺少本地 OCR 引擎或所选语言包"
              of "pdf_ocr_failed","pdf_ocr_no_text": "OCR 未完整识别，请检查语言和扫描质量"
              of "pdf_ocr_limit","pdf_extraction_timeout": "识别页数或时长超限，可拆分后导入"
              of "document_quota": "文档容量已满"
              of "document_upload_conflict": "原回执或文件范围已变化，请刷新清单"
              else: "请求未确认（" & $e.status & "）"
            result.document.report.add file.name & " · " & reason
            result.document.failed.add file
          except CatchableError:
            result.document.report.add file.name & " · 结果未知，可按原回执重试"
            result.document.failed.add file
    of docCopy:
      let j = await client.exchange(job,route,job.token,post=true)
      let info = j.documentInfo()
      require(info.area == libraryDocs and info.id != call.id and info.name == call.name)
      result.document.info = info
    of docFolderWrite:
      let verb = (if call.mode=="delete": HttpDelete elif call.mode=="rename":HttpPut else:HttpPost)
      let path=collections & (if verb==HttpPost:"" else:"/" & call.id)
      discard await client.exchange(job,path,job.token,call.raw,verb=verb)
    of docMove:
      discard await client.exchange(job,"chat/documents/folder-moves/" & call.id,job.token,call.raw,verb=HttpPut)
    of docDelete:
      let j = await client.exchange(job,route,job.token,verb=HttpDelete)
      require(j.field("id") == call.id and j.flag("deleted"))
    of docPreview:
      # Read the live session snapshot and workflow-aware destination, not an
      # attachment's cached target or the default model as a silent fallback.
      result.roles = choices(await client.exchange(job,"bots",job.token))
      result.list = choices(await client.exchange(job,"chat/sessions?botId=" & scope.bot,job.token),scope.bot)
      let catalog = models(await client.exchange(job,"bots/models",job.token))
      var roleFound,sessionFound:bool
      for role in result.roles:
        if role.id == scope.bot: roleFound = true
      for session in result.list:
        if session.id == scope.session: sessionFound = true
      if not roleFound or not sessionFound:
        var error = newException(ServiceError,"missing chat")
        error.status = 404
        error.code = if roleFound: "session_not_found" else: "bot_not_found"
        raise error
      let target = Model(scope:scope,roles:result.roles,sessions:result.list,catalogItems:catalog).activeModel
      if target.label == "" or target.destination == "":
        var error = newException(ServiceError,"missing model destination")
        error.status = 409
        error.code = "session_model_unavailable"
        raise error
      let j = await client.exchange(job,route,job.token,call.documentPreviewBody(scope,target),post=true)
      result.document.preview = j.documentPreview(call,target)
    else: require(false)
  of restoring:
    let me = await client.exchange(job,"auth/me",job.token)
    require(me.field("username") == job.username)
    result.token = job.token
  of signingIn,registering:
    let credentials = await client.exchange(job, credentialPath(job.phase), "", job.body, true)
    result.token = credentials.identity(job.username)
    let me = await client.exchange(job,"auth/me",result.token)
    require(me.field("username") == job.username)
  of signingOut: discard await client.exchange(job,"auth/logout",job.token, post=true)
  of loadingRoles:
    result.list = choices(await client.exchange(job,"bots",job.token))
  of loadingModels:
    result.list = models(await client.exchange(job,"bots/models",job.token))
  of readingModelConfig:
    result.config = (await client.exchange(job,modelConfigPath,job.token)).modelConfig()
  of savingModelConfig:
    require(job.binding.matches(job.server,job.username,job.token))
    let me = await client.exchange(job,"auth/me",job.token)
    if me.field("username") != job.username: raise newException(Unauthorized,"identity changed")
    result.config = (await client.exchange(job,modelConfigPath,job.token,job.body,verb=HttpPut)).modelConfig()
    var expected = parseJson(job.body).expectedModelConfig()
    require(result.config.revision != expected.revision)
    expected.revision = result.config.revision
    require(result.config == expected)
  of modelTool:
    result.code = job.before
    var data = newJObject()
    let finance = "admin/model-finance"
    case job.before
    of "usage":
      data = await client.exchange(job,"model-usage?botId=" & scope.bot & "&sessionId=" & scope.session,job.token)
    of "inference","inferenceSave":
      let path = "bots/" & scope.bot & "/inference"
      data = await client.exchange(job,path,job.token,job.body,verb=(if job.body=="": HttpGet else: HttpPut))
    of "options":
      result.list = models(await client.exchange(job,"bots/models",job.token))
    of "compare":
      data = await client.exchange(job,"chat/model-comparison",job.token,job.body,true)
    of "fallbackOptions","fallbackPreview":
      data = await client.exchange(job,"chat/replies/fallback",job.token,job.body,true)
      if job.before == "fallbackOptions": result.list = models(data)
    of "groupKnowledgeSearch","groupKnowledgePreview","groupKnowledgeSend":
      var sent=parseJson(job.body)
      let id=sent.field("groupId")
      require(validId(id))
      sent.delete("groupId")
      let path="groups/" & id & "/knowledge"
      if job.before=="groupKnowledgeSearch":
        data=await client.exchange(job,path & "?q=" & encodeUrl(sent.field("question")),job.token)
      else:
        data=await client.exchange(job,path,job.token,$sent,true)
    of "prompts":
      data=await client.exchange(job,"chat/prompts",job.token)
    of "promptCreate","promptSave","promptDelete":
      let id=parseJson(job.body).field("id")
      require(validId(id))
      let verb=if job.before=="promptCreate":HttpPost elif job.before=="promptSave":HttpPut else:HttpDelete
      let path="chat/prompts" & (if verb==HttpPost:"" else:"/" & id)
      data=await client.exchange(job,path,job.token,job.body,verb=verb)
    of "probe","finance","financeSave":
      let me = await client.exchange(job,"auth/me",job.token)
      if me.field("username") != job.username: raise newException(Unauthorized,"identity changed")
      case job.before
      of "probe":
        data = await client.exchange(job,modelConfigPath & "/probe",job.token,job.body,true)
      else:
        data = await client.exchange(job,finance,job.token,job.body,verb=(if job.body=="": HttpGet else: HttpPut))
        result.forwardContent = $(await client.exchange(job,finance & "/usage",job.token))
        result.list = models(await client.exchange(job,"bots/models",job.token))
    else: require(false)
    result.resource = $data
  of creatingRole:
    let requested = parseJson(job.body)
    let modelId = requested.opt("modelId")
    if modelId != "":
      let catalog = models(await client.exchange(job,"bots/models",job.token))
      if catalog.label(modelId) == "":
        var error = newException(ServiceError,"role model unavailable")
        error.status = 409
        error.code = "model_unavailable"
        raise error
    let j = await client.exchange(job,"bots",job.token,job.body,true)
    let item = j.choice()
    require(item.id == requested.field("id") and item.label == requested.field("name") and
      item.face == requested.field("avatar") and item.modelId == modelId and
      j.field("instructions") == requested.field("instructions"))
    result.list = @[item]
  of loadingSessions:
    let j = await client.exchange(job,"chat/sessions?botId=" & scope.bot,job.token)
    result.list = j.choices(scope.bot)
  of creating, renaming, changingModel:
    require(validId(scope.session))
    var path = "chat/sessions"
    if job.phase != creating: path.add "/" & scope.session
    if job.phase == changingModel: path.add "/model"
    let j = await client.exchange(job,path,job.token,job.body,job.phase == creating,HttpPut)
    let item = j.choice(scope.bot)
    let sent = parseJson(job.body)
    require(item.id == scope.session)
    if sent.hasKey("title"): require(item.label == sent.field("title"))
    if sent.hasKey("modelSource"):
      require(item.source == sent.field("modelSource") and item.modelId == sent.field("modelId"))
    result.list = @[item]
  of chatAction:
    result.code = job.before
    case job.before
    of "organize":
      let j = await client.exchange(job,"chat/sessions/" & scope.session,job.token,job.body,verb=HttpPatch)
      let row = j.choice(scope.bot)
      require(row.id == scope.session)
      result.list = @[row]
    of "branch":
      let j = await client.exchange(job,"chat/sessions/" & scope.session & "/branch",job.token,job.body,true)
      let row = j.choice(scope.bot)
      require(row.id == parseJson(job.body).field("id"))
      result.list = @[row]
    of "bookmark","answer":
      let path = "chat/" & messagePath(scope.message) & "/" & job.before
      let j = await client.exchange(job,path,job.token,job.body,verb=HttpPut)
      var exact = scope
      exact.run = ""
      result.message = j.parseMessage(exact)
    of "forwardGroups":
      let j = await client.exchange(job,"groups",job.token)
      result.group = parseGroupResult(j,GroupCall(action:groupDirectory))
    of "forwardTargets":
      require(validId(job.body))
      let j = await client.exchange(job,"chat/sessions?botId=" & job.body,job.token)
      result.list = j.choices(job.body)
    of "forwardPreview","forwardSend":
      let j = await client.exchange(job,"chat/forward",job.token,job.body,true)
      if job.before == "forwardSend":
        require(j.flag("ok"))
      else:
        result.resource = j.field("target")
        result.forwardContent = j.field("content")
        result.searchCursor = j.field("confirmation")
        require(result.resource.len in 1..1024 and result.forwardContent.runeLen in 1..4000 and
          result.searchCursor.len == 64)
    else: require(false)
  of deleting, clearing, removing:
    require(validId(scope.session) and validId(scope.bot))
    var path = case job.phase
      of deleting: "sessions/" & scope.session
      of removing: messagePath(scope.message)
      else: "messages"
    path.add "?botId=" & scope.bot
    if job.phase != deleting: path.add "&sessionId=" & scope.session
    let j = await client.exchange(job,"chat/" & path,job.token,verb=HttpDelete)
    require(j.field("botId") == scope.bot)
    if job.phase != deleting: require(j.field("sessionId") == scope.session)
    if job.phase == clearing: require(j{"deletedCount"}.getInt(-1) >= 0)
    else: require(j.flag("deleted") and j.field("id") ==
      (if job.phase == deleting: scope.session else: scope.message))
  of exporting:
    var before=""
    var visited:HashSet[string]
    require(exportFile.file!=nil)
    exportFile.file.writeLine $(%*{"type":"abu-chat","version":1,"order":"newest-first",
      "botId":scope.bot,"sessionId":scope.session,
      "note":"按历史分页导出。引用按原消息 ID 和时间对应；普通附件接口仅返回名称。"})
    while true:
      let page = await client.readPage(job,scope,before)
      for i in countdown(page.rows.high,0):
        let row=page.rows[i]
        require(activeEpoch()==job.epoch and not visited.containsOrIncl(row.id))
        let sources=await client.exportSources(job,row)
        var entry= %*{"id":row.id,"createdAt":row.created,"content":row.content,
          "reply":row.reply,"replyStatus":row.status}
        if row.material!="":
          entry["material"] = %*{"name":row.material,"note":"服务端历史仅提供附件名称"}
        if row.quote!="":
          entry["quote"] = %*{"messageId":row.quote,"createdAt":row.quoteCreated}
        if sources.len>0: entry["documentSources"] = sources
        elif row.documentId!="":
          entry["documentSources"] = %*{"documentIds":row.documentIds,"note":"此轮没有可读取的段落位置"}
        if row.lookup.len>0:
          var trail=newJArray()
          for step in row.lookup:
            trail.add %*{"tool":step.tool,"status":step.status,"route":step.route,"sources":step.sources}
          entry["lookup"] = trail
        require(exportFile.file!=nil and activeEpoch()==job.epoch)
        exportFile.file.writeLine $entry
        inc result.exported
      if page.before=="":break
      require(page.before!=before)
      before=page.before
  of loadingSummary:
    let data=await client.exchange(job,"chat/summary?botId=" & scope.bot & "&sessionId=" & scope.session,job.token)
    require(data.field("botId")==scope.bot and data.field("sessionId")==scope.session)
    result.resource=data.field("summary")
    require(result.resource.runeLen<=8000)
  of handoffWork:
    let ticket=job.lookupTicket
    let action=job.before
    require(validId(ticket.id) and validId(scope.message) and action in ["open","browser","cancel"])
    if action!="cancel": require(ticket.expires>getTime().toUnix)
    let body= %*{"botId":scope.bot,"sessionId":scope.session,"messageId":scope.message,
      "ticket":ticket.id,"action":(if action=="cancel": "cancel" else: "open")}
    let row=(await client.exchange(job,"chat/replies/handoff",job.token,$body,true)).parseMessage(scope)
    require(row.status=="completed")
    result.message=row
    if action=="cancel":
      require(row.ticket.id=="")
      return
    var opened=ticket
    opened.opened=true
    require(row.ticket==opened)
    let browser=await client.exchange(job,"browser",job.token)
    validate(webStatus,scope,"",nil,browser)
    require(browser.flag("enabled"))
    for identity in browser["identities"]:
      if identity.opt("ownerBotId")!=scope.bot or identity.revision.int64!=ticket.revision:continue
      for grant in identity["grants"]:
        if grant.getStr==scope.bot: result.browserIdentity = $identity
    require(result.browserIdentity!="" and ticket.expires>getTime().toUnix)
    if action=="browser":
      let identity=parseJson(result.browserIdentity)
      require(not identity{"session","open"}.getBool)
      let id=identity.field("id")
      let route=endpoint(webOpen,scope,id,"","")
      let openedBrowser=await client.exchange(job,route.path,job.token,$(%*{"url":ticket.url}),true)
      validate(webOpen,scope,id,nil,openedBrowser)
      require(openedBrowser.field("url")==ticket.url)
      result.browser = $openedBrowser
  of loadingPage, checking, recovering:
    result.page = await client.readPage(job,scope,job.before)
  of locating, searching:
    # Re-read the authorised directory, never mix a previous role's session
    # list or assume that message ids are unique outside their own chat.
    let roles = choices(await client.exchange(job,"bots",job.token))
    if job.phase == locating:
      let target=job.target
      var allowed=false
      for role in roles:
        if role.id==target.bot: allowed=true
      require(allowed)
      result.roles=roles
      result.list=choices(await client.exchange(job,"chat/sessions?botId=" & target.bot,job.token),target.bot)
      allowed=false
      for session in result.list:
        if session.id==target.session: allowed=true
      require(allowed)
      let destination=Scope(bot:target.bot,session:target.session)
      if target.remote:
        let row = await client.readMessage(job,destination,target.id)
        require(row.created == target.created)
        let matched = if target.match == "reply": row.reply else: row.content
        require(unicode.toLower(job.body) in unicode.toLower(matched) and
          (not target.bookmarked or row.bookmarked) and (target.match != "reply" or row.status == "completed") and
          not row.forwarded and not row.usesSource and row.taskDelivery=="" and row.material=="" and row.quote=="" and
          row.reminder=="" and row.documentId=="")
        result.page = Page(rows: @[row])
      else:
        result.page=await client.readPage(job,destination,target.before)
      result.target=target
      return
    if job.remoteSearch:
      let query = parseJson(job.body)
      let all = query{"allRoles"}.getBool()
      let bot = query.field("botId", optional=true)
      let session = query.field("sessionId",optional=true)
      var roleAllowed = all
      for candidate in roles:
        if candidate.id == bot: roleAllowed = true
      require(roleAllowed and (all or validId(bot)))
      var directory: seq[Choice]
      if not all:
        directory = choices(await client.exchange(job,"chat/sessions?botId=" & bot,job.token),bot)
      let j = await client.exchange(job,"chat/search",job.token,job.body,true)
      require(j.field("sessionId",optional=true) == session)
      let rows = j{"hits"}
      require(rows != nil and rows.kind == JArray and rows.len <= 20)
      for item in rows:
        let sid = item.field("sessionId")
        let id = item.field("messageId")
        let created = item.field("createdAt")
        let matched = item.field("match")
        let excerpt = item.field("excerpt")
        require(validId(sid) and (session == "" or session == sid) and id.len in 1..128 and
          matched in ["content","reply"] and excerpt.runeLen <= 120 and created.len in 1..96)
        let owner = if all: item.field("botId") else: bot
        let role = roles.label(owner)
        require(role != "" and validId(owner))
        let label = if all: (if sid == "default": "默认对话" else: "会话 " & sid) else: directory.label(sid)
        result.hits.add Hit(epoch:job.epoch,bot:owner,role:role,session:sid,title:label,
          id:id,created:created,match:matched,snippet:excerpt,remote:true,bookmarked:query{"bookmarked"}.getBool())
      if j.flag("hasMore"):
        let cursor = j.field("nextCursor")
        require(rows.len > 0 and cursor.len in 1..19 and cursor.allCharsInSet(Digits) and
          cursor.parseBiggestInt > 0 and cursor != query.field("cursor",optional=true))
        result.searchCursor = cursor
      return
    var reads=1
    let needle=unicode.toLower(job.body)
    type Directory = tuple[role:Choice, sessions:seq[Choice]]
    var directories:seq[Directory]
    for role in roles:
      if job.area!=allRoles and role.id!=scope.bot:continue
      let sessions=choices(await client.exchange(job,"chat/sessions?botId=" & role.id,job.token),role.id)
      inc reads
      directories.add (role,sessions)
    require(directories.len>0)
    # Visit one chat per role and one page per chat before older pages.
    var pending:seq[Hit]
    for index in 0..<50:
      for d in directories:
        if index>=d.sessions.len:continue
        let session=d.sessions[index]
        if job.area==thisChat and session.id!=scope.session:continue
        pending.add Hit(epoch:job.epoch,bot:d.role.id,role:d.role.label,
          session:session.id,title:session.label)
    require(pending.len>0)
    var pos=0
    while pos<pending.len:
      if reads>=80:
        result.partial=true
        return
      var hit=pending[pos]
      inc pos
      inc reads
      let page=await client.readPage(job,Scope(bot:hit.bot,session:hit.session),hit.before)
      for i in countdown(page.rows.high,0):
        let row=page.rows[i]
        let text=row.content & "\n" & row.reply
        if needle in unicode.toLower(text & "\n" & row.material):
          hit.id=row.id
          hit.snippet=(if needle in unicode.toLower(row.material): "材料 · " & row.material else: text).runeSubStr(0,80)
          result.hits.add hit
          if result.hits.len==80:
            result.partial=true
            return
      if page.before!="":
        require(page.before!=hit.before)
        hit.before=page.before
        pending.add hit
  of rendering: raise newException(IOError,"not a network operation")
  of posting, editing:
    let path = if job.phase == posting: "messages" else: messagePath(scope.message)
    let j = await client.exchange(job,"chat/" & path,job.token,job.body,job.phase == posting,HttpPut)
    var sent = scope
    sent.run = ""
    result.message = j.parseMessage(sent)
    let body = parseJson(job.body)
    require(result.message.content == body.field("content"))
    if job.phase == posting:
      require((result.message.reminder!="")==body{"reminder"}.getBool and
        result.message.quote == body.field("quoteId",optional=true) and
        result.message.material == body{"material","name"}.getStr and
        result.message.documentId == job.documentTurn and
        result.message.routing == body.field("routingRevision", optional=true))
      if job.documentTurn != "":
        require(j{"document"} == body{"document"} and result.message.documentIds==job.documentIds)
  of streaming:
    if job.retryDocument.id!="":
      var latest:Message
      try:
        latest=await client.readMessage(job,scope,job.retryDocument.id)
      except ServiceError as error:
        if error.status notin [404,405,501] or error.code!="":raise
        # A service without the exact message route can still confirm its latest turn.
        let page=await client.readPage(job,scope,"",retryCheck=true)
        if page.rows.len>0:latest=page.rows[^1]
      if latest!=job.retryDocument:
        var error=newException(ServiceError,"document turn changed")
        error.status=409
        error.code="document_selection_changed"
        raise error
    let j = await client.exchange(job,"chat/replies/stream",job.token,job.body,true)
    # b0f3215 accepts runId for cancellation but omits it on done.
    # Never publish such an answer directly: validate the other IDs and
    # let the owner fetch the durable snapshot instead.
    var expected = scope
    result.unbound = j.kind == JObject and not j.hasKey("runId")
    if result.unbound: expected.run = ""
    result.message = j.parseMessage(expected)
    require(result.message.status in ["completed","interrupted"] and result.message.documentId == job.documentTurn and
      result.message.documentIds == job.documentIds)
    if job.documentTurn != "" and result.message.status == "completed":
      require(result.message.documentSources.len > 0)
  of stopping:
    let j = await client.exchange(job,"chat/replies/cancel",job.token,job.body,true)
    require(j.field("messageId") == scope.message and j.field("botId") == scope.bot)
    # The stream may already have closed. Only history confirms the outcome.
    discard j.flag("cancelled")
  of idle: discard

proc transferRequest(job: Job, exportFile:ExportOutput=nil): Update =
  if job.phase==groupWork and job.group.action==groupLoadFile:
    let file=readDocumentFile(job.body,true)
    return Update(epoch:job.epoch,phase:groupWork,status:(if file.code=="":200 else:0),code:file.code,
      group:GroupResult(file:GroupFile(name:file.name,size:file.raw.len),raw:file.raw))
  if job.phase==rendering:
    let epoch=job.epoch
    let item=readMaterial(job.pdfPath,job.pageNumber,proc():bool = activeEpoch()!=epoch)
    return Update(epoch:epoch,phase:rendering,status:200,material:item)
  if job.phase == documentWork and job.document.kind == docLoadFile:
    let value = readDocumentFile(job.before)
    return Update(epoch:job.epoch,phase:documentWork,status:(if value.code == "": 200 else: 0),
      code:value.code,document:DocumentResult(name:value.name,raw:value.raw))
  let deadline = getMonoTime() + initDuration(seconds=if job.phase in {streaming,exporting} or job.phase==modelTool and job.before=="compare": 105
    elif job.phase==handoffWork: 75
    elif job.phase==documentWork and job.document.kind==docUpload: 120
    elif job.phase==groupWork and job.group.action==groupUpload and job.group.ocr!="": 60
    else: 20)
  when defined(windows):
    result = NativeClient(deadline:deadline).execute(job,exportFile)
  else:
    let ctx = if job.server.startsWith("https://"): context(job.server) else: nil
    let client = newAsyncHttpClient(maxRedirects=0, sslContext=ctx)
    let pending = client.execute(job,exportFile)
    # Dial may still be pending when a new chat invalidates this job.
    # Keep the TLS context alive until that future actually settles.
    pending.addCallback(proc() =
      client.close()
      if ctx != nil: ctx.destroyContext())
    while not pending.finished:
      poll(25)
      if activeEpoch() != job.epoch or getMonoTime() > deadline:
        client.close()
        raise newException(IOError, "obsolete or timed out")
    result = pending.read()

proc exportFlush(file:File):cint {.importc:"fflush",header:"<stdio.h>".}

when defined(windows):
  proc driveType(path:WideCString):uint32 {.stdcall,importc:"GetDriveTypeW",dynlib:"kernel32".}
  proc publishLocal(src,dest:WideCString):int32 {.stdcall,importc:"MoveFileW",dynlib:"kernel32".}

proc transfer(job:Job):Update =
  if job.phase==groupWork and job.group.action==groupReadFile:
    if job.group.operation=="preview":
      require(groupPdfPageAllowed(job.group.cursor,job.group.pdfPages))
    result=transferRequest(job)
    if job.group.operation=="save":
      let path=job.body
      require(path.isAbsolute and not fileExists(path) and not symlinkExists(path) and not dirExists(path))
      let (file,tmp)=createTempFile(".abu-group-",".tmp",path.parentDir)
      defer: discard tryRemoveFile(tmp)
      try:
        file.write(result.group.raw)
        require(exportFlush(file)==0)
      finally: file.close()
      require(activeEpoch()==job.epoch)
      when defined(windows):require(publishLocal(newWideCString(tmp),newWideCString(path))!=0)
      else:createHardlink(tmp,path)
      result.group.raw=""
    elif result.group.file.mime=="application/pdf" and pdfAvailable():
      try:
        let (file,tmp)=createTempFile("abu-group-",".pdf")
        defer: discard tryRemoveFile(tmp)
        try: file.write(result.group.raw)
        finally: file.close()
        result.group.pdfPages=job.group.pdfPages
        let count=if job.group.pdfPages==0:addr result.group.pdfPages else:nil
        result.material=readMaterial(tmp,job.group.cursor.int,proc():bool=activeEpoch()!=job.epoch,count)
      except CatchableError:
        # Keep the freshly authorized attachment available for normal saving.
        discard
    elif result.group.file.mime.startsWith("image/"):
      result.material=preview(result.group.file.name,result.group.raw)
    return
  if job.phase!=exporting: return transferRequest(job)
  let path=job.exportPath
  require(path.isAbsolute and not fileExists(path) and not symlinkExists(path) and not dirExists(path))
  when defined(windows):
    require(path.len>3 and path[0] in Letters and path[1]==':' and path[2] in {'/','\\'} and
      driveType(newWideCString(path[0..1] & "\\")) in [2'u32,3'u32,6'u32])
  let (file,tmp)=createTempFile(".abu-export-",".tmp",path.parentDir)
  defer: discard tryRemoveFile(tmp)
  let output=ExportOutput(file:file)
  try:
    result=transferRequest(job,output)
    require(exportFlush(file)==0)
  finally:
    output.file=nil
    file.close()
  withLock exportLock:
    require(activeEpoch()==job.epoch)
    when defined(windows):require(publishLocal(newWideCString(tmp),newWideCString(path))!=0)
    else:createHardlink(tmp,path)
    committedExport=job.epoch

proc networkLoop(queue:var Channel[Job], results:var Channel[Update]) =
  while true:
    let job = queue.recv()
    if job.phase == idle:
      # The UI has stopped receiving. The worker allocated this queue on the
      # first send; drain pending payloads and release it before thread exit.
      while results.tryRecv().dataAvailable: discard
      results.close()
      break
    if activeEpoch() != job.epoch: continue
    var outcome = Update(epoch:job.epoch, phase:job.phase)
    try:
      outcome = transfer(job)
    except ServiceError as e:
      outcome.status = e.status
      outcome.missing = e.missing
      outcome.code = e.code
    except Unauthorized: outcome.status = 401
    except Conflict: outcome.status = 409
    except CatchableError: discard # Never surface server text, auth headers or transport errors.
    outcome.origin=job.server
    outcome.account=job.username
    if activeEpoch() == job.epoch: results.send(outcome)

proc network() {.thread.} = networkLoop(jobs,updates)
proc watchNetwork() {.thread.} =
  syncThread=true
  networkLoop(syncJobs,syncUpdates)

proc cancelWatch*(serial:uint64) = syncCurrent.store(serial)
proc watch*(job:Job) =
  syncCurrent.store(job.epoch)
  syncJobs.send(job)
proc watchWaiting*():bool = syncUpdates.peek()>0
proc watchResult*():tuple[dataAvailable:bool,msg:Update] = syncUpdates.tryRecv()

proc startClient*() =
  jobs.open()
  updates.open()
  syncJobs.open()
  syncUpdates.open()
  createThread(worker, network)
  createThread(syncWorker,watchNetwork)

proc invalidate*(epoch:uint64) = current.store(epoch)

proc submit*(job: Job) =
  current.store(job.epoch)
  jobs.send(job)

when defined(windows):
  # A hint for the scoped wake task, never permission to consume an update.
  # Only the UI drains, via tryRecv and the existing epoch/phase checks.
  proc updateWaiting*():bool = updates.peek() > 0

proc receive*(): tuple[dataAvailable: bool, msg: Update] = updates.tryRecv()

proc closeClient*() =
  current.store(high(uint64))
  syncCurrent.store(high(uint64))
  syncJobs.send Job()
  jobs.send Job()
  joinThread(syncWorker)
  syncJobs.close()
  joinThread(worker)
  jobs.close()
