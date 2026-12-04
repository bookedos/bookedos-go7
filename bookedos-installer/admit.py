# SPDX-License-Identifier: AGPL-3.0-only
"""Admission (AGREED.md): every check that must pass before BookedOS is written, run over a capture (a whole-device
archive read through `read(offset, length)`), and the facts it establishes. Nothing here writes anything.

The result says either "admitted" with the qualified identity it matched, or why not; it always carries the
computed identity components so a refused unit can be reported and qualified.
"""
import hashlib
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
# class 3 stays in the identity until a genuine Onyx pair differing only there has been seen (AGREED.md R4-07)
IDENTITY_CLASSES = ("retained_identity", "retained_unused")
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


def sha_of(reader, size, chunk=16 << 20):
    h = hashlib.sha256()
    pos = 0
    while pos < size:
        n = min(chunk, size - pos)
        h.update(reader(pos, n))
        pos += n
    return h.hexdigest()


class _MetaFs:
    """ext4ro over a partition reader, as a devstate filesystem view."""

    def __init__(self, reader):
        self.fs = ext4ro.Ext4(reader)
        self.view = devstate.Ext4View(self.fs)


def under_bookedos(profile: dict, comp: dict):
    """(identity digest, identity, its signing keys) of the qualified firmware a BookedOS tablet runs on, or None.
    BookedOS replaces system, product, system_ext and vbmeta and leaves the rest of Boox's firmware as it was: when all of
    that (and Boox's vendor and odm) is, to the byte, a qualified firmware, only what is replaced again anyway differs."""
    for ident in profile["identities"]:
        if ident.get("suffix") != comp["suffix"] or ident.get("transform", "none") != "none":
            continue
        for pair in ([v, w] for v in profile["avb_keys"]["vbmeta"] for w in profile["avb_keys"]["vbmeta_system"]):
            digest = devprofile.identity_digest(comp["retained"], comp["vendor"], comp["odm"], pair, comp["suffix"],
                                                comp["panel"], comp["payload"], "none")
            if digest == ident.get("identity"):
                return digest, ident, sorted(pair)
    return None


def run(read, disk_bytes: int, profile: dict, payload_id: str, progress=lambda *_: None) -> Admission:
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
    for why in (devstate.bcb_verdict(st, profile.get("misc_harmless", [])),
                devstate.vab_verdict(st, profile.get("vab_idle", [[2, "none"]]))):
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

    # 5. the identity (AGREED.md R2-01, R3-02): same on every unit of a build with the same history
    progress("computing the firmware identity")
    retained = {}
    for name, cls in classes.items():
        if cls in IDENTITY_CLASSES:
            retained[name.replace(s, "<s>")] = sha_of(pr[name], by[name]["size"])
    for name in by:
        if name not in ("super", "userdata"):
            a.hashes[name] = retained.get(name.replace(s, "<s>")) or sha_of(pr[name], by[name]["size"])
    comp = {"retained": retained, "vendor": sha_of(logical["vendor"], logical["vendor"].size),
            "odm": sha_of(logical["odm"], logical["odm"].size),
            "keys": sorted([vb.public_key_sha256] + ([vbs.public_key_sha256] if vbs else [])),
            "suffix": s, "panel": profile.get("panel_class", ""), "payload": payload_id}
    a.components = comp
    for ident in profile["identities"]:
        if ident.get("suffix") != s:
            continue
        digest = devprofile.identity_digest(retained, comp["vendor"], comp["odm"], comp["keys"], s, comp["panel"],
                                            payload_id, ident.get("transform", "none"))
        if digest == ident.get("identity"):
            a.identity, a.matched = digest, ident
            break
    if a.matched is None and unsigned:
        got = under_bookedos(profile, comp)
        if got:
            a.identity, a.matched, comp["keys"] = got
            a.facts["over_bookedos"], unsigned = True, []
    for why in unsigned:
        a.refuse(why)
    if a.matched is None and not a.refusals:
        a.refuse("this Boox firmware has not been qualified for BookedOS yet; nothing was changed. The log lists its "
                 "identity so it can be checked")
    return a
