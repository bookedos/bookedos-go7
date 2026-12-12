# SPDX-License-Identifier: AGPL-3.0-only
"""Admission (AGREED.md): every check that must pass before BookedOS is written, run over a capture (a whole-device
archive read through `read(offset, length)`), and the facts it establishes. Nothing here writes anything.

The result says either "admitted" with the qualified identity it matched, or why not; it always carries the
computed identity components so a refused unit can be reported and qualified.
"""
import hashlib
import json
from dataclasses import dataclass, field

import avbverify as avb
import devprofile
import devstate
import ext4ro
import gptcheck
import lpmeta

# The Go 7's partition classes (AGREED.md R3-01). Every GPT name in exactly one class; "<s>" = the active suffix,
# "<o>" = the other one. Non-A/B partitions are factory or per-unit data that no Onyx update and no BookedOS install
# writes: they are left out of the identity (it must be the same on every unit of a build) and checked unchanged.
AB_BASES = ["abl", "aop", "bluetooth", "boot", "core_nhlos", "devcfg", "dsp", "dtbo", "featenabler", "hyp", "imagefv",
            "keymaster", "mdtp", "mdtpsecapp", "modem", "multiimgoem", "qupfw", "recovery", "tz", "uefisecapp",
            "vbmeta", "vbmeta_system", "xbl", "xbl_config"]
GO7_CLASSES = {
    "written": ["super", "vbmeta<s>", "metadata", "misc", "userdata"],
    "retained_identity": [b + "<s>" for b in AB_BASES if b not in ("vbmeta", "vbmeta_system", "recovery")],
    "retained_unused": ["vbmeta_system<s>", "recovery<s>"],
    "preserved_inactive": [b + "<o>" for b in AB_BASES],
    "unit_unique": ["ddr", "ssd", "persist", "keystore", "questdatafv", "frp", "rawdump", "devinfo", "dip", "apdp",
                    "spunvm", "splash", "limits", "limits-cdsp", "toolsfv", "logfs", "cateloader", "logdump",
                    "storsec", "secdata", "catefv", "catecontentfv", "uefivarstore", "modemst1", "modemst2", "fsg",
                    "fsc", "onyxconfig"],
}
# What decides whether a tablet's firmware is known (installer 3.11): the bytes Boox's update package ships, and only
# those. Until 3.10 it was the SHA-256 of every whole firmware partition on the maintainer's own unit, so a healthy
# Go 7 was refused for a factory part no Boox update ever writes (2026-12-04, a user's aop_a) and would have been for
# leftover bytes after the end of an image. The whole-partition hashes are still taken: they go into the report as
# evidence, and they are how the install proves afterwards that it changed nothing it should not.
EVIDENCE_CLASSES = ("retained_identity", "retained_unused")
# The images that are the bootloader chain itself: a difference there gets its own words (see run, step 5).
BOOTLOADER_PARTS = frozenset(("abl", "xbl", "xbl_config"))
HASHED_LOGICAL = ("vendor", "odm")
AVB_PARTS_HASH = ("boot", "dtbo", "recovery")
AVB_PARTS_TREE = ("vendor", "odm", "system", "system_ext", "product")


@dataclass
class Admission:
    refusals: list = field(default_factory=list)
    facts: dict = field(default_factory=dict)
    suffix: str = ""
    identity: str = ""
    components: dict = field(default_factory=dict)
    matched: dict = None
    hashes: dict = field(default_factory=dict)       # every partition's SHA-256 (for after-install checks)
    lp: object = None

    @property
    def admitted(self):
        return not self.refusals and self.matched is not None

    def refuse(self, why):
        self.refusals.append(why)


def sector_reader(read, sector=512, block=16 << 20, keep=8, limit=None):
    """Any byte range, through a device read that takes only whole sectors (EDL). Reads go through a small cache of
    aligned blocks: the signature checks walk hash trees 4 KiB at a time, and every EDL read is one round trip."""
    from collections import OrderedDict
    cache = OrderedDict()

    def blk(i):
        b = cache.get(i)
        if b is None:
            b = read(i * block, block if limit is None else min(block, limit - i * block))
            cache[i] = b
            if len(cache) > keep:
                cache.popitem(last=False)
        else:
            cache.move_to_end(i)
        return b

    def r(off, n):
        if n <= 0:
            return b""
        if n >= block:                      # large reads go straight through (whole sectors)
            lo = off - off % sector
            hi = -(-(off + n) // sector) * sector
            return read(lo, hi - lo)[off - lo:off - lo + n]
        out = bytearray()
        pos = off
        while pos < off + n:
            i = pos // block
            b = blk(i)
            take = min(off + n, (i + 1) * block) - pos
            out += b[pos - i * block:pos - i * block + take]
            pos += take
        return bytes(out)
    return r


def part_reader(read, entry):
    base, size = entry["offset"], entry["size"]

    def r(off, n):
        if off < 0 or off + n > size:
            raise ValueError("read outside the partition")
        return read(base + off, n)
    r.size = size
    return r


def logical_reader(read, super_off, extents):
    """read(offset, length) over a logical partition given its physical extents in super."""
    spans, pos = [], 0
    for off, ln in extents:
        spans.append((pos, super_off + off, ln))
        pos += ln

    def r(off, n):
        out = bytearray()
        for lpos, phys, ln in spans:
            if n == 0:
                break
            if off < lpos + ln and off + n > lpos:
                a = max(off, lpos)
                b = min(off + n, lpos + ln)
                out += read(phys + (a - lpos), b - a)
        if len(out) != n:
            raise ValueError("read past the end of a logical partition")
        return bytes(out)
    r.size = pos
    return r


def hashes_of(reader, size, prefixes=(), chunk=16 << 20):
    """(SHA-256 of all `size` bytes, {n: SHA-256 of the first n bytes}) in one pass. A length the partition cannot hold
    gets no entry: a partition shorter than the image it should carry never matches."""
    whole = hashlib.sha256()
    part = {n: hashlib.sha256() for n in sorted(set(prefixes)) if 0 < n <= size}
    done, pos = {}, 0
    while pos < size:
        data = reader(pos, min(chunk, size - pos))
        if not data:
            raise ValueError("a read ended before the end of the partition")
        whole.update(data)
        for n in [n for n in part if n not in done]:
            if n <= pos + len(data):
                part[n].update(data[:n - pos])
                done[n] = part[n].hexdigest()
            else:
                part[n].update(data)
        pos += len(data)
    return whole.hexdigest(), done


def sha_of(reader, size, chunk=16 << 20):
    return hashes_of(reader, size, (), chunk)[0]


def release_parts(release: dict) -> dict:
    """{image: [length, sha256]} for everything a release pins: the partitions outside super and vendor and odm inside."""
    return {**release["images"], **release["logical"]}


def match_release(releases: list, ota: dict):
    """(every release whose every image is on the tablet byte for byte, None) or ([], (the nearest release, the images
    that differ from it)). `ota` is {image: {str(length): sha256 of that many bytes at the start of the running slot's
    partition}}. The bootloader chain (BOOTLOADER_PARTS) never decides a match: it is slot-specific and can differ
    between slots and between units even when genuine (installer 3.19, a user's report: stock abl_a and abl_b differed
    on one tablet, so the single pinned image can match only one of them; a tablet that otherwise qualifies but runs the
    other slot was then refused for its bootloader alone). BookedOS never writes it, and it is
    verified by the SoC at boot rather than by Boox's AVB here, so a host-side hash match could only gate on equality
    with one captured unit's bytes and refused healthy ones. Its hash is kept as evidence (components.retained). The
    install never writes the bootloader, so it cannot damage one, and Restore returns the tablet to its exact pre-install
    state (it does not repair a bootloader that was already bad). A host hash pin never proved the tablet would boot;
    only a successful first boot, which the install code checks on the tablet, does."""
    full, near = [], None
    for r in releases:
        miss = sorted(b for b, (n, sha) in release_parts(r).items()
                      if b not in BOOTLOADER_PARTS and ota.get(b, {}).get(str(n)) != sha)
        if not miss:
            full.append(r)
        elif near is None or len(miss) < len(near[1]):
            near = (r, miss)
    return full, (None if full else near)


def runs_bookedos(vb, lp_report, slot_no: int) -> bool:
    """Is this BookedOS, as its installer leaves a tablet: verified boot switched off in a vbmeta that carries no
    signature, and BookedOS's spare system copy (system_x) in the running slot's table. Anything else whose signatures
    do not hold (a damaged Boox system, mixed releases, some other system) is not written over."""
    if vb.flags & 2 == 0 or vb.public_key:
        return False
    try:
        lpmeta.extents_of(lp_report, slot_no, "system_x")
    except lpmeta.LpError:
        return False
    return True


class _MetaFs:
    """ext4ro over a partition reader, as a devstate filesystem view."""

    def __init__(self, reader):
        self.fs = ext4ro.Ext4(reader)
        self.view = devstate.Ext4View(self.fs)


def run(read, disk_bytes: int, profile: dict, payload_id: str, progress=lambda *_: None,
        note=lambda *_: None) -> Admission:
    a = Admission()
    read = sector_reader(read, limit=disk_bytes)
    # 1. the partition table: both copies, the exact layout, the classes, one active successful slot
    try:
        gpt = gptcheck.read_gpt(read, disk_bytes)
        gptcheck.check_layout(gpt, profile["layout"])
        bc = gptcheck.boot_control(gpt)
        classes = gptcheck.classify(gpt, bc["suffix"], profile.get("classes") or GO7_CLASSES)
    except gptcheck.GptError as e:
        a.refuse(f"partition table: {e}")
        return a
    s = a.suffix = bc["suffix"]
    a.facts["active_slot"] = s
    a.facts["boot_control"] = bc
    if bc["active"]["retry"] < profile.get("boot_control", {}).get("retry_min", 1):
        a.refuse("the active slot has no start attempts left")
    by = gpt["by_name"]
    pr = {n: part_reader(read, by[n]) for n in by}

    # 2. control state: misc, then the metadata filesystem (clean, no update records, no BookedOS guard, no DSU)
    st = devstate.decode_misc(pr["misc"](0, by["misc"]["size"]))
    a.facts["misc"] = {k: st[k] for k in ("bcb_command", "vab", "challenge_range_zero", "challenge_range_ours")}
    waiting = devstate.bcb_verdict(st, profile.get("misc_harmless", []))
    a.facts["pending_command"] = bool(waiting)      # the caller keeps it: no restart into it, whatever a later read says
    note("pending_command", bool(waiting))          # at once: a stop later in this check must not lose it
    for why in (waiting, devstate.vab_verdict(st, profile.get("vab_idle", [[2, "none"]]))):
        if why:
            a.refuse(why)
    if not st["challenge_range_zero"] and not st["challenge_range_ours"]:   # an earlier BookedOS install's check is fine
        a.refuse("the misc range reserved for the install check is not empty")
    try:
        meta = _MetaFs(pr["metadata"]).view
        for why in (devstate.ota_verdict(meta), devstate.guard_verdict(meta), devstate.dsu_verdict(meta)):
            if why:
                a.refuse(why)
    except (ext4ro.Ext4Error, devstate.StateError) as e:
        a.refuse(f"the metadata partition could not be read ({e})")

    # 3. super's table for the active slot, and the logical partitions the AVB chain names
    head = pr["super"](0, 1 << 20)
    rep = lpmeta.parse_and_validate(head, super_size=by["super"]["size"])
    a.lp = rep
    slot_no = 0 if s == "_a" else 1
    if not rep.ok:
        a.refuse("the dynamic partition table in super is not valid: " + "; ".join(rep.errors[:2]))
        return a
    logical = {}
    for base in AVB_PARTS_TREE:
        try:
            logical[base] = logical_reader(read, by["super"]["offset"], lpmeta.extents_of(rep, slot_no, base + s))
        except lpmeta.LpError as e:
            a.refuse(f"super has no usable {base}{s}: {e}")
    if a.refusals:
        return a

    # 4. genuine stock: signatures with pinned keys, every descriptor, one release tag (AGREED.md R2-03). What fails here
    # refuses the tablet at the end, unless step 5 finds a qualified firmware with BookedOS on it.
    progress("checking Boox's signatures")
    keys = profile["avb_keys"]
    unsigned = []
    try:
        vb = avb.parse_vbmeta(pr["vbmeta" + s](0, by["vbmeta" + s]["size"]))
        vbs_raw = pr["vbmeta_system" + s](0, by["vbmeta_system" + s]["size"])
    except avb.AvbError as e:
        a.refuse(f"vbmeta{s} is not readable ({e})")
        return a
    if not avb.verify_signature(vb) or vb.public_key_sha256 not in keys["vbmeta"]:
        unsigned.append(f"vbmeta{s} is not signed with Boox's key")
    if vb.flags != 0:
        unsigned.append("verified boot is switched off on this slot (not stock)")
    chain = avb.verify_chain(vb, vbs_raw, keys["vbmeta_system"], partition_name="vbmeta_system")
    if not chain.ok:
        unsigned.append(f"vbmeta_system{s} does not verify: {chain.error or 'signature, key or pin'}")
    vbs = chain.child if chain.ok else None
    for base in AVB_PARTS_HASH:
        d = vb.partition(base)
        if d is None or not avb.verify_hash(d, pr[base + s]):
            unsigned.append(f"{base}{s} does not match Boox's signature")
    for base in AVB_PARTS_TREE:
        d = (vb.partition(base) or (vbs.partition(base) if vbs else None))
        if d is None or not avb.verify_hashtree(d, logical[base]):
            unsigned.append(f"{base}{s} does not match Boox's signature")
    tags = avb.tags_agree(avb.release_tags([x for x in (vb, vbs) if x]))
    a.facts["release_tag"] = tags.tag if tags.agree else None
    a.facts["chain"] = "authentic" if not (a.refusals or unsigned) else "not authentic"
    if not tags.agree:
        unsigned.append("the signed build fingerprints disagree (mixed releases)")

    # 5. which Boox release this is: every image the release's update package ships must be on the running slot byte for
    # byte, over exactly the length the package gives it (profile "releases", made from the package itself and checked
    # there against Boox's signatures). Parts no update writes, and bytes after an image's end, decide nothing.
    progress("computing the firmware identity")
    releases = [r for r in profile.get("releases", []) if s in r.get("suffixes", [])]
    lengths = {}
    for r in releases:
        for base, (n, _) in release_parts(r).items():
            lengths.setdefault(base, set()).add(n)
    retained, ota = {}, {}
    for name in by:
        if name in ("super", "userdata"):
            continue
        base = name[:-len(s)] if name.endswith(s) else ""
        # the bootloader chain is not compared against the release (see match_release); its whole-partition hash is still
        # taken below and kept as evidence, and the live-vs-backup read-back still covers it
        pins = lengths.get(base, ()) if base and base not in HASHED_LOGICAL and base not in BOOTLOADER_PARTS else ()
        whole, first = hashes_of(pr[name], by[name]["size"], pins)
        a.hashes[name] = whole
        if classes.get(name) in EVIDENCE_CLASSES:
            retained[name.replace(s, "<s>")] = whole
        if pins:
            ota[base] = {str(n): h for n, h in first.items()}
    whole_logical = {}
    for base in HASHED_LOGICAL:
        whole_logical[base], first = hashes_of(logical[base], logical[base].size, lengths.get(base, ()))
        ota[base] = {str(n): h for n, h in first.items()}
    comp = {"ota": ota, "vendor": whole_logical["vendor"], "odm": whole_logical["odm"], "retained": retained,
            "keys": sorted([vb.public_key_sha256] + ([vbs.public_key_sha256] if vbs else [])),
            "suffix": s, "panel": profile.get("panel_class", ""), "payload": payload_id}
    a.components = comp
    full, near = match_release(releases, ota)
    tag = a.facts["release_tag"]
    rel = None
    if full and not unsigned:
        # genuine Boox: of the releases whose bytes these are, the one Boox's own signature names
        rel = next((r for r in full if r["tag"] == tag), None)
        if rel is None:
            unsigned.append(f"the signed build is {tag}, though its files are those of {full[0]['name']}")
    elif full and runs_bookedos(vb, rep, slot_no):
        # BookedOS over a known release: all of Boox's firmware that BookedOS keeps is the release's, to the byte, and
        # what differs is what the install replaces again. Releases that share those bytes must agree on the vendor
        # transform, or there is no telling which one this tablet started from.
        if len({json.dumps(r.get("transform", "none"), sort_keys=True) for r in full}) == 1:
            rel = full[0]
            a.facts["over_bookedos"], unsigned = True, []
        else:
            unsigned.insert(0, "this tablet's firmware fits more than one Boox release; restore Boox's own system first")
    if rel is not None:
        a.matched = {"name": rel["name"], "tag": rel["tag"], "suffix": s, "transform": rel.get("transform", "none")}
        a.identity = devprofile.release_digest(rel, s, payload_id)
    elif near is not None and tag in (None, near[0]["tag"]):
        # the reason a person can act on comes first: which of Boox's files is not the release's
        r, miss = near
        a.refuse(f"this tablet's {', '.join(m + s for m in miss)} "
                 f"{'is' if len(miss) == 1 else 'are'} not the one{'' if len(miss) == 1 else 's'} {r['name']} ships; "
                 "nothing was changed. The log lists what was found so it can be checked")
    elif full and unsigned:
        a.refuse("Boox's signatures do not hold on this tablet and it does not run BookedOS (a damaged or changed system): "
                 "restore Boox's own system first; nothing was changed")
    for why in unsigned:
        a.refuse(why)
    if a.matched is None and not a.refusals:
        known = ", ".join(sorted({r["name"] for r in profile.get("releases", [])})) or "no Boox firmware"
        if not releases:
            a.refuse(f"this installer has not been qualified for slot {s[1:].upper()} of this firmware; nothing was changed")
        else:
            a.refuse(f"this tablet runs Boox firmware {tag}; this installer is for {known}. Nothing was changed")
    return a
