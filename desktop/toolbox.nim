# Included in abu.nim. Callback arguments capture one immutable row, never a loop index.
import std/times
type Cards = seq[Node]

proc caption(op:Operation):string =
  case op
  of roleRead:"角色设置"
  of memoryList:"角色记忆"
  of teamRead:"会话协作"
  of taskList,taskRead:"任务中心"
  of planList,planRead,planHistory:"定时任务与提醒"
  of mailStatus,mailInbox,mailRead:"Gmail · 只读"
  of webStatus,webTasks:"受控浏览器"
  of todoRead:"小程序 · 个人待办"
  else:"工作区工具"

proc describe(status:string):string =
  case status
  of "running":"运行中"
  of "queued":"已排队"
  of "completed":"已完成"
  of "cancelled":"已取消"
  of "failed":"执行失败"
  of "interrupted":"已中断"
  of "active":"已启用"
  of "paused":"已暂停"
  of "finished":"已结束"
  of "waiting_handover":"等待人工接管"
  else:"状态待核对"

proc hint(c:var Cards,label:string) =
  c.add text(label,key="label-" & $c.len,variant="secondary",styles=style({"width":"full"}))

proc button(c:var Cards,title:string,click:Callback,off=false) =
  c.add leaf.button(title,key="action-" & $c.len,onClick=click,variant="secondary",styles=wide,disabled=off)

proc show(c:var Cards,s:Store,content:string,h=108) =
  if content!="": c.add docNode(Reading(view:DocumentView(text:newlineText(content))),s,"read-" & $c.len,float(h))

proc linkTo(s:Store,op:Operation,id="",cursor=""):Callback =
  action(s): model.perform(op,id,cursor=cursor)

proc confirm(s:Store,op:Operation,id:string,body:JsonNode,explanation:string):Callback =
  action(s): model.prepareAction(op,id,body,explanation)

proc chooseValue(s:Store,field,value:string):Callback =
  action(s):
    case field
    of "target":model.desk.target=value
    of "source":model.desk.source=value
    of "face":model.desk.face=value
    of "model":model.desk.model=value
    else:discard

proc editor(c:var Cards,m:Model,s:Store,max:int,lines=112) =
  c.add ui.textarea(m.desk.text,key="body",height=lines.float,
    onChange=action(s,(model.desk.text=e.value)))
  c.hint($m.desk.text.runeLen & " / " & $max)

proc options(c:var Cards,children:seq[Node]) =
  c.add row(children,key="row-" & $c.len,styles=line)

proc roleCards(c:var Cards,m:Model,s:Store) =
  let d=m.desk
  let role=d.data
  let id=m.scope.bot
  if d.form==shareRoleForm:
    c.hint("将复制「" & role.field("name") & "」的名称、头像、角色设定和模型。请只分享给你信任的人。")
    let copyRole = action(s):
      if not model.bound or model.phase != idle or model.desk.view != roleRead or
          model.desk.form != shareRoleForm or model.desk.data == nil: return
      try:
        require(model.desk.data.field("id") == model.scope.bot)
        model.toastCopy(shareText(botShare(model.desk.data)))
        model.desk.form=overview
      except CatchableError:
        model.note="无法生成有效的角色分享文本"
    c.button("复制角色",copyRole)
    let invite=action(s):
      if model.bound and model.desk.view==roleRead and model.desk.form==shareRoleForm:
        model.openGroups(role.field("id"),role.field("name") & " 群聊")
    c.button("邀请群聊",invite)
    c.button("取消",action(s,model.previous()))
    return
  if d.form!=roleForm:
    c.hint("名称：" & role.field("name") & "  ·  版本 " & $role.revision)
    c.hint("模型：" & (if role.opt("modelId")=="":"服务默认" else:role.opt("modelId")))
    c.show(s,role.field("instructions"))
    let startEdit=action(s):
      model.desk.form=roleForm
      model.desk.title=role.field("name")
      model.desk.text=role.field("instructions")
      model.desk.face=role.field("avatar")
      model.desk.model=role.opt("modelId")
    c.button("编辑资料、头像与模型",startEdit)
    c.button("分享",action(s,(model.desk.form=shareRoleForm;model.note="")))
    c.button("管理记忆",linkTo(s,memoryList))
    if id!="abu":
      c.button("删除此角色…",confirm(s,roleDelete,id,nil,
        "永久删除角色、对话、记忆及关联数据，不能撤销。"))
    return
  c.add ui.input(d.title,key="role-name",placeholder="角色名称",onChange=action(s,(model.desk.title=e.value)))
  c.hint("角色设定")
  c.editor(m,s,4000)
  var faces:seq[Node]
  for face in ["fluff","leaf","flame","wave"]:
    faces.add portrait(Choice(label:face,face:face),"face-" & face)
    faces.add tool((if d.face==face:"✓" else:"选"),face,chooseValue(s,"face",face))
  c.options(faces)
  c.hint("更换角色模型影响后续使用此角色模型的对话。")
  for option in m.catalogItems:
    c.button((if option.id==d.model:"✓ " else:"") & option.label.short(32),chooseValue(s,"model",option.id))
  let saveRole=action(s):
    let v=model.desk
    let name=unicode.strip(v.title)
    if name.runeLen notin 1..40 or v.text.runeLen>4000: model.note="核对名称与设定长度"
    else:
      var body= %*{"name":name,"instructions":v.text,"avatar":v.face,"revision":v.data.revision}
      if v.model!="":body["modelId"]= %v.model
      model.prepareAction(roleWrite,id,body,"保存角色设定与模型？")
  c.button("保存修改",saveRole)

proc editMemory(s:Store,record:JsonNode=nil,source=""):Callback =
  action(s):
    model.desk.form=memoryForm
    model.desk.record=record
    model.desk.text=if record==nil:source else:record.field("text")
    model.desk.shared=record!=nil and record.flag("shared")
    model.desk.memoryOrigin=""
    model.desk.memoryCategory=if record==nil:"" else:record.opt("category")
    model.desk.memoryTags=if record==nil:"" else:record{"tags"}.getElems().mapIt(it.getStr()).join("、")
    let expiry=if record==nil:0'i64 else:record{"expiresAt"}.getBiggestInt()
    model.desk.memoryExpiry=if expiry==0:"" else:fromUnix(expiry).utc.format("yyyy-MM-dd")

proc memoryCards(c:var Cards,m:Model,s:Store) =
  let d=m.desk
  let bot=m.scope.bot
  if d.form==memorySourceForm:
    c.hint("原消息 · " & d.record.opt("createdAt"))
    c.show(s,d.record.opt("content"),100)
    if d.record.opt("reply")!="":c.show(s,d.record.opt("reply"),100)
    c.button("返回记忆",action(s,(model.desk.form=overview)))
    return
  if d.form==memoryMergeForm:
    c.hint("选择合入的记忆，编辑合并正文。共享和有效期取较严格的一方。")
    for item in d.data["memories"]:
      let source=item
      if source.opt("id")!=d.record.opt("id"):
        c.button((if source.opt("id")==d.target:"✓ " else:"") & source.opt("text").short(45),
          action(s,(model.desk.target=source.opt("id"))))
    c.editor(m,s,512)
    let merge=action(s):
      let current=model.desk
      for item in current.data["memories"]:
        if item.opt("id")==current.target:
          model.prepareAction(memoryMerge,current.record.opt("id"),%*{"botId":model.scope.bot,
            "sessionId":model.scope.session,"sourceId":current.target,"text":current.text,
            "revision":current.record.revision,"sourceRevision":item.revision},"确认合并并移除来源记忆？")
    c.button("核对合并",merge,d.target=="" or d.text.isSpace)
    return
  if d.form==memoryForm:
    c.hint("仅此角色拥有。共享允许同账号其他角色在普通回复中使用。")
    c.editor(m,s,512)
    c.add ui.field(@[ui.label("分类",key="label"),ui.input(d.memoryCategory,key="value",
      onChange=action(s,(model.desk.memoryCategory=e.value)))],key="memory-category")
    c.add ui.field(@[ui.label("标签，以顿号分隔",key="label"),ui.input(d.memoryTags,key="value",
      onChange=action(s,(model.desk.memoryTags=e.value)))],key="memory-tags")
    c.add ui.field(@[ui.label("UTC 到期日 YYYY-MM-DD，空为长期",key="label"),ui.input(d.memoryExpiry,key="value",
      onChange=action(s,(model.desk.memoryExpiry=e.value)))],key="memory-expiry")
    if d.record!=nil:
      c.button((if d.shared:"✓ 已共享 · 改为私有" else:"私有 · 允许共享"),
        action(s,(model.desk.shared=not model.desk.shared)))
    let saveMemory=action(s):
      let v=model.desk
      if v.text.isSpace or v.text.runeLen notin 1..512: model.note="请输入 1–512 字"
      else:
        try:
          let expiry=if v.memoryExpiry=="":0'i64 else:parse(v.memoryExpiry,"yyyy-MM-dd",utc()).toTime.toUnix()
          let tags=v.memoryTags.split("、").mapIt(strutils.strip(it)).filterIt(it!="")
          var body= %*{"botId":bot,"sessionId":model.scope.session,"text":v.text,
            "category":v.memoryCategory,"tags":tags,"expiresAt":expiry}
          if v.record==nil:
            let id=newId()
            body["id"] = %id
            if v.memoryOrigin!="":body["sourceMessageId"] = %v.memoryOrigin
            model.prepareAction(memoryAdd,id,body,"新建私有记忆：\n" & v.text)
          else:
            body["revision"] = %v.record.revision
            body["shared"] = %v.shared
            model.prepareAction(memoryEdit,v.record.field("id"),body,"保存并保留所选共享范围？")
        except ValueError: model.note="请填写有效的 UTC 到期日"
    c.button("保存记忆",saveMemory)
    return
  let state=d.data["auto"]
  let enable=not state.flag("enabled")
  c.button((if enable:"开启自动记忆…" else:"关闭自动记忆…"),confirm(s,autoSet,"",
    %*{"botId":bot,"enabled":enable,"revision":state.revision},
    (if enable:"仅在成功回复后提炼少量明确的低敏偏好，可能额外调用一次模型，默认私有，不回溯。"
     else:"停止提炼，不删除已有记忆。")))
  c.button("新增私有记忆",editMemory(s),state.flag("atCapacity"))
  if d.data["memories"].len==0:c.hint("此角色还没有记忆")
  c.add ui.field(@[ui.label("搜索正文、分类或标签",key="label"),ui.input(d.memorySearch,key="value",
    onChange=action(s,(model.desk.memorySearch=e.value)))],key="memory-search")
  let filter=unicode.toLower(unicode.strip(d.memorySearch))
  for item in d.data["memories"]:
    let tags=item{"tags"}.getElems().mapIt(it.getStr()).join("、")
    if filter!="" and filter notin unicode.toLower(item.opt("text") & "\n" & item.opt("category") & "\n" & tags):continue
    if item.opt("category")!="":c.hint(item.opt("category"))
    if tags!="":c.hint(tags)
    if item{"conflicts"}.getElems().len>0:c.hint("分类或内容可能有冲突，请核对。")
    let expiry=item{"expiresAt"}.getBiggestInt()
    if expiry!=0:c.hint("到期 UTC " & fromUnix(expiry).utc.format("yyyy-MM-dd") &
      (if expiry<=getTime().toUnix():" · 已过期" else:""))
    c.hint((if item.flag("shared"):"共享" else:"私有") & (if item.opt("source")=="automatic":" · 自动提炼" else:" · 手动"))
    c.show(s,item.field("text"),70)
    let row=item
    if row.opt("sourceMessage")!="":c.button("核对来源",linkTo(s,memorySource,row.opt("id")))
    if d.data["memories"].len>1:c.button("选择合并…",action(s,(
      model.desk.record=row;model.desk.form=memoryMergeForm;model.desk.text=row.opt("text");model.desk.target="")))
    c.options(@[tool("编辑与共享","edit",editMemory(s,item)),tool("删除…","del",confirm(s,memoryDelete,
      item.field("id"),%*{"botId":bot,"sessionId":m.scope.session,"revision":item.revision},"删除此记忆？\n" & item.field("text")))])

proc teamCards(c:var Cards,m:Model,s:Store) =
  let d=m.desk
  let bot=m.scope.bot
  let sid=m.scope.session
  let j=d.data
  if d.form==teamForm:
    c.hint("本次指令。不选择材料和目标时由模型自动分派。")
    c.editor(m,s,1600)
    c.hint("定向协作须同时选一轮材料和接收角色。")
    c.button("清除选择 · 自动分派",action(s,(model.desk.target="";model.desk.source="")))
    for role in m.roles:
      if role.id!=bot:c.button((if d.target==role.id:"✓ " else:"") & role.label.short(20),chooseValue(s,"target",role.id))
    for i in countdown(m.page.rows.high,0):
      let msg=m.page.rows[i]
      c.button((if d.source==msg.id:"✓ " else:"") & msg.content.short(28) &
        (if msg.material=="":"" else:" · 附件"),chooseValue(s,"source",msg.id))
    let preview=action(s):
      let v=model.desk
      try:
        let body=model.teamBody()
        var why="自动分派，最多三跳，不附带普通聊天记录。"
        if v.target!="":
          why="接收者：" & model.roles.label(v.target) & " · 模型：" &
            (if body.opt("targetModelId")=="":"默认" else:body.opt("targetModelId")) &
            "\n目的地：" & body.field("targetDestinationId")
          for msg in model.page.rows:
            if msg.id==v.source:
              why.add "\n将提供以下问题、可用的完整回复及所附材料 " & msg.material & "：\n" & msg.content & "\n" & msg.reply
        model.prepareAction(teamStart,body.field("id"),body,why & "\n指令：" & v.text & "\n将请求模型，可能计费。")
      except ValueError: model.note="请核对材料、指令长度、接收角色及模型目标"
    c.button("预览协作请求",preview)
    return
  let enable=not j.flag("enabled")
  c.button((if enable:"为本会话开启协作…" else:"关闭协作…"),confirm(s,teamSet,"",
    %*{"botId":bot,"sessionId":sid,"revision":j.revision,"enabled":enable},
    (if enable:"仅允许此会话显式发起协作；不会立即请求模型。" else:"关闭授权会取消此会话仍在进行的协作。")))
  if not enable:
    c.button("发起协作",action(s,(model.desk.form=teamForm;model.desk.text="";model.desk.target="";model.desk.source="")))
  let runs=j["runs"]
  for i in countdown(runs.len-1,0):
    let r=runs[i]
    c.hint(describe(r.field("status")) & " · " & r.field("task").short(50))
    for step in r["steps"]:
      c.hint("→ " & m.roles.label(step.field("toBotId")) & " · " & step.field("instruction").short(80))
    if r.field("status")=="running":
      c.button("取消协作…",confirm(s,teamCancel,r.field("id"),%*{"botId":bot,"sessionId":sid},"停止此协作？"))
    if r.opt("result")!="":c.show(s,r.field("result"),154)
  if runs.len==32:c.button("更早协作",linkTo(s,teamRead,cursor=runs[0].field("id")))

proc backTo(s:Store,sid:string):Callback =
  action(s):
    model.backDesk()
    if sid==model.scope.session: model.refresh()
    elif validId(sid):model.choose(model.scope.bot,sid)

proc openTask(s:Store,id,session:string):Callback =
  action(s):
    model.desk.taskSession=session
    model.perform(taskRead,id)

proc openPlan(s:Store,id,origin:string):Callback =
  action(s):
    model.desk.planSession=origin
    model.perform(planRead,id,planOrigin=origin)

proc taskCreate(s:Store,content:string):Callback =
  action(s):
    model.desk.text=content
    model.desk.form=taskForm

proc toggleFrequency(s:Store):Callback =
  action(s):
    if model.desk.frequency=="once":
      model.desk.frequency="weekly"
      model.desk.clock="09:00"
    else:
      model.desk.frequency="once"
      model.desk.clock=""

proc previewPlan(s:Store):Callback =
  action(s):
    if model.desk.kind=="web_monitor" and
        (model.desk.text.isSpace or model.desk.text.runeLen>webMonitorContentLimit):
      model.note="请输入 1–" & $webMonitorContentLimit & " 字的监控范围"
    else:
      try:
        let body=model.planBody()
        let v=model.desk
        let info=case v.frequency
          of "once":v.clock
          of "daily":"每日 " & v.clock
          else:"每周 " & v.day & " · " & v.clock
        let note=case v.kind
          of "reminder":"确认创建提醒？"
          of "web_monitor":"确认每日匿名检查此网址？公开正文变化时可调用服务默认模型并产生费用。\n" & v.target
          else:"确认定时调用模型？可能产生费用。"
        model.prepareAction(planAdd,v.planId,body,note & "\n" & info & " · " & v.zone & "\n" & v.text)
      except CatchableError:model.note="请核对正文、时区和未来执行时间"

proc scheduleCards(c:var Cards,m:Model,s:Store) =
  let d=m.desk
  let j=d.data
  let op=d.view
  let bot=m.scope.bot
  let sid=m.scope.session
  if d.form==taskForm:
    c.hint("新任务在后台运行，结果返回当前会话。")
    c.editor(m,s,4000)
    let preview=action(s):
      let t=model.desk.text
      if t.isSpace or t.runeLen notin 1..4000:model.note="请输入 1–4000 字"
      else:
        let id=newId()
        model.prepareAction(taskAdd,id,%*{"botId":bot,"sessionId":sid,"id":id,"content":t},
          "将调用模型，可能产生费用。\n" & t)
    c.button("核对新任务",preview)
    return
  if d.form==planForm:
    let monitor=d.kind=="web_monitor"
    let heading=case d.kind
      of "reminder":"提醒内容 · 不调用模型"
      of "web_monitor":"监控范围 · 仅检测到变化时调用模型"
      else:"定时任务 · 每次执行可能产生模型费用"
    c.hint(heading)
    c.editor(m,s,(if monitor:webMonitorContentLimit else:4000),88)
    if monitor:
      c.hint("每日检查一个固定公开 HTTPS 目标，连续三次失败后暂停。")
      c.add ui.input(d.target,key="monitor-target",placeholder="监控网址",onChange=action(s,(model.desk.target=e.value)))
      c.hint("当地执行时间 HH:mm")
    else:
      c.button((if d.frequency=="once":"一次 · 切换为每周" else:"每周 · 切换为一次"),toggleFrequency(s))
    if d.frequency=="weekly":
      c.hint("星期几（1–7，周一为 1）和当地时间 HH:mm")
      c.add ui.input(d.day,key="weekday",placeholder="星期几",onChange=action(s,(model.desk.day=e.value)))
    elif d.frequency=="once":c.hint("含时差的具体时刻，例如 2030-01-01T09:00:00+08:00，Z 表示 UTC")
    c.add ui.input(d.clock,key="clock-" & d.frequency,placeholder="执行时刻",onChange=action(s,(model.desk.clock=e.value)))
    c.hint(if monitor:"时区名称（每日按所选时区的当地时间检查）"
      elif d.frequency=="weekly":"时区名称（每周按当地时间执行）"
      else:"时区名称")
    c.add ui.input(d.zone,key="zone",placeholder="Asia/Shanghai",onChange=action(s,(model.desk.zone=e.value)))
    c.button("预览并核对",previewPlan(s))
    return
  if op in {taskRead,planRead}:
    let item=j[if op==taskRead:"task" else:"plan"]
    let id=item.field("id")
    let status=item.field("status")
    let origin=item.opt("sessionId")
    c.hint(describe(status) & " · " & (if origin=="":"未关联会话" else:m.sessions.label(origin)))
    if j{"fromList"}.getBool:c.hint("详情接口未找到，当前显示会话列表中的记录。")
    c.show(s,item.field("content"))
    if op==taskRead:
      if item.opt("result")!="":c.show(s,item.field("result"),186)
      if status in ["queued","running"]:
        c.button("取消任务…",confirm(s,taskCancel,id,nil,"请求停止此任务？已完成的结果不会撤回。"))
      elif status in ["failed","cancelled","interrupted"] and not item{"webMonitor"}.getBool:
        c.button("在当前会话重新创建…",taskCreate(s,item.field("content")))
    else:
      if item.opt("kind")=="web_monitor":c.hint("监控目标 · " & item.field("targetUrl"))
      let whenText=if item.field("frequency")=="once":item.opt("runAt")
        elif item.field("frequency")=="weekly":"每周 " & $item{"weekday"}.getInt & " · " & item.opt("localTime")
        else:"每日 " & item.opt("localTime")
      c.hint(whenText & " · " & item.opt("timeZone") & "\n下次：" & item.opt("nextAt") &
        "  最近：" & item.opt("lastAt") & " " & item.opt("lastStatus"))
      if item.opt("lastTaskId")!="":c.button("查看最近任务结果",openTask(s,item.field("lastTaskId"),origin))
      if status!="finished":
        let paused=status=="active"
        let caption=if paused:"暂停" else:"恢复"
        c.button(caption & "…",confirm(s,planPause,id,%*{"paused":paused},caption & "此计划？"))
      c.button("删除计划…",confirm(s,planDelete,id,nil,"删除后不再执行，不能撤销。"))
    if origin!="":c.button("回到来源会话并刷新",backTo(s,origin))
    return
  c.options(@[tool("任务","tasks",linkTo(s,taskList)),tool("计划","plans",linkTo(s,planList)),
    tool("历史计划","history",linkTo(s,planHistory)),
    tool((if d.scoped:"范围：当前会话" else:"范围：整个角色"),"scope",action(s,(model.desk.scoped=not model.desk.scoped;model.perform(op))))])
  if op==taskList:
    c.button("创建后台任务",taskCreate(s,""),not j{"modelConfigured"}.getBool or not j{"storageAvailable"}.getBool)
    if not j{"modelConfigured"}.getBool:c.hint("服务端未配置模型")
    if not j{"storageAvailable"}.getBool:c.hint("任务存储暂不可用")
  elif op==planList:
    c.options(@[tool("新建提醒","reminder",action(s,model.draftPlan("reminder"))),
      tool("新建定时任务","plan",action(s,model.draftPlan("ai_task")))])
    c.button("新建每日网页监控…",action(s,model.draftPlan("web_monitor")))
  let rows=j[if op==taskList:"tasks" else:"plans"]
  if rows.len==0:c.hint("当前范围暂无记录")
  for item in rows:
    let kind=case item.opt("kind")
      of "reminder":"提醒 · "
      of "web_monitor":"监测 · "
      of "ai_task":"定时 · "
      else:""
    let id=item.field("id")
    let origin=item.opt("sessionId")
    let prefix=if d.scoped:"" elif origin=="":"旧任务 · " else:m.sessions.label(origin).short(12) & " · "
    c.button(prefix & kind & describe(item.field("status")) & "  " & item.field("content").short(27),
      (if op==taskList:openTask(s,id,origin) else:openPlan(s,id,origin)))
  if j.opt("nextBefore")!="":c.button("更早",linkTo(s,op,cursor=j.field("nextBefore")))

proc todoEdit(s:Store,item:JsonNode=nil):Callback =
  action(s):
    model.desk.form=todoForm
    model.desk.record=item
    model.desk.text=if item==nil:"" else:item.field("text")

proc todoToggle(s:Store,item:JsonNode):Callback =
  action(s):
    let body=model.todoUpdate(item.field("id"),item.field("text"),not item.flag("done"))
    model.perform(todoSave,"",body)

proc removeTodo(s:Store,item:JsonNode):Callback =
  action(s):
    let body=model.todoUpdate(item.field("id"),"",false,true)
    model.prepareAction(todoSave,"",body,"删除此项？\n" & item.field("text"))

proc todoCards(c:var Cards,m:Model,s:Store) =
  let d=m.desk
  c.hint("仅当前账号 · 使用内置个人待办的限权会话，不执行网页脚本")
  if d.form==todoForm:
    c.editor(m,s,200)
    let saveItem=action(s):
      let item=model.desk.record
      try:
        let body=model.todoUpdate(item{"id"}.getStr,model.desk.text,item{"done"}.getBool)
        model.perform(todoSave,"",body)
      except ValueError: model.note="请输入 1–200 字，待办最多 100 条"
    c.button("保存待办",saveItem)
    return
  if d.data.revision==maxRevision:
    c.hint("待办已达版本上限，不能继续修改")
    return
  let entries=d.data["items"]
  c.button("新增待办",todoEdit(s),entries.len>=100)
  for item in entries:
    c.show(s,item.field("text"),56)
    c.options(@[tool((if item.flag("done"):"✓ 已完成 · 撤销" else:"标为完成"),"toggle",todoToggle(s,item)),
      tool("编辑","edit",todoEdit(s,item)),
      tool("删除…","delete",removeTodo(s,item))])

proc mailCards(c:var Cards,m:Model,s:Store) =
  let d=m.desk
  let j=d.data
  if d.view==mailRead:
    let meta=j["summary"]
    c.hint(meta.field("from").short(100) & "  ·  " & meta.field("receivedAt"))
    c.show(s,meta.field("subject"),66)
    c.show(s,j.field("text"),310)
    if j.flag("truncated"):c.hint("邮件较长，正文已截断。")
    return
  if d.view==mailInbox:
    if j["messages"].len==0:c.hint("收件箱为空")
    for item in j["messages"]:
      c.button(item.field("from").short(12) & " · " & item.field("subject").short(21),linkTo(s,mailRead,item.field("id")))
    if j.opt("nextPageToken")!="":c.button("下一页",linkTo(s,mailInbox,cursor=j.field("nextPageToken")))
    return
  c.hint("只读授权 · 邮件仅按需显示，不发送给模型。浏览器确认码请勿交给他人。")
  let state=j.field("state")
  if state=="unconfigured":
    c.hint("此服务器未配置 Gmail")
    return
  if state=="disconnected":
    c.add ui.input(d.address,key="email",placeholder="Gmail 地址",onChange=action(s,(model.desk.address=e.value)))
    c.button("连接 Gmail…",confirm(s,mailStart,"",%*{"email":d.address},
      "为 " & d.address & " 请求只读授权。下一步需在 Google 完成授权并返回确认。"),not emailOK(d.address))
    return
  let email=j.field("email")
  c.hint(email)
  if state in ["authorizing","awaiting_confirmation"]:
    let attempt=j.field("attemptId")
    if d.oauth!="":
      c.button("在系统浏览器授权…",confirm(s,noOp,"",nil,
        "即将打开 accounts.google.com，只授权读取 Gmail，确认返回 " & m.server & "？"))
    if state=="authorizing":c.hint("完成授权后请刷新。若无法继续，可取消后重新发起。")
    else:
      c.add ui.input(d.code,key="verification",placeholder="八位确认码",onChange=action(s,(model.desk.code=e.value)))
      c.button("确认绑定…",confirm(s,mailConfirm,"",%*{"email":email,"attemptId":attempt,"browserCode":d.code},
        "核对授权账号为 " & email & "，确认只读连接到 " & m.server & "？"),
        d.code.len!=8 or not d.code.allCharsInSet(Digits))
    c.button("取消授权…",confirm(s,mailCancel,"",%*{"attemptId":attempt},"取消此次未完成的连接？"))
  else:
    if state=="connected": c.button("查看收件箱",linkTo(s,mailInbox))
    else:c.hint("需要重新授权，请先断开再连接。")
    c.button("断开连接…",confirm(s,mailDisconnect,"",nil,"断开 " & email & " 并请求撤销 Google 授权？"))

proc webSelect(s:Store,item:JsonNode):Callback =
  action(s):
    model.selectIdentity(item)
    model.note=""

proc webCards(c:var Cards,m:Model,s:Store) =
  let d=m.desk
  let j=d.data
  let bot=m.scope.bot
  let id=d.identity
  let role=m.roles.label(bot)
  if d.view==webTasks:
    c.button("查看身份与接管",linkTo(s,webStatus))
    c.hint("由当前角色在受控服务执行，可能调用模型。请勿填写密码或验证码。")
    c.editor(m,s,4000,72)
    c.button("创建受控任务…",confirm(s,webStart,id,%*{"botId":bot,"sessionId":m.scope.session,"id":newId(),"content":d.text},
      "使用已授权的浏览器身份执行？\n" & d.text),d.text.isSpace or d.text.runeLen notin 1..4000)
    for item in j["tasks"]:
      if item.field("botId")!=bot:continue
      let status=item.field("status")
      let tid=item.field("id")
      c.hint(describe(status) & " · " & item.opt("content").short(60))
      c.show(s,item.opt("result"))
      if status in ["waiting_handover","queued","running"]:
        c.button("取消任务…",confirm(s,webCancel,tid,newJObject(),"确认取消此浏览器任务？"))
      if status=="waiting_handover":
        if item.opt("kind")=="google_first_result":c.hint("Google 需要你验证。请先接管画面。")
        if d.control!="" and d.record{"session","activeTask"}.getStr==tid:
          c.button("已处理，确认继续…",confirm(s,webResume,tid,d.webBody(),"完成手动步骤并交还控制？验证任务将继续读取。"))
    return
  if not j.flag("enabled"):
    c.hint("受控浏览器未配置或暂不可用。客户端不会直接打开站点。")
    return
  c.hint("服务器隔离浏览器 · 角色授权后可使用该身份的登录状态。")
  c.button("使用 " & role.short(12) & " 的专属身份",action(s,model.perform(webEnsure,"",%*{"botId":bot})))
  for item in j["identities"]:
    c.button((if id==item.field("id"):"✓ " else:"") & item.field("name").short(30),webSelect(s,item))
  if d.record==nil:return
  let r=d.record
  let name=r.field("name")
  var granted=false
  for g in r["grants"]:
    if g.getStr==bot:granted=true
  let consent=if granted:"撤回会取消该角色仍在执行或排队的任务，但不会清除网站数据。"
    else:"将共享登录状态，也可能看到网站保存的草稿等本地数据。"
  c.button((if granted:"撤回角色访问…" else:"授权当前角色…"),confirm(s,webGrant,id,
    %*{"botId":bot,"granted":not granted,"confirmShare":not granted,"expectedRevision":r.revision},
    "身份：" & name & " · 角色：" & role & "\n" & consent))
  if not granted:return
  c.button("角色任务与人工确认",linkTo(s,webTasks,id))
  let session=r{"session"}
  let opened=session{"open"}.getBool
  let manual=opened and d.control!="" and session{"holder"}.getStr=="manual"
  if not opened or manual:
    c.add ui.input(d.url,key="address",placeholder="HTTPS 地址",onChange=action(s,(model.desk.url=e.value)))
  if not opened:
    let body=if d.url=="":newJObject() else: %*{"url":d.url}
    c.button("打开受控浏览器…",confirm(s,webOpen,id,body,"通过服务器在 " & name & " 打开页面？\n" & d.url),
      d.url!="" and not externalUrl(d.url))
    return
  if not manual:
    let force=session.field("holder")=="manual"
    var payload=d.webBody()
    payload["force"]= %force
    c.button("接管当前页面…",confirm(s,webClaim,id,payload,
      (if force:"另一端可能在控制，确认接管并使其令牌失效？" else:"确认接管此身份的当前页面？")))
    if session.field("holder")=="bot":
      c.button("只读查看画面",linkTo(s,webScreen,id,$d.generation))
  else:
    c.options(@[tool("前往","go",action(s,model.sendInput("navigate",model.desk.url)),not externalUrl(d.url)),
      tool("刷新画面","snap",linkTo(s,webScreen,id,$d.generation)),
      tool("后退","back",action(s,model.sendInput("back"))),tool("重新载入","reload",action(s,model.sendInput("reload")))])
    c.options(@[tool("交还…","release",confirm(s,webRelease,id,d.webBody(),"交还控制后，可能继续原任务。")),
      tool("关闭…","close",confirm(s,webClose,id,d.webBody(),"关闭此受控会话？"))])
  if d.image!="":
    c.hint(if manual:"手动控制 · 可点按画面，操作将直接发往受控服务。" else:"只读画面 · 请接管后操作")
    c.add gallery_image.image(d.image,"受控画面",key="browser",width=270,height=480)
    if manual:
      c.add ui.input(d.text,key="web-text",placeholder="受控页面输入",onChange=action(s,(model.desk.text=e.value)))
      c.options(@[tool("输入","type",action(s,model.sendInput("type",model.desk.text))),
        tool("回车","enter",action(s,model.sendInput("key","Enter"))),
        tool("退格","bk",action(s,model.sendInput("key","Backspace"))),
        tool("向上","up",action(s,model.sendInput("scroll","up"))),
        tool("向下","down",action(s,model.sendInput("scroll","down")))])

proc servicePage(m:Model,s:Store):Node =
  let d=m.desk
  let menu=m.panel==serviceMenu
  let op=if menu:noOp else:d.view
  var c:Cards
  var top:Cards
  if m.compact:top.add menuButton(s)
  top.add titleText(caption(op),"section",true)
  if not menu and m.phase==idle and d.form==overview:top.add tool("刷新","refresh",action(s,model.refreshTool()))
  if not menu:top.add tool("上一级","previous",action(s,model.previous()))
  top.add tool("回到聊天","chat",backTo(s,m.scope.session))
  c.hint(m.roles.label(m.scope.bot).short(14) & " / " & m.sessions.label(m.scope.session).short(18) & " · " & m.username)
  if not menu and m.phase==idle and d.form==overview and op in {taskRead,taskList}:
    try:
      let pending=m.readReceipt()
      if pending.id!="":
        c.hint("本会话有待确认任务 · " & pending.id)
        c.show(s,pending.content,100)
        c.button("查证原任务",action(s,model.recoverTask(pending)))
        let retry=action(s):
          model.prepareAction(taskAdd,pending.id,%*{"id":pending.id,"content":pending.content,
            "botId":model.scope.bot,"sessionId":model.scope.session},
            "按原 ID 重试提交。如果服务端已保存，直接返回原任务；否则可能开始计费。",receiptRetry=true)
        c.button("重试原任务…",retry)
        let discardLocal=action(s):
          model.desk.form=taskDiscardForm
          model.desk.key=pending.id
          model.desk.text=pending.content
        c.button("移除本机待确认记录…",discardLocal)
    except CatchableError:
      c.hint("无法读取本机会话的待确认记录。")
  if menu:
    let ops=[roleRead,memoryList,teamRead,taskList,planList,mailStatus,webStatus,todoRead]
    let symbols=[ButtonIcon.person,ButtonIcon.bookmark,ButtonIcon.share,ButtonIcon.checkCircle,
      ButtonIcon.calendar,ButtonIcon.archive,ButtonIcon.externalLink,ButtonIcon.notebook]
    let hints=["名称、头像、设定与默认模型","管理记忆和共享范围","将会话片段交给其他角色","查看进度与执行结果",
      "核对草案和周期计划","授权与只读邮件摘要","远程画面与人工接管","家庭待办清单"]
    var pair:seq[Node]
    for i,item in ops:
      let open=leaf.button(caption(item),linkTo(s,item),"open",leading=true,
        variant="ghost",icon=symbols[i],styles=wide)
      pair.add formCard(@[open,text(hints[i],key="info",variant="secondary",styles=bodyStyle())],
        "module-" & $item,style({"width":"0","flex_grow":"1","padding":"12","gap":"4"}))
      if pair.len==2 or (m.width>0 and m.width<500):
        c.add row(pair,key="group-" & $i,styles=line)
        pair= @[]
  elif m.phase!=idle: c.hint("正在核对服务状态…")
  elif d.form==taskDiscardForm:
    c.hint("确认移除此会话的本机待确认记录？服务端的任务仍可继续运行，原 ID 不再保留在本机。")
    let clear=action(s):
      try:
        model.discardReceipt(TaskReceipt(id:model.desk.key,content:model.desk.text))
        model.desk.form=overview
        model.desk.text=""
        model.note="已移除本机待确认记录"
      except CatchableError:model.note="本机记录已变化或无法移除，请刷新"
    c.button("确认移除本机记录",clear)
    c.button("取消",action(s,model.previous()))
  elif d.form==confirmForm:
    c.hint("确认操作 · " & m.server)
    c.show(s,d.prompt,220)
    let yes=action(s):
      let v=model.desk
      if v.form!=confirmForm or model.phase!=idle:return
      if v.confirm==taskAdd and v.confirmReceiptRetry:
        model.recoverTask(TaskReceipt(id:v.key,content:v.payload.field("content")),true)
      elif v.confirm==noOp:model.authorizeMail()
      else:model.perform(v.confirm,v.key,v.payload)
    c.add primaryButton("确认并继续","confirm-action",yes)
    c.button("取消",action(s,model.previous()))
  elif d.failed or d.data==nil:
    c.hint("未取得可验证的结果。请刷新或返回上一级核对。")
  else:
    case op
    of roleRead: c.roleCards(m,s)
    of memoryList: c.memoryCards(m,s)
    of teamRead: c.teamCards(m,s)
    of taskRead,taskList,planList,planRead,planHistory: c.scheduleCards(m,s)
    of todoRead: c.todoCards(m,s)
    of mailStatus,mailRead,mailInbox: c.mailCards(m,s)
    of webStatus,webTasks: c.webCards(m,s)
    else:discard
  let key="tools-" & $op & "-" & $d.form
  column(@[row(top,key="header",styles=line),divider("heading-rule"),
    ui.scrollArea(ui.scrollAreaContent(c,"content"),m.space(144),key),
    text(m.status,key="status",variant="secondary")],key="service-page",variant="primary",
    styles=style({"width":"0","flex_grow":"1","padding":"14","gap":"10"}))
