"""Exercise the native chat layout against a synthetic loopback household."""
import sys
import tempfile
import threading
import time

import fixture
from gtk_document_layout import shot
from gtk_tooltip import base_env, close, open_app, resize, type_chinese, type_text, xd
from gtk_window import Viewport, login

USER = "chat-layout"
TAIL = "阅读完毕"
DRAFT = "中文"


def exercise(app, win, probe):
    def tap(caption, *, modal=False):
        probe.click(app, win, "button", caption, modal=modal)

    def marker(text):
        return next(row for row in probe.read(app) if row[:2] == ["text", text])

    def theme_screens(theme):
        for width in (1120, 920, 760, 420):
            resize(win, width, 740)
            geo = dict(piece.split("=") for piece in xd("getwindowgeometry", "--shell", win).splitlines())
            assert int(geo["WIDTH"]) == width, geo
            positions = []
            for caption in ("材料", "默认模型", "提醒", "文档", "发送"):
                control = probe.ready(app, "button", caption, enabled=None)
                assert control[3:5] == control[7:9], (width, caption, control)
                positions.append(probe.point(control))
            assert positions == sorted(positions) and 620 < positions[-1][1] < 740, positions
            assert bool(probe.controls(app, "button", "新开对话")) == (width >= 880)
            assert bool(probe.controls(app, "label", "Enter 发送 · Shift+Enter 换行")) == (width in (1120, 760))
            assert marker(TAIL)[2] == "1", (width, marker(TAIL))
            shot(win, f"{theme}-{width}")
        print(f"GTK {theme}: 1120/920/760/420 chat, action geometry and complete rich text", flush=True)

    probe.ready(app, "button", "新开对话")
    role = probe.ready(app, "contact", "阿布")
    assert int(role[4]) in range(64, 69), role
    theme_screens("light")
    resize(win, 1120, 740)
    tap("深色外观")
    theme_screens("dark")

    scroll = probe.ready(app, "scroll", "chat")
    xd("mousemove", "--window", win, int(scroll[5])+int(scroll[7])-6,
       probe.point(scroll)[1], "click", "--repeat", 8, "--delay", 40, 4)
    time.sleep(.4)
    assert marker(TAIL)[2] == "0"
    top = marker(TAIL)[3]
    probe.click(app, win, "edit")
    type_text("   ")
    disabled = probe.ready(app, "button", "发送", enabled=False)
    probe.ready(app, "label", "请输入消息，不能只有空白")
    xd("key", "Return")
    assert ("POST", "/api/chat/messages") not in fixture.calls
    xd("key", "ctrl+a", "BackSpace")
    type_chinese(DRAFT)
    assert marker(DRAFT)[6] == "1"
    assert next(row for row in probe.read(app) if row[0] == "editor")[1] == "1"
    assert marker(TAIL)[3] == top, (top, marker(TAIL))
    assert probe.ready(app, "button", "发送")[1:5] == disabled[1:5]
    for width in (920, 420):
        resize(win, width, 740)
        assert next(row for row in probe.read(app) if row[0] == "editor")[1] == "1"
        assert marker(DRAFT)[2] == "1"
    tap("回到最新")
    assert marker(TAIL)[2] == "1"
    print("GTK: composing Chinese and rejecting spaces leaves the reading anchor in place", flush=True)

    calls = len(fixture.calls)
    tap("历史记录")
    field = "筛选历史记录"
    probe.click(app, win, "entry", field, modal=True)
    type_text("  pIN  ")
    results = [row[-1] for row in probe.controls(app, "button", modal=True) if "Pin" in row[-1]]
    assert results == ["置顶 · Pin Alpha", "置顶 · Pin Beta", "Pin Regular"], results
    type_chinese("\u3000")
    assert [row[-1] for row in probe.controls(app, "button", modal=True) if "Pin" in row[-1]] == results
    assert not probe.controls(app, "button", "默认对话", modal=True)
    shot(probe.window, "dark-420-history-filter")
    tap("清除筛选词", modal=True)
    probe.ready(app, "button", "默认对话", modal=True)
    assert not probe.controls(app, "button", "归档 · Archive", modal=True)
    tap("已归档", modal=True)
    probe.ready(app, "button", "归档 · Archive", modal=True)
    tap("仅收藏", modal=True)
    probe.click(app, win, "entry", field, modal=True)
    type_text("absent")
    tap("清除筛选词", modal=True)
    probe.ready(app, "button", "清除筛选词", enabled=False, modal=True)
    probe.ready(app, "button", "查看活跃会话", modal=True)
    probe.ready(app, "button", "显示全部", modal=True)
    probe.ready(app, "label", "没有匹配的会话", modal=True)
    probe.click(app, win, "entry", field, modal=True)
    type_text("absent")
    shot(probe.window, "dark-420-history-empty")
    tap("重置筛选", modal=True)
    probe.ready(app, "button", "清除筛选词", enabled=False, modal=True)
    probe.ready(app, "button", "默认对话", modal=True)
    tap("返回聊天", modal=True)
    # Restoring focus can trigger the legacy server's foreground GET.
    assert not [call for call in fixture.calls[calls:] if call[1].startswith("/api/chat/")]
    xd("windowfocus", win)
    assert marker(DRAFT)[2] == "1"
    shot(win, "dark-420-draft")

    tap("历史记录")
    tap("置顶 · Pin Alpha", modal=True)
    xd("windowfocus", win)
    probe.ready(app, "label", "Pin Alpha")
    tap("历史记录")
    tap("默认对话", modal=True)
    xd("windowfocus", win)
    probe.ready(app, "button", "发送")
    assert marker(DRAFT)[2] == "1"

    probe.click(app, win, "edit")
    xd("key", "End", "shift+Return")
    type_text("keyboard")
    xd("key", "Return")
    probe.ready(app, "button", "发送", enabled=False)
    deadline = time.monotonic()+5
    while fixture.pages[USER,"abu","default"][-1].get("replyStatus") != "completed" or (
            fixture.pages[USER,"abu","default"][-1]["content"] != DRAFT+"\nkeyboard"):
        assert time.monotonic() < deadline, fixture.pages[USER,"abu","default"][-1]
        time.sleep(.05)
    assert fixture.calls.count(("POST", "/api/chat/messages")) == 1
    assert fixture.calls.count(("POST", "/api/chat/replies/stream")) == 1
    resize(win, 1120, 740)
    tap("新开对话")
    probe.ready(app, "label", "新对话")
    assert fixture.calls.count(("POST", "/api/chat/sessions")) == 1
    print("GTK: history ordering, clear/reset, preserved draft, keyboard send and direct new chat", flush=True)


if __name__ == "__main__":
    fixture.sessions[USER,"abu"] = [
        dict(id=id, botId="abu", title=title, pinned=pinned, archived=archived)
        for id, title, pinned, archived in (
            ("default", "默认对话", False, False), ("regular", "Pin Regular", False, False),
            ("alpha", "Pin Alpha", True, False), ("beta", "Pin Beta", True, False),
            ("archived", "Archive", False, True))]
    fixture.pages[USER,"abu","default"] = [
        dict(id=f"message-{i}", botId="abu", sessionId="default", createdAt=fixture.now,
             content=f"请整理第 {i} 条家庭计划。", replyModel="家庭模型", replyStatus="completed",
             reply=f"## 第 {i} 条计划\n**准备事项** · " +
                   "周五前确认时间，把物品和待办事项放入清单。 " * 3 +
                   ("\n" + TAIL if i == 17 else ""))
        for i in range(18)]
    with tempfile.TemporaryDirectory(prefix="abu-gtk-chat-layout-") as work, fixture.serve() as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        probe = Viewport(work, f"{TAIL}|{DRAFT}", modals=True)
        app, win = open_app(sys.argv[1], dict(base_env(work), HOME=work, **probe.env))
        try:
            login(probe, app, win, f"http://127.0.0.1:{server.server_port}", USER)
            exercise(app, win, probe)
        finally:
            close(app)
