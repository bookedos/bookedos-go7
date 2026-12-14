# SPDX-License-Identifier: AGPL-3.0-only
"""Publish a kit's installer code so older kits of the same build update themselves (installer 3.21, selfupdate.py).

    python3 -I tools/release/publish_installer_update.py <kit folder> --key <profile key PEM> \
        r2:<account id>/bookedos-ota            (or --out <folder> to write it locally only)

Run it only for a kit that passed every release gate. It takes the installer's code from that kit's installer-files,
signs a note naming the code's version, each file's hash and size, and the kit's id (its tools, BookedOS image and
firmware profile), and puts the files under installer-update/go7/<version>/ and the note at installer-update/go7.json. A kit with
another image or profile has another id: such kits are only told a newer kit is out. The note is checked with the
installer's own verifier and pinned keys before anything is written. The access keys come from the macOS keychain
(service bookedos-r2), as for `bookedos_release.py publish`."""
import argparse
import hashlib
import json
import re
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
BASE = HERE.parents[1]
sys.path[:0] = [str(HERE), str(BASE / "bookedos-installer"), str(BASE / "tools")]

import make_profile  # noqa: E402  (openssl signing, the installer's pins)
import selfupdate  # noqa: E402


def code_files(kit_files: Path):
    """The installer's own code as the kit ships it: every top-level .py file in installer-files."""
    names = sorted(p.name for p in kit_files.glob("*.py") if p.is_file())
    if "bookedos.py" not in names:
        sys.exit(f"!! {kit_files} has no bookedos.py: give the kit folder (the one with installer-files)")
    bad = [n for n in names if not selfupdate.NAME.fullmatch(n)]
    if bad:
        sys.exit(f"!! file names the installer would refuse: {bad}")
    return names


def build(kit: Path, key: Path) -> tuple[dict, dict]:
    files_dir = kit / "installer-files"
    version = re.search(r'^VERSION = "([0-9.]+)"', (files_dir / "bookedos.py").read_text(), re.M).group(1)
    files = {}
    for n in code_files(files_dir):
        data = (files_dir / n).read_bytes()
        files[n] = {"sha256": hashlib.sha256(data).hexdigest(), "size": len(data)}
    note = {"kind": selfupdate.KIND, "schema": selfupdate.SCHEMA, "device": selfupdate.DEVICE, "version": version,
            "kits": [selfupdate.kit_id(files_dir / "payload")], "files": files,
            "page": "https://bookedos.dev/install/", "date": time.strftime("%Y-%m-%d")}
    text = json.dumps(note, sort_keys=True, indent=1)
    signed = make_profile.sign_raw(text, key)
    env = {"update": text, "key": signed["key"], "signature": signed["signature"]}
    import bookedos
    pins, _ = bookedos.profile_keys(Path("/nonexistent"))
    try:
        selfupdate.load_note(json.dumps(env).encode(), pins)       # what every installer will do with it
    except selfupdate.UpdateError as e:
        sys.exit(f"!! the installer would refuse this note: {e}")
    return env, {n: (files_dir / n).read_bytes() for n in files}


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("kit", type=Path, help="the kit folder (go7-bookedos-<ver>-installer) that passed the gates")
    ap.add_argument("store", nargs="?", help="r2:<account id>/<bucket>")
    ap.add_argument("--key", type=Path, required=True, help="the profile signing key (PEM)")
    ap.add_argument("--out", type=Path, help="write here instead of the bucket")
    a = ap.parse_args()
    if bool(a.store) == bool(a.out):
        sys.exit("!! give the bucket or --out, one of them")
    env, blobs = build(a.kit, a.key)
    note = json.loads(env["update"])
    ver = note["version"]
    body = json.dumps(env, indent=1).encode()
    if a.out:
        for n, data in blobs.items():
            (a.out / "installer-update" / "go7" / ver).mkdir(parents=True, exist_ok=True)
            (a.out / "installer-update" / "go7" / ver / n).write_bytes(data)
        (a.out / "installer-update" / "go7.json").write_bytes(body)
    else:
        import bookedos_release as R
        store = R.make_store(a.store)
        for n, data in blobs.items():      # the files first, the note last: a note never names a file not there yet
            store.put(f"installer-update/go7/{ver}/{n}", data, "text/x-python; charset=utf-8", "public, max-age=31536000, immutable")
        store.put("installer-update/go7.json", body, "application/json", "no-cache")
    print(f"installer {ver}: {len(blobs)} files and the signed note for kit {note['kits'][0][:12]}")


if __name__ == "__main__":
    main()
