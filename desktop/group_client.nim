# Included by client.nim. Group requests use the current login's ordinary request lane.
proc groupReadInFlight*(m:Model):bool =
  m.phase==groupWork and m.groups.call.action in {groupDirectory,groupRead}

proc cancelGroupRead*(m:var Model) =
  if m.groupReadInFlight:
    inc m.epoch
    invalidate(m.epoch)
    m.phase=idle
    m.groups.call=GroupCall()

proc groupOperation*(m:var Model,call:GroupCall,body="") =
  if m.panel!=groupsPanel or not m.bound or m.groups.unavailable: return
  if call.action notin {groupDirectory,groupRead}: m.cancelGroupRead()
  if m.phase!=idle:return
  if call.action notin {groupDirectory,groupRead}:m.note=""
  m.groups.call=call
  m.request(groupWork,body,groupCall=call)

proc refreshGroups*(m:var Model) =
  if m.groups.unavailable:return
  if m.groups.selected=="":
    m.groupOperation(GroupCall(action:groupDirectory))
  else:
    m.groupOperation(GroupCall(action:groupRead,id:m.groups.selected,cursor:m.groups.current.cursor))

proc openGroups*(m:var Model,seed="",title="") =
  if not m.bound or m.phase!=idle or m.navigationLocked:return
  m.panel=groupsPanel
  m.groups=GroupDesk(seed:seed,title:title,creating:seed!="")
  m.note=""
  m.refreshGroups()

proc selectGroup*(m:var Model,id:string,managing=false) =
  m.cancelGroupRead()
  if m.phase!=idle:return
  if m.groups.pendingId!="" and m.groups.selected!="" and id!=m.groups.selected:
    m.note="请先核对或放弃本条待确认消息"
    return
  m.groups.selected=id
  m.groups.current=GroupResult()
  m.groups.history= @[]
  m.groups.endAt=0
  inc m.groups.tail
  m.groups.managing=managing
  m.groups.creating=false
  m.groups.mentionPicker=false
  m.groups.readFailed=false
  m.groups.inviteName=""
  inc m.reset
  m.note=""
  m.refreshGroups()

proc backGroups*(m:var Model) =
  if m.panel!=groupsPanel or m.navigationLocked:return
  m.cancelGroupRead()
  if m.groups.confirmation.action!=noGroupAction:
    m.groups.confirmation=GroupCall()
  elif m.groups.mentionPicker:
    m.groups.mentionPicker=false
  elif m.groups.creating:
    m.groups.creating=false
  elif m.groups.managing:
    m.groups.managing=false
  elif m.groups.selected!="":
    m.selectGroup("")
  else:
    m.groups=GroupDesk()
    m.panel=home
  if m.groups.pendingId=="":m.note=""

proc sendGroup*(m:var Model) =
  if m.panel!=groupsPanel or m.groups.selected=="" or m.navigationLocked:return
  if m.groups.pendingId=="":
    let draft=unicode.strip(m.groups.draft)
    if draft=="" or draft.runeLen>1200:return
    m.groups.pendingId=newId()
    m.groups.pendingText=draft
  let body= %*{"id":m.groups.pendingId,"text":m.groups.pendingText}
  m.groups.mentionPicker=false
  m.groupOperation(GroupCall(action:groupSend,id:m.groups.selected),$body)

proc applyGroup(m:var Model,u:Update) =
  if m.panel!=groupsPanel:return
  let call=m.groups.call
  m.groups.call=GroupCall()
  m.groups.retry=getMonoTime()+initDuration(seconds=if u.status==200:3 else:6)
  if u.status!=200:
    if u.status in [404,405] and call.action==groupDirectory:
      m.groups.unavailable=true
    elif call.action in {groupDirectory,groupRead} and u.code!="group_not_found":
      m.groups.readFailed=true
      return
    if u.code=="group_not_found":
      m.groups.pendingId=""
      m.groups.pendingText=""
      m.groups.draft=""
      m.selectGroup("")
    elif u.code=="group_roster_changed" and call.action==groupSend:
      m.groups.pendingId=""
      m.groups.pendingText=""
    m.note=case u.code
      of "group_not_found":"群已解散或你已不在群里"
      of "group_invite_not_found":"邀请已失效，请刷新收件"
      of "group_recipient_not_found":"此服务没有该账号"
      of "group_owner_required":"仅群主可以执行此操作"
      of "group_history_full","group_limit","group_bot_limit","group_member_limit":"已达到群聊容量上限"
      of "bot_not_found":"该角色已不可用"
      of "group_roster_changed":"群内 BOT 已更新，请核对点名后再发送"
      else:
        if m.groups.unavailable:"当前服务暂不支持群聊"
        elif call.action==groupSend:"消息未确认，可使用原标识重试"
        else:"操作未确认，请刷新核对"
    return
  case call.action
  of groupDirectory:
    m.groups.readFailed=false
    m.groups.rooms=u.group.rooms
    m.groups.invitations=u.group.invitations
    m.groups.received=true
  of groupRead:
    if m.groups.selected==call.id:
      m.groups.readFailed=false
      m.groups.current=u.group
      for message in u.group.messages:
        if message.visible: m.groups.history.add message
      if u.group.more:m.groups.retry=getMonoTime()+initDuration(milliseconds=300)
  of groupCreate:
    m.selectGroup(u.group.room.id,true)
  of groupJoin:
    m.selectGroup(call.id)
  of groupRemove:
    if call.target==m.username:
      m.groups.pendingId=""
      m.groups.pendingText=""
      m.groups.draft=""
      m.selectGroup("")
    else:m.refreshGroups()
  of groupSend:
    m.groups.pendingId=""
    m.groups.pendingText=""
    m.groups.draft=""
    m.groups.endAt=0
    inc m.groups.tail
    inc m.reset
    m.refreshGroups()
  of groupInvite:
    m.groups.inviteName=""
    inc m.reset
    m.refreshGroups()
  else:m.refreshGroups()

proc groupRefreshDue*(m:Model,foreground:bool):bool =
  if m.panel!=groupsPanel or not m.bound:return false
  if not foreground:return m.groupReadInFlight
  not m.groups.unavailable and m.phase==idle and getMonoTime()>=m.groups.retry

proc tickGroups*(m:var Model,foreground:bool):bool =
  if not m.groupRefreshDue(foreground):return false
  if not foreground:m.cancelGroupRead()
  else:m.refreshGroups()
  true
