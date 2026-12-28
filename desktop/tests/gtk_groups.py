"""Drive the narrow GTK group window against an isolated real Go server."""
import json
import http.client
import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.request import Request, urlopen

from gtk_window import Viewport, wait_for_window


class Model(BaseHTTPRequestHandler):
    def do_POST(self):
        assert self.headers["Authorization"] == "Bearer group-gtk-synthetic"
        request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        assert request["model"] == "fixture-model"
        turn = json.loads(request["messages"][-1]["content"])["text"]
        if turn == "fixture picker @[abu]":
            assert any(message["role"] == "system" and "必须以自己的身份和职责直接回答" in message["content"]
                       for message in request["messages"])
            reply = "fixture direct reply"
        elif turn == "fixture same name @[same-role]":
            identity = next(json.loads(message["content"]) for message in request["messages"]
                            if message["role"] == "system" and message["content"].startswith("{"))
            direct = any(message["role"] == "system" and "必须以自己的身份和职责直接回答" in message["content"]
                         for message in request["messages"])
            assert direct == (identity["botId"] == "same-role")
            reply = "fixture reply from selected ID" if direct else '{"decision":"silent","text":""}'
        elif turn.startswith("fixture row targets "):
            identity = next(json.loads(message["content"]) for message in request["messages"]
                            if message["role"] == "system" and message["content"].startswith("{"))
            direct = any(message["role"] == "system" and "必须以自己的身份和职责直接回答" in message["content"]
                         for message in request["messages"])
            reply = "fixture answer " + identity["botId"] if direct else '{"decision":"silent","text":""}'
        elif turn == "fixture silent":
            reply = '{"decision":"silent","text":""}'
        elif turn == "fixture invalid":
            reply = '{"decision":"invalid","text":""}'
        else:
            reply = json.dumps({"decision": "reply", "text": "fixture BOT reply"})
        body = json.dumps({"choices": [{"message": {"role": "assistant", "content": reply},
                                        "finish_reason": "stop"}]}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

class Relay(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def forward(self):
        key = self.command, self.path.partition("?")[0]
        body = self.rfile.read(int(self.headers.get("Content-Length", "0"))) or None
        with self.server.lock:
            inject = key in self.server.fail_once
            self.server.fail_once.discard(key)
            if self.command == "GET" and self.path.startswith("/api/groups"):
                self.server.reads.append(self.path)
        if inject:
            status, content_type = 503, "application/json"
            data = b'{"error":"storage_unavailable"}'
        else:
            connection = http.client.HTTPConnection("127.0.0.1", self.server.backend, timeout=5)
            try:
                headers = {key: value for key, value in self.headers.items() if key.lower() not in ("host", "connection")}
                connection.request(self.command, self.path, body, headers)
                with connection.getresponse() as result:
                    status, content_type, data = result.status, result.getheader("Content-Type"), result.read()
            finally:
                connection.close()
        self.send_response(status)
        if content_type:
            self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)
        if self.command != "GET" and key[1].startswith("/api/groups"):
            with self.server.lock:
                self.server.writes.append((self.command, key[1], status, json.loads(body) if body else None))
            print("GTK group request", self.command, key[1], status, body, flush=True)
        if inject or self.path in ("/api/auth/login", "/api/auth/me"):
            print(f"GTK relay {self.command} {self.path} {status}", flush=True)

    do_GET = do_POST = do_DELETE = forward

    def log_message(self, *args):
        pass


def xd(*args):
    subprocess.run(["xdotool", *map(str, args)], check=True, timeout=4)


with tempfile.TemporaryDirectory() as directory, ThreadingHTTPServer(("127.0.0.1", 0), Model) as upstream:
    root = Path(directory)
    threading.Thread(target=upstream.serve_forever, daemon=True).start()
    with socket.socket() as reserved:
        reserved.bind(("127.0.0.1", 0))
        port = reserved.getsockname()[1]
    base = f"http://127.0.0.1:{port}"

    def api(path, token="", body=None):
        headers = {"Content-Type": "application/json"}
        if token:
            headers["Authorization"] = "Bearer " + token
        with urlopen(Request(base + path, data=None if body is None else json.dumps(body).encode(),
                             headers=headers), timeout=5) as response:
            return json.load(response)

    server = subprocess.Popen([sys.argv[2]], env={
        "PATH": os.environ["PATH"], "HOME": directory, "ABU_DATA_DIR": str(root / "data"),
        "ABU_LISTEN_ADDR": f"127.0.0.1:{port}", "ABU_HOUSEHOLD_INVITE": "gtk-groups-fixture",
        "ABU_MODEL_BASE_URL": f"http://127.0.0.1:{upstream.server_port}/v1",
        "ABU_MODEL_NAME": "fixture-model", "ABU_MODEL_API_KEY": "group-gtk-synthetic",
    })
    app = None
    relay = None
    try:
        deadline = time.monotonic() + 5
        while True:
            try:
                api("/healthz")
                break
            except OSError:
                assert server.poll() is None and time.monotonic() < deadline
                time.sleep(.05)
        credentials = {"password": "synthetic-password", "inviteCode": "gtk-groups-fixture"}
        alice = api("/api/auth/register", body={**credentials, "username": "alice"})["token"]
        bob = api("/api/auth/register", body={**credentials, "username": "bob"})["token"]
        for bot_id, name in [("same-role", "阿布"), ("tower", "灯塔"), ("scout", "Scout"), ("extra", "Extra")]:
            api("/api/bots", alice, {"id": bot_id, "name": name, "instructions": "", "avatar": "leaf"})
        incoming = api("/api/groups", bob, {"title": "Recovery", "botId": "abu"})
        api(f"/api/groups/{incoming['id']}/invites", bob, {"username": "alice"})
        relay = ThreadingHTTPServer(("127.0.0.1", 0), Relay)
        relay.backend = port
        relay.lock = threading.Lock()
        relay.reads = []
        relay.writes = []
        relay.fail_once = {("GET", "/api/groups")}
        threading.Thread(target=relay.serve_forever, daemon=True).start()

        probe = Viewport(directory, markers="fixture")
        app = subprocess.Popen([sys.argv[1], "--private-window"], env={**os.environ, **probe.env})
        window = wait_for_window(app)

        def wait(check):
            deadline = time.monotonic() + 12
            while not check():
                assert app.poll() is None
                assert time.monotonic() < deadline, [(r[0], r[-1]) for r in probe.read(app) if len(r) == 11]
                time.sleep(.08)

        def click(kind, caption=None, scroll=False, beside=None):
            rows = []

            def ready():
                snapshot = [r for r in probe.read(app) if len(r) == 11]
                candidates = [r for r in snapshot if r[0] == kind and
                              (caption is None or r[-1] == caption)]
                if beside is not None:
                    names = [r for r in snapshot if r[0] == "label" and r[-1] == beside]
                    assert len(names) == 1, (beside, names)
                    y = int(names[0][2]) + int(names[0][4]) // 2
                    candidates = [r for r in candidates if int(r[2]) <= y < int(r[2]) + int(r[4])]
                rows[:] = [r for r in candidates if r[9] == "1" and int(r[7]) > 8 and r[4] == r[8]]
                if len(rows) == 1:
                    return True
                if scroll:
                    direction = 4 if candidates and int(candidates[0][2]) < 100 else 5
                    xd("mousemove", "--window", window, 300, 270, "click", direction)
                return False

            wait(ready)
            point = probe.point(rows[0])
            print("GTK click", caption or kind, beside or "", point, flush=True)
            xd("mousemove", "--window", window, *point, "click", 1)

        def fill(kind, caption, value, scroll=False):
            click(kind, caption, scroll=scroll)
            xd("type", "--clearmodifiers", value)

        def label_exists(label):
            return any(len(row) == 11 and row[0] == "label" and row[-1] == label for row in probe.read(app))

        xd("windowfocus", window)
        fill("entry", "https://abu.example.com", f"http://127.0.0.1:{relay.server_port}")
        fill("entry", "家庭账号", "alice")
        fill("entry", "家庭账号密码", "synthetic-password")
        click("button", "登录")
        click("button", "群聊与邀请")
        wait(lambda: label_exists("群聊读取失败，请刷新"))
        wait(lambda: probe.controls(app, "button", "Recovery · bob 邀请你")
             and not label_exists("群聊读取失败，请刷新"))
        click("button", "返回")
        click("button", "工作区工具")
        click("button", "角色设置")
        click("button", "分享")
        click("button", "邀请群聊")
        xd("windowsize", window, 420, 480)
        wait(lambda: probe.controls(app, "label", "邀请群聊") and
             all(probe.point(row)[0] < 420 for row in probe.controls(app, "button")))
        click("button", "创建群聊", scroll=True)
        wait(lambda: len(api("/api/groups", alice)["groups"]) == 1)
        fill("entry", "同一服务的账号名", "bob", scroll=True)
        click("button", "发送邀请", scroll=True)
        invited = []
        def invitation_exists():
            invited[:] = api("/api/groups", bob)["invitations"]
            return len(invited) == 1
        wait(invitation_exists)
        room = invited[0]
        api(f"/api/groups/{room['id']}/join", bob, {"inviteId": room["inviteId"]})
        xd("mousemove", "--window", window, 260, 275, "click", "--repeat", 20, 4)
        click("button", "返回消息")
        fill("edit", None, "fixture GTK owner")
        click("button", "发送")
        path = f"/api/groups/{room['id']}"
        wait(lambda: any(m["text"] == "fixture GTK owner" for m in api(path, bob)["messages"]))
        api(path + "/messages", bob, {"id": "peer-message", "text": "fixture peer"})
        wait(lambda: probe.controls(app, "label", "fixture peer"))
        wait(lambda: probe.controls(app, "label", "fixture BOT reply"))
        assert any(m["author"] == "bob" for m in api(path, alice)["messages"])

        fill("edit", None, "fixture picker")
        click("button", "@ BOT")
        click("button", "阿布 · abu")
        click("button", "发送")
        wait(lambda: label_exists("fixture direct reply"))
        assert any(m["text"] == "fixture picker @[abu]" for m in api(path, bob)["messages"])

        api(path + "/messages", bob, {"id": "peer-silent", "text": "fixture silent"})
        def silent_receipt():
            return next((m["seq"] for m in api(path, bob)["messages"] if m.get("state") == "silent"), None)
        wait(silent_receipt)
        last_event = silent_receipt()
        def acknowledged_silence():
            with relay.lock:
                return f"{path}?after={last_event}" in relay.reads
        wait(acknowledged_silence)
        assert not label_exists("选择不发言")
        api(path + "/messages", bob, {"id": "peer-invalid", "text": "fixture invalid"})
        wait(lambda: label_exists("本条模型处理失败"))

        api(path + "/bots", alice, {"botId": "same-role"})
        fill("edit", None, "fixture same name")
        click("button", "@ BOT")
        click("button", "阿布 · same-role")
        click("button", "发送")
        wait(lambda: label_exists("fixture reply from selected ID"))

        with relay.lock:
            relay.fail_once.add(("POST", path + "/messages"))
        fill("edit", None, "fixture write unconfirmed")
        click("button", "发送")
        wait(lambda: label_exists("消息未确认，可使用原标识重试"))
        with relay.lock:
            relay.fail_once.add(("GET", path))
        wait(lambda: label_exists("群聊读取失败，请刷新"))
        wait(lambda: not label_exists("群聊读取失败，请刷新"))
        assert label_exists("消息未确认，可使用原标识重试")
        click("button", "刷新")
        assert label_exists("消息未确认，可使用原标识重试")
        print("GTK: narrow invitation, editable @ picker, same-name ID selection and direct reply, directory and timeline 503 recovery, "
              "retained write failure, hidden silence with acknowledged cursor and visible model failure")

        def group_path(room):
            return f"/api/groups/{room['id']}"

        def selected_room(title):
            return next(room for room in api("/api/groups", alice)["groups"] if room["title"] == title)

        def sent(method, path, status, **fields):
            with relay.lock:
                return any((verb, target, result) == (method, path, status) and
                           all(body.get(key) == value for key, value in fields.items())
                           for verb, target, result, body in relay.writes)

        def assert_bots(path, expected):
            wait(lambda: [bot["id"] for bot in api(path, alice)["bots"]] == expected)

        def capture(name):
            if output := os.environ.get("ABU_GTK_GROUP_EVIDENCE"):
                stem = Path(output) / name
                probe.read(app)
                stem.with_suffix(".tsv").write_bytes(probe.path.read_bytes())
                if capture_tool := os.environ.get("ABU_GTK_CAPTURE"):
                    subprocess.run([capture_tool, window, str(stem.with_suffix(".png"))], check=True, timeout=5)

        click("button", "放弃重试")
        click("button", "返回")
        middle = api("/api/groups", alice, {"title": "Middle room", "botId": "abu"})
        newest = api("/api/groups", alice, {"title": "New room", "botId": "abu"})
        middle_path = group_path(middle)
        for bot_id in ("same-role", "tower"):
            api(middle_path + "/bots", alice, {"botId": bot_id})
        click("button", "刷新")
        wait(lambda: probe.controls(app, "button", "Middle room"))
        visible = [row[-1] for row in probe.controls(app, "button")
                   if row[-1] in {middle["title"], newest["title"], room["title"]}]
        assert visible == [newest["title"], middle["title"], room["title"]], visible
        capture("directory-420x480")
        click("button", "Middle room")
        click("button", "成员与 BOT")
        click("button", "返回消息")
        assert label_exists("Middle room")
        fill("edit", None, "fixture row targets")
        options = ["阿布 · abu", "阿布 · same-role", "灯塔 · tower"]
        for caption in options[:2]:
            click("button", "@ BOT")
            visible = [row[-1] for row in probe.controls(app, "button") if row[-1] in options]
            assert visible == options, visible
            if caption == options[0]:
                capture("mentions-420x480")
            click("button", caption)
        click("button", "发送")
        message = "fixture row targets @[abu] @[same-role]"
        wait(lambda: sent("POST", middle_path + "/messages", 201, text=message))
        wait(lambda: label_exists("fixture answer abu") and label_exists("fixture answer same-role"))
        wait(lambda: {event["role"]: event["state"] for event in api(middle_path, alice)["messages"]
                      if event["kind"] != "human"} == {"abu": "replied", "same-role": "replied", "tower": "silent"})
        for other in (path, group_path(newest)):
            assert all(event["text"] != message for event in api(other, alice)["messages"])
        capture("delivery-420x480")

        accounts = {"bob": bob}
        for username in ("carol", "dora", "erin"):
            accounts[username] = api("/api/auth/register", body={**credentials, "username": username})["token"]
        for username, token in accounts.items():
            api(middle_path + "/invites", alice, {"username": username})
            if username in ("bob", "carol"):
                invite, = api("/api/groups", token)["invitations"]
                api(middle_path + "/join", token, {"inviteId": invite["inviteId"]})
        wait(lambda: {i["username"] for i in api(middle_path, alice)["invitations"]} == {"dora", "erin"})
        pending = {i["username"]: i["id"] for i in api(middle_path, alice)["invitations"]}
        click("button", "刷新")
        click("button", "成员与 BOT")
        click("button", "移除", scroll=True, beside="bob")
        wait(lambda: label_exists("移除成员 bob？"))
        click("button", "确认")
        wait(lambda: sent("DELETE", middle_path + "/members/bob", 200))
        assert api(middle_path, alice)["members"] == ["alice", "carol"]
        wait(lambda: label_exists("carol") and not label_exists("bob"))

        click("button", "添加 Scout", scroll=True)
        wait(lambda: sent("POST", middle_path + "/bots", 200, botId="scout"))
        assert_bots(middle_path, ["abu", "same-role", "tower", "scout"])
        wait(lambda: label_exists("Scout"))
        click("button", "移除", scroll=True, beside="灯塔")
        wait(lambda: label_exists("移除 BOT 灯塔？"))
        click("button", "确认")
        wait(lambda: sent("DELETE", middle_path + "/bots/tower", 200))
        assert_bots(middle_path, ["abu", "same-role", "scout"])

        click("button", "撤销", scroll=True, beside="dora · 待加入")
        wait(lambda: label_exists("撤销对 dora 的邀请？"))
        click("button", "确认")
        wait(lambda: sent("DELETE", middle_path + "/invites/" + pending["dora"], 200))
        assert api(middle_path, alice)["invitations"] == [{"id": pending["erin"], "username": "erin"}]

        click("button", "返回")
        click("button", "返回")
        click("button", "新建群聊")
        fill("entry", "群名", "Seed target")
        click("button", "灯塔", scroll=True)
        wait(lambda: probe.controls(app, "button", "已选 · 灯塔"))
        click("button", "创建群聊", scroll=True)
        wait(lambda: sent("POST", "/api/groups", 201, title="Seed target", botId="tower"))
        assert_bots(group_path(selected_room("Seed target")), ["tower"])
        click("button", "返回")
        click("button", "返回")

        for title in ("Invite middle", "Invite first"):
            invited_room = api("/api/groups", bob, {"title": title, "botId": "abu"})
            api(group_path(invited_room) + "/invites", bob, {"username": "alice"})
        invitations = api("/api/groups", alice)["invitations"]
        assert [item["title"] for item in invitations] == ["Invite first", "Invite middle", "Recovery"], invitations
        invite = invitations[1]
        click("button", "刷新")
        click("button", "Invite middle · bob 邀请你", scroll=True)
        click("button", "确认")
        wait(lambda: sent("POST", group_path(invite) + "/join", 200, inviteId=invite["inviteId"]))
        assert selected_room("Invite middle")["id"] == invite["id"]
        assert [item["id"] for item in api("/api/groups", alice)["invitations"]] == [
            invitations[0]["id"], invitations[2]["id"]]
        print("GTK 420×480: non-last room, both same-name mentions, seed, invitation acceptance, member removal, "
              "BOT add/remove and invitation revocation all reached their expected server targets", flush=True)
    finally:
        if app is not None:
            app.terminate()
            app.wait(5)
        server.terminate()
        server.wait(5)
        if relay is not None:
            relay.shutdown()
            relay.server_close()
        upstream.shutdown()
