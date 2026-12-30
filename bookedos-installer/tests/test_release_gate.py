# SPDX-License-Identifier: AGPL-3.0-only
"""The release gate: the installer's own Install, backup, writer and Restore run from the first read to the restart
against pretend Go 7s (tests/simdev.py) that differ from one another the way real ones do. No kit goes out unless
every case here passes on Windows, Linux and macOS.

Why it exists: until installer 3.10 every release was tried on one tablet and one computer, and the tests ran each
module alone. Ten field failures in four days were all of one kind: a healthy Go 7 that was not a copy of that
tablet (another slot, storage chip, factory batch, file system, operating system). Each case below is one of those, or
the next one of its kind, and for each refusal the tablet must be untouched.

    python3 -m unittest tests.test_release_gate -v
"""
import contextlib
import hashlib
import os
import shutil
import sys
import json
import tempfile
import time
import types
import unittest
from unittest import mock
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
sys.path.insert(0, str(HERE))
import admit  # noqa: E402
import anyfw  # noqa: E402
import devprofile  # noqa: E402
import devstate  # noqa: E402
import lpmeta  # noqa: E402
import simdev as S  # noqa: E402
from test_avbverify import OLD_FP  # noqa: E402
from test_gpt_state import misc as make_misc  # noqa: E402

KID, DER = S.profile_key()
OLD_TAG = "2026-04-21_13-50_4.2-rel_0421_19324b3ea"


class Gate(unittest.TestCase):
    def setUp(self):
        self.td = Path(tempfile.mkdtemp(prefix="bookedos-gate-"))
        self.addCleanup(shutil.rmtree, self.td, ignore_errors=True)
        self.fw = S.firmware()

    def kit(self, where, disk_bytes, **kw):
        return S.kit(self.td / "image", where, disk_bytes, fw=self.fw, **kw)

    def install(self, disk, where, suffix, img=None, code=True, **session):
        """One whole run of menu item 1. Returns (outcome, screen, connection)."""
        if img is None:
            img, self.man = self.kit(where, disk.size)
        sess = S.Session(disk, **session)
        ui = S.Ui(code=lambda: S.started_code(disk, where, suffix) if code else "")
        got = anyfw.Install(S.Env(), ui, S.Edl(), img, self.td / "backups", {KID: DER}, None, "", 0, 0, "gate",
                            session_factory=S.connect(sess), confirmed=True).run()
        self.unit = sess.unit
        return got, ui, sess

    def restore(self, disk, session=None, folder=None):
        folder = folder or sorted((self.td / "backups").iterdir())[-1]
        sess = session or S.Session(disk, unit=self.unit)
        ui = S.Ui()
        ok = anyfw.Recover(S.Env(), ui, S.Edl(), folder, None, "", 0, 0, session_factory=S.connect(sess)).run()
        return ok, ui, sess

    def installs(self, disk, where, suffix, **session):
        """The tablet takes BookedOS, would start, shows the right check code, and Restore gives back every byte."""
        before = disk.copy()
        got, ui, sess = self.install(disk, where, suffix, **session)
        self.assertEqual(got, "verified", "\n".join(ui.lines[-12:]))
        self.assertEqual(S.would_start(disk, where, suffix, self.man, self.fw, before), [])
        self.assertEqual(sess.resets, 1)
        ok, rui, _ = self.restore(disk)
        self.assertTrue(ok, "\n".join(rui.lines[-8:]))
        self.assertEqual(disk.differing(before), [], "Restore did not give back the tablet as it was")
        return ui

    def refused(self, disk, where, suffix, says, img=None, **session):
        """Refused with a reason a person can act on, nothing written, the tablet restarted as it was."""
        before = disk.copy()
        got, ui, sess = self.install(disk, where, suffix, img=img, **session)
        self.assertEqual(got, "", "\n".join(ui.lines[-8:]))
        self.assertEqual(sess.writes, 0)
        self.assertTrue(disk.same(before), "a refused tablet was changed")
        self.assertEqual(sess.resets, 1, "a refused tablet was not restarted")
        text = " | ".join(ui.bads)
        for word in ([says] if isinstance(says, str) else says):
            self.assertIn(word, text)
        self.assertIn("nothing was written to the tablet", "\n".join(ui.lines))
        self.assertFalse(list((self.td / "backups").glob("*-go7-whole")), "a backup was started for a refused tablet")
        return ui


class HealthyTabletsInstall(Gate):
    """Every healthy Go 7 on a qualified Boox release, whatever else differs."""

    def test_slot_a(self):
        ui = self.installs(*S.stock("_a"), "_a")
        self.assertIn("firmware known: Onyx 4.3.1 (2026-11-13), slot A", "\n".join(ui.lines))

    def test_slot_b(self):
        self.installs(*S.stock("_b"), "_b")

    def test_another_factory_batch(self):
        """2026-12-04, a user's tablet: Boox 4.3.1, every signature good, refused because aop_a (a firmware part no
        Boox update writes) was not the maintainer's."""
        self.installs(*S.stock("_a", factory=99), "_a", unit="223:9090909090")

    def test_leftovers_after_the_end_of_an_image(self):
        """An earlier, larger image leaves bytes after the end of the current one; the update package does not say what
        they are, so they decide nothing."""
        self.installs(*S.stock("_a", tails=5), "_a")

    def test_a_genuine_bootloader_the_profile_did_not_pin(self):
        """installer 3.19 (xevxx's report, 2026-12-06): a healthy Go 7 whose running-slot abl and xbl are not the exact
        bytes this profile pins. On a real tablet abl_a and abl_b differ, and an update writes the OTA's abl to the slot
        it targets, so on such a unit the pin need not equal the running slot; until 3.19 that slot was refused for its bootloader. The
        SoC verifies the bootloader and BookedOS never writes it, so a difference there must not refuse the tablet."""
        disk, where = S.stock("_a")
        disk.write(where["abl_a"][0], S.sample(S.OTA_SIZE["abl"], 424242))     # a genuine-but-different bootloader
        disk.write(where["xbl_a"][0], S.sample(S.OTA_SIZE["xbl"], 515151))
        ui = self.installs(disk, where, "_a")
        self.assertIn("firmware known: Onyx 4.3.1 (2026-11-13), slot A", "\n".join(ui.lines))

    def test_an_unlocked_tablet_with_a_patched_bootloader(self):
        """The same owner-authorized unlock path xevxx used: a modified abl was flashed to the running slot to unlock
        the tablet. BookedOS does not write abl and cannot vouch for it, so it installs beside whatever bootloader the
        owner has; the patched abl is recorded in the log as evidence, not compared."""
        disk, where = S.stock("_b")
        patched = b"\x7fELF" + S.sample(S.OTA_SIZE["abl"] - 4, 999)            # an ELF-shaped, non-Boox bootloader
        disk.write(where["abl_b"][0], patched)
        self.installs(disk, where, "_b")

    def test_a_smaller_storage_chip(self):
        """2026-12-03, a user's tablet: a storage chip 8 MiB smaller, userdata shorter to match."""
        ref, where = S.stock("_a")
        img, self.man = self.kit(where, ref.size)
        disk, theirs = S.stock("_a", userdata=S.USERDATA - 8 * S.MIB)
        before = disk.copy()
        got, ui, _ = self.install(disk, theirs, "_a", img=img)
        self.assertEqual(got, "verified", "\n".join(ui.lines[-12:]))
        self.assertEqual(S.would_start(disk, theirs, "_a", self.man, self.fw, before), [])

    def test_a_harmless_restart_note_in_misc(self):
        disk, where = S.stock("_b")
        disk.write(where["misc"][0], b"bootonce-bootloader\0")
        before = disk.copy()
        got, ui, _ = self.install(disk, where, "_b")           # (Restore clears such a note on purpose: not compared)
        self.assertEqual(got, "verified", "\n".join(ui.lines[-12:]))
        self.assertEqual(S.would_start(disk, where, "_b", self.man, self.fw, before), [])

    def test_over_bookedos_and_back_to_boox(self):
        """A tablet that already runs BookedOS installs again; its first backup still gives Boox's system back."""
        disk, where = S.stock("_a")
        stock = disk.copy()
        got, ui, _ = self.install(disk, where, "_a")
        self.assertEqual(got, "verified", "\n".join(ui.lines[-12:]))
        first = sorted((self.td / "backups").iterdir())[-1]
        running = disk.copy()
        got, ui, _ = self.install(disk, where, "_a")
        self.assertEqual(got, "verified", "\n".join(ui.lines[-12:]))
        self.assertIn("already runs BookedOS", "\n".join(ui.lines))
        self.assertEqual(S.would_start(disk, where, "_a", self.man, self.fw, running), [])
        ok, rui, _ = self.restore(disk, folder=first)
        self.assertTrue(ok)
        self.assertEqual(disk.differing(stock), [])

    def test_restore_from_another_backup_knows_the_tablet_is_partly_written(self):
        """Review 2026-12-09: an install stopped while writing leaves its mark in ITS backup's folder. The owner picks an
        OLDER backup of the same tablet: a Restore that stops early must not restart the tablet. A Restore that
        finishes leaves the other folder's mark (as 3.17 did), and Install asks for that Restore first."""
        disk, where = S.stock("_a")
        before = disk.copy()
        first = S.Session(disk)
        older = anyfw.BackupJob(S.Env(), S.Ui(), S.Edl(), self.td / "backups", None, "", 0, 0, "gate",
                                session_factory=S.connect(first)).run()
        self.assertTrue(older and (older / "manifest.json").exists())
        self.unit = first.unit
        time.sleep(1.1)                                    # backup folders are named to the second
        got, ui, sess = self.install(disk, where, "_a", lose_after_writes=3)
        self.assertEqual((got, sess.resets), ("", 0))
        marked = [p for p in (self.td / "backups").iterdir() if (p / anyfw.Recover.UNFINISHED).exists()]
        self.assertEqual(len(marked), 1)
        self.assertNotEqual(marked[0], older)
        # Restore from the OLDER backup loses the tablet at its first reads: never a restart
        ok, rui, rs = self.restore(disk, session=S.Session(disk, unit=self.unit, lose_read=(0, 3)), folder=older)
        self.assertFalse(ok)
        self.assertEqual(rs.resets, 0, "a partly written tablet was restarted by Restore from another backup")
        # when it finishes the tablet is whole, and the stopped Install's mark STAYS (as before 3.18): being equal to an
        # older backup does not prove what that mark stands for, so Install asks for that Restore first
        ok, rui, rs = self.restore(disk, folder=older)
        self.assertTrue(ok, "\n".join(rui.lines[-8:]))
        self.assertEqual(disk.differing(before), [])
        self.assertIn(marked[0].name, "\n".join(rui.lines))
        self.assertTrue((marked[0] / anyfw.Recover.UNFINISHED).exists())
        got, ui, again = self.install(disk, where, "_a")
        self.assertEqual((got, again.writes, again.resets), ("", 0, 0))
        ok, rui, rs = self.restore(disk, folder=marked[0])
        self.assertTrue(ok, "\n".join(rui.lines[-8:]))
        self.assertFalse([p for p in (self.td / "backups").iterdir() if (p / anyfw.Recover.UNFINISHED).exists()])
        got, ui, _ = self.install(disk, where, "_a")
        self.assertEqual(got, "verified", "\n".join(ui.lines[-8:]))

    def test_back_up_alone_changes_nothing(self):
        disk, where = S.stock("_a")
        before = disk.copy()
        sess = S.Session(disk)
        dest = anyfw.BackupJob(S.Env(), S.Ui(), S.Edl(), self.td / "backups", None, "", 0, 0, "gate",
                               session_factory=S.connect(sess)).run()
        self.assertTrue(dest and (dest / "manifest.json").exists())
        self.assertEqual(sess.writes, 0)
        self.assertTrue(disk.same(before))


class EveryStorageChipWipes(Gate):
    """The wipe, on chips that answer it differently. 2026-12-04, a user's install stopped at the wipe after an 82
    minute backup; a wipe must end in a wiped tablet or go on by writing zeros, never stop a written tablet."""

    def big(self):
        return S.stock("_a", userdata=1100 * S.MIB)        # crosses one of the storage's erase pieces

    def test_erased_to_zeros(self):
        self.installs(*S.stock("_a"), "_a", erase="zeros")

    def test_the_loader_refuses_to_erase(self):
        self.installs(*S.stock("_a"), "_a", erase="refused")

    def test_one_piece_erased_then_refused(self):
        """Ones up to a point, zeros from there on, meeting inside one block of the read-back."""
        disk, where = self.big()
        uo, uz = where["userdata"]
        self.assertNotEqual(uo // (1 << 30), (uo + uz - 1) // (1 << 30))
        self.installs(disk, where, "_a", erase="first-then-refused")

    def test_the_loader_says_yes_and_erases_nothing(self):
        self.installs(*S.stock("_a"), "_a", erase="ignored")

    def test_no_answer_leaves_a_tablet_restore_can_finish(self):
        disk, where = S.stock("_a")
        before = disk.copy()
        got, ui, sess = self.install(disk, where, "_a", erase="silent")
        self.assertEqual(got, "")
        self.assertEqual(sess.resets, 0, "a partly written tablet was restarted")
        self.assertIn("partly written", " ".join(ui.bads))
        ok, rui, _ = self.restore(disk)
        self.assertTrue(ok, "\n".join(rui.lines[-8:]))
        self.assertEqual(disk.differing(before), [])


class TheTabletsOwnChecksum(Gate):
    def test_whatever_the_loader_does_with_it_every_byte_comes_back(self):
        """Install and Restore with a loader whose checksum is refused, wrong, or stops: the same result as with one
        that works (every other test here)."""
        for mode in ("refused", "wrong", "refused-later"):
            with self.subTest(checksum=mode):
                shutil.rmtree(self.td / "backups", ignore_errors=True)
                disk, where = S.stock("_b")
                before = disk.copy()
                got, ui, _ = self.install(disk, where, "_b", digest=mode)
                self.assertEqual(got, "verified", "\n".join(ui.lines[-12:]))
                ok, rui, _ = self.restore(disk, session=S.Session(disk, unit=self.unit, digest=mode))
                self.assertTrue(ok, "\n".join(rui.lines[-8:]))
                self.assertEqual(disk.differing(before), [])

    def test_a_loader_that_goes_silent_leaves_the_tablet_untouched(self):
        disk, where = S.stock("_b")
        before = disk.copy()
        got, ui, sess = self.install(disk, where, "_b", digest="silent")
        self.assertEqual((got, sess.writes, sess.resets), ("", 0, 0))
        self.assertTrue(disk.same(before))
        self.assertIn("then start again", "\n".join(ui.lines))


class ALostConnection(Gate):
    def test_a_tablet_that_leaves_during_the_backup_is_untouched_and_gets_told_what_to_do(self):
        """2026-12-16, a user's tablet left USB 18 minutes in: the screen named a sector and said no more."""
        disk, where = S.stock("_b")
        before = disk.copy()

        def part(session, *a, **kw):
            session.lost = True
            raise anyfw.sessmod.SessionLost("reading 32768 sectors at sector 4653056 failed")

        with mock.patch.object(anyfw.takecapture, "_read_part", part):
            got, ui, sess = self.install(disk, where, "_b")
        text = "\n".join(ui.lines)
        self.assertEqual((got, sess.writes, sess.resets), ("", 0, 0))
        self.assertTrue(disk.same(before))
        self.assertIn("nothing was written to the tablet", text)
        self.assertIn("another USB port", text)
        self.assertIn("then start again", text)

    def lost(self, **session):
        shutil.rmtree(self.td / "backups", ignore_errors=True)
        disk, where = S.stock("_b")
        before = disk.copy()
        got, ui, sess = self.install(disk, where, "_b", **session)
        self.assertEqual(got, "")
        self.assertEqual(sess.resets, 0, "a partly written tablet was restarted")
        self.assertIn("partly written", " ".join(ui.bads))
        ok, rui, _ = self.restore(disk)
        self.assertTrue(ok, "\n".join(rui.lines[-8:]))
        self.assertEqual(disk.differing(before), [])

    def test_at_any_write_the_backup_puts_everything_back(self):
        for at in (0, 1, 3, 9):
            with self.subTest(write=at):
                self.lost(lose_after_writes=at)

    def test_a_write_that_landed_and_whose_answer_was_lost(self):
        for at in (0, 4):
            with self.subTest(write=at):
                self.lost(lose_after_writes=at, landed=True)

    def test_while_zeros_are_written_in_place_of_an_erase(self):
        disk, where = S.stock("_b")
        got, _, sess = self.install(disk, where, "_b", erase="refused")
        self.assertEqual(got, "verified")
        zeros = -(-where["userdata"][1] // (16 << 20))            # the writes that stood in for the erase, then misc
        self.assertGreaterEqual(zeros, 2)
        self.lost(erase="refused", lose_after_writes=sess.writes - 1 - zeros + 1)

    def test_the_tablet_leaves_usb_in_the_final_check_and_again_during_restore(self):
        """2026-12-05, a user's tablet: written, wiped, then gone from USB while the final check was reading; gone again
        a minute into Restore. It must never be restarted, by any menu choice, until a Restore has finished."""
        disk, where = S.stock("_b")
        got, _, clean = self.install(disk, where, "_b")
        self.assertEqual(got, "verified")
        shutil.rmtree(self.td / "backups", ignore_errors=True)

        disk, where = S.stock("_b")
        before = disk.copy()
        got, ui, sess = self.install(disk, where, "_b", lose_read=(clean.writes, 5))
        self.assertEqual(got, "")
        self.assertEqual(sess.writes, clean.writes, "the final check was not reached")
        self.assertEqual(sess.resets, 0, "a partly written tablet was restarted")
        text = "\n".join(ui.lines)
        self.assertIn("partly written", text)
        self.assertIn("What to do now", text)
        self.assertIn("another USB port", text)

        # Install chosen again: no write, no restart, sent to Restore
        got, ui, again = self.install(disk, where, "_b")
        self.assertEqual((got, again.writes, again.resets), ("", 0, 0), "\n".join(ui.lines[-8:]))
        self.assertIn("partly written", " ".join(ui.bads))
        self.assertGreaterEqual(again.to_edl + again.closed, 1)
        # Back up chosen: the same
        bsess = S.Session(disk, unit=self.unit)
        bui = S.Ui()
        dest = anyfw.BackupJob(S.Env(), bui, S.Edl(), self.td / "backups", None, "", 0, 0, "gate",
                               session_factory=S.connect(bsess)).run()
        self.assertIsNone(dest)
        self.assertEqual((bsess.writes, bsess.resets), (0, 0))
        self.assertIn("partly written", " ".join(bui.bads))

        # Restore loses the tablet while comparing, then again after its first write: never a restart
        folder = sorted(p for p in (self.td / "backups").iterdir() if (p / "manifest.json").exists())[0]
        for lose in ((0, 3), (1, 2)):
            ok, rui, rs = self.restore(disk, session=S.Session(disk, unit=self.unit, lose_read=lose), folder=folder)
            self.assertFalse(ok)
            self.assertEqual(rs.resets, 0, "a partly restored tablet was restarted")
            self.assertIn("What to do now", "\n".join(rui.lines))
        ok, rui, rs = self.restore(disk, folder=folder)
        self.assertTrue(ok, "\n".join(rui.lines[-8:]))
        self.assertEqual(rs.resets, 1)
        self.assertEqual(disk.differing(before), [])
        # and now it installs like any other tablet
        got, ui, _ = self.install(disk, where, "_b")
        self.assertEqual(got, "verified", "\n".join(ui.lines[-12:]))

    def test_one_unanswered_read_in_the_final_check_is_checked_again_on_a_new_connection(self):
        """2026-12-06, five tablets: one read in the final check got no answer while the loader was still there (it took
        a restart command seconds later). The check runs again on a new connection, nothing more is written, and the
        install ends verified."""
        disk, where = S.stock("_b")
        got, _, clean = self.install(disk, where, "_b")
        self.assertEqual(got, "verified")
        shutil.rmtree(self.td / "backups", ignore_errors=True)

        class Back(S.Env):
            """The tablet is back in EDL mode after the lost read; once restarted it is on USB as BookedOS."""
            def usb_probe(self):
                return {"adb": True} if self.second.resets else {"edl": True}

        for again_lost in (False, True):
            with self.subTest(second_connection_lost=again_lost):
                shutil.rmtree(self.td / "backups", ignore_errors=True)
                disk, where = S.stock("_b")
                before = disk.copy()
                img, self.man = self.kit(where, disk.size)
                first = S.Session(disk, lose_read=(clean.writes, 5))
                second = S.Session(disk, unit=first.unit, lose_read=(0, 3) if again_lost else None)
                opened = []

                def factory(unit=""):
                    opened.append(unit)
                    return first if len(opened) == 1 else second
                ui = S.Ui(code=lambda: S.started_code(disk, where, "_b"))
                env = Back()
                env.second = second
                got = anyfw.Install(env, ui, S.Edl(), img, self.td / "backups", {KID: DER}, None, "", 0, 0, "gate",
                                    session_factory=factory, confirmed=True).run()
                text = "\n".join(ui.lines)
                self.assertEqual(opened, ["", first.unit], "the new connection must be to the same tablet")
                self.assertEqual((first.writes, second.writes), (clean.writes, 0), "the check wrote something")
                self.assertEqual(first.resets, 0)
                self.assertIn("reconnecting to run the check again", text)
                if again_lost:
                    self.assertEqual((got, second.resets), ("", 0), text)
                    self.assertIn("every write was read back, but the final check did not finish", text)
                    self.assertIn("partly written", text)
                    self.unit = first.unit
                    ok, rui, _ = self.restore(disk)
                    self.assertTrue(ok, "\n".join(rui.lines[-8:]))
                    self.assertEqual(disk.differing(before), [])
                else:
                    self.assertEqual((got, second.resets), ("verified", 1), text)
                    self.assertEqual(S.would_start(disk, where, "_b", self.man, self.fw, before), [])
                    self.assertFalse(list((self.td / "backups").rglob(anyfw.Recover.UNFINISHED)))

    def test_a_difference_found_by_the_final_check_is_never_checked_again(self):
        disk, where = S.stock("_b")
        img, self.man = self.kit(where, disk.size)
        sess = S.Session(disk)
        real = sess.read
        state = {"n": 0}

        def read(off, n):
            data = real(off, n)
            if sess.writes and off == where["boot_b"][0] and not state["n"]:
                state["n"] += 1
                return bytes([data[0] ^ 1]) + data[1:]
            return data
        sess.read = read
        opened = []

        def factory(unit=""):
            opened.append(unit)
            return sess
        ui = S.Ui()
        got = anyfw.Install(S.Env(), ui, S.Edl(), img, self.td / "backups", {KID: DER}, None, "", 0, 0, "gate",
                            session_factory=factory, confirmed=True).run()
        self.assertEqual((got, len(opened), sess.resets), ("", 1, 0), "\n".join(ui.lines[-8:]))
        self.assertIn("partly written", " ".join(ui.bads))

    def test_restore_whose_only_write_clears_a_waiting_command_is_never_restarted_halfway(self):
        """A tablet that already equals its backup, the backup holding a command for the recovery system: clearing it
        is Restore's one write. Lost, it must leave a tablet Restore finishes, not one restarted into that command."""
        disk, where = S.stock("_a")
        disk.write(where["misc"][0], b"boot-recovery\0")
        sess = S.Session(disk)
        dest = anyfw.BackupJob(S.Env(), S.Ui(), S.Edl(), self.td / "backups", None, "", 0, 0, "gate",
                               session_factory=S.connect(sess)).run()
        self.assertTrue(dest)
        self.unit = sess.unit
        for kw in ({"lose_after_writes": 0}, {"lose_after_writes": 0, "landed": True}):
            ok, ui, rs = self.restore(disk, session=S.Session(disk, unit=self.unit, **kw), folder=dest)
            self.assertFalse(ok, kw)
            self.assertEqual(rs.resets, 0, "restarted with the recovery command possibly still in place")
            self.assertTrue((dest / anyfw.Recover.UNFINISHED).exists())
        ok, ui, rs = self.restore(disk, folder=dest)
        self.assertTrue(ok, "\n".join(ui.lines[-8:]))
        self.assertEqual(rs.resets, 1)
        self.assertFalse(any(disk.read(where["misc"][0], 2048)))
        self.assertFalse((dest / anyfw.Recover.UNFINISHED).exists())

    def test_restore_refuses_another_tablet(self):
        """The backup of one tablet is never written onto another."""
        disk, where = S.stock("_a")
        got, _, _ = self.install(disk, where, "_a")
        self.assertEqual(got, "verified")
        other, _ = S.stock("_a", factory=31)
        before = other.copy()
        ok, ui, sess = self.restore(other, session=S.Session(other, unit="214:1111111111"))
        self.assertFalse(ok)
        self.assertEqual(sess.writes, 0)
        self.assertTrue(other.same(before))


class OnlyWhatIsSafeIsWritten(Gate):
    """What must still be refused, each with zero writes and its own reason."""

    def flip(self, disk, off):
        disk.write(off, bytes([disk.read(off, 1)[0] ^ 1]))

    def test_a_changed_kernel(self):
        disk, where = S.stock("_a")
        self.flip(disk, where["boot_a"][0] + 1000)
        self.refused(disk, where, "_a", "boot_a does not match Boox's signature")

    def test_a_changed_bootloader_does_not_refuse(self):
        """installer 3.19: abl is in the update package but under no signature this installer can check, it is slot- and
        unit-specific, and BookedOS never writes it. A change inside its image no longer refuses the tablet; the SoC's
        own secure boot is what vouches for the bootloader. Its hash is kept as evidence, not as a gate."""
        disk, where = S.stock("_a")
        self.flip(disk, where["abl_a"][0] + S.OTA_SIZE["abl"] - 1)
        got, ui, _ = self.install(disk, where, "_a")
        self.assertEqual(got, "verified", "\n".join(ui.lines[-12:]))

    def test_the_byte_after_the_bootloader_image_decides_nothing(self):
        disk, where = S.stock("_a")
        self.flip(disk, where["abl_a"][0] + S.OTA_SIZE["abl"])
        img, man = self.kit(where, disk.size)
        prof = devprofile.load((img / "go7-profile.json").read_bytes(), {KID: DER})
        self.assertTrue(admit.run(disk.read, disk.size, prof, man["payload_id"]).admitted)

    def test_a_changed_vendor(self):
        disk, where = S.stock("_a")
        rep = lpmeta.parse_and_validate(disk.read(where["super"][0], S.MIB), super_size=where["super"][1])
        off = lpmeta.extents_of(rep, 0, "vendor_a")[0][0]
        self.flip(disk, where["super"][0] + off + 4096)
        self.refused(disk, where, "_a", "vendor_a does not match Boox's signature")

    def test_another_boox_release_says_which(self):
        old = S.firmware(seed=3, fp=OLD_FP, fp_sys=S.OLD_FP_SYS)
        disk, where = S.stock("_a", fw=old)
        img, _ = self.kit(where, disk.size)
        self.refused(disk, where, "_a", [OLD_TAG, "this installer is for Onyx 4.3.1 (2026-11-13)"], img=img)

    def test_a_slot_the_release_was_not_proven_on(self):
        disk, where = S.stock("_a")
        img, _ = self.kit(where, disk.size, suffixes=("_b",))
        self.refused(disk, where, "_a", "not been qualified for slot A", img=img)

    def test_a_locked_bootloader(self):
        self.refused(*S.stock("_a", unlocked=0), "_a", "bootloader is locked")

    def test_a_locked_bootloader_is_told_what_install_does_not_do_and_how_to_unlock(self):
        # Install itself never unlocks and changes nothing on a locked tablet; since installer 3.23 it points the owner
        # at the advanced "Unlock the bootloader" menu step rather than saying it cannot be done here.
        ui = self.refused(*S.stock("_a", unlocked=0), "_a", "bootloader is locked")
        lines = "\n".join(ui.lines)
        self.assertIn("BookedOS did not change anything", lines)
        self.assertIn("'Unlock the bootloader'", lines)

    def test_an_unlock_without_the_critical_flag_installs(self):
        """A user's Go 7 (2026-12-09): devinfo 01 00 after its owner's unlock; the install ran and BookedOS started."""
        disk, where = S.stock("_a")
        disk.write(where["devinfo"][0], b"ANDROID-BOOT!" + bytes([1, 0, 1]))
        got, ui, _ = self.install(disk, where, "_a")
        self.assertEqual(got, "verified")
        self.assertIn("unlocked yes, critical unlocked no", "\n".join(ui.lines))

    def test_a_half_done_unlock_is_locked(self):
        disk, where = S.stock("_a")
        disk.write(where["devinfo"][0], b"ANDROID-BOOT!" + bytes([0, 1, 1]))
        ui = self.refused(disk, where, "_a", "bootloader is locked")
        self.assertIn("still locked", "\n".join(ui.lines))

    def test_a_bootloader_that_is_not_boox_s_installs_and_is_recorded_as_evidence(self):
        """installer 3.19 (xevxx's report): a bootloader that was changed to unlock the tablet. BookedOS does not write
        the bootloader and cannot vouch for it (the SoC does), so it is admitted on either slot's copy that runs, and
        the bootloader's hash goes into the firmware-identity log as evidence rather than being used to refuse."""
        import hashlib
        for suffix in ("_a", "_b"):                                # admission only (no backup is made), both slots
            with self.subTest(suffix):
                disk, where = S.stock(suffix)
                self.flip(disk, where["abl" + suffix][0] + 64)
                img, man = self.kit(where, disk.size)
                prof = devprofile.load((img / "go7-profile.json").read_bytes(), {KID: DER})
                a = admit.run(disk.read, disk.size, prof, man["payload_id"])
                self.assertTrue(a.admitted, "; ".join(a.refusals))
                # the evidence is the real whole-partition SHA-256 of the running slot's bootloader, not a stale or
                # opposite-slot value: compare against an independent hash of the actual bytes
                o, z = where["abl" + suffix]
                want = hashlib.sha256(disk.read(o, z)).hexdigest()
                self.assertEqual(a.components["retained"]["abl<s>"], want)
                self.assertEqual(a.hashes["abl" + suffix], want)
                self.assertNotIn("xbl_a" if suffix == "_b" else "xbl_b", a.components["retained"])  # only the active slot
        # a bootloader byte that reads differently live and in the backup must still be caught before any write: the
        # whole-partition hash is what the install compares (anyfw: b.hashes != a.hashes), so it changes with abl
        disk, where = S.stock("_a")
        img, man = self.kit(where, disk.size)
        prof = devprofile.load((img / "go7-profile.json").read_bytes(), {KID: DER})
        before = admit.run(disk.read, disk.size, prof, man["payload_id"]).hashes["abl_a"]
        self.flip(disk, where["abl_a"][0] + 64)
        after = admit.run(disk.read, disk.size, prof, man["payload_id"]).hashes["abl_a"]
        self.assertNotEqual(before, after)
        # and a whole install goes through with a changed bootloader
        disk, where = S.stock("_a")
        self.flip(disk, where["abl_a"][0] + 64)
        self.installs(disk, where, "_a")

    def test_the_other_slot_s_bootloader_decides_nothing(self):
        """The slot that is not running often holds an older release (the report's two slots differed): not a refusal."""
        disk, where = S.stock("_a")
        self.flip(disk, where["abl_b"][0] + 64)
        got, _, _ = self.install(disk, where, "_a")
        self.assertEqual(got, "verified")

    def test_bytes_after_the_bootloader_image_decide_nothing(self):
        """The partition is 1 MiB and the image shorter: what lies after the image's end is not compared."""
        disk, where = S.stock("_a")
        off, size = where["abl_a"][0], where["abl_a"][1]
        self.flip(disk, off + size - 16)
        got, _, _ = self.install(disk, where, "_a")
        self.assertEqual(got, "verified")

    def test_an_unreadable_lock_state_is_not_called_locked(self):
        ui = self.refused(*S.stock("_a", unlocked=7), "_a", "lock state could not be read")
        self.assertNotIn("is locked", " ".join(ui.bads))

    def test_a_waiting_update_is_named_as_the_reason(self):
        """Until 3.10 every stop at this point ended with "firmware is not one this installer knows"."""
        disk, where = S.stock("_a")
        disk.write(where["misc"][0], make_misc(vab=bytes.fromhex("02b00a74560101")))
        ui = self.refused(disk, where, "_a", "update")
        self.assertNotIn("not one this installer knows", " ".join(ui.bads))
        self.assertNotIn("has not been qualified", ui.bads[-1])

    def test_a_pending_recovery_command_is_refused_and_not_restarted_into(self):
        """A restart would run the waiting command (a factory reset, say): refused, untouched, and left for the owner."""
        disk, where = S.stock("_a")
        disk.write(where["misc"][0], b"boot-recovery\0")
        before = disk.copy()
        got, ui, sess = self.install(disk, where, "_a")
        self.assertEqual(got, "")
        self.assertEqual((sess.writes, sess.resets), (0, 0))
        self.assertTrue(disk.same(before))
        self.assertIn("recovery", " | ".join(ui.bads))
        text = "\n".join(ui.lines)
        self.assertIn("NOT restarted", text)
        self.assertIn("nothing was written to the tablet", text)

    def test_a_locked_tablet_with_a_recovery_command_waiting_is_not_restarted(self):
        disk, where = S.stock("_a", unlocked=0)
        disk.write(where["misc"][0], b"boot-recovery\0")
        got, ui, sess = self.install(disk, where, "_a")
        self.assertEqual((got, sess.writes, sess.resets), ("", 0, 0), "\n".join(ui.lines[-6:]))
        self.assertIn("NOT restarted", "\n".join(ui.lines))

    def test_back_up_with_a_recovery_command_waiting_does_not_restart(self):
        disk, where = S.stock("_a")
        disk.write(where["misc"][0], b"boot-recovery\0")
        sess, ui = S.Session(disk), S.Ui()
        dest = anyfw.BackupJob(S.Env(), ui, S.Edl(), self.td / "backups", None, "", 0, 0, "gate",
                               session_factory=S.connect(sess)).run()
        self.assertTrue(dest and (dest / "manifest.json").exists())
        self.assertEqual((sess.writes, sess.resets), (0, 0))
        self.assertIn("NOT restarted", "\n".join(ui.lines))

    def test_the_harmless_note_in_misc_still_installs_and_restarts(self):
        disk, where = S.stock("_a")
        disk.write(where["misc"][0], b"bootonce-bootloader\0")
        sess, ui = S.Session(disk), S.Ui()
        dest = anyfw.BackupJob(S.Env(), ui, S.Edl(), self.td / "backups", None, "", 0, 0, "gate",
                               session_factory=S.connect(sess)).run()
        self.assertTrue(dest)
        self.assertEqual(sess.resets, 1)

    def test_misc_that_changes_after_the_backup_stops_before_any_write(self):
        """Both checks saw a clean misc; the read the new misc is built from shows a recovery command."""
        disk, where = S.stock("_a")
        off = where["misc"][0]

        root = self.td / "backups"

        class Late(S.Session):
            seen = 0

            def read(self, o, n):
                data = super().read(o, n)
                if o == off and root.is_dir() and any((p / "manifest.json").exists() for p in root.iterdir()):
                    Late.seen += 1          # the backup is complete: this is the read the new misc is built from
                    data = b"boot-recovery\0" + data[14:]
                return data
        img, self.man = self.kit(where, disk.size)
        sess, ui = Late(disk), S.Ui(code=lambda: "")
        got = anyfw.Install(S.Env(), ui, S.Edl(), img, self.td / "backups", {KID: DER}, None, "", 0, 0, "gate",
                            session_factory=S.connect(sess), confirmed=True).run()
        self.assertEqual((got, sess.writes), ("", 0), "\n".join(ui.lines[-8:]))
        self.assertGreaterEqual(Late.seen, 1, "the late read never happened: the test proves nothing")

    def test_a_mark_whose_backup_cannot_be_read_still_keeps_the_tablet_from_starting(self):
        disk, where = S.stock("_a")
        got, ui, sess = self.install(disk, where, "_a", lose_after_writes=3)
        self.assertEqual(got, "")
        marked = [p for p in (self.td / "backups").iterdir() if (p / anyfw.Recover.UNFINISHED).exists()][0]
        self.assertIn(b"unit: ", (marked / anyfw.Recover.UNFINISHED).read_bytes())
        (marked / "manifest.json").write_text("{ not json")
        self.assertEqual(anyfw.outstanding(self.td / "backups", self.unit), marked)
        (marked / anyfw.Recover.UNFINISHED).write_bytes(anyfw.Recover.NOTE)     # an older kit's mark: no unit line
        self.assertEqual(anyfw.outstanding(self.td / "backups", self.unit), marked)
        got, ui, again = self.install(disk, where, "_a")
        self.assertEqual((got, again.writes, again.resets), ("", 0, 0))

    def test_restore_from_a_backup_on_another_drive_knows_the_kit_s_mark(self):
        import shutil as sh
        disk, where = S.stock("_a")
        before = disk.copy()
        first = S.Session(disk)
        older = anyfw.BackupJob(S.Env(), S.Ui(), S.Edl(), self.td / "backups", None, "", 0, 0, "gate",
                                session_factory=S.connect(first)).run()
        self.unit = first.unit
        away = self.td / "elsewhere" / older.name
        away.parent.mkdir()
        sh.move(str(older), str(away))
        got, ui, sess = self.install(disk, where, "_a", lose_after_writes=3)
        self.assertEqual(got, "")

        def restore(session):
            ui = S.Ui()
            return anyfw.Recover(S.Env(), ui, S.Edl(), away, None, "", 0, 0, session_factory=S.connect(session),
                                 roots=[self.td / "backups"]).run(), ui
        rs = S.Session(disk, unit=self.unit, lose_read=(0, 3))
        ok, _ = restore(rs)
        self.assertFalse(ok)
        self.assertEqual(rs.resets, 0)
        ok, rui = restore(S.Session(disk, unit=self.unit))
        self.assertTrue(ok, "\n".join(rui.lines[-8:]))
        self.assertEqual(disk.differing(before), [])
        self.assertIsNotNone(anyfw.outstanding(self.td / "backups", self.unit), "the stopped Install's mark was removed")

    def test_another_tablet_s_restore_never_removes_a_mark_it_cannot_place(self):
        """Round 3: tablet A is partly written, its mark is an older kit's (no unit line) and its manifest unreadable.
        Tablet B's finished Restore must leave that mark, and A must still not be restarted."""
        disk_a, where = S.stock("_a")
        got, ui, sess = self.install(disk_a, where, "_a", lose_after_writes=3)
        unit_a = self.unit
        marked = [p for p in (self.td / "backups").iterdir() if (p / anyfw.Recover.UNFINISHED).exists()][0]
        (marked / anyfw.Recover.UNFINISHED).write_bytes(anyfw.Recover.NOTE)
        for shape in ("{ not json", "null", "{}", '{"device_id": 5}', '{"device_id": {"emmc": 7}}', '{"device_id": {"emmc": ""}}'):
            (marked / "manifest.json").write_text(shape)
            self.assertEqual(anyfw.outstanding(self.td / "backups", unit_a), marked, shape)
            self.assertIsNone(anyfw.outstanding(self.td / "backups", unit_a, sure=True), shape)
        time.sleep(1.1)
        disk_b, where_b = S.stock("_a", factory=9)
        sb = S.Session(disk_b, unit="214:9999")
        dest = anyfw.BackupJob(S.Env(), S.Ui(), S.Edl(), self.td / "backups", None, "", 0, 0, "gate",
                               session_factory=S.connect(sb)).run()
        self.assertIsNone(dest, "tablet B was backed up and restarted although a mark could be its own")
        self.assertEqual(sb.resets, 0)
        # B's own backup, made elsewhere, restores: the unplaced mark in the kit stays
        other = self.td / "b" / "backups"
        sb = S.Session(disk_b, unit="214:9999")
        dest = anyfw.BackupJob(S.Env(), S.Ui(), S.Edl(), other, None, "", 0, 0, "gate", session_factory=S.connect(sb)).run()
        self.assertTrue(dest)
        rb = S.Session(disk_b, unit="214:9999")
        ok = anyfw.Recover(S.Env(), S.Ui(), S.Edl(), dest, None, "", 0, 0, session_factory=S.connect(rb),
                           roots=[self.td / "backups"]).run()
        self.assertTrue((marked / anyfw.Recover.UNFINISHED).exists(), "another tablet's warning was deleted")
        back = S.Session(disk_a, unit=unit_a)
        self.assertIsNone(anyfw.BackupJob(S.Env(), S.Ui(), S.Edl(), self.td / "backups", None, "", 0, 0, "gate",
                                          session_factory=S.connect(back)).run())
        self.assertEqual(back.resets, 0)

    def test_a_recovery_command_seen_only_on_the_first_read_still_refuses(self):
        """Round 5: misc shows a command when the tablet connects and never again. Nothing is written or restarted."""
        disk, where = S.stock("_a")
        off = where["misc"][0]

        class Once(S.Session):
            seen = 0

            def read(self, o, n):
                data = super().read(o, n)
                if o == off:
                    Once.seen += 1
                    if Once.seen == 1:
                        data = b"boot-recovery\0" + data[14:]
                return data
        img, self.man = self.kit(where, disk.size)
        sess, ui = Once(disk), S.Ui(code=lambda: "")
        got = anyfw.Install(S.Env(), ui, S.Edl(), img, self.td / "backups", {KID: DER}, None, "", 0, 0, "gate",
                            session_factory=S.connect(sess), confirmed=True).run()
        self.assertEqual((got, sess.writes, sess.erases, sess.resets), ("", 0, 0, 0), "\n".join(ui.lines[-8:]))
        self.assertGreaterEqual(Once.seen, 2)

    def test_a_mark_and_a_manifest_that_name_different_tablets_hold_both(self):
        disk, where = S.stock("_a")
        got, ui, sess = self.install(disk, where, "_a", lose_after_writes=3)
        marked = [p for p in (self.td / "backups").iterdir() if (p / anyfw.Recover.UNFINISHED).exists()][0]
        (marked / anyfw.Recover.UNFINISHED).write_bytes(anyfw.Recover.NOTE + b"unit: 214:OTHER\n")
        self.assertEqual(anyfw.outstanding(self.td / "backups", self.unit), marked)       # by the manifest, as in 3.17
        self.assertEqual(anyfw.outstanding(self.td / "backups", "214:OTHER"), marked)     # by the mark's own line
        self.assertIsNone(anyfw.outstanding(self.td / "backups", "214:THIRD"))

    def test_a_mark_that_may_not_be_looked_at_raises_instead_of_vanishing(self):
        import os
        import sys
        if sys.platform == "win32" or getattr(os, "geteuid", lambda: 0)() == 0:
            self.skipTest("needs a folder this user may not search")
        root = self.td / "locked-backups"
        child = root / "2026-12-01_000000-go7-whole"
        child.mkdir(parents=True)
        (child / anyfw.Recover.UNFINISHED).write_bytes(anyfw.Recover.NOTE)
        child.chmod(0)
        try:
            with self.assertRaises(OSError):
                anyfw.outstanding(root, "214:1")
        finally:
            child.chmod(0o700)

    def test_a_backups_folder_that_cannot_be_listed_holds_the_tablet(self):
        disk, where = S.stock("_a")
        from unittest import mock
        for failure in (PermissionError(13, "denied"), MemoryError(), KeyboardInterrupt(), ValueError("bug")):
            with mock.patch.object(anyfw, "outstanding", side_effect=failure):
                got, ui, sess = self.install(disk, where, "_a")
                self.assertEqual((got, sess.writes, sess.resets), ("", 0, 0), repr(failure) + "\n".join(ui.lines[-6:]))
                self.assertIn("NOT restarted", "\n".join(ui.lines), repr(failure))
                bs = S.Session(disk)
                bui = S.Ui()
                self.assertIsNone(anyfw.BackupJob(S.Env(), bui, S.Edl(), self.td / "backups", None, "", 0, 0, "gate",
                                                  session_factory=S.connect(bs)).run(), repr(failure))
                self.assertEqual(bs.resets, 0, repr(failure))
                self.assertIn("could not be read", " | ".join(bui.bads), repr(failure))

    def test_two_marked_folders_whose_names_differ_only_in_case_are_both_looked_at(self):
        """Round 10: on Windows two paths that differ in letter case compare equal, and a folder can still hold both."""
        import pathlib
        from unittest import mock
        root = self.td / "cased"
        made = []
        for name, unit in (("Capture", "214:A"), ("capture2", "214:B")):
            d = root / name
            d.mkdir(parents=True)
            (d / "manifest.json").write_text(json.dumps({"device_id": {"emmc": unit}, "created_utc": "2026-12-01"}))
            (d / anyfw.Recover.UNFINISHED).write_bytes(anyfw.Recover.NOTE)
            made.append(d)

        class Same(type(root)):                      # every path equals every other, as the worst case of that rule
            def __eq__(self, other):
                return True

            def __hash__(self):
                return 1
        real = pathlib.Path.iterdir
        with mock.patch.object(pathlib.Path, "iterdir", lambda self: (Same(x) for x in real(self))):
            self.assertEqual(anyfw.outstanding(root, "214:A").name, "Capture")
            self.assertEqual(anyfw.outstanding(root, "214:B").name, "capture2")

    def test_a_second_stop_while_the_tablet_is_being_held_still_does_not_restart_it(self):
        """Round 9: the scan for marks fails, and the owner presses Ctrl+C again while Back up sends the tablet back to
        EDL mode. No normal restart."""
        from unittest import mock
        disk, where = S.stock("_a")
        bs, bui = S.Session(disk), S.Ui()
        with mock.patch.object(anyfw, "outstanding", side_effect=KeyboardInterrupt()), \
                mock.patch.object(anyfw, "park", side_effect=KeyboardInterrupt()):
            self.assertIsNone(anyfw.BackupJob(S.Env(), bui, S.Edl(), self.td / "backups", None, "", 0, 0, "gate",
                                              session_factory=S.connect(bs)).run())
        self.assertEqual((bs.writes, bs.resets), (0, 0))
        # round 11: the same when the scan FOUND this tablet's mark and the stop comes while it is being held
        bs, bui = S.Session(disk), S.Ui()
        with mock.patch.object(anyfw, "outstanding", return_value=self.td / "backups" / "some-backup"), \
                mock.patch.object(anyfw, "park", side_effect=KeyboardInterrupt()):
            self.assertIsNone(anyfw.BackupJob(S.Env(), bui, S.Edl(), self.td / "backups", None, "", 0, 0, "gate",
                                              session_factory=S.connect(bs)).run())
        self.assertEqual((bs.writes, bs.resets), (0, 0))
        self.assertIn("partly written", " | ".join(bui.bads))
        # and Install, whose own handling parks once more and must not restart either
        for found in (KeyboardInterrupt(), None):
            kw = {"side_effect": found} if found else {"return_value": self.td / "backups" / "some-backup"}
            with mock.patch.object(anyfw, "outstanding", **kw), mock.patch.object(anyfw, "park", side_effect=KeyboardInterrupt()):
                img, self.man = self.kit(where, disk.size)
                sess = S.Session(disk)
                job = anyfw.Install(S.Env(), S.Ui(), S.Edl(), img, self.td / "backups", {KID: DER}, None, "", 0, 0, "gate",
                                    session_factory=S.connect(sess), confirmed=True)
                try:
                    job.run()
                except KeyboardInterrupt:
                    pass
                self.assertEqual((sess.writes, sess.resets), (0, 0))

    def test_a_stop_between_connecting_and_the_look_for_marks_does_not_restart(self):
        """Round 12: a marked, partly written tablet; Ctrl+C as the installer prints "connected", before it has looked."""
        disk, where = S.stock("_a")
        got, ui, sess = self.install(disk, where, "_a", lose_after_writes=3)
        self.assertEqual(got, "")

        class StopsAtConnected(S.Ui):
            def ok(self, s):
                if str(s).startswith("connected"):
                    raise KeyboardInterrupt
                S.Ui.say(self, s)
        img, self.man = self.kit(where, disk.size)
        s1 = S.Session(disk, unit=self.unit)
        job = anyfw.Install(S.Env(), StopsAtConnected(), S.Edl(), img, self.td / "backups", {KID: DER}, None, "", 0, 0,
                            "gate", session_factory=S.connect(s1), confirmed=True)
        self.assertEqual(job.run(), "")
        self.assertEqual((s1.writes, s1.resets), (0, 0))
        s2 = S.Session(disk, unit=self.unit)
        self.assertIsNone(anyfw.BackupJob(S.Env(), StopsAtConnected(), S.Edl(), self.td / "backups", None, "", 0, 0, "gate",
                                          session_factory=S.connect(s2)).run())
        self.assertEqual((s2.writes, s2.resets), (0, 0))

    def test_restore_stopped_on_a_tablet_with_a_waiting_command_does_not_restart_it(self):
        """Round 3: the tablet equals a backup that holds a waiting factory reset; Restore is stopped while comparing."""
        disk, where = S.stock("_a")
        disk.write(where["misc"][0], b"boot-recovery\0")
        first = S.Session(disk)
        made = anyfw.BackupJob(S.Env(), S.Ui(), S.Edl(), self.td / "backups", None, "", 0, 0, "gate",
                               session_factory=S.connect(first)).run()
        self.unit = first.unit

        class Stops(S.Session):
            n = 0

            def read(self, o, n):
                Stops.n += 1
                if Stops.n == 40:
                    raise KeyboardInterrupt
                return super().read(o, n)
        rs = Stops(disk, unit=self.unit)
        ok, rui, _ = self.restore(disk, session=rs, folder=made)
        self.assertFalse(ok)
        self.assertEqual((rs.writes, rs.resets), (0, 0), "\n".join(rui.lines[-6:]))
        self.assertIn("NOT restarted", "\n".join(rui.lines))

    def test_a_tablet_whose_misc_cannot_be_read_at_the_end_is_not_restarted(self):
        self.assertIsNone(anyfw.command_waiting(types.SimpleNamespace(
            disk=1 << 30, read=lambda o, n: (_ for _ in ()).throw(anyfw.sessmod.SessionError("no answer")))))

    def test_a_lock_state_that_reads_differently_in_the_backup_stops_before_any_write(self):
        """The first read says unlocked, every later one locked: the backup then holds 'locked', and nothing is written."""
        disk, where = S.stock("_a")
        off = where["devinfo"][0]

        class Flips(S.Session):
            seen = 0

            def read(self, o, n):
                data = super().read(o, n)
                if o <= off < o + n:
                    Flips.seen += 1
                    if Flips.seen > 1:
                        data = bytearray(data)
                        data[off - o + 13] = 0
                        data = bytes(data)
                return data
        img, self.man = self.kit(where, disk.size)
        sess = Flips(disk)
        ui = S.Ui(code=lambda: "")
        got = anyfw.Install(S.Env(), ui, S.Edl(), img, self.td / "backups", {KID: DER}, None, "", 0, 0, "gate",
                            session_factory=S.connect(sess), confirmed=True).run()
        self.assertEqual((got, sess.writes), ("", 0), "\n".join(ui.lines[-8:]))
        self.assertIn("did not read the same twice", " | ".join(ui.bads))

    def test_a_bootloader_that_reads_differently_in_the_backup_stops_before_any_write(self):
        """installer 3.19: the bootloader is evidence, not a gate, but its hash is still compared
        live-versus-backup (it is in both a.hashes and components.retained), so a bootloader byte that reads one way
        live and another in the backup must stop the Install with zero writes. This exercises that refusal through the
        real Install path. The evidence-hash difference trips the components-coherence guard before the hashes one."""
        disk, where = S.stock("_a")
        off = where["abl_a"][0] + 64

        class Flips(S.Session):
            seen = 0

            def read(self, o, n):
                data = super().read(o, n)
                if o <= off < o + n:
                    Flips.seen += 1
                    if Flips.seen > 1:                           # every read after the first flips one bootloader byte
                        data = bytearray(data)
                        data[off - o] ^= 1
                        data = bytes(data)
                return data
        img, self.man = self.kit(where, disk.size)
        sess = Flips(disk)
        ui = S.Ui(code=lambda: "")
        got = anyfw.Install(S.Env(), ui, S.Edl(), img, self.td / "backups", {KID: DER}, None, "", 0, 0, "gate",
                            session_factory=S.connect(sess), confirmed=True).run()
        self.assertEqual((got, sess.writes), ("", 0), "\n".join(ui.lines[-8:]))
        bads = " | ".join(ui.bads)
        self.assertTrue("did not read the same twice" in bads or "does not show the same firmware" in bads, bads)

    def test_a_tablet_with_another_partition_table(self):
        ref, where = S.stock("_a")
        img, _ = self.kit(where, ref.size)
        disk, theirs = S.stock("_a", userdata=S.USERDATA + 2048 * S.MIB)
        self.refused(disk, theirs, "_a", "partition table", img=img)

    def test_over_bookedos_with_changed_firmware(self):
        disk, where = S.stock("_a")
        got, _, _ = self.install(disk, where, "_a")
        self.assertEqual(got, "verified")
        shutil.rmtree(self.td / "backups")
        self.flip(disk, where["dtbo_a"][0] + 8)
        ui = self.refused(disk, where, "_a", "dtbo_a")
        self.assertIn("dtbo_a is not the one", ui.bads[-1])       # the last word names the file, not the missing signature

    def test_a_damaged_boox_system_is_not_called_bookedos(self):
        """Boox's signatures fail on its own system: restoring that backup would give back a tablet that does not start."""
        disk, where = S.stock("_a")
        rep = lpmeta.parse_and_validate(disk.read(where["super"][0], S.MIB), super_size=where["super"][1])
        off = lpmeta.extents_of(rep, 0, "system_a")[0][0]
        self.flip(disk, where["super"][0] + off + 4096)
        ui = self.refused(disk, where, "_a", ["does not run BookedOS", "system_a does not match Boox's signature"])
        self.assertNotIn("already runs BookedOS", "\n".join(ui.lines))

    def test_another_system_with_verified_boot_off(self):
        """Verified boot switched off and Boox's firmware intact, but not BookedOS's layout in super."""
        disk, where = S.stock("_a")
        disk.write(where["vbmeta_a"][0], S.vbmeta([], alg=0, flags=2).ljust(S.SMALL, b"\0"))
        self.refused(disk, where, "_a", "does not run BookedOS")

    def test_a_kit_whose_profile_is_for_another_image(self):
        """A packaging mix-up: a valid profile from one kit beside the images of another."""
        disk, where = S.stock("_a")
        img, man = self.kit(where, disk.size)
        import json
        m = {k: v for k, v in man.items() if k != "_ours"}
        m["payload_id"] = "sim:another-image"
        (img / "manifest.json").write_text(json.dumps(m))
        self.refused(disk, where, "_a", "belongs to another BookedOS image", img=img)

    def test_a_profile_signed_by_someone_else(self):
        disk, where = S.stock("_a")
        img, _ = self.kit(where, disk.size)
        sess = S.Session(disk)
        ui = S.Ui()
        got = anyfw.Install(S.Env(), ui, S.Edl(), img, self.td / "backups", {"00" * 32: DER}, None, "", 0, 0, "gate",
                            session_factory=S.connect(sess), confirmed=True).run()
        self.assertEqual((got, sess.writes), ("", 0))
        self.assertIn("profile cannot be used", " ".join(ui.bads))


class TheShippedProfile(unittest.TestCase):
    """The profile staged in this folder's payload, loaded the way the installer loads it: with the keys the installer
    pins, for the image beside it. (tools/release_kit.py runs this inside every kit and stops without a profile.)"""
    IMAGE = HERE.parent / "payload" / "bookedos-image"

    @unittest.skipUnless((IMAGE / "go7-profile.json").exists(), "no staged profile")
    def test_the_installer_accepts_it_for_the_image_beside_it(self):
        import bookedos
        pins, _ = bookedos.profile_keys(Path("/nonexistent"))
        prof = anyfw._profile(self.IMAGE, pins)
        self.assertFalse(prof["_maintainer"])
        self.assertEqual(prof["payload"], anyfw.payload(self.IMAGE)["payload_id"])
        r431 = [r for r in prof["releases"] if r["tag"] == S.TAG]
        self.assertEqual(len(r431), 1, "Boox 4.3.1 is not in the profile")
        self.assertEqual(set(r431[0]["suffixes"]), {"_a", "_b"})
        # installer 3.19: the bootloader chain is evidence, not a gated image (see admit.match_release)
        self.assertEqual(set(r431[0]["images"]), {"boot", "dtbo", "modem", "recovery", "vbmeta_system"})
        self.assertEqual(set(r431[0].get("evidence_images", {})), {"abl", "xbl"})


class FieldReports(unittest.TestCase):
    """Reports people sent, replayed where the maintainer's copy of them exists (not shipped)."""
    REPORT = HERE.parents[1] / "reports" / "user-logs" / "2026-12-04-round2" / "BK-HAPJQ4.log"
    REFERENCE = HERE.parents[1] / "downloads" / "fw-4.3.1" / "identity-components-431a.json"

    @unittest.skipUnless(REPORT.exists() and REFERENCE.exists(), "the maintainer's copy of the report is not here")
    def test_the_refused_431_tablet_differed_only_in_a_factory_part(self):
        import json
        text = self.REPORT.read_text()
        theirs = json.loads(text[text.index("{", text.index("--- firmware-identity")):])["components"]
        ours = json.loads(self.REFERENCE.read_text())["components"]
        differ = {k[:-3] for k in ours["retained"] if ours["retained"][k] != theirs["retained"][k]}
        self.assertEqual(differ, {"aop"})
        shipped = {"abl", "boot", "dtbo", "modem", "recovery", "vbmeta_system", "xbl"}      # Boox's 4.3.1 package
        self.assertFalse(differ & shipped)
        self.assertEqual((theirs["vendor"], theirs["odm"]), (ours["vendor"], ours["odm"]))


class UnlockBootloader(Gate):
    """Menu "Unlock the bootloader" (installer 3.23). The fastboot phase cannot run on a pretend device, so an injected
    adb/fastboot pair (each returning (ok, output), the shape the real runners use) stands in for the tablet. What is
    real here: the checksum gate on the modified bootloader, the typed-confirm gate, the mandatory whole-tablet backup,
    the EDL writes to both abl slots and their read-back, the unfinished-marker lifecycle, refusing to act unless exactly
    one Go 7 is present and targeting it by serial, honest reporting of the fastboot outcomes, and restoring from the
    verified backup at the backed-up offsets."""

    ABL = b"ABLMOD!!" + bytes(8192 - 8)        # a stand-in modified bootloader (the sim's abl partition is 16 KiB)
    MARK = anyfw.Recover.UNFINISHED
    SER = "fcde41b2"                           # the pretend tablet's storage serial, 4242424242, as the bootloader shows it

    def setUp(self):
        super().setUp()
        pin = mock.patch.multiple("bookedos", UNLOCK_ABL_SHA256=hashlib.sha256(self.ABL).hexdigest(),
                                  UNLOCK_ABL_SIZE=len(self.ABL))
        pin.start()
        self.addCleanup(pin.stop)

    INFO = "(bootloader) Device unlocked: {}\n(bootloader) Device critical unlocked: {}\nOKAY\n"

    def runners(self, sess, present="one", brand="Onyx", model="Go7", brand_ok=True, unlocked="true", critical="true",
                info=None, erase_ok=True, reboot_ok=True, fb_reboot_ok=True, info_ok=True, fb_runnable=True, fb_serial=SER,
                adb_serial=SER, reboot_lost=False, edl_ack_ok=True,
                fb_two=False, others=lambda tool, asked: "", list_ok=True, on_edl=lambda: None, switch=()):
        """A fake tablet for the adb/fastboot phases, tied to the pretend one: nothing is on adb while it is in EDL mode
        (until its connection was restarted), and it is in fastboot only once adb has sent it there.
        others(tool, asked): what else that tool lists, at its asked-th question. on_edl: runs at `adb reboot edl`."""
        seen, asked = [], {"adb": 0, "fb": 0}
        state = {"rebooted": False, "switch": list(switch)}

        def listed(tool, mine):
            asked[tool] += 1
            return (list_ok, mine + others(tool, asked[tool]))

        def adb(args):
            seen.append(("adb", tuple(args)))
            if args == ["version"]:
                return (True, "Android Debug Bridge version 1.0.41\n")
            if args == ["devices"]:
                mine = adb_serial() if callable(adb_serial) else adb_serial
                body = {"one": f"{mine}\tdevice\n", "none": "", "two": f"{mine}\tdevice\nSER2\tdevice\n"}[present]
                return listed("adb", "List of devices attached\n" + (body if sess.resets else ""))
            if args[:1] == ["-s"] and "shell" in args:
                if not brand_ok:
                    return (False, "error: device onyx Go7 offline\n")
                told = state["switch"].pop(0) if args[-1] == "sys.oem_unlock_allowed" and state["switch"] else "1"
                return (True, {"ro.product.vendor.brand": brand, "ro.product.vendor.model": model, "sys.boot_completed": "1",
                               "sys.oem_unlock_allowed": told}.get(args[-1], "") + "\n")
            if args[:1] == ["-s"] and list(args[-2:]) == ["reboot", "bootloader"]:
                state["rebooted"] = reboot_ok or reboot_lost      # reboot_lost: it went, only the answer did not arrive
                return (reboot_ok, "" if reboot_ok else "error: closed\n")
            if args[:1] == ["-s"] and list(args[-2:]) == ["reboot", "edl"]:
                on_edl()
                return (edl_ack_ok, "" if edl_ack_ok else "error: closed\n")
            return (True, "")

        def fb(args):
            seen.append(("fb", tuple(args)))
            rest = args[2:] if args[:1] == ["-s"] else args
            if rest == ["--version"]:
                return (fb_runnable, "fastboot version 34.0.5\n" if fb_runnable else "")
            if rest == ["devices"]:
                mine = ("A\tfastboot\nB\tfastboot\n" if fb_two else fb_serial + "\tfastboot\n") if state["rebooted"] else ""
                return listed("fb", mine)
            if rest == ["oem", "device-info"]:
                return (info_ok, self.INFO.format(unlocked, critical) if info is None else info)
            if rest[:1] == ["erase"]:
                return (erase_ok, "OKAY\n" if erase_ok else "FAILED (remote: 'cannot erase')\n")
            if rest == ["reboot"]:
                state["rebooted"] = False                         # it leaves fastboot mode, whether or not it says so
                return (fb_reboot_ok, "")
            return (True, "OKAY\n")

        return adb, fb, seen

    def unlock(self, disk, where, fetch="pin", words=("UNLOCK",), yes_to=False, factory=None, sess=None, ui=None,
               layout=None, signed_kit=False, edl=None, **runner):
        if sess is None:
            sess = S.Session(disk)
        adb, fb, seen = self.runners(sess, **runner)
        ui = ui or S.Ui(words=words, yes_to=yes_to)
        getter = (lambda: self.ABL) if fetch == "pin" else fetch
        u = anyfw.Unlock(S.Env(), ui, edl or S.Edl(), self.td / "image", self.td / "backups", None, "", 0, 0, "gate",
                         session_factory=factory or S.connect(sess), adb_runner=adb, fastboot_runner=fb, fetch=getter,
                         sleep=lambda *_: None, keys={KID: DER})
        u.ADB_WAIT = u.FASTBOOT_WAIT = 0.2
        layout = layout or {"disk_bytes": disk.size, "partitions": {n: list(v) for n, v in where.items()}}
        if signed_kit:                       # the real signed profile, made as the release tool makes it
            self.kit(where, disk.size)
            got = u.run()
        else:                                # the same table without the minutes of signing in every test
            with mock.patch.object(anyfw, "_profile", return_value={"layout": layout}):
                got = u.run()
        self.seen = seen
        self.fb_raw = [a for k, a in seen if k == "fb"]
        self.fb_cmds = [a[2:] if a[:1] == ("-s",) else a for a in self.fb_raw]
        return got, ui, sess, u

    def nothing_written(self, sess, disk, before):
        self.assertEqual(sess.writes, 0)
        self.assertTrue(disk.same(before))
        self.no_destructive_fastboot()
        self.assertFalse(self.mark_in_backup())

    def backups(self):
        return list((self.td / "backups").glob("*-go7-whole-unlock"))

    def mark_in_backup(self):
        b = self.backups()
        return bool(b) and (b[0] / self.MARK).exists()

    def wrote_abl(self, disk, where):
        return all(disk.read(where[n][0], len(self.ABL)) == self.ABL for n in ("abl_a", "abl_b"))

    def no_destructive_fastboot(self):
        for cmd in (("flashing", "unlock"), ("flashing", "unlock_critical"), ("erase", "userdata")):
            self.assertNotIn(cmd, self.fb_cmds, f"{cmd} ran when it must not have")

    def test_the_menu_item_gets_the_profile_keys(self):
        """Without them the kit's signed profile is refused and every tablet would be turned away."""
        import bookedos
        (self.td / "image").mkdir()
        (self.td / "image" / "manifest.json").write_text('{"layout": "any"}')
        ui = mock.Mock(eof=False, trouble=[])
        ui.pick.side_effect = lambda _, options: next(picks)(options)
        picks = iter([lambda o: next(i for i, x in enumerate(o) if x.startswith("Unlock")), lambda o: o.index("Quit")])
        with mock.patch.object(anyfw, "Unlock") as job:
            job.return_value.run.return_value = "unlocked"
            bookedos.menu(ui, types.SimpleNamespace(dry_run=False), None, self.td, self.td / "image")
        self.assertEqual(job.call_count, 1)
        self.assertEqual(job.call_args.kwargs["keys"], bookedos.profile_keys()[0])
        self.assertTrue(job.call_args.kwargs["keys"])

    # ---- the clean end to end ----
    def test_locked_tablet_unlocks_end_to_end(self):
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where)
        self.assertEqual(got, "unlocked", "\n".join(ui.lines[-15:]))
        self.assertTrue(self.wrote_abl(disk, where))
        self.assertEqual(u.done, ["flashed", "unlocked", "wiped"])
        self.assertEqual(len(self.backups()), 1, "the whole-tablet backup was not taken before unlocking")
        self.assertFalse(self.mark_in_backup(), "the partly-written mark was not cleared after a clean unlock")
        for cmd in (("flashing", "unlock"), ("flashing", "unlock_critical"), ("erase", "userdata")):
            self.assertIn(cmd, self.fb_cmds)

    def test_every_destructive_fastboot_command_targets_the_serial(self):
        disk, where = S.stock("_b", unlocked=0)
        self.unlock(disk, where)
        destructive = {("flashing", "unlock"), ("flashing", "unlock_critical"), ("erase", "userdata")}
        for raw in self.fb_raw:
            if tuple(raw[2:]) in destructive:
                self.assertEqual(raw[:2], ("-s", self.SER), f"{raw} did not target the tablet by serial")
        self.assertTrue(any(tuple(r[2:]) == ("erase", "userdata") for r in self.fb_raw), "no erase was issued")

    # ---- the OEM unlocking switch (3.24) ----
    def test_the_switch_off_stops_before_the_backup(self):
        """BK-YZ9QAB (2026-12-27): a whole backup and both bootloader writes, then "Flashing Unlock is not allowed". The
        switch is read as the bootloader reads it, so also a tablet that came by the cable is stopped in time."""
        for oem in (0, 2):                   # the bootloader looks at the lowest bit only
            with self.subTest(oem=oem):
                disk, where = S.stock("_b", unlocked=0, oem=oem)
                before = disk.copy()
                got, ui, sess, u = self.unlock(disk, where)
                self.assertEqual(got, "")
                self.nothing_written(sess, disk, before)
                self.assertFalse(self.backups(), "it backed up a tablet that cannot be unlocked yet")
                self.assertEqual(sess.resets, 1, "the untouched tablet was not started again")
                self.assertEqual(u.done, ["switch_off"])
                self.assertIn("OEM unlocking is off on this tablet", " | ".join(ui.bads))

    def test_an_unlocked_tablet_is_not_asked_for_the_switch(self):
        disk, where = S.stock("_b", unlocked=1, oem=0)
        got, ui, sess, u = self.unlock(disk, where)
        self.assertEqual(u.done, ["already"])

    LOCKS = "User State:\n  User 0\n    Quality: 0\n    CredentialType: {}\n    SeparateChallenge: false\n"

    def switch(self, answers, dev="on", lock="None", locked="1", booted="1", model="Go7", gone=(), closed=0, fails=(), clock=None):
        """Unlock's look at a tablet in Android, asked once per answer (None: the call failed). dev: "on"/"off", or the look
        (from 0) at which the owner's taps turned Developer options on. gone: the looks before which the cable was out.
        closed: how many times their page is still the disabled one. fails: pages whose opening fails.
        Every command is recorded in order; anything not expected here fails the test."""
        did, look, shut, state = [], [-1], [closed], {"dev": dev == "on"}

        def adb(args):
            self.assertEqual(args[:3], ["-s", self.SER, "shell"], f"an unexpected command: {args}")
            cmd = args[3:]
            if cmd[0] == "getprop":
                a = answers[look[0]]
                said = {"sys.oem_unlock_allowed": a, "ro.boot.flash.locked": locked, "sys.boot_completed": booted,
                        "ro.product.vendor.brand": "Onyx", "ro.product.vendor.model": model}[cmd[1]]
                return (said is not None, (said or "") + "\n")
            if cmd == ["settings", "get", "global", "development_settings_enabled"]:
                if isinstance(dev, int) and look[0] >= dev:
                    state["dev"] = True
                return (True, "1\n" if state["dev"] else "null\n")
            if cmd == ["settings", "put", "global", "development_settings_enabled", "1"]:
                did.append("developer options on")
                state["dev"] = True
                return (True, "")
            if cmd == ["dumpsys", "lock_settings"]:
                return (lock is not None, self.LOCKS.format(lock) if lock is not None else "")
            if cmd[:3] == ["cmd", "package", "resolve-activity"]:
                shut[0] -= 1
                return (True, "com.android.settings/" + (".development.DevelopmentSettingsDisabledActivity" if shut[0] >= 0 else
                                                         ".Settings$DevelopmentSettingsDashboardActivity") + "\n")
            page = {"android.settings.DEVICE_INFO_SETTINGS": "about",
                    "android.settings.APPLICATION_DEVELOPMENT_SETTINGS": "developer"}.get(cmd[-1])
            self.assertEqual((cmd[:3], len(cmd)), (["am", "start", "-a"], 4), f"an unexpected command: {args}")
            self.assertTrue(page, f"an unexpected page: {args}")
            did.append(page + (" failed" if page in fails else ""))
            return (True, "Error: Activity not started\n" if page in fails else "Starting: Intent\n")
        edl = S.Edl()
        u = anyfw.Unlock(S.Env(), S.Ui(), edl, self.td, self.td, None, "", 0, 0, "gate", adb_runner=adb)
        said, now = [], [1000.0]
        with mock.patch("anyfw.time.time", lambda: now[0]):
            for i in range(len(answers)):
                look[0] = i
                now[0] += clock or 1
                edl.android_gone = i in gone
                said.append(u._switch_on(self.SER))
        return said, did, u

    def test_the_pages_open_in_order_and_once(self):
        """Android opens Developer options only once an open settings page has seen them on: on first, About, then the page."""
        said, did, u = self.switch(["0"] * 6 + ["1"], dev="off")
        self.assertEqual(said, [False] * 6 + [True])
        self.assertEqual(did, ["developer options on", "about", "developer"])
        self.assertEqual(u.switch_page, "on")
        self.assertNotIn("Build number", "\n".join(u.ui.lines))
        self.assertEqual(self.switch(["0"] * 6)[1], ["about", "developer"])            # on already: not set again

    def test_a_screen_lock_leaves_developer_options_to_the_owner(self):
        """Android asks for the PIN at the 7th tap on Build number. The installer must not go round that question; when the
        lock is not known it counts as set."""
        for lock in ("Pin", "PATTERN", "Password", None, "None\n    CredentialType: Pin"):
            with self.subTest(lock=lock):
                said, did, u = self.switch(["0"] * 6 + ["1"], dev="off", lock=lock)
                self.assertEqual(did, ["about"])
                self.assertEqual("\n".join(u.ui.lines).count("'Build number' 7 times"), 1)
                said, did, u = self.switch(["0"] * 6 + ["1"], dev=3, lock=lock)         # the owner tapped and answered
                self.assertEqual((said[-1], did), (True, ["about", "developer"]))

    def test_the_page_is_opened_only_once_it_is_enabled(self):
        """Opened a moment too early, Android 13 shows a "please enable developer options first" note and nothing else."""
        self.assertEqual(self.switch(["0"] * 5, closed=2)[1], ["about", "developer"])
        said, did, u = self.switch(["0"] * 3, closed=2)
        self.assertEqual((did, u.switch_page), (["about"], "about"))
        said, did, u = self.switch(["0"] * 40, closed=99)                                # never: the owner is told, once
        self.assertEqual((did, "\n".join(u.ui.lines).count("the page has not opened yet")), (["about"], 1))

    def test_a_page_that_does_not_open_is_not_said_to_be_there(self):
        said, did, u = self.switch(["0"] * 4, fails=("developer",))
        self.assertEqual((did, u.switch_page), (["about"] + ["developer failed"] * 3, "about"))
        self.assertNotIn("the tablet shows Developer options", "\n".join(u.ui.lines))

    def test_the_pages_open_again_only_after_the_cable_was_out(self):
        """And at most three times more: never over and over on top of what the owner is doing."""
        self.assertEqual(self.switch(["0"] * 6, gone=(0, 3))[1], ["about", "developer"] * 2)
        self.assertEqual(self.switch(["0"] * 9, clock=60)[1], ["about", "developer"], "a slow computer is not a cable that was out")
        self.assertEqual(self.switch(["0"] * 20, gone=range(20))[1], ["about"] * 4 + ["developer"])

    def test_once_the_owner_is_on_the_page_only_a_clear_answer_goes_on(self):
        """A failed call would otherwise restart the tablet under their hands."""
        said, did, u = self.switch(["0", "0", None, "", "0", "1"])
        self.assertEqual((said, did), ([False] * 5 + [True], ["about", "developer"]))
        self.assertEqual("\n".join(u.ui.lines).count("OEM unlocking is on"), 1)

    def test_a_tablet_that_does_not_need_the_switch_goes_on(self):
        for answers, locked in ((["1"], "1"), ([""], "1"), ([None], "1"), (["0"], "0")):   # on, not told, no answer, unlocked
            with self.subTest(answers=answers, locked=locked):
                said, did, u = self.switch(answers, locked=locked)
                self.assertEqual((said, did), ([True], []))
        for booted in ("", None):                                                         # Android is still starting
            self.assertEqual(self.switch([""], booted=booted)[:2], ([False], []))

    def test_another_boox_is_left_alone(self):
        with self.assertRaisesRegex(anyfw.Stop, "not a Boox Go 7"):
            self.switch(["0"], model="Palma2")
        self.assertEqual(self.switch(["0"] * 3, model=None)[:2], ([False] * 3, []))        # no answer is no identity

    def test_stopping_at_the_switch_says_what_stays_on(self):
        disk, where = S.stock("_b", unlocked=0)
        for how in (KeyboardInterrupt, None):
            with self.subTest(how=how):
                edl = S.Edl()

                def wait(*_, **__):
                    edl.before_switch.__self__.switch_page = "developer"
                    if how:
                        raise how
                    return False
                edl.wait = wait
                ui = S.Ui(words=("UNLOCK",))
                try:
                    self.unlock(disk, where, edl=edl, ui=ui)
                except KeyboardInterrupt:
                    pass
                text = " ".join(ui.lines + ui.bads)
                self.assertIn("turn it off again", text)
                self.assertNotIn("nothing was changed", text)
                self.assertIsNone(edl.before_switch)

    def test_the_tablet_stays_in_android_until_the_switch_is_on(self):
        """The real connection object: it asks at every look, sends nothing meanwhile, shows no cable steps, and forgets
        the question when the wait is over (Install and Back up use the same object)."""
        disk, where = S.stock("_b", unlocked=0)
        sent, looks = [], []
        edl = self.real_edl(lambda: self.SER, sent, [self.ADB_ON] * 6 + [self.EDL_ON])

        def look(u, serial):
            self.assertEqual(sent, [], "it was sent to EDL mode while the switch was off")
            looks.append(serial)
            return len(looks) > 3
        with mock.patch("bookedos.time.sleep"), mock.patch("bookedos.diag.device", return_value=[]), \
                mock.patch.object(anyfw.Unlock, "_switch_on", look):
            got, ui, sess, u = self.unlock(disk, where, edl=edl)
        self.assertEqual(got, "unlocked", "\n".join(ui.lines[-15:]))
        self.assertEqual((looks, sent), ([self.SER] * 5, [self.SER]))       # the 4th said yes: fastboot was tried, then on
        self.assertIsNone(edl.before_switch)
        self.assertNotIn("EDL cable straight", "\n".join(edl.ui.lines))

    def test_the_real_look_inside_the_real_wait(self):
        disk, where = S.stock("_b", unlocked=0)
        sent = []
        edl = self.real_edl(lambda: self.SER, sent, [self.ADB_ON] * 7 + [self.EDL_ON])
        with mock.patch("bookedos.time.sleep"), mock.patch("bookedos.diag.device", return_value=[]):
            got, ui, sess, u = self.unlock(disk, where, edl=edl, switch=["0", "0", "0", ""])
        self.assertEqual(got, "unlocked", "\n".join(ui.lines[-15:]))
        self.assertEqual((sent, u.switch_page), ([self.SER], "on"))
        opened = [a[-1] for k, a in self.seen if k == "adb" and "start" in a]
        self.assertEqual(opened, ["android.settings.DEVICE_INFO_SETTINGS"])     # Developer options never came on here
        self.assertIn("waiting for the switch", "\n".join(edl.ui.lines))

    # ---- fastboot mode is tried before the first write (3.25) ----
    def tried(self, **how):
        """Unlock over the real connection object, on a tablet in Android. What was sent where, in order."""
        disk, where = S.stock("_b", unlocked=0)
        before, sent, order = disk.copy(), [], []
        edl = self.real_edl(lambda: self.SER, sent, [self.ADB_ON] * 2 + [self.EDL_ON])
        sess = S.Session(disk)
        real = edl.adb_runner
        edl.adb_runner = lambda a: (order.append("edl") if a[-2:] == ["reboot", "edl"] else None, real(a))[1]
        with mock.patch("bookedos.time.sleep"), mock.patch("bookedos.diag.device", return_value=[]):
            got, ui, sess, u = self.unlock(disk, where, edl=edl, sess=sess, **how)
        return got, ui, sess, u, sent, disk, before, where

    def test_fastboot_mode_is_seen_before_anything_is_written(self):
        got, ui, sess, u, sent, disk, before, where = self.tried()
        self.assertEqual(got, "unlocked", "\n".join(ui.lines[-15:]))
        text = "\n".join(ui.lines)
        self.assertLess(text.index("this computer sees the tablet in fastboot mode"), text.index("backing up the whole tablet"))
        self.assertLess(text.index("this computer sees the tablet in fastboot mode"), text.index("writing the modified bootloader"))
        self.assertNotIn("was not seen to reach the tablet", text)
        tries = [i for i, (k, a) in enumerate(self.seen) if k == "adb" and a[-2:] == ("reboot", "bootloader")]
        self.assertEqual(len(tries), 2)
        between = [a[2:] for k, a in self.seen[tries[0]:tries[1]] if k == "fb" and a[:1] == ("-s",)]
        self.assertEqual(between, [("oem", "device-info"), ("flashing", "get_unlock_ability"), ("reboot",)], "the try only reads and restarts")
        self.assertEqual(u.done, ["flashed", "unlocked", "wiped"])

    def test_a_computer_that_never_sees_fastboot_mode_leaves_the_tablet_as_it_was(self):
        """A user's Go 7, 2026-12-28: both slots were written first, and the way back was a full Restore."""
        got, ui, sess, u, sent, disk, before, where = self.tried(reboot_ok=False)
        self.assertEqual((got, sent, self.backups()), ("", [], []))
        self.nothing_written(sess, disk, before)
        said = " ".join(ui.lines)
        self.assertIn(anyfw.FASTBOOT_LEAVE, ui.lines)
        self.assertNotIn("full Restore)", said)
        self.assertNotIn("Choose Restore", said)
        self.assertFalse(u.rehearsed)

    def test_the_owner_may_go_on_without_that_proof(self):
        """Not every stock bootloader is known to take the command."""
        with mock.patch.object(anyfw.Unlock, "FASTBOOT_LOOKS", 2):
            got, ui, sess, u, sent, disk, before, where = self.tried(reboot_ok=False, yes_to=True)
        self.assertEqual((sent, len(self.backups())), ([self.SER], 1))
        self.assertEqual(u.done, ["flashed", "no_fastboot"])

    def test_another_device_in_fastboot_mode_ends_the_try(self):
        got, ui, sess, u, sent, disk, before, where = self.tried(fb_serial="aaaa1111")
        self.assertEqual((got, sent), ("", []))
        self.nothing_written(sess, disk, before)
        self.assertNotIn(("reboot",), self.fb_cmds)
        self.assertIn(anyfw.FASTBOOT_LEAVE, ui.lines)
        got, ui, sess, *_ = self.tried(fb_serial="no permissions; see [http://developer.android.com]")
        self.assertIn(anyfw.FASTBOOT_LEAVE, ui.lines)

    def test_a_failed_try_says_the_switch_is_still_on(self):
        for how in ({"reboot_ok": False}, {"fb_serial": "aaaa1111"}):
            with self.subTest(how=how):
                disk, where = S.stock("_b", unlocked=0)
                edl = self.real_edl(lambda: self.SER, [], [self.ADB_ON] * 6 + [self.EDL_ON])
                with mock.patch("bookedos.time.sleep"), mock.patch("bookedos.diag.device", return_value=[]):
                    got, ui, *_ = self.unlock(disk, where, edl=edl, switch=["0", "0"], **how)
                self.assertIn(anyfw.SWITCH_LEFT, ui.lines)
                self.assertEqual((edl.before_switch, edl.held_for), (None, ""))

    def test_a_restart_that_was_not_confirmed_is_not_said_to_happen(self):
        got, ui, sess, u, *_ = self.tried(fb_reboot_ok=False)
        text = "\n".join(ui.lines)
        self.assertIn("did not confirm the restart command", text)
        self.assertNotIn("It starts Android now", text)
        self.assertEqual(u.done.count("no_restart"), 1, "only the one at the end")
        self.assertIn("It starts Android now", "\n".join(self.tried()[1].lines))

    def test_the_time_in_the_try_is_not_waiting_time(self):
        """A driver takes its owner as long as it takes; the 30 minutes are for a tablet that does not come."""
        now, sent = [1000.0], []
        edl = self.real_edl(lambda: self.SER, sent, [self.ADB_ON] * 3 + [self.EDL_ON])
        def look(serial):
            if now[0] < 4000:
                now[0] += 3000
                edl.held_for = "waiting for the device to start Android again ..."
                return False
            return True
        edl.before_switch = look
        with mock.patch("bookedos.time.sleep"), mock.patch("bookedos.time.time", lambda: now[0]), mock.patch("bookedos.diag.device", return_value=[]):
            self.assertTrue(edl.wait())
        self.assertEqual(sent, [self.SER])
        self.assertIn("start Android again", "\n".join(edl.ui.lines))
        self.assertNotIn("waiting for the switch", "\n".join(edl.ui.lines))

    def test_a_slow_start_after_the_try_brings_no_cable_steps(self):
        for words, shown in (("waiting for the device to start Android again ...", False), ("", True)):
            now, edl = [1000.0], self.real_edl(lambda: "", [], [{}] * 5 + [self.EDL_ON])
            edl.held_for = words
            with mock.patch("bookedos.time.sleep", lambda s: now.__setitem__(0, now[0] + 40)), mock.patch("bookedos.time.time", lambda: now[0]):
                self.assertTrue(edl.wait())
            self.assertEqual("EDL cable straight" in "\n".join(edl.ui.lines), shown)

    def test_an_unlocked_tablet_is_not_sent_through_the_try(self):
        u = anyfw.Unlock(S.Env(), S.Ui(), S.Edl(), self.td, self.td, None, "", 0, 0, "gate",
                         adb_runner=lambda a: (True, {"ro.boot.flash.locked": "0", "sys.oem_unlock_allowed": "1"}.get(a[-1], "") + "\n"))
        with mock.patch.object(anyfw.Unlock, "_rehearse") as did:
            self.assertTrue(u._before_edl(self.SER))
        did.assert_not_called()

    def test_a_tablet_that_asks_again_is_named(self):
        adb = lambda a: (True, f"List of devices attached\n{self.SER}\tunauthorized\n")
        u = anyfw.Unlock(S.Env(), S.Ui(), S.Edl(), self.td, self.td, None, "", 0, 0, "gate", adb_runner=adb,
                         fastboot_runner=lambda a: (True, ""), sleep=lambda *_: None)
        u.serials, u.FASTBOOT_WAIT = {self.SER}, 0.05
        self.assertEqual(u._wait_fastboot_serial(self.SER), "")
        self.assertEqual("\n".join(u.ui.lines).count("tap Allow"), 1)
        u.ui, u.adb_runner = S.Ui(), lambda a: (True, f"List of devices attached\n{self.SER}\toffline\n")
        self.assertEqual(u._wait_fastboot_serial(self.SER), "")
        self.assertNotIn("tap Allow", "\n".join(u.ui.lines), "a tablet on its way out asks nothing")

    def test_only_a_go_7_is_sent_to_fastboot_mode(self):
        got, ui, sess, u, sent, disk, before, where = self.tried(model="Palma2")
        self.assertEqual((got, sent), ("", []))
        self.assertFalse([a for k, a in self.seen if k == "adb" and "reboot" in a])
        self.assertIn("not a Boox Go 7", " ".join(ui.bads))

    def test_stopping_the_try_says_how_the_tablet_starts(self):
        with mock.patch.object(anyfw.Unlock, "_reach_fastboot", side_effect=KeyboardInterrupt):
            try:
                got, ui, *_ = self.tried(ui=(ui := S.Ui(words=("UNLOCK",))))
            except KeyboardInterrupt:
                pass
        self.assertIn("hold its POWER button about 20 seconds: it then starts as before", " ".join(ui.lines))

    def test_the_cable_way_says_fastboot_mode_was_not_tried(self):
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where)
        self.assertEqual(got, "unlocked")
        self.assertIn("was not seen to reach the tablet in fastboot mode", " ".join(ui.lines))

    def test_windows_is_told_about_the_driver(self):
        for system, told in (("win32", True), ("darwin", False)):
            with self.subTest(system=system):
                with mock.patch.object(S.Env, "os", system, create=True):
                    got, ui, *_ = self.tried(reboot_ok=False)
                self.assertEqual("Google USB Driver" in " ".join(ui.lines), told)

    # ---- Install on a locked tablet (3.25; BK-PQPBXD) ----
    def test_the_menu_s_install_is_the_one_that_offers_the_unlock(self):
        import bookedos
        (self.td / "image").mkdir()
        (self.td / "image" / "manifest.json").write_text('{"layout": "any"}')
        ui = mock.Mock(eof=False, trouble=[])
        picks = iter([0, 6])
        ui.pick.side_effect = lambda *_: next(picks)
        with mock.patch.object(bookedos, "install_job", return_value="verified") as job:
            bookedos.menu(ui, types.SimpleNamespace(dry_run=False), None, self.td, self.td / "image")
        self.assertEqual(job.call_count, 1)

    def test_right_after_an_unlock_android_is_not_asked(self):
        disk, where = S.stock("_b")
        img, _ = self.kit(where, disk.size)
        sent, asked = [], []
        edl = self.real_edl(lambda: self.SER, sent, [self.ADB_ON, self.EDL_ON])
        job = anyfw.Install(S.Env(), S.Ui(words=()), edl, img, self.td / "backups", {KID: DER}, None, "", 0, 0, "gate",
                            session_factory=S.connect(S.Session(disk)))
        job.look_lock = False
        with mock.patch("bookedos.time.sleep"), mock.patch("bookedos.diag.device", return_value=[]), \
                mock.patch.object(anyfw.Install, "_lock_look", side_effect=lambda *_: asked.append(1) or True):
            job.run()
        self.assertEqual((sent, asked, job.locked), ([self.SER], [], False))
        self.assertIn("bootloader unlocked", job.ui.lines)

    def test_a_partly_written_tablet_that_starts_android_is_told_so(self):
        """BK-E8SWKE: the modified bootloader is on it, Android runs. Nothing is tried in Android and nothing says "nothing was
        changed": EDL mode, where the mark is read and Restore is named. A mark that names nobody counts too."""
        for n, unit in enumerate(("214:4242424242", "")):
            disk, where = S.stock("_b", unlocked=0)
            before, folder = disk.copy(), self.td / "backups" / "one"
            folder.mkdir(parents=True, exist_ok=True)
            (folder / self.MARK).write_bytes(b"x\n" + (f"unit: {unit}\n".encode() if unit else b""))
            for job in ("unlock", "install"):
                with self.subTest(unit=unit, job=job):
                    if job == "unlock":
                        got, ui, sess, u, sent, disk, _, where = self.tried()
                        self.assertFalse([a for k, a in self.seen if k == "adb" and "bootloader" in a])
                    else:
                        sent = []
                        edl = self.real_edl(lambda: self.SER, sent, [self.ADB_ON, self.EDL_ON])
                        real, says = edl.adb_runner, {"ro.boot.flash.locked": "1", "ro.boot.vbmeta.device_state": "locked",
                                                      "ro.boot.verifiedbootstate": "green"}      # as locked as can be
                        edl.adb_runner = lambda a, real=real: says[a[-1]] + "\n" if a[-1] in says else real(a)
                        ui, sess = S.Ui(), S.Session(disk)
                        j = anyfw.Install(S.Env(), ui, edl, self.kit(where, disk.size)[0], self.td / "backups", {KID: DER}, None, "", 0, 0,
                                          "gate", session_factory=S.connect(sess))
                        with mock.patch("bookedos.time.sleep"), mock.patch("bookedos.diag.device", return_value=[]):
                            j.run()
                        self.assertFalse(j.locked)
                    self.assertEqual((sent, sess.writes, sess.resets), ([self.SER], 0, 0))
                    self.assertIn("partly written", " ".join(ui.bads))
                    self.assertNotIn("Nothing was changed on the tablet", " ".join(ui.lines))

    def test_a_mark_of_another_tablet_does_not_count(self):
        folder = self.td / "backups" / "one"
        folder.mkdir(parents=True)
        root = self.td / "backups"
        self.assertFalse(anyfw.marked_in_android(root, self.SER))
        (folder / self.MARK).write_bytes(b"unit: 214:1\n")
        self.assertFalse(anyfw.marked_in_android(root, self.SER))
        self.assertTrue(anyfw.marked_in_android(root, "1"))
        (folder / self.MARK).write_bytes(b"unit: odd\n")                 # no serial can be made of it: not ruled out
        self.assertTrue(anyfw.marked_in_android(root, self.SER))
        with mock.patch.object(anyfw, "marks", side_effect=PermissionError(13, "no")):
            self.assertTrue(anyfw.marked_in_android(root, self.SER))

    def locked_install(self, said, unlocked=0):
        """Install over the real connection object, on a tablet whose Android tells these three lock properties."""
        disk, where = S.stock("_b", unlocked=unlocked)
        img, _ = self.kit(where, disk.size)
        sent = []
        edl = self.real_edl(lambda: self.SER, sent, [self.ADB_ON, self.EDL_ON])
        real = edl.adb_runner
        names = ("ro.boot.flash.locked", "ro.boot.vbmeta.device_state", "ro.boot.verifiedbootstate")
        edl.adb_runner = lambda a: said[names.index(a[-1])] + "\n" if a[-1] in names else real(a)
        ui, sess = S.Ui(), S.Session(disk)
        job = anyfw.Install(S.Env(), ui, edl, img, self.td / "backups", {KID: DER}, None, "", 0, 0, "gate", session_factory=S.connect(sess))
        with mock.patch("bookedos.time.sleep"), mock.patch("bookedos.diag.device", return_value=[]):
            job.run()
        self.assertEqual(sess.writes, 0)
        self.assertIsNone(edl.before_switch)
        self.assertTrue(job.locked)
        self.assertIn("bootloader is locked", " ".join(ui.bads))
        self.assertIn("BookedOS did not change anything", "\n".join(ui.lines))
        return sent

    def test_a_lock_android_tells_is_met_before_edl_mode(self):
        self.assertEqual(self.locked_install(("1", "locked", "green")), [])

    def test_anything_less_clear_is_read_in_edl_mode(self):
        for said in (("", "", ""), ("1", "locked", ""), ("1", "unlocked", "orange"), ("0", "locked", "green")):
            with self.subTest(said=said):
                self.assertEqual(self.locked_install(said), [self.SER])

    def install_then(self, yes, ready=True, locked=(True, False), results=("", "verified"), android=True, eof=False):
        import bookedos
        ran, answers = [], list(yes)

        class Install:
            look_lock, locked, locked_by_android = True, False, android

            def __init__(s, *a, **k):
                pass

            def run(s):
                n = sum(x.startswith("install") for x in ran)
                ran.append(f"install look={s.look_lock}")
                s.locked = locked[n]
                ui.trouble[:] = ["locked"] if s.locked else []
                return results[n]

        class Unlock:
            ready_to_install = ready

            def __init__(s, *a, **k):
                assert k["keys"]

            def run(s):
                ran.append("unlock")
        ui = S.Ui()
        ui.eof = eof
        ui.yes = lambda *a, **k: answers.pop(0)
        with mock.patch.object(anyfw, "Install", Install), mock.patch.object(anyfw, "Unlock", Unlock):
            got = bookedos.install_job(ui, types.SimpleNamespace(dry_run=False), None, self.td, self.td, "t")
        self.assertEqual(answers, [], "a question was not asked")
        if "unlock" in ran and len(ran) == 2:
            self.assertEqual(ui.trouble, [], "the lock was dealt with and is no trouble any more")
        return got, ran

    def test_install_offers_the_unlock_and_goes_on_after_it(self):
        first, last = "install look=True", "install look=False"
        self.assertEqual(self.install_then([True, True]), ("verified", [first, "unlock", last]))
        self.assertEqual(self.install_then([False, False]), ("", [first]))                       # not now
        self.assertEqual(self.install_then([False], android=False), ("", [first]))               # devinfo said it: no doubt
        self.assertEqual(self.install_then([False, True]), ("verified", [first, last]))          # unlocked before: read it in EDL
        self.assertEqual(self.install_then([True], eof=True), ("", [first]))                     # nobody is there to answer
        self.assertEqual(self.install_then([True], ready=False), ("", [first, "unlock"]))         # it did not unlock
        self.assertEqual(self.install_then([True, False]), ("unlocked", [first, "unlock"]))       # later
        self.assertEqual(self.install_then([True, True], locked=(True, True), results=("", "")),
                         ("", [first, "unlock", last]), "still locked: no second round")
        self.assertEqual(self.install_then([], locked=(False,), results=("",)), ("", [first]))    # another reason: no offer

    def test_ready_to_install_needs_a_whole_tablet(self):
        u = anyfw.Unlock(S.Env(), S.Ui(), S.Edl(), self.td, self.td, None, "", 0, 0, "gate")
        self.assertFalse(u.ready_to_install)
        u.wiped_ok = True
        self.assertTrue(u.ready_to_install)
        for name in ("marked", "restore_failed", "held", "wrote"):
            setattr(u, name, True)
            self.assertFalse(u.ready_to_install, name)
            setattr(u, name, False)
        u.wiped_ok, u.done = False, ["already"]
        self.assertTrue(u.ready_to_install)

    def test_the_instructions_name_both_switches(self):
        text = " ".join(" ".join(anyfw.UNLOCK_INTRO + anyfw.SWITCH_STEPS).split())
        for words in ("USB debug mode", "OEM unlocking", "tap Enable", "Developer options"):
            self.assertIn(words, text)
        import bookedos
        self.assertIn("OEM unlocking", " ".join(bookedos.LOCKED_HELP))

    # ---- gates before any write ----
    def test_a_wrong_checksum_writes_nothing(self):
        disk, where = S.stock("_b", unlocked=0)
        before = disk.copy()
        got, ui, sess, u = self.unlock(disk, where, fetch=lambda: b"not the real bootloader")
        self.assertEqual(got, "")
        self.assertEqual(sess.writes, 0)
        self.assertTrue(disk.same(before))
        self.assertFalse(self.backups())
        self.assertIn("does not match the expected checksum", " | ".join(ui.bads))

    def test_without_the_typed_word_nothing_happens(self):
        disk, where = S.stock("_b", unlocked=0)
        before = disk.copy()
        got, ui, sess, u = self.unlock(disk, where, words=("INSTALL",))
        self.assertEqual(got, "")
        self.assertEqual(sess.writes, 0)
        self.assertTrue(disk.same(before))
        self.assertFalse(self.backups())

    def test_already_unlocked_changes_nothing(self):
        disk, where = S.stock("_b", unlocked=1)
        before = disk.copy()
        got, ui, sess, u = self.unlock(disk, where)
        self.assertEqual(sess.writes, 0)
        self.assertTrue(disk.same(before))
        self.assertIn("already", u.done)
        self.assertFalse(self.backups())

    def test_an_unreadable_lock_state_writes_nothing(self):
        disk, where = S.stock("_b", unlocked=0)
        disk.write(where["devinfo"][0], b"NOT-ANDROID!!" + bytes(16))      # not the devinfo magic
        before = disk.copy()
        got, ui, sess, u = self.unlock(disk, where)
        self.assertEqual(got, "")
        self.assertEqual(sess.writes, 0)
        self.assertTrue(disk.same(before))
        self.assertFalse(self.backups())
        self.assertIn("lock state could not be read", " | ".join(ui.bads))

    def test_a_partly_written_tablet_is_held_not_restarted(self):
        disk, where = S.stock("_b", unlocked=0)
        sess = S.Session(disk)
        old = self.td / "backups" / "2026-01-01_000000-go7-whole"
        old.mkdir(parents=True)
        anyfw.mark_unfinished(old, sess.unit)
        before = disk.copy()
        got, ui, sess, u = self.unlock(disk, where, sess=sess)
        self.assertEqual(got, "")
        self.assertEqual(sess.writes, 0)
        self.assertTrue(disk.same(before))
        self.assertFalse(self.backups())
        self.assertEqual(sess.resets, 0, "a partly-written tablet must NOT be restarted normally")
        self.assertEqual(sess.to_edl, 1, "a partly-written tablet must be held in EDL")
        self.assertIn("partly written", " | ".join(ui.bads))

    def test_a_waiting_recovery_command_stops_before_any_write(self):
        from test_gpt_state import misc as make_misc, VAB_IDLE_431
        disk, where = S.stock("_b", unlocked=0)
        disk.write(where["misc"][0], make_misc(cmd=b"boot-recovery", vab=VAB_IDLE_431))   # a pending recovery command
        before = disk.copy()
        got, ui, sess, u = self.unlock(disk, where)
        self.assertEqual(got, "")
        self.assertEqual(sess.writes, 0)
        self.assertTrue(disk.same(before))
        self.assertFalse(self.backups())
        self.assertEqual(sess.resets, 0, "a tablet with a waiting recovery command must not be restarted")

    def test_tools_that_cannot_run_write_nothing(self):
        disk, where = S.stock("_b", unlocked=0)
        before = disk.copy()
        got, ui, sess, u = self.unlock(disk, where, fb_runnable=False)
        self.assertEqual(got, "")
        self.assertEqual(sess.writes, 0)
        self.assertTrue(disk.same(before))
        self.assertFalse(self.backups())
        self.assertIn("could not run", " | ".join(ui.bads))

    # ---- device-identity guards (after the write) ----
    def test_more_than_one_device_stops_before_any_fastboot_command(self):
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, present="two")
        self.assertEqual(got, "")
        self.assertTrue(self.wrote_abl(disk, where), "the write should have happened first")
        self.no_destructive_fastboot()
        self.assertTrue(self.mark_in_backup(), "the partly-written mark must stay while the device is unresolved")
        self.assertIn("more than one device", " | ".join(ui.bads))

    def test_a_non_go7_device_is_not_rebooted_or_erased(self):
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, brand="samsung")
        self.assertEqual(got, "")
        self.no_destructive_fastboot()
        self.assertTrue(self.mark_in_backup())

    def test_a_failed_property_query_is_not_a_go7(self):
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, brand_ok=False)   # getprop returned error text, not an identity
        self.assertEqual(got, "")
        self.no_destructive_fastboot()
        self.assertTrue(self.mark_in_backup())

    def test_a_refused_reboot_stops_before_fastboot(self):
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, reboot_ok=False)
        self.assertEqual(got, "")
        self.no_destructive_fastboot()
        self.assertTrue(self.mark_in_backup())
        # finding 9 (round 5): a lost reboot acknowledgement is unconfirmed, not a flat refusal
        text = "\n".join(ui.lines)
        self.assertIn("did not confirm the command to enter the bootloader", text)
        self.assertNotIn("did not accept the command to enter the bootloader", text)
        self.assertIn("so whether the tablet tried is not known", text)       # the stop is fastboot's wait, not the answer
        self.assertIn(("fb", ("devices",)), self.seen, "fastboot was not waited for after the unanswered command")

    # ---- looking for fastboot mode again (3.24, a user's log of 2026-12-28) ----
    def looked(self, answer, hidden=0, android=0):
        """An unlock whose tablet is not seen in fastboot mode for the first `hidden` looks, or that starts Android
        instead after the first `android` commands. answer(question, count) answers the questions about looking again."""
        disk, where = S.stock("_b", unlocked=0)
        sess, ui = S.Session(disk), S.Ui(words=("UNLOCK",))
        ui.questions, state = [], {"looks": 0, "sent": 0, "adb": 0}
        ui.yes = lambda q, default="y": (ui.questions.append(q), "again" in q and answer(q, len(ui.questions)))[1]
        adb, fb, seen = self.runners(sess)

        def adb2(args):
            if list(args[-2:]) == ["reboot", "bootloader"]:
                state["sent"], state["adb"] = state["sent"] + 1, 0
            elif args == ["devices"] and state["sent"]:
                state["adb"] += 1
                back = state["sent"] <= android and state["adb"] > 1     # it leaves USB first, then Android is up
                return (True, "List of devices attached\n" + (f"{self.SER}\tdevice\n" if back else ""))
            return adb(args)

        def fb2(args):
            if args == ["devices"] and state["sent"] and (state["looks"] < hidden or state["sent"] <= android):
                return (True, "")
            return fb(args)
        look = anyfw.Unlock._wait_fastboot_serial

        def counted(u, *a):
            got = look(u, *a)
            state["looks"] += 1
            return got
        with mock.patch.object(self, "runners", return_value=(adb2, fb2, seen)), \
                mock.patch.object(anyfw.Unlock, "_wait_fastboot_serial", counted):
            got, ui, sess, u = self.unlock(disk, where, sess=sess, ui=ui)
        return got, ui, u, state

    def test_a_tablet_seen_only_after_another_port_is_unlocked_without_a_restore(self):
        got, ui, u, state = self.looked(lambda q, n: True, hidden=2)
        self.assertEqual(got, "unlocked", "\n".join(ui.lines[-12:]))
        self.assertEqual((state["looks"], state["sent"]), (3, 1))
        self.assertIn("USB 2 hub", "\n".join(ui.lines))
        self.assertFalse(self.mark_in_backup())

    def test_no_or_too_many_looks_end_as_before_with_nothing_sent(self):
        for answer, looks in ((lambda q, n: False, 1), (lambda q, n: n < 2, 2), (lambda q, n: True, anyfw.Unlock.FASTBOOT_LOOKS)):
            got, ui, u, state = self.looked(answer, hidden=99)
            self.assertEqual((got, state["looks"], state["sent"]), ("", looks, 1))
            self.assertIn("no_fastboot", u.done)
            self.no_destructive_fastboot()
            self.assertTrue((u.backup / self.MARK).exists())
            (u.backup / self.MARK).unlink()      # the next round starts clean

    def test_a_closed_input_does_not_look_on_and_on(self):
        with mock.patch.object(S.Ui, "eof", True, create=True):
            got, ui, u, state = self.looked(lambda q, n: True, hidden=99)
        self.assertEqual((got, state["looks"]), ("", 1))

    def test_a_tablet_back_in_android_is_sent_to_fastboot_again(self):
        got, ui, u, state = self.looked(lambda q, n: True, android=1)
        self.assertEqual(got, "unlocked", "\n".join(ui.lines[-12:]))
        self.assertEqual(state["sent"], 2)
        self.assertTrue(any("Send it to fastboot" in q for q in ui.questions))

    def test_a_tablet_back_in_android_is_not_sent_again_on_a_no(self):
        got, ui, u, state = self.looked(lambda q, n: False, android=1)
        self.assertEqual((got, state["sent"]), ("", 1))
        self.assertIn("started Android instead", "\n".join(ui.lines))
        self.no_destructive_fastboot()
        self.assertTrue(self.mark_in_backup())

    def test_a_lost_reboot_answer_does_not_stop_an_unlock_that_went_on(self):
        """Finding 9 (round 5), the part the wording cannot show: the command to enter the bootloader is answered with an
        error, the tablet enters fastboot all the same, and the unlock goes on to the end."""
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, reboot_ok=False, reboot_lost=True)
        self.assertEqual(got, "unlocked", "\n".join(ui.lines[-12:]))
        self.assertIn(("erase", "userdata"), self.fb_cmds)
        self.assertFalse(self.mark_in_backup())

    def test_a_lost_edl_answer_does_not_stop_the_bootloader_restore(self):
        """The same for the optional restore's `reboot edl`, and its wait is the short one, not the general 30 minutes."""
        disk, where = S.stock("_b", unlocked=0)
        original = {n: disk.read(where[n][0], where[n][1]) for n in ("abl_a", "abl_b")}
        edl, waits = S.Edl(), []
        plain = edl.wait
        edl.wait = lambda **k: (waits.append(k), plain(**k))[1]
        got, ui, sess, u = self.unlock(disk, where, yes_to=True, edl_ack_ok=False, edl=edl)
        self.assertEqual(got, "unlocked", "\n".join(ui.lines[-12:]))
        self.assertIn("restored", u.done)
        self.assertEqual({n: disk.read(where[n][0], where[n][1]) for n in original}, original)
        self.assertIn("did not confirm the command to enter EDL mode", "\n".join(ui.lines))
        self.assertEqual(waits[-1], {"timeout": u.EDL_RETURN_WAIT, "switch": False})

    def test_another_device_that_appears_in_fastboot_is_not_unlocked(self):
        """Round 3 finding 1: the Go 7 takes the reboot and never arrives; some other device shows up instead."""
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, fb_serial="OTHER")
        self.assertEqual(got, "")
        self.no_destructive_fastboot()
        self.assertTrue(self.mark_in_backup())
        self.assertIn("does not have this tablet's serial number", " | ".join(ui.bads))

    def test_the_serial_is_known_before_anything_is_written(self):
        """The bootloader shows the storage chip's serial in lowercase hex, which the EDL unit already holds."""
        self.assertEqual(anyfw.board_serial("214:4242424242"), self.SER)
        for unit in ("", None, "214", "214:", "214:None", "214:12x"):
            self.assertEqual(anyfw.board_serial(unit), "", repr(unit))

    def asked(self, answers):
        """A screen that answers yes only to questions holding one of these words, and keeps the questions."""
        ui = S.Ui(words=("UNLOCK",))
        ui.questions = []
        ui.yes = lambda q, default="y": ui.questions.append((q, default)) or any(x in q for x in answers)
        return ui

    def test_a_go7_with_another_serial_is_not_erased_unless_the_owner_says_it_is_this_one(self):
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, adb_serial="OTHERGO7", fb_serial="OTHERGO7", ui=self.asked(()))
        self.assertEqual(got, "")
        self.assertFalse(self.fb_cmds.count(("flashing", "unlock")))
        self.no_destructive_fastboot()
        self.assertTrue(self.mark_in_backup())
        self.assertEqual([d for q, d in ui.questions if "ERASED" in q], ["n"])

    def test_a_bootloader_that_names_itself_otherwise_is_not_a_dead_end(self):
        """Android shows some other serial and the owner confirms it; fastboot may show that one or the storage chip's."""
        for shown in ("ODD", self.SER):
            with self.subTest(fastboot=shown):
                disk, where = S.stock("_b", unlocked=0)
                got, ui, sess, u = self.unlock(disk, where, adb_serial="ODD", fb_serial=shown, ui=self.asked(("ERASED",)))
                self.assertEqual(got, "unlocked", "\n".join(ui.lines[-15:]))
                self.assertTrue(all(r[1] == shown for r in self.fb_raw if r[0] == "-s"))

    def test_the_expected_serial_asks_nothing_about_it(self):
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, ui=self.asked(()))
        self.assertEqual(got, "unlocked")
        self.assertFalse([q for q, _ in ui.questions if "ERASED" in q])

    def test_usb_debug_mode_is_asked_for_before_the_word_and_before_the_restore(self):
        disk, where = S.stock("_b", unlocked=0)
        ui, at = self.asked(()), []
        word, yes = ui.confirm_word, ui.yes
        ui.confirm_word = lambda *a: at.append(("word", "\n".join(ui.lines))) or word(*a)
        ui.yes = lambda q, default="y": at.append((q, "\n".join(ui.lines))) or yes(q, default)
        self.unlock(disk, where, ui=ui)
        self.assertEqual(at[0][0], "word")
        self.assertIn("USB debug mode must be on", at[0][1])
        self.assertIn("original bootloader back", at[-1][0])
        self.assertIn("turn USB debug mode on again", at[-1][1])

    def test_another_boox_model_is_not_a_go7(self):
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, model="Palma")
        self.assertEqual(got, "")
        self.no_destructive_fastboot()
        self.assertTrue(self.mark_in_backup())

    def test_any_other_connected_device_stops_before_the_first_write(self):
        """With the Go 7 in EDL mode, whatever adb or fastboot lists is another device: at the start, or plugged in
        while the backup was made."""
        for tool, line in (("adb", "PHONE\tunauthorized\n"), ("fb", "PHONE\tfastboot\n")):
            for since in (1, 2):
                with self.subTest(tool=tool, since=since):
                    disk, where = S.stock("_b", unlocked=0)
                    before = disk.copy()
                    got, ui, sess, u = self.unlock(disk, where, others=lambda t, n: line if t == tool and n >= since else "")
                    self.assertEqual(got, "")
                    self.nothing_written(sess, disk, before)
                    self.assertEqual(bool(self.backups()), since == 2)
                    self.assertIn("another device is connected", " | ".join(ui.bads))
                    self.assertEqual(sess.resets, 1, "an untouched tablet restarts")
                    shutil.rmtree(self.td / "backups", ignore_errors=True)

    def test_a_device_list_that_fails_stops_before_the_first_write(self):
        disk, where = S.stock("_b", unlocked=0)
        before = disk.copy()
        got, ui, sess, u = self.unlock(disk, where, list_ok=False)
        self.assertEqual(got, "")
        self.nothing_written(sess, disk, before)

    # ---- is it a Go 7, is it whole, did it read the same twice ----
    def test_with_the_real_signed_profile(self):
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, signed_kit=True)
        self.assertEqual(got, "unlocked", "\n".join(ui.lines[-15:]))

    def test_a_device_with_another_partition_table_is_not_written(self):
        disk, where = S.stock("_b", unlocked=0)
        parts = {n: list(v) for n, v in where.items()}
        parts["persist"][1] += 4096
        before = disk.copy()
        got, ui, sess, u = self.unlock(disk, where, layout={"disk_bytes": disk.size, "partitions": parts})
        self.assertEqual(got, "")
        self.nothing_written(sess, disk, before)
        self.assertFalse(self.backups())
        self.assertIn("does not look like a Boox Go 7", " | ".join(ui.bads))

    def test_a_lock_state_that_reads_differently_in_the_backup_writes_nothing(self):
        disk, where = S.stock("_b", unlocked=0)
        before = disk.copy()
        with mock.patch.object(anyfw.capmod.Capture, "read", lambda self, off, n: bytes(n)):
            got, ui, sess, u = self.unlock(disk, where)
        self.assertEqual(got, "")
        self.nothing_written(sess, disk, before)
        self.assertIn("did not read the same twice", " | ".join(ui.bads))

    def test_a_stop_before_the_look_for_marks_ended_never_restarts(self):
        """Round 3 finding 3, the same faults Install is tried with."""
        disk, where = S.stock("_b", unlocked=0)
        for failure in (PermissionError(13, "denied"), MemoryError(), KeyboardInterrupt(), ValueError("bug")):
            with mock.patch.object(anyfw, "outstanding", side_effect=failure):
                got, ui, sess, u = self.unlock(disk, where)
            self.assertEqual((got, sess.writes, sess.resets, sess.to_edl), ("", 0, 0, 1), repr(failure))
            self.assertIn("NOT restarted", "\n".join(ui.lines), repr(failure))

        class StopsAtConnected(S.Ui):
            def ok(self, s):
                if str(s).startswith("connected"):
                    raise KeyboardInterrupt
                S.Ui.say(self, s)
        got, ui, sess, u = self.unlock(disk, where, ui=StopsAtConnected(words=("UNLOCK",)))
        self.assertEqual((got, sess.writes, sess.resets, sess.to_edl), ("", 0, 0, 1))

    def test_two_devices_in_fastboot_stop(self):
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, fb_two=True)
        self.assertEqual(got, "")
        self.no_destructive_fastboot()
        self.assertTrue(self.mark_in_backup())

    # ---- honest fastboot outcomes ----
    def test_ordinary_unlock_not_confirmed_is_refused(self):
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, unlocked="false")
        self.assertEqual(got, "")
        self.assertIn("unlock_refused", u.done)
        self.assertNotIn("wiped", u.done)
        self.assertNotIn(("erase", "userdata"), self.fb_cmds, "userdata was erased although the unlock was not confirmed")
        self.assertTrue(self.mark_in_backup())

    def test_critical_lock_still_on_is_refused(self):
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, critical="false")
        self.assertEqual(got, "")
        self.assertIn("unlock_refused", u.done)
        self.assertNotIn(("erase", "userdata"), self.fb_cmds)
        self.assertTrue(self.mark_in_backup())

    def test_device_info_call_failing_is_not_a_confirmed_unlock(self):
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, info_ok=False)
        self.assertEqual(got, "")
        self.assertIn("unlock_refused", u.done)
        self.assertNotIn(("erase", "userdata"), self.fb_cmds)
        self.assertTrue(self.mark_in_backup())

    def test_only_two_clear_answers_confirm_the_unlock(self):
        """Round 3 finding 2: each flag exactly once, and true."""
        u = anyfw.Unlock(S.Env(), S.Ui(), S.Edl(), self.td, self.td, None, "", 0, 0, "gate")
        good = self.INFO.format("true", "true")
        cases = {good: True, good.replace("\n", "\r\n"): True, good.replace("(bootloader) ", ""): True,
                 "(bootloader) Device unlocked: true\nOKAY\n": False,                         # critical not said
                 "(bootloader) Device critical unlocked: true\nOKAY\n": False,                # ordinary not said
                 good + "(bootloader) Device unlocked: false\n": False,                        # contradictory
                 good + "(bootloader) Device critical unlocked: true\n": False,                # said twice
                 self.INFO.format("true", ""): False, self.INFO.format("true", "unknown"): False,
                 self.INFO.format("true, sort of", "true"): False, self.INFO.format("false", "true"): False, "": False}
        for text, want in cases.items():
            u.fastboot_runner = lambda args, text=text: (True, text)
            self.assertIs(u._fb_confirm("SER"), want, repr(text))
        u.fastboot_runner = lambda args: (False, good)
        self.assertFalse(u._fb_confirm("SER"))

    def test_a_missing_critical_answer_erases_nothing(self):
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, info="(bootloader) Device unlocked: true\nOKAY\n")
        self.assertEqual(got, "")
        self.assertNotIn(("erase", "userdata"), self.fb_cmds)
        self.assertTrue(self.mark_in_backup())

    def test_a_restart_that_was_refused_is_not_reported_as_one(self):
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, fb_reboot_ok=False)
        text = "\n".join(ui.lines)
        self.assertEqual(got, "unlocked")
        self.assertIn("did not confirm the restart command", text)
        self.assertNotIn("the tablet restarted", text)
        self.assertNotIn("was sent the restart command", text)

    def test_the_way_back_is_told_whatever_fails_while_closing(self):
        """Round 3 finding 8: parking fails or is stopped, or the screen itself fails, after a write was cut off."""
        import contextlib
        import io
        for failure in (RuntimeError("usb"), KeyboardInterrupt()):
            disk, where = S.stock("_b", unlocked=0)
            sess = S.Session(disk, lose_after_writes=1)
            with mock.patch.object(anyfw, "park", side_effect=failure):
                got, ui, sess, u = self.unlock(disk, where, sess=sess)
            self.assertEqual((got, sess.resets), ("", 0))
            self.assertIn(f"Choose Restore and pick {u.backup}", " | ".join(ui.bads))
            self.assertTrue(self.mark_in_backup())
            shutil.rmtree(self.td / "backups")

        class Broken(S.Ui):
            dead = False

            def say(self, s=""):
                # fail right after the first slot is written and read back: a write happened (the mark is set, finding 6),
                # so the way back must still be told even though every later screen line now fails too
                if self.dead or "written and read back" in str(s):
                    self.dead = True
                    raise OSError("the log's drive is full")
                S.Ui.say(self, s)
            ok = warn = info = log = head = bad = say
        disk, where = S.stock("_b", unlocked=0)
        err = io.StringIO()
        with contextlib.redirect_stderr(err):
            got, ui, sess, u = self.unlock(disk, where, ui=Broken(words=("UNLOCK",)))
        self.assertEqual(got, "")
        self.assertIn(f"Choose Restore and pick {u.backup}", err.getvalue())

    def test_a_failed_erase_is_not_reported_as_wiped(self):
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, erase_ok=False)
        self.assertEqual(got, "")
        self.assertIn("unlocked", u.done)
        self.assertNotIn("wiped", u.done)
        self.assertFalse(u.wiped_ok)
        self.assertIn("erasing personal data was not confirmed", " | ".join(ui.bads))
        self.assertTrue(self.mark_in_backup(), "the mark must stay when the wipe did not complete")

    def test_tablet_never_returns_on_adb_after_the_write(self):
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, present="none")
        self.assertEqual(got, "")
        self.assertIn("no_adb", u.done)
        self.assertTrue(self.wrote_abl(disk, where), "the bootloader should be written")
        self.assertTrue(self.mark_in_backup(), "the mark must stay so other jobs force a Restore")
        self.assertIn("Restore", " | ".join(ui.bads))

    def test_a_lost_connection_during_the_write_keeps_the_marker(self):
        disk, where = S.stock("_b", unlocked=0)
        sess = S.Session(disk, lose_after_writes=0)        # the first program drops the connection
        got, ui, sess, u = self.unlock(disk, where, sess=sess)
        self.assertEqual(got, "")
        self.assertNotIn("flashed", u.done)
        self.assertTrue(self.mark_in_backup(), "a dropped write must leave the partly-written mark set")
        self.assertEqual(sess.resets, 0, "a tablet dropped mid-write must not be restarted normally")

    # ---- the modified-bootloader image ----
    def test_a_local_zip_beside_the_installer_is_read_and_checked(self):
        import io
        import zipfile
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as zf:
            zf.writestr("ablmod.img", self.ABL)
        (self.td / "image").mkdir(parents=True, exist_ok=True)
        (self.td / "image" / "ablmod.zip").write_bytes(buf.getvalue())
        import bookedos
        img = bookedos.resolve_unlock_abl(S.Ui(), self.td / "image")       # no fetch: it must find the local zip
        self.assertEqual(img, self.ABL)

    def test_a_tampered_local_image_is_refused(self):
        import bookedos
        (self.td / "image").mkdir(parents=True, exist_ok=True)
        (self.td / "image" / "ablmod.img").write_bytes(self.ABL + b"x")
        with self.assertRaises(bookedos.Abort):
            bookedos.resolve_unlock_abl(S.Ui(), self.td / "image")

    def test_a_malformed_zip_is_a_clean_refusal(self):
        import bookedos
        (self.td / "image").mkdir(parents=True, exist_ok=True)
        (self.td / "image" / "ablmod.zip").write_bytes(b"PK\x03\x04 truncated garbage")
        with self.assertRaises(bookedos.Abort):
            bookedos.resolve_unlock_abl(S.Ui(), self.td / "image")

    def test_a_damaged_or_unusual_zip_is_a_clean_refusal(self):
        import io
        import zipfile
        import bookedos

        def made(method, name="ablmod.img"):
            buf = io.BytesIO()
            with zipfile.ZipFile(buf, "w", method) as zf:
                zf.writestr(name, hashlib.sha256(b"x").digest() * 64)
            return bytearray(buf.getvalue())
        damaged = made(zipfile.ZIP_DEFLATED)
        at = 30 + len("ablmod.img")                        # only the member's own data; the directory stays whole
        damaged[at:at + 8] = b"\xff" * 8
        self.assertEqual(zipfile.ZipFile(io.BytesIO(bytes(damaged))).namelist(), ["ablmod.img"])
        name = made(zipfile.ZIP_DEFLATED, "\u00e9.img")
        name = name.replace("\u00e9".encode(), b"\xff\xfe")
        cases = {"damaged data": damaged, "a name that is not text": name, "bzip2": made(zipfile.ZIP_BZIP2),
                 "lzma": made(zipfile.ZIP_LZMA)}
        for what, raw in cases.items():
            with self.subTest(what), self.assertRaises(bookedos.Abort):
                bookedos._abl_from_zip(bytes(raw))

    # ---- the optional restore ----
    def bootloader(self, disk, where):
        return [disk.read(*where[n]) for n in ("abl_a", "abl_b")]

    def unlocked_with_the_modified_one(self, got, sess, disk, where):
        """The optional writing back never began: the unlock stands, nothing blocks Install, and no restart was forced."""
        self.assertEqual(got, "unlocked")
        self.assertEqual(sess.writes, 2, "only the two writes of the unlock itself")
        self.assertTrue(self.wrote_abl(disk, where))
        self.assertFalse(self.mark_in_backup(), "a whole tablet must not stay marked partly written")

    def test_optional_restore_puts_the_original_bootloader_back_from_the_backup(self):
        disk, where = S.stock("_b", unlocked=0)
        original = self.bootloader(disk, where)
        got, ui, sess, u = self.unlock(disk, where, yes_to=True)
        self.assertEqual(got, "unlocked", "\n".join(ui.lines[-12:]))
        self.assertIn("restored", u.done)
        self.assertFalse(self.mark_in_backup(), "the mark must be cleared once the original is verified back")
        self.assertEqual(self.bootloader(disk, where), original, "both whole partitions must be as they were")
        self.assertEqual((sess.writes, sess.resets), (4, 2))

    def test_a_restore_cut_off_while_writing_is_a_failure_and_keeps_the_mark(self):
        for after in (2, 3):
            with self.subTest(after=after):
                disk, where = S.stock("_b", unlocked=0)
                sess = S.Session(disk, lose_after_writes=after)
                got, ui, sess, u = self.unlock(disk, where, yes_to=True, sess=sess)
                self.assertEqual((got, sess.resets), ("", 1))
                self.assertTrue(self.mark_in_backup())
                self.assertIn(f"Choose Restore and pick {u.backup}", " | ".join(ui.bads))
                self.assertNotIn("run Install", "\n".join(ui.lines))
                shutil.rmtree(self.td / "backups")

    def test_a_restore_that_reads_back_wrong_is_a_failure_and_keeps_the_mark(self):
        class Flips(S.Session):
            def program(self, off, data):
                super().program(off, data if self.writes < 3 else b"\0" + bytes(data)[1:])
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, yes_to=True, sess=Flips(disk))
        self.assertEqual((got, sess.resets, sess.to_edl), ("", 1, 1))
        self.assertTrue(self.mark_in_backup())

    def test_restore_does_not_write_or_restart_into_a_waiting_command(self):
        """Round 3 finding 4: a factory reset asked for since the unlock, or a misc that cannot be read."""
        from test_gpt_state import VAB_IDLE_431
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, yes_to=True, on_edl=lambda: disk.write(
            where["misc"][0], make_misc(cmd=b"boot-recovery", vab=VAB_IDLE_431)))
        self.unlocked_with_the_modified_one(got, sess, disk, where)
        self.assertEqual(sess.resets, 1, "no restart into the command")
        self.assertIn("NOT restarted", " | ".join(ui.bads))
        self.assertNotIn("nothing was changed", " | ".join(ui.lines[-8:]))
        shutil.rmtree(self.td / "backups")
        disk, where = S.stock("_b", unlocked=0)
        seen = {"n": 0}

        def clean_then_unreadable(*a, **k):      # clean at connect and the pre-write re-check (finding 5); the restore
            seen["n"] += 1                       # finds misc unreadable and refuses, but the unlock itself still stands
            return False if seen["n"] <= 2 else None
        with mock.patch.object(anyfw, "command_waiting", side_effect=clean_then_unreadable):
            got, ui, sess, u = self.unlock(disk, where, yes_to=True)
        self.unlocked_with_the_modified_one(got, sess, disk, where)
        self.assertEqual(sess.resets, 1)

    def test_restore_refuses_any_changed_partition_table(self):
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where)                    # declined: a backup now exists
        self.assertEqual(got, "unlocked")
        path = self.backups()[0] / "manifest.json"
        kept = path.read_text()
        for name in ("abl_a", "misc"):
            m = json.loads(kept)
            m["gpt"][name]["offset"] += 8192
            path.write_text(json.dumps(m))
            before, ui.lines[:] = disk.copy(), []
            self.assertFalse(u._restore_abl(), name)
            self.assertIn("partition table differs", " | ".join(ui.lines), name)
            self.assertTrue(disk.same(before), name)
            self.assertFalse(u.restore_failed, name)

    def test_a_damaged_backup_is_not_written_and_not_promised(self):
        disk, where = S.stock("_b", unlocked=0)
        real, calls = anyfw.takecapture.reopen_check, []

        def later_damaged(*a, **kw):                     # sound when it was made, damaged by the time it is needed
            calls.append(1)
            if len(calls) > 1:
                raise anyfw.takecapture.CaptureError("part 0 is damaged")
            return real(*a, **kw)
        with mock.patch.object(anyfw.takecapture, "reopen_check", later_damaged):
            got, ui, sess, u = self.unlock(disk, where, yes_to=True)
        self.unlocked_with_the_modified_one(got, sess, disk, where)
        text = "\n".join(ui.lines)
        self.assertIn("Do not count on this backup", text)
        self.assertNotIn("choose Restore and pick", text)

    # ---- the fourth review ----
    def real_edl(self, bus, sent, probes, reboot_edl_ok=True):
        """The installer's own wait for EDL mode, over a pretend bus: bus() is the serial adb lists (or none), probes what
        USB shows, look by look (the last one stays). reboot_edl_ok=False: `adb reboot edl` answers with an error even
        though the tablet switched (a lost acknowledgement)."""
        import bookedos

        def adb(args):
            if args == ["devices"]:
                return "List of devices attached\n" + (f"{bus()}\tdevice\n" if bus() else "")
            if args[-2:] == ["reboot", "edl"]:
                sent.append(args[1])
                return "" if reboot_edl_ok else "error: closed\n"
            return "onyx\n" if args[-1] == "ro.product.brand" else ""
        e = bookedos.Edl(types.SimpleNamespace(os="darwin"), S.Ui(), runner=lambda *a: (0, ""))
        e.adb_runner = adb
        seq = list(probes)
        e.present = lambda: seq.pop(0) if len(seq) > 1 else seq[0]
        return e

    ADB_ON, EDL_ON = {"adb": True}, {"edl": True, "edl_count": 1}

    def test_another_tablet_that_arrives_in_edl_mode_is_not_touched(self):
        """Finding 1: the tablet that was sent into EDL mode is gone and another Go 7 is there instead."""
        for there, want in (("aaaa1111", ""), (self.SER, "unlocked")):
            with self.subTest(sent=there):
                disk, where = S.stock("_b", unlocked=0)
                before, sent = disk.copy(), []
                with mock.patch("bookedos.time.sleep"), mock.patch("bookedos.diag.device", return_value=[]):
                    got, ui, sess, u = self.unlock(disk, where, edl=self.real_edl(lambda: there, sent, [self.ADB_ON] * 2 + [self.EDL_ON]),
                                                     fb_serial=there)
                self.assertEqual(got, want, "\n".join(ui.lines[-15:]))
                self.assertEqual(sent, [there])
                if not want:
                    self.nothing_written(sess, disk, before)
                    self.assertIn("does not fit the Android serial number of the tablet that was sent there", " | ".join(ui.bads))

    def test_a_wait_after_our_own_command_sends_no_other_tablet(self):
        """Finding 4: while the restore waits for its tablet, another one on adb must get no command."""
        for switch, want in ((True, ["cccc3333"]), (False, [])):
            sent = []
            e = self.real_edl(lambda: "cccc3333", sent, [self.ADB_ON, self.EDL_ON])
            with mock.patch("bookedos.time.sleep"), mock.patch("bookedos.diag.device", return_value=[]):
                self.assertTrue(e.wait(switch=switch))
            self.assertEqual(sent, want)
        asked = []
        edl = types.SimpleNamespace(sent_serial="", wait=lambda **kw: asked.append(kw) or True)
        disk, where = S.stock("_b", unlocked=0)
        self.unlock(disk, where, yes_to=True, edl=edl)
        self.assertEqual(asked, [{}, {"timeout": anyfw.Unlock.EDL_RETURN_WAIT, "switch": False}])

    def test_a_backups_folder_that_cannot_be_looked_at_is_not_an_empty_one(self):
        """Finding 2: Path.is_dir() answers False there on newer Pythons, and a mark inside was passed over."""
        root = self.td / "backups"
        real = os.stat
        for err in (PermissionError(13, "no"), OSError(5, "I/O")):
            def bad(p, *a, **kw):
                if str(p) == str(root):
                    raise err
                return real(p, *a, **kw)
            disk, where = S.stock("_b", unlocked=1)
            with self.subTest(err=err), mock.patch("os.stat", bad):
                with self.assertRaises(OSError):
                    anyfw.outstanding(root, "214:1")
                got, ui, sess, u = self.unlock(disk, where)
                self.assertFalse(u.cleared)
                self.assertEqual((sess.writes, sess.resets), (0, 0), "\n".join(ui.lines[-8:]))
        self.assertIsNone(anyfw.outstanding(self.td / "not there", "214:1"))

    def test_a_busy_loader_is_not_told_to_start_while_a_mark_exists(self):
        """Finding 3: before the tablet said who it is, a mark in any backup rules the POWER advice out."""
        import bookedos
        for marked in (False, True):
            root = self.td / f"b{marked}"
            (root / "one").mkdir(parents=True)
            if marked:
                (root / "one" / self.MARK).write_bytes(b"x")
            for said in ("the flashing loader did not start", "the device is already running a flashing loader"):
                job = anyfw.Install(types.SimpleNamespace(loader="l", usb_probe=dict), S.Ui(), S.Edl(), self.td, root, {}, None, "", 0, 0, "")
                with mock.patch.object(anyfw.sessmod, "Session") as sess, self.assertRaises(anyfw.Stop) as stop:
                    sess.return_value.open.side_effect = anyfw.sessmod.SessionError(said)
                    job._open()
                text = str(stop.exception)
                self.assertEqual("until it restarts, then start again" in text, not marked)
                self.assertEqual("do NOT let it start" in text and bookedos.CABLE_STEPS in text, marked)

    def test_only_the_exact_model_is_a_go7(self):
        """Finding 5: a name that merely holds Go7 is another model, also with the right serial."""
        for model in ("Go7Color", "Go 7 Plus", "XGo7", "GoColor7", ""):
            with self.subTest(model=model):
                disk, where = S.stock("_b", unlocked=0)
                got, ui, sess, u = self.unlock(disk, where, model=model)
                self.assertEqual(got, "")
                self.no_destructive_fastboot()
                self.assertNotIn(("adb", ("-s", self.SER, "reboot", "bootloader")), self.seen)

    def test_a_stop_right_after_the_wipe_leaves_no_mark(self):
        """Finding 6: unlocked and wiped, the tablet is whole, whatever stops the rest."""
        class Loud(S.Ui):
            def ok(self, s):
                if "unlock complete" in str(s):
                    raise OSError("screen")
                super().ok(s)
        for what in ("reboot", "words"):
            with self.subTest(stop=what):
                disk, where = S.stock("_b", unlocked=0)
                stop = {"side_effect": KeyboardInterrupt} if what == "reboot" else {"return_value": "asked."}
                with mock.patch.object(anyfw.Unlock, "_fb_reboot", **stop):
                    got, ui, sess, u = self.unlock(disk, where, ui=Loud(words=("UNLOCK",)) if what == "words" else None)
                self.assertEqual(got, "unlocked")
                self.assertFalse(u.marked)
                self.assertFalse((u.backup / self.MARK).exists())
                self.assertNotIn("counts as partly written", "\n".join(ui.lines))

    def test_a_stop_between_the_restores_mark_and_its_first_write_leaves_no_mark(self):
        disk, where = S.stock("_b", unlocked=0)
        real, calls = anyfw.mark_unfinished, []

        def stopped(folder, unit):
            real(folder, unit)
            calls.append(folder)
            if len(calls) == 2:
                raise KeyboardInterrupt
        with mock.patch.object(anyfw, "mark_unfinished", stopped):
            got, ui, sess, u = self.unlock(disk, where, yes_to=True)
        self.assertEqual(len(calls), 2)
        self.assertTrue(self.wrote_abl(disk, where), "the original bootloader must not have been touched")
        self.assertFalse(self.mark_in_backup())

    def test_a_backup_restore_would_refuse_is_never_recommended(self):
        """Finding 7: a whole run whose tablet no longer fits the backup, and one whose mark cannot be removed as well."""
        real = anyfw.gptcheck.read_gpt

        def moved(read, size):
            g = real(read, size)
            if u_box and u_box[0].wiped_ok:
                g = {**g, "entries": [{**e, "size": e["size"] + (512 if e["name"] == "misc" else 0)} for e in g["entries"]]}
            return g
        u_box, init = [], anyfw.Unlock.__init__

        def kept(me, *a, **kw):
            init(me, *a, **kw)
            u_box.append(me)
        remove = anyfw.txlog.remove

        def read_only(p):
            if Path(p).name == self.MARK:
                raise OSError("read-only")
            remove(p)
        for stuck in (False, True):
            with self.subTest(mark_stuck=stuck):
                disk, where = S.stock("_b", unlocked=0)
                u_box.clear()
                gone = mock.patch.object(anyfw.txlog, "remove", read_only) if stuck else contextlib.nullcontext()
                with mock.patch.object(anyfw.Unlock, "__init__", kept), mock.patch.object(anyfw.gptcheck, "read_gpt", moved), gone:
                    got, ui, sess, u = self.unlock(disk, where, yes_to=True)
                text = "\n".join(ui.lines)
                self.assertIn("partition table differs", text)
                self.assertTrue(u.backup_bad)
                tail = text[text.index("partition table differs"):]
                self.assertNotIn("choose Restore and pick", tail)
                self.assertNotIn("puts everything back", tail)
                self.assertEqual("cannot be used for a Restore" in tail, stuck)

    def test_unknown_outcomes_are_said_to_be_unknown(self):
        """Finding 8: the check that fails after the unlock commands does not prove the data is still there."""
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, info_ok=False, fb_reboot_ok=False)
        text = "\n".join(ui.lines)
        self.assertIn("this installer did not erase personal data", text)
        self.assertIn("is not known", text)
        self.assertNotIn("NOT erased", text)
        self.assertNotIn("did not take", text.lower())

    def test_restore_does_not_send_another_device_into_edl(self):
        disk, where = S.stock("_b", unlocked=0)
        ui = self.asked(("original bootloader back",))
        edl = []
        got, ui, sess, u = self.unlock(disk, where, ui=ui, on_edl=lambda: edl.append(1),
                                       adb_serial=lambda: "OTHER" if ui.questions else self.SER)
        self.unlocked_with_the_modified_one(got, sess, disk, where)
        self.assertEqual(edl, [])
        self.assertIn("does not have this tablet's serial number", "\n".join(ui.lines))

    def test_restore_refuses_a_different_tablet(self):
        disk, where = S.stock("_b", unlocked=0)
        other, _ = S.stock("_b", unlocked=1)
        sess_a = S.Session(disk, unit="214:aaaaaaaaaa")
        sess_b = S.Session(other, unit="214:bbbbbbbbbb")
        before_other = other.copy()
        calls = {"n": 0}

        def factory(unit=""):
            calls["n"] += 1
            return S.connect(sess_a if calls["n"] == 1 else sess_b)(unit)      # the restore gets a different unit

        got, ui, sess, u = self.unlock(disk, where, yes_to=True, sess=sess_a, factory=factory)
        self.unlocked_with_the_modified_one(got, sess_a, disk, where)
        self.assertNotIn("restored", u.done)
        self.assertTrue(other.same(before_other), "the second tablet's storage must be untouched")

    def test_a_stop_at_the_restore_question_leaves_a_whole_unmarked_tablet(self):
        class Stops(S.Ui):
            def yes(self, prompt, default="y"):
                raise KeyboardInterrupt
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, ui=Stops(words=("UNLOCK",)))
        self.unlocked_with_the_modified_one(got, sess, disk, where)

    # ---- the fifth review ----
    def test_a_refused_reboot_ack_still_binds_the_tablet_identity(self):
        """Finding 1 (round 5): the reboot-into-EDL command is answered with an error, but the tablet switched anyway
        and a DIFFERENT Go 7 is now in EDL mode. The identity was bound before the command, so the swap is still caught
        and the stranger is held in EDL, not restarted."""
        for there, want in (("aaaa1111", ""), (self.SER, "unlocked")):
            with self.subTest(sent=there):
                disk, where = S.stock("_b", unlocked=0)
                before, sent = disk.copy(), []
                edl = self.real_edl(lambda: there, sent, [self.ADB_ON] * 2 + [self.EDL_ON], reboot_edl_ok=False)
                with mock.patch("bookedos.time.sleep"), mock.patch("bookedos.diag.device", return_value=[]):
                    got, ui, sess, u = self.unlock(disk, where, edl=edl, fb_serial=there)
                self.assertEqual(sent, [there])
                self.assertEqual(got, want, "\n".join(ui.lines[-15:]))
                if not want:
                    self.nothing_written(sess, disk, before)
                    said = " | ".join(ui.bads)
                    self.assertIn("does not fit the Android serial number of the tablet that was sent there", said)
                    self.assertEqual(sess.resets, 0, "the swapped tablet must not be restarted")
                    self.assertEqual(sess.to_edl, 1, "it was not sent back to wait in EDL mode")
                    self.assertNotIn("it is not known whether it is partly written", said)

    def test_install_and_back_up_refuse_a_swapped_tablet(self):
        """Finding 2 (round 5): Android was told to switch one tablet into EDL mode; a different Go 7 arrives. Install
        and Back up, which open whatever is in EDL mode, must not write or restart it."""
        for job in ("install", "backup"):
            with self.subTest(job=job):
                disk, where = S.stock("_a")
                before = disk.copy()
                sess = S.Session(disk, unit="214:4242424242")          # board serial fcde41b2
                edl = types.SimpleNamespace(sent_serial="aaaa1111", wait=lambda **k: True)
                ui = S.Ui()
                if job == "install":
                    img, _ = self.kit(where, disk.size)
                    got = anyfw.Install(S.Env(), ui, edl, img, self.td / "backups", {KID: DER}, None, "", 0, 0, "gate",
                                        session_factory=S.connect(sess), confirmed=True).run()
                    self.assertEqual(got, "")
                else:
                    got = anyfw.BackupJob(S.Env(), ui, edl, self.td / "backups", None, "", 0, 0, "gate",
                                          session_factory=S.connect(sess)).run()
                    self.assertIsNone(got)
                self.assertEqual((sess.writes, sess.resets), (0, 0), "\n".join(ui.lines[-8:]))
                self.assertTrue(disk.same(before))
                said = " | ".join(ui.bads)
                self.assertIn("does not fit the Android serial number of the tablet that was sent there", said)
                # one tablet whose Android serial is not its storage chip's gives the same refusal (the modified
                # bootloader's serial was never read): the words name that, and the way on, and blame no second tablet
                self.assertIn("a modified bootloader can do that", said)
                self.assertIn("already waiting in EDL mode is used as it is", said)
                self.assertNotIn("is not the one", said)
                self.assertEqual((sess.to_edl, sess.closed), (1, 1), "it was not sent back to wait in EDL mode")

    def test_after_a_swap_refusal_the_waiting_tablet_is_used_as_it_is(self):
        """The way on that the refusal names: the tablet waits in EDL mode, so the next try sends nothing from Android
        (Edl.wait clears sent_serial) and goes ahead. Until 2026-12-25 the loader was left running and every next try
        ended in "hold POWER" and the same refusal."""
        disk, where = S.stock("_a")
        sess = S.Session(disk, unit="214:4242424242")
        edl = types.SimpleNamespace(sent_serial="aaaa1111", wait=lambda **k: True)
        self.assertIsNone(anyfw.BackupJob(S.Env(), S.Ui(), edl, self.td / "backups", None, "", 0, 0, "gate",
                                          session_factory=S.connect(sess)).run())
        edl.sent_serial = ""                       # what Edl.wait leaves when it found the tablet already in EDL mode
        again = S.Session(disk, unit="214:4242424242")
        dest = anyfw.BackupJob(S.Env(), S.Ui(), edl, self.td / "backups", None, "", 0, 0, "gate",
                               session_factory=S.connect(again)).run()
        self.assertTrue(dest and (dest / "manifest.json").is_file())

    def test_a_marked_tablet_is_told_to_restore_even_when_the_serial_differs(self):
        """The look for the unfinished mark comes first: a partly written tablet is never told it may be started."""
        disk, where = S.stock("_a")
        got, ui, sess = self.install(disk, where, "_a", lose_after_writes=3)
        self.assertEqual(got, "")
        again = S.Session(disk, unit=self.unit)
        edl = types.SimpleNamespace(sent_serial="aaaa1111", wait=lambda **k: True)
        ui = S.Ui()
        self.assertIsNone(anyfw.BackupJob(S.Env(), ui, edl, self.td / "backups", None, "", 0, 0, "gate",
                                          session_factory=S.connect(again)).run())
        said = " | ".join(ui.bads)
        self.assertIn("this tablet is partly written", said)
        self.assertNotIn("hold its POWER button", said)
        self.assertEqual(again.resets, 0)

    def external_restore_cut_off(self, changed=4096):
        """A backup made in the kit and moved to another drive, a tablet that differs from it, and a Restore from there
        that loses the tablet at the read-back of its first write: the write landed. Returns (disk, where, away, unit)."""
        import shutil as sh
        disk, where = S.stock("_a")
        sess = S.Session(disk)
        older = anyfw.BackupJob(S.Env(), S.Ui(), S.Edl(), self.td / "backups", None, "", 0, 0, "gate",
                                session_factory=S.connect(sess)).run()
        away = self.td / "elsewhere" / older.name
        away.parent.mkdir()
        sh.move(str(older), str(away))
        disk.write(where["metadata"][0], b"\x00" * changed)            # something for Restore to write back
        rs = S.Session(disk, unit=sess.unit, lose_read=(1, 1))          # the first write's read-back loses the tablet
        ok = anyfw.Recover(S.Env(), S.Ui(), S.Edl(), away, None, "", 0, 0, session_factory=S.connect(rs),
                           roots=[self.td / "backups"]).run()
        self.assertFalse(ok)
        self.assertEqual(rs.resets, 0)
        return disk, where, away, sess.unit

    def kit_markers(self):
        return sorted(p for p in (self.td / "backups").iterdir() if p.name.startswith("restore-unfinished-"))

    def test_an_interrupted_external_restore_marks_the_kit(self):
        """Finding 3 (round 5): a Restore from a backup on another drive stops partway. Install and Back up in the kit,
        which look only in the kit, must still see the tablet is partly written, and name the backup that finishes it:
        the kit's marker is no backup and is not in Restore's list (review 2026-12-25)."""
        import bookedos
        disk, where, away, unit = self.external_restore_cut_off()
        marker = anyfw.outstanding(self.td / "backups", unit)
        self.assertIsNotNone(marker, "the kit did not learn the restore stopped")
        self.assertTrue(anyfw.any_mark(self.td / "backups"))
        got, iui, isess = self.install(disk, where, "_a")
        self.assertEqual((got, isess.writes, isess.resets), ("", 0, 0), "\n".join(iui.lines[-8:]))
        said = "\n".join(iui.lines)
        self.assertIn(f"(backup {away.resolve()})", said)
        self.assertNotIn(marker.name, said)
        # neither the marker's name nor anything shown holds the tablet's serial number (it lands in the log)
        self.assertNotIn(anyfw.board_serial(unit), marker.name + said)
        self.assertNotIn(unit.split(":")[1], marker.name)
        self.assertEqual(bookedos.find_backups([self.td / "backups"]), [], "the marker is offered as a backup")

    def test_a_finished_external_restore_always_clears_the_kit(self):
        """The blocker of the 2026-12-25 review: the cut-off Restore's write had landed, so the next Restore from the
        same backup has nothing left to write. It succeeds, and it must take the kit's marker away, although this run
        never made it; until then Install, Back up and Unlock refused a whole tablet for good."""
        disk, where, away, unit = self.external_restore_cut_off()
        self.assertEqual(len(self.kit_markers()), 1)
        rs = S.Session(disk, unit=unit)
        ui = S.Ui()
        ok = anyfw.Recover(S.Env(), ui, S.Edl(), away, None, "", 0, 0, session_factory=S.connect(rs),
                           roots=[self.td / "backups"]).run()
        self.assertTrue(ok, "\n".join(ui.lines[-8:]))
        self.assertEqual((rs.writes, rs.resets), (0, 1), "the second Restore was meant to find nothing to write")
        self.assertEqual(self.kit_markers(), [])
        self.assertIsNone(anyfw.outstanding(self.td / "backups", unit))
        self.assertFalse((away / self.MARK).exists())
        dest = anyfw.BackupJob(S.Env(), S.Ui(), S.Edl(), self.td / "backups", None, "", 0, 0, "gate",
                               session_factory=S.connect(S.Session(disk, unit=unit))).run()
        self.assertTrue(dest, "Back up still refuses a tablet whose Restore finished")

    def test_a_copy_of_the_backup_in_the_kit_clears_the_marker_too(self):
        """The owner copies the backup into the kit and restores from there: the same backup (the same manifest), so the
        kit's marker for it goes, though the copy sits under the kit and this run places no marker of its own."""
        import shutil as sh
        disk, where, away, unit = self.external_restore_cut_off(changed=8192)
        disk.write(where["metadata"][0] + 4096, b"\x11" * 4096)        # still something left to put back
        here = self.td / "backups" / away.name
        sh.copytree(str(away), str(here))
        (here / self.MARK).unlink()
        rs = S.Session(disk, unit=unit)
        ok = anyfw.Recover(S.Env(), S.Ui(), S.Edl(), here, None, "", 0, 0, session_factory=S.connect(rs),
                           roots=[self.td / "backups"]).run()
        self.assertTrue(ok)
        self.assertGreater(rs.writes, 0)
        self.assertEqual(self.kit_markers(), [])
        self.assertIsNone(anyfw.outstanding(self.td / "backups", unit))

    def test_a_kit_backup_named_by_a_roundabout_path_places_no_marker(self):
        """The chosen backup IS in the kit, only its path is typed through another folder: no marker beside it."""
        disk, where = S.stock("_a")
        sess = S.Session(disk)
        kit = self.td / "backups"
        older = anyfw.BackupJob(S.Env(), S.Ui(), S.Edl(), kit, None, "", 0, 0, "gate", session_factory=S.connect(sess)).run()
        disk.write(where["metadata"][0], b"\x00" * 4096)
        (self.td / "x").mkdir()
        roundabout = self.td / "x" / ".." / "backups" / older.name
        rs = S.Session(disk, unit=sess.unit, lose_read=(1, 1))
        self.assertFalse(anyfw.Recover(S.Env(), S.Ui(), S.Edl(), roundabout, None, "", 0, 0, session_factory=S.connect(rs),
                                       roots=[kit]).run())
        self.assertEqual(self.kit_markers(), [])
        self.assertEqual(anyfw.outstanding(kit, sess.unit), older)

    def test_another_backup_s_restore_leaves_the_marker_and_says_the_way_past(self):
        """A Restore of ANOTHER backup of this tablet finishes: the marker for the first one stays, as another backup's
        mark does, and the owner is told what it is and how to be rid of it (that first backup may be gone for good)."""
        disk, where, away, unit = self.external_restore_cut_off()
        marker = self.kit_markers()[0]
        import shutil as sh
        other = self.td / "second-drive" / "another"
        other.parent.mkdir()
        sh.copytree(str(away), str(other))
        (other / self.MARK).unlink()
        m = json.loads((other / "manifest.json").read_text())
        m["created_utc"] = "2020-01-01T00:00:00Z"                       # another backup: another manifest
        (other / "manifest.json").write_text(json.dumps(m))
        ui = S.Ui()
        rs = S.Session(disk, unit=unit)
        with mock.patch.object(anyfw.takecapture, "reopen_check"):
            ok = anyfw.Recover(S.Env(), ui, S.Edl(), other, None, "", 0, 0, session_factory=S.connect(rs),
                               roots=[self.td / "backups"]).run()
        self.assertTrue(ok, "\n".join(ui.lines[-8:]))
        self.assertEqual(self.kit_markers(), [marker])
        said = "\n".join(ui.lines)
        self.assertIn(str(away.resolve()), said)
        self.assertIn(f"delete the folder {marker} by hand", said)

    def test_a_kit_that_cannot_be_written_does_not_stop_the_restore(self):
        """The kit's marker is an extra: a kit drive that takes no file leaves the chosen backup's own mark standing."""
        real = anyfw.put_mark

        def refuse(p, text):
            if Path(p).parent.name.startswith("restore-unfinished-"):
                raise OSError("read-only")
            real(p, text)
        with mock.patch.object(anyfw, "put_mark", refuse):
            disk, where, away, unit = self.external_restore_cut_off()
        self.assertTrue((away / self.MARK).exists())
        self.assertFalse(any((d / self.MARK).exists() for d in self.kit_markers()))

    def test_a_mark_that_could_not_be_saved_for_sure_is_taken_away_again(self):
        """Windows refuses the folder's flush after the file is in place: the caller writes nothing to the tablet then,
        so the half-made mark must not stay and hold a whole tablet."""
        folder = self.td / "bk"
        folder.mkdir()
        with mock.patch.object(anyfw.txlog, "_flush_dir", side_effect=anyfw.txlog.DurabilityError("cannot flush")), \
                self.assertRaises(anyfw.txlog.DurabilityError):
            anyfw.mark_unfinished(folder, "214:1")
        self.assertFalse((folder / self.MARK).exists())
        (folder / self.MARK).write_bytes(b"an older mark\n")           # one that was there before is never touched
        anyfw.mark_unfinished(folder, "214:1")
        self.assertEqual((folder / self.MARK).read_bytes(), b"an older mark\n")

    def test_restore_busy_loader_scans_all_roots_for_a_mark(self):
        """Finding 4 (round 5): the chosen backup is on another drive while a mark sits in the kit. A busy loader (the
        tablet cannot say who it is) must still see that mark and give the cable+Restore advice, not POWER. Run through
        Restore itself: the fix is Restore handing its roots to the connection it opens (review 2026-12-25: the test
        built that connection by hand and passed with the fix taken out)."""
        import shutil as sh
        import bookedos
        disk, where = S.stock("_a")
        sess = S.Session(disk)
        kit = self.td / "backups"
        older = anyfw.BackupJob(S.Env(), S.Ui(), S.Edl(), kit, None, "", 0, 0, "gate", session_factory=S.connect(sess)).run()
        away = self.td / "away" / older.name
        away.parent.mkdir()
        sh.move(str(older), str(away))
        (kit / "another-tablet").mkdir()
        (kit / "another-tablet" / self.MARK).write_bytes(anyfw.Recover.NOTE + b"unit: 214:77\n")    # surely not this unit's
        ui = S.Ui(words=("RESTORE",))
        env = S.Env()
        env.loader, env.usb_probe = "l", dict
        with mock.patch.object(anyfw.sessmod, "Session") as made:
            made.return_value.open.side_effect = anyfw.sessmod.SessionError("the device is already running a flashing loader")
            ok = anyfw.Recover(env, ui, S.Edl(), away, None, "", 0, 0, roots=[kit]).run()
        self.assertFalse(ok)
        said = "\n".join(ui.lines)
        self.assertIn("do NOT let it start", said)
        self.assertNotIn("Hold the tablet's POWER button", said)

    def test_a_command_set_after_the_backup_stops_before_any_write(self):
        """Finding 5 (round 5): misc is clean when the tablet connects but changes during the long backup. Unlock looks
        again right before the first write and refuses. The tablet is not restarted on that doubt even when a later look
        at misc finds no command, the backup is not named as the way back (one of the two reads is wrong), and nobody is
        told a command "was there before this installer": none was seen."""
        disk, where = S.stock("_b", unlocked=0)
        real_take = anyfw.takecapture.take

        def take(s, dest, d, tool, **kw):
            out = real_take(s, dest, d, tool, **kw)
            disk.write(where["misc"][0], b"\xAA" * 64)                  # misc changes after the backup is made and checked
            return out
        with mock.patch.object(anyfw.takecapture, "take", take), mock.patch.object(anyfw, "command_waiting", return_value=False):
            got, ui, sess, u = self.unlock(disk, where)
        self.assertEqual(got, "")
        self.assertEqual(sess.writes, 0)
        self.assertFalse(self.wrote_abl(disk, where))
        self.assertEqual(sess.resets, 0, "a tablet whose misc read two ways must not be restarted")
        said = "\n".join(ui.lines)
        self.assertIn("misc did not read the same as in the backup", said)
        self.assertTrue(u.backup_bad)
        self.assertNotIn("choose Restore and pick", said)
        self.assertNotIn("It was there before this installer", said)

    def test_a_command_seen_only_at_the_second_look_stops_before_any_write(self):
        """The second part of finding 5: misc equals the backup, and the look for a waiting command right before the
        first write says one is there (True) or cannot say (None). Nothing is written and the tablet is not restarted."""
        for second, words in ((True, "is waiting on it"), (None, "could not be read to rule out")):
            with self.subTest(second=second):
                disk, where = S.stock("_b", unlocked=0)
                looks = []

                def waiting(s, harmless=None):
                    looks.append(1)
                    return False if len(looks) != 2 else second          # clean at the start, not at the second look
                with mock.patch.object(anyfw, "command_waiting", waiting):
                    got, ui, sess, u = self.unlock(disk, where)
                self.assertEqual(got, "")
                self.assertEqual((sess.writes, sess.resets), (0, 0), "\n".join(ui.lines[-8:]))
                self.assertFalse(self.mark_in_backup())
                said = "\n".join(ui.lines)
                self.assertIn("is now waiting", said)
                self.assertIn(words, said)
                self.assertFalse(u.backup_bad)                           # this backup is sound and stays the way back
                for d in self.backups():
                    import shutil as sh
                    sh.rmtree(d)

    def test_a_backup_unreadable_at_the_misc_check_is_not_recommended(self):
        """Review 2026-12-25: the backup reopened and its lock state read, then its misc cannot be read. It is never
        named as the way back, exactly as one that cannot be reopened."""
        disk, where = S.stock("_b", unlocked=0)
        realcap, moff = anyfw.capmod.Capture, where["misc"][0]

        class Cap(realcap):
            def read(self, off, n):
                if off == moff:
                    raise OSError("the capture cannot be read")
                return super().read(off, n)
        with mock.patch.object(anyfw.capmod, "Capture", Cap):
            got, ui, sess, u = self.unlock(disk, where)
        self.assertEqual(got, "")
        self.assertEqual(sess.writes, 0)
        self.assertTrue(u.backup_bad)
        said = "\n".join(ui.lines)
        self.assertIn("could not be read to check it", said)
        self.assertNotIn("choose Restore and pick", said)
        self.assertNotIn("The whole-tablet backup is", said)

    def test_stops_after_the_write_say_restore_and_nothing_else(self):
        """Review 2026-12-25: with the modified bootloader written the mark holds the tablet for a Restore, whether or
        not it starts. No stop may say "run Unlock again" or "if it does not start" before that."""
        for why, kw in (("no adb", {"present": "none"}), ("two on adb", {"present": "two"}), ("not a Go 7", {"model": "Palma"}),
                        ("no fastboot", {"reboot_ok": False})):
            with self.subTest(why=why):
                disk, where = S.stock("_b", unlocked=0)
                got, ui, sess, u = self.unlock(disk, where, **kw)
                self.assertEqual(got, "")
                self.assertTrue(self.wrote_abl(disk, where) and self.mark_in_backup())
                said = "\n".join(ui.lines)
                self.assertNotIn("If it does not start", said)
                self.assertNotIn("does not start, choose", said)
                self.assertIn("The modified bootloader is on this tablet", said)
                self.assertIn("whether or not the tablet starts", said)
                self.assertIn(f"Choose Restore and pick {u.backup}", said)
                self.assertLess(said.index("Choose Restore and pick"), said.index("run Unlock again"))
                import shutil as sh
                for d in self.backups():
                    sh.rmtree(d)

    def test_an_unlock_without_a_confirmed_erase_says_restore_locks_it_again(self):
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, erase_ok=False)
        self.assertEqual(got, "")
        said = "\n".join(ui.lines)
        self.assertIn("erase of personal data was not confirmed", said)
        self.assertIn("That LOCKS the bootloader again; run Unlock again after it", said)

    def test_a_device_this_computer_may_not_open_is_called_that(self):
        """Linux lists a fastboot device it has no permission for as "no permissions; see [...]" where the serial goes."""
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, fb_serial="no permissions; see [http://developer.android.com/tools/device.html]")
        self.assertEqual(got, "")
        self.no_destructive_fastboot()
        said = "\n".join(ui.lines)
        self.assertIn("this computer is not allowed to use it", said)
        self.assertNotIn("does not have this tablet's serial number", said)

    def test_the_owner_is_told_about_fastboot_before_typing_the_word(self):
        """Nothing can prove before the write that this computer sees a tablet in fastboot mode: it is said up front."""
        disk, where = S.stock("_b", unlocked=0)
        got, ui, sess, u = self.unlock(disk, where, words=())
        said = "\n".join(ui.lines)
        self.assertIn("must also be able to see the tablet in FASTBOOT mode", said)
        self.assertEqual(sess.writes, 0)

    def test_a_refused_folder_flush_does_not_keep_the_unlocked_tablet_in_fastboot(self):
        """Windows: the mark's file is removed and only the folder's flush is refused. The restart command that follows
        the clearing must still be sent, and the owner is not told a file is left that is gone."""
        disk, where = S.stock("_b", unlocked=0)
        remove = anyfw.txlog.remove

        def flush_refused(p):
            remove(p)
            if Path(p).name == self.MARK:
                raise anyfw.txlog.DurabilityError("cannot flush folder")
        with mock.patch.object(anyfw.txlog, "remove", flush_refused):
            got, ui, sess, u = self.unlock(disk, where)
        self.assertEqual(got, "unlocked", "\n".join(ui.lines[-10:]))
        self.assertIn(("reboot",), self.fb_cmds)
        self.assertFalse(u.marked)
        self.assertNotIn("could not be removed", "\n".join(ui.lines))

    def test_a_screen_failure_before_the_first_write_leaves_nothing_marked(self):
        """Finding 6 (round 5): the mark goes right before the first byte, after the 'writing ...' line. A console failure
        on that line leaves the tablet untouched and unmarked, with the backup offered."""
        class Loud(S.Ui):
            def info(self, s):
                if "writing the modified bootloader" in str(s):
                    raise OSError("screen")
                self.lines.append(str(s))
        disk, where = S.stock("_b", unlocked=0)
        before = disk.copy()
        got, ui, sess, u = self.unlock(disk, where, ui=Loud(words=("UNLOCK",)))
        self.assertEqual(got, "")
        self.assertEqual(sess.writes, 0)
        self.assertTrue(disk.same(before))
        self.assertFalse(u.marked)
        self.assertFalse(self.mark_in_backup())
        self.assertNotIn("counts as partly written", "\n".join(ui.lines))

    def test_a_backup_that_cannot_be_reopened_is_not_recommended(self):
        """Finding 7 (round 5): the just-made backup cannot be reopened to check it. It is never named as the way back."""
        disk, where = S.stock("_b", unlocked=0)
        realcap, dvoff = anyfw.capmod.Capture, where["devinfo"][0]

        class Cap(realcap):
            def read(self, off, n):
                if off == dvoff and n == 4096:
                    raise OSError("the capture cannot be read")
                return super().read(off, n)
        with mock.patch.object(anyfw.capmod, "Capture", Cap):
            got, ui, sess, u = self.unlock(disk, where)
        self.assertEqual(got, "")
        self.assertFalse(self.wrote_abl(disk, where))
        self.assertTrue(u.backup_bad)
        self.assertIn("could not be reopened", "\n".join(ui.lines))
        self.assertNotIn("choose Restore and pick", "\n".join(ui.lines))

    def test_a_stuck_mark_on_a_whole_unlocked_tablet_does_not_advise_a_restore(self):
        """Finding 8 (round 5): unlocked and wiped, the backup is good, but the mark cannot be removed. The tablet is
        whole; a Restore would put the original locked bootloader back, so it must not be advised."""
        disk, where = S.stock("_b", unlocked=0)
        remove = anyfw.txlog.remove

        def read_only(p):
            if Path(p).name == self.MARK:
                raise OSError("read-only")
            remove(p)
        with mock.patch.object(anyfw.txlog, "remove", read_only):
            got, ui, sess, u = self.unlock(disk, where)                # yes_to False: no restore attempted
        self.assertEqual(got, "unlocked")
        self.assertTrue(u.marked)
        text = "\n".join(ui.lines)
        self.assertIn("unlocked and complete", text)
        self.assertIn("Do NOT choose Restore", text)
        self.assertNotIn("counts as partly written", text)
        self.assertNotIn("puts everything back", text)


if __name__ == "__main__":
    unittest.main()
