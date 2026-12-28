"""Exercise global providers and new-chat preference in a narrow GTK window."""
import os
import subprocess
import sys
import tempfile
import threading
import time

import fixture
from gtk_window import Viewport, wait_for_window
from model_config_fixture import serve


def xd(*args, data=None):
    subprocess.run(["xdotool", *map(str, args)], input=data, timeout=3, check=True)


with tempfile.TemporaryDirectory() as directory, serve() as server:
    server.catalog_delay = .65
    worker = threading.Thread(target=server.serve_forever, daemon=True)
    worker.start()
    probe = Viewport(directory)
    app = subprocess.Popen([sys.argv[1], "--private-window"], env=dict(os.environ, **probe.env))

    def until(check):
        deadline = time.monotonic() + 5
        while not check():
            assert app.poll() is None
            assert time.monotonic() < deadline, (fixture.calls[-10:], [
                row[-1] for row in probe.read(app) if row[0] == "button" and int(row[8]) > 8])
            time.sleep(.05)

    def locate(kind, caption):
        found = []

        def visible():
            rows = [row for row in probe.read(app) if len(row) == 11 and row[0] == kind and row[-1] == caption]
            if len(rows) != 1:
                return False
            row = rows[0]
            if int(row[7]) > 8 and row[4] == row[8]:
                if kind in ("button", "entry") and row[9] != "1":
                    return False
                found.append(row)
                return True
            xd("mousemove", "--window", window, 395, 225, "click", 4 if int(row[2]) < 77 else 5)
            return False

        until(visible)
        return probe.point(found[0])

    def tap(caption):
        xd("mousemove", "--window", window, *locate("button", caption), "click", 1)

    def fill(caption, value):
        xd("mousemove", "--window", window, *locate("entry", caption), "click", 1, "key", "ctrl+a")
        xd("type", "--clearmodifiers", "--file", "-", data=value.encode())

    def secret_is(empty):
        rows = [row for row in probe.read(app) if row[:2] == ["credential", "模型 API Key"]]
        return rows == [["credential", "模型 API Key", "1", "1" if empty else "0"]]

    def add_model(model_id, name, upstream, vision=False):
        tap("添加模型")
        fill("字母、数字、下划线或短横线", model_id)
        fill("例如 读图", name)
        fill("OpenAI 兼容接口中的模型名称", upstream)
        if vision:
            xd("mousemove", "--window", window, *locate("label", "支持看图"), "click", 1)
        tap("应用到草稿")

    try:
        window = wait_for_window(app)
        xd("windowfocus", window)
        fill("https://abu.example.com", f"http://127.0.0.1:{server.server_port}")
        fill("家庭账号", "family")
        fill("家庭账号密码", "test-only")
        tap("登录")
        until(lambda: ("family", "abu", "default") in fixture.pages)
        until(lambda: probe.controls(app, "edit"))
        tap("设置")
        xd("windowsize", window, 420, 480)
        until(lambda: probe.controls(app, "label", "设置与服务器") and
              all(probe.point(row)[0] < 420 for row in probe.controls(app, "button")))
        tap("模型设置")
        tap("配置模型")
        fill("https://api.example.com/v1", "HTTPS://provider.Example/v1")
        fill("上游模型名称", "configured")
        fill("模型 API Key", "opaque-fixture-key")
        until(lambda: secret_is(False))
        add_model("vision", "Vision", "vision-model", vision=True)
        tap("切换提供商…")
        tap("添加提供商")
        fill("最多 60 字", "Secondary")
        fill("https://api.example.com/v1", "HtTpS://second-provider.example/v1")
        fill("模型 API Key", "opaque-extra-key")
        until(lambda: secret_is(False))
        add_model("writer", "Writer", "writing-model")
        tap("检查并保存")
        assert not any(method == "PUT" for method, _ in fixture.calls)
        assert all("opaque-fixture-key" not in "\t".join(row) for row in probe.read(app))
        tap("确认保存")
        until(lambda: server.config["keyConfigured"])
        assert server.config["catalog"] == [dict(id="vision",name="Vision",model="vision-model",vision=True)]
        provider, = server.config["providers"]
        assert provider["id"] and provider["name"] == "Secondary" and provider["keyConfigured"]
        assert provider["catalog"] == [dict(id="writer",name="Writer",model="writing-model",vision=False)]
        until(lambda: secret_is(True))
        tap("返回")
        tap("配置模型")
        until(lambda: secret_is(True))
        fill("上游模型名称", "configured-updated")
        tap("检查并保存")
        tap("确认保存")
        until(lambda: server.config["model"] == "configured-updated")
        assert server.config["baseUrl"] == "HTTPS://provider.Example/v1"
        assert server.config["providers"][0]["baseUrl"] == "HtTpS://second-provider.example/v1"
        tap("返回")
        locate("button", "Writer")
        tap("Vision · 图文")
        tap("返回")
        tap("返回")
        xd("key", "ctrl+n")
        until(lambda: len(fixture.sessions["family", "abu"]) == 2)
        assert fixture.sessions["family", "abu"][-1]["modelSource"] == "selected"
        assert fixture.sessions["family", "abu"][-1]["modelId"] == "vision"
        assert fixture.calls.count(("PUT", "/api/admin/model-config")) == 2
        print("GTK 420×480: mixed-case HTTPS providers reopen and save with original addresses and retained keys")
    finally:
        app.terminate()
        app.wait(4)
        server.shutdown()
        worker.join(2)
