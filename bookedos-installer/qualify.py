# SPDX-License-Identifier: AGPL-3.0-only
"""Qualifying a Boox release for the signed profile (used by the maintainer's tools/release/make_profile.py and by the
release gate's pretend tablets; an installer run never calls it). A release is taken from Boox's own update package:
its images are checked there against Boox's signatures with the pinned keys, and the profile records the length and
SHA-256 of each one BookedOS keeps. See admit.py for how a tablet is matched against it."""
import sys
from pathlib import Path

import admit
import avbverify as avb
import devprofile


def _sha(path: Path) -> str:
    import hashlib
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(16 << 20), b""):
            h.update(block)
    return h.hexdigest()


REPLACED = ("vbmeta", "system", "system_ext", "product")      # what an update ships and BookedOS replaces


def _fields(buf: bytes):
    """(field number, wire type, value) of one protobuf message: varints as int, length-delimited as bytes."""
    i = 0
    while i < len(buf):
        key = shift = 0
        while True:
            b = buf[i]; i += 1
            key |= (b & 0x7F) << shift; shift += 7
            if not b & 0x80:
                break
        field, wire = key >> 3, key & 7
        if wire == 0:
            val = shift = 0
            while True:
                b = buf[i]; i += 1
                val |= (b & 0x7F) << shift; shift += 7
                if not b & 0x80:
                    break
        elif wire == 2:
            n = shift = 0
            while True:
                b = buf[i]; i += 1
                n |= (b & 0x7F) << shift; shift += 7
                if not b & 0x80:
                    break
            val, i = buf[i:i + n], i + n
        elif wire == 1:
            val, i = buf[i:i + 8], i + 8
        elif wire == 5:
            val, i = buf[i:i + 4], i + 4
        else:
            raise ValueError("unknown protobuf wire type")
        yield field, wire, val


def ota_inventory(package: Path) -> dict:
    """{partition: [size, sha256]} for every partition Boox's update package writes, read from the package's own record
    (payload.bin's manifest: each partition's size and hash after the update), not from whatever files were unpacked."""
    import struct
    import zipfile
    with zipfile.ZipFile(package) as z, z.open("payload.bin") as f:
        head = f.read(24)
        if head[:4] != b"CrAU":
            sys.exit(f"!! {package}: payload.bin is not an Android update payload")
        _version, size, _sig = struct.unpack(">QQI", head[4:24])
        manifest = f.read(size)
    out = {}
    for field, wire, val in _fields(manifest):
        if field == 13 and wire == 2:                         # PartitionUpdate
            name, info = "", None
            for f2, w2, v2 in _fields(val):
                if f2 == 1 and w2 == 2:
                    name = v2.decode()
                elif f2 == 7 and w2 == 2:                     # new_partition_info: size, hash
                    info = {a: b for a, _, b in _fields(v2)}
            if not name or not info or 1 not in info or 2 not in info:
                sys.exit(f"!! {package}: a partition record lacks its name, size or hash")
            out[name] = [info[1], info[2].hex()]
    if not out:
        sys.exit(f"!! {package}: no partition records")
    return out


def release_from_images(name: str, folder: Path, keys: dict, inventory: dict, suffixes=("_a", "_b"), transform="none",
                        say=print) -> dict:
    """One release entry from an unpacked Boox update package. `inventory` is the package's own list of what it writes
    ({partition: [size, sha256]}, ota_inventory): every entry must be in the folder with that size and hash, and every
    entry is either pinned or one BookedOS replaces, so nothing the update ships is left out by a missing or stale file.
    Stops unless the package is Boox's: vbmeta signed with a pinned key, vbmeta_system chained to a pinned key, the
    kernel, device tree and recovery equal to their signed hashes, vendor and odm equal to their signed trees, and one
    release tag throughout."""
    folder = Path(folder)

    def need(ok, what):
        if not ok:
            sys.exit(f"!! {folder}: {what}")

    known = set(admit.AB_BASES) | set(admit.HASHED_LOGICAL) | set(REPLACED)
    need(not set(inventory) - known, f"the update writes partitions this installer has no rule for: {sorted(set(inventory) - known)}")
    need({"boot", "dtbo", "vendor", "odm", "vbmeta", "vbmeta_system"} <= set(inventory), "the update's list lacks a partition every release has")
    for base, (size, sha) in sorted(inventory.items()):
        f = folder / f"{base}.img"
        need(f.is_file() and f.stat().st_size == size and _sha(f) == sha, f"{base}.img is not what the update's own record says")
    vb = avb.parse_vbmeta((folder / "vbmeta.img").read_bytes())
    need(avb.verify_signature(vb) and vb.public_key_sha256 in keys["vbmeta"], "vbmeta is not signed with a pinned key")
    need(vb.flags == 0, "vbmeta has verification switched off")
    chain = avb.verify_chain(vb, (folder / "vbmeta_system.img").read_bytes(), keys["vbmeta_system"],
                             partition_name="vbmeta_system")
    need(chain.ok, "vbmeta_system does not chain to a pinned key")
    for base in admit.AVB_PARTS_HASH:
        d = vb.partition(base)
        with avb.FileReader(folder / f"{base}.img") as r:
            need(d is not None and avb.verify_hash(d, r), f"{base} does not match Boox's signature")
    for base in admit.HASHED_LOGICAL:
        d = vb.partition(base) or chain.child.partition(base)
        with avb.FileReader(folder / f"{base}.img") as r:
            need(d is not None and avb.verify_hashtree(d, r), f"{base} does not match Boox's signature")
    tags = avb.tags_agree(avb.release_tags([vb, chain.child]))
    need(tags.agree, "the signed build fingerprints disagree")
    images = {b: list(v) for b, v in sorted(inventory.items())
              if b in admit.AB_BASES and b not in REPLACED and b not in admit.BOOTLOADER_PARTS}
    evidence = {b: list(inventory[b]) for b in sorted(inventory) if b in admit.BOOTLOADER_PARTS}
    logical = {b: list(inventory[b]) for b in admit.HASHED_LOGICAL}
    rel = {"name": name, "tag": tags.tag, "suffixes": list(suffixes), "images": images, "logical": logical,
           "evidence_images": evidence, "transform": transform}
    devprofile.check_release(rel)
    say(f"release {name}: tag {tags.tag}, {len(images)} gated images + vendor and odm (and {len(evidence)} bootloader parts "
        f"recorded as evidence) of the {len(inventory)} the update writes, checked against the update's own record and "
        "Boox's signatures")
    return rel


def build_profile(payload_id: str, capture_manifest: dict, releases: list, avb_keys: dict, revision=1,
                  bound_unit: str = "") -> dict:
    prof = {"schema": devprofile.PROFILE_SCHEMA, "device": "go7", "revision": revision, "payload": payload_id,
            "layout": {"disk_bytes": capture_manifest["disk_bytes"],
                       "partitions": {n: [e["offset"], e["size"]] for n, e in sorted(capture_manifest["gpt"].items())}},
            "classes": admit.GO7_CLASSES, "avb_keys": avb_keys, "misc_harmless": ["bootonce-bootloader"],
            "vab_idle": [[2, "none"]], "panel_class": "waveform:d98557e8", "releases": releases}
    if bound_unit:
        prof["bound_unit"] = {"emmc": bound_unit}
    return prof
