"""Run inside a fresh Xvfb at 1120x740 or larger, with an abuLoopback build."""
import os
import subprocess
import tempfile
import sys
import threading
import time

import fixture
from gtk_window import Viewport, login as submit_login, wait_for_window


def xd(*args, data=None):
    return subprocess.check_output(["xdotool", *map(str, args)], input=data, timeout=3).decode().strip()


def click(x, y):
    xd("mousemove", "--window", window, x, y, "click", 1)
    time.sleep(.12)


def enter(text):
    xd("type", "--delay", 15, "--file", "-", data=text.encode())
    time.sleep(.1)


def wait_for(condition):
    deadline = time.monotonic() + 4
    while not condition():
        assert app.poll() is None and time.monotonic() < deadline, fixture.calls
        time.sleep(.03)


def login(name):
    submit_login(probe, app, window, url, name)
    wait_for(lambda: (name, "abu", "default") in fixture.pages)
    time.sleep(.55)


def send(text):
    click(*composer())
    enter(text)
    xd("key", "Return")


quote_rows = [
    dict(id="u0", botId="abu", sessionId="default", createdAt=fixture.now,
         content="第一条很长的中文用户消息：周六想带孩子去河边露营，请帮我列一份半日行程和需要带的物品清单。",
         reply="", replyStatus=""),
    dict(id="u1", botId="abu", sessionId="default", createdAt=fixture.now,
         content="第二条很长的中文用户消息（中间这条）：把学校通知整理成时间和待办事项，并且提醒我明天下午三点开会。",
         reply="", replyStatus=""),
    dict(id="u2", botId="abu", sessionId="default", createdAt=fixture.now,
         content="第三条很长的中文用户消息：帮我规划一周的晚餐，少油少盐，周三和周五吃鱼。",
         reply="", replyStatus=""),
    dict(id="u3", botId="abu", sessionId="default", createdAt=fixture.now,
         content="这条消息已经有回复，用来核对已回复布局没有变化。",
         reply="好的，已经整理好了。\n\n- 08:30 出发\n- 10:00 到营地", replyStatus="completed"),
]

r3_rows = [
    dict(id="s1", botId="abu", sessionId="default", createdAt="2026-12-12T09:40:00Z",
         content="第一条很长的中文用户消息：周六想带孩子去河边露营，请帮我列出半日行程和需要带的物品清单。\n\n  第二段里   有连续空白　以及全角空格，还要带上防晒帽、水壶和防潮垫。",
         reply="这是原消息的回复正文，不应出现在引用摘录里。", replyStatus="completed",
         materialName="露营清单.txt"),
    dict(id="q1", botId="abu", sessionId="default", createdAt="2026-12-12T09:40:00Z",
         content="这一条引用了上面的长消息，输入台和时间线都应显示短摘。",
         quoteId="s1", quoteCreated="2026-12-12T09:40:00Z", reply="", replyStatus=""),
    dict(id="q5", botId="abu", sessionId="default", createdAt="2026-12-12T09:40:00Z",
         content="最后一条中文用户消息：帮我规划一周的晚餐，少油少盐。", reply="", replyStatus=""),
]

def tap(label):
    probe.click(app, window, "button", label)


def composer():
    return probe.pixels(*probe.point(probe.ready(app, "edit")))


def role_space(label, *, trailing):
    preview = probe.ready(app, "contact-preview", label)
    x, y = probe.point(preview)
    if trailing:
        row = probe.ready(app, "contact", label)
        x = int(row[5]) + int(row[7]) - 5
    click(*probe.pixels(x, y))


def quote(question):
    viewport = probe.ready(app, "scroll", "chat")
    prompt, = [row for row in probe.controls(app, "label", question) if int(row[1]) >= int(viewport[1])]
    bottom = int(prompt[2])+int(prompt[4])
    row = next(row for row in probe.controls(app, "button", "引用") if 0 <= int(row[2])-bottom < 60)
    assert int(row[1]) > 900, ("reply-less quote is no longer right aligned", row)
    click(*probe.pixels(*probe.point(row)))


with tempfile.TemporaryDirectory(prefix="abu-gtk-chat-") as directory, fixture.serve() as server:
    url = "http://127.0.0.1:%d" % server.server_port
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    probe = Viewport(directory, modals=True)
    app = subprocess.Popen([sys.argv[1]], env=dict(os.environ, **probe.env))
    try:
        window = wait_for_window(app)
        xd("windowfocus", window)
        login("focus")
        for label in ("群聊与邀请", "设置"):
            row = probe.ready(app, "button", label)
            assert row[4] == row[8], (label, "sidebar button clipped", row)
        xd("key", "ctrl+n")
        wait_for(lambda: len(fixture.sessions["focus", "abu"]) == 2)
        time.sleep(.55)
        n = fixture.calls.count(("POST", "/api/chat/search"))
        xd("key", "ctrl+f")
        time.sleep(.3)
        enter("missing")
        xd("key", "Return")
        wait_for(lambda: fixture.calls.count(("POST", "/api/chat/search")) > n)
        time.sleep(.3)
        xd("key", "Escape")
        time.sleep(.3)
        print("GTK: Ctrl+F typing without a click and Esc OK", flush=True)
        xd("key","ctrl+comma")
        time.sleep(.4)
        n=len(fixture.calls)
        xd("key","ctrl+k")
        time.sleep(.2)
        assert len(fixture.calls)==n
        xd("key","Escape")
        time.sleep(.35)
        xd("key","ctrl+k")
        time.sleep(.3)
        enter("0")
        xd("key","Return")
        wait_for(lambda: ("focus","star","default") in fixture.pages)
        time.sleep(.65)
        assert all(v=="GET" for v,_ in fixture.calls[n:])
        xd("key","Escape")
        time.sleep(.4)
        print("GTK: settings returns before Ctrl+K global read-only search OK",flush=True)
        send("legacy")
        wait_for(lambda: ("POST", "/api/chat/replies/stream") in fixture.calls)
        rows = next(rows for (_, bot, sid), rows in fixture.pages.items() if sid != "default" and bot=="abu")
        time.sleep(.08)
        click(*composer())
        enter("before-")
        assert rows[-1]["replyStatus"] == "running"
        wait_for(lambda: fixture.calls[-1] == ("GET", "/api/chat/messages"))
        time.sleep(.45)
        enter("after")  # No click between the two fragments.
        tap("发送")
        wait_for(lambda: len(rows) == 2)
        assert rows[-1]["content"] == "before-after", rows[-1]["content"]
        print("GTK: continued typing through unbound done + GET OK", flush=True)
        wait_for(lambda: rows[-1].get("replyStatus") == "completed")
        time.sleep(.25)
        send("stop-race")
        wait_for(lambda: len(fixture.disconnected) == 1)
        time.sleep(.25)
        click(*composer())
        xd("key","Escape","key","Escape")
        wait_for(lambda: rows[-1].get("replyStatus") == "interrupted" and
                 fixture.calls[-1] == ("GET", "/api/chat/messages"))
        time.sleep(.4)
        assert fixture.calls.count(("POST", "/api/chat/replies/cancel")) == 1
        print("GTK: stream closed before cancel=false, history interrupted OK", flush=True)
        # Switch immediately, before typing or another repaint can unlock stale controls.
        n = fixture.calls.count(("GET", "/api/chat/messages"))
        role_space("星河", trailing=True)  # Empty trailing space below the title.
        wait_for(lambda: fixture.calls.count(("GET", "/api/chat/messages")) > n and ("focus", "star", "default") in fixture.pages)
        time.sleep(.45)
        role_space("阿布", trailing=False)  # The preview activates the same role as its title.
        wait_for(lambda: fixture.calls.count(("GET", "/api/chat/messages")) >= n+2)
        time.sleep(.55)
        # Returning to Abu restores the non-default conversation. Open its
        # history on demand, visit default, then pick the original conversation.
        tap("历史")
        probe.click(app, window, "button", "默认对话", modal=True)
        wait_for(lambda: fixture.calls.count(("GET", "/api/chat/messages")) >= n+3)
        time.sleep(.55)
        tap("历史")
        original = next(item for item in fixture.sessions["focus", "abu"] if item["id"] != "default")
        probe.click(app, window, "button", "新对话 · " + original["id"][:4] + "…", modal=True)
        wait_for(lambda: fixture.calls.count(("GET", "/api/chat/messages")) >= n+4)
        time.sleep(.55)
        print("GTK: role navigation restored immediately after stop OK", flush=True)
        click(*composer())
        enter("first")
        xd("key", "shift+Return")
        enter("second")
        xd("key", "Return")
        wait_for(lambda: rows[-1].get("content") == "first\nsecond")
        wait_for(lambda: rows[-1].get("replyStatus") == "completed")
        print("GTK: Shift+Enter preserved one multi-line message OK", flush=True)
        tap("设置")
        time.sleep(.35)
        tap("注销后切换服务器")
        time.sleep(.5)
        login("oldids")
        n = len(fixture.calls)
        tap("更多")
        time.sleep(.3)
        tap("更早消息")
        wait_for(lambda: len(fixture.calls) > n)
        time.sleep(.4)
        assert fixture.calls[-1] == ("GET", "/api/chat/messages")
        assert fixture.cursors[-1] == fixture.cursor
        print("GTK: old item loaded, opaque cursor round-trip OK", flush=True)
        # 无回复的中文用户消息：工具栏跟随该条用户气泡右对齐并作用于这条消息。
        tap("设置")
        time.sleep(.35)
        tap("注销后切换服务器")
        time.sleep(.5)
        fixture.pages["visual", "abu", "default"] = quote_rows
        before_get = fixture.calls.count(("GET", "/api/chat/messages"))
        login("visual")
        wait_for(lambda: fixture.calls.count(("GET", "/api/chat/messages")) > before_get)
        time.sleep(.5)
        before_posts = (fixture.calls.count(("POST", "/api/chat/messages")),
                        fixture.calls.count(("POST", "/api/chat/replies/stream")))
        quote(quote_rows[1]["content"])
        click(*composer())
        enter("quote-u1")
        xd("key", "Return")
        wait_for(lambda: len(quote_rows) == 5 and quote_rows[-1].get("replyStatus") == "completed")
        assert quote_rows[-1]["content"] == "quote-u1", quote_rows[-1]
        assert quote_rows[-1].get("quoteId") == "u1", quote_rows[-1]
        assert (fixture.calls.count(("POST", "/api/chat/messages")),
                fixture.calls.count(("POST", "/api/chat/replies/stream"))) == (before_posts[0] + 1, before_posts[1] + 1)
        print("GTK: reply-less message actions follow the user bubble; single quote send OK", flush=True)
        # R3：选中引用保留取消按钮和短摘；取消不发送且草稿不丢；再次引用只发送一次。
        tap("设置")
        time.sleep(.35)
        tap("注销后切换服务器")
        time.sleep(.5)
        cancel_rows = [dict(item) for item in r3_rows]
        fixture.pages["r3cancel", "abu", "default"] = cancel_rows
        before_get = fixture.calls.count(("GET", "/api/chat/messages"))
        login("r3cancel")
        wait_for(lambda: fixture.calls.count(("GET", "/api/chat/messages")) > before_get)
        time.sleep(.5)
        before_posts = (fixture.calls.count(("POST", "/api/chat/messages")),
                        fixture.calls.count(("POST", "/api/chat/replies/stream")))
        quote(cancel_rows[-1]["content"])
        click(*composer())
        enter("r3-keep-draft")
        tap("取消引用")
        time.sleep(.3)
        assert (fixture.calls.count(("POST", "/api/chat/messages")),
                fixture.calls.count(("POST", "/api/chat/replies/stream"))) == before_posts
        click(*composer())
        xd("key", "Return")
        wait_for(lambda: len(cancel_rows) == 4 and cancel_rows[-1].get("replyStatus") == "completed")
        assert cancel_rows[-1]["content"] == "r3-keep-draft", cancel_rows[-1]
        assert "quoteId" not in cancel_rows[-1] and "quoteCreated" not in cancel_rows[-1], cancel_rows[-1]
        assert (fixture.calls.count(("POST", "/api/chat/messages")),
                fixture.calls.count(("POST", "/api/chat/replies/stream"))) == (before_posts[0] + 1, before_posts[1] + 1)
        print("GTK: cancel quote keeps draft, sends once without quote OK", flush=True)
        tap("设置")
        time.sleep(.35)
        tap("注销后切换服务器")
        time.sleep(.5)
        quote_rows2 = [dict(item) for item in r3_rows]
        fixture.pages["r3quote", "abu", "default"] = quote_rows2
        before_get = fixture.calls.count(("GET", "/api/chat/messages"))
        login("r3quote")
        wait_for(lambda: fixture.calls.count(("GET", "/api/chat/messages")) > before_get)
        time.sleep(.5)
        before_posts = (fixture.calls.count(("POST", "/api/chat/messages")),
                        fixture.calls.count(("POST", "/api/chat/replies/stream")))
        quote(quote_rows2[-1]["content"])
        click(*composer())
        enter("r3-single-quote")
        xd("key", "Return")
        wait_for(lambda: len(quote_rows2) == 4 and quote_rows2[-1].get("replyStatus") == "completed")
        assert quote_rows2[-1]["content"] == "r3-single-quote", quote_rows2[-1]
        assert quote_rows2[-1].get("quoteId") == "q5", quote_rows2[-1]
        assert quote_rows2[-1].get("quoteCreated") == "2026-12-12T09:40:00Z", quote_rows2[-1]
        assert (fixture.calls.count(("POST", "/api/chat/messages")),
                fixture.calls.count(("POST", "/api/chat/replies/stream"))) == (before_posts[0] + 1, before_posts[1] + 1)
        print("GTK: quoted send once with source timestamp recorded OK", flush=True)
    finally:
        app.terminate()
        app.wait(timeout=3)
        server.shutdown()
        thread.join()
