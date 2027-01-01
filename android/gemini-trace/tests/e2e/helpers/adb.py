"""Thin ADB command wrapper for E2E verification on Android devices."""

from __future__ import annotations

import subprocess
from dataclasses import dataclass


@dataclass
class AdbResult:
    returncode: int
    stdout: str
    stderr: str

    @property
    def ok(self) -> bool:
        return self.returncode == 0


class AdbClient:
    def __init__(self, serial: str, timeout: int = 15) -> None:
        self.serial = serial
        self.timeout = timeout

    def _run(self, *args: str, use_serial: bool = True, timeout: int | None = None) -> AdbResult:
        cmd = ["adb"]
        if use_serial and self.serial:
            cmd.extend(["-s", self.serial])
        cmd.extend(args)
        proc = subprocess.run(
            cmd,
            capture_output=True,
            text=True,
            timeout=timeout or self.timeout,
            check=False,
        )
        return AdbResult(returncode=proc.returncode, stdout=proc.stdout, stderr=proc.stderr)

    def connect(self) -> AdbResult:
        return self._run("connect", self.serial, use_serial=False)

    def is_connected(self) -> bool:
        res = self._run("get-state")
        return res.ok and res.stdout.strip() == "device"

    def shell(self, *args: str, timeout: int | None = None) -> AdbResult:
        return self._run("shell", *args, timeout=timeout)

    def dump_ui_xml(self) -> str:
        res = self._run("exec-out", "uiautomator", "dump", "/dev/tty", timeout=20)
        if not res.ok:
            raise RuntimeError(f"uiautomator dump failed: {res.stderr.strip() or res.stdout.strip()}")
        return res.stdout

    def dumpsys_accessibility(self) -> str:
        return self.shell("dumpsys", "accessibility").stdout

    def dumpsys_window(self) -> str:
        return self.shell("dumpsys", "window", "windows").stdout

    def swipe(self, x1: int, y1: int, x2: int, y2: int, duration_ms: int = 300) -> AdbResult:
        return self.shell("input", "swipe", str(x1), str(y1), str(x2), str(y2), str(duration_ms))

    def tap(self, x: int, y: int) -> AdbResult:
        return self.shell("input", "tap", str(x), str(y))

    def launch_package(self, package: str) -> AdbResult:
        return self.shell("monkey", "-p", package, "-c", "android.intent.category.LAUNCHER", "1")

    def start_activity(self, component: str) -> AdbResult:
        return self.shell("am", "start", "-n", component)

    def force_stop(self, package: str) -> AdbResult:
        return self.shell("am", "force-stop", package)

    def set_night_mode(self, enabled: bool) -> AdbResult:
        return self.shell("cmd", "uimode", "night", "yes" if enabled else "no")

    def get_font_scale(self) -> float | None:
        res = self.shell("settings", "get", "system", "font_scale")
        if not res.ok:
            return None
        raw = res.stdout.strip()
        try:
            return float(raw)
        except ValueError:
            return None

    def set_font_scale(self, scale: float) -> AdbResult:
        return self.shell("settings", "put", "system", "font_scale", f"{scale:.2f}")

    def logcat_recent(self, tag: str | None = None, lines: int = 200) -> str:
        args = ["logcat", "-d", "-t", str(lines)]
        if tag:
            args.extend(["-s", f"{tag}:*"])
        return self.shell(*args).stdout
