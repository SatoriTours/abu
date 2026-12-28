# Included by abu.nim for the same window, keyboard and scroll primitives.
const groupNotice = "加入后可见完整群历史。@ 点名的 BOT 必须尝试回复，其他 BOT 自行判断是否发言，可能产生模型费用。角色原有私聊和权限不会带入。"

# Bind row data in a separate call frame for each GTK callback.
proc pickGroupBot(store:Store,roomId,botId:string):Callback =
  action(store):
    if model.panel==groupsPanel and model.groups.selected==roomId and
        model.groups.mentionPicker and model.groups.pendingId=="":
      let draft=appendGroupBotMention(model.groups.draft,botId)
      if draft!="":
        model.groups.draft=draft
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

proc groupScreen(m:Model,store:Store):Node =
  let d=m.groups
  let selected=d.selected
  let off=not m.bound or m.navigationLocked or d.unavailable
  let owns=d.current.room.owner==m.username
  let readBusy=m.groupReadInFlight
  var heading = @[
    tool("返回","group-back",action(store,model.backGroups()),m.navigationLocked),
    titleText((if d.creating:"邀请群聊" elif d.selected=="":"群聊与邀请" else:d.current.room.title),"group-title",true),
    tool("刷新","group-refresh",action(store,model.refreshGroups()),off or readBusy)]
  if m.compact:heading.insert(menuButton(store),0)
  let head=row(heading,key="group-head",styles=line)
  var cards:seq[Node]
  if m.note!="":cards.add text(m.note,key="group-error",styles=bodyStyle())
  if d.readFailed:cards.add text("群聊读取失败，请刷新",key="group-read-error",styles=bodyStyle())
  if m.phase==groupWork and (not readBusy or not d.received and d.current.room.id==""):
    cards.add text("正在联系服务…",key="group-busy",variant="secondary")
  if d.confirmation.action!=noGroupAction:
    let call=d.confirmation
    let label=d.confirmationText
    let confirm=action(store):
      if model.groups.selected==selected and model.groups.confirmation==call:
        model.groups.confirmation=GroupCall()
        if call.action==groupJoin: model.groupOperation(call,$(%*{"inviteId":call.target}))
        else: model.groupOperation(call)
    cards.add text(label,key="group-confirm-text",styles=bodyStyle())
    cards.add row(@[
      tool("取消","group-confirm-no",action(store,(model.groups.confirmation=GroupCall()))),
      tool("确认","group-confirm-yes",confirm,off)],key="group-confirm",styles=line)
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
    cards.add text(groupNotice,key="group-notice",styles=bodyStyle(),variant="secondary")
    if d.current.room.id!="":
      cards.add tool(if d.managing:"返回消息" else:"成员与 BOT","group-members",
        action(store,(model.groups.managing=not model.groups.managing)),off)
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
        let start=max(0,lastIndex-40)
        if start>0:cards.add tool("更早消息","group-older",action(store,(model.groups.endAt=start)))
        if d.history.len==0:cards.add text("暂无消息",key="group-empty",variant="secondary")
        for index in start..<lastIndex:
          let msg=d.history[index]
          let label=(if msg.kind=="human":"成员 · " else:"BOT · ") & msg.author
          let content=if msg.kind!="decision":msg.text else:
            case msg.state
            of "busy":"模型繁忙，本条未生成"
            of "interrupted":"本条模型处理已中断"
            else:"本条模型处理失败"
          let id="group-msg-" & $msg.seq
          cards.add core.ui(NodeKind.row,key=id,attributes=style({"ui_role":"galleryMessage","ui_message_id":id}),
            styles=style({"width":"full"}),children= @[column(@[
              text(label,key="author",variant="secondary"),text(content,key="text",styles=bodyStyle())],
              key="group-line",styles=style({"width":"full","gap":"4","px":"8","py":"8"}))])
  let composer=d.selected!="" and d.current.room.id!="" and not d.managing and not d.creating and d.confirmation.action==noGroupAction
  let view=ui.scrollArea(ui.scrollAreaContent(cards,"group-content"),m.space(if composer:190 else:111),
    if composer and not d.mentionPicker:"group-scroll-" & d.selected else:"group-scroll")
  var scroll=view
  if composer and not d.mentionPicker:
    var attrs=view.attributes
    attrs["ui_message_tail"]= $d.tail
    scroll=core.ui(NodeKind.column,key=view.key,text="群聊记录",styles=view.styles,attributes=attrs,children=view.children)
  var children= @[head,divider("group-rule"),scroll]
  if composer:
    let changeDraft=action(store):
      if model.groups.pendingId=="":model.groups.draft=e.value
    children.add ui.textarea(d.draft,key="group-draft-" & $m.reset,placeholder="群聊消息",height=64,
      onChange=changeDraft)
    let send=action(store):
      if model.groups.selected==selected:model.sendGroup()
    var actions= @[tool(if d.pendingId=="":"发送" else:"用原标识重试","group-send",send,
      off or (d.pendingId=="" and (unicode.strip(d.draft)=="" or d.draft.runeLen>1200)))]
    if d.pendingId=="" and not d.mentionPicker:
      for bot in d.current.bots:
        if bot.available:
          actions.add tool("@ BOT","group-mention",action(store,(model.groups.mentionPicker=true)),off)
          break
    if d.history.len>0:
      actions.add tool("最新消息","group-latest",action(store,(model.groups.endAt=0;inc model.groups.tail)))
    if d.pendingId!="":
      actions.add tool("放弃重试","group-discard",action(store,
        (model.groups.pendingId="";model.groups.pendingText="";model.groups.draft="";model.note="";inc model.reset)),off)
    children.add row(actions,key="group-send-row",styles=line)
  column(children,key="groups-panel",variant="primary",
    styles=style({"width":"0","flex_grow":"1","gap":"8","padding":"12","height": $(m.room-3)}))
