import std/[httpcore,json,unittest]
import ../group_wire

suite "independent group chat protocol":
  test "picker preserves the draft and distinguishes matching display names by ID":
    check appendGroupBotMention("请比较", "first") == "请比较 @[first] "
    check appendGroupBotMention("请比较 @[first] ", "second") == "请比较 @[first] @[second] "
    check appendGroupBotMention("原草稿\n", "first") == "原草稿\n@[first] "
    check appendGroupBotMention("", "../other") == ""
  test "same-origin paths and exact cursor scope":
    let request=GroupCall(action:groupRead,id:"room",cursor:4)
    check request.groupRoute==("groups/room?after=4",HttpGet)
    check GroupCall(action:groupRemove,id:"room",target:"bob").groupRoute==
      ("groups/room/members/bob",HttpDelete)
    expect ValueError:
      discard GroupCall(action:groupRead,id:"../bots").groupRoute
    let data=parseJson("""{"id":"room","title":"Group","owner":"alice","members":["alice","bob"],
      "bots":[{"id":"abu","name":"Abu","available":true}],"invitations":[],
      "messages":[{"seq":5,"kind":"human","author":"bob","text":"Hi"},{"seq":8,"kind":"decision","author":"Abu","text":"","state":"silent"}],
      "cursor":8,"more":false}""")
    let page=parseGroupResult(data,request)
    check page.cursor==8
    check page.messages[0].author=="bob"
    check page.messages[1].state=="silent"
    check page.messages[0].visible
    check not page.messages[1].visible
    check GroupMessage(kind:"decision",state:"failed").visible
    let next=GroupCall(action:groupRead,id:"room",cursor:page.cursor)
    check next.groupRoute==("groups/room?after=8",HttpGet)
    expect ValueError:
      discard parseGroupResult(data,GroupCall(action:groupRead,id:"room",cursor:5))
    expect ValueError:
      discard parseGroupResult(data,GroupCall(action:groupRead,id:"other",cursor:4))
  test "invitations require directed IDs":
    let data=parseJson("""{"groups":[],"invitations":[{"id":"g","title":"Shared","owner":"alice","inviteId":"ticket"}]}""")
    let view=parseGroupResult(data,GroupCall(action:groupDirectory))
    check view.invitations[0].inviteId=="ticket"
    data["invitations"][0].delete("inviteId")
    expect ValueError:
      discard parseGroupResult(data,GroupCall(action:groupDirectory))
