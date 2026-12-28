"""Real GTK workspace at 1120 and 420 px, with a read-only loopback API."""
import json
import os
import sys
import tempfile
import threading
import time
from http.server import ThreadingHTTPServer
from urllib.parse import urlsplit

import fixture
from gtk_document_layout import shot
from gtk_tooltip import base_env, click, close, open_app, resize, type_text, xd
from gtk_window import Viewport, login

START = "2026-12-27T09:00:00+08:00"
END = "2026-12-27T10:00:00+08:00"
searches = []


class Api(fixture.Api):
    def handle_api(self):
        path = urlsplit(self.path).path
        if path == "/api/chat/search":
            assert self.command == "POST"
            assert self.headers["Authorization"] == "Bearer fixture-workspace"
            searches.append(json.loads(self.rfile.read(int(self.headers["Content-Length"]))))
            return self.reply(dict(sessionId="default",hits=[dict(sessionId="default", messageId="workspace",
                createdAt="2026-12-27T01:30:00Z",match="content",excerpt="agenda · 周五提交回执")],
                hasMore=False))
        if path == "/api/task-plans":
            assert self.command == "GET"
            return self.reply(dict(plans=[]))
        return super().handle_api()


def exercise(app, win, probe):
    def tap(caption):
        click(win, *probe.find(app, "button", caption))

    def visible(kind, caption):
        return bool(probe.controls(app, kind, caption))

    def editor(focused):
        fields = [row for row in probe.read(app) if row[0] == "editor"]
        assert fields == [["editor", str(int(focused)), "1", "1", "1", "1"]], fields

    def check_screen(name):
        xd("mousemove", "--window", win, 3, 3)
        shot(win, name)

    assert visible("label", "默认会话")
    assert visible("label", "发送")
    editor(False)
    check_screen("wide-light-chat")
    probe.click(app, win, "edit")
    deadline = time.monotonic()+4
    while True:
        fields = [row for row in probe.read(app) if row[0] == "editor"]
        if fields == [["editor", "1", "1", "1", "1", "1"]]:
            break
        assert app.poll() is None and time.monotonic() < deadline, fields
        time.sleep(.05)
    type_text("held-draft")
    check_screen("wide-light-focus")
    tap("深色外观")
    resize(win, 420, 740)
    assert visible("label", "默认会话")
    assert not visible("label", "发送")  # Narrow's native icon still has a name.
    for caption in ["材料","文档","发送"]:
        x, y = probe.find(app, "button", caption)
        assert 10 < x < 410 and 620 < y < 737, (caption, x, y)
    editor(False)
    check_screen("420-dark-chat")

    xd("key", "ctrl+f")
    time.sleep(.4)
    type_text("agenda")
    assert len(probe.controls(app, "entry")) == 1
    tap("时间范围")
    entries = probe.controls(app, "entry")
    assert len(entries) == 3, entries
    for row, value in zip(entries[1:], [START, END]):
        click(win, *probe.point(row))
        type_text(value)
    check_screen("420-dark-time-range")
    tap("收起时间条件")
    assert visible("button", "时间范围 · 已设置") and len(probe.controls(app, "entry")) == 1
    tap("搜索")
    deadline = time.monotonic()+5
    while not searches:
        assert app.poll() is None and time.monotonic() < deadline, searches
        time.sleep(.05)
    assert searches == [dict(query="agenda", botId="abu", sessionId="default", limit=20,
                            **{"from":"2026-12-27T01:00:00Z","to":"2026-12-27T02:00:00Z"})], searches
    while not any("agenda · 周五提交回执" in row[-1] for row in probe.read(app)):
        assert app.poll() is None and time.monotonic() < deadline, "GTK history result missing"
        time.sleep(.05)
    check_screen("420-dark-search-result")
    xd("key", "Escape")
    time.sleep(.35)
    draft = next(row for row in probe.read(app) if row[:2] == ["text", "held-draft"])
    assert draft[2] == "1", draft
    assert not [path for verb, path in fixture.calls if verb == "POST" and path.startswith("/api/chat/")
                and path != "/api/chat/search"], fixture.calls
    print("GTK 1120/420: native editor perimeter and focus, theme, toolbar and draft retained; collapsed time range sent once", flush=True)

    xd("key", "ctrl+comma")
    time.sleep(.35)
    assert visible("label", "账号与安全") and visible("button", "浅色外观")
    check_screen("420-dark-settings")
    xd("key", "Escape")
    time.sleep(.35)
    tap("工作区工具")
    tap("定时任务与提醒")
    tap("新建每日网页监控…")
    assert visible("label", "监控范围 · 仅检测到变化时调用模型")
    assert visible("label", "时区名称（每日按所选时区的当地时间检查）")
    editor(False)
    check_screen("420-dark-web-monitor")
    print("GTK 420: daily monitor scope, daily time zone and native field perimeter", flush=True)


def main():
    with tempfile.TemporaryDirectory(prefix="abu-gtk-workspace-") as tmp, ThreadingHTTPServer(("127.0.0.1",0),Api) as server:
        fixture.pages["workspace","abu","default"] = [
            dict(id="workspace",botId="abu",sessionId="default",createdAt=fixture.now,
                 content="请把学校通知整理成时间和待办事项。",
                 reply="周五下午三点前提交回执。请准备水壶和雨衣。",replyStatus="completed")]
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        probe = Viewport(tmp, "held-draft")
        app, win = open_app(sys.argv[1], dict(base_env(tmp), HOME=tmp, **probe.env))
        try:
            shot(win, "wide-light-login")
            login(probe, app, win, f"http://127.0.0.1:{server.server_port}", "workspace")
            probe.ready(app, "button", "文档")
            exercise(app,win,probe)
        finally:
            close(app)
            server.shutdown()
            thread.join(3)


if __name__ == "__main__":
    main()
