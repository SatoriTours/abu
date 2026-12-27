"""GTK row callbacks must bind the clicked target with Nim ORC."""
import base64
import json
import os
import signal
import sys
import tempfile
import threading
import time
from http.server import ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

import fixture
from gtk_document_layout import shot
from gtk_tooltip import base_env, click, close, login, open_app, resize, type_text, xd

DOCS = dict(zip(("First.pdf", "Second.txt", "Third.txt"),
                ("doc-" + char * 32 for char in "123")))
PDF, SECOND, THIRD = DOCS.values()
URLS = ("https://example.com/first-source", "https://example.com/second-source")
APART = (("task-first", "project", "Task alpha"), ("task-last", "default", "Task omega"))
PLANS = (("plan-first", "archive", "Plan alpha"), ("plan-last", "default", "Plan omega"))
STEPS = [dict(tool="search",status="ok",route="google",sources=list(URLS))]
paths = []
searches = []
previews = []


def document_parts(id):
    if id==PDF:
        return [dict(segment=i,page=i,text=f"Page {i} original") for i in range(1,4)]
    return [dict(segment=1,text=f"Document {id[-1]} original")]


def info(id):
    parts=document_parts(id)
    return dict(id=id,name=next(name for name,value in DOCS.items() if value==id),
                format="pdf" if id==PDF else "txt",scope="temporary",createdAt=fixture.now,
                segmentCount=len(parts),textBytes=sum(len(part["text"].encode()) for part in parts))


class Rows(fixture.Api):
    def handle_api(self):
        route=urlsplit(self.path)
        path=route.path
        q={k:v[0] for k,v in parse_qs(route.query).items()}
        root="/api/chat/documents"
        if not (path=="/api/bots" or path.startswith(root) or path.startswith("/api/tasks")
                or path.startswith("/api/task-plans") or path=="/api/chat/search"):
            return super().handle_api()
        assert self.headers["Authorization"]=="Bearer fixture-rows"
        paths.append((self.command,path,q))
        if path=="/api/bots":
            return self.reply(dict(bots=[dict(id=id,name=name) for id,name in
                                         (("abu","阿布"),("star","星河"),("last","月湾"))]))
        if path=="/api/chat/search":
            body=json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            searches.append(body)
            assert body==dict(botId="star",query="selectedrole",limit=20),body
            return self.reply(dict(hits=[],hasMore=False))
        if path.startswith(("/api/tasks","/api/task-plans")):
            task=path.startswith("/api/tasks")
            entries=[dict(id=id,botId="abu",sessionId=session,content=content,status="completed")
                     if task else dict(id=id,botId="abu",sessionId=session,content=content,
                                       kind="ai_task",status="active",frequency="weekly",
                                       localTime="09:00",weekday=1,timeZone="UTC")
                     for id,session,content in (APART if task else PLANS)]
            if path in {"/api/tasks","/api/task-plans"}:
                if "sessionId" in q:
                    entries=[item for item in entries if item["sessionId"]==q["sessionId"]]
                return self.reply(dict(tasks=entries,modelConfigured=True,storageAvailable=True)
                                  if task else dict(plans=entries))
            item=next(item for item in entries if path.endswith("/"+item["id"]))
            assert q==dict(botId="abu",sessionId=item["sessionId"]),q
            return self.reply({"task" if task else "plan":item})
        if path==root:
            return self.reply(dict(documents=[info(id) for id in DOCS.values()]))
        if path.endswith("/preview"):
            request=json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            previews.append(request)
            assert (request["botId"],request["sessionId"])==("abu","default")
            ids=request.get("documentIds",[PDF])
            groups=[]
            positions=b""
            multi="documentIds" in request
            for id in ids:
                selected=document_parts(id) if multi else [document_parts(id)[1]]
                if multi:positions+=len(selected).to_bytes(2,"big")
                positions+=b"".join(part["segment"].to_bytes(2,"big") for part in selected)
                groups.append(dict(document=info(id),segments=selected))
            receipt={k:request[k] for k in ("mode","modelId","destinationId")}
            receipt["documentIds" if multi else "id"]=ids if multi else PDF
            receipt["selectionId"]=base64.urlsafe_b64encode(positions+bytes(32)).decode().rstrip("=")
            if multi:
                return self.reply(dict(selection=receipt,documents=groups))
            return self.reply(dict(selection=receipt,**groups[0]))
        id=path.rsplit("/",1)[-1]
        assert q==dict(botId="abu",sessionId="default",offset="0",limit="20"),q
        return self.reply(dict(info(id),segments=document_parts(id)))


def exercise(app,win,probe):
    def wait(predicate,descriptor):
        deadline=time.monotonic()+5
        while time.monotonic()<deadline:
            assert app.poll() is None, f"GTK exited while waiting for {descriptor}"
            result=predicate()
            if result:
                return result
            time.sleep(.06)
        raise AssertionError(f"GTK did not show {descriptor}")

    def hierarchy():
        probe.unlink(missing_ok=True)
        app.send_signal(signal.SIGUSR1)
        wait(probe.exists,"viewport snapshot")
        return [row.split("\t") for row in probe.read_text().splitlines()]

    def visible(row):
        return len(row)==11 and int(row[7])>4 and int(row[8])>4

    def widget(kind,label,min_x=0):
        return next((r for r in hierarchy() if visible(r) and r[0]==kind and int(r[1])>=min_x and
                     (r[-1]==label if label=="计划" else label in r[-1])),None)

    def hit(row):
        x,y,w,h,left,top,vw,vh=map(int,row[1:9])
        click(win,(max(x,left)+min(x+w,left+vw))//2,(max(y,top)+min(y+h,top+vh))//2)

    def tap(label):
        hit(wait(lambda:widget("button",label),label))

    def same_row(anchor,caption,picked=False):
        def find():
            rows=[r for r in hierarchy() if visible(r)]
            label=next((r for r in rows if anchor in r[-1] and r[0]==("label" if picked else "button")),None)
            if label is None:
                return None
            y=int(label[2])
            buttons=[r for r in rows if r[0]=="button" and r[9]=="1" and r[-1]==caption]
            if picked:
                buttons=[r for r in buttons if 0<int(r[2])-y<65]
                return min(buttons,key=lambda r:int(r[2]),default=None)
            return next((r for r in buttons if abs(int(r[2])-y)<10),None)
        hit(wait(find,f"{anchor} {caption}"))

    def order(*names):
        for position,name in enumerate(names,1):
            wait(lambda:widget("label",f"{position} · {name} ·"),f"selection {position} {name}")

    tap("工作区工具")
    tap("任务中心")
    tap("范围：当前会话")
    tap("Task alpha")
    wait(lambda:("GET","/api/tasks/task-first",dict(botId="abu",sessionId="project")) in paths,"first task scope")
    shot(win,"first-task")
    tap("上一级")
    tap("计划")
    tap("Plan alpha")
    wait(lambda:("GET","/api/task-plans/plan-first",dict(botId="abu",sessionId="archive")) in paths,"first plan scope")
    shot(win,"first-plan")
    print("GTK two task/plan rows: first task and first plan resolved in their own sessions",flush=True)

    tap("回到聊天")
    xd("key","ctrl+f")
    tap("按角色")
    hit(wait(lambda:widget("button","星河",230),"middle role in search panel"))
    wait(lambda:widget("button","✓ 星河",230),"selected middle role")
    def query_entry():
        entries=[r for r in hierarchy() if visible(r) and r[0]=="entry"]
        return min(entries,key=lambda r:int(r[2]),default=None)

    hit(wait(query_entry,"search query"))
    type_text("selectedrole")
    xd("key","Return")
    wait(lambda:searches==[dict(botId="star",query="selectedrole",limit=20)],"search request for middle role")
    wait(lambda:widget("label","没有匹配的消息"),"search completed using middle role")
    shot(win,"middle-search-role")
    tap("返回")
    tap("详情")
    tap(URLS[0])
    wait(lambda:widget("label",URLS[0]),"first source in confirm panel")
    assert widget("label",URLS[1]) is None
    shot(win,"first-source-confirmation")
    tap("返回")
    tap("返回")
    print("GTK middle search role and first of two source links verified without opening a URL",flush=True)

    tap("文档")
    for i,name in enumerate(DOCS):
        same_row(name,"加入选单")
        order(*list(DOCS)[:i+1])
    same_row("1 · First.pdf ·","下移",picked=True)
    order("Second.txt","First.pdf","Third.txt")
    same_row("2 · First.pdf ·","上移",picked=True)
    order(*DOCS)
    same_row("1 · First.pdf ·","移除",picked=True)
    order("Second.txt","Third.txt")
    tap("比较入选全文")
    tap("生成使用预览")
    wait(lambda:previews and previews[-1].get("documentIds")==[SECOND,THIRD],"comparison IDs after move/remove")
    wait(lambda:widget("label","1 · Second.txt ·"),"first verified preview group")
    shot(win,"ordered-document-preview")
    tap("返回文档清单")
    tap("First.pdf ·")
    tap("就第 2 页提问")
    wait(lambda:widget("label","第 2 页 · 请包含"),"middle PDF page")
    tap("生成使用预览")
    wait(lambda:len(previews)==2 and previews[-1]["content"].startswith("关于第 2 页"),"page confirmed in preview request")
    wait(lambda:widget("button","确认发送给此模型"),"PDF page preview")
    shot(win,"middle-pdf-page")
    print("GTK three documents: non-last pick/move/remove, ordered request and middle PDF page verified",flush=True)
    assert app.poll() is None
    assert not any(path.endswith("/task-last") or path.endswith("/plan-last") for _,path,_ in paths)
    assert not any(method!="GET" and path not in {"/api/chat/search","/api/chat/documents/preview",
                     "/api/chat/documents/"+PDF+"/preview"} for method,path,_ in paths)


def main():
    with tempfile.TemporaryDirectory(prefix="abu-gtk-rows-") as tmp, ThreadingHTTPServer(("127.0.0.1",0),Rows) as server:
        user="rows"
        fixture.sessions[user,"abu"]=[dict(id=id,botId="abu",title=title) for id,title in
                                      (("default","默认对话"),("project","项目会话"),("archive","归档会话"))]
        fixture.pages[user,"abu","default"]=[dict(id="row-source",botId="abu",sessionId="default",
            content="Recorded query",createdAt=fixture.now,reply="A stored result",replyStatus="completed",lookup=STEPS)]
        thread=threading.Thread(target=server.serve_forever,daemon=True)
        thread.start()
        probe=Path(tmp)/"viewport"
        env=dict(base_env(tmp),HOME=tmp,LD_PRELOAD=sys.argv[2],ABU_DOC_VIEWPORT=str(probe),ABU_DOC_MARKERS="fixture")
        app,win=open_app(sys.argv[1],env)
        try:
            login(win,f"http://127.0.0.1:{server.server_port}",user)
            resize(win,1120,930)
            exercise(app,win,probe)
        finally:
            close(app)
            server.shutdown()
            thread.join(3)


if __name__=="__main__":
    main()
