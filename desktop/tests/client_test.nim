import std/[os, monotimes, times, strutils]
import ../[protocol, client, vault]

var m = Model(server:paramStr(1))
template until(condition: bool) =
  block:
    let deadline = getMonoTime() + initDuration(seconds=5)
    while not (condition):
      if getMonoTime() > deadline: raise newException(IOError, "timed out in " & $m.phase)
      sleep(15)
      discard m.drain()
template settle() = until(m.phase == idle)

startClient()
try:
  if paramCount() == 2:
    m.username = "family"
    m.password = "test-only"
    m.login()
    settle()
    doAssert m.ready == (paramStr(2) == "trusted")
    closeClient()
    quit 0
  for user in ["wrong","redirect","cross","reset","mime","mismatch","expired","family"]:
    m.username = user
    m.password = "test-only"
    m.login()
    settle()
    doAssert m.password.len == 0
    if user != "family": doAssert m.token.len == 0 and not m.ready
  doAssert m.ready and m.roles.len == 2 and m.sessions.len == 1
  doAssert m.page.rows.len == 16 and m.page.before == "2"
  m.loadPage(m.page.before)
  settle()
  doAssert m.page.rows.len == 2 and m.page.rows[0].id == "0"
  m.newChat()
  settle()
  doAssert m.scope.session != "default" and m.ready and m.page.rows.len == 0
  echo "identity, 401, roles, session creation and before cursor OK"
  for mode in ["lost-before-save", "lost-after-save"]:
    m.draft = mode
    m.sendMessage()
    settle()
    doAssert m.navigationLocked and m.draft==mode and "无法核对历史" in m.note
    m.refresh()
    settle()
    doAssert m.canSend and not m.navigationLocked and "无法核对历史" notin m.note
    if mode == "lost-before-save":
      doAssert m.draft == mode and m.page.rows.len == 0 and "未确认" in m.note
    else:
      doAssert m.draft == "" and m.page.rows.len == 1
      doAssert m.page.rows[0].reply=="" and "已保存" in m.note and "请求回复" in m.note
  echo "lost POST responses reconciled without replay OK"
  for mode in ["refresh","中文\n第二行","error","drop","bad-run","legacy","stop-race","stop",
               "stop-missing","stop-other","stop-running","stop-finished","stop-check-error","late"]:
    m.draft = mode
    m.sendMessage()
    until(m.phase == streaming and m.page.rows[^1].reply == "你好，")
    doAssert m.page.rows[^1].content == mode
    let reset = m.reset
    if mode == "legacy" or mode.startsWith("stop"):
      m.draft = mode
      if mode != "legacy": m.stopReply()
      m.sendMessage()
      doAssert m.phase in {streaming,stopping}
    if mode == "late":
      m.draft = "私密草稿"
      m.choose("star","default")
    settle()
    if mode == "legacy" or mode.startsWith("stop"):
      doAssert m.draft == mode and m.reset == reset
    case mode
    of "refresh":
      doAssert "无法核对" in m.note and not m.canSend
      m.draft = "pending"
      m.refresh()
      settle()
      doAssert m.page.rows[^1].content == "refresh" and m.page.rows[^1].status == "completed"
      doAssert m.draft == "pending" and m.canSend and m.note == "", m.note
      m.sendMessage()
      settle()
      doAssert m.page.rows[^1].content == "pending" and m.page.rows[^1].status == "completed"
    of "error": doAssert m.page.rows[^1].status == "failed"
    of "drop": doAssert m.page.rows[^1].reply == "已从历史恢复"
    of "bad-run": doAssert m.note.len > 0
    of "legacy": doAssert m.page.rows[^1].reply == "来自历史" and m.note == ""
    of "stop", "stop-race":
      doAssert m.page.rows[^1].status == "interrupted"
      doAssert m.note == "回复已中断", mode & ": " & m.note
    of "stop-missing","stop-other":
      doAssert "未确认" in m.note and not m.canSend
      m.choose("abu","default")
      settle()
    of "stop-finished": doAssert m.note == "回复已完成"
    of "stop-running","stop-check-error":
      if mode == "stop-running": doAssert "未确认" in m.note
      else: doAssert "无法核对" in m.note
      m.sendMessage()
      doAssert m.phase == idle and not m.canSend
      m.refresh()
      doAssert m.phase == checking and m.ready and not m.canSend
      settle()
      doAssert m.note == "回复已中断" and m.draft == mode and m.reset == reset and m.canSend
    of "late":
      sleep(1650)
      discard m.drain()
      doAssert m.scope.bot == "star" and m.draft == "" and m.page.rows[^1].id == "17"
    else: doAssert m.page.rows[^1].reply == "你好，世界！" and m.page.rows[^1].status == "completed"
    echo "stream case ", mode, " OK"
  m.roleName = "读书伙伴"
  m.instructions = "一起读书"
  m.newRole()
  settle()
  doAssert m.roles.len == 3 and m.scope.bot == m.roles[^1].id and m.ready
  doAssert m.roleName == "" and m.instructions == ""
  echo "role creation and default session OK"
  m.draft = "expired-session"
  m.sendMessage()
  settle()
  doAssert m.token == "" and m.draft == "" and m.roles.len == 0 and m.page.rows.len == 0
  m.username = "oldids"
  m.password = "test-only"
  m.login()
  settle()
  doAssert m.ready and m.page.before == "old item +&?/#%读" and m.page.rows[^1].id == "old item"
  m.loadPage(m.page.before)
  settle()
  doAssert m.ready and m.page.rows.len == 2 and m.page.rows[0].id == "0"
  echo "opaque history id + encoded query cursor OK"
  m.logout()
  settle()
  m.username = "second"
  m.password = "test-only"
  m.login()
  settle()
  doAssert m.ready and m.roles.len == 2 and m.sessions.len == 1 and m.draft == ""
  echo "401 wipes account, new account clean OK"
  m.logout()
  settle()
  doAssert m.token == "" and m.page.rows.len == 0 and m.draft == ""

  m.toggleRegistration()
  doAssert m.registerMode
  m.password = "test-only"
  m.inviteCode = "fixture-invite"
  m.toggleRegistration()
  doAssert not m.registerMode and m.password == "" and m.inviteCode == ""
  m.toggleRegistration()
  m.username = "new-member"
  m.password = "密碼"  # Six UTF-8 bytes.
  m.inviteCode = "fixture-invite"
  m.register()
  doAssert m.phase == idle and "8–128" in m.note and m.password == "" and m.inviteCode == ""
  m.password = " test-only "
  m.register()
  doAssert m.phase == idle and "邀请码" in m.note
  m.password = " test-only "
  m.inviteCode = repeat('i',4096)
  m.register()
  doAssert m.phase == idle and "过长" in m.note
  for (user, expected) in [
    ("reg-invite","邀请码无效"), ("reg-closed","关闭注册"),
    ("reg-taken","已被使用"), ("reg-reserved","已预留"),
    ("reg-password","8–128"), ("reg-limited","过于频繁"),
    ("reg-error","注册未确认"), ("reg-reset","注册未确认"),
    ("reg-status","注册未确认"), ("reg-identity","注册未确认")]:
    m.username = user
    m.password = " test-only "
    m.inviteCode = if user == "reg-invite": "wrong-invite" else: "fixture-invite"
    m.register()
    settle()
    doAssert m.registerMode and not m.bound and not m.ready
    doAssert m.password == "" and m.inviteCode == ""
    doAssert expected in m.note and "fixture-invite" notin m.note, m.note
  m.username = " New-Member "
  m.password = " test-only "
  m.inviteCode = " " & repeat('i',257) & " "
  m.register()
  doAssert m.phase == registering and m.navigationLocked
  doAssert m.password == "" and m.inviteCode == ""
  let epoch = m.epoch
  m.register()
  m.login()
  m.toggleRegistration()
  doAssert m.epoch == epoch and m.registerMode
  settle()
  doAssert m.bound and m.canSend and m.username == "new-member" and not m.registerMode
  let saved = m.snapshot()
  doAssert "fixture-new-member" in saved and "test-only" notin saved and "fixture-invite" notin saved
  m.logout()
  settle()
  echo "registration errors, duplicate submission, verified chat and secret-free credential fields OK"
finally:
  closeClient()
