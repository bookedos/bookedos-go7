# SPDX-License-Identifier: AGPL-3.0-only
"""install.Writer on a pretend device: write order, read-back, logged intents, erase verification, misc
composition, and the final verification catching a changed protected partition (fast, shipped)."""
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
sys.path.insert(0, str(HERE))
import devstate as D  # noqa: E402
import gptcheck as G  # noqa: E402
import install as I  # noqa: E402
import txlog as T  # noqa: E402
from test_gpt_state import PARTS, make_disk, DISK_SECTORS, SEC, reader  # noqa: E402


class Dev:
    def __init__(self, disk, bad_write_at=None):
        self.disk, self.bad, self.ops, self.lost = disk, bad_write_at, 0, False

    def read(self, off, n):
        return bytes(self.disk[off:off + n])

    def program(self, off, data):
        self.disk[off:off + len(data)] = data
        if self.bad is not None and off <= self.bad < off + len(data):
            self.disk[self.bad] ^= 1

    def erase(self, off, n, progress=lambda *_: None):
        self.disk[off:off + n] = b"\0" * n


class FakePlan:
    active_slot = 0

    def __init__(self):
        self.sources = {}

    def writes(self):
        return [(4096, 8192, "x"), (0, 512, "lp-head")]

    def extents(self, name):
        return [(4096, 8192)]

    def bytes_at(self, name, off, n):
        return bytes([7]) * n if name == "x" else bytes([9]) * n


class Writer(unittest.TestCase):
    def setUp(self):
        self.disk = make_disk(PARTS)
        self.gpt = G.read_gpt(reader(self.disk), DISK_SECTORS * SEC)
        self.log = T.Log(Path(tempfile.mkdtemp()) / "tx.log")

    def test_super_writes_payload_then_head_and_logs(self):
        w = I.Writer(Dev(self.disk), self.gpt, FakePlan(), self.log, "_b")
        w.write_super()
        base = self.gpt["by_name"]["super"]["offset"]
        self.assertEqual(self.disk[base + 4096:base + 4096 + 8192], bytes([7]) * 8192)
        self.assertEqual(self.disk[base:base + 512], bytes([9]) * 512)
        recs = T.Log.load(self.log.path)
        self.assertEqual([r["what"] for r in recs if r["phase"] == "intent"], ["x@0", "lp-head@0"])
        self.assertEqual(set(T.Log.state(recs).values()), {"verified"})

    def test_bad_readback_stops_with_intent_only(self):
        base = self.gpt["by_name"]["super"]["offset"]
        w = I.Writer(Dev(self.disk, bad_write_at=base + 5000), self.gpt, FakePlan(), self.log, "_b")
        with self.assertRaises(I.InstallError):
            w.write_super()
        self.assertEqual(T.Log.state(T.Log.load(self.log.path)), {1: "intent"})

    def test_erase_verified(self):
        w = I.Writer(Dev(self.disk), self.gpt, FakePlan(), self.log, "_b")
        e = self.gpt["by_name"]["userdata"]
        self.disk[e["offset"]:e["offset"] + 100] = b"x" * 100
        w.erase_verified("userdata")
        self.assertFalse(any(self.disk[e["offset"]:e["offset"] + e["size"]]))

    def test_misc_composition(self):
        cap = bytearray(1 << 20)
        cap[0:19] = b"bootonce-bootloader"
        cap[D.VAB_OFFSET:D.VAB_OFFSET + 7] = bytes.fromhex("02b00a74560301")   # merging, source slot 1
        out = I.compose_misc(bytes(cap), b"N" * 16, "2026120101", "_b")
        st = D.decode_misc(out)
        self.assertEqual(st["vab"]["merge_status"], "none")
        self.assertEqual(st["vab"]["source_slot"], 1)
        self.assertEqual(st["bcb_command"], "bootonce-bootloader")
        self.assertFalse(st["challenge_range_zero"])
        blk = out[D.CHALLENGE_OFFSET:D.CHALLENGE_OFFSET + 8]
        self.assertEqual(blk, I.CHALLENGE_MAGIC)

    def test_verify_protected_and_gpt(self):
        import hashlib
        w = I.Writer(Dev(self.disk), self.gpt, FakePlan(), self.log, "_b")
        e = self.gpt["by_name"]["boot_a"]
        want = hashlib.sha256(bytes(self.disk[e["offset"]:e["offset"] + e["size"]])).hexdigest()
        w.verify_gpt()
        w.verify_protected({"boot_a": want})
        self.disk[e["offset"] + 10] ^= 1
        with self.assertRaises(I.InstallError):
            w.verify_protected({"boot_a": want})

class FirstStart(unittest.TestCase):
    N = bytes(range(16))

    def test_codes_match_the_device(self):
        # the same vector as apps/updater core InstallCheckTest.kt
        self.assertEqual(I.answer_code(self.N, "2026120201", "_b", True), "211409")
        self.assertEqual(I.answer_code(self.N, "2026120201", "_b", False), "497357")
        self.assertEqual(I.check_code("211 409", self.N, "2026120201", "_b"), "healthy")
        self.assertEqual(I.check_code("497357", self.N, "2026120201", "_b"), "started")
        self.assertIsNone(I.check_code("123456", self.N, "2026120201", "_b"))

    def test_answer_read_back(self):
        import hashlib
        region = bytearray(4096)
        region[:len(I.challenge_block(self.N, "2026120201", "_b"))] = I.challenge_block(self.N, "2026120201", "_b")
        self.assertIsNone(I.read_answer(bytes(region), self.N))
        body = (b"BKOSRES1" + self.N + b"2026120201".ljust(64, b"\0") + b"_b\0\0" + b"\x01" + b"211409")
        region[0x800:0x800 + len(body) + 32] = body + hashlib.sha256(body).digest()
        got = I.read_answer(bytes(region), self.N)
        self.assertEqual(got, {"build": "2026120201", "suffix": "_b", "healthy": True, "code": "211409"})
        self.assertIsNone(I.read_answer(bytes(region), b"x" * 16))


if __name__ == "__main__":
    unittest.main()
