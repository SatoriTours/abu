"""Run in a private Xvfb. Check interaction, not just the SSE response."""
import os
import subprocess as sp
import tempfile
import sys
import threading
import time

import fixture
from gtk_window import Viewport, login, wait_for_window


def xd(*args):
    return sp.check_output(["xdotool", *map(str, args)], timeout=3, text=True).strip()


def click(x, y):
    xd("mousemove", "--window", window, x, y, "click", 1)
    time.sleep(.25)


def type_at(x, y, value):
    click(x, y)
    xd("type", "--delay", 15, "--", value)
    time.sleep(.15)


def drag():
    def pointer():
        position = dict(line.split("=") for line in xd("getmouselocation", "--shell").splitlines())
        return int(position["X"]), int(position["Y"])

    timeline = probe.ready(app, "scroll", "chat")
    x, y = probe.point(timeline)
    x += int(timeline[7]) // 4  # Leave the synthetic source window clear of the landing point.
    xd("mousemove", "--window", window, *probe.pixels(x, y))
    dest_x, dest_y = pointer()
    source = sp.Popen([sys.argv[2]])
    try:
        origin = wait_for_window(source, "Abu test drag")
        xd("windowmove", origin, 20, 60)
        size = dict(line.split("=") for line in xd("getwindowgeometry", "--shell", origin).splitlines())
        xd("mousemove", "--window", origin, int(size["WIDTH"]) // 2, int(size["HEIGHT"]) // 2)
        start_x, start_y = pointer()
        xd("mousedown", 1)
        for i in range(1, 21):
            xd("mousemove", start_x + (dest_x - start_x) * i // 20, start_y + (dest_y - start_y) * i // 20)
            time.sleep(.04)
        time.sleep(.35)
        xd("mouseup", 1)
        time.sleep(.55)
    finally:
        source.terminate()
        source.wait(timeout=3)
    xd("windowfocus", window)


def sent(n):
    time.sleep(1)
    assert app.poll() is None
    for path in ["messages", "replies/stream"]:
        assert fixture.calls.count(("POST", "/api/chat/" + path)) == n, fixture.calls
    assert len(rows) == 2+n and rows[-1]["replyStatus"] == "completed"


fixture.sessions["daily", "abu"] = [dict(id="default", botId="abu", title="露营",
    createdAt=fixture.now, updatedAt=fixture.now, modelSource="selected", modelId="pro")]
rows = fixture.pages["daily", "abu", "default"] = [
    dict(id=str(i), botId="abu", sessionId="default", content="历史",
         reply="第一行普通文本。\n"*6, replyStatus="completed", createdAt=fixture.now)
    for i in range(2)]
def target(label):
    return probe.pixels(*probe.point(probe.ready(app, "button", label)))


def draft(value):
    type_at(*probe.pixels(*probe.point(probe.ready(app, "edit"))), value)


with tempfile.TemporaryDirectory(prefix="abu-gtk-image-") as directory, fixture.serve() as server:
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    probe = Viewport(directory)
    app = sp.Popen([sys.argv[1]], env=dict(os.environ, **probe.env))
    try:
        window = wait_for_window(app)
        xd("windowfocus", window)
        login(probe, app, window, "http://127.0.0.1:%d" % server.server_port, "daily")
        probe.ready(app, "edit")
        xd("windowsize", window, 420, 610)
        time.sleep(.55)
        draft("material-test")
        drag()
        click(*target("附加到草稿"))
        click(*target("发送"))
        sent(0)
        xd("key", "Escape")
        sent(0)
        click(*target("发送"))
        sent(0)
        click(*target("确认发送材料与消息"))
        sent(1)
        assert rows[-1]["materialName"] == "face0.png"
        click(*probe.pixels(*probe.point(probe.controls(app, "button", "引用")[-1])))
        draft("next")
        xd("key", "Return")
        sent(2)
        assert rows[-1].get("quoteId") == rows[-2]["id"], "new reply actions not visible"
        print("GTK: confirmed image tail and quote OK", flush=True)
        draft("drawer-probe")
        send = target("发送")
        click(*target("Abu · 菜单"))
        click(*send)  # Real send position: modal scrim consumes this click.
        sent(2)
        click(*send)
        sent(3)
        assert rows[-1]["content"] == "drawer-probe"
        print("GTK: narrow overlay consumes the first click, preserves draft OK", flush=True)
    finally:
        app.terminate()
        app.wait(timeout=3)
        server.shutdown()
        thread.join(timeout=3)
