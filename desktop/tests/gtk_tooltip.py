"""Tooltip regression: colours, live text and visibility.

Run inside Xvfb with an abuLoopback build and the reference window from
tests/gtk_tooltip_ref.c.

Colour: an icon-only button must show the same tooltip foreground the stock
GTK theme gives the same text, instead of the application palette. The popup
is the window the toolkit really creates; its background is the modal colour
and the glyph is the colour furthest from it in contrast, so dark tooltips
with light text and light tooltips with dark text both work. The dark polarity
pins the built-in Default theme and the light polarity a generated LightTip
theme (background #fffbe6, text #1a1a1a), so an inherited GTK_THEME cannot make
both sides equal.

Text and visibility: Leaf reuses the button widget and only rewrites its hidden
label or its visibility, so the tooltip must follow both. The theme button must
read 深色外观 / 浅色外观 / 深色外观, the history button must gain 历史记录 when the
same window narrows to 420 and lose it when it widens again, the send button
must read 发送 / 提醒草案 / 发送 again, and visible labels must stay free of
tooltips. Observing that chain must not send anything.
"""
import ctypes as c
import os
import shutil
import subprocess
import sys
import tempfile
import threading
import time

from gtk_window import Viewport, wait_for_window

x = c.CDLL("libX11.so.6")
x.XOpenDisplay.restype = c.c_void_p
x.XGetImage.restype = c.c_void_p
x.XDefaultRootWindow.restype = c.c_ulong
x.XDestroyImage.argtypes = [c.c_void_p]
x.XDisplayWidth.argtypes = [c.c_void_p, c.c_int]
x.XDisplayHeight.argtypes = [c.c_void_p, c.c_int]
x.XQueryTree.argtypes = [c.c_void_p, c.c_ulong, c.POINTER(c.c_ulong), c.POINTER(c.c_ulong),
                         c.POINTER(c.POINTER(c.c_ulong)), c.POINTER(c.c_uint)]
x.XGetGeometry.argtypes = [c.c_void_p, c.c_ulong, c.POINTER(c.c_ulong), c.POINTER(c.c_int),
                           c.POINTER(c.c_int), c.POINTER(c.c_uint), c.POINTER(c.c_uint),
                           c.POINTER(c.c_uint), c.POINTER(c.c_uint)]
display = c.c_void_p(x.XOpenDisplay(None))
root = x.XDefaultRootWindow(display)

LIGHT_THEME = """@import url("resource:///org/gtk/libgtk/theme/Default/Default-light.css");
tooltip, tooltip.background { background-color: #fffbe6; background-image:none; color:#1a1a1a; border:1px solid #888888; box-shadow:none; }
"""


def xd(*args, data=None):
    return subprocess.check_output(["xdotool", *map(str, args)], input=data,
                                   timeout=5).decode().strip()


def screen():
    w = x.XDisplayWidth(display, 0)
    h = x.XDisplayHeight(display, 0)
    raw = c.c_void_p(x.XGetImage(display, root, 0, 0, w, h, -1, 2))
    data = c.string_at(c.c_void_p.from_address(raw.value + 16), 4 * w * h)
    x.XDestroyImage(raw)
    return w, h, data


def children():
    n = c.c_uint()
    kids = c.POINTER(c.c_ulong)()
    xroot = c.c_ulong()
    parent = c.c_ulong()
    assert x.XQueryTree(display, root, c.byref(xroot), c.byref(parent), c.byref(kids),
                        c.byref(n))
    return [kids[i] for i in range(n.value)]


def geometry(window):
    xroot, gx, gy = c.c_ulong(), c.c_int(), c.c_int()
    gw, gh, bw, depth = c.c_uint(), c.c_uint(), c.c_uint(), c.c_uint()
    assert x.XGetGeometry(display, window, c.byref(xroot), c.byref(gx), c.byref(gy),
                          c.byref(gw), c.byref(gh), c.byref(bw), c.byref(depth))
    return gx.value, gy.value, gw.value, gh.value


def lum(rgb):
    def channel(v):
        v /= 255.0
        return v / 12.92 if v <= 0.04045 else ((v + 0.055) / 1.055) ** 2.4
    return 0.2126 * channel(rgb[0]) + 0.7152 * channel(rgb[1]) + 0.0722 * channel(rgb[2])


def contrast(a, b):
    high, low = max(lum(a), lum(b)), min(lum(a), lum(b))
    return (high + 0.05) / (low + 0.05)


def pixel(w, data, px, py):
    i = (py * w + px) * 4
    return data[i + 2], data[i + 1], data[i]


def popup_colors(w, data, box):
    """Background is the modal colour of the popup interior; the glyph is the
    colour furthest from it in contrast, in either polarity. The frame and the
    rounded corners are trimmed, and rare colours (noise, subpixel fringes) are
    ignored, so neither a bright border nor a corner artefact can pass for text.
    """
    gx, gy, gw, gh = box
    inset = max(2, round(min(gw, gh) * 0.15))
    counts = {}
    total = 0
    for y in range(gy + inset, gy + gh - inset):
        for sx in range(gx + inset, gx + gw - inset):
            col = pixel(w, data, sx, y)
            counts[col] = counts.get(col, 0) + 1
            total += 1
    assert total > 40, ("popup too small to sample", box, total)
    background = max(counts, key=counts.get)
    seen = max(3, total // 500)
    glyph = max((col for col, n in counts.items() if n >= seen and col != background),
                key=lambda col: contrast(background, col))
    return background, glyph


def window_image(window, gw, gh):
    # The popup drawable itself: a root capture can show the app window
    # above the popup while Xvfb repaints without a compositor.
    raw = c.c_void_p(x.XGetImage(display, window, 0, 0, gw, gh, -1, 2))
    if not raw:
        return None
    data = c.string_at(c.c_void_p.from_address(raw.value + 16), 4 * gw * gh)
    x.XDestroyImage(raw)
    return data

def popup_profile(w, data, box, bins=16):
    # Text fingerprint of the popup interior: a column histogram of pixels
    # that differ from the interior background. It ignores the popup
    # position and any translucency behind it, and still separates
    # different labels because their glyph columns differ.
    gx, gy, gw, gh = box
    inset = max(4, round(min(gw, gh) * 0.25))
    colcount = [0] * (gw - 2 * inset)
    lums = []
    for y in range(gy + inset, gy + gh - inset):
        for x in range(gx + inset, gx + gw - inset):
            r, g, bl = pixel(w, data, x, y)
            lums.append(0.2126 * r + 0.7152 * g + 0.0722 * bl)
    background = sorted(lums)[len(lums) // 2]
    for index, value in enumerate(lums):
        if abs(value - background) > 40:
            colcount[index % len(colcount)] += 1
    buckets = [0] * bins
    for x, value in enumerate(colcount):
        buckets[min(bins - 1, x * bins // len(colcount))] += value
    return (len(colcount), sum(colcount), tuple(buckets))


def same_text(a, b):
    if a[0] != b[0] or len(a[2]) != len(b[2]):
        return False
    diffs = [abs(x - y) for x, y in zip(a[2], b[2])]
    return sum(diffs) <= 12 and max(diffs) <= 5


def focus(win):
    xd("windowfocus", win)


SCALE = [1.0]


def set_scale(win):
    geo = dict(line.split("=") for line in
               xd("getwindowgeometry", "--shell", win).splitlines())
    SCALE[0] = int(geo["WIDTH"]) / 1120.0


def at(value):
    return round(value * SCALE[0])


def park(win):
    xd("mousemove", x.XDisplayWidth(display, 0) - 6, x.XDisplayHeight(display, 0) - 6)
    time.sleep(.45)


def open_popup(win, gx, gy, expect=None):
    """Hover one widget and return background, glyph, box, crop, popup window
    and page luminance. With expect, one extra hover is allowed when the
    capture did not match yet, so a slow repaint cannot turn into a false
    text mismatch."""
    result = None
    for _ in range(2 if expect is not None else 1):
        park(win)
        known = set(children())
        xd("mousemove", "--window", win, gx - 2, gy)
        time.sleep(.1)
        xd("mousemove", "--window", win, gx, gy)
        deadline = time.monotonic() + 2.5
        while True:
            added = [(w, geometry(w)) for w in children() if w not in known]
            added = [(w, b) for w, b in added if b[2] > 20 and b[3] > 8]
            assert time.monotonic() < deadline, ("tooltip did not open", gx, gy, added)
            if added:
                break
            time.sleep(.05)
        assert len(added) == 1, ("unexpected popups", added)
        window, box = added[0]
        gw, gh = box[2], box[3]
        time.sleep(.35)   # let any tooltip fade finish before sampling
        profile = None
        for _ in range(12):
            data = window_image(window, gw, gh)
            if data is None:
                continue
            settled = popup_profile(gw, data, (0, 0, gw, gh))
            if settled == profile:
                break
            profile = settled
            time.sleep(.1)
        geo = dict(line.split("=") for line in
                   xd("getwindowgeometry", "--shell", win).splitlines())
        page = page_lum(win)
        result = popup_colors(gw, data, (0, 0, gw, gh)) + (box, profile, window, page)
        if expect is None or same_text(profile, expect):
            break
    return result


def popup_closed(win, window):
    park(win)
    deadline = time.monotonic() + 3
    while window in children():
        assert time.monotonic() < deadline, "tooltip stayed open"
        time.sleep(.05)


def expect_no_popup(win, gx, gy, label):
    park(win)
    known = set(children())
    xd("mousemove", "--window", win, gx, gy)
    time.sleep(1.2)
    added = [w for w in children() if w not in known]
    assert not added, (label, "unexpected tooltip", [geometry(w) for w in added])
    print("GTK no tooltip on visible text (%s) OK" % label, flush=True)


def close(app):
    app.terminate()
    app.wait(timeout=5)


def open_app(binary, env):
    app = subprocess.Popen([binary], env=env)
    win = wait_for_window(app)
    assert int(xd("getwindowpid", win)) == app.pid
    set_scale(win)
    focus(win)
    return app, win


def icons(win):
    geo = dict(line.split("=") for line in
               xd("getwindowgeometry", "--shell", win).splitlines())
    scale = int(geo["WIDTH"]) / 1120.0
    return (round(466 * scale), round(582 * scale)), (round(622 * scale), round(582 * scale))


def base_env(root):
    """Isolate the test from the caller: no inherited theme selection and a
    throwaway config directory, so a preset GTK_THEME cannot change either
    polarity and the daily GTK settings are never read or written."""
    env = dict(os.environ)
    for key in ("GTK_THEME", "GTK_DATA_PREFIX", "XDG_DATA_HOME"):
        env.pop(key, None)
    env["XDG_CONFIG_HOME"] = os.path.join(root, "config")
    return env


def light_theme_env(root):
    """A local LightTip theme: light tooltip, dark text. GTK looks for themes
    under the data prefix (and older releases under the XDG data dir), so both
    locations are populated and the app keeps the stock icon theme."""
    prefix = os.path.join(root, "prefix")
    data = os.path.join(root, "data")
    for base in (os.path.join(prefix, "share", "themes"), os.path.join(data, "themes")):
        target = os.path.join(base, "LightTip")
        os.makedirs(os.path.join(target, "gtk-4.0"), exist_ok=True)
        with open(os.path.join(target, "gtk-4.0", "gtk.css"), "w", encoding="ascii") as out:
            out.write(LIGHT_THEME)
        with open(os.path.join(target, "index.theme"), "w", encoding="ascii") as out:
            out.write("[Desktop Entry]\nType=X-GNOME-Metatheme\nName=LightTip\n")
    icons_dir = os.path.join(prefix, "share", "icons")
    if not os.path.exists(icons_dir) and os.path.isdir("/usr/share/icons"):
        os.symlink("/usr/share/icons", icons_dir)
    env = base_env(root)
    env.update(GTK_THEME="LightTip", GTK_DATA_PREFIX=prefix, XDG_DATA_HOME=data)
    return env


def check(label, colors, native):
    background, glyph, box = colors
    ratio = contrast(background, glyph)
    assert ratio >= 4.5, (label, "tooltip contrast %.2f" % ratio, box, background, glyph)
    assert max(abs(a - b) for a, b in zip(glyph, native)) <= 8, \
        (label, "tooltip foreground", glyph, "differs from theme", native)
    print("GTK tooltip %s background %s foreground %s contrast %.2f box %s OK"
          % (label, background, glyph, ratio, box), flush=True)
    return background


def polarity(name, env, native_binary):
    """Reference foreground from a plain GTK window, then the product tooltip in
    the same environment: light, night and light again."""
    reference = subprocess.Popen([native_binary], env=env)
    try:
        win = wait_for_window(reference, "AbuTooltipRef")
        assert int(xd("getwindowpid", win)) == reference.pid
        focus(win)
        geo = dict(line.split("=") for line in
                   xd("getwindowgeometry", "--shell", win).splitlines())
        native = open_popup(win, int(geo["WIDTH"]) // 2, int(geo["HEIGHT"]) // 2)[1]
    finally:
        close(reference)
    print("GTK %s native tooltip foreground %s" % (name, native), flush=True)

    app, win = open_app(sys.argv[1], env)
    try:
        icon, toggle = icons(win)
        light = open_popup(win, *icon)
        background = check(name + " light", light[:3], native)
        xd("mousemove", "--window", win, *toggle, "click", 1)
        night = open_popup(win, *icon)
        assert night[5] < light[5] - .2, ("night theme did not change the page", light[5], night[5])
        check(name + " night", night[:3], native)
        xd("mousemove", "--window", win, *toggle, "click", 1)
        again = open_popup(win, *icon)
        assert abs(again[5] - light[5]) < .05, "light theme did not come back"
        check(name + " light again", again[:3], native)
    finally:
        close(app)
    return background


def click(win, gx, gy):
    xd("mousemove", "--window", win, gx, gy, "click", 1)
    time.sleep(.5)


def type_text(text):
    xd("type", "--delay", "15", "--file", "-", data=text.encode())
    time.sleep(.2)


def type_chinese(text):
    for char in text:
        xd("key", "ctrl+shift+u", *list(format(ord(char), "x")), "Return")
    time.sleep(.4)


def login(win, url, name):
    click(win, at(467), at(263))
    type_text(url)
    click(win, at(451), at(342))
    type_text(name)
    click(win, at(452), at(418))
    type_text("test-only")
    click(win, at(600), at(505))


def page_lum(win):
    geo = dict(line.split("=") for line in
               xd("getwindowgeometry", "--shell", win).splitlines())
    shot = screen()
    return lum(pixel(shot[0], shot[2], int(geo["X"]) + 385, int(geo["Y"]) + 555))


def toggle_theme(win, gx, gy, before, darker):
    """Click the theme button and wait for the page to flip; one retry
    absorbs a click that landed while the button was moving."""
    for _ in range(2):
        click(win, gx, gy)
        deadline = time.monotonic() + 2.5
        while time.monotonic() < deadline:
            now = page_lum(win)
            if (now < before - .2) if darker else (now > before + .2):
                return now
            time.sleep(.1)
    return page_lum(win)

def resize(win, width, height):
    park(win)
    xd("windowsize", win, at(width), at(height))
    time.sleep(.8)


def dynamic_text(root):
    """Tooltips follow label text and visibility without rebuilding widgets."""
    import fixture

    with fixture.serve() as server:
        url = "http://127.0.0.1:%d" % server.server_port
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        probe = Viewport(root)
        app, win = open_app(sys.argv[1], dict(light_theme_env(root), **probe.env))

        def button(label):
            return probe.find(app, "button", label)

        def editor():
            row, = probe.controls(app, "edit")
            return probe.point(row)
        try:
            # A visible label is text, not an icon: it must never gain a tooltip.
            expect_no_popup(win, at(600), at(505), "login button")
            expect_no_popup(win, at(622), at(582), "login theme chip")
            login(win, url, "tooltip")
            deadline = time.monotonic() + 5
            while ("tooltip", "abu", "default") not in fixture.pages:
                assert app.poll() is None and time.monotonic() < deadline, fixture.calls
                time.sleep(.05)
            time.sleep(.6)
            # Same button and key: a text chip when wide, an icon when narrow.
            expect_no_popup(win, *button("历史"), "history chip")
            resize(win, 420, 740)
            narrow = open_popup(win, *button("历史记录"))
            popup_closed(win, narrow[4])
            resize(win, 1120, 740)
            expect_no_popup(win, *button("历史"), "history chip after widening")
            resize(win, 420, 740)
            narrow_again = open_popup(win, *button("历史记录"), expect=narrow[3])
            popup_closed(win, narrow_again[4])
            assert same_text(narrow_again[3], narrow[3]), (
                "history tooltip did not follow the visibility change", narrow[2], narrow_again[2])
            print("GTK history tooltip follows wide/narrow visibility box %s OK" % (narrow[2],),
                  flush=True)
            resize(win, 1120, 740)
            # Sidebar theme button, icon only: 深色外观 -> 浅色外观 -> 深色外观
            light = open_popup(win, *button("深色外观"))
            toggle_theme(win, *button("深色外观"), light[5], True)
            dark = open_popup(win, *button("浅色外观"))
            assert dark[5] < light[5] - .2, ("theme toggle did not apply", light[5], dark[5])
            toggle_theme(win, *button("浅色外观"), dark[5], False)
            light_again = open_popup(win, *button("深色外观"), expect=light[3])
            assert light_again[5] > dark[5] + .2, ("theme toggle did not return", light_again[5], dark[5])
            assert not same_text(light[3], dark[3]), ("theme tooltip did not follow the label", light[2], dark[2])
            assert same_text(light[3], light_again[3]), ("theme tooltip did not return", light[2], light[3], light_again[2], light_again[3])
            print("GTK theme tooltip follows 深色外观/浅色外观/深色外观 box %s OK" % (light[2],),
                  flush=True)
            # Send button: 发送 -> 提醒草案 -> 普通消息 back to 发送
            click(win, *editor())
            type_text("hello")
            expect_no_popup(win, *button("发送"), "wide labeled send")
            resize(win, 420, 740)
            normal = open_popup(win, *button("发送"))
            assert fixture.calls.count(("POST", "/api/chat/messages")) == 0
            click(win, *editor())
            xd("key", "ctrl+a", "BackSpace")
            type_chinese("提醒我明天下午三点开会")
            time.sleep(.5)
            reminder = open_popup(win, *button("提醒草案"))
            assert reminder[2][2] > normal[2][2] + 8, (
                "send tooltip did not follow the reminder label", normal[2], reminder[2])
            assert not same_text(reminder[3], normal[3]), ("send tooltip text unchanged", normal[2], reminder[2])
            click(win, *button("普通消息"))
            time.sleep(.4)
            ordinary = open_popup(win, *button("发送"), expect=normal[3])
            assert same_text(ordinary[3], normal[3]), (
                "send tooltip did not return after 普通消息", normal[2], ordinary[2])
            assert fixture.calls.count(("POST", "/api/chat/messages")) == 0, fixture.calls
            print("GTK send tooltip follows 发送/提醒草案/普通消息 box %s/%s OK"
                  % (normal[2], reminder[2]), flush=True)
            # After 普通消息 the same draft is sent once, with one reply stream.
            click(win, *button("发送"))

            def posted():
                return (fixture.calls.count(("POST", "/api/chat/messages")),
                        fixture.calls.count(("POST", "/api/chat/replies/stream")))

            deadline = time.monotonic() + 8
            while posted() < (1, 1):
                assert app.poll() is None and time.monotonic() < deadline, (posted(), fixture.calls)
                time.sleep(.05)
            sent = [row for rows in fixture.pages.values() for row in rows
                    if row.get("content") == "提醒我明天下午三点开会"]
            assert len(sent) == 1, sent
            while sent[0].get("replyStatus") != "completed":
                assert app.poll() is None and time.monotonic() < deadline, sent[0]
                time.sleep(.05)
            time.sleep(.4)
            assert posted() == (1, 1), (posted(), fixture.calls)
            assert not [call for call in fixture.calls if call[1].startswith("/api/tasks")], \
                fixture.calls
            print("GTK ordinary message: one message POST and one reply stream, no task write OK",
                  flush=True)
        finally:
            close(app)
            server.shutdown()
            thread.join(timeout=3)


if __name__ == "__main__":
    workdir = tempfile.mkdtemp(prefix="abu-tooltip-")
    try:
        default = polarity("default", dict(base_env(workdir), GTK_THEME="Default"), sys.argv[2])
        light = polarity("LightTip", light_theme_env(workdir), sys.argv[2])
        assert lum(light) > lum(default) + .3, ("LightTip tooltip stayed dark", default, light)
        dynamic_text(workdir)
    finally:
        shutil.rmtree(workdir, ignore_errors=True)
    print("GTK tooltip colours, live text and visibility OK", flush=True)
