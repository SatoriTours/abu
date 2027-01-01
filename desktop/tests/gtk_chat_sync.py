"""Run via tests/household.go in an isolated Xvfb, with an abuLoopback build."""
import json
import os
import subprocess
import sys
import tempfile
import time
import urllib.request
from urllib.parse import urlsplit

from gtk_window import Viewport, login, wait_for_window

binary, url = sys.argv[1:]
assert urlsplit(url).hostname == "127.0.0.1"
token = ""


def api(path, body=None, method=None):
    req = urllib.request.Request(url + "/api/" + path, method=method)
    if token:
        req.add_header("Authorization", "Bearer " + token)
    if body is not None:
        req.add_header("Content-Type", "application/json")
        req.data = json.dumps(body).encode()
    with urllib.request.urlopen(req, timeout=3) as response:
        return json.load(response)


def xd(*args):
    return subprocess.check_output(["xdotool", *map(str, args)], timeout=3, text=True).strip()


def draft(value):
    probe.click(app, window, "edit")
    xd("key", "ctrl+a", "type", "--delay", 9, value)


def unread(bot="abu"):
    return {s["sessionId"] for s in api("chat/sync?botId=" + bot)["sessions"] if s["unread"]}


def wait_for(condition):
    deadline = time.monotonic() + 7
    while not condition():
        assert app.poll() is None and time.monotonic() < deadline, "no confirmation: " + str(unread())
        time.sleep(.2)


token = api("auth/login", {"username": "family", "password": "test-only"})["token"]
api("bots", {"id": "leaf", "name": "Leaf", "avatar": "leaf", "instructions": ""})
api("chat/messages", {"botId": "leaf", "id": "probe", "content": "Leaf only"})
assert unread("leaf") == {"default"}
directory = tempfile.TemporaryDirectory(prefix="abu-gtk-sync-")
probe = Viewport(directory.name, modals=True)
app = subprocess.Popen([binary], env=dict(os.environ, **probe.env))
try:
    window = wait_for_window(app)
    xd("windowfocus", window)
    login(probe, app, window, url, "family")
    draft("local draft")
    probe.click(app, window, "button", "Leaf")
    wait_for(lambda: not unread("leaf"))
    draft("other role draft")
    time.sleep(.6)
    api("bots/leaf", method="DELETE")
    wait_for(lambda: not probe.controls(app, "button", "Leaf"))
    probe.click(app, window, "edit")
    api("chat/sessions", {"id": "work", "title": "Other chat"})
    api("chat/messages", {"sessionId": "work", "id": "one", "content": "do not read"})
    api("chat/messages", {"id": "two", "content": "Hello from mobile"})
    api("chat/replies", {"messageId": "two"})
    wait_for(lambda: unread() == {"work"})
    print("GTK: visible reply read, unopened chat still unread", flush=True)
    xd("key", "Return")
    wait_for(lambda: api("chat/messages")["messages"][-1]["content"] == "local draft")
    wait_for(lambda: unread() == {"work"})
    print("GTK: role deletion returned to abu; own draft and composer focus survived sync", flush=True)
    probe.click(app, window, "button", "● 未读")
    probe.click(app, window, "entry", "筛选历史记录", modal=True)
    xd("type", "--delay", 15, " other ")
    probe.ready(app, "button", "● 未读 · Other chat", modal=True)
    api("chat/messages", {"id": "covered", "content": "Behind the history panel"})
    time.sleep(2)
    assert unread() == {"work", "default"}
    assert not probe.controls(app, "label", "当前对话", modal=True)
    probe.click(app, window, "button", "清除筛选词", modal=True)
    probe.ready(app, "button", "● 未读 · 默认对话", modal=True)
    probe.ready(app, "button", "● 未读 · Other chat", modal=True)
    probe.click(app, window, "button", "关闭", modal=True)
    xd("windowfocus", window)  # Xvfb has no window manager to restore focus.
    wait_for(lambda: unread() == {"work"})
    xd("windowunmap", window)
    time.sleep(.6)
    api("chat/messages", {"id": "hidden", "content": "While app is hidden"})
    time.sleep(2)
    assert unread() == {"work", "default"}
    xd("windowmap", window)
    xd("windowfocus", window)
    wait_for(lambda: unread() == {"work"})
    print("GTK: covered and hidden chat only confirmed on return", flush=True)
    for i in range(10):
        api("chat/messages", {"id": "remote" + str(i), "content": "Remote turn " + str(i)})
    wait_for(lambda: unread() == {"work"})
    scroll = probe.ready(app, "scroll", "chat")
    xd("mousemove", "--window", window, *probe.pixels(*probe.point(scroll)), "click", "--repeat", 14, "--delay", 60, 4)
    time.sleep(.6)
    api("chat/messages", {"id": "offscreen", "content": "Below viewport"})
    time.sleep(2)
    assert unread() == {"work", "default"}
    scroll = probe.ready(app, "scroll", "chat")
    xd("mousemove", "--window", window, *probe.pixels(*probe.point(scroll)), "click", "--repeat", 22, "--delay", 60, 5)
    wait_for(lambda: unread() == {"work"})
    print("GTK: scrolled-away history kept unread until tail became visible", flush=True)
finally:
    app.terminate()
    app.wait(timeout=4)
    directory.cleanup()
