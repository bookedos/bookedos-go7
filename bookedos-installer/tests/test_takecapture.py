# SPDX-License-Identifier: AGPL-3.0-only
"""takecapture on a pretend session over a small synthetic disk (fast, shipped)."""
import hashlib
import os
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
sys.path.insert(0, str(HERE))
import takecapture as C  # noqa: E402
from test_gpt_state import PARTS, make_disk, DISK_SECTORS, SEC  # noqa: E402


class FakeSession:
    def __init__(self, disk, flaky_at=None):
        self.disk, self.ops, self.lost, self.first_mode = disk, 0, False, "sahara"
        self.unit, self.loader_sha, self.flaky_at, self.reads = "214:1", "ab", flaky_at, 0

    def read(self, off, n):
        self.ops += 1
        self.reads += 1
        d = bytearray(self.disk[off:off + n])
        if self.flaky_at is not None and off <= self.flaky_at < off + n and self.reads % 2 == 0:
            d[self.flaky_at - off] ^= 0xFF      # the second read of that area differs
        return bytes(d)


class TakeCapture(unittest.TestCase):
    def setUp(self):
        self.d = Path(tempfile.mkdtemp()) / "cap"
        self.disk = make_disk(PARTS)
        self.disk[60000:60010] = b"0123456789"

    def test_capture_reopens_and_matches(self):
        s = FakeSession(self.disk)
        C.take(s, self.d, DISK_SECTORS * SEC, "test", chunk=1 << 19)
        m = C.reopen_check(self.d)
        self.assertEqual(m["capture"]["coherence"], 2)
        self.assertTrue(m["capture"]["sahara_witnessed"])
        self.assertEqual(m["active_slot"], "b")
        self.assertFalse((self.d / C.MARKER).exists())
        sys.path.insert(0, str(HERE.parent))
        import capture
        cap = capture.Capture(self.d)
        self.assertEqual(cap.read(60000, 10), b"0123456789")

    def test_disagreeing_reads_refuse(self):
        with self.assertRaises(C.CaptureError):
            C.take(FakeSession(self.disk, flaky_at=70000), self.d, DISK_SECTORS * SEC, "test", chunk=1 << 19)
        self.assertTrue((self.d / C.MARKER).exists())

    def test_tampered_or_linked_part_refuses(self):
        C.take(FakeSession(self.disk), self.d, DISK_SECTORS * SEC, "test", chunk=1 << 19)
        part = self.d / "disk.001.img.gz"
        data = part.read_bytes()
        part.write_bytes(data[:-5] + b"xxxxx")
        with self.assertRaises(C.CaptureError):
            C.reopen_check(self.d)
        part.write_bytes(data)
        C.reopen_check(self.d)
        if hasattr(os, "symlink"):
            other = Path(tempfile.mkdtemp()) / "p"
            other.write_bytes(data)
            part.unlink()
            os.symlink(other, part)
            with self.assertRaises(Exception):
                C.reopen_check(self.d)

    def test_existing_folder_refuses(self):
        self.d.mkdir(parents=True)
        (self.d / "x").write_text("x")
        with self.assertRaises(C.CaptureError):
            C.take(FakeSession(self.disk), self.d, DISK_SECTORS * SEC, "test", chunk=1 << 19)


class ChecksumSession(FakeSession):
    """A tablet with a checksum of its own. wrong_at: the checksum over that byte is not the storage's. stops: it
    answers that many times, then no more."""
    def __init__(self, disk, wrong_at=None, stops=None, **kw):
        super().__init__(disk, **kw)
        self.wrong_at, self.stops, self.asked, self.sent, self.notes = wrong_at, stops, 0, 0, []
        self.log = self.notes.append

    def read(self, off, n):
        self.sent += n
        return super().read(off, n)

    def digest(self, off, n):
        self.asked += 1
        if self.stops is not None and self.asked > self.stops:
            return None
        bad = self.wrong_at is not None and off <= self.wrong_at < off + n
        return hashlib.sha256(bytes(self.disk[off:off + n]) + (b"x" if bad else b"")).hexdigest()


class TabletChecksum(unittest.TestCase):
    """2026-12-16: the tablet checks its own storage, and only what is not empty crosses the cable."""
    SIZE = DISK_SECTORS * SEC

    def setUp(self):
        self.d = Path(tempfile.mkdtemp()) / "cap"
        self.disk = make_disk(PARTS)
        self.disk[60000:60010] = b"0123456789"
        self.disk[3 << 19:(3 << 19) + (32 << 10)] = b"\xff" * (32 << 10)      # erased storage that reads as ones
        self.was, C.PIECE = C.PIECE, 1 << 14
        self.addCleanup(setattr, C, "PIECE", self.was)

    def take(self, s):
        C.take(s, self.d, self.SIZE, "test", chunk=1 << 19)
        m = C.reopen_check(self.d)
        import capture
        self.assertTrue(capture.Capture(self.d).read(0, self.SIZE) == bytes(self.disk), "the copy is not the storage")
        return {p["verified"] for p in m["parts"].values()}

    def test_the_copy_is_exact_and_the_empty_space_is_not_sent(self):
        s = ChecksumSession(self.disk)
        self.assertEqual(self.take(s), {"tablet checksum"})
        self.assertLess(s.sent, self.SIZE // 2)
        self.assertIn("MiB read over the cable", s.notes[-1])

    def test_a_tablet_that_stops_giving_checksums_is_read_twice(self):
        self.assertIn("read twice", self.take(ChecksumSession(self.disk, stops=3)))

    def test_a_checksum_that_differs_from_the_read_is_settled_by_a_second_read(self):
        s = ChecksumSession(self.disk, wrong_at=60000)
        self.assertIn("tablet checksum, some read twice", self.take(s))
        self.assertIn("differs from the read", s.notes[0])

    def test_reads_that_disagree_still_refuse(self):
        with self.assertRaises(C.CaptureError):
            for flip in (0, 1):                  # whichever of the two reads of that piece is the damaged one
                s = ChecksumSession(self.disk, wrong_at=70000, flaky_at=70000)
                s.reads = flip
                C.take(s, self.d.with_name(f"cap{flip}"), self.SIZE, "test", chunk=1 << 19)


if __name__ == "__main__":
    unittest.main()
