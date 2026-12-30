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
PDF = "doc-" + "3" * 32
PDF_ERRORS = {"locked.pdf":"pdf_encrypted","scan.pdf":"pdf_no_text","timeout.pdf":"pdf_extraction_timeout"}
pdf_parts = [dict(segment=i,page=2 if i<=15 else 3,text=("测试页码正文" * 100)+str(i))
             for i in range(1,31)]
parts = [{"segment": i, "text": f"第 {i} 段测试正文"} for i in range(1, 21)]
parts.append({"segment": 21, "text": "兰花是蓝色的。"})
selection = dict(id=DOC, mode="ask", modelId="", destinationId="local",
                 selectionId=base64.urlsafe_b64encode(b"\0\x15"+bytes(32)).decode().rstrip("="))
origin = None
ocr_uploads = []
uploads, copied, removed, posted, generated, late, errors = [], [], [], [], [], [], []
pdf_added, pdf_rejected, previews, retries = [], [], {}, []


def item(id):
    source = pdf_parts if id==PDF else parts
    return dict(id=id, name="整本.pdf" if id==PDF else NAME, scope="temporary" if id == DOC else "library",
                format="pdf" if id==PDF else "docx", createdAt=now, segmentCount=len(source),
                textBytes=sum(len(p["text"].encode()) for p in source))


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
                if suffix == "/folders":
                    assert self.command == "GET" and not query and user in {"family", "other"}
                    return self.reply({"folders":[]})
                if suffix.endswith("/preview"):
                    assert not query and self.command == "POST" and user == "family"
                    body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                    if suffix in {"/preview",f"/{PDF}/preview"}:
                        ids=body.get("documentIds",[PDF])
                        assert (body["botId"],body["sessionId"])==origin
                        assert body["modelId"]=="" and body["destinationId"]=="local"
                        multi=suffix=="/preview"
                        assert set(body)=={"botId","sessionId","mode","content","modelId","destinationId"} | (
                            {"documentIds"} if multi else set())
                        if multi:
                            assert ids in ([DOC,PDF],[PDF,DOC])
                            assert body["mode"] in {"ask","summarize","compare"}
                        else:
                            assert body["mode"]=="ask" and "第 2 页" in body["content"]
                        groups=[]
                        encoded=b""
                        for id in ids:
                            chosen=pdf_parts if id==PDF else parts
                            if body["mode"]=="ask":
                                chosen=chosen[:1] if id==PDF else chosen[-1:]
                                if body["content"].endswith("其他页"):
                                    chosen=pdf_parts[-1:]
                            groups.append(dict(document=item(id),segments=chosen))
                            if multi: encoded+=len(chosen).to_bytes(2,"big")
                            encoded+=b"".join(p["segment"].to_bytes(2,"big") for p in chosen)
                        token=base64.urlsafe_b64encode(encoded+bytes(32)).decode().rstrip("=")
                        receipt=dict(modelId="",destinationId="local",mode=body["mode"],selectionId=token)
                        receipt.update(documentIds=ids) if multi else receipt.update(id=PDF)
                        previews[body["content"]]=(receipt,groups)
                        if body["content"]=="来源顺序变动": groups=list(reversed(groups))
                        return self.reply(dict(selection=receipt,documents=groups) if multi
                            else dict(selection=receipt,**groups[0]))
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
                    records = [item(COPY if library else DOC)] if live else []
                    if user=="family" and library and pdf_added:records.append(item(PDF))
                    return self.reply({"documents":records})
                if suffix == "" and self.command == "POST":
                    keys_expected = {"name","uploadId","ocr"} if query["name"] == "ocr.pdf" else {"name","uploadId"}
                    assert user == "family" and keys == keys_expected and query["uploadId"]
                    assert self.headers["Content-Type"] == "application/octet-stream"
                    if query["name"] == "ocr.pdf":
                        assert not library and query["ocr"] == "eng"
                        assert self.rfile.read(int(self.headers["Content-Length"])) == b"%PDF-1.5"
                        pdf_rejected.append("ocr.pdf")
                        ocr_uploads.append((scope, query["uploadId"]))
                        return self.reply({"error":"pdf_ocr_unavailable"},422)
                    if query["name"]=="page.pdf":
                        assert not library and self.rfile.read(int(self.headers["Content-Length"]))==b"%PDF-1.5"
                        pdf_rejected.append(query["name"])
                        return self.reply({"error":"pdf_extraction_unavailable"},501)
                    if query["name"] in PDF_ERRORS:
                        assert not library and self.rfile.read(int(self.headers["Content-Length"]))==b"%PDF-1.5"
                        pdf_rejected.append(query["name"])
                        return self.reply({"error":PDF_ERRORS[query["name"]]},422)
                    if library:
                        assert query["name"]=="整本.pdf"
                        assert self.rfile.read(int(self.headers["Content-Length"]))==b"%PDF-1.4 isolated"
                        pdf_added.append(query["uploadId"])
                        return self.reply(item(PDF),201)
                    assert query["name"] == NAME
                    assert self.rfile.read(int(self.headers["Content-Length"])) == RAW
                    if not uploads:
                        origin = scope
                    assert scope == origin
                    uploads.append(query["uploadId"])
                    if len(uploads) == 1:
                        return self.reply({"error":"document_busy"}, 429)
                    return self.reply(item(DOC), 200)
                if suffix == "/search":
                    assert self.command == "GET" and live and keys == {"q","documentId","mode"}
                    assert query["documentId"] == DOC and query["mode"] == "question"
                    hits = []
                    if query["q"] == "兰花":
                        hits.append(dict(documentId=DOC, name=NAME, scope="temporary", segment=21, excerpt="兰花"))
                    return self.reply(dict(hits=hits, more=False))
                if suffix==f"/{PDF}" and library and pdf_added and user=="family":
                    assert keys=={"offset","limit"} and self.command=="GET"
                    offset,limit=int(query["offset"]),int(query["limit"])
                    document=dict(item(PDF),segments=pdf_parts[offset:offset+limit])
                    if offset+limit<len(pdf_parts):document["nextOffset"]=offset+limit
                    return self.reply(document)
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
                data = dict(item(COPY if library else DOC), segments=parts[offset:offset+limit])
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
                    expected,_=previews.get(body["content"],(selection,[]))
                    assert body["document"]==expected
                    posted.append(body["id"])
                    message = dict(body, createdAt=now, usesSource=True)
                    bucket.append(message)
                    return self.reply(message, 201)
                retry=body.get("regenerate",False)
                assert set(body)=={"botId","sessionId","messageId","runId","retry"} | ({"regenerate"} if retry else set())
                assert body["messageId"]==posted[-1] and body["runId"] and body["retry"]==retry
                generated.append(body["runId"])
                message=bucket[-1]
                _,groups=previews.get(message["content"],(None,[]))
                cites=[dict(documentId=DOC,name=NAME,scope="temporary",segment=21)]
                if groups:
                    cites=[dict(documentId=group["document"]["id"],name=group["document"]["name"],
                                scope=group["document"]["scope"],segment=part["segment"],
                                **({"page":part["page"]} if "page" in part else {}))
                           for group in groups for part in group["segments"]]
                message.update(runId=body["runId"], reply="蓝色。", replyStatus="completed", documentSources=cites)
                wire = ("event: delta\ndata: {\"delta\":\"蓝\"}\n\nevent: done\ndata: " +
                        json.dumps(message,ensure_ascii=False) + "\n\n").encode()
                self.send_response(200)
                self.send_header("Content-Type","text/event-stream")
                self.send_header("Content-Length",str(len(wire)))
                self.end_headers()
                return self.wfile.write(wire)
            if path.startswith("/api/chat/messages/") and self.command=="GET":
                row=pages[user,query["botId"],query.get("sessionId","default")][-1]
                assert row["content"]=="比较全部原文" and path.endswith("/"+row["id"])
                retries.append(True)
                if len(retries)==1:row.update(runId="other-device-run",reply="远端已更新")
            return super().handle_api()
        except AssertionError:
            errors.append(path)
            return self.reply({}, 400)


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="abu-doc-fixture-") as root, ThreadingHTTPServer(("127.0.0.1", 0), Documents) as server:
        folder = pathlib.Path(root)
        doc, pdf, huge, whole = (folder / n for n in (NAME, "page.pdf", "large.txt", "整本.pdf"))
        doc.write_bytes(RAW)
        pdf.write_bytes(b"%PDF-1.5")
        for name in (*PDF_ERRORS, "ocr.pdf"):
            (folder / name).write_bytes(b"%PDF-1.5")
        whole.write_bytes(b"%PDF-1.4 isolated")
        with huge.open("wb") as f:
            f.truncate(4 * 1024 * 1024 + 1)
        runner = threading.Thread(target=server.serve_forever,daemon=True)
        runner.start()
        try:
            subprocess.run([sys.argv[1], f"http://127.0.0.1:{server.server_port}", str(doc), str(pdf), str(huge), str(whole)],
                           check=True, timeout=70)
            assert not errors and len(uploads) == 2 and uploads[0] == uploads[1]
            assert pdf_rejected == ["page.pdf", *PDF_ERRORS, "ocr.pdf", "ocr.pdf", "locked.pdf"] and len(pdf_added) == 1
            assert len(ocr_uploads) == 2 and ocr_uploads[0] == ocr_uploads[1]
            print("OCR unavailable 422: both attempts kept identical bytes, language, scope and uploadId")
            assert copied and copied[0] != uploads[0] and removed == [DOC]
            assert len(posted)==3 and len(generated)==4 and len(late)==1 and len(retries)==2
        finally:
            server.shutdown()
            runner.join(timeout=5)
