## State transitions run on the UI thread. A job is never retried implicitly.
import std/[json, strutils, unicode, monotimes, times]
import ./[protocol, transport, vault, features, alerts]
export startClient, closeClient

proc request(m: var Model, phase: Phase, body = "", before = "", area=thisChat, target=Hit()) =
  if phase!=signingIn and not m.bound:
    m.clearAccount()
    m.note="登录身份已变化，请重新登录"
    return
  inc m.epoch
  m.phase = phase
  submit Job(phase:phase, epoch:m.epoch, scope:m.scope, server:m.server,
    username:m.username, binding:m.binding, token:m.token, body:body, before:before, area:area, target:target,
    documentTurn:(if phase == posting: m.documentPost.id
      elif phase == streaming and m.page.rows.len > 0: m.page.rows[^1].documentId else: ""))

proc login*(m: var Model) =
  if m.phase != idle or m.token != "": return
  let password = m.password
  m.password = ""
  inc m.reset
  m.note = ""
  try:
    m.server = origin(m.server, defined(abuLoopback))
  except ValueError:
    m.note = when defined(abuLoopback): "测试版仅允许 127.0.0.1"
             else: "请填写完整 HTTPS 地址，不含路径"
    return
  m.username = strutils.strip(m.username).toLowerAscii
  if m.username.len notin 3..32 or not m.username.allCharsInSet({'a'..'z','_','-'} + Digits) or
      password.len notin 8..128:
    m.note = "账号需 3–32 位，密码需 8–128 字节"
    return
  m.request(signingIn, $(%*{"username":m.username, "password":password}))

proc resumeLogin*(m:var Model) =
  if m.token == "" or m.phase != idle: return
  try: m.server = origin(m.server,defined(abuLoopback))
  except ValueError:
    m.clearAccount()
    return
  m.ready = false
  m.request(restoring)

proc logout*(m: var Model) =
  if m.token == "": return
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
  m.older = before != ""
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

proc newRole*(m: var Model) =
  if m.navigationLocked or m.phase != idle or m.token == "": return
  let name = unicode.strip(m.roleName)
  if name.runeLen notin 1..40 or m.instructions.runeLen > 4000:
    m.note = "名称需 1–40 字，角色设定最多 4000 字"
    return
  m.request(creatingRole, $(%*{"id":newId(),"name":name,
    "instructions":m.instructions,"avatar":"leaf"}))

proc fetchModels*(m:var Model) =
  if m.phase == idle and m.token != "":
    m.note = ""
    m.request(loadingModels)

proc newChat*(m:var Model,modelId="",source="") =
  if m.navigationLocked or m.phase != idle or m.sessions.len == 0 or m.token == "": return
  if m.sessions.len >= 50:
    m.note = "每个角色最多 50 个会话"
    return
  m.selectChat(m.scope.bot,newId())
  var body = %*{"botId":m.scope.bot,"id":m.scope.session}
  if source != "":
    body["modelSource"] = %source
    body["modelId"] = %modelId
  m.request(creating,$body)

proc setModel*(m:var Model,id:string) =
  if m.phase != idle or m.token == "": return
  m.request(changingModel,$(%*{"botId":m.scope.bot,"modelId":id,
    "modelSource":(if id == "": "default" else: "selected")}))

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

proc cancelSearch*(m:var Model) =
  if m.phase in {searching,locating}:
    inc m.epoch
    invalidate(m.epoch)
    m.phase = idle
  m.hits = @[]
  m.partial = false

proc jump*(m:var Model,hit:Hit) =
  if m.navigationLocked or m.phase != idle or not m.bound: return
  if hit.epoch!=m.epoch or hit notin m.hits: return
  m.note = ""
  m.request(locating,target=hit)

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

proc replyBody(m:Model):JsonNode =
  let s = m.scope
  %*{"botId":s.bot,"sessionId":s.session,"messageId":s.message,"runId":s.run}

proc stopReply*(m:var Model) =
  if m.phase == streaming:
    m.request(stopping,$m.replyBody())
  elif m.phase in {idle,recovering} and m.running:
    let row = m.page.rows[^1]
    if not validId(row.run):
      m.note = "缺少运行标识，请刷新核对"
      return
    m.scope.message = row.id
    m.scope.run = row.run
    m.request(stopping,$m.replyBody())

proc showLatest*(m:var Model) =
  if m.phase != idle or not m.bound or not m.ready or m.checkFrom != idle or m.panel != home: return
  if m.older: m.loadPage()
  else:
    m.documentReceiptHold = false
    inc m.tail

proc canSend*(m:Model):bool =
  m.phase == idle and m.checkFrom == idle and m.ready and m.page.configured and
    not m.older and not m.running and m.token != "" and m.panel != documentsPanel

include document_client

proc retryReply*(m:var Model, expected="") =
  if not m.canSend or m.page.rows.len == 0: return
  let last = m.page.rows[^1]
  if last.reminder!="" or (expected != "" and expected != last.id):return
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
  m.page.rows[^1].status = "running"
  m.note = ""
  inc m.tail
  m.request(streaming,$body)

proc editLatest*(m:var Model,text:string) =
  if not m.canSend or m.page.rows.len == 0: return
  let id = m.page.rows[^1].id
  if m.page.rows[^1].documentId != "":
    m.note = "文档消息不能原地编辑，请重新预览并作为新消息发送"
    return
  if not validId(id) or (m.editId != "" and id != m.editId) or text.runeLen notin 1..4000 or text.isSpace:
    m.note = "无法编辑，请核对最新消息与正文长度"
    return
  m.scope.message = id
  m.scope.run = newId()
  m.request(editing,$(%*{"botId":m.scope.bot,"sessionId":m.scope.session,"content":text}))

proc remind*(m:var Model)

proc sendMessage*(m:var Model,confirmed=false) =
  if m.panel == documentsPanel: return
  if m.reminderIntent:
    m.remind()
    return
  if not m.canSend: return
  if m.draft.len == 0 or m.draft.isSpace or m.draft.runeLen > 4000:
    m.note = "请输入 1–4000 字的消息"
    return
  if m.material.name != "" and m.material.destination == "":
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
  if m.quote != "": body["quoteId"] = %m.quote
  if m.material.name != "":
    try: body["material"] = m.material.wire(m.activeModel)
    except ValueError:
      m.material.destination = ""
      m.panel = attachment
      m.note = "材料或模型目标已变化，请重新预览"
      return
  m.panel = home
  m.documentReceiptHold = false
  m.request(posting, $body)

proc remind*(m:var Model) =
  if m.phase!=idle or m.panel == documentsPanel or not m.ready or m.older or m.checkFrom!=idle or m.running or
     m.token=="" or m.material.name!="" or m.quote!="" or m.draft.isSpace or m.draft.runeLen notin 1..4000:
    m.note="请输入纯文字提醒内容，不能附带材料或引用"
    return
  m.scope.message=newId()
  m.scope.run=""
  m.panel=home
  m.request(posting,$(%*{"botId":m.scope.bot,"sessionId":m.scope.session,
    "id":m.scope.message,"content":m.draft,"reminder":true}))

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
      if (if m.documentPost.id != "": row.content != m.documentPost.content or row.documentId != m.documentPost.id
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

proc apply(m: var Model, u: Update) =
  if m.phase!=signingOut and ((m.phase!=signingIn and not m.bound) or
      (u.delta=="" and (m.server!=u.origin or m.username!=u.account))):
    m.clearAccount()
    m.note="身份核对未通过，请重新登录"
    return
  if u.delta.len > 0:
    m.page.rows[^1].reply.add u.delta
    return
  let phase = m.phase
  m.phase = idle
  if phase == signingOut:
    m.note = if u.status in [200,401]: "已注销" else: "已退出本机，服务端注销未确认"
    return
  if u.status == 401:
    let failed = m.remember and phase != signingIn and not forget()
    m.clearAccount()
    m.clearFailed = failed
    m.note = if phase == signingIn: "账号或密码不正确" else: "登录已过期，请重新登录"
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
      let documentReply = phase == streaming and m.page.rows.len > 0 and m.page.rows[^1].documentId != ""
      if documentReply and u.status in [400,404,405,409,422,429,501]:
        m.reconcile(phase,documentFeedback(u.status,u.code,docPreview) & "；未自动重试")
      else: m.reconcile(phase, "请求中断，请核对历史；未自动重发")
    of checking: m.note = "无法核对历史，请刷新后再发送"
    of signingIn: m.note = "无法登录，请检查服务器地址、证书和账号"
    of rendering:
      m.note="无法转换：请检查本地文件、页码或大小。超时可重试或改用单页图片"
    of locating, searching:
      m.cancelSearch()
      m.note = "搜索或定位失败，请重新搜索"
    of changingModel: m.note = "模型已锁定或不可用，请用此模型新建对话"
    of loadingModels: m.note = "无法读取模型目录，请重试"
    of editing,renaming,deleting,clearing,removing: m.note = "修改未确认，请刷新核对"
    of recovering:
      m.note = "无法恢复回复，请手动刷新"
      m.recoveries = 100
    of restoring:
      m.clearAccount()
      m.note = "无法恢复登录，请重新登录"
    of creatingRole: m.note = "新建角色未确认，请重新登录核对"
    of creating:
      m.selectChat(m.scope.bot,"default")
      m.note = "新建未确认，请刷新"
      m.sessions = @[]
    else: m.note = "读取失败，请刷新"
    return
  case phase
  of signingIn,restoring:
    m.bindVerified(u.token)
    if m.server notin m.servers:
      m.servers.insert(m.server,0)
      if m.servers.len > 8: m.servers.setLen(8)
    if phase == signingIn and m.remember and not save(m):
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
      m.material = Material()
      m.loadPage()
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
  of searching:
    m.hits = u.hits
    m.partial = u.partial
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
      m.older=u.target.before!=""
    m.page = u.page
    m.ready = true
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
    if not m.page.configured and m.note=="": m.note = "当前会话未配置模型"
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
    m.request(streaming, $body)
  of streaming:
    if m.page.rows[^1].content != u.message.content or m.page.rows[^1].documentId != u.message.documentId:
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
  retry:MonoTime
  failures:int

proc pauseChat*(f:var ChatFollower) =
  if f.pending:
    inc f.serial
    cancelWatch(f.serial)
  f=ChatFollower(serial:f.serial)

proc chatDue*(f:ChatFollower,active,tail:bool):bool =
  if not active:return f.binding!=Binding()
  if f.pending:return watchWaiting() or (tail and not f.reading)
  getMonoTime()>=f.retry

proc tickChat*(f:var ChatFollower,m:var Model,foreground,atTail:bool):bool =
  # This is a separate request lane: it never changes phase, epoch, composer
  # reset or the Leaf jump-to-tail serial. UI commands always take priority.
  if not foreground or not m.bound or not m.ready or m.syncDisabled or
      m.phase!=idle or m.checkFrom!=idle or m.editingRole or m.panel notin {home,historyPanel}:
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
          try:
            if m.observe(parseJson(u.msg.resource)):m.alerts.due=true
            m.alerts.failed=false
          except CatchableError:discard
      result=true
    elif m.accepts(u.msg.epoch) and m.phase == u.msg.phase:
      m.apply(u.msg)
      result = true
