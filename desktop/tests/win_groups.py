"""Exercise Abu's Win32 group window against the isolated Windows QA fixture.

Run from the Windows lab scratch directory containing url.log, app.pid and
fixture-events.log, with the loopback build open at its login screen.
"""
import ctypes as c
from ctypes import wintypes as w
import json
from pathlib import Path
import subprocess
import time

user=c.WinDLL("user32",use_last_error=True)
callback=c.WINFUNCTYPE(w.BOOL,w.HWND,w.LPARAM)
user.EnumWindows.argtypes=(callback,w.LPARAM)
user.EnumChildWindows.argtypes=(w.HWND,callback,w.LPARAM)
user.SendMessageTimeoutW.argtypes=(w.HWND,w.UINT,w.WPARAM,w.LPARAM,w.UINT,w.UINT,c.POINTER(c.c_size_t))
user.SendMessageTimeoutW.restype=w.LPARAM
user.GetWindowRect.argtypes=(w.HWND,c.POINTER(w.RECT))
user.GetWindowThreadProcessId.argtypes=(w.HWND,c.POINTER(w.DWORD))
user.GetWindowTextLengthW.argtypes=(w.HWND,)
user.IsWindowVisible.argtypes=(w.HWND,)
user.IsWindowEnabled.argtypes=(w.HWND,)
user.GetClassNameW.argtypes=(w.HWND,w.LPWSTR,c.c_int)
user.ShowWindow.argtypes=(w.HWND,c.c_int)
user.SetForegroundWindow.argtypes=(w.HWND,)
user.MoveWindow.argtypes=(w.HWND,c.c_int,c.c_int,c.c_int,c.c_int,w.BOOL)
user.keybd_event.argtypes=(w.BYTE,w.BYTE,w.DWORD,c.c_size_t)
user.mouse_event.argtypes=(w.DWORD,w.DWORD,w.DWORD,w.DWORD,c.c_size_t)
user.VkKeyScanW.argtypes=(w.WCHAR,)
user.VkKeyScanW.restype=c.c_short
user.GetForegroundWindow.restype=w.HWND

def rect(handle):
    out=w.RECT()
    user.GetWindowRect(handle,c.byref(out))
    return out.left,out.top,out.right,out.bottom

def text(handle):
    value=c.create_unicode_buffer(1600)
    out=c.c_size_t()
    user.SendMessageTimeoutW(handle,0x000D,len(value),c.addressof(value),2,180,c.byref(out))
    return value.value

def cls(handle):
    value=c.create_unicode_buffer(64)
    user.GetClassNameW(handle,value,len(value))
    return value.value

def children(root):
    result=[]
    @callback
    def walk(handle,_):
        if user.IsWindowVisible(handle):
            result.append((handle,cls(handle),text(handle),rect(handle),bool(user.IsWindowEnabled(handle))))
        return True
    user.EnumChildWindows(root,walk,0)
    return result

def window():
    match=[]
    pid=int(Path('app.pid').read_text())
    @callback
    def search(handle,_):
        owner=w.DWORD()
        user.GetWindowThreadProcessId(handle,c.byref(owner))
        if owner.value==pid and user.IsWindowVisible(handle) and user.GetWindowTextLengthW(handle):
            match.append(handle)
        return True
    user.EnumWindows(search,0)
    if len(match)!=1:
        raise RuntimeError(('Abu windows',len(match)))
    return match[0]

def foreground(root):
    user.SetForegroundWindow(root)
    time.sleep(.18)
    if user.GetForegroundWindow()!=root:
        raise RuntimeError('Abu window did not receive foreground focus')

def mouse(x,y):
    user.SetCursorPos(x,y)
    user.mouse_event(2,0,0,0,0)
    user.mouse_event(4,0,0,0,0)
    time.sleep(.22)

def key(vk,up=False):
    user.keybd_event(vk,0,2 if up else 0,0)

def type_text(value):
    for ch in value:
        scan=user.VkKeyScanW(ch)
        if scan<0 or scan>>8 not in (0,1):
            raise RuntimeError('test input needs a simple keyboard character')
        if scan>>8:key(0x10)
        key(scan&255); key(scan&255,True)
        if scan>>8:key(0x10,True)
    time.sleep(.25)

def click(row):
    left,top,right,bottom=row[3]
    mouse((left+right)//2,(top+bottom)//2)

def visible(root, box):
    l,t,r,b=rect(root)
    return l<=box[0]<box[2]<=r and t<=box[1]<box[3]<=b

def button(root,label):
    rows=[row for row in children(root) if row[1].lower()=='button' and row[2]==label and row[4] and visible(root,row[3])]
    if not rows:
        raise RuntimeError(('missing enabled button',label))
    # A group can also be visible in the sidebar. Use the directory button.
    click(max(rows, key=lambda row: row[3][0]))

def editor(root,index,value,clear=True):
    items=[row for row in children(root) if row[1].lower() in ('edit','richedit50w','richedit20w') and row[4] and visible(root,row[3])]
    items.sort(key=lambda row:(row[3][1],row[3][0]))
    click(items[index])
    if clear:
        key(0x11)
        key(65)
        key(65,True)
        key(0x11,True)
    type_text(value)

def wait(check, description):
    deadline = time.monotonic() + 12
    while time.monotonic() < deadline:
        if value := check():
            return value
        time.sleep(.12)
    raise AssertionError(description)


def available(root, label):
    return any(kind.lower() == "button" and value == label and enabled and visible(root, box)
               for _, kind, value, box, enabled in children(root))


def contains(root, label):
    return any(value == label and visible(root, box) for _, _, value, box, _ in children(root))


def push(root, label):
    wait(lambda: available(root, label), f"enabled button {label}")
    button(root, label)


def events():
    path = Path("fixture-events.log")
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.endswith("}")]


def received(room, seq):
    return any(row["event"] == "read" and row["room"] == room and row["seq"] == seq for row in events())


def resize(root, width):
    user.ShowWindow(root, 3 if width == 1280 else 9)
    if width != 1280:
        user.MoveWindow(root, 0, 0, width, 752, True)
    time.sleep(.55)


def capture(root, name):
    l, t, r, b = rect(root)
    x, y = max(0, l), max(0, t)
    width = min(r, user.GetSystemMetrics(0)) - x
    height = min(b, user.GetSystemMetrics(1)) - y
    save = str(Path(f"{name}.png").resolve()).replace("'", "''")
    command = (
        "Add-Type -AssemblyName System.Drawing; "
        f"$b=New-Object Drawing.Bitmap {width},{height}; "
        "$g=[Drawing.Graphics]::FromImage($b); "
        f"$g.CopyFromScreen({x},{y},0,0,$b.Size); "
        f"$b.Save('{save}',[Drawing.Imaging.ImageFormat]::Png); "
        "$g.Dispose(); $b.Dispose()"
    )
    subprocess.run(["powershell.exe", "-NoProfile", "-NonInteractive", "-Command", command],
                   creationflags=subprocess.CREATE_NO_WINDOW, timeout=8, check=True)


def open_group(root, title, latest):
    push(root, title)
    wait(lambda: contains(root, latest), f"{title} shows its latest row")
    wait(lambda: available(root, "最新消息"), f"{title} composer")


def scroll_top(root):
    scrollers = [handle for handle, kind, value, _, _ in children(root)
                 if kind.lower() == "static" and value == "群聊记录"]
    assert len(scrollers) == 1, "expected the native message scroll window"
    result = c.c_size_t()
    # WM_VSCROLL / SB_TOP uses the same native handler as the scrollbar.
    assert user.SendMessageTimeoutW(scrollers[0], 0x0115, 6, 0, 2, 800, c.byref(result))


def post(root, message):
    editor(root, 0, message)
    push(root, "发送")


def draft_cleared(root):
    inputs = [value for _, kind, value, box, enabled in children(root)
              if kind.lower() in ("edit", "richedit50w", "richedit20w") and enabled and visible(root, box)]
    return inputs == [""] and not available(root, "用原标识重试")


def reveal_sent(root, message):
    wait(lambda: draft_cleared(root), f"receipt clears the draft for {message}")
    push(root, "最新消息")
    wait(lambda: contains(root, message), f"latest messages include {message}")


def verify_short(root):
    post(root, "QA regular acknowledgment")
    reveal_sent(root, "QA regular acknowledgment")
    capture(root, "win-wide-short-receipt")
    resize(root, 640)
    post(root, "QA lost acknowledgment")
    push(root, "最新消息")
    reveal_sent(root, "QA lost acknowledgment")
    attempt = next(row for row in events() if row["event"] == "attempt" and row["case"] == "lost")
    assert len([row for row in events() if row["event"] == "attempt" and row["case"] == "lost"]) == 1
    assert any(row.get("path", "").endswith("/messages/" + attempt["ticket"]) and row["method"] == "GET"
               for row in events()), "receipt read must use the original ID"
    assert sum(row["event"] == "message-saved" and row["case"] == "lost" for row in events()) == 1
    capture(root, "win-narrow-short-reconciled")

    post(root, "QA retry needed")
    wait(lambda: available(root, "用原标识重试"), "retry remains available after an unconfirmed send")
    capture(root, "win-narrow-short-retry")
    push(root, "用原标识重试")
    reveal_sent(root, "QA retry needed")
    attempts = [row["ticket"] for row in events() if row["event"] == "attempt" and row["case"] == "retry"]
    assert len(attempts) == 2 and attempts[0] == attempts[1], "retry must reuse the exact identifier"
    assert sum(row["event"] == "message-saved" and row["room"] == "short" for row in events()) == 3
    capture(root, "win-narrow-short-retried")


def verify():
    root = window()
    foreground(root)
    resize(root, 1280)
    if available(root, "登录"):
        editor(root, 0, Path("url.log").read_text().strip())
        editor(root, 1, "qatester")
        editor(root, 2, "test-only")
        push(root, "登录")
    push(root, "群聊与邀请")

    open_group(root, "QA Wide Group", "QA alpha history 072 seed")
    wait(lambda: received("alpha", 72), "wide Alpha read receipt")
    capture(root, "win-wide-full-history")
    scroll_top(root)
    push(root, "更早消息")
    wait(lambda: any(row.get("query", "").startswith("page=before&before=23") for row in events()), "older page before 23")
    wait(lambda: any(value == "QA alpha history 001 seed" for _, _, value, _, _ in children(root)), "older Alpha row 001 installed")
    capture(root, "win-wide-earlier-history")
    push(root, "最新消息")
    wait(lambda: contains(root, "QA alpha history 072 seed"), "returns to newest Alpha row")
    push(root, "返回")

    resize(root, 640)
    open_group(root, "QA Narrow Group", "QA beta history 063 seed")
    wait(lambda: received("beta", 63), "narrow Beta read receipt")
    capture(root, "win-narrow-full-history")
    push(root, "返回")

    resize(root, 1280)
    open_group(root, "QA Short Group", "QA short history 003 seed")
    verify_short(root)
    print("PASS Win32 1280/640, 50-row pages and older history, normal receipt, lost receipt and same-ID retry")


if __name__ == "__main__":
    verify()
