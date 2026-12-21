## No server text, account identifiers or task titles reach the OS.
import std/json
import ./[protocol,services]

proc observe*(m:var Model,doc:JsonNode):bool =
  if not m.bound or not m.alerts.enabled:return false
  validate(taskList,m.scope,"",nil,doc,false)
  for row in doc["tasks"]:
    if row.field("status") notin ["completed","failed","interrupted"]:continue
    let key=row.opt("sessionId") & ":" & row.field("id")
    if key in m.alerts.seen:continue
    m.alerts.seen.add key
    if m.alerts.initialized:result=true
  if m.alerts.seen.len>512:m.alerts.seen=m.alerts.seen[^512..^1]
  m.alerts.initialized=true
