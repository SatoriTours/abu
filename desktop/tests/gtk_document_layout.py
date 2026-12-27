"""Native visibility/scroll regression for the document reader and send preview."""
import base64
import json
import os
import signal
import struct
import sys
import tempfile
import threading
import time
import zlib
from http.server import ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

import fixture
from gtk_tooltip import (base_env, click, close, login, open_app, resize,
                         root, type_chinese, type_text, window_image, xd)

DOC = "doc-" + "a" * 32
NAME = "orchid_report.txt"
QUESTION = "兰花是什么颜色？"
TAIL_QUESTION = "请按原文回答。"
FIRST_PAGE = "阅读第3段正文（READ-SEG-03）。"
LAST_PICK = "兰花是靛蓝色的（来源校验码 UP-SEG-22）。"
DISCLOSURE = "确认后，入选原文和指令会发给此模型，可能计费。大材料可能超过模型上下文限制。"
LONG = ("LONG-START " + "兰花叶色观察记录与对照结果" * 6 + " LONG-WRAPPED\n" +
        "\n".join(f"第 {i} 行：独立的原文记录。" for i in range(1, 36)) +
        "\n这是原文末尾 LONG-END-24。")
MARKERS = (FIRST_PAGE, LAST_PICK, QUESTION, TAIL_QUESTION, "LONG-START", "LONG-WRAPPED", "这是原文末尾 LONG-END-24。")
parts = [dict(segment=i, text=f"报告第 {i} 段正文内容（唯一标记 UP-{i:02d}）。") for i in range(1, 25)]
for i, text in ((3, FIRST_PAGE), (22, LAST_PICK), (24, LONG)):
    parts[i-1]["text"] = text
events = []
writes = []


def receipt(indices):
    data = b"".join(i.to_bytes(2, "big") for i in indices) + bytes(32)
    return dict(id=DOC, mode="ask", modelId="", destinationId="local",
                selectionId=base64.urlsafe_b64encode(data).decode().rstrip("="))


def info():
    return dict(id=DOC, name=NAME, format="txt", scope="temporary",
                createdAt=fixture.now, segmentCount=len(parts),
                textBytes=sum(len(part["text"].encode()) for part in parts))


class Api(fixture.Api):
    def handle_api(self):
        route = urlsplit(self.path)
        root = "/api/chat/documents"
        q = {k:v[0] for k,v in parse_qs(route.query).items()}
        if route.path.startswith(root):
            op = route.path[len(root):]
            assert self.headers["Authorization"] == "Bearer fixture-readui"
            if op == f"/{DOC}/preview":
                assert self.command == "POST" and not q
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                assert (body["botId"], body["sessionId"], body["modelId"], body["destinationId"]) == ("abu","default","","local")
                indices = (24,) if body["content"] == "long" else (5,12,22)
                events.append(("preview", body["content"]))
                return self.reply(dict(document=info(),selection=receipt(indices),
                                       segments=[parts[i-1] for i in indices]))
            assert self.command == "GET" and (q["botId"],q["sessionId"]) == ("abu","default")
            if op == "":
                return self.reply(dict(documents=[info()]))
            if op == "/search":
                assert q["q"] == "UP-SEG-22"
                return self.reply(dict(hits=[dict(documentId=DOC, name=NAME,
                    scope="temporary", segment=22, excerpt=LAST_PICK)],more=False))
            assert op == "/" + DOC
            start, limit = int(q["offset"]), int(q["limit"])
            value = dict(info(),segments=parts[start:start+limit])
            if start+limit < len(parts):
                value["nextOffset"] = start+limit
            return self.reply(value)
        if self.command == "POST" and route.path in ("/api/chat/messages","/api/chat/replies/stream"):
            writes.append("post" if route.path.endswith("/messages") else "reply")
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            assert (body["botId"],body["sessionId"]) == ("abu","default")
            if route.path.endswith("/messages"):
                assert body["document"] == receipt((5,12,22)) and body["content"] == QUESTION
                self.server.message = dict(body,createdAt=fixture.now,usesSource=True)
                events.append(("post",body["id"]))
                return self.reply(self.server.message,201)
            assert body["messageId"] == self.server.message["id"] and body["retry"] is False
            sources = [dict(documentId=DOC,name=NAME,scope="temporary",segment=i) for i in (5,12,22)]
            done = dict(self.server.message,runId=body["runId"],replyStatus="completed",
                        reply="靛蓝色。",documentSources=sources)
            wire = ("event: done\ndata: " + json.dumps(done,ensure_ascii=False) + "\n\n").encode()
            self.send_response(200)
            self.send_header("Content-Type","text/event-stream")
            self.send_header("Content-Length",str(len(wire)))
            self.end_headers()
            self.wfile.write(wire)
            events.append(("reply", body["runId"]))
            return
        return super().handle_api()


def shot(win,name):
    directory = os.getenv("ABU_DOC_SHOTS")
    if not directory:
        return
    geo = dict(s.split("=") for s in xd("getwindowgeometry","--shell",win).splitlines())
    w,h = int(geo["WIDTH"]),int(geo["HEIGHT"])
    bgra = window_image(int(win),w,h)
    assert bgra and len(bgra) == 4*w*h
    rgb = bytearray(3*w*h)
    rgb[0::3], rgb[1::3], rgb[2::3] = bgra[2::4],bgra[1::4],bgra[0::4]
    def chunk(tag,data):
        return struct.pack(">I",len(data))+tag+data+struct.pack(">I",zlib.crc32(tag+data))
    pixels = b"".join(b"\0"+rgb[i:i+3*w] for i in range(0,len(rgb),3*w))
    png = (b"\x89PNG\r\n\x1a\n"+chunk(b"IHDR",struct.pack(">IIBBBBB",w,h,8,2,0,0,0))+
           chunk(b"IDAT",zlib.compress(pixels))+chunk(b"IEND",b""))
    (Path(directory)/(os.environ["ABU_DOC_SHOT_PREFIX"]+"-"+name+".png")).write_bytes(png)


def exercise(app,win,probe,width,scale,red):
    def tree():
        probe.unlink(missing_ok=True)
        app.send_signal(signal.SIGUSR1)
        deadline = time.monotonic()+2
        while not probe.exists():
            assert app.poll() is None and time.monotonic()<deadline, "GTK viewport probe timed out"
            time.sleep(.02)
        return [line.split("\t") for line in probe.read_text().splitlines()]

    def wait(check,label):
        deadline = time.monotonic()+5
        while True:
            value = check()
            if value:
                return value
            assert app.poll() is None and time.monotonic()<deadline,(label,events)
            time.sleep(.08)

    def widget(kind,prefix=""):
        return next((row for row in tree() if len(row)==11 and row[0]==kind and row[-1].startswith(prefix)), None)

    def mark(expected,editable=False):
        result = wait(lambda: next((row for row in tree() if row[:2]==["text",expected]
                                     and row[6]==str(int(editable))), None),expected)
        print("GTK marker",width,scale,result[1:6],"scroll",result[-1],flush=True)
        return [int(v) for v in result[2:]]

    def center(row):
        x,y,w,h,left,top,vw,vh = map(int,row[1:9])
        assert vw>4 and vh>4, row
        return ((max(x,left)+min(x+w,left+vw))//2*scale,
                (max(y,top)+min(y+h,top+vh))//2*scale)

    def tap(kind,prefix=""):
        def ready():
            row = widget(kind,prefix)
            return row if row and row[9]=="1" else None
        found = wait(ready,prefix or kind)
        click(win,*center(found))

    def no_send():
        assert not writes, (writes,events)

    def preview():
        n = len(events)
        tap("button","生成使用预览")
        wait(lambda: len(events)>n and widget("button","确认发送给此模型"),"preview screen")
        no_send()

    def fill(question, chinese=False):
        tap("edit")
        xd("key","ctrl+a","BackSpace")
        (type_chinese if chinese else type_text)(question)

    tap("button","文档")
    tap("button",NAME)
    reading = mark(FIRST_PAGE)
    shot(win,"read-page1")

    tap("entry")
    type_text("UP-SEG-22")
    tap("button","搜索原文")
    tap("button",NAME+" · 第 22 段")
    single = mark(LAST_PICK)
    one = next(row for row in tree() if row[0]=="view")
    shot(win,"single-segment")

    tap("button","就这一篇提问")
    fill(QUESTION,True)
    editor = wait(lambda:widget("edit"),"question editor")
    preview()
    question = mark(QUESTION)
    chosen = mark(LAST_PICK)
    shot(win,"question-preview")
    if red:
        assert reading[0] and chosen[0], ("real GTK viewport clips document text",
                                         "read segment 3",reading,"preview segment 22",chosen)
        return
    assert reading[0] and chosen[0] and question[0] and single[0], (reading,chosen,question,single)
    assert reading[3] <= 1 and single[3] <= 1 and chosen[3] <= 1, (reading,single,chosen)
    assert int(one[4]) < 115 and int(editor[4]) <= 80, (one,editor)
    tap("button","修改问题 / 取消本次预览")
    wait(lambda:widget("edit"),"cancel returns to question")
    no_send()

    fill(QUESTION,True)
    xd("key","Shift+Return")
    type_chinese(TAIL_QUESTION)
    preview()
    assert events[-1] == ("preview",QUESTION+"\n"+TAIL_QUESTION),events
    q_start,q_end = mark(QUESTION),mark(TAIL_QUESTION)
    assert q_start[0] and q_end[0] and q_end[1]>q_start[1] and q_end[3]<=1,(q_start,q_end)
    shot(win,"multiline-question")
    xd("windowfocus",root)
    time.sleep(.4)
    xd("windowfocus",win)
    wait(lambda:widget("edit"),"native focus loss invalidated the preview")
    no_send()

    fill("long")
    preview()
    start = mark("LONG-START")
    wrapped = mark("LONG-WRAPPED")
    tail = mark("这是原文末尾 LONG-END-24。")
    assert start[0] and wrapped[0] and wrapped[1]>start[1] and not tail[0] and tail[3]>5,(start,wrapped,tail)
    assert widget("label","内容较长"), "overflow hint missing"
    shot(win,"long-wrap-and-hint")
    long_box = next(row for row in tree() if row[0]=="view" and int(row[4])>170)
    xd("mousemove","--window",win,*center(long_box),"click","--repeat",22,"--delay",45,5)
    time.sleep(.5)
    tail = mark("这是原文末尾 LONG-END-24。")
    assert tail[0] and tail[-1]>0, ("long content not actually scrolled into view",tail)
    shot(win,"long-end")
    def footer_visible():
        return all(row and int(row[8]) >= int(row[4])-1 for row in
                   (widget("button","修改问题 / 取消本次预览"),widget("button","确认发送给此模型")))

    if width <= 420 or not footer_visible():
        # Use the actual outer scrollbar, not a wheel event that may go
        # to GtkTextView's nested scroll area.
        def outer_bar(rows):
            return max((row for row in rows if row[0]=="bar" and int(row[1])>width//2),
                       key=lambda row:int(row[4]))

        outer = outer_bar(tree())
        x,y,w,h = map(int,outer[1:5])
        assert h>int(long_box[4]),outer
        print("GTK outer scrollbar",outer[1:9],flush=True)
        cx,cy = (x+w//2)*scale,(y+h//2)*scale
        xd("mousemove","--window",win,cx,cy)
        time.sleep(.2)
        xd("mousedown",1,"mousemove","--window",win,cx,(y+h-3)*scale)
        try:
            wait(footer_visible,"outer viewport reveals both actions")
            rows = tree()
            expanded = outer_bar(rows)
            assert int(expanded[3]) > w and int(expanded[1]) < x, (outer,expanded)
            bar_left = int(expanded[1])
            shot(win,"long-controls-drag")
            for kind, caption in (("label", DISCLOSURE), ("button","修改问题 / 取消本次预览"),
                                  ("button","确认发送给此模型")):
                control, = [row for row in rows if row[0]==kind and row[-1]==caption]
                left, _, box_width, box_height, _, _, shown_width, shown_height = map(int,control[1:9])
                assert shown_width==box_width and shown_height==box_height, control
                assert left+box_width <= bar_left, ("expanded scrollbar overlaps control", control,expanded)
                print("GTK drag",width,scale,caption,"right",left+box_width,"scrollbar left",bar_left,flush=True)
        finally:
            xd("mouseup",1)
    shot(win,"long-controls")
    tap("button","修改问题 / 取消本次预览")
    wait(lambda:widget("edit"),"cancel after real inner scroll")
    no_send()

    fill(QUESTION,True)
    preview()
    assert mark(LAST_PICK)[0]
    tap("button","确认发送给此模型")
    wait(lambda: any(e[0]=="reply" for e in events) and widget("label","靛蓝色。"),"one confirmed reply")
    time.sleep(.5)
    assert writes == ["post","reply"] and [kind for kind,_ in events if kind!="preview"] == writes,(writes,events)
    print("GTK: short/multiline visible, long end, cancel/focus-loss 0, explicit confirm 1+1",flush=True)


def main(binary,preload,width,red):
    with tempfile.TemporaryDirectory(prefix="abu-doc-layout-") as tmp,             ThreadingHTTPServer(("127.0.0.1",0),Api) as server:
        thread = threading.Thread(target=server.serve_forever,daemon=True)
        thread.start()
        probe = Path(tmp)/"viewport"
        env = dict(base_env(tmp), GTK_OVERLAY_SCROLLING="1", LD_PRELOAD=preload, ABU_DOC_VIEWPORT=str(probe),
                   ABU_DOC_MARKERS="|".join(MARKERS))
        app,win = open_app(binary,env)
        try:
            login(win,f"http://127.0.0.1:{server.server_port}","readui")
            until=time.monotonic()+5
            while ("readui","abu","default") not in fixture.pages:
                assert time.monotonic()<until and app.poll() is None
                time.sleep(.05)
            time.sleep(.4)
            if width != 1120:
                resize(win,width,740)
            scale = int(os.getenv("GDK_SCALE","1"))
            geometry = dict(s.split("=") for s in xd("getwindowgeometry","--shell",win).splitlines())
            assert int(geometry["WIDTH"]) == width*scale,geometry
            exercise(app,win,probe,width,scale,red)
        finally:
            close(app)
            server.shutdown()
            thread.join(3)


if __name__ == "__main__":
    main(sys.argv[1],sys.argv[2],int(sys.argv[3]),"--red" in sys.argv)
