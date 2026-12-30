"""Drive desktop task/room notifications with an isolated D-Bus service."""
import os
import subprocess as sp
import sys
import tempfile
import threading
import time
from http.server import ThreadingHTTPServer
from urllib.parse import urlsplit

import fixture
from gtk_window import Viewport, login, wait_for_window

room = dict(id="notice-room", title="Fixture group", owner="alice")
latest = dict(seq=3, kind="human", author="alice", text="fixture group message", at=fixture.now)
state = dict(notify=0, unread=0, mention=0, muted=False)
checks = 0
room_reads = 0


class Api(fixture.Api):
    def handle_api(self):
        global checks, room_reads
        path = urlsplit(self.path).path
        if path == "/api/tasks":
            return self.reply(dict(tasks=[], modelConfigured=True, storageAvailable=True))
        if path == "/api/groups":
            checks += 1
            return self.reply(dict(groups=[{**room, **state, "latest": latest}], invitations=[]))
        if path == "/api/groups/notice-room":
            room_reads += 1
            return self.reply(dict(**room, **state, members=["alice", "family"], bots=[], invitations=[],
                                   messages=[latest], cursor=3, generation="", more=False, changes=0, mode="paused"))
        return super().handle_api()


def xd(*args):
    sp.run(["xdotool", *map(str, args)], check=True, timeout=4)


def wait(condition, duration=12):
    deadline = time.monotonic() + duration
    while not condition():
        assert time.monotonic() < deadline, (checks, room_reads)
        time.sleep(.1)


with tempfile.TemporaryDirectory(prefix="abu-gtk-group-notices-") as directory,         ThreadingHTTPServer(("127.0.0.1", 0), Api) as http:
    thread = threading.Thread(target=http.serve_forever, daemon=True)
    thread.start()
    probe = Viewport(directory)
    path = os.path.join(directory, "notices")
    with open(path, "w") as notice_log:
        bus = sp.Popen([sys.argv[2]], stdout=notice_log)
        app = sp.Popen([sys.argv[1], "--private-window"], env=dict(os.environ, **probe.env))
        try:
            def notices():
                with open(path) as log:
                    return log.read().splitlines()

            window = wait_for_window(app)
            xd("windowfocus", window)
            login(probe, app.pid, window, f"http://127.0.0.1:{http.server_port}", "family")
            wait(lambda: ("family", "abu", "default") in fixture.pages)
            wait(lambda: probe.controls(app, "button", "更多"))
            probe.click(app.pid, window, "button", "设置")
            probe.click(app.pid, window, "button", "开启系统通知")
            wait(lambda: checks > 0)
            probe.click(app.pid, window, "button", "隐藏到托盘")
            state.update(notify=3, unread=1, mention=3)
            wait(lambda: "private group mention" in notices())
            previous = checks
            wait(lambda: checks >= previous + 2)
            assert notices().count("private group mention") == 1
            assert room_reads == 0
            def click_notice():
                sp.run(["gdbus", "call", "--session", "--dest", "org.freedesktop.Notifications", "--object-path",
                        "/org/freedesktop/Notifications", "--method", "org.freedesktop.Notifications.FixtureClick"],
                       check=True, timeout=4)

            state.update(notify=0, mention=0, muted=True)
            wait(lambda: "closed" in notices())
            click_notice()
            assert room_reads == 0
            state.update(notify=4, unread=2, mention=0, muted=False)
            wait(lambda: "private group notice" in notices())
            click_notice()
            wait(lambda: room_reads > 0)
            wait(lambda: probe.controls(app, "label", latest["text"]))
            assert bus.poll() is None and app.poll() is None
            print("GTK isolated D-Bus: background mention, deduplicated, mute removed notification, verified room route")
        finally:
            if app.poll() is None:
                app.terminate()
                app.wait(5)
            if bus.poll() is None:
                bus.terminate()
                bus.wait(5)
            http.shutdown()
            thread.join(3)
