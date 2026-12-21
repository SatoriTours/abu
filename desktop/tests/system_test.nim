import std/[json,unittest,os,osproc]
import ../[protocol,alerts,ownership]
if paramCount()>0:
  quit(if acquireProfile():1 else:0)
suite "desktop integration":
  test "one writer; fresh processes cannot take the vault":
    check acquireProfile()
    let child=startProcess(getAppFilename(),args=["probe"],options={})
    check child.waitForExit(4000)==0
    child.close()
  test "silent baseline, new completions, same ID across sessions, logout":
    var m=Model(server:"https://one.invalid",username:"one",scope:Scope(bot:"abu",session:"default"))
    m.bindVerified("synthetic")
    let old= %*{"id":"job","sessionId":"alpha","status":"completed","botId":"abu","content":"old"}
    let fresh= %*{"id":"job","sessionId":"beta","status":"running","botId":"abu","content":"new"}
    let jobs= %*{"tasks":[old,fresh],"storageAvailable":true,"modelConfigured":true}
    check not m.observe(jobs)
    m.alerts.enabled=true
    check not m.observe(jobs)
    fresh["status"]= %"completed"
    check m.observe(jobs)
    check not m.observe(jobs)
    fresh["sessionId"]= %"third"
    check m.observe(jobs)
    m.clearAccount()
    check not m.alerts.enabled and not m.observe(jobs)
