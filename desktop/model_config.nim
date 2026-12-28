import std/[json, strutils, unicode, uri, sets, tables]
import ./protocol

const maxProviderModels* = 16
const maxExtraProviders* = 7
const modelConfigPath* = "admin/model-config"

proc valid*(choice: ModelPreference): bool =
  case choice.source
  of "", "default": choice.id == ""
  of "selected": validId(choice.id)
  else: false

proc validProviderModel(name: string): bool =
  name.len in 1..256 and '\0' notin name and validateUtf8(name) == -1 and unicode.strip(name) != ""

proc validDisplayName(name: string): bool =
  '\0' notin name and validateUtf8(name) == -1 and name.runeLen in 1..60 and unicode.strip(name) != ""

proc valid*(entry: ProviderModel): bool =
  entry.id.len in 1..64 and validId(entry.id) and validDisplayName(entry.name) and
    validProviderModel(entry.model)

proc allModels*(config: ModelConfig): seq[ProviderModel] =
  result = config.catalog
  for provider in config.providers: result.add provider.catalog

proc validCatalog(config: ModelConfig): bool =
  if config.providers.len > maxExtraProviders: return false
  let entries = config.allModels()
  if entries.len > maxProviderModels: return false
  var ids: HashSet[string]
  for entry in entries:
    if not entry.valid or ids.containsOrIncl(entry.id): return false
  ids.clear()
  for provider in config.providers:
    if provider.id.len notin 1..64 or not validId(provider.id) or not validDisplayName(provider.name) or
        provider.catalog.len == 0 or ids.containsOrIncl(provider.id): return false
  true

proc validProviderUrl(raw: string): bool =
  if raw.len notin 8..2048 or cmpIgnoreCase(raw[0..<8], "https://") != 0 or validateUtf8(raw) != -1 or
      raw.find({'\0'..'\x20', '\x7f', '?', '#', '\\'}) >= 0: return false
  try:
    let value = parseUri(raw)
    let authority = raw[8..^1].split('/', 1)[0]
    result = value.hostname != "" and '@' notin authority and not authority.endsWith(":") and
      (value.port == "" or (value.port.allCharsInSet(Digits) and parseInt(value.port) in 1..65535))
  except ValueError: discard

proc readCatalog(body: JsonNode): seq[ProviderModel] =
  let rows = body{"catalog"}
  require(rows != nil and rows.kind == JArray and rows.len <= maxProviderModels)
  for item in rows:
    require(item.kind == JObject and item.len == 4)
    result.add ProviderModel(id:item.field("id"), name:item.field("name"),
      model:item.field("model"), vision:item.flag("vision"))

proc modelConfig*(body: JsonNode): ModelConfig =
  let providers = body{"providers"}
  require(body.kind == JObject and body.len == 6 and providers != nil and providers.kind == JArray and
    providers.len <= maxExtraProviders)
  result = ModelConfig(baseUrl:body.field("baseUrl"), model:body.field("model"),
    revision:body.field("revision"), keyConfigured:body.flag("keyConfigured"),catalog:readCatalog(body))
  require(result.revision != "" and result.baseUrl.len <= 2048 and result.model.len <= 256)
  for provider in providers:
    require(provider.kind == JObject and provider.len == 5)
    let baseUrl = provider.field("baseUrl")
    require(validProviderUrl(baseUrl))
    result.providers.add ModelProvider(id:provider.field("id"),name:provider.field("name"),baseUrl:baseUrl,
      keyConfigured:provider.flag("keyConfigured"),catalog:readCatalog(provider))
  require(validCatalog(result))

proc providerById*(config: ModelConfig, id: string): ModelProvider =
  for provider in config.providers:
    if provider.id == id: return provider

proc providerKeyIssue(apiKey: string, canKeep: bool): string =
  if apiKey.len > 4096 or validateUtf8(apiKey) != -1 or apiKey.find({'\0'..'\x1f','\x7f'}) >= 0 or
      (apiKey != "" and unicode.strip(apiKey) == ""):
    return "API Key 格式无效或超过 4096 字节"
  if apiKey == "" and not canKeep: return "首次配置或更换地址时请输入 API Key"

proc modelConfigIssue*(original, draft: ModelConfig, apiKey: string,
                       providerKeys = default(Table[string,string])): string =
  if not validProviderUrl(draft.baseUrl):
    return "请输入 HTTPS 模型接口地址（最多 2048 字节）"
  if not validProviderModel(draft.model):
    return "默认模型名称需为 1–256 字节"
  if draft.revision == "" or draft.revision != original.revision: return "请重新读取模型配置"
  if not validCatalog(draft):
    return "请检查提供商名称和模型目录。附加提供商至少有一个模型，模型 ID 不可重复，最多 16 项。"
  let defaultIssue = providerKeyIssue(apiKey,original.keyConfigured and draft.baseUrl == original.baseUrl)
  if defaultIssue != "": return "默认提供商 · " & defaultIssue
  for provider in draft.providers:
    if not validProviderUrl(provider.baseUrl):
      return provider.name & " · 请输入 HTTPS 接口地址（最多 2048 字节）"
    let old = original.providerById(provider.id)
    let issue = providerKeyIssue(providerKeys.getOrDefault(provider.id),
      old.keyConfigured and old.baseUrl == provider.baseUrl)
    if issue != "": return provider.name & " · " & issue

proc writeCatalog(entries: seq[ProviderModel]): JsonNode =
  result = newJArray()
  for entry in entries:
    result.add %*{"id":entry.id,"name":entry.name,"model":entry.model,"vision":entry.vision}

proc modelConfigBody*(draft: ModelConfig, apiKey: string,
                      providerKeys = default(Table[string,string])): string =
  let providers = newJArray()
  for provider in draft.providers:
    providers.add %*{"id":provider.id,"name":provider.name,"baseUrl":provider.baseUrl,
      "apiKey":providerKeys.getOrDefault(provider.id),"catalog":writeCatalog(provider.catalog)}
  $(%*{"baseUrl":draft.baseUrl,"model":draft.model,"apiKey":apiKey,"revision":draft.revision,
    "catalog":writeCatalog(draft.catalog),"providers":providers})

proc expectedModelConfig*(sent: JsonNode): ModelConfig =
  sent.delete("apiKey")
  sent["keyConfigured"] = %true
  for provider in sent["providers"]:
    provider.delete("apiKey")
    provider["keyConfigured"] = %true
  sent.modelConfig()
