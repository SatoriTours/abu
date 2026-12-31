"""Native chat recovery, draft validation and scoped Escape on loopback."""
import sys
import tempfile
import threading
import time
from http.server import ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

import fixture
from gtk_document_layout import shot
from gtk_tooltip import base_env, close, open_app, resize, type_chinese, type_text, xd
from gtk_window import Viewport, login

USER = "chat-recovery"
KEY = (USER, "abu", "default")
ERROR = "更早消息加载失败，可重试或回到最新"
UNCERTAIN = "未确认消息已保存，已保留草稿；请核对后再发送"
DRAFT = "kept-draft"
FRESH = "刷新后的尾句"
MESSAGES = "/api/chat/messages"
CANCEL = "/api/chat/replies/cancel"


class Api(fixture.Api):
    def handle_api(self):
        route = urlsplit(self.path)
        if self.command == "GET" and route.path == MESSAGES:
            self.server.reads.append(parse_qs(route.query).get("before", [""])[0])
        super().handle_api()

    def reply(self, value, status=200):
        if self.command == "POST" and self.path == MESSAGES and status == 201 and value["content"] == "stop-race":
            self.server.pending.set()
            assert self.server.release.wait(6), "test did not release the pending POST"
        if self.command == "GET" and self.path == "/api/bots" and status == 200:
            value["bots"].append(dict(id="same-caption", name="Abu · Resize"))
        super().reply(value, status)


def check_recovery(app, win, probe, server):
    def tap(caption):
        probe.click(app, win, "button", caption)

    def label(caption):
        return probe.ready(app, "label", caption)

    def control(caption, enabled=True):
        return probe.ready(app, "button", caption, enabled=enabled)

    def replace_draft(value, chinese=False):
        probe.click(app, win, "edit")
        xd("key", "ctrl+a", "BackSpace")
        if value:
            (type_chinese if chinese else type_text)(value)

    def copy_visible_reply():
        rows = []
        def visible_actions():
            rows[:] = probe.controls(app, "button", "复制")
            return bool(rows)
        wait_for(visible_actions)
        row = rows[-1]
        xd("mousemove", "--window", win, *probe.pixels(*probe.point(row)), "click", "1")

    def scroll_to_top():
        scroll = probe.ready(app, "scroll", "chat")
        xd("mousemove", "--window", win, int(scroll[5])+int(scroll[7])-6,
           probe.point(scroll)[1], "click", "--repeat", 110, "--delay", 12, 4)
        time.sleep(.4)

    def fail_older():
        scroll_to_top()
        fixture.failed_checks.add(KEY)
        tap("更早消息")
        failure = label(ERROR)
        assert failure[3:5] == failure[7:9], failure
        assert server.reads[-1] == "turn-4", server.reads
        control("发送", enabled=False)
        assert probe.ready(app, "edit", enabled=False)

    def posts(path):
        return fixture.calls.count(("POST", path))

    def wait_for(condition):
        deadline = time.monotonic() + 4
        while not condition():
            assert app.poll() is None and time.monotonic() < deadline, fixture.calls[-12:]
            time.sleep(.04)

    def focused(kind="editor"):
        return any(row[:2] == [kind, "1"] for row in probe.read(app))

    def seen(marker):
        return any(row[:3] == ["text", marker, "1"] for row in probe.read(app))

    def verify_composer(size, locked=False):
        width, height = size
        assert bool(probe.controls(app, "button", "设置")) == (width >= 880)
        assert bool(probe.controls(app, "button", "Abu · Resize")) == (width >= 880)
        editor = probe.ready(app, "locked-edit" if locked else "edit")
        action = control("Abu · 菜单", enabled=False) if locked else control("停止")
        for row in (editor, action):
            x, y, w, h = map(int, row[1:5])
            assert row[3:5] == row[7:9] and x+w <= width and y+h <= height, (size, row)
        assert int(editor[2]) > height-160, editor

    for width, height in ((880, 660), (920, 660), (1120, 740)):
        resize(win, width, height)
        profile = label("主窗口")
        assert profile[3:5] == profile[7:9] and int(profile[2])+int(profile[4]) <= height-7, profile
        shot(win, f"footer-{width}")
    resize(win, 420, 640)
    tap("回到最新")
    copy_visible_reply()
    label("已复制")
    replace_draft("　", chinese=True)
    label("请输入消息，不能只有空白")
    control("发送", enabled=False)
    shot(win, "blank-after-copy")
    assert not probe.controls(app, "label", "已复制")
    replace_draft("")
    copy_visible_reply()
    label("已复制")
    probe.click(app, win, "edit")
    xd("key", "ctrl+v")
    label("消息最多 4000 字")
    control("发送", enabled=False)
    shot(win, "over-limit-after-copy")
    assert not probe.controls(app, "label", "已复制")
    assert posts(MESSAGES) == 0

    replace_draft(DRAFT)
    fail_older()
    reads = len(server.reads)
    copy_visible_reply()
    label(ERROR)
    assert len(server.reads) == reads
    shot(win, "older-503")
    fixture.failed_checks.add(KEY)
    tap("回到最新")
    label("最新消息加载失败，请刷新")
    assert server.reads[reads:] == [""], server.reads
    tap("回到最新")
    control("发送")
    assert server.reads[reads:] == ["", ""], server.reads
    assert seen(DRAFT)
    shot(win, "latest-restored")
    fail_older()
    tap("更早消息")
    label("正在查看历史")
    assert server.reads[-1] == "turn-4"
    tap("回到最新")
    control("发送")
    assert seen(DRAFT)
    assert posts(MESSAGES) == posts("/api/chat/read") == 0
    print("GTK: old/latest GET faults, explicit retry, preserved draft and zero write/read receipts", flush=True)

    wide, narrow = (1120, 740), (420, 640)
    resize(win, 1120, 970)
    reads = len(server.reads)
    tap("回到最新")
    time.sleep(.25)
    assert len(server.reads) == reads
    tap("更多")
    fixture.failed_checks.add(KEY)
    tap("刷新")
    label("最新消息加载失败，请刷新")
    assert server.reads[reads:] == [""] and seen(DRAFT)
    control("发送")
    shot(win, "manual-refresh-503")
    fixture.pages[KEY][-1]["reply"] = "**新结果**\n" + FRESH
    tap("回到最新")
    wait_for(lambda: seen(FRESH) and seen(DRAFT))
    assert server.reads[reads:] == ["", ""], server.reads
    shot(win, "manual-refresh-recovered")
    tap("回到最新")
    time.sleep(.25)
    assert server.reads[reads:] == ["", ""] and posts(MESSAGES) == posts("/api/chat/read") == 0
    print("GTK: manual latest GET retries once after 503; healthy tail jumps issue no GET", flush=True)

    for index, (start, target) in enumerate(((wide, narrow), (narrow, wide))):
        resize(win, *start)
        server.pending.clear()
        server.release.clear()
        replace_draft("stop-race")
        xd("key", "Return")
        assert server.pending.wait(3)
        wait_for(lambda: focused("locked-editor"))
        resize(win, *target)
        label("正在发送…")
        verify_composer(target, locked=True)
        assert focused("locked-editor")
        shot(win, f"posting-{target[0]}")
        xd("key", "End", "x", "Return", "Escape")
        assert not any(row[:2] == ["text", "stop-racex"] for row in probe.read(app))
        assert posts(MESSAGES) == index+1 and posts(CANCEL) == index
        assert fixture.pages[KEY][-1]["content"] == "stop-race"
        if index == 1:
            xd("key", "Tab")
            wait_for(lambda: not focused("locked-editor"))
        server.release.set()
        verify_composer(target)
        shot(win, f"stream-{target[0]}")
        resize(win, *start)
        verify_composer(start)
        assert focused() == (index == 0)
        if index == 0:
            shot(win, "stream-focus")
            xd("key", "ctrl+shift+u", "4", "e", "2", "d", "Escape")
            time.sleep(.18)
            assert posts(CANCEL) == 0 and focused()
            control("停止")
            xd("key", "Escape", "Escape")
        else:
            xd("key", "Escape")
            time.sleep(.18)
            assert posts(CANCEL) == 1
            tap("停止")
        wait_for(lambda: fixture.pages[KEY][-1].get("replyStatus") == "interrupted")
        control("发送", enabled=False)
        assert posts(CANCEL) == index+1
    print("GTK: both resize directions reflow pending POST and SSE; locked draft, focus and Esc behavior retained", flush=True)

    replace_draft("lost-before-save")
    xd("key", "Return")
    label("无法核对历史，请刷新后再发送")
    assert posts(MESSAGES) == 3
    tap("刷新")
    label(UNCERTAIN)
    replace_draft("　", chinese=True)
    xd("key", "Return")
    label(UNCERTAIN)
    control("发送", enabled=False)
    copy_visible_reply()
    label(UNCERTAIN)
    assert posts(MESSAGES) == 3
    print("GTK: editing, invalid Enter and copy preserve the unconfirmed-write notice", flush=True)


if __name__ == "__main__":
    latest = "## 最新\n"
    latest += ("样例 " * 1500)[:4001-len(latest)]
    fixture.pages[KEY] = [
        dict(id=f"turn-{i}", botId="abu", sessionId="default", createdAt=fixture.now,
             content=f"归纳第 {i} 项行程", replyStatus="completed",
             reply=latest if i == 19 else f"**第 {i} 项**\n整理家庭出游所需物品。")
        for i in range(20)]
    with tempfile.TemporaryDirectory(prefix="abu-gtk-chat-recovery-") as work, ThreadingHTTPServer(("127.0.0.1",0),Api) as server:
        server.reads = []
        server.pending = threading.Event()
        server.release = threading.Event()
        threading.Thread(target=server.serve_forever, daemon=True).start()
        probe = Viewport(work, f"{DRAFT}|{FRESH}|stop-racex")
        app, win = open_app(sys.argv[1], dict(base_env(work), HOME=work, **probe.env))
        try:
            login(probe, app, win, f"http://127.0.0.1:{server.server_port}", USER)
            probe.ready(app, "button", "新开对话")
            check_recovery(app, win, probe, server)
        finally:
            server.release.set()
            close(app)
