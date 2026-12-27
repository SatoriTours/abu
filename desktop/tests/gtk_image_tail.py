"""Run in a private Xvfb. Check interaction, not just the SSE response."""
import os
import subprocess as sp
import tempfile
import sys
import threading
import time

import fixture
from gtk_window import Viewport, wait_for_window


def xd(*args):
    return sp.check_output(["xdotool", *map(str, args)], timeout=3, text=True).strip()


def click(x, y):
    xd("mousemove", x, y, "click", 1)
    time.sleep(.25)


def type_at(x, y, value):
    click(x, y)
    xd("type", "--delay", 15, "--", value)
    time.sleep(.15)


def drag():
    source = sp.Popen([sys.argv[2]])
    try:
        xd("windowmove", wait_for_window(source, "Abu test drag"), 20, 60)
        xd("mousemove", 100, 118, "mousedown", 1)
        for i in range(20):
            xd("mousemove", 100 + i*11, 118 + i*11)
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
    return probe.find(app, "button", label)


def draft(value):
    editor, = probe.controls(app, "edit")
    type_at(*probe.point(editor), value)


with tempfile.TemporaryDirectory(prefix="abu-gtk-image-") as directory, fixture.serve() as server:
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    probe = Viewport(directory)
    app = sp.Popen([sys.argv[1]], env=dict(os.environ, **probe.env))
    try:
        window = wait_for_window(app)
        xd("windowfocus", window)
        type_at(467, 263, "http://127.0.0.1:%d" % server.server_port)
        type_at(451, 342, "daily")
        type_at(452, 418, "test-only")
        click(600, 505)
        time.sleep(.8)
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
        click(*probe.point(probe.controls(app, "button", "引用")[-1]))
        draft("next")
        xd("key", "Return")
        sent(2)
        assert rows[-1].get("quoteId") == rows[-2]["id"], "new reply actions not visible"
        print("GTK: confirmed image tail and quote OK", flush=True)
        draft("drawer-probe")
        send = target("发送")
        click(29, 26)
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
