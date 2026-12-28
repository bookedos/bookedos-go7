# SPDX-License-Identifier: AGPL-3.0-only
"""A pretend Go 7 for the release gate (tests/test_release_gate.py): a whole storage chip with the real partition
names, Boox firmware signed with test keys the way Boox signs its own, a super partition of the real size, and a
connection that can be made to misbehave. The installer's own code runs against it from the first read to the restart:
the same Install, backup, writer and Restore a person's tablet gets.

The tablet and the installer's profile are built from two different sides, as in real life: the profile from the
update package's images (qualify.py, signatures checked), the tablet from a factory that adds what
no update ships (other firmware parts, leftovers after an image's end, a storage chip of its own size).
"""
import gzip
import hashlib
import json
import struct
import sys
import uuid
import zlib
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
sys.path.insert(0, str(HERE))
import admit  # noqa: E402
import devprofile  # noqa: E402
import devstate  # noqa: E402
import gptcheck  # noqa: E402
import install  # noqa: E402
import lpmeta  # noqa: E402
import session as sessmod  # noqa: E402
from test_avbverify import (KEY_A, KEY_B, OLD_FP, ONYX_FP, ONYX_FP_SYS, d_chain, d_hash, d_hashtree, d_prop,  # noqa: E402
                            sample, tree_ref, vbmeta)
from test_gpt_state import A_ACTIVE, A_IDLE, VAB_IDLE_431, misc as make_misc  # noqa: E402

SEC, BLK, KIB, MIB = 512, 1 << 20, 1 << 10, 1 << 20
ZERO = bytes(BLK)
TAG = "2026-11-13_16-26_4.3.1-rel_1113_12291938f"
OLD_FP_SYS = "qti/qssi/qssi:13/2026-04-21_13-50_4.2-rel_0421_19324b3ea/600:user/release-keys"
BUILD = "2026120599"

# image sizes inside the update package, and the partitions that hold them (several are larger than their image)
OTA_SIZE = {"abl": 16 * KIB, "boot": 256 * KIB, "dtbo": 64 * KIB, "modem": 64 * KIB, "recovery": 256 * KIB, "xbl": 32 * KIB}
PART_SIZE = {"abl": 64 * KIB, "boot": 256 * KIB, "dtbo": 128 * KIB, "modem": 128 * KIB, "recovery": 256 * KIB,
             "xbl": 64 * KIB}
LOGICAL_DATA = {"vendor": 1 * MIB, "odm": 64 * KIB, "system": 2 * MIB, "system_ext": 256 * KIB, "product": 256 * KIB}
SMALL = 64 * KIB
USERDATA = 48 * MIB


class Disk:
    """Sparse storage: 1 MiB blocks, the all-zero ones not kept."""

    def __init__(self, size):
        self.size, self.b = size, {}

    def read(self, off, n):
        if off < 0 or n < 0 or off + n > self.size:
            raise ValueError("read outside the storage")
        first, last = off // BLK, (off + n - 1) // BLK
        if not any(i in self.b for i in range(first, last + 1)):
            return bytes(n)
        out = b"".join(self.b.get(i, ZERO) for i in range(first, last + 1))
        return out[off - first * BLK:off - first * BLK + n]

    def write(self, off, data):
        if off < 0 or off + len(data) > self.size:
            raise ValueError("write outside the storage")
        pos = 0
        while pos < len(data):
            i, w = divmod(off + pos, BLK)
            k = min(BLK - w, len(data) - pos)
            if k == BLK:
                blk = bytes(data[pos:pos + k])
            else:
                cur = bytearray(self.b.get(i, ZERO))
                cur[w:w + k] = data[pos:pos + k]
                blk = bytes(cur)
            if blk == ZERO:
                self.b.pop(i, None)
            else:
                self.b[i] = blk
            pos += k

    def copy(self):
        d = Disk(self.size)
        d.b = dict(self.b)
        return d

    def same(self, other):
        return self.size == other.size and self.b == other.b

    def differing(self, other):
        """Byte offsets (block starts) where two storages differ."""
        return sorted(i * BLK for i in set(self.b) | set(other.b) if self.b.get(i) != other.b.get(i))


def _entry(name, first, last, attrs=0):
    t = uuid.UUID(int=0x1234 + len(name)).bytes_le
    u = uuid.uuid5(uuid.NAMESPACE_DNS, name).bytes_le
    return t + u + struct.pack("<QQQ", first, last, attrs) + name.encode("utf-16-le").ljust(72, b"\0")


def write_gpt(disk, parts, entries=128, esize=128):
    """parts: [(name, first_lba, last_lba, attrs)]; protective MBR and both table copies."""
    sectors = disk.size // SEC
    mbr = bytearray(SEC)
    mbr[446 + 4] = 0xEE
    mbr[510:512] = b"\x55\xaa"
    array = b"".join(_entry(*p) for p in parts).ljust(entries * esize, b"\0")
    acrc = zlib.crc32(array) & 0xFFFFFFFF
    last = sectors - 1
    arr_secs = entries * esize // SEC

    def header(my, alt, ent_lba):
        h = bytearray(92)
        struct.pack_into("<8sIIIIQQQQ16sQIII", h, 0, gptcheck.SIGNATURE, 0x10000, 92, 0, 0, my, alt, 34,
                         last - arr_secs - 1, uuid.UUID(int=7).bytes_le, ent_lba, entries, esize, acrc)
        struct.pack_into("<I", h, 16, zlib.crc32(bytes(h)) & 0xFFFFFFFF)
        return bytes(h).ljust(SEC, b"\0")

    disk.write(0, bytes(mbr))
    disk.write(SEC, header(1, last, 2))
    disk.write(2 * SEC, array)
    b_ent = last - arr_secs
    disk.write(b_ent * SEC, array)
    disk.write(last * SEC, header(last, 1, b_ent))


def with_tree(data, salt):
    """A logical image as the update package holds it: the data, then its hash tree."""
    root, tree = tree_ref(data, 4096, "sha256", salt)
    return data + tree + b"\0" * (-len(tree) % 4096), root, len(tree)


def firmware(seed=1, fp=ONYX_FP, fp_sys=ONYX_FP_SYS):
    """One Boox release as its update package ships it: {image name: bytes}, signed with the test keys."""
    img = {b: sample(n, seed * 100 + i) for i, (b, n) in enumerate(sorted(OTA_SIZE.items()))}
    trees = {}
    for i, (b, n) in enumerate(sorted(LOGICAL_DATA.items())):
        salt = bytes([i + 1]) * 16
        img[b], root, tsize = with_tree(sample(n, seed * 100 + 50 + i), salt)
        trees[b] = d_hashtree(b, n, root, salt=salt, tree_size=tsize)
    img["vbmeta_system"] = vbmeta([trees["system"], trees["system_ext"], trees["product"],
                                   d_prop("com.android.build.system.fingerprint", fp_sys)], key=KEY_B)
    salt = b"\x09" * 8
    hashes = [d_hash(b, len(img[b]), hashlib.sha256(salt + img[b]).digest(), salt=salt) for b in ("boot", "dtbo", "recovery")]
    img["vbmeta"] = vbmeta(hashes + [trees["vendor"], trees["odm"], d_chain("vbmeta_system", 1, KEY_B.blob()),
                                     d_prop("com.android.build.boot.fingerprint", fp),
                                     d_prop("com.android.build.vendor.fingerprint", fp)], key=KEY_A)
    return img


def avb_keys():
    import avbverify as avb
    fw = firmware()
    return {"vbmeta": [avb.parse_vbmeta(fw["vbmeta"]).public_key_sha256],
            "vbmeta_system": [avb.parse_vbmeta(fw["vbmeta_system"]).public_key_sha256]}


def layout(userdata=USERDATA):
    """[(name, offset, size)] in the order of the storage, userdata last, and the storage's size."""
    names = []
    for base in admit.AB_BASES:
        for s in ("_a", "_b"):
            names.append((base + s, PART_SIZE.get(base, SMALL)))
    names += [(n, SMALL) for n in admit.GO7_CLASSES["unit_unique"]]
    names += [("misc", MIB), ("metadata", 8 * MIB), ("super", lpmeta.GO7_SUPER_SIZE), ("userdata", userdata)]
    out, pos = [], MIB
    for n, size in names:
        out.append((n, pos, size))
        pos += size
    return out, pos + MIB


def super_image(disk, base, fw, suffix):
    """Stock super: the running slot's five partitions, its table in that slot's place."""
    names = [(b + suffix, len(fw[b])) for b in ("system", "system_ext", "product", "vendor", "odm")]
    md = lpmeta.build_layout(names)
    slot = 0 if suffix == "_a" else 1
    disk.write(base, lpmeta.serialize_head(md, active_slot=slot))
    for b in ("system", "system_ext", "product", "vendor", "odm"):
        pos = 0
        for off, ln in md.byte_ranges(b + suffix):
            disk.write(base + off, fw[b][pos:pos + ln])
            pos += ln


def stock(suffix="_a", fw=None, factory=7, tails=0, userdata=USERDATA, unlocked=1, other_fw=None, oem=1):
    """A Go 7 as it leaves Boox and its updates. factory: the seed of everything no update writes (other firmware
    parts, per-unit data); oem: Android's OEM unlocking switch, the last byte of frp; tails: non-zero leaves old bytes after the end of the images that are shorter than their
    partitions (an earlier, larger image). Returns (disk, {name: (offset, size)})."""
    fw = fw or firmware()
    other = "_b" if suffix == "_a" else "_a"
    parts, size = layout(userdata)
    disk = Disk(size)
    where = {n: (o, z) for n, o, z in parts}
    attrs = {"boot" + suffix: A_ACTIVE, "boot" + other: A_IDLE}
    write_gpt(disk, [(n, o // SEC, (o + z) // SEC - 1, attrs.get(n, 0)) for n, o, z in parts])
    old = other_fw or firmware(seed=3, fp=OLD_FP, fp_sys=OLD_FP_SYS)
    for i, base in enumerate(admit.AB_BASES):
        for s, src in ((suffix, fw), (other, old)):
            off, z = where[base + s]
            if base in src:
                data = src[base]
                tail = sample(z - len(data), 900 + tails)[:z - len(data)] if tails and s == suffix else b""
                disk.write(off, data + tail)
            else:                                    # firmware no update package carries: the factory's
                disk.write(off, sample(z, factory * 1000 + i))
    for i, n in enumerate(admit.GO7_CLASSES["unit_unique"]):
        off, z = where[n]
        disk.write(off, sample(z, factory * 5000 + i))
    disk.write(where["devinfo"][0], (b"ANDROID-BOOT!" + bytes([unlocked])).ljust(SMALL, b"\0"))
    disk.write(where["frp"][0] + where["frp"][1] - 1, bytes([oem]))
    disk.write(where["misc"][0], make_misc(vab=VAB_IDLE_431))
    disk.write(where["metadata"][0], gzip.open(HERE / "fixtures" / "modern.img.gz").read())
    super_image(disk, where["super"][0], fw, suffix)
    for k in range(0, userdata, 5 * MIB):            # somebody's books
        disk.write(where["userdata"][0] + k, sample(64 * KIB, 77 + k))
    disk.write(where["userdata"][0] + userdata - SMALL, sample(SMALL, 78))
    return disk, where


# ------------------------------------------------------------------------------------------- the installer's side

_D = 0x1F2E3D4C5B6A79880102030405060708090A0B0C0D0E0F101112131415161718      # a test profile key (P-256)
_SPKI = bytes.fromhex("3059301306072a8648ce3d020106082a8648ce3d030107034200")


def profile_key(d=_D):
    q = devprofile._mul(d, devprofile._G)
    der = _SPKI + b"\x04" + q[0].to_bytes(32, "big") + q[1].to_bytes(32, "big")
    return devprofile.key_id(der), der


def _der_int(v):
    b = v.to_bytes(32, "big").lstrip(b"\0") or b"\0"
    if b[0] & 0x80:
        b = b"\0" + b
    return b"\x02" + bytes([len(b)]) + b


def sign_profile(prof, d=_D) -> bytes:
    """The signed envelope the installer loads, made without openssl (the tests run on Windows too). prof: the profile,
    or its text as it is to be signed."""
    import base64
    text = prof if isinstance(prof, str) else json.dumps(prof, sort_keys=True, indent=1)
    n = devprofile._N
    e = int.from_bytes(hashlib.sha256(text.encode()).digest(), "big")
    k = int.from_bytes(hashlib.sha256(b"k" + text.encode()).digest(), "big") % (n - 1) + 1
    r = devprofile._mul(k, devprofile._G)[0] % n
    s = pow(k, -1, n) * (e + r * d) % n
    body = _der_int(r) + _der_int(s)
    kid, _ = profile_key(d)
    return json.dumps({"profile": text, "key": kid, "signature": base64.b64encode(b"\x30" + bytes([len(body)]) + body).decode()}).encode()


def kit(folder: Path, where: dict, disk_bytes: int, fw=None, name="Onyx 4.3.1 (2026-11-13)", suffixes=("_a", "_b")):
    """The installer's image folder for the pretend tablet: BookedOS's own parts and the signed profile, the release in
    it made from the update package's images by the release tool itself. Returns (folder, manifest)."""
    import qualify as MP
    fw = fw or firmware()
    folder = Path(folder)
    ota = folder.parent / (folder.name + "-update-package")
    ota.mkdir(parents=True, exist_ok=True)
    folder.mkdir(parents=True, exist_ok=True)
    for b, data in fw.items():
        (ota / f"{b}.img").write_bytes(data)
    inventory = {b: [len(d), hashlib.sha256(d).hexdigest()] for b, d in fw.items()}      # the package's own record
    rel = MP.release_from_images(name, ota, avb_keys(), inventory, suffixes, say=lambda *_: None)
    ours = {"system": sample(2 * MIB, 4242), "product": sample(SMALL, 4243), "system_ext": sample(SMALL, 4244),
            "vbmeta": vbmeta([], alg=0, flags=2).ljust(4096, b"\0"),
            "metadata": gzip.open(HERE / "fixtures" / "modern.img.gz").read()}
    man = {"display": "BookedOS (pretend)", "layout": "any", "build": BUILD, "payload_id": "sim:" + hashlib.sha256(ours["system"]).hexdigest()[:16],
           "images": {}}
    for n, data in ours.items():
        with gzip.open(folder / f"{n}.img.gz", "wb", compresslevel=1) as f:
            f.write(data)
        man["images"][n] = {"gz_file": f"{n}.img.gz", "size": len(data), "sha256": hashlib.sha256(data).hexdigest()}
    (folder / "manifest.json").write_text(json.dumps(man))
    prof = MP.build_profile(man["payload_id"], {"disk_bytes": disk_bytes, "gpt": {n: {"offset": o, "size": z} for n, (o, z) in where.items()}},
                            [rel], avb_keys())
    (folder / "go7-profile.json").write_bytes(sign_profile(prof))
    man["_ours"] = ours
    return folder, man


class Session(sessmod.Session):
    """The connection to the pretend tablet, with the faults real ones showed. It is the installer's own session class
    with only the wire replaced: reads, writes and the loader's answer to one erase command come from here, the erase
    loop, its fallback to zeros and the lost-connection rules are the real ones.
    erase: "ones" (erased storage reads FF), "zeros", "refused" (the loader will not erase), "first-then-refused" (the
    first piece erased to FF, the next refused), "ignored" (the loader says yes and the old bytes stay readable),
    "silent" (it never answers).
    lose_after_writes: the connection drops at that write; with landed=True the write reaches the storage and only its
    answer is lost.
    lose_read: (writes, reads): once that many writes went through, the connection drops at that read after them (the
    tablet leaves the bus while it is only being read: the final check, or Restore comparing).
    digest: the loader's own checksum: "right", "refused", "wrong" (an answer that is not the storage's), "refused-later"
    (it answers the first few, then no more), "silent" (it never answers)."""

    def __init__(self, disk, unit="214:4242424242", erase="ones", lose_after_writes=None, landed=False, lose_read=None,
                 digest="right"):
        self.digest_mode, self.digests = digest, 0
        self.store, self.disk, self.unit = disk, disk.size, unit
        self.erase_mode, self.lose_after, self.landed = erase, lose_after_writes, landed
        self.lost, self.ops, self.first_mode, self.loader_sha = False, 0, "sahara", "ab" * 32
        self.writes, self.resets, self.to_edl, self.closed, self.erases = 0, 0, 0, 0, 0
        self.fh, self.notes = object(), []
        self.log = self.notes.append
        self.lose_read, self.reads_since = lose_read, 0

    def read(self, off, n):
        self._span(off, n)

        def get():
            if self.lose_read is not None and self.writes >= self.lose_read[0]:
                self.reads_since += 1
                if self.reads_since >= self.lose_read[1]:
                    return None
            return self.store.read(off, n)
        return self._call(get, lambda r: r is not None, "reading")

    def program(self, off, data):
        self._span(off, len(data))

        def send():
            self.writes += 1
            self.reads_since = 0
            lose = self.lose_after is not None and self.writes > self.lose_after
            if not lose or self.landed:
                self.store.write(off, bytes(data))
            return not lose
        self._call(send, bool, "writing")

    def _digest_raw(self, start, n):
        self.digests += 1
        if self.digest_mode == "silent":
            return None
        if self.digest_mode == "refused" or (self.digest_mode == "refused-later" and self.digests > 3):
            return sessmod.REFUSED
        data = self.store.read(start * SEC, n * SEC)
        return hashlib.sha256(data + (b"x" if self.digest_mode == "wrong" else b"")).hexdigest()

    def _settle(self):
        pass

    def _erase_raw(self, start, n):
        self.erases += 1
        if self.erase_mode == "silent":
            return None
        if self.erase_mode == "refused" or (self.erase_mode == "first-then-refused" and self.erases > 1):
            return "ERROR: erase is not supported; NAK"
        if self.erase_mode == "zeros":
            self.store.write(start * SEC, bytes(n * SEC))
        elif self.erase_mode != "ignored":
            for pos in range(0, n * SEC, 16 * MIB):
                self.store.write(start * SEC + pos, b"\xff" * min(16 * MIB, n * SEC - pos))
        return "ACK"

    def reset(self, to_edl=False):
        if self.lost:
            return False
        if to_edl:
            self.to_edl += 1
        else:
            self.resets += 1
        return True

    def last_reset_to_edl(self):
        return False

    def close(self):
        self.closed += 1


def connect(sess):
    """What opening a connection gives: this tablet, or a refusal when the job asked for another one (Restore asks for
    the unit its backup came from)."""
    def factory(unit=""):
        if unit and unit != sess.unit:
            raise sessmod.SessionError("this is not the tablet the backup came from")
        return sess
    return factory


class Ui:
    """The installer's screen, kept as lines; the check code is typed by whoever "reads the tablet's screen"."""

    def __init__(self, code=lambda: "", words=("INSTALL", "RESTORE"), yes_to=False):
        self.lines, self.bads, self.trouble, self.code, self.words = [], [], [], code, words
        self.yes_to = yes_to            # what ui.yes(...) answers (the Unlock restore prompt, say)

    def say(self, s=""):
        self.lines.append(str(s))
    ok = warn = info = log = head = say

    def bad(self, s):
        self.lines.append("!! " + str(s))
        self.bads.append(str(s))
        self.trouble.append(str(s))

    def progress(self, *_):
        pass

    def progress_end(self):
        pass

    def confirm_word(self, word, what):
        return word in self.words

    def yes(self, prompt, default="y"):
        return self.yes_to

    def ask(self, prompt, default=None):
        return self.code()


class Env:
    loader = "loader"
    recheck_wait = 0          # a pretend tablet that left USB is not waited for

    def usb_probe(self):
        return {"adb": True}


class Edl:
    sent_serial = ""

    def wait(self, timeout=1800, cable_after=90, switch=True):
        return True


def started_code(disk, where, suffix, healthy=True):
    """What BookedOS shows after its first start. Written from the format's description (apps/updater core
    InstallCheck.kt), not with the installer's helpers: the challenge in misc must be whole (magic, 16-byte nonce,
    build, slot, SHA-256 of those), for this build and the running slot, or BookedOS shows no code at all."""
    import hmac
    region = disk.read(where["misc"][0] + 0x10000, 4096)
    body, tail = region[:92], region[92:124]
    if body[:8] != b"BKOSCHL1" or hashlib.sha256(body).digest() != tail:
        return ""
    nonce, build, slot = body[8:24], body[24:88], body[88:92]
    if build.rstrip(b"\0") != BUILD.encode() or slot.rstrip(b"\0") != suffix.encode():
        return ""
    d = hmac.new(nonce, b"BKOS-CODE" + build + slot + bytes([1 if healthy else 0]), hashlib.sha256).digest()
    return "%06d" % (int.from_bytes(d[:4], "big") % 1_000_000)


def would_start(disk, where, suffix, man, fw, before):
    """An independent look at an installed tablet, as its bootloader and BookedOS's first start would find it. Returns
    the list of what is wrong (empty: it starts)."""
    wrong = []
    read = lambda off, n: disk.read(off, n)                                    # noqa: E731
    try:
        gpt = gptcheck.read_gpt(read, disk.size)
        if gptcheck.boot_control(gpt)["suffix"] != suffix:
            wrong.append("the running slot changed")
    except gptcheck.GptError as e:
        return [f"partition table: {e}"]
    ours = man["_ours"]
    vb = disk.read(where["vbmeta" + suffix][0], len(ours["vbmeta"]))
    if vb != ours["vbmeta"]:
        wrong.append("vbmeta is not BookedOS's")
    so = where["super"][0]
    rep = lpmeta.parse_and_validate(disk.read(so, MIB), super_size=where["super"][1])
    if not rep.ok:
        return wrong + ["super's table: " + "; ".join(rep.errors[:2])]
    slot = 0 if suffix == "_a" else 1
    want = {"system" + suffix: ours["system"], "system_x": ours["system"], "product" + suffix: ours["product"], "system_ext" + suffix: ours["system_ext"],
            "vendor" + suffix: fw["vendor"], "odm" + suffix: fw["odm"]}
    for name, data in want.items():
        try:
            r = admit.logical_reader(read, so, lpmeta.extents_of(rep, slot, name))
        except lpmeta.LpError as e:
            wrong.append(f"{name}: {e}")
            continue
        if r(0, len(data)) != data:
            wrong.append(f"{name} is not what was installed")
    if disk.read(where["metadata"][0], len(ours["metadata"])) != ours["metadata"]:
        wrong.append("metadata is not the fresh one")
    uo, uz = where["userdata"]
    data = disk.read(uo, uz)
    if data.count(0) + data.count(0xFF) != len(data):
        wrong.append("personal data survived the wipe")
    keep = [n for n in where if n not in ("super", "metadata", "misc", "userdata", "vbmeta" + suffix)]
    for n in keep:
        o, z = where[n]
        if disk.read(o, z) != before.read(o, z):
            wrong.append(f"{n} changed, though BookedOS never writes it")
    if not started_code(disk, where, suffix):
        wrong.append("no install check waits in misc")
    return wrong
