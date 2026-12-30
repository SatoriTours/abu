# Included by workspace.nim.
proc modelField(label,key,value:string, change: Callback, busy:bool): Node =
  column(@[ui.label(label,key="label"),ui.input(value,key="input",disabled=busy,onChange=change)],
    key=key,styles=style({"width":"full","height":"64","gap":"8"}))

proc modelChoiceButton(store:Store,id,label:string, active,busy:bool, finance=false): Node =
  let pick = action(store):
    if finance: model.selectRate(id)
    else: model.chooseComparison(id)
  tool((if active: "✓ " else: "") & label,"model-choice-" & id,pick,busy)

proc discoveredModel(store:Store,name:string,index:int,busy:bool): Node =
  tool("加入草稿 · " & name.short(40),"candidate-" & $index,
    action(store,model.addDiscovered(name)),busy)

proc groupKnowledgeCaption(hit:JsonNode):string =
  hit.opt("name") & " · " & documentPosition(hit{"segment"}.getInt(),hit{"page"}.getInt()) &
    (if hit{"ocr"}.getBool():" · OCR" else:"")

proc probeControls(m:Model,store:Store):seq[Node] =
  let d = m.modelTools
  let off = not m.canEditShared
  if d.preview:
    let test = d.kind == "test"
    result.add text("目标 · " & m.modelEditor.currentBase(),key="probe-target",styles=bodyStyle())
    if test:
      result.add text("模型 " & m.modelEditor.probeName() & "。发送 API Key 与固定问题 Reply with the single word OK.，输出上限 16 令牌，可能计费。",
        key="probe-scope",styles=bodyStyle())
    else:
      result.add text("携带 API Key 请求提供商的模型目录。发送范围仅限目录请求，可选择结果加入草稿。",
        key="probe-scope",styles=bodyStyle())
    result.add tool("确认请求","confirm-probe",action(store,model.submitProbe()),off)
    result.add tool("取消","cancel-probe",action(store,(model.modelTools=ModelTools())),off)
  elif d.candidates.len > 0:
    result.add tool("返回编辑","leave-candidates",action(store,(model.modelTools=ModelTools())),off)
    for i,name in d.candidates:
      result.add discoveredModel(store,name,i,off)
  else:
    result.add tool("测试未保存连接…","probe-test",action(store,model.stageProbe("test")),
      off or m.modelEditor.probeName()=="")
    result.add tool("拉取模型列表…","probe-list",action(store,model.stageProbe("discover")),off)
    result.add tool("费率与预算","finance",action(store,model.beginModelTool(modelFinancePanel)),off)

proc modelToolItems(m:Model,store:Store):seq[Node] =
  let d = m.modelTools
  let busy = m.phase != idle
  template field(label,key,current:string, target:untyped) =
    result.add modelField(label,key,current,action(store,(target=e.value)),busy)
  template button(label,key:string, command:untyped) =
    result.add tool(label,key,action(store,command),busy)
  case m.panel
  of groupKnowledgePanel:
    result.add text("本群仍可读取的已发布文字附件。检索和预览不调用模型。",key="group-knowledge-scope",styles=bodyStyle())
    if d.preview and d.data!=nil:
      result.add text("目标 · " & d.data.opt("bot") & " · " & d.data.opt("model"),key="knowledge-target",styles=bodyStyle())
      result.add text("将发送以下原文、问题和角色职责，可能计费。",key="knowledge-cost",styles=bodyStyle())
      result.addDocumentPane(d.data.opt("question"),"knowledge-question",m.documentTextWidth)
      for i,hit in d.data{"hits"}.getElems():
        result.add text(groupKnowledgeCaption(hit),
          key="knowledge-source-" & $i,styles=bodyStyle())
        result.addDocumentPane(hit.opt("excerpt"),"knowledge-excerpt-" & $i,m.documentTextWidth)
      button("确认提问","send-knowledge",model.groupKnowledgeAsk(true))
    else:
      result.add ui.input(d.question,key="group-question",disabled=busy,onChange=action(store,model.editGroupKnowledge(e.value)))
      button("检索群内原文","search-knowledge",model.groupKnowledgeSearch())
      if d.totals!=nil:
        for i,hit in d.totals{"hits"}.getElems():
          let id=hit.opt("documentId")
          button((if id in d.picks:"✓ " else:"") & groupKnowledgeCaption(hit),
            "knowledge-pick-" & $i,model.toggleGroupKnowledge(id))
          result.addDocumentPane(hit.opt("excerpt"),"knowledge-excerpt-" & $i,m.documentTextWidth)
      if d.picks.len>0:
        for bot in m.groups.current.bots:
          if bot.available and bot.destination!="" and bot.limit!="paused":
            let item=bot
            button((if item.id==d.fallbackTarget.id:"✓ " else:"") & item.name,
              "knowledge-bot-" & item.id,model.chooseGroupKnowledgeBot(item.id,item.name,item.destination))
        if d.fallbackTarget.destination!="":button("预览所选范围","preview-knowledge",model.groupKnowledgeAsk())
  of promptPanel:
    result.add text("选择提示词只填入可编辑草稿。",key="prompt-effect",styles=bodyStyle())
    if d.id!="":
      field("名称","prompt-name",d.kind,model.modelTools.kind)
      result.add ui.textarea(d.question,key="prompt-text",height=116,disabled=busy,onChange=action(store,(model.modelTools.question=e.value)))
      button("保存提示词","save-prompt",model.writePrompt())
      if d.totals!=nil:
        if d.preview:button("确认删除此提示词","delete-prompt",model.writePrompt(true))
        else:button("删除提示词…","ask-delete-prompt",(model.modelTools.preview=true))
      button("返回列表","prompt-list",model.openPrompts())
    elif d.data!=nil:
      button("新建提示词","add-prompt",model.startPromptEdit())
      for i,row in d.data{"prompts"}.getElems():
        let promptRow=row
        result.add text(row.opt("name"),key="prompt-" & $i,styles=bodyStyle())
        button("填入草稿","insert-" & $i,model.fillPrompt(promptRow.opt("text")))
        button("编辑","prompt-edit-" & $i,model.startPromptEdit(promptRow))
  of modelFallbackPanel:
    if d.data != nil:
      result.add text("原失败模型 · " & d.data.opt("original"),key="fallback-original",styles=bodyStyle())
      if d.data.hasKey("confirm"):
        result.add text("本次目标 · " & d.fallbackTarget.label & "（" & d.data.opt("model") &
          (if d.fallbackTarget.vision:" · 图文）" else:" · 文字）"),key="fallback-target",styles=bodyStyle())
        result.add text("仅发送下方问题。历史、角色说明、记忆、引用和材料均不发送。会话模型保留原设置。",
          key="fallback-scope",styles=bodyStyle())
        result.add text("确认后调用一次，可能再次计费。总费用待实际用量结算。",key="fallback-cost",styles=bodyStyle())
        result.add documentPlain(d.question,"fallback-question",116)
        button("确认重试一次","confirm-fallback",model.confirmFallback())
      else:
        for option in d.options:
          let choice = option
          button(choice.label,"fallback-" & choice.id,model.chooseFallback(choice))
        if d.options.len == 0:result.add text("当前目录没有其他可用模型。",key="fallback-empty")
  of modelUsagePanel:
    result.add text("UTC 本月 · 本账号 · 按调用开始时间",key="usage-period",styles=bodyStyle())
    if d.data != nil:
      if d.data{"dailyExceeded"}.getBool(): result.add text("全家今日已知估算费用超预算",key="day-warning")
      if d.data{"monthlyExceeded"}.getBool(): result.add text("全家本月已知估算费用超预算",key="month-warning")
      let ctx = d.data{"context"}
      if ctx != nil:
        let source = case ctx.opt("source")
          of "provider": "提供商用量"
          of "estimated": "按字符估算"
          else: "图片令牌未知"
        let used = if ctx.opt("source") == "unavailable": "未知" else: $ctx{"used"}.getInt()
        let remaining = if ctx{"remaining"}.getInt(-1) >= 0: $ctx["remaining"].getInt() else: "未知"
        result.add text("最近一轮 · " & ctx.opt("model") & " · 已用 " & used &
          " · 剩余 " & remaining & " · " & source,key="model-context",styles=bodyStyle())
      for i,row in d.data{"rows"}.getElems():
        let calls = row{"calls"}.getInt()
        let unknown = row{"unknown"}.getInt()
        let amount = if unknown == calls: "费用未知"
          else: "已知估算 " & amountText(row{"micros"}.getBiggestInt()) & " " & row.opt("currency")
        result.add text(row.opt("model") & " · " & row.opt("role") & " · " & row.opt("group") &
          " · " & row.opt("purpose") & " · " & row.opt("state") & "\n" & $calls & " 次 · 输入 " &
          $row{"input"}.getInt() & " · 输出 " & $row{"output"}.getInt() & " · " & amount &
          (if unknown>0: " · " & $unknown & " 次缺计费数据" else:""),
          key="usage-" & $i,styles=bodyStyle())
      if d.data["rows"].len == 0: result.add text("暂无模型调用",key="usage-empty")
      if d.data{"truncated"}.getBool(): result.add text("仅展示前 500 项汇总",key="usage-limit")
    button("刷新用量","load-usage",model.beginModelTool(modelUsagePanel))
  of modelInferencePanel:
    result.add text("留空沿用模型原设置。温度和推理强度随目录兼容设置生效。",key="inference-effect",styles=bodyStyle())
    field("温度 0–2","temperature",d.temperature,model.modelTools.temperature)
    field("最大输出令牌 1–32768","max-output",d.output,model.modelTools.output)
    field("推理强度 low / medium / high","reasoning",d.reasoning,model.modelTools.reasoning)
    button("保存推理参数","save-inference",model.editInference())
  of modelComparePanel:
    if d.data != nil:
      for i,row in d.data{"results"}.getElems():
        result.add text(row.opt("model"),key="result-model-" & $i)
        let answer = row.opt("text")
        if answer != "":
          result.add documentPlain(answer,"result-" & $i,145)
        else:
          let status = case row.opt("state")
            of "failed":"此模型调用失败"
            of "cancelled":"已取消"
            of "unknown":"结果未确认"
            else:"等待结果"
          result.add text(status,key="result-status-" & $i)
      if d.data.opt("state") == "running":
        button("核对本次结果","check-compare",model.compareModels())
    elif d.preview:
      var names:seq[string]
      for option in d.options:
        if option.id in d.picks:
          names.add option.label & (if option.vision: "（图文）" else: "（文字）")
      result.add text(names.join("、"),key="compare-targets",styles=bodyStyle())
      result.add text("每个选定模型接收下方同一问题，各调用一次并可能计费。发送范围仅限此问题。",
        key="compare-effect",styles=bodyStyle())
      result.add documentPlain(d.question,"compare-question",115)
      button("确认调用","confirm-compare",model.compareModels())
      button("返回修改","edit-compare",(model.modelTools.preview=false;model.note=""))
    else:
      result.add ui.textarea(d.question,key="compare-text",height=116,disabled=busy,
        onChange=action(store,(model.modelTools.question=e.value)))
      result.add text("选择 2–4 个模型",key="select-models")
      for option in d.options:
        result.add modelChoiceButton(store,option.id,option.label,option.id in d.picks,busy or option.destination=="")
      result.add tool("预览对比","review-compare",action(store,model.reviewComparison()),
        busy or d.picks.len notin 2..4 or d.question.isSpace)
  of modelFinancePanel:
    result.add text("全家账号合计，按调用开始时间（UTC）计入日/月。预算超限时提醒。",key="budget-scope",styles=bodyStyle())
    if d.totals != nil:
      for pair in [("今日","daily"),("本月","monthly")]:
        let row = d.totals[pair[1]]
        result.add text(pair[0] & " 已知估算 " & amountText(row{"used"}.getBiggestInt()) & " " &
          d.totals.opt("currency") & " · " & $row{"unknown"}.getInt() & " 次费用未知" &
          (if row{"exceeded"}.getBool(): " · 超预算" else:""),key=pair[1])
    if d.data != nil:
      field("币种代码","currency",d.currency,model.modelTools.currency)
      field("每日预算 · 0 为关闭","day-budget",d.daily,model.modelTools.daily)
      field("每月预算 · 0 为关闭","month-budget",d.monthly,model.modelTools.monthly)
      result.add text("选模型配置费率，可留空表示未知。",key="rate-model-caption")
      for option in d.options:
        result.add modelChoiceButton(store,option.id,option.label,option.id==d.rate,busy,true)
      field("每百万输入令牌单价","input-rate",d.priceIn,model.modelTools.priceIn)
      field("每百万输出令牌单价","output-rate",d.priceOut,model.modelTools.priceOut)
      field("上下文容量（令牌）","capacity",d.capacity,model.modelTools.capacity)
      button((if d.streamUsage:"✓ " else:"") & "请求 SSE 末帧用量","streams",
        (model.modelTools.streamUsage=not model.modelTools.streamUsage))
      button((if d.acceptsTemperature:"✓ " else:"") & "接受温度参数","temp-cap",
        (model.modelTools.acceptsTemperature=not model.modelTools.acceptsTemperature))
      button((if d.acceptsReasoning:"✓ " else:"") & "接受推理强度参数","reason-cap",
        (model.modelTools.acceptsReasoning=not model.modelTools.acceptsReasoning))
      button((if d.completionTokens:"✓ " else:"") & "使用 max_completion_tokens","tokens-cap",
        (model.modelTools.completionTokens=not model.modelTools.completionTokens))
      button("应用所选模型费率到草稿","apply-rate",model.updateRate())
      button("保存费率与预算","save-finance",model.saveFinance())
    button("重新读取","load-finance",model.beginModelTool(modelFinancePanel))
  else: discard
