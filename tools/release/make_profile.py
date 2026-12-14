#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Make the installer's signed firmware profile (the any-firmware design, Admission 7).

Each qualified Boox release is taken from Boox's own update package, not from a tablet: the images the package ships
(payload.bin unpacked into a folder of <partition>.img files) are checked there against Boox's signatures with the
pinned keys, and the profile records the length and SHA-256 of each one BookedOS keeps. A tablet is that release when
those bytes are on its running slot; factory parts no update writes, and bytes after an image's end, decide nothing.

    python3 -I tools/release/make_profile.py --payload bookedos-installer/payload/bookedos-image/manifest.json \
        --layout backups/<a whole-device capture>/manifest.json \
        --release "Onyx 4.3.1 (2026-11-13)=downloads/fw-4.3.1/images" \
        --key <private key PEM> [--bound-unit 214:<storage serial>] --out bookedos-installer/payload/bookedos-image/go7-profile.json

--release "name=folder+package.zip[@blockpatch.json][#_a,_b]": the unpacked images and the update package they came
from (its own record of what it writes is the list that is pinned), the vendor transform qualified for it, and the slots it was proven
on (both by default). --bound-unit makes a maintainer profile: accepted only by an installer started with maintainer
keys, and only on that unit (the candidate profile for qualifying a new firmware on the maintainer's own tablet).
"""
import argparse
import base64
import json
import subprocess
import sys
import tempfile
from pathlib import Path

BASE = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(BASE / "bookedos-installer"))
import devprofile  # noqa: E402
import qualify  # noqa: E402

AVB_KEYS = {"vbmeta": ["7728e30f50bfa5cea165f473175a08803f6a8346642b5aa10913e9d9e6defef6"],          # gitleaks:allow (digest of a public AVB key)
            "vbmeta_system": ["22de3994532196f61c039e90260d78a93a4c57362c7e789be928036e80b77c8c"]}   # gitleaks:allow (digest of a public AVB key)


def openssl(*args, data=None):
    r = subprocess.run(["openssl", *args], input=data, capture_output=True)
    if r.returncode:
        sys.exit("!! openssl " + " ".join(args) + ": " + r.stderr.decode(errors="replace"))
    return r.stdout


def public_der(key_pem: Path) -> bytes:
    return openssl("pkey", "-in", str(key_pem), "-pubout", "-outform", "DER")


def sign_raw(text: str, key_pem: Path) -> dict:
    """The key id and the signature over the UTF-8 text (a profile, or the installer's update note)."""
    pub = public_der(key_pem)
    sig = openssl("dgst", "-sha256", "-sign", str(key_pem), data=text.encode())
    return {"key": devprofile.key_id(pub), "signature": base64.b64encode(sig).decode()}


def sign(text: str, key_pem: Path) -> dict:
    s = sign_raw(text, key_pem)
    pub, kid = public_der(key_pem), s["key"]
    env = {"profile": text, "key": kid, "signature": s["signature"]}
    # the installer's own verifier must accept it: a public profile with the keys the installer pins (a profile signed
    # with any other key would pass a check against its own signer and be refused by every installer)
    bound = json.loads(text).get("bound_unit")
    if bound:
        devprofile.load(json.dumps(env).encode(), {}, {kid: pub}, unit=bound)
    else:
        import bookedos
        pins, _ = bookedos.profile_keys(Path("/nonexistent"))
        try:
            devprofile.load(json.dumps(env).encode(), pins)
        except devprofile.ProfileError as e:
            sys.exit(f"!! the installer would refuse this profile: {e}")
    return env


def release(spec: str, say=print) -> dict:
    name, _, rest = spec.partition("=")
    rest, _, slots = rest.partition("#")
    rest, _, patch_file = rest.partition("@")
    folder, _, package = rest.partition("+")
    if not package:
        sys.exit('!! --release needs the update package too: "name=folder+package.zip"')
    transform = json.loads(Path(patch_file).read_text()) if patch_file else "none"
    return qualify.release_from_images(name.strip(), Path(folder), AVB_KEYS, qualify.ota_inventory(Path(package)),
                                       tuple(slots.split(",")) if slots else ("_a", "_b"), transform, say)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--payload", required=True)
    ap.add_argument("--layout", required=True, help="a whole-device capture's manifest.json (its gpt and disk_bytes)")
    ap.add_argument("--release", action="append", required=True, help='"name=unpacked update folder[@blockpatch.json][#_a,_b]"')
    ap.add_argument("--key", required=True, help="the profile signing key (PEM, P-256)")
    ap.add_argument("--bound-unit", help="a maintainer profile for this unit only (emmc id, as manufacturer:serial)")
    ap.add_argument("--revision", type=int, default=1)
    ap.add_argument("--out", required=True)
    a = ap.parse_args()
    pay = json.loads(Path(a.payload).read_text())
    if pay.get("layout") != "any":
        sys.exit("!! the payload is not the any-firmware layout")
    cap = json.loads(Path(a.layout).read_text())
    prof = qualify.build_profile(pay["payload_id"], cap, [release(s) for s in a.release], AVB_KEYS, a.revision, a.bound_unit or "")
    text = json.dumps(prof, sort_keys=True, indent=1)
    env = sign(text, Path(a.key))
    Path(a.out).write_text(json.dumps(env, indent=1) + "\n")
    print(f"profile: {len(prof['releases'])} releases for {pay['payload_id']}, key {env['key'][:16]}"
          + (f", bound to {a.bound_unit}" if a.bound_unit else "") + f" -> {a.out}")


if __name__ == "__main__":
    main()
