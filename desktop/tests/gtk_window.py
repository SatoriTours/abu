"""Wait for the visible X11 window of one GTK test process."""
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
