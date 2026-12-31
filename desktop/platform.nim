import std/[strutils,os,monotimes,times]
import ./[client,protocol,materials,reading,features,layout,voice]
export voice

when defined(abuLoopback):
  {.passC:"-DABU_CHECK_SECONDS=2".}
{.compile:"native.c".}
when defined(windows):
  {.passL:"-lcomdlg32 -lshell32 -lcomctl32 -lgdiplus -lole32 -limm32".}

const version* = strutils.strip(staticRead("VERSION"))
proc abuNewWindow():cint {.importc,cdecl.}
proc abuHide():cint {.importc,cdecl.}
proc abuExit*() {.importc,cdecl.}
proc abuWatch*(enabled:cint) {.importc,cdecl.}
proc abuNotify(group:cint):cint {.importc,cdecl.}
proc abuClearGroupNotify() {.importc,cdecl.}
proc abuChatForeground*():cint {.importc,cdecl.}
proc abuCleanup*() {.importc,cdecl.}

proc newWindow*(m:var Model) =
  if abuNewWindow()==0:m.note="无法启动独立窗口"

proc hideWindow*(m:var Model) =
  if abuHide()==0:m.note="当前桌面没有可用的托盘，窗口保持打开"

proc checkAlerts*(m:var Model) =
  if not m.alerts.enabled:
    m.groupNoticesReady=false
    m.groupNoticeActive=""
    m.groupNoticeQueue.setLen(0)
    abuClearGroupNotify()
    return
  if m.alerts.due:
    m.alerts.due=false
    m.groupNoticeActive=""
    if abuNotify(0)==0:
      m.alerts=Alerts()
      m.note="系统通知不可用，请在任务中心查看"
  if m.groupNoticeActive=="":abuClearGroupNotify()
  let now=getMonoTime()
  if m.alerts.enabled and now>=m.groupNoticeAt:
    while m.groupNoticeQueue.len>0:
      let notice=m.groupNoticeQueue[0]
      m.groupNoticeQueue.delete(0)
      if abuChatForeground()!=0 and m.panel==groupsPanel and m.groups.selected==notice.id and m.wantsGroupReceipt:continue
      if abuNotify(if notice.special:2 else:1)!=0:
        m.groupNoticeActive=notice.id
        m.groupNoticeAt=now+initDuration(seconds=9)
      break


proc abuComposer*(enabled:cint,serial:uint32) {.importc,cdecl.}
proc abuCommand():cint {.importc,cdecl.}
proc abuScreen*(enabled:cint) {.importc,cdecl.}
proc abuTapX():cint {.importc,cdecl.}
proc abuTapY():cint {.importc,cdecl.}
proc abuWidth():cint {.importc,cdecl.}
proc abuHeight():cint {.importc,cdecl.}
proc abuChooseDocument(serial:uint64,save:cint):cint {.importc,cdecl.}
proc abuDocumentSerial():uint64 {.importc,cdecl.}
proc abuDocumentPath():cstring {.importc,cdecl.}
proc abuReleaseDocument() {.importc,cdecl.}
proc abuChoose*() {.importc,cdecl.}
proc abuValue():cstring {.importc,cdecl.}
proc abuSize():csize_t {.importc,cdecl.}
proc abuRelease() {.importc,cdecl.}
proc abuCopy(text:cstring):cint {.importc,cdecl.}
proc abuOpen(url:cstring):cint {.importc,cdecl.}

proc toastCopy*(m:var Model,text:string) =
  let copied=abuCopy(text.cstring)!=0
  if m.panel!=home or m.draftNoticeReplaceable:
    m.note = if copied: copiedNotice else: "当前无法访问剪贴板"

proc openConfirmed*(m:var Model) =
  if m.panel != confirmLink or not externalUrl(m.link):return
  m.note = if abuOpen(m.link.cstring) != 0: "已交给系统浏览器" else: "无法打开链接"
  m.link = ""
  m.panel = if m.selected != "": Panel.reading else: home

proc goBack*(m:var Model) =
  if m.panel==groupsPanel:
    m.backGroups()
    return
  if m.phase == exporting:
    m.cancelExport()
    return
  if m.phase in {loadingSummary,handoffWork}: m.cancelChatTool()
  if m.navigationLocked:return
  if m.panel==groupKnowledgePanel:
    m.modelTools=ModelTools()
    m.panel=groupsPanel
    m.note=""
    return
  if m.panel==promptPanel:m.modelTools=ModelTools()
  if m.panel in {modelUsagePanel,modelInferencePanel,modelComparePanel,modelFallbackPanel}:
    m.modelTools = ModelTools()
  if m.panel == modelFinancePanel:
    m.modelTools = ModelTools()
    m.panel = sharedModels
    m.note = ""
    return
  if m.panel in {modelSettings,sharedModels}:
    m.modelTools = ModelTools()
    m.closeModelSettings()
    return
  m.exportChooser=0
  m.exportPath=""
  if m.panel == documentsPanel:
    m.leaveDocuments()
    return
  if m.panel in {servicesPanel,serviceMenu}:
    m.backDesk()
    return
  m.cancelSearch()
  m.cancelRender()
  m.note = ""
  if m.panel in {confirmLink,handoffPanel} and m.selected != "": m.panel = Panel.reading
  else: m.panel = home
  m.pdfPath = ""
  m.editingRole = false
  m.clearRoleImport()
  m.editText = ""
  m.link = ""
  m.editId = ""
  if m.panel == home: m.selected = ""

proc chooseDocument*(m:var Model) =
  let serial = m.startDocumentPicker()
  if serial != 0 and abuChooseDocument(serial,0) == 0:
    m.pickedDocument(serial,"")
    m.note = "无法打开本地文档选择器"

proc chooseGroupFile*(m:var Model,saving=false) =
  if not m.bound or m.panel!=groupsPanel or m.navigationLocked or m.groups.chooser!=0:return
  m.cancelGroupRead()
  if m.phase!=idle:return
  inc m.epoch
  m.groups.chooser=m.epoch
  if abuChooseDocument(m.groups.chooser,if saving:3 else:2)==0:
    m.groups.chooser=0
    m.note="无法打开文件选择器"

proc chooseExport*(m:var Model) =
  if m.phase!=idle or not m.bound or m.panel!=exportPanel or m.exportChooser!=0:return
  inc m.epoch
  m.exportChooser=m.epoch
  m.exportPath=""
  if abuChooseDocument(m.exportChooser,1)==0:
    m.exportChooser=0
    m.note="无法打开导出目标选择器"

proc useMaterial(m:var Model,a:Material) =
  m.material = a
  m.panel = attachment
  m.note = ""
  m.catalogItems = @[]
  m.fetchModels()

proc renderPage*(m:var Model) =
  if not pdfAvailable():
    m.note = "没有可用的本地 pdftoppm，请先导出单页 PNG 或 JPEG"
    return
  try:
    require(m.pageNumber.len in 1..4 and m.pageNumber.allCharsInSet(Digits))
    let page=parseInt(m.pageNumber)
    require(page in 1..9999)
    m.startRender(page)
  except CatchableError: m.note = "无法生成该页预览，请检查页码或导出单页图片"

proc received(m:var Model) =
  defer: abuRelease()
  if m.panel == documentsPanel: return
  if m.token == "" or m.phase != idle or m.panel notin {home,attachment} or m.older:
    m.note = "请在当前对话空闲时选择材料"
    return
  if m.material.name != "":
    m.panel = attachment
    m.note = "一次仅附一份材料，请先移除现有材料"
    return
  try:
    if abuSize() > 0:
      var data = newString(abuSize())
      copyMem(addr data[0],abuValue(),data.len)
      m.useMaterial(preview("剪贴板.png",data))
    else:
      let path = $abuValue()
      if splitFile(path).ext.toLowerAscii == ".pdf":
        m.pdfPath = path
        m.pageNumber = "1"
        m.panel = attachment
        m.note = ""
      else: m.useMaterial(readMaterial(path))
  except CatchableError:
    m.note = "材料无效：文本 ≤3600 字，PNG/JPEG ≤512 KiB、400 万像素"

proc bindMaterial*(m:var Model) =
  let option = m.activeModel
  var bound = m.material
  bound.modelId = option.id
  bound.destination = option.destination
  bound.routing = m.sessionChoice.routing
  try:
    discard bound.wire(option)
    m.material = bound
    m.panel = home
    m.note = "材料已就绪，发送前会再次确认"
  except ValueError:
    m.note = "模型目标不可用或不支持该图片，请移除或更换模型"

proc loginField*(m:var Model,field,value:string) =
  if m.phase!=idle or m.token!="":return
  case field
  of "server":
    if value != m.server and (m.password != "" or m.inviteCode != ""): m.clearCredentials()
    m.server=value
  of "username":m.username=value
  of "password":m.password=value
  of "invite":
    if m.registerMode: m.inviteCode=value
  else:discard

proc otherServer*(m:var Model) =
  if m.phase!=idle or m.token!="":return
  m.server=""
  m.clearCredentials()
  m.goBack()

proc openSettings*(m:var Model) =
  if not m.navigationLocked:
    if m.panel in {modelSettings,sharedModels}: m.closeModelSettings()
    if m.panel == documentsPanel: m.leaveDocuments()
    if m.panel in {servicesPanel,serviceMenu}: m.backDesk()
    m.cancelSearch()
    m.cancelRender()
    m.pdfPath=""
    m.editingRole=false
    m.clearRoleImport()
    if m.token == "": m.clearCredentials()
    m.panel=settings

proc authorizeMail*(m:var Model) =
  let url=m.desk.oauth
  if m.desk.view!=mailStatus or m.desk.form!=confirmForm or not m.bound or not trustedOAuth(url,m.server):return
  m.previous()
  when not defined(abuLoopback):
    if abuOpen(url.cstring)!=0:m.note="授权完成后请回来刷新并确认"
    else:m.note="系统浏览器不可用"
  else:m.note="回环测试不访问外部地址"

var follower*:ChatFollower
proc abuChatTail*():cint {.importc,cdecl.}
proc abuGroupTail*():cint {.importc,cdecl.}
proc syncWindow*(m:var Model):bool =
  if m.finishVoice():return true
  let active=abuChatForeground()!=0
  if m.panel==groupsPanel:
    follower.pauseChat()
    return m.tickGroups(active,active and abuGroupTail()!=0)
  let tail=active and m.wantsChatReceipt and abuChatTail()!=0
  follower.tickChat(m,active,tail)

proc resizeWindow*(m:var Model):bool =
  let width=abuWidth().int
  let height=abuHeight().int
  if width<=0 or height<=0 or (width,height)==(m.width,m.height):return false
  m.width=width
  m.height=height
  m.compact=columns(width).narrow
  if not m.compact and m.panel==navigation:m.panel=home
  true

proc menu*(m:var Model) =
  let cmd = abuCommand()
  discard m.resizeWindow()
  if cmd == 1: return
  if cmd==15:
    discard m.syncWindow()
    return
  if cmd==11:
    discard m.drain()
    m.checkAlerts()
    m.observeTasks()
    return
  if cmd==17:
    let group=m.groupNoticeActive
    m.groupNoticeActive=""
    if m.bound and m.alerts.enabled and group!="":
      m.cancelGroupRead()
      m.openGroupFromList(group)
    return
  if cmd==12:
    m.newWindow()
    return
  if cmd == 16:
    let path = abuDocumentPath()
    let serial=abuDocumentSerial()
    let picked=if path == nil: "" else: $path
    if serial!=0 and serial==m.exportChooser and m.accepts(serial) and m.bound and m.panel==exportPanel:
      m.exportChooser=0
      if picked.isAbsolute and not fileExists(picked) and not symlinkExists(picked) and not dirExists(picked):
        m.exportPath=picked
        m.note=""
      elif picked!="": m.note="请选择尚不存在的本地文件"
      else: m.note="已取消选择目标"
    elif serial!=0 and serial==m.groups.chooser and m.accepts(serial) and m.bound and m.panel==groupsPanel:
      m.groups.chooser=0
      if picked!="" and picked.isAbsolute:
        if m.groups.preview.id!="":
          m.groupOperation(GroupCall(action:groupReadFile,id:m.groups.selected,target:m.groups.preview.id,operation:"save"),picked)
        else:
          m.groupOperation(GroupCall(action:groupLoadFile,id:m.groups.selected),picked)
    else:
      m.pickedDocument(serial,picked)
    abuReleaseDocument()
    return
  if cmd == 9 and m.panel == documentsPanel:
    m.refreshDocuments()
    return
  if cmd == 9 and m.panel == groupsPanel:
    discard m.syncWindow()
    return
  if m.phase==exporting and cmd in [5,14,0]:
    m.cancelExport()
    return
  if m.navigationLocked:
    if cmd==7:abuRelease()
    return
  if cmd==10:
    m.sendInput("tap",x=abuTapX(),y=abuTapY())
    return
  if cmd==9:
    if m.syncDisabled and m.panel==home and m.phase==idle and m.bound and m.ready and
        not m.pageReadFailed and not m.older and not m.editingRole:
      m.refresh()
    else:m.focusRefresh()
    return
  if cmd in [5,14]:
    case m.escapeAction(cmd==14)
    of ignoreKey: discard
    of stopGeneration: m.stopReply()
    of returnPanel:
      if m.panel in {servicesPanel,serviceMenu}:m.previous()
      else:m.goBack()
    return
  if cmd in [2,3,4] and not m.bound:return
  if cmd in [2,3,4,13] and not m.canShortcut:return
  if cmd==13:
    m.openSettings()
    return
  if cmd == 7:
    m.received()
    return
  if cmd == 8:
    if m.panel == documentsPanel: return
    m.note = "只支持一份本地材料，图片请缩小至 512 KiB"
    return
  if m.token == "":
    m.panel = if m.panel == settings: home else: settings
    return
  if cmd == 6:
    if m.panel == home and not m.editingRole: m.sendMessage()
    return
  if m.panel in {servicesPanel,serviceMenu}:
    if cmd==0:m.previous()
    return
  if m.phase != idle and cmd != 0: return
  case cmd
  of 2: m.newChat()
  of 3,4:
    m.panel = search
    m.query = ""
    m.hits = @[]
    m.partial=false
    m.historySearch = HistorySearch(bot:m.scope.bot,local:cmd==3)
    m.searchRange = if cmd==3:allRoles else:thisChat
    m.note = ""
  else:
    if m.panel != home or m.editingRole: m.goBack()
    else: m.panel = if m.compact: navigation else: management
