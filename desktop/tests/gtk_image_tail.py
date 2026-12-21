"""Run in a private Xvfb. Check interaction, not just the SSE response."""
import subprocess as sp
import sys
import threading
import time

import fixture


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
        time.sleep(.7)
        xd("windowmove", xd("search", "--onlyvisible", "--name", "Abu test drag"), 20, 60)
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
with fixture.serve() as server:
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    app = sp.Popen([sys.argv[1]])
    try:
        time.sleep(1.2)
        window = xd("search", "--onlyvisible", "--name", "Abu").splitlines()[0]
        xd("windowfocus", window)
        type_at(467, 263, "http://127.0.0.1:%d" % server.server_port)
        type_at(451, 342, "daily")
        type_at(452, 418, "test-only")
        click(600, 505)
        time.sleep(.8)
        xd("windowsize", window, 420, 610)
        time.sleep(.55)
        type_at(135, 505, "material-test")
        drag()
        click(208, 312)
        click(378, 569)
        sent(0)
        xd("key", "Escape")
        sent(0)
        click(378, 569)
        sent(0)
        click(221, 366)
        sent(1)
        assert rows[-1]["materialName"] == "face0.png"
        click(116, 428)  # Quote now aligns with the answer, without an avatar gutter.
        type_at(135, 505, "next")
        xd("key", "Return")
        sent(2)
        assert rows[-1].get("quoteId") == rows[-2]["id"], "new reply actions not visible"
        print("GTK: confirmed image tail and quote OK", flush=True)
        type_at(135, 505, "drawer-probe")
        click(29, 26)
        click(375, 564)  # Real send position: modal scrim consumes this click.
        sent(2)
        click(375, 564)
        sent(3)
        assert rows[-1]["content"] == "drawer-probe"
        print("GTK: narrow overlay consumes the first click, preserves draft OK", flush=True)
    finally:
        app.terminate()
        app.wait(timeout=3)
        server.shutdown()
        thread.join(timeout=3)
