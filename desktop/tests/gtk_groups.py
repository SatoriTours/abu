"""Drive the narrow GTK group window against an isolated real Go server."""
import base64
import ctypes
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
from collections import Counter
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.request import Request, urlopen

from gtk_window import Viewport, wait_for_window


class Model(BaseHTTPRequestHandler):
    def do_POST(self):
        assert self.headers["Authorization"] == "Bearer group-gtk-synthetic"
        request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        turn = json.loads(request["messages"][-1]["content"])["text"]
        assert request["model"] == ("fixture-vision" if turn == "fixture whole image question" else "fixture-model")
        identity = next(json.loads(message["content"]) for message in request["messages"]
                        if message["role"] == "system" and message["content"].startswith("{"))
        with self.server.lock:
            self.server.calls[turn, identity["botId"]] += 1
        if turn == "fixture picker @[abu]":
            assert any(message["role"] == "system" and "必须以自己的身份和职责直接回答" in message["content"]
                       for message in request["messages"])
            reply = "fixture direct reply"
        elif turn == "fixture same name @[same-role]":
            direct = any(message["role"] == "system" and "必须以自己的身份和职责直接回答" in message["content"]
                         for message in request["messages"])
            assert direct == (identity["botId"] == "same-role")
            reply = "fixture reply from selected ID" if direct else '{"decision":"silent","text":""}'
        elif turn.startswith("fixture row targets "):
            direct = any(message["role"] == "system" and "必须以自己的身份和职责直接回答" in message["content"]
                         for message in request["messages"])
            reply = "fixture answer " + identity["botId"] if direct else '{"decision":"silent","text":""}'
        elif turn == "fixture silent":
            reply = '{"decision":"silent","text":""}'
        elif turn == "fixture invalid":
            reply = '{"decision":"invalid","text":""}'
        elif turn == "fixture material question":
            assert any("fixture shared notes" in item["content"] for item in request["messages"])
            reply = "fixture material answer"
        elif turn == "fixture whole image question":
            image = next(part["image_url"]["url"] for item in request["messages"]
                         if isinstance(item["content"], list) for part in item["content"] if part["type"] == "image_url")
            assert base64.b64decode(image.removeprefix("data:image/png;base64,")) == Path("art/face0.png").read_bytes()
            assert identity["botId"] == "vision-role"
            reply = "fixture image answer"
        elif turn == "fixture write unconfirmed":
            reply = json.dumps({"decision": "reply", "text": "confirmed delivery " + identity["botId"]})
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
            inject = key in self.server.fail_once or self.path in self.server.held_receipts
            lose_response = key in self.server.lose_once
            self.server.fail_once.discard(key)
            self.server.lose_once.discard(key)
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
        if self.command != "GET" and key[1].startswith("/api/groups"):
            with self.server.lock:
                is_file = self.headers.get("Content-Type") == "application/octet-stream"
                logged = {"size": len(body)} if body and is_file else json.loads(body) if body else None
                self.server.writes.append((self.command, key[1], status, logged))
            print("GTK group request", self.command, key[1], status, logged if is_file else body, flush=True)
        if lose_response:
            assert not inject and status in (200, 201), (key, status, data)
            with self.server.lock:
                self.server.dropped.append((key[1], status, json.loads(body)))
            self.close_connection = True
            self.connection.shutdown(socket.SHUT_RDWR)
            return
        if self.command == "GET" and "/messages/" in key[1] and status == 200:
            with self.server.lock:
                self.server.receipts.append((key[1], json.loads(data)))
        self.send_response(status)
        if content_type:
            self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)
        if inject or self.path in ("/api/auth/login", "/api/auth/me"):
            print(f"GTK relay {self.command} {self.path} {status}", flush=True)

    do_GET = do_POST = do_DELETE = forward

    def log_message(self, *args):
        pass


def xd(*args):
    subprocess.run(["xdotool", *map(str, args)], check=True, timeout=4)


with tempfile.TemporaryDirectory() as directory, ThreadingHTTPServer(("127.0.0.1", 0), Model) as upstream:
    root = Path(directory)
    upstream.lock = threading.Lock()
    upstream.calls = Counter()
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
        "ABU_MODEL_CATALOG": '[{"id":"fixturevision","name":"视觉模型","model":"fixture-vision","vision":true}]',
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
        relay.lose_once = set()
        relay.held_receipts = set()
        relay.dropped = []
        relay.receipts = []
        threading.Thread(target=relay.serve_forever, daemon=True).start()

        near_limit = "fixture " + ("bounded wrap " * 90).strip()
        probe = Viewport(directory, markers="fixture|BEGIN-LONG|END-LONG|xxxEND-LONG|汉汉汉END-LONG|" + near_limit)
        app = subprocess.Popen([sys.argv[1], "--private-window"], env={**os.environ, **probe.env})
        window = wait_for_window(app)

        def wait(check):
            deadline = time.monotonic() + 12
            while not check():
                assert app.poll() is None
                assert time.monotonic() < deadline, [(r[0], r[-1]) for r in probe.read(app) if len(r) == 11]
                time.sleep(.08)

        def click(kind, caption=None, scroll=False, beside=None, pane=False):
            rows = []

            def ready():
                snapshot = [r for r in probe.read(app) if len(r) == 11]
                candidates = [r for r in snapshot if r[0] == kind and
                              (caption is None or r[-1] == caption)]
                if pane:
                    candidates = [r for r in candidates if int(r[1]) >= 270]
                if beside is not None:
                    names = [r for r in snapshot if r[0] == "label" and r[-1] == beside]
                    if len(names) != 1:
                        return False
                    y = int(names[0][2]) + int(names[0][4]) // 2
                    candidates = [r for r in candidates if int(r[2]) <= y < int(r[2]) + int(r[4])]
                rows[:] = [r for r in candidates if r[9] == "1" and int(r[7]) > 8 and r[4] == r[8]]
                if len(rows) == 1:
                    return True
                if scroll:
                    areas = [r for r in snapshot if r[0] == "scroll" and int(r[1]) > 0 and int(r[7]) > 30 and int(r[8]) > 32]
                    if areas:
                        area = max(areas, key=lambda r: int(r[7]) * int(r[8]))
                        direction = 4 if candidates and int(candidates[0][2]) < int(area[6]) + 4 else 5
                        xd("mousemove", "--window", window, *probe.point(area), "click", "--repeat", 4, "--delay", 15, direction)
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
        last_visible = next(m["seq"] for m in api(path, bob)["messages"] if m["text"] == "fixture silent")

        def advanced_visible_cursor():
            with relay.lock:
                return any(read.startswith(f"{path}?page=after&after={last_visible}&generation=") for read in relay.reads)

        wait(advanced_visible_cursor)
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

        click("button", "返回")
        click("button", room["title"])
        wait(lambda: probe.controls(app, "button", "用原标识重试"))
        click("button", "放弃重试")
        click("button", "取消")
        wait(lambda: probe.controls(app, "button", "用原标识重试"))
        with relay.lock:
            original_id = next(body["id"] for method, target, code, body in relay.writes
                               if (method, target, code) == ("POST", path + "/messages", 503))
            send_path = path + "/messages"
            receipt_path = send_path + "/" + original_id
            payload = {"id": original_id, "text": "fixture write unconfirmed"}
            relay.held_receipts.add(receipt_path)
            relay.lose_once.add(("POST", send_path))

        def dropped(status):
            with relay.lock:
                return (send_path, status, payload) in relay.dropped

        def model_calls():
            with upstream.lock:
                return {bot: count for (turn, bot), count in upstream.calls.items() if turn == payload["text"]}

        click("button", "用原标识重试")
        wait(lambda: dropped(201))
        wait(lambda: probe.controls(app, "button", "用原标识重试"))
        wait(lambda: model_calls() == {"abu": 1, "same-role": 1})
        wait(lambda: {line["text"] for line in api(path, alice)["messages"]} >=
             {"confirmed delivery abu", "confirmed delivery same-role"})
        with relay.lock:
            relay.lose_once.add(("POST", send_path))
        click("button", "用原标识重试")
        wait(lambda: dropped(200))
        with relay.lock:
            relay.held_receipts.remove(receipt_path)
        wait(lambda: probe.controls(app, "button", "发送") and
             not probe.controls(app, "button", "用原标识重试"))
        with relay.lock:
            assert any(target == receipt_path and data["id"] == payload["id"] and
                       data["text"] == payload["text"] and not data.get("revised")
                       for target, data in relay.receipts)
        assert sum(line["text"] == payload["text"] for line in api(path, alice)["messages"]) == 1
        assert model_calls() == {"abu": 1, "same-role": 1}
        print("GTK: committed 201 and duplicate 200 both dropped, original ID subsequently verified", flush=True)
        with relay.lock:
            relay.fail_once.add(("POST", path + "/messages"))
        fill("edit", None, "fixture kept draft")
        click("button", "发送")
        wait(lambda: probe.controls(app, "button", "用原标识重试"))
        click("button", "放弃重试")
        click("button", "确认")
        wait(lambda: probe.controls(app, "button", "发送") and
             not probe.controls(app, "button", "用原标识重试"))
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
        # End-to-end latest, backwards paging, and an actual cross-session read receipt.
        invite_path = group_path(invite)
        api_delete = Request(base + invite_path + "/bots/abu", method="DELETE",
                             headers={"Authorization": "Bearer " + bob})
        with urlopen(api_delete, timeout=5) as response:
            assert response.status == 200
        click("button", "返回")
        click("button", "返回")
        xd("windowsize", window, 1120, 740)
        for number in range(1, 55):
            api(invite_path + "/messages", bob, {"id": f"remote-{number}", "text": f"fixture remote {number}"})
        wait(lambda: label_exists("54 条未读") and label_exists("bob · fixture remote 54"))
        capture("conversation-list-1120x740")
        click("button", "Invite middle")
        wait(lambda: label_exists("fixture remote 54") and not label_exists("fixture remote 1"))
        wait(lambda: selected_room("Invite middle").get("unread", 0) == 0)
        wait(lambda: not label_exists("54 条未读"))
        click("button", "更早消息", scroll=True)
        wait(lambda: label_exists("fixture remote 1"))
        api(invite_path + "/messages", bob, {"id": "remote-55", "text": "fixture remote 55"})
        wait(lambda: selected_room("Invite middle").get("unread") == 1)
        assert not label_exists("fixture remote 55")
        click("button", "最新消息")
        wait(lambda: probe.controls(app, "label", "fixture remote 55"))
        capture("latest-1120x740")
        wait(lambda: selected_room("Invite middle").get("unread", 0) == 0)

        def rejected(text):
            with relay.lock:
                relay.fail_once.add(("POST", invite_path + "/messages"))
            click("button", "发送")
            wait(lambda: sent("POST", invite_path + "/messages", 503, text=text))
            wait(lambda: probe.controls(app, "button", "用原标识重试"))

        def marker_visible(marker):
            return any(len(row) == 8 and row[:3] == ["text", marker, "1"] and row[6] == "0"
                       for row in probe.read(app))

        def scroll_to_marker(marker, direction, point):
            def visible():
                if marker_visible(marker):
                    return True
                xd("mousemove", "--window", window, *point, "click", "--repeat", 16, "--delay", 12, direction)
                return False

            wait(visible)

        unbroken = "BEGIN-LONG" + "x" * 1182 + "END-LONG"
        chinese = "BEGIN-LONG\n" + ("汉" * 37 + "\n") * 31 + "汉" * 3 + "END-LONG"
        assert (len(near_limit), len(unbroken), len(chinese)) == (1177, 1200, 1200)

        gtk = ctypes.CDLL("libgtk-4.so.1")
        gtk.gtk_init()
        gtk.gdk_display_get_default.restype = ctypes.c_void_p
        gtk.gdk_display_get_clipboard.argtypes = (ctypes.c_void_p,)
        gtk.gdk_display_get_clipboard.restype = ctypes.c_void_p
        gtk.gdk_clipboard_set_text.argtypes = (ctypes.c_void_p, ctypes.c_char_p)
        gtk.g_main_context_iteration.argtypes = (ctypes.c_void_p, ctypes.c_int)
        clipboard = gtk.gdk_display_get_clipboard(gtk.gdk_display_get_default())
        assert clipboard

        def paste(text, marker):
            gtk.gdk_clipboard_set_text(clipboard, text.encode())
            click("edit")
            xd("key", "--clearmodifiers", "ctrl+a", "ctrl+v")

            def inserted():
                while gtk.g_main_context_iteration(None, 0):
                    pass
                return any(len(row) == 8 and row[0] == "text" and row[1] == marker and row[6] == "1"
                           for row in probe.read(app))

            wait(inserted)

        for name, text, start, end in (
            ("wrap-1177", near_limit, "fixture", None),
            ("single-line-1200", unbroken, "BEGIN-LONG", "END-LONG"),
            ("chinese-multiline-1200", chinese, "BEGIN-LONG", "END-LONG"),
        ):
            payload_marker = {
                "single-line-1200": "xxxEND-LONG",
                "chinese-multiline-1200": "汉汉汉END-LONG",
            }.get(name, text)
            paste(text, payload_marker)
            rejected(text)
            for width, height in ((420, 480), (1120, 740)):
                xd("windowsize", window, width, height)
                views = []

                def document_ready():
                    views[:] = [row for row in probe.controls(app, "view")
                                if row[3] == row[7] and row[4] == row[8] and (int(row[3]) > 420) == (width > 420)]
                    return len(views) == 1

                wait(document_ready)
                point = probe.point(views[0])
                if end:
                    scroll_to_marker(end, 5, point)
                scroll_to_marker(start, 4, point)
                if name == "single-line-1200" and width == 420:
                    with relay.lock:
                        reads_before = len(relay.reads)
                    click("button", "刷新")

                    def refreshed():
                        with relay.lock:
                            return len(relay.reads) > reads_before

                    wait(refreshed)
                    probe.ready(app, "button", "刷新")
                    assert marker_visible(start)
                capture(f"pending-{name}-{width}x{height}-start")
                for action in ("用原标识重试", "放弃重试"):
                    row = probe.ready(app, "button", action)
                    assert row[4] == row[8], row
                if end:
                    scroll_to_marker(end, 5, point)
                capture(f"pending-{name}-{width}x{height}")
                click("button", "放弃重试")
                click("button", "取消")
                wait(lambda: probe.controls(app, "button", "用原标识重试"))
            click("button", "放弃重试")
            click("button", "确认")
            wait(lambda: probe.controls(app, "edit"))
            with relay.lock:
                previous_count = len(relay.writes)
            rejected(text)
            with relay.lock:
                assert any(write[:3] == ("POST", invite_path + "/messages", 503) and write[3]["text"] == text
                           for write in relay.writes[previous_count:]), relay.writes[previous_count:]
            click("button", "放弃重试")
            click("button", "确认")
            wait(lambda: probe.controls(app, "edit"))
        assert model_calls() == {"abu": 1, "same-role": 1}
        print("GTK long pending: exact restored payload at both widths, cancel retained pending, start/end reachable", flush=True)
        click("button", "返回")
        feature = api("/api/groups", alice, {"title": "Stage two", "botId": "abu"})
        target = api("/api/groups", alice, {"title": "Forward target", "botId": "abu"})
        feature_path = group_path(feature)
        click("button", "群聊与邀请")
        click("button", "Stage two", scroll=True, pane=True)
        click("button", "群设置", scroll=True)
        click("button", "开启免打扰")
        wait(lambda: api(feature_path, alice)["muted"])
        click("button", "群设置", scroll=True)
        click("button", "暂停 AI")
        wait(lambda: api(feature_path, alice)["mode"] == "paused")
        click("button", "群设置", scroll=True)
        capture("group-mode-and-mute-1120x740")
        click("button", "返回")
        fill("edit", None, "fixture editable")
        click("button", "发送")
        wait(lambda: label_exists("fixture editable"))
        click("button", "操作", scroll=True)
        click("button", "编辑")
        click("edit")
        xd("key", "--clearmodifiers", "ctrl+a")
        xd("type", "--clearmodifiers", "fixture revised")
        click("button", "保存编辑")
        wait(lambda: sent("POST", feature_path + "/actions", 200, op="edit", text="fixture revised") and
             label_exists("fixture revised"))
        click("button", "操作", scroll=True)
        click("button", "转发")
        click("button", "Forward target", scroll=True, pane=True)
        click("button", "确认转发到 Forward target", scroll=True)
        wait(lambda: sent("POST", feature_path + "/actions", 201, op="forward", destination=target["id"]))
        assert next(line for line in api(group_path(target), alice)["messages"]
                    if line["text"] == "fixture revised")["forwardedBy"] == "alice"
        click("button", "操作", scroll=True)
        click("button", "撤回")
        click("button", "确认撤回")
        wait(lambda: sent("POST", feature_path + "/actions", 200, op="withdraw") and label_exists("消息已撤回"))
        def publish_attachment(upload_id, name, raw):
            upload = Request(base + feature_path + f"/attachments/{upload_id}?name={name}", method="POST",
                             data=raw, headers={"Authorization": "Bearer " + alice})
            with urlopen(upload, timeout=5) as response:
                assert response.status == 201
                attachment = json.load(response)
            api(feature_path + "/messages", alice, {"id": "publish-" + upload_id, "attachment": upload_id, "text": ""})
            return attachment

        notes = publish_attachment("ui-file", "notes.txt", b"fixture shared notes")
        wait(lambda: probe.controls(app, "label", "alice · notes.txt"))
        click("button", "notes.txt", scroll=True)
        wait(lambda: probe.controls(app, "button", "保存文件"))
        capture("group-file-preview-1120x740")
        click("button", "关闭预览")
        with upstream.lock:
            assert all(turn not in ("fixture editable", "fixture revised", "") for turn, _ in upstream.calls)
        click("button", "群设置")
        click("button", "仅点名")
        wait(lambda: api(feature_path, alice)["mode"] == "mentions")

        def confirm_question(filename, attachment_button, question, bot_id, bot, target_model, scope, answer, size):
            width, height = size.rsplit("-", 1)[1].split("x")

            def final_ready():
                snapshot = [r for r in probe.read(app) if len(r) == 11 and int(r[7]) > 5 and r[4] == r[8]]
                expected = {"确认问答", "材料 · " + filename, scope, "BOT · " + bot,
                            "模型 · " + target_model, "可能产生模型费用。"}
                visible = {r[-1] for r in snapshot if r[0] == "label"}
                buttons = {r[-1] for r in snapshot if r[0] == "button" and r[9] == "1"}
                sized = any(r[:5] == ["scroll", "0", "0", width, height] for r in snapshot)
                return sized and expected <= visible and {"取消", "确认"} <= buttons

            click("button", attachment_button, scroll=True)
            click("button", "用此材料问答", scroll=True)
            fill("edit", None, question)
            for action in ("取消", "确认"):
                click("button", "文档问答")
                wait(lambda: probe.controls(app, "label", scope))
                click("button", bot + " · " + target_model)
                wait(final_ready)
                if action == "取消":
                    capture("group-question-" + size)
                click("button", action)
                if action == "取消":
                    with upstream.lock:
                        assert upstream.calls[question, bot_id] == 0
                    assert not sent("POST", feature_path + "/messages", 201, text=question)
            wait(lambda: label_exists(answer))
            with upstream.lock:
                assert upstream.calls[question, bot_id] == 1

        confirm_question("notes.txt", "notes.txt", "fixture material question", "abu", "阿布", "fixture-model",
                         f"{notes['promptBytes']} 字节解析正文", "fixture material answer", "text-1120x740")
        api("/api/bots", alice, {"id": "vision-role", "name": "图片助手", "instructions": "",
                                 "avatar": "leaf", "modelId": "fixturevision"})
        api(feature_path + "/bots", alice, {"botId": "vision-role"})
        name = "fixture-image-" + "x" * 95 + "-end.png"
        publish_attachment("ui-image", name, Path("art/face0.png").read_bytes())
        xd("windowsize", window, 420, 480)
        confirm_question(name, name[:28] + "…", "fixture whole image question", "vision-role", "图片助手", "视觉模型",
                         "整张图片", "fixture image answer", "image-420x480")
        print("GTK stage two: mute, pause, edit, forward confirmation, retract, attachment and explicit model question", flush=True)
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
