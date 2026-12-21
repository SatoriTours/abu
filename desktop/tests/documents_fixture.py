"""Exercise desktop wire behavior using a synthetic, strictly loopback household."""
import base64
import json
import pathlib
import subprocess
import sys
import tempfile
import threading
import time
from http.server import ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

from fixture import Api, now, pages

NAME = "资料 & copy.docx"
RAW = b"PK\x03\x04\0synthetic bytes"
DOC = "doc-" + "1" * 32
COPY = "doc-" + "2" * 32
parts = [{"segment": i, "text": f"第 {i} 段测试正文"} for i in range(1, 21)]
parts.append({"segment": 21, "text": "兰花是蓝色的。"})
selection = dict(id=DOC, mode="ask", modelId="", destinationId="local",
                 selectionId=base64.urlsafe_b64encode(b"\0\x15"+bytes(32)).decode().rstrip("="))
origin = None
uploads, copied, removed, posted, generated, late, errors = [], [], [], [], [], [], []


def item(id):
    return dict(id=id, name=NAME, scope="temporary" if id == DOC else "library",
                format="docx", createdAt=now, segmentCount=len(parts),
                textBytes=sum(len(p["text"].encode()) for p in parts))


class Documents(Api):
    def handle_api(self):
        global origin
        route = urlsplit(self.path)
        path = route.path
        query = dict((k, v[0]) for k, v in parse_qs(route.query).items())
        auth = self.headers.get("Authorization", "")
        user = auth.removeprefix("Bearer fixture-")
        try:
            if path.startswith("/api/chat/documents"):
                assert auth in {"Bearer fixture-"+u for u in ("old", "family", "other")}
                assert self.headers["Abu-Chat-Workflows"] == "1"
                suffix = path.removeprefix("/api/chat/documents")
                if suffix.endswith("/preview"):
                    assert not query and self.command == "POST" and user == "family"
                    body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                    assert set(body) == {"botId","sessionId","mode","content","modelId","destinationId"}
                    assert (body["botId"], body["sessionId"]) == origin
                    assert body["modelId"] == "" and body["destinationId"] == "local"
                    assert body["mode"] == ("summarize" if body["content"] == "全文超限" else "ask")
                    if body["content"] == "无段落匹配":
                        return self.reply({"error":"document_no_match"}, 422)
                    if body["content"] == "全文超限":
                        return self.reply({"error":"document_summary_limit"}, 422)
                    if body["content"] == "切换目标":
                        return self.reply({"error":"material_model_changed"}, 409)
                    if body["content"] == "缓慢预览":
                        late.append(True)
                        time.sleep(0.85)
                    return self.reply(dict(document=item(DOC), selection=selection, segments=parts[-1:]))
                library = query.pop("scope", "") == "library"
                if library:
                    assert "botId" not in query and "sessionId" not in query
                    scope = None
                else:
                    scope = query.pop("botId"), query.pop("sessionId")
                live = user == "family" and bool(copied if library else uploads and not removed and scope == origin)
                keys = set(query)
                if user == "old":
                    return self.reply({}, 404)
                if suffix == "" and self.command == "GET":
                    assert not keys
                    return self.reply({"documents": [item(COPY if library else DOC)] if live else []})
                if suffix == "" and self.command == "POST":
                    assert user == "family" and not library and keys == {"name","uploadId"}
                    assert query["name"] == NAME and self.headers["Content-Type"] == "application/octet-stream"
                    assert self.rfile.read(int(self.headers["Content-Length"])) == RAW
                    if not uploads:
                        origin = scope
                    assert scope == origin
                    uploads.append(query["uploadId"])
                    if len(uploads) == 1:
                        return self.reply({"error":"document_busy"}, 429)
                    return self.reply(item(DOC), 200)
                if suffix == "/search":
                    assert self.command == "GET" and live and keys == {"q","documentId"} and query["documentId"] == DOC
                    hits = []
                    if query["q"] == "兰花":
                        hits.append(dict(documentId=DOC, name=NAME, scope="temporary", segment=21, excerpt="兰花"))
                    return self.reply(dict(hits=hits, more=False))
                if not live:
                    return self.reply({"error":"document_not_found"}, 404)
                if suffix == f"/{DOC}/library":
                    assert self.command == "POST" and keys == {"uploadId"} and int(self.headers.get("Content-Length","0")) == 0
                    copied.append(query["uploadId"])
                    return self.reply(item(COPY), 201)
                assert suffix == "/" + (COPY if library else DOC)
                if self.command == "DELETE":
                    assert not keys and not library
                    removed.append(DOC)
                    return self.reply(dict(id=DOC, deleted=True))
                assert self.command == "GET" and keys == {"offset","limit"}
                offset, limit = int(query["offset"]), int(query["limit"])
                data = dict(item(DOC), segments=parts[offset:offset+limit])
                if offset + limit < len(parts):
                    data["nextOffset"] = offset + limit
                return self.reply(data)
            if path in {"/api/chat/messages","/api/chat/replies/stream"} and self.command == "POST":
                assert user == "family" and not query
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                assert (body["botId"], body["sessionId"]) == origin
                bucket = pages.setdefault((user,*origin), [])
                if path.endswith("/messages"):
                    assert set(body) == {"botId","sessionId","id","content","document"}
                    assert body["content"] == "兰花是什么颜色？" and body["document"] == selection
                    posted.append(body["id"])
                    message = dict(body, createdAt=now, usesSource=True)
                    bucket.append(message)
                    return self.reply(message, 201)
                assert set(body) == {"botId","sessionId","messageId","runId","retry"}
                assert body["messageId"] == posted[-1] and body["runId"] and body["retry"] is False
                generated.append(body["runId"])
                cite = dict(documentId=DOC, name=NAME, scope="temporary", segment=21)
                message = bucket[-1]
                message.update(runId=body["runId"], reply="蓝色。", replyStatus="completed", documentSources=[cite])
                wire = ("event: delta\ndata: {\"delta\":\"蓝\"}\n\nevent: done\ndata: " +
                        json.dumps(message,ensure_ascii=False) + "\n\n").encode()
                self.send_response(200)
                self.send_header("Content-Type","text/event-stream")
                self.send_header("Content-Length",str(len(wire)))
                self.end_headers()
                return self.wfile.write(wire)
            return super().handle_api()
        except AssertionError:
            errors.append(path)
            return self.reply({}, 400)


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="abu-doc-fixture-") as root, ThreadingHTTPServer(("127.0.0.1", 0), Documents) as server:
        folder = pathlib.Path(root)
        doc, pdf, huge = (folder / n for n in (NAME, "page.pdf", "large.txt"))
        doc.write_bytes(RAW)
        pdf.write_bytes(b"%PDF-1.5")
        with huge.open("wb") as f:
            f.truncate(4 * 1024 * 1024 + 1)
        runner = threading.Thread(target=server.serve_forever,daemon=True)
        runner.start()
        try:
            subprocess.run([sys.argv[1], f"http://127.0.0.1:{server.server_port}", str(doc), str(pdf), str(huge)],
                           check=True, timeout=70)
            assert not errors and len(uploads) == 2 and uploads[0] == uploads[1]
            assert copied and copied[0] != uploads[0] and removed == [DOC]
            assert len(posted) == len(generated) == len(late) == 1
        finally:
            server.shutdown()
            runner.join(timeout=5)
