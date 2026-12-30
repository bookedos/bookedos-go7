# SPDX-License-Identifier: AGPL-3.0-only
"""What a session's log needs when something goes wrong: the computer, the USB connection and the device (2026-12-04: the
first users' logs did not say which storage chip refused, over what connection, or what its loader answered). People post
these logs in public, so they never hold a serial number or the name of the computer's user: see scrub()."""
import logging
import os
import platform
import re
import socket
import sys
from pathlib import Path

SPEEDS = {1: "low speed (1.5 Mbit/s)", 2: "full speed (12 Mbit/s)", 3: "USB 2 (480 Mbit/s)", 4: "USB 3 (5 Gbit/s)",
          5: "USB 3 (10 Gbit/s)"}

# asked of the running device before it restarts into EDL mode; never a serial number, an account or a network
PROPS = ("ro.product.brand", "ro.product.model", "ro.product.device", "ro.build.display.id", "ro.build.version.release",
         "ro.build.version.incremental", "ro.booxos.build", "ro.boot.slot_suffix", "ro.boot.flash.locked",
         "sys.oem_unlock_allowed", "ro.boot.vbmeta.device_state", "ro.boot.verifiedbootstate", "ro.boot.veritymode", "ro.crypto.state",
         "sys.usb.state", "sys.boot_completed")


def home_forms() -> list:
    out = set()
    for h in (str(Path.home()), os.environ.get("USERPROFILE", ""), os.environ.get("HOME", "")):
        if len(h.strip("/\\")) > 3:
            out |= {h, h.replace("\\", "/"), h.replace("\\", "\\\\")}
    return sorted(out, key=len, reverse=True)


_SERIALS = [
    (re.compile(r"\b(\d{1,3}):(\d{6,10})\b"), lambda m: f"{m[1]}:...{m[2][-3:]}"),                    # a unit: maker:serial
    (re.compile(r"(?i)(serial(?:[ _]?num(?:ber)?)?[\"']?\s*[:=]\s*[\"']?)(0x)?[0-9a-f]{5,}(\s*\(0x[0-9a-f]+\))?"), r"\1..."),
    # a user's folder: a name with spaces in it up to the next separator ("C:\\Users\\Jane Doe\\Desktop" kept " Doe" until
    # 2026-12-25), else one word
    (re.compile(r"(?i)(/Users|/home|[A-Z]:\\Users)([/\\])(?:[^/\\\r\n\"']+(?=[/\\])|[^/\\\s\"']+)"), r"\1\2..."),
]


def scrub(s: str, homes=home_forms()) -> str:
    for h in homes:
        s = s.replace(h, "~")
    for pat, new in _SERIALS:
        s = pat.sub(new, s)
    return s


def computer(folder: Path) -> list:
    import shutil
    lines = [f"computer: {platform.platform()}, {platform.machine()}, {os.cpu_count()} cores, memory {memory()}",
             f"Python {platform.python_version()} {'64' if sys.maxsize > 2**32 else '32'}-bit, text {sys.stdout.encoding}"]
    try:
        import txlog
        kind = txlog.volume_kind(folder)
    except Exception as e:  # noqa: BLE001 the log is best effort
        kind = f"unknown ({type(e).__name__})"
    try:
        d = shutil.disk_usage(folder)
        lines.append(f"drive of this folder: {kind}, {d.free >> 30} of {d.total >> 30} GB free, path length {len(str(folder))}")
    except OSError as e:
        lines.append(f"drive of this folder: {kind}, {e}")
    return lines


def memory() -> str:
    try:
        if sys.platform == "win32":
            import ctypes

            class Status(ctypes.Structure):
                _fields_ = [("length", ctypes.c_ulong), ("load", ctypes.c_ulong)] + [(n, ctypes.c_ulonglong) for n in (
                    "total", "free", "page_total", "page_free", "virtual_total", "virtual_free", "extended")]
            st = Status(length=ctypes.sizeof(Status))
            ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(st))
            return f"{st.total >> 30} GB ({st.free >> 30} GB free)"
        return f"{os.sysconf('SC_PAGE_SIZE') * os.sysconf('SC_PHYS_PAGES') >> 30} GB"
    except Exception:  # noqa: BLE001
        return "unknown"


def usb(d) -> dict:
    """How a USB device is connected, from the bus's own data (nothing is sent to it)."""
    out = {}
    try:
        out["id"] = f"{d.idVendor:04x}:{d.idProduct:04x}"
        out["speed"] = SPEEDS.get(d.speed, str(d.speed))
        ports = d.port_numbers
        if ports:
            out["hubs"] = len(ports) - 1        # some computers have one built in
    except Exception as e:  # noqa: BLE001
        out["error"] = f"{type(e).__name__}: {e}"[:120]
    return out


def usb_words(u: dict) -> str:
    hubs = u.get("hubs")
    return ", ".join([u.get("speed", "speed unknown")] + ([] if hubs is None else ["no hub" if not hubs else f"through {hubs} hub{'s' * (hubs > 1)}"])
                     + ([u["error"]] if "error" in u else []))


def device(shell) -> list:
    """The running device's own description, through adb. shell(text) returns what the command printed."""
    asked = "; ".join(f"echo {p}=$(getprop {p})" for p in PROPS)
    got = [l.strip() for l in shell(asked).splitlines() if "=" in l and l.split("=")[0] in PROPS]
    battery = [l.strip() for l in shell("dumpsys battery").splitlines() if l.strip().split(":")[0] in ("level", "status", "USB powered", "AC powered", "voltage", "temperature")]
    space = shell("df -h /data").splitlines()[-1:]
    return (["device: " + ", ".join(got)] if got else []) + (["battery: " + ", ".join(battery)] if battery else []) + \
        ([f"device storage: {' '.join(space[0].split())}"] if space and "/data" in space[0] else [])


class ToolMessages(logging.Handler):
    """The flashing tool's own messages (its loader's refusals among them), into the session's log and off the screen."""
    LIMIT = 2000

    def __init__(self, log):
        super().__init__(logging.INFO)
        self.log_line, self.count = log, 0

    def emit(self, record):
        text = record.getMessage().strip()
        if text and self.count < self.LIMIT:
            self.count += 1
            self.log_line(f"[{record.name.rsplit('.', 1)[-1]}] {text}")


def listen(log):
    """After the tool is imported: its loggers answer to this session's log only."""
    root = logging.getLogger()
    for h in list(root.handlers):
        if isinstance(h, (logging.StreamHandler, ToolMessages)) and not isinstance(h, logging.FileHandler):
            root.removeHandler(h)
    root.addHandler(ToolMessages(log))


def adb_server(port: int = 5037) -> str:
    """"running" or "not running": whether an adb server listens on this computer, ours or another program's. One that
    runs at the first start makes the device ask "Allow USB debugging?" in front of setup. Nothing is sent to it."""
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=1):
            return "running"
    except OSError:
        return "not running"
