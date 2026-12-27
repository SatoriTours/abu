import std/[os, json, strutils, times, monotimes]
import ../[client, protocol, features]

var m=Model(server:paramStr(1), username:"workflow", password:"test-only")
proc settle() =
  let deadline=getMonoTime()+initDuration(seconds=8)
  while m.phase!=idle:
    doAssert getMonoTime()<deadline,$m.phase
    sleep(10)
    discard m.drain()
startClient()
try:
  m.login()
  settle()
  doAssert m.bound and m.ready
  if paramStr(2)=="lose":
    m.perform(taskAdd,"ordinary-task",%*{"botId":"abu","sessionId":"default",
      "id":"ordinary-task","content":"synthetic task"})
    settle()
    doAssert m.readReceipt().id=="ordinary-task"
    doAssert "仍保留" in m.note
  else:
    let original=m.readReceipt()
    doAssert original.id=="ordinary-task" and original.content=="synthetic task"
    m.choose("star","default")
    settle()
    doAssert m.readReceipt().id==""
    m.choose("abu","other")
    settle()
    doAssert m.readReceipt().id==""
    m.choose("abu","default")
    settle()
    var other=Model(server:m.server,username:"different",scope:m.scope)
    other.bindVerified("synthetic")
    doAssert other.readReceipt().id==""
    other=Model(server:"http://127.0.0.1:1",username:m.username,scope:m.scope)
    other.bindVerified("synthetic")
    doAssert other.readReceipt().id==""
    m.newDesk()
    m.desk.taskSession=m.scope.session
    m.perform(taskRead,"other-task")
    settle()
    doAssert m.desk.data{"task","id"}.getStr=="other-task"
    m.prepareAction(taskAdd,original.id,%*{"content":original.content},"重试原任务",receiptRetry=true)
    doAssert m.desk.confirmReceiptRetry and not m.desk.receiptCheck
    m.previous()
    doAssert m.desk.form==overview and not m.desk.confirmReceiptRetry and not m.desk.receiptCheck
    m.refreshTool()
    settle()
    m.focusRefresh()
    settle()
    doAssert not m.desk.failed and m.desk.data{"task","id"}.getStr=="other-task" and m.readReceipt()==original
    m.recoverTask(original)
    settle()
    doAssert m.readReceipt()==original and m.desk.failed
    m.recoverTask(original,true)
    settle()
    doAssert m.readReceipt().id=="" and m.desk.data{"task","status"}.getStr=="completed"
    m.backDesk()

    m.panel=search
    m.query="计划 %"
    m.historySearch=HistorySearch(bot:"abu",fromTime:"2026-12-12T09:00:00+00:00",toTime:"2026-12-13T00:00:00Z")
    m.searchRange=thisRole
    m.searchServer()
    settle()
    doAssert m.hits.len==20 and m.historySearch.cursor=="20"
    let first=m.hits[0]
    m.searchServer(true)
    settle()
    doAssert m.hits.len>0 and m.hits[0].session=="other" and m.historySearch.cursor==""
    m.jump(first)
    doAssert m.phase==idle
    m.jump(m.hits[0])
    settle()
    doAssert m.panel==reading and m.scope.session=="other" and m.older and m.selected!=""
    m.refresh()
    settle()
    m.panel=search
    m.searchRange=thisChat
    m.historySearch=HistorySearch(bot:"abu")
    m.query="过期"
    m.searchServer()
    settle()
    doAssert m.hits.len==1
    m.jump(m.hits[0])
    settle()
    doAssert m.panel==search and "过期" in m.note
    m.panel=search
    m.historySearch=HistorySearch(bot:"abu")
    m.query="旧接口"
    m.searchServer()
    settle()
    doAssert "升级服务器" in m.note
    m.searchHistory("材料例.txt",thisChat)
    settle()
    doAssert m.hits.len==1 and "材料" in m.hits[0].snippet

    m.panel=exportPanel
    let path=paramStr(3)
    m.exportPath=path
    m.startExport()
    settle()
    doAssert "已导出" in m.note
    let lines=readFile(path).strip.splitLines
    doAssert lines.len==20
    doAssert parseJson(lines[0]).field("sessionId")=="other"
    doAssert "测试引用" in readFile(path) and "材料例.txt" in readFile(path)
    doAssert "fixture-workflow" notin readFile(path)
    m.exportPath=path
    m.startExport()
    settle()
    doAssert "导出失败" in m.note and readFile(path).strip.splitLines==lines
    m.exportPath=path & ".cancel"
    m.startExport()
    m.cancelExport()
    settle()
    doAssert "已取消" in m.note and not fileExists(path & ".cancel")
    m.choose("abu","badexport")
    settle()
    m.panel=exportPanel
    m.exportPath=path & ".failed"
    m.startExport()
    settle()
    doAssert "导出失败" in m.note and not fileExists(path & ".failed")
    m.choose("abu","other")
    settle()

    m.loadSummary()
    settle()
    doAssert "早期摘录夹具" in m.earlySummary
    m.panel=home
    m.draft="普通提问"
    m.sendMessage()
    settle()
    doAssert m.page.rows[^1].lookup.len==0
    m.toggleLookup()
    m.draft="查询公开资料"
    m.sendMessage()
    settle()
    doAssert not m.autoLookup and m.page.rows[^1].lookup.len==2
    doAssert m.page.rows[^1].lookup[0].sources == @["https://example.com/source"]
    m.selected=m.page.rows[^1].id
    m.panel=handoffPanel
    m.lookupHandoff("open")
    settle()
    doAssert m.handoffTarget.id=="" and "未能核实" in m.note
    m.lookupHandoff("open")
    settle()
    doAssert m.handoffTarget.opened and m.handoffTarget.url=="https://example.com/verify"
    m.lookupHandoff("browser")
    settle()
    doAssert m.panel==servicesPanel and m.desk.identity=="dedicated"
    m.backDesk()
    m.selected=m.page.rows[^1].id
    m.panel=handoffPanel
    let run=m.page.rows[^1].run
    m.resumeLookup()
    settle()
    doAssert m.page.rows[^1].run!=run and m.page.rows[^1].reply=="已复查"
    m.toggleLookup()
    m.draft="另一条查询"
    m.sendMessage()
    settle()
    m.selected=m.page.rows[^1].id
    m.panel=handoffPanel
    m.lookupHandoff("cancel")
    settle()
    doAssert m.panel==reading and m.page.rows[^1].ticket.id==""
    m.panel=exportPanel
    m.exportPath=path & ".sources"
    m.startExport()
    settle()
    let exported=readFile(path & ".sources")
    doAssert "https://example.com/source" in exported and "handoff-ticket" notin exported
    m.perform(planList)
    settle()
    m.draftPlan("web_monitor")
    m.desk.target="https://example.com/notice"
    m.desk.text=repeat("字",webMonitorContentLimit+1)
    var rejected=false
    try: discard m.planBody()
    except ValueError: rejected=true
    doAssert rejected
    m.desk.text=repeat("字",webMonitorContentLimit)
    let plan=m.planBody()
    let id=plan.field("id")
    m.perform(planAdd,id,plan)
    settle()
    doAssert m.desk.data{"plan","kind"}.getStr=="web_monitor"
    for paused in [true,false]:
      m.perform(planPause,id,%*{"paused":paused})
      settle()
      doAssert m.desk.data{"plan","status"}.getStr==(if paused:"paused" else:"active")
    m.perform(planDelete,id)
    settle()
    doAssert m.desk.data["plans"].len==0
    echo "restart receipt, scoped search, exact reads, complete export, lookup, handoff and monitor OK"
finally:closeClient()
