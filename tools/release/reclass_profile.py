# SPDX-License-Identifier: AGPL-3.0-only
"""Reclassify the bootloader chain in an already-signed firmware profile from gated "images" to evidence-only
"evidence_images", and bump schema 2 -> 3 (installer 3.19). No hash changes: every pin keeps the exact length and
SHA-256 it already carries, so the Boox-signature provenance checked when the profile was first built is preserved.
The old signature is verified before the transform, and the new envelope must load under the installer's pinned
public keys afterwards.

    python3 -I tools/release/reclass_profile.py --in <profile.json> --pub <profile.pub.pem> --key <profile.key.pem>
"""
import argparse
import base64
import json
import os
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent.parent / "bookedos-installer"))
import devprofile  # noqa: E402

BOOTLOADER_PARTS = devprofile.BOOTLOADER_PARTS


def openssl(*args, data=None):
    return subprocess.run(["openssl", *args], input=data, stdout=subprocess.PIPE, check=True).stdout


def pub_der(pem: Path) -> bytes:
    return openssl("pkey", "-pubin", "-in", str(pem), "-pubout", "-outform", "DER")


def priv_pub_der(key_pem: Path) -> bytes:
    return openssl("pkey", "-in", str(key_pem), "-pubout", "-outform", "DER")


def sign(text: str, key_pem: Path) -> dict:
    pub = priv_pub_der(key_pem)
    sig = openssl("dgst", "-sha256", "-sign", str(key_pem), data=text.encode())
    return {"profile": text, "key": devprofile.key_id(pub), "signature": base64.b64encode(sig).decode()}


def reclass(prof: dict):
    """The only change this migration makes: move each bootloader pin from a release's gated "images" to its
    evidence-only "evidence_images", byte for byte, and set the schema. Everything else is left exactly as it was, so
    the Boox-signature provenance of every pin is preserved. Pure: the input dict is not touched; returns (new profile,
    how many pins moved)."""
    import copy
    if prof.get("schema") != 2:
        raise ValueError(f"this migration is schema 2 -> 3; input is schema {prof.get('schema')}")
    out = copy.deepcopy(prof)
    moved = 0
    for r in out.get("releases", []):
        images = r.get("images", {})
        evid = dict(r.get("evidence_images", {}))
        for base in sorted(set(images) & BOOTLOADER_PARTS):
            evid[base] = images.pop(base)
            moved += 1
        r["images"], r["evidence_images"] = images, evid
    out["schema"] = devprofile.PROFILE_SCHEMA
    for r in out.get("releases", []):
        devprofile.check_release(r)
    return out, moved


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--in", dest="inp", required=True)
    ap.add_argument("--pub", required=True, help="the public PEM that signed the input (provenance check)")
    ap.add_argument("--key", required=True, help="the profile signing key (PEM, P-256); normally the same key")
    ap.add_argument("--out", help="defaults to overwriting --in")
    a = ap.parse_args()
    env = json.loads(Path(a.inp).read_bytes())
    old_pub = pub_der(Path(a.pub))
    if devprofile.key_id(old_pub) != env["key"]:
        sys.exit("!! --pub is not the key that signed this profile")
    if not devprofile.verify(env["profile"].encode("utf-8"), base64.b64decode(env["signature"]), old_pub):
        sys.exit("!! the input profile's own signature does not verify; refusing to transform it")
    prof, moved = reclass(json.loads(env["profile"]))
    text = json.dumps(prof, sort_keys=True, indent=1)
    new_env = sign(text, Path(a.key))
    # the output must load under the keys the SHIPPED installer actually pins, not a trust set built from the signing
    # key itself: a profile signed with any other key would pass a self-check and be refused on every
    # tablet. bookedos.profile_keys reads the pinned public keys the kit carries. If the output key is not among them,
    # or the input was signed by a key the installer does not pin, this raises and nothing is written.
    import bookedos
    pins, _ = bookedos.profile_keys(Path("/nonexistent"))
    if env["key"] not in pins:
        sys.exit("!! the input profile is not signed by a key this installer pins; refusing to transform it")
    devprofile.load(json.dumps(new_env).encode(), pins)
    out = Path(a.out or a.inp)
    # write to a fresh, unique temp file in the destination directory, flush it to disk, then replace atomically, so an
    # I/O failure (a full disk) never truncates the only copy of the signed input when writing in place, and two
    # overlapping runs never share one temp path. The temp is removed on any failure.
    import tempfile
    fd, tmp = tempfile.mkstemp(dir=out.parent, prefix=out.name + ".", suffix=".tmp")
    try:
        with os.fdopen(fd, "w") as f:
            f.write(json.dumps(new_env, indent=1) + "\n")
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, out)
    except BaseException:
        try:
            os.unlink(tmp)
        except OSError:
            pass
        raise
    print(f"reclassified {moved} bootloader pins across {len(prof.get('releases', []))} release(s); "
          f"schema -> {prof['schema']}, key {new_env['key'][:16]} -> {out}")


if __name__ == "__main__":
    main()
