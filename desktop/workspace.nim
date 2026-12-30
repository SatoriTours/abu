# Included by abu.nim; the Leaf owner stays the sole writer.
include model_tools_view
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
  let choose = action(store): model.reviewModelSwitch(item)
  let create = action(store):
    model.newChat(item.id,if item.id == "":"default" else:"selected")
  row(@[text(item.label.short(24) & (if item.vision:" · 图文" else:""),key="name",styles=fillWidth),
    tool("切换…","set",choose,not canSet),tool("新对话","new",create)],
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

proc forwardPick(store: Store, label, id: string, index: int, busy: bool): Node =
  let pick = action(store):
    if id in model.forwarding: model.forwarding.keepItIf(it != id)
    elif model.forwarding.len < 10: model.forwarding.add id
  tool(label,"pick-forward-" & $index,pick,busy)

proc forwardTarget(store: Store, label, id, kind: string, busy: bool): Node =
  let pick = action(store):
    case kind
    of "role": model.chooseForwardBot(id)
    of "session":
      model.forwardSession = id
      model.forwardGroup = ""
    of "room":
      model.forwardGroup = id
      model.forwardSession = ""
    else: discard
  tool(label,"forward-" & kind & "-" & id,pick,busy)

proc details(m:Model,store:Store):Node =
  let busy = m.phase != idle
  let name = m.roles.label(m.scope.bot) & " / " & m.sessions.label(m.scope.session)
  let heading = case m.panel
    of settings: "设置与服务器"
    of modelSettings: "模型设置"
    of sharedModels: "模型设置"
    of management: "管理对话"
    of search: (if m.historySearch.bookmarks: "消息收藏夹" else: "查找消息")
    of exportPanel: "导出会话"
    of summaryPanel: "早期对话摘录"
    of handoffPanel: "人工接管"
    of catalog: "会话模型"
    of confirmModelSwitch: "确认切换模型"
    of confirmAITitle: "开启本会话的 AI 标题"
    of branchPanel: "建立独立对话分支"
    of forwardPanel: "合并转发"
    of modelUsagePanel: "模型用量与上下文"
    of modelInferencePanel: "角色推理参数"
    of modelComparePanel: "多模型对比"
    of modelFinancePanel: "费率与预算"
    of modelFallbackPanel: "用备用模型重试"
    of groupKnowledgePanel: "群知识库"
    of promptPanel: "常用提示词与快捷指令"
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
    let chat = m.sessionChoice
    items.add chip("切换会话模型","model",ButtonIcon.star,route(store,catalog),busy)
    addButton("模型用量与上下文","usage",model.beginModelTool(modelUsagePanel))
    addButton("角色推理参数","inference",model.beginModelTool(modelInferencePanel))
    addButton("多模型对比","compare",model.beginModelTool(modelComparePanel))
    addButton("常用提示词与快捷指令","prompts",model.openPrompts())
    addButton("新建临时聊天 · 历史保留","temporary",model.newChat(temporary=true))
    addButton((if voiceActive():"停止本地语音" else:"本地语音输入到草稿"),"voice-draft",
      (model.panel=home;model.startVoice()))
    if m.sessionChoice.temporary:
      items.add text("临时聊天禁用长期记忆，历史和草稿保留至手动删除。",key="temporary-mode",styles=bodyStyle())
    addButton((if chat.pinned: "取消置顶" else: "置顶会话"),"pin",model.organizeChat("pinned",not chat.pinned))
    addButton((if chat.favorite: "取消收藏会话" else: "收藏会话"),"favorite",model.organizeChat("favorite",not chat.favorite))
    addButton((if chat.archived: "恢复会话" else: "归档会话"),"archive",model.organizeChat("archived",not chat.archived))
    if chat.aiTitle:
      addButton("关闭 AI 标题","ai-title",model.organizeChat("aiTitle",false))
    elif not chat.manualTitle and not chat.archived:
      items.add tool("开启 AI 标题…","ai-title",route(store,confirmAITitle),busy)
    items.add tool("消息收藏夹","bookmarks",action(store,(
      model.panel=search;model.query="";model.hits= @[];model.historySearch=HistorySearch(bookmarks:true);
      model.searchRange=allRoles;model.searchServer())),busy)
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
    let canSet = m.ready and m.checkFrom == idle and not m.older and not m.sessionChoice.archived
    items.add text("当前模型 · " & m.modelLabel,key="model-help",variant="secondary")
    for item in m.catalogItems: items.add modelRow(store,item,canSet and not busy)
    addButton("刷新模型","refresh-options",model.fetchModels())
  of confirmModelSwitch:
    items.add text("切换到 " & m.switchChoice.label & (if m.switchChoice.vision: " · 支持图文" else: " · 文字"),
      key="model-selected",styles=bodyStyle())
    items.add text("后续新消息使用此模型。文字上下文继续使用；附件和文档需重新预览。",
      key="model-switch-effect",styles=bodyStyle())
    addButton("确认切换","switch-model",model.setModel(model.switchChoice.id))
  of confirmAITitle:
    items.add text("一次普通回复成功后，向当前模型提供该提问的前 240 字生成标题。额外调用一次，可能计费。可随时关闭，手动标题优先。",
      key="title-effects",styles=bodyStyle())
    addButton("开启 AI 标题","enable",model.organizeChat("aiTitle",true))
  of branchPanel:
    items.add text("从所选" & (if m.branchPart == "answer": "回答" else: "提问") &
      "开始独立会话。复制截至该位置的普通文字和已选回答；附件、受限消息及协作权限需重新选择。",
      key="branch-effects",styles=bodyStyle())
    addButton("建立分支","branch",model.confirmBranch())
  of forwardPanel:
    if m.forwardConfirm != "":
      items.add text("发送到 " & m.forwardTitle,key="forward-target",styles=bodyStyle())
      items.add text("合并成一条消息，转发不调用模型，也不加入目标会话的模型上下文。",
        key="forward-effect",styles=bodyStyle())
      items.add documentPlain(m.forwardContent,"forward-content",250)
      addButton("确认发送","confirm-forward",model.forwardChat())
      addButton("返回修改","edit-forward",(model.forwardConfirm="";model.note=""))
    else:
      items.add text("选择 1–10 条文字消息，按历史顺序合并。",key="pick-messages",styles=bodyStyle())
      for i in countdown(m.page.rows.high,0):
        let msg = m.page.rows[i]
        if not msg.shareable: continue
        let id = msg.id
        let chosen = id in m.forwarding
        items.add forwardPick(store,(if chosen: "✓ " else: "") & msg.content.short(34),id,i,busy)
      items.add divider("target-separator")
      items.add text("目标机器人或群聊",key="target-label",styles=bodyStyle())
      for item in m.roles:
        let id = item.id
        if id == m.scope.bot: continue
        items.add forwardTarget(store,(if id == m.forwardBot and m.forwardGroup == "": "✓ " else: "") & item.label,
          id,"role",busy)
      for item in m.forwardSessions:
        let id = item.id
        if item.archived: continue
        items.add forwardTarget(store,(if m.forwardSession == id: "✓ " else: "") & item.label,
          id,"session",busy)
      for room in m.groupRows:
        let id = room.id
        items.add forwardTarget(store,(if m.forwardGroup == id: "✓ " else: "") & room.title,id,"room",busy)
      items.add tool("预览合并内容","preview-forward",action(store,model.forwardChat()),
        busy or m.forwarding.len == 0 or (m.forwardSession == "" and m.forwardGroup == ""))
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
      choices.add rangeButton(store,scope,m.searchRange==scope,busy,local)
    choices.add column(@[],key="search-spacer",styles=fillWidth)
    if m.phase in {searching,locating}:
      choices.add tool("取消","cancel",action(store,(model.cancelSearch();model.note="已取消搜索")))
    else:
      choices.add gallery.button("搜索",start,"go",size=UiSize.sm,icon=ButtonIcon.search,disabled=busy)
    items.add row(choices,key="search-actions",styles=style({"width":"full","align":"center","gap":"4"}))
    if not local:
      if m.searchRange == thisRole:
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
    if not m.historySearch.bookmarks:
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
      items.add text("窗口运行时检查群聊和当前角色的任务。通知不显示正文。",key="privacy",variant="secondary")
      addButton((if m.alerts.enabled:"关闭系统通知" else:"开启系统通知"),"notifications",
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
  of modelUsagePanel,modelInferencePanel,modelComparePanel,modelFinancePanel,modelFallbackPanel,groupKnowledgePanel,promptPanel:
    items = modelToolItems(m,store)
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
