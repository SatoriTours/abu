## Only the network thread touches sockets. Jobs contain immutable snapshots,
## never a reference to the window or the UI model.
import std/[atomics, json, monotimes, strutils, times, uri, unicode]
import ./[protocol,services,materials,document_file]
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
  MissingChat* = enum noMissingChat, missingBot, missingSession, missingSyncRoute
  Update* = object
    missing*:MissingChat
    phase*: Phase
    epoch*: uint64
    status*: int
    snapshot*:ChatSnapshot
    hasPage*:bool
    delta*, token*: string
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
    code*: string
  Unauthorized = object of CatchableError
  Conflict = object of CatchableError
  ServiceError = object of CatchableError
    status:int
    code:string
    missing:MissingChat

var
  jobs: Channel[Job]
  updates: Channel[Update]
  current: Atomic[uint64]
  worker, syncWorker: Thread[void]
  syncJobs:Channel[Job]
  syncUpdates:Channel[Update]
  syncCurrent:Atomic[uint64]
  syncThread {.threadvar.}:bool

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

proc exchange(client: NativeClient, job: Job, path, token: string,
              body = "", post = false, verb=HttpGet, binary=false): Future[JsonNode] {.async.} =
  require(activeEpoch() == job.epoch)
  # Endpoint and authentication are a single immutable job snapshot. Only
  # /auth/login + its same-origin /auth/me can run before a binding exists.
  if job.phase==signingIn:
    require((path=="auth/login" and token=="") or (path=="auth/me" and token!=""))
  else:
    require(job.binding.matches(job.server,job.username,job.token))
    if path==todoPath & "/data": require(token!=job.token and opaque(token,140))
    else: require(token==job.token)
  let stream = job.phase == streaming
  let picture = job.phase==business and job.op==webScreen
  let accept = if stream: "text/event-stream" elif picture: "image/jpeg" else: "application/json"
  let httpVerb = if post: HttpPost else: verb
  let content = if binary: "application/octet-stream" else: "application/json"
  when defined(windows):
    let server = parseUri(origin(job.server, defined(abuLoopback)))
    let tls = server.scheme == "https"
    let port = if server.port != "": parseInt(server.port) elif tls: 443 else: 80
    require(token.allCharsInSet({'!'..'~'}) and path.allCharsInSet({'!'..'~'}))
    var headers = "Accept: " & accept & "\r\nContent-Type: " & content & "\r\nAbu-Chat-Workflows: 1\r\n"
    if token != "": headers.add "Authorization: Bearer " & token & "\r\n"
    let request = abuHttpStart(newWideCString(server.hostname), port.cint, cint(tls),
      newWideCString($httpVerb), newWideCString("/api/" & path), newWideCString(headers), body.cstring, body.len.cint)
    if request == nil: raise newException(IOError, "WinHTTP unavailable")
    defer: abuHttpClose(request)
    let head = client.next(request, job.epoch, 1)
    let code = head.value.int
    let contentType = $cast[WideCString](head.data)
  else:
    var headers = newHttpHeaders({"Accept":accept, "Content-Type":content, "Abu-Chat-Workflows":"1"})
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
  let missing = job.phase in {following,loadingSessions,loadingPage} and code in [404,405]
  if code == 401: raise newException(Unauthorized, "unauthorized")
  let docExchange = job.phase == documentWork or job.documentTurn != ""
  let docError = docExchange and code notin [200,201]
  if code == 409 and not docError: raise newException(Conflict,"conflict")
  if job.phase == signingOut:
    require(code == 204)
    return nil
  require(missing or docError or code == 200 or (code == 201 and
    (job.phase in {posting,creating,creatingRole,business} or
     (job.phase == documentWork and job.document.kind in {docUpload,docCopy}))))
  let mime=contentType.split(';',1)[0].toLowerAscii
  require(missing or docError or mime == accept)
  if docError and mime != "application/json":
    var error = newException(ServiceError,"document request failed")
    error.status = code
    raise error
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
    if docError and received > 4096:
      var error = newException(ServiceError,"document request failed")
      error.status = code
      raise error
    if missing:require(received<=4096)
    require(received <= (if job.phase in {loadingPage,checking,searching,locating,recovering,following}: 10 elif job.phase==business: 4 else: 2)*1024*1024)
    if stream and not docError:
      # A full summary may cite 512 segments, repeating the filename per source.
      for event in parser.feed(chunk,if job.documentTurn == "": 512*1024 else: 1024*1024):
        case event.kind
        of "delta":
          let delta = event.data.field("delta")
          characters += delta.runeLen
          require(characters <= 16000 and delta.len > 0)
          updates.send Update(epoch:job.epoch, phase:streaming, delta:delta)
        of "done": return event.data
        else: raise newException(IOError, "stream error")
    else: data.add chunk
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
    elif path.startsWith("chat/sync?") and reason in ["","not_found","method_not_allowed"]:
      error.missing=missingSyncRoute
    raise error
  if picture:
    require(dimensions(data,"image/jpeg",4*1024*1024)==(720,1280))
    return %data
  require(not stream and validateUtf8(data) == -1)
  return parseJson(data)

proc readPage(client:NativeClient, job:Job, scope:Scope, before:string):Future[Page] {.async.} =
  require(validId(scope.bot) and validId(scope.session))
  var path = "chat/messages?botId=" & scope.bot & "&sessionId=" & scope.session &
    "&limit=" & $pageSize
  if before != "": path.add "&before=" & encodeUrl(before)
  return history(await client.exchange(job,path,job.token), scope)

proc execute(client: NativeClient, job: Job): Future[Update] {.async.} =
  let scope = job.scope
  result = Update(epoch:job.epoch, phase:job.phase, status:200)
  case job.phase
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
    result.resource = $(await client.exchange(job,endpoint(taskList,scope,"","","",false).path,job.token))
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
    let route = documentPath(call,scope)
    case call.kind
    of docList:
      let j = await client.exchange(job,route,job.token)
      result.document.list = j.documentListResult(call.area)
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
    of docUpload,docCopy:
      let j = await client.exchange(job,route,job.token,call.raw,post=true,binary=call.kind==docUpload)
      let info = j.documentInfo()
      require(if call.kind == docUpload: info.area == call.area and info.name == call.name
              else: info.area == libraryDocs and info.id != call.id and info.name == call.name)
      result.document.info = info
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
  of signingIn:
    let login = await client.exchange(job, "auth/login", "", job.body, true)
    result.token = login.identity(job.username)
    let me = await client.exchange(job,"auth/me",result.token)
    require(me.field("username") == job.username)
  of signingOut: discard await client.exchange(job,"auth/logout",job.token, post=true)
  of loadingRoles:
    result.list = choices(await client.exchange(job,"bots",job.token))
  of loadingModels:
    result.list = models(await client.exchange(job,"bots/models",job.token))
  of creatingRole:
    let j = await client.exchange(job,"bots",job.token,job.body,true)
    let item = j.choice()
    let requested = parseJson(job.body)
    require(item.id == requested.field("id") and item.label == requested.field("name"))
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
      result.page=await client.readPage(job,destination,target.before)
      result.target=target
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
        if needle in unicode.toLower(text):
          hit.id=row.id
          hit.snippet=text.runeSubStr(0,80)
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
        result.message.documentId == job.documentTurn)
      if job.documentTurn != "":
        for key in ["id","mode","modelId","destinationId","selectionId"]:
          require(j{"document"}.field(key) == body{"document"}.field(key))
  of streaming:
    let j = await client.exchange(job,"chat/replies/stream",job.token,job.body,true)
    # b0f3215 accepts runId for cancellation but omits it on done.
    # Never publish such an answer directly: validate the other IDs and
    # let the owner fetch the durable snapshot instead.
    var expected = scope
    result.unbound = j.kind == JObject and not j.hasKey("runId")
    if result.unbound: expected.run = ""
    result.message = j.parseMessage(expected)
    require(result.message.status in ["completed","interrupted"] and result.message.documentId == job.documentTurn)
    if job.documentTurn != "" and result.message.status == "completed":
      require(result.message.documentSources.len > 0)
  of stopping:
    let j = await client.exchange(job,"chat/replies/cancel",job.token,job.body,true)
    require(j.field("messageId") == scope.message and j.field("botId") == scope.bot)
    # The stream may already have closed. Only history confirms the outcome.
    discard j.flag("cancelled")
  of idle: discard

proc transfer(job: Job): Update =
  if job.phase==rendering:
    let epoch=job.epoch
    let item=readMaterial(job.pdfPath,job.pageNumber,proc():bool = activeEpoch()!=epoch)
    return Update(epoch:epoch,phase:rendering,status:200,material:item)
  if job.phase == documentWork and job.document.kind == docLoadFile:
    let value = readDocumentFile(job.before)
    return Update(epoch:job.epoch,phase:documentWork,status:(if value.code == "": 200 else: 0),
      code:value.code,document:DocumentResult(name:value.name,raw:value.raw))
  let deadline = getMonoTime() + initDuration(seconds=if job.phase == streaming: 150 else: 20)
  when defined(windows):
    result = NativeClient(deadline:deadline).execute(job)
  else:
    let ctx = if job.server.startsWith("https://"): context(job.server) else: nil
    let client = newAsyncHttpClient(maxRedirects=0, sslContext=ctx)
    let pending = client.execute(job)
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
