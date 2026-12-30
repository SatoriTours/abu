# Included by workspace.nim.
proc preferenceRow(m: Model, store: Store, caption,key: string, choice: ModelPreference): Node =
  let selected = choice == m.newModel
  leaf.button((if selected:"✓ " else:"") & caption,key=key,leading=true,styles=wide,
    variant=(if selected:"secondary" else:"ghost"),disabled=m.phase!=idle,
    onClick=action(store,model.chooseNewModel(choice)))

proc modelPreferencesView(m: Model, store: Store): seq[Node] =
  let busy = m.phase != idle
  result = @[leaf.button("配置模型",key="manage-models",styles=wide,variant="secondary",disabled=busy,
      onClick=action(store,model.readSharedModels())),
    divider("shared-rule"),
    titleText("新会话默认模型","local-heading"),
    text("只用于此服务器账号的新会话。已有对话保留原设置。",key="local-help",styles=bodyStyle()),
    preferenceRow(m,store,"跟随角色","role-model",ModelPreference()),
    preferenceRow(m,store,"跟随服务器默认","server-model",ModelPreference(source:"default"))]
  if m.newModel.source == "selected" and m.catalogItems.label(m.newModel.id) == "":
    result.add text("当前选择：" & m.newModel.id & " · 目录中未找到，可重新选择。",
      key="missing-choice",styles=bodyStyle())
  for choice in m.catalogItems:
    if choice.id != "":
      result.add preferenceRow(m,store,choice.label.short(24) & (if choice.vision:" · 图文" else:""),
        "pick-" & choice.id,ModelPreference(source:"selected",id:choice.id))
  result.add tool("刷新可选模型","reload",action(store,model.fetchModels()),busy)

proc sharedModelsView(m: Model, store: Store): seq[Node] =
  let editor = m.modelEditor
  let busy = m.phase != idle
  let canEdit = m.canEditShared
  result = @[text(m.server & " · " & m.username,key="account",styles=bodyStyle()),
    text("保存影响此服务器上的所有账号。保存时不会请求上游模型。",
      key="config-impact",styles=bodyStyle())]
  let catalog = editor.currentCatalog
  let providerName = if editor.provider == 0: "默认提供商" else: editor.draft.providers[editor.provider-1].name
  template labeled(caption,fieldKey,fieldValue,cue: string, off: bool, update: untyped) =
    result.add ui.field(@[ui.label(caption,key=fieldKey & "-label"),
      ui.input(fieldValue,key=fieldKey,placeholder=cue,disabled=off,resetToken=m.reset,
        onChange=action(store,(
          if not model.canEditShared: return
          update)))],key=fieldKey & "-field")
  if editor.loaded.revision == "":
    if not busy:
      result.add tool("重新读取","reload",action(store,model.readSharedModels()))
    return
  if editor.review:
    result.add titleText("确认保存模型配置","confirm-heading")
    result.add text("默认提供商 " & editor.draft.baseUrl & "\n默认模型 " & editor.draft.model &
      "\n可选模型 " & $editor.draft.allModels.len & " 项\n" &
      (if editor.apiKey == "":"保留已有 API Key" else:"更新 API Key"),key="confirm-details",styles=bodyStyle())
    for provider in editor.draft.providers:
      result.add text(provider.name & " · " & provider.baseUrl & "\n" &
        (if editor.providerKeys.getOrDefault(provider.id) == "":"保留已有 API Key" else:"更新 API Key"),
        key="confirm-" & provider.id,styles=bodyStyle())
    result.add primaryButton("确认保存","confirm-save",action(store,model.saveSharedModels()),busy)
    result.add tool("继续编辑","resume-edit",action(store,(model.modelEditor.review=false)),busy)
    return
  if editor.pickingProvider:
    result.add titleText("提供商","provider-heading")
    result.add tool("默认提供商","default-provider",action(store,model.selectProvider(0)),not canEdit)
    for i,provider in editor.draft.providers:
      let index = i+1
      let caption = if provider.name == "":"未命名提供商" else:provider.name.short(28)
      result.add tool(caption,"pick-" & provider.id,action(store,model.selectProvider(index)),not canEdit)
    result.add primaryButton("添加提供商","add-provider",action(store,model.addProvider()),
      not canEdit or editor.draft.providers.len >= maxExtraProviders)
    result.add tool("取消切换","cancel-provider",action(store,(model.modelEditor.pickingProvider=false)),busy)
    return
  if editor.removeProvider:
    result.add text("移除「" & providerName & "」及其模型？保存后，依赖这些模型的会话可能无法继续使用原模型。",
      key="provider-remove-impact",styles=bodyStyle())
    result.add tool("从草稿移除提供商","confirm-provider-remove",action(store,model.removeCurrentProvider()),not canEdit)
    result.add tool("保留提供商","keep-provider",action(store,(model.modelEditor.removeProvider=false)),busy)
    return
  if editor.editing != 0:
    result.add titleText("编辑可选模型","edit-model-heading")
    if editor.editing <= catalog.len:
      result.add text("更换模型 ID 可能使原来使用该 ID 的对话找不到模型。",
        key="id-impact",styles=bodyStyle())
    labeled("模型 ID","item-id",editor.item.id,"字母、数字、下划线或短横线",not canEdit):
      model.modelEditor.item.id=e.value
    labeled("显示名称","item-name",editor.item.name,"例如 读图",not canEdit):
      model.modelEditor.item.name=e.value
    labeled("上游模型名称","item-model",editor.item.model,"OpenAI 兼容接口中的模型名称",not canEdit):
      model.modelEditor.item.model=e.value
    result.add ui.checkbox("支持看图",editor.item.vision,key="vision",disabled=not canEdit,
      onChange=action(store,(
        if not model.canEditShared: return
        model.modelEditor.item.vision=not model.modelEditor.item.vision)))
    result.add primaryButton("应用到草稿","apply-item",action(store,model.applySharedItem()),not canEdit)
    result.add tool("取消编辑","cancel-item",action(store,(
      model.modelEditor.editing=0;model.modelEditor.item=ProviderModel();model.note="")),busy)
    return
  if editor.removing != 0:
    let entry = catalog[editor.removing-1]
    result.add text("从目录移除「" & entry.name & "」？保存后，依赖此 ID 的对话可能无法使用原模型。",
      key="remove-impact",styles=bodyStyle())
    let index = editor.removing-1
    result.add tool("从草稿移除","confirm-remove",action(store,model.removeSharedItem(index)),not canEdit)
    result.add tool("保留模型","keep-item",action(store,(model.modelEditor.removing=0)),busy)
    return
  result.add probeControls(m,store)
  if m.modelTools.preview or m.modelTools.candidates.len > 0:
    return
  result.add row(@[titleText((if providerName == "":"新提供商" else:providerName.short(15)),"provider-title",true),
    tool("切换提供商…","switch-provider",action(store,(model.modelEditor.pickingProvider=true)),not canEdit)],
    key="provider-menu",styles=line)
  if editor.provider > 0:
    labeled("提供商名称","provider-name",providerName,"最多 60 字",not canEdit):
      model.modelEditor.draft.providers[model.modelEditor.provider-1].name=e.value
  labeled("上游 HTTPS 地址","provider-url",editor.currentBase,"https://api.example.com/v1",not canEdit):
    model.setProviderUrl(e.value)
  if editor.provider == 0:
    labeled("默认模型名称","default-model",editor.draft.model,"上游模型名称",not canEdit):
      model.modelEditor.draft.model=e.value
  labeled("API Key","provider-key",editor.currentKey,"模型 API Key",not canEdit):
    model.setProviderKey(e.value)
  result.add text((if editor.canKeepKey:
    "已配置密钥。地址不变时可留空保留。" else:"首次配置或更换地址时需要输入密钥。"),
    key="key-help",styles=bodyStyle())
  result.add primaryButton("检查并保存","review-save",action(store,model.reviewSharedModels()),not canEdit)
  result.add tool("重新读取并放弃未保存修改","reload",action(store,model.readSharedModels()),busy)
  result.add divider("provider-rule")
  result.add titleText("可选模型","provider-catalog")
  for i,entry in catalog:
    let index = i
    result.add column(@[
      text(entry.name.short(24) & " · " & entry.id & (if entry.vision:" · 图文" else:""),
        key="name",styles=bodyStyle()),
      row(@[tool("编辑","edit",action(store,model.editSharedItem(index)),not canEdit),
        tool("移除","remove",action(store,model.removeSharedItem(index)),not canEdit)],key="actions",styles=line)],
      key="provider-" & $i,styles=style({"gap":"3","width":"full"}))
  result.add tool("添加模型","add-model",action(store,model.editSharedItem(model.modelEditor.currentCatalog.len)),
    not canEdit or editor.draft.allModels.len >= maxProviderModels)
  if editor.provider > 0:
    result.add tool("移除此提供商…","remove-provider",action(store,model.removeCurrentProvider()),not canEdit)
