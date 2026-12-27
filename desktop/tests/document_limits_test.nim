import std/[json, monotimes, os, strutils, times, unicode]
import ../[client, protocol]

var m=Model(server:paramStr(1),username:"limits",password:"test-only")
proc settle() =
  let deadline=getMonoTime()+initDuration(seconds=25)
  while m.phase!=idle:
    doAssert getMonoTime()<deadline,$m.phase
    sleep(10)
    discard m.drain()
proc maxTurn(row:Message) =
  doAssert row.reply.runeLen==16000
  doAssert row.documentIds.len==4 and row.documentSources.len==2048
  doAssert row.documentSources[^1].segment==512 and row.documentSources[^1].name.runeLen==120

startClient()
try:
  m.login()
  settle()
  doAssert m.ready,m.note
  maxTurn(m.page.rows[^1])
  let old=m.page.rows[^1]
  m.panel=confirmRetry
  m.retryReply(old.id)
  settle()
  doAssert m.note=="" and m.page.rows[^1].run!=old.run,m.note
  maxTurn(m.page.rows[^1])
  m.refresh()
  settle()
  maxTurn(m.page.rows[^1])

  m.panel=exportPanel
  let path=paramStr(2)
  m.exportPath=path
  m.startExport()
  settle()
  doAssert fileExists(path) and "已导出 1 条消息" in m.note,m.note
  let rows=readFile(path).strip.splitLines
  let turn=parseJson(rows[1])
  doAssert turn.field("reply").runeLen==16000
  doAssert turn["documentSources"].len==2048 and turn["documentSources"][2047].field("text")=="原文"

  m.choose("abu","many")
  settle()
  doAssert m.ready and m.page.rows[^1].id=="largest-15" and m.page.before!="",m.note
  maxTurn(m.page.rows[^1])
  echo "maximum grouped documents: exact GET before retry, SSE done, history and all exported sources OK"
finally:closeClient()
