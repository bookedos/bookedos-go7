# SPDX-License-Identifier: AGPL-3.0-only
"""The failures the first 1.1.6 users reported (2026-12-04), each reproduced: the Windows backup that could not be saved,
the wipe whose answer came late, and the way back after a stopped install."""
import os
import sys
import tempfile
import time
import types
import unittest
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parent
sys.path[:0] = [str(HERE.parent), str(HERE)]
sys.path.insert(0, str(HERE.parent / "payload" / "runtime" / "site"))

import admit  # noqa: E402
import anyfw  # noqa: E402
import bookedos  # noqa: E402
import install  # noqa: E402
import session  # noqa: E402
import takecapture  # noqa: E402
import txlog  # noqa: E402
try:
    from edlclient.Library.xmlparser import xmlparser
except ImportError:                  # a checkout without the kit's bundled flashing tool
    xmlparser = None
from test_anyfw import Dev, PARTS, SEC, DISK_SECTORS, make_disk  # noqa: E402

ACK = b'<?xml version="1.0" encoding="UTF-8" ?><data><response value="ACK" rawmode="false" /></data>'
NAK = b'<?xml version="1.0" encoding="UTF-8" ?><data><response value="NAK" rawmode="false" /></data>'
LOG = b'<?xml version="1.0" encoding="UTF-8" ?><data><log value="INFO: erasing" /></data>'


class Cdc:
    """Answers each erase command with the next script; a None in it is a second of silence."""
    def __init__(self, scripts):
        self.scripts, self.now, self.sent, self.clock = list(scripts), [], [], 0.0

    def flush(self):
        pass

    def write(self, data):
        self.sent.append(data.decode())
        self.now = list(self.scripts.pop(0)) if self.scripts else [ACK]

    def read(self, timeout=None):
        got = self.now.pop(0) if self.now else None
        self.clock += 1.0 if got is None else 0.01
        return got or b""


def opened(scripts):
    cdc = Cdc(scripts)
    s = session.Session(Path("."), Path("x"), "", 0, 0, log=lambda *_: None)
    s.fh = types.SimpleNamespace(cdc=cdc, xml=xmlparser(), modules=None, cfg=types.SimpleNamespace(SECTOR_SIZE_IN_BYTES=512))
    s.zeros = []
    s.program = lambda off, data: s.zeros.append((off, len(data)))
    fake = types.SimpleNamespace(monotonic=lambda: cdc.clock, sleep=lambda _: None)
    return s, cdc, mock.patch.object(session, "time", fake)


@unittest.skipIf(xmlparser is None, "needs the bundled flashing tool")
class Wipe(unittest.TestCase):
    def test_a_late_answer_is_waited_for(self):
        s, cdc, clock = opened([[LOG] + [None] * 60 + [ACK]])
        with clock:
            s.erase(0, 1 << 20)
        self.assertFalse(s.lost)
        self.assertEqual(s.zeros, [])

    def test_a_refusal_writes_zeros_over_everything_that_was_left(self):
        g = 1 << 30
        s, cdc, clock = opened([[ACK], [LOG, NAK]])
        with clock:
            s.erase(0, 3 * g)
        self.assertEqual(len(cdc.sent), 2)                     # not asked again after a refusal
        self.assertEqual(sum(n for _, n in s.zeros), 2 * g)
        self.assertEqual(s.zeros[0][0], g)
        self.assertFalse(s.lost)

    def test_silence_is_never_success(self):
        for script in ([], [LOG]):
            s, cdc, clock = opened([script])
            with clock, self.assertRaises(session.SessionLost):
                s.erase(0, 1 << 20)
            self.assertTrue(s.lost)

    def test_a_split_answer_is_read_whole(self):
        s, cdc, clock = opened([[ACK[:40], ACK[40:]]])
        with clock:
            s.erase(0, 1 << 20)
        self.assertFalse(s.lost)

    def test_every_sector_once_and_nothing_outside(self):
        import re
        start, count = 18923776, 103202527                     # the reporting tablet's userdata
        s, cdc, clock = opened([])
        with clock:
            s.erase(start * 512, count * 512)
        at = start
        for c in cdc.sent:
            n, first = int(re.search(r'num_partition_sectors="(\d+)"', c)[1]), int(re.search(r'start_sector="(\d+)"', c)[1])
            self.assertEqual(first, at)
            self.assertLessEqual(n, (1 << 30) // 512)
            at += n
        self.assertEqual(at, start + count)

    def test_a_pulled_cable_is_noticed_at_once(self):
        s, cdc, clock = opened([[]])
        cdc.read = lambda timeout=None: b""                    # no second of waiting: the line is gone
        with clock, self.assertRaises(session.SessionLost):
            s.erase(0, 1 << 20)
        self.assertLess(cdc.clock, 10)


class WipeCheck(unittest.TestCase):
    def test_leftovers_at_the_start_the_end_and_in_a_sample_are_found(self):
        size = 8 << 30

        class Big:
            """8 GB of zeros with one byte set."""
            def __init__(self, dirty): self.dirty = dirty
            def erase(self, off, n, progress): pass
            def read(self, off, n):
                b = bytearray(n)
                if off <= self.dirty < off + n:
                    b[self.dirty - off] = 7
                return bytes(b)
        for dirty in (5, (2 << 30) - 1, (5 << 30) + 1000, size - 1):
            w = install.Writer.__new__(install.Writer)
            w.s, w.by, w.op = Big(dirty), {"userdata": {"offset": 0, "size": size}}, 0
            w.log = types.SimpleNamespace(add=lambda **k: None)
            with self.assertRaises(install.InstallError):
                w.erase_verified("userdata")


class WindowsFiles(unittest.TestCase):
    def test_a_flush_on_windows_uses_a_handle_that_may_write(self):
        p = Path(tempfile.mkdtemp()) / "part.gz"
        p.write_bytes(b"data")
        seen, real = [], os.open
        with mock.patch.object(txlog, "_flush_dir", lambda p: None), mock.patch.object(txlog.sys, "platform", "win32"), \
                mock.patch.object(txlog.os, "open", lambda n, how, *a: (seen.append(how), real(n, how, *a))[1]):
            txlog.flush_existing(p)
        self.assertEqual(seen[0] & os.O_RDWR, os.O_RDWR)
        self.assertEqual(seen[0] & os.O_TRUNC, 0)
        self.assertEqual(p.read_bytes(), b"data")

    def test_a_file_in_use_for_a_moment_is_waited_for_on_windows_only(self):
        for platform, tries in (("win32", 3), ("linux", 1)):
            calls = []

            def busy():
                calls.append(1)
                if len(calls) < 3:
                    raise PermissionError(13, "in use")
                return "done"
            with mock.patch.object(txlog.sys, "platform", platform):
                if platform == "win32":
                    self.assertEqual(txlog.patient(busy, sleep=lambda _: None), "done")
                else:
                    self.assertRaises(PermissionError, txlog.patient, busy)
            self.assertEqual(len(calls), tries)


class Ui:
    def __init__(self): self.lines = []
    def __getattr__(self, name): return lambda *a, **k: self.lines.append(" ".join(map(str, a)))


class AfterAStop(unittest.TestCase):
    def installer(self, wrote, error):
        ui, dev = Ui(), Dev(bytearray(1024))
        job = anyfw.Install(None, ui, None, Path("."), Path("."), {}, Path("."), "", 0, 0, "test")
        job.s, job.wrote = dev, wrote
        job._run = mock.Mock(side_effect=error)
        self.assertEqual(job.run(), "")
        return dev, "\n".join(ui.lines)

    def test_a_partly_written_tablet_goes_back_to_edl_whatever_the_error(self):
        for e in (OSError(28, "full"), anyfw.Stop("x"), KeyboardInterrupt(), ValueError("bug")):
            dev, said = self.installer(True, e)
            self.assertTrue(dev.back_to_edl)
            self.assertEqual(dev.resets, 0)
            self.assertIn("Restore a backup", said)

    def test_an_untouched_tablet_restarts_whatever_the_error(self):
        for e in (OSError(9, "Bad file descriptor"), anyfw.Stop("x"), KeyboardInterrupt(), ValueError("bug")):
            dev, said = self.installer(False, e)
            self.assertEqual(dev.resets, 1)
            self.assertIn("nothing was written", said)

    def test_a_lost_connection_is_asked_once_to_go_back_to_edl(self):
        dev = Dev(bytearray(16))
        dev.lost, dev.last_reset_to_edl = True, mock.Mock(return_value=True)
        self.assertFalse(anyfw.park(dev))
        dev.last_reset_to_edl.assert_called_once()
        self.assertEqual(dev.resets, 0)


class Capture(unittest.TestCase):
    def setUp(self):
        self.disk = make_disk(PARTS)
        for lba in range(100, 3900, 3):
            self.disk[lba * SEC:lba * SEC + 4] = lba.to_bytes(4, "little")

    def test_the_saved_parts_are_the_tablet(self):
        d = takecapture.take(Dev(self.disk), Path(tempfile.mkdtemp()) / "cap", DISK_SECTORS * SEC, "t", chunk=1 << 18)
        self.assertEqual(anyfw.capmod.Capture(d).read(0, DISK_SECTORS * SEC), bytes(self.disk))
        self.assertFalse((d / takecapture.MARKER).exists())

    def test_a_full_drive_and_a_lost_connection_end_it_promptly(self):
        dev = Dev(self.disk)
        reads = dev.read

        def lost(off, n):
            if dev.ops > 8:
                raise session.SessionLost("cable")
            return reads(off, n)
        for patch, error in ((mock.patch.object(dev, "read", lost), session.SessionLost),
                             (mock.patch.object(takecapture.gzip.GzipFile, "write", mock.Mock(side_effect=OSError(28, "full"))), OSError)):
            t0, dest = time.time(), Path(tempfile.mkdtemp()) / "cap"
            with patch, self.assertRaises(error):
                takecapture.take(dev, dest, DISK_SECTORS * SEC, "t", chunk=1 << 18)
            self.assertLess(time.time() - t0, 20)
            self.assertTrue((dest / takecapture.MARKER).exists())


class OverBookedOS(unittest.TestCase):
    """A tablet that already runs BookedOS is known by everything BookedOS leaves as it was."""
    def test_only_an_exact_firmware_is_known(self):
        comp = {"retained": {"boot<s>": "b1", "abl<s>": "a1"}, "vendor": "v1", "odm": "o1", "keys": [""], "suffix": "_a",
                "panel": "p", "payload": "x"}
        digest = admit.devprofile.identity_digest(comp["retained"], "v1", "o1", ["k1", "k2"], "_a", "p", "x", "none")
        prof = {"identities": [{"suffix": "_a", "identity": digest, "name": "n"}], "avb_keys": {"vbmeta": ["k1"], "vbmeta_system": ["k2"]}}
        self.assertEqual(admit.under_bookedos(prof, comp)[2], ["k1", "k2"])
        for other in ({"retained": {"boot<s>": "PATCHED", "abl<s>": "a1"}}, {"vendor": "v2"}, {"odm": "o2"}, {"suffix": "_b"}):
            self.assertIsNone(admit.under_bookedos(prof, {**comp, **other}))


class LockState(unittest.TestCase):
    def test_only_a_known_value_is_a_lock_state(self):
        for value, want in ((0, False), (1, True), (2, None), (255, None)):
            self.assertIs(bookedos.devinfo_unlocked(b"ANDROID-BOOT!" + bytes([value]) + bytes(100)), want)


if __name__ == "__main__":
    unittest.main()
