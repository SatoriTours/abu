# Included by the desktop client; model operations use the current account and chat epoch.
proc amountText*(value: int64): string =
  result = $(value div 1000000)
  if value mod 1000000 != 0:
    result.add "." & align($(value mod 1000000),6,'0').strip(leading=false,trailing=true,chars={'0'})

proc parseAmount(value: string): int64 =
  let parts = strutils.strip(value).split(".")
  require(parts.len in 1..2 and parts[0].len in 1..9 and parts[0].allCharsInSet(Digits))
  result = parts[0].parseBiggestInt * 1000000
  if parts.len == 2:
    require(parts[1].len in 1..6 and parts[1].allCharsInSet(Digits))
    result += (parts[1] & repeat('0',6-parts[1].len)).parseBiggestInt

proc beginModelTool*(m: var Model, panel: Panel) =
  if m.phase != idle or not m.bound or m.navigationLocked: return
  m.panel = panel
  m.modelTools = ModelTools()
  m.note = ""
  case panel
  of modelUsagePanel: m.request(modelTool,before="usage")
  of modelInferencePanel: m.request(modelTool,before="inference")
  of modelComparePanel: m.request(modelTool,before="options")
  of modelFinancePanel: m.request(modelTool,before="finance")
  else: discard

proc editInference*(m: var Model) =
  if m.phase != idle or m.panel != modelInferencePanel: return
  let d = m.modelTools
  var body = newJObject()
  try:
    if d.temperature != "":
      let t = parseFloat(d.temperature)
      require(t >= 0.0 and t <= 2.0)
      body["temperature"] = %t
    if d.output != "":
      let n = parseInt(d.output)
      require(n in 1..32768)
      body["maxOutput"] = %n
    require(d.reasoning in ["","low","medium","high"])
    if d.reasoning != "": body["reasoning"] = %d.reasoning
    m.request(modelTool,$body,before="inferenceSave")
  except CatchableError:
    m.note = "请检查温度（0–2）、输出上限（1–32768）和推理强度"

proc probeName*(e: ModelEditor): string =
  if e.provider == 0: return e.draft.model
  let rows = e.currentCatalog()
  if rows.len > 0: return rows[0].model

proc stageProbe*(m: var Model, kind: string) =
  if not m.providerIdle or m.modelEditor.currentBase == "": return
  if kind == "test" and m.modelEditor.probeName() == "": return
  m.modelTools = ModelTools(kind:kind,preview:true)

proc submitProbe*(m: var Model) =
  let e = m.modelEditor
  if not m.providerIdle or not m.modelTools.preview: return
  let id = if e.provider == 0: "" else: e.draft.providers[e.provider-1].id
  let payload = %*{"providerId":id,"revision":e.loaded.revision,"baseUrl":e.currentBase(),
    "apiKey":e.currentKey(),"model":e.probeName(),"operation":m.modelTools.kind,"confirm":true}
  m.modelTools.preview = false
  m.request(modelTool,$payload,before="probe")

proc addDiscovered*(m: var Model, candidate: string) =
  if not m.providerIdle or candidate notin m.modelTools.candidates: return
  m.editSharedItem(m.modelEditor.currentCatalog().len)
  if m.modelEditor.editing != 0:
    m.modelEditor.item = ProviderModel(id:newId(),model:candidate,name:candidate.runeSubStr(0,40))

proc chooseComparison*(m: var Model,id: string) =
  if m.phase != idle or m.panel != modelComparePanel or m.modelTools.preview: return
  if id in m.modelTools.picks: m.modelTools.picks.keepItIf(it != id)
  elif m.modelTools.picks.len < 4: m.modelTools.picks.add id

proc reviewComparison*(m: var Model) =
  if m.phase != idle or m.panel != modelComparePanel or m.modelTools.picks.len notin 2..4 or
      m.modelTools.question.runeLen notin 1..4000 or m.modelTools.question.isSpace: return
  m.modelTools.id = newId()
  m.modelTools.preview = true
  m.note = ""

proc compareModels*(m: var Model) =
  if m.phase != idle or m.panel != modelComparePanel or not m.modelTools.preview: return
  var targets = newJArray()
  for item in m.modelTools.options:
    if item.id in m.modelTools.picks:
      targets.add %*{"id":item.id,"destinationId":item.destination}
  if targets.len notin 2..4: return
  let d = m.modelTools
  m.request(modelTool,$(%*{"botId":m.scope.bot,"sessionId":m.scope.session,"id":d.id,"confirm":true,
    "question":d.question,"targets":targets}),before="compare")

proc selectRate*(m: var Model, id: string) =
  if m.phase != idle or m.panel != modelFinancePanel or m.modelTools.data == nil: return
  m.modelTools.rate = id
  var row = newJObject()
  for item in m.modelTools.data["rates"]:
    if item.field("modelId") == id: row = item
  m.modelTools.priceIn = if row.hasKey("input"): amountText(row["input"].getBiggestInt()) else: ""
  m.modelTools.priceOut = if row.hasKey("output"): amountText(row["output"].getBiggestInt()) else: ""
  m.modelTools.capacity = if row{"context"}.getInt() > 0: $row["context"].getInt() else: ""
  m.modelTools.streamUsage = row{"streamUsage"}.getBool()
  m.modelTools.acceptsTemperature = row{"temperature"}.getBool()
  m.modelTools.acceptsReasoning = row{"reasoning"}.getBool()
  m.modelTools.completionTokens = row{"completionTokens"}.getBool()

proc updateRate*(m: var Model) =
  if m.phase != idle or m.panel != modelFinancePanel or m.modelTools.data == nil: return
  let d = m.modelTools
  try:
    let capacity = if d.capacity == "": 0 else: d.capacity.parseInt()
    require(capacity in 0..10000000 and (d.priceIn=="") == (d.priceOut==""))
    var entries = newJArray()
    for row in d.data["rates"]:
      if row.field("modelId") != d.rate: entries.add row
    var row = %*{"modelId":d.rate,"context":capacity,"streamUsage":d.streamUsage,"temperature":d.acceptsTemperature,
      "reasoning":d.acceptsReasoning,"completionTokens":d.completionTokens}
    if d.priceIn != "":
      row["input"] = %parseAmount(d.priceIn)
      row["output"] = %parseAmount(d.priceOut)
    if row.hasKey("input") or capacity != 0 or d.streamUsage or d.acceptsTemperature or
        d.acceptsReasoning or d.completionTokens: entries.add row
    m.modelTools.data["rates"] = entries
    m.note = "费率已加入草稿"
  except CatchableError:
    m.note = "请填写成对单价和有效的上下文容量"

proc saveFinance*(m: var Model) =
  if m.phase != idle or m.panel != modelFinancePanel or m.modelTools.data == nil: return
  let d = m.modelTools
  try:
    let currency = d.currency.toUpperAscii()
    require(currency.len == 3 and currency.allCharsInSet({'A'..'Z'}))
    let body = %*{"revision":d.data.field("revision"),"currency":currency,"daily":parseAmount(d.daily),
      "monthly":parseAmount(d.monthly),"rates":d.data["rates"]}
    m.request(modelTool,$body,before="financeSave")
  except CatchableError:
    m.note = "请检查币种代码及日/月预算"

proc openGroupKnowledge*(m:var Model) =
  m.cancelGroupRead()
  if not m.bound or m.phase!=idle or m.groups.selected=="":return
  m.modelTools=ModelTools()
  m.panel=groupKnowledgePanel
  m.note=""

proc editGroupKnowledge*(m:var Model,question:string) =
  if m.panel!=groupKnowledgePanel or m.phase!=idle or question.runeLen>120:return
  m.modelTools=ModelTools(question:question)

proc groupKnowledgeSearch*(m:var Model) =
  if m.panel!=groupKnowledgePanel or m.phase!=idle or m.groups.selected=="" or m.modelTools.question.isSpace:return
  let q=m.modelTools.question
  m.modelTools=ModelTools(question:q)
  m.note=""
  m.request(modelTool,$(%*{"groupId":m.groups.selected,"question":q}),before="groupKnowledgeSearch")

proc toggleGroupKnowledge*(m:var Model,id:string) =
  if m.panel!=groupKnowledgePanel or m.phase!=idle or m.modelTools.preview:return
  let index=m.modelTools.picks.find(id)
  if index>=0:m.modelTools.picks.delete(index)
  elif m.modelTools.picks.len<4:m.modelTools.picks.add id

proc chooseGroupKnowledgeBot*(m:var Model,id,name,destination:string) =
  if m.panel==groupKnowledgePanel and m.phase==idle and not m.modelTools.preview:
    m.modelTools.fallbackTarget=Choice(id:id,label:name,destination:destination)

proc groupKnowledgeAsk*(m:var Model,confirmed=false) =
  if m.panel!=groupKnowledgePanel or m.phase!=idle or m.groups.selected=="":return
  let d=m.modelTools
  if d.picks.len==0 or d.fallbackTarget.destination=="":return
  if confirmed and (not d.preview or d.data==nil or d.data.opt("confirm")==""):return
  if not confirmed:m.modelTools.id=newId()
  let body = %*{"groupId":m.groups.selected,"id":m.modelTools.id,"question":d.question,
    "files":d.picks,"ask":d.fallbackTarget.id,"destination":d.fallbackTarget.destination}
  if confirmed:body["confirm"] = %d.data.opt("confirm")
  m.request(modelTool,$body,before=(if confirmed:"groupKnowledgeSend" else:"groupKnowledgePreview"))

proc openPrompts*(m:var Model) =
  if m.phase!=idle or not m.bound:return
  m.modelTools=ModelTools()
  m.panel=promptPanel
  m.note=""
  m.request(modelTool,before="prompts")

proc startPromptEdit*(m:var Model,row:JsonNode=nil) =
  if m.panel!=promptPanel or m.phase!=idle:return
  m.modelTools.id=if row==nil:newId() else:row.opt("id")
  m.modelTools.kind=if row==nil:"" else:row.opt("name")
  m.modelTools.question=if row==nil:"" else:row.opt("text")
  m.modelTools.totals=row

proc writePrompt*(m:var Model,deleting=false) =
  if m.panel!=promptPanel or m.phase!=idle or m.modelTools.id=="":return
  let d=m.modelTools
  if not deleting and (d.kind.isSpace or d.question.isSpace):return
  let revision=if d.totals==nil:0 else:d.totals{"revision"}.getInt()
  let body= %*{"id":d.id,"name":d.kind,"text":d.question,"revision":revision}
  m.request(modelTool,$body,before=(if deleting:"promptDelete" elif revision==0:"promptCreate" else:"promptSave"))

proc fillPrompt*(m:var Model,text:string) =
  if m.panel!=promptPanel or m.phase!=idle or m.sessionChoice.archived:return
  let next = if m.draft=="":text else:m.draft & "\n" & text
  if next.runeLen>4000:m.note="加入后草稿超过 4000 字"
  else:
    m.draft=next
    inc m.reset
    m.modelTools=ModelTools()
    m.panel=home

proc applyModelTool(m:var Model,u:Update) =
  if u.status != 200:
    if m.panel == modelFallbackPanel:
      m.note = "备用模型预览未确认，请返回消息并重新核对"
      return
    m.note = case u.code
      of "model_config_changed": "设置已更新，请重新读取"
      of "model_key_required": "请为当前目标输入新密钥"
      of "comparison_target_changed": "目标或能力已变化，请重新打开对比"
      of "group_knowledge_limit": "所选群知识原文超过 48 KiB，请减少文件或缩小问题范围"
      of "group_knowledge_changed", "group_model_unavailable", "material_model_changed":
        "群权限、来源或模型已变化，请返回群聊刷新后重新检索"
      else: "操作未确认。对比核对使用本次请求编号。"
    return
  let d = parseJson(u.resource)
  case u.code
  of "probe":
    m.modelTools.candidates = @[]
    let models = d{"models"}
    if models != nil:
      for row in models: m.modelTools.candidates.add row.getStr()
    m.note = if m.modelTools.kind == "test": "连接测试成功" else: "已读取 " & $m.modelTools.candidates.len & " 项模型"
  of "options":
    m.modelTools.options = u.list
  of "groupKnowledgeSearch":
    m.modelTools.totals=d
    if d{"hits"}.getElems().len==0:m.note="当前群范围未找到相关原文"
  of "groupKnowledgePreview":
    m.modelTools.preview=true
    m.modelTools.data=d
  of "groupKnowledgeSend":
    m.modelTools=ModelTools()
    m.panel=groupsPanel
    m.refreshGroups(true)
  of "prompts":
    m.modelTools.data=d
  of "promptCreate","promptSave","promptDelete":
    m.openPrompts()
  of "fallbackOptions":
    m.modelTools.options = u.list
    m.modelTools.data = d
  of "inference","inferenceSave":
    m.modelTools.temperature = if d.hasKey("temperature"): $d["temperature"] else: ""
    m.modelTools.output = if d.hasKey("maxOutput"): $d["maxOutput"] else: ""
    m.modelTools.reasoning = d.field("reasoning",optional=true)
    if u.code == "inferenceSave": m.note = "推理参数已保存"
  of "finance","financeSave":
    m.modelTools.data = d
    m.modelTools.totals = parseJson(u.forwardContent)
    m.modelTools.options = u.list
    m.modelTools.currency = d.field("currency")
    m.modelTools.daily = amountText(d["daily"].getBiggestInt())
    m.modelTools.monthly = amountText(d["monthly"].getBiggestInt())
    m.selectRate("")
    if u.code == "financeSave": m.note = "费率与预算已保存"
  else:
    m.modelTools.data = d
