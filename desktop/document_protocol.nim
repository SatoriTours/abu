# Included by protocol: the document wire types are also part of chat history.
const
  maxDocumentFile* = 4 * 1024 * 1024
  maxDocumentText* = 256 * 1024
  maxDocumentParts* = 512
  maxSelectedDocuments* = 4
  maxDocumentPromptRunes = 524288
  maxDocumentMessages = 198
  documentChunkRunes = 3800
  documentReviewParts* = 12

proc documentId(id:string):bool =
  id.len >= 30 and id.startsWith("doc-") and validId(id)

proc documentName*(name:string):bool =
  if validateUtf8(name) != -1 or name.runeLen notin 1..120 or unicode.strip(name) != name:
    return false
  for r in name.runes:
    if r.int in 127..159 or r.int in 0x200b..0x200f or r.int in 0x202a..0x202e or
        r.int in 0x2060..0x206f or r.int in [0x061c,0xfeff]: return false
  name.find({'/','\\',':','\0'..'\x1f','\x7f'}) < 0

proc documentArea(value:string):DocumentArea =
  case value
  of "temporary": temporaryDocs
  of "library": libraryDocs
  else: raise newException(ValueError,"invalid document scope")

proc documentMode(value:string):bool = value in ["ask","summarize","compare"]

proc documentPath*(r:DocumentRequest, scope:Scope):string =
  template encoded(x:string):string = encodeUrl(x,usePlus=false)
  result = "chat/documents"
  case r.kind
  of docList,docUpload: discard
  of docSearch: result.add "/search"
  of docRead,docCopy,docDelete,docPreview:
    if r.kind == docPreview:
      require(validId(scope.bot) and validId(scope.session))
      if r.selected.len>0:
        require(r.id=="" and r.selected.len<=maxSelectedDocuments)
        return result & "/preview"
      require(documentId(r.id))
      return result & "/" & encoded(r.id) & "/preview"
    require(documentId(r.id))
    result.add "/" & encoded(r.id)
    if r.kind == docCopy: result.add "/library"
  else: require(false)
  if r.area == libraryDocs:
    require(r.kind != docCopy)
    result.add "?scope=library"
  else:
    require(validId(scope.bot) and validId(scope.session))
    result.add "?botId=" & encoded(scope.bot) & "&sessionId=" & encoded(scope.session)
  case r.kind
  of docRead:
    require(r.offset in 0..maxDocumentParts and r.limit in 1..50)
    result.add "&offset=" & $r.offset & "&limit=" & $r.limit
  of docSearch:
    require(validateUtf8(r.query) == -1 and '\0' notin r.query and r.query.runeLen in 1..120)
    result.add "&q=" & encoded(r.query)
    if r.mode=="question":result.add "&mode=question"
    if r.folder!="":result.add "&folder=" & encoded(r.folder)
    if r.id != "":
      require(documentId(r.id))
      result.add "&documentId=" & encoded(r.id)
  of docUpload:
    require(documentName(r.name) and validId(r.key) and r.raw.len in 1..maxDocumentFile)
    result.add "&name=" & encoded(r.name) & "&uploadId=" & encoded(r.key)
    if r.folder!="":result.add "&folder=" & encoded(r.folder)
    if r.ocr!="":result.add "&ocr=" & encoded(r.ocr)
  of docCopy:
    require(validId(r.key))
    result.add "&uploadId=" & encoded(r.key)
  else: discard

proc boundedInt(j:JsonNode, key:string, low,high:int, optional=false):int =
  let v = j{key}
  if optional and v == nil: return 0
  require(v != nil and v.kind == JInt and v.getBiggestInt in int64(low)..int64(high))
  int(v.getBiggestInt)

proc documentInfo*(j:JsonNode):DocumentInfo =
  result.id = j.field("id")
  result.name = j.field("name")
  result.format = j.field("format")
  result.folder = j.field("folderId",optional=true)
  result.area = documentArea(j.field("scope"))
  result.created = j.field("createdAt")
  result.count = j.boundedInt("segmentCount",1,maxDocumentParts)
  result.bytes = j.boundedInt("textBytes",1,maxDocumentText)
  require(documentId(result.id) and documentName(result.name) and result.format in ["txt","md","csv","docx","pdf"] and
    result.created.len in 1..96)

proc documentListResult*(j:JsonNode, area:DocumentArea):seq[DocumentInfo] =
  let rows = j{"documents"}
  require(rows != nil and rows.kind == JArray and rows.len <= (if area == libraryDocs: 32 else: 8))
  var ids: HashSet[string]
  for row in rows:
    let item = row.documentInfo()
    require(item.area == area and not ids.containsOrIncl(item.id))
    result.add item

proc documentPart(j:JsonNode):DocumentPart =
  result.segment = j.boundedInt("segment",1,maxDocumentParts)
  result.page = j.boundedInt("page",1,high(int32).int,optional=true)
  result.ocr = j{"ocr"}.getBool()
  result.text = j.field("text")
  require(result.text.runeLen in 1..1000)

proc documentPage*(j:JsonNode, r:DocumentRequest):DocumentPage =
  result.info = j.documentInfo()
  require(result.info.id == r.id and result.info.area == r.area and r.offset >= 0 and r.limit in 1..50)
  let rows = j{"segments"}
  let count = max(0,min(result.info.count-r.offset,r.limit))
  require(rows != nil and rows.kind == JArray and rows.len == count)
  for row in rows:
    let part = row.documentPart()
    require(part.segment == r.offset + result.parts.len + 1)
    result.parts.add part
  let endOffset = r.offset + count
  result.next = -1
  if endOffset < result.info.count:
    result.next = j.boundedInt("nextOffset",1,maxDocumentParts-1)
    require(result.next == endOffset)
  else: require(not j.hasKey("nextOffset"))

proc documentSource(j:JsonNode,scope:Scope):DocumentSource =
  result.id = j.field("documentId")
  result.name = j.field("name")
  result.ocr = j{"ocr"}.getBool()
  require(documentId(result.id) and documentName(result.name))
  result.area = documentArea(j.field("scope"))
  result.segment = j.boundedInt("segment",1,maxDocumentParts)
  result.page = j.boundedInt("page",1,high(int32).int,optional=true)
  if result.area == temporaryDocs:
    result.bot = scope.bot
    result.session = scope.session

proc sourceRequest*(source:DocumentSource, scope:Scope):DocumentRequest =
  require(documentId(source.id) and source.segment in 1..maxDocumentParts and
    (source.area == libraryDocs or (validId(scope.bot) and validId(scope.session) and
      source.bot == scope.bot and source.session == scope.session)))
  DocumentRequest(kind:docRead,area:source.area,id:source.id,offset:source.segment-1,limit:1,page:source.page)

proc documentHits*(j:JsonNode,r:DocumentRequest,scope:Scope):seq[DocumentHit] =
  let rows = j{"hits"}
  require(rows != nil and rows.kind == JArray and rows.len <= 30)
  for row in rows:
    let cite = row.documentSource(scope)
    let excerpt = row.field("excerpt")
    require(cite.area == r.area and (r.id == "" or r.id == cite.id) and excerpt.runeLen in 1..1000)
    result.add DocumentHit(source:cite,excerpt:excerpt)

proc selectionDocumentIds*(j:JsonNode):seq[string] =
  require(j!=nil and j.kind==JObject and j.len==5)
  let multi=j.hasKey("documentIds")
  if multi:
    let ids=j{"documentIds"}
    require(ids.kind==JArray and ids.len in 1..maxSelectedDocuments and not j.hasKey("id"))
    for row in ids:
      require(row.kind==JString and documentId(row.getStr) and row.getStr notin result)
      result.add row.getStr
  else:
    let id=j.field("id")
    require(documentId(id))
    result.add id
  let model=j.field("modelId")
  let dest=j.field("destinationId")
  let seal=j.field("selectionId")
  let mode=j.field("mode")
  let maxOrdinals=(maxDocumentParts+ord(multi))*2*result.len
  require(documentMode(mode) and (mode!="compare" or result.len>=2) and
    (model=="" or validId(model)) and dest.len in 1..128 and
    seal.len in 46..((32+maxOrdinals)*4+2) div 3 and seal.allCharsInSet(idChars))

proc selectionDocumentId*(j:JsonNode):string = j.selectionDocumentIds()[0]

proc documentPreviewBody*(r:DocumentRequest,scope:Scope,target:Choice):string =
  require(validId(scope.bot) and validId(scope.session) and target.label != "" and
    target.destination.len in 1..128 and documentMode(r.mode) and
    validateUtf8(r.question) == -1 and '\0' notin r.question and
    not r.question.isSpace and r.question.runeLen in 1..4000)
  var body = %*{"botId":scope.bot,"sessionId":scope.session,"mode":r.mode,"content":r.question,
    "modelId":target.id,"destinationId":target.destination}
  if r.selected.len>0:
    var ids:seq[string]
    for info in r.selected:
      require(documentId(info.id) and info.id notin ids)
      ids.add info.id
    require(ids.len<=maxSelectedDocuments and (r.mode!="compare" or ids.len>=2))
    body["documentIds"] = %ids
  else:require(r.mode!="compare")
  result = $body
  require(result.len<=24*1024)

proc documentPreview*(j:JsonNode,r:DocumentRequest,target:Choice):DocumentPreview =
  let selection = j{"selection"}
  let multi = r.selected.len>0
  require(selection!=nil and selection.hasKey("documentIds")==multi and
    selection.field("mode") == r.mode and selection.field("modelId") == target.id and
    selection.field("destinationId") == target.destination)
  let ids = selection.selectionDocumentIds()
  let documents = if multi: j{"documents"} else: %*[j]
  require(documents!=nil and documents.kind==JArray and documents.len==ids.len)
  if multi:
    require(ids.len==r.selected.len)
  else: require(ids == @[r.id])
  let seal = selection.field("selectionId")
  let bytes = decode(seal.replace('-','+').replace('_','/') & repeat('=',(4-seal.len mod 4) mod 4))
  var offset, characters, chunk:int
  var chunks=1
  proc readOrdinal():int =
    require(offset+2<=bytes.len-32)
    result=ord(bytes[offset])*256+ord(bytes[offset+1])
    offset+=2
  for i in 0..<documents.len:
    let group=documents[i]
    let info=group{"document"}.documentInfo()
    require(info.id==ids[i] and (if multi: info==r.selected[i] else: info.area==r.area))
    let rows=group{"segments"}
    require(rows!=nil and rows.kind==JArray and
      (if r.mode=="ask":rows.len in 1..min(6,info.count) else:rows.len==info.count))
    if multi:require(readOrdinal()==rows.len)
    var value=DocumentPage(info:info,next: -1)
    var previous, textBytes:int
    for row in rows:
      let part=row.documentPart()
      require(part.segment==readOrdinal() and part.segment in (previous+1)..info.count and
        (if info.format=="pdf":part.page>0 else:part.page==0))
      if r.mode!="ask":require(part.segment==previous+1)
      previous=part.segment
      textBytes+=part.text.len
      # The same per-part header and chunk boundary as Go's documentPrompt.
      let header="\n资料 " & $(i+1) & "：" & info.name & "，第 " & $part.segment & " 段" &
        (if part.page>0:"（第 " & $part.page & " 页）" else:"") & "\n"
      let length=header.runeLen+part.text.runeLen
      characters+=length
      if chunk+length>documentChunkRunes:
        inc chunks
        chunk=0
      chunk+=length
      value.parts.add part
    require(textBytes<=info.bytes and (r.mode=="ask" or textBytes==info.bytes))
    result.groups.add value
  require(characters<=maxDocumentPromptRunes and chunks<=maxDocumentMessages and offset+32==bytes.len)
  result.info=result.groups[0].info
  result.parts=result.groups[0].parts
  result.target = target
  result.selection = $selection

proc reviewCount*(p:DocumentPreview):int =
  for group in p.groups:
    result+=(group.parts.len+documentReviewParts-1) div documentReviewParts

proc discardDocumentPreview*(m:var Model) =
  m.documents.reviewPage = 0
  m.documents.grant = DocumentGrant()
  if m.documents.view == documentReview: m.documents.view = documentQuestion

proc freezeDocument*(m:var Model,call:DocumentRequest,value:DocumentPreview) =
  m.documents.grant = DocumentGrant(epoch:m.epoch,binding:m.binding,bot:m.scope.bot,
    session:m.scope.session,routing:m.sessionChoice.routing,call:call,preview:value)
  m.documents.reviewPage=0
  m.documents.view = documentReview

proc documentAuthorized*(m:Model,epoch:uint64):bool =
  let g = m.documents.grant
  let d = m.documents
  g.preview.selection != "" and m.panel == documentsPanel and d.view == documentReview and
    m.phase == idle and m.checkFrom == idle and m.ready and m.page.configured and not m.older and
    not (m.page.rows.len > 0 and m.page.rows[^1].status == "running") and not m.editingRole and
    m.bound and m.binding == g.binding and m.epoch == epoch and g.epoch == epoch and
    m.scope.bot == g.bot and m.scope.session == g.session and m.sessionChoice.routing == g.routing and
    (if g.call.selected.len>0:d.selected==g.call.selected else:d.id == g.call.id and d.area == g.call.area) and
    d.mode == g.call.mode and d.question == g.call.question and d.questionPage == g.call.page and
    (if g.call.selected.len>0 or g.preview.reviewCount>1:d.reviewPage>=g.preview.reviewCount else:true) and
    m.activeModel == g.preview.target and m.quote == "" and m.material.name == "" and m.pdfPath == ""
