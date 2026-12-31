## State transitions run on the UI thread. A job is never retried implicitly.
import std/[json, strutils, unicode, monotimes, times, tables, sequtils]
import ./[protocol, transport, vault, features, alerts, model_config, model_preferences, bot_share]
export startClient, closeClient

proc request(m: var Model, phase: Phase, body = "", before = "", area=thisChat, target=Hit(), remoteSearch=false,retryDocument=Message(), groupCall=GroupCall()) =
  if phase notin {signingIn,registering} and not m.bound:
    m.clearAccount()
    m.note="登录身份已变化，请重新登录"
    return
  inc m.epoch
  m.phase = phase
  if phase == loadingPage: m.pageRequestOlder = before != ""
  submit Job(phase:phase, epoch:m.epoch, scope:m.scope, server:m.server,
    username:m.username, binding:m.binding, token:m.token, body:body, before:before, area:area, target:target, remoteSearch:remoteSearch,
    retryDocument:retryDocument, group:groupCall,
    documentIds:(if phase==posting: m.documentPost.ids
      elif phase==streaming and m.page.rows.len>0:m.page.rows[^1].documentIds else: @[]),
    lookupTicket:(if phase==handoffWork: m.page.rows[^1].ticket else: LookupTicket()),
    exportPath:(if phase==exporting: m.exportPath else: ""),
    documentTurn:(if phase == posting: m.documentPost.id
      elif phase == streaming and m.page.rows.len > 0: m.page.rows[^1].documentId else: ""))

proc clearCredentials*(m: var Model) =
  m.password = ""
  m.inviteCode = ""
  inc m.reset

proc toggleRegistration*(m: var Model) =
  if m.phase != idle or m.token != "" or m.panel != home: return
  m.registerMode = not m.registerMode
  m.clearCredentials()
  m.note = ""

proc authenticate(m: var Model, phase: Phase) =
  if m.phase != idle or m.token != "" or m.panel != home: return
  let password = m.password
  let invite = if phase == registering: unicode.strip(m.inviteCode) else: ""
  m.clearCredentials()
  m.note = ""
  try:
    m.server = origin(m.server, defined(abuLoopback))
  except ValueError:
    m.note = when defined(abuLoopback): "测试版仅允许 127.0.0.1"
             else: "请填写完整 HTTPS 地址，不含路径"
    return
  m.username = unicode.strip(m.username).toLowerAscii
  if m.username.len notin 3..32 or not m.username.allCharsInSet({'a'..'z','_','-'} + Digits):
    m.note = "账号需为 3–32 位字母、数字、下划线或短横线"
    return
  if password.len notin 8..128 or validateUtf8(password) != -1:
    m.note = "密码需为 8–128 字节"
    return
  var body = %*{"username":m.username, "password":password}
  if phase == registering:
    if invite == "" or validateUtf8(invite) != -1:
      m.note = "请输入家庭管理员提供的有效邀请码"
      return
    body["inviteCode"] = %invite
  let payload = $body
  # The auth API limits the entire JSON body, including escaping and other fields.
  if phase == registering and payload.len > 4 * 1024:
    m.note = "注册信息过长，请检查输入"
    return
  m.request(phase, payload)

proc login*(m: var Model) = m.authenticate(signingIn)
proc register*(m: var Model) = m.authenticate(registering)

proc resumeLogin*(m:var Model) =
  if m.token == "" or m.phase != idle: return
  try: m.server = origin(m.server,defined(abuLoopback))
  except ValueError:
    m.clearAccount()
    return
  m.ready = false
  m.request(restoring)

proc logout*(m: var Model) =
  if m.phase == exporting or m.token == "": return
  let failed = m.remember and not forget()
  m.request(signingOut)
  let epoch = m.epoch
  m.clearAccount()
  m.epoch = epoch
  m.clearFailed = failed
  m.phase = signingOut

proc loadPage*(m: var Model, before = "") =
  if m.navigationLocked:return
  if before!="":m.rememberChat()
  m.documentReceiptHold = false
  m.ready = false
  m.note = ""
  m.request(loadingPage, before=before)

proc choose*(m: var Model, bot, session: string) =
  if m.navigationLocked or m.token == "" or not validId(bot) or not validId(session): return
  m.selectChat(bot, session)
  if m.sessions.len == 0: m.request(loadingSessions)
  else: m.loadPage()

proc chooseBot*(m:var Model,bot:string) =
  if not m.bound or m.navigationLocked:return
  for role in m.roles:
    if role.id==bot:
      if bot==m.scope.bot and m.ready:
        m.panel=home
        m.editingRole=false
        return
      # Resolve the saved id against this account's current session list
      # before showing its draft or loading a single page.
      let previous=m.recent(bot).session
      m.choose(bot,"default")
      if m.phase==loadingSessions:m.initialSession=previous
      return

proc refresh*(m: var Model) =
  if m.phase != idle or m.token == "": return
  m.recoveries = 0
  if m.checkFrom != idle:
    # A fresh GET replaces the prior read failure. Keep POST/stop uncertainty.
    if m.checkFrom == streaming: m.note = ""
    m.request(checking)
  elif m.roles.len == 0: m.request(loadingRoles)
  elif m.sessions.len == 0: m.request(loadingSessions)
  elif not m.older and m.ready:
    m.note = ""
    m.request(loadingPage)
  else: m.loadPage()

proc clearRoleImport*(m: var Model) =
  m.importingRole = false
  m.importText = ""
  m.importedRole = BotShare()

proc createRole(m: var Model, spec: BotShare) =
  if m.navigationLocked or m.phase != idle or not m.bound: return
  if not spec.valid:
    m.note = "名称需 1–40 字，角色设定最多 4000 字"
    return
  var body = %*{"id":newId(),"name":spec.name,"instructions":spec.instructions,"avatar":spec.avatar}
  if spec.modelId != "": body["modelId"] = %spec.modelId
  let payload = $body
  if payload.len > 32 * 1024:
    m.note = "角色设定超出服务器请求大小，请缩短后再创建"
    return
  m.note = ""
  m.request(creatingRole,payload)

proc newRole*(m: var Model) =
  m.createRole(BotShare(name:unicode.strip(m.roleName),avatar:"leaf",instructions:m.instructions))

proc previewRoleImport*(m: var Model) =
  if not m.editingRole or not m.importingRole or m.phase != idle or not m.bound: return
  try:
    m.importedRole = parseBotShare(m.importText)
  except CatchableError:
    m.note = "分享文本无效。请粘贴一整行 ABU-BOT-1 角色文本。"
    return
  m.note = ""
  if m.importedRole.modelId != "":
    m.catalogItems = @[]
    m.request(loadingModels)

proc confirmRoleImport*(m: var Model) =
  if not m.editingRole or not m.importingRole or m.importedRole.name == "" or m.phase != idle: return
  if m.importedRole.modelId != "" and m.catalogItems.label(m.importedRole.modelId) == "":
    m.note = "此角色指定的模型不可用。请刷新目录或使用有效的分享文本。"
    return
  m.createRole(m.importedRole)

proc fetchModels*(m:var Model) =
  if m.phase == idle and m.token != "":
    m.note = ""
    m.request(loadingModels)

include model_settings_client
include group_client
include model_tools_client

proc newChat*(m:var Model,modelId="",source="",temporary=false) =
  if m.navigationLocked or m.phase != idle or m.sessions.len == 0 or m.token == "": return
  if m.sessions.len >= 50:
    m.note = "每个角色最多 50 个会话"
    return
  let choice = if source == "" and modelId == "": m.newModel else: ModelPreference(source:source,id:modelId)
  if not choice.valid: return
  m.selectChat(m.scope.bot,newId())
  var body = %*{"botId":m.scope.bot,"id":m.scope.session}
  if choice.source != "":
    body["modelSource"] = %choice.source
    body["modelId"] = %choice.id
  if temporary:
    body["temporary"] = %true
    body["title"] = %"临时聊天"
  m.request(creating,$body)

proc reviewModelSwitch*(m: var Model, item: Choice) =
  if m.phase != idle or m.checkFrom != idle or not m.ready or m.older or m.sessionChoice.archived: return
  m.switchChoice = item
  m.panel = confirmModelSwitch

proc setModel*(m:var Model,id:string) =
  if m.phase != idle or m.token == "" or m.panel != confirmModelSwitch or id != m.switchChoice.id: return
  m.request(changingModel,$(%*{"botId":m.scope.bot,"modelId":id,
    "modelSource":(if id == "": "default" else: "selected"),
    "confirm":true,"routingRevision":m.sessionChoice.routing,"destinationId":m.switchChoice.destination}))

proc organizeChat*(m: var Model, field: string, enabled: bool) =
  if m.phase != idle or not m.bound: return
  var body = %*{"botId":m.scope.bot}
  body[field] = %enabled
  m.request(chatAction, $body, before="organize")

proc chatMessageAction*(m: var Model, item: Message, op: string, answer = "") =
  if m.phase != idle or not m.bound or not validId(item.id): return
  m.scope.message = item.id
  var body = %*{"botId":m.scope.bot,"sessionId":m.scope.session}
  if op == "bookmark": body["bookmarked"] = % (not item.bookmarked)
  else: body["answerId"] = %answer
  m.request(chatAction, $body, before=op)

proc beginBranch*(m: var Model, item: Message, part: string) =
  if m.phase != idle or not m.bound: return
  m.scope.message = item.id
  m.branchPart = part
  m.branchAnswer = if part == "answer": item.answerId else: ""
  m.branchId = newId()
  m.panel = branchPanel

proc confirmBranch*(m: var Model) =
  if m.phase != idle or m.panel != branchPanel or not m.bound: return
  m.request(chatAction,$(%*{"botId":m.scope.bot,"id":m.branchId,"messageId":m.scope.message,
    "part":m.branchPart,"answerId":m.branchAnswer}),before="branch")

proc beginForward*(m: var Model,item: Message) =
  if m.phase != idle or not m.bound or not item.shareable: return
  m.forwardId = newId()
  m.forwarding = @[item.id]
  m.forwardBot = ""
  m.forwardSession = ""
  m.forwardGroup = ""
  m.forwardConfirm = ""
  m.forwardContent = ""
  m.forwardSessions = @[]
  m.panel = forwardPanel
  m.request(chatAction,before="forwardGroups")

proc chooseForwardBot*(m: var Model,id: string) =
  if m.phase != idle or m.panel != forwardPanel or not m.bound or id == m.scope.bot or not validId(id): return
  m.forwardBot = id
  m.forwardSession = ""
  m.forwardGroup = ""
  m.forwardSessions = @[]
  m.request(chatAction, id, before="forwardTargets")

proc forwardChat*(m: var Model) =
  if m.phase != idle or m.panel != forwardPanel or not m.bound or m.forwarding.len == 0 or
      (m.forwardGroup == "" and m.forwardSession == ""): return
  var body = %*{"id":m.forwardId,"botId":m.scope.bot,"sessionId":m.scope.session,"messages":m.forwarding}
  if m.forwardGroup != "":
    body["groupTarget"] = %m.forwardGroup
  else:
    body["botTarget"] = %m.forwardBot
    body["sessionTarget"] = %m.forwardSession
  if m.forwardConfirm != "": body["confirm"] = %m.forwardConfirm
  m.request(chatAction,$body,before=(if m.forwardConfirm == "": "forwardPreview" else: "forwardSend"))

proc renameChat*(m:var Model,title:string) =
  if m.phase != idle or m.token == "": return
  let name = strutils.strip(title)
  if name.runeLen notin 1..60 or name.isSpace:
    m.note = "会话标题需 1–60 字"
    return
  m.request(renaming,$(%*{"botId":m.scope.bot,"title":name}))

proc deleteChat*(m:var Model) =
  if m.phase == idle and m.token != "" and m.scope.session != "default":
    m.request(deleting)

proc clearChat*(m:var Model) =
  if m.phase == idle and m.ready: m.request(clearing)

proc removeMessage*(m:var Model,id:string) =
  if m.phase != idle or not m.ready: return
  try: discard messagePath(id)
  except ValueError:
    m.note = "此旧版消息标识不能安全删除"
    return
  m.scope.message = id
  m.request(removing)

proc searchHistory*(m:var Model,q:string,area:SearchRange) =
  if m.navigationLocked:return
  if m.phase != idle or m.token == "": return
  let query = strutils.strip(q)
  if query.runeLen notin 1..100:
    m.note = "请输入 1–100 字关键词"
    return
  m.hits = @[]
  m.note = ""
  m.partial = false
  m.request(searching,query,area=area)

proc searchServer*(m:var Model, more=false) =
  if m.navigationLocked or m.phase != idle or not m.bound or m.panel != search: return
  if more and (m.historySearch.body == "" or m.historySearch.cursor == ""): return
  if not more:
    var enabled = false
    for role in m.roles:
      if role.id == m.historySearch.bot: enabled = true
    let query = unicode.strip(m.query)
    if (m.searchRange != allRoles and not enabled) or
        (not m.historySearch.bookmarks or query != "") and query.runeLen notin 1..120:
      m.note = "请选择角色并输入 1–120 字关键词"
      return
    var body = %*{"query":query,"limit":20}
    if m.searchRange == allRoles: body["allRoles"] = %true
    else: body["botId"] = %m.historySearch.bot
    if m.historySearch.bookmarks: body["bookmarked"] = %true
    if m.searchRange == thisChat: body["sessionId"] = %m.scope.session
    try:
      var bounds:seq[DateTime]
      for (key,value) in [("from",m.historySearch.fromTime),("to",m.historySearch.toTime)]:
        let clock = strutils.strip(value)
        if clock == "": continue
        const seconds = "yyyy-MM-dd'T'HH:mm:ss"
        var normalized = clock
        var pattern = seconds
        if clock.len>19 and clock[19]=='.':
          var endFraction=20
          while endFraction<clock.len and clock[endFraction] in Digits:inc endFraction
          let fraction=endFraction-20
          require(fraction in 1..9)
          normalized=clock[0..<endFraction] & repeat('0',9-fraction) & clock[endFraction..^1]
          pattern.add ".fffffffff"
        let stamp = parse(normalized,pattern & "zzz",utc())
        bounds.add stamp
        body[key] = %stamp.utc.format(pattern & "'Z'")
      require(bounds.len < 2 or bounds[0] < bounds[1])
    except CatchableError:
      m.note = "请输入 RFC3339 时间，起点须早于终点"
      return
    m.historySearch.body = $body
    m.historySearch.cursor = ""
  var body = parseJson(m.historySearch.body)
  if more: body["cursor"] = %m.historySearch.cursor
  m.hits = @[]
  m.note = ""
  m.partial = false
  m.request(searching,$body,remoteSearch=true)

proc cancelSearch*(m:var Model) =
  if m.phase in {searching,locating}:
    inc m.epoch
    invalidate(m.epoch)
    m.phase = idle
  m.hits = @[]
  m.partial = false
  m.historySearch.body = ""
  m.historySearch.cursor = ""

proc jump*(m:var Model,hit:Hit) =
  if m.navigationLocked or m.phase != idle or not m.bound: return
  if hit.epoch!=m.epoch or hit notin m.hits: return
  m.note = ""
  let query = if hit.remote: parseJson(m.historySearch.body).field("query") else: ""
  m.request(locating,body=query,target=hit)

proc startExport*(m:var Model) =
  if m.phase!=idle or not m.bound or m.panel!=exportPanel or not m.ready or m.exportPath=="":return
  m.note=""
  m.request(exporting)

proc cancelExport*(m:var Model) =
  if m.phase==exporting and abandonExport(m.epoch):
    inc m.epoch
    m.phase=idle
    m.note="已取消导出"
    m.exportPath=""

proc loadSummary*(m:var Model) =
  if m.phase!=idle or not m.bound or not m.ready:return
  m.panel=summaryPanel
  m.earlySummary=""
  m.note=""
  m.request(loadingSummary)

proc cancelChatTool*(m:var Model) =
  if m.phase in {loadingSummary,handoffWork}:
    inc m.epoch
    invalidate(m.epoch)
    m.phase=idle

proc cancelRender*(m:var Model) =
  if m.phase==rendering:
    inc m.epoch
    invalidate(m.epoch)
    m.phase=idle
    m.note="已取消转换，可重新选页"

proc startRender*(m:var Model,page:int) =
  if m.panel!=attachment or m.navigationLocked or m.phase!=idle or not m.bound or
      m.material.name!="" or m.pdfPath=="" or page notin 1..9999:return
  inc m.epoch
  m.phase=rendering
  m.note=""
  # Only the local path, page and non-secret origin/account tags enter this job.
  submit Job(epoch:m.epoch,phase:rendering,pdfPath:m.pdfPath,pageNumber:page,
    server:m.server,username:m.username)

proc running*(m:Model):bool =
  not m.older and m.page.rows.len > 0 and m.page.rows[^1].status == "running"

proc recover*(m:var Model) =
  if m.phase == idle and m.panel != documentsPanel and m.running and m.checkFrom == idle and m.token != "":
    inc m.recoveries
    m.request(recovering)

proc replyBody(m:Model, routing=true):JsonNode =
  let s = m.scope
  result = %*{"botId":s.bot,"sessionId":s.session,"messageId":s.message,"runId":s.run}
  if routing:
    for row in m.page.rows:
      if row.id == s.message and row.routing != "":
        result["routingRevision"] = %row.routing
        break

proc stopReply*(m:var Model) =
  if m.phase == streaming:
    m.request(stopping,$m.replyBody(false))
  elif m.phase in {idle,recovering} and m.running:
    let row = m.page.rows[^1]
    if not validId(row.run):
      m.note = "缺少运行标识，请刷新核对"
      return
    m.scope.message = row.id
    m.scope.run = row.run
    m.request(stopping,$m.replyBody(false))

proc showLatest*(m:var Model) =
  if m.phase != idle or not m.bound or m.checkFrom != idle or m.panel != home: return
  if m.older or not m.ready or m.pageReadFailed: m.loadPage()
  else:
    m.documentReceiptHold = false
    inc m.tail

proc canSend*(m:Model):bool =
  m.phase == idle and m.checkFrom == idle and m.ready and m.page.configured and
    not m.older and not m.running and not m.sessionChoice.archived and m.token != "" and m.panel != documentsPanel

proc canFallback*(m:Model, id:string):bool =
  m.phase == idle and m.checkFrom == idle and m.ready and not m.older and not m.sessionChoice.archived and
    m.bound and m.page.rows.len > 0 and m.page.rows[^1].id == id and m.page.rows[^1].fallbackAllowed and
    m.page.rows[^1].status == "failed" and m.page.rows[^1].reply == ""

proc fallbackBody(m:Model, target = Choice(), confirmation = ""):JsonNode =
  result = %*{"botId":m.scope.bot,"sessionId":m.scope.session,"messageId":m.selected,
    "runId":m.modelTools.id,"routingRevision":m.modelTools.fallbackRouting}
  var selection = newJObject()
  if target.destination != "":
    selection = %*{"modelId":target.id,"destinationId":target.destination}
  if confirmation != "":
    selection["confirm"] = %confirmation
    result["retry"] = %true
  result["fallback"] = selection

proc beginFallback*(m:var Model, id:string) =
  if not m.canFallback(id):return
  m.selected = id
  m.panel = modelFallbackPanel
  m.modelTools = ModelTools(id:newId(),question:m.page.rows[^1].content,fallbackRouting:m.sessionChoice.routing)
  m.note = ""
  m.request(modelTool,$m.fallbackBody(),before="fallbackOptions")

proc chooseFallback*(m:var Model, target:Choice) =
  if m.panel != modelFallbackPanel or not m.canFallback(m.selected) or target.destination == "":return
  m.modelTools.fallbackTarget = target
  m.note = ""
  m.request(modelTool,$m.fallbackBody(target),before="fallbackPreview")

proc confirmFallback*(m:var Model) =
  if m.panel != modelFallbackPanel or not m.canFallback(m.selected):return
  let d = m.modelTools
  if d.data == nil or not d.data.hasKey("confirm") or d.data.opt("scope") != "question_only" or
      d.data.opt("question") != m.page.rows[^1].content or d.question != m.page.rows[^1].content or
      d.data{"vision"}.getBool() != d.fallbackTarget.vision or m.sessionChoice.routing != d.fallbackRouting:
    m.note = "预览已变化，请返回重新核对"
    return
  let confirmation = d.data.opt("confirm")
  if confirmation.len != 64:return
  let body = m.fallbackBody(d.fallbackTarget,confirmation)
  m.scope.message = m.selected
  m.scope.run = d.id
  m.modelTools = ModelTools()
  m.page.rows[^1].status = "running"
  m.panel = home
  m.note = ""
  inc m.tail
  m.request(streaming,$body)

proc lookupEligible*(m:Model):bool =
  m.quote=="" and m.material.name=="" and not m.reminderIntent

proc toggleLookup*(m:var Model) =
  if m.panel notin {home,management} or not m.canSend: return
  if m.autoLookup or m.lookupEligible:
    m.autoLookup=not m.autoLookup
    m.panel=home
    m.note=if m.autoLookup:"" else:"联网查询已关闭"

proc latestTicket*(m:Model):LookupTicket =
  if m.bound and m.ready and not m.older and m.page.rows.len>0:
    let row=m.page.rows[^1]
    if row.id==m.selected and row.status=="completed":return row.ticket

proc lookupHandoff*(m:var Model,action:string) =
  if m.panel!=handoffPanel or m.phase!=idle or m.checkFrom!=idle: return
  let ticket=m.latestTicket()
  if ticket.id=="" or (action!="cancel" and ticket.expires<=getTime().toUnix) or
      (action=="browser" and ticket!=m.handoffTarget):
    m.note="接管目标已过期或变化，请刷新原会话"
    return
  let row=m.page.rows[^1]
  m.scope.message=row.id
  m.scope.run=row.run
  m.request(handoffWork,before=action)

proc resumeLookup*(m:var Model) =
  if m.panel!=handoffPanel or not m.canSend: return
  let ticket=m.latestTicket()
  if ticket.id=="" or not ticket.opened or ticket.expires<=getTime().toUnix:
    m.note="接管已过期或未打开，请刷新原会话"
    return
  m.scope.message=m.selected
  m.scope.run=newId()
  var body=m.replyBody()
  body["autoLookup"] = %true
  body["regenerate"] = %true
  body["resumeLookup"] = %ticket.id
  m.page.rows[^1].lookup = @[]
  m.page.rows[^1].reply = ""
  m.page.rows[^1].status = "running"
  m.handoffTarget=LookupTicket()
  m.panel=home
  m.note=""
  inc m.tail
  m.request(streaming,$body)

include document_client

proc retryReply*(m:var Model, expected="") =
  if not m.canSend or m.page.rows.len == 0: return
  let last = m.page.rows[^1]
  if last.forwarded or last.routing != m.sessionChoice.routing or last.reminder!="" or (expected != "" and expected != last.id):return
  if last.documentId != "" and (m.panel != confirmRetry or expected != last.id):return
  if not validId(last.id):
    m.note = "旧版消息标识不支持重新生成"
    return
  m.panel = home
  m.scope.message = last.id
  m.scope.run = newId()
  var body = m.replyBody()
  body["retry"] = %true
  if last.status == "completed": body["regenerate"] = %true
  m.page.rows[^1].reply = ""
  m.page.rows[^1].lookup = @[]
  m.page.rows[^1].status = "running"
  m.note = ""
  inc m.tail
  m.request(streaming,$body,retryDocument=(if last.documentId!="":last else:Message()))

proc editLatest*(m:var Model,text:string) =
  if not m.canSend or m.page.rows.len == 0: return
  let id = m.page.rows[^1].id
  if m.page.rows[^1].forwarded or m.page.rows[^1].routing != m.sessionChoice.routing or m.page.rows[^1].documentId != "":
    m.note = "文档消息不能原地编辑，请重新预览并作为新消息发送"
    return
  if not validId(id) or (m.editId != "" and id != m.editId) or text.runeLen notin 1..4000 or text.isSpace:
    m.note = "无法编辑，请核对最新消息与正文长度"
    return
  m.scope.message = id
  m.scope.run = newId()
  m.request(editing,$(%*{"botId":m.scope.bot,"sessionId":m.scope.session,"content":text}))

proc remind*(m:var Model)

const copiedNotice* = "已复制"

proc messageDraftIssue*(draft:string):string =
  if unicode.strip(draft)=="": "请输入消息，不能只有空白"
  elif draft.runeLen>4000: "消息最多 4000 字"
  else: ""

proc draftNoticeReplaceable*(m:Model):bool =
  m.note in ["",copiedNotice] or m.note == m.draft.messageDraftIssue

proc draftWriteLocked*(m:Model):bool =
  m.phase==posting or m.checkFrom==posting

proc sendMessage*(m:var Model,confirmed=false) =
  if m.panel == documentsPanel: return
  if m.reminderIntent:
    m.remind()
    return
  if not m.canSend: return
  let issue=m.draft.messageDraftIssue
  if issue!="":
    if m.draftNoticeReplaceable: m.note=issue
    return
  if m.material.name != "" and (m.material.destination == "" or m.material.routing != m.sessionChoice.routing):
    m.panel = attachment
    m.note = "请核对目标并附加材料，或移除材料"
    return
  if m.material.name != "" and not confirmed:
    m.panel = confirmSend
    return
  m.scope.message = newId()
  m.scope.run = newId()
  m.note = ""
  var body = %*{"botId":m.scope.bot,"sessionId":m.scope.session,"id":m.scope.message,"content":m.draft}
  if m.sessionChoice.routing != "": body["routingRevision"] = %m.sessionChoice.routing
  if m.quote != "": body["quoteId"] = %m.quote
  if m.material.name != "":
    try: body["material"] = m.material.wire(m.activeModel)
    except ValueError:
      m.material.destination = ""
      m.panel = attachment
      m.note = "材料或模型目标已变化，请重新预览"
      return
  m.lookupPost=m.autoLookup and m.lookupEligible
  m.autoLookup=false
  m.panel = home
  m.documentReceiptHold = false
  m.request(posting, $body)

proc remind*(m:var Model) =
  if m.phase!=idle or m.panel == documentsPanel or not m.ready or m.older or m.checkFrom!=idle or m.running or
     m.token=="" or m.material.name!="" or m.quote!="" or m.draft.messageDraftIssue!="":
    m.note="请输入纯文字提醒内容，不能附带材料或引用"
    return
  m.scope.message=newId()
  m.scope.run=""
  m.autoLookup=false
  m.lookupPost=false
  m.panel=home
  var body = %*{"botId":m.scope.bot,"sessionId":m.scope.session,"id":m.scope.message,"content":m.draft,"reminder":true}
  if m.sessionChoice.routing != "": body["routingRevision"] = %m.sessionChoice.routing
  m.request(posting,$body)

proc consumeDraft(m:var Model) =
  m.asChat=false
  m.draft = ""
  m.material = Material()
  m.quote = ""
  inc m.reset
  m.saveDraft()

proc reconcile(m: var Model, source: Phase, reason: string) =
  # The current page stays mounted and editable. Only sending waits for GET.
  m.checkFrom = source
  m.note = reason
  m.request(checking)

proc checkedHistory(m: var Model) =
  # A POST with a lost response still owns the original draft. Once POST
  # succeeded, even identical text is the user's NEXT message.
  if m.checkFrom == stopping: m.note = "未确认停止，请刷新历史"
  for row in m.page.rows:
    if row.id != m.scope.message: continue
    if m.checkFrom == posting:
      if (if m.documentPost.id != "": row.content != m.documentPost.content or row.documentIds != m.documentPost.ids or
          row.documentSelection != m.documentPost.selection
          else: row.content != m.draft or row.documentId != ""):
        m.note = "提交内容不一致，请刷新核对"
        return
      if m.documentPost.id == "": m.consumeDraft()
      m.documentPost = DocumentPost()
      m.note = if row.reminder!="": "提醒草案已保存，请查看提醒计划"
        elif row.status=="completed": "消息已保存，回复已完成"
        elif row.status=="running": "消息已保存，正在回复"
        elif row.id==m.page.rows[^1].id: "消息已保存，未收到回复。可在「查看 · 更多」中手动请求回复"
        else: "消息已保存，未收到回复"
    if m.checkFrom == stopping:
      if row.run != "" and row.run != m.scope.run: return
      case row.status
      of "interrupted": m.note = "回复已中断"
      of "completed": m.note = "回复已完成"
      of "failed": m.note = "回复失败"
      else: return
    m.checkFrom = idle
    return
  if m.checkFrom == posting:
    if m.documentPost.id != "":
      m.documentPost = DocumentPost()
      m.note = "未核实文档消息已保存，未自动重发。请核对历史；重新发送须再次预览确认"
    else: m.note = "未确认消息已保存，已保留草稿；请核对后再发送"
  if m.checkFrom != stopping: m.checkFrom = idle

proc recoverMissingChat(m:var Model,missing:MissingChat):bool =
  # selectChat saves the old scope's draft and advances the UI epoch. Never
  # retry a write, nor chase a missing built-in role/session indefinitely.
  if m.navigationLocked or m.checkFrom!=idle:return
  if missing==missingBot and m.scope.bot!="abu":
    let removed=m.scope.bot
    m.selectChat("abu","default")
    m.forgetRecent(removed)
    m.roles= @[]
    m.initialBot=""
    m.initialSession=""
    m.request(loadingRoles)
    return true
  if missing==missingSession and m.scope.session!="default":
    m.sessions= @[]
    m.choose(m.scope.bot,"default")
    return true

proc registrationFeedback(u: Update): string =
  case u.status
  of 400:
    case u.code
    of "invalid_username": "账号需为 3–32 位字母、数字、下划线或短横线"
    of "invalid_password": "密码需为 8–128 字节"
    else: "注册信息有误，请检查账号、密码和邀请码"
  of 403:
    if u.code == "registration_closed": "服务器已关闭注册，请联系家庭管理员"
    else: "邀请码无效，请向家庭管理员确认"
  of 409:
    if u.code == "space_reserved": "此账号名已预留，请换一个"
    else: "此账号名已被使用，请换一个或直接登录"
  of 404,405: "当前服务器不支持家庭账号注册"
  of 413: "注册信息过长，请检查输入"
  of 429: "注册尝试过于频繁，请稍后再试"
  else: "注册未确认，请检查连接后尝试登录"

proc apply(m: var Model, u: Update) =
  if m.phase!=signingOut and ((m.phase notin {signingIn,registering} and not m.bound) or
      (u.delta=="" and u.lookup.len==0 and (m.server!=u.origin or m.username!=u.account))):
    m.clearAccount()
    m.note="身份核对未通过，请重新登录"
    return
  if u.delta.len > 0:
    m.page.rows[^1].reply.add u.delta
    return
  if u.lookup.len>0:
    m.page.rows[^1].lookup=u.lookup
    return
  let phase = m.phase
  m.phase = idle
  if phase == signingOut:
    m.note = if u.status in [200,401]: "已注销" else: "已退出本机，服务端注销未确认"
    return
  if phase == registering and u.status != 200:
    m.note = registrationFeedback(u)
    return
  if u.status == 401:
    let failed = m.remember and phase != signingIn and not forget()
    m.clearAccount()
    m.clearFailed = failed
    m.note = if phase == signingIn: "账号或密码不正确" else: "登录已过期，请重新登录"
    return
  if phase == modelTool:
    m.applyModelTool(u)
    return
  if phase in {readingModelConfig,savingModelConfig}:
    m.applyModelConfig(phase,u)
    return
  if phase == groupWork:
    m.applyGroup(u)
    return
  if phase == documentWork:
    m.documentResult(u)
    return
  if phase == posting and m.documentPost.id != "" and u.status in [400,404,405,409,413,415,422,429,501]:
    m.documentPost = DocumentPost()
    m.note = documentFeedback(u.status,u.code,docPreview) & "；未请求模型。如需再发，请重新预览确认"
    return
  if phase in {loadingPage,loadingSessions} and m.recoverMissingChat(u.missing):return
  if phase==business:
    if m.desk.op==roleDelete and u.status==200:
      let bot=m.scope.bot
      m.consumeDraft()
      for i in countdown(m.drafts.high,0):
        if m.drafts[i].bot==bot: m.drafts.delete(i)
      m.roles= @[]
      m.sessions= @[]
      m.ready=false
      m.forgetRecent(bot)
      m.selectChat("abu","default")
      m.request(loadingRoles)
      return
    try: m.serviceResult(u)
    except CatchableError:
      m.desk.failed=true
      m.desk.data=nil
      m.note="无法验证服务响应，请刷新"
    return
  if u.status == 409 and phase == posting and m.material.name != "":
    m.material.destination = ""
    m.catalogItems = @[]
    m.panel = attachment
    m.note = "服务器拒绝此材料，请刷新模型与目标并重新附加，或移除材料"
    return
  if u.status != 200:
    case phase
    of posting, streaming, stopping:
      m.lookupPost=false
      let documentReply = phase == streaming and m.page.rows.len > 0 and m.page.rows[^1].documentId != ""
      if documentReply and u.status in [400,404,405,409,422,429,501]:
        m.reconcile(phase,documentFeedback(u.status,u.code,docPreview) & "；未自动重试")
      else: m.reconcile(phase, "请求中断，请核对历史；未自动重发")
    of checking: m.note = "无法核对历史，请刷新后再发送"
    of loadingPage:
      m.pageReadFailed = true
      m.note = if m.pageRequestOlder: "更早消息加载失败，可重试或回到最新" else: "最新消息加载失败，请刷新"
    of signingIn: m.note = "无法登录，请检查服务器地址、证书和账号"
    of rendering:
      m.note="无法转换：请检查本地文件、页码或大小。超时可重试或改用单页图片"
    of locating, searching:
      m.cancelSearch()
      m.note = case u.code
        of "legacy_search": "服务器版本不支持全历史搜索。可切换到本地查找，或升级服务器。"
        of "stale_hit": "结果已过期或原消息不可用，请重新搜索"
        of "missing_message": "服务未提供精确定位或原消息不可用。可改用本地查找或升级服务"
        else:
          if phase == locating: "无法核对原消息，请重新搜索"
          else: "搜索失败，请核对范围后重试"
    of handoffWork:
      m.handoffTarget=LookupTicket()
      m.note="接管目标、浏览器身份或授权未能核实，请刷新后再操作"
    of exporting: m.note = "导出失败，请核对连接、文件夹写权限及目标是否已存在"
    of loadingSummary: m.note = if u.status in [404,405,501]:
      "服务器不支持早期摘录，或此会话已删除" else: "无法读取早期摘录，请重试"
    of changingModel: m.note = "模型或会话状态已变化，请刷新后核对"
    of chatAction:
      m.note = case u.code
        of "chat_forward_changed": "原消息或目标已变化，请重新预览"
        of "chat_forward_too_long": "合并内容超出目标长度限制，请减少所选消息"
        of "message_cannot_be_bookmarked","message_cannot_be_forwarded": "消息有受限来源或仍在生成"
        of "session_archived": "请先恢复已归档的会话"
        else: "操作未确认，请核对会话与目标"
      if u.code == "chat_forward_changed": m.forwardConfirm = ""
    of loadingModels:
      if m.note == "": m.note = "无法读取模型目录，请重试"
      else: m.note.add "；模型目录刷新失败，请重试"
    of editing,renaming,deleting,clearing,removing: m.note = "修改未确认，请刷新核对"
    of recovering:
      m.note = "无法恢复回复，请手动刷新"
      m.recoveries = 100
    of restoring:
      m.clearAccount()
      m.note = "无法恢复登录，请重新登录"
    of creatingRole:
      m.note = if u.code == "model_unavailable": "角色指定的模型已不可用，角色未创建"
               else: "新建角色未确认，请重新登录核对"
    of creating:
      m.selectChat(m.scope.bot,"default")
      m.note = if u.code == "model_unavailable": "新会话所选模型已不可用，请到模型设置重新选择"
               else: "新建未确认，请刷新"
      m.sessions = @[]
    else: m.note = "读取失败，请刷新"
    return
  case phase
  of signingIn,registering,restoring:
    m.bindVerified(u.token)
    m.registerMode = false
    m.newModel = m.loadModelPreference()
    if m.server notin m.servers:
      m.servers.insert(m.server,0)
      if m.servers.len > 8: m.servers.setLen(8)
    if phase in {signingIn,registering} and m.remember and not save(m):
      m.remember = false
      m.storageFailed = true
    m.request(loadingRoles)
  of loadingRoles:
    m.roles = u.list
    var bot = m.roles[0].id
    for item in m.roles:
      if item.id == m.initialBot: bot = item.id
    if bot != m.initialBot: m.initialSession = ""
    m.initialBot = ""
    m.choose(bot,"default")
  of creatingRole:
    m.roles.add u.list[0]
    m.choose(u.list[0].id,"default")
  of loadingSessions:
    m.sessions = u.list
    if m.initialSession != "":
      for item in m.sessions:
        if item.id == m.initialSession: m.selectChat(m.scope.bot,item.id)
      m.initialSession = ""
    m.loadPage()
  of creating:
    m.sessions.insert(u.list[0],0)
    m.loadPage()
  of loadingModels: m.catalogItems = u.list
  of renaming, changingModel:
    for item in m.sessions.mitems:
      if item.id == m.scope.session: item = u.list[0]
    m.panel = home
    if phase == changingModel:
      m.material.destination = ""
      m.documents.grant = DocumentGrant()
      m.loadPage()
  of chatAction:
    if u.list.len == 1 and u.code == "organize":
      for item in m.sessions.mitems:
        if item.id == m.scope.session: item = u.list[0]
      if m.panel == confirmAITitle: m.panel = management
    elif u.code == "branch":
      m.sessions.insert(u.list[0],0)
      m.choose(m.scope.bot,u.list[0].id)
    elif u.code == "bookmark" or u.code == "answer":
      for row in m.page.rows.mitems:
        if row.id == u.message.id: row = u.message
    elif u.code == "forwardGroups":
      m.groupRows = u.group.rooms
    elif u.code == "forwardTargets":
      m.forwardSessions = u.list
    elif u.code == "forwardPreview":
      m.forwardTitle = u.resource
      m.forwardContent = u.forwardContent
      m.forwardConfirm = u.searchCursor
    elif u.code == "forwardSend":
      m.forwardConfirm = ""
      m.forwarding = @[]
      m.panel = home
      m.note = "已合并转发"
  of deleting:
    m.ready=false
    m.forgetRecent(m.scope.bot)
    m.consumeDraft()
    m.sessions = @[]
    m.choose(m.scope.bot,"default")
  of clearing,removing:
    m.panel = home
    if phase == clearing or m.quote == m.scope.message: m.quote = ""
    m.loadPage()
  of handoffWork:
    if m.panel!=handoffPanel or m.page.rows.len==0 or m.page.rows[^1].id!=u.message.id or
        m.page.rows[^1].content!=u.message.content:return
    m.page.rows[^1]=u.message
    m.handoffTarget=u.message.ticket
    if m.handoffTarget.id=="":
      m.panel=reading
      m.note="已取消人工接管"
    elif u.browser!="":
      let identity=parseJson(u.browserIdentity)
      let browser=parseJson(u.browser)
      m.newDesk()
      m.selectIdentity(identity)
      m.desk.view=webStatus
      m.desk.data= %*{"enabled":true,"identities":[identity]}
      m.desk.control=browser.field("token")
      let view=browser.copy()
      view.delete("token")
      m.desk.record["session"]=view
      m.desk.generation=browser{"generation"}.getInt
      m.perform(webScreen,m.desk.identity,cursor= $m.desk.generation)
    else: m.note="已核对网址及专属身份，可确认打开"
  of exporting:
    m.note="已导出 " & $u.exported & " 条消息"
    m.exportPath=""
  of loadingSummary:
    m.earlySummary=u.resource
    if u.resource=="":m.note="暂无早期摘录"
  of searching:
    m.hits = u.hits
    m.partial = u.partial
    m.historySearch.cursor = u.searchCursor
    m.note = if u.hits.len == 0 and not u.partial: "没有匹配的消息" else: ""
  of rendering:
    if m.panel!=attachment or m.pdfPath=="":return
    m.pdfPath=""
    m.material=u.material
    m.catalogItems= @[]
    m.fetchModels()
  of locating, loadingPage, checking, recovering:
    if phase==locating:
      m.selectChat(u.target.bot,u.target.session)
      m.sessions=u.list
      m.roles=u.roles
      m.locate=u.target.id
      m.older=u.target.remote or u.target.before!=""
    elif phase==loadingPage: m.older=m.pageRequestOlder
    m.page = u.page
    m.ready = true
    m.pageReadFailed = false
    m.rememberChat()
    inc m.tail
    if phase == checking: m.checkedHistory()
    if m.locate != "":
      m.note = "该消息已变化，请重新搜索"
      for row in m.page.rows:
        if row.id == m.locate:
          m.selected = row.id
          m.panel = reading
          m.note = ""
      m.locate = ""
    if phase == recovering:
      m.note = if m.running and m.recoveries >= 40: "已暂停自动同步，请刷新历史" else: ""
    if not m.running: m.recoveries = 0
    if not (phase==locating and u.target.remote) and not m.page.configured and m.note=="":
      m.note = "当前会话未配置模型"
  of posting,editing:
    if phase == posting:
      if m.documentPost.id == "": m.consumeDraft()
      m.documentPost = DocumentPost()
      m.page.rows.add u.message
    else:
      m.page.rows[^1] = u.message
      m.panel = home
      m.editId = ""
    inc m.tail
    m.page.fitPage()
    if u.message.reminder!="":
      m.openReminder(u.message)
      return
    var body = m.replyBody()
    body["retry"] = %false
    if phase==posting and m.lookupPost and u.message.material=="" and u.message.quote=="" and
        u.message.reminder=="" and u.message.documentId=="":
      body["autoLookup"] = %true
    m.lookupPost=false
    m.request(streaming, $body)
  of streaming:
    if m.page.rows[^1].content != u.message.content or m.page.rows[^1].documentIds != u.message.documentIds:
      m.reconcile(phase, "回复内容不匹配，请核对历史")
      return
    if u.unbound:
      m.reconcile(phase, "")
      return
    m.page.rows[^1] = u.message
    if u.message.status == "interrupted": m.note = "回复已中断"
  of stopping:
    m.reconcile(phase, "")
  else: discard

type ChatFollower* = object
  epoch,serial:uint64
  scope:Scope
  binding:Binding
  pending,reading,baseline:bool
  retry,groupRetry:MonoTime
  failures:int
  groupDisabled:bool

proc pauseChat*(f:var ChatFollower) =
  if f.pending:
    inc f.serial
    cancelWatch(f.serial)
  f=ChatFollower(serial:f.serial)

proc chatDue*(f:ChatFollower,active,tail:bool):bool =
  if not active:return f.binding!=Binding()
  if f.pending:return watchWaiting() or (tail and not f.reading)
  if not f.groupDisabled and getMonoTime()>=f.groupRetry:return true
  getMonoTime()>=f.retry

proc tickChat*(f:var ChatFollower,m:var Model,foreground,atTail:bool):bool =
  # This is a separate request lane: it never changes phase, epoch, composer
  # reset or the Leaf jump-to-tail serial. UI commands always take priority.
  if not foreground or not m.bound or
      m.phase!=idle or m.checkFrom!=idle or m.editingRole or m.panel notin {home,historyPanel,navigation}:
    f.pauseChat()
    return
  if f.binding!=m.binding or f.epoch!=m.epoch or f.scope!=m.scope:
    f.pauseChat()
    f.epoch=m.epoch
    f.scope=m.scope
    f.binding=m.binding
  let now=getMonoTime()
  let current=m.sync.revision(m.scope.session)
  let read=f.baseline and atTail and m.wantsChatReceipt
  while true:
    let next=watchResult()
    if not next.dataAvailable:break
    let u=next.msg
    if not f.pending or u.epoch!=f.serial or u.origin!=m.server or u.account!=m.username:continue
    f.pending=false
    if u.status==401:
      let failed=m.remember and not forget()
      m.clearAccount()
      m.clearFailed=failed
      m.note="登录已过期，请重新登录"
      f.pauseChat()
      return true
    if u.phase==groupWork:
      let rooms=if u.status==200:u.group.rooms else: @[]
      result=m.groupRows!=rooms
      m.groupRows=rooms
      f.groupDisabled=u.status in [404,405]
      f.groupRetry=now+initDuration(seconds=if u.status==200:3 else:6)
      return
    if m.recoverMissingChat(u.missing):
      f.pauseChat()
      return true
    if u.missing==missingSyncRoute and not m.syncSupported:
      m.syncDisabled=true
      m.sync=ChatSnapshot()
      f.pauseChat()
      return true
    if u.status!=200:
      f.baseline=false
      f.failures=min(5,f.failures+1)
      f.retry=now+initDuration(seconds=1 shl (f.failures-1))
      return
    f.failures=0
    f.baseline=true
    result=u.snapshot!=m.sync
    m.syncSupported=true
    m.sync=u.snapshot
    if u.list.len>0 and u.list!=m.sessions:
      result=true
      m.sessions=u.list
    if m.sync.revision(m.scope.session).version=="":
      m.choose(m.scope.bot,"default")
      return true
    if u.hasPage and not m.older and m.page!=u.page:
      m.page=u.page
      m.rememberChat()
      result=true
    # Let the new page render before testing native viewport visibility.
    return
  if not f.pending and not f.groupDisabled and now>=f.groupRetry:
    inc f.serial
    f.pending=true
    f.reading=true
    watch Job(phase:groupWork,epoch:f.serial,server:m.server,username:m.username,
      binding:m.binding,token:m.token,group:GroupCall(action:groupDirectory))
    return
  if not m.ready or m.syncDisabled or m.panel==navigation:return
  if now<f.retry or (f.pending and (not read or f.reading)):return
  inc f.serial
  f.pending=true
  f.reading=read
  watch Job(phase:following,epoch:f.serial,server:m.server,username:m.username,
    binding:m.binding,token:m.token,scope:m.scope,scoped:not m.older,
    cursor:(if f.baseline:m.sync.cursor else:""),
    directory:(if f.baseline:m.sync.directory else:""),
    before:(if f.baseline:current.version else:""),
    control:(if read:current.version else:""))

proc observeTasks*(m:var Model) =
  if not m.alerts.enabled or not m.bound or not m.ready or m.phase!=idle or m.panel==documentsPanel or
      m.checkFrom!=idle or m.alerts.pending==m.epoch:return
  m.alerts.pending=m.epoch
  submit Job(phase:observing,epoch:m.epoch,scope:m.scope,server:m.server,
    username:m.username,binding:m.binding,token:m.token)

proc observeGroups(m:var Model,rooms:seq[GroupItem]) =
  if not m.alerts.enabled:return
  m.groupNoticeQueue.keepItIf(block:
    let queued=it
    rooms.anyIt(it.id==queued.id and not it.muted and it.unread>0 and it.notify>=queued.notify))
  if m.groupNoticesReady:
    for room in rooms:
      if room.muted or room.unread==0:continue
      var previous:int64
      for state in m.groupNotices:
        if state.id==room.id:previous=state.notify
      if room.notify>previous:
        var index= -1
        for i, queued in m.groupNoticeQueue:
          if queued.id==room.id:
            index=i
            break
        let special=room.mention>previous or (index>=0 and m.groupNoticeQueue[index].special)
        let notice=(id:room.id,notify:room.notify,special:special)
        if index<0:m.groupNoticeQueue.add notice
        else:m.groupNoticeQueue[index]=notice
  m.groupNotices=rooms
  m.groupNoticesReady=true
  if m.groupNoticeActive!="" and not rooms.anyIt(it.id==m.groupNoticeActive and not it.muted and it.unread>0 and it.notify>0):
    m.groupNoticeActive=""

proc drain*(m: var Model): bool =
  # Bound work per frame; all accepted deltas share one Leaf state write.
  for i in 0..<512:
    let u = receive()
    if not u.dataAvailable: break
    if m.accepts(u.msg.epoch) and u.msg.phase==observing and m.alerts.pending==u.msg.epoch:
      m.alerts.pending=0
      if not m.bound or m.server!=u.msg.origin or m.username!=u.msg.account:continue
      if u.msg.status==401:
        let failed=m.remember and not forget()
        m.clearAccount()
        m.clearFailed=failed
        m.note="登录已过期，请重新登录"
      else:
        m.alerts.failed=true
        if u.msg.status==200:
          if u.msg.groupsLoaded:m.observeGroups(u.msg.group.rooms)
          try:
            if m.observe(parseJson(u.msg.resource)):m.alerts.due=true
            m.alerts.failed=false
          except CatchableError:discard
      result=true
    elif m.accepts(u.msg.epoch) and m.phase == u.msg.phase:
      m.apply(u.msg)
      result = true
