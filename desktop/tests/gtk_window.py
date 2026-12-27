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
    def __init__(self, directory, markers="fixture"):
        self.path = Path(directory) / "viewport"
        self.env = dict(LD_PRELOAD=os.environ["ABU_GTK_PROBE"],
                        ABU_DOC_VIEWPORT=str(self.path), ABU_DOC_MARKERS=markers)

    def read(self, app):
        self.path.unlink(missing_ok=True)
        if isinstance(app, int):
            os.kill(app, signal.SIGUSR1)
        else:
            app.send_signal(signal.SIGUSR1)
        deadline = time.monotonic() + 2
        while not self.path.exists():
            assert time.monotonic() < deadline, "GTK viewport snapshot missing"
            time.sleep(.025)
        return [line.split("\t") for line in self.path.read_text().splitlines()]

    def controls(self, app, kind, caption=None):
        return sorted((row for row in self.read(app) if len(row) == 11 and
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
