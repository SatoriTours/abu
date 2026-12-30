## Short-lived, account-scoped tools. No service document goes into the vault.
import std/[json,strutils,unicode,times]
import ./[protocol,services,transport,task_receipt]
export task_receipt
export services

proc viewFor*(op:Operation):Operation =
  case op
  of roleWrite,roleDelete: roleRead
  of memoryAdd,memoryEdit,memoryDelete,memoryMerge,memorySource,autoRead,autoSet: memoryList
  of teamSet,teamStart,teamCancel: teamRead
  of taskAdd,taskCancel: taskRead
  of planPause,planAdd: planRead
  of reminderDraft,planDelete: planList
  of todoSave: todoRead
  of mailStart,mailCancel,mailDisconnect,mailConfirm: mailStatus
  of webStart,webCancel,webResume: webTasks
  of webEnsure,webGrant,webOpen,webClaim,webInput,webRelease,webClose,webScreen: webStatus
  else: op

proc newDesk*(m:var Model) =
  if m.navigationLocked or not m.bound:return
  m.desk=Desk(scoped:true,zone:"Asia/Shanghai")
  m.panel=serviceMenu
  m.note=""

proc backDesk*(m:var Model) =
  if m.phase==business:
    inc m.epoch
    invalidate(m.epoch)
    m.phase=idle
  m.note=""
  m.desk=Desk()
  m.panel=home
  m.selected=""

proc perform*(m:var Model,op:Operation,id="",body:JsonNode=nil,cursor="",receiptRetry=false,receiptCheck=false,planOrigin="") =
  if m.phase!=idle or not m.bound or m.checkFrom!=idle: return
  if m.sessionChoice.temporary and op in {memoryList,memoryAdd,memoryEdit,memoryDelete,memoryMerge,memorySource,autoRead,autoSet,teamRead,teamStart,teamSet}:
    m.note="临时聊天禁用长期记忆和角色交接"
    return
  if m.panel notin {servicesPanel,serviceMenu}: m.newDesk()
  let journal=op==taskAdd and body.opt("sessionId")!=""
  if journal:
    try: m.saveReceipt(body,receiptRetry)
    except CatchableError:
      m.note="无法保存提交记录，或此会话已有待确认任务。请返回任务中心核对"
      return
  m.desk.receiptCheck=receiptCheck or journal
  let view=viewFor(op)
  m.panel=servicesPanel
  m.desk.op=op
  m.desk.id=id
  m.desk.cursor=cursor
  m.desk.failed=false
  m.desk.payload=nil
  m.desk.prompt=""
  m.desk.form=overview
  m.desk.code=""
  m.note=""
  if op==taskRead and m.desk.view==taskList and m.desk.scoped:
    m.desk.taskSession=m.scope.session
  if view!=m.desk.view:
    m.desk.data=nil
    m.desk.view=view
  if op==taskAdd:
    m.desk.taskSession=body.opt("sessionId")
    m.desk.scoped=m.desk.taskSession!=""
  if op in {planAdd,reminderDraft}: m.desk.scoped=true
  if op in {planAdd,reminderDraft}:m.desk.planSession=m.scope.session
  elif op==planRead and planOrigin!="":m.desk.planSession=planOrigin
  elif op in {planList,planHistory}:m.desk.planSession=""
  inc m.epoch
  m.phase=business
  var scope=m.scope
  var scoped=m.desk.scoped
  if op in {taskRead,taskCancel}:
    scoped=m.desk.taskSession!=""
    if scoped:scope.session=m.desk.taskSession
  if op in {planRead,planPause,planDelete} and m.desk.planSession!="":
    scope.session=m.desk.planSession
    scoped=true
  submit Job(phase:business,epoch:m.epoch,scope:scope,server:m.server,username:m.username,
    token:m.token,binding:m.binding,body:(if body==nil:"" else: $body),op:op,before:id,cursor:cursor,
    scoped:scoped,control:(if op==webScreen:m.desk.control else:""))

proc recoverTask*(m:var Model,pending:TaskReceipt,retry=false) =
  if m.phase!=idle or not m.bound: return
  try: require(pending.id != "" and m.readReceipt() == pending)
  except CatchableError:
    m.note="待确认记录已变化，请重新核对"
    return
  if m.panel notin {servicesPanel,serviceMenu}:m.newDesk()
  m.desk.taskSession=m.scope.session
  if retry:
    m.perform(taskAdd,pending.id,%*{"botId":m.scope.bot,"sessionId":m.scope.session,
      "id":pending.id,"content":pending.content},receiptRetry=true)
  else:
    m.perform(taskRead,pending.id,receiptCheck=true)

proc selectIdentity*(m:var Model,row:JsonNode) =
  let id=row.field("id")
  let session=row{"session"}
  let generation=session{"generation"}.getInt
  if m.desk.identity!=id or m.desk.generation!=generation or session{"holder"}.getStr!="manual":
    m.desk.control=""
    m.desk.image=""
    m.desk.text=""
    m.desk.url=""
  m.desk.identity=id
  m.desk.generation=generation
  m.desk.record=row

proc refreshTool*(m:var Model) =
  let d=m.desk
  case d.view
  of taskRead: m.perform(taskRead,d.id,receiptCheck=d.receiptCheck)
  of planRead,mailRead: m.perform(d.view,d.id)
  of webTasks: m.perform(webTasks,d.identity)
  of noOp: m.newDesk()
  else: m.perform(d.view)

proc draftPlan*(m:var Model,kind:string) =
  m.desk.form=planForm
  m.desk.planId=newId()
  m.desk.kind=kind
  m.desk.text=""
  m.desk.zone="Asia/Shanghai"
  m.desk.target=""
  m.desk.frequency=if kind=="web_monitor":"daily" else:"once"
  m.desk.clock=if kind=="web_monitor":"09:00"
    else:(now().utc+initDuration(hours=1)).format("yyyy-MM-dd'T'HH:mm:ss'Z'")
  m.desk.day="1"

proc openReminder*(m:var Model,row:Message) =
  if not validId(row.reminder):return
  m.newDesk()
  m.desk.planId=row.reminder
  m.desk.messageId=row.id
  m.perform(planRead,row.reminder,planOrigin=m.scope.session)

proc planBody*(m:Model):JsonNode =
  let d=m.desk
  require(validId(d.planId) and d.kind in ["reminder","ai_task","web_monitor"] and d.text.runeLen in 1..4000 and not d.text.isSpace)
  require(d.zone.len in 1..128 and d.zone!="Local" and ".." notin d.zone)
  result = %*{"botId":m.scope.bot,"sessionId":m.scope.session,"id":d.planId,
    "content":d.text,"kind":d.kind,"frequency":d.frequency,"timeZone":d.zone}
  if d.kind=="web_monitor":
    require(d.text.runeLen<=webMonitorContentLimit and d.frequency=="daily" and lookupUrl(d.target) and d.target.len<=2048 and
      d.clock.len==5 and d.clock[2]==':' and d.clock[0..1].allCharsInSet(Digits) and
      d.clock[3..4].allCharsInSet(Digits) and parseInt(d.clock[0..1]) in 0..23 and
      parseInt(d.clock[3..4]) in 0..59)
    result["localTime"] = %d.clock
    result["targetUrl"] = %d.target
    result["confirmed"] = %true
  elif d.frequency=="weekly":
    let day=parseInt(d.day)
    require(day in 1..7)
    require(d.clock.len==5 and d.clock[2]==':' and parseInt(d.clock[0..1]) in 0..23 and parseInt(d.clock[3..4]) in 0..59)
    result["weekday"] = %day
    result["localTime"] = %d.clock
  else:
    require(d.frequency=="once" and d.clock.len in [20,25] and d.clock[10]=='T')
    let moment=parse(d.clock,"yyyy-MM-dd'T'HH:mm:sszzz",utc())
    require(moment>now())
    result["runAt"] = %moment.utc.format("yyyy-MM-dd'T'HH:mm:ss'Z'")

proc serviceResult*(m:var Model,u:Update) =
  let op=m.desk.op
  let id=m.desk.id
  if u.status!=200:
    if m.desk.receiptCheck:
      m.desk.failed=true
      m.note="未取得可核实回执，原 ID 和正文仍保留。可查证或手动按原 ID 重试"
      return
    if op==webStatus and u.status==503:
      m.desk=Desk(view:webStatus,data: %*{"enabled":false,"identities":[]})
      m.note="受控浏览器未配置或暂不可用"
      return
    if op==planRead and u.status==404 and m.desk.messageId!="" and id==m.desk.planId:
      m.perform(reminderDraft,"",%*{"id":m.desk.messageId,"botId":m.scope.bot,
        "sessionId":m.scope.session,"timeZone":m.desk.zone})
      return
    m.desk.failed=true
    m.desk.data=nil
    m.desk.oauth=""
    m.desk.image=""
    m.desk.text=""
    if op in {webInput,webScreen,webClaim,webRelease,webClose} and u.status in [403,409]:
      m.desk.control=""
    m.note=case u.status
      of 400:
        if op==taskCancel:"服务器未接受会话范围，未确认取消，请升级服务并刷新"
        else:"参数不符合服务要求，请核对输入"
      of 403: "未获得授权，请核对权限"
      of 404:
        if op==taskCancel: "服务端找不到此任务，未确认取消，请返回列表刷新"
        else: "记录不存在或服务器不支持此功能"
      of 409: "版本或状态已变更，请刷新核对；没有自动覆盖"
      of 419: "待办会话已失效，请重新读取"
      of 503: "服务未配置或暂不可用"
      else: "请求未确认，请刷新核对；未自动重发"
    return
  if op==webScreen:
    m.desk.image=u.image
    return
  let doc=parseJson(u.resource)
  m.desk.text=""
  case op
  of roleRead:
    m.roles=choices(doc)
    m.desk.data=nil
    m.catalogItems=u.list
    for role in doc["bots"]:
      if role.field("id")==m.scope.bot: m.desk.data=role
    require(m.desk.data!=nil and m.desk.data.revision>0)
  of roleWrite:
    for role in m.roles.mitems:
      if role.id==m.scope.bot: role=doc.choice()
    m.desk.data=doc
    m.material.destination=""
    m.note="角色设置已保存"
  of memoryList:
    m.desk.data=doc
    if m.desk.source!="":
      for row in m.page.rows:
        if row.id==m.desk.source:
          m.desk.form=memoryForm
          m.desk.text=row.content
          m.desk.memoryOrigin=row.id
      m.desk.source=""
  of memorySource:
    m.desk.record=doc
    m.desk.form=memorySourceForm
  of memoryAdd,memoryEdit,memoryDelete,memoryMerge,autoSet: m.perform(memoryList)
  of teamRead,teamSet:
    if op==teamRead:m.catalogItems=u.list
    m.desk.data=doc
    if m.desk.source!="" and doc.flag("enabled"):m.desk.form=teamForm
  of teamStart,teamCancel:
    m.desk.source=""
    m.desk.target=""
    m.perform(teamRead)
  of taskRead,taskAdd:
    m.desk.data=doc
    if m.desk.receiptCheck:
      try:
        m.confirmReceipt(doc["task"])
        m.desk.receiptCheck=false
        m.note="已核实任务回执"
      except CatchableError:
        m.desk.failed=true
        m.desk.data=nil
        m.note="任务回执或本机记录未通过核对，未自动重发"
  of planDelete: m.perform(planList)
  of planRead,planAdd,planPause:
    m.desk.planSession=doc["plan"].opt("sessionId")
    m.desk.messageId=""
    m.desk.data=doc
  of reminderDraft:
    let plan=m.desk.planId
    m.draftPlan("reminder")
    m.desk.planId=plan
    m.desk.text=doc.field("content")
    m.desk.frequency=doc.field("frequency")
    m.desk.day= $doc{"weekday"}.getInt(1)
    m.desk.clock=doc.opt(if m.desk.frequency=="once":"runAt" else:"localTime")
    m.desk.data=doc
    m.note="这是草案，核对时间并确认后才生效"
  of mailStart:
    m.desk.oauth=doc.field("authorizationUrl")
    m.desk.data= %*{"state":"authorizing","email":m.desk.address,"attemptId":doc.field("attemptId")}
  of mailCancel,mailDisconnect:
    m.desk=Desk(view:mailStatus,data: %*{"state":"disconnected"})
    if op==mailDisconnect and doc.field("remoteRevocation")=="unknown":
      m.note="已在服务端断开；请到 Google 账号核对远端撤销"
  of mailStatus,mailConfirm:
    m.desk.oauth=""
    m.desk.data=doc
    m.desk.address=doc.opt("email")
  of webStatus:
    m.desk.data=doc
    m.desk.record=nil
    for row in doc["identities"]:
      if row.field("id")==m.desk.identity: m.selectIdentity(row)
    if m.desk.record==nil:
      m.desk.identity=""
      m.desk.control=""
      m.desk.image=""
  of webGrant,webEnsure:
    m.selectIdentity(doc)
    m.perform(webStatus)
  of webOpen,webClaim,webInput:
    m.desk.generation=doc{"generation"}.getInt
    if op!=webInput: m.desk.control=doc.field("token")
    let session=doc.copy()
    if session.hasKey("token"): session.delete("token")
    m.desk.record=m.desk.record.copy()
    m.desk.record["session"]=session
    m.desk.image=""
    m.perform(webScreen,m.desk.identity,cursor= $m.desk.generation)
  of webClose,webRelease:
    m.desk.image=""
    m.desk.control=""
    m.perform(webStatus)
  of webStart,webResume,webCancel:
    if op==webResume:
      m.desk.control=""
      m.desk.image=""
    m.perform(webTasks,m.desk.identity)
  else: m.desk.data=doc

proc prepareAction*(m:var Model,op:Operation,id:string,body:JsonNode,prompt:string,receiptRetry=false) =
  if m.phase!=idle or m.panel!=servicesPanel or m.desk.form==confirmForm: return
  m.desk.confirmReceiptRetry=receiptRetry
  m.desk.confirm=op
  m.desk.key=id
  m.desk.payload=body
  m.desk.prompt=prompt
  m.desk.prior=m.desk.form
  m.desk.form=confirmForm
  m.note=""

proc previous*(m:var Model) =
  if m.phase==business or m.panel==serviceMenu:
    m.backDesk()
    return
  m.note=""
  if m.desk.form==confirmForm:
    m.desk.form=m.desk.prior
    m.desk.payload=nil
    m.desk.confirmReceiptRetry=false
    m.desk.code=""
    return
  if m.desk.form!=overview:
    m.desk.form=overview
    m.desk.text=""
    if m.desk.messageId!="": m.backDesk()
    return
  case m.desk.view
  of taskRead: m.perform(taskList)
  of planRead,planHistory: m.perform(planList)
  of mailRead: m.perform(mailInbox)
  of mailInbox: m.perform(mailStatus)
  of webTasks: m.perform(webStatus)
  else: m.newDesk()

proc todoUpdate*(m:Model,id,text:string,done:bool,remove=false):JsonNode =
  require(m.desk.view==todoRead and not m.desk.failed and m.desk.data.revision<maxRevision)
  var items=newJArray()
  var found=false
  for row in m.desk.data["items"]:
    if row.field("id")==id:
      found=true
      if not remove: items.add %*{"id":id,"text":text,"done":done}
    else: items.add row
  if id=="" and not remove: items.add %*{"id":newId(),"text":text,"done":false}
  else: require(found)
  checkTodo(items)
  %*{"mutationId":newId(),"baseRevision":m.desk.data.revision,"items":items}

proc teamBody*(m:Model):JsonNode =
  let d=m.desk
  require(d.view==teamRead and d.data.flag("enabled") and d.text.runeLen in 1..1600 and not d.text.isSpace)
  result= %*{"botId":m.scope.bot,"sessionId":m.scope.session,"id":newId(),"revision":d.data.revision,"task":d.text}
  if d.target=="" and d.source=="":return
  require(d.target!=m.scope.bot and validId(d.target) and d.source.len in 1..128)
  var selected=false
  for row in m.page.rows:
    if row.id==d.source: selected=true
  require(selected)
  for role in m.roles:
    if role.id==d.target:
      for option in m.catalogItems:
        if option.id==role.modelId and not option.destination.isSpace and option.destination!="":
          result["targetBotId"]= %role.id
          result["targetModelId"]= %role.modelId
          result["targetDestinationId"]= %option.destination
          result["sourceMessageId"]= %d.source
          return
  require(false)

proc webBody*(d:Desk):JsonNode =
  %*{"generation":d.generation,"token":d.control}

proc sendInput*(m:var Model,action:string,value="",x=0,y=0) =
  let d=m.desk
  if m.phase!=idle or m.panel!=servicesPanel or d.view!=webStatus or d.form!=overview or
      d.control=="" or d.generation<1 or d.image=="": return
  var body=d.webBody()
  body["action"]= %action
  case action
  of "navigate":
    if not value.startsWith("https://") or value.len>2048:
      m.note="请输入 HTTPS 地址"
      return
    body["url"]= %value
  of "tap":
    if x notin 0..<720 or y notin 0..<1280: return
    body["x"]= %x
    body["y"]= %y
  of "scroll": body["dy"]= %(if value=="up": -520 else: 520)
  of "type":
    if value.len notin 1..2000:
      m.note="受控输入需要 1–2000 字节"
      return
    body["text"]= %value
  of "key":
    if value notin ["Enter","Backspace","Tab"]:return
    body["key"]= %value
  of "back","reload": discard
  else:return
  m.desk.text=""
  m.desk.image=""
  m.perform(webInput,d.identity,body)

proc focusRefresh*(m:var Model) =
  if m.token!="" and m.phase==idle and m.panel==servicesPanel and m.desk.form==overview and
     m.desk.view in {taskList,taskRead,planList,planHistory,planRead,teamRead,webStatus,mailStatus} and
     m.desk.cursor=="" and m.desk.code=="" and m.desk.text=="" and m.desk.oauth=="":
    m.refreshTool()

proc fromMessage*(m:var Model,op:Operation,msg:Message) =
  if m.phase!=idle or m.navigationLocked or msg.documentId != "" or m.sessionChoice.temporary or
      op==memoryList and (msg.usesSource or msg.quote!="" or msg.material!="" or msg.forwarded):return
  m.newDesk()
  m.desk.source=msg.id
  m.perform(op)
