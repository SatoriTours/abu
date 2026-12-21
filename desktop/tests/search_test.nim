import std/[os,times,monotimes]
import ../[protocol,client]

var m=Model(server:paramStr(1),username:"global",password:"test-only")
proc settle() =
  let deadline=getMonoTime()+initDuration(seconds=8)
  while m.phase!=idle:
    doAssert getMonoTime()<deadline
    sleep(10)
    discard m.drain()
startClient()
try:
  m.login()
  settle()
  doAssert m.bound and m.ready
  m.searchHistory("计划",allRoles)
  settle()
  doAssert m.partial and m.hits.len==80
  doAssert m.hits[0].bot=="abu" and m.hits[16].bot=="star"
  let old=m.hits[16]
  m.jump(old)
  m.cancelSearch()
  m.searchHistory("今日计划 0",thisRole)
  settle()
  doAssert m.hits.len==1 and not m.partial and m.scope.bot=="abu"
  m.jump(old)
  doAssert m.phase==idle
  m.jump(m.hits[0])
  settle()
  doAssert m.selected=="0" and m.older and m.scope.bot=="abu"
  echo "80 hit limit, cancelled locator, stale result rejected OK"
  m.clearAccount()
  m.server=paramStr(1)
  m.username="budget"
  m.password="test-only"
  m.login()
  settle()
  m.searchHistory("absent",allRoles)
  settle()
  doAssert m.partial and m.hits.len==0
  echo "request cap includes role + session lists OK"
finally:
  closeClient()
