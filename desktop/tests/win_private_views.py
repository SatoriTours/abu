"""Run the QA5 private-chat width cases in native Win32 windows.

The scratch directory holds the pinned-QA fixture modules, the baseline/fixed
loopback executables and the standard Win32 group automation helpers.
"""
import ctypes as c
from ctypes import wintypes as w
from http.server import ThreadingHTTPServer
import os
from pathlib import Path
import subprocess
import sys
import threading
import time

import win_groups as ui
import win_private_fixture as fixture

PHRASE = "This is a synthetic narration for testing local playback. "
STARTER = "帮我列一份这周的食材采购清单"


def login(root, origin):
    for index, value in enumerate((origin, "qatester", "test-only")):
        ui.editor(root, index, value)
    ui.push(root, "登录")


def detail_scroller(root):
    ui.user.GetWindowLongPtrW.argtypes = (w.HWND, c.c_int)
    ui.user.GetWindowLongPtrW.restype = w.LPARAM
    scrollers = [(window, box) for window, kind, _, box, _ in ui.children(root)
                 if kind.lower() == "static" and ui.visible(root, box)
                 and ui.user.GetWindowLongPtrW(window, -16) & 0x00200000]
    if not scrollers:
        return None
    return max(scrollers, key=lambda item: item[1][2]-item[1][0])[0]


def hit_button(root, label):
    ui.user.WindowFromPoint.argtypes = (w.POINT,)
    ui.user.WindowFromPoint.restype = w.HWND
    for row in ui.children(root):
        handle, kind, name, (left, top, right, bottom), enabled = row
        center = w.POINT((left+right)//2, (top+bottom)//2)
        if kind.lower() == "button" and name == label and enabled and ui.user.WindowFromPoint(center) == handle:
            return row
    return None


def details_button(root, label):
    if row := hit_button(root, label):
        ui.click(row)
        return
    if scroller := detail_scroller(root):
        result = c.c_size_t()
        for move in [6] + [3]*12:
            assert ui.user.SendMessageTimeoutW(scroller, 0x0115, move, 0, 2, 800, c.byref(result))
            time.sleep(.16)
            if row := hit_button(root, label):
                ui.click(row)
                return
    ui.click(ui.wait(lambda: hit_button(root, label), f"visible and enabled details button {label}"))


def open_settings(root):
    if ui.available(root, "设置"):
        ui.push(root, "设置")
    else:
        ui.push(root, "更多")
        details_button(root, "设置与快捷键")
    ui.wait(lambda: ui.contains(root, "设置与服务器"), "settings view opens")


def features(root, suffix):
    ui.push(root, "文档")
    ui.push(root, "个人知识库")
    ui.wait(lambda: ui.available(root, "QA Windows Folder"), "folder in personal library")
    ui.capture(root, "documents-" + suffix)
    ui.push(root, "返回聊天")

    ui.push(root, "工作区工具")
    ui.push(root, "角色记忆")
    ui.wait(lambda: ui.contains(root, "QA Memory Category"), "memory list and category")
    ui.capture(root, "memory-" + suffix)
    ui.push(root, "回到聊天")

    ui.push(root, "更多")
    ui.wait(lambda: ui.available(root, "本地语音输入到草稿"), "voice intake entry")
    details_button(root, "常用提示词与快捷指令")
    ui.wait(lambda: ui.contains(root, "QA Brief Template"), "prompt list")
    ui.push(root, "填入草稿")
    ui.wait(lambda: ui.contains(root, "QA editable Windows template"), "prompt fills the editable draft")
    ui.capture(root, "prompt-draft-" + suffix)

    ui.push(root, "详情")
    details_button(root, "本地朗读当前回答")
    ui.wait(lambda: hit_button(root, "停止朗读 / 识别") or any(
        any(status in value for status in ("正在本地朗读", "朗读已结束", "语音不可用", "本地语音未完成"))
        for _, _, value, _, _ in ui.children(root)), "local narration status")
    ui.capture(root, "voice-" + suffix)
    if row := hit_button(root, "停止朗读 / 识别"):
        ui.click(row)
    ui.push(root, "返回")


def verify_case(base, output, mode, width, sample):
    case = output / f"{mode}-{width}-{sample}"
    case.mkdir()
    os.chdir(case)
    fixture.seed(sample)
    with (
        ThreadingHTTPServer(("127.0.0.1", 0), fixture.Api) as server,
        (case/"app-stderr.log").open("w", encoding="utf-8") as errors,
    ):
        worker = threading.Thread(target=server.serve_forever, daemon=True)
        worker.start()
        origin = f"http://127.0.0.1:{server.server_port}"
        profile = case/"profile"
        profile.mkdir()
        env = {**os.environ, "APPDATA":str(profile)}
        app = subprocess.Popen([str(base/f"abu-{mode}.exe"), "--private-window"], cwd=case,
                               env=env, stdout=subprocess.DEVNULL, stderr=errors)
        try:
            Path("app.pid").write_text(str(app.pid), encoding="ascii")
            root = ui.wait(lambda: window_if_ready(), "native Abu window")
            left, top, _, _ = ui.rect(root)
            ui.mouse(left+165, top+14)
            ui.foreground(root)
            ui.resize(root, width)
            login(root, origin)
            if mode == "base":
                time.sleep(1.2)
                ui.capture(root, "observed")
                print(f"BASE {width} {sample} documents={ui.available(root, '文档')}", flush=True)
            else:
                ui.wait(lambda: ui.available(root, "文档") and ui.available(root, "更多"), "private chat becomes interactive")
                if sample == "empty":
                    ui.wait(lambda: ui.available(root, STARTER), "starter prompt button at narrow width")
                    ui.push(root, STARTER)
                    ui.wait(lambda: ui.contains(root, STARTER), "starter preserves the editable text")
                elif sample == "word":
                    ui.wait(lambda: sum(value == fixture.LONG_WORD for _, _, value, _, _ in ui.children(root)) == 2,
                            "complete unbroken question and answer in the native viewport")
                else:
                    answer = (PHRASE*(20 if sample == "repeat" else 1)).strip()
                    ui.wait(lambda: any(value.strip() == answer for _, _, value, _, _ in ui.children(root)),
                            "complete narration is rendered")
                ui.capture(root, "home")
                if (width, sample) in ((1280, "short"), (640, "repeat")):
                    features(root, f"{width}-{sample}")
                open_settings(root)
                details_button(root, "注销后切换服务器")
                ui.wait(lambda: ui.available(root,"登录"), "logout completes in the actual window")
                assert not fixture.writes and fixture.logout
                ui.capture(root, "logout")
                print(f"PASS {width} {sample}", flush=True)
        except (AssertionError, RuntimeError):
            if root := window_if_ready():
                ui.capture(root, "observed")
                for _, kind, value, box, enabled in ui.children(root):
                    if value and ui.visible(root, box):
                        print(kind, repr(value[:120]), box, enabled, flush=True)
            raise
        finally:
            if app.poll() is None:
                try:
                    root = ui.window()
                    ui.user.PostMessageW.argtypes = (w.HWND, w.UINT, w.WPARAM, w.LPARAM)
                    ui.user.PostMessageW(root, 0x0010, 0, 0)
                    app.wait(timeout=8)
                except (RuntimeError, subprocess.TimeoutExpired):
                    app.terminate()
                    app.wait(timeout=5)
            server.shutdown()
            worker.join(timeout=3)
    stderr = (case/"app-stderr.log").read_text(encoding="utf-8")
    if mode == "base" and width == 1280:
        assert "scroll area content exceeds viewport width" in stderr, (width, sample, stderr)
    elif mode == "fixed":
        assert not stderr.strip(), stderr
    os.chdir(base)


def window_if_ready():
    try:
        return ui.window()
    except RuntimeError:
        return None


if __name__ == "__main__":
    mode = sys.argv[1]
    assert mode in ("base", "fixed")
    directory = Path.cwd()
    cases = [(1280, "short"), (1280, "repeat"), (640, "short"), (640, "repeat")]
    if mode == "fixed":
        cases += [(640, "word"), (640, "empty")]
    output = Path(sys.argv[2]).resolve()
    output.mkdir(exist_ok=True)
    if len(sys.argv) == 5:
        cases = [(int(sys.argv[3]), sys.argv[4])]
    failures = []
    for width, sample in cases:
        try:
            verify_case(directory, output, mode, width, sample)
        except (AssertionError, RuntimeError) as error:
            failures.append((width, sample, str(error)))
            print(f"FAIL {width} {sample} {error}", flush=True)
    assert not failures, failures
