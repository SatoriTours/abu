import std/[os,times,monotimes,json,strutils]
import ../[protocol,client,features]

var m = Model(server:paramStr(paramCount()),username:"family",password:"test-only")
proc settle() =
  let deadline = getMonoTime()+initDuration(seconds=9)
  while m.phase != idle:
    doAssert getMonoTime() < deadline, $m.phase
    sleep(12)
    discard m.drain()

template call(op:Operation,id="",body:JsonNode=nil) =
  m.perform(op,id,body)
  settle()
  doAssert m.desk.data != nil and not m.desk.failed, $op & " " & m.note

startClient()
try:
  m.login()
  settle()
  doAssert m.ready and m.scope.bot=="abu"
  m.draft = "保留聊天草稿"
  m.roleName = "伙伴"
  m.newRole()
  settle()
  let bot = m.scope.bot
  doAssert bot!="abu"
  call(roleRead)
  call(roleWrite,bot,%*{"name":"助手","avatar":"wave","instructions":"只做摘要","revision":m.desk.data["revision"]})
  doAssert m.roles[^1].label=="助手"
  call(memoryList)
  let mid = newId()
  call(memoryAdd,mid,%*{"id":mid,"text":"喜欢短句","botId":bot})
  call(memoryEdit,mid,%*{"text":"简洁","botId":bot,"revision":1,"shared":true})
  doAssert m.desk.data["memories"][0].flag("shared")
  call(autoSet,"",%*{"botId":bot,"revision":0,"enabled":true})
  doAssert m.desk.data["auto"].flag("enabled")
  m.choose("abu","default")
  settle()
  call(memoryList)
  doAssert m.desk.data["memories"].len==0 and not m.desk.data["auto"].flag("enabled")
  m.choose(bot,"default")
  settle()
  call(memoryDelete,mid,%*{"botId":bot,"revision":2})
  doAssert m.desk.data["memories"].len==0
  echo "Go roles, owner isolation, memory CRUD/share, auto OK"
  m.choose("abu","default")
  settle()
  doAssert m.draft=="保留聊天草稿"
  m.sendMessage()
  settle()
  let source = m.page.rows[^1].id
  call(teamRead)
  call(teamSet,"",%*{"botId":"abu","sessionId":"default","revision":0,"enabled":true})
  m.desk.text="摘要"
  m.desk.source=source
  m.desk.target=bot
  let directed=m.teamBody()
  let rid=directed.field("id")
  doAssert directed.field("targetDestinationId")=="offline-test"
  call(teamStart,rid,directed)
  call(teamRead)
  doAssert m.desk.data["runs"][0].field("id")==rid
  let second=newId()
  call(teamStart,second,%*{"id":second,"task":"hold","revision":1,"botId":"abu","sessionId":"default",
    "sourceMessageId":source,"targetBotId":bot,"targetModelId":"","targetDestinationId":"offline-test"})
  call(teamCancel,second,%*{"botId":"abu","sessionId":"default"})
  doAssert m.desk.data["runs"][1].field("status")=="cancelled"
  echo "Go directed collaboration receipt + cancel OK"
  let legacy=newId()
  call(taskAdd,legacy,%*{"botId":"abu","content":"hold","id":legacy})
  call(taskRead,legacy)
  call(taskCancel,legacy)
  doAssert m.desk.data["task"].field("status")=="cancelled"
  let retry=newId()
  call(taskAdd,retry,%*{"botId":"abu","content":"hold","id":retry})
  doAssert m.desk.data["task"].field("id")==retry
  call(taskCancel,retry)
  echo "Go legacy task cancellation and explicit retry with a new ID OK"
  m.newDesk()
  let tid = newId()
  call(taskAdd,tid,%*{"botId":"abu","sessionId":"default","content":"任务","id":tid})
  call(taskList)
  call(taskRead,tid)
  doAssert m.desk.data["task"].field("sessionId")=="default"
  for i in 0..<30:
    if m.desk.data["task"].field("status")=="completed":break
    sleep(50)
    m.focusRefresh()
    settle()
  doAssert m.desk.data["task"].field("status")=="completed"
  let fallback=m.desk.data{"fromList"}.getBool
  if paramCount()==1:doAssert not fallback
  m.backDesk()
  m.refresh()
  settle()
  doAssert m.page.rows.len>=2
  echo "Go linked task completed, history refreshed, scoped list fallback: ",fallback
  let slow=newId()
  call(taskAdd,slow,%*{"botId":"abu","sessionId":"default","content":"hold","id":slow})
  m.perform(taskCancel,slow)
  settle()
  if m.desk.failed:
    doAssert paramCount()==2 and paramStr(1)=="--legacy" and fallback and "未确认取消" in m.note
    echo "LIMIT: legacy server cannot cancel a scoped task; not reported as success"
  else:
    doAssert m.desk.data["task"].field("status")=="cancelled"
    echo "Go linked task cancellation OK"
  m.backDesk()
  m.draft="明天下午三点提醒我读书"
  m.sendMessage()
  settle()
  doAssert m.page.rows[^1].reminder != "" and m.page.rows[^1].reply == ""
  let plan=m.page.rows[^1].reminder
  doAssert m.desk.form == planForm
  doAssert m.planBody().field("id")==plan
  m.prepareAction(planAdd,plan,m.planBody(),"确认")
  doAssert m.phase==idle and m.desk.form==confirmForm
  m.previous()
  doAssert m.desk.form==planForm and m.desk.planId==plan
  call(planAdd,plan,%*{"botId":"abu","sessionId":"default","content":"读书","id":plan,
      "kind":"reminder","frequency":"weekly","localTime":"15:00","weekday":3,"timeZone":"Asia/Shanghai"})
  call(planList)
  doAssert m.desk.data["plans"].len==1
  call(planPause,plan,%*{"paused":true})
  call(planPause,plan,%*{"paused":false})
  call(planDelete,plan)
  doAssert m.desk.data["plans"].len==0
  echo "Go task detail, reminder draft and explicit schedule lifecycle OK"
  call(todoRead)
  call(todoSave,"",%*{"mutationId":newId(),"baseRevision":0,"items":[{"id":"first","text":"取件","done":false}]})
  doAssert m.desk.data["revision"].getInt==1
  let edit=m.todoUpdate("first","取件",true)
  doAssert edit["items"][0].flag("done") and not m.desk.data["items"][0].flag("done")
  call(todoSave,"",edit)
  call(todoSave,"",edit)
  let stale=edit.copy()
  stale["mutationId"]= %newId()
  m.perform(todoSave,"",stale)
  settle()
  doAssert m.desk.failed and m.token!=""
  m.backDesk()
  call(mailStatus)
  doAssert m.desk.data.field("state")=="unconfigured"
  call(webStatus)
  doAssert not m.desk.data.flag("enabled")
  m.choose(bot,"default")
  settle()
  m.perform(roleDelete,bot)
  settle()
  doAssert m.scope.bot=="abu"
  m.logout()
  settle()
  m.username="other"
  m.password="test-only"
  m.login()
  settle()
  call(todoRead)
  doAssert m.desk.data["items"].len==0
  echo "Go App Session account isolation, unavailable integrations, role delete OK"
finally: closeClient()
