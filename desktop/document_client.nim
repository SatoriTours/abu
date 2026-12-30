# Included by client; only this UI-thread state machine can enqueue a document job.
proc documentFeedback(status:int,code:string,op:DocumentOp):string =
  case code
  of "document_not_found": "文档已删除或不可用"
  of "bot_not_found","session_not_found": "原角色或会话已不可用，请回到聊天刷新"
  of "pdf_encrypted": "PDF 已加密。请选用未加密的 PDF"
  of "pdf_ocr_unavailable": "服务器缺少 Tesseract 或所选语言包，可修复后按原回执重试"
  of "pdf_ocr_no_text": "至少一页无法识别文字，整份文件未入库，请检查扫描和语言"
  of "pdf_ocr_limit": "超过 12 个扫描页，请拆分 PDF"
  of "pdf_ocr_failed": "本地 OCR 失败，整份文件未入库"
  of "pdf_no_text": "PDF 没有可提取的文字。扫描件可先做文字识别，或在「材料」中选发单页"
  of "pdf_extraction_timeout": "整本 PDF 提取超时。可稍后手动重试，或拆分文档后重新导入"
  of "pdf_extraction_unavailable": "整本 PDF 提取不可用（501）；请用原有「材料」入口预览并选发单页"
  of "document_limit": "超出文档限制（文件 4 MiB、解析文本 256 KiB、最多 512 段）"
  of "invalid_document_name": "文件名无效，请改用不含路径或控制字符的名称"
  of "unsupported_document_format": "文档仅支持 TXT、Markdown、CSV、DOCX 和可完整提取文字的 PDF"
  of "local_document_unreadable": "无法读取本地普通文件，文件可能已改变或不可用"
  of "invalid_document","empty_document","unsafe_document": "没有可安全读取的正文：文件为空、损坏或格式无效"
  of "document_quota": "文档或导入回执额度已满（账号 32 份、会话 8 份、持久回执 4096）"
  of "document_busy": "服务器正忙，可以稍后手动重试"
  of "document_upload_conflict": "原操作键与文件、范围不符，或原文档已删除。不会重建原文档"
  of "document_in_use": "文档正在生成回复；请等回复结束，或回到聊天停止后再删除"
  of "document_no_match": "没有实质命中，未调用模型。请用原文中更明确的关键词"
  of "document_summary_limit": "全文超出总结或比较上限，未截断、未调用模型"
  of "document_scope_changed","document_selection_changed","material_model_changed",
      "session_model_unavailable","document_repreview_required":
    "文档、会话或模型目标已变化或不可用，请刷新后重新预览确认"
  of "reply_in_progress": "该会话已有回复在进行，请先核对历史"
  else:
    case status
    of 404,405: (if op == docList: "此服务器未提供文档接口；原有材料和 PDF 单页不受影响"
                 else: "文档接口或原位置不可用，请刷新核对")
    of 501: "此服务器不支持这项文档操作（501），不会改用旧附件"
    of 413: "超出文档大小限制"
    of 415: "服务器不支持此文档格式"
    of 429: "服务器正忙，可以稍后手动重试"
    of 409: "文档或目标发生冲突，请刷新核对"
    else: "无法核实文档操作，请检查连接或刷新"

proc newDocumentDesk(m:Model,area=temporaryDocs,source=DocumentSource()):DocumentDesk =
  DocumentDesk(owner:m.binding,bot:m.scope.bot,session:m.scope.session,area:area,source:source)

proc canUseDocuments*(m:Model):bool =
  let d = m.documents
  m.panel == documentsPanel and m.bound and d.owner == m.binding and
    d.bot == m.scope.bot and d.session == m.scope.session and m.ready and
    m.phase == idle and m.checkFrom == idle and d.chooser == 0

proc documentJob(m:var Model,call:DocumentRequest,path="") =
  if not m.canUseDocuments: return
  inc m.epoch
  m.documents.work = call
  m.phase = documentWork
  submit Job(phase:documentWork,epoch:m.epoch,server:m.server,username:m.username,
    token:m.token,binding:m.binding,scope:m.scope,document:call,before:path)

proc listDocuments(m:var Model,keepNote=false) =
  if not m.canUseDocuments: return
  m.discardDocumentPreview()
  m.documents.refreshDue = false
  m.documents.listReady = false
  if not keepNote: m.note = ""
  m.documentJob(DocumentRequest(kind:docList,area:m.documents.area))

proc refreshDocuments*(m:var Model) =
  if m.panel != documentsPanel or not m.bound: return
  m.discardDocumentPreview()
  if m.canUseDocuments: m.listDocuments()
  else: m.documents.refreshDue = true

proc openDocuments*(m:var Model) =
  if m.panel != home or not m.bound or not m.ready or m.phase != idle or m.checkFrom != idle: return
  m.documents = m.newDocumentDesk()
  m.panel = documentsPanel
  m.documentReceiptHold = true
  m.listDocuments()

proc leaveDocuments*(m:var Model) =
  if m.panel != documentsPanel or m.navigationLocked: return
  if m.phase == documentWork:
    inc m.epoch
    invalidate(m.epoch)
    m.phase = idle
  let fromSource = m.documents.source.id != ""
  m.documents = DocumentDesk()
  m.note = ""
  m.panel = if fromSource: reading else: home

proc documentRange*(m:var Model,area:DocumentArea) =
  if not m.canUseDocuments or m.documents.source.id != "" or m.documents.area == area: return
  let picked = m.documents.selected
  m.documents = m.newDocumentDesk(area)
  m.documents.selected = picked
  m.listDocuments()

proc documentListView*(m:var Model) =
  if not m.canUseDocuments or m.documents.source.id != "": return
  let area = m.documents.area
  let picked = m.documents.selected
  m.documents = m.newDocumentDesk(area)
  m.documents.selected = picked
  m.listDocuments()

proc documentReadAt(m:var Model,id:string,offset,limit:int,page=0) =
  if not m.canUseDocuments: return
  m.discardDocumentPreview()
  m.documents.page = DocumentPage(next: -1)
  m.documents.hits = @[]
  m.documents.searched = false
  m.documents.view = documentRead
  m.documents.id = id
  m.note = ""
  m.documentJob(DocumentRequest(kind:docRead,area:m.documents.area,id:id,offset:offset,limit:limit,page:page))

proc readListedDocument*(m:var Model,id:string,epoch:uint64) =
  if not m.canUseDocuments or m.epoch != epoch or m.documents.view != documentList: return
  for item in m.documents.list:
    if item.id == id:
      m.documentReadAt(id,0,20)
      return

proc nextDocumentPage*(m:var Model,epoch:uint64,offset:int) =
  let d = m.documents
  if not m.canUseDocuments or m.epoch != epoch or d.view != documentRead or d.page.info.id != d.id or
      offset < 0: return
  m.documentReadAt(d.id,offset,20)

proc documentQuery*(m:var Model,value:string,epoch:uint64) =
  if not m.canUseDocuments or m.epoch != epoch or m.documents.view notin {documentList,documentRead}:return
  m.documents.query = value
  m.documents.hits = @[]
  m.documents.searched = false

proc searchDocuments*(m:var Model,onlyCurrent=false) =
  if not m.canUseDocuments: return
  let query = unicode.strip(m.documents.query)
  if validateUtf8(query) != -1 or '\0' in query or query.runeLen notin 1..120:
    m.note = "请输入 1–120 字关键词"
    return
  m.documents.hits = @[]
  m.documents.searched = false
  m.note = ""
  m.documentJob(DocumentRequest(kind:docSearch,area:m.documents.area,query:query,
    id:(if onlyCurrent: m.documents.id else: ""),mode:"question",folder:m.documents.folder))

proc openDocumentHit*(m:var Model,hit:DocumentHit,epoch:uint64) =
  if not m.canUseDocuments or m.epoch != epoch or hit notin m.documents.hits: return
  try:
    let call = hit.source.sourceRequest(m.scope)
    m.documentReadAt(call.id,call.offset,call.limit,call.page)
  except ValueError: m.note = "原文位置不可用，请重新搜索"

proc openDocumentSource*(m:var Model,msg:Message,cite:DocumentSource,epoch:uint64) =
  if m.phase != idle or m.checkFrom != idle or not m.bound or not m.ready or m.epoch != epoch or
      m.panel != reading or m.selected != msg.id or cite notin msg.documentSources: return
  for row in m.page.rows:
    if row.id == msg.id and row.created == msg.created and cite in row.documentSources:
      try:
        let call = cite.sourceRequest(m.scope)
        m.documents = m.newDocumentDesk(cite.area,cite)
        m.panel = documentsPanel
        m.documentReceiptHold = true
        m.documentReadAt(call.id,call.offset,call.limit,call.page)
      except ValueError: m.note = "原文位置不可用"
      return
  m.note = "原消息或其位置已变化，请重新查看"

proc startDocumentPicker*(m:var Model):uint64 =
  let d=m.documents
  if not m.canUseDocuments or not d.listReady or
    (d.view!=documentList and (d.view!=documentWrite or d.write.kind!=docUpload or d.attemptedUpload or d.write.batch.len>=8)): return
  inc m.epoch
  m.documents.chooser = m.epoch
  m.note = ""
  m.epoch

proc pickedDocument*(m:var Model,serial:uint64,path:string) =
  if m.panel != documentsPanel or not m.bound or m.phase != idle or m.epoch != serial or
      serial == 0 or m.documents.chooser != serial: return
  m.documents.chooser = 0
  if path != "":
    if m.documents.view==documentList:
      m.documents.write=DocumentRequest()
      m.documents.attemptedUpload=false
      m.documents.report = @[]
    m.documentJob(DocumentRequest(kind:docLoadFile,area:m.documents.area),path)
  elif m.documents.refreshDue:
    m.listDocuments()

proc stageDocumentWrite*(m:var Model,kind:DocumentOp,epoch:uint64) =
  let d = m.documents
  if not m.canUseDocuments or m.epoch != epoch or d.view != documentRead or
      d.source.id != "" or d.id == "" or d.page.info.id != d.id or kind notin {docCopy,docDelete} or
      (kind == docCopy and d.area != temporaryDocs): return
  inc m.epoch
  m.documents.write = DocumentRequest(kind:kind,area:d.area,id:d.id,name:d.page.info.name,
    key:(if kind == docCopy: newId() else: ""))
  m.documents.view = documentWrite
  m.note = ""

proc confirmDocumentWrite*(m:var Model,epoch:uint64) =
  let d = m.documents
  if not m.canUseDocuments or m.epoch != epoch or d.view != documentWrite or
      d.write.kind notin {docUpload,docCopy,docDelete} or d.area != d.write.area: return
  m.note = ""
  if d.write.kind==docUpload:m.documents.attemptedUpload=true
  m.documentJob(d.write)

proc toggleDocumentPick*(m:var Model,info:DocumentInfo,epoch:uint64) =
  let d=m.documents
  if not m.canUseDocuments or m.epoch!=epoch or d.view notin {documentList,documentRead}:return
  if info notin d.list and info!=d.page.info:return
  for i,item in d.selected:
    if item.id==info.id:
      m.documents.selected.delete(i)
      return
  if d.selected.len==maxSelectedDocuments:
    m.note="一次最多选择 4 份文档"
    return
  m.documents.selected.add info
  m.note=""

proc removeDocumentPick*(m:var Model,info:DocumentInfo,epoch:uint64) =
  if not m.canUseDocuments or m.epoch!=epoch or m.documents.view notin {documentList,documentQuestion}:return
  for i,item in m.documents.selected:
    if item==info:
      m.documents.selected.delete(i)
      m.discardDocumentPreview()
      if m.documents.view==documentQuestion and m.documents.selected.len==0:m.documentListView()
      return

proc orderDocumentPick*(m:var Model,index,step:int,epoch:uint64) =
  if not m.canUseDocuments or m.epoch!=epoch or m.documents.view notin {documentList,documentQuestion}:return
  let last=m.documents.selected.high
  if index in 0..last and step in [-1,1] and index+step in 0..last:
    swap(m.documents.selected[index],m.documents.selected[index+step])
    m.discardDocumentPreview()

proc startSelectedQuestion*(m:var Model,epoch:uint64,mode:string) =
  let d=m.documents
  if not m.canUseDocuments or m.epoch!=epoch or d.view!=documentList or d.selected.len==0 or
      mode notin ["ask","summarize","compare"] or (mode=="compare" and d.selected.len<2) or
      m.older or m.running or not m.page.configured:return
  if not m.lookupEligible or m.pdfPath!="":
    m.note="请先在聊天里移除引用或普通材料，并退出提醒模式"
    return
  m.documents.id=""
  m.documents.questionPage=0
  m.documents.view=documentQuestion
  m.documents.mode=mode
  m.documents.question=case mode
    of "compare":"请比较这些文档的共同点、差异和依据。"
    of "summarize":"请总结这些文档的全文。"
    else:""

proc confirmDocumentPage*(m:var Model,epoch:uint64,index:int) =
  let d=m.documents
  if m.canUseDocuments and d.view==documentReview and epoch==m.epoch and
      d.grant.epoch==epoch and index==d.reviewPage and index<d.grant.preview.reviewCount:
    inc m.documents.reviewPage

proc startDocumentQuestion*(m:var Model,epoch:uint64,mode:string,page=0) =
  let d = m.documents
  if not m.canUseDocuments or m.epoch != epoch or m.older or not m.page.configured or m.running or
      d.view != documentRead or d.source.id != "" or d.id == "" or d.page.info.id != d.id or
      mode notin ["ask","summarize"]: return
  if m.quote != "" or m.material.name != "" or m.pdfPath != "":
    m.note = "文档不能与引用或普通材料一起发送。请返回聊天，明确移除后再试"
    return
  if page!=0:
    if mode!="ask" or d.page.info.format!="pdf":return
    var visible=false
    for part in d.page.parts:
      if part.page==page:visible=true
    if not visible:return
  m.documents.view = documentQuestion
  m.documents.questionPage=page
  m.documents.mode = mode
  m.documents.question = if mode == "summarize": "请总结这份文档的全文。"
    elif page>0: "关于第 " & $page & " 页，" else: ""
  m.note = ""

proc setDocumentQuestion*(m:var Model,value:string,epoch:uint64) =
  if not m.canUseDocuments or m.epoch != epoch or m.documents.view notin {documentQuestion,documentReview}: return
  m.discardDocumentPreview()
  m.documents.question = value

proc previewDocument*(m:var Model) =
  if not m.canUseDocuments or m.documents.view != documentQuestion or m.older or m.running or
      not m.page.configured or m.quote != "" or m.material.name != "" or m.pdfPath != "": return
  let d = m.documents
  if validateUtf8(d.question) != -1 or '\0' in d.question or d.question.isSpace or d.question.runeLen notin 1..4000:
    m.note = "请输入 1–4000 字的问题或总结指令"
    return
  m.note = ""
  let selection=if d.id=="": d.selected else: @[]
  m.documentJob(DocumentRequest(kind:docPreview,area:d.area,id:d.id,mode:d.mode,question:d.question,
    selected:selection,page:d.questionPage))

proc confirmDocument*(m:var Model,epoch:uint64) =
  if not m.documentAuthorized(epoch):
    if m.panel == documentsPanel:
      if m.documents.grant.epoch == epoch: m.discardDocumentPreview()
      m.note = "文档预览已失效，未发送。请重新预览确认"
    return
  if m.sessionChoice.archived: return
  let g = m.documents.grant
  let selection = parseJson(g.preview.selection)
  m.scope.message = newId()
  m.scope.run = newId()
  let body = %*{"id":m.scope.message,"botId":m.scope.bot,"sessionId":m.scope.session,
    "content":g.call.question,"document":selection}
  m.lookupPost=false
  m.autoLookup=false
  let ids=selection.selectionDocumentIds()
  m.documentPost = DocumentPost(content:g.call.question,id:ids[0],ids:ids,selection:g.preview.selection)
  m.documents = DocumentDesk()
  m.note = ""
  m.panel = home
  m.documentReceiptHold = false
  if m.sessionChoice.routing != "": body["routingRevision"] = %m.sessionChoice.routing
  m.request(posting,$body)

proc documentResult(m:var Model,u:Update) =
  if not m.canUseDocuments: return
  let call = m.documents.work
  let d = u.document
  m.documents.work = DocumentRequest()
  if call.area != m.documents.area: return
  if u.status != 200:
    m.note = documentFeedback(u.status,u.code,call.kind)
    if call.kind == docRead and m.documents.source.id != "":
      m.note = "原文已删除或不可用 · " & m.note
    if call.kind == docList:
      m.documents.list = @[]
      m.documents.page = DocumentPage(next: -1)
      m.documents.hits = @[]
      m.documents.searched = false
    if call.kind == docUpload or call.kind == docCopy:
      if u.status in [0,408,429,500,502,503,504]:
        m.note.add "；如重试将沿用同一操作键，不会重复建立文档"
      else:
        m.documents.write = DocumentRequest()
        m.documents.view = documentList
        m.listDocuments(keepNote=true)
    if call.kind == docDelete and u.status == 404 and u.code == "document_not_found":
      let picked=m.documents.selected
      m.documents=m.newDocumentDesk(call.area)
      m.documents.selected=picked
      m.note = "文档已删除或不可用，正在刷新清单"
      m.listDocuments(keepNote=true)
    if call.kind == docPreview and u.status in [404,405,409,501]:
      if call.selected.len>0 and u.code=="" and u.status in [404,405,501]:
        m.note="服务未提供多选预览。可回清单从单篇发起，或升级服务"
      m.listDocuments(keepNote=true)
  else:
    case call.kind
    of docLoadFile:
      if m.documents.write.kind!=docUpload:
        m.documents.write = DocumentRequest(kind:docUpload,area:call.area,folder:m.documents.folder)
      m.documents.write.batch.add DocumentUpload(name:d.name,raw:d.raw,key:newId())
      m.documents.view = documentWrite
    of docUpload:
      m.documents.report.add d.report
      m.documents.write.batch = d.failed
      if d.failed.len==0:
        m.documents.view=documentList
        m.note="导入操作已完成"
        m.listDocuments(keepNote=true)
      else:m.note="有文件未完成，可按原回执重试或重新选择文件"
    of docFolderWrite,docMove:
      m.documents.view=documentList
      m.listDocuments(keepNote=true)
    of docCopy,docDelete:
      let area = if call.kind == docCopy: libraryDocs else: call.area
      let picked = m.documents.selected
      m.documents = m.newDocumentDesk(area)
      for item in picked:
        if call.kind!=docDelete or item.id!=call.id: m.documents.selected.add item
      case call.kind
      of docUpload: m.note = "文档已导入"
      of docCopy: m.note = "已复制到个人知识库，原临时文档保留"
      else: m.note = "已删除，先前已发送的内容或回复不会撤回"
      m.listDocuments(keepNote=true)
    of docList:
      m.documents.list = d.list
      m.documents.folders=d.folders
      m.documents.listReady = true
      for i in countdown(m.documents.selected.high,0):
        let item=m.documents.selected[i]
        if item.area==call.area and item notin d.list:
          m.documents.selected.delete(i)
          m.note="所选文档已变化，请核对选单"
      m.documents.hits = @[]
      m.documents.searched = false
      if m.documents.id != "":
        var available = false
        for item in d.list:
          if item.id == m.documents.id: available = true
        if not available:
          m.documents.page = DocumentPage(next: -1)
          if m.documents.view != documentWrite or m.documents.write.kind != docUpload:
            m.documents.write = DocumentRequest()
            m.documents.view = if m.documents.source.id == "": documentList else: documentRead
          m.note = "文档已删除或在此范围内不可用"
    of docRead:
      if m.documents.id == call.id: m.documents.page = d.page
    of docSearch:
      m.documents.hits = d.hits
      m.documents.more = d.more
      m.documents.searched = true
      if d.hits.len == 0: m.note = "没有匹配的原文"
    of docPreview:
      if call.page!=0:
        for part in d.preview.parts:
          if part.page!=call.page:
            m.note="服务器返回了其他页的匹配段落。请使用本页特有的原文关键词重新预览"
            return
      if not m.documents.refreshDue and (call.id!="" or call.selected==m.documents.selected) and m.documents.view == documentQuestion and
          (call.id,call.mode,call.question) == (m.documents.id,m.documents.mode,m.documents.question):
        m.roles = u.roles
        m.sessions = u.list
        m.catalogItems = @[d.preview.target]
        m.freezeDocument(call,d.preview)
      else: m.note = "预览已过时，未发送；请重新预览"
    else: discard
  if m.documents.refreshDue and m.canUseDocuments: m.listDocuments(keepNote=true)

proc chooseDocumentFolder*(m:var Model,id,name:string) =
  if not m.canUseDocuments or m.documents.area!=libraryDocs:return
  m.documents.folder=id
  m.documents.folderName=name
  m.documents.hits = @[]
  m.documents.searched=false

proc writeDocumentFolder*(m:var Model,mode,id:string,revision:int) =
  if not m.canUseDocuments or m.documents.area!=libraryDocs:return
  let newFolder = if mode=="create": newId() else: id
  let body = %*{"id":newFolder,"name":m.documents.folderName,"revision":revision}
  m.documentJob(DocumentRequest(kind:docFolderWrite,area:libraryDocs,mode:mode,id:newFolder,raw: $body))

proc moveDocumentFolder*(m:var Model,doc:DocumentInfo,folder:string) =
  if not m.canUseDocuments or m.documents.area!=libraryDocs or m.documents.page.info!=doc:return
  m.documentJob(DocumentRequest(kind:docMove,area:libraryDocs,id:doc.id,
    raw: $(%*{"folderId":folder,"previous":doc.folder})))
