"""Go-shaped worst-case document replies on strictly local loopback."""
import base64
import json
import pathlib
import subprocess
import sys
import tempfile
import threading
from http.server import ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

from fixture import Api, now, pages, sessions

NAME = "<" * 116 + ".txt"
IDS = ["doc-" + str(i) * 26 for i in range(1,5)]
SEGMENTS = [dict(segment=i,text="原文") for i in range(1,513)]
ORDINALS = (b"\x02\x00" + b"".join(i.to_bytes(2,"big") for i in range(1,513))) * 4
SELECTION = dict(documentIds=IDS, mode="summarize", modelId="", destinationId="local",
                 selectionId=base64.urlsafe_b64encode(ORDINALS+bytes(32)).decode().rstrip("="))
CITATIONS = [dict(documentId=id,name=NAME,scope="library",segment=i)
             for id in IDS for i in range(1,513)]
REPLY = "文" * 16000


def go_json(value):
    result = json.dumps(value,ensure_ascii=False,separators=(",",":"))
    return result.replace("<","\\u003c").replace(">","\\u003e").replace("&","\\u0026").encode()


def row(sid,id):
    return dict(botId="abu",sessionId=sid,id=id,content="全文概括",reply=REPLY,usesSource=True,
                replyStatus="completed",runId="previous-run",createdAt=now,
                document=SELECTION,documentSources=CITATIONS)


class MaxDocuments(Api):
    requests = []

    def send_payload(self,data,mime="application/json"):
        self.send_response(200)
        self.send_header("Content-Type",mime)
        self.send_header("Content-Length",str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def handle_api(self):
        route=urlsplit(self.path)
        if route.path not in {"/api/chat/messages","/api/chat/messages/largest","/api/chat/replies/stream"} and not route.path.startswith("/api/chat/documents/"):
            return super().handle_api()
        assert self.headers["Authorization"]=="Bearer fixture-limits"
        q={k:v[0] for k,v in parse_qs(route.query).items()}
        record=pages["limits","abu","default"][0]
        self.requests.append((self.command,route.path,q))
        if route.path=="/api/chat/messages/largest":
            assert q==dict(botId="abu",sessionId="default")
            return self.send_payload(go_json(record))
        if route.path=="/api/chat/messages":
            assert self.command=="GET" and q["botId"]=="abu"
            current=pages["limits","abu",q["sessionId"]]
            payload=go_json(dict(sessionId=q["sessionId"],modelConfigured=True,
                                 messages=current,hasMore=False))
            if q["sessionId"]=="many":
                print(f"history wire bytes {len(payload):,}",flush=True)
            return self.send_payload(payload)
        if route.path=="/api/chat/replies/stream":
            body=json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            assert body==dict(botId="abu",sessionId="default",messageId="largest",
                              runId=body["runId"],regenerate=True,retry=True)
            record["runId"]=body["runId"]
            delta=b"event: delta\ndata: "+go_json(dict(delta="文"))+b"\n\n"
            wire=delta*16000+b"event: done\ndata: "+go_json(record)+b"\n\n"
            assert len(wire)>2*1024*1024
            print(f"SSE wire bytes {len(wire):,}; 2,048 citations, 16,000 CJK deltas",flush=True)
            return self.send_payload(wire,"text/event-stream")
        id=route.path.rsplit("/",1)[-1]
        assert id in IDS and q["scope"]=="library"
        offset,limit=int(q["offset"]),int(q["limit"])
        item=dict(id=id,name=NAME,format="txt",scope="library",createdAt=now,
                  segmentCount=len(SEGMENTS),textBytes=len("原文".encode())*len(SEGMENTS),
                  segments=SEGMENTS[offset:offset+limit])
        if offset+limit<len(SEGMENTS):
            item["nextOffset"]=offset+limit
        return self.send_payload(go_json(item))


if __name__=="__main__":
    with tempfile.TemporaryDirectory(prefix="abu-document-limits-") as folder, \
         ThreadingHTTPServer(("127.0.0.1",0),MaxDocuments) as server:
        sessions["limits","abu"]=[dict(id=id,botId="abu",title=id) for id in ("default","many")]
        pages["limits","abu","default"]=[row("default","largest")]
        pages["limits","abu","many"]=[row("many",f"largest-{i}") for i in range(16)]
        thread=threading.Thread(target=server.serve_forever,daemon=True)
        thread.start()
        try:
            path=pathlib.Path(folder)/"export.jsonl"
            subprocess.run([sys.argv[1],f"http://127.0.0.1:{server.server_port}",str(path)],
                           timeout=85,check=True)
            paths=[path for _,path,_ in MaxDocuments.requests]
            assert paths.count("/api/chat/messages/largest")==1
            assert paths.count("/api/chat/replies/stream")==1
            assert all(paths.count("/api/chat/documents/"+id)==11 for id in IDS)
        finally:
            server.shutdown()
            thread.join(timeout=5)
