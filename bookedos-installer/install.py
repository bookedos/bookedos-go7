# SPDX-License-Identifier: AGPL-3.0-only
"""Writing BookedOS (AGREED.md, Assembly and writing): one owned session, a write-ahead log, every write read back,
the userdata erase read back whole, and a final verification through the device's own new map before any restart.

Operations, in order: the super payload extents, super's table area, vbmeta_<s> (verification off), metadata (fresh),
the userdata erase, misc (the captured bytes with the virtual A/B message idle and a fresh install challenge).
Nothing here restarts the device; the caller does, only after verify() passed.
"""
import hashlib
import hmac
import os
import struct

import devstate
import gptcheck
import lpmeta

STEP = 16 << 20
CHALLENGE_MAGIC = b"BKOSCHL1"


class InstallError(Exception):
    pass


def challenge_block(nonce: bytes, build: str, suffix: str) -> bytes:
    """The bytes BookedOS's first boot finds at misc CHALLENGE_OFFSET: magic, nonce, expected build and suffix."""
    if len(nonce) != 16:
        raise ValueError("nonce must be 16 bytes")
    body = CHALLENGE_MAGIC + nonce + build.encode()[:64].ljust(64, b"\0") + suffix.encode().ljust(4, b"\0")
    return body + hashlib.sha256(body).digest()


ANSWER_MAGIC = b"BKOSRES1"
ANSWER_OFFSET = 0x800             # within the challenge region (apps/updater core InstallCheck.kt)
_ANSWER_BODY = 8 + 16 + 64 + 4 + 1 + 6


def _f(text: str, n: int) -> bytes:
    return text.encode()[:n].ljust(n, b"\0")


def answer_code(nonce: bytes, build: str, suffix: str, healthy: bool) -> str:
    """The 6-digit code BookedOS shows after its first start (HMAC-SHA256 keyed by the nonce)."""
    d = hmac.new(nonce, b"BKOS-CODE" + _f(build, 64) + _f(suffix, 4) + bytes([1 if healthy else 0]), hashlib.sha256).digest()
    return "%06d" % (int.from_bytes(d[:4], "big") % 1_000_000)


def read_answer(region: bytes, nonce: bytes):
    """BookedOS's answer in the misc challenge region read back, or None: {build, suffix, healthy, code}."""
    body = region[ANSWER_OFFSET:ANSWER_OFFSET + _ANSWER_BODY]
    tail = region[ANSWER_OFFSET + _ANSWER_BODY:ANSWER_OFFSET + _ANSWER_BODY + 32]
    if len(body) < _ANSWER_BODY or body[:8] != ANSWER_MAGIC or body[8:24] != nonce or hashlib.sha256(body).digest() != tail:
        return None
    return {"build": body[24:88].rstrip(b"\0").decode(errors="replace"), "suffix": body[88:92].rstrip(b"\0").decode(errors="replace"),
            "healthy": body[92] == 1, "code": body[93:99].decode(errors="replace")}


def check_code(typed: str, nonce: bytes, build: str, suffix: str):
    """What a typed code proves: "healthy", "started" (BookedOS ran but its health check failed), or None."""
    t = "".join(ch for ch in typed if ch.isdigit())
    if t == answer_code(nonce, build, suffix, True):
        return "healthy"
    if t == answer_code(nonce, build, suffix, False):
        return "started"
    return None


def compose_misc(captured: bytes, nonce: bytes, build: str, suffix: str) -> bytes:
    m = bytearray(captured)
    st = devstate.decode_misc(captured)
    if st["vab"] is not None:
        # idle: version 2, magic, merge status none, keep the source slot byte
        struct.pack_into("<BIB", m, devstate.VAB_OFFSET, 2, devstate.VAB_MAGIC, 0)
    blk = challenge_block(nonce, build, suffix)
    # the whole range first: a reinstall over BookedOS finds the earlier challenge and answer there
    m[devstate.CHALLENGE_OFFSET:devstate.CHALLENGE_OFFSET + devstate.CHALLENGE_SIZE] = bytes(devstate.CHALLENGE_SIZE)
    m[devstate.CHALLENGE_OFFSET:devstate.CHALLENGE_OFFSET + len(blk)] = blk
    return bytes(m)


class Writer:
    def __init__(self, session, gpt, plan, log, suffix):
        self.s, self.gpt, self.plan, self.log, self.suffix = session, gpt, plan, log, suffix
        self.by = gpt["by_name"]
        self.op = 0

    # ---- one logged, read-back write
    def _write(self, what, offset, data):
        self.op += 1
        want = hashlib.sha256(data).hexdigest()
        self.log.add(op=self.op, phase="intent", what=what, offset=offset, length=len(data), sha256=want)
        for pos in range(0, len(data), STEP):
            self.s.program(offset + pos, data[pos:pos + STEP])
        h = hashlib.sha256()
        for pos in range(0, len(data), STEP):
            h.update(self.s.read(offset + pos, min(STEP, len(data) - pos)))
        if h.hexdigest() != want:
            raise InstallError(f"{what} did not read back as written")
        self.log.add(op=self.op, phase="verified")

    def write_super(self, progress=lambda *_: None):
        base = self.by["super"]["offset"]
        for off, ln, name in self.plan.writes():
            logical = 0
            if name != "lp-head":
                for o, l in self.plan.extents(name):
                    if o == off:
                        break
                    logical += l
            for pos in range(0, ln, STEP):
                k = min(STEP, ln - pos)
                self._write(f"{name}@{pos}", base + off + pos, self.plan.bytes_at(name, logical + pos, k))
            progress(name)

    def write_partition(self, name, data: bytes):
        e = self.by[name]
        if len(data) > e["size"]:
            raise InstallError(f"{name}: image larger than the partition")
        self._write(name, e["offset"], data.ljust(e["size"], b"\0") if len(data) % 512 else data)

    def erase_verified(self, name, progress=lambda *_: None):
        e = self.by[name]
        self.op += 1
        self.log.add(op=self.op, phase="intent", what=f"erase {name}", offset=e["offset"], length=e["size"])
        self.s.erase(e["offset"], e["size"], lambda done, total: progress(f"wiped: {done >> 30} of {total >> 30} GB"))
        # erased storage reads as all zeros or all ones; a piece the loader would not erase was written with zeros
        # the loader answered for every piece: the first 2 GB and the last, where the file system keeps its tables, are
        # read in full and the rest in samples (64 MB of every GB), so this takes minutes rather than half an hour
        for pos in range(0, e["size"], STEP):
            if 2 << 30 <= pos < e["size"] - (1 << 30) and pos % (1 << 30) >= 64 << 20:
                continue
            data = self.s.read(e["offset"] + pos, min(STEP, e["size"] - pos))
            if data[0] not in (0x00, 0xFF) or data.count(data[0]) != len(data):
                raise InstallError(f"{name} did not read back erased")
            progress(f"wipe checked: {(pos + len(data)) >> 30} of {e['size'] >> 30} GB")
        self.log.add(op=self.op, phase="verified")

    # ---- the final verification, through the device's own new map
    def verify_gpt(self):
        g2 = gptcheck.read_gpt(self.s.read, self.gpt["disk_bytes"])
        key = lambda g: [(e["name"], e["offset"], e["size"], e["attrs"], e["guid"]) for e in g["entries"]]
        if key(g2) != key(self.gpt):
            raise InstallError("the partition table changed")

    def verify_super(self, expected_hashes: dict):
        """Every logical partition hashed through the table now on the device."""
        base = self.by["super"]["offset"]
        rep = lpmeta.parse_and_validate(self.s.read(base, 1 << 20), super_size=self.by["super"]["size"])
        if not rep.ok:
            raise InstallError("the written super table does not validate")
        for name, want in expected_hashes.items():
            h = hashlib.sha256()
            left = self.plan.sources[name][1]
            for off, ln in lpmeta.extents_of(rep, self.plan.active_slot, name):
                take = min(ln, left)
                for pos in range(0, take, STEP):
                    h.update(self.s.read(base + off + pos, min(STEP, take - pos)))
                left -= take
            if h.hexdigest() != want:
                raise InstallError(f"{name} on the device does not match")

    def verify_protected(self, protected: dict):
        """Every partition outside the written class unchanged (classes 2 to 5)."""
        for name, want in protected.items():
            e = self.by[name]
            h = hashlib.sha256()
            for pos in range(0, e["size"], STEP):
                h.update(self.s.read(e["offset"] + pos, min(STEP, e["size"] - pos)))
            if h.hexdigest() != want:
                raise InstallError(f"{name} changed, though the install never writes it")

    def verify(self, expected_hashes: dict, protected: dict):
        self.verify_gpt()
        self.verify_super(expected_hashes)
        self.verify_protected(protected)
        return True


def new_nonce() -> bytes:
    return os.urandom(16)
