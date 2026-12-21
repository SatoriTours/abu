## Run with tests/household.go; both clients are isolated loopback test logins.
import std/[os, times, monotimes, json, httpclient, strutils]
import ../[protocol,client]
let server = paramStr(1)
doAssert origin(server, true) == server
let phone = newHttpClient(timeout=3000, maxRedirects=0)
phone.headers = newHttpHeaders({"Content-Type":"application/json"})
let login = parseJson(phone.postContent(server & "/api/auth/login", """{"username":"family","password":"test-only"}"""))
phone.headers["Authorization"] = "Bearer " & login.field("token")
proc change(path, body:string, verb=HttpPost) =
  let r = phone.request(server & "/api/chat/" & path, httpMethod=verb, body=body)
  doAssert r.code.int in [200,201]
  discard r.body

doAssert phone.request(server & "/api/bots", httpMethod=HttpPost,
  body="""{"id":"leaf","name":"Leaf","avatar":"leaf","instructions":""}""").code.int==201

var m = Model(server:server,username:"family",password:"test-only")
var watch:ChatFollower
var foreground=true
var atTail=false
template until(condition:bool) =
  block:
    let deadline = getMonoTime()+initDuration(seconds=4)
    while not (condition):
      doAssert getMonoTime() < deadline, $m.phase & " " & m.note & " " & astToStr(condition)
      sleep(30)
      discard m.drain()
      discard watch.tickChat(m,foreground,atTail)

startClient()
try:
  m.login()
  until(m.ready and m.sync.cursor!="")
  doAssert m.token!=login.field("token")
  m.draft="keep draft"
  m.chooseBot("leaf")
  until(m.ready and m.scope.bot=="leaf" and m.sync.cursor!="")
  doAssert m.draft==""
  m.draft="leaf draft"
  discard watch.tickChat(m,true,false)
  sleep(150) # let the long poll subscribe before the other login deletes the role
  doAssert phone.request(server & "/api/bots/leaf",httpMethod=HttpDelete).code.int==200
  until(m.ready and m.scope.bot=="abu" and m.roles.len==1 and m.sync.cursor!="")
  doAssert m.draft=="keep draft" and m.roles[0].id=="abu"
  change("messages","""{"id":"afterBot","content":"surviving role"}""")
  until(m.page.rows.len==1 and m.page.rows[0].id=="afterBot")
  doAssert m.draft=="keep draft" and not m.syncDisabled
  change("messages","",HttpDelete)
  until(m.page.rows.len==0)
  echo "Go: long-poll role deletion -> abu receives new messages with own draft OK"
  m.panel=historyPanel
  change("sessions","""{"id":"work"}""")
  change("messages","""{"sessionId":"work","content":"other","id":"m1"}""")
  until(m.sessions.len==2 and m.sync.revision("work").unread)
  change("messages","""{"content":"same","id":"m2"}""")
  until(m.page.rows.len==1 and m.sync.revision("default").unread)
  change("replies","""{"messageId":"m2"}""")
  until(m.page.rows[^1].status=="completed")
  doAssert m.draft=="keep draft"
  m.panel=home
  for i in 1..5:
    discard watch.tickChat(m,true,false)
    sleep(50)
  doAssert m.sync.revision("default").unread
  atTail=true
  until(not m.sync.revision("default").unread)
  doAssert m.sync.revision("work").unread
  foreground=false
  discard watch.tickChat(m,false,false)
  change("messages/m2","""{"content":"edited"}""",HttpPut)
  foreground=true
  until(m.page.rows[^1].content=="edited")
  change("messages/m2","",HttpDelete)
  until(m.page.rows.len==0)
  atTail=false
  m.choose("abu","work")
  until(m.ready and m.page.rows.len==1 and m.sync.revision("work").unread)
  # Delete after rendering but before the next tick posts the receipt.
  change("sessions/work","",HttpDelete)
  atTail=true
  discard watch.tickChat(m,true,true)
  until(m.ready and m.scope.session=="default" and m.sessions.len==1 and m.sync.cursor!="")
  change("messages","""{"id":"afterSession","content":"surviving chat"}""")
  until(m.page.rows.len==1 and m.page.rows[0].id=="afterSession")
  change("messages","",HttpDelete)
  until(m.page.rows.len==0)
  echo "Go: deleted session during read -> default still receives new messages OK"
  doAssert m.draft=="keep draft"
  discard watch.tickChat(m,true,true)
  sleep(150)
  m.sendMessage()
  until(m.phase==idle and m.page.rows.len==1 and m.page.rows[^1].status=="completed")
  doAssert m.draft==""
  change("messages","",HttpDelete)
  until(m.page.rows.len==0)
  m.logout()
  until(m.phase==idle)
  doAssert m.sync.cursor=="" and m.token==""
  echo "Go two logins: directory, unread, visibility, reply, edit, delete, resume, send while polling, clear, logout OK"
finally:
  phone.close()
  closeClient()
