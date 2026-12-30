# Included by client.nim. Group requests use the current login's ordinary request lane.
const groupQueries = {groupDirectory,groupRead,groupStatus,groupAcknowledge}

proc groupReadInFlight*(m:Model):bool =
  m.phase==groupWork and m.groups.call.action in groupQueries

proc cancelGroupRead*(m:var Model) =
  if m.groupReadInFlight:
    inc m.epoch
    invalidate(m.epoch)
    m.phase=idle
    m.groups.call=GroupCall()

proc groupOperation*(m:var Model,call:GroupCall,body="") =
  if m.panel!=groupsPanel or not m.bound or m.groups.unavailable:return
  if call.action notin groupQueries:m.cancelGroupRead()
  if m.phase!=idle:return
  if call.action notin groupQueries:m.note=""
  m.groups.call=call
  m.request(groupWork,body,groupCall=call)

proc groupSlot(m:Model,id:string): GroupComposer =
  for item in m.groupComposers:
    if item.id==id:return item

proc storeGroup(m:var Model,next:GroupComposer):bool =
  when not defined(abuLoopback):
    let before=m.groupComposers
  for i in countdown(m.groupComposers.high,0):
    if m.groupComposers[i].id==next.id:m.groupComposers.delete(i)
  if next.draft!="" or next.pendingId!="":m.groupComposers.add next
  when not defined(abuLoopback):
    if m.remember and not save(m):
      m.groupComposers=before
      m.note="无法保存本机群聊草稿，请检查系统密钥库"
      return false
  if m.groups.selected==next.id:
    m.groups.draft=next.draft
    m.groups.pendingId=next.pendingId
    m.groups.pendingText=next.pendingText
  true

proc editGroup*(m:var Model,text:string) =
  if m.groups.selected=="" or m.groups.pendingId!="" or text.runeLen>1200:return
  let next=GroupComposer(id:m.groups.selected,draft:text)
  if not m.storeGroup(next):inc m.reset

proc finishGroup(m:var Model,id,ticket:string,confirmed:bool):bool =
  var item=m.groupSlot(id)
  if item.pendingId!=ticket or ticket=="":return false
  if confirmed:
    item.draft=""
    m.groups.quote=0
    m.groups.uploaded=GroupFile()
    m.groups.ask=""
    m.groups.askTarget=""
  item.quote=0
  item.attachment=""
  item.ask=""
  item.askTarget=""
  item.pendingId=""
  item.pendingText=""
  m.storeGroup(item)

proc discardGroup*(m:var Model,id,ticket:string) =
  if m.groups.selected==id and m.finishGroup(id,ticket,false):
    m.note=""
    inc m.reset

proc refreshGroups*(m:var Model,following=false) =
  if m.groups.unavailable:return
  if m.groups.selected=="":
    m.groupOperation(GroupCall(action:groupDirectory))
  else:
    let page=m.groups.current
    let mode=if page.room.id=="":groupLatest elif page.versioned:groupAfter else:groupLegacy
    m.groupOperation(GroupCall(action:groupRead,id:m.groups.selected,cursor:page.cursor,
      mode:mode,generation:page.generation,following:following,changes:m.groups.changes))

proc showGroupLatest*(m:var Model) =
  m.cancelGroupRead()
  if m.phase!=idle or m.groups.selected=="":return
  if m.groups.current.versioned:
    m.groupOperation(GroupCall(action:groupRead,id:m.groups.selected,mode:groupLatest))
  else:
    m.groups.endAt=0
    inc m.groups.tail
    m.refreshGroups(following=true)

proc groupJump*(m:var Model,seq:int64) =
  m.cancelGroupRead()
  m.groups.menuLine=GroupMessage()
  m.groupOperation(GroupCall(action:groupRead,id:m.groups.selected,mode:groupAt,cursor:seq))

proc groupActionBody*(m:var Model,op:string,body:JsonNode) =
  body["op"]= %op
  m.groupOperation(GroupCall(action:groupAction,id:m.groups.selected,operation:op),$body)

proc groupMessageEdit*(m:var Model,line:GroupMessage,op,text:string) =
  m.groupActionBody(op,%*{"seq":line.seq,"revision":line.revision,"text":text})

proc groupForward*(m:var Model) =
  if m.groups.forwardedTo=="" or m.groups.forwardLines.len==0:return
  if m.groups.forwardId=="":m.groups.forwardId=newId()
  var seqs,revisions:seq[int64]
  for line in m.groups.forwardLines:
    seqs.add line.seq
    revisions.add line.revision
  m.groupActionBody("forward",%*{"id":m.groups.forwardId,"destination":m.groups.forwardedTo,
    "messages":seqs,"revisions":revisions})

proc clearGroupPreview*(d:var GroupDesk) =
  d.preview=GroupFile()
  d.previewRaw=""
  d.previewImage=""
  d.previewPage=0
  d.previewPages=0
  d.previewError=""

proc previewGroupFile*(m:var Model,item:GroupFile,page=1) =
  let pages=if item.id==m.groups.preview.id and item.mime=="application/pdf":m.groups.previewPages else:0
  if item.id=="" or item.unavailable or not groupPdfPageAllowed(page,pages) or m.navigationLocked:return
  m.groups.menuLine=GroupMessage()
  m.groups.previewError=""
  m.groupOperation(GroupCall(action:groupReadFile,id:m.groups.selected,target:item.id,
    operation:"preview",cursor:page,pdfPages:pages))

proc releaseGroupFile*(m:var Model) =
  let file=m.groups.uploaded
  if file.id!="":
    m.groupOperation(GroupCall(action:groupDeleteFile,id:m.groups.selected,target:file.id))

proc cancelGroupConfirmation*(m:var Model) =
  if m.groups.confirmation.action==groupSend:
    m.groups.ask=""
    m.groups.askTarget=""
  m.groups.confirmation=GroupCall()

proc confirmGroupUpload*(m:var Model) =
  let d=m.groups
  if d.staged.id=="" or d.raw=="":return
  m.groupOperation(GroupCall(action:groupUpload,id:d.selected,target:d.staged.id,name:d.staged.name,ocr:d.ocr),d.raw)

proc olderGroup*(m:var Model) =
  m.cancelGroupRead()
  if m.groups.history.len==0:return
  let last=if m.groups.endAt==0:m.groups.history.len else:m.groups.endAt
  if last>50:
    m.groups.endAt=last-40
  elif m.groups.older:
    let page=m.groups.current
    m.groupOperation(GroupCall(action:groupRead,id:m.groups.selected,cursor:m.groups.history[0].seq,
      mode:groupBefore,generation:page.generation))

proc openGroups*(m:var Model,seed="",title="") =
  if not m.bound or m.phase!=idle or m.navigationLocked:return
  m.panel=groupsPanel
  m.groups=GroupDesk(seed:seed,title:title,creating:seed!="")
  m.note=""
  m.refreshGroups()

proc selectGroup*(m:var Model,id:string,managing=false) =
  m.cancelGroupRead()
  if m.phase!=idle:return
  let item=m.groupSlot(id)
  m.groups.selected=id
  m.groups.draft=item.draft
  m.groups.pendingId=item.pendingId
  m.groups.pendingText=item.pendingText
  m.groups.pendingAttachment=item.attachment
  m.groups.pendingAsk=item.ask
  m.groups.quote=item.quote
  m.groups.changes= -1
  m.groups.chooser=0
  m.groups.staged=GroupFile()
  m.groups.uploaded=GroupFile()
  m.groups.clearGroupPreview()
  m.groups.raw=""
  m.groups.menuLine=GroupMessage()
  m.groups.editLine=GroupMessage()
  m.groups.withdrawal=GroupMessage()
  m.groups.picked= @[]
  m.groups.selecting=false
  m.groups.forwarding=false
  m.groups.managingModes=false
  m.groups.choosingHost=false
  m.groups.modeBot=""
  m.groups.ask=""
  m.groups.askTarget=""
  m.groups.reviewText=""
  m.groups.current=GroupResult()
  m.groups.history= @[]
  m.groups.endAt=0
  m.groups.acknowledged=0
  m.groups.older=false
  m.groups.caughtUp=false
  m.groups.checkPending=item.pendingId!=""
  inc m.groups.tail
  m.groups.managing=managing
  m.groups.creating=false
  m.groups.mentionPicker=false
  m.groups.readFailed=false
  m.groups.inviteName=""
  inc m.reset
  m.note=""
  m.refreshGroups()

proc openGroupFromList*(m:var Model,id:string) =
  if not m.bound or m.phase!=idle or m.navigationLocked:return
  m.panel=groupsPanel
  m.groups=GroupDesk(fromList:true)
  m.selectGroup(id)

proc backGroups*(m:var Model) =
  if m.panel!=groupsPanel or m.navigationLocked:return
  m.cancelGroupRead()
  if m.groups.confirmation.action!=noGroupAction:
    m.cancelGroupConfirmation()
  elif m.groups.ask=="-pick":
    m.groups.ask=""
    m.groups.askTarget=""
  elif m.groups.mentionPicker or m.groups.memberPicker:
    m.groups.mentionPicker=false
    m.groups.memberPicker=false
  elif m.groups.preview.id!="":
    m.groups.clearGroupPreview()
  elif m.groups.staged.id!="":
    m.groups.staged=GroupFile()
    m.groups.raw=""
  elif m.groups.reviewText!="":
    m.groups.reviewText=""
  elif m.groups.menuLine.seq>0 or m.groups.editLine.seq>0 or m.groups.withdrawal.seq>0:
    m.groups.menuLine=GroupMessage()
    m.groups.editLine=GroupMessage()
    m.groups.withdrawal=GroupMessage()
  elif m.groups.forwarding or m.groups.managingModes or m.groups.selecting:
    m.groups.forwarding=false
    m.groups.managingModes=false
    m.groups.selecting=false
    m.groups.picked= @[]
  elif m.groups.creating:
    m.groups.creating=false
  elif m.groups.managing:
    m.groups.managing=false
  elif m.groups.selected!="" and not m.groups.fromList:
    m.selectGroup("")
  else:
    m.groups=GroupDesk()
    m.groupRows= @[]
    m.panel=home
  m.note=""

proc groupSendBody(item:GroupComposer):JsonNode =
  result= %*{"id":item.pendingId,"text":item.pendingText}
  if item.quote>0:result["quote"]= %item.quote
  if item.attachment!="":result["attachment"]= %item.attachment
  if item.ask!="":result["ask"]= %item.ask
  if item.askTarget!="":result["destination"]= %item.askTarget

proc sendGroup*(m:var Model,following=false) =
  if m.panel!=groupsPanel or m.groups.selected=="" or m.navigationLocked:return
  var item=m.groupSlot(m.groups.selected)
  let first=item.pendingId==""
  if first:
    let text=unicode.strip(item.draft)
    if (text=="" and m.groups.uploaded.id=="") or text.runeLen>1200:return
    item.id=m.groups.selected
    item.pendingId=newId()
    item.pendingText=text
    item.quote=m.groups.quote
    item.attachment=m.groups.uploaded.id
    item.ask=m.groups.ask
    item.askTarget=m.groups.askTarget
    if item.ask!="" and (item.askTarget=="" or text==""):return
    if not m.storeGroup(item):return
  m.groups.mentionPicker=false
  m.groupOperation(GroupCall(action:groupSend,id:item.id,ticket:item.pendingId,firstSend:first,following:following),$item.groupSendBody())

proc applyGroup(m:var Model,u:Update) =
  if m.panel!=groupsPanel:return
  let call=m.groups.call
  m.groups.call=GroupCall()
  if call.action!=groupAcknowledge:
    m.groups.retry=getMonoTime()+initDuration(seconds=if u.status==200:3 else:6)
  if u.status!=200:
    if u.status in [404,405] and call.action==groupDirectory:
      m.groups.unavailable=true
    elif call.action==groupAcknowledge:
      if u.status==409:m.groups.retry=getMonoTime()
      if u.code=="group_not_found":
        m.groupRows= @[]
        m.selectGroup("")
      return
    elif call.action==groupStatus and u.code!="group_not_found":
      m.groups.checkPending=u.status notin [404,405] or u.code=="group_message_not_found"
      return
    elif call.action in {groupDirectory,groupRead} and u.code!="group_not_found":
      m.groups.readFailed=true
      return
    if u.code=="group_not_found":
      if call.action==groupSend and call.firstSend:
        discard m.finishGroup(call.id,call.ticket,false)
      m.groupRows= @[]
      m.selectGroup("")
    elif call.action==groupSend:
      if u.code in ["material_model_changed","group_model_unavailable","group_question_limit","group_material_unavailable"]:
        m.groups.ask=""
        m.groups.askTarget=""
      if u.code in ["group_message_changed","material_model_changed","group_model_unavailable","group_question_limit","group_material_unavailable","group_attachment_not_found","group_message_not_found"] or call.firstSend and
          u.code in ["group_roster_changed","group_history_full","invalid_group_message","invalid_group_request"]:
        discard m.finishGroup(call.id,call.ticket,false)
      else:
        m.groups.checkPending=true
    m.note=case u.code
      of "group_not_found":"群已解散或你已不在群里"
      of "group_invite_not_found":"邀请已失效，请刷新收件"
      of "group_recipient_not_found":"此服务没有该账号"
      of "group_owner_required":"仅群主可以执行此操作"
      of "group_history_full","group_limit","group_bot_limit","group_member_limit":"已达到群聊容量上限"
      of "bot_not_found":"该角色已不可用"
      of "material_model_changed":"模型目标已改变，请重新选择并确认"
      of "group_model_unavailable":"所选 BOT 当前无法参与，请重新选择"
      of "group_question_limit":"材料解析内容超过 48 KiB，可作为普通附件发送"
      of "group_message_not_found":"原消息已失效"
      of "group_attachment_limit":"群附件容量已满"
      of "group_material_unavailable","group_attachment_not_found":"群附件已失效或无法用于此模型"
      of "group_revision_changed":"消息已更新，请核对最新版"
      of "group_roster_changed":"群内 BOT 已更新，请核对点名后再发送"
      of "invalid_group_message","invalid_group_request":"服务拒绝了这条消息，请修改后再发送"
      of "group_message_changed":"发送标识已使用，原草稿已保留"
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
    m.groupRows=u.group.rooms
    m.groups.received=true
  of groupRead:
    if m.groups.selected!=call.id:return
    m.groups.readFailed=false
    let replaces=call.mode in {groupLatest,groupAt} or u.group.reset
    let incoming=u.group.messages.filterIt(it.visible)
    let older=call.mode==groupBefore and not replaces
    let oldCursor=m.groups.current.cursor
    m.groups.current=u.group
    if replaces:
      if u.group.reset:
        m.groups.clearGroupPreview()
      m.groups.history=incoming
      m.groups.endAt=0
      m.groups.older=u.group.versioned and (u.group.more or call.mode==groupAt)
      m.groups.caughtUp=call.mode!=groupAt and (u.group.versioned or not u.group.more)
      m.groups.changes=u.group.changes
      m.groups.acknowledged=0
      inc m.groups.tail
      if call.mode==groupAt:m.groups.endAt=1
    elif older:
      m.groups.current.cursor=oldCursor
      m.groups.older=u.group.more
      m.groups.history=incoming & m.groups.history
      m.groups.endAt=incoming.len
    else:
      if incoming.len>0 and m.groups.endAt==0 and not call.following and m.groups.history.len>0:
        m.groups.endAt=m.groups.history.len
      m.groups.history.add incoming
      m.groups.changes=u.group.changes
      for patch in u.group.patches:
        if m.groups.preview.id!="" and patch.attachment.id==m.groups.preview.id and patch.attachment.unavailable:
          m.groups.clearGroupPreview()
        for row in m.groups.history.mitems:
          if row.seq==patch.seq:
            if patch.withdrawn and row.attachment.id!="" and m.groups.preview.id==row.attachment.id:
              m.groups.clearGroupPreview()
            row=patch
          elif row.quote==patch.seq:
            row.quoteText=if patch.withdrawn:"原消息已失效" else:patch.text
      m.groups.caughtUp=not u.group.more and not u.group.changesMore
    if m.groups.caughtUp:
      var summary=u.group.room
      if m.groups.history.len>0:summary.latest=m.groups.history[^1]
      m.groupRows.keepItIf(it.id!=summary.id)
      m.groupRows.add summary
    if not m.groups.caughtUp:m.groups.retry=getMonoTime()+initDuration(milliseconds=300)
    if m.groups.checkPending and m.groups.pendingId!="":
      m.groups.checkPending=false
      m.groupOperation(GroupCall(action:groupStatus,id:call.id,ticket:m.groups.pendingId))
  of groupStatus:
    if m.groups.pendingId==call.ticket:
      let item=m.groupSlot(call.id)
      if call.operation=="" and (u.group.revised or item.attachment!="" or item.quote>0):
        m.groupOperation(GroupCall(action:groupStatus,id:call.id,ticket:call.ticket,operation:"verify"),$item.groupSendBody())
        return
      let matches=if call.operation=="verify":u.group.matches else:u.group.savedText==item.pendingText
      if m.finishGroup(call.id,call.ticket,matches):
        m.note=if matches:"" else:"发送标识已使用，原草稿已保留"
        inc m.reset
  of groupAcknowledge:
    m.groups.acknowledged=call.cursor
    for room in m.groupRows.mitems:
      if room.id==call.id:room.unread=0
  of groupCreate:
    m.selectGroup(u.group.room.id,true)
  of groupJoin:
    m.selectGroup(call.id)
  of groupRemove:
    if call.target==m.username:
      m.selectGroup("")
    else:m.refreshGroups()
  of groupSend:
    if m.finishGroup(call.id,call.ticket,true):inc m.reset
    else:m.groups.checkPending=true
    m.refreshGroups(call.following)
  of groupAction:
    case call.operation
    of "edit":m.groups.editLine=GroupMessage()
    of "withdraw":m.groups.withdrawal=GroupMessage()
    of "forward":
      m.groups.forwarding=false
      m.groups.selecting=false
      m.groups.forwardId=""
      m.groups.picked= @[]
    else:
      m.groups.managingModes=false
      m.groups.modeBot=""
      m.groups.choosingHost=false
    m.refreshGroups()
  of groupLoadFile:
    m.groups.raw=u.group.raw
    m.groups.ocr=""
    m.groups.staged=u.group.file
    m.groups.staged.id=newId()
  of groupDeleteFile:
    m.groups.uploaded=GroupFile()
    m.groups.ask=""
    m.groups.askTarget=""
  of groupUpload:
    m.groups.uploaded=u.group.file
    m.groups.ask=""
    m.groups.askTarget=""
    m.groups.staged=GroupFile()
    m.groups.raw=""
  of groupReadFile:
    if call.operation=="save":
      m.note="文件已保存"
    elif m.groups.preview.id==u.group.file.id and u.group.file.mime=="application/pdf" and
        call.cursor!=m.groups.previewPage and u.material.data=="":
      m.groups.previewError="该页无法预览，可保存原文件"
    else:
      m.groups.preview=u.group.file
      m.groups.previewRaw=u.group.raw
      m.groups.previewImage=u.material.data
      m.groups.previewPage=call.cursor.int
      m.groups.previewPages=u.group.pdfPages
      m.groups.previewError=""
  of groupInvite:
    m.groups.inviteName=""
    inc m.reset
    m.refreshGroups()
  else:m.refreshGroups()

proc wantsGroupReceipt*(m:Model):bool =
  let d=m.groups
  m.panel==groupsPanel and d.current.versioned and d.caughtUp and d.endAt==0 and d.history.len>0 and
    d.history[^1].seq!=d.acknowledged and not d.readFailed and not d.managing and not d.mentionPicker and
    d.confirmation.action==noGroupAction and d.menuLine.seq==0 and d.editLine.seq==0 and d.withdrawal.seq==0 and
    d.preview.id=="" and d.staged.id=="" and not d.forwarding and not d.managingModes and not d.memberPicker

proc groupRefreshDue*(m:Model,foreground,atTail:bool):bool =
  if m.panel!=groupsPanel or not m.bound or m.groups.chooser!=0:return false
  if not foreground:return m.groupReadInFlight
  not m.groups.unavailable and m.phase==idle and (atTail and m.wantsGroupReceipt and getMonoTime()>=m.groups.receiptRetry or getMonoTime()>=m.groups.retry)

proc tickGroups*(m:var Model,foreground,atTail:bool):bool =
  if not m.groupRefreshDue(foreground,atTail):return false
  if not foreground:m.cancelGroupRead()
  elif getMonoTime()>=m.groups.retry:m.refreshGroups(atTail)
  elif atTail and m.wantsGroupReceipt and getMonoTime()>=m.groups.receiptRetry:
    let seq=m.groups.history[^1].seq
    m.groups.receiptRetry=getMonoTime()+initDuration(seconds=3)
    let generation=m.groups.current.generation
    m.groupOperation(GroupCall(action:groupAcknowledge,id:m.groups.selected,cursor:seq),
      $(%*{"seq":seq,"generation":generation}))
  else:return false
  true
