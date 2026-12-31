import std/[os,strutils, unicode, json, jsonutils, tables, algorithm, sequtils]
import leaf
import leaf/ui as ui
import leaf/core as core
import leaf/ui/[avatar, gallery_image, gallery]
import ./layout
import ./[platform, reading, vault, features, ownership]
import ./[client, protocol, model_config, bot_share]
proc abuLockFocusedEditor(locked:cint):cint {.importc,cdecl.}

when defined(abuDistribution) and (defined(abuLoopback) or not defined(release)):
  {.error:"Only non-loopback release builds may be packaged".}
{.compile: "password.c".}
when defined(windows):
  from leaf/ui/tokens import UiColorToken, rgb24
  proc abuPaper(rgb:uint32) {.importc,cdecl.}
  const lightPaper=shadcnLight.uiPalette[UiColorToken.card].rgb24
  const darkPaper=shadcnDark.uiPalette[UiColorToken.card].rgb24
else:
  proc abuAppearance(dark:cint) {.importc,cdecl.}
proc installMask(): cint {.importc, cdecl.}
proc removeMask() {.importc, cdecl.}

type Store = State[Model]

var last:Model
var replyCache:ReplyCache
when defined(windows):
  # Wait off the UI thread. Only publish a Leaf state change when the snapshot
  # changes. The network lane owns the long poll, not this wake task.
  proc chatWake(input:string,ctx:WorkerContext):string {.gcsafe.} =
    for i in 0..<5:
      if ctx.cancelled:return
      sleep(60)

  proc scheduleChat(scope:TaskScope,owner:Store) =
    let ready = proc(value:string) =
      var m=owner.read()
      if m.syncWindow():owner.set(m)
      scheduleChat(scope,owner)
    discard scope.startTask("chatWake","",chatWake,ready,maxResultBytes=1)

  let ChatWatch=defineComponent[Store,int]("ChatWatch",
    proc(ctx:MountContext,owner:Store):int =
      let scope=ctx.taskScope()
      ctx.onMount(proc(event:LifecycleContext) = scheduleChat(scope,owner))
      ctx.onDispose(proc(event:LifecycleContext) = follower.pauseChat())
      0,
    proc(ctx:ComponentContext,owner:Store,state:int):UiDescription =
      host(column(@[],key="watch",styles=style({"height":"0"}))))

else:
  # GTK Leaf does not pump TaskScope. Deliver through its native event bridge.
  proc abuChatWatch(enabled:cint) {.importc,cdecl.}
  proc abuChatDue():cint {.exportc,cdecl.} =
    if voiceDue(last):return 1
    let active=abuChatForeground()!=0
    if last.panel==groupsPanel:return cint(last.groupRefreshDue(active,active and abuGroupTail()!=0))
    let tail=active and last.wantsChatReceipt and abuChatTail()!=0
    cint(follower.chatDue(active,tail))

proc room(m:Model):int =
  if m.height > 0: clamp(m.height,480,1260) else: 740

proc space(m:Model,reserve:int):float = float(clamp(m.room-reserve,150,960))

proc iconKey(label,key:string,glyph:ButtonIcon,cmd:Callback,off=false,
    face=UiVariant.ghost):Node =
  when defined(windows):
    # The stock Win32 fallback displays the native caption used by accessibility.
    var width=14
    for r in label.runes:
      width += (if r.int<256:8 else:15)
    let node=gallery.button(label,cmd,key,variant=face,size=UiSize.sm,disabled=off)
    var layout=node.styles
    layout["width"]= $max(42,width)
    layout["height"]="34"
    core.ui(node.kind,key=node.key,text=node.text,disabled=node.disabled,
      onClick=node.handler(click),styles=layout,attributes=node.attributes)
  else:
    gallery.button(label,cmd,key,variant=face,size=UiSize.icon,icon=glyph,disabled=off)

proc menuButton(store:Store,off=false):Node =
  iconKey("Abu · 菜单","menu",ButtonIcon.menu,
    proc(e:Event) =
      var model = store.read()
      model.menu()
      store.set(model),off)

proc deliver(owner: Store): bool =
  var m = owner.read()
  if m.drain():
    m.checkAlerts()
    owner.set(m)
  m.phase != idle

when defined(windows):
  from ./transport import updateWaiting

  # A live tween produces native frame commits even between SSE chunks. A
  # scoped task wakes the UI without rendering those otherwise empty frames.
  # Only the UI callback reads the Store and receives network updates.
  proc wake(kind:string,ctx:WorkerContext):string {.gcsafe.} =
    if kind=="recover":
      for i in 0..<30:
        if ctx.cancelled:return
        sleep(60)
    else:
      while not ctx.cancelled:
        sleep(60)
        if ctx.cancelled or updateWaiting():return

  proc schedule(scope:TaskScope,owner:Store,recover:bool) =
    let ready = proc(value:string) =
      if recover:
        var model=owner.read()
        model.recover()
        owner.set(model)
      elif deliver(owner):
        schedule(scope,owner,false)
    discard scope.startTask("wake",if recover:"recover" else:"receive",wake,ready,
      maxResultBytes=1)

  type WakeProps=tuple[owner:Store,recover:bool]
  let Wake=defineComponent[WakeProps,int]("Wake",
    proc(ctx:MountContext,p:WakeProps):int =
      let scope=ctx.taskScope()
      ctx.onMount(proc(event:LifecycleContext) = schedule(scope,p.owner,p.recover))
      0,
    proc(ctx:ComponentContext,p:WakeProps,state:int):UiDescription =
      host(column(@[],key="wake",styles=style({"height":"1"}))))
else:
  component Sync(owner: Store):
    animation:
      tick = tween(0.0,1.0,duration=1800.ms,autoplay=true,onFinish=proc() =
        var model = owner.read()
        model.recover()
        owner.set(model))
    view:
      column:
        height: 1

  component Delivery(owner: Store):
    animation:
      pulse = tween(0.0, 1.0, duration=60.ms, autoplay=true, onFinish=proc() =
        if deliver(owner): pulse.restart())
    view:
      column:
        height: 1


template action(store: Store, body: untyped): Callback =
  (proc(e {.inject.}: Event) =
    var model {.inject.} = store.read()
    body
    store.set(model))

let wide = style({"width":"full","height":"38"})
let line = style({"gap":"10","width":"full","align":"center"})
let compact = style({"height":"34"})
let fillWidth = style({"width":"0","flex_grow":"1"})

proc chip(label,key:string,glyph:ButtonIcon,cmd:Callback,off=false):Node =
  gallery.button(label,cmd,key,variant=UiVariant.ghost,size=UiSize.sm,icon=glyph,disabled=off)

proc themeButton(m: Model, store: Store, small=false): Node =
  let label=if m.dark:"浅色外观" else:"深色外观"
  let glyph=if m.dark:ButtonIcon.sun else:ButtonIcon.moon
  let toggle=action(store,(model.dark = not model.dark))
  if small:iconKey(label,"theme",glyph,toggle)
  else:gallery.button(label,toggle,"theme",variant=UiVariant.ghost,size=UiSize.sm,icon=glyph)

proc titleText(label,key:string,flex=false):Node =
  var st=if flex:fillWidth else:style({"height":"24"})
  st["font_size"]="15"
  st["weight"]="semibold"
  text(label,key=key,variant="primary",singleLine=true,styles=st)

proc divider(key:string):Node =
  separator(key,style({"height":"1","width":"full"}))

proc formCard(children:seq[Node],key:string,layout:Styles):Node =
  let card=ui.card(children,key=key)
  core.ui(card.kind,key=key,children=children,styles=layout,attributes=card.attributes)

proc primaryButton(label,key:string,click:Callback,off=false):Node =
  leaf.button(label,key=key,styles=wide,disabled=off,onClick=click)

proc status(m: Model): string =
  case m.phase
  of signingIn: "正在登录…"
  of registering: "正在注册并核对身份…"
  of readingModelConfig: "正在读取模型配置…"
  of savingModelConfig: "正在保存模型配置…"
  of signingOut: "正在注销…"
  of loadingRoles, creatingRole, loadingSessions, creating, loadingPage: "正在加载…"
  of posting: "正在发送…"
  of streaming: "正在回复…"
  of stopping: "正在停止…"
  of checking: "正在核对历史，未自动重发…"
  of searching: "正在搜索…"
  of chatAction: "正在更新会话…"
  of locating: "正在核对消息位置…"
  of exporting: "正在导出历史…"
  of loadingSummary: "正在读取早期摘录…"
  of handoffWork: "正在核对接管目标…"
  of rendering: "正在本地转换单页…"
  of restoring: "正在验证已保存的登录…"
  of recovering: "正在同步回复…"
  of idle:
    if m.clearFailed: "系统密钥库清理失败，请检查并手动清除"
    elif m.note != "": m.note
    elif m.storageFailed: "安全存储不可用，仅限本次会话"
    else: ""
  else: "正在处理…"

const faces = [staticRead("art/face0.png"),staticRead("art/face1.png"),
  staticRead("art/face2.png"),staticRead("art/face3.png")]

proc portrait(role:Choice,key:string,side=32):Node =
  let n = case role.face
    of "abu","fluff": 0
    of "leaf": 1
    of "flame": 2
    of "wave": 3
    else: (if role.id=="abu":0 else:1)
  let a=avatar.avatarImage(role.label,faces[n],key)
  core.ui(NodeKind.text,key=key,text=a.text,attributes=a.attributes,
    styles=style({"width": $side,"height": $side}))

proc chatRole(m:Model):Choice =
  for role in m.roles:
    if role.id==m.scope.bot:return role
  Choice(id:m.scope.bot,label:m.roles.label(m.scope.bot))

proc loginForm(m: Model, store: Store): Node =
  let busy = m.phase != idle
  let shortRegister = m.registerMode and m.room < 590
  let submit = action(store):
    if model.registerMode: model.register()
    else: model.login()
  var fields = @[
    row(@[portrait(Choice(id:"abu",label:"布灵"),"face",44),
      column(@[titleText("布灵  ·  Abu","brand"),
        text((if m.registerMode:"注册家庭账号" else:"登录家庭账号"),key="title",variant="secondary")],
        key="titles",styles=style({"gap":"4"})),
      leaf.button((if m.registerMode:"返回登录" else:"注册"),key="auth-mode",variant="ghost",
        disabled=busy,onClick=action(store,model.toggleRegistration()))],key="identity",styles=line),
    divider("top-line"),
    ui.label("服务器地址", key="server-label"),
    ui.input(m.server, key="server", placeholder="https://abu.example.com", disabled=busy,
      onChange=action(store, model.loginField("server",e.value))),
    ui.label("账号", key="name-label"),
    ui.input(m.username, key="username", placeholder="家庭账号", disabled=busy,
      onChange=action(store, model.loginField("username",e.value))),
    ui.label((if m.registerMode:"密码（8–128 字节）" else:"密码"), key="password-label"),
    ui.input(m.password, key="password", placeholder="家庭账号密码", disabled=busy,
      resetToken=m.reset, onChange=action(store, model.loginField("password",e.value)),
      onSubmit=(if m.registerMode:nil else:submit))]
  if m.registerMode:
    fields.add ui.label("邀请码", key="invite-label")
    fields.add ui.input(m.inviteCode, key="invite", placeholder="家庭邀请码", disabled=busy,
      resetToken=m.reset, onChange=action(store,model.loginField("invite",e.value)), onSubmit=submit)
  fields.add @[
    ui.checkbox((if available():"记住登录和草稿" else:"无安全存储 · 仅限本次会话"),m.remember,
      key="remember",disabled=not available() or busy,
      onChange=action(store,(model.remember=not model.remember))),
    primaryButton((if m.registerMode:"注册并进入" else:"登录"),"login",submit,busy),
    text(m.status,key="status",variant="secondary",styles=style({"width":"full","min_height":"18"})),
    row(@[menuButton(store,busy),
      leaf.button("服务器与选项",key="servers",variant="ghost",disabled=busy,
        onClick=action(store,model.openSettings())),themeButton(m,store)],
      key="options",styles=style({"gap":"6","width":"full","align":"center","justify":"center"}))]
  let form = formCard(fields,"login-form",style({"width": $clamp(m.width-32,300,380),
    "padding":(if shortRegister:"14" else:"24"),
    "gap":(if shortRegister:"3" elif m.room<590:"6" else:"11")}))
  column(@[form],key="login-page",styles=style({"width":"full","height": $(m.room-4),
    "align":"center","justify":"center"}))

proc short(value: string, n: int): string =
  let clean = value.replace("\n"," ").replace("\r"," ")
  if clean.runeLen <= n: clean else: clean.runeSubStr(0,n) & "…"

const nativeScrollGutter = 20

proc peopleDialogWidth(m: Model): int =
  when defined(windows):clamp(m.width-48,264,336)
  else:clamp(m.width-156,264,312)

when defined(windows):
  proc peopleDialogContentWidth(m: Model): int =
    # Leaf adds 24 DIP of dialog padding on each side.
    m.peopleDialogWidth-48-nativeScrollGutter

proc scrollWidth(styles: Styles, width: int): Styles =
  result = styles
  when defined(windows): result["max_width"] = $max(1,width)

proc rosterPreviewStyle(m: Model): Styles =
  result = style({"width":"full","height":"20"})
  when defined(windows):
    let width=if m.compact:m.peopleDialogContentWidth else:columns(m.width).sidebar-28-nativeScrollGutter
    result = result.scrollWidth(width-26)

let contactStyle=style({"width":"full","height":"66","justify":"center","px":"12"})

proc roleRow(m:Model,item:Choice,summary:Recent,store:Store):Node =
  let pick=action(store):
    if model.navigationLocked:return
    if item.id==model.scope.bot and model.ready:model.goBack()
    else:model.chooseBot(item.id)
  let preview=previewText(summary.preview)
  let stamp=minuteLabel(summary.created,"")
  let clock=if stamp.len==16 and stamp[10]==' ':stamp[11..15] else:""
  # The title and time share a line, leaving the full width for the preview.
  # Keep this structure stable for native.c's single-tab-stop row hit target.
  let name=leaf.button(item.label.short(12),key="pick",variant="ghost",leading=true,
    styles=style({"width":"0","flex_grow":"1","height":"28"}),disabled=m.navigationLocked,onClick=pick)
  let heading=row(@[name,text(clock,key="time",variant="secondary",singleLine=true)],
    key="heading",styles=style({"width":"full","align":"center","gap":"8"}))
  let detail=text(preview,key="preview",variant="secondary",singleLine=true,styles=m.rosterPreviewStyle())
  let selected=item.id==m.scope.bot and not (m.panel==groupsPanel and m.groups.selected!="")
  column(@[heading,detail],key="role-" & item.id,
    variant=(if selected:"selected" else:"default"),styles=contactStyle)

proc groupRoleRow(m:Model,item:GroupItem,store:Store):Node =
  let select=action(store,model.openGroupFromList(item.id))
  let name=leaf.button(item.title.short(14),key="pick",variant="ghost",leading=true,
    styles=style({"width":"0","flex_grow":"1","height":"28"}),disabled=m.navigationLocked,onClick=select)
  let stamp=minuteLabel(item.latest.at,"")
  let clock=if stamp.len==16 and stamp[10]==' ':stamp[11..15] else:""
  let unread=if item.unread>0: $item.unread & " 条未读" else:""
  let heading=row(@[name,text(unread,key="unread",variant="secondary",singleLine=true),
    text(clock,key="time",variant="secondary",singleLine=true)],key="heading",
    styles=style({"width":"full","align":"center","gap":"6"}))
  let content=if item.latest.text=="" and item.latest.attachment.id!="":item.latest.attachment.name else:item.latest.text
  let preview=if item.latest.seq==0:"暂无消息" elif item.latest.kind=="decision":"本条模型处理未完成"
    else:previewText(item.latest.author & " · " & content)
  let selected=m.panel==groupsPanel and m.groups.selected==item.id
  column(@[heading,text(preview,key="preview",variant="secondary",singleLine=true,styles=m.rosterPreviewStyle())],
    key="group:" & item.id,variant=(if selected:"selected" else:"default"),styles=contactStyle)

proc returnToChat(store:Store):Node =
  chip("返回聊天","return",ButtonIcon.arrowLeft,action(store,model.menu()))

proc roleList(m:Model,store:Store):seq[Node] =
  let createRole=action(store):
    if model.navigationLocked or model.phase!=idle:return
    if model.panel in {modelSettings,sharedModels}: model.closeModelSettings()
    model.panel=home
    model.editingRole=true
    model.clearRoleImport()
    model.note=""
  let global=action(store):
    if model.canShortcut and model.bound:
      model.cancelSearch()
      model.query=""
      model.hits= @[]
      model.partial=false
      model.historySearch=HistorySearch(bot:model.scope.bot,local:true)
      model.searchRange=allRoles
      model.panel=search
      model.note=""
  let searchButton=leaf.button("搜索对话     Ctrl+K",key="global",leading=true,
    icon=ButtonIcon.search,variant="outline",styles=style({"width":"0","flex_grow":"1","height":"36"}),
    onClick=global,disabled=not m.canShortcut)
  let create=iconKey("新建角色","add-role",ButtonIcon.plus,createRole,
    m.navigationLocked or m.phase!=idle or m.editingRole or m.roles.len>=32,UiVariant.outline)
  result.add row(@[searchButton,create],key="actions",styles=style({"width":"full","gap":"8","align":"center"}))
  const groupEntryHeight = 34
  result.add leaf.button("群聊与邀请",key="groups",variant="outline",
    styles=style({"width":"full","height": $groupEntryHeight}),
    disabled=not m.bound or m.phase!=idle or m.navigationLocked,onClick=action(store,model.openGroups()))
  result.add divider("roles-rule")
  result.add text("对话",key="recent-heading",variant="secondary",
    styles=style({"width":"full","px":"10","height":"20"}))
  var ordered:seq[tuple[stamp:string,node:Node]]
  for role in m.roles:
    let summary=m.recent(role.id)
    ordered.add (summary.created.strip(chars={'Z'},leading=false),roleRow(m,role,summary,store))
  for group in m.groupRows:
    ordered.add (group.latest.at.strip(chars={'Z'},leading=false),groupRoleRow(m,group,store))
  ordered.sort(proc(a,b:typeof(ordered[0])):int = cmp(b.stamp,a.stamp))
  var entries:seq[Node]
  for entry in ordered:entries.add entry.node
  if entries.len==0:entries.add text(m.status,key="loading",variant="secondary")
  if m.compact:
    result.add returnToChat(store)
    result.add entries
  else:
    # Reserve room for the account row and bottom padding.
    result.add ui.scrollArea(ui.scrollAreaContent(entries,"people"),m.space(209 + groupEntryHeight + 9),"roster")
  let account=column(@[titleText(m.username.short(14),"account"),
    text(if ownsProfile:"主窗口" else:"独立窗口",key="profile",variant="secondary")],
    key="identity",styles=fillWidth)
  result.add divider("foot")
  result.add row(@[account,themeButton(m,store,true),
    leaf.button("设置",key="settings",variant="ghost",onClick=action(store,model.openSettings()),
      disabled=m.navigationLocked,styles=style({"width":"46","height":"34"}))],
    key="footer",styles=style({"width":"full","align":"center","px":"4","gap":"2"}))

proc sidebar(m:Model,store:Store):Node =
  let brand=row(@[menuButton(store,m.navigationLocked and m.panel != documentsPanel),portrait(Choice(id:"abu",label:"布灵"),"brand",24),
    titleText("布灵","name")],key="brand",
    styles=style({"width":"full","height":"46","gap":"7","align":"center"}))
  column(@[brand] & m.roleList(store),key="sidebar",variant="secondary",
    styles=style({"width": $columns(m.width).sidebar,"height": $(m.room-3),"px":"14","gap":"8"}))

proc newChatButton(m:Model,store:Store,key:string):Node =
  gallery.button("新开对话",action(store,model.newChat()),key,
    variant=UiVariant.outline,size=UiSize.sm,icon=ButtonIcon.edit,
    disabled=m.phase!=idle or m.navigationLocked or m.sessions.len==0)

proc historyItem(item:Choice,m:Model,store:Store):Node =
  let current=item.id==m.scope.session
  let pick=action(store):
    if model.phase!=idle or model.navigationLocked:return
    if current:model.goBack()
    else:model.choose(model.scope.bot,item.id)
  var label=item.label.short(17)
  if item.pinned: label = "置顶 · " & label
  if item.favorite: label = "★ " & label
  if item.archived: label = "归档 · " & label
  if m.sync.revision(item.id).unread:label="● 未读 · " & label
  if item.label=="新对话" and item.id!="default":label.add " · " & item.id.short(4)
  leaf.button(label,key="session-" & item.id,variant=(if current:"secondary" else:"ghost"),
    leading=true,styles=wide,icon=(if current:ButtonIcon.check else:ButtonIcon.none),onClick=pick)

proc history(m:Model,store:Store):Node =
  let field=ui.input(m.filter,key="filter",placeholder="筛选历史记录",resetToken=m.filterReset,
    onChange=action(store,(model.filter=e.value)))
  var layout=field.styles
  layout["width"]="0"
  layout["flex_grow"]="1"
  let filter=core.ui(field.kind,key=field.key,text=field.text,placeholder=field.placeholder,
    styles=layout,attributes=field.attributes,onChange=field.handler(change))
  let clear=iconKey("清除筛选词","clear-filter",ButtonIcon.close,
    action(store,(model.filter="";inc model.filterReset)),m.filter=="")
  let archived=gallery.button((if m.showArchived: "查看活跃会话" else: "已归档"),
    action(store,(model.showArchived=not model.showArchived)),"archived",
    variant=(if m.showArchived:UiVariant.secondary else:UiVariant.ghost),size=UiSize.sm,icon=ButtonIcon.notebook)
  let favorites=gallery.button((if m.showFavorites: "显示全部" else: "仅收藏"),
    action(store,(model.showFavorites=not model.showFavorites)),"favorites",
    variant=(if m.showFavorites:UiVariant.secondary else:UiVariant.ghost),size=UiSize.sm,icon=ButtonIcon.star)
  var items= @[row(@[newChatButton(m,store,"new"),returnToChat(store)],key="actions",styles=line),
    row(@[filter,clear],key="filter-row",styles=line),
    row(@[archived,favorites],key="filters",styles=line),divider("history-filter-rule")]
  let query=unicode.toLower(m.filter)
  var sections:array[bool,array[bool,seq[Node]]]
  for item in m.sessions:
    if item.archived == m.showArchived and (not m.showFavorites or item.favorite) and
        (query=="" or query in unicode.toLower(item.label)):
      sections[item.id==m.scope.session][item.pinned].add historyItem(item,m,store)
  for current in [true,false]:
    if sections[current][true].len+sections[current][false].len>0:
      items.add text(if current:"当前对话" else:"其他对话",key="group-" & $current,variant="secondary")
      items.add sections[current][true]
      items.add sections[current][false]
  if items.len==4:
    items.add text("没有匹配的会话",key="empty",variant="secondary")
    if m.filter!="" or m.showArchived or m.showFavorites:
      items.add chip("重置筛选","reset-filters",ButtonIcon.restore,action(store,(
        model.filter="";model.showArchived=false;model.showFavorites=false;inc model.filterReset)))
  ui.sheet(m.roles.label(m.scope.bot).short(9) & " · 历史记录",true,items,
    key="history",width=336,onDismiss=action(store,model.goBack()))

proc docNode(doc:Reading,store:Store,key:string,height:float64,width="full"):Node =
  let props = DocumentProps(mode:DocumentMode.text,spans:doc.view.spans)
  let click = action(store):
    if externalUrl(e.value):
      for span in doc.view.spans:
        if span.format == DocFormat.link and span.target == e.value:
          model.link = e.value
          model.panel = confirmLink
          break
  core.ui(NodeKind.input,key=key,text=doc.view.text,
    styles=style({"width":width,"height": $height}),onClick=click,
    attributes=style({"ui_role":"galleryDocument","multiline":"true","ui_read_only":"true",
      "ui_document": $props.toJson()}))

proc tool(label,key:string,click:Callback,off=false):Node =
  leaf.button(label,key=key,variant="ghost",styles=compact,disabled=off,onClick=click)

proc back(store:Store,off=false):Node =
  tool("返回","back",action(store,model.goBack()),off)

when not defined(windows):
  proc abuLeaveConfirmation() {.importc,cdecl.}

proc bodyStyle():Styles

when not defined(windows):
  proc abuTextHeight(s:cstring,width:cint,spans:ptr cint,count:cint):cint {.importc,cdecl.}

  proc measuredHeight(view:DocumentView,width:int):int =
    if view.spans.len == 0:
      return abuTextHeight(view.text.cstring,width.cint,nil,0).int
    # Leaf validates spans as UTF-16; Pango indexes the same string in UTF-8.
    var offsets= @[0.cint]
    var i=0
    while i<view.text.len:
      var r:Rune
      fastRuneAt(view.text,i,r,true)
      if r.int>0xffff:offsets.add(-1)
      offsets.add i.cint
    var spans:seq[cint]
    for s in view.spans:
      spans.add [offsets[s.first],offsets[s.last],ord(s.format).cint]
    abuTextHeight(view.text.cstring,width.cint,addr spans[0],view.spans.len.cint).int

include document_view

proc quoteMessage(m:var Model,msg:Message) =
  if m.navigationLocked or m.phase != idle or msg.documentId != "" or m.panel notin {home,Panel.reading}:return
  for row in m.page.rows:
    if row.id == msg.id and row.created == msg.created and row.documentId == "":
      m.quote = msg.id
      let details = m.panel == Panel.reading
      if details: m.goBack()
      if details or m.older: m.loadPage()
      return

proc showMessage(store:Store,id:string):Callback =
  action(store):
    model.selected = id
    model.sourceListPage = 0
    model.panel = Panel.reading
    model.note = ""

proc codeButton(store:Store,code:string,n:int):Node =
  tool("复制代码 " & $(n+1),"copy-code-" & $n,action(store,model.toastCopy(code)))

proc lookupSourceButton(store:Store,id,target:string,step,index:int,serial:uint64,busy:bool):Node =
  let open=action(store):
    if model.phase!=idle or model.panel!=Panel.reading or model.selected!=id or
        not model.bound or not model.accepts(serial) or not externalUrl(target):return
    for row in model.page.rows:
      if row.id==id and step in 0..row.lookup.high and target in row.lookup[step].sources:
        model.link=target
        model.panel=confirmLink
        break
  tool(target.short(42),"lookup-source-" & $step & "-" & $index,open,busy)

proc lookupNodes(m:Model,store:Store,msg:Message,detail:bool):seq[Node] =
  if msg.lookup.len==0:return
  for i,step in msg.lookup:
    let label=case step.tool
      of "search":"公开搜索"
      of "history":"查询角色历史"
      of "read":"读取网页"
      of "browse":"浏览"
      of "open":"打开浏览选项"
      else:"后退"
    let outcome=case step.status
      of "ok":"取得资料"
      of "verification":"需要验证"
      of "manual":"需要人工处理"
      of "empty":"无命中"
      else:"不可用"
    let route=if step.route=="": "" else: " · " & step.route
    result.add text(label & route & " · " & outcome,key="lookup-" & $i,styles=bodyStyle(),variant="secondary")
    if detail:
      for n,url in step.sources:
        result.add lookupSourceButton(store,msg.id,url,i,n,m.epoch,m.phase!=idle)
  if not detail and not m.older and msg.id==m.page.rows[^1].id and msg.ticket.id!="" and msg.status=="completed":
    result.add tool("核对人工接管…","lookup-handoff",action(store,(
      model.selected=msg.id;model.handoffTarget=LookupTicket();model.panel=handoffPanel)),m.phase!=idle)

proc answerOption(store: Store, msg: Message, id, label: string, blocked: bool): Node =
  tool(label, "answer-" & id, action(store,model.chatMessageAction(msg,"answer",id)), blocked)

proc readMessage(m:Model,store:Store,msg:Message):Node =
  let serial = m.epoch
  let isDocument = msg.documentId != ""
  var items = @[text("我的消息 · " & msg.created,key="me",variant="secondary"),
    (if isDocument: documentPlain(msg.content,"prompt",105)
     else: docNode(Reading(view:DocumentView(text:newlineText(msg.content))),store,"prompt",105)),
    row(@[tool("复制提问","copy-q",action(store,model.toastCopy(msg.content))),
      tool("引用","quote",action(store,model.quoteMessage(msg)),isDocument),
      tool("删除…","delete",action(store,(model.panel = confirmRemove)))],
      key="prompt-actions",styles=line)]
  let blocked = m.phase != idle or m.navigationLocked
  items.add tool((if msg.bookmarked: "取消消息收藏" else: "收藏消息"),"bookmark",
    action(store,model.chatMessageAction(msg,"bookmark")),blocked or not (msg.shareable or msg.bookmarked))
  items.add tool("从提问建立分支…","branch-question",action(store,model.beginBranch(msg,"question")),blocked)
  if msg.status == "completed":
    items.add tool("从回答建立分支…","branch-answer",action(store,model.beginBranch(msg,"answer")),blocked)
  items.add tool("合并转发…","forward",action(store,model.beginForward(msg)),blocked or not msg.shareable)
  if msg.answers.len > 1:
    items.add text("选择用于后续上下文的回答",key="versions")
    for i, answer in msg.answers:
      let id = answer.id
      let label = (if id == msg.answerId: "✓ " else: "") & "版本 " & $(i+1) & " · " &
        (if answer.model == "": "模型未记录" else: answer.model)
      items.add answerOption(store,msg,id,label,blocked or msg.answerId == id)
  if msg.reply != "":
    let doc = if isDocument: Reading(view:DocumentView(text:newlineText(msg.reply))) else: parseReading(msg.reply)
    items.add row(@[text("回复 · " & (if msg.replyModel == "": "模型未记录" else: msg.replyModel),key="ai",styles=fillWidth,variant="secondary"),
      tool("复制原文","copy-answer",action(store,model.toastCopy(msg.reply)))],
      key="answer-actions",styles=line)
    if isDocument:
      # Keep document-derived text away from link callbacks, including echoes.
      for i in countup(0,msg.reply.runeLen-1,3000):
        items.add documentPlain(msg.reply.runeSubStr(i,3000),"reply-" & $i,180)
    else: items.add docNode(doc,store,"reply",290)
    for n,code in doc.codes: items.add codeButton(store,code,n)
  for node in lookupNodes(m,store,msg,true):items.add node
  if msg.ticket.id!="" and not m.older and m.page.rows.len>0 and msg.id==m.page.rows[^1].id and msg.status=="completed":
    items.add tool("核对人工接管…","lookup-handoff",action(store,(
      model.handoffTarget=LookupTicket();model.panel=handoffPanel)),m.phase!=idle)
  if isDocument:
    items.add text("文档轮次不能作为引用、协作材料、记忆或就地编辑。",key="document-rules",styles=bodyStyle())
    if msg.documentSources.len == 0:
      items.add text("这条消息目前没有可回看的来源位置。",key="no-source",styles=bodyStyle())
    else:
      items.add text("本次实际入选的文档来源",key="sources",variant="secondary")
      const batch=24
      let first=min(m.sourceListPage*batch,msg.documentSources.high)
      let last=min(first+batch,msg.documentSources.len)
      var group=""
      for i in first..<last:
        let cite=msg.documentSources[i]
        if cite.id!=group:
          items.add text(cite.name & " · " & cite.area.documentAreaLabel,key="source-group-" & $i,styles=bodyStyle())
          group=cite.id
        items.add documentSourceRow(store,msg,cite,i,serial)
      if msg.documentSources.len>batch:
        items.add row(@[tool("上一批来源","prev-sources",action(store,(dec model.sourceListPage)),first==0),
          tool("下一批来源","next-sources",action(store,(inc model.sourceListPage)),last==msg.documentSources.len)],
          key="source-pages",styles=line)
  if msg.reply!="":
    items.add tool((if voiceActive():"停止朗读 / 识别" else:"本地朗读当前回答"),"local-read",
      action(store,model.startVoice(msg.reply)),m.phase!=idle)
  if msg.reminder!="":
    items.add tool("查看提醒计划","reminder",action(store,model.openReminder(msg)))
  if msg.reminder=="" and not msg.forwarded and msg.routing == m.sessionChoice.routing and not m.older and msg.id == m.page.rows[^1].id:
    let edit = action(store):
      model.editText = msg.content
      model.editId = msg.id
      model.panel = editForm
    items.add row(@[tool("编辑并重发","edit",edit,not m.canSend or isDocument),
      tool((if msg.status=="completed":"重新生成" else:"重试回复"),"retry",
        action(store,(model.panel = confirmRetry)),not m.canSend)],key="retry-line",styles=line)
  if not isDocument and not m.sessionChoice.temporary:
    items.add tool("保存提问为角色记忆…","remember",action(store,model.fromMessage(memoryList,msg)))
    items.add tool("作为协作材料…","delegate",action(store,model.fromMessage(teamRead,msg)))
  ui.scrollArea(ui.scrollAreaContent(items,"reader-body"),m.space(148),"reader")

proc modelLabel(m:Model):string =
  if m.activeModel.label!="":return m.activeModel.label
  if m.effectiveModel!="":return m.effectiveModel
  "默认模型"

proc bodyStyle():Styles =
  result=style({"width":"full"})
  when defined(windows):result["font_size"]="15"

const
  turnInset=12
  replyMinHeight=26
  documentMargin=4 # Leaf GTK text view, per side

proc chatBody(value,key:string,width:int):Node =
  when defined(windows):
    # A native label's word-wrap measurement can grow to fit one long word.
    # RichEdit keeps the original text and wraps within its allocated width.
    let columns = max(1,width div 15)
    var span = 0
    for rune in value.runes:
      if rune.isWhiteSpace: span = 0
      else: inc span
      if span > columns:
        let height = documentTextHeight(value,max(32,width-8))
        return documentPlain(value,key,float(clamp(height,32,documentPaneLimit)))
  text(value,key=key,styles=bodyStyle().scrollWidth(width))

proc answerBody(value:string,doc:ref Reading,store:Store,readingWidth:int):Node =
  if doc != nil and doc.view.spans.len>0:
    when defined(windows):
      var lines=0
      for line in doc.view.text.splitLines:
        lines+=1+line.runeLen div max(1,(readingWidth-2*documentMargin) div 15)
      let height=clamp(lines*28+12,54,380)
    else:
      let width=readingWidth-2*documentMargin
      let height=clamp(measuredHeight(doc.view,width),replyMinHeight,380)
    return docNode(doc[],store,"rich",float(height),$readingWidth)
  chatBody(value,"answer",readingWidth)

proc messageActions(m:Model,store:Store,msg:Message):Node =
  let off=m.phase!=idle or m.navigationLocked
  let copy=action(store,model.toastCopy(if msg.reply!="":msg.reply else:msg.content))
  let quote=action(store,model.quoteMessage(msg))
  # 操作紧随对应的消息，未回复时跟随提问右对齐。
  let layout = if msg.reply=="":
      style({"width":"full","gap":"2","justify":"end"})
    else:
      style({"width":"full","gap":"6"})
  row(@[chip("复制","copy",ButtonIcon.copy,copy,off),chip("引用","quote",ButtonIcon.share,quote,off or msg.documentId != ""),
    chip("详情","inspect",ButtonIcon.notebook,showMessage(store,msg.id),off)],
    key="actions",styles=layout)

proc starter(store:Store,value:string,off:bool,width:int):Node =
  let pick=action(store):
    if model.ready and model.draft=="" and model.phase==idle and model.page.rows.len==0:
      model.draft=value
      inc model.reset
  leaf.button(value,key="idea-" & value,variant="outline",icon=ButtonIcon.arrowRight,leading=true,
    styles=style({"width":"full","height":"38"}).scrollWidth(width),onClick=pick,disabled=off)

proc timeline(m:Model,store:Store,height:float64):Node =
  var rows:seq[Node]
  let author=m.chatRole
  let role=author.label
  let width=columns(m.width).reading
  let turnWidth=width-2*turnInset-nativeScrollGutter
  for i,msg in m.page.rows:
    let doc=replyCache.replyReading(i,msg)
    let id=if validId(msg.id):msg.id else:"legacy:" & $i
    var turn:seq[Node]
    if i==0 and m.page.before!="":
      let getOlder=action(store,model.loadPage(model.page.before))
      turn.add row(@[chip("更早消息","older",ButtonIcon.chevronUp,getOlder,m.phase!=idle or m.checkFrom!=idle)],
        key="older-row",styles=style({"width":"full","justify":"center"}))
    var caption=minuteLabel(msg.created,if i==0:"" else:m.page.rows[i-1].created)
    template note(value:string) =
      if caption!="":caption.add " · "
      caption.add value
    if msg.material!="":note(msg.material.short(18))
    if msg.documentId != "":note("文档 · 点详情查看来源")
    if msg.reminder!="":note("提醒 · 点详情核对")
    case msg.status
    of "failed":note("回复失败")
    of "interrupted":note("已中断")
    of "running":note("正在回复")
    else:discard
    if msg.fallbackFrom != "":note("原回复失败 · " & msg.fallbackFrom.short(30))
    if caption!="":
      turn.add row(@[text(caption,key="date",singleLine=true,variant="secondary",styles=default(Styles).scrollWidth(turnWidth))],
        key="meta",styles=style({"width":"full","justify":"center"}))
    let bubble=bubbleWidth(msg.content,width)
    let outgoing=core.ui(NodeKind.column,key="outgoing",children= @[
      chatBody(msg.content,"question",bubble-26)],
      attributes=style({"ui_role":"galleryBubble","ui_variant":"secondary"}),
      styles=style({"width": $bubble,"px":"13","py":"10","flex_shrink":"1"}))
    if msg.quote!="":
      let quoteMax=max(80,turnWidth)
      turn.add row(@[text(quoteForMessage(m.page.rows,msg.quote,msg.quoteCreated),
        key="quote-note",singleLine=true,variant="secondary",styles=style({"max_width": $quoteMax}))],
        key="quote-row",styles=style({"width":"full","justify":"end"}))
    turn.add row(@[outgoing],key="me",styles=style({"width":"full","justify":"end"}))
    if msg.reply!="":
      let replyBlock=column(@[
        row(@[portrait(author,"reply-avatar",22),
          text(role.short(14) & " · " & (if msg.replyModel == "": "模型未记录" else: msg.replyModel.short(20)),
            key="reply-label",variant="secondary",singleLine=true,styles=default(Styles).scrollWidth(turnWidth-30))],
          key="reply-author",styles=style({"width":"full","gap":"8","align":"center","height":"24"})),
        answerBody(msg.reply,doc,store,turnWidth)],key="reply-block",
        styles=style({"width":"full","gap":"6"}))
      turn.add column(@[replyBlock,messageActions(m,store,msg)],key="response",
        styles=style({"width":"full","gap":"6"}))
    else:turn.add messageActions(m,store,msg)
    if m.canFallback(msg.id):
      turn.add tool("用备用模型重试…","fallback",action(store,model.beginFallback(msg.id)))
    for node in lookupNodes(m,store,msg,false):turn.add node
    rows.add core.ui(NodeKind.row,key=id,attributes=style({"ui_role":"galleryMessage","ui_message_id":id}),
      styles=style({"width":"full"}),children= @[column(turn,key="turn",
        styles=style({"width":"full","gap":"12","py":"12","px": $turnInset}))])
  if rows.len==0:
    var items= @[titleText("和" & role.short(12) & "聊点什么？","hello"),
      text("直接提问，或拖入文本文件、图片或 PDF",key="help",variant="secondary")]
    if m.ready and not m.older:
      items.add text(m.modelLabel.short(20),key="initial-model",variant="secondary")
      let ideaWidth=min(290,width-nativeScrollGutter)
      var ideas:seq[Node]
      for idea in ["帮我列一份这周的食材采购清单","把学校通知整理成时间和待办事项","周六早上 8:30 提醒我带水壶"]:
        ideas.add starter(store,idea,m.draft!="" or m.phase!=idle,ideaWidth)
      items.add column(ideas,key="ideas",styles=style({"width": $ideaWidth,"gap":"4"}))
    rows.add column(items,key="welcome",styles=style({"width":"full","align":"center","gap":"11","py": $max(12,(int(height)-230) div 2)}))
    return ui.scrollArea(ui.scrollAreaContent(rows,"intro"),height,"welcome-view")
  let view=ui.scrollArea(ui.scrollAreaContent(rows,"turns"),height,"history")
  var attrs=view.attributes
  attrs["ui_message_tail"]= $m.tail
  core.ui(NodeKind.column,key=view.key,text="聊天记录",styles=view.styles,attributes=attrs,children=view.children)

proc roleEditor(m: Model, store: Store): Node =
  let cancel = action(store):
    model.editingRole = false
    model.roleName = ""
    model.instructions = ""
    model.clearRoleImport()
    model.note = ""
  let busy = m.phase != idle
  if m.importingRole:
    let back = action(store):
      model.clearRoleImport()
      inc model.reset
      model.note = ""
    let data = m.importedRole
    var items = @[titleText("导入角色","import-title")]
    if data.name == "":
      items.add text("粘贴一整行 ABU-BOT-1 分享文本。",key="import-help",styles=bodyStyle())
      items.add ui.textarea(m.importText,key="import-text",placeholder="ABU-BOT-1:",height=145,
        disabled=busy,resetToken=m.reset,onChange=action(store,(
          if not model.editingRole or not model.importingRole or model.phase!=idle: return
          if e.value.len <= maxBotShareBytes:
            model.importText=e.value
            model.note=""
          else:
            model.importText=""
            model.note="分享文本最多 64 KiB"
            inc model.reset)))
      items.add row(@[tool("返回","close-import",back,busy),
        leaf.button("预览角色",key="preview-import",disabled=busy or m.importText=="",
          onClick=action(store,model.previewRoleImport()))],key="import-actions",styles=line)
    else:
      let label = m.catalogItems.label(data.modelId)
      let available = data.modelId == "" or label != ""
      items.add row(@[portrait(Choice(id:"",label:data.name,face:data.avatar),"import-avatar",40),
        text(data.name,key="import-name",styles=bodyStyle())],key="import-identity",styles=line)
      items.add text("头像 " & data.avatar & " · 模型 " &
        (if data.modelId == "":"服务默认" elif label != "":label else:data.modelId & "（不可用）"),
        key="import-model",styles=bodyStyle())
      items.add text("角色设定",key="import-instructions-label",variant="secondary")
      if data.instructions == "":
        items.add text("无角色设定",key="import-empty",styles=bodyStyle())
      else:
        items.add docNode(Reading(view:DocumentView(text:newlineText(data.instructions))),
          store,"import-instructions",m.space(300))
      if not available and not busy:
        items.add tool("刷新模型目录","refresh-import",action(store,model.fetchModels()))
      let retry = action(store):
        model.importedRole=BotShare()
        inc model.reset
        model.note=""
      items.add row(@[tool("返回粘贴","edit-import",retry,busy),
        leaf.button("确认创建新角色",key="confirm-import",disabled=busy or not available,
          onClick=action(store,model.confirmRoleImport()))],key="import-actions",styles=line)
    items.add text(m.status,key="import-status",variant="secondary")
    return column(@[ui.scrollArea(ui.scrollAreaContent(items,"import-content"),m.space(50),"import-scroll")],
      key="role-import",styles=style({"width":"0","flex_grow":"1","padding":"18","gap":"8"}))
  column(@[
    (if m.compact:row(@[menuButton(store,m.navigationLocked),titleText("新建角色","title")],key="create-head",styles=line) else:titleText("新建角色","title")),
    text("名称", key="name-label", variant="secondary"),
    ui.input(m.roleName, key="role-name", placeholder="最多 40 字", disabled=busy,
      onChange=action(store, (model.roleName = e.value))),
    text("角色设定（可选）", key="prompt-label", variant="secondary"),
    ui.textarea(m.instructions, key="instructions", height=220, disabled=busy,
      onChange=action(store, (model.instructions = e.value))),
    row(@[leaf.button("取消", key="cancel", variant="ghost", disabled=busy, onClick=cancel),
      tool("粘贴导入","start-import",action(store,(model.importingRole=true;model.note="")),busy),
      leaf.button("创建角色", key="create", disabled=busy, onClick=action(store, model.newRole()))],
      key="controls", styles=line),
    text(m.status,key="status",variant="secondary")], key="role-form",
    styles=style({"width":"0","flex_grow":"1","padding":"20","gap":"16"}))


include workspace
include toolbox

proc conversation(m:Model,store:Store,keepEditor:bool):Node =
  let busy=m.phase!=idle or m.navigationLocked
  let g=columns(m.width)
  let small=g.reading<550
  let splitHeader=when defined(windows):g.reading<420 else:false
  var head:seq[Node]
  if m.compact:head.add menuButton(store,m.navigationLocked)
  let session = m.sessionChoice
  let title = (if session.archived: "已归档 · " else: "") &
    (if session.label == "": "默认对话" else: session.label) &
    (if session.temporary:" · 历史保留" else:"")
  if not small:head.add portrait(m.chatRole,"header-avatar",36)
  head.add column(@[titleText(m.roles.label(m.scope.bot),"title"),
    text(title,key="session-label",variant="secondary",singleLine=true,
      styles=style({"width":"full","height":"18"}))],key="chat-title",styles=fillWidth)
  let find=action(store):
    if model.phase!=idle or model.navigationLocked:return
    model.query=""
    model.hits= @[]
    model.partial=false
    model.historySearch=HistorySearch(bot:model.scope.bot)
    model.searchRange=thisChat
    model.panel=search
    model.note=""
  var headTools:seq[Node]
  if not m.compact:headTools.add newChatButton(m,store,"new-chat")
  headTools.add iconKey("查找消息","search",ButtonIcon.search,find,busy)
  let showHistory=action(store):
    if model.phase!=idle or model.navigationLocked:return
    model.filter=""
    model.panel=historyPanel
  let historyLabel=if m.sync.anyUnread:"● 未读" elif small:"历史记录" else:"历史"
  headTools.add (if small and not m.sync.anyUnread:iconKey(historyLabel,"history-button",ButtonIcon.clock,showHistory,busy)
    else:chip(historyLabel,"history-button",ButtonIcon.clock,showHistory,busy))
  headTools.add iconKey("工作区工具","services",ButtonIcon.sidebar,action(store,model.newDesk()),busy or not m.ready)
  headTools.add iconKey("更多","manage",ButtonIcon.moreHorizontal,route(store,management),busy)
  let header=if splitHeader:
    column(@[
      row(head,key="head-identity",styles=style({"width":"full","height":"42","gap":"6","px":"10","align":"center"})),
      row(headTools,key="head-tools",styles=style({"width":"full","height":"40","gap":"6","px":"10","align":"center","justify":"end"}))],
      key="head",styles=style({"width":"full"}))
  else:row(head & headTools,key="head",styles=style({"width":"full","height":"56","gap":"8",
    "px":(if small:"10" else:"18"),"align":"center"}))
  let disable=not m.ready or m.older or m.draftWriteLocked
  let editor=ui.textarea(m.draft,key="composer-" & $m.scope.bot.len & "-" & m.scope.bot & m.scope.session,
    placeholder="输入消息",height=68,disabled=disable and not keepEditor,resetToken=m.reset,
    onChange=action(store,(
      if model.draftWriteLocked or not model.ready or model.older:return
      if model.note!="" and model.draftNoticeReplaceable: model.note=""
      model.draft=e.value
      if e.value=="":model.asChat=false)))
  let draftIssue=m.draft.messageDraftIssue
  let reminder=m.reminderIntent
  let roomForHint=g.reading>=660
  var hint=m.status
  if m.phase==streaming:hint=if roomForHint:"正在回复 · Esc 停止" else:"正在回复…"
  if hint==copiedNotice and m.draft!="" and draftIssue!="":hint=draftIssue
  if hint=="":
    if m.older:hint="正在查看历史"
    elif m.running:hint="正在恢复回复…"
    elif m.sessionChoice.archived:hint="当前会话已归档"
    elif m.ready and not m.page.configured and not reminder:hint="当前会话未配置模型"
    elif m.draft!="" and draftIssue!="":hint=draftIssue
    elif reminder and not busy and not disable:hint="保存草案 · 核对后生效"
    elif roomForHint and not disable:hint="Enter 发送 · Shift+Enter 换行"
    elif m.draft=="" and not disable:hint="输入消息后发送"
  let send=if m.phase==streaming or (m.running and m.phase in {idle,recovering}):
      let stop=action(store,model.stopReply())
      if small:iconKey("停止","stop",ButtonIcon.close,stop,false,UiVariant.destructive)
      else:gallery.button("停止",stop,"stop",variant=UiVariant.destructive,size=UiSize.sm,icon=ButtonIcon.close)
    else:
      let label=if reminder:"提醒草案" else:"发送"
      let glyph=if reminder:ButtonIcon.bell else:ButtonIcon.upload
      let off=(not m.canSend and not (reminder and not busy and not disable and not m.running)) or draftIssue!=""
      let submit=action(store,model.sendMessage())
      if small:iconKey(label,"send",glyph,submit,off,UiVariant.default)
      else:gallery.button(label,submit,"send",size=UiSize.sm,icon=glyph,disabled=off)
  # Preserve the command names for tooltips and assistive technology when
  # the bar is too narrow to fit four captions plus the primary action.
  let icons=g.reading<450
  proc composerTool(label,key:string,glyph:ButtonIcon,cmd:Callback,off:bool):Node =
    if icons or splitHeader:iconKey(label,key,glyph,cmd,off)
    else:chip(label,key,glyph,cmd,off)
  let modelNameLength=when defined(windows): (if small:5 else:8)
    else: (if icons:16 elif small:5 else:8)
  var actions= @[composerTool("材料","attach",ButtonIcon.file,route(store,attachment),busy or m.older),
    composerTool(m.modelLabel.short(modelNameLength),"model",ButtonIcon.star,route(store,catalog),busy)]
  if reminder:
    actions.add composerTool("普通消息","ordinary",ButtonIcon.restore,action(store,(model.asChat=true)),busy)
  else:
    actions.add composerTool("提醒","remind",ButtonIcon.bell,action(store,model.remind()),
      busy or m.older or not m.ready or draftIssue!="")
  actions.add composerTool("文档","documents",ButtonIcon.notebook,action(store,model.openDocuments()),
    busy or not m.ready or m.checkFrom != idle)
  var extras:seq[Node]
  if voiceActive():
    extras.add tool("停止本地语音","voice-stop",action(store,(stopVoice();model.note="已停止本地语音")))
  if m.material.name!="":
    extras.add chip(m.material.name.short(16),"bound",ButtonIcon.file,route(store,attachment),busy)
  var feedback= @[text(hint,key="status",styles=fillWidth,variant="secondary",singleLine=true)]
  if m.checkFrom!=idle and m.phase==idle:
    feedback.add leaf.button("刷新",key="refresh",variant="ghost",
      styles=style({"height":"28"}),onClick=action(store,model.refresh()))
  elif m.documentReceiptHold and m.page.rows.len > 0:
    feedback.add leaf.button("查看最新消息",key="document-tail",variant="ghost",
      styles=style({"height":"28"}),disabled=busy,onClick=action(store,model.showLatest()))
  elif m.older or m.pageReadFailed or m.page.rows.len>1 or (not m.ready and m.sessions.len>0):
    feedback.add leaf.button("回到最新",key="latest",variant="ghost",icon=ButtonIcon.chevronDown,
      styles=style({"height":"28"}),disabled=busy,onClick=action(store,model.showLatest()))
  actions.add column(@[],key="spacer",styles=fillWidth)
  let sendWidth=when defined(windows): (if small:78 else:108)
    else: (if small:36 else:108)
  actions.add row(@[send],key="submit-slot",
    styles=style({"width": $sendWidth,"height":"36","justify":"end","align":"center"}))
  let bar=row(actions,key="actions",styles=style({"width":"full","height":"36",
    "gap":(if small:"3" else:"7"),"align":"center"}))
  var parts:seq[Node]
  var reserve=214+(if splitHeader:26 else:0)
  parts.add row(feedback,key="feedback",styles=style({"width":"full","height":"30","gap":"8","align":"center"}))
  if m.quote!="":
    reserve+=34
    parts.add row(@[text(quoteForComposer(m.page.rows,m.quote),key="quote-text",singleLine=true,
      styles=fillWidth,variant="secondary"),
      chip("取消引用","quote-cancel",ButtonIcon.close,action(store,(model.quote="")),busy)],
      key="quote-row",styles=line)
  if extras.len>0:
    reserve+=39
    parts.add row(extras,key="strip",styles=line)
  parts.add editor
  if m.autoLookup:
    reserve+=78
    parts.add tool("关闭本条联网查询","lookup-off",action(store,model.toggleLookup()),busy)
    parts.add text("仅本条普通提问。可能检索公开网页或角色历史，并产生费用。请勿输入私密资料。",
      key="lookup-note",styles=bodyStyle(),variant="secondary")
  parts.add bar
  let composer=column(parts,key="composer",styles=style({"width":"full","gap":"5"}))
  let lane=column(@[timeline(m,store,m.space(reserve)),composer],
    key="lane",styles=style({"width": $g.reading,"gap":"6"}))
  column(@[header,divider("header-rule"),lane],key="chat",variant="primary",
    styles=style({"width":"0","flex_grow":"1","align":"center","height": $(m.room-3)}))

include groups_view

proc rootView(m:Model,store:Store,keepEditor:bool):Node =
  if m.phase == restoring: return column(@[text("正在核对身份…",key="restore")],key="restoring")
  if m.token == "" and m.panel != settings: return loginForm(m,store)
  var nodes:seq[Node]
  if m.token!="" and not m.compact:nodes.add sidebar(m,store)
  if m.editingRole:nodes.add roleEditor(m,store)
  elif m.panel in {servicesPanel,serviceMenu}:nodes.add servicePage(m,store)
  elif m.panel == documentsPanel:nodes.add documentScreen(m,store)
  elif m.panel == groupsPanel:nodes.add groupScreen(m,store)
  elif m.panel in {home,navigation,historyPanel}:
    nodes.add conversation(m,store,keepEditor)
    if m.panel==historyPanel:nodes.add history(m,store)
    elif m.panel==navigation:
      var people=m.roleList(store)
      when defined(windows):
        people= @[column(people,key="people-items",styles=style({"width": $m.peopleDialogContentWidth,"gap":"12"}))]
      nodes.add ui.dialog("聊天对象",true,people,key="people-dialog",
        width=float(m.peopleDialogWidth),onDismiss=action(store,model.goBack()))
  else:nodes.add details(m,store)
  row(nodes,key="workspace",styles=style({"width":"full","gap":"1","align":"start"}))

let Desktop = defineComponent[int, Store]("Desktop",
  proc(ctx:MountContext,p:int):Store =
    var initial = restore()
    if initial.token != "": initial.resumeLogin()
    ctx.state(initial,snapshot=proc(v:Model):Model=v),
  proc(ctx:ComponentContext,p:int,store:Store):UiDescription =
    let m = ctx.value(store)
    if (m.server,m.username,m.scope.bot,m.scope.session) !=
        (last.server,last.username,last.scope.bot,last.scope.session):
      replyCache.resize(0)
    replyCache.resize(if m.bound and m.phase!=signingOut and not m.editingRole and
        m.panel in {home,navigation,historyPanel}:m.page.rows.len else:0)
    last = m
    when defined(windows):abuPaper(if m.dark:darkPaper else:lightPaper)
    else:abuAppearance(cint(m.dark))
    abuWatch(cint(m.alerts.enabled))
    abuScreen(cint(m.phase==idle and m.panel==servicesPanel and m.desk.view==webStatus and
      m.desk.form==overview and m.desk.image!="" and m.desk.control!=""))
    let inComposer=m.bound and m.panel==home and not m.editingRole and m.ready and not m.older
    let keepEditor=abuLockFocusedEditor(cint(inComposer and m.draftWriteLocked))!=0
    abuComposer(cint(inComposer and not m.draftWriteLocked),m.revision)
    var children = @[host(rootView(m,store,keepEditor))]
    let watching=voiceActive() or (m.bound and (m.panel==groupsPanel or (m.phase==idle and m.checkFrom==idle and
        not m.editingRole and m.panel in {home,historyPanel,navigation})))
    when defined(windows):
      if watching:children.add component(ChatWatch,store,key="chat-watch")
    else:
      children.add host(leaf.button("Abu · Resize",key="resize-event",
        styles=style({"width":"0","height":"0"}),onClick=action(store,(
          if not model.resizeWindow():return))))
      abuChatWatch(cint(watching))
      if not watching:follower.pauseChat()
    if m.phase != idle:
      when defined(windows):children.add component(Wake,(store,false),key="delivery")
      else:children.add component(Delivery,store,key="delivery")
    elif m.syncDisabled and m.panel != documentsPanel and m.running and m.checkFrom == idle and m.recoveries < 40:
      when defined(windows):children.add component(Wake,(store,true),key="sync-" & $m.recoveries)
      else:children.add component(Sync,store,key="sync-" & $m.recoveries)
    ui.theme((if m.dark: UiColorMode.dark else: UiColorMode.light),
      hostShell(column(@[],key="shell",styles=style({"width":"full"})), children),key="appearance"))

proc main(): int =
  when defined(abuDistribution):
    if commandLineParams() == @["--version"]:
      when not defined(windows):echo "AbuDesktop.Release:" & version
      return 0
  if commandLineParams() != @["--private-window"]:discard acquireProfile()
  if installMask() == 0: return 1
  defer: removeMask()
  defer: abuCleanup()
  defer: stopVoice()
  startClient()
  defer: closeClient()
  when not defined(windows):
    defer: abuChatWatch(0)
  let title="布灵 · Abu " & version & (if ownsProfile:"" else:" · 独立窗口")
  let application = app(Desktop,0,title=title,width=1120,height=740)
    .withNativeTheme(shadcnLight).withMotionPolicy(MotionPolicy.full)
  # Chat and login fields are private; accept no Leaf diagnostics switches.
  result = run(application, @[])
  if last.remember and last.phase != restoring: discard save(last)

when isMainModule: quit main()
