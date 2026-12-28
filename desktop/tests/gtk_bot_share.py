"""Use the native clipboard to copy a role and create a separate imported role."""
import json
import os
import subprocess
import sys
import tempfile
import threading
import time
from http.server import ThreadingHTTPServer

import fixture
from gtk_window import Viewport, wait_for_window


SOURCE = dict(id="reader", name="读书助手", avatar="leaf", instructions="请用中文摘要", modelId="", revision=1)
DEFAULT = dict(id="abu", name="阿布", avatar="abu", instructions="", revision=1)


class Api(fixture.Api):
    def handle_api(self):
        if self.path != "/api/bots":
            return super().handle_api()
        assert self.headers.get("Authorization") == "Bearer fixture-family"
        if self.command == "GET":
            return self.reply(dict(bots=self.server.roles))
        assert self.command == "POST"
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        assert set(body) == {"id", "name", "avatar", "instructions"}
        assert body["id"] not in [role["id"] for role in self.server.roles]
        assert all(body[k] == SOURCE[k] for k in ("name", "avatar", "instructions"))
        added = dict(body, revision=1)
        self.server.roles.append(added)
        return self.reply(added, 201)


def xd(*args):
    subprocess.run(["xdotool", *map(str, args)], check=True, timeout=3)


with tempfile.TemporaryDirectory() as directory, ThreadingHTTPServer(("127.0.0.1", 0), Api) as server:
    server.roles = [DEFAULT, SOURCE]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    probe = Viewport(directory)
    app = subprocess.Popen([sys.argv[1], "--private-window"], env=dict(os.environ, **probe.env))

    def wait(check):
        deadline = time.monotonic() + 5
        while not check():
            assert app.poll() is None
            assert time.monotonic() < deadline, [r[-1] for r in probe.read(app) if r[0] in ("button", "label") and int(r[8]) > 8]
            time.sleep(.05)

    def point(kind, caption=None):
        ready = []

        def enabled():
            rows = probe.controls(app, kind, caption)
            if len(rows) == 1 and rows[0][9] == "1":
                ready.append(rows[0])
                return True
            return False

        wait(enabled)
        return probe.point(ready[0])

    def click(kind, caption=None):
        xd("mousemove", "--window", window, *point(kind, caption), "click", 1)

    def fill(cue, value):
        click("entry", cue)
        xd("type", "--clearmodifiers", value)

    try:
        window = wait_for_window(app)
        xd("windowfocus", window)
        fill("https://abu.example.com", f"http://127.0.0.1:{server.server_port}")
        fill("家庭账号", "family")
        fill("家庭账号密码", "test-only")
        click("button", "登录")
        wait(lambda: ("family", "abu", "default") in fixture.pages and probe.controls(app, "edit"))
        click("button", "读书助手")
        wait(lambda: ("family", "reader", "default") in fixture.pages)
        click("button", "工作区工具")
        click("button", "角色设置")
        click("button", "分享")
        assert len(server.roles) == 2
        click("button", "复制角色")
        wait(lambda: probe.controls(app, "label", "已复制"))
        click("button", "新建角色")
        click("button", "粘贴导入")
        xd("windowsize", window, 420, 480)
        wait(lambda: probe.controls(app, "edit") and
             all(probe.point(row)[0] < 420 for row in probe.controls(app, "button")))
        click("edit")
        xd("key", "ctrl+v")
        click("button", "预览角色")
        wait(lambda: probe.controls(app, "label", "头像 leaf · 模型 服务默认"))
        assert len(server.roles) == 2
        click("button", "确认创建新角色")
        wait(lambda: len(server.roles) == 3 and
             ("family", server.roles[-1]["id"], "default") in fixture.pages)
        assert server.roles[1] == SOURCE and server.roles[-1]["id"] != SOURCE["id"]
        assert not any(path.startswith("/api/chat/replies") for _, path in fixture.calls)
        print("GTK: confirm-copy role, native clipboard paste, narrow preview, independent role ID")
    finally:
        app.terminate()
        app.wait(4)
        server.shutdown()
        thread.join(2)
