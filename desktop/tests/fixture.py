"""Local-only, in-memory Abu household. Never logs request data."""
import json
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit, parse_qs

sessions = {}
pages = {}
cancelled = set()
disconnected = {}
cursor = "old item +&?/#%读"
cursors = []
checked = set()
failed_checks = set()
revoked = set()
now = "2026-12-12T09:40:00Z"
calls = []
unsafe = []
resets = []
registrations = []
lock = threading.Lock()


class Api(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def reply(self, value, status=200):
        data = json.dumps(value, ensure_ascii=False).encode() if value is not None else b""
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Set-Cookie", "unused=1; Path=/")
        self.send_header("Content-Length", str(len(data)))
        if status == 302:
            self.send_header("Location", "/redirect-target")
        self.end_headers()
        self.wfile.write(data)

    def handle(self):
        try:
            super().handle()
        except (ConnectionResetError, BrokenPipeError):
            pass

    def do_GET(self):
        self.handle_api()

    do_POST = do_GET
    do_PUT = do_GET
    do_DELETE = do_GET

    def handle_api(self):
        route = urlsplit(self.path)
        path = route.path
        with lock:
            calls.append((self.command, path))
        data = {k: v[0] for k, v in parse_qs(route.query).items()}
        if self.command in ("POST", "PUT"):
            data = json.loads(self.rfile.read(int(self.headers["Content-Length"])) or b"{}")
        if self.headers.get("Cookie") or self.headers.get("Proxy-Authorization"):
            unsafe.append("ambient state")
        if path == "/api/auth/register":
            assert self.command == "POST" and not route.query
            assert not self.headers.get("Authorization")
            assert set(data) == {"username", "password", "inviteCode"}
            user = data["username"]
            registrations.append(user)
            assert data["password"] == " test-only "
            invitation = "i" * 257 if user == "new-member" else "fixture-invite"
            if data["inviteCode"] != invitation:
                return self.reply(dict(error="invalid_invite"), 403)
            errors = {
                "reg-closed": (403, "registration_closed"),
                "reg-taken": (409, "username_taken"),
                "reg-reserved": (409, "space_reserved"),
                "reg-password": (400, "invalid_password"),
                "reg-limited": (429, "too_many_attempts"),
                "reg-error": (503, "fixture-invite"),
            }
            if user in errors:
                status, code = errors[user]
                return self.reply(dict(error=code), status)
            if user == "reg-reset":
                self.close_connection = True
                return
            return self.reply(dict(username=user, token="fixture-" + user),
                              200 if user == "reg-status" else 201)
        if path == "/api/auth/login":
            if self.headers.get("Authorization"):
                unsafe.append("login auth")
            user = data["username"]
            if user == "reset":
                resets.append(1)
                self.close_connection = True
                return
            if user == "mime":
                payload = b'{"username":"mime","token":"fixture-mime"}'
                self.send_response(200)
                self.send_header("Content-Type","text/plain")
                self.send_header("Content-Length",str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)
                return
            if user == "redirect":
                return self.reply({}, 302)
            if user == "wrong":
                user = "other"
            if data["password"] != "test-only":
                return self.reply({}, 401)
            return self.reply(dict(username=user, token="fixture-" + user))
        auth = self.headers.get("Authorization", "")
        if not auth.startswith("Bearer fixture-"):
            return self.reply({}, 401)
        user = auth.removeprefix("Bearer fixture-")
        if path == "/api/auth/me":
            if user == "cross" and hasattr(self.server, "other"):
                self.send_response(307)
                self.send_header("Location", self.server.other + "/redirect-target")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            return self.reply(dict(username=user if user not in ("mismatch", "reg-identity") else "other"))
        if path == "/api/auth/logout":
            return self.reply(None, 204)
        if user == "expired" or user in revoked:
            return self.reply({}, 401)
        if self.command == "GET" and path == "/api/groups":
            return self.reply(dict(groups=[], invitations=[]))
        if self.command == "GET" and path == "/api/tasks":
            return self.reply(dict(tasks=[]))
        if path == "/api/bots/models":
            return self.reply(dict(models=[
                dict(id="",name="默认模型",vision=False,destinationId="local"),
                dict(id="pro",name="图文",vision=True,destinationId="target")]))
        if path == "/api/bots" and self.command == "POST":
            if set(data) != {"id","name","instructions","avatar"} or data["avatar"] != "leaf":
                return self.reply({}, 400)
            return self.reply(dict(data, revision=1), 201)
        if path == "/api/bots":
            return self.reply(dict(bots=[dict(id="abu", name="阿布"), dict(id="star", name="星河")]))
        bot = data.get("botId", "abu") if path == "/api/chat/search" else data["botId"]
        sid = data.get("sessionId", "default")
        items = sessions.setdefault((user, bot), [
            dict(id="default", botId=bot, title="默认对话", createdAt=now, updatedAt=now)])
        if path == "/api/chat/sync":
            return self.reply({}, 404)  # legacy service
        if path == "/api/chat/sessions":
            if self.command == "GET":
                if user=="budget" and len(items)==1:
                    items.extend(dict(id=f"c{i}",botId=bot,title="额外会话") for i in range(49))
                return self.reply(dict(sessions=items))
            item = dict(id=data["id"], botId=bot, title="新对话", createdAt=now, updatedAt=now)
            if "modelSource" in data:
                item.update(modelSource=data["modelSource"], modelId=data["modelId"])
            items.append(item)
            return self.reply(item, 201)
        if path.startswith("/api/chat/sessions/"):
            sid = path.split("/")[4]
            target = next(i for i in items if i["id"] == sid)
            if self.command == "DELETE":
                assert sid != "default"
                items.remove(target)
                old = pages.pop((user, bot, sid), [])
                return self.reply(dict(id=sid, botId=bot, deleted=True, deletedMessages=len(old)))
            assert self.command == "PUT"
            if path.endswith("/model"):
                if data.get("confirm"):
                    if data.get("routingRevision") != target.get("routingRevision", ""):
                        return self.reply(dict(error="session_model_changed"), 409)
                    target["routingRevision"] = "fixture-route-1"
                elif target.get("modelSource") or pages.get((user, bot, sid)):
                    return self.reply({},409)
                target.update(modelSource=data["modelSource"], modelId=data["modelId"])
            else:
                target.update(title=data["title"])
            return self.reply(target)
        if path == "/api/chat/search":
            assert self.command == "POST" and not route.query and "query" in data
            candidates = [row for (owner, role, session), page in pages.items()
                          if owner == user and (data.get("allRoles") or role == bot) and ("sessionId" not in data or session == sid)
                          for row in reversed(page)]
            matches = [dict(messageId=r["id"], sessionId=r["sessionId"], createdAt=r["createdAt"],
                            match="content", excerpt=r["content"][:120],
                            **({"botId":r["botId"]} if data.get("allRoles") else {}))
                       for r in candidates if data["query"].casefold() in r["content"].casefold()
                       and not r.get("materialName")]
            start = int(data.get("cursor", "0"))
            end = start + int(data["limit"])
            body = dict(hits=matches[start:end], hasMore=end < len(matches))
            if end < len(matches):
                body["nextCursor"] = str(end)
            if "sessionId" in data:
                body["sessionId"] = sid
            return self.reply(body)
        rows = pages.setdefault((user, bot, sid), [])
        if path.startswith("/api/chat/messages/"):
            mid = path.split("/")[-1]
            old = next((i for i in rows if i["id"] == mid), None)
            if old is None:
                return self.reply(dict(error="message_not_found"),404)
            if self.command == "GET":
                return self.reply(old)
            if self.command == "DELETE":
                rows.remove(old)
                return self.reply(dict(deleted=True,id=mid,botId=bot,sessionId=sid))
            assert self.command == "PUT" and old == rows[-1]
            old.update(content=data["content"],reply="",replyStatus="")
            old.pop("runId",None)
            return self.reply(old)
        if path == "/api/chat/messages":
            if self.command == "DELETE":
                count = len(rows)
                rows.clear()
                return self.reply(dict(deletedCount=count,botId=bot,sessionId=sid))
            if self.command == "POST":
                if data["content"] == "expired-session":
                    revoked.add(user)
                    return self.reply({}, 401)
                row = dict(data, createdAt=now)
                if data.get("quoteId"):
                    source = next((item for item in rows if item.get("id") == data["quoteId"]), None)
                    if source is None:
                        return self.reply(dict(error="source_not_found"), 404)
                    row["quoteCreated"] = source.get("createdAt", "")
                if "material" in row:
                    material = row.pop("material")
                    assert set(material) == {"name","mime","data","modelId","destinationId"}
                    if user == "daily":
                        assert material["modelId"] == "pro" and material["destinationId"] == "target"
                    if data["content"] == "目标改变":
                        return self.reply(dict(error="material_model_changed"),409)
                    row["materialName"] = material["name"]
                if data["content"] != "lost-before-save":
                    rows.append(row)
                if data["content"] in ("lost-before-save", "lost-after-save"):
                    failed_checks.add((user,bot,sid))
                    return self.reply({},503)
                return self.reply(row, 201)
            if (user,bot,sid) in failed_checks:
                failed_checks.remove((user,bot,sid))
                return self.reply({},503)
            if not rows and sid == "default":
                for n in range(95 if user=="global" else 18):
                    rows.append(dict(id=str(n), botId=bot, sessionId=sid,
                                     content="今日计划 " + str(n), createdAt=now,
                                     reply="一起整理今天的想法吧。", replyStatus="completed"))
                if user == "oldids":
                    rows[2].update(id=cursor, content="不透明游标")
                    rows[-1].update(id="old item", content="旧版历史消息")
            if rows and rows[-1]["content"] == "refresh" and rows[-1]["id"] not in checked:
                checked.add(rows[-1]["id"])
                return self.reply({}, 503)
            if rows and rows[-1]["content"] in ("stop-check-error", "stop-running"):
                last = rows[-1]
                if last["id"] in checked:
                    last.update(replyStatus="interrupted")
                else:
                    checked.add(last["id"])
                    if last["content"] == "stop-check-error":
                        return self.reply({}, 503)
            if rows and rows[-1]["content"] == "resume-run" and rows[-1].get("replyStatus") == "running":
                if rows[-1]["id"] in checked:
                    rows[-1].update(replyStatus="completed",reply="已续接")
                checked.add(rows[-1]["id"])
            cursors.append(data.get("before"))
            end = next((i for i, r in enumerate(rows) if r["id"] == data.get("before")), len(rows))
            start = max(0, end - int(data["limit"]))
            return self.reply(dict(messages=rows[start:end], modelConfigured=True,
                                   sessionId=sid, hasMore=start > 0,
                                   nextBefore=rows[start]["id"] if start else ""))
        row = rows[-1]
        if row["id"] != data["messageId"]:
            return self.reply({}, 400)
        run = data["runId"]
        if path == "/api/chat/replies/cancel":
            if run in disconnected:
                # Like the baseline Go handler: the SSE request context can
                # settle the turn before cancellation reaches the server.
                if not disconnected[run].wait(2):
                    return self.reply({}, 503)
                return self.reply(dict(cancelled=False, botId=bot, messageId=row["id"]))
            ok = row.get("runId") == run
            if ok:
                cancelled.add(run)
                row.update(replyStatus="interrupted")
                if row["content"] == "stop-missing":
                    rows.pop()
                elif row["content"] == "stop-running":
                    row.update(replyStatus="running")
                elif row["content"] == "stop-other":
                    row.update(runId="different")
                elif row["content"] == "stop-finished":
                    row.update(replyStatus="completed", reply="已完成")
            return self.reply(dict(cancelled=ok, botId=bot, messageId=row["id"]))
        if row.get("replyStatus") == "completed":
            assert data["retry"] and data["regenerate"]
        if path != "/api/chat/replies/stream" or not isinstance(data["retry"], bool):
            return self.reply({}, 400)
        row.update(runId=run, replyStatus="running")
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Transfer-Encoding", "chunked")
        self.end_headers()

        def send(event, payload):
            frame = ("event: " + event + "\ndata: " + json.dumps(payload, ensure_ascii=False) + "\n\n").encode()
            for chunk in (frame[:-5], frame[-5:]):
                self.wfile.write(b"%x\r\n" % len(chunk) + chunk + b"\r\n")
                self.wfile.flush()

        mode = row["content"]
        if mode == "stop-race":
            disconnected[run] = threading.Event()
        send("delta", dict(delta="你好，"))
        if mode == "stop-race":
            self.connection.settimeout(4)
            # WinHTTP can reset a pending SSE read instead of sending a FIN.
            # Both close this run. A timeout or extra data proves neither.
            try:
                closed = self.connection.recv(1) == b""
            except (ConnectionResetError, ConnectionAbortedError):
                closed = True
            if closed:
                row.pop("runId")
                row.update(replyStatus="interrupted")
                disconnected[run].set()
            self.close_connection = True
            return
        time.sleep(0.9 if mode == "legacy" else 0.30)
        if mode.startswith("stop") or mode == "late":
            time.sleep(1.0)
        if run in cancelled:
            send("done", row)
        elif mode == "error":
            row.update(replyStatus="failed")
            send("error", dict(error="model_reply_failed"))
        elif mode == "resume-run":
            self.close_connection = True
            return
        elif mode == "drop":
            row.update(replyStatus="interrupted", reply="已从历史恢复")
            self.close_connection = True
            return
        elif mode in ("legacy", "refresh"):
            row.pop("runId")
            row.update(replyStatus="completed", reply="来自历史")
            send("done", dict(row, reply="不直接信任未绑定的终态"))
        elif mode == "markdown":
            content = ("# 读书计划\n**重点** 与 *斜体*\n- 记录\n> 引用\n"
                       "[示例文档](https://example.com/read)\n```nim\nlet count = 42\n```\n"
                       "| 城市 | 温度 |\n| --- | --- |\n| 苏州 | 26 |")
            row.update(replyStatus="completed", reply=content)
            send("done", row)
        elif mode == "long":
            content = ("这是一段需要滚动阅读的中文回复。让我们先完成第一步，再继续下一步。\n" * 450)[:16000]
            send("delta", dict(delta=content))
            row.update(replyStatus="completed", reply=content)
            send("done", row)
        else:
            send("delta", dict(delta="世界！"))
            time.sleep(0.22)
            row.update(replyStatus="completed", reply="你好，世界！")
            send("done", dict(row, runId="other") if mode == "bad-run" else row)
        self.wfile.write(b"0\r\n\r\n")


def serve():
    return ThreadingHTTPServer(("127.0.0.1", 0), Api)


if __name__ == "__main__":
    with serve() as server:
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            url = "http://127.0.0.1:%d" % server.server_port
            if sys.argv[1] == "--ui":
                print("Fixture:", url, flush=True)
                subprocess.run([sys.argv[2]], check=True, timeout=300)
                sys.exit(0)
            if sys.argv[1] == "--global":
                subprocess.run([sys.argv[2],url], timeout=20, check=True)
                assert [p for v,p in calls if v!="GET"]==["/api/auth/login"]*2
                last_login=len(calls)-1-calls[::-1].index(("POST","/api/auth/login"))
                assert len(calls[last_login+5:])==80, len(calls[last_login+5:])
                print("global search: no writes, model requests or redirects")
                sys.exit(0)
            if sys.argv[1] == "--daily":
                subprocess.run([sys.argv[2], url], timeout=35, check=True)
                # Includes one rejected material and two independently recovered runs.
                assert calls.count(("POST", "/api/chat/messages")) == 6
                assert calls.count(("POST", "/api/chat/replies/stream")) == 7
                assert calls.count(("POST", "/api/chat/replies/cancel")) == 1
                print("fixture: 409 retained draft, no automatic resend; resumed stop OK")
                sys.exit(0)
            with serve() as other:
                server.other = "http://127.0.0.1:%d" % other.server_port
                runner = threading.Thread(target=other.serve_forever, daemon=True)
                runner.start()
                try:
                    subprocess.run([sys.argv[1], url], timeout=35, check=True)
                finally:
                    other.shutdown()
                    runner.join(3)
            assert not unsafe and len(resets) == 1
            assert ("GET", "/api/auth/me") in calls
            print("fixture: no cookies, login auth, cross-origin redirect or lost-write replay")
            assert ("GET", "/redirect-target") not in calls and ("POST", "/redirect-target") not in calls
            assert calls.count(("POST", "/api/chat/messages")) == 18
            assert calls.count(("POST", "/api/chat/replies/stream")) == 15
            assert calls.count(("POST", "/api/chat/replies/cancel")) == 7
            assert len(cancelled) == 6 and len(disconnected) == 1
            assert ("POST", "/api/auth/logout") in calls
            print("fixture: no redirect or duplicate POST; scoped cancel and logout confirmed")
            assert registrations == ["reg-invite", "reg-closed", "reg-taken", "reg-reserved",
                                     "reg-password", "reg-limited", "reg-error", "reg-reset",
                                     "reg-status", "reg-identity", "new-member"]
            assert [("POST", "/api/auth/register"), ("GET", "/api/auth/me"), ("GET", "/api/bots"),
                    ("GET", "/api/chat/sessions"), ("GET", "/api/chat/messages")] == calls[-6:-1]
            print("fixture: exact registration POST count, verified identity before chat")
        finally:
            server.shutdown()
            thread.join()
