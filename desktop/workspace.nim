# Included by abu.nim; the Leaf owner stays the sole writer.
include model_settings_view

proc route(store:Store,p:Panel):Callback =
  action(store):
    if model.navigationLocked or model.panel == documentsPanel: return
    model.note = ""
    model.panel = p
    if p == rename: model.title = model.sessions.label(model.scope.session)
    if p == catalog:
      model.catalogItems = @[]
      model.fetchModels()
    if p == search:
      model.query = ""
      model.hits = @[]
      model.partial=false
      model.historySearch = HistorySearch(bot:model.scope.bot)
      model.searchRange = thisRole

proc modelRow(store:Store,item:Choice,canSet:bool):Node =
  let choose = action(store): model.setModel(item.id)
  let create = action(store):
    model.newChat(item.id,if item.id == "":"default" else:"selected")
  row(@[text(item.label.short(24) & (if item.vision:" · 图文" else:""),key="name",styles=fillWidth),
    tool("选用","set",choose,not canSet),tool("新对话","new",create)],
    key="model-" & item.id,styles=line)

proc hitRow(store:Store,hit:Hit,i:int,small:bool):Node =
  let caption=hit.role.short(if small:8 else:18) & " / " & hit.title.short(if small:12 else:30)
  let hitButton=leaf.button(caption,key="open",leading=true,styles=wide,
    variant="ghost",icon=ButtonIcon.arrowRight,onClick=action(store,model.jump(hit)))
  let excerpt = if hit.remote: hit.created & " · " &
    (if hit.match == "reply": "回复" else: "提问") & "\n" & hit.snippet
    else: hit.snippet.short(if small:32 else:48)
  formCard(@[hitButton,text(excerpt,key="snippet",styles=bodyStyle())],
    "hit-" & $i,style({"width":"full","gap":"3","px":"10","py":"6"}))

proc rangeButton(store:Store,scope:SearchRange,active:bool,busy:bool,local:bool):Node =
  let select=action(store):
    model.cancelSearch()
    model.hits= @[]
    model.partial=false
    model.note=""
    model.searchRange=scope
    if scope == thisChat: model.historySearch.bot = model.scope.bot
  let label=if scope==thisRole and not local: "按角色" else: ["本会话","当前角色","所有角色"][ord(scope)]
  gallery.button(label,select,key="scope-" & $scope,
    variant=(if active:UiVariant.secondary else:UiVariant.ghost),disabled=busy,size=UiSize.sm,
    icon=(if active:ButtonIcon.check else:ButtonIcon.none))

proc searchRoleButton(store:Store,role:Choice,serial:uint64,selected,busy:bool):Node =
  let id = role.id
  let pick = action(store):
    if model.phase != idle or model.panel != search or model.historySearch.local or
        model.searchRange == thisChat or not model.bound or not model.accepts(serial): return
    for current in model.roles:
      if current.id == id:
        model.cancelSearch()
        model.historySearch.bot = id
        model.note = ""
        break
  tool((if selected: "✓ " else: "") & role.label.short(24),"search-role-" & id,pick,busy)

proc serverRow(store:Store,server:string,i:int):Node =
  let pick = action(store):
    if model.phase!=idle or model.token!="":return
    model.server = server
    model.username = ""
    model.clearCredentials()
    model.goBack()
  tool(server.short(50),"server-" & $i,pick)

proc details(m:Model,store:Store):Node =
  let busy = m.phase != idle
  let name = m.roles.label(m.scope.bot) & " / " & m.sessions.label(m.scope.session)
  let heading = case m.panel
    of settings: "设置与服务器"
    of modelSettings: "模型设置"
    of sharedModels: "模型设置"
    of management: "管理对话"
    of search: "查找消息"
    of exportPanel: "导出会话"
    of summaryPanel: "早期对话摘录"
    of handoffPanel: "人工接管"
    of catalog: "会话模型"
    of attachment,confirmSend: "本地材料"
    of Panel.reading: "阅读消息"
    of editForm: "编辑最新消息"
    of rename: "重命名会话"
    else: "请确认"
  var items:seq[Node]
  template addButton(caption,nodeKey:string,cmd:untyped) =
    items.add leaf.button(caption,key=nodeKey,styles=wide,
      leading=m.panel==settings,variant=(if m.panel==settings:"ghost" else:"secondary"),
      disabled=busy,onClick=action(store,cmd))
  case m.panel
  of management:
    items.add text(name.short(32),key="session")
    items.add chip("查看模型 · 用其他模型新建","model",ButtonIcon.star,route(store,catalog),busy)
    let reload=action(store):
      model.goBack()
      model.refresh()
    let older=action(store):
      if model.phase!=idle or model.checkFrom!=idle or model.page.before=="":return
      model.goBack()
      model.loadPage(model.page.before)
    items.add chip("更早消息","older",ButtonIcon.chevronUp,older,busy or m.checkFrom!=idle or m.page.before=="")
    items.add chip((if m.older:"回到最新" else:"刷新"),"refresh",ButtonIcon.refresh,reload,busy)
    items.add chip("最新消息","last",ButtonIcon.chevronDown,action(store,(model.goBack();model.documentReceiptHold=false;inc model.tail)),busy)
    items.add divider("manage-line")
    items.add tool("重命名会话","rename",route(store,rename),busy)
    items.add tool("查找消息","search",route(store,search),busy)
    items.add tool((if m.autoLookup:"关闭本条联网查询" else:"仅下一条使用联网查询…"),"auto-lookup",
      action(store,model.toggleLookup()),not m.canSend or (not m.autoLookup and not m.lookupEligible))
    items.add tool("导出当前会话…","export",route(store,exportPanel),busy or not m.ready)
    addButton("查看早期对话摘录","early-summary",model.loadSummary())
    items.add tool("清空消息…","clear",route(store,confirmClear),busy)
    if m.scope.session != "default":
      items.add tool("删除会话…","delete",route(store,confirmDelete),busy)
    items.add tool("设置与快捷键","settings",route(store,settings))
    items.add tool("工作区工具","services",action(store,model.newDesk()),busy)
  of handoffPanel:
    let ticket=m.latestTicket()
    items.add text(name,key="handoff-scope",styles=bodyStyle())
    if ticket.id=="":
      items.add text("原消息的接管已变化。请返回并刷新。",key="handoff-absent",styles=bodyStyle())
    else:
      items.add text(ticket.url,key="handoff-url",styles=bodyStyle())
      items.add text("仅用当前角色的专属受控浏览器。处理完可确认匿名复查一次。复查不读取人工标签页、Cookie 或登录状态，模型总结可能计费。",
        key="handoff-explanation",styles=bodyStyle())
      if not ticket.opened or m.handoffTarget!=ticket:
        addButton("核对接管目标和角色授权","verify-handoff",model.lookupHandoff("open"))
      else:
        addButton("确认在专属浏览器打开该网址","open-handoff",model.lookupHandoff("browser"))
      if ticket.opened:
        addButton("已处理，确认一次匿名复查","resume-handoff",model.resumeLookup())
      addButton("取消接管票据","cancel-handoff",model.lookupHandoff("cancel"))
  of exportPanel:
    items.add text(name,key="export-scope",styles=bodyStyle())
    items.add text("保存完整历史到新建 JSONL 文件。文件含聊天正文和能读取的文档原文，请选择私密位置。",
      key="export-info",styles=bodyStyle())
    if m.exportPath!="":items.add text(m.exportPath,key="export-path",styles=bodyStyle())
    if m.phase==exporting:
      items.add tool("取消导出","cancel-export",action(store,model.cancelExport()))
    else:
      addButton("选择本地文件…","pick-export",model.chooseExport())
      if m.exportPath!="":addButton("确认导出到此文件","confirm-export",model.startExport())
  of summaryPanel:
    items.add text(name,key="summary-scope",styles=bodyStyle())
    items.add text("服务按当前历史实时提取，查看时不调用模型。",key="summary-info",styles=bodyStyle())
    if m.earlySummary!="":
      items.add docNode(Reading(view:DocumentView(text:newlineText(m.earlySummary))),store,"summary",260)
    addButton("刷新摘录","refresh-summary",model.loadSummary())
  of rename:
    items.add ui.input(m.title,key="title",placeholder="1–60 字",onChange=action(store,(model.title=e.value)),
      onSubmit=action(store,model.renameChat(model.title)))
    addButton("保存","save",model.renameChat(model.title))
  of catalog:
    var canSet = m.ready and m.page.rows.len == 0 and not m.older
    for session in m.sessions:
      if session.id == m.scope.session and session.source != "": canSet = false
    items.add text((if canSet:"当前空会话可选择一次模型，也可新建会话。" else:
      "模型已锁定，换模型请新建会话。") & "  当前：" &
      (if m.activeModel.label != "":m.activeModel.label elif m.effectiveModel == "":"默认" else:m.effectiveModel),
      key="model-help",variant="secondary")
    for item in m.catalogItems: items.add modelRow(store,item,canSet and not busy)
    addButton("刷新模型","refresh-options",model.fetchModels())
  of search:
    let local = m.historySearch.local
    let start = action(store):
      if model.historySearch.local: model.searchHistory(model.query,model.searchRange)
      else: model.searchServer()
    # The native focus bridge recognizes this cue when Ctrl+F / Ctrl+K opens the field.
    items.add ui.input(m.query,key="search",placeholder="输入关键词并按回车",onSubmit=start,
      onChange=action(store,(model.cancelSearch();model.query=e.value;model.note="")))
    var choices:seq[Node]
    for scope in SearchRange:
      if scope != allRoles or local: choices.add rangeButton(store,scope,m.searchRange==scope,busy,local)
    choices.add column(@[],key="search-spacer",styles=fillWidth)
    if m.phase in {searching,locating}:
      choices.add tool("取消","cancel",action(store,(model.cancelSearch();model.note="已取消搜索")))
    else:
      choices.add gallery.button("搜索",start,"go",size=UiSize.sm,icon=ButtonIcon.search,disabled=busy)
    items.add row(choices,key="search-actions",styles=style({"width":"full","align":"center","gap":"4"}))
    if not local:
      if m.searchRange != thisChat:
        items.add text("搜索角色",key="role-caption")
        for role in m.roles:
          items.add searchRoleButton(store,role,m.epoch,role.id==m.historySearch.bot,busy)
      let hasTime=m.historySearch.fromTime!="" or m.historySearch.toTime!=""
      items.add chip((if m.historySearch.filtersOpen:"收起时间条件" elif hasTime:"时间范围 · 已设置" else:"时间范围"),
        "time-filter",(if m.historySearch.filtersOpen:ButtonIcon.chevronUp else:ButtonIcon.chevronDown),
        action(store,(model.historySearch.filtersOpen=not model.historySearch.filtersOpen)),busy)
      if m.historySearch.filtersOpen:
        items.add formCard(@[
          ui.field(@[ui.label("起始时间（含）","from-caption"),
            ui.input(m.historySearch.fromTime,key="from",placeholder="2026-12-27T09:00:00+08:00",
              onChange=action(store,(model.cancelSearch();model.historySearch.fromTime=e.value)))],key="from-field"),
          ui.field(@[ui.label("结束时间（不含）","to-caption"),
            ui.input(m.historySearch.toTime,key="to",placeholder="RFC3339",
              onChange=action(store,(model.cancelSearch();model.historySearch.toTime=e.value)))],key="to-field")],
          "time-fields",style({"width":"full","padding":"10","gap":"8"}))
    let switchMode = action(store):
      model.cancelSearch()
      model.historySearch.local = not model.historySearch.local
      if model.searchRange == allRoles: model.searchRange = thisRole
      model.note = ""
    items.add tool((if local: "切换到全历史搜索" else: "切换到本地查找 · 含材料名"),
      "search-mode",switchMode,busy)
    if m.partial: items.add text("已达搜索上限，结果不完整。请缩小范围。",key="limit")
    for i,item in m.hits: items.add hitRow(store,item,i,m.compact)
    if m.historySearch.cursor != "":
      addButton("下一页","search-more",model.searchServer(true))
  of settings:
    items.add titleText("账号与安全","security")
    items.add text((if m.remember and available():"系统保护 · 正常退出时保存当前登录和文字草稿"
      else:"仅本次会话 · 不保存登录与草稿"),key="secure",variant="secondary")
    if m.token != "":
      items.add text(m.server & "  ·  " & m.username,key="current-server")
      if available():
        let toggle = action(store):
          if model.remember:
            if forget(): model.remember = false
            else: model.note = "无法清除密钥库，请检查系统设置"
          else:
            model.remember = true
            model.storageFailed = false
            if not save(model):
              model.remember = false
              model.storageFailed = true
              model.note = "安全存储不可用，仅本次会话"
        items.add tool((if m.remember:"清除保存的登录和草稿" else:"记住登录和文字草稿"),"remember",toggle)
      addButton("角色、任务与服务", "tools",model.newDesk())
      addButton("模型设置","model-settings",model.openModelSettings())
      addButton("注销后切换服务器","switch",model.logout())
    else:
      items.add text("最近使用的服务器",key="recent")
      for i,server in m.servers: items.add serverRow(store,server,i)
      addButton("填写其他地址","other",model.otherServer())
    if m.compact or m.token == "": items.add themeButton(m,store)
    items.add divider("window-line")
    items.add titleText("窗口与通知","window-heading")
    items.add text("Abu Desktop " & version & " · " & (if ownsProfile:"主窗口" else:"独立窗口 · 不读取或保存登录"),
      key="about",variant="secondary",styles=bodyStyle())
    addButton("新建独立窗口 · Ctrl+Shift+N","window",model.newWindow())
    if m.token!="":
      items.add text("本窗口开启后每 15 秒检查当前角色的任务；不显示任务内容。",key="privacy",variant="secondary")
      addButton((if m.alerts.enabled:"关闭任务通知" else:"开启任务通知"),"notifications",
        (model.alerts=Alerts(enabled:not model.alerts.enabled);model.observeTasks()))
      if m.alerts.failed:items.add text("暂时无法读取任务，将在下次检查时重试",key="alert-error")
    addButton("隐藏到托盘","hide",model.hideWindow())
    addButton("退出本窗口","exit",abuExit())
    items.add divider("keys-line")
    items.add titleText("键盘快捷键","shortcuts")
    for i,pair in [("新建对话","Ctrl+N"),("所有角色搜索","Ctrl+K"),("本会话查找","Ctrl+F"),
        ("打开设置","Ctrl+,"),("停止生成 / 返回","Esc"),("发送 / 换行","Enter / Shift+Enter"),("粘贴","Ctrl+V")]:
      items.add row(@[text(pair[0],key="feature",styles=fillWidth),
        text(pair[1],key="keys",variant="secondary")],key="keys-" & $i,
        styles=style({"width":"full","px":"8","py":"3"}))
    when defined(abuDistribution):
      items.add text("AbuDesktop.Release:" & version & " · 本地更新见包内 README.txt",key="version",variant="secondary")
  of modelSettings:
    items = modelPreferencesView(m,store)
  of sharedModels:
    items = sharedModelsView(m,store)
  of editForm:
    items.add ui.textarea(m.editText,key="edited",height=180,
      onChange=action(store,(model.editText=e.value)))
    items.add text("将替换最新问题及原回复，并请求一次新的模型回复。",key="warning")
    addButton("确认编辑并重发","resend",model.editLatest(model.editText))
  of confirmDelete,confirmClear,confirmRemove,confirmRetry:
    items.add text(name.short(40),key="scope")
    case m.panel
    of confirmDelete: addButton("永久删除本会话及全部消息","delete",model.deleteChat())
    of confirmClear: addButton("清空本会话全部消息（不可撤销）","clear",model.clearChat())
    of confirmRemove: addButton("永久删除选中问题及回复","remove",model.removeMessage(model.selected))
    else:
      var document = false
      for msg in m.page.rows:
        if msg.id == m.selected: document = msg.documentId != ""
      if document:
        items.add text("仅在原文和原模型仍可用时，才会将原先确认的全部原文再次发给原模型。大材料可能超限，重试可能计费。",
          key="document-retry",styles=bodyStyle())
      addButton("确认请求新的模型回复，可能产生费用","retry",model.retryReply(model.selected))
  of confirmLink:
    items.add text("将在系统浏览器访问以下外部 HTTPS 地址：",key="warning")
    items.add text(m.link,key="target",styles=style({"width":"full"}))
    addButton("确认打开","open",model.openConfirmed())
  of attachment,confirmSend:
    if m.pdfPath != "":
      items.add text("PDF 仅在本机转为单页图片，原文件不会上传。",key="pdf")
      items.add ui.input(m.pageNumber,key="page",placeholder="页码",disabled=busy,
        onChange=action(store,(model.pageNumber=e.value)),onSubmit=action(store,model.renderPage()))
      if m.phase==rendering: items.add tool("取消转换","cancel-page",action(store,model.cancelRender()))
      else: addButton("预览所选页","render",model.renderPage())
    elif m.material.name != "":
      let a = m.material
      let opt = m.activeModel
      items.add text(name.short(30) & " · " & a.name.short(32),key="file")
      if a.mime == "text/plain":
        items.add docNode(Reading(view:DocumentView(text:newlineText(a.data))),store,"preview",160)
      else: items.add gallery_image.image(a.data,"预览",key="preview",width=(if m.compact:240 else:300),height=(if m.compact:140 else:200))
      let modelName = if opt.label == "": "等待刷新" else: opt.label & (if opt.id == "":"" else:" (" & opt.id & ")")
      items.add text("目标：" & m.server & " · " & m.username & " · " & modelName & "\n目的地标识：" & opt.destination,
        key="destination",styles=style({"width":"full"}))
      if m.panel == confirmSend:
        items.add text("材料会发往以上目标，可能在本会话后续回复中继续使用。",key="privacy")
        addButton("确认发送材料与消息","send"):
          model.sendMessage(true)
          when not defined(windows):
            if model.phase==posting:abuLeaveConfirmation()
      else:
        addButton("附加到草稿","attach",model.bindMaterial())
        addButton("刷新模型与目标","refresh",model.fetchModels())
      addButton("移除材料","remove",(model.material=Material();model.goBack()))
    else:
      items.add text("选择一份文本、PNG、JPEG 或本地 PDF 单页。",key="tip")
      addButton("选择材料","pick",abuChoose())
  else: discard
  var body:Node
  if m.panel == Panel.reading:
    for msg in m.page.rows:
      if msg.id == m.selected: body = readMessage(m,store,msg)
  if body == nil:
    if items.len == 0: items.add text("该消息已变化，请返回刷新。",key="gone")
    body = ui.scrollArea(ui.scrollAreaContent(items,"items"),m.space(148),"details-" & $m.panel)
  var top = @[titleText(heading,"panel-heading",true),back(store,m.phase==savingModelConfig)]
  if m.compact or m.token == "": top.insert(menuButton(store,m.phase==savingModelConfig),0)
  column(@[row(top,key="heading",styles=line),divider("heading-rule"),
    body,text(m.status,key="panel-status",variant="secondary")],
    key="panel",variant="primary",styles=style({"width":"0","flex_grow":"1","padding":"18","gap":"12"}))
