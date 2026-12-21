import std/[os,json,monotimes,times]
import ../[protocol,client,features]

var m=Model(server:paramStr(1),username:"family",password:"test-only")
proc settle() =
  let limit=getMonoTime()+initDuration(seconds=7)
  while m.phase!=idle:
    doAssert getMonoTime()<limit
    sleep(12)
    discard m.drain()

template call(op:Operation,id="",data:JsonNode=nil) =
  m.perform(op,id,data)
  settle()
  doAssert not m.desk.failed, $op & ": " & m.note

startClient()
try:
  m.login()
  settle()
  doAssert m.bound
  call(mailStatus)
  let email=m.desk.data.field("email")
  call(mailConfirm,"",%*{"email":email,"attemptId":m.desk.data.field("attemptId"),"browserCode":"12345678"})
  call(mailInbox)
  call(mailRead,"msg")
  doAssert m.desk.data.field("text")=="literal <html>mail</html>"
  call(mailDisconnect)
  call(mailStart,"",%*{"email":email})
  doAssert trustedOAuth(m.desk.oauth,m.server)
  call(mailCancel,"",%*{"attemptId":m.desk.data.field("attemptId")})
  doAssert m.desk.oauth=="" and m.desk.data.field("state")=="disconnected"
  m.perform(mailStart,"",%*{"email":email})
  settle()
  doAssert m.desk.failed and m.desk.oauth==""
  echo "mail start, cancel, confirmation, read, disconnect and untrusted redirect blocked OK"
  m.newDesk()
  call(webStatus)
  call(webEnsure,"",%*{"botId":"abu"})
  call(webGrant,"test",%*{"botId":"abu","granted":true,"confirmShare":true,"expectedRevision":1})
  call(webOpen,"test",newJObject())
  doAssert m.desk.image!="" and m.desk.control!=""
  m.sendInput("tap",x=241,y=300)
  settle()
  doAssert m.desk.image!=""
  call(webRelease,"test",m.desk.webBody())
  doAssert m.desk.control=="" and m.desk.image==""
  call(webClaim,"test",%*{"generation":m.desk.generation,"token":"","force":false})
  doAssert m.desk.control!=""
  m.sendInput("reload")
  settle()
  doAssert m.desk.control=="" and m.desk.failed and m.desk.image==""
  m.sendInput("back")
  doAssert m.phase==idle
  call(webStatus)
  call(webClaim,"test",%*{"generation":m.desk.generation,"token":"","force":true})
  call(webClose,"test",m.desk.webBody())
  call(webStart,"test",%*{"id":"job","content":"read","sessionId":"default","botId":"abu"})
  call(webCancel,"job",newJObject())
  doAssert m.desk.data["tasks"][0].field("status")=="cancelled"
  echo "web grant, generation-bounded screen, tap, release, reclaim, stale, close and task cancel OK"
  m.newDesk()
  m.perform(todoRead)
  settle()
  doAssert m.desk.failed and m.bound
  m.logout()
  settle()
  doAssert m.desk.control=="" and m.desk.image=="" and m.desk.data==nil
  echo "app session rejection does not expire the account OK"
finally:closeClient()
