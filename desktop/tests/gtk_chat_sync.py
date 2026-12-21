"""Run via tests/household.go in an isolated Xvfb, with an abuLoopback build."""
import json
import subprocess
import sys
import time
import urllib.request
from urllib.parse import urlsplit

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


def field(x, y, value):
    xd("mousemove", x, y, "click", 1)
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
app = subprocess.Popen([binary])
try:
    time.sleep(1)
    window = xd("search", "--onlyvisible", "--name", "Abu").splitlines()[0]
    xd("windowfocus", window)
    field(467, 263, url)
    field(451, 342, "family")
    field(452, 418, "test-only")
    xd("mousemove", 600, 505, "click", 1)
    time.sleep(2)
    field(463, 633, "local draft")
    xd("mousemove", 85, 184, "click", 1)
    wait_for(lambda: not unread("leaf"))
    field(463, 633, "other role draft")
    time.sleep(.6)
    api("bots/leaf", method="DELETE")
    time.sleep(2)
    xd("mousemove", 463, 633, "click", 1)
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
    xd("mousemove", 987, 25, "click", 1)
    time.sleep(.5)
    api("chat/messages", {"id": "covered", "content": "Behind the history panel"})
    time.sleep(2)
    assert unread() == {"work", "default"}
    xd("mousemove", 954, 81, "click", 1)
    time.sleep(.4)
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
    xd("mousemove", 692, 405, "click", "--repeat", 14, "--delay", 60, 4)
    time.sleep(.6)
    api("chat/messages", {"id": "offscreen", "content": "Below viewport"})
    time.sleep(2)
    assert unread() == {"work", "default"}
    xd("mousemove", 692, 405, "click", "--repeat", 22, "--delay", 60, 5)
    wait_for(lambda: unread() == {"work"})
    print("GTK: scrolled-away history kept unread until tail became visible", flush=True)
finally:
    app.terminate()
    app.wait(timeout=4)
