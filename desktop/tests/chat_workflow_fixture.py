"""Synthetic household with two separate desktop processes and no external requests."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import time
from http.server import ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

from fixture import Api, pages, sessions, now

task = {}
plans = {}
requests = []
errors = []
post_ids = []
runs = []
ticket = dict(id="handoff-ticket", url="https://example.com/verify", revision=3)
lookups = [
    dict(tool="search", status="ok", route="google", sources=["https://example.com/source"]),
    dict(tool="read", status="verification", route="http"),
]


class Chat(Api):
    def handle_api(self):
        route = urlsplit(self.path)
        path = route.path
        try:
            user = self.headers.get("Authorization")
            q = {k: v[0] for k, v in parse_qs(route.query).items()}
            custom = path in {"/api/tasks", "/api/tasks/ordinary-task", "/api/tasks/other-task", "/api/chat/summary",
                              "/api/chat/search", "/api/chat/replies/stream", "/api/chat/replies/handoff",
                              "/api/browser", "/api/browser/identities/dedicated/sessions",
                              "/api/browser/identities/dedicated/screen"} or path.startswith("/api/task-plans")
            if not custom:
                if (path=="/api/chat/messages" and self.command=="GET" and
                    q.get("sessionId")=="badexport" and q.get("before")):
                    return self.reply({},503)
                return super().handle_api()
            assert user == "Bearer fixture-workflow"
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"]))) if self.command in {"POST","PUT"} else {}
            requests.append((path,self.command))
            if path == "/api/tasks":
                assert self.command == "POST" and body == dict(
                    botId="abu", sessionId="default", id="ordinary-task", content="synthetic task")
                post_ids.append(body["id"])
                task.update(body, status="completed", result="fixture result")
                return self.reply({},503) if len(post_ids)==1 else self.reply({"task":task})
            if path == "/api/tasks/other-task":
                assert q == dict(botId="abu",sessionId="default")
                return self.reply({"task":dict(task,id="other-task",content="another task")})
            if path == "/api/tasks/ordinary-task":
                assert q == dict(botId="abu",sessionId="default")
                return self.reply({},503)
            if path == "/api/chat/summary":
                assert q == dict(botId="abu",sessionId="other")
                return self.reply(dict(**q,summary="早期摘录夹具"))
            if path == "/api/chat/search":
                assert not q and body["botId"]=="abu" and body["limit"]==20
                if body["query"]=="旧接口":
                    return self.reply({},404)
                if body["query"]=="过期":
                    assert body["sessionId"]=="other"
                    return self.reply(dict(sessionId="other",hits=[
                        dict(sessionId="other",messageId="gone",createdAt=now,match="content",excerpt="过期")],hasMore=False))
                assert body["query"]=="计划 %" and "sessionId" not in body
                assert body["from"]=="2026-12-12T09:00:00Z" and body["to"]=="2026-12-13T00:00:00Z"
                values = []
                for sid in ("default","other"):
                    values.extend(dict(messageId=row["id"],sessionId=sid,createdAt=now,match="content",excerpt=row["content"])
                                  for row in reversed(pages["workflow","abu",sid]) if "计划 %" in row["content"])
                offset=int(body.get("cursor",0))
                response=dict(hits=values[offset:offset+20],hasMore=offset+20<len(values))
                if response["hasMore"]: response["nextCursor"]=str(offset+20)
                return self.reply(response)
            if path == "/api/chat/replies/stream":
                assert (body["botId"],body["sessionId"])==("abu","other")
                row=pages["workflow","abu","other"][-1]
                assert row["id"]==body["messageId"] and body["runId"] not in runs
                runs.append(body["runId"])
                step=[]
                if row["content"]=="普通提问":
                    assert "autoLookup" not in body and "resumeLookup" not in body
                elif "resumeLookup" not in body:
                    assert body["autoLookup"] is True
                    step=[lookups[0],dict(lookups[1],handoff=dict(ticket,expires=int(time.time())+300))]
                else:
                    assert body["autoLookup"] and body["regenerate"] and body["resumeLookup"]==ticket["id"]
                row.pop("lookup",None)
                row.update(runId=body["runId"],replyStatus="completed",reply="已复查")
                if step: row.update(lookup=step)
                frames=([("lookup",step)] if step else [])+[("done",row)]
                payload="".join("event: "+name+"\ndata: "+json.dumps(value,ensure_ascii=False)+"\n\n"
                                for name,value in frames).encode()
                self.send_response(200)
                self.send_header("Content-Type","text/event-stream")
                self.send_header("Content-Length",str(len(payload)))
                self.end_headers()
                return self.wfile.write(payload)
            if path == "/api/chat/replies/handoff":
                row=pages["workflow","abu","other"][-1]
                assert body==dict(botId="abu",sessionId="other",messageId=row["id"],ticket=ticket["id"],
                                  action=body["action"])
                step=row["lookup"][-1]
                if body["action"]=="cancel":
                    step.pop("handoff")
                else:
                    assert body["action"]=="open"
                    step["handoff"]["opened"]=True
                return self.reply(row)
            if path == "/api/browser":
                stale=requests.count((path,"GET"))==1
                return self.reply(dict(enabled=True,identities=[
                    dict(id="dedicated",name="专属浏览器",ownerBotId="abu",grants=["abu"],revision=2 if stale else 3)]))
            if path == "/api/browser/identities/dedicated/sessions":
                assert body == dict(url=ticket["url"])
                return self.reply(dict(identityId="dedicated",open=True,generation=1,holder="manual",
                                      token="ct_fixture",url=ticket["url"]),201)
            if path.endswith("/screen"):
                return self.reply({},503)  # This fixture validates opening, not pixels.
            if path=="/api/task-plans":
                if self.command=="GET":
                    assert q==dict(botId="abu",sessionId="other")
                    return self.reply({"plans":list(plans.values())})
                assert body==dict(botId="abu",sessionId="other",id=body["id"],kind="web_monitor",
                                  content="字"*300,frequency="daily",timeZone="Asia/Shanghai",
                                  targetUrl="https://example.com/notice",localTime="09:00",confirmed=True)
                plans[body["id"]]=dict(body,status="active")
                return self.reply({"plan":plans[body["id"]]},201)
            id=path.rsplit("/",1)[-1]
            assert q==dict(botId="abu",sessionId="other")
            if self.command=="DELETE":
                plans.pop(id)
                return self.reply(None,204)
            plans[id]["status"]="paused" if body["paused"] else "active"
            return self.reply({"plan":plans[id]})
        except AssertionError:
            errors.append(path)
            return self.reply({},400)


if __name__=="__main__":
    with tempfile.TemporaryDirectory(prefix="abu-workflow-") as tmp, ThreadingHTTPServer(("127.0.0.1",0), Chat) as server:
        folder=Path(tmp)
        sessions["workflow","abu"]=[dict(id=sid,botId="abu",title=sid) for sid in ("default","other","badexport")]
        for sid,count in (("default",20),("other",18),("badexport",24)):
            pages["workflow","abu",sid]=[dict(botId="abu",sessionId=sid,id=f"row-{i}",createdAt=now,
                content=f"今日计划 % {i}",reply="夹具回复",replyStatus="completed") for i in range(count)]
        pages["workflow","abu","other"].append(dict(botId="abu",sessionId="other",id="material",createdAt=now,
            content="测试引用",materialName="材料例.txt",quoteId="row-0",quoteCreated=now))
        thread=threading.Thread(target=server.serve_forever,daemon=True)
        thread.start()
        url=f"http://127.0.0.1:{server.server_port}"
        env=dict(os.environ,ABU_TEST_RECEIPTS=str(folder/"receipt"))
        try:
            subprocess.run([sys.argv[1],url,"lose"],env=env,check=True,timeout=20)
            assert post_ids==["ordinary-task"]
            pending=list((folder/"receipt").glob("*.json"))
            owner=json.dumps([url,"workflow","abu","default"],separators=(",",":")).encode()
            old_name=hashlib.sha1(owner).hexdigest().upper()+".json"
            assert len(pending)==1 and pending[0].name==old_name
            assert "fixture-workflow" not in pending[0].read_text()
            subprocess.run([sys.argv[1],url,"recover",str(folder/"chat.jsonl")],env=env,check=True,timeout=65)
            assert not errors,errors
            assert not list((folder/"receipt").glob("*.json"))
            assert not list(folder.glob(".abu-export-*"))
            assert requests.count(("/api/tasks/other-task","GET"))==3
            assert post_ids==["ordinary-task"]*2 and len(runs)==4
            assert requests.count(("/api/browser/identities/dedicated/sessions","POST"))==1
        finally:
            server.shutdown()
            thread.join(timeout=5)
