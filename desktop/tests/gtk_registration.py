"""Exercise the first-run forms using native GTK controls and a loopback household."""
import os
import subprocess
import sys
import tempfile
import threading
import time
from http.server import ThreadingHTTPServer

import fixture
from gtk_window import Viewport, wait_for_window


respond = threading.Event()
pending = threading.Event()


class Household(fixture.Api):
    def reply(self, value, status=200):
        if self.path == "/api/auth/register" and status == 201:
            pending.set()
            assert respond.wait(5)
        super().reply(value, status)


def xd(*args, data=None):
    subprocess.run(["xdotool", *map(str, args)], input=data, timeout=3, check=True)


with tempfile.TemporaryDirectory() as directory, ThreadingHTTPServer(("127.0.0.1", 0), Household) as server:
    worker = threading.Thread(target=server.serve_forever, daemon=True)
    worker.start()
    probe = Viewport(directory)
    app = subprocess.Popen([sys.argv[1], "--private-window"], env=dict(os.environ, **probe.env))

    def tap(label):
        xd("mousemove", *probe.find(app, "button", label), "click", 1)

    def fill(index, value):
        row = probe.controls(app, "entry")[index]
        xd("mousemove", *probe.point(row), "click", 1, "key", "ctrl+a")
        xd("type", "--clearmodifiers", "--file", "-", data=value.encode())

    def credentials(*expected):
        assert [row[1:] for row in probe.read(app) if row[0] == "credential"] == [list(row) for row in expected]

    def narrow_login():
        entries = probe.controls(app, "entry")
        return len(entries) == 3 and all(probe.point(row)[0] < 420 for row in entries)

    def until(check):
        deadline = time.monotonic() + 4
        while not check():
            assert app.poll() is None
            assert time.monotonic() < deadline, (fixture.calls, [row[-1] for row in probe.controls(app, "label")])
            time.sleep(.05)

    password = "家庭账号密码"
    invite = "家庭邀请码"
    try:
        window = wait_for_window(app)
        xd("windowfocus", window, "windowsize", window, 420, 480)
        until(narrow_login)
        fill(0, f"http://127.0.0.1:{server.server_port}")
        fill(1, "new-member")
        fill(2, " test-only ")
        credentials((password, "1", "0"))
        tap("注册")
        credentials((password, "1", "1"), (invite, "1", "1"))
        fill(2, " test-only ")
        fill(3, "i" * 257)
        credentials((password, "1", "0"), (invite, "1", "0"))
        tap("返回登录")
        credentials((password, "1", "1"))
        assert not fixture.calls
        tap("注册")
        fill(2, " test-only ")
        fill(3, "wrong-invite")
        xd("key", "Return")
        until(lambda: probe.controls(app, "label", "邀请码无效，请向家庭管理员确认"))
        credentials((password, "1", "1"), (invite, "1", "1"))
        fill(2, " test-only ")
        fill(3, "i" * 257)
        tap("注册并进入")
        assert pending.wait(3)
        for label in ["返回登录", "注册并进入", "服务器与选项"]:
            buttons = probe.controls(app, "button", label)
            assert len(buttons) == 1, label
            button = buttons[0]
            assert button[9] == "0" and button[3:5] == button[7:9], button
        xd("key", "Return", "Escape", "ctrl+comma")
        assert fixture.registrations == ["new-member", "new-member"]
        respond.set()
        until(lambda: ("new-member", "abu", "default") in fixture.pages)
        until(lambda: probe.controls(app, "edit"))
        assert not probe.controls(app, "entry")
        assert ("GET", "/api/auth/me") in fixture.calls
        assert ("POST", "/api/auth/login") not in fixture.calls
        print("GTK 420px: masked and cleared credentials, rejected invite, locked submission, verified chat")
    finally:
        respond.set()
        app.terminate()
        app.wait(4)
        server.shutdown()
        worker.join(2)
