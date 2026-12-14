# SPDX-License-Identifier: AGPL-3.0-only
"""The installer keeps itself current (installer 3.21).

At start the installer reads a small signed note from the update site. When it names a newer installer made for this
exact kit (the same tools and the same BookedOS image, so only the installer's own code differs), the installer fetches
that code, checks every file against the note, keeps its own files beside it, swaps the new ones in and starts again.
A newer installer made for a different kit is only mentioned, with where to get that kit. No answer, a note signed by
any key other than the pinned ones, or a file that does not match changes nothing: the installer simply carries on.

Note (JSON): {"update": "<the note JSON as a string>", "key": "<sha256 of the signer's DER public key>",
              "signature": "<base64 DER ECDSA P-256 / SHA-256 signature over the UTF-8 note string>"}
The note: {"kind": "installer-update", "schema": 1, "device": "go7", "version": "3.21", "kits": [<kit ids>],
           "files": {"<name>.py": {"sha256": "...", "size": n}}, "page": "https://bookedos.dev/install/"}
The files sit beside the note at <BASE>/<version>/<name>.
"""
import base64
import hashlib
import json
import re
import shutil
import ssl
import subprocess
import urllib.error
import urllib.request
from pathlib import Path

import devprofile

BASE = "https://ota.bookedos.dev/installer-update/go7"
NOTE_URL = BASE + ".json"
KIND, SCHEMA, DEVICE = "installer-update", 1, "go7"
NAME = re.compile(r"[a-z][a-z0-9_]{0,40}\.py")
NOTE_MAX, FILE_MAX, TOTAL_MAX = 64 << 10, 2 << 20, 12 << 20


class UpdateError(Exception):
    pass


def version_key(v: str):
    return tuple(int(x) for x in v.split("."))


KIT_FILES = ("payload.sha256", "bookedos-image/manifest.json", "bookedos-image/go7-profile.json")


def kit_id(payload: Path) -> str:
    """This kit apart from the installer's own code: its list of tools (with their hashes), its BookedOS image (the
    manifest pins every image file's hash) and its signed firmware profile."""
    h = hashlib.sha256()
    for rel in KIT_FILES:
        p = payload / rel
        h.update(rel.encode() + b"\0" + (p.read_bytes() if p.is_file() else b"-") + b"\0")
    return h.hexdigest()


def fetch(url: str, limit: int, agent: str, timeout: int = 10) -> bytes:
    """At most `limit` bytes. A Python that does not know the site's certificate authority (Windows) asks curl."""
    try:
        with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": agent}), timeout=timeout) as r:
            data = r.read(limit + 1)
    except (OSError, ValueError) as first:
        if not isinstance(getattr(first, "reason", first), ssl.SSLError):
            raise UpdateError(str(getattr(first, "reason", first))) from first
        try:
            data = subprocess.run(["curl", "-sSfL", "-m", str(timeout), "-A", agent, "--max-filesize", str(limit), url],
                                  capture_output=True, timeout=timeout + 15, check=True).stdout
        except (OSError, subprocess.SubprocessError):
            raise UpdateError(str(getattr(first, "reason", first))) from first
    if len(data) > limit:
        raise UpdateError(f"{url} is bigger than expected")
    return data


def load_note(envelope: bytes, public_keys: dict) -> dict:
    """The note, if a pinned key signed it and it is well formed; UpdateError otherwise."""
    try:
        env = json.loads(envelope)
        text, kid, sig = env["update"], env["key"], base64.b64decode(env["signature"], validate=True)
    except (ValueError, KeyError, TypeError) as e:
        raise UpdateError(f"update note unreadable: {e}")
    pub = public_keys.get(kid)
    if pub is None or devprofile.key_id(pub) != kid:
        raise UpdateError("update note signed by a key this installer does not trust")
    if not devprofile.verify(text.encode("utf-8"), sig, pub):
        raise UpdateError("update note signature does not verify")
    try:
        note = json.loads(text)
        ok = (note["kind"] == KIND and note["schema"] == SCHEMA and note["device"] == DEVICE
              and version_key(note["version"]) and isinstance(note["kits"], list) and note["files"]
              and all(NAME.fullmatch(n) and re.fullmatch(r"[0-9a-f]{64}", f["sha256"]) and 0 < int(f["size"]) <= FILE_MAX
                      for n, f in note["files"].items())
              and sum(int(f["size"]) for f in note["files"].values()) <= TOTAL_MAX)
    except (ValueError, KeyError, TypeError, AttributeError):
        ok = False
    if not ok:
        raise UpdateError("update note is not a well-formed installer update")
    return note


def apply(note: dict, here: Path, state: Path, current: str, agent: str, get=fetch):
    """Fetch every file into a staging folder, check it, keep the current files, then swap the new ones in.
    A failure part way puts the kept files back."""
    ver = note["version"]
    stage = state / f"update-{ver}"
    keep = state / f"installer-{current}"
    shutil.rmtree(stage, ignore_errors=True)
    stage.mkdir(parents=True)
    for name, f in sorted(note["files"].items()):
        data = get(f"{BASE}/{ver}/{name}", int(f["size"]), agent)
        if len(data) != int(f["size"]) or hashlib.sha256(data).hexdigest() != f["sha256"]:
            raise UpdateError(f"{name} fetched does not match the update note")
        (stage / name).write_bytes(data)
    keep.mkdir(parents=True, exist_ok=True)
    for name in note["files"]:
        if (here / name).is_file():
            shutil.copy2(here / name, keep / name)
    done = []
    try:
        for name in sorted(note["files"]):
            (stage / name).replace(here / name)
            done.append(name)
    except OSError:
        for name in done:
            if (keep / name).is_file():
                shutil.copy2(keep / name, here / name)
            else:
                (here / name).unlink(missing_ok=True)
        raise
    shutil.rmtree(stage, ignore_errors=True)


def check(ui, current: str, here: Path, state: Path, payload: Path, public_keys: dict,
          get=fetch) -> bool:
    """True when a newer installer was put in place (start it again). Never raises; offline is not a problem."""
    agent = f"BookedOS-Installer/{current}"
    try:
        note = load_note(get(NOTE_URL, NOTE_MAX, agent, 8), public_keys)
    except UpdateError as e:
        ui.log(f"installer update check: {e}")
        return False
    except Exception as e:          # never let the check stop the installer
        ui.log(f"installer update check failed: {e!r}")
        return False
    try:
        if version_key(note["version"]) <= version_key(current):
            ui.log(f"installer update check: {current} is current")
            return False
        if kit_id(payload) not in note["kits"]:
            ui.info(f"A newer BookedOS installer is out ({note['version']}; this one is {current}).")
            ui.info(f"This one still works. The newest kit is at {note.get('page') or 'https://bookedos.dev/install/'}")
            return False
        ui.info(f"updating the installer from {current} to {note['version']} ...")
        apply(note, here, state, current, agent, get)
    except Exception as e:
        ui.bad(f"the installer could not update itself ({e}); carrying on with {current}")
        return False
    ui.ok(f"installer updated to {note['version']}; starting it")
    return True
