"""Wait for the visible X11 window of one GTK test process."""
import os
from pathlib import Path
import signal
import subprocess
import time


def wait_for_window(process, name="Abu", timeout=6):
    deadline = time.monotonic() + timeout
    command = ["xdotool", "search", "--onlyvisible", "--all",
               "--pid", str(process.pid), "--name", name]
    while True:
        if process.poll() is not None:
            raise AssertionError(f"{name} exited with {process.returncode} before opening a window")
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise AssertionError(f"No visible {name} window for PID {process.pid} after {timeout}s")
        result = subprocess.run(command, text=True, capture_output=True, timeout=remaining)
        if result.returncode == 0:
            window, = result.stdout.splitlines()
            return window
        # xdotool search returns 1 with empty output when there are no matches.
        if result.returncode != 1 or result.stderr:
            raise RuntimeError(f"xdotool search failed ({result.returncode}): {result.stderr}")
        time.sleep(.1)


class Viewport:
    """Locate controls via the read-only native observer, then use real input."""
    def __init__(self, directory, markers="fixture", preload=None, *, modals=False):
        self.path = Path(directory) / "viewport"
        self.scale = 1
        self.window = None
        self.env = dict(LD_PRELOAD=preload or os.environ["ABU_GTK_PROBE"],
                        ABU_DOC_VIEWPORT=str(self.path), ABU_DOC_MARKERS=markers)
        if modals:
            self.env["ABU_GTK_MODAL_VIEW"] = "1"

    def read(self, app, *, modal=False):
        self.path.unlink(missing_ok=True)
        if isinstance(app, int):
            os.kill(app, signal.SIGUSR1)
        else:
            app.send_signal(signal.SIGUSR1)
        deadline = time.monotonic() + 2
        while not self.path.exists():
            assert time.monotonic() < deadline, "GTK viewport snapshot missing"
            time.sleep(.025)
        rows = []
        selected = False
        self.window = None
        for line in self.path.read_text().splitlines():
            row = line.split("\t")
            if row[0] == "window":
                selected = (row[3] == "1") == modal
                if selected:
                    self.window, self.scale = row[1], int(row[2])
            elif selected:
                rows.append(row)
        return rows

    def controls(self, app, kind, caption=None, *, modal=False):
        return sorted((row for row in self.read(app, modal=modal) if len(row) == 11 and
                       row[0] == kind and (caption is None or row[-1] == caption) and
                       int(row[7]) > 5 and int(row[8]) > 5),
                      key=lambda row: (int(row[2]), int(row[1])))

    @staticmethod
    def point(row):
        return int(row[5]) + int(row[7]) // 2, int(row[6]) + int(row[8]) // 2

    def find(self, app, kind, caption):
        rows = self.controls(app, kind, caption)
        assert len(rows) == 1, (kind, caption, rows)
        return self.point(rows[0])

    def ready(self, app, kind, caption=None, *, enabled=True, modal=False):
        """Wait for one mapped and allocated control, with optional sensitivity."""
        deadline = time.monotonic() + 4
        while True:
            rows = self.controls(app, kind, caption, modal=modal)
            if len(rows) == 1 and (enabled is None or (rows[0][9] == "1") == enabled):
                return rows[0]
            if time.monotonic() >= deadline:
                raise AssertionError((kind, caption, enabled, self.controls(app, kind, modal=modal)))
            time.sleep(.05)

    def pixels(self, x, y):
        return x * self.scale, y * self.scale

    def click(self, app, window, kind, caption=None, *, enabled=True, modal=False):
        row = self.ready(app, kind, caption, enabled=enabled, modal=modal)
        subprocess.run(["xdotool", "mousemove", "--window", self.window if modal else str(window),
                        *map(str, self.pixels(*self.point(row))), "click", "1"],
                       check=True, timeout=3)


def login(probe, app, window, url, username, password="test-only"):
    """Submit the actual login form, including when the server field is prefilled."""
    for placeholder, value in (("https://abu.example.com", url),
                               ("家庭账号", username), ("家庭账号密码", password)):
        probe.click(app, window, "entry", placeholder)
        subprocess.run(["xdotool", "key", "ctrl+a", "BackSpace", "type",
                        "--delay", "9", "--file", "-"], input=value.encode(),
                       check=True, timeout=3)
    probe.click(app, window, "button", "登录")
