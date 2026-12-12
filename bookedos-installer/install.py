# SPDX-License-Identifier: AGPL-3.0-only
"""Writing BookedOS (AGREED.md, Assembly and writing): one owned session, a write-ahead log, every write read back,
the userdata erase checked (see erase_verified), and a final verification
through the device's own new map before any restart.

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


# Why a first start was not well: the numbers BookedOS 1.1.10 and later put in the health byte (updater core Health.code),
# with the words the person reads. 0 is "not well, reason not said" (images up to 1.1.9) and 1 is well.
REASONS = {
    2: "the system had not finished starting",
    3: "the system process restarted while it was watched",
    4: "the app starter (zygote) was not running",
    5: "the screen compositor (surfaceflinger) was not running",
    6: "the service manager was not running",
    7: "the display service (epdbridge) was not running",
    8: "the package manager did not answer",
    9: "there was no home screen",
    10: "the home screen was not running",
    11: "the home screen kept restarting",
    12: "it was marked not well for a test",
}


def answer_code(nonce: bytes, build: str, suffix: str, healthy) -> str:
    """The 6-digit code BookedOS shows after its first start (HMAC-SHA256 keyed by the nonce). healthy: True, False, or
    the health byte itself (1 well, 0 not well, a REASONS number)."""
    health = healthy if isinstance(healthy, int) and not isinstance(healthy, bool) else (1 if healthy else 0)
    d = hmac.new(nonce, b"BKOS-CODE" + _f(build, 64) + _f(suffix, 4) + bytes([health]), hashlib.sha256).digest()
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
    if t in [answer_code(nonce, build, suffix, n) for n in (0, *REASONS)]:
        return "started"
    return None


def code_reason(typed: str, nonce: bytes, build: str, suffix: str):
    """The words for why the start was not well, when the typed code carries a reason (BookedOS 1.1.10 and later); else None."""
    t = "".join(ch for ch in typed if ch.isdigit())
    if t in (answer_code(nonce, build, suffix, True), answer_code(nonce, build, suffix, False)):
        return None                            # the healthy code, or "not well, reason not said": never a reason
    fits = [words for n, words in REASONS.items() if answer_code(nonce, build, suffix, n) == t]
    return fits[0] if len(fits) == 1 else None      # two reasons with one code (6 digits): no diagnosis, never a guess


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

    def _wipe_plan(self, size):
        """The blocks read back after a wipe: the first 2 GB and the last, where the file system keeps its tables, in
        full, and 64 MB of every GB between, so the check takes minutes rather than half an hour."""
        return [pos for pos in range(0, size, STEP)
                if not (2 << 30 <= pos < size - (1 << 30) and pos % (1 << 30) >= 64 << 20)]

    def erase_verified(self, name, progress=lambda *_: None):
        """Wipe a partition and check the wipe. Erased storage reads as zeros or ones; both may meet inside one block,
        where the loader erased up to a point and zeros were written from there on (until 3.10 a block had to be all one
        value, so that correct wipe stopped the install with the tablet already written).

        What the check is for: with the fresh metadata the old data's keys are gone, and Android must find no file system
        where the old one began and ended. So after an erase the loader acknowledged piece by piece, the first 2 GB and
        the last are read in full and the rest in samples. If any of that still shows data (a storage chip whose erase
        leaves the old bytes readable), nothing about the erase is trusted: every block of the partition is written with
        zeros and read back, block by block. Slower (about half an hour more), never a stop."""
        e = self.by[name]
        self.op += 1
        self.log.add(op=self.op, phase="intent", what=f"erase {name}", offset=e["offset"], length=e["size"])
        self.s.erase(e["offset"], e["size"], lambda done, total: progress(f"wiped: {done >> 30} of {total >> 30} GB"))
        held = True
        for pos in self._wipe_plan(e["size"]):
            data = self.s.read(e["offset"] + pos, min(STEP, e["size"] - pos))
            if data.count(0x00) + data.count(0xFF) != len(data):
                held = False
                break
            progress(f"wipe checked: {(pos + len(data)) >> 30} of {e['size'] >> 30} GB")
        if not held:
            self.log.add(op=self.op, phase="note", what=f"erase {name} left data readable; writing zeros")
            zeros = bytes(STEP)
            for pos in range(0, e["size"], STEP):
                k = min(STEP, e["size"] - pos)
                self.s.program(e["offset"] + pos, zeros[:k])
                if self.s.read(e["offset"] + pos, k) != zeros[:k]:
                    raise InstallError(f"{name} did not read back erased")
                progress(f"wiped with zeros: {(pos + k) >> 30} of {e['size'] >> 30} GB")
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


def new_nonce(build: str = None, suffix: str = None) -> bytes:
    """A fresh challenge. With the build and slot given, never one whose "started well" code is also the code of a
    start that was not well (six digits: about one challenge in 80,000 would be), so a typed code that proves a
    healthy start cannot be an unhealthy tablet's code."""
    while True:
        n = os.urandom(16)
        if build is None or suffix is None:
            return n
        if answer_code(n, build, suffix, True) not in [answer_code(n, build, suffix, k) for k in (0, *REASONS)]:
            return n
