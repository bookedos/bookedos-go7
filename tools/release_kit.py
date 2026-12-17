#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Make the end-user kit for a BookedOS release from bookedos-installer (docs/RELEASE-1.0.0.md).

    python3 -I tools/release_kit.py 1.0.1

Writes downloads/gsi/release/go7-bookedos-1.0.1/go7-bookedos-1.0.1-installer/ and go7-bookedos-1.0.1-installer.zip:
every release file is named from the identity by tools/release/release_names.py, never by hand. When the staged
image (payload/bookedos-image/manifest.json) records its release name, it must be this one.

Copies only what an end user gets: the three starters and README.md at the top, bookedos.py, wholedisk.py, payload/
and tests/ in installer-files/, plus empty
backups/ and logs/ folders. Never the developer's own logs, backups, saved state, caches or Finder files. Then:
  - every payload file is checked against payload.sha256, every image archive against its manifest record;
  - every text file in the kit, and every file name, is scanned for traces of the build machine and its owner (names,
    home and drive paths, the development device's serial numbers); one hit stops the kit;
  - the installer's own tests run inside the kit;
  - the folder is zipped (the image archives stored, not compressed twice) and the zip's sha256 written beside it.
"""
import hashlib, json, os, re, shutil, subprocess, sys, zipfile
from pathlib import Path

BASE = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(BASE / "tools" / "release"))
import release_names   # noqa: E402
SRC = BASE / "bookedos-installer"
# what a person sees at the kit's top: the three starters and the README (plus empty backups and logs); the rest
# goes in installer-files, so the folder says plainly what to open
TOP = ["Start on Mac.command", "Start on Windows.bat", "start-on-linux.sh", "README.md"]
# kit 3.4: the any-firmware modules (the any-firmware design) beside the installer
MODULES = ["anyfw.py", "admit.py", "assemble.py", "avbverify.py", "capture.py", "devprofile.py", "devstate.py",
           "diag.py", "ext4ro.py", "gptcheck.py", "install.py", "lpmeta.py", "qualify.py", "selfupdate.py", "sendlog.py", "session.py", "takecapture.py", "txlog.py"]
FILES = ["bookedos.py", "wholedisk.py"] + MODULES + ["payload", "tests"]
SHIP = TOP + FILES
SKIP_NAMES = {".DS_Store", "__pycache__", ".state"}
# traces of the build machine (case-insensitive). Names, serials and other personal traces of the development
# setup come from the private deny list (tools/public/deny.txt, category<TAB>regex), which is never published.
FORBIDDEN = [r"/Users/", r"/Volumes/", r"(?-i:\bSSD\b)", r"homebrew", r"\.local/share/uv", r"Android Studio"]
DENY_LIST = BASE / "tools" / "public" / "deny.txt"
if DENY_LIST.exists():
    FORBIDDEN += [l.split("\t", 1)[1].strip() for l in DENY_LIST.read_text().splitlines()
                  if l.split("\t", 1)[0] in ("owner", "package", "serial", "private-name", "ai")]
TEXT_EXT = {".py", ".md", ".txt", ".sh", ".bat", ".command", ".json", ".rules", ".sha256", ".cfg", ".ini", ".toml", ".yml", ".yaml", ""}


def sha(p, chunk=1 << 20):
    h = hashlib.sha256()
    with open(p, "rb") as f:
        while b := f.read(chunk):
            h.update(b)
    return h.hexdigest()


def copy(src, dst):
    if src.is_dir():
        shutil.copytree(src, dst, symlinks=True, ignore=lambda d, names: [n for n in names if n in SKIP_NAMES or n.endswith(".pyc")])
    else:
        shutil.copy2(src, dst)


def kit_paths(version, identity=release_names.GO7_LINEAGE):
    """(the release folder, the kit's folder, the kit's zip), named from the identity"""
    out_dir = BASE / "downloads/gsi/release" / release_names.release_name(identity, version)
    return out_dir, out_dir / release_names.release_file(identity, version, "installer-dir"), \
        out_dir / release_names.release_file(identity, version, "installer")


def main():
    version = sys.argv[1]
    out_dir, kit, zpath = kit_paths(version)
    if kit.exists():
        shutil.rmtree(kit)
    kit.mkdir(parents=True)
    (kit / "installer-files").mkdir()
    for name in TOP:
        copy(SRC / name, kit / name)
    for name in FILES:
        copy(SRC / name, kit / "installer-files" / name)
    for d in ("backups", "logs"):
        (kit / d).mkdir()
    # nothing in the kit is read-only: macOS leaves the download flag on a read-only file and then blocks it (the USB
    # library, a user's Mac, 2026-12-16)
    for f in kit.rglob("*"):
        if f.is_file() and not f.is_symlink() and not f.stat().st_mode & 0o200:
            f.chmod(f.stat().st_mode | 0o200)
    print(f"== copied {', '.join(SHIP)} into {kit.name}")
    # payload checks
    pay = kit / "installer-files" / "payload"
    bad = 0
    for line in (pay / "payload.sha256").read_text().splitlines():
        h, rel = line.split("  ", 1)
        if not (pay / rel).is_file() or sha(pay / rel) != h:
            print(f"!! payload/{rel} does not match payload.sha256"); bad += 1
    m = json.loads((pay / "bookedos-image/manifest.json").read_text())
    for name, e in m["images"].items():
        gz = pay / "bookedos-image" / e["gz_file"]
        if gz.stat().st_size != e["gz_size"] or sha(gz) != e["gz_sha256"]:
            print(f"!! {e['gz_file']} does not match its record"); bad += 1
    if not m.get("display", "").startswith(f"BookedOS {version} "):
        print(f"!! the staged image says {m.get('display')!r}, not BookedOS {version}"); bad += 1
    if m.get("release") and m["release"] != out_dir.name:
        print(f"!! the staged image is release {m['release']}, not {out_dir.name}"); bad += 1
    print(f"== payload: every file and image archive matches its record ({m['display']})" if not bad else "")
    # the signed firmware profile: there, accepted with the keys the installer pins, and for the image beside it (a kit
    # without one, or with another kit's, would turn every tablet away)
    check = ("import sys; from pathlib import Path; import bookedos, anyfw; d = Path('payload/bookedos-image'); "
             "p = anyfw._profile(d, bookedos.profile_keys(Path('/nonexistent'))[0]); "
             "sys.exit(0 if not p['_maintainer'] and p['payload'] == anyfw.payload(d)['payload_id'] and p['releases'] else 1)")
    r = subprocess.run([sys.executable, "-I", "-c", "import sys; sys.path.insert(0, '.'); " + check], cwd=kit / "installer-files",
                       capture_output=True, text=True)
    if r.returncode:
        print("!! the firmware profile is missing, not signed with a pinned key, or not for this image: "
              + (r.stderr.strip().splitlines() or ["refused"])[-1]); bad += 1
    else:
        print("== firmware profile: signed with a pinned key, for this image")
    # the chip maker's loader is never shipped (the installer fetches it): no file in the kit may be it
    import hashlib
    loader_sha = "1eadbcd4c5e64d7f7ae6b13f51f548148d53c7163fe960e50840e03daa742e73"
    for f in sorted(kit.rglob("*")):
        if f.is_file() and not f.is_symlink() and f.stat().st_size <= 4 << 20 \
                and hashlib.sha256(f.read_bytes()).hexdigest() == loader_sha:
            print(f"!! the device loader is in the kit: {f.relative_to(kit)}"); bad += 1
    # traces
    pat = re.compile("|".join(FORBIDDEN), re.I)
    hits = []
    for f in sorted(kit.rglob("*")):
        rel = f.relative_to(kit).as_posix()
        if pat.search(rel):
            hits.append(f"name: {rel}")
        if f.is_file() and not f.is_symlink() and f.suffix.lower() in TEXT_EXT and f.stat().st_size < 50 << 20 \
                and "/runtime/" not in "/" + rel and "/python/" not in "/" + rel:
            try:
                text = f.read_text(errors="strict")
            except (UnicodeDecodeError, ValueError):
                continue
            for i, line in enumerate(text.splitlines(), 1):
                if pat.search(line):
                    hits.append(f"{rel}:{i}: {line.strip()[:120]}")
    for h in hits:
        print("!! trace: " + h)
    print(f"== traces of the build machine: {'none' if not hits else len(hits)}")
    bad += len(hits)
    # the installer's own tests, inside the kit
    r = subprocess.run([sys.executable, "-m", "unittest", "discover", "-s", "tests"], cwd=kit / "installer-files", capture_output=True, text=True)
    last = (r.stdout + r.stderr).strip().splitlines()
    print("== tests: " + " / ".join(l for l in last[-3:] if l.strip()))
    if r.returncode:
        bad += 1
    for junk in kit.rglob("__pycache__"):
        shutil.rmtree(junk)
    for d in (".state", ".tools"):   # what the tests leave behind (the 3.1 zip carried .state/heal-removed.txt)
        if (kit / d).exists():
            shutil.rmtree(kit / d)
    for d in ("backups", "logs"):
        for f in (kit / d).iterdir():
            (shutil.rmtree if f.is_dir() else os.unlink)(f)
    if bad:
        sys.exit(f"!! {bad} problem(s); no zip made")
    if zpath.exists():
        zpath.unlink()
    with zipfile.ZipFile(zpath, "w", zipfile.ZIP_DEFLATED, allowZip64=True) as z:
        for f in sorted(kit.rglob("*")):
            arc = f"{kit.name}/{f.relative_to(kit).as_posix()}"
            if f.is_dir():
                z.write(f, arc + "/")
            else:
                z.write(f, arc, compress_type=zipfile.ZIP_STORED if f.suffix == ".gz" else zipfile.ZIP_DEFLATED)
    zs = sha(zpath)
    (out_dir / (zpath.name + ".sha256")).write_text(f"{zs}  {zpath.name}\n")
    print(f"== {zpath.name}: {zpath.stat().st_size:,} bytes, sha256 {zs}")


if __name__ == "__main__":
    main()
