# Included by abu.nim for the same window, keyboard and scroll primitives.
proc groupModeHint(value:string, host:string):string =
  case value
  of "paused":"AI 暂停"
  of "mentions":"仅点名的 BOT 参与，可能产生模型费用"
  of "host":"主持人 " & host & " 可调度群 BOT，可能产生模型费用"
  else:"BOT 按群上下文参与，可能产生模型费用"

const groupNotice = "加入后可见完整群历史。BOT 依群设置参与，可能产生模型费用。角色原有权限不会带入。"

# Bind row data in a separate call frame for each GTK callback.
proc pickGroupBot(store:Store,roomId,botId:string):Callback =
  action(store):
    if model.panel==groupsPanel and model.groups.selected==roomId and
        model.groups.mentionPicker and model.groups.pendingId=="":
      let draft=appendGroupBotMention(model.groups.draft,botId)
      if draft!="":
        model.editGroup(draft)
        model.groups.mentionPicker=false
        inc model.reset

proc chooseGroupSeed(store:Store,botId:string):Callback =
  action(store):
    if model.panel==groupsPanel and model.groups.creating:
      model.groups.seed=botId

proc openGroupRow(store:Store,roomId:string):Callback =
  action(store):
    if model.panel==groupsPanel and model.groups.selected=="" and not model.groups.creating:
      model.selectGroup(roomId)

proc offerGroupAction(store:Store,selected:string,call:GroupCall,label:string):Callback =
  action(store):
    if model.panel==groupsPanel and model.groups.selected==selected:
      model.groups.confirmation=call
      model.groups.confirmationText=label

proc addGroupBotRow(store:Store,roomId,botId:string):Callback =
  action(store):
    if model.groups.selected==roomId and model.groups.managing:
      model.groupOperation(GroupCall(action:groupAddBot,id:roomId),$(%*{"botId":botId}))

proc groupModeLabel(value:string):string =
  case value
  of "mentions":"仅点名"
  of "host":"主持人"
  of "paused":"暂停 AI"
  else:"智能参与"

proc groupModeButton(store:Store,value:string,off:bool):Node =
  tool(groupModeLabel(value),"mode-" & value,action(store,
    (if value=="host":model.groups.choosingHost=true
     else:model.groupActionBody("mode",%*{"mode":value}))),off)

proc groupHostButton(store:Store,bot:GroupBotInfo,off:bool):Node =
  tool(bot.name & " · " & bot.id,"host-" & bot.id,
    action(store,model.groupActionBody("mode",%*{"mode":"host","host":bot.id})),off)

proc groupLimitButton(store:Store,id,value,label:string,off:bool):Node =
  tool(label,"limit-" & value,action(store,model.groupActionBody("botLimit",%*{"botId":id,"limit":value})),off)

proc groupMemberMention(store:Store,person:string,off:bool):Node =
  tool("成员 · " & person,"person-" & person,action(store,
    (model.editGroup(unicode.strip(model.groups.draft,leading=false) & " @{" & person & "} ");
     model.groups.memberPicker=false;inc model.reset)),off)

proc canAsk(file:GroupFile):bool =
  file.id!="" and not file.unavailable and (file.mime.startsWith("image/") or file.promptBytes in 1..(48*1024))

proc groupAskScope(file:GroupFile):string =
  if file.mime.startsWith("image/"):"整张图片" else: $file.promptBytes & " 字节解析正文"

proc groupAskButton(store:Store,bot:GroupBotInfo,off:bool):Node =
  let target=if bot.modelLabel!="":bot.modelLabel elif bot.modelId=="":"服务默认模型" else:bot.modelId
  tool(bot.name & " · " & target,"ask-" & bot.id,action(store,
    (model.groups.ask=bot.id; model.groups.askTarget=bot.destination;
     model.groups.confirmation=GroupCall(action:groupSend,id:model.groups.selected,following:model.groups.askFollowing);
     model.groups.confirmationText="BOT · " & bot.name & "\n模型 · " & target)),off)

proc groupLineButton(store:Store,room:string,msg:GroupMessage,picked,off:bool):Node =
  let click=action(store):
    if model.groups.selected==room:
      if model.groups.selecting:
        let i=model.groups.picked.find(msg.seq)
        if i>=0:model.groups.picked.delete(i)
        elif model.groups.picked.len<10 and not msg.withdrawn:model.groups.picked.add msg.seq
      else:model.groups.menuLine=msg
  tool(if picked:"已选" else:"操作","action-" & $msg.seq,click,off)

proc groupQuoteButton(store:Store,msg:GroupMessage,off:bool):Node =
  tool(previewText(msg.quoteAuthor & " " & msg.quoteText),"quote-" & $msg.seq,
    action(store,model.groupJump(msg.quote)),off)

proc groupPreviewButton(store:Store,item:GroupFile,off:bool):Node =
  let label=if item.unavailable:item.name.short(22) & " · 已失效" else:item.name.short(28)
  tool(label,"file-" & item.id,action(store,model.previewGroupFile(item)),off or item.unavailable)

proc forwardDestination(store:Store,group:GroupItem,off:bool):Node =
  tool(group.title,"dest-" & group.id,action(store,
    (model.groups.forwardedTo=group.id;model.groups.forwardId="")),off)

proc pickForward(m:var Model,selected:seq[int64]) =
  m.groups.menuLine=GroupMessage()
  m.groups.forwardLines= @[]
  for row in m.groups.history:
    if row.seq in selected and not row.withdrawn:m.groups.forwardLines.add row
  if m.groups.forwardLines.len==0:return
  m.groups.forwarding=true
  m.groups.forwardedTo=""
  m.groups.forwardId=""
  m.cancelGroupRead()
  m.groupOperation(GroupCall(action:groupDirectory))

proc groupScreen(m:Model,store:Store):Node =
  let d=m.groups
  let selected=d.selected
  let off=not m.bound or m.navigationLocked or d.unavailable
  let owns=d.current.room.owner==m.username
  let readBusy=m.groupReadInFlight
  let composer=d.selected!="" and d.current.room.id!="" and not d.managing and not d.creating and d.confirmation.action==noGroupAction and d.menuLine.seq==0 and
    d.editLine.seq==0 and d.withdrawal.seq==0 and not d.forwarding and d.preview.id=="" and
    not d.managingModes and d.staged.id=="" and not d.memberPicker and d.ask!="-pick"
  let messageViewport=composer and not d.mentionPicker
  var heading = @[
    tool("返回","group-back",action(store,model.backGroups()),m.navigationLocked),
    titleText((if d.creating:"邀请群聊" elif d.selected=="":"群聊与邀请" else:d.current.room.title),"group-title",true),
    tool("刷新","group-refresh",action(store,model.refreshGroups(abuGroupTail()!=0)),off or readBusy)]
  if m.compact:heading.insert(menuButton(store),0)
  let head=row(heading,key="group-head",styles=line)
  var feedback:seq[Node]
  if m.note!="":feedback.add text(m.note,key="group-error",styles=bodyStyle())
  if d.readFailed:feedback.add text("群聊读取失败，请刷新",key="group-read-error",styles=bodyStyle())
  if m.phase==groupWork and (not readBusy or not d.received and d.current.room.id==""):
    feedback.add text("正在联系服务…",key="group-busy",variant="secondary")
  # Win32's anchored scroll accepts keyed message rows or one empty-state label.
  var cards=if messageViewport: @[] else: feedback
  if d.confirmation.action!=noGroupAction:
    let call=d.confirmation
    let label=d.confirmationText
    let confirm=action(store):
      if model.groups.selected==selected and model.groups.confirmation==call:
        model.groups.confirmation=GroupCall()
        if call.action==groupJoin: model.groupOperation(call,$(%*{"inviteId":call.target}))
        elif call.action==groupDiscard: model.discardGroup(call.id,call.ticket)
        elif call.action==groupSend: model.sendGroup(call.following)
        else: model.groupOperation(call)
    if call.action==groupSend:
      cards.add titleText("确认问答","group-confirm-ask-title")
      cards.add text("材料 · " & d.uploaded.name,key="group-confirm-material",styles=bodyStyle())
      cards.add text(groupAskScope(d.uploaded),key="group-confirm-scope",styles=bodyStyle())
      let details = strutils.splitLines(label)
      for i, detail in details:
        cards.add text(detail,key="group-confirm-target-" & $i,styles=bodyStyle())
      cards.add text("可能产生模型费用。",key="group-confirm-cost",styles=bodyStyle())
    else:
      cards.add text(label,key="group-confirm-text",styles=bodyStyle())
    cards.add row(@[
      tool("取消","group-confirm-no",action(store,model.cancelGroupConfirmation())),
      tool("确认","group-confirm-yes",confirm,off)],key="group-confirm",styles=line)
  elif d.withdrawal.seq>0:
    cards.add text("撤回后将停止这条消息的后续 BOT 回复。",key="group-withdraw-info",styles=bodyStyle())
    cards.add tool("确认撤回","group-withdraw-yes",action(store,
      model.groupMessageEdit(d.withdrawal,"withdraw","")),off)
    cards.add tool("取消","group-withdraw-no",action(store,(model.groups.withdrawal=GroupMessage())))
  elif d.editLine.seq>0:
    cards.add ui.textarea(d.editText,key="group-edit-text-" & $d.editLine.seq,height=85,
      onChange=action(store,(model.groups.editText=e.value)))
    cards.add tool("保存编辑","group-edit-save",action(store,model.groupMessageEdit(d.editLine,"edit",model.groups.editText)),
      off or unicode.strip(d.editText)=="" or d.editText.runeLen>1200)
    cards.add tool("取消","group-edit-cancel",action(store,(model.groups.editLine=GroupMessage())))
  elif d.menuLine.seq>0:
    let msg=d.menuLine
    cards.add documentPlain(msg.text,"group-action-preview",72)
    cards.add tool("复制","group-copy",action(store,model.toastCopy(msg.text)))
    if d.current.mode!="" and not msg.withdrawn:
      cards.add tool("引用","group-quote",action(store,
        (model.groups.quote=msg.seq;model.groups.menuLine=GroupMessage())),d.pendingId!="")
      cards.add tool("多选","group-select",action(store,
        (model.groups.selecting=true;model.groups.picked= @[msg.seq];model.groups.menuLine=GroupMessage())))
      cards.add tool("转发","group-forward-one",action(store,model.pickForward(@[msg.seq])),off)
      if msg.kind=="human" and msg.author==m.username:
        cards.add tool("编辑","group-edit",action(store,
          (model.groups.editLine=msg;model.groups.editText=msg.text;model.groups.menuLine=GroupMessage())))
        cards.add tool("撤回","group-withdraw",action(store,
          (model.groups.withdrawal=msg;model.groups.menuLine=GroupMessage())))
    cards.add tool("关闭","group-action-close",action(store,(model.groups.menuLine=GroupMessage())))
  elif d.forwarding:
    cards.add titleText("转发预览","group-forward-preview")
    for msg in d.forwardLines:
      let value=if msg.text!="" or msg.attachment.id=="":msg.text else:msg.attachment.name
      cards.add documentPlain(msg.author & " · " & value,"forward-source-" & $msg.seq,64)
    for group in m.groupRows:
      cards.add forwardDestination(store,group,off)
      if d.forwardedTo==group.id:
        cards.add tool("确认转发到 " & group.title,"group-forward-yes",action(store,model.groupForward()),off)
  elif d.preview.id!="":
    cards.add titleText(d.preview.name,"group-file-title")
    if d.previewError!="":
      cards.add text(d.previewError,key="group-file-page-error",styles=bodyStyle())
    if d.previewImage!="":
      cards.add gallery_image.image(d.previewImage,"附件预览",key="group-file-image",width=(if m.compact:300 else:480),height=210)
    elif d.preview.mime=="text/plain":
      cards.add documentPlain(d.previewRaw.runeSubStr(0,8192),"group-file-text",160)
      if d.previewRaw.runeLen>8192:
        cards.add text("预览前 8192 字符，可保存全文。",key="group-file-preview-limit")
    else:
      cards.add text("可保存文件后用本机应用查看。",key="group-file-download")
    if d.preview.mime=="application/pdf" and d.previewImage!="":
      if d.previewPages==0:
        cards.add text("无法读取 PDF 总页数，可保存原文件后查看。",key="group-pdf-count",styles=bodyStyle())
      cards.add row(@[
        tool("上一页","group-pdf-prev",action(store,model.previewGroupFile(d.preview,d.previewPage-1)),
          off or not groupPdfPageAllowed(d.previewPage-1,d.previewPages)),
        text("第 " & $d.previewPage & " 页",key="group-pdf-page"),
        tool("下一页","group-pdf-next",action(store,model.previewGroupFile(d.preview,d.previewPage+1)),
          off or not groupPdfPageAllowed(d.previewPage+1,d.previewPages))],key="group-pdf-actions")
    cards.add tool("保存文件","group-file-save",action(store,model.chooseGroupFile(true)),off)
    if d.preview.canAsk and d.current.mode!="paused" and d.pendingId=="" and d.uploaded.id=="":
      cards.add tool("用此材料问答","group-file-ask",action(store,
        (model.groups.uploaded=model.groups.preview;model.groups.clearGroupPreview();
         model.groups.ask="";model.note="")),off)
    cards.add tool("关闭预览","group-file-close",action(store,model.backGroups()),off)
  elif d.staged.id!="":
    cards.add titleText("添加群附件","group-attachment-title")
    cards.add text(d.staged.name & " · " & $d.staged.size & " 字节",key="group-attachment-name")
    if d.staged.name.toLowerAscii.endsWith(".pdf"):
      cards.add tool((if d.ocr=="":"✓ " else:"") & "不使用 OCR","group-ocr-off",action(store,(model.groups.ocr="")),off)
      cards.add tool((if d.ocr=="eng":"✓ " else:"") & "本地 OCR 英语","group-ocr-en",action(store,(model.groups.ocr="eng")),off)
      cards.add tool((if d.ocr=="eng+chi_sim":"✓ " else:"") & "本地 OCR 中英","group-ocr-zh",action(store,(model.groups.ocr="eng+chi_sim")),off)

    cards.add tool("确认上传","group-attachment-confirm",action(store,model.confirmGroupUpload()),off)
    cards.add tool("取消","group-attachment-cancel",action(store,(model.groups.staged=GroupFile();model.groups.raw="")),off)
  elif d.managingModes:
    cards.add titleText("群聊设置","group-settings")
    cards.add text(groupModeHint(d.current.mode,d.current.host),key="group-mode-hint",variant="secondary")
    if d.modeBot!="":
      for value,label in [("inherit","跟随群设置"),("mentions","仅点名"),("paused","暂停")].items:
        cards.add groupLimitButton(store,d.modeBot,value,label,off)
    elif d.choosingHost:
      for bot in d.current.bots:
        if bot.available and bot.limit!="paused":cards.add groupHostButton(store,bot,off)
    else:
      let muted=d.current.room.muted
      cards.add text("BOT 模式 · " & groupModeLabel(d.current.mode),key="group-mode-summary")
      cards.add tool(if muted:"关闭免打扰" else:"开启免打扰","group-mute",
        action(store,model.groupActionBody("mute",%*{"muted":not muted})),off)
      if owns:
        for value in ["mentions","smart","host","paused"]:
          cards.add groupModeButton(store,value,off)
  elif d.ask=="-pick":
    cards.add titleText("文档问答 · " & d.uploaded.name,"group-ask-title")
    cards.add text(groupAskScope(d.uploaded),key="group-ask-scope")
    for bot in d.current.bots:
      if bot.available and bot.limit!="paused" and bot.destination!="":cards.add groupAskButton(store,bot,off)
    cards.add tool("取消","group-ask-cancel",action(store,(model.groups.ask="")))
  elif d.memberPicker:
    cards.add titleText("@ 成员","group-member-mention")
    for person in d.current.members:
      if person!=m.username:cards.add groupMemberMention(store,person,off)
    cards.add tool("取消选人","group-member-cancel",action(store,(model.groups.memberPicker=false)))
  elif d.mentionPicker:
    cards.add titleText("@ BOT","group-mention-title")
    for bot in d.current.bots:
      if not bot.available:continue
      cards.add tool(bot.name.short(12) & " · " & bot.id.short(14),"mention-" & bot.id,
        pickGroupBot(store,selected,bot.id),
        off or appendGroupBotMention(d.draft,bot.id)=="")
      if bot.id.len>14:
        cards.add text(bot.id,key="mention-id-" & bot.id,styles=bodyStyle(),variant="secondary")
    cards.add tool("取消选人","group-mention-cancel",action(store,(model.groups.mentionPicker=false)))
  elif d.creating:
    cards.add text(groupNotice,key="group-create-notice",styles=bodyStyle(),variant="secondary")
    cards.add ui.input(d.title,key="group-name-" & $m.reset,placeholder="群名",onChange=action(store,(model.groups.title=e.value)))
    for role in m.roles:
      cards.add tool((if d.seed==role.id:"已选 · " else:"") & role.label,"group-seed-" & role.id,
        chooseGroupSeed(store,role.id),off)
    let create=action(store):
      let title=unicode.strip(model.groups.title)
      let seed=model.groups.seed
      if title!="" and seed!="":
        model.groupOperation(GroupCall(action:groupCreate),$(%*{"title":title,"botId":seed}))
    cards.add tool("创建群聊","group-create",create,off or unicode.strip(d.title)=="" or d.seed=="")
  elif d.selected=="":
    cards.add tool("新建群聊","group-new",action(store,(model.groups.creating=true;model.groups.title="";model.groups.seed="";inc model.reset)),off)
    cards.add titleText("邀请收件","group-invitations")
    if d.received and d.invitations.len==0:cards.add text("暂无邀请",key="no-group-invites",variant="secondary")
    for invite in d.invitations:
      cards.add tool(invite.title & " · " & invite.owner & " 邀请你","invite-" & invite.inviteId,
        offerGroupAction(store,selected,GroupCall(action:groupJoin,id:invite.id,target:invite.inviteId),
          "加入「" & invite.title & "」？ " & groupNotice),off)
    cards.add titleText("我的群聊","my-groups")
    if d.received and d.rooms.len==0:cards.add text("暂无群聊",key="no-groups",variant="secondary")
    for room in d.rooms:
      cards.add tool(room.title,"group-" & room.id,openGroupRow(store,room.id),off)
  else:
    if d.current.room.id!="":
      if d.managing:
        cards.add titleText("成员 · 群主 " & d.current.room.owner,"group-roster")
        for member in d.current.members:
          var lineNodes= @[text(member,key="name",styles=bodyStyle())]
          if owns and member!=m.username:
            lineNodes.add tool("移除","remove",
              offerGroupAction(store,selected,GroupCall(action:groupRemove,id:selected,target:member),
                "移除成员 " & member & "？"),off)
          cards.add row(lineNodes,key="member-" & member,styles=line)
        cards.add titleText("BOT","group-bots")
        for bot in d.current.bots:
          var lineNodes= @[text(bot.name & (if bot.available:"" else:" · 不可用"),key="name",styles=bodyStyle())]
          if owns:
            if d.current.mode!="":
              let id=bot.id
              lineNodes.add tool("限制","limit",action(store,(model.groups.managingModes=true;model.groups.modeBot=id)),off)
            lineNodes.add tool("移除","remove",
              offerGroupAction(store,selected,GroupCall(action:groupRemoveBot,id:selected,target:bot.id),
                "移除 BOT " & bot.name & "？"),off)
          cards.add row(lineNodes,key="group-bot-" & bot.id,styles=line)
        if owns:
          for role in m.roles:
            var present=false
            for bot in d.current.bots:
              if bot.id==role.id and bot.available:present=true
            if not present:
              cards.add tool("添加 " & role.label,"add-bot-" & role.id,addGroupBotRow(store,selected,role.id),off)
          cards.add ui.input(d.inviteName,key="invite-account-" & $m.reset,placeholder="同一服务的账号名",
            onChange=action(store,(model.groups.inviteName=e.value)))
          let inviteMember=action(store):
            model.groupOperation(GroupCall(action:groupInvite,id:model.groups.selected),
              $(%*{"username":unicode.strip(model.groups.inviteName)}))
          cards.add tool("发送邀请","group-invite",inviteMember,off or unicode.strip(d.inviteName)=="")
          for invite in d.current.invites:
            cards.add row(@[text(invite.username & " · 待加入",key="name",styles=bodyStyle()),
              tool("撤销","revoke",offerGroupAction(store,selected,
                GroupCall(action:groupRevoke,id:selected,target:invite.id),"撤销对 " & invite.username & " 的邀请？"),off)],
              key="pending-" & invite.id,styles=line)
        cards.add tool(if owns:"解散群聊" else:"离开群聊","group-leave",action(store,
          (model.groups.confirmation=GroupCall(action:groupRemove,id:model.groups.selected,target:model.username);
           model.groups.confirmationText=(if owns:"解散后所有成员将无法打开这个群聊。确认解散？" else:"确认离开群聊？"))),off)
      else:
        let lastIndex=if d.endAt==0:d.history.len else:min(d.endAt,d.history.len)
        let start=max(0,lastIndex-50)
        let hasOlder=start>0 or d.older
        if d.history.len==0:cards.add text("暂无消息",key="group-empty",variant="secondary")
        for index in start..<lastIndex:
          let msg=d.history[index]
          let clock=minuteLabel(msg.at,"")
          let label=(if msg.kind=="human":"成员 · " else:"BOT · ") & msg.author & "  " & clock
          let content=if msg.kind!="decision":msg.text else:
            case msg.state
            of "busy":"模型繁忙，本条未生成"
            of "interrupted":"本条模型处理已中断"
            of "material_model_changed":"模型目标已改变，请重新确认问答"
            of "bot_unavailable","model_unavailable":"所选 BOT 或模型当前不可用"
            else:"本条模型处理失败"
          let id="group-msg-" & $msg.seq
          var bubble= @[text(label,key="author",variant="secondary")]
          if index==start and hasOlder:
            bubble.insert(tool("更早消息","group-older",action(store,model.olderGroup()),off),0)
          if msg.forwardedBy!="":bubble.add text("转发自 " & msg.forwardedBy,key="forwarded",variant="secondary")
          if msg.quote>0:bubble.add groupQuoteButton(store,msg,off)
          bubble.add text(content,key="text",styles=bodyStyle())
          if msg.attachment.id!="":bubble.add groupPreviewButton(store,msg.attachment,off)
          for offset,citation in msg.knowledge:
            bubble.add text(citation,key="knowledge-" & $offset,styles=bodyStyle())

          bubble.add groupLineButton(store,selected,msg,msg.seq in d.picked,off)
          cards.add core.ui(NodeKind.row,key=id,attributes=style({"ui_role":"galleryMessage","ui_message_id":id}),
            styles=style({"width":"full"}),children= @[column(bubble,
              key="group-line",styles=style({"width":"full","gap":"4","px":"8","py":"8"}))])
  if cards.len==0:
    cards.add text("正在读取群聊…",key="group-loading",variant="secondary")
  let showControls=d.selected!="" and d.current.room.id!=""
  let controlsHeight=if showControls:42 else:0
  let composerHeight=if composer and (d.uploaded.id!="" or d.quote>0 or d.selecting):283
    elif composer and m.compact and d.pendingId=="" and d.current.mode!="":224
    elif composer:190
    else:111
  let feedbackHeight=if messageViewport: feedback.len*30 else:0
  let view=ui.scrollArea(ui.scrollAreaContent(cards,"group-content"),m.space(composerHeight+controlsHeight+feedbackHeight),
    if messageViewport:"group-scroll-" & d.selected & "-" & $d.tail else:"group-scroll")
  var scroll=view
  if messageViewport:
    var attrs=view.attributes
    attrs["ui_message_tail"]= $d.tail
    scroll=core.ui(NodeKind.column,key=view.key,text="群聊记录",styles=view.styles,attributes=attrs,children=view.children)
  var children= @[head]
  if showControls:
    var tools= @[tool(if d.managing:"返回消息" else:"成员与 BOT","group-members",
      action(store,(model.groups.managing=not model.groups.managing)),off)]
    if d.current.mode!="":
      tools.add tool("群设置","group-settings-open",action(store,(model.groups.managingModes=true)),off)
    tools.add tool("群知识库","group-knowledge",action(store,model.openGroupKnowledge()),off)
    children.add row(tools,key="group-tools",styles=line)
  children.add divider("group-rule")
  if messageViewport:children.add feedback
  children.add scroll
  if composer:
    if d.selecting:
      children.add row(@[
        tool("复制所选","group-copy-selected",action(store,
          model.toastCopy(model.groups.history.filterIt(it.seq in model.groups.picked).mapIt(it.author & " · " & it.text).join("\n"))),d.picked.len==0),
        tool("转发所选","group-forward-selected",action(store,model.pickForward(model.groups.picked)),d.picked.len==0),
        tool("取消选择","group-selection-no",action(store,(model.groups.selecting=false;model.groups.picked= @[])))],
        key="group-selected-actions")
    elif d.pendingId=="" and d.quote>0:
      children.add tool("已引用 · 取消","group-quote-cancel",action(store,(model.groups.quote=0)))
    if d.pendingId=="" and not d.selecting and d.uploaded.id!="":
      children.add row(@[
        text(d.uploaded.name.short(26),key="name",singleLine=true),
        tool("移除","group-attachment-remove",action(store,model.releaseGroupFile()),off),
        tool("文档问答","group-ask",action(store,(model.groups.askFollowing=abuGroupTail()!=0;model.groups.ask="-pick")),off or not d.uploaded.canAsk or d.current.mode=="paused" or unicode.strip(d.draft)=="")],
        key="group-file-compose")
      if d.uploaded.promptBytes>48*1024:
        children.add text("解析内容超过 48 KiB，可发送普通附件。",key="group-file-limit")
    let changeDraft=action(store):
      if model.groups.selected==selected:model.editGroup(e.value)
    if d.pendingId=="":
      children.add ui.textarea(d.draft,key="group-draft-" & $m.reset,placeholder="群聊消息",height=64,
        onChange=changeDraft)
    else:
      children.add documentPlain(d.pendingText,"group-pending-" & d.pendingId,64)
    let send=action(store):
      if model.groups.selected==selected:model.sendGroup(abuGroupTail()!=0)
    var actions= @[tool(if d.pendingId=="":"发送" else:"用原标识重试","group-send",send,
      off or (d.pendingId=="" and (unicode.strip(d.draft)=="" and d.uploaded.id=="" or d.draft.runeLen>1200)))]
    if d.pendingId=="" and not d.mentionPicker:
      for bot in d.current.bots:
        if bot.available:
          actions.add tool("@ BOT","group-mention",action(store,(model.groups.mentionPicker=true)),off)
          break
    if d.history.len>0:
      actions.add tool("最新消息","group-latest",action(store,model.showGroupLatest()))
    if d.pendingId!="":
      actions.add tool("放弃重试","group-discard",offerGroupAction(store,selected,
        GroupCall(action:groupDiscard,id:selected,ticket:d.pendingId),
        "消息可能已保存。确认放弃核对并保留文字为草稿？"),off)
    if d.pendingId=="" and d.current.mode!="":
      actions.add tool("@ 成员","group-at-person",action(store,(model.groups.memberPicker=true)),off)
      actions.add tool("附件","group-choose-file",action(store,model.chooseGroupFile()),off or d.uploaded.id!="")
      if m.compact and actions.len>4:
        children.add row(actions[0..2],key="group-send-row",styles=line)
        children.add row(actions[3..^1],key="group-extra-actions",styles=line)
      else:children.add row(actions,key="group-send-row",styles=line)
    else:children.add row(actions,key="group-send-row",styles=line)
  column(children,key="groups-panel",variant="primary",
    styles=style({"width":"0","flex_grow":"1","gap":"8","padding":"12","height": $(m.room-3)}))
