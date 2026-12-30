import std/[os, monotimes, times]
import ../[protocol,client]

var m = Model(server:paramStr(1),username:"daily",password:"test-only")
template settle() =
  block:
    let until = getMonoTime() + initDuration(seconds=7)
    while m.phase != idle:
      doAssert getMonoTime() < until, $m.phase
      sleep(15)
      discard m.drain()

startClient()
try:
  let trusted=m.server
  m.login()
  m.server="http://127.0.0.1:1"
  m.username="wrong"
  settle()
  doAssert m.token=="" and not m.ready and m.roles.len==0
  echo "mismatched in-flight origin discarded OK"
  m.server=trusted
  m.username="daily"
  m.password="test-only"
  m.login()
  settle()
  doAssert m.ready
  var altered=m
  altered.server="http://127.0.0.1:1"
  altered.refresh()
  doAssert altered.token=="" and altered.phase==idle
  echo "mismatched authenticated origin rejected before dispatch OK"
  let valid = m.token
  m.bindVerified("invalid")
  m.resumeLogin()
  settle()
  doAssert m.token == "" and not m.ready
  m.username = "daily"
  m.bindVerified(valid)
  m.initialBot = "star"
  m.initialSession = "removed-session"
  m.resumeLogin()
  settle()
  doAssert m.ready and m.scope.bot == "star" and m.scope.session=="default"
  m.recents.add Recent(bot:"abu",session:"missing",preview:"unavailable")
  m.chooseBot("abu")
  settle()
  doAssert m.ready and m.scope.session=="default" and m.recent("abu").preview!="unavailable"
  m.choose("abu","default")
  settle()
  m.draft = "草稿"
  m.fetchModels()
  settle()
  doAssert m.catalogItems.len == 2
  m.newChat("pro","selected")
  settle()
  doAssert m.effectiveModel == "pro" and m.draft == ""
  let sid = m.scope.session
  m.renameChat("工作计划")
  settle()
  doAssert m.sessions[0].label == "工作计划"
  m.draft="独立会话草稿"
  m.chooseBot("star")
  settle()
  doAssert m.scope.bot=="star" and m.scope.session=="default" and m.draft==""
  m.chooseBot("abu")
  settle()
  doAssert m.scope.session==sid and m.draft=="独立会话草稿"
  m.draft=""
  m.draft = "今日会议"
  m.sendMessage()
  let epoch=m.epoch
  m.choose("star","default")
  m.newChat()
  m.searchHistory("x",thisRole)
  doAssert m.epoch==epoch and m.phase==posting and m.scope.session==sid
  settle()
  doAssert m.page.rows.len == 1 and m.page.rows[0].status == "completed"
  let id = m.page.rows[0].id
  m.draft = "保留下一条"
  m.retryReply()
  settle()
  doAssert m.page.rows.len == 1 and m.page.rows[0].id == id and m.draft == "保留下一条"
  m.editLatest("更新会议")
  let editingEpoch=m.epoch
  m.choose("star","default")
  m.newRole()
  m.loadPage()
  doAssert m.phase==editing and m.scope.session==sid and m.epoch==editingEpoch
  settle()
  doAssert m.page.rows.len == 1 and m.page.rows[0].content == "更新会议"
  m.quote = id
  m.draft = "引用"
  m.sendMessage()
  settle()
  doAssert m.page.rows[^1].quote == id and m.quote == ""
  m.material = Material(name:"预览.txt",mime:"text/plain",data:"预览")
  m.draft = "未附加"
  m.sendMessage()
  doAssert m.panel == attachment and m.phase == idle
  m.material = Material(name:"材料.txt",mime:"text/plain",data:"临时内容",modelId:"pro",destination:"target")
  m.draft = "目标改变"
  m.sendMessage()
  m.sendMessage(confirmed=true)
  settle()
  doAssert m.material.destination == "" and m.panel == attachment and m.draft == "目标改变"
  doAssert m.activeModel.destination == ""
  m.fetchModels()
  settle()
  m.material.destination = m.activeModel.destination
  m.draft = "摘要"
  m.sendMessage()
  doAssert m.panel == confirmSend and m.phase == idle
  m.sendMessage(confirmed=true)
  settle()
  doAssert m.page.rows[^1].material == "材料.txt" and m.material.name == ""
  m.choose("abu","default")
  settle()
  doAssert m.draft == "草稿"
  m.material = Material(name:"留在阿布.txt",mime:"text/plain",data:"保密")
  m.quote = "9"
  m.desk.control = "old"
  m.searchHistory("今日计划 0",allRoles)
  settle()
  doAssert m.hits.len == 2 and not m.partial
  let stale = m.hits[0]
  let target = m.hits[1]
  doAssert stale.bot == "abu" and target.bot == "star" and target.role == "星河"
  doAssert target.title == "默认对话" and target.session=="default" and target.id==stale.id
  m.jump(target)
  settle()
  doAssert m.scope.bot=="star" and m.selected=="0" and m.older and m.panel==reading
  doAssert m.draft=="" and m.material.data=="" and m.quote=="" and m.desk.control==""
  doAssert m.sessions.len==1 and m.sessions[0].id=="default"
  m.jump(stale)
  doAssert m.phase==idle and m.scope.bot=="star"
  m.draft="星河草稿"
  m.choose("abu","default")
  settle()
  doAssert m.draft=="草稿" and m.quote=="9" and m.material.name=="留在阿布.txt"
  m.material=Material()
  m.quote=""
  m.searchHistory("今日计划",allRoles)
  m.cancelSearch()
  doAssert m.phase==idle and m.hits.len==0
  echo "all roles: duplicate session + message, opaque page, stale click, drafts, control and cancellation OK"
  m.searchHistory("明天",thisRole)
  m.cancelSearch()
  doAssert m.phase == idle and m.hits.len == 0
  m.searchHistory("更新会议",thisRole)
  settle()
  doAssert m.hits.len == 1 and m.hits[0].session == sid
  m.jump(m.hits[0])
  settle()
  doAssert m.scope.session == sid and m.selected == id and m.panel == reading
  m.removeMessage(id)
  settle()
  doAssert m.page.rows.len == 2
  m.clearChat()
  settle()
  doAssert m.page.rows.len == 0
  m.deleteChat()
  settle()
  doAssert m.scope.session == "default" and m.sessions.len == 1 and m.draft == "草稿"
  m.searchHistory("今日计划 0",thisChat)
  settle()
  doAssert m.hits.len == 1 and m.hits[0].before == "2"
  m.jump(m.hits[0])
  settle()
  doAssert m.older and m.selected == "0", $m.older & ":" & m.selected & ":" & m.note
  m.newChat()
  settle()
  m.fetchModels()
  settle()
  m.reviewModelSwitch(m.catalogItems[1])
  doAssert m.panel == confirmModelSwitch and m.effectiveModel != "pro" and m.phase == idle
  m.setModel("pro")
  settle()
  doAssert m.effectiveModel == "pro" and m.sessionChoice.routing == "fixture-route-1"
  m.draft = "resume-run"
  m.sendMessage()
  settle()
  doAssert m.page.rows[^1].status == "running" and not m.canSend
  m.recover()
  settle()
  doAssert m.canSend and m.page.rows[^1].status == "completed" and m.note == "", m.note
  m.draft = "resume-run"
  m.sendMessage()
  settle()
  doAssert m.running
  m.stopReply()
  settle()
  doAssert m.page.rows[^1].status == "interrupted" and m.canSend
  m.logout()
  settle()
  doAssert m.drafts.len == 0 and m.recents.len == 0
  echo "daily: models, rename, edit, regenerate, quote, material, search, delete, resume, logout OK"
finally:
  closeClient()
