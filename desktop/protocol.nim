import std/[json, strutils, sets, unicode, sysrand, uri, base64, tables, monotimes]
import ./group_wire
export group_wire

type
  Operation* = enum
    noOp, roleRead, roleWrite, roleDelete,
    memoryList, memoryAdd, memoryEdit, memoryDelete, memoryMerge, memorySource, autoRead, autoSet,
    teamRead, teamSet, teamStart, teamCancel,
    taskList, taskRead, taskAdd, taskCancel, planList, planHistory, planRead, planAdd,
    planPause, planDelete, reminderDraft, todoRead, todoSave,
    mailStatus, mailStart, mailConfirm, mailCancel, mailInbox, mailRead, mailDisconnect,
    webStatus, webEnsure, webGrant, webOpen, webClaim, webRelease, webClose, webInput,
    webScreen, webTasks, webStart, webCancel, webResume
  Form* = enum overview, roleForm, memoryForm, memoryMergeForm, memorySourceForm, teamForm, taskForm, planForm, todoForm, confirmForm, taskDiscardForm, shareRoleForm
  Desk* = object
    memorySearch*, memoryCategory*, memoryTags*, memoryExpiry*, memoryOrigin*: string
    view*, op*, confirm*: Operation
    form*, prior*: Form
    data*, record*, payload*: JsonNode
    id*, cursor*, text*, title*, target*, source*, face*, model*, prompt*, key*: string
    kind*, zone*, frequency*, clock*, day*, planId*, messageId*: string
    identity*, control*, image*, url*, code*, address*, oauth*: string
    generation*: int
    failed*, shared*, scoped*, receiptCheck*, confirmReceiptRetry*: bool
    taskSession*, planSession*:string
  Scope* = object
    bot*, session*, message*, run*: string
  Choice* = object
    id*, label*, modelId*, source*, destination*, face*, routing*: string
    pinned*, favorite*, archived*, aiTitle*, manualTitle*, temporary*: bool
    vision*: bool
  ModelPreference* = object
    source*, id*: string
  ProviderModel* = object
    id*, name*, model*: string
    vision*: bool
  ModelProvider* = object
    id*, name*, baseUrl*: string
    keyConfigured*: bool
    catalog*: seq[ProviderModel]
  ModelConfig* = object
    baseUrl*, model*, revision*: string
    keyConfigured*: bool
    catalog*: seq[ProviderModel]
    providers*: seq[ModelProvider]
  ModelEditor* = object
    loaded*, draft*: ModelConfig
    item*: ProviderModel
    apiKey*: string
    providerKeys*: Table[string,string]
    provider*, editing*, removing*: int
    review*, stale*, pickingProvider*, removeProvider*: bool
  BotShare* = object
    name*, avatar*, instructions*, modelId*: string
  Material* = object
    name*, mime*, data*, modelId*, destination*, routing*: string
  Draft* = object
    server*, username*, bot*, session*, text*, quote*: string
    attachment*: Material
  Recent* = object
    bot*, session*, preview*, created*:string
  SearchRange* = enum thisChat, thisRole, allRoles
  EscapeAction* = enum ignoreKey, returnPanel, stopGeneration
  Hit* = object
    epoch*: uint64
    bot*, role*, title*: string
    session*, before*, id*, snippet*, created*, match*: string
    remote*, bookmarked*: bool
  HistorySearch* = object
    bot*, fromTime*, toTime*, body*, cursor*: string
    local*, filtersOpen*, bookmarks*: bool
  HistoryFilter* = object
    text*: string
    archived*, favorites*: bool
    reset*: uint64
  DocumentArea* = enum temporaryDocs, libraryDocs
  DocumentOp* = enum noDocumentOp, docList, docRead, docSearch, docLoadFile,
    docUpload, docCopy, docDelete, docPreview, docFolderWrite, docMove
  DocumentViewMode* = enum documentList, documentRead, documentQuestion,
    documentReview, documentWrite
  DocumentInfo* = object
    id*, name*, format*, created*, folder*: string
    area*: DocumentArea
    count*, bytes*: int
  DocumentPart* = object
    segment*, page*: int
    ocr*: bool
    text*: string
  DocumentSource* = object
    id*, name*, bot*, session*: string
    ocr*: bool
    area*: DocumentArea
    segment*, page*: int
  DocumentHit* = object
    source*: DocumentSource
    excerpt*: string
  DocumentUpload* = object
    name*, raw*, key*: string
  DocumentRequest* = object
    kind*: DocumentOp
    area*: DocumentArea
    id*, name*, key*, raw*, query*, mode*, question*, folder*, ocr*: string
    batch*: seq[DocumentUpload]
    offset*, limit*, page*: int
    selected*: seq[DocumentInfo]
  DocumentPage* = object
    info*: DocumentInfo
    parts*: seq[DocumentPart]
    next*: int
  DocumentPreview* = object
    groups*: seq[DocumentPage]
    info*: DocumentInfo
    parts*: seq[DocumentPart]
    target*: Choice
    selection*: string
  DocumentResult* = object
    folders*: JsonNode
    failed*: seq[DocumentUpload]
    report*: seq[string]
    info*: DocumentInfo
    list*: seq[DocumentInfo]
    page*: DocumentPage
    hits*: seq[DocumentHit]
    more*: bool
    preview*: DocumentPreview
    name*, raw*: string
  Panel* = enum home, servicesPanel, serviceMenu, navigation, historyPanel, management, rename, catalog, search, reading, settings, editForm,
    attachment, confirmDelete, confirmClear, confirmRemove, confirmRetry, confirmSend, confirmLink, documentsPanel, exportPanel, summaryPanel, handoffPanel,
    modelSettings, sharedModels, groupsPanel, confirmModelSwitch, confirmAITitle, forwardPanel, branchPanel, modelUsagePanel,
    modelInferencePanel, modelComparePanel, modelFinancePanel, modelFallbackPanel, groupKnowledgePanel, promptPanel
  LookupTicket* = object
    id*, url*: string
    revision*, expires*: int64
    opened*: bool
  LookupStep* = object
    tool*, status*, route*: string
    sources*: seq[string]
    ticket*: LookupTicket
  Message* = object
    fallbackAllowed*: bool
    fallbackFrom*: string
    lookup*: seq[LookupStep]
    usesSource*, bookmarked*, forwarded*: bool
    answerId*, replyModel*, routing*: string
    answers*: seq[tuple[id, model: string]]
    taskDelivery*: string
    id*, content*, reply*, status*, created*, run*, quote*, quoteCreated*, material*, reminder*, documentId*: string
    documentSelection*: string
    documentIds*: seq[string]
    documentSources*: seq[DocumentSource]
  Page* = object
    rows*: seq[Message]
    before*: string
    configured*: bool
  ChatRevision* = object
    version*:string
    unread*:bool
  ChatSnapshot* = object
    cursor*, directory*:string
    anyUnread*:bool
    # Build once, then share the read-only index across Leaf model copies.
    sessions:TableRef[string,ChatRevision]
  Phase* = enum idle, signingIn, registering, loadingRoles, creatingRole, loadingSessions, creating, loadingPage,
    posting, streaming, stopping, checking, signingOut, loadingModels, renaming, deleting,
    clearing, removing, changingModel, editing, searching, locating, rendering, restoring, recovering, business, observing, following, documentWork, exporting, loadingSummary, handoffWork,
    readingModelConfig, savingModelConfig, groupWork, chatAction, modelTool
  Binding* = object
    server, username, token:string
  DocumentGrant* = object
    epoch*: uint64
    binding*: Binding
    bot*, session*, routing*: string
    call*: DocumentRequest
    preview*: DocumentPreview
  DocumentDesk* = object
    folders*: JsonNode
    folder*, folderName*: string
    report*: seq[string]
    attemptedUpload*: bool
    owner*: Binding
    bot*, session*: string
    area*: DocumentArea
    view*: DocumentViewMode
    id*, query*, mode*, question*: string
    selected*: seq[DocumentInfo]
    reviewPage*, questionPage*: int
    list*: seq[DocumentInfo]
    page*: DocumentPage
    hits*: seq[DocumentHit]
    searched*, more*, refreshDue*, listReady*: bool
    chooser*: uint64
    source*: DocumentSource
    work*, write*: DocumentRequest
    grant*: DocumentGrant
  DocumentPost* = object
    content*, id*, selection*: string
    ids*: seq[string]
  Alerts* = object
    enabled*, initialized*, due*, failed*:bool
    seen*:seq[string]
    pending*:uint64
  ModelTools* = object
    data*, totals*: JsonNode
    options*: seq[Choice]
    picks*: seq[string]
    kind*, question*, id*, rate*, priceIn*, priceOut*, capacity*, daily*, monthly*, currency*: string
    temperature*, output*, reasoning*: string
    preview*, streamUsage*, acceptsTemperature*, acceptsReasoning*, completionTokens*: bool
    candidates*: seq[string]
    fallbackTarget*: Choice
    fallbackRouting*: string
  Model* = object
    sync*:ChatSnapshot
    documents*: DocumentDesk
    documentPost*: DocumentPost
    syncDisabled*, syncSupported*, documentReceiptHold*, pageRequestOlder*, pageReadFailed*:bool
    alerts*:Alerts
    binding*:Binding
    desk*: Desk
    epoch*, reset*, tail*: uint64
    server*, username*, password*, inviteCode*, token*, draft*, note*: string
    registerMode*: bool
    scope*: Scope
    exportPath*, earlySummary*: string
    exportChooser*: uint64
    sourceListPage*: int
    autoLookup*, lookupPost*: bool
    handoffTarget*: LookupTicket
    roles*, sessions*, catalogItems*: seq[Choice]
    newModel*: ModelPreference
    historyFilter*: HistoryFilter
    switchChoice*: Choice
    branchPart*, branchId*, branchAnswer*: string
    forwarding*: seq[string]
    forwardId*, forwardBot*, forwardSession*, forwardGroup*: string
    forwardTitle*, forwardContent*, forwardConfirm*: string
    forwardSessions*: seq[Choice]
    modelEditor*: ModelEditor
    modelTools*: ModelTools
    groups*: GroupDesk
    groupRows*: seq[GroupItem]
    groupNotices*: seq[GroupItem]
    groupNoticesReady*: bool
    groupNoticeQueue*: seq[tuple[id:string,notify:int64,special:bool]]
    groupNoticeActive*: string
    groupNoticeAt*: MonoTime
    groupComposers*: seq[GroupComposer]
    drafts*: seq[Draft]
    recents*: seq[Recent]
    hits*: seq[Hit]
    historySearch*: HistorySearch
    panel*: Panel
    servers*: seq[string]
    initialBot*, initialSession*: string
    remember*, storageFailed*, clearFailed*: bool
    pdfPath*, pageNumber*, editText*: string
    revision*: uint32
    query*, title*, selected*, quote*, editId*, link*, locate*: string
    material*: Material
    searchRange*: SearchRange
    partial*, compact*: bool
    width*, height*, recoveries*: int
    page*: Page
    phase*, checkFrom*: Phase
    dark*, ready*, older*, editingRole*, asChat*: bool
    roleName*, instructions*: string
    importingRole*: bool
    importText*: string
    importedRole*: BotShare
  Frame* = object
    kind*: string
    data*: JsonNode
  Events* = object
    pending, kind, payload: string

proc label*(list: seq[Choice], id: string): string =
  for item in list:
    if item.id == id: return item.label

proc require*(ok: bool) =
  if not ok: raise newException(ValueError, "invalid Abu response or input")

const idChars = Letters + Digits + {'_', '-'}
proc validId*(s: string): bool = s.len in 1..128 and s.allCharsInSet(idChars)
proc newId*(): string =
  for b in urandom(16): result.add toHex(b, 2)

proc origin*(raw: string, allowLocal = false): string =
  result = raw
  if result.endsWith("/"): result.setLen(result.len - 1)
  let local = allowLocal and result.startsWith("http://")
  require(local or result.startsWith("https://"))
  let parts = result[(if local: 7 else: 8)..^1].split(':')
  require(parts.len in 1..2 and parts[0].len in 1..253)
  if allowLocal: require(parts[0] == "127.0.0.1")
  for label in parts[0].split('.'):
    require(label.len in 1..63 and label.allCharsInSet(Letters + Digits + {'-'}) and
      label[0] != '-' and label[^1] != '-')
  if parts.len == 2:
    require(parts[1].len in 1..5 and parts[1].allCharsInSet(Digits) and
      parts[1].parseInt in 1..65535)

proc field*(j: JsonNode, key: string, fallback = "", optional = false): string =
  require(j != nil and j.kind == JObject)
  if optional and not j.hasKey(key): return fallback
  let v = j{key}
  require(v != nil and v.kind == JString)
  result = v.getStr
  require('\0' notin result and validateUtf8(result) == -1)

proc flag*(j: JsonNode, key: string): bool =
  let value = j{key}
  require(value != nil and value.kind == JBool)
  value.getBool

proc chatSnapshot*(j:JsonNode, bot:string):ChatSnapshot =
  result.cursor=j.field("cursor")
  result.directory=j.field("directory")
  require(validId(result.cursor) and validId(result.directory))
  let rows=j{"sessions"}
  require(rows!=nil and rows.kind==JArray and rows.len in 1..50)
  result.sessions=newTable[string,ChatRevision](rows.len)
  for row in rows:
    let id=row.field("sessionId")
    let version=row.field("version")
    require(row.field("botId")==bot and validId(id) and validId(version))
    let revision=ChatRevision(version:version,unread:row.flag("unread"))
    require(not result.sessions.hasKeyOrPut(id,revision))
    result.anyUnread=result.anyUnread or revision.unread
  require("default" in result.sessions)

proc `==`*(a,b:ChatSnapshot):bool =
  # Resolve TableRef equality here even for callers that don't import tables.
  a.cursor==b.cursor and a.directory==b.directory and a.anyUnread==b.anyUnread and a.sessions==b.sessions

proc revision*(snapshot:ChatSnapshot, session:string):ChatRevision =
  if not snapshot.sessions.isNil:
    result=snapshot.sessions.getOrDefault(session)

proc isUnread*(snapshot:ChatSnapshot, session:string):bool =
  # A row only needs the flag. Avoid copying its version string.
  if not snapshot.sessions.isNil:
    snapshot.sessions[].withValue(session, revision):
      result=revision.unread

proc wantsChatReceipt*(m:Model):bool =
  m.ready and not m.older and not m.pageReadFailed and not m.documentReceiptHold and m.panel==home and
    m.page.rows.len>0 and m.sync.isUnread(m.scope.session)

proc clear*(filter:var HistoryFilter, all=false) =
  filter.text=""
  inc filter.reset
  if all:
    filter.archived=false
    filter.favorites=false

proc historyQuery(text:string):string =
  # Nim 2.2.6 unicode.strip misses trailing U+3000. Track the last non-space rune.
  var contentEnd=0
  for rune in text.runes:
    if rune.isWhiteSpace:
      if result.len>0:result.add rune
    else:
      result.add rune.toLower
      contentEnd=result.len
  result.setLen(contentEnd)

proc historySections*(m:Model):tuple[current,others:seq[int]] =
  let query=historyQuery(m.historyFilter.text)
  var regular:seq[int]
  for i,item in m.sessions:
    if item.archived!=m.historyFilter.archived or (m.historyFilter.favorites and not item.favorite) or
        (query!="" and query notin unicode.toLower(item.label)):continue
    if item.id==m.scope.session:result.current.add i
    elif item.pinned:result.others.add i
    else:regular.add i
  result.others.add regular

proc identity*(j: JsonNode, expected: string): string =
  require(j.field("username") == expected)
  result = j.field("token")
  require(result.len in 1..1024 and result.allCharsInSet({'!'..'~'}))

proc choice*(j: JsonNode, bot = ""): Choice =
  result.id = j.field("id")
  require(validId(result.id))
  if bot != "": require(j.field("botId") == bot)
  if bot == "": result.face = j.field("avatar",optional=true)
  result.modelId = j.field("modelId", optional=true)
  if result.modelId.len > 0: require(validId(result.modelId))
  if bot != "":
    result.source = j.field("modelSource", optional=true)
    result.routing = j.field("routingRevision",optional=true)
    require(result.routing == "" or validId(result.routing))
    result.pinned = j{"pinned"}.getBool()
    result.favorite = j{"favorite"}.getBool()
    result.archived = j{"archived"}.getBool()
    result.aiTitle = j{"aiTitle"}.getBool()
    result.manualTitle = j{"manualTitle"}.getBool()
    result.temporary = j{"temporary"}.getBool()
    require(result.source in ["","default","selected"] and
      (result.source == "selected") == (result.modelId != ""))
  result.label = j.field(if bot == "": "name" else: "title")
  require(result.label.len in 1..512 and not result.label.isSpace)

proc choices*(j: JsonNode, bot = ""): seq[Choice] =
  let rows = j{if bot == "": "bots" else: "sessions"}
  require(rows != nil and rows.kind == JArray and rows.len in 1..(if bot == "": 32 else: 50))
  var ids: HashSet[string]
  for row in rows:
    let item = row.choice(bot)
    require(not ids.containsOrIncl(item.id))
    result.add item
  if bot == "": require(result[0].id == "abu")
  else: require("default" in ids)

proc models*(j: JsonNode): seq[Choice] =
  let rows = j{"models"}
  require(rows != nil and rows.kind == JArray and rows.len <= 17)
  var ids: HashSet[string]
  for row in rows:
    let id = row.field("id")
    let name = row.field("name")
    let dest = row.field("destinationId",optional=true)
    require((id == "" or validId(id)) and not ids.containsOrIncl(id) and
      name.len in 1..512 and not name.isSpace and dest.len <= 128)
    result.add Choice(id:id,label:name,destination:dest,vision:row.flag("vision"))

proc effectiveModel*(m:Model): string =
  for s in m.sessions:
    if s.id == m.scope.session and s.source != "": return s.modelId
  for role in m.roles:
    if role.id == m.scope.bot: return role.modelId

proc activeModel*(m:Model): Choice =
  let id = m.effectiveModel
  for option in m.catalogItems:
    if option.id == id: return option

proc messagePath*(id:string):string =
  require(id.len in 1..128 and id notin [".",".."] and
    id.find({'/','\\','\0'..'\x1F','\x7f'}) < 0)
  "messages/" & encodeUrl(id,usePlus=false)

const maxBytes* = 512*1024

proc word(s:string,n:int):int =
  require(n >= 0 and n+1 < s.len)
  ord(s[n])*256 + ord(s[n+1])

proc dimensions*(data:string,mime:string,limit=maxBytes):tuple[w,h:int] =
  require(data.len in 24..limit)
  if mime == "image/png":
    require(data.startsWith("\x89PNG\r\n\x1a\n\0\0\0\rIHDR") and
      data.word(16) == 0 and data.word(20) == 0 and "IDAT" in data and
      data.endsWith("IEND\xaeB\x60\x82") and "acTL" notin data)
    result = (data.word(18),data.word(22))
  else:
    require(mime == "image/jpeg" and data.startsWith("\xff\xd8\xff") and data.endsWith("\xff\xd9"))
    var i = 2
    while i+4 < data.len:
      require(data[i] == '\xff')
      while i < data.high and data[i] == '\xff': inc i
      let marker = ord(data[i])
      inc i
      let size = data.word(i)
      require(size >= 2 and i+size <= data.len)
      if marker in [0xc0,0xc1,0xc2]:
        require(size >= 8)
        result = (data.word(i+5),data.word(i+3))
        break
      require(marker != 0xda)
      i += size
  require(result.w in 1..4096 and result.h in 1..4096 and result.w*result.h <= 4_000_000)

proc validText*(data:string):bool =
  data.len in 1..14400 and data.runeLen <= 3600 and not data.isSpace and
    '\0' notin data and validateUtf8(data) == -1 and data.find("%PDF-",0,min(data.high,1023)) < 0

proc wire*(a:Material, option:Choice):JsonNode =
  require(option.label.len > 0 and a.modelId == option.id and a.destination.len in 1..128 and
    not a.destination.isSpace and a.destination == option.destination and
    a.name.runeLen in 1..120 and a.name.find({'/','\\',':','\0'..'\x1F'}) < 0)
  var data = a.data
  if a.mime == "text/plain":
    require(validText(data))
  else:
    require(option.vision)
    discard dimensions(data,a.mime)
    data = base64.encode(data)
  %*{"name":a.name,"mime":a.mime,"data":data,"modelId":a.modelId,"destinationId":a.destination}

proc matches*(b:Binding,server,user,token:string):bool =
  token!="" and user!="" and server!="" and b.server==server and b.username==user and b.token==token

proc bound*(m:Model):bool = m.binding.matches(m.server,m.username,m.token)

proc sessionChoice*(m: Model): Choice =
  for item in m.sessions:
    if item.id == m.scope.session: return item

include document_protocol

proc historyId(j: JsonNode, key: string): string =
  # Go treats these as opaque 1..128 byte values. Never use a historical
  # ID as a widget key or path component; before is URL-encoded in transport.
  result = j{key}.getStr
  require(result.len in 1..128 and validateUtf8(result) == -1)

proc lookupUrl*(value:string):bool =
  if value.len notin 9..4096 or not value.startsWith("https://") or
      not value.allCharsInSet({'!'..'~'} - {'\\','<','>','"' }):return false
  try:
    let u=parseUri(value)
    result=u.hostname!="" and u.username=="" and u.password=="" and
      u.port in ["","443"] and '@' notin value[8..^1].split({'/','?','#'},1)[0]
  except ValueError:discard

proc lookupSteps*(rows:JsonNode):seq[LookupStep] =
  require(rows!=nil and rows.kind==JArray and rows.len<=8)
  for item in rows:
    var row=LookupStep(tool:item.field("tool"),status:item.field("status"),route:item.field("route",optional=true))
    require(row.tool in ["search","read","history","browse","open","back"] and
      row.status in ["ok","empty","unavailable","manual","verification"] and
      row.route in ["","http","render","google","chromium"])
    if item.hasKey("sources"):
      let links=item{"sources"}
      require(links.kind==JArray and links.len<=4)
      for link in links:
        require(link.kind==JString and lookupUrl(link.getStr))
        row.sources.add link.getStr
    if item.hasKey("handoff"):
      let h=item{"handoff"}
      let ticket=LookupTicket(id:h.field("id"),url:h.field("url"),
        revision:h{"revision"}.getBiggestInt,expires:h{"expires"}.getBiggestInt,
        opened:(if h.hasKey("opened"): h.flag("opened") else: false))
      require(result.len==rows.len-1 and row.status in ["manual","verification"] and validId(ticket.id) and
        lookupUrl(ticket.url) and ticket.revision>0 and ticket.expires>0)
      row.ticket=ticket
    result.add row

proc ticket*(m:Message):LookupTicket =
  if m.lookup.len>0: result=m.lookup[^1].ticket

proc parseMessage*(j: JsonNode, scope: Scope): Message =
  require(j.field("botId") == scope.bot and j.field("sessionId", "default", true) == scope.session)
  result.id = j.historyId("id")
  if scope.message != "": require(validId(scope.message) and result.id == scope.message)
  result.run = j.field("runId", optional=true)
  if result.run != "": require(validId(result.run))
  if scope.run != "": require(result.run == scope.run)
  result.reminder = j.field("reminderPlanId",optional=true)
  if result.reminder != "": require(validId(result.reminder))
  result.quote = j.field("quoteId",optional=true)
  result.quoteCreated = j.field("quoteCreated",optional=true)
  result.material = j.field("materialName",optional=true)
  result.usesSource = if j.hasKey("usesSource"):j.flag("usesSource") else:false
  result.bookmarked = j{"bookmarked"}.getBool()
  result.forwarded = j{"forwarded"}.getBool()
  result.routing = j.field("routingRevision",optional=true)
  result.replyModel = j.field("replyModel",optional=true)
  result.fallbackAllowed = j{"fallbackAllowed"}.getBool()
  result.fallbackFrom = j.field("fallbackFrom",optional=true)
  result.answerId = j.field("answerId",optional=true)
  let answers = j{"answers"}
  if answers != nil:
    require(answers.kind == JArray and answers.len <= 32)
    for answer in answers:
      let id = answer.field("id")
      require(validId(id))
      result.answers.add (id, answer.field("model",optional=true))
  result.taskDelivery=j.field("taskDeliveryId",optional=true)
  require(result.taskDelivery=="" or validId(result.taskDelivery))
  require(result.quote.len <= 128 and result.quoteCreated.len <= 96 and
    result.material.runeLen <= 120)
  result.content = j.field("content")
  result.created = j.field("createdAt")
  result.reply = j.field("reply", optional=true)
  result.status = j.field("replyStatus", optional=true)
  require(result.content.runeLen in 1..4000 and result.reply.runeLen <= 16000 and
    result.created.len in 1..96)

  if j.hasKey("lookup"): result.lookup=j{"lookup"}.lookupSteps()
  let selection = j{"document"}
  if selection != nil:
    result.documentIds = selection.selectionDocumentIds()
    result.documentSelection = $selection
    result.documentId = result.documentIds[0]
    require(j.flag("usesSource") and result.material == "" and result.quote == "" and result.reminder == "")
  let sources = j{"documentSources"}
  if sources != nil:
    require(sources.kind == JArray and sources.len <= maxDocumentParts*maxSelectedDocuments)
    var groups:seq[string]
    var first:DocumentSource
    var previous = 0
    for row in sources:
      let cite = row.documentSource(scope)
      if first.id != cite.id:
        require(cite.id notin groups and groups.len < maxSelectedDocuments)
        groups.add cite.id
        first = cite
        previous = 0
      require(cite.segment > previous and cite.name == first.name and cite.area == first.area)
      result.documentSources.add cite
      previous = cite.segment
    if groups.len>0:
      require(j.flag("usesSource") and result.material == "" and result.quote == "" and result.reminder == "")
      if result.documentIds.len==0:
        result.documentIds=groups
        result.documentId=groups[0]
      else: require(groups==result.documentIds)


const
  quoteLimit* = 40
  quoteNotInPage* = "引用的消息不在当前页"
  quoteUnavailable* = "引用原文不可用"

proc flattenQuote*(value: string): string =
  ## Single-line quote excerpt: collapse Unicode whitespace runs, trim and cut
  ## on a rune boundary. Only the user's own content is used.
  var pending = false
  for rune in value.runes:
    if rune.isWhiteSpace:
      pending = result.len > 0
    else:
      if pending: result.add ' '
      pending = false
      result.add rune.toUTF8
  if result.runeLen > quoteLimit:
    result = result.runeSubStr(0, quoteLimit) & "…"

proc quoteForComposer*(rows: openArray[Message], id: string): string =
  ## Composer preview for the selected message on the loaded page only.
  if id == "": return quoteNotInPage
  for row in rows:
    if row.id == id:
      let excerpt = flattenQuote(row.content)
      if excerpt == "": return quoteUnavailable
      return "引用：" & excerpt
  quoteNotInPage

proc quoteForMessage*(rows: openArray[Message], id, created: string): string =
  ## Timeline excerpt: trust the loaded row only when the server recorded
  ## quoteCreated matches its createdAt; a missing timestamp cannot prove it.
  if id == "" or created == "": return quoteUnavailable
  var seen = false
  for row in rows:
    if row.id == id:
      seen = true
      if row.created == created:
        let excerpt = flattenQuote(row.content)
        if excerpt == "": return quoteUnavailable
        return "引用：" & excerpt
  if seen: quoteUnavailable else: quoteNotInPage

const pageSize* = 16
proc fitPage*(page: var Page) =
  # Leave room under Leaf's 256 KiB window for a new streaming answer
  # (16k Unicode scalars) and captions. Never split a turn across pages.
  var bytes = 0
  for i in countdown(page.rows.high, 0):
    bytes += page.rows[i].content.len + page.rows[i].reply.len
    if bytes > 160*1024 or page.rows.len - i > pageSize:
      page.rows = page.rows[i+1..^1]
      page.before = page.rows[0].id
      break

proc history*(j: JsonNode, scope: Scope): Page =
  require(j.field("sessionId") == scope.session)
  result.configured = j.flag("modelConfigured")
  let rows = j{"messages"}
  require(rows != nil and rows.kind == JArray and rows.len <= pageSize)
  var ids: HashSet[string]
  for row in rows:
    let msg = row.parseMessage(Scope(bot:scope.bot, session:scope.session))
    require(not ids.containsOrIncl(msg.id))
    result.rows.add msg
  if j.flag("hasMore"):
    result.before = j.historyId("nextBefore")
    require(result.rows.len > 0 and result.before == result.rows[0].id)
  result.fitPage()

proc feed*(s: var Events, chunk: string, frameLimit=512*1024): seq[Frame] =
  # HTTP chunk boundaries are unrelated to either UTF-8 or SSE lines.
  s.pending.add chunk
  var start = 0
  while true:
    let stop = s.pending.find('\n', start)
    if stop < 0: break
    var line = s.pending[start..<stop]
    start = stop + 1
    if line.endsWith("\r"): line.setLen(line.len - 1)
    if line.len == 0:
      if s.payload != "":
        require(s.kind in ["delta","done","error","lookup"] and validateUtf8(s.payload) == -1)
        result.add Frame(kind:s.kind, data:parseJson(s.payload))
      s.payload = ""
      s.kind = ""
    elif line.startsWith("event:"):
      s.kind = strutils.strip(line[6..^1])
    elif line.startsWith("data:"):
      s.payload.add line[5..^1] & "\n"
    require(s.payload.len <= frameLimit)
  s.pending = s.pending[start..^1]
  require(s.pending.len <= frameLimit)

proc accepts*(m: Model, epoch: uint64): bool = m.epoch == epoch
proc bindVerified*(m:var Model,token:string) =
  if m.binding.server!=m.server or m.binding.username!=m.username:
    m.recents.setLen(0)
    m.groups=GroupDesk()
    m.groupRows.setLen(0)
    m.groupComposers.setLen(0)
  m.binding=Binding(server:m.server,username:m.username,token:token)
  m.token=token

proc reminderIntent*(m:Model):bool =
  if m.quote!="" or m.material.name!="" or m.asChat:return false
  let t=unicode.strip(m.draft)
  if t.runeLen>4000 or "提醒" notin t or t.startsWith("记住"):return false
  for word in ["谢谢","感谢","怎么","如何","什么","功能","样式","原理","刚才","之前的","写一条提醒"]:
    if word in t:return false
  if not t.endsWith("?") and not t.endsWith("？"):
    for word in ["创建提醒","新建提醒","设置提醒","设个提醒","定个提醒","设一个提醒"]:
      if word in t:return true
  if "提醒我" in t:
    for word in ["今天","明天","后天","周","星期","早上","下午","晚上","点","分钟","小时",":","："]:
      if word in t:return true
    if t.endsWith("?") or t.endsWith("？"):return false
    for verb in ["去","要","别忘","记得","买","吃","喝","关","交","打","看","带","开会","取","起床","睡觉"]:
      if ("提醒我" & verb) in t:return true

proc navigationLocked*(m:Model):bool =
  m.phase in {signingIn,registering,restoring,signingOut,posting,editing,checking,stopping,exporting,
    savingModelConfig, chatAction, modelTool} or (m.phase==groupWork and m.groups.call.action notin {groupDirectory,groupRead,groupStatus,groupAcknowledge}) or
    (m.phase == documentWork and m.documents.work.kind in {docUpload,docCopy,docDelete}) or
    m.checkFrom in {posting,editing,streaming}

proc canShortcut*(m:Model):bool =
  not m.navigationLocked and m.phase==idle and not m.editingRole and
    m.panel in {home,navigation,management,search} and (m.token=="" or m.bound)

proc escapeAction*(m:Model,writing:bool):EscapeAction =
  if m.navigationLocked: return ignoreKey
  if writing and m.panel==home and not m.editingRole and m.bound and not m.older and
      (m.phase==streaming or (m.phase in {idle,recovering} and m.page.rows.len>0 and
      m.page.rows[^1].status=="running")): return stopGeneration
  return returnPanel

proc saveDraft*(m:var Model) =
  if m.scope.session == "" or not m.bound: return
  for i in countdown(m.drafts.high,0):
    let d = m.drafts[i]
    if (d.server,d.username,d.bot,d.session) == (m.server,m.username,m.scope.bot,m.scope.session):
      m.drafts.delete(i)
  if m.draft != "" or m.quote != "" or m.material.name != "":
    m.drafts.add Draft(server:m.server,username:m.username,bot:m.scope.bot,session:m.scope.session,
      text:m.draft,quote:m.quote,attachment:m.material)

proc recent*(m:Model,bot:string):Recent =
  if not m.bound:return
  for item in m.recents:
    if item.bot==bot:result=item
  if bot!=m.scope.bot or not m.ready:return
  if result.session!=m.scope.session:result=Recent(bot:bot,session:m.scope.session)
  if m.older:return # An older page is not the latest message.
  result.preview=""
  result.created=""
  if m.page.rows.len>0:
    let last=m.page.rows[^1]
    let value=if last.reply!="":last.reply else:last.content
    result.preview=value.runeSubStr(0,64)
    result.created=last.created

proc forgetRecent*(m:var Model,bot:string) =
  for i in countdown(m.recents.high,0):
    if m.recents[i].bot==bot:m.recents.delete(i)

proc rememberChat*(m:var Model) =
  if not m.bound or not m.ready or m.scope.session=="":return
  let item=m.recent(m.scope.bot)
  m.forgetRecent(item.bot)
  if m.recents.len>=32:m.recents.delete(0)
  m.recents.add item

proc shareable*(m: Message): bool =
  not (m.usesSource or m.forwarded) and m.status != "running" and m.lookup.len == 0 and
    m.documentId == "" and m.material == "" and m.quote == "" and m.reminder == "" and m.taskDelivery == ""

proc selectChat*(m: var Model, bot, session: string) =
  if m.navigationLocked:return
  inc m.epoch
  inc m.reset
  m.saveDraft()
  m.rememberChat()
  inc m.revision
  m.desk = Desk()
  m.modelEditor = ModelEditor()
  m.modelTools = ModelTools()
  m.documents = DocumentDesk()
  m.documentPost = DocumentPost()
  m.documentReceiptHold = false
  m.exportPath = ""
  m.exportChooser = 0
  m.earlySummary = ""
  m.forwarding = @[]
  m.forwardConfirm = ""
  m.forwardContent = ""
  m.forwardSessions = @[]
  m.branchId = ""
  m.switchChoice = Choice()
  m.autoLookup = false
  m.lookupPost = false
  m.handoffTarget = LookupTicket()
  m.asChat=false
  m.pdfPath = ""
  m.editText = ""
  if bot != m.scope.bot:
    m.alerts=Alerts(enabled:m.alerts.enabled)
    m.sessions = @[]
    m.historyFilter.clear()
  m.sync = ChatSnapshot()
  m.scope = Scope(bot:bot, session:session)
  m.page = Page()
  m.ready = false
  m.older = false
  m.pageReadFailed = false
  m.draft = ""
  m.quote = ""
  m.material = Material()
  for d in m.drafts:
    if (d.server,d.username,d.bot,d.session) == (m.server,m.username,bot,session):
      m.draft = d.text
      m.quote = d.quote
      m.material = d.attachment
  m.editId = ""
  m.panel = home
  m.recoveries = 0
  m.query = ""
  m.partial = false
  m.hits = @[]
  m.historySearch = HistorySearch()
  m.selected = ""
  m.sourceListPage = 0
  m.locate = ""
  m.editingRole = false
  m.importingRole = false
  m.importText = ""
  m.importedRole = BotShare()
  m.roleName = ""
  m.instructions = ""
  m.note = ""
  m.phase = idle
  m.checkFrom = idle

proc clearAccount*(m: var Model) =
  m = Model(epoch:m.epoch + 1, reset:m.reset + 1, dark:m.dark, revision:m.revision+1, compact:m.compact, server:m.server,servers:m.servers,width:m.width,height:m.height)
