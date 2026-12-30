# Included by client.nim to share the UI thread's request and epoch handling.
proc openModelSettings*(m: var Model) =
  if m.phase != idle or not m.bound or m.panel != settings or m.navigationLocked: return
  m.panel = modelSettings
  m.fetchModels()

proc chooseNewModel*(m: var Model, choice: ModelPreference) =
  if m.phase != idle or m.panel != modelSettings or not m.bound or not choice.valid: return
  if choice.source == "selected" and m.catalogItems.label(choice.id) == "": return
  m.newModel = choice
  m.note = if m.saveModelPreference(): "已更新此账号的新会话默认模型"
           else: "新会话已采用此选择；本窗口无法将选择保存到本机"

proc readSharedModels*(m: var Model) =
  if m.phase != idle or not m.bound or m.panel notin {modelSettings,sharedModels}: return
  m.panel = sharedModels
  m.modelEditor = ModelEditor()
  m.modelTools = ModelTools()
  inc m.reset
  m.note = ""
  m.request(readingModelConfig)

proc closeModelSettings*(m: var Model) =
  if m.panel notin {modelSettings,sharedModels} or m.phase == savingModelConfig: return
  if m.phase == readingModelConfig:
    inc m.epoch
    invalidate(m.epoch)
    m.phase = idle
  m.modelEditor = ModelEditor()
  inc m.reset
  m.note = ""
  m.panel = if m.panel == sharedModels: modelSettings else: settings

proc canEditShared*(m: Model): bool =
  m.panel == sharedModels and m.phase == idle and m.bound and m.modelEditor.loaded.revision != "" and
    not m.modelEditor.stale and not m.modelEditor.review

proc providerIdle(m: Model): bool =
  m.canEditShared and m.modelEditor.editing == 0 and m.modelEditor.removing == 0 and
    not m.modelEditor.removeProvider

proc currentCatalog*(editor: ModelEditor): seq[ProviderModel] =
  if editor.provider == 0: editor.draft.catalog
  else: editor.draft.providers[editor.provider-1].catalog

proc currentBase*(editor: ModelEditor): string =
  if editor.provider == 0: editor.draft.baseUrl
  else: editor.draft.providers[editor.provider-1].baseUrl

proc currentKey*(editor: ModelEditor): string =
  if editor.provider == 0: editor.apiKey
  else: editor.providerKeys.getOrDefault(editor.draft.providers[editor.provider-1].id)

proc canKeepKey*(editor: ModelEditor): bool =
  if editor.provider == 0:
    return editor.loaded.keyConfigured and editor.loaded.baseUrl == editor.draft.baseUrl
  let provider = editor.draft.providers[editor.provider-1]
  let original = editor.loaded.providerById(provider.id)
  original.keyConfigured and original.baseUrl == provider.baseUrl

proc setProviderKey*(m: var Model, value: string) =
  if not m.providerIdle: return
  if m.modelEditor.provider == 0: m.modelEditor.apiKey = value
  else: m.modelEditor.providerKeys[m.modelEditor.draft.providers[m.modelEditor.provider-1].id] = value

proc setProviderUrl*(m: var Model, value: string) =
  if not m.providerIdle or value == m.modelEditor.currentBase: return
  m.modelTools = ModelTools()
  if m.modelEditor.currentKey != "":
    m.setProviderKey("")
    inc m.reset
  if m.modelEditor.provider == 0: m.modelEditor.draft.baseUrl = value
  else: m.modelEditor.draft.providers[m.modelEditor.provider-1].baseUrl = value

proc selectProvider*(m: var Model, index: int) =
  if not m.providerIdle or index notin 0..m.modelEditor.draft.providers.len: return
  m.modelEditor.provider = index
  m.modelTools = ModelTools()
  m.modelEditor.pickingProvider = false
  inc m.reset
  m.note = ""

proc addProvider*(m: var Model) =
  if not m.providerIdle or m.modelEditor.draft.providers.len >= maxExtraProviders: return
  m.modelEditor.draft.providers.add ModelProvider(id:newId())
  m.selectProvider(m.modelEditor.draft.providers.len)

proc removeCurrentProvider*(m: var Model) =
  if not m.canEditShared or m.modelEditor.provider == 0 or
      m.modelEditor.editing != 0 or m.modelEditor.removing != 0: return
  if not m.modelEditor.removeProvider:
    m.modelEditor.removeProvider = true
    return
  let index = m.modelEditor.provider-1
  m.modelEditor.providerKeys.del(m.modelEditor.draft.providers[index].id)
  m.modelEditor.draft.providers.delete(index)
  m.modelEditor.removeProvider = false
  m.selectProvider(0)
  m.note = "已从草稿移除提供商，保存后生效"

proc editSharedItem*(m: var Model, index: int) =
  if not m.providerIdle: return
  let catalog = m.modelEditor.currentCatalog
  if index notin 0..catalog.len or
      (index == catalog.len and m.modelEditor.draft.allModels.len >= maxProviderModels): return
  m.modelEditor.item = if index == catalog.len: ProviderModel() else: catalog[index]
  m.modelEditor.editing = index+1
  m.note = ""

proc setCurrentCatalog(editor: var ModelEditor, entries: seq[ProviderModel]) =
  if editor.provider == 0: editor.draft.catalog = entries
  else: editor.draft.providers[editor.provider-1].catalog = entries

proc applySharedItem*(m: var Model) =
  if not m.canEditShared or m.modelEditor.editing == 0: return
  let index = m.modelEditor.editing-1
  let item = m.modelEditor.item
  if not item.valid:
    m.note = "请检查模型 ID（1–64 位）、名称（1–60 字）和上游模型（1–256 字节）"
    return
  var entries = m.modelEditor.currentCatalog
  let oldId = if index == entries.len: "" else: entries[index].id
  for existing in m.modelEditor.draft.allModels:
    if existing.id == item.id and oldId != item.id:
      m.note = "模型 ID 已在目录中使用"
      return
  if index == entries.len: entries.add item
  else: entries[index] = item
  m.modelEditor.setCurrentCatalog(entries)
  m.modelEditor.editing = 0
  m.modelEditor.item = ProviderModel()
  m.note = ""

proc removeSharedItem*(m: var Model, index: int) =
  if not m.canEditShared or m.modelEditor.editing != 0 or m.modelEditor.removeProvider: return
  var entries = m.modelEditor.currentCatalog
  if index notin 0..entries.high: return
  if m.modelEditor.removing != index+1:
    m.modelEditor.removing = index+1
    return
  entries.delete(index)
  m.modelEditor.setCurrentCatalog(entries)
  m.modelEditor.removing = 0
  m.note = "已从草稿移除模型，保存后生效"

proc reviewSharedModels*(m: var Model) =
  if not m.providerIdle: return
  let editor = m.modelEditor
  m.note = modelConfigIssue(editor.loaded,editor.draft,editor.apiKey,editor.providerKeys)
  m.modelEditor.review = m.note == ""

proc saveSharedModels*(m: var Model) =
  if m.panel != sharedModels or m.phase != idle or not m.bound or
      not m.modelEditor.review or m.modelEditor.stale: return
  let editor = m.modelEditor
  m.note = modelConfigIssue(editor.loaded,editor.draft,editor.apiKey,editor.providerKeys)
  let body = if m.note == "": modelConfigBody(editor.draft,editor.apiKey,editor.providerKeys) else: ""
  m.modelEditor.apiKey = ""
  m.modelEditor.providerKeys.clear()
  m.modelEditor.review = false
  inc m.reset
  if body != "": m.request(savingModelConfig,body)

proc applyModelConfig(m: var Model, phase: Phase, u: Update) =
  if m.panel != sharedModels: return
  if u.status == 200:
    let provider = m.modelEditor.provider
    m.modelEditor = ModelEditor(loaded:u.config,draft:u.config,provider:provider)
    inc m.reset
    if phase == savingModelConfig:
      m.note = "模型配置已保存"
      m.catalogItems = @[]
      m.request(loadingModels)
    return
  if u.status in [403,404,405]: m.modelEditor = ModelEditor()
  m.note = case u.status
    of 403: "仅管理员可修改模型配置。仍可选择已有模型。"
    of 404,405: "此服务器暂不支持在客户端配置模型"
    of 400:
      if u.code == "model_key_required": "服务器需要新的 API Key，请重新输入"
      else: "服务器拒绝了配置，请检查地址、模型、密钥和目录"
    of 409:
      m.modelEditor.stale = true
      "模型配置已更新。请重新读取最新版本，再应用修改。"
    else:
      if phase == savingModelConfig:
        m.modelEditor.stale = true
        "保存结果未确认，请重新读取模型配置核对"
      else: "无法读取模型配置，请重试"
