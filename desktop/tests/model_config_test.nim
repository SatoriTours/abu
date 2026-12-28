import std/[os, monotimes, times, strutils, tables]
import ../[client, protocol, model_preferences, vault]

var m = Model(server:paramStr(1))
let prefPath = paramStr(2)
const defaultAddress = "HTTPS://provider.Example/v1"
const extraAddress = "HtTpS://second-provider.example/v1"

proc settle() =
  let deadline = getMonoTime() + initDuration(seconds=6)
  while m.phase != idle:
    doAssert getMonoTime() < deadline, $m.phase
    sleep(15)
    discard m.drain()

proc loginAs(username: string) =
  if m.bound:
    m.logout()
    settle()
  m.username = username
  m.password = "test-only"
  m.login()
  settle()
  doAssert m.bound and m.ready and m.newModel == ModelPreference()
  m.panel = settings
  m.openModelSettings()
  settle()
  doAssert m.panel == modelSettings and
    (m.catalogItems.label("pro") != "" or m.catalogItems.label("vision") != "")

proc saveDraft(key = "") =
  m.modelEditor.apiKey = key
  m.reviewSharedModels()
  doAssert m.modelEditor.review and m.note == "", m.note
  m.saveSharedModels()
  doAssert m.phase == savingModelConfig and m.navigationLocked and m.modelEditor.apiKey == ""
  doAssert m.modelEditor.providerKeys.len == 0
  let epoch = m.epoch
  m.saveSharedModels()
  doAssert m.epoch == epoch
  settle()
  doAssert m.modelEditor.apiKey == ""

startClient()
try:
  for (user,expected) in [("member","仅管理员"), ("legacy","暂不支持"), ("old-method","暂不支持")]:
    loginAs(user)
    let catalog = m.catalogItems
    m.readSharedModels()
    settle()
    doAssert m.bound and m.note.contains(expected) and not m.canEditShared and m.catalogItems == catalog
    m.closeModelSettings()
    m.chooseNewModel(ModelPreference(source:"selected",id:"pro"))
    doAssert m.newModel.id == "pro"
  loginAs("expired-admin")
  m.readSharedModels()
  settle()
  doAssert not m.bound and m.note.contains("登录已过期") and m.modelEditor.loaded.revision == ""

  loginAs("cancel-read")
  m.readSharedModels()
  sleep(180)
  m.closeModelSettings()
  m.logout()
  settle()
  doAssert not m.bound and m.modelEditor.loaded.revision == ""

  loginAs("family")
  m.readSharedModels()
  settle()
  doAssert m.canEditShared and m.modelEditor.draft.baseUrl == "" and m.modelEditor.draft.catalog.len == 0 and
    m.modelEditor.draft.providers.len == 0
  m.modelEditor.draft.model = "configured"
  for invalid in ["http://provider.example/v1", "HTTPS://", "HTTPS://user@provider.example/v1",
      "HTTPS://provider.example/v1?query", "HTTPS://provider.example/v1#fragment",
      "HTTPS://provider.example/v1\\x", "HTTPS://provider.example:65536/v1", "HTTPS://provider.example/v1 "]:
    m.modelEditor.draft.baseUrl = invalid
    m.reviewSharedModels()
    doAssert not m.modelEditor.review and m.note.contains("HTTPS")
  m.modelEditor.draft.baseUrl = defaultAddress
  m.reviewSharedModels()
  doAssert not m.modelEditor.review and m.note.contains("API Key")
  m.editSharedItem(0)
  m.modelEditor.item = ProviderModel(id:"vision",name:"读图",model:"vision-model",vision:true)
  m.applySharedItem()
  doAssert m.modelEditor.draft.catalog.len == 1 and m.modelEditor.loaded.catalog.len == 0
  saveDraft("opaque-fixture-key")
  doAssert m.modelEditor.loaded.keyConfigured and m.catalogItems.label("vision") == "读图"
  doAssert m.modelEditor.loaded.baseUrl == defaultAddress
  doAssert "opaque-fixture-key" notin m.snapshot()

  m.editSharedItem(1)
  m.modelEditor.item = ProviderModel(id:"vision",name:"重复",model:"no")
  m.applySharedItem()
  doAssert m.modelEditor.editing == 2 and "已在目录中使用" in m.note
  m.modelEditor.item = ProviderModel(id:"extra",name:"额外模型",model:"extra-model")
  m.applySharedItem()
  m.removeSharedItem(1)
  doAssert m.modelEditor.draft.catalog.len == 2
  m.removeSharedItem(1)
  m.editSharedItem(0)
  m.modelEditor.item = ProviderModel(id:"vision",name:"读图更新",model:"vision-next",vision:true)
  m.applySharedItem()
  m.modelEditor.draft.model = "configured-next"
  m.modelEditor.draft.baseUrl = "https://provider.Example/v1"
  m.reviewSharedModels()
  doAssert not m.modelEditor.review and m.note.contains("API Key")
  m.modelEditor.draft.baseUrl = m.modelEditor.loaded.baseUrl
  saveDraft()
  doAssert m.catalogItems.label("vision") == "读图更新"
  for (value,expected) in [("key-required","API Key"), ("bad-config","拒绝"), ("bad-request","拒绝"),
                           ("conflict","配置已更新"), ("bad-reply","未确认"), ("lost-save","未确认")]:
    m.modelEditor.draft.model = value
    saveDraft()
    doAssert expected in m.note and "opaque-fixture-key" notin m.note
    doAssert m.modelEditor.draft.model == value
    if value in ["conflict","bad-reply","lost-save"]:
      doAssert m.modelEditor.stale and not m.canEditShared
      m.readSharedModels()
      settle()
      doAssert m.modelEditor.draft.model == "configured-next"

  m.addProvider()
  let firstProvider = m.modelEditor.draft.providers[0].id
  doAssert validId(firstProvider) and m.modelEditor.provider == 1
  m.modelEditor.draft.providers[0].name = "补充提供商"
  m.setProviderUrl(extraAddress)
  m.editSharedItem(0)
  m.modelEditor.item = ProviderModel(id:"vision",name:"重复模型",model:"another-model")
  m.applySharedItem()
  doAssert m.modelEditor.editing == 1 and "已在目录中使用" in m.note
  m.modelEditor.item = ProviderModel(id:"writer",name:"写作",model:"writing-model")
  m.applySharedItem()
  m.reviewSharedModels()
  doAssert not m.modelEditor.review and "API Key" in m.note
  m.setProviderKey("opaque-extra-key")
  m.selectProvider(0)
  m.selectProvider(1)
  doAssert m.modelEditor.currentKey == "opaque-extra-key"
  saveDraft()
  doAssert m.modelEditor.canKeepKey and m.catalogItems.label("writer") == "写作"
  doAssert m.modelEditor.loaded.providers[0].id == firstProvider and "opaque-extra-key" notin m.snapshot()
  doAssert m.modelEditor.loaded.providers[0].baseUrl == extraAddress
  m.readSharedModels()
  settle()
  doAssert m.canEditShared and m.modelEditor.loaded.baseUrl == defaultAddress
  m.selectProvider(1)
  doAssert m.modelEditor.currentBase == extraAddress and m.modelEditor.canKeepKey
  for invalid in ["HTTP://second-provider.example/v1", "HTTPS://second-provider.example:/v1",
      "HTTPS://second-provider.example/v1?"]:
    m.setProviderUrl(invalid)
    m.reviewSharedModels()
    doAssert not m.modelEditor.review and m.note.contains("HTTPS")

  m.setProviderUrl("https://new-provider-address.example/v1")
  m.reviewSharedModels()
  doAssert not m.modelEditor.review and "API Key" in m.note
  m.setProviderKey("opaque-rotated-key")
  saveDraft()
  m.removeCurrentProvider()
  doAssert m.modelEditor.draft.providers.len == 1
  m.removeCurrentProvider()
  m.addProvider()
  doAssert m.modelEditor.draft.providers[0].id != firstProvider
  m.modelEditor.draft.providers[0].name = "另一个提供商"
  m.setProviderUrl("https://new-provider-address.example/v1")
  m.editSharedItem(0)
  m.modelEditor.item = ProviderModel(id:"writer",name:"写作",model:"writing-model")
  m.applySharedItem()
  m.reviewSharedModels()
  doAssert not m.modelEditor.review and "API Key" in m.note and not m.modelEditor.canKeepKey
  m.setProviderKey("opaque-extra-key")
  saveDraft()

  let revision = m.modelEditor.loaded.revision
  m.modelEditor.apiKey = "opaque-fixture-key"
  m.closeModelSettings()
  doAssert m.panel == modelSettings and m.modelEditor.loaded.revision == "" and m.modelEditor.apiKey == ""
  m.chooseNewModel(ModelPreference(source:"selected",id:"vision"))
  doAssert m.saveModelPreference(prefPath)
  var same = Model(server:m.server,username:m.username)
  var other = Model(server:m.server,username:"member")
  var anotherOrigin = Model(server:"https://another.example",username:m.username)
  doAssert same.loadModelPreference(prefPath) == ModelPreference()
  same.bindVerified("test-session")
  other.bindVerified("test-session")
  anotherOrigin.bindVerified("test-session")
  doAssert same.loadModelPreference(prefPath) == m.newModel and other.loadModelPreference(prefPath) == ModelPreference()
  doAssert anotherOrigin.loadModelPreference(prefPath) == ModelPreference()
  doAssert "opaque-fixture-key" notin readFile(prefPath) and "test-session" notin readFile(prefPath)
  m.closeModelSettings()
  m.panel = home
  let old = m.sessions[0]
  m.newChat()
  settle()
  doAssert m.sessions[0].source == "selected" and m.sessions[0].modelId == "vision" and m.sessions[1] == old
  for choice in [ModelPreference(source:"default"), ModelPreference()]:
    m.panel = modelSettings
    m.chooseNewModel(choice)
    m.panel = home
    m.newChat()
    settle()
    doAssert m.sessions[0].source == choice.source and m.sessions[0].modelId == ""

  m.editingRole = true
  m.importingRole = true
  m.importText = """ABU-BOT-1:{"name":"助手","avatar":"leaf","instructions":"职责","modelId":"missing-model"}"""
  m.previewRoleImport()
  settle()
  let rolesBeforeImport = m.roles
  m.confirmRoleImport()
  doAssert m.phase == idle and m.roles == rolesBeforeImport and "不可用" in m.note

  loginAs("member")
  doAssert m.catalogItems.label("writer") == "写作"
  m.readSharedModels()
  settle()
  doAssert not m.canEditShared and m.catalogItems.label("writer") == "写作"
  loginAs("wrong-identity")
  m.readSharedModels()
  settle()
  doAssert m.modelEditor.loaded.revision == revision
  m.modelEditor.draft.model = "blocked-identity-write"
  saveDraft()
  doAssert not m.bound and m.modelEditor.loaded.revision == ""
  echo "shared models: permission gates, redacted credentials, catalog editing, conflict and identity checks OK"
  echo "new chat: per-account choices, compatible role-following and preservation of existing sessions OK"
finally:
  closeClient()
