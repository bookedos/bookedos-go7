# SPDX-License-Identifier: AGPL-3.0-only
"""Installer 3.7: a Go 7 whose storage chip is a little smaller or larger than the unit the profile was made on is
installed (2026-12-03, a user's SCA64G: 122,126,336 sectors against the profile's 122,142,720; all 80 partitions the
same except userdata, 8 MiB shorter, ending the same 33 sectors before the disk's end), while any other difference
still refuses. Backups accept btrfs and XFS, and the backup drive is checked before the tablet is asked for."""
import base64
import errno
import inspect
import io
import json
import os
import sys
import tempfile
import types
import unittest
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(HERE))
import anyfw  # noqa: E402
import bookedos  # noqa: E402
import gptcheck  # noqa: E402
import takecapture  # noqa: E402
import txlog  # noqa: E402

PROFILE = HERE / "payload" / "bookedos-image" / "go7-profile.json"
THEIRS = 122_126_336 * 512
THEIR_USERDATA = 52_839_693_824


def gpt_of(layout_parts: dict, disk: int) -> dict:
    return {"disk_bytes": disk, "by_name": {n: {"offset": o, "size": s} for n, (o, s) in layout_parts.items()}}


class Layout(unittest.TestCase):
    LAYOUT = {"disk_bytes": 1 << 32, "partitions": {"boot": [1 << 20, 1 << 24], "super": [1 << 25, 1 << 30],
                                                     "userdata": [(1 << 30) + (1 << 25), (1 << 32) - (1 << 30) - (1 << 25) - 16896]}}

    def resized(self, delta, userdata_delta=None, **moved):
        parts = {n: list(v) for n, v in self.LAYOUT["partitions"].items()}
        parts["userdata"][1] += delta if userdata_delta is None else userdata_delta
        for n, off in moved.items():
            parts[n][0] = off
        return gpt_of(parts, self.LAYOUT["disk_bytes"] + delta)

    def test_the_same_disk_passes(self):
        gptcheck.check_layout(gpt_of(self.LAYOUT["partitions"], self.LAYOUT["disk_bytes"]), self.LAYOUT)

    def test_a_smaller_chip_with_userdata_to_match_passes(self):
        gptcheck.check_layout(self.resized(-(8 << 20)), self.LAYOUT)
        gptcheck.check_layout(self.resized(+(8 << 20)), self.LAYOUT)

    def test_userdata_that_does_not_end_where_the_disk_does_refuses(self):
        with self.assertRaises(gptcheck.GptError):
            gptcheck.check_layout(self.resized(-(8 << 20), userdata_delta=-(16 << 20)), self.LAYOUT)

    def test_another_partition_moved_still_refuses(self):
        with self.assertRaises(gptcheck.GptError):
            gptcheck.check_layout(self.resized(-(8 << 20), boot=2 << 20), self.LAYOUT)

    def test_a_much_different_disk_refuses(self):
        with self.assertRaises(gptcheck.GptError):
            gptcheck.check_layout(self.resized(-(2 << 30)), self.LAYOUT)

    @unittest.skipUnless(PROFILE.exists(), "no staged profile")
    def test_the_reporters_real_table_passes_the_real_profile(self):
        raw = json.loads(PROFILE.read_text())["profile"]
        prof = json.loads(raw) if raw.lstrip().startswith("{") else json.loads(base64.b64decode(raw))
        layout = prof["layout"]
        parts = {n: list(v) for n, v in layout["partitions"].items()}
        parts["userdata"][1] = THEIR_USERDATA
        gptcheck.check_layout(gpt_of(parts, THEIRS), layout)


class BothSlots(unittest.TestCase):
    """Installer 3.8: Onyx 4.3.1 is qualified on slot A too (2026-12-03, a user's device ran 4.3.1 from slot A; every
    component the same as the slot B record, only the slot differs)."""

    @unittest.skipUnless(PROFILE.exists(), "no staged profile")
    def test_the_profile_lists_431_on_both_slots(self):
        raw = json.loads(PROFILE.read_text())["profile"]
        prof = json.loads(raw) if raw.lstrip().startswith("{") else json.loads(base64.b64decode(raw))
        slots = {x for r in prof["releases"] if r["name"].startswith("Onyx 4.3.1") for x in r["suffixes"]}
        self.assertEqual(slots, {"_a", "_b"})


class LockState(unittest.TestCase):
    """Installer 3.8: a locked bootloader and an unreadable lock state are different messages (one log could be either)."""

    def stop_for(self, devinfo: bytes) -> str:
        job = anyfw.Install.__new__(anyfw.Install)
        job.ui = mock.MagicMock()
        job.edl = mock.MagicMock()
        job.edl.sent_serial = ""        # a real Edl sends nothing by default; no swapped-tablet refusal here
        job.mark_roots = [Path("unused")]
        job.image_dir = job.backups_root = Path("unused")
        job.keys, job.maintainer_keys = {}, {}
        session = mock.MagicMock(disk=1 << 30, unit="1:2")
        session.read = lambda off, n: devinfo
        job._open = lambda: session
        gpt = {"by_name": {"devinfo": {"offset": 0, "size": 4096}}}
        with mock.patch.object(anyfw, "payload", return_value={"payload_id": "p"}), \
                mock.patch.object(anyfw, "storage_ready"), mock.patch.object(anyfw, "_profile", return_value={"payload": "p"}), \
                mock.patch.object(anyfw.gptcheck, "read_gpt", return_value=gpt), \
                mock.patch.object(anyfw.admit, "run", side_effect=anyfw.Stop("passed the lock check")), \
                self.assertRaises(anyfw.Stop) as c:
            job._run()
        return str(c.exception)

    def test_locked(self):
        self.assertIn("is locked", self.stop_for(b"ANDROID-BOOT!" + bytes(4083)))

    def test_unreadable_is_not_called_locked(self):
        said = self.stop_for(bytes(4096))
        self.assertIn("could not be read", said)
        self.assertNotIn("is locked", said)

    def test_unlocked_goes_on(self):
        self.assertEqual(self.stop_for(b"ANDROID-BOOT!\x01" + bytes(4082)), "passed the lock check")


class InstallPath(unittest.TestCase):
    def test_install_asks_the_device_for_its_size(self):
        src = inspect.getsource(anyfw.Install._run)
        self.assertIn("disk = self.s.disk", src)
        self.assertNotIn('prof["layout"]["disk_bytes"]', src)

    def test_a_table_error_is_a_message_not_a_traceback(self):
        self.assertIn(anyfw.gptcheck.GptError, anyfw.EXPECTED)
        for fn in (anyfw.Install.run, anyfw.BackupJob.run):
            self.assertIn("explain(ui, e)", inspect.getsource(fn))

    def test_storage_is_checked_before_the_tablet_is_asked_for(self):
        for fn in (anyfw.Install._run, anyfw.BackupJob.run):
            src = inspect.getsource(fn)
            self.assertLess(src.index("storage_ready("), src.index("self.edl.wait()"), fn.__qualname__)


class Storage(unittest.TestCase):
    def test_btrfs_and_xfs_are_accepted(self):
        self.assertTrue({"btrfs", "xfs", "ext4", "apfs", "ntfs"} <= txlog.QUALIFIED)
        self.assertNotIn("vfat", txlog.QUALIFIED)

    def test_too_little_room_stops_before_connecting(self):
        saved = (anyfw.free_space, txlog.volume_kind)
        anyfw.free_space = lambda p: 2 << 30
        txlog.volume_kind = lambda p: "btrfs"
        try:
            with tempfile.TemporaryDirectory() as td, self.assertRaises(anyfw.Stop) as c:
                anyfw.storage_ready(Path(td) / "backups")
            self.assertIn("GB free", str(c.exception))
            self.assertIsInstance(c.exception, anyfw.NoRoom)
            anyfw.free_space = lambda p: 58 << 30            # 2026-12-04: a user was turned away with this much
            with tempfile.TemporaryDirectory() as td:
                anyfw.storage_ready(Path(td) / "backups")
        finally:
            anyfw.free_space, txlog.volume_kind = saved

    def test_the_room_asked_for_is_what_this_tablet_needs(self):
        size = 64 << 20
        ui = types.SimpleNamespace(info=lambda s: None, log=lambda s: None, ok=lambda s: None)

        def asked(used, free):
            data = os.urandom(used) + bytes(size - used)
            s = types.SimpleNamespace(read=lambda off, n: data[off:off + n])
            got = takecapture.estimate(s, size)
            self.assertAlmostEqual(got / size, used / size, delta=0.03)
            with mock.patch.object(anyfw, "free_space", lambda p: free), mock.patch.object(takecapture, "estimate", lambda *_: got * 1000):
                anyfw.room_for_backup(ui, s, size * 1000, Path("x"))
        asked(size // 8, 58 << 30)                      # 8 GB of data
        with self.assertRaises(anyfw.NoRoom):
            asked(size * 15 // 16, 58 << 30)            # full to the brim: 59 GB of it

    def test_a_full_drive_does_not_ask_for_the_log(self):
        for e in (anyfw.NoRoom("the backup needs about 9 GB"), OSError(errno.ENOSPC, "No space left on device")):
            ui = bookedos.Ui(stream=io.StringIO(), colour=False)
            anyfw.explain(ui, e)
            self.assertIn("[!!]", ui.out.getvalue())
            self.assertEqual(ui.trouble, [])

    def test_a_fat_drive_stops_before_connecting(self):
        saved = (anyfw.free_space, txlog.volume_kind)
        anyfw.free_space = lambda p: 500 << 30
        txlog.volume_kind = lambda p: "vfat"
        try:
            with tempfile.TemporaryDirectory() as td, self.assertRaises(txlog.DurabilityError):
                anyfw.storage_ready(Path(td))
        finally:
            anyfw.free_space, txlog.volume_kind = saved


if __name__ == "__main__":
    unittest.main()
