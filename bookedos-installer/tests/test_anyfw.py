# SPDX-License-Identifier: AGPL-3.0-only
"""anyfw: the three first-start outcomes, never success by default; Recover puts the whole tablet back
from a one-connection capture, also after a system update or a stop halfway (fast, shipped)."""
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
sys.path.insert(0, str(HERE))
import anyfw  # noqa: E402
import install as I  # noqa: E402
import txlog  # noqa: E402

N = bytes(range(16))


class Ui:
    def __init__(self, answers):
        self.answers, self.lines = list(answers), []

    def say(self, s=""): self.lines.append(s)
    ok = bad = warn = info = log = say

    def ask(self, prompt, default=None):
        return self.answers.pop(0) if self.answers else ""


class Clock:
    def __init__(self): self.t = 0.0
    def __call__(self): return self.t
    def sleep(self, n): self.t += n


def run(answers, seen=({},)):
    ui, clock = Ui(answers), Clock()
    it = iter(list(seen) + [{}] * 1000)
    got = anyfw.first_start(ui, lambda: next(it), N, "2026120201", "_b", wait=30, sleep=clock.sleep, clock=clock,
                            adb_server=lambda: "running")
    return got, ui


class FirstStart(unittest.TestCase):
    def test_healthy_code_verifies(self):
        self.assertEqual(run([I.answer_code(N, "2026120201", "_b", True)], [{}, {"adb": True}])[0], "verified")

    def test_unhealthy_code_says_started(self):
        self.assertEqual(run([I.answer_code(N, "2026120201", "_b", False)])[0], "started")

    def test_unhealthy_code_with_a_reason_says_why(self):
        got, ui = run([I.answer_code(N, "2026120201", "_b", 7)])
        self.assertEqual(got, "started")
        self.assertIn("the display service (epdbridge) was not running", " ".join(str(x) for x in vars(ui).values()))

    def test_the_usb_question_is_named_and_the_adb_server_is_logged(self):
        """BK-W6QZQ3 (2026-12-28): the log could not say whether another program's adb had asked the question."""
        got, ui = run([I.answer_code(N, "2026120201", "_b", 10)], [{"adb": True}])
        self.assertEqual(got, "started")
        text = "\n".join(ui.lines)
        self.assertLess(text.index("Allow USB debugging?"), text.index("check code within"))
        self.assertIn("adb server on this computer after the restart: running", text)
        self.assertIn("adb server on this computer now: running", text)

    def test_the_adb_server_look_tells_a_listener_from_none(self):
        import socket
        import diag
        with socket.socket() as s:
            s.bind(("127.0.0.1", 0)); s.listen(1)
            port = s.getsockname()[1]
            self.assertEqual(diag.adb_server(port), "running")
        self.assertEqual(diag.adb_server(port), "not running")

    def test_no_code_is_not_observed_even_with_usb_up(self):
        self.assertEqual(run([""], [{"adb": True}])[0], "not observed")

    def test_wrong_codes_three_times(self):
        got, ui = run(["000000", "111111", "222222"])
        self.assertEqual(got, "not observed")

    def test_a_code_for_another_slot_does_not_verify(self):
        self.assertEqual(run([I.answer_code(N, "2026120201", "_a", True)])[0], "not observed")

    def test_dump_mode_is_not_observed(self):
        self.assertEqual(run(["x"], [{"dump": True}])[0], "not observed")

    def test_a_device_in_dump_mode_does_not_take_away_the_code(self):
        """Review 2026-12-09: the dump-mode sign is for the whole USB bus. Another device in that mode must not stop a
        healthy tablet's owner from typing the code it shows."""
        got, ui = run([I.answer_code(N, "2026120201", "_b", True)], [{"dump": True}])
        self.assertEqual(got, "verified")


from test_gpt_state import A_ACTIVE, A_IDLE, DISK_SECTORS, SEC, make_disk  # noqa: E402
import takecapture  # noqa: E402

PARTS = [("boot_a", 100, 199, A_IDLE), ("boot_b", 200, 299, A_ACTIVE), ("super", 300, 899, 0), ("vbmeta_b", 900, 909, 0),
         ("metadata", 910, 999, 0), ("misc", 1000, 1009, 0), ("userdata", 1010, 3900, 0)]


class Dev:
    def __init__(self, disk):
        self.data, self.ops, self.lost, self.first_mode = disk, 0, False, "sahara"
        self.disk = len(disk)
        self.unit, self.loader_sha, self.resets, self.closed, self.writes = "214:1", "ab", 0, 0, 0

    def read(self, off, n):
        self.ops += 1
        return bytes(self.data[off:off + n])

    def program(self, off, data):
        self.writes += 1
        self.data[off:off + len(data)] = data

    def reset(self, to_edl=False):
        if to_edl:
            self.back_to_edl = True
        else:
            self.resets += 1
        return True

    def close(self):
        self.closed += 1


class Edl:
    def wait(self):
        return True


class Recover(unittest.TestCase):
    def setUp(self):
        self.disk = make_disk(PARTS)
        for lba in range(100, 3900, 7):
            self.disk[lba * SEC:lba * SEC + 4] = lba.to_bytes(4, "little")
        self.folder = Path(tempfile.mkdtemp()) / "cap"
        takecapture.take(Dev(self.disk), self.folder, DISK_SECTORS * SEC, "test", chunk=1 << 19)
        self.original = bytes(self.disk)

    def recover(self, dev, word="RESTORE"):
        ui = Ui([])
        ui.progress = ui.progress_end = lambda *a: None
        ui.confirm_word = lambda w, what: w == word
        r = anyfw.Recover(None, ui, Edl(), self.folder, None, "", 0, 0, session_factory=lambda unit: dev).run()
        return r, ui

    def test_puts_the_written_partitions_back(self):
        dev = Dev(bytearray(self.disk))
        for lba in (310, 905, 950, 1001, 2000):              # super, vbmeta_b, metadata, misc, userdata changed
            dev.data[lba * SEC:lba * SEC + 8] = b"BOOKEDOS"
        ok, ui = self.recover(dev)
        self.assertTrue(ok, ui.lines)
        self.assertEqual(bytes(dev.data), self.original)
        self.assertEqual(dev.resets, 1)
        self.assertEqual(dev.writes, 5)

    def test_a_system_update_since_the_backup_is_put_back_too(self):
        """2026-12-03: a Boox update to the other slot (boot changed, the other slot active) before the restore."""
        dev = Dev(make_disk([(n, a, b, {"boot_a": A_ACTIVE, "boot_b": A_IDLE}.get(n, x)) for n, a, b, x in PARTS]))
        dev.data[150 * SEC] ^= 1
        ok, ui = self.recover(dev)
        self.assertTrue(ok, ui.lines)
        self.assertEqual(bytes(dev.data), self.original)     # the partition table's slot flags too
        self.assertEqual(dev.resets, 1)

    def test_nothing_is_written_without_the_word(self):
        dev = Dev(bytearray(self.disk))
        dev.data[310 * SEC] ^= 1
        ok, _ = self.recover(dev, word="no")
        self.assertFalse(ok)
        self.assertEqual((dev.writes, dev.resets), (0, 0))

    def test_stopped_halfway_goes_back_to_edl_and_a_second_run_finishes(self):
        dev = Dev(bytearray(self.disk))
        for lba in (310, 2000):
            dev.data[lba * SEC:lba * SEC + 8] = b"BOOKEDOS"
        real = dev.program

        def once(off, data):
            real(off, data)
            raise KeyboardInterrupt
        dev.program = once
        ok, ui = self.recover(dev)
        self.assertFalse(ok)
        self.assertTrue(dev.back_to_edl)
        self.assertEqual(dev.resets, 0)
        dev.program = real
        ok, ui = self.recover(dev)
        self.assertTrue(ok, ui.lines)
        self.assertEqual(bytes(dev.data), self.original)

    def changed(self):
        """The tablet after a Boox update to the other slot: boot_a changed, slot A active."""
        dev = Dev(make_disk([(n, a, b, {"boot_a": A_ACTIVE, "boot_b": A_IDLE}.get(n, x)) for n, a, b, x in PARTS]))
        dev.data[100 * SEC:3901 * SEC] = self.disk[100 * SEC:3901 * SEC]
        dev.data[150 * SEC] ^= 1
        return dev

    def test_a_damaged_backup_is_never_written(self):
        f = self.folder / "disk.001.img.gz"
        b = bytearray(f.read_bytes())
        b[len(b) // 2] ^= 0x10
        f.write_bytes(b)
        dev = Dev(bytearray(self.disk))
        dev.data[310 * SEC] ^= 1
        ok, ui = self.recover(dev)
        self.assertFalse(ok)
        self.assertEqual((dev.writes, dev.resets), (0, 0))
        self.assertTrue(any("damaged" in l for l in ui.lines), ui.lines)

    def test_a_restore_cut_while_writing_the_table_can_be_finished(self):
        for torn in (False, True):
            dev = self.changed()
            real = dev.program

            def cut(off, data):
                if off == 0:
                    if torn:
                        dev.data[0:2 * SEC] = data[:2 * SEC]
                    dev.lost = True
                    raise anyfw.sessmod.SessionLost("cable")
                real(off, data)
            dev.program = cut
            self.assertFalse(self.recover(dev)[0])
            self.assertEqual(dev.resets, 0)
            dev.program, dev.lost = real, False
            ok, ui = self.recover(dev)
            self.assertTrue(ok, ui.lines)
            self.assertEqual(bytes(dev.data), self.original)

    def test_a_second_run_stopped_while_comparing_does_not_start_a_half_written_tablet(self):
        dev = self.changed()
        real = dev.program

        def once(off, data):
            real(off, data)
            raise KeyboardInterrupt
        dev.program = once
        self.recover(dev)
        dev.program, dev.back_to_edl, reads = real, False, dev.read

        def stop(off, n):
            if off >= 310 * SEC:
                raise KeyboardInterrupt
            return reads(off, n)
        dev.read = stop
        self.assertFalse(self.recover(dev)[0])
        self.assertEqual((dev.back_to_edl, dev.resets), (True, 0))

    def test_any_error_leaves_the_tablet_where_restore_can_finish(self):
        dev = self.changed()
        add = txlog.Log.add
        calls = []

        def full(log, **k):
            calls.append(1)
            if len(calls) == 2:
                raise OSError(28, "No space left on device")
            return add(log, **k)
        txlog.Log.add = full
        try:
            ok, ui = self.recover(dev)
        finally:
            txlog.Log.add = add
        self.assertFalse(ok)
        self.assertTrue(dev.back_to_edl)

    def test_a_damaged_table_run_still_leaves_its_marker(self):
        """A run that starts with a damaged table, cut after a write, is remembered by the next run."""
        dev = self.changed()
        dev.data[SEC:SEC + 8] = bytes(8)                     # no primary table
        real = dev.program

        def cut(off, data):
            real(off, data)
            dev.lost = True
            raise anyfw.sessmod.SessionLost("power")
        dev.program = cut
        self.assertFalse(self.recover(dev)[0])
        self.assertTrue((self.folder / anyfw.Recover.UNFINISHED).exists())
        dev.program, dev.lost = real, False

        def dead(off, n):
            raise KeyboardInterrupt
        dev.read, real_read = dead, dev.read
        self.assertFalse(self.recover(dev)[0])
        self.assertEqual((dev.resets, dev.back_to_edl), (0, True))
        dev.read = real_read
        self.assertTrue(self.recover(dev)[0])
        self.assertEqual(bytes(dev.data), self.original)
        self.assertFalse((self.folder / anyfw.Recover.UNFINISHED).exists())

    def test_swapped_part_records_are_refused(self):
        import json
        f = self.folder / "manifest.json"
        m = json.loads(f.read_text())
        m["parts"]["1"], m["parts"]["2"] = m["parts"]["2"], m["parts"]["1"]
        f.write_text(json.dumps(m))
        dev = Dev(bytearray(self.disk))
        self.assertFalse(self.recover(dev)[0])
        self.assertEqual((dev.writes, dev.resets), (0, 0))

    def test_the_space_between_partitions_is_put_back_too(self):
        live = {"a": (1000, 500), "b": (2000, 500), "devinfo": (2500, 100)}
        seen = sorted((o, z) for _, o, z in anyfw.Recover.regions(live, 4000))
        at = 0
        for o, z in seen:
            self.assertEqual(o, at)
            at = o + z
        self.assertEqual(at, 4000)

    def test_a_damaged_table_needs_a_known_storage_size(self):
        dev = self.changed()
        dev.data[SEC:SEC + 8] = bytes(8)
        dev.disk = 0
        self.assertFalse(self.recover(dev)[0])
        self.assertEqual(dev.writes, 0)

    def test_a_partly_restored_tablet_is_never_told_to_restart(self):
        (self.folder / anyfw.Recover.UNFINISHED).write_text("x")
        ui = Ui([])
        ui.progress = ui.progress_end = lambda *a: None
        ui.confirm_word = lambda w, what: True

        def busy(unit):
            raise anyfw.Stop("already running. Hold the tablet's POWER button until it restarts")
        logged = []
        ui.log = logged.append
        self.assertFalse(anyfw.Recover(None, ui, Edl(), self.folder, None, "", 0, 0, session_factory=busy).run())
        self.assertFalse(any("until it restarts" in l for l in ui.lines), ui.lines)
        self.assertTrue(any("EDL cable" in l for l in ui.lines))


class HeldInterrupt(unittest.TestCase):
    """Ctrl+C during a read or write that fails ends the session; the loader gets nothing more."""

    def test_a_failed_command_loses_the_session_first(self):
        import os
        import signal
        S = anyfw.sessmod
        for call in (lambda s: s.read(0, 512), lambda s: s.program(0, bytes(512))):
            s = S.Session(Path("."), Path("."), "", 0, 0)

            class Loader:
                resets = 0

                def cmd_program_buffer(self, *a, **k):
                    signal.raise_signal(signal.SIGINT)
                    return False

                def cmd_reset(self, mode):
                    Loader.resets += 1
            s.fh = Loader()

            def failed_read(start, n):
                signal.raise_signal(signal.SIGINT)
            s._read_raw = failed_read
            with self.assertRaises(S.SessionLost):
                call(s)
            self.assertTrue(s.lost)
            self.assertFalse(s.reset())
            self.assertEqual(Loader.resets, 0)


if __name__ == "__main__":
    unittest.main()


class ReinstallCheckRecord(unittest.TestCase):
    """A reinstall over BookedOS finds the earlier install's check in misc; admission accepts only that, exactly."""

    def test_an_earlier_install_check_is_ours_and_nothing_else_is(self):
        import hashlib
        import devstate as D
        import install as I
        n = bytes(range(16))
        reg = bytearray(4096)
        ch = I.challenge_block(n, "2026120201", "_b")
        reg[:len(ch)] = ch
        self.assertTrue(D.install_check_record(bytes(reg)))
        code = I.answer_code(n, "2026120201", "_b", True)
        body = b"BKOSRES1" + n + I._f("2026120201", 64) + I._f("_b", 4) + b"\x01" + code.encode()
        reg[0x800:0x800 + len(body) + 32] = body + hashlib.sha256(body).digest()
        self.assertTrue(D.install_check_record(bytes(reg)))
        stray = bytearray(reg); stray[3000] = 7
        self.assertFalse(D.install_check_record(bytes(stray)))
        damaged = bytearray(reg); damaged[10] ^= 1
        self.assertFalse(D.install_check_record(bytes(damaged)))
        other = bytearray(reg); other[0x800 + 8] ^= 1   # an answer to another nonce
        self.assertFalse(D.install_check_record(bytes(other)))
        self.assertFalse(D.install_check_record(bytes(4096)))
