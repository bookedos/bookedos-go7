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
import shutil
import sys
import tempfile
import unittest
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


class ALostConnection(Gate):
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

    def test_a_changed_bootloader_inside_its_image(self):
        """abl is in the update package but under no signature this installer can check: its bytes are pinned."""
        disk, where = S.stock("_a")
        self.flip(disk, where["abl_a"][0] + S.OTA_SIZE["abl"] - 1)
        self.refused(disk, where, "_a", ["abl_a", "not the one Onyx 4.3.1 (2026-11-13) ships"])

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

    def test_a_pending_recovery_command(self):
        disk, where = S.stock("_a")
        disk.write(where["misc"][0], b"boot-recovery\0")
        self.refused(disk, where, "_a", "recovery")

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
        self.assertEqual(set(r431[0]["images"]), {"abl", "boot", "dtbo", "modem", "recovery", "vbmeta_system", "xbl"})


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


if __name__ == "__main__":
    unittest.main()
