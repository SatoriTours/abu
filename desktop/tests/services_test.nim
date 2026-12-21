import std/[unittest,json,strutils,uri]
import ../[protocol,services]

suite "service boundaries":
  test "OAuth endpoint, same-origin callback, exact scope, PKCE, no duplicates":
    let origin = "https://unit.example"
    let url = "https://accounts.google.com/o/oauth2/v2/auth?" & encodeQuery([
      ("client_id","app.example"),("redirect_uri",origin & "/oauth/gmail/callback"),
      ("state","s".repeat(43)),("scope","https://www.googleapis.com/auth/gmail.readonly"),
      ("code_challenge","c".repeat(43)),("response_type","code"),("access_type","offline"),
      ("prompt","consent select_account"),("code_challenge_method","S256")])
    check trustedOAuth(url,origin)
    for altered in [url & "&state=other",url & "#secret",url.replace("google.com","google.com.evil"),
        url.replace("S256","plain"),url.replace("unit.example","evil.example"),
        url.replace("gmail.readonly","gmail.modify"),url & "&extra=1",url & "&%73tate=a"]:
      check not trustedOAuth(altered,origin)
  test "no cross-session, path or app mutation substitution":
    let s = Scope(bot:"abu",session:"default")
    expect ValueError: discard endpoint(taskRead,s,"../x","","")
    expect ValueError: discard endpoint(planList,s,"","1&botId=other","")
    let invalid = %*{"bots":[{"id":"abu","name":"Abu","revision":1}]}
    expect ValueError: validate(roleRead,s,"",nil,invalid)
    let mem = %*{"id":"x","text":"abc","shared":false,"revision":1,"botId":"star"}
    expect ValueError: validate(memoryList,s,"",nil,%*{"memories":[mem]})
    let task = %*{"id":"job","content":"abc","botId":"abu","sessionId":"other","status":"queued"}
    expect ValueError: validate(taskRead,s,"job",nil,%*{"task":task})
    let item = %*{"id":"x","done":false,"text":"home"}
    expect ValueError: validate(todoRead,s,"",nil,%*{"revision":2,"items":[item,item]})
    expect ValueError: validate(todoSave,s,"",%*{"baseRevision":0,"items":[item]},%*{"revision":1,"items":[]})
    expect ValueError: validate(webInput,s,"a",%*{"generation":3},%*{"identityId":"b","open":true,"generation":3,"holder":"manual"})
    expect ValueError: validate(webInput,s,"a",%*{"generation":3},%*{"identityId":"a","open":true,"generation":4,"holder":"manual"})

  test "task detail and cancellation use the selected session, list IDs are composite":
    let s=Scope(bot:"abu",session:"alpha")
    check endpoint(taskRead,s,"same","","").path=="tasks/same?botId=abu&sessionId=alpha"
    check endpoint(taskCancel,s,"same","","").path=="tasks/same/cancel?botId=abu&sessionId=alpha"
    check endpoint(taskRead,s,"old","","",false).path=="tasks/old?botId=abu"
    let first= %*{"id":"same","content":"A","botId":"abu","sessionId":"alpha","status":"queued"}
    let other= %*{"id":"same","content":"B","botId":"abu","sessionId":"beta","status":"queued"}
    let list= %*{"tasks":[first,other],"modelConfigured":true,"storageAvailable":true}
    validate(taskList,s,"",nil,list,false)
    list["tasks"] = %*[first,first]
    expect ValueError: validate(taskList,s,"",nil,list,false)
