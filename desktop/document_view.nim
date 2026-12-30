# Included by abu: native Leaf controls, no clickable document text or markup.
proc documentPlain(value,key:string,height:float64):Node =
  let props = DocumentProps(mode:DocumentMode.text)
  core.ui(NodeKind.input,key=key,text=newlineText(value),
    styles=style({"width":"full","height": $height}),
    attributes=style({"ui_role":"galleryDocument","multiline":"true","ui_read_only":"true",
      "ui_document": $props.toJson()}))

const
  documentPadding = 14
  documentScrollGutter = 18
  documentPaneLimit = 300
  questionEditorLimit = 200

when defined(windows):
  proc abuPlainTextHeight(value:WideCString,width,points:cint):cint {.importc,cdecl.}

proc documentTextWidth(m:Model):int =
  let width = if m.width > 0: m.width else: 1120
  # Use the content lane with its scrollbar gutter and 4px text-view margins.
  max(32,width - columns(width).sidebar - 1 - 2*documentPadding - documentScrollGutter - 8)

proc documentTextHeight(value:string,width:int,editing=false):int =
  let value = newlineText(value)
  when defined(windows):
    # A final line break also needs a display line. The extra space is only
    # for measurement; the rendered/sent text is never altered.
    let sample = value.replace("\n","\r\n") & (if value == "" or value.endsWith("\n"): " " else: "")
    let measured = abuPlainTextHeight(newWideCString(sample),width.cint,(if editing: 11 else: 10).cint).int
  else:
    let measured = measuredHeight(DocumentView(text:value),width)
  if measured > 0: return measured+8
  # Native metrics may be unavailable before the window is mapped.
  var lines = 1
  var used = 0
  for rune in value.runes:
    if rune.int == 10:
      inc lines
      used = 0
    else:
      let advance = if rune.int == 9: 32 elif rune.int > 127: 18 else: 11
      if used + advance > width:
        inc lines
        used = 0
      used += advance
  lines*26+8

proc addDocumentPane(items:var seq[Node],value,key:string,width:int) =
  let height = documentTextHeight(value,width)
  let paneLimit = if width < 440: 246 else: documentPaneLimit
  if height > paneLimit:
    items.add text("内容较长，请在下方文本框内滚动查看剩余原文。",
      key=key & "-scroll-hint",variant="secondary",styles=bodyStyle())
  items.add documentPlain(value,key,float(clamp(height,32,paneLimit)))

proc documentPosition(segment,page:int):string =
  (if page > 0: "第 " & $page & " 页 · " else: "") & "第 " & $segment & " 段"

proc documentParts(parts:seq[DocumentPart],width:int):seq[Node] =
  # Each native read-only control is below Leaf's text and line bounds even
  # for CSV fields with embedded line breaks. None of the segments is elided.
  var blockText = ""
  for i,part in parts:
    if blockText != "": blockText.add "\n\n"
    blockText.add documentPosition(part.segment,part.page) & (if part.ocr: " · OCR" else: "") & "\n" & part.text
    if i mod 3 == 2 or i == parts.high:
      result.addDocumentPane(blockText,"passages-" & $i,width)
      blockText = ""

proc documentAreaLabel(area:DocumentArea):string =
  if area == libraryDocs: "个人知识库" else: "当前会话 · 临时文档"

proc listedDocumentRow(store:Store,item:DocumentInfo,serial:uint64,picked,busy:bool):Node =
  let id = item.id
  let readButton=leaf.button(item.name & " · " & $item.count & " 段",key="doc-" & id,
    variant="ghost",leading=true,styles=fillWidth,disabled=busy,
    onClick=action(store,model.readListedDocument(id,serial)))
  let pick=tool((if picked:"取消选择" else:"加入选单"),"pick",
    action(store,model.toggleDocumentPick(item,serial)),busy)
  row(@[readButton,pick],key="list-" & id,styles=line)

proc movePickedDocument(store:Store,item:DocumentInfo,index,step:int,serial:uint64):Callback =
  action(store):
    if index in 0..model.documents.selected.high and model.documents.selected[index]==item:
      model.orderDocumentPick(index,step,serial)

proc addPickedDocument(items:var seq[Node],store:Store,item:DocumentInfo,index,last:int,
    serial:uint64,busy:bool) =
  items.add text($(index+1) & " · " & item.name & " · " & item.area.documentAreaLabel,
    key="picked-" & $index,styles=bodyStyle())
  items.add row(@[
    tool("上移","up",movePickedDocument(store,item,index,-1,serial),busy or index==0),
    tool("下移","down",movePickedDocument(store,item,index,1,serial),busy or index==last),
    tool("移除","remove",action(store,model.removeDocumentPick(item,serial)),busy)],
    key="order-" & $index,styles=line)

proc pdfQuestionButton(store:Store,id:string,page:int,serial:uint64,busy:bool):Node =
  let ask=action(store):
    if model.documents.id==id:
      model.startDocumentQuestion(serial,"ask",page)
  tool("就第 " & $page & " 页提问…","ask-page-" & $page,ask,busy)

proc documentHitRow(store:Store,hit:DocumentHit,i:int,serial:uint64,busy:bool):Node =
  let caption = hit.source.name & " · " & documentPosition(hit.source.segment,hit.source.page) & (if hit.source.ocr:" · OCR" else:"")
  column(@[
    leaf.button(caption,key="locate",variant="ghost",leading=true,styles=wide,disabled=busy,
      onClick=action(store,model.openDocumentHit(hit,serial))),
    documentPlain(hit.excerpt,"excerpt",92)],key="hit-" & $i,styles=style({"width":"full","gap":"4"}))

proc documentSourceRow(store:Store,msg:Message,cite:DocumentSource,i:int,serial:uint64):Node =
  leaf.button(cite.name & " · " & documentPosition(cite.segment,cite.page),
    key="source-" & $i,variant="ghost",leading=true,styles=wide,
    onClick=action(store,model.openDocumentSource(msg,cite,serial)))

proc folderButton(store:Store,id,name:string,selected,off:bool):Node =
  tool((if selected:"✓ " else:"") & name,"folder-" & id,action(store,model.chooseDocumentFolder(id,name)),off)

proc folderMoveButton(store:Store,doc:DocumentInfo,id,name:string,off:bool):Node =
  tool(name,"move-" & id,action(store,model.moveDocumentFolder(doc,id)),off)

proc documentScreen(m:Model,store:Store):Node =
  let d = m.documents
  let textWidth = m.documentTextWidth
  let serial = m.epoch
  let busy = not m.canUseDocuments
  let source = d.source.id != ""
  var heading:seq[Node]
  if m.compact: heading.add menuButton(store)
  heading.add titleText(if source: "文档来源" else: "文档与个人知识库","title",true)
  heading.add tool((if source:"返回消息" else:"返回聊天"),"back",action(store,model.goBack()),m.navigationLocked)
  var items:seq[Node]
  if not source:
    let rangeLabel = d.area.documentAreaLabel & (if d.area == temporaryDocs:
      " · " & m.roles.label(m.scope.bot) & " / " & m.sessions.label(m.scope.session) else: "")
    items.add text(rangeLabel,key="area",styles=bodyStyle(),variant="secondary")
    if d.view == documentList:
      items.add row(@[
        tool("当前会话","temporary",action(store,model.documentRange(temporaryDocs)),busy or d.area == temporaryDocs),
        tool("个人知识库","library",action(store,model.documentRange(libraryDocs)),busy or d.area == libraryDocs)],
        key="ranges",styles=line)
      if d.area==libraryDocs and d.folders!=nil:
        items.add folderButton(store,"","所有文件夹",d.folder=="",busy)
        for folder in d.folders:
          let id=folder.opt("id")
          items.add folderButton(store,id,folder.opt("name"),d.folder==id,busy)
        items.add ui.field(@[ui.label("文件夹名称",key="label"),
          ui.input(d.folderName,key="name",disabled=busy,onChange=action(store,(model.documents.folderName=e.value)))],key="folder-name")
        items.add tool("新建文件夹","create-folder",action(store,model.writeDocumentFolder("create","",0)),
          busy or d.folderName.isSpace)
        for folder in d.folders:
          let id=folder.opt("id")
          let rev=folder{"revision"}.getInt()
          if id==d.folder:
            items.add tool("保存文件夹名称","rename-folder",action(store,model.writeDocumentFolder("rename",id,rev)),busy or d.folderName.isSpace)
            items.add tool("删除空文件夹","delete-folder",action(store,model.writeDocumentFolder("delete",id,rev)),busy)
      items.add row(@[
        tool("导入本地文档…","import",action(store,model.chooseDocument()),busy or not d.listReady),
        tool("刷新清单","refresh",action(store,model.refreshDocuments()),busy)],key="list-actions",styles=line)
    else:
      items.add tool("返回文档清单","list",action(store,model.documentListView()),busy)
  if source:
    items.add text(d.source.name,key="source-name",styles=bodyStyle())
    items.add text(d.area.documentAreaLabel & " · " & documentPosition(d.source.segment,d.source.page),
      key="source-location",styles=bodyStyle())
    items.add text("这是该次回复实际入选的来源，不代表每一句都有依据。",key="source-hint",styles=bodyStyle())
  if (d.view == documentList or (d.view == documentRead and d.page.info.id != "")) and not source:
    let within = d.view == documentRead
    let search = action(store,model.searchDocuments(within))
    items.add ui.input(d.query,key="keyword",placeholder=(if within:"在此文档搜索原文字面关键词" else:"在当前范围搜索原文字面关键词"),
      disabled=busy,onChange=action(store,model.documentQuery(e.value,serial)),onSubmit=search)
    items.add tool("搜索原文","search",search,busy)
    if d.searched and d.hits.len == 0:
      items.add text("没有匹配的原文",key="no-hits",variant="secondary")
    if d.searched and d.more:
      items.add text("只显示前 30 条命中，请缩小关键词或在单篇文档内搜索。",key="more",styles=bodyStyle())
    for i,hit in d.hits: items.add documentHitRow(store,hit,i,serial,busy)
  if not source and d.selected.len>0 and (d.view==documentList or (d.view==documentQuestion and d.id=="")):
    items.add titleText("入选文档（按发送顺序）","selected-title")
    for i,item in d.selected:
      items.addPickedDocument(store,item,i,d.selected.high,serial,busy)
    if d.view==documentList:
      let off=busy or m.older or m.running or not m.page.configured
      items.add tool("在入选文档中提问…","selected-ask",action(store,model.startSelectedQuestion(serial,"ask")),off)
      items.add tool("总结入选全文…","selected-summary",action(store,model.startSelectedQuestion(serial,"summarize")),off)
      items.add tool("比较入选全文…","selected-compare",action(store,model.startSelectedQuestion(serial,"compare")),off or d.selected.len<2)
  case d.view
  of documentList:
    if d.listReady and d.list.len == 0:
      items.add text("这个范围还没有文档",key="empty",variant="secondary")
    for item in d.list:
      if d.folder!="" and item.folder!=d.folder:continue
      items.add listedDocumentRow(store,item,serial,item in d.selected,busy)
  of documentRead:
    let p = d.page
    if p.parts.len > 0:
      if not source: items.add text(p.info.name,key="filename",styles=bodyStyle())
      items.add text("显示第 " & $p.parts[0].segment & "–" & $p.parts[^1].segment & " 段 / 共 " & $p.info.count & " 段",
        key="offset",styles=bodyStyle())
      if not source:
        items.add row(@[
          tool("从头阅读","first",action(store,model.nextDocumentPage(serial,0)),busy or p.parts[0].segment == 1),
          tool("下一页","next",action(store,model.nextDocumentPage(serial,p.next)),busy or p.next < 0)],
          key="pages",styles=line)
      items.add documentParts(p.parts,textWidth)
      if not source:
        let noModel = busy or not m.page.configured or m.older or m.running
        items.add row(@[
          tool("就这一篇提问…","ask",action(store,model.startDocumentQuestion(serial,"ask")),noModel),
          tool("全文总结…","summarize",action(store,model.startDocumentQuestion(serial,"summarize")),noModel)],
          key="use",styles=line)
        let info=p.info
        items.add tool((if info in d.selected:"从选单移除" else:"加入选单"),"select-doc",
          action(store,model.toggleDocumentPick(info,serial)),busy)
        if p.info.format=="pdf":
          var pages:seq[int]
          for part in p.parts:
            if part.page in pages:continue
            pages.add part.page
            items.add pdfQuestionButton(store,p.info.id,part.page,serial,noModel)
        if m.older: items.add text("正在查看较早的聊天记录。提问前请返回最新对话。",key="older-note",styles=bodyStyle())
        if d.area == temporaryDocs:
          items.add tool("复制到个人知识库…","copy",action(store,model.stageDocumentWrite(docCopy,serial)),busy)
        if d.area==libraryDocs and d.folders!=nil:
          if info.folder!="":items.add folderMoveButton(store,info,"","移出文件夹",busy)
          for folder in d.folders:
            let id=folder.opt("id")
            if id!=info.folder:items.add folderMoveButton(store,info,id,"移到 " & folder.opt("name"),busy)
        items.add tool("删除文档…","delete",action(store,model.stageDocumentWrite(docDelete,serial)),busy)
  of documentQuestion:
    if d.id!="":items.add text(d.page.info.name,key="filename",styles=bodyStyle())
    let mode=case d.mode
      of "summarize":"全文总结指令"
      of "compare":"全文比较指令"
      else:
        if d.questionPage>0:"第 " & $d.questionPage & " 页 · 请包含本页特有原文关键词"
        else:"在所选文档中提问"
    let height = documentTextHeight(d.question,textWidth,editing=true)
    if height > questionEditorLimit:
      items.add text("问题较长，可在下方输入框内滚动查看。",key="question-scroll-hint",
        variant="secondary",styles=bodyStyle())
    items.add ui.field(@[ui.label(mode,"mode"),
      ui.textarea(d.question,key="document-question",height=float(clamp(height,64,questionEditorLimit)),disabled=busy,
        onChange=action(store,model.setDocumentQuestion(e.value,serial)))],key="question-field")
    items.add text("预览仅向自己的服务器取所选原文和目标，不调用模型。普通草稿不变。",key="privacy",styles=bodyStyle())
    items.add primaryButton("生成使用预览","preview",action(store,model.previewDocument()),busy)
  of documentReview:
    let p = d.grant.preview
    items.add text("有效模型：" & p.target.label & (if p.target.id == "": "（默认）" else: "（" & p.target.id & "）"),
      key="effective-model",styles=bodyStyle())
    let mode=case d.mode
      of "summarize":"全文总结 · 全部解析段"
      of "compare":"全文比较 · 全部解析段"
      else:"问答 · 仅以下入选段"
    items.add text(mode,key="mode",styles=bodyStyle())
    items.addDocumentPane(d.question,"question-preview",textWidth)
    items.add text("确认后，入选原文和指令会发给此模型，可能计费。大材料可能超过模型上下文限制。",
      key="disclosure",styles=bodyStyle())
    let count=p.reviewCount
    var groupOffset=0
    if d.reviewPage<count:
      for i,group in p.groups:
        let pages=(group.parts.len+documentReviewParts-1) div documentReviewParts
        if d.reviewPage<groupOffset+pages:
          let first=(d.reviewPage-groupOffset)*documentReviewParts
          let last=min(group.parts.len,first+documentReviewParts)
          items.add text($(i+1) & " · " & group.info.name & " · " & group.info.area.documentAreaLabel,
            key="filename",styles=bodyStyle())
          items.add text("核对 " & $(d.reviewPage+1) & " / " & $count & " · 此文档入选 " & $group.parts.len & " 段",
            key="review-index",styles=bodyStyle())
          items.add documentParts(group.parts[first..<last],textWidth)
          break
        groupOffset+=pages
      if d.grant.call.selected.len>0 or count>1:
        let index=d.reviewPage
        items.add tool("确认此批入选原文","review-next",action(store,model.confirmDocumentPage(serial,index)),busy)
    else:
      items.add text("已逐批核对全部入选原文。",key="reviewed",styles=bodyStyle())
    items.add tool("修改问题 / 取消本次预览","unconfirm",action(store,model.discardDocumentPreview()),busy)
    let send = action(store):
      when not defined(windows):
        if model.documentAuthorized(serial): abuLeaveConfirmation()
      model.confirmDocument(serial)
    items.add leaf.button("确认发送给此模型",key="document-send",styles=wide,
      disabled=not m.documentAuthorized(serial),onClick=send)
  of documentWrite:
    let w = d.write
    if w.name!="":items.add text(w.name,key="filename",styles=bodyStyle())
    case w.kind
    of docUpload:
      for index,file in w.batch:
        items.add text(file.name & " · " & $file.raw.len & " 字节",key="file-" & $index,styles=bodyStyle())
      items.add tool("再选一份…","add-file",action(store,model.chooseDocument()),
        busy or d.attemptedUpload or w.batch.len>=8)
      items.add text("确认后把清单中的文件上传到当前 Abu 服务器。",key="upload-destination",styles=bodyStyle())
      if w.batch.anyIt(it.name.toLowerAscii.endsWith(".pdf")):
        items.add text("扫描 PDF 可使用服务器本地 OCR，最多 12 个扫描页。失败不会跳页。",key="ocr-label",styles=bodyStyle())
        items.add tool((if w.ocr=="":"✓ " else:"") & "只提取文字","ocr-off",action(store,(model.documents.write.ocr="")),busy or d.attemptedUpload)
        items.add tool((if w.ocr=="eng":"✓ " else:"") & "本地 OCR 英语","ocr-en",action(store,(model.documents.write.ocr="eng")),busy or d.attemptedUpload)
        items.add tool((if w.ocr=="eng+chi_sim":"✓ " else:"") & "本地 OCR 中英","ocr-zh",action(store,(model.documents.write.ocr="eng+chi_sim")),busy or d.attemptedUpload)
      items.add text("服务器保存展示名、解析后的正文和位置，不保留原文件字节；此操作不调用模型。",
        key="upload-storage",styles=bodyStyle())
      items.add text((if w.area == libraryDocs: "个人知识库：同账号跨会话、角色和设备保留，直到显式删除或删除账号。"
        else: "临时文档：仅当前角色与会话可见，保留至删除文档、清空会话或删除会话、角色、账号。"),
        key="retention",styles=bodyStyle())
      items.add tool("确认上传到此范围","upload",action(store,model.confirmDocumentWrite(serial)),busy)
    of docCopy:
      items.add text("将复制为个人知识库中的一份新文档，同账号跨会话保留；原临时文档不变。",
        key="copy-note",styles=bodyStyle())
      items.add tool("确认复制并查看个人库","copy-confirm",action(store,model.confirmDocumentWrite(serial)),busy)
    of docDelete:
      items.add text("删除此范围内的可用正文。不会撤回已发送给模型的内容或已经保存的回复。",
        key="delete-note",styles=bodyStyle())
      items.add leaf.button("确认删除文档",key="delete-confirm",styles=wide,disabled=busy,
        onClick=action(store,model.confirmDocumentWrite(serial)))
    else: discard
    items.add tool("取消","cancel-write",action(store,model.documentListView()),busy)
  for i, report in d.report:
    items.add text(report,key="report-" & $i,styles=bodyStyle())
  let message = if m.phase == documentWork:
      (if d.work.kind == docLoadFile:"正在读取所选本地文件…"
       elif d.work.kind == docPreview:"正在核对模型和入选原文，未发送…"
       elif m.note != "":m.note
       else:"正在处理文档…")
    else:m.note
  when not defined(windows):
    # GTK overlays the outer scrollbar. Keep its gutter outside the reading lane.
    items = @[row(@[
      column(items,key="document-items",styles=style({"width":"0","flex_grow":"1","gap":"8"})),
      column(@[],key="scroll-gutter",styles=style({"width": $documentScrollGutter}))],
      key="document-lane",styles=style({"width":"full"}))]
  column(@[row(heading,key="documents-header",styles=line),divider("heading-rule"),
    text(message,key="document-status",styles=bodyStyle(),variant="secondary"),
    ui.scrollArea(ui.scrollAreaContent(items,"document-body"),m.space(135),
      "document-scroll-" & $d.view & "-" & $d.area & "-" & d.id & "-" & $d.page.next & "-" & $d.reviewPage)],
    key="documents",variant="primary",
    styles=style({"width":"0","flex_grow":"1","padding": $documentPadding,"gap":"8"}))
