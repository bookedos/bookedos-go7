#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""
BookedOS installer for the Boox Go 7.

One folder, one menu, four jobs:

  1. Back up    the device over the EDL connection: everything (the Android system, the boot and
                verified-boot partitions, and the personal data: apps, settings, notes, books) or
                the system only. Nothing on the device changes.
  2. Restore    a backup taken by this installer, onto the device it was taken from.
  3. Heal       the stock Onyx firmware over USB debugging: remove the Onyx cloud, store, updater
                and telemetry apps and point time, connectivity checks and DNS at neutral services.
  4. Upgrade    to BookedOS (Android 17).

Everything it needs is inside this folder: the EDL tool (github.com/bkerler/edl, GPL-3.0) with the
four small Python packages it uses, the USB library for macOS and Windows, a Python for macOS, the
device loader and the BookedOS image. Nothing is downloaded and nothing is installed on the
computer (Linux asks once to let the user reach the device over USB). It writes only inside this
folder, or into a backup folder the user names.

Every byte is checked:
  - backups: each partition is read, compressed, and compared with the device's own SHA-256 of its
    flash (when the device cannot answer, it is read a second time and both reads must agree); the
    archives are checked again before the backup is called complete and again before a restore;
  - writes: each one is checked the same way before the next step, and the device is never
    restarted after a step that did not check out;
  - nothing is written to a device that is not a Boox Go 7, to a different Go 7 than the backup's,
    or, for BookedOS, to a Go 7 whose Onyx firmware or boot slot is not the one BookedOS was built for.

Run:  double-click "Start on Mac.command" or "Start on Windows.bat", or  sh start-on-linux.sh  (Linux)
      python3 bookedos.py --dry-run   every job against a pretend device; nothing real is touched
"""
from __future__ import annotations

import base64
import hashlib
import json
import os
import platform
import queue
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import threading
import time
import traceback
import zlib
from pathlib import Path

# The starters run Python isolated (-I), which leaves this folder off the import path: put it there, so the installer's
# own wholedisk.py is found (2026-11-18: the whole-device Restore stopped with "No module named 'wholedisk'").
sys.path.insert(0, str(Path(__file__).resolve().parent))
import diag  # noqa: E402
if __name__ == "__main__":
    # wholedisk.py imports this module as "bookedos": one module, so its errors are this file's errors
    sys.modules.setdefault("bookedos", sys.modules[__name__])

VERSION = "3.25"
HERE = Path(__file__).resolve().parent
# The kit a person downloads shows only the starters, README.md, backups and logs at its top; this file, the tests and
# the payload sit in its installer-files folder. What the person keeps (backups, logs, the fetched loader, resume
# state) lives at the top either way, so a kit from before the move keeps its backups where they were.
ROOT = HERE.parent if HERE.name == "installer-files" else HERE
PAYLOAD = HERE / "payload"
RUNTIME = PAYLOAD / "runtime"                 # the EDL tool and its USB packages (pure Python)
SITE = RUNTIME / "site"
LIBUSB_MACOS = RUNTIME / "macos" / "libusb-1.0.dylib"
PAYLOAD_SUMS = PAYLOAD / "payload.sha256"     # every file the installer runs on, with its hash
LOADER = PAYLOAD / "go7_loader.bin"          # older kits carried it; new ones fetch it (LOADER_URL)
LOADER_SHA = "1eadbcd4c5e64d7f7ae6b13f51f548148d53c7163fe960e50840e03daa742e73"
# The Go 7's Firehose loader belongs to the chip maker, so BookedOS does not ship it. The same file is in B. Kerler's
# public loader collection; it is fetched from one fixed commit and used only if its SHA-256 is the one above.
LOADER_URL = ("https://raw.githubusercontent.com/bkerler/Loaders/afb01ac1de3a2c2dbb7a622a04706c4899ff9a08/"
              "lenovo_motorola/0000000000000000_bdaf51b59ba21d8a_fhprg.bin")
LOADER_MAX = 4 << 20                          # a loader file is under a megabyte; nothing bigger is looked at
UDEV_RULE = PAYLOAD / "51-edl.rules"
IMAGE_DIR = PAYLOAD / "bookedos-image"
BACKUPS = ROOT / "backups"
LOGS = ROOT / "logs"
STATE = ROOT / ".state"
TOOLS = ROOT / ".tools"
# The firmware profile's signing keys (tools/release/make_profile.py): {key id: base64 DER public key}. A profile signed
# by any other key is refused. MAINTAINER_KEYS (a file a maintainer puts in .state on their own computer, never in the
# kit) admits a profile bound to one unit: qualifying a new Onyx firmware on the maintainer's own tablet.
PROFILE_KEYS = {   # profile-1 (2026-12-02, P-256; private half only in the maintainer's key folder and keychain, never in the kit)
    "cc283c40c2648bcecb7bc6693a98914b7e02f938661766bcd83aaabeb4f8a536":
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE4XRHcmtPhZtH42qUyX05JxN5tn8gALQx/hrWkV8qoefF3Nnnf3VpwAuXXgSC3avX0uiKlM1goKqGoh8pDb01VQ==",   # gitleaks:allow (a public key)
}
MAINTAINER_KEYS = STATE / "maintainer-keys.json"

PLATFORM_TOOLS = {
    "darwin": "https://dl.google.com/android/repository/platform-tools-latest-darwin.zip",
    "win32": "https://dl.google.com/android/repository/platform-tools-latest-windows.zip",
    "linux": "https://dl.google.com/android/repository/platform-tools-latest-linux.zip",
}

# ---- Bootloader unlock (menu "Unlock the bootloader") --------------------------------------------------------------
# An advanced, device-erasing step for Go 7s that ship LOCKED and will not take `fastboot flashing unlock` on their
# stock bootloader. It follows xevxx's documented method (a Go 7 BW owner, Onyx 4.3.1-rel 2026-11-13, the build we ship
# over): over EDL, write a modified abl (AuroraWright's, built for the Note Air5 C) to abl_a and abl_b so the stock
# bootloader's unlock refusal and unlocked-bootloader warning are skipped; reboot; over fastboot run `flashing unlock`
# + `flashing unlock_critical`, confirm with `oem device-info`, and erase userdata; then (optional) put the original
# abl back from the backup, which on the author's device kept both unlock flags true.
# BookedOS never bundles this third-party bootloader and never writes an unverified one: the image is PINNED by sha256
# and either found beside the installer or fetched and checked against the pin (as the EDL loader is). There is a real
# risk of bricking the tablet; the step wipes it and asks the owner to type UNLOCK first. No release gate was run on a
# locked device (the owner has none); the owner's instruction is to ship it with the at-your-own-risk warning.
UNLOCK_ABL_SHA256 = "60ca60d7ccc6288b939b1f0e822c437ffc94dc8aa9078ac68297439862385dcb"  # xevxx's ablmod.img, as used
UNLOCK_ABL_SIZE = 151_552        # written to the start of each 1 MiB abl partition; the rest of the partition is left
UNLOCK_ABL_NAMES = ("abl_a", "abl_b")
# Where the image is fetched when it is not beside the installer. A mutable third-party URL: the PIN, not the URL, is
# what makes it safe (a changed file fails the check and nothing is written). The owner may instead drop ablmod.img or
# ablmod.zip beside the installer, or point this at a copy they host.
UNLOCK_ABL_URL = "https://raw.githubusercontent.com/xevxx/snippets/main/ablmod.zip"
UNLOCK_ABL_LOCAL = ("ablmod.img", "ablmod.zip")   # looked for in the installer folder, then the kit root
UNLOCK_ABL_MAX = 4 << 20         # a fetched zip or image larger than this is refused before it is read into memory

# Why an unlock run ended, for the log and the closing message (like install.REASONS). The owner reads the state back
# off the tablet; these only record what this computer saw.
UNLOCK_REASONS = {
    "already": "the bootloader was already unlocked; nothing was changed",
    "flashed": "the modified bootloader was written to both slots and read back",
    "unlocked": "fastboot reported the bootloader unlocked",
    "wiped": "personal data was erased",
    "switch_off": "OEM unlocking was off on the tablet; nothing was changed",
    "no_restart": "the tablet did not confirm a restart command",
    "restored": "the original bootloader was put back from the backup",
    "no_adb": "the tablet did not come back on adb after the bootloader was written",
    "no_fastboot": "the tablet did not reach fastboot mode",
    "unlock_refused": "fastboot did not report the bootloader unlocked after the unlock command",
}

USB_VID, PID_EDL, PID_DUMP = 0x05C6, 0x9008, 0x900E
SECTOR = 512                     # the Go 7 is eMMC; the tool addresses it in 512-byte sectors
CHUNK = 1 << 30                  # the unit of byte-level checking: one SHA-256 per GiB, ours against the device's
# The loader's own checksum (getsha256digest) is not asked for. On 2026-11-11 a 1 GiB request timed out on a Go 7
# and left its loader in "Sahara error state" (USB Overflow on every later connection) until the EDL cable steps were
# done again. Every byte is proved by reading it back instead (two reads that agree for a backup, a read-back after a
# write). Turn it on only after a size has been proved safe on the device.
DEVICE_DIGEST = False

# The partitions an upgrade touches or a restore puts back, with the exact sizes of the Go 7's
# partition table (an unexpected table means another device: nothing is written).
PARTITIONS = [
    ("super",           6_442_450_944),
    ("vbmeta_a",        65_536),
    ("vbmeta_b",        65_536),
    ("vbmeta_system_a", 65_536),
    ("vbmeta_system_b", 65_536),
    ("boot_a",          100_663_296),
    ("boot_b",          100_663_296),
    ("dtbo_a",          25_165_824),
    ("dtbo_b",          25_165_824),
    ("misc",            1_048_576),
    ("metadata",        16_777_216),
]
SIZES = dict(PARTITIONS)
USERDATA = "userdata"
DEVINFO, DEVINFO_SIZE = "devinfo", 4096
USERDATA_TYPICAL = 52_848_082_432   # the Go 7's personal data partition (for estimates before the device is read)
READ_MBPS = 17.0                 # what the Go 7 delivers over EDL, measured; for time estimates only
BACKUP_FORMAT = 3

# Rule A (docs/specs/WEB-INSTALLER.md section 5a): every command of an operation runs on a connection whose unit was
# confirmed in that same connection. The EDL tool runs once per command, so the installer passes the unit it confirmed
# at the start of the operation, and the tool (run_bundled_edl) checks the storage's maker and serial on its own new
# connection before it sends anything; another unit, or none reported, gets nothing. These options are the installer's
# own and are taken off before the tool reads its command line.
EXPECT_OPT = "--bookedos-expect="
MODEL_OPT = "--bookedos-model="
# The model check before any loader byte (Sahara command mode: hardware id and signing-key hash). Shipped OFF: the values
# that tell the Go 7 from other models in flashing mode are qualified on hardware first (WEB-INSTALLER.md milestone 2).
# Seen in this project's logs, not yet qualified: hwid 0013f0e100000000, pkhash d40eee56f3194665.
MODEL_CHECK = False
GO7_MODEL = ""   # "hwid=<16 hex>,pkhash=<16 hex>" once qualified

# What "stock" means (round 1 finding 4 of the web installer reviews): not one vbmeta header field, but the boot chain
# equal to a known stock build, byte for byte. The hashes come from the 2026-09-05 stock backup of a Go 7 on Onyx 4.2.
STOCK_BUILDS = {
    "Onyx 4.2, 2026-04-21 (Android 13)": {
        "boot_a": "167c9eb9de28df8ae91fb85622e0e1752a38149e19e9a866a13875d8bc9c0d82",
        "dtbo_a": "ca71a373c6eedefbec66a31de4646793ac759fa8f257cb533d30a50c77f2ed74",
        "vbmeta_a": "bd0a1e60f1beca5a3fdaee0117fa354eb983050c64a3513ca86643fc9c96afee",
        "vbmeta_system_a": "c9a8aef45bb1b9ceda44246dcf2cc36494e94a6bebb440d458e76c9d5617d056",
    },
}
BOOT_CHAIN = ("boot_a", "dtbo_a", "vbmeta_a", "vbmeta_system_a")
SAFE_FILE = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,120}")   # an archive name a backup may name: no folders, no ..

# Heal: the Onyx packages that talk to Onyx's cloud, store, updater or collect usage, and the
# settings that point the stock firmware at neutral services instead of Onyx's.
HEAL_PACKAGES = [
    ("com.onyx.android.ksync",           "Onyx cloud sync"),
    ("com.onyx.igetshop",                "Onyx store"),
    ("com.onyx.android.onyxotaservice",  "Onyx firmware updater"),
    ("com.onyx.aiassistant",             "Onyx cloud AI assistant"),
    ("com.onyx.appmarket",               "Onyx app market"),
    ("com.onyx.mail",                    "Onyx mail client"),
    ("com.onyx.easytransfer",            "send2boox transfer"),
    ("com.onyx.android.production.test", "factory test"),
    ("com.onyx.calculator",              "Onyx calculator"),
    ("com.onyx.clock",                   "Onyx clock"),
    ("com.onyx.gallery",                 "Onyx gallery"),
    ("com.onyx.musicplayer",             "Onyx music player"),
    ("com.onyx.voicerecorder",           "Onyx voice recorder"),
    ("com.onyx.kime",                    "Onyx Chinese keyboard"),
    ("com.onyx.latinime",                "Onyx keyboard"),
]
HEAL_KEYBOARDS = {"com.onyx.kime", "com.onyx.latinime"}
HEAL_SETTINGS = [
    ("ntp_server",                 "pool.ntp.org"),
    ("ntp_server_2",               "time.cloudflare.com"),
    ("captive_portal_http_url",    "http://connectivitycheck.gstatic.com/generate_204"),
    ("captive_portal_https_url",   "https://connectivitycheck.gstatic.com/generate_204"),
    ("captive_portal_fallback_url", "http://www.google.com/gen_204"),
    ("captive_portal_mode",        "1"),
    ("private_dns_mode",           "hostname"),
    ("private_dns_specifier",      "dns.quad9.net"),
]

BANNER = r"""
   ____              _            _  ___  ____
  | __ )  ___   ___ | | _____  __| |/ _ \/ ___|
  |  _ \ / _ \ / _ \| |/ / _ \/ _` | | | \___ \
  | |_) | (_) | (_) |   <  __/ (_| | |_| |___) |
  |____/ \___/ \___/|_|\_\___|\__,_|\___/|____/
"""
TAGLINE = "  the private Android 17 for the Boox Go 7"

ADB_STEPS = """
  Connect the device straight into this computer (no hub) with a USB cable that carries data: USB-C at the
  device, USB-C or USB-A at the computer. A charge-only cable shows nothing here. Then turn on USB debugging:

     1. On Boox's own system: open Apps, tap the menu (three lines) > App Management,
        and turn on USB debug mode.
        On BookedOS USB debugging is already on: pull down the notifications, tap
        'Charging this device via USB' and choose File transfer.
     2. When the device asks to allow USB debugging from this computer, allow it.
        If it does not ask: pull down its notifications, tap 'Charging this device
        via USB' and choose File transfer. The question then appears.

  This screen then switches the device to EDL mode by itself and says "EDL connection detected".
  If the device does not start, or USB debugging cannot be turned on, use the EDL cable steps shown below.
"""

CABLE_STEPS = """
  Put the device on the EDL cable and into EDL mode:

     1. Plug the EDL cable straight into this computer. No hub.
     2. Press and HOLD the cable's EDL button (or switch it ON).
     3. Hold the device's POWER button about 20 seconds, until its
        light blinks twice. The e-ink screen will not change. That is fine.
     4. Let go of POWER. Keep holding the cable button.
        If the device has not come back on within 5 seconds, tap POWER once.
     5. Count 3 seconds, then release the cable button (or switch it OFF).

  This screen says "EDL connection detected" when it worked.
  If it says "dump mode", the device is running: do steps 2 to 5 again.
"""


class Abort(Exception):
    """The job stops here; the message has been shown."""


class TransportDead(Exception):
    """The EDL connection is gone (cable, power, USB). The job may reconnect and carry on."""


class WrongUnit(Abort):
    """The connection reached another unit than the one this operation confirmed, an unidentified one, or more than one
    device in flashing mode. Nothing was sent to it; the operation stops and never carries on by itself."""


# ----------------------------------------------------------------------------- console
class Ui:
    """Plain, quiet console output, also written to the session log. Colour only where the terminal has it."""

    def __init__(self, stream=None, colour=None, log_path: Path = None):
        self.out = stream or sys.stdout
        if colour is None:
            colour = hasattr(self.out, "isatty") and self.out.isatty() and os.environ.get("TERM") != "dumb"
        self.colour = colour
        if self.colour and sys.platform == "win32":
            os.system("")   # turns on ANSI colours in the Windows console
        self.log_path = log_path
        self.trouble = []           # what went wrong in the job at hand (sendlog.offer)
        self.eof = False            # the input is closed: every question is answered "no" and the menu ends
        self._log = None
        self._progress_at = 0.0
        if log_path:
            try:
                log_path.parent.mkdir(parents=True, exist_ok=True)
                self._log = open(log_path, "a", encoding="utf-8", errors="replace")
            except OSError:
                self._log = None

    def close(self):
        if self._log:
            self._log.close()
            self._log = None

    def log(self, s: str):
        """One entry: its time, no colours, no serial numbers and not the computer's user name (diag.scrub)."""
        if self._log:
            s = re.sub(r"\033\[[0-9;]*m", "", diag.scrub(s)).rstrip("\n")
            blank = len(s) - len(s.lstrip("\n"))
            self._log.write("\n" * blank + (time.strftime("%H:%M:%S ") + s[blank:] if s.strip() else "") + "\n")
            self._log.flush()

    def _c(self, code, s):
        return f"\033[{code}m{s}\033[0m" if self.colour else s

    def _print(self, shown: str, plain: str):
        try:
            print(shown, file=self.out, flush=True)
        except UnicodeEncodeError:
            print(shown.encode("ascii", "replace").decode("ascii"), file=self.out, flush=True)
        self.log(plain)

    def say(self, s=""):    self._print(s, s)
    def ok(self, s):        self._print(self._c("32", "  [ok]  ") + s, "  [ok]  " + s)
    def bad(self, s):
        self.trouble.append(s)
        self._print(self._c("31", "  [!!]  ") + s, "  [!!]  " + s)

    def warn(self, s):      self._print(self._c("33", "  [..]  ") + s, "  [..]  " + s)
    def info(self, s):      self._print("  ..    " + s, "  ..    " + s)
    def head(self, s):      self._print("\n" + self._c("1", s) + "\n" + "-" * len(s), "\n" + s + "\n" + "-" * len(s))

    def ask(self, prompt, default=None, keep=True):
        """keep=False: the answer stays out of the session's log (a way to reach the person, a note). The log can be
        sent later, or attached to a public issue, and until 2026-12-25 an email address typed here went with it."""
        suffix = f" [{default}]" if default is not None else ""
        try:
            v = input(f"  {prompt}{suffix}: ").strip()
        except EOFError:
            self.eof = True
            v = ""
        self.log(f"  {prompt}{suffix}: {v if keep else ('(answered; not kept in this log)' if v else '')}")
        return v or (default if default is not None else "")

    def input_waiting(self) -> bool:
        """Is more typed or pasted input already waiting? Only asked on a real terminal; anything unsure counts as no."""
        try:
            if not sys.stdin.isatty():
                return False
            if sys.platform == "win32":
                import msvcrt
                return bool(msvcrt.kbhit())
            import select
            return bool(select.select([sys.stdin], [], [], 0.05)[0])
        except Exception:  # noqa: BLE001
            return False

    def ask_lines(self, prompt, limit=4000) -> str:
        """A text of several lines, ended by an empty line, and never kept in the log. A pasted text may hold empty
        lines of its own: an empty line ends the text only when nothing more is waiting, so the rest of a paste does
        not land in the questions that follow (until 2026-12-25 a note was one line, and the second pasted line was
        taken for the person's contact). Past `limit` characters the rest is read and dropped."""
        lines, first = [], True
        while True:
            try:
                line = input(f"  {prompt}: " if first else "  ").rstrip()
            except EOFError:
                self.eof = True
                break
            first = False
            if not line.strip() and not self.input_waiting():
                break
            lines.append(line)
        text = "\n".join(lines).strip()
        cut = len(text) > limit
        self.log(f"  {prompt}: " + (f"({len(text)} characters; not kept in this log)" if text else ""))
        if cut:
            self.info(f"that is longer than {limit} characters: only the first {limit} are kept")
        return text[:limit].rstrip()

    def confirm_word(self, word, what):
        """A typed word for the steps that change the device; anything else means no."""
        self.say(f"\n  Type {word} to {what}, or press Enter to go back.")
        return self.ask("") == word

    def yes(self, prompt, default="y") -> bool:
        return self.ask(prompt + " (y/n)", default).strip().lower() in ("y", "yes")

    def pick(self, prompt, options):
        """Number a list and return the chosen index, or None."""
        for i, o in enumerate(options, 1):
            self.say(f"     {i}. {o}")
        v = self.ask(prompt)
        if v.isdigit() and 1 <= int(v) <= len(options):
            return int(v) - 1
        return None

    def progress(self, s: str):
        if time.monotonic() - self._progress_at > 120:      # where a long step was, every two minutes
            self._progress_at = time.monotonic()
            self.log("      " + s)
        if hasattr(self.out, "isatty") and self.out.isatty():
            print("\r      " + s[:78].ljust(78), end="", file=self.out, flush=True)

    def progress_end(self):
        if hasattr(self.out, "isatty") and self.out.isatty():
            print(file=self.out, flush=True)


def banner(ui: Ui):
    ui.say(ui._c("1;36", BANNER))
    ui.say(ui._c("36", TAGLINE) + f"      installer {VERSION}")
    ui.say("")


def human(n: float) -> str:
    for unit in ("bytes", "KB", "MB", "GB", "TB"):
        if n < 1024 or unit == "TB":
            return f"{n:,.0f} {unit}" if unit == "bytes" else f"{n:,.1f} {unit}"
        n /= 1024
    return str(n)


def minutes(nbytes: int, mbps: float = READ_MBPS) -> str:
    m = nbytes / (mbps * 1024 * 1024) / 60
    return "under a minute" if m < 1 else f"about {int(round(m))} minutes"


def sha256_file(path: Path, chunk: int = 1 << 20) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            b = f.read(chunk)
            if not b:
                break
            h.update(b)
    return h.hexdigest()


def sha256_span(path: Path, length: int, chunk: int = 1 << 20) -> str:
    """The sha256 of the first `length` bytes of a file."""
    h = hashlib.sha256()
    left = length
    with open(path, "rb") as f:
        while left:
            b = f.read(min(chunk, left))
            if not b:
                break
            h.update(b)
            left -= len(b)
    return h.hexdigest()


GZ_LEVEL_BACKUP = 1      # fast; the EDL read is the slow part anyway
GZ_LEVEL_IMAGE = 6       # the shipped image is compressed once, by the stage script


def gzip_file(src: Path, dst: Path, level: int = GZ_LEVEL_BACKUP, chunk_shas: list = None, block: int = 1 << 20) -> str:
    """Compress src to dst (gzip container). Returns the sha256 of the raw content; with a list given,
    appends the sha256 of every CHUNK-sized slice of the raw content to it (the device digest units)."""
    h = hashlib.sha256()
    ch = hashlib.sha256() if chunk_shas is not None else None
    in_chunk = 0
    c = zlib.compressobj(level, zlib.DEFLATED, 31)
    with open(src, "rb") as f, open(dst, "wb") as o:
        while True:
            b = f.read(block)
            if not b:
                break
            h.update(b)
            if ch is not None:
                ch.update(b)
                in_chunk += len(b)
                if in_chunk >= CHUNK:
                    chunk_shas.append(ch.hexdigest())
                    ch = hashlib.sha256()
                    in_chunk = 0
            o.write(c.compress(b))
        o.write(c.flush())
        o.flush()
        os.fsync(o.fileno())
    if ch is not None and in_chunk:
        chunk_shas.append(ch.hexdigest())
    return h.hexdigest()


def gz_content_sha(gz: Path, block: int = 1 << 20) -> str:
    """The sha256 of what an archive decompresses to, without writing it anywhere."""
    h = hashlib.sha256()
    d = zlib.decompressobj(31)
    with open(gz, "rb") as f:
        while True:
            b = f.read(block)
            if not b:
                break
            h.update(d.decompress(b))
    h.update(d.flush())
    return h.hexdigest()


def expand(gz: Path, raw: Path, expect_size: int, block: int = 1 << 20, transform=None) -> str:
    """Decompress gz into raw, a file sized first with only the non-zero blocks written, so a mostly
    empty image takes little disk (holes are kept on APFS, ext4 and NTFS this way). Returns the sha256
    of the archive's content (before `transform`, which may rewrite the first block)."""
    h = hashlib.sha256()
    zero = bytes(block)
    if raw.exists():
        raw.unlink()
    fd = os.open(str(raw), os.O_RDWR | os.O_CREAT | getattr(os, "O_BINARY", 0), 0o644)
    try:
        if sys.platform == "win32":
            subprocess.run(["fsutil", "sparse", "setflag", str(raw)], capture_output=True)
        os.ftruncate(fd, expect_size)
        d = zlib.decompressobj(31)
        pos = 0
        pending = b""

        def put(buf):
            nonlocal pos
            h.update(buf)
            if pos == 0 and transform is not None:
                buf = transform(buf)
            if buf != zero[:len(buf)]:
                if hasattr(os, "pwrite"):
                    os.pwrite(fd, buf, pos)
                else:
                    os.lseek(fd, pos, os.SEEK_SET)
                    os.write(fd, buf)
            pos += len(buf)

        with open(gz, "rb") as f:
            while True:
                b = f.read(block)
                if not b:
                    break
                pending += d.decompress(b)
                while len(pending) >= block:
                    put(pending[:block])
                    pending = pending[block:]
        pending += d.flush()
        while pending:
            put(pending[:block])
            pending = pending[block:]
        if pos != expect_size:
            raise ValueError(f"archive holds {pos:,} bytes, expected {expect_size:,}")
        os.fsync(fd)
    finally:
        os.close(fd)
    return h.hexdigest()


# ----------------------------------------------------------------------------- what the device says
GPT_LINE = re.compile(r"^\s*([A-Za-z0-9_\-]+):\s*Offset\s+0x([0-9a-fA-F]+),\s*Length\s+0x([0-9a-fA-F]+)(.*)$")


def parse_gpt_full(text: str) -> dict:
    """{name: {"offset", "size", "active"}} from the tool's partition listing; other lines are ignored."""
    out = {}
    for line in text.splitlines():
        m = GPT_LINE.match(line)
        if m:
            act = re.search(r"Active\s+(True|False)", m.group(4))
            out[m.group(1)] = {"offset": int(m.group(2), 16), "size": int(m.group(3), 16),
                               "active": (act.group(1) == "True") if act else None}
    return out


def parse_printgpt(text: str) -> dict:
    """{name: size} from the tool's partition listing."""
    return {n: e["size"] for n, e in parse_gpt_full(text).items()}


def parse_identity(text: str) -> dict:
    """Which Go 7 this is: the eMMC's maker and serial number (the storage report the loader sends on
    every connection) and the chip's serial (sent when the loader is first started)."""
    ident = {}
    serial = re.search(r"serial_num\s*:\s*(\d+)", text)
    maker = re.search(r"manufacturer_id\s*:\s*(\d+)", text)
    if serial:
        ident["emmc"] = f"{maker.group(1) if maker else '0'}:{serial.group(1)}"
    chip = re.search(r"\bSerial:\s*0x([0-9a-fA-F]+)", text) or re.search(r"Chip serial num:\s*\d+\s*\(0x([0-9a-fA-F]+)\)", text)
    if chip:
        ident["chip"] = chip.group(1).lower()
    return ident


def same_device(a: dict, b: dict):
    """True / False when the two identities can be compared, None when they cannot. Any identifier both name that
    differs makes it False (round 1 finding 3: a conflicting identifier always refuses)."""
    a, b = a or {}, b or {}
    shared = [key for key in ("emmc", "chip") if a.get(key) and b.get(key)]
    if not shared:
        return None
    return all(a[key] == b[key] for key in shared)


def stock_build(hashes: dict):
    """The name of the known stock build whose boot chain these SHA-256s are, or None."""
    for name, want in STOCK_BUILDS.items():
        if all(hashes.get(p) == h for p, h in want.items()):
            return name
    return None


def model_ok(hwidstr, pkhash, model: str) -> bool:
    """The Sahara command-mode answers against a profile's "hwid=...,pkhash=..." values. Missing or partial answers,
    or no values to compare with, never pass (zero loader bytes to another model or on ambiguous values)."""
    want = dict(kv.split("=", 1) for kv in (model or "").split(",") if "=" in kv)
    if not want.get("hwid") or not want.get("pkhash") or not hwidstr or not pkhash:
        return False
    return hwidstr.lower() == want["hwid"].lower() and pkhash[:16].lower() == want["pkhash"][:16].lower()


def windows_driver_advice(edl_count: int, driver) -> str:
    """What to tell a Windows user whose device is in flashing mode but cannot be opened (round 3 item 4):
    'many' (more than one 05C6:9008 device), 'busy' (WinUSB is already bound: another program holds it), 'zadig'
    (no driver or another one on the exact 05C6:9008 entry), 'ask' (could not tell: rule out a busy device first,
    then the driver steps by hand). Zadig is opened only for 'zadig'."""
    if (edl_count and edl_count > 1) or driver == "many":
        return "many"
    if driver is None or driver == "absent":   # could not tell, or gone again since the USB library saw it
        return "ask"
    if driver.lower() == "winusb":
        return "busy"
    return "zadig"


def parse_digest(text: str):
    """The SHA-256 the loader computed (getsha256digest), from its answer as the tool prints it, or None."""
    m = re.search(r"(?i)digest[^\n<]{0,40}?(?<![0-9a-fA-F])(?:0x)?([0-9a-fA-F]{64})(?![0-9a-fA-F])", text)
    if m:
        return m.group(1).lower()
    m = re.search(r"(?i)digest[^\n<]{0,40}?((?:(?:0x)?[0-9a-fA-F]{2}[\s,:]+){31}(?:0x)?[0-9a-fA-F]{2})(?![0-9a-fA-F])", text)
    if m:
        parts = re.findall(r"(?:0x)?([0-9a-fA-F]{2})", m.group(1))
        if len(parts) == 32:
            return "".join(parts).lower()
    return None


def devinfo_unlocked(blob: bytes):
    """The bootloader's devinfo block: 'ANDROID-BOOT!' then the is_unlocked byte.
    Returns True/False, or None when the block is not what we expect."""
    if len(blob) < 16 or blob[:13] != b"ANDROID-BOOT!":
        return None
    return {0: False, 1: True}.get(blob[13])          # any other value is not a lock state this installer knows


def devinfo_critical(blob: bytes):
    """The byte after is_unlocked: whether the bootloader's own partitions may be written from fastboot ("critical
    unlocked"). True/False, or None when it is not a value this installer knows. It decides nothing here: the tablet
    starts BookedOS on is_unlocked alone (2026-12-09, a user's Go 7 with 01 00 there installed and started), and this
    installer writes over its own connection, never through fastboot. It is logged so a report shows the whole state."""
    if len(blob) < 16 or blob[:13] != b"ANDROID-BOOT!":
        return None
    return {0: False, 1: True}.get(blob[14])


def lock_words(blob: bytes) -> str:
    """The lock state in words for the log: both flags, and a state fastboot would not leave by itself."""
    u, c = devinfo_unlocked(blob), devinfo_critical(blob)
    if u is None:
        return "not readable"
    say = {True: "yes", False: "no", None: "unknown value"}
    odd = " (critical unlocked on a locked bootloader: an unusual pair, and still locked)" if (u is False and c) else ""
    return f"unlocked {say[u]}, critical unlocked {say[c]}{odd}"


def _abl_from_zip(data: bytes) -> bytes:
    """The ablmod.img inside a zip (the shape xevxx ships), or the bytes unchanged when they are already a raw image.
    Any archive trouble is a clean refusal, never an unexpected-error report, and nothing is read unbounded."""
    import io
    import zipfile
    if data[:2] != b"PK":
        return data
    try:
        with zipfile.ZipFile(io.BytesIO(data)) as zf:
            names = [n for n in zf.namelist() if n.lower().endswith(".img") and not n.endswith("/")]
            if len(names) != 1:
                raise Abort(f"the modified-bootloader zip holds {len(names)} .img files, expected one")
            info = zf.getinfo(names[0])
            if info.compress_type not in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED):
                # Python unpacks the other methods whole before it cuts them to size, so their output is not bounded
                raise Abort("the modified-bootloader zip uses a compression this installer does not read; unpack it and "
                            "put ablmod.img beside the installer")
            if (info.file_size or 0) > UNLOCK_ABL_MAX:
                raise Abort("the modified-bootloader image in the zip is larger than expected")
            with zf.open(info) as f:                 # bounded read: never trust the declared size alone
                img = f.read(UNLOCK_ABL_MAX + 1)
            if len(img) > UNLOCK_ABL_MAX:
                raise Abort("the modified-bootloader image in the zip is larger than expected")
            return img
    except Abort:
        raise
    except Exception as e:  # noqa: BLE001 a damaged archive raises many kinds; the image is only ever used by its checksum
        raise Abort(f"the modified-bootloader archive could not be read ({e}); nothing was changed")


def resolve_unlock_abl(ui, folder: Path, fetch=None) -> bytes:
    """The modified abl, verified against the pinned sha256 and size, as exactly UNLOCK_ABL_SIZE bytes. It is never
    bundled: it is read from a copy beside the installer, or fetched from UNLOCK_ABL_URL and checked. Any mismatch (or
    no copy and no fetch) raises Abort before anything is written. `fetch` is swapped for a fake in tests."""
    raw = None
    where = ""
    for base in (folder, ROOT):
        for name in UNLOCK_ABL_LOCAL:
            p = Path(base) / name
            if p.is_file():
                try:
                    with open(p, "rb") as f:            # a bounded read from the open handle, no stat/read race
                        raw = f.read(UNLOCK_ABL_MAX + 1)
                except OSError as e:
                    raise Abort(f"{p} could not be read ({e}); nothing was changed")
                if len(raw) > UNLOCK_ABL_MAX:
                    raise Abort(f"{p} is larger than a bootloader image should be; not used")
                where = str(p)
                break
        if raw is not None:
            break
    if raw is None:
        getter = fetch
        if getter is None:
            ui.info("The modified bootloader is not bundled with BookedOS. It can be fetched once from the address it is")
            ui.info(f"published at and checked against a fixed checksum ({UNLOCK_ABL_URL}, under 1 MB), or you can place a")
            ui.info(f"copy you trust ({' or '.join(UNLOCK_ABL_LOCAL)}) beside this installer.")
            if not ui.yes("Fetch it now?"):
                raise Abort("no modified bootloader to work from; nothing was changed")
            getter = lambda: _fetch_bytes(UNLOCK_ABL_URL, UNLOCK_ABL_MAX)  # noqa: E731
        try:
            raw, where = getter(), UNLOCK_ABL_URL
        except Exception as e:  # noqa: BLE001 network, disk, anything: nothing is written
            raise Abort(f"could not fetch the modified bootloader ({e}); nothing was changed")
    img = _abl_from_zip(raw)
    got = hashlib.sha256(img).hexdigest()
    if got != UNLOCK_ABL_SHA256:
        raise Abort(f"the modified bootloader from {where} does not match the expected checksum ({got[:16]}...); "
                    "nothing was changed")
    if len(img) != UNLOCK_ABL_SIZE:
        raise Abort(f"the modified bootloader is {len(img)} bytes, expected {UNLOCK_ABL_SIZE}; nothing was changed")
    ui.ok(f"modified bootloader verified ({where}, sha256 {got[:16]}...)")
    return img


def _fetch_bytes(url: str, limit: int, timeout: int = 30) -> bytes:
    import urllib.request
    with urllib.request.urlopen(url, timeout=timeout) as r:   # noqa: S310 a pinned https URL, checked by sha256 after
        data = r.read(limit + 1)
    if len(data) > limit:
        raise ValueError("the download is larger than expected")
    return data


# What a locked tablet's owner is told, in every place the installer finds one: what was read, what this installer
# does and does not do, and what it needs. Nothing about what Boox supports: that is not ours to state (review 2026-12-09).
LOCKED_HELP = ("BookedOS did not change anything; Install needs an unlocked bootloader and this tablet's is locked.",
               "Go 7s have been seen both unlocked and locked as they come out of the box. BookedOS installs on an",
               "unlocked Go 7 that runs the Boox firmware this release names.",
               "",
               "You can still Back up this tablet from the menu while it is locked; that only reads it.",
               "",
               "Unlocking ERASES the tablet. Whichever way it is done, a switch named OEM unlocking has to be on first. It",
               "is on Android's own Developer options page. While it is off, the bootloader answers 'Flashing Unlock is",
               "not allowed'.",
               "",
               "With the switch on, most Go 7s take the ordinary 'fastboot flashing unlock'; the separate critical unlock",
               "is not needed. Some Go 7s that ship locked refuse it until their bootloader is modified first. The menu's",
               "'Unlock the bootloader' can attempt that advanced step for you: it opens the switch's page on the tablet",
               "and waits for it, then writes a modified bootloader over the cable. That carries a real risk of bricking",
               "the tablet, so it is done at your own risk.",
               "Once the tablet reports its bootloader unlocked, start Install again.")


def vbmeta_flags(blob: bytes):
    """The flags of an AVB vbmeta header (0: verified boot on; 2 or 3: verification off), or None."""
    if len(blob) < 124 or blob[:4] != b"AVB0":
        return None
    return struct.unpack(">I", blob[120:124])[0]


def clear_bcb(block: bytes) -> bytes:
    """misc starts with Android's bootloader_message (2048 bytes: command, status, recovery, stage,
    reserved). A pending command there ("boot-recovery ... --wipe_data") would send the first start
    into recovery: those 2048 bytes are zeroed, the rest (the vendor's) is kept."""
    if len(block) >= 2048 and (block[:32].split(b"\0", 1)[0] or block[64:832].split(b"\0", 1)[0]):
        # the command (as before), or arguments for the recovery system alone (3.18): the text up to its first NUL, as
        # the install check reads it. Bytes after that NUL are nobody's command and are left alone (review round 4).
        return bytes(2048) + block[2048:]
    return block


# ----------------------------------------------------------------------------- the computer
def free_bytes(path: Path) -> int:
    p = Path(path)
    while not p.exists():
        p = p.parent
    return shutil.disk_usage(p).free


def fs_kind(path: Path) -> str:
    """The file system the folder is on (lower case), or '' when it cannot be told."""
    p = str(Path(path).resolve())
    try:
        if sys.platform == "win32":
            import ctypes
            vol = ctypes.create_unicode_buffer(261)
            name = ctypes.create_unicode_buffer(261)
            if not ctypes.windll.kernel32.GetVolumePathNameW(p, vol, 261):
                return ""
            if not ctypes.windll.kernel32.GetVolumeInformationW(vol.value, None, 0, None, None, None, name, 261):
                return ""
            return name.value.lower()
        if sys.platform == "darwin":
            out = subprocess.run(["/sbin/mount"], capture_output=True, text=True, timeout=20).stdout
            best = ("", "")
            for line in out.splitlines():
                m = re.match(r".* on (.+) \(([^,)]+)", line)
                if m and (p == m.group(1) or p.startswith(m.group(1).rstrip("/") + "/")) and len(m.group(1)) > len(best[0]):
                    best = (m.group(1), m.group(2))
            return best[1].lower()
        best = ("", "")
        with open("/proc/mounts") as f:
            for line in f:
                parts = line.split()
                if len(parts) < 3:
                    continue
                mp = parts[1].replace("\\040", " ")
                if (p == mp or p.startswith(mp.rstrip("/") + "/")) and len(mp) >= len(best[0]):
                    best = (mp, parts[2])
        return best[1].lower()
    except Exception:
        return ""


def holds_big_files(path: Path) -> bool:
    """False on FAT (USB sticks), whose files stop at 4 GB."""
    return fs_kind(path) not in ("msdos", "vfat", "fat", "fat16", "fat32")


def pid_alive(pid: int) -> bool:
    if pid <= 0:
        return False
    if sys.platform == "win32":
        import ctypes
        k = ctypes.windll.kernel32
        h = k.OpenProcess(0x1000, False, pid)   # PROCESS_QUERY_LIMITED_INFORMATION
        if not h:
            return False
        code = ctypes.c_ulong()
        ok = k.GetExitCodeProcess(h, ctypes.byref(code))
        k.CloseHandle(h)
        return bool(ok) and code.value == 259    # STILL_ACTIVE
    try:
        os.kill(pid, 0)
        return True
    except ProcessLookupError:
        return False
    except PermissionError:
        return True


class SingleInstance:
    """One installer at a time drives the device."""

    def __init__(self, folder: Path = None):
        self.path = (folder or STATE) / "running.lock"
        self.held = False

    def acquire(self) -> bool:
        self.path.parent.mkdir(parents=True, exist_ok=True)
        if self.path.exists():
            try:
                pid = int(self.path.read_text().split()[0])
            except (ValueError, IndexError, OSError):
                pid = 0
            if pid != os.getpid() and pid_alive(pid):
                return False
        self.path.write_text(f"{os.getpid()} {time.strftime('%Y-%m-%d %H:%M:%S')}\n")
        self.held = True
        return True

    def release(self):
        if self.held:
            try:
                self.path.unlink()
            except OSError:
                pass
            self.held = False


class KeepAwake:
    """The computer must not sleep while the device is being read or written: sleep cuts USB."""

    def __init__(self):
        self.proc = None
        self.win = False

    def __enter__(self):
        try:
            if sys.platform == "darwin" and shutil.which("caffeinate"):
                self.proc = subprocess.Popen(["caffeinate", "-ims", "-w", str(os.getpid())],
                                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            elif sys.platform == "win32":
                import ctypes
                ctypes.windll.kernel32.SetThreadExecutionState(0x80000001)   # ES_CONTINUOUS | ES_SYSTEM_REQUIRED
                self.win = True
            elif shutil.which("systemd-inhibit"):
                self.proc = subprocess.Popen(["systemd-inhibit", "--what=sleep:idle", "--who=BookedOS installer",
                                              "--why=reading or writing the Boox Go 7", "--mode=block", "sleep", "infinity"],
                                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        except Exception:
            self.proc = None
        return self

    def __exit__(self, *exc):
        try:
            if self.proc:
                self.proc.terminate()
                self.proc.wait(timeout=10)
            if self.win:
                import ctypes
                ctypes.windll.kernel32.SetThreadExecutionState(0x80000000)
        except Exception:
            pass
        return False


# ----------------------------------------------------------------------------- the bundled EDL tool
def _bundled_usb_backend():
    """Point pyusb at the libusb that ships in this folder (macOS) or with the EDL tool (Windows)."""
    if sys.platform == "win32":
        win = SITE / "edlclient" / "Windows"
        try:
            os.add_dll_directory(str(win))
        except (AttributeError, OSError):
            pass
        os.environ["PATH"] = str(win) + os.pathsep + os.environ.get("PATH", "")
        return
    if sys.platform == "darwin" and LIBUSB_MACOS.exists():
        import usb.backend.libusb1 as l1
        original = l1.get_backend
        lib = str(LIBUSB_MACOS)

        def get_backend(find_library=None):
            return original(find_library=lambda _name: lib)

        l1.get_backend = get_backend


def prepare_usb() -> None:
    """The install, backup and restore jobs open USB in this process (session.py imports the EDL tool here), not only in
    the `--usb` and `--edl` helper processes: pyusb is pointed at this folder's libusb before any of them runs. Without
    it pyusb looked only for a libusb of the computer's own, which many Macs do not have (2026-12-02, a
    user's 1.1.3 log: "the flashing connection could not be opened (NoBackendError: No backend available)")."""
    global USB_SETUP_ERROR
    if str(SITE) not in sys.path:
        sys.path.insert(0, str(SITE))
    _bundled_usb_backend()
    from session import usb_guards
    usb_guards()
    # the helper that checks USB runs in another Python; this one must load the library too (USB review
    # 2026-12-03, item 6), or the job would fail later with the vaguer "No backend available"
    import usb.backend.libusb1 as l1
    if l1.get_backend() is None:
        USB_SETUP_ERROR = usb_library_detail()


USB_SETUP_ERROR = ""      # why this process could not load the USB library ("" when it could)


def usb_library_detail() -> dict:
    """Why no USB library loaded in this Python, for the log and the screen: {'missing': the file is not in this folder,
    'detail': the loader's own words, the file and this Python's architecture}. Before 3.6 every cause read
    "nolibusb" and the advice was to download the folder again, which was wrong for a library that exists but did not
    load (2026-12-02, a user's first run)."""
    import ctypes
    import ctypes.util
    arch = f"{platform.machine() or '?'}, {struct.calcsize('P') * 8}-bit Python {platform.python_version()}"
    if sys.platform == "darwin":
        lib = LIBUSB_MACOS
    elif sys.platform == "win32":
        lib = SITE / "edlclient" / "Windows" / "libusb-1.0.dll"
    else:
        found = ctypes.util.find_library("usb-1.0")
        if not found:
            return {"missing": False, "detail": f"no libusb-1.0 is installed on this computer ({arch})"}
        lib = Path(found)
    if lib.is_absolute() and not lib.exists():
        return {"missing": True, "detail": f"{lib.name} is not in this folder ({arch})"}
    try:
        ctypes.CDLL(str(lib))
    except OSError as e:
        # macOS puts its reason last, after the same long path three times: say it first (cut off in a log, 2026-12-16)
        why = "macOS blocked it as a downloaded file; " if "disallowed by system policy" in str(e) else ""
        return {"missing": False, "detail": f"{lib.name} did not load ({arch}): {why}{e}"[:900]}
    return {"missing": False, "detail": f"{lib.name} loads, but the USB library could not start ({arch})"}


def _edl_guards(expect: str, model: str):
    """Rule A inside the tool: before any firehose command, the storage this connection reaches must report the
    expected maker:serial. With a model given, the Sahara answers must match it before any loader byte is sent."""
    from edlclient.Library import firehose_client as fc
    handle = fc.firehose_client.handle_firehose

    def guarded(self, cmd, options):
        info = self.get_storage_info()
        got = None
        if isinstance(info, dict) and info.get("serial_num") is not None:
            got = f"{info.get('manufacturer_id', 0)}:{info.get('serial_num')}"
            # said on every connection: a loader that is already running (a second try after a stop) sends no
            # storage report of its own, and the installer would not know which tablet it reached
            print(f"[installer] storage manufacturer_id:{info.get('manufacturer_id', 0)} serial_num:{info.get('serial_num')}",
                  flush=True)
        if expect:
            if got != expect:
                print(f"[installer] another unit: this connection reports {got or 'no storage serial'}, "
                      f"the operation's unit is {expect}; nothing was sent")
                return False
        return handle(self, cmd, options)

    fc.firehose_client.handle_firehose = guarded
    if model:
        from edlclient.Library import sahara as sh
        upload = sh.sahara.upload_loader

        def checked(self, *a, **kw):
            if not model_ok(getattr(self, "hwidstr", None), getattr(self, "pkhash", None), model):
                print(f"[installer] another model: hwid {getattr(self, 'hwidstr', None)}, pkhash "
                      f"{(getattr(self, 'pkhash', None) or '')[:16] or None}; no loader was sent")
                sys.exit(1)
            return upload(self, *a, **kw)

        sh.sahara.upload_loader = checked


def run_bundled_edl(args) -> int:
    """`bookedos.py --edl ...`: the bundled EDL tool, with this folder's USB library."""
    sys.path.insert(0, str(SITE))
    _bundled_usb_backend()
    from session import usb_guards
    usb_guards()
    expect = next((a[len(EXPECT_OPT):] for a in args if a.startswith(EXPECT_OPT)), "")
    model = next((a[len(MODEL_OPT):] for a in args if a.startswith(MODEL_OPT)), "")
    args = [a for a in args if not a.startswith("--bookedos-")]
    import contextlib, io, logging
    quiet = io.StringIO()
    sys.argv = ["edl.py"] + list(args)
    with contextlib.redirect_stdout(quiet), contextlib.redirect_stderr(quiet):   # optional-module notices (session.py)
        from edlclient import edl as tool   # reads sys.argv when imported
    # the tool's log handler is made during that import and kept the quiet stream: every line it logged afterwards was
    # lost, with it the storage report that says which tablet this is (Restore of an older backup stopped, 2026-12-05)
    for h in logging.getLogger().handlers:
        if getattr(h, "stream", None) is quiet:
            h.setStream(sys.stdout)
    if expect or model:
        try:
            import usb.core
            import usb.backend.libusb1 as l1
            n = len(list(usb.core.find(find_all=True, idVendor=USB_VID, idProduct=PID_EDL, backend=l1.get_backend())))
        except Exception as e:
            print(f"[installer] the USB devices could not be counted ({type(e).__name__}); nothing was sent")
            return 1
        if n > 1:
            print(f"[installer] more than one device in flashing mode ({n}); nothing was sent")
            return 1
    _edl_guards(expect, model)
    try:
        tool.run()
    except SystemExit as e:
        return int(e.code or 0) if not isinstance(e.code, str) else 1
    return 0


def run_usb_tool(args) -> int:
    """`bookedos.py --usb probe|reset`: what is on the USB bus, from the same USB stack the EDL tool uses."""
    sys.path.insert(0, str(SITE))
    try:
        _bundled_usb_backend()
        import usb.core
        import usb.util
        import usb.backend.libusb1 as l1
        backend = l1.get_backend()
        if backend is None:
            print(json.dumps({"error": "nolibusb", **usb_library_detail()}))
            return 0
        if args[:1] == ["reset"]:
            # a USB-level reset of the one flashing-mode device; with two on the bus it could reach the other one
            ds = list(usb.core.find(find_all=True, idVendor=USB_VID, idProduct=PID_EDL, backend=backend))
            if len(ds) == 1:
                ds[0].reset()
            print(json.dumps({"reset": len(ds) == 1}))
            return 0
        import diag
        found = {"edl": False, "dump": False, "adb": [], "edl_count": 0}
        for d in usb.core.find(find_all=True, backend=backend):
            if d.idVendor == USB_VID and d.idProduct == PID_EDL:
                found["edl"] = True
                found["edl_count"] += 1
                found["edl_usb"] = diag.usb(d)
                # seen is not reachable: Windows lists the device before a driver lets anything talk to it,
                # and Linux before the user may open it. Opening it (no transfer) tells.
                try:
                    d._ctx.managed_open()
                    found["edl_access"] = True
                except Exception as e:
                    found["edl_access"] = False
                    found["edl_error"] = (type(e).__name__ + ": " + str(e))[:200]
                finally:
                    try:
                        usb.util.dispose_resources(d)
                    except Exception:
                        pass
            elif d.idVendor == USB_VID and d.idProduct == PID_DUMP:
                found["dump"] = True
            else:
                try:
                    for cfg in d:
                        for intf in cfg:
                            kind = (intf.bInterfaceClass, intf.bInterfaceSubClass, intf.bInterfaceProtocol)
                            if kind == (0xFF, 0x42, 0x01):
                                found["adb"].append(f"{d.idVendor:04x}:{d.idProduct:04x}")
                                found["adb_usb"] = diag.usb(d)
                            elif kind == (0xFF, 0x42, 0x03):     # fastboot mode, whether or not the fastboot tool sees it
                                found["fastboot_usb"] = diag.usb(d)
                except Exception:
                    pass
        print(json.dumps(found))
        return 0
    except Exception as e:   # the USB stack itself is broken on this computer
        print(json.dumps({"error": type(e).__name__ + ": " + str(e)[:200]}))
        return 0


# ----------------------------------------------------------------------------- environment
class Env:
    """This computer: Python, the folder, the bundled tools, the USB library, adb for Heal."""

    def __init__(self, ui: Ui, dry_run=False):
        self.ui = ui
        self.dry_run = dry_run
        self.os = sys.platform if sys.platform in ("darwin", "win32") else "linux"

    def tool(self, *args) -> list:
        """The command line that runs this file in one of its tool modes, with this same Python."""
        return [sys.executable, "-I", "-W", "ignore", str(HERE / "bookedos.py")] + list(args)

    def check(self) -> bool:
        ui = self.ui
        if sys.version_info < (3, 10):
            ui.bad(f"Python {platform.python_version()} is too old; 3.10 or newer is needed.")
            ui.info("macOS: double-click Start on Mac.command (it brings its own)  |  Windows: python.org  |  Linux: your package manager")
            return False
        if not self.folder_writable():
            ui.bad(f"this folder cannot be written to: {ROOT}")
            ui.info("copy the whole BookedOS folder to your computer (Desktop or Documents) and start it there")
            return False
        if self.dry_run:
            ui.ok("dry run: the pretend device is used; nothing on this computer or a device changes")
            return True
        if not self.payload_intact():
            return False
        self.prepare_usb()   # only after the files are known to be ours: it loads their USB library (review item 1)
        if not self.ensure_loader():
            return False
        return self.usb_ready()

    def prepare_usb(self):
        """The USB library in this process, for the install, backup and restore jobs (see prepare_usb()). A failure is
        kept in USB_SETUP_ERROR, which usb_ready() reports and stops on (a job would only fail later)."""
        global USB_SETUP_ERROR
        try:
            prepare_usb()
        except Exception as e:
            USB_SETUP_ERROR = {"missing": False, "detail": f"the USB library could not be set up: {type(e).__name__}: {e}"[:400]}
        if USB_SETUP_ERROR:
            self.ui.log(f"[installer] USB in this process: {USB_SETUP_ERROR['detail']}")

    # -- the device loader: kept in .tools once it is here
    def loader_file(self) -> Path | None:
        """A loader with the pinned SHA-256: fetched before, from an older kit, or a file the person put in this folder."""
        fetched = TOOLS / "go7_loader.bin"
        for f in [fetched, LOADER] + sorted(ROOT.glob("*.bin")) + sorted(ROOT.glob("*.mbn")) + sorted(ROOT.glob("*.elf")):
            try:
                if f.is_file() and f.stat().st_size <= LOADER_MAX and sha256_file(f) == LOADER_SHA:
                    if f != fetched and f != LOADER:
                        TOOLS.mkdir(exist_ok=True)
                        shutil.copy2(f, fetched)
                        return fetched
                    return f
            except OSError:
                continue
        return None

    def ensure_loader(self) -> bool:
        ui = self.ui
        f = self.loader_file()
        if f:
            self.loader = f
            ui.ok("device loader ready")
            return True
        ui.info("The device's Firehose loader belongs to the chip maker, so it is not in this folder.")
        ui.info("It is fetched once from B. Kerler's public loader collection on GitHub (under 1 MB) and")
        ui.info("used only if its SHA-256 matches the one this installer knows.")
        if not ui.yes("Fetch it now?"):
            ui.info(f"Or put the file (SHA-256 {LOADER_SHA[:16]}...) in this folder and start again.")
            return False
        try:
            import urllib.request
            TOOLS.mkdir(exist_ok=True)
            part = TOOLS / "go7_loader.bin.part"
            with urllib.request.urlopen(LOADER_URL, timeout=60) as r:
                data = r.read(LOADER_MAX + 1)
            if len(data) > LOADER_MAX or hashlib.sha256(data).hexdigest() != LOADER_SHA:
                ui.bad("the file fetched is not the expected loader (its SHA-256 differs): it was not kept")
                return False
            part.write_bytes(data)
            part.replace(TOOLS / "go7_loader.bin")
        except Exception as e:   # network, disk
            ui.bad(f"could not fetch the loader: {e}")
            ui.info("check the internet connection and start again")
            return False
        self.loader = TOOLS / "go7_loader.bin"
        ui.ok("device loader fetched and checked")
        return True

    def folder_writable(self) -> bool:
        try:
            STATE.mkdir(exist_ok=True)
            probe = STATE / f".write-test-{os.getpid()}"
            probe.write_text("ok")
            probe.unlink()
            return True
        except OSError:
            return False

    def payload_intact(self) -> bool:
        """Every file the installer runs on is here and unchanged (the image is checked before it is used)."""
        ui = self.ui
        if not PAYLOAD_SUMS.exists():
            ui.bad("the list of the installer's files is missing (payload/payload.sha256)")
            ui.info("this installer folder is incomplete; download it again")
            return False
        mine = {"darwin": "python/macos-", "win32": "python/windows-", "linux": None}[self.os]
        bad = []
        for line in PAYLOAD_SUMS.read_text().splitlines():
            if not line.strip() or "  " not in line:
                continue
            want, rel = line.split("  ", 1)
            if rel.startswith("python/") and (mine is None or not rel.startswith(mine)):
                continue      # another computer's Python
            f = PAYLOAD / rel
            if not f.exists() or sha256_file(f) != want:
                bad.append(rel)
        if bad:
            ui.bad(f"{len(bad)} of the installer's files are missing or damaged, for example {bad[0]}")
            ui.info("this installer folder is incomplete; download it again")
            return False
        ui.ok("installer files complete")
        return True

    def usb_probe(self) -> dict:
        try:
            r = subprocess.run(self.tool("--usb", "probe"), capture_output=True, text=True, timeout=60, cwd=str(HERE))
        except subprocess.TimeoutExpired:   # a USB device that does not answer stalls the list (USB review 2026-12-03, item 7)
            return {"error": "timeout"}
        try:
            return json.loads(r.stdout.strip().splitlines()[-1])
        except (ValueError, IndexError):
            return {"error": (r.stdout + r.stderr).strip()[-300:] or f"exit {r.returncode}"}

    def usb_ready(self) -> bool:
        ui = self.ui
        r = {"error": "setup"} if USB_SETUP_ERROR else self.usb_probe()   # a known failure comes first (review item 10)
        if r.get("error") == "timeout":
            ui.bad("the USB check got no answer within a minute")
            ui.info("unplug USB devices you do not need (hubs, phones, drives), then start the installer again")
            return False
        if "error" not in r and not USB_SETUP_ERROR:
            if self.os == "linux" and not (r.get("edl") and r.get("edl_access")):
                self.linux_rule_ok()   # offered when missing; the device steps say what to do if access fails
            ui.ok("USB ready")
            return True
        ui.bad("this computer's USB library could not be loaded by the installer")
        detail = USB_SETUP_ERROR or r
        ui.info(f"details: {detail.get('detail') or detail.get('error')}")
        ui.log(f"[installer] usb probe: {json.dumps(r)}; in this process: {json.dumps(USB_SETUP_ERROR or 'ok')}")
        if self.os == "linux":
            ui.info("install libusb with your package manager, for example:")
            ui.info("  sudo apt install libusb-1.0-0     (Debian, Ubuntu, Mint)")
            ui.info("  sudo dnf install libusbx          (Fedora)")
            ui.info("  sudo pacman -S libusb             (Arch)")
            ui.info("then start the installer again")
        elif detail.get("missing"):
            ui.info("this installer folder is incomplete; download it again")
        else:
            if self.os == "win32":
                ui.info("start it with Start on Windows.bat in this folder (it brings the Python this library needs)")
            else:
                ui.info("start it with Start on Mac.command in this folder (it brings the Python this library needs)")
            ui.info("if it says this again, send the newest file in this folder's logs folder")
        return False

    @staticmethod
    def linux_rule_present(rules=Path("/etc/udev/rules.d")) -> bool:
        """A rule that is not commented out names the flashing-mode device."""
        try:
            for f in rules.glob("*.rules"):
                try:
                    t = f.read_text(errors="replace")
                except OSError:
                    continue
                for line in t.splitlines():
                    line = line.strip()
                    low = line.lower()
                    if (line and not line.startswith("#") and re.search(r'idvendor\}?=="05c6"', low)
                            and re.search(r'idproduct\}?=="9008"', low)):   # each value on its own attribute (review item 9)
                        return True
        except OSError:
            pass
        return False

    LINUX_RULE_STEPS = (["install", "-m", "644", "{rule}", "/etc/udev/rules.d/51-edl.rules"],
                        ["udevadm", "control", "--reload-rules"], ["udevadm", "trigger"])

    def linux_rule_ok(self, denied=False) -> bool:
        """On Linux a user reaches a USB device only with a udev rule, a distribution's own access rule, or as root.
        Offered when no rule names the device, and again when the device was seen and refused (an ineffective rule).
        Declining no longer stops the installer: a computer that already gives access works without it (USB review
        2026-12-03, item 3). The rule's path is passed as an argument, never through a shell (USB review item 9)."""
        ui = self.ui
        if os.geteuid() == 0 or (not denied and self.linux_rule_present()):
            return True
        steps = [[a.replace("{rule}", str(UDEV_RULE)) for a in step] for step in self.LINUX_RULE_STEPS]
        ui.head("One-time setup for Linux")
        ui.say("  Linux lets a user reach the device over USB only with a small rule file.")
        ui.say("  The installer adds it now to /etc/udev/rules.d (your password is asked by sudo).")
        if not ui.yes("Add it now?"):
            import shlex
            ui.info("not added; if the device cannot be reached, run this yourself:")
            ui.info("  " + " && ".join("sudo " + shlex.join(step) for step in steps))
            return False
        for step in steps:
            try:
                done = subprocess.run(["sudo"] + step).returncode == 0
            except OSError as e:   # no sudo on this computer (review item 6)
                import shlex
                ui.bad(f"the rule could not be added ({e.strerror or e}); as root, run:")
                ui.info("  " + " && ".join(shlex.join(st) for st in steps))
                return False
            if not done:
                ui.bad("the rule could not be added (sudo said no)")
                return False
        ui.ok("USB rule added")
        return True

    # adb for Heal: on this computer already, or Google's platform-tools fetched into .tools on request
    def adb(self) -> Path | None:
        p = shutil.which("adb")
        if p:
            return Path(p)
        local = TOOLS / "platform-tools" / ("adb.exe" if self.os == "win32" else "adb")
        return local if local.exists() else None

    def fastboot(self) -> Path | None:
        """fastboot, for the bootloader-unlock step. It ships in the same platform-tools as adb, so fetch_adb brings it
        too; this only locates it."""
        p = shutil.which("fastboot")
        if p:
            return Path(p)
        local = TOOLS / "platform-tools" / ("fastboot.exe" if self.os == "win32" else "fastboot")
        return local if local.exists() else None

    def fetch_adb(self) -> Path | None:
        ui = self.ui
        url = PLATFORM_TOOLS[self.os]
        ui.info("The installer talks to the running device with Google's adb tool, which Google does not allow to be bundled.")
        ui.info(f"It is fetched once from Google ({url}, about 15 MB) into this folder.")
        if not ui.yes("Fetch it now?"):
            return None
        try:
            import urllib.request
            import zipfile
            TOOLS.mkdir(exist_ok=True)
            with tempfile.TemporaryDirectory() as td:
                z = Path(td) / "pt.zip"
                urllib.request.urlretrieve(url, z)
                with zipfile.ZipFile(z) as zf:
                    zf.extractall(TOOLS)
            if self.os != "win32":
                pt = TOOLS / "platform-tools"
                for name in ("adb", "fastboot"):      # only the copies just extracted here, never a system binary on PATH
                    t = pt / name
                    if t.exists():
                        t.chmod(0o755)
                if self.os == "darwin":
                    subprocess.run(["xattr", "-dr", "com.apple.quarantine", str(TOOLS)], capture_output=True)
            ui.ok("adb ready")
            return self.adb()
        except Exception as e:   # network, disk, zip
            ui.bad(f"could not fetch it: {e}")
            ui.info("check the internet connection and try again")
            return None


# ----------------------------------------------------------------------------- the EDL link
class Edl:
    """Every EDL operation, through the bundled tool. `runner` is swapped for a fake in tests and in --dry-run.

    The tool rejects any option a command does not list (it prints its usage and does nothing), so each
    command gets exactly the options it takes: --memory only where it is accepted, and --vid/--pid on
    every one so the tool talks only to a device in EDL mode (in dump mode it would copy the device's
    memory to disk instead)."""

    TAKES_MEMORY = frozenset({"printgpt", "r", "rs", "w", "ws", "e"})
    TRANSPORT = re.compile(r"USBError|Sahara error|Pipe error|No such device|LIBUSB_ERROR|Errno 19|Errno 5\b|"
                           r"device not found|\[installer\] (?:the device is gone|no answer)", re.I)

    def __init__(self, env: Env, ui: Ui, runner=None, expected: dict = None, adb_runner=None):
        self.env, self.ui = env, ui
        self.runner = runner or self._run_real
        self.adb_runner = adb_runner   # tests: a function taking adb's arguments, returning its output
        self.expected = expected or dict(PARTITIONS)
        self.table = {}
        self.identity = {}
        self.disk_bytes = None         # the storage's size, as the loader reports it (total_blocks x 512)
        self.digest_works = None       # None: not tried on this connection; then True or False
        self.last_how = None           # how the last device_sha answered: "device checksum" or "read back"
        self.workdir = LOGS / "edl-work"
        self.unit = None               # the storage maker:serial this operation confirmed (rule A); every command checks it
        self.entries = 0               # EDL connections made (a resumed backup is re-checked against the live device)
        self.android_gone = False      # a look found no Android device since before_switch last asked (the cable was out)
        self.held_for = ""             # what a tablet kept in Android is waited for, when it is not the switch any more
        self.before_switch = None      # Unlock's look at a tablet before it is sent to EDL mode: False keeps it in Android
        self.left_edl = False          # after an unconfirmed reset: the device is no longer in flashing mode

    # -- running the tool
    def argv(self, verb: str, *args) -> list:
        a = [f"--loader={getattr(self.env, 'loader', None) or LOADER}", f"--vid=0x{USB_VID:04x}", f"--pid=0x{PID_EDL:04x}"]
        if verb in self.TAKES_MEMORY:
            a.append("--memory=emmc")
        kit = []
        if self.unit:
            kit.append(EXPECT_OPT + self.unit)
        if MODEL_CHECK and GO7_MODEL:
            kit.append(MODEL_OPT + GO7_MODEL)
        return kit + a + [verb] + [str(x) for x in args]

    def run(self, verb: str, *args, timeout=3600, idle=240, show=False):
        rc, out = self.runner(self.argv(verb, *args), timeout, idle, show)
        found = parse_identity(out)
        if "[installer] another unit" in out or "[installer] more than one device" in out or "[installer] another model" in out:
            raise WrongUnit("the device on USB is not the one this job started with, or there is more than one; "
                            "nothing was sent to it")
        if self.unit and found.get("emmc") and found["emmc"] != self.unit:
            raise WrongUnit(f"the connection reached another device ({found['emmc']}, not {self.unit})")
        if found:
            self.identity.update(found)
        blocks = re.search(r"total_blocks\s*:\s*(\d+)", out)
        if blocks:
            self.disk_bytes = int(blocks.group(1)) * SECTOR
        return rc, out

    def _run_real(self, argv, timeout, idle, show):
        self.workdir.mkdir(parents=True, exist_ok=True)
        self.ui.log("$ edl " + " ".join(argv))
        p = subprocess.Popen(self.env.tool("--edl", *argv), stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                             cwd=str(self.workdir))
        q = queue.Queue()

        def pump():
            buf = b""
            while True:
                b = p.stdout.read1(4096) if hasattr(p.stdout, "read1") else p.stdout.read(1)
                if not b:
                    break
                buf += b
                while True:
                    cut = min([i for i in (buf.find(b"\n"), buf.find(b"\r")) if i >= 0], default=-1)
                    if cut < 0:
                        break
                    q.put(buf[:cut + 1].decode("utf-8", "replace"))
                    buf = buf[cut + 1:]
            if buf:
                q.put(buf.decode("utf-8", "replace"))
            q.put(None)

        threading.Thread(target=pump, daemon=True).start()
        out = []
        t0 = last = time.monotonic()
        detected = False
        usb_errors = 0
        try:
            while True:
                try:
                    line = q.get(timeout=0.5)
                except queue.Empty:
                    now = time.monotonic()
                    if not detected and now - t0 > 25:
                        out.append("\n[installer] the device is gone (not on USB)\n")
                        p.kill()
                        break
                    if now - t0 > timeout or now - last > idle:
                        out.append("\n[installer] no answer from the device in time\n")
                        p.kill()
                        break
                    continue
                if line is None:
                    break
                last = time.monotonic()
                # a lost USB handle makes the tool print the same USBError forever, which no idle timer catches
                # (2026-11-11: 18 million lines in ten minutes while the device sat in EDL): a burst of them is a
                # dead connection, ended here and reported like any other
                if "USBError" in line:
                    usb_errors += 1
                    if usb_errors > 200:
                        out.append("\n[installer] the USB connection broke (USBError repeating)\n")
                        p.kill()
                        break
                    if usb_errors > 5:
                        continue
                else:
                    usb_errors = 0
                out.append(line)
                self.ui.log(line.rstrip("\r\n"))
                if "Device detected" in line:
                    detected = True
                if "Hint:" in line and not detected:
                    out.append("\n[installer] the device is gone (not on USB)\n")
                    p.kill()
                    break
                if show:
                    self._progress(line)
        except KeyboardInterrupt:
            p.kill()
            p.wait()
            raise
        try:
            rc = p.wait(timeout=30)
        except subprocess.TimeoutExpired:
            p.kill()
            rc = p.wait()
        try:
            p.stdout.close()
        except OSError:
            pass
        if show:
            self.ui.progress_end()
        return rc, "".join(out)

    def _progress(self, line):
        s = line.strip("\r\n")
        if "%" in s and ("Progress" in s or "Read" in s or "Writ" in s):
            self.ui.progress(s[-78:])

    # -- device presence
    def present(self) -> dict:
        return self.env.usb_probe()

    def usb_reset(self) -> bool:
        try:
            r = subprocess.run(self.env.tool("--usb", "reset"), capture_output=True, text=True, timeout=60, cwd=str(HERE))
        except subprocess.TimeoutExpired:   # the caller reports the lost connection (review item 5)
            self.ui.log("[installer] the USB reset got no answer within a minute")
            return False
        time.sleep(3)
        return '"reset": true' in r.stdout

    # -- into EDL mode without the cable: the running Android restarts into it (adb reboot edl)
    def _adb(self, *args, timeout=60) -> str:
        if self.adb_runner:
            return self.adb_runner(list(args))
        if getattr(self, "no_adb", False):
            return ""
        p = self.env.adb() or self.env.fetch_adb()
        if not p:
            self.no_adb = True   # asked once and declined (or no network): the cable steps remain
            return ""
        self.adb_started = True
        try:
            r = subprocess.run([str(p)] + list(args), capture_output=True, text=True, timeout=timeout)
        except (OSError, subprocess.TimeoutExpired):
            return ""
        return (r.stdout + r.stderr).replace("\r", "")

    def adb_stop(self):
        """Stops the adb server the look for the device started (3.20). Left running, it greets the freshly written
        system at its first start with "Allow USB debugging?", and Android does not start the setup screen behind that
        question, so BookedOS's own first-start check found no home screen running and its check code said not well
        (clean-room install 2026-12-12)."""
        if getattr(self, "adb_started", False) or self.adb_runner:
            self._adb("kill-server", timeout=20)
            self.adb_started = False

    def adb_to_edl(self) -> str:
        """'sent' when the device was told to restart into EDL mode; else 'unauthorized', 'many', 'other', 'refused',
        'held' (before_switch keeps it in Android for now) or 'none'."""
        out = self._adb("devices")
        lines = [l for l in out.splitlines()[1:] if l.strip() and not l.startswith("*")]
        ready = [l.split("\t")[0] for l in lines if l.endswith("\tdevice")]
        waiting = [l for l in lines if l.endswith("\tunauthorized")]
        if len(ready) > 1 or (ready and len(lines) > len(ready)):     # 3.18: any other entry at all, also an offline one
            # also one allowed device beside one still asking: the allowed one may be another reader, and the Go 7 the
            # one waiting for its answer (review 2026-12-06)
            states = sorted(l.split("\t")[-1].strip() for l in lines)     # the states only: never a serial number
            self.ui.log(f"[installer] adb lists {len(lines)} devices: {', '.join(states)}")
            return "many"
        if not ready:
            return "unauthorized" if waiting else "none"
        serial = ready[0]
        brand = self._adb("-s", serial, "shell", "getprop", "ro.product.brand").strip().lower()
        booked = self._adb("-s", serial, "shell", "getprop", "ro.booxos.build").strip()
        if brand != "onyx" and not booked:
            return "other"
        if self.before_switch is not None and not self.before_switch(serial):
            return "held"           # the owner has something to do on the tablet first; the next look asks again
        for line in diag.device(lambda text: self._adb("-s", serial, "shell", text)):
            self.ui.log(line)
        self.ui.ok("device connected with USB debugging: switching it to EDL mode")
        self.sent_serial = serial   # who we are switching: bound BEFORE the command, so that even a lost or refused
        #                             acknowledgement (the tablet may have left the bus as it restarted) still names the
        #                             one tablet that must be the one to arrive in EDL mode. Install, Back up and Unlock
        #                             check it; without binding first, a refused ack let a swapped tablet through (review
        #                             round 5, finding 1).
        said = self._adb("-s", serial, "reboot", "edl").strip()
        if said.lower().startswith(("error", "adb: error", "adb: unable")):
            self.ui.log("[installer] the restart into EDL mode was not confirmed: " + said[:200])
            return "refused"        # not "sent": the next look tries again, and the cable steps follow in time
        return "sent"

    def wait(self, timeout=1800, cable_after=90, switch=True) -> bool:
        """switch=False: only wait. For a caller that sent its own tablet into EDL mode and must not have another one
        that is on adb sent after it. sent_serial: the adb serial of the device this wait sent, "" when it sent none."""
        self.sent_serial = ""
        try:
            return self._wait(timeout, cable_after, switch)
        finally:
            self.adb_stop()

    def _wait(self, timeout, cable_after, switch=True) -> bool:
        ui = self.ui
        if switch:
            ui.head("Connect the device")
            ui.say(ADB_STEPS)
        t0, last = time.time(), None
        adb_state, cable_shown, sent_at = None, False, None
        held_at = 0        # when the tablet was last kept in Android for its owner: no cable steps while that lasts
        mixed = False      # more than one Android device was listed: this wait switches no device by itself any more
        pnp_at, helped = t0, False   # helped: the driver steps were shown in this wait (once, review item 8)
        while time.time() - t0 < timeout:
            seen = self.present()
            if not seen.get("adb") and not seen.get("error"):
                self.android_gone = True
            if not seen.get("edl") and not seen.get("dump") and seen.get("adb") and adb_state != "sent" and not mixed and switch:
                asked_at = time.time()
                state = self.adb_to_edl()
                if state == "held" and time.time() - asked_at > 30:
                    t0 += time.time() - asked_at      # the owner was busy in there (a driver, another cable): not waiting time
                if state == "sent":
                    sent_at = time.time()
                elif state == "held":
                    held_at = time.time()
                elif state != adb_state:
                    if state == "unauthorized":
                        ui.info("allow USB debugging on the device's screen ...")
                    elif state == "many":
                        # this wait ends here: the device a later look finds would not be one the owner chose in this
                        # run (review rounds 8 and 9)
                        ui.bad("more than one Android device is connected. Leave only the Go 7 plugged in, then choose this again.")
                        return False
                    elif state == "other":
                        ui.bad("the device on USB is not a Boox: leave only the Go 7 plugged in")
                adb_state = state
            # the cable is the way in when Android does not start or USB debugging is off
            quiet_since = max(sent_at or t0, held_at)
            if not cable_shown and not seen.get("edl") and time.time() - quiet_since > cable_after + (180 if self.held_for else 0):
                ui.say(CABLE_STEPS)
                cable_shown = True
            if seen.get("error") == "timeout":    # one slow answer from the bus: ask again
                ui.log("[installer] the USB check got no answer within a minute; asking again")
                continue
            if seen.get("error"):
                ui.bad("the USB library stopped working: " + str(seen.get("detail") or seen["error"]))
                return False
            # Windows can list the device in Device Manager while the USB library does not see it yet (no driver):
            # then the driver steps are what is needed, not the cable steps (USB review 2026-12-03, item 4)
            if (self.env.os == "win32" and not helped and not seen.get("edl") and not seen.get("dump")
                    and time.time() - pnp_at > 15):
                pnp_at = time.time()
                driver = self.windows_edl_driver()
                if driver not in (None, "absent", "winusb"):
                    self.access_help(f"Windows lists the device (driver: {driver}) but the USB library does not", driver=driver)
                    helped = True
            if seen.get("edl") and seen.get("adb"):
                # a device in EDL mode AND an Android device: two devices (one that was sent into EDL mode is no longer
                # an Android device on USB), and the one in EDL mode may not be the one meant (review rounds 3 and 4)
                # this wait ends here: which device a later look would find is not the owner's choice any more (review
                # rounds 7 and 8: the first could leave USB and the other take its place)
                ui.bad("one device is in EDL mode and another Android device is connected. Unplug the one you are not")
                ui.bad("working on, then choose this again.")
                return False
            if seen.get("edl_count", 1) > 1:
                if last != "many":
                    ui.bad("more than one device is in EDL mode on this computer: unplug all but the one to work on")
                    last = "many"
                time.sleep(2)
                continue
            if seen.get("edl") and seen.get("edl_access") is False:
                if not helped:
                    self.access_help(seen.get("edl_error", ""), seen.get("edl_count", 1))
                    helped = True
                last = "access"
                time.sleep(2)
                continue
            if seen.get("edl"):
                # Windows: the USB library may see one device while Device Manager lists two (one without a driver)
                if self.env.os == "win32" and self.windows_edl_driver() == "many":
                    if last != "many":
                        ui.bad("more than one device is in EDL mode on this computer: unplug all but the one to work on")
                        last = "many"
                    time.sleep(2)
                    continue
                ui.ok(f"EDL connection detected ({int(time.time() - t0)} s)")
                ui.log("USB connection: " + diag.usb_words(seen.get("edl_usb") or {})
                       + (f", Windows driver {self.windows_edl_driver()}" if self.env.os == "win32" else ""))
                return True
            if seen.get("dump"):
                if last != "dump":
                    ui.info("the device is in dump mode, which cannot be used: do the EDL cable steps 2 to 5 again")
                    if not cable_shown:
                        ui.say(CABLE_STEPS)
                        cable_shown = True
                    last = "dump"
            elif last != "none":
                ui.info(((self.held_for or "waiting for the switch on the device ...") if adb_state == "held" else "waiting for the device ...")
                        + "  (Ctrl+C to go back)")
                last = "none"
            time.sleep(1)
        ui.bad("no EDL connection after 30 minutes")
        return False

    @staticmethod
    def windows_edl_driver():
        """The driver Windows has bound to the exact 05C6:9008 entry: 'winusb', 'none', another service's name, or
        None when it cannot be told."""
        try:
            r = subprocess.run(["powershell", "-NoProfile", "-Command",
                                "Get-PnpDevice -PresentOnly | Where-Object { $_.InstanceId -like 'USB\\VID_05C6&PID_9008*' } | "
                                "ForEach-Object { 'present:' + (Get-PnpDeviceProperty -InstanceId $_.InstanceId -KeyName DEVPKEY_Device_Service).Data }"],
                               capture_output=True, text=True, timeout=30)
        except (OSError, subprocess.TimeoutExpired):
            return None
        if r.returncode != 0:
            return None
        lines = [l.strip() for l in r.stdout.splitlines() if l.strip().startswith("present:")]
        if len(lines) > 1:
            return "many"   # two flashing-mode devices (review item 4)
        if not lines:
            return "absent"
        return lines[0][len("present:"):].strip().lower() or "none"

    def access_help(self, error: str, edl_count: int = 1, driver="ask"):
        """The device is in EDL mode but this computer may not talk to it yet: what to do, once."""
        ui = self.ui
        ui.say("")
        zadig = RUNTIME / "windows" / "zadig.exe"
        if sys.platform == "win32" and driver == "ask":
            driver = self.windows_edl_driver()
        advice = windows_driver_advice(edl_count, driver) if sys.platform == "win32" else None
        if advice == "many":
            ui.bad("more than one device is in EDL mode on this computer: unplug all but the one to work on")
        elif advice in ("busy", "ask"):
            ui.warn("the device is in EDL mode but another program may be using it.")
            ui.info("  Close other USB tools (QPST, QFIL, other flashers, another copy of this installer),")
            ui.info("  then unplug the device and do the EDL cable steps again.")
            if advice == "ask":
                ui.info("  If it still cannot be opened: Device Manager shows it as QHSUSB_BULK or Qualcomm HS-USB")
                ui.info("  QDLoader 9008. If that entry has no driver or not WinUSB, open Zadig "
                        + (f"(in this folder: {zadig})," if zadig.exists() else "(from zadig.akeo.ie),"))
                ui.info("  Options > List All Devices, pick that entry (USB ID 05C6 9008), choose WinUSB, Install Driver.")
        elif sys.platform == "win32" and zadig.exists():
            ui.warn("the device is in EDL mode; Windows needs the WinUSB driver for it, once. Zadig opens now:")
            ui.info("  1. Allow it when Windows asks.")
            ui.info("  2. In the list at the top, pick QHSUSB_BULK or Qualcomm HS-USB QDLoader 9008. USB ID must")
            ui.info("     show 05C6 9008. Never pick any other device (mouse, keyboard, phone).")
            ui.info("  3. WinUSB is already chosen on the right: click Install Driver or Replace Driver.")
            ui.info("  If the button says Install WCID Driver, nothing is picked yet: do not click it, pick the")
            ui.info("  device first. If the list has no such entry, close Zadig, do the EDL cable steps again.")
            ui.info("  Zadig closes itself when the driver is in, and this screen carries on by itself.")
            try:
                os.startfile(str(zadig), cwd=str(zadig.parent))   # it reads zadig.ini there; asks for admin itself
            except OSError as e:
                ui.bad(f"Zadig could not be opened ({e}): open {zadig} yourself")
        elif sys.platform == "win32":
            ui.warn("the device is in EDL mode; Windows needs the WinUSB driver for it, once:")
            ui.info("  1. Download Zadig from zadig.akeo.ie and open it.")
            ui.info("  2. Options > List All Devices.")
            ui.info("  3. Pick 'QHSUSB_BULK' (or the Qualcomm HS-USB QDLoader device) in the list.")
            ui.info("  4. Choose WinUSB on the right, click Install Driver (or Replace Driver), wait for it.")
            ui.info("  Leave the device connected: this screen carries on by itself once the driver is in.")
        elif sys.platform.startswith("linux"):
            ui.warn("the device is in EDL mode but this user may not reach it over USB.")
            if self.env.linux_rule_ok(denied=True):
                ui.info("  This screen carries on by itself once the device can be reached; if it does not, unplug")
                ui.info("  the device and do the EDL cable steps again.")
            else:
                ui.info("  Quit (Ctrl+C), start the installer again and let it add the USB rule, then redo the cable steps.")
        else:
            ui.warn("the device is in EDL mode but cannot be opened: close any other program that uses it.")
        ui.log(f"[installer] cannot open the device: {error}")

    # -- one connection
    def fresh_connection(self):
        """A new EDL connection: the tool's notes about the previous one must not carry over."""
        self.table, self.digest_works = {}, None
        try:
            (self.workdir / "edl_config.json").unlink()
        except FileNotFoundError:
            pass

    def connect(self, need_userdata=None, quiet=False) -> dict | None:
        """Wait for the device, read its partition table and who it is. The live sizes, or None. The unit read here is
        the one every later command of the operation must reach (rule A)."""
        if not self.wait():
            return None
        self.fresh_connection()
        self.unit, self.identity = None, {}
        self.entries += 1
        live = self.check_gpt(need_userdata, quiet=quiet)
        if live is None:
            return None
        if not self.identity.get("emmc"):
            self.ui.bad("the device did not say which unit it is (its storage serial number); nothing will be done")
            return None
        self.unit = self.identity["emmc"]
        return live

    def gpt(self) -> dict:
        rc, out = self.run("printgpt", timeout=600)
        self.table = parse_gpt_full(out)
        return {n: e["size"] for n, e in self.table.items()}

    def check_gpt(self, need_userdata=None, quiet=False) -> dict | None:
        """The Go 7's table, exactly, or None. Returns the live sizes."""
        ui = self.ui
        live = self.gpt()
        if not live:
            ui.bad("could not read the partition table (is the cable button released? is the device in EDL mode?)")
            return None
        bad = [(n, s, live.get(n)) for n, s in self.expected.items() if live.get(n) != s]
        if bad:
            ui.bad("this is not a Boox Go 7 partition table; nothing will be written")
            for n, want, got in bad[:6]:
                ui.info(f"{n}: expected {want:,}, found {got}")
            return None
        for need in (USERDATA, DEVINFO):
            if need not in live:
                ui.bad(f"no {need} partition in the table; nothing will be written")
                return None
        if need_userdata is not None and live[USERDATA] != need_userdata:
            ui.bad(f"the personal data partition is {live[USERDATA]:,} bytes, the backup's is {need_userdata:,}: not the same device")
            return None
        if not quiet:
            ui.ok("partition table matches the Boox Go 7")
        return live

    def active_slot(self):
        a = self.table.get("boot_a", {}).get("active")
        b = self.table.get("boot_b", {}).get("active")
        if a is True and b is False:
            return "a"
        if b is True and a is False:
            return "b"
        return None

    def reconnect(self) -> bool:
        """After a lost connection: the cable steps again, then the same device must come back."""
        ui = self.ui
        before, unit = dict(self.identity), self.unit
        ui.bad("the EDL connection was lost.")
        ui.say("  Nothing is lost: do the cable steps again and the job carries on from where it stopped.")
        if not self.connect(quiet=True):
            return False
        same = same_device(before, self.identity)
        if self.unit != unit or same is not True:
            ui.bad("a different Go 7 is connected now (or it cannot be confirmed as the same one); this job belongs to "
                   "the first one. Stopping.")
            self.unit = None
            return False
        ui.ok("same device back; carrying on")
        return True

    # -- device checksums
    def digest(self, start: int, nbytes: int):
        """The device's own SHA-256 of nbytes from byte offset start, or None when it cannot give one."""
        if not DEVICE_DIGEST or self.digest_works is False or nbytes <= 0 or start % SECTOR or nbytes % SECTOR:
            return None
        content = (f'getsha256digest SECTOR_SIZE_IN_BYTES="{SECTOR}" num_partition_sectors="{nbytes // SECTOR}"'
                   f' physical_partition_number="0" start_sector="{start // SECTOR}"')
        rc, out = self.run("send", content, timeout=1800, idle=900)
        d = parse_digest(out) if rc == 0 else None
        if d is None and self.TRANSPORT.search(out):
            raise TransportDead("checksum")
        if self.digest_works is None:
            self.digest_works = d is not None
            self.ui.log(f"[installer] device checksums {'work' if d else 'are not available'} on this connection")
        return d

    def device_sha(self, start: int, nbytes: int):
        """The SHA-256 of nbytes at byte offset start as the device holds them: the loader's own checksum when that is
        used (DEVICE_DIGEST), otherwise read back. None when neither answers."""
        d = self.digest(start, nbytes)
        if d is not None:
            self.last_how = "device checksum"
            return d
        self.last_how = "read back"
        probe = self.workdir / "compare.tmp"
        self.workdir.mkdir(parents=True, exist_ok=True)
        try:
            return self.read_sectors(start, nbytes, probe)
        finally:
            if probe.exists():
                probe.unlink()

    def matches(self, name: str, shas: list, length: int = None):
        """True when the device holds exactly these chunk hashes in the partition (its first `length` bytes), False
        when it differs, None when it could not be read. An unreadable comparison is never "different" (round 1
        item 7): the callers that write on a difference stop on None."""
        e = self.table.get(name)
        if not e:
            return None
        length = e["size"] if length is None else length
        n = (length + CHUNK - 1) // CHUNK
        if len(shas) != n:
            return None
        for i in range(n):
            size = min(CHUNK, length - i * CHUNK)
            got = self.device_sha(e["offset"] + i * CHUNK, size)
            if got is None:
                return None
            if got != shas[i]:
                return False
        return True

    def verify_erased(self, name: str, scratch: Path) -> bool:
        """After an erase: the whole partition read back, every 4096-byte block entirely 0x00 or entirely 0xFF. True
        only then. Raises TransportDead. About 50 minutes for the Go 7's personal data.
        Until 2026-12-06 the first byte decided one value for the whole partition; storage that answers an erase
        partly with zeros and partly with FF (session.erase writes zeros where the loader refuses) then failed every
        time, after the data was already gone, and left the device in flashing mode."""
        e = self.table[name]
        size = e["size"]
        n = (size + CHUNK - 1) // CHUNK
        block, zero, ff = 4096, bytes(4096), b"\xff" * 4096
        for i in range(n):
            length = min(CHUNK, size - i * CHUNK)
            got = self.read_sectors(e["offset"] + i * CHUNK, length, scratch)
            try:
                if got is None:
                    return False
                if got not in (fill_chunk_sha(length, 0x00), fill_chunk_sha(length, 0xFF)):
                    with open(scratch, "rb") as f:          # a mix: each block must still be one erased value
                        while True:
                            piece = f.read(block)
                            if not piece:
                                break
                            if piece != zero[:len(piece)] and piece != ff[:len(piece)]:
                                return False
            finally:
                if scratch.exists():
                    scratch.unlink()
            if n > 1:
                self.ui.progress(f"{name}: checked {i + 1} of {n} parts erased")
        if n > 1:
            self.ui.progress_end()
        return True

    def restart_blocker(self, scratch: Path, slot: str = "a", clear_command: bool = False, ask=None):
        """Rule B's state checks on this connection before any restart: why the device must not be restarted, or None.
        The partition table is read again (the slot, positively), misc is read twice (the two reads must agree, and no
        recovery command may be pending: a pending wipe would run at the start).
        A whole-device Restore names the slot its backup ran on (it put the partition table back, so that slot is the
        one that starts) and clears a command that was waiting when the backup was made, as anyfw.Recover does: until
        2026-12-05 a backup of a tablet on its second slot, or with a harmless note in misc, was put back in full and
        then left in flashing mode with "ask for help"."""
        self.gpt()
        now = self.active_slot()
        if slot is None and now in ("a", "b"):
            slot = now          # a full restore of a backup that does not say its slot: the table just put back decides
        if now not in ("a", "b"):
            # both slots marked, or neither, or unreadable: nothing here says which system would start
            return "the system slot the device would start from cannot be read"
        if now != slot:
            if slot == "a":
                return "the device would start from its second system slot (or the slot cannot be read)"
            return "the device would not start from the system slot the backup ran on (or the slot cannot be read)"
        e = self.table.get("misc")
        if not e:
            return "the misc partition is missing from the table"

        def twice():
            reads = []
            for _ in (1, 2):
                if self.read("misc", scratch, e["size"]) is None:
                    return "misc could not be read"
                reads.append(scratch.read_bytes())
                scratch.unlink()
            return reads[0] if reads[0] == reads[1] else "two reads of misc differ"

        got = twice()
        if isinstance(got, str):
            return got
        def waiting(block):      # the command, or arguments for the recovery system alone (as devstate.bcb_verdict)
            return bool(block[:32].split(b"\0", 1)[0] or block[64:832].split(b"\0", 1)[0])
        if waiting(got) and clear_command:
            if ask is not None and not ask():
                return "a recovery command is pending in misc and was not cleared"
            want = clear_bcb(got[:4096]) + got[4096:]
            scratch.write_bytes(want[:4096])
            ok = self.write_sectors(e["offset"], scratch)
            scratch.unlink()
            if not ok:
                return "the waiting recovery command in misc could not be cleared"
            got = twice()
            if isinstance(got, str):
                return got
            if got != want:
                return "misc did not read back as written"
            self.ui.info("a recovery command was waiting in the backup (such as a factory reset); it was not run")
        if waiting(got):
            return "a recovery command is pending in misc (it would run at the next start)"
        return None

    # -- reading and writing
    def _transport(self, out: str) -> bool:
        return bool(self.TRANSPORT.search(out))

    def read(self, name: str, dest: Path, size: int) -> str | None:
        """Read one partition to dest; its sha256, or None when the read was wrong. Raises TransportDead."""
        for attempt in (1, 2):
            if dest.exists():
                dest.unlink()
            rc, out = self.run("r", name, dest, timeout=3 * 3600, show=True)
            if "Dumped sector" in out and dest.exists() and dest.stat().st_size == size:
                return sha256_file(dest)
            got = dest.stat().st_size if dest.exists() else 0
            self.ui.log(f"[installer] {name}: read not confirmed (rc {rc}, {got:,} of {size:,} bytes)")
            if self._transport(out):
                if attempt == 1 and self.usb_reset():
                    continue
                raise TransportDead(name)
            if attempt == 1:
                continue
        return None

    def read_sectors(self, start: int, nbytes: int, dest: Path) -> str | None:
        """Read nbytes from byte offset start into dest; its sha256, or None. Raises TransportDead."""
        for attempt in (1, 2):
            if dest.exists():
                dest.unlink()
            rc, out = self.run("rs", start // SECTOR, nbytes // SECTOR, dest, timeout=3600, show=True)
            if "Dumped sector" in out and dest.exists() and dest.stat().st_size == nbytes:
                return sha256_file(dest)
            if self._transport(out):
                if attempt == 1 and self.usb_reset():
                    continue
                raise TransportDead(f"sector {start // SECTOR}")
        return None

    def write(self, name: str, src: Path) -> bool:
        # the tool says "Wrote ..." when a write went through; the proven flash step trusts exactly that plus exit 0
        rc, out = self.run("w", name, src, timeout=3 * 3600, show=True)
        if rc == 0 and "Wrote" in out:
            return True
        if self._transport(out):
            raise TransportDead(name)
        return False

    def write_sectors(self, start: int, src: Path) -> bool:
        rc, out = self.run("ws", start // SECTOR, src, timeout=3600, show=True)
        if rc == 0 and "Wrote" in out:
            return True
        if self._transport(out):
            raise TransportDead(f"sector {start // SECTOR}")
        return False

    def erase(self, name: str) -> bool:
        rc, out = self.run("e", name, timeout=3600, idle=1800)
        if rc == 0 and "Erased" in out:
            return True
        if self._transport(out):
            raise TransportDead(name)
        return False

    def reset(self) -> bool:
        """Restart the device out of EDL. True only when the tool reports it was sent."""
        rc, out = self.run("reset", timeout=300)
        if rc == 0 and "Usage:" not in out and "Reset succeeded" in out:
            return True
        # a tablet that restarts before its answer arrives leaves a USB error in place of "Reset succeeded"
        # (2026-12-05). That is not proof: a cable pulled before the command arrived looks the same, so the restart stays
        # unconfirmed and the caller only says what was seen
        self.left_edl = False
        if "Mode detected" in out:
            time.sleep(3)
            try:
                seen = self.present()
                self.left_edl = seen.get("edl") is False and not seen.get("dump")
            except Exception:   # noqa: BLE001 the bus could not be listed
                pass
        return False

    # -- checked steps
    def verify_written(self, name: str, want_sha: str, chunk_shas: list, length: int, scratch: Path) -> str | None:
        """How a write was proved: 'device checksum' or 'read back', or None when what is on the device differs."""
        if self.matches(name, chunk_shas, length):
            return self.last_how
        size = self.table[name]["size"]
        got = self.read(name, scratch, size)
        try:
            if got is not None and length < size:
                got = sha256_span(scratch, length)
        finally:
            if scratch.exists():
                scratch.unlink()
        return "read back" if got == want_sha else None

    def write_checked(self, name: str, src: Path, length: int, want_sha: str, chunk_shas: list, scratch: Path) -> str:
        """Write and prove one partition; one more attempt if the first does not check out. Raises Abort."""
        ui = self.ui
        for attempt in (1, 2):
            ui.info(f"{name}: writing {human(length)}" + (f" ({minutes(length, 12)})" if length > (1 << 30) else ""))
            if not self.write(name, src):
                ui.bad(f"{name}: the write was not confirmed" + ("; trying once more" if attempt == 1 else ""))
                continue
            ui.info(f"{name}: checking what the device now holds")
            how = self.verify_written(name, want_sha, chunk_shas, length, scratch)
            if how:
                ui.ok(f"{name}: written and checked ({how})")
                return how
            ui.bad(f"{name}: what is on the device does not match" + ("; writing it once more" if attempt == 1 else ""))
        raise Abort(f"{name} could not be written correctly")


def chunk_hashes_of(path: Path, length: int = None) -> list:
    """The sha256 of every CHUNK of a file's first `length` bytes."""
    out = []
    length = path.stat().st_size if length is None else length
    with open(path, "rb") as f:
        left = length
        while left:
            h = hashlib.sha256()
            n = min(CHUNK, left)
            todo = n
            while todo:
                b = f.read(min(1 << 20, todo))
                if not b:
                    break
                h.update(b)
                todo -= len(b)
            out.append(h.hexdigest())
            left -= n
    return out


def zero_chunk_sha(n: int) -> str:
    return fill_chunk_sha(n, 0)


_FILL_SHAS = {}


def fill_chunk_sha(n: int, fill: int) -> str:
    """The SHA-256 of n bytes all equal to fill."""
    key = (n, fill)
    if key not in _FILL_SHAS:
        h = hashlib.sha256()
        z = bytes([fill]) * (1 << 20)
        while n:
            k = min(len(z), n)
            h.update(z[:k])
            n -= k
        _FILL_SHAS[key] = h.hexdigest()
    return _FILL_SHAS[key]


# ----------------------------------------------------------------------------- backups on disk
def load_manifest(folder: Path) -> dict | None:
    p = folder / "manifest.json"
    if not p.exists() or (folder / "INCOMPLETE-do-not-restore.txt").exists():
        return None
    try:
        m = json.loads(p.read_text())
    except (ValueError, OSError):
        return None
    return m if isinstance(m, dict) else None


def archives(m: dict):
    """(label, entry) for every archive a format-3 backup holds."""
    for name, e in m.get("partitions", {}).items():
        if "chunks" in e:
            for c in e["chunks"]:
                yield f"{name} part {c['index'] + 1} of {len(e['chunks'])}", c
        else:
            yield name, e


def describe(m: dict, live_identity: dict = None) -> str:
    kind = {"stock": "stock Onyx firmware", "modified": "modified system (BookedOS or other)"}.get(m.get("system"), "system")
    data = ("the whole device, byte for byte" if m.get("kind") == "whole-device" else
            "with personal data" if m.get("userdata_included") else "system only")
    when = m.get("created_local") or m.get("created_utc", "")
    who = ""
    if live_identity:
        s = same_device(m.get("device_id"), live_identity)
        who = "  [this device]" if s else "  [ANOTHER device]" if s is False else ""
    return f"{when}  {kind}, {data}{who}"


def verify_backup(folder: Path, ui: Ui) -> dict | None:
    """Every archive the manifest names is present, the right size and the right hash."""
    m = load_manifest(folder)
    if not m or m.get("format") != BACKUP_FORMAT or "partitions" not in m:
        if m and m.get("format") != BACKUP_FORMAT:
            ui.bad("that backup was made by an older version of this installer; take a new one")
        else:
            ui.bad("no usable backup in that folder")
        return None
    for name, _ in PARTITIONS:
        if name not in m["partitions"]:
            ui.bad(f"the backup has no {name}; it cannot be restored")
            return None
    gap = coverage_gap(m)
    if gap:
        ui.bad(f"the backup's record does not hold together ({gap}); it cannot be used")
        return None
    total = sum(e["gz_size"] for _, e in archives(m))
    done = 0
    ui.info(f"checking every file of the backup ({human(total)})")
    for label, e in archives(m):
        gz = folder / e["gz_file"]
        if not gz.exists():
            ui.bad(f"{e['gz_file']} is missing; this backup cannot be used")
            return None
        if gz.stat().st_size != e["gz_size"]:
            ui.bad(f"{e['gz_file']} is {gz.stat().st_size:,} bytes, the backup's record says {e['gz_size']:,}; it is damaged")
            return None
        if sha256_file(gz) != e["gz_sha256"]:
            ui.bad(f"{e['gz_file']} does not match its recorded hash; the file is damaged")
            return None
        done += e["gz_size"]
        ui.progress(f"checked {human(done)} of {human(total)}")
    ui.progress_end()
    ui.ok("backup checked: every file is present and intact")
    return m


def coverage_gap(m: dict):
    """What is wrong with a format-3 manifest's coverage, or None (round 1 item 5): every partition with a size and
    its hash (Restore then requires each size to equal the live partition's), the personal data's parts numbered from 0, in order, end to end, covering exactly its size, and
    every archive a plain file name of this folder, named once."""
    try:
        names = []
        for name, size in PARTITIONS:
            e = m["partitions"][name]
            size = e.get("size")
            if not isinstance(size, int) or size <= 0 or not re.fullmatch(r"[0-9a-f]{64}", str(e.get("sha256", ""))):
                return f"{name}: size or hash missing or wrong"
            cs = e.get("chunk_sha256")
            if cs is not None and len(cs) != (size + CHUNK - 1) // CHUNK:
                return f"{name}: chunk hashes do not cover it"
            names.append(e.get("gz_file"))
        ud = m["partitions"].get(USERDATA)
        if ud is not None:
            pos = 0
            for i, c in enumerate(ud.get("chunks") or []):
                if c.get("index") != i or c.get("offset") != pos or not 0 < c.get("size", 0) <= CHUNK:
                    return f"personal data part {i + 1} is out of place"
                if not re.fullmatch(r"[0-9a-f]{64}", str(c.get("sha256", ""))):
                    return f"personal data part {i + 1} has no hash"
                pos += c["size"]
                names.append(c.get("gz_file"))
            if not ud.get("chunks") or pos != ud.get("size"):
                return "the personal data parts do not cover the partition"
        if any(not isinstance(n, str) or not SAFE_FILE.fullmatch(n) for n in names) or len(set(names)) != len(names):
            return "an archive name is not a plain file name of the backup folder, or is named twice"
    except (KeyError, TypeError, AttributeError):
        return "missing fields"
    return None


def coherent_capture(m: dict) -> bool:
    """Rule D: the backup was taken in one continuous EDL session, or every resume was re-checked against the live
    device. Backups made before the kit recorded this (every one before milestone 0) have no evidence."""
    c = m.get("capture") or {}
    return c.get("session") == "continuous" or (c.get("session") == "resumed" and c.get("rechecked") is True)


def boot_chain_of(folder: Path, m: dict) -> dict:
    """The SHA-256 of each boot chain partition as the backup's own files hold it (not its manifest's claims)."""
    out = {}
    if m.get("kind") == "whole-device":
        import wholedisk
        for name in BOOT_CHAIN:
            out[name] = hashlib.sha256(wholedisk.extract(folder, m, name)).hexdigest()
        return out
    with tempfile.TemporaryDirectory() as td:
        for name in BOOT_CHAIN:
            e = m["partitions"][name]
            out[name] = expand(folder / e["gz_file"], Path(td) / name, e["size"])
    return out


def backup_stock_build(folder: Path, m: dict):
    """The known stock build the backup holds (its boot chain byte for byte, verified boot on), or None."""
    try:
        chain = boot_chain_of(folder, m)
        if m.get("kind") == "whole-device":
            import wholedisk
            vb = wholedisk.extract(folder, m, "vbmeta_a")
        else:
            with tempfile.TemporaryDirectory() as td:
                e = m["partitions"]["vbmeta_a"]
                expand(folder / e["gz_file"], Path(td) / "vb", e["size"])
                vb = (Path(td) / "vb").read_bytes()
    except (Abort, OSError, KeyError, ValueError, zlib.error):
        return None
    if vbmeta_flags(vb) != 0:
        return None
    return stock_build(chain)


def find_backups(roots) -> list:
    """Finished backups under these folders, newest first."""
    out = []
    for root in roots:
        root = Path(root)
        if not root.exists():
            continue
        for p in root.iterdir():
            if p.is_dir() and load_manifest(p):
                out.append(p)
    return sorted(out, key=lambda p: (load_manifest(p).get("created_utc", ""), p.name), reverse=True)


# ----------------------------------------------------------------------------- jobs
FULL, SYSTEM_ONLY, WHOLE = "full", "system", "whole"
WHOLE_TYPICAL = 62_537_072_640   # the Go 7's whole storage (for estimates before the device is read)


class Backup:
    def __init__(self, env: Env, ui: Ui, edl: Edl, root: Path = None):
        self.env, self.ui, self.edl = env, ui, edl
        self.root = root or BACKUPS

    def choose_mode(self):
        ui = self.ui
        ui.say("  Everything is copied to this computer, compressed, and checked byte for byte against")
        ui.say("  the device. Nothing on the device changes.")
        i = ui.pick("What to back up?", [
            f"The whole device, byte for byte: system, firmware, factory calibration and your personal data (the safest), {minutes(WHOLE_TYPICAL)}",
            f"The system and your personal data (apps, settings, notes, books), {minutes(sum(SIZES.values()) + USERDATA_TYPICAL)}",
            f"The system only, without personal data, {minutes(sum(SIZES.values()))}",
            "Back"])
        if i is None or i == 3:
            return None
        return (WHOLE, FULL, SYSTEM_ONLY)[i]

    def place(self, need: int = None) -> bool:
        """A folder that takes big files and has room to start; the user may name another one."""
        ui = self.ui
        need = need or SIZES["super"] + (4 << 30)
        while True:
            if not holds_big_files(self.root):
                ui.bad(f"{self.root} is on a drive formatted FAT, whose files stop at 4 GB")
            elif free_bytes(self.root) < need:
                ui.bad(f"not enough free space in {self.root}: {human(free_bytes(self.root))} free, {human(need)} needed to start")
            else:
                return True
            other = ui.ask("A folder on another drive to keep the backup in (Enter to go back)")
            if not other:
                return False
            self.root = Path(other).expanduser()

    def run(self, mode: str = None, connected: bool = False) -> Path | None:
        ui = self.ui
        ui.head("Back up the device")
        mode = mode or self.choose_mode()
        if mode is None:
            return None
        if mode == WHOLE:
            return self.whole(connected)
        with_ud = mode == FULL
        if not self.place():
            return None
        if not connected and not self.edl.connect():
            return None
        live = {n: e["size"] for n, e in self.edl.table.items()}
        if not live:
            return None
        if self.edl.identity:
            ui.info("device: " + ", ".join(f"{k} {v}" for k, v in sorted(self.edl.identity.items())))
        stamp = time.strftime("%Y-%m-%d_%H%M%S")
        dest = self.root / (stamp + ("-go7-full" if with_ud else "-go7-system"))
        dest.mkdir(parents=True, exist_ok=False)
        marker = dest / "INCOMPLETE-do-not-restore.txt"
        marker.write_text("This backup did not finish. Do not restore from it. Take a new one.\n")
        manifest = {"tool": f"BookedOS installer {VERSION}", "format": BACKUP_FORMAT, "device": "Boox Go 7", "mode": mode,
                    "created_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
                    "created_local": time.strftime("%Y-%m-%d %H:%M"),
                    "loader_sha256": LOADER_SHA, "device_id": dict(self.edl.identity), "active_slot": self.edl.active_slot(),
                    "partitions": {}, "userdata_included": with_ud}
        t0 = time.time()
        first_entry = self.edl.entries
        try:
            with KeepAwake():
                self.devinfo(dest, manifest)
                for name, _ in PARTITIONS:
                    manifest["partitions"][name] = self.retrying(lambda: self.one(name, live[name], dest))
                if with_ud:
                    manifest["partitions"][USERDATA] = self.userdata(dest, live[USERDATA])
                manifest["capture"] = self.capture_evidence(manifest, first_entry)
        except Abort as e:
            ui.bad(f"{e}; the backup is incomplete and will not be trusted")
            return self._fail(dest)
        except KeyboardInterrupt:
            ui.say("")
            ui.bad("stopped. Nothing on the device changed; this unfinished backup will not be offered for restore")
            return self._fail(dest)
        vb = self.small_blob(dest, manifest, "vbmeta_a")
        flags = vbmeta_flags(vb) if vb else None
        build = stock_build({n: manifest["partitions"][n]["sha256"] for n in BOOT_CHAIN})
        # stock: verified boot on AND the boot chain of a known stock build; verified boot on over an unknown chain is
        # "unknown", never stock (round 1 item 4)
        manifest["system"] = ("stock" if flags == 0 and build else "modified" if flags not in (0, None) else "unknown")
        manifest["stock_build"] = build
        manifest["firmware"] = {n: manifest["partitions"][n]["sha256"] for n in ("boot_a", "dtbo_a")}
        (dest / "manifest.json").write_text(json.dumps(manifest, indent=2, sort_keys=True))
        marker.unlink()
        ui.info("final check of the finished backup")
        if not verify_backup(dest, ui):
            marker.write_text("This backup failed its final check. Do not restore from it. Take a new one.\n")
            return None
        total = sum(e["gz_size"] for _, e in archives(manifest))
        ui.ok(f"backup complete in {int((time.time() - t0) / 60)} min: {dest} ({human(total)} on disk)")
        ui.say("  Keep this folder. Restore needs every file in it.")
        return dest

    def whole(self, connected: bool) -> Path | None:
        """Every byte of the storage (wholedisk.py); an unfinished backup of this device carries on."""
        import wholedisk
        ui = self.ui
        if not self.place(need=WHOLE_TYPICAL // 2):
            return None
        if not connected and not self.edl.connect():
            return None
        self.root.mkdir(parents=True, exist_ok=True)
        unfinished = [p for p in self.root.iterdir() if p.is_dir() and p.name.endswith("-go7-whole")
                      and (p / wholedisk.MARKER).exists() and (p / "manifest.json").exists()
                      and same_device(json.loads((p / "manifest.json").read_text()).get("device_id"), self.edl.identity)]
        dest = unfinished[0] if unfinished else self.root / (time.strftime("%Y-%m-%d_%H%M%S") + "-go7-whole")
        if unfinished:
            ui.info(f"carrying on with the unfinished backup {dest.name}")
        try:
            rc = wholedisk.backup(ui, self.edl, dest)
        except Abort as e:
            ui.bad(f"{e}. Stopped; nothing on the device changed")
            return None
        except KeyboardInterrupt:
            ui.say("")
            ui.bad("stopped. Nothing on the device changed; run the same backup again to carry on where it stopped")
            return None
        return dest if rc == 0 else None

    def capture_evidence(self, manifest: dict, first_entry: int) -> dict:
        """Rule D's evidence: one continuous EDL connection, or (after a lost connection, when the device may have run
        in between) every stored part read again from the live device and found equal. Raises Abort if one differs."""
        if self.edl.entries == first_entry:
            return {"session": "continuous"}
        ui = self.ui
        ui.info("the connection was lost during the backup: checking every stored part against the device again")
        for _ in range(4):
            entry = self.edl.entries
            try:
                for name, e in manifest["partitions"].items():
                    base = self.edl.table[name]["offset"]
                    if "chunks" in e:
                        same = True
                        for c in e["chunks"]:
                            got = self.edl.device_sha(base + c["offset"], c["size"])
                            same = None if got is None else (got == c["sha256"])
                            if same is not True:
                                break
                    else:
                        same = self.edl.matches(name, e["chunk_sha256"], e["size"])
                    if same is None:
                        raise Abort(f"{name} could not be read again to check it")
                    if same is False:
                        raise Abort(f"{name} changed on the device while the connection was down; take a new backup")
            except TransportDead:
                if not self.edl.reconnect():
                    raise Abort("the EDL connection was lost")
                continue
            if self.edl.entries == entry:
                ui.ok("every stored part still matches the device")
                return {"session": "resumed", "rechecked": True}
        raise Abort("the EDL connection keeps dropping (try another USB port or cable)")

    def retrying(self, step):
        """Run a device step; on a lost connection, reconnect to the same device and run it again."""
        for _ in range(4):
            try:
                return step()
            except TransportDead:
                if not self.edl.reconnect():
                    raise Abort("the EDL connection was lost")
        raise Abort("the EDL connection keeps dropping (try another USB port or cable)")

    def devinfo(self, dest: Path, manifest: dict):
        blob_path = dest / "devinfo.img"
        got = self.retrying(lambda: self.edl.read(DEVINFO, blob_path, self.edl.table[DEVINFO]["size"]))
        unlocked = devinfo_unlocked(blob_path.read_bytes()) if got else None
        manifest["bootloader_unlocked"] = unlocked
        self.ui.ok("bootloader: " + ("unlocked" if unlocked else "LOCKED" if unlocked is False else "unknown"))

    def small_blob(self, dest: Path, manifest: dict, name: str) -> bytes | None:
        e = manifest["partitions"].get(name)
        if not e:
            return None
        with tempfile.TemporaryDirectory() as td:
            raw = Path(td) / "x"
            expand(dest / e["gz_file"], raw, e["size"])
            return raw.read_bytes()

    def one(self, name: str, size: int, dest: Path) -> dict:
        """Read, compress and prove one partition. Its manifest entry; raises Abort."""
        ui = self.ui
        raw = dest / f"{name}.raw.tmp"
        gz = dest / f"{name}.img.gz"
        if free_bytes(dest) < size + gz_room(size):
            raise Abort(f"{name}: not enough free space left ({human(free_bytes(dest))} free)")
        ui.info(f"{name}: reading {human(size)}" + (f" ({minutes(size)})" if size > (1 << 30) else ""))
        try:
            got = self.edl.read(name, raw, size)
            if not got:
                raise Abort(f"{name}: the read did not come out right twice")
            chunks = []
            raw_sha = gzip_file(raw, gz, GZ_LEVEL_BACKUP, chunks)
            if raw_sha != got:
                raise Abort(f"{name}: the file changed between the read and the compression")
            if self.edl.matches(name, chunks):
                verified = "device checksum" if self.edl.last_how == "device checksum" else "read twice"
                ui.ok(f"{name}: " + ("the device's checksum of its flash matches the file, byte for byte"
                                     if verified == "device checksum" else "a second read matches the first, byte for byte"))
            else:
                ui.info(f"{name}: reading it a second time to compare")
                if self.edl.read(name, raw, size) != raw_sha:
                    raise Abort(f"{name}: two reads of it differ")
                verified = "read twice"
                ui.ok(f"{name}: read twice, identical")
        finally:
            if raw.exists():
                raw.unlink()
        if gz_content_sha(gz) != raw_sha:
            raise Abort(f"{name}: the archive does not decompress to what was read")
        return {"size": size, "sha256": raw_sha, "chunk_sha256": chunks, "gz_file": gz.name,
                "gz_size": gz.stat().st_size, "gz_sha256": sha256_file(gz), "verified": verified}

    def userdata(self, dest: Path, size: int) -> dict:
        """The personal data partition, one GiB at a time: each part read, proved and compressed on its own,
        so a USB hiccup costs one part, and little temporary space is needed."""
        ui = self.ui
        e = self.edl.table[USERDATA]
        n = (size + CHUNK - 1) // CHUNK
        ui.info(f"personal data: {human(size)} in {n} parts ({minutes(size)})")
        chunks = []
        t0 = time.time()
        for i in range(n):
            length = min(CHUNK, size - i * CHUNK)
            start = e["offset"] + i * CHUNK
            entry = self.retrying(lambda: self.userdata_part(dest, i, start, length))
            chunks.append(entry)
            stored = sum(c["gz_size"] for c in chunks)
            left = n - i - 1
            need = (stored / (i + 1)) * left + (2 << 30)
            if left and free_bytes(dest) < need:
                raise Abort(f"the disk is filling up: about {human(need)} more is needed for the rest, {human(free_bytes(dest))} free")
            eta = (time.time() - t0) / (i + 1) * left / 60
            ui.ok(f"personal data part {i + 1} of {n} done" + (f", about {int(round(eta))} min left" if left else ""))
        return {"size": size, "chunks": chunks, "verified": ", ".join(sorted({c["verified"] for c in chunks}))}

    def userdata_part(self, dest: Path, i: int, start: int, length: int) -> dict:
        tmp = dest / f"userdata.{i:03d}.raw.tmp"
        gz = dest / f"userdata.{i:03d}.img.gz"
        try:
            got = self.edl.read_sectors(start, length, tmp)
            if not got:
                raise Abort(f"personal data part {i + 1}: the read did not come out right twice")
            raw_sha = gzip_file(tmp, gz, GZ_LEVEL_BACKUP)
            if raw_sha != got:
                raise Abort(f"personal data part {i + 1}: the file changed between the read and the compression")
            if self.edl.digest(start, length) == raw_sha:
                verified = "device checksum"
            else:
                if self.edl.read_sectors(start, length, tmp) != raw_sha:
                    raise Abort(f"personal data part {i + 1}: two reads of it differ")
                verified = "read twice"
        finally:
            if tmp.exists():
                tmp.unlink()
        if gz_content_sha(gz) != raw_sha:
            raise Abort(f"personal data part {i + 1}: the archive does not decompress to what was read")
        return {"index": i, "offset": i * CHUNK, "size": length, "sha256": raw_sha, "gz_file": gz.name,
                "gz_size": gz.stat().st_size, "gz_sha256": sha256_file(gz), "verified": verified}

    def _fail(self, dest: Path):
        marker = dest / "INCOMPLETE-do-not-restore.txt"
        if not marker.exists():
            marker.write_text("This backup did not finish. Do not restore from it. Take a new one.\n")
        for t in dest.glob("*.raw.tmp"):
            try:
                t.unlink()
            except OSError:
                pass
        return None


def gz_room(size: int) -> int:
    """Room to keep for an archive while it is made: as big as the data at worst, plus a margin."""
    return size + (1 << 30)


class Restore:
    def __init__(self, env: Env, ui: Ui, edl: Edl, root: Path = None):
        self.env, self.ui, self.edl = env, ui, edl
        self.root = root or BACKUPS

    def choose(self) -> Path | None:
        ui = self.ui
        found = find_backups([self.root])
        ui.say("  Backups found here:" if found else "  No backups found next to this installer.")
        options = [f"{p.name}  ({describe(load_manifest(p))})" for p in found]
        options.append("A backup folder somewhere else (type its path)")
        i = ui.pick("Which one?", options)
        if i is None:
            return None
        if i < len(found):
            return found[i]
        p = ui.ask("Path to the backup folder")
        return Path(p.strip().strip("'\"")).expanduser() if p else None

    def run(self, folder: Path = None) -> bool:
        ui = self.ui
        ui.head("Restore a backup")
        folder = folder or self.choose()
        if not folder:
            return False
        fm = load_manifest(folder) or {}
        if fm.get("kind") == "whole-device" and (fm.get("capture") or {}).get("coherence") == 2:
            import anyfw          # a backup the one-connection installer made: any slot, same unit only
            with KeepAwake():
                return anyfw.Recover(self.env, ui, self.edl, folder, SITE, LOADER_SHA, USB_VID, PID_EDL,
                                     roots=[self.root]).run()
        if fm.get("kind") == "whole-device":
            return self.whole(folder)
        m = verify_backup(folder, ui)
        if not m:
            return False
        has_ud = USERDATA in m["partitions"]
        largest = max(e["size"] for _, e in archives(m))
        if not holds_big_files(folder) and largest > (4 << 30) - 1:
            ui.bad(f"{folder} is on a drive formatted FAT, whose files stop at 4 GB; copy the backup to your computer's drive first")
            return False
        if free_bytes(folder) < largest * 2 + (1 << 30):
            ui.bad(f"{human(largest * 2 + (1 << 30))} of free space is needed next to the backup while it is unpacked and checked; {human(free_bytes(folder))} free")
            return False
        ui.say(f"\n  The backup: {describe(m)}")
        live = self.edl.connect(need_userdata=m["partitions"][USERDATA]["size"] if has_ud else None)
        if not live:
            return False
        import anyfw
        unit = (self.edl.identity or {}).get("emmc", "")
        mine = {Path(folder).resolve()}
        others = [p for p in anyfw.outstanding_all([self.root, Path(folder).parent], unit) if p.resolve() not in mine]
        left = others[-1] if others else None
        if left is not None:
            # a backup of some partitions cannot finish a whole-device write that stopped halfway (round 3: asked before
            # the first write, not only before the restart)
            ui.bad(f"an install or a restore of the whole device stopped before it finished (backup {anyfw.mark_shown(left)}); nothing was written.")
            ui.bad("Choose Restore a backup and pick that backup.")
            return False
        same = same_device(m.get("device_id"), self.edl.identity)
        if same is False:
            ui.bad("this backup was taken from ANOTHER Go 7. A backup only goes back onto the device it came from")
            ui.info("(the personal data and the encryption keys belong to that device); nothing was written")
            return False
        wrong = [n for n, _ in PARTITIONS if m["partitions"][n]["size"] != live.get(n)]
        if wrong:
            ui.bad("the backup's partition sizes are not this device's (" + ", ".join(wrong) + "); nothing was written")
            return False
        with_ud = has_ud
        if has_ud and (same is not True or not coherent_capture(m)):
            # rule D: personal data only from a coherent capture of this very device
            ui.warn("the personal data in this backup cannot be put back: " +
                    ("the installer cannot confirm it was taken from this device" if same is not True else
                     "this backup was made before the installer recorded that it was taken in one go, so its parts "
                     "may come from different moments"))
            if ui.pick("What now?", ["Put the system back without personal data (the device starts like new)",
                                     "Back"]) != 0:
                ui.info("nothing was written")
                return False
            with_ud = False
        elif same is None:
            # a system-only backup holds nothing tied to one unit; the 2026-09-05 stock backup has no identity
            ui.warn("the installer cannot tell whether this backup was taken from this device")
            if not ui.confirm_word("SAME", "confirm this backup was taken from this very device"):
                ui.info("nothing was written")
                return False
        ui.say("  " + ("Personal data is included: apps, settings, notes and books come back." if with_ud
                       else "System only: the device comes back with this system and no personal data."))
        if m.get("active_slot") == "b":
            ui.bad("this backup is of a device that ran from its second system slot, and this kind of backup cannot put")
            ui.info("that back: the device would not start from it. Nothing was written. Use a whole-device backup.")
            return False
        # rule C: this Restore does not write the partition table, so it cannot change the active slot
        if self.edl.active_slot() != "a":
            ui.bad("this device starts from its second system slot (or its slot cannot be read). This backup cannot")
            ui.info("change that, so the device would not start from what it puts back. Nothing was written.")
            ui.info("Use a whole-device backup of this device (it puts the partition table back), or ask for help.")
            return False
        try:
            with KeepAwake():
                return self.restore(folder, m, with_ud)
        except WrongUnit as e:
            ui.bad(f"{e}. Stopped; the device was NOT restarted.")
            return False
        except KeyboardInterrupt:
            ui.say("")
            ui.bad("stopped. The device was NOT restarted. Run Restore again to finish; until then the device may not start.")
            return False

    def plan(self, m: dict, with_ud: bool):
        """What differs from the backup: only those parts are written. A part that cannot be read to compare stops the
        Restore before anything is written (round 1 item 7): unreadable is never "different"."""
        ui = self.ui
        ui.info("comparing the device with the backup")
        todo = []
        for name, _ in PARTITIONS:
            e = m["partitions"][name]
            same = self.edl.matches(name, e.get("chunk_sha256") or [e["sha256"]] * (e["size"] <= CHUNK))
            if same is None:
                raise Abort(f"{name} could not be read to compare it with the backup; nothing was written")
            if same:
                ui.ok(f"{name}: already exactly as in the backup")
            else:
                todo.append(name)
        parts = []
        if with_ud:
            base = self.edl.table[USERDATA]["offset"]
            for c in m["partitions"][USERDATA]["chunks"]:
                got = self.edl.device_sha(base + c["offset"], c["size"])
                if got is None:
                    raise Abort(f"personal data part {c['index'] + 1} could not be read to compare it; nothing was written")
                if got != c["sha256"]:
                    parts.append(c)
            ui.info(f"personal data: {len(parts)} of {len(m['partitions'][USERDATA]['chunks'])} parts differ from the backup")
        return todo, parts

    def restore(self, folder: Path, m: dict, with_ud: bool) -> bool:
        ui = self.ui
        try:
            todo, parts = Backup(self.env, ui, self.edl).retrying(lambda: self.plan(m, with_ud))
        except Abort as e:
            ui.bad(str(e))
            return False
        # Rule B: a system-only Restore ALWAYS erases the personal data, whether or not metadata differs this time, so
        # an interrupted earlier run can never leave stale encrypted data behind (the old data was encrypted under
        # metadata this system may not have; stock would stop at "Can't load Android system").
        wipe = not with_ud
        if not todo and not parts and not wipe:
            ui.ok("the device already holds exactly this backup; nothing to write")
            return self.restart(folder)
        size = sum(m["partitions"][n]["size"] for n in todo) + sum(c["size"] for c in parts)
        ui.say(f"\n  {len(todo)} system partitions" + (f" and {len(parts)} personal data parts" if with_ud else "")
               + f" will be written ({human(size)}, {minutes(size * 2, 12)}).")
        if wipe:
            ui.say("  The personal data now on the device is wiped and checked empty (about an hour): this backup does not")
            ui.say("  hold it, and the system it brings back could not read it. Copy off what you want to keep first.")
        if not ui.confirm_word("RESTORE", "write this backup onto the device"):
            ui.info("nothing was written")
            return False
        raw = folder / ".unpacked.tmp"
        scratch = folder / ".readback.tmp"
        runner = Backup(self.env, ui, self.edl)
        try:
            for name in todo:
                e = m["partitions"][name]
                runner.retrying(lambda: self.put_back(folder, name, e, raw, scratch))
            if parts:
                base = self.edl.table[USERDATA]["offset"]
                for k, c in enumerate(parts, 1):
                    runner.retrying(lambda: self.put_back_part(folder, base, c, raw, scratch))
                    ui.ok(f"personal data part {c['index'] + 1} written and checked ({k} of {len(parts)})")
            if wipe:
                self.erase_userdata(runner, scratch)
        except Abort as e:
            ui.bad(f"{e}. The device was NOT restarted. Run Restore again from the start.")
            return False
        finally:
            for t in (raw, scratch):
                if t.exists():
                    t.unlink()
        return self.restart(folder)

    def erase_userdata(self, runner, scratch: Path):
        """The personal data erased, then read back whole to prove it (the loader's "Erased" is not trusted alone).
        Raises Abort."""
        ui = self.ui
        ui.info("wiping the personal data")
        if not runner.retrying(lambda: self.edl.erase(USERDATA)):
            raise Abort("the wipe of the personal data was not confirmed")
        ui.info(f"checking the wipe: reading all {human(self.edl.table[USERDATA]['size'])} back ({minutes(self.edl.table[USERDATA]['size'])})")
        if not runner.retrying(lambda: self.edl.verify_erased(USERDATA, scratch)):
            raise Abort("the personal data did not read back erased")
        ui.ok("personal data wiped and checked")

    def put_back(self, folder: Path, name: str, e: dict, raw: Path, scratch: Path):
        self.ui.info(f"{name}: unpacking")
        got = expand(folder / e["gz_file"], raw, e["size"])
        if got != e["sha256"]:
            raise Abort(f"{name}: the unpacked image does not match the backup's record")
        self.edl.write_checked(name, raw, e["size"], e["sha256"], e.get("chunk_sha256") or chunk_hashes_of(raw), scratch)

    def put_back_part(self, folder: Path, base: int, c: dict, raw: Path, scratch: Path):
        got = expand(folder / c["gz_file"], raw, c["size"])
        if got != c["sha256"]:
            raise Abort(f"personal data part {c['index'] + 1}: the unpacked part does not match the backup's record")
        start = base + c["offset"]
        for attempt in (1, 2):
            if not self.edl.write_sectors(start, raw):
                continue
            if self.edl.digest(start, c["size"]) == c["sha256"]:
                return
            if self.edl.read_sectors(start, c["size"], scratch) == c["sha256"]:
                scratch.unlink()
                return
        raise Abort(f"personal data part {c['index'] + 1} could not be written correctly")

    def whole(self, folder: Path) -> bool:
        """A whole-device backup (wholedisk.py): every byte back, writing only what differs."""
        import wholedisk
        ui = self.ui
        try:
            m = wholedisk.check(ui, folder)
            ui.say(f"\n  The backup: {describe(m)}")
            scope = "all"
            if not coherent_capture(m):
                # rule D: a backup from before the kit recorded a coherent capture puts the system back, not the data
                ui.warn("this backup was made before the installer recorded that it was taken in one go, so its parts")
                ui.warn("may come from different moments: its personal data cannot be put back.")
                if ui.pick("What now?", ["Put the system back without personal data (the device starts like new)",
                                         "Back"]) != 0:
                    ui.info("nothing was written")
                    return False
                scope = "nodata"
            else:
                ui.say("  The whole device comes back exactly as it was then: system, firmware and personal data.")
            if not self.edl.connect():
                return False
            same = same_device(m.get("device_id"), self.edl.identity)
            if same is False:
                ui.bad("this backup was taken from ANOTHER Go 7. A backup only goes back onto the device it came from")
                ui.info("(the personal data and the encryption keys belong to that device); nothing was written")
                return False
            told = {}
            if not wholedisk.restore(ui, self.edl, folder, m, scope, report=told):
                return False
        except Abort as e:
            ui.bad(f"{e}. The device was NOT restarted; run Restore again to finish.")
            return False
        except TransportDead:
            ui.bad("the EDL connection was lost. The device was NOT restarted; run Restore again to finish.")
            return False
        except KeyboardInterrupt:
            ui.say("")
            ui.bad("stopped. The device was NOT restarted; run Restore again: it writes only what still differs")
            return False
        return self.restart(folder, whole=m, confirmed=bool(told.get("confirmed")))

    def restart(self, folder: Path = None, whole: dict = None, confirmed: bool = True) -> bool:
        """Rule B: restart only after the whole Restore finished on this connection, and only from a state that starts:
        slot A read positively, misc read twice and equal, no recovery command pending. Otherwise no restart."""
        ui = self.ui
        if not whole:
            # a backup of some partitions cannot finish a whole-device write that stopped halfway (review 2026-12-09)
            import anyfw
            unit = (self.edl.identity or {}).get("emmc", "")
            mine = {Path(folder).resolve()} if folder else set()
            others = [p for p in anyfw.outstanding_all([self.root] + ([Path(folder).parent] if folder else []), unit)
                      if p.resolve() not in mine]
            left = others[-1] if others else None
            if left is not None:
                ui.bad(f"The device was NOT restarted: an install or a restore of the whole device stopped before it finished (backup {anyfw.mark_shown(left)}).")
                ui.bad("Choose Restore a backup and pick that backup.")
                return False
        scratch = (folder or self.edl.workdir) / ".misc.tmp"
        self.edl.workdir.mkdir(parents=True, exist_ok=True)
        slot = (whole or {}).get("active_slot")
        try:
            ask = None if confirmed else (lambda: ui.confirm_word(
                "RESTORE", "clear a restart command that was waiting in the backup, then restart the device"))
            why = (self.edl.restart_blocker(scratch, slot if slot in ("a", "b") else None, clear_command=True, ask=ask)
                   if whole else self.edl.restart_blocker(scratch))
        except TransportDead:
            why = "the EDL connection was lost before the restart"
        finally:
            if scratch.exists():
                scratch.unlink()
        if why:
            ui.bad(f"the backup is back on the device, but it was NOT restarted: {why}.")
            ui.info("leave it as it is and ask for help; restarting it now could wipe it or leave it unable to start")
            return False
        if self.edl.reset():
            ui.ok("restore complete; the device is restarting")
        else:
            ui.ok("restore complete")
            if getattr(self.edl, "left_edl", False):
                ui.info("the device left flashing mode and is probably restarting. If its screen has not changed in a minute,")
                ui.info("hold its POWER button about 20 seconds until its light blinks twice, then tap POWER")
            else:
                ui.info("the restart was not confirmed: hold the device's POWER button about 20 seconds until its light blinks twice, then tap POWER")
        return True

class Heal:
    def __init__(self, env: Env, ui: Ui, adb_runner=None, wait_seconds=360):
        self.env, self.ui = env, ui
        self.adb_runner = adb_runner
        self.serial = None
        self.wait_seconds = wait_seconds
        self.removed_file = STATE / "heal-removed.txt"
        self.settings_file = STATE / "heal-settings.json"

    def adb(self, *args, timeout=120) -> str:
        a = (["-s", self.serial] if self.serial and args[:1] != ("devices",) else []) + list(args)
        if self.adb_runner:
            return self.adb_runner(a)
        p = self.env.adb() or self.env.fetch_adb()
        if not p:
            raise Abort("adb is not available")
        r = subprocess.run([str(p)] + a, capture_output=True, text=True, timeout=timeout)
        return (r.stdout + r.stderr).replace("\r", "")

    def device_ready(self) -> bool:
        ui = self.ui
        ui.say("  On Boox's own system: Apps > menu (three lines) > App Management > USB debug mode: on.")
        ui.say("  On BookedOS USB debugging is already on: plug in a USB data cable (or the EDL cable")
        ui.say("  without pressing its button), pull down the notifications, tap 'Charging this device")
        ui.say("  via USB' and choose File transfer.")
        ui.say("  When the device asks to allow USB debugging from this computer, allow it.")
        said = None
        for _ in range(self.wait_seconds // 2):
            out = self.adb("devices")
            lines = [l for l in out.splitlines()[1:] if l.strip() and not l.startswith("*")]
            ready = [l.split("\t")[0] for l in lines if l.endswith("\tdevice")]
            waiting = [l for l in lines if l.endswith("\tunauthorized")]
            if len(ready) > 1 or (ready and len(lines) > len(ready)):     # 3.18: any other entry at all, also an offline one
                # also one allowed device beside one still asking: the allowed one may not be the one meant
                ui.bad("more than one Android device is connected; leave only the Go 7 plugged in")
                return False
            if ready:
                self.serial = ready[0]
                # what Heal removed and what the settings were is kept per device: two readers healed from one
                # folder must each get their own state back
                tag = re.sub(r"[^A-Za-z0-9]", "", self.serial)[:32] or "device"
                for name in ("removed_file", "settings_file"):
                    f = getattr(self, name)
                    mine = f.with_name(f"{f.stem}-{tag}{f.suffix}")
                    if f.name.startswith("heal-") and f"-{tag}" not in f.name:
                        # a heal by an installer before 3.16 left one unnamed list: it belongs to the first device seen
                        if f.exists() and not mine.exists():
                            f.rename(mine)
                        setattr(self, name, mine)
                brand = self.adb("shell", "getprop", "ro.product.brand").strip()
                booked = self.adb("shell", "getprop", "ro.booxos.build").strip()
                if booked or brand.lower() != "onyx":
                    ui.bad("this device is not running the stock Onyx firmware (Heal is for stock only)")
                    return False
                ui.ok("stock Onyx device connected")
                return True
            state = "unauthorized" if any("unauthorized" in l for l in lines) else "none"
            if state != said:
                ui.info("allow USB debugging on the device's screen ..." if state == "unauthorized" else "waiting for the device ...")
                said = state
            time.sleep(2)
        ui.bad("no device over USB debugging")
        return False

    def run(self) -> bool:
        ui = self.ui
        ui.head("Heal the stock firmware")
        ui.say("  Removes the Onyx cloud, store, updater and telemetry apps for the main user, and")
        ui.say("  points time sync, connectivity checks and DNS at neutral services (Quad9 over TLS).")
        ui.say("  Your files stay, and the removed apps keep their own data for Undo, which is on this")
        ui.say("  screen and also puts your earlier settings back. Onyx puts its own time server back")
        ui.say("  at every boot; that one setting does not stick.")
        i = ui.pick("What now?", ["Heal", "Undo a previous heal", "Back"])
        if i is None or i == 2:
            return False
        try:
            if not self.device_ready():
                return False
            return self.undo() if i == 1 else self.heal()
        except Abort as e:
            ui.bad(str(e))
            return False

    def installed(self) -> set:
        return {l.replace("package:", "").strip() for l in self.adb("shell", "pm", "list", "packages", "--user", "0").splitlines() if l.startswith("package:")}

    def heal(self) -> bool:
        ui = self.ui
        ime = self.adb("shell", "settings", "get", "secure", "default_input_method").strip().split("/")[0]
        before = self.installed()
        # The keyboard in use is never removed. Stock 4.3.1 has two keyboards, both Onyx's, and until 3.24 Heal refused
        # while either was in use: nobody could get past that without another keyboard (a user's Go 7, 2026-12-27).
        # A keyboard in use that is not known to be there counts as no other: then both Onyx ones stay.
        keep = {ime} if ime in HEAL_KEYBOARDS else set() if ime in before else HEAL_KEYBOARDS
        removed, failed = [], []
        for pkg, what in HEAL_PACKAGES:
            if pkg in keep and pkg in before:
                ui.info(f"{what}: kept, so the device still has a keyboard. To have it removed too, install another keyboard, "
                        "choose it on the device, then run Heal again")
                continue
            if pkg not in before:
                ui.info(f"{what}: not present")
                continue
            # -k keeps the app's own data (alarms, recordings' index, mail settings), so Undo brings it back whole
            r = self.adb("shell", "pm", "uninstall", "-k", "--user", "0", pkg).strip()
            (removed if r.endswith("Success") else failed).append((pkg, what, r))
        # what each setting was, kept once (a second Heal must not record the healed values), so Undo can put it back
        STATE.mkdir(exist_ok=True)
        if not self.settings_file.exists():
            was = {k: self.adb("shell", "settings", "get", "global", k).strip() for k, _ in HEAL_SETTINGS}
            self.settings_file.write_text(json.dumps(was, indent=1) + "\n")
        for key, val in HEAL_SETTINGS:
            self.adb("shell", "settings", "put", "global", key, val)
        # check it all took
        after = self.installed()
        still = [(p, w) for p, w, _ in removed if p in after] + [(p, w) for p, w, _ in failed]
        wrong = [k for k, v in HEAL_SETTINGS if self.adb("shell", "settings", "get", "global", k).strip() != v]
        for p, w, _ in removed:
            if p not in after:
                ui.ok(f"{w} removed")
        STATE.mkdir(exist_ok=True)
        old = set(self.removed_file.read_text().split()) if self.removed_file.exists() else set()
        self.removed_file.write_text("\n".join(sorted(old | {p for p, _, _ in removed if p not in after})) + "\n")
        if still or wrong:
            for p, w in still:
                ui.bad(f"{w} ({p}) is still there")
            for k in wrong:
                ui.bad(f"the setting {k} did not take")
            return False
        ui.ok("time, connectivity check and DNS settings applied and read back")
        ui.ok(f"heal complete and checked: {len([1 for p, _, _ in removed])} packages removed")
        return True

    def undo(self) -> bool:
        ui = self.ui
        # only what Heal removed comes back: an app the owner had removed before stays removed. A heal by an older
        # installer left no list of its own; then every app Heal knows is put back, as before.
        mine = set(self.removed_file.read_text().split()) if self.removed_file.exists() else None
        for pkg, what in HEAL_PACKAGES:
            if mine is not None and pkg not in mine:
                continue
            r = self.adb("shell", "cmd", "package", "install-existing", pkg).strip()
            ui.info(f"{what}: {r.splitlines()[-1] if r else 'no answer'}")
        try:
            was = json.loads(self.settings_file.read_text()) if self.settings_file.exists() else None
        except ValueError:
            was = None
        for key, _ in HEAL_SETTINGS:
            old = (was or {}).get(key)
            if old in (None, "", "null"):
                self.adb("shell", "settings", "delete", "global", key)
            else:
                self.adb("shell", "settings", "put", "global", key, old)
        # check it all took before saying so
        after = self.installed()
        missing = [w for p, w in HEAL_PACKAGES if (mine is None or p in mine) and p not in after]
        wrong = []
        for key, _ in HEAL_SETTINGS:
            old = (was or {}).get(key)
            want = "null" if old in (None, "", "null") else old
            if self.adb("shell", "settings", "get", "global", key).strip() != want:
                wrong.append(key)
        if missing or wrong:
            for w in missing:
                ui.bad(f"{w} did not come back")
            for k in wrong:
                ui.bad(f"the setting {k} is not what it was before Heal")
            ui.say("  Nothing else was changed. Run Undo again; the list of what to put back is kept.")
            return False
        for f in (self.removed_file, self.settings_file):
            if f.exists():
                f.unlink()
        if was is None:
            ui.ok("undo complete: the Onyx apps are back and the settings are the firmware's own again")
        else:
            ui.ok("undo complete: the Onyx apps are back and the settings are what they were before Heal")
        return True


class Upgrade:
    def __init__(self, env: Env, ui: Ui, edl: Edl, image_dir: Path = None, backups_root: Path = None, boot_wait=900,
                 one_go: bool = False):
        self.env, self.ui, self.edl = env, ui, edl
        self.image_dir = image_dir or IMAGE_DIR
        self.backups_root = backups_root or BACKUPS
        self.boot_wait = boot_wait
        self.one_go = one_go          # Install: one confirmation up front, then backup, check and upgrade unattended
        self.confirmed = False

    def image(self) -> dict | None:
        """The shipped image set: every archive present, the right size and hash, and what it needs."""
        ui = self.ui
        m = load_manifest(self.image_dir)
        if not m or "images" not in m:
            ui.bad(f"the BookedOS image is not in {self.image_dir}")
            ui.info("this installer folder is incomplete; download it again")
            return None
        if not m.get("requires", {}).get("boot_a") or not m.get("requires", {}).get("dtbo_a"):
            ui.bad("the BookedOS image does not say which Onyx firmware it was built for; it will not be installed")
            return None
        for name in ("super", "vbmeta_a", "metadata"):
            e = m["images"].get(name)
            f = self.image_dir / (e or {}).get("gz_file", "")
            if not e or not f.exists() or f.stat().st_size != e["gz_size"]:
                ui.bad(f"the BookedOS image is incomplete ({name}); download the installer again")
                return None
            ui.info(f"{name}: checking {human(e['gz_size'])}")
            if sha256_file(f) != e["gz_sha256"]:
                ui.bad(f"the BookedOS image is damaged ({name}); download the installer again")
                return None
        ui.ok(f"BookedOS image checked: {m.get('display', m.get('built', ''))}")
        return m

    def run(self) -> bool:
        ui = self.ui
        ui.head("Install BookedOS" if self.one_go else "Upgrade to BookedOS")
        ui.say("  Writes BookedOS over the Android system, turns verified boot off for it, gives it")
        ui.say("  fresh metadata and wipes the personal data: the device comes up like new, on BookedOS.")
        ui.say("  A backup of this device's stock firmware is required first, so stock can always come back.")
        m = self.image()
        if not m:
            return False
        largest = max(e["size"] for e in m["images"].values())
        if not holds_big_files(self.image_dir):
            ui.bad("this folder is on a drive formatted FAT, whose files stop at 4 GB; copy the BookedOS folder to your computer's drive")
            return False
        if free_bytes(self.image_dir) < largest * 2 + (1 << 30):
            ui.bad(f"{human(largest * 2 + (1 << 30))} of free space is needed next to the installer while the image is unpacked and checked; {human(free_bytes(self.image_dir))} free")
            return False
        if self.one_go:
            ui.say("")
            ui.say("  Install does it all in one go, about 2 to 3 and a half hours, with nothing more to answer:")
            ui.say("    1. backs up the whole device to this computer, byte for byte, read twice (skipped if a")
            ui.say("       checked backup of this device is already here);")
            ui.say("    2. checks that backup again;")
            ui.say("    3. installs BookedOS and watches it start.")
            ui.say("  Your personal data is wiped from the device; the backup keeps it, and Restore puts it all back.")
            ui.say("  Keep the computer plugged in and the device connected until it says it is done.")
            if not ui.confirm_word("INSTALL", "back up this device and install BookedOS"):
                ui.info("nothing was done")
                return False
            self.confirmed = True
        if not self.edl.connect():
            return False
        try:
            with KeepAwake():
                return self.upgrade(m)
        except KeyboardInterrupt:
            ui.say("")
            ui.bad("stopped. The device was NOT restarted. Run Upgrade again to finish, or Restore your backup.")
            return False

    def stock_backup(self) -> Path | None:
        """The newest checked backup of THIS device's stock firmware; offers to take one if there is none."""
        ui = self.ui
        mine, unknown = [], []
        for p in find_backups([self.backups_root]):
            bm = load_manifest(p)
            if bm.get("system") != "stock" or not (bm.get("format") == BACKUP_FORMAT or bm.get("kind") == "whole-device"):
                continue
            if not backup_stock_build(p, bm):
                # its record says stock, but its boot chain is not a known stock build byte for byte
                ui.info(f"{p.name}: not a known stock firmware, so not a way back to stock")
                continue
            s = same_device(bm.get("device_id"), self.edl.identity)
            (mine if s else unknown if s is None else []).append(p)
        if mine:
            return mine[0]
        if unknown:
            p = unknown[0]
            ui.warn(f"the installer cannot tell whether the backup {p.name} was taken from this device")
            if ui.confirm_word("SAME", "confirm that backup was taken from this very device"):
                return p
        if self.one_go:
            ui.head("Step 1 of 3: back up the whole device")
            b = Backup(self.env, ui, self.edl, self.backups_root).run(WHOLE, connected=True)
            if not b:
                return None
            if not self.is_way_back(b):
                ui.info("restore a stock backup of it first (Restore a backup), then install")
                return None
            ui.head("Step 2 and 3: check the backup, install BookedOS")
            return b
        ui.bad("there is no backup of this device's stock firmware next to the installer.")
        ui.say("  One is needed first, so stock can always come back. The device is connected:")
        i = ui.pick("Take it now?", [f"Yes, the whole device byte for byte (the safest), {minutes(WHOLE_TYPICAL)}",
                                     f"Yes, the system and personal data, {minutes(sum(SIZES.values()) + USERDATA_TYPICAL)}",
                                     f"Yes, the system only, {minutes(sum(SIZES.values()))}",
                                     "No, go back"])
        if i not in (0, 1, 2):
            return None
        b = Backup(self.env, ui, self.edl, self.backups_root).run((WHOLE, FULL, SYSTEM_ONLY)[i], connected=True)
        if not b:
            return None
        if not self.is_way_back(b):
            ui.info("restore a stock backup of it first (menu 2), then upgrade")
            return None
        ui.head("Upgrade to BookedOS")
        return b

    def is_way_back(self, folder: Path) -> bool:
        """A backup just taken is a way back to stock only when it holds a known stock build, byte for byte."""
        m = load_manifest(folder) or {}
        if m.get("system") == "stock" and backup_stock_build(folder, m):
            return True
        if m.get("system") == "unknown":
            self.ui.bad("this device runs a firmware this installer does not know as stock (BookedOS is built over "
                        + ", ".join(STOCK_BUILDS)[:60] + "), so this backup is not a way back to stock.")
        else:
            self.ui.bad("this device is not on its stock firmware now, so this backup is not a way back to stock.")
        return False

    def compatible(self, m: dict, runner: Backup) -> bool:
        """Same Onyx firmware as BookedOS was built for (kernel and device tree), running from the first slot."""
        ui = self.ui
        req = m["requires"]
        slot = self.edl.active_slot()
        if slot != req.get("active_slot", "a"):
            ui.bad(f"this device starts from its {'second' if slot == 'b' else 'unknown'} system slot; BookedOS is built for the first.")
            ui.info("nothing was changed. Updating the stock firmware once more (Settings > About > System update) moves it back.")
            return False
        for name in ("boot_a", "dtbo_a"):
            size = self.edl.table[name]["size"]
            want = req[name]
            ok = size <= CHUNK and self.edl.matches(name, [want], size)
            if not ok:
                with tempfile.TemporaryDirectory(dir=str(self.image_dir)) as td:
                    got = runner.retrying(lambda: self.edl.read(name, Path(td) / name, size))
                ok = got == want
            if not ok:
                ui.bad("this device runs a different Onyx firmware than the one BookedOS was built for"
                       + (f" ({req['firmware']})" if req.get("firmware") else "") + ".")
                ui.info("nothing was changed. BookedOS is only installed over the firmware it was tested with.")
                return False
        ui.ok("Onyx firmware and boot slot are the ones BookedOS was built for")
        return True

    def upgrade(self, m: dict) -> bool:
        ui = self.ui
        runner = Backup(self.env, ui, self.edl, self.backups_root)
        try:
            backup = self.stock_backup()
            if not backup:
                return False
            whole = load_manifest(backup).get("kind") == "whole-device"
            if whole:
                import wholedisk
                bm = wholedisk.check(ui, backup)
            else:
                bm = verify_backup(backup, ui)
            if not bm:
                ui.info("take a new backup (menu 1), then upgrade")
                return False
            ui.ok(f"way back to stock: {backup.name}")
            if bm.get("bootloader_unlocked") is False:
                ui.bad("that backup recorded a LOCKED bootloader; BookedOS cannot be installed on this device")
                return False
            with tempfile.TemporaryDirectory(dir=str(self.image_dir)) as td:
                blob = Path(td) / "devinfo.img"
                got = runner.retrying(lambda: self.edl.read(DEVINFO, blob, self.edl.table[DEVINFO]["size"]))
                unlocked = devinfo_unlocked(blob.read_bytes()) if got else None
            if unlocked is False:
                ui.bad("this device's bootloader is LOCKED. Installing BookedOS on it would leave it unable to start.")
                for line in LOCKED_HELP:
                    ui.info(line)
                return False
            if unlocked is None:
                ui.bad("could not read the bootloader's lock state; nothing was changed")
                return False
            ui.ok("bootloader unlocked")
            if not self.compatible(m, runner):
                return False
        except Abort as e:
            ui.bad(f"{e}; nothing was changed")
            return False
        warn = ("Your personal data (apps, notes, books) is wiped; your backup holds it."
                if bm.get("userdata_included") else
                "Your personal data (apps, notes, books) is wiped and your backup does NOT hold it: copy off what you want to keep first.")
        ui.say(f"\n  {warn}")
        if not self.confirmed and not ui.confirm_word("UPGRADE", "install BookedOS"):
            ui.info("nothing was written")
            return False
        raw = self.image_dir / ".unpacked.tmp"
        scratch = self.image_dir / ".readback.tmp"
        try:
            for name in ("super", "vbmeta_a", "metadata"):
                e = m["images"][name]
                runner.retrying(lambda: self.put(name, e, raw, scratch))
            ui.info("wiping the personal data")
            if not runner.retrying(lambda: self.edl.erase(USERDATA)):
                raise Abort("the wipe was not confirmed")
            ui.ok("personal data wiped")
            # a pending "wipe me" request in misc would send the first start into recovery: put the
            # backup's block back (captured while stock was running), with any pending request cleared
            if whole:
                misc = clear_bcb(wholedisk.extract(backup, bm, "misc"))
                raw.write_bytes(misc)
                size = len(misc)
            else:
                me = bm["partitions"]["misc"]
                got = expand(backup / me["gz_file"], raw, me["size"], transform=clear_bcb)
                if got != me["sha256"]:
                    raise Abort("the backup's misc archive does not match its record")
                size = me["size"]
            want = sha256_file(raw)
            runner.retrying(lambda: self.edl.write_checked("misc", raw, size, want, chunk_hashes_of(raw), scratch))
        except Abort as e:
            ui.bad(f"{e}. The device was NOT restarted. Run Upgrade again, or Restore your backup.")
            return False
        finally:
            for t in (raw, scratch):
                if t.exists():
                    t.unlink()
        scratch = self.image_dir / ".misc.tmp"
        try:
            why = self.edl.restart_blocker(scratch)
        except TransportDead:
            why = "the EDL connection was lost before the restart"
        finally:
            if scratch.exists():
                scratch.unlink()
        if why:
            ui.bad(f"BookedOS is written and checked, but the device was NOT restarted: {why}.")
            ui.info("leave it as it is and ask for help, or Restore your backup")
            return False
        if self.edl.reset():
            ui.ok("BookedOS installed and checked; the device is restarting")
        else:
            ui.ok("BookedOS installed and checked")
            ui.info("the restart was not confirmed: hold the device's POWER button about 20 seconds until its light blinks twice, then tap POWER")
        return self.watch_first_start(m)

    def put(self, name: str, e: dict, raw: Path, scratch: Path):
        self.ui.info(f"{name}: unpacking")
        got = expand(self.image_dir / e["gz_file"], raw, e["size"])
        if got != e["sha256"]:
            raise Abort(f"{name}: the unpacked image does not match its record")
        size = self.edl.table[name]["size"]
        if e["size"] > size:
            raise Abort(f"{name}: the image is larger than the partition")
        self.edl.write_checked(name, raw, e["size"], e["sha256"], e.get("chunk_sha256") or chunk_hashes_of(raw), scratch)

    def watch_first_start(self, m: dict) -> bool:
        """BookedOS's first start, seen over USB: its USB debugging interface comes up once Android runs."""
        ui = self.ui
        ui.say("\n  The first start takes a few minutes; the screen stays on the start picture meanwhile.")
        ui.info("watching for BookedOS to come up over USB ...  (Ctrl+C to stop watching; the device carries on)")
        t0 = time.time()
        gone = False
        try:
            while time.time() - t0 < self.boot_wait:
                seen = self.env.usb_probe() if not hasattr(self.edl, "boot_seen") else self.edl.boot_seen()
                if seen.get("adb"):
                    ui.ok(f"BookedOS is running ({int(time.time() - t0)} s). Settings > About shows '{m.get('display', 'BookedOS')}'")
                    return True
                if seen.get("dump"):
                    ui.bad("the device stopped while starting (it shows up in dump mode).")
                    ui.info("Restore your backup with menu 2 to go back to stock; the log in the logs folder says what happened")
                    return False
                if seen.get("edl") and gone:
                    ui.bad("the device came back in EDL mode: the cable button was held. Release it, then hold POWER about 20 seconds and tap POWER")
                if not seen.get("edl"):
                    gone = True
                time.sleep(3)
        except KeyboardInterrupt:
            ui.say("")
            ui.info("stopped watching; the device carries on starting")
            return True
        ui.warn("BookedOS did not show up over USB within 15 minutes.")
        ui.info("If the screen shows the BookedOS start or lock screen, all is well (USB may simply be off).")
        ui.info("If it shows 'Can't load Android system' or keeps restarting: Restore your backup with menu 2.")
        return True


# ----------------------------------------------------------------------------- dry run
GO7_LAYOUT = [   # name, offset, size, active (the real Go 7 table, from printgpt)
    ("boot_a", 0x28080000, 0x6000000, True), ("boot_b", 0x2e080000, 0x6000000, False),
    ("super", 0x34080000, 0x180000000, False), ("vbmeta_system_a", 0x1c4000000, 0x10000, True),
    ("vbmeta_system_b", 0x1c4010000, 0x10000, False), ("metadata", 0x1c8000000, 0x1000000, False),
    ("dtbo_a", 0x208002000, 0x1800000, True), ("dtbo_b", 0x209802000, 0x1800000, False),
    ("misc", 0x20d802000, 0x100000, False), ("devinfo", 0x220000000, 0x1000, False),
    ("vbmeta_a", 0x234000000, 0x10000, True), ("vbmeta_b", 0x234010000, 0x10000, False),
    ("userdata", 0x241820000, 0xc4dfdbe00, False),
]


class FakeDevice:
    """A pretend Go 7 for --dry-run and the tests: the real table's names (sizes scaled down unless big),
    unlocked or not, its own serials, every read and write served from memory, every answer printed the
    way the tool prints it. Each command line is checked against the tool's own usage when it is here."""

    def __init__(self, unlocked=True, userdata_size=None, big=False, digest=True, emmc_serial=11112222,
                 slot="a", stock=True, boot_a=None, scale=1 << 20):
        self.unlocked = unlocked
        self.digest_ok = digest
        self.emmc_serial = emmc_serial
        self.slot = slot
        self.layout, pos = {}, 1 << 20
        for name, off, size, active in GO7_LAYOUT:
            s = size if big else min(size, scale if name not in (USERDATA, DEVINFO) else size)
            if name == USERDATA and not big:
                s = userdata_size or (3 * scale + 512 * 7)
            if name == DEVINFO:
                s = DEVINFO_SIZE
            self.layout[name] = {"offset": pos, "size": s,
                                 "active": (active if slot == "a" else not active) if name.endswith(("_a", "_b")) else False}
            pos += s + (-s % 4096) + 4096
        self.data = {}
        self.calls = []
        self.reset_count = 0
        self.fail = {}             # verb -> how many of the next calls fail with a USB error
        self.wrong_digest = 0      # the next n digests are wrong
        self.corrupt_reads = 0     # the next n reads return one flipped byte
        self.sahara = True         # the first connection starts the loader and says the chip serial
        self.refused = 0           # commands refused for naming another unit (rule A)
        self.unreadable = set()    # partitions whose reads fail (not the connection: the read itself)
        self.stock = stock
        self.boot_a = boot_a
        self.validate = load_usage()
        if stock and boot_a is None:
            # the pretend device's own firmware is a known stock build (its boot chain, at its scaled-down sizes)
            STOCK_BUILDS.setdefault(f"the pretend device's stock firmware ({scale}, {big})",
                                    {n: hashlib.sha256(self.content(n)).hexdigest() for n in BOOT_CHAIN})

    @property
    def sizes(self):
        return {n: e["size"] for n, e in self.layout.items()}

    def content(self, name):
        if name in self.data:
            return self.data[name]
        size = self.layout[name]["size"]
        if name == DEVINFO:
            b = bytearray(size)
            b[:13] = b"ANDROID-BOOT!"
            b[13] = 1 if self.unlocked else 0
            return bytes(b)
        if name in ("vbmeta_a", "vbmeta_b"):
            b = bytearray(size)
            b[:4] = b"AVB0"
            b[120:124] = struct.pack(">I", 0 if self.stock else 2)
            return bytes(b)
        if name == "boot_a" and self.boot_a is not None:
            return self.boot_a
        seed = hashlib.sha256(name.encode()).digest()
        if name == USERDATA:   # mostly zeros with a little content, like a real one
            b = bytearray(size)
            b[:len(seed)] = seed
            b[size // 2:size // 2 + len(seed)] = seed
            return bytes(b)
        if name == "misc":
            b = bytearray((seed * (size // len(seed) + 1))[:size])
            b[:2048] = bytes(2048)
            return bytes(b)
        return (seed * (size // len(seed) + 1))[:size]

    def span(self, start: int, n: int) -> bytes:
        """Any range of the pretend storage, as the real loader reads it: across partitions, gaps reading zero."""
        out = bytearray(n)
        for name, e in self.layout.items():
            lo, hi = max(start, e["offset"]), min(start + n, e["offset"] + e["size"])
            if lo < hi:
                out[lo - start:hi - start] = self.content(name)[lo - e["offset"]:hi - e["offset"]]
        return bytes(out)

    def put_span(self, start: int, blob: bytes):
        for name, e in self.layout.items():
            lo, hi = max(start, e["offset"]), min(start + len(blob), e["offset"] + e["size"])
            if lo < hi:
                c = bytearray(self.content(name))
                c[lo - e["offset"]:hi - e["offset"]] = blob[lo - start:hi - start]
                self.data[name] = bytes(c)

    def disk_bytes(self) -> int:
        """The pretend storage's size: its last partition and one more MiB (the spare partition table)."""
        return max(e["offset"] + e["size"] for e in self.layout.values()) + (1 << 20)

    def storage_report(self):
        return (f"firehose - Storage report:\nfirehose - total_blocks:122142720\nfirehose - block_size:512\n"
                f"firehose - manufacturer_id:214\nfirehose - serial_num:{self.emmc_serial}\nfirehose - mem_type:eMMC\n")

    def __call__(self, args, timeout, idle, show):
        expect = next((x[len(EXPECT_OPT):] for x in args if x.startswith(EXPECT_OPT)), None)
        args = [x for x in args if not x.startswith("--bookedos-")]   # the installer's own, as run_bundled_edl does
        if expect is not None and expect != f"214:{self.emmc_serial}":
            self.refused += 1
            return 1, ("main - Device detected :)\n" + self.storage_report() +
                       f"[installer] another unit: this connection reports 214:{self.emmc_serial}, the operation's unit "
                       f"is {expect}; nothing was sent\n")
        self.calls.append(list(args))   # only what the device accepted
        if self.validate:
            ok = self.validate(args)
            if ok is not True:
                return 1, f"Usage:\n  edl.py ... (the tool rejected: {ok})"
        a = [x for x in args if not x.startswith("--")]
        verb = a[0]
        if self.fail.get(verb):
            self.fail[verb] -= 1
            return 1, "Device detected :)\nusb.core.USBError: [Errno 32] Pipe error\n"
        head = "main - Device detected :)\n"
        if self.sahara:
            head += "Serial:            0x12345678\n"
            self.sahara = False
        head += self.storage_report()
        if verb == "printgpt":
            lines = [f"{n + ':':20s} Offset 0x{e['offset']:016x}, Length 0x{e['size']:016x}, Flags 0x0, UUID x, Type 0x1, Active {e['active']}"
                     for n, e in self.layout.items()]
            return 0, head + "Parsing Lun 0:\nGPT Table:\n-------------\n" + "\n".join(lines) + "\n"
        if verb == "send":
            if not self.digest_ok:
                return 1, head + "firehose - [LIB]: getsha256digest failed.\n"
            m = re.search(r'num_partition_sectors="(\d+)".*start_sector="(\d+)"', a[1])
            n, start = int(m.group(1)) * SECTOR, int(m.group(2)) * SECTOR
            d = hashlib.sha256(self.span(start, n)).hexdigest()
            if self.wrong_digest:
                self.wrong_digest -= 1
                d = "0" * 64
            return 0, head + f"b'<?xml version=\"1.0\" encoding=\"UTF-8\" ?>\\n<data>\\n<log value=\"Digest 0x{d.upper()}\" />\\n</data>'\n"
        if verb in ("r", "rs"):
            if verb == "r":
                e = self.layout[a[1]]
                blob, dest, start, cnt = self.content(a[1]), a[2], e["offset"] // SECTOR, e["size"] // SECTOR
                hit = a[1] in self.unreadable
            else:
                start, cnt, dest = int(a[1]), int(a[2]), a[3]
                blob = self.span(start * SECTOR, cnt * SECTOR)
                hit = any(max(start * SECTOR, self.layout[n]["offset"]) < min((start + cnt) * SECTOR,
                          self.layout[n]["offset"] + self.layout[n]["size"]) for n in self.unreadable)
            if hit:
                return 1, head + "firehose - [LIB]: Error reading sectors\n"
            if self.corrupt_reads:
                self.corrupt_reads -= 1
                blob = bytes([blob[0] ^ 1]) + blob[1:]
            Path(dest).write_bytes(blob)
            return 0, head + f"Progress: |##########| 100.0% Read (Sector 0x{cnt:X} of 0x{cnt:X})\nDumped sector {start} with sector count {cnt} as {dest}.\n"
        if verb == "w":
            e = self.layout[a[1]]
            blob = Path(a[2]).read_bytes()
            if len(blob) > e["size"]:
                return 1, head + "Error: file too big\n"
            self.data[a[1]] = blob + self.content(a[1])[len(blob):]
            return 0, head + f"Progress: |##########| 100.0% Write\nWrote {a[2]} to sector {e['offset'] // SECTOR}.\n"
        if verb == "ws":
            blob = Path(a[2]).read_bytes()
            self.put_span(int(a[1]) * SECTOR, blob)
            return 0, head + f"Wrote {a[2]} to sector {a[1]}.\n"
        if verb == "e":
            e = self.layout[a[1]]
            self.data[a[1]] = bytes(e["size"])
            return 0, head + f"Erased {a[1]} starting at sector {e['offset'] // SECTOR} with sector count {e['size'] // SECTOR}\n"
        if verb == "reset":
            self.reset_count += 1
            self.sahara = True
            return 0, head + "firehose - Reset succeeded.\n"
        return 1, f"unknown verb {verb}"


_USAGE = None


def load_usage():
    """A checker that answers True when the bundled tool would accept an argument list (its own usage,
    parsed by its own docopt), or the reason it would not; None when the tool is not in this folder."""
    global _USAGE
    if _USAGE is not None:
        return _USAGE or None
    _USAGE = False
    try:
        src = (SITE / "edlclient" / "edl.py").read_text()
        doc = re.search(r'^"""(.*?)"""', src, re.S | re.M).group(1)
        sys.path.insert(0, str(SITE))
        from docopt import docopt, DocoptExit

        def check(args):
            try:
                docopt(doc, argv=list(args), help=False, version=None)
                return True
            except DocoptExit:
                return "not a valid command line: " + " ".join(args)
            except SystemExit:
                return "not a valid command line: " + " ".join(args)
        _USAGE = check
    except Exception:
        _USAGE = False
    return _USAGE or None


class FakeEdl(Edl):
    """Edl over a FakeDevice: no USB. `drop` makes the next waits see nothing (a cable pulled)."""

    def __init__(self, env, ui, device: FakeDevice, present=True):
        super().__init__(env, ui, runner=device, expected={n: device.sizes[n] for n, _ in PARTITIONS})
        self.device, self.is_present = device, present
        self.waits = 0
        self.workdir = Path(tempfile.gettempdir()) / f"bookedos-fake-{os.getpid()}"
        self.boot_state = {"adb": ["05c6:901d"]}

    def present(self):
        return {"edl": self.is_present, "edl_access": True, "dump": False, "adb": []}

    def usb_reset(self):
        return True

    def wait(self, timeout=1800):
        self.waits += 1
        self.ui.head("Connect the device")
        self.ui.say(ADB_STEPS)
        if not self.is_present:
            self.ui.bad("no EDL connection (dry run: the device is unplugged)")
            return False
        self.ui.ok("EDL connection detected (dry run)")
        return True

    def boot_seen(self):
        return self.boot_state


def stage_fake_image(image: Path, device: FakeDevice):
    """A pretend BookedOS image set for --dry-run, sized to the fake device, built for its firmware."""
    image.mkdir(parents=True, exist_ok=True)
    m = {"display": "BookedOS dry run", "images": {},
         "requires": {"active_slot": "a", "firmware": "the pretend device's",
                      "boot_a": hashlib.sha256(device.content("boot_a")).hexdigest(),
                      "dtbo_a": hashlib.sha256(device.content("dtbo_a")).hexdigest()}}
    for name, fname in (("super", "super-gsi.img"), ("vbmeta_a", "vbmeta-disabled.img"), ("metadata", "metadata-fresh.img")):
        b = hashlib.sha256(f"bookedos-{name}".encode()).digest()
        data = bytearray((b * (device.sizes[name] // 32 + 1))[:device.sizes[name]])
        if name == "vbmeta_a":
            data[:4] = b"AVB0"
            data[120:124] = struct.pack(">I", 2)
        raw = image / fname
        raw.write_bytes(bytes(data))
        gz = image / (fname + ".gz")
        gzip_file(raw, gz, GZ_LEVEL_BACKUP)
        raw.unlink()
        m["images"][name] = {"gz_file": gz.name, "size": len(data), "sha256": hashlib.sha256(data).hexdigest(),
                             "gz_size": gz.stat().st_size, "gz_sha256": sha256_file(gz)}
    (image / "manifest.json").write_text(json.dumps(m, indent=2))


def fake_adb():
    """A pretend stock Onyx device over adb for --dry-run."""
    installed = {p for p, _ in HEAL_PACKAGES} | {"com.android.settings", "com.google.android.inputmethod.latin"}
    settings = {}

    def run(args):
        if args[:2] == ["-s", "FAKE0001"]:
            args = args[2:]
        if args[:1] == ["devices"]:
            return "List of devices attached\nFAKE0001\tdevice\n"
        if args[:3] == ["shell", "getprop", "ro.product.brand"]:
            return "Onyx\n"
        if args[:3] == ["shell", "getprop", "ro.booxos.build"]:
            return "\n"
        if args[:5] == ["shell", "settings", "get", "secure", "default_input_method"]:
            return "com.google.android.inputmethod.latin/.LatinIME\n"
        if args[:4] == ["shell", "pm", "list", "packages"]:
            return "".join(f"package:{p}\n" for p in sorted(installed))
        if args[:3] == ["shell", "pm", "uninstall"]:
            installed.discard(args[-1])
            return "Success\n"
        if args[:4] == ["shell", "settings", "put", "global"]:
            settings[args[4]] = args[5]
            return ""
        if args[:4] == ["shell", "settings", "get", "global"]:
            return settings.get(args[4], "null") + "\n"
        if args[:4] == ["shell", "settings", "delete", "global"]:
            settings.pop(args[4], None)
            return "Deleted 1 rows\n"
        if args[:4] == ["shell", "cmd", "package", "install-existing"]:
            installed.add(args[-1])
            return f"Package {args[-1]} installed for user: 0\n"
        return ""
    return run


# ----------------------------------------------------------------------------- menu
def main(argv=None) -> int:
    argv = list(sys.argv[1:] if argv is None else argv)
    if argv[:1] == ["--edl"]:
        return run_bundled_edl(argv[1:])
    if argv[:1] == ["--usb"]:
        return run_usb_tool(argv[1:])
    import argparse
    ap = argparse.ArgumentParser(description="BookedOS installer for the Boox Go 7")
    ap.add_argument("--dry-run", action="store_true", help="every job against a pretend device; nothing real is touched")
    ap.add_argument("--no-colour", action="store_true")
    ap.add_argument("--no-update-check", action="store_true", help="do not look for a newer installer at start")
    args = ap.parse_args(argv)
    log_path = LOGS / f"session-{time.strftime('%Y%m%d-%H%M%S')}.log"
    ui = Ui(colour=False if args.no_colour else None, log_path=log_path)
    banner(ui)
    ui.log(f"BookedOS installer {VERSION}, folder {ROOT}, {time.strftime('%Y-%m-%d %H:%M %z')}")
    for line in diag.computer(ROOT):
        ui.log(line)
    lock = SingleInstance()
    env = Env(ui, dry_run=args.dry_run)
    began = time.time()
    if not env.check():
        offer_log(ui, env, "starting the installer", IMAGE_DIR, began)
        return 1
    if not lock.acquire():
        ui.bad("another BookedOS installer window is already running; use that one (or close it first)")
        return 1
    if not args.dry_run and not args.no_update_check:
        import selfupdate
        if selfupdate.check(ui, VERSION, HERE, STATE, PAYLOAD, profile_keys()[0]):
            lock.release()
            ui.close()
            return subprocess.call([sys.executable, "-I", "-W", "ignore", str(HERE / "bookedos.py"), *argv, "--no-update-check"],
                                   cwd=str(HERE))
    try:
        if args.dry_run:
            with tempfile.TemporaryDirectory() as td:
                root = Path(td) / "backups"
                device = FakeDevice()
                edl = FakeEdl(env, ui, device)
                image = Path(td) / "image"
                stage_fake_image(image, device)
                ui.info(f"dry run: backups go to {root}, the image is a pretend one")
                return menu(ui, env, edl, root, image, heal_runner=fake_adb())
        return menu(ui, env, Edl(env, ui), BACKUPS, IMAGE_DIR)
    except Exception:
        ui.log(traceback.format_exc())       # the window may close before anyone reads it there
        ui.trouble.append(traceback.format_exc().strip().splitlines()[-1])
        offer_log(ui, env, "the menu", IMAGE_DIR, began)
        raise
    finally:
        lock.release()
        ui.say(f"\n  This session's log: {log_path}")
        ui.close()


def profile_keys(path_maintainer: Path = None):
    """The pinned profile keys, and a maintainer's own keys when that file exists on this computer."""
    pub = {k: base64.b64decode(v) for k, v in PROFILE_KEYS.items()}
    maint = {}
    try:
        maint = {k: base64.b64decode(v) for k, v in json.loads((path_maintainer or MAINTAINER_KEYS).read_text()).items()}
    except (OSError, ValueError):
        pass
    return pub, maint


def offer_log(ui, env, job: str, image_dir: Path, since: float):
    """Ask whether to send the log, after a job that went wrong. Never in a dry run."""
    if env.dry_run or not ui.trouble:
        return
    import sendlog
    try:
        image = json.loads((image_dir / "manifest.json").read_text()).get("display", "")
    except (OSError, ValueError, AttributeError):
        image = ""
    sendlog.offer(ui, job, image, VERSION, since)


AFTER_UNLOCK = (
    "  The bootloader is unlocked. Before BookedOS goes on the tablet:",
    "",
    "     1. Let the tablet start. If the unlock erased it, go through its first setup.",
    "     2. Turn USB debug mode on if it is off: Apps, the menu with three lines, App Management.",
    "     3. Leave the cable in and allow this computer when the tablet asks.",
    "",
)


def install_job(ui, env, edl, image_dir, backups_root, tool):
    """Menu "Install BookedOS". A locked tablet is offered the unlock right here, and the install goes on after it: until
    3.25 its owner was only told to look for another menu item (a user's Go 7, 2026-12-29). The unlock itself is the menu's,
    whole: its own text, the typed UNLOCK, the switch the owner turns on. Once it is done, what Android says about the lock
    is not asked again (a modified bootloader starts it): devinfo, read in EDL mode, decides, and there is no second offer."""
    import anyfw
    pub, maint = profile_keys()
    look = True
    while True:
        job = anyfw.Install(env, ui, edl, image_dir, backups_root, pub, SITE, LOADER_SHA, USB_VID, PID_EDL, tool, maintainer_keys=maint)
        job.look_lock = look
        result = job.run()
        if result or not job.locked or not look or env.dry_run:
            return result
        if not ui.yes("Read about the unlock and start it from here? (nothing happens before you type UNLOCK)", default="n") or ui.eof:
            # what Android says can be wrong on a tablet that was unlocked with a modified bootloader: the way past it
            if not (job.locked_by_android and not ui.eof
                    and ui.yes("Was this tablet unlocked before? Then the installer reads the lock itself, in EDL mode", default="n")):
                return result
            ui.trouble.clear()
            look = False
            continue
        ui.trouble.clear()                   # the lock is being dealt with; the unlock tells its own trouble
        unlock = anyfw.Unlock(env, ui, edl, image_dir, backups_root, SITE, LOADER_SHA, USB_VID, PID_EDL, tool, keys=pub,
                              maintainer_keys=maint)
        unlock.run()
        if not unlock.ready_to_install:
            return ""
        for line in AFTER_UNLOCK:
            ui.say(line)
        if not ui.yes("Go on with the install? Answer y when those three are done (n = later, from the menu)", default="y") or ui.eof:
            return "unlocked"
        look = False


def menu(ui, env, edl, backups_root, image_dir, heal_runner=None) -> int:
    any_layout = (json.loads((image_dir / "manifest.json").read_text()).get("layout") == "any"
                  if (image_dir / "manifest.json").is_file() else False)
    while True:
        ui.head("What would you like to do?")
        try:
            if any_layout:
                i = ui.pick("Choose", ["Install BookedOS (backs up first, all in one go)",
                                       "Back up the tablet (to this computer)",
                                       "Restore a backup",
                                       "Heal the stock firmware (privacy)",
                                       "Unlock the bootloader (advanced, erases the tablet)",
                                       "Send a note to BookedOS",
                                       "Quit"])
                i = {0: 0, 1: 1, 2: 2, 3: 3, 4: 6, 5: 7, 6: 5}.get(i, i)
            else:
                i = ui.pick("Choose", ["Install BookedOS (backs up first, all in one go)",
                                       "Back up the device (to this computer)",
                                       "Restore a backup",
                                       "Heal the stock firmware (privacy)",
                                       "Upgrade to BookedOS, step by step",
                                       "Send a note to BookedOS",
                                       "Quit"])
                i = {5: 7, 6: 5}.get(i, i)
        except KeyboardInterrupt:
            ui.say("\n  Bye.")
            return 0
        if ui.eof:
            ui.say("  Bye.")
            return 0
        ui.trouble.clear()
        began, result = time.time(), None
        try:
            if i is None:
                continue
            if any_layout and i in (0, 1):
                import anyfw
                tool = f"BookedOS installer {VERSION}"
                if i == 0:
                    with KeepAwake():
                        result = install_job(ui, env, edl, image_dir, backups_root, tool)
                else:
                    with KeepAwake():
                        result = anyfw.BackupJob(env, ui, edl, backups_root, SITE, LOADER_SHA, USB_VID, PID_EDL, tool).run()
            elif i == 0:
                result = Upgrade(env, ui, edl, image_dir, backups_root, one_go=True).run()
            elif i == 1:
                result = Backup(env, ui, edl, backups_root).run()
            elif i == 2:
                result = Restore(env, ui, edl, backups_root).run()
            elif i == 3:
                result = Heal(env, ui, adb_runner=heal_runner).run()
            elif i == 6:
                import anyfw
                tool = f"BookedOS installer {VERSION}"
                pub, maint = profile_keys()
                with KeepAwake():
                    result = anyfw.Unlock(env, ui, edl, image_dir, backups_root, SITE, LOADER_SHA, USB_VID, PID_EDL,
                                          tool, keys=pub, maintainer_keys=maint).run()
            elif i == 4:
                result = Upgrade(env, ui, edl, image_dir, backups_root).run()
            elif i == 7:
                if env.dry_run:                  # as the log after a problem: a dry run sends nothing
                    ui.info("dry run: a note is not sent from here")
                else:
                    import sendlog
                    sendlog.note(ui, VERSION)
            else:
                ui.say("  Bye.")
                return 0
        except KeyboardInterrupt:
            ui.say("")
            ui.info("stopped; back to the menu")
        except Abort as e:
            ui.bad(str(e))
        if not result or result in ("started", "not observed"):     # a problem it got past is none
            jobs = {0: "Install", 1: "Back up", 2: "Restore", 3: "Heal", 4: "Upgrade", 5: "Quit", 6: "Unlock", 7: "a note"}
            offer_log(ui, env, jobs.get(i, "the menu"), image_dir, began)


if __name__ == "__main__":
    sys.exit(main())
