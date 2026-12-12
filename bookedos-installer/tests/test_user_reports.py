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
    def writer(self, dev, size):
        w = install.Writer.__new__(install.Writer)
        w.s, w.by, w.op = dev, {"userdata": {"offset": 0, "size": size}}, 0
        w.log = types.SimpleNamespace(add=lambda **k: None)
        return w

    def test_leftovers_the_tablet_keeps_are_found_at_the_start_the_end_and_in_a_sample(self):
        size = 8 << 30

        class Big:
            """8 GB of zeros with one byte no erase and no write will change."""
            def __init__(self, dirty): self.dirty, self.zeroed = dirty, 0
            def erase(self, off, n, progress): pass
            def program(self, off, data): self.zeroed += len(data)
            def read(self, off, n):
                b = bytearray(n)
                if off <= self.dirty < off + n:
                    b[self.dirty - off] = 7
                return bytes(b)
        for dirty in (5, (2 << 30) - 1, (5 << 30) + 1000, size - 1):       # each where the check reads
            dev = Big(dirty)
            with self.assertRaises(install.InstallError):
                self.writer(dev, size).erase_verified("userdata")
            self.assertGreater(dev.zeroed, 0)              # zeros were tried before giving up

    def test_an_erase_that_leaves_the_data_readable_is_finished_with_zeros(self):
        """Some storage chips answer an erase and keep the old bytes readable: the install goes on by writing zeros."""
        class Keeps:
            def __init__(self): self.data = bytearray(b"somebody's books" * (1 << 16))
            def erase(self, off, n, progress): pass
            def program(self, off, data): self.data[off:off + len(data)] = data
            def read(self, off, n): return bytes(self.data[off:off + n])
        dev = Keeps()
        self.writer(dev, len(dev.data)).erase_verified("userdata")
        self.assertFalse(any(dev.data))

    def test_ones_and_zeros_may_meet_inside_one_block(self):
        """The loader erased the first part (it reads as ones) and refused the rest, which was written with zeros."""
        class Mixed:
            wrote = 0
            def erase(self, off, n, progress): pass
            def program(self, off, data): self.wrote += 1
            def read(self, off, n): return (b"\xff" * (5 << 20) + bytes(n))[:n] if off == 0 else bytes(n)
        dev = Mixed()
        self.writer(dev, 64 << 20).erase_verified("userdata")
        self.assertEqual(dev.wrote, 0)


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
        job.cleared = True          # the look for an unfinished mark found none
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
            with mock.patch.object(anyfw, "command_waiting", return_value=False):      # misc read, no command waiting
                dev, said = self.installer(False, e)
            self.assertEqual(dev.resets, 1)
            self.assertIn("nothing was written", said)

    def test_an_untouched_tablet_whose_misc_cannot_be_read_or_holds_a_command_is_not_restarted(self):
        """3.18: this pretend tablet is 1024 empty bytes, so no partition table and no misc can be read from it."""
        for waiting in (None, True):
            with mock.patch.object(anyfw, "command_waiting", return_value=waiting):
                dev, said = self.installer(False, anyfw.Stop("x"))
            self.assertEqual(dev.resets, 0)
            self.assertIn("NOT restarted", said)
            self.assertIn("nothing was written", said)

    def test_a_tablet_not_yet_cleared_is_never_restarted_whatever_the_error(self):
        """3.18, review round 12: from connecting until the look for an unfinished mark has ended with none found."""
        for e in (OSError(9, "Bad file descriptor"), anyfw.Stop("x"), KeyboardInterrupt(), ValueError("bug"), MemoryError()):
            ui, dev = Ui(), Dev(bytearray(1024))
            job = anyfw.Install(None, ui, None, Path("."), Path("."), {}, Path("."), "", 0, 0, "test")
            job.s = dev
            job._run = mock.Mock(side_effect=e)
            with mock.patch.object(anyfw, "command_waiting", return_value=False):
                self.assertEqual(job.run(), "")
            self.assertEqual(dev.resets, 0, repr(e))
            self.assertIn("NOT restarted", "\n".join(ui.lines))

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


class KnownFirmware(unittest.TestCase):
    """A tablet's firmware is known by the images Boox's update ships, each over its own length (the whole installs
    are in test_release_gate.py)."""
    REL = {"name": "n", "tag": "t", "images": {"boot": [8, "b1"], "modem": [4, "m1"]}, "logical": {"vendor": [8, "v1"], "odm": [8, "o1"]}}

    def test_every_pinned_image_must_be_there(self):
        ota = {"boot": {"8": "b1"}, "modem": {"4": "m1"}, "vendor": {"8": "v1"}, "odm": {"8": "o1"}}
        self.assertEqual(admit.match_release([self.REL], ota), ([self.REL], None))
        for image, other in (("boot", {"8": "PATCHED"}), ("modem", {"4": "x"}), ("vendor", {"8": "v2"}), ("odm", {}),
                             ("modem", {"8": "m1"})):                  # the right bytes over another length
            self.assertEqual(admit.match_release([self.REL], {**ota, image: other}), ([], (self.REL, [image])))

    def test_the_bootloader_chain_never_decides_a_match(self):
        """installer 3.19 (xevxx's report): a genuine Go 7's abl_a and abl_b differ, and an update writes the OTA's abl
        to whichever slot it targets, so on such a unit the pinned bootloader need not equal the running slot. A release that also
        pinned the bootloader as an image must still match when only the bootloader differs; the SoC verifies it, and
        BookedOS never writes it."""
        rel = {**self.REL, "images": {**self.REL["images"], "abl": [4, "a1"], "xbl": [6, "x1"]}}
        ota = {"boot": {"8": "b1"}, "modem": {"4": "m1"}, "vendor": {"8": "v1"}, "odm": {"8": "o1"}}
        # the bootloader is absent from the comparison (the real path, since it is never pinned as an image), or
        # present but different (an old schema-2 profile): either way it is ignored
        self.assertEqual(admit.match_release([rel], ota), ([rel], None))
        self.assertEqual(admit.match_release([rel], {**ota, "abl": {"4": "DIFFERENT"}, "xbl": {"6": "DIFFERENT"}}),
                         ([rel], None))
        # a non-bootloader image that differs still refuses
        self.assertEqual(admit.match_release([rel], {**ota, "boot": {"8": "DIFFERENT"}}), ([], (rel, ["boot"])))

    def test_releases_that_share_their_bytes_are_all_returned(self):
        ota = {"boot": {"8": "b1"}, "modem": {"4": "m1"}, "vendor": {"8": "v1"}, "odm": {"8": "o1"}}
        later = {**self.REL, "name": "later", "tag": "t2"}
        for order in ([self.REL, later], [later, self.REL]):
            self.assertEqual(admit.match_release(order, ota), (order, None))

    def test_a_read_that_ends_early_is_an_error_not_a_wait(self):
        with self.assertRaises(ValueError):
            admit.hashes_of(lambda off, n: b"" if off else b"x" * n, 100, (), chunk=10)

    def test_one_pass_gives_the_whole_and_each_length(self):
        import hashlib
        data = bytes(range(256)) * 40
        whole, first = admit.hashes_of(lambda off, n: data[off:off + n], len(data), (1, 4096, len(data), len(data) + 1), chunk=1000)
        self.assertEqual(whole, hashlib.sha256(data).hexdigest())
        self.assertEqual(first, {n: hashlib.sha256(data[:n]).hexdigest() for n in (1, 4096, len(data))})


class LockState(unittest.TestCase):
    # devinfo as three Go 7s reported it (installer logs, the first 20 bytes): a unit that left the factory locked,
    # the same unit after its owner unlocked it (BK-ATBVGQ, then BK-XPKVN7 which installed and started), and a unit
    # that left the factory unlocked.
    FACTORY_LOCKED = bytes.fromhex("414e44524f49442d424f4f542100000100000000")
    OWNER_UNLOCKED = bytes.fromhex("414e44524f49442d424f4f542101000100000000")
    FACTORY_UNLOCKED = bytes.fromhex("414e44524f49442d424f4f542101010100000000")

    def test_recorded_lock_states(self):
        for blob, unlocked, critical in ((self.FACTORY_LOCKED, False, False), (self.OWNER_UNLOCKED, True, False),
                                         (self.FACTORY_UNLOCKED, True, True)):
            self.assertIs(bookedos.devinfo_unlocked(blob), unlocked)
            self.assertIs(bookedos.devinfo_critical(blob), critical)
        self.assertEqual(bookedos.lock_words(self.OWNER_UNLOCKED), "unlocked yes, critical unlocked no")
        self.assertEqual(bookedos.lock_words(self.FACTORY_LOCKED), "unlocked no, critical unlocked no")

    def test_critical_alone_never_counts_as_unlocked(self):
        half = b"ANDROID-BOOT!" + bytes([0, 1, 1]) + bytes(100)
        self.assertIs(bookedos.devinfo_unlocked(half), False)
        self.assertIn("still locked", bookedos.lock_words(half))
        odd = b"ANDROID-BOOT!" + bytes([1, 9]) + bytes(100)
        self.assertIs(bookedos.devinfo_unlocked(odd), True)
        self.assertIsNone(bookedos.devinfo_critical(odd))
        self.assertEqual(bookedos.lock_words(b"nothing like it"), "not readable")
        self.assertIsNone(bookedos.devinfo_critical(b"short"))

    def test_only_a_known_value_is_a_lock_state(self):
        for value, want in ((0, False), (1, True), (2, None), (255, None)):
            self.assertIs(bookedos.devinfo_unlocked(b"ANDROID-BOOT!" + bytes([value]) + bytes(100)), want)



class APartitionBackupCannotFinishAWholeDeviceWrite(unittest.TestCase):
    """Review 2026-12-09: a whole-device write stopped halfway; the owner then restores an older backup of some
    partitions. Its last step must not restart the tablet while the unit's unfinished mark exists."""

    def test_no_restart_while_the_unit_is_marked(self):
        import anyfw
        unit = "214:777"
        with tempfile.TemporaryDirectory() as td:
            td = Path(td)
            marked, old = td / "2026-12-07_000000-go7-whole", td / "2026-11-01-system"
            marked.mkdir()
            old.mkdir()
            anyfw.mark_unfinished(marked, unit)
            said, touched = [], []

            class Edl:
                identity = {"emmc": unit}

                def __getattr__(self, name):
                    touched.append(name)
                    raise AssertionError("the device was touched: " + name)
            r = bookedos.Restore.__new__(bookedos.Restore)
            r.ui = types.SimpleNamespace(bad=said.append, info=said.append, ok=said.append, say=said.append)
            r.edl, r.root = Edl(), td
            self.assertFalse(r.restart(old))
            self.assertEqual(touched, [])
            self.assertIn("NOT restarted", " ".join(said))
            self.assertIn(marked.name, " ".join(said))


class RecoveryArgumentsAlone(unittest.TestCase):
    """Review 2026-12-09: misc with no command but with arguments for the recovery system counts as waiting for Install,
    so what Restore clears must cover it too."""

    def test_cleared_like_a_command(self):
        import devstate
        block = bytearray(4096)
        block[64:64 + 20] = b"recovery\n--wipe_data"
        block[3000] = 7
        self.assertIsNotNone(devstate.bcb_verdict(devstate.decode_misc(bytes(block) + bytes(1 << 17)), []))
        now = bookedos.clear_bcb(bytes(block))
        self.assertEqual(now[:2048], bytes(2048))
        self.assertEqual(now[3000], 7)

    def test_bytes_after_the_end_of_empty_arguments_are_nobody_s_command(self):
        """Round 4: the install check reads the text up to its first NUL. Bytes after it must not make Restore write."""
        import devstate
        block = bytearray(4096)
        block[64 + 100] = 0x41            # after the terminating NUL of an empty recovery text
        block[832 + 3] = 0x42             # the stage field
        self.assertIsNone(devstate.bcb_verdict(devstate.decode_misc(bytes(block) + bytes(1 << 17)), []))
        block[5] = 0x43                   # after the terminating NUL of an empty command
        self.assertIsNone(devstate.bcb_verdict(devstate.decode_misc(bytes(block) + bytes(1 << 17)), []))
        self.assertEqual(bookedos.clear_bcb(bytes(block)), bytes(block))


if __name__ == "__main__":
    unittest.main()
