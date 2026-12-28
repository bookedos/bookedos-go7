# SPDX-License-Identifier: AGPL-3.0-only
"""The installer against a pretend Go 7 whose every command line is checked by the EDL tool's own usage
(the tool silently does nothing with an option it does not take), plus the real bundled tool and launchers
where this computer can run them. Run from the installer folder:

    python3 -m unittest discover -s tests -v
"""
import builtins
import hashlib
import io
import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
from unittest import mock
from pathlib import Path

HERE = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(HERE))
import bookedos as B   # noqa: E402

FIXTURE = (Path(__file__).parent / "go7-printgpt.txt").read_text()
MIB = 1 << 20


class Quiet(B.Ui):
    """Answers scripted, prints to a buffer."""

    def __init__(self, answers=()):
        super().__init__(stream=io.StringIO(), colour=False)
        self.answers = list(answers)

    def ask(self, prompt, default=None):
        if self.answers:
            v = self.answers.pop(0)
            return v if v != "" or default is None else default
        return default if default is not None else ""

    @property
    def text(self):
        return self.out.getvalue()


def make(ui, **kw):
    env = B.Env(ui, dry_run=True)
    dev = B.FakeDevice(**kw)
    return env, dev, B.FakeEdl(env, ui, dev)


def raw_of(folder, name):
    """The raw bytes a backup holds for one partition."""
    m = json.loads((folder / "manifest.json").read_text())
    e = m["partitions"][name]
    out = b""
    with tempfile.TemporaryDirectory() as td:
        raw = Path(td) / "raw"
        for part in (e["chunks"] if "chunks" in e else [e]):
            B.expand(folder / part["gz_file"], raw, part["size"])
            out += raw.read_bytes()
    return out


class SmallChunks(unittest.TestCase):
    """Byte-level checking in 1 MiB units, so the pretend partitions span several of them."""

    def setUp(self):
        self._chunk = B.CHUNK
        B.CHUNK = MIB
        self.td = tempfile.TemporaryDirectory()
        self.root = Path(self.td.name) / "back ups with spaces"
        self.state = B.STATE
        B.STATE = Path(self.td.name) / ".state"

    def tearDown(self):
        B.CHUNK = self._chunk
        B.STATE = self.state
        self.td.cleanup()

    def backup(self, ui, edl, mode=B.FULL):
        return B.Backup(B.Env(ui, dry_run=True), ui, edl, self.root).run(mode)


# ----------------------------------------------------------------------------- what the device says
class DeviceText(unittest.TestCase):
    def test_the_real_partition_listing(self):
        t = B.parse_gpt_full(FIXTURE)
        for name, size in B.PARTITIONS:
            self.assertEqual(t[name]["size"], size, name)
        self.assertEqual(t["userdata"]["size"], 52_848_082_432)
        self.assertEqual(t["userdata"]["size"], B.USERDATA_TYPICAL)
        self.assertEqual(t["devinfo"]["size"], 4096)
        self.assertTrue(t["boot_a"]["active"])
        self.assertFalse(t["boot_b"]["active"])
        self.assertEqual(t["super"]["offset"], 0x34080000)
        self.assertIn("limits-cdsp", t, "names with a dash")
        self.assertEqual(len(t), 80)

    def test_the_real_identity_lines(self):
        self.assertEqual(B.parse_identity(FIXTURE), {"emmc": "214:11112222", "chip": "12345678"})
        self.assertEqual(B.parse_identity("firehose - serial_num:99\n"), {"emmc": "0:99"})
        self.assertEqual(B.parse_identity("nothing here"), {})

    def test_same_device(self):
        a, b = {"emmc": "1:2", "chip": "ab"}, {"emmc": "1:2"}
        self.assertTrue(B.same_device(a, b))
        self.assertFalse(B.same_device(a, {"emmc": "1:3", "chip": "ab"}), "the eMMC decides when both have it")
        self.assertTrue(B.same_device({"chip": "ab"}, {"chip": "ab", "emmc": "9:9"}))
        self.assertIsNone(B.same_device({}, a))
        self.assertIsNone(B.same_device(None, a))

    def test_the_device_checksum_in_the_forms_loaders_print(self):
        d = hashlib.sha256(b"x").hexdigest()
        for text in (f'b\'<?xml ?>\\n<data>\\n<log value="Digest 0x{d.upper()}" />\'',
                     f'<log value="Digest: {d}"/>', f"INFO: SHA256 digest value = 0x{d}",
                     "<log value=\"Digest " + " ".join(d[i:i + 2] for i in range(0, 64, 2)) + "\"/>",
                     "Digest " + " ".join("0x" + d[i:i + 2] for i in range(0, 64, 2))):
            self.assertEqual(B.parse_digest(text), d, text)
        self.assertIsNone(B.parse_digest("getsha256digest SECTOR_SIZE_IN_BYTES=\"512\" succeeded."))
        self.assertIsNone(B.parse_digest(f"some other hash {d}"), "a hash not given as the digest")
        self.assertIsNone(B.parse_digest(f"Digest 0x{d}ff"), "65 digits is not a SHA-256")

    def test_devinfo_lock_byte(self):
        b = bytearray(4096)
        b[:13] = b"ANDROID-BOOT!"
        b[13] = 1
        self.assertTrue(B.devinfo_unlocked(bytes(b)))
        b[13] = 0
        self.assertFalse(B.devinfo_unlocked(bytes(b)))
        self.assertIsNone(B.devinfo_unlocked(b"not a devinfo block at all, really not"))

    def test_vbmeta_flags_tell_stock_from_modified(self):
        b = bytearray(65536)
        b[:4] = b"AVB0"
        self.assertEqual(B.vbmeta_flags(bytes(b)), 0)
        b[123] = 2
        self.assertEqual(B.vbmeta_flags(bytes(b)), 2)
        self.assertIsNone(B.vbmeta_flags(b"nope"))
        shipped = B.IMAGE_DIR / "manifest.json"
        if shipped.exists() and json.loads(shipped.read_text()).get("layout") != "any":   # the real image's vbmeta turns verification off (the any layout carries vbmeta.img.gz, checked in test_anyfw)
            m = json.loads(shipped.read_text())["images"]["vbmeta_a"]
            with tempfile.TemporaryDirectory() as td:
                B.expand(B.IMAGE_DIR / m["gz_file"], Path(td) / "v", m["size"])
                self.assertIn(B.vbmeta_flags((Path(td) / "v").read_bytes()), (2, 3))

    def test_a_pending_recovery_request_is_cleared_and_the_vendor_data_kept(self):
        misc = bytearray(os.urandom(MIB))
        misc[:32] = b"boot-recovery".ljust(32, b"\0")
        out = B.clear_bcb(bytes(misc))
        self.assertEqual(out[:2048], bytes(2048))
        self.assertEqual(out[2048:], bytes(misc[2048:]))
        clean = bytes(2048) + os.urandom(1000)
        self.assertEqual(B.clear_bcb(clean), clean)


class Files(unittest.TestCase):
    def test_gzip_roundtrip_keeps_the_bytes_and_the_expanded_file_stays_sparse(self):
        with tempfile.TemporaryDirectory() as td:
            src, gz, raw = Path(td) / "a", Path(td) / "a.gz", Path(td) / "b"
            data = bytes(30 * MIB) + b"x" * 100 + bytes(34 * MIB)
            src.write_bytes(data)
            chunks = []
            sha = B.gzip_file(src, gz, 1, chunks)
            self.assertEqual(sha, hashlib.sha256(data).hexdigest())
            self.assertEqual(chunks, [sha], "one chunk for a file under 1 GiB")
            self.assertLess(gz.stat().st_size, MIB, "zeros compress away")
            self.assertEqual(B.gz_content_sha(gz), sha)
            self.assertEqual(B.expand(gz, raw, len(data)), sha)
            self.assertEqual(raw.read_bytes(), data)
            if sys.platform != "win32":
                self.assertLess(raw.stat().st_blocks * 512, len(data) // 4)
            with self.assertRaises(ValueError):
                B.expand(gz, raw, len(data) + 1)

    def test_chunk_hashes_split_where_the_device_checksums_do(self):
        old = B.CHUNK
        B.CHUNK = MIB
        try:
            with tempfile.TemporaryDirectory() as td:
                src, gz = Path(td) / "a", Path(td) / "a.gz"
                data = os.urandom(MIB) + os.urandom(MIB) + os.urandom(1000)
                src.write_bytes(data)
                chunks = []
                B.gzip_file(src, gz, 1, chunks)
                want = [hashlib.sha256(data[i:i + MIB]).hexdigest() for i in range(0, len(data), MIB)]
                self.assertEqual(chunks, want)
                self.assertEqual(B.chunk_hashes_of(src), want)
                self.assertEqual(B.chunk_hashes_of(src, MIB), want[:1])
        finally:
            B.CHUNK = old

    def test_expand_can_rewrite_the_first_block_and_still_reports_the_archives_hash(self):
        with tempfile.TemporaryDirectory() as td:
            src, gz, raw = Path(td) / "a", Path(td) / "a.gz", Path(td) / "b"
            data = b"boot-recovery".ljust(4096, b"\0") + os.urandom(MIB)
            src.write_bytes(data)
            B.gzip_file(src, gz)
            got = B.expand(gz, raw, len(data), transform=B.clear_bcb)
            self.assertEqual(got, hashlib.sha256(data).hexdigest())
            self.assertEqual(raw.read_bytes(), bytes(2048) + data[2048:])

    def test_this_folder_takes_big_files(self):
        self.assertNotEqual(B.fs_kind(B.HERE), "msdos")
        self.assertTrue(B.holds_big_files(B.HERE))

    def test_one_installer_at_a_time(self):
        with tempfile.TemporaryDirectory() as td:
            a, b = B.SingleInstance(Path(td)), B.SingleInstance(Path(td))
            self.assertTrue(a.acquire())
            (Path(td) / "running.lock").write_text(f"{os.getppid()} x\n")   # a live process holds it
            self.assertFalse(b.acquire())
            (Path(td) / "running.lock").write_text("999999999 x\n")         # a stale one
            self.assertTrue(b.acquire())
            b.release()
            self.assertFalse((Path(td) / "running.lock").exists())

    def test_every_user_facing_text_is_plain_ascii_and_never_names_the_usb_mode_number(self):
        src = (B.HERE / "bookedos.py").read_text()
        bad = [(i, l) for i, l in enumerate(src.splitlines(), 1) if any(ord(c) > 127 for c in l)]
        self.assertEqual(bad, [], "non-ASCII text would break some Windows consoles")
        for text in (B.CABLE_STEPS, B.BANNER, B.TAGLINE):
            self.assertNotIn("9008", text)
        for name in ("Start on Mac.command", "start-on-linux.sh", "Start on Windows.bat", "README.md"):
            self.assertNotIn("9008", (B.ROOT / name).read_text(), name)
        self.assertNotIn("\u2014", (B.ROOT / "README.md").read_text(), "no em dashes")


# ----------------------------------------------------------------------------- the tool's command lines
class CommandLines(unittest.TestCase):
    def setUp(self):
        self.check = B.load_usage()
        self.assertIsNotNone(self.check, "the bundled EDL tool is not staged (python3 tools/installer-stage.py)")

    def test_every_command_the_installer_sends_is_one_the_tool_accepts(self):
        e = B.Edl(B.Env(Quiet(), dry_run=True), Quiet())
        digest = 'getsha256digest SECTOR_SIZE_IN_BYTES="512" num_partition_sectors="8" physical_partition_number="0" start_sector="16"'
        for argv in (e.argv("printgpt"), e.argv("r", "super", "/tmp/a b/x"), e.argv("rs", 100, 8, "/tmp/x"),
                     e.argv("w", "vbmeta_a", "/tmp/x"), e.argv("ws", 100, "/tmp/x"), e.argv("e", "userdata"),
                     e.argv("send", digest), e.argv("reset")):
            self.assertIs(self.check(argv), True, argv)
            self.assertIn("--pid=0x9008", argv, "talk only to a device in EDL mode")

    def test_the_checker_bites(self):
        """The two mistakes this tool punishes: --memory where a command does not take it."""
        self.assertIsNot(self.check(["--memory=emmc", "reset"]), True)
        self.assertIsNot(self.check(["--memory=emmc", "rawxml", "<data/>"]), True)
        self.assertIsNot(self.check(["--memory=emmc", "send", "x"]), True)


# ----------------------------------------------------------------------------- backup
class BackupJob(SmallChunks):
    """The device-checksum path (DEVICE_DIGEST on), kept proved for the day a safe size is known."""

    def setUp(self):
        super().setUp()
        self._digest = B.DEVICE_DIGEST
        B.DEVICE_DIGEST = True

    def tearDown(self):
        B.DEVICE_DIGEST = self._digest
        super().tearDown()

    def test_full_backup_proves_every_part_with_the_device_and_records_who_and_what(self):
        ui = Quiet()
        env, dev, edl = make(ui)
        dest = self.backup(ui, edl)
        self.assertIsNotNone(dest, ui.text)
        m = json.loads((dest / "manifest.json").read_text())
        self.assertEqual(m["format"], 3)
        self.assertEqual(m["device_id"], {"emmc": "214:11112222", "chip": "12345678"})
        self.assertEqual(m["system"], "stock")
        self.assertEqual(m["active_slot"], "a")
        self.assertTrue(m["bootloader_unlocked"])
        self.assertEqual(m["firmware"]["boot_a"], hashlib.sha256(dev.content("boot_a")).hexdigest())
        for name, _ in B.PARTITIONS:
            self.assertEqual(raw_of(dest, name), dev.content(name), name)
            self.assertEqual(m["partitions"][name]["verified"], "device checksum", name)
        self.assertEqual(len(m["partitions"]["userdata"]["chunks"]), 4)
        self.assertEqual(raw_of(dest, "userdata"), dev.content("userdata"))
        self.assertFalse(list(dest.glob("*.tmp")), "no temporary files left")
        self.assertFalse((dest / "INCOMPLETE-do-not-restore.txt").exists())
        self.assertNotIn("9008", ui.text)

    def test_system_only_backup_leaves_personal_data_out(self):
        ui = Quiet()
        env, dev, edl = make(ui)
        dest = self.backup(ui, edl, B.SYSTEM_ONLY)
        m = json.loads((dest / "manifest.json").read_text())
        self.assertNotIn("userdata", m["partitions"])
        self.assertFalse(m["userdata_included"])

    def test_a_device_without_the_checksum_is_read_twice_instead(self):
        ui = Quiet()
        env, dev, edl = make(ui, digest=False)
        dest = self.backup(ui, edl)
        m = json.loads((dest / "manifest.json").read_text())
        self.assertEqual({e["verified"] for _, e in B.archives(m)}, {"read twice"})

    def test_one_checksum_that_disagrees_is_settled_by_a_second_read(self):
        ui = Quiet()
        env, dev, edl = make(ui)
        dev.wrong_digest = 1
        dest = self.backup(ui, edl, B.SYSTEM_ONLY)
        self.assertIsNotNone(dest, ui.text)
        m = json.loads((dest / "manifest.json").read_text())
        self.assertEqual(m["partitions"]["super"]["verified"], "read twice")

    def test_two_different_reads_leave_an_incomplete_marker_and_nothing_to_restore(self):
        ui = Quiet()
        env, dev, edl = make(ui)
        dev.wrong_digest = 1
        orig = dev.__call__

        def flaky(args, timeout, idle, show):   # the second read of super comes back different
            rc, out = orig(args, timeout, idle, show)
            if "r" in args and "super" in args and sum(1 for c in dev.calls if "r" in c and "super" in c) == 2:
                p = Path(args[-1])
                b = bytearray(p.read_bytes())
                b[5] ^= 1
                p.write_bytes(bytes(b))
            return rc, out
        edl.runner = flaky
        self.assertIsNone(self.backup(ui, edl, B.SYSTEM_ONLY))
        folder = next(self.root.iterdir())
        self.assertTrue((folder / "INCOMPLETE-do-not-restore.txt").exists())
        self.assertIsNone(B.load_manifest(folder))
        self.assertFalse(list(folder.glob("*.tmp")))
        self.assertIn("two reads of it differ", ui.text)

    def test_a_lost_connection_is_picked_up_where_it_stopped(self):
        ui = Quiet()
        env, dev, edl = make(ui)
        dev.fail["rs"] = 1      # the first personal data part: cable pulled
        edl.usb_reset = lambda: False
        dest = self.backup(ui, edl)
        self.assertIsNotNone(dest, ui.text)
        self.assertIn("the EDL connection was lost", ui.text)
        self.assertIn("same device back; carrying on", ui.text)
        self.assertEqual(edl.waits, 2)
        self.assertEqual(raw_of(dest, "userdata"), dev.content("userdata"))

    def test_a_different_device_after_a_lost_connection_stops_the_job(self):
        ui = Quiet()
        env, dev, edl = make(ui)
        dev.fail["rs"] = 1
        edl.usb_reset = lambda: False
        real_wait = edl.wait

        def swap(timeout=1800):
            if edl.waits == 1:
                dev.emmc_serial = 99999
            return real_wait(timeout)
        edl.wait = swap
        self.assertIsNone(self.backup(ui, edl))
        self.assertIn("a different Go 7 is connected now", ui.text)

    def test_a_wrong_partition_table_takes_no_backup(self):
        ui = Quiet()
        env, dev, edl = make(ui)
        dev.layout["super"]["size"] += 4096
        self.assertIsNone(self.backup(ui, edl))
        self.assertIn("not a Boox Go 7 partition table", ui.text)
        self.assertFalse(self.root.exists() and any(self.root.iterdir()))

    def test_a_modified_system_is_recorded_as_such(self):
        ui = Quiet()
        env, dev, edl = make(ui, stock=False)
        dest = self.backup(ui, edl, B.SYSTEM_ONLY)
        self.assertEqual(json.loads((dest / "manifest.json").read_text())["system"], "modified")

    def test_stopping_with_ctrl_c_leaves_an_incomplete_marker(self):
        ui = Quiet()
        env, dev, edl = make(ui)
        orig = dev.__call__

        def interrupt(args, timeout, idle, show):
            if "rs" in args:
                raise KeyboardInterrupt
            return orig(args, timeout, idle, show)
        edl.runner = interrupt
        self.assertIsNone(self.backup(ui, edl))
        folder = next(self.root.iterdir())
        self.assertTrue((folder / "INCOMPLETE-do-not-restore.txt").exists())
        self.assertIn("Nothing on the device changed", ui.text)


# ----------------------------------------------------------------------------- restore
class RestoreJob(SmallChunks):
    def take(self, **kw):
        ui = Quiet()
        env, dev, edl = make(ui, **kw)
        dest = self.backup(ui, edl)
        self.assertIsNotNone(dest, ui.text)
        return dev, dest

    def test_restore_writes_only_what_differs_proves_it_and_restarts(self):
        dev, dest = self.take()
        orig_super, orig_ud = dev.content("super"), dev.content("userdata")
        dev.data["super"] = bytes(len(orig_super))                     # the system was replaced
        ud = bytearray(orig_ud)
        ud[2 * MIB + 7] ^= 0xFF                                       # one personal data part changed
        dev.data["userdata"] = bytes(ud)
        dev.calls.clear()
        ui = Quiet(["RESTORE"])
        edl = B.FakeEdl(B.Env(ui, dry_run=True), ui, dev)
        self.assertTrue(B.Restore(edl.env, ui, edl, self.root).run(dest), ui.text)
        self.assertEqual(dev.content("super"), orig_super)
        self.assertEqual(dev.content("userdata"), orig_ud)
        self.assertEqual(len([c for c in dev.calls if "w" in c]), 1, "only super was written of the system")
        self.assertEqual(len([c for c in dev.calls if "ws" in c]), 1, "one personal data part")
        self.assertEqual(dev.reset_count, 1)
        self.assertFalse(list(dest.glob(".*.tmp")))

    def test_a_system_only_restore_that_changes_the_metadata_wipes_the_personal_data(self):
        ui = Quiet()
        env, dev, edl = make(ui)
        dest = self.backup(ui, edl, B.SYSTEM_ONLY)                    # stock, system only
        self.assertIsNotNone(dest, ui.text)
        orig_meta = dev.content("metadata")
        dev.data["metadata"] = os.urandom(len(orig_meta))             # another system's encryption metadata
        dev.data["userdata"] = os.urandom(dev.layout["userdata"]["size"])   # and its personal data
        ui = Quiet(["RESTORE"])
        edl = B.FakeEdl(B.Env(ui, dry_run=True), ui, dev)
        self.assertTrue(B.Restore(edl.env, ui, edl, self.root).run(dest), ui.text)
        self.assertEqual(dev.content("metadata"), orig_meta)
        self.assertEqual(dev.content("userdata"), bytes(dev.layout["userdata"]["size"]), "the old personal data is wiped")
        self.assertIn("is wiped", ui.text)

    def test_a_system_only_restore_always_wipes_the_personal_data_and_reads_the_wipe_back(self):
        # rule B (web installer plan 5a): even when metadata is unchanged, so an interrupted earlier run can never
        # leave stale encrypted data behind
        ui = Quiet()
        env, dev, edl = make(ui)
        dest = self.backup(ui, edl, B.SYSTEM_ONLY)
        dev.data["super"] = bytes(len(dev.content("super")))         # the system damaged, the data intact
        ui = Quiet(["RESTORE"])
        edl = B.FakeEdl(B.Env(ui, dry_run=True), ui, dev)
        dev.calls.clear()
        self.assertTrue(B.Restore(edl.env, ui, edl, self.root).run(dest), ui.text)
        self.assertEqual(dev.content("userdata"), bytes(dev.layout["userdata"]["size"]))
        erase = next(i for i, c in enumerate(dev.calls) if "e" in c)
        ud = dev.layout["userdata"]
        reads = [c for c in dev.calls[erase:] if "rs" in c and int(c[c.index("rs") + 1]) * 512 >= ud["offset"]]
        self.assertEqual(sum(int(c[c.index("rs") + 2]) for c in reads) * 512, ud["size"], "the whole wipe read back")
        self.assertIn("wiped and checked", ui.text)

    def test_restore_refuses_a_backup_of_another_device(self):
        dev, dest = self.take()
        other = B.FakeDevice(emmc_serial=55555)
        other.sahara = False
        ui = Quiet(["RESTORE"])
        edl = B.FakeEdl(B.Env(ui, dry_run=True), ui, other)
        self.assertFalse(B.Restore(edl.env, ui, edl, self.root).run(dest))
        self.assertIn("taken from ANOTHER Go 7", ui.text)
        self.assertFalse([c for c in other.calls if "w" in c or "ws" in c])

    def test_restore_refuses_a_damaged_backup_before_touching_the_device(self):
        dev, dest = self.take()
        gz = dest / "boot_a.img.gz"
        b = bytearray(gz.read_bytes())
        b[len(b) // 2] ^= 1
        gz.write_bytes(bytes(b))
        dev.calls.clear()
        ui = Quiet(["RESTORE"])
        edl = B.FakeEdl(B.Env(ui, dry_run=True), ui, dev)
        self.assertFalse(B.Restore(edl.env, ui, edl, self.root).run(dest))
        self.assertIn("damaged", ui.text)
        self.assertEqual(dev.calls, [])

    def test_restore_needs_the_typed_word(self):
        dev, dest = self.take()
        dev.data["super"] = bytes(dev.layout["super"]["size"])
        dev.calls.clear()
        ui = Quiet(["restore"])
        edl = B.FakeEdl(B.Env(ui, dry_run=True), ui, dev)
        self.assertFalse(B.Restore(edl.env, ui, edl, self.root).run(dest))
        self.assertFalse([c for c in dev.calls if "w" in c])
        self.assertIn("nothing was written", ui.text)

    def test_restoring_onto_an_unchanged_device_writes_nothing(self):
        dev, dest = self.take()
        dev.calls.clear()
        ui = Quiet()
        edl = B.FakeEdl(B.Env(ui, dry_run=True), ui, dev)
        self.assertTrue(B.Restore(edl.env, ui, edl, self.root).run(dest))
        self.assertIn("nothing to write", ui.text)
        self.assertFalse([c for c in dev.calls if "w" in c or "ws" in c])

    def test_restore_without_device_checksums_reads_every_write_back(self):
        dev, dest = self.take(digest=False)
        dev.data["vbmeta_a"] = bytes(65536)
        ui = Quiet(["RESTORE"])
        edl = B.FakeEdl(B.Env(ui, dry_run=True), ui, dev)
        self.assertTrue(B.Restore(edl.env, ui, edl, self.root).run(dest), ui.text)
        self.assertIn("written and checked (read back)", ui.text)
        self.assertEqual(raw_of(dest, "vbmeta_a"), dev.content("vbmeta_a"))

    def test_a_write_that_never_checks_out_stops_without_a_restart(self):
        dev, dest = self.take()
        dev.data["boot_a"] = bytes(dev.layout["boot_a"]["size"])
        ui = Quiet(["RESTORE"])
        edl = B.FakeEdl(B.Env(ui, dry_run=True), ui, dev)
        orig = dev.__call__

        def bad_writes(args, timeout, idle, show):
            if "w" in args:
                return 1, "Device detected :)\nError on writing\n"
            return orig(args, timeout, idle, show)
        edl.runner = bad_writes
        self.assertFalse(B.Restore(edl.env, ui, edl, self.root).run(dest))
        self.assertIn("NOT restarted", ui.text)
        self.assertEqual(dev.reset_count, 0)


# ----------------------------------------------------------------------------- upgrade
class UpgradeJob(SmallChunks):
    def setUp(self):
        super().setUp()
        self.image = Path(self.td.name) / "image"

    def ready(self, mode=B.FULL, misc_request=False, **kw):
        ui = Quiet()
        env, dev, edl = make(ui, **kw)
        if misc_request:
            misc = bytearray(dev.content("misc"))
            misc[:32] = b"boot-recovery".ljust(32, b"\0")
            dev.data["misc"] = bytes(misc)
        B.stage_fake_image(self.image, B.FakeDevice())
        if mode:
            self.assertIsNotNone(self.backup(ui, edl, mode), ui.text)
        return dev

    def upgrade(self, dev, answers=("UPGRADE",)):
        ui = Quiet(list(answers))
        edl = B.FakeEdl(B.Env(ui, dry_run=True), ui, dev)
        ok = B.Upgrade(edl.env, ui, edl, self.image, self.root, boot_wait=5).run()
        return ok, ui

    def image_bytes(self, name):
        m = json.loads((self.image / "manifest.json").read_text())["images"][name]
        with tempfile.TemporaryDirectory() as td:
            B.expand(self.image / m["gz_file"], Path(td) / "x", m["size"])
            return (Path(td) / "x").read_bytes()

    def test_upgrade_writes_and_proves_the_image_wipes_the_data_clears_recovery_and_watches_the_start(self):
        dev = self.ready(misc_request=True)
        vendor = dev.content("misc")[2048:]
        ok, ui = self.upgrade(dev)
        self.assertTrue(ok, ui.text)
        for name in ("super", "vbmeta_a", "metadata"):
            self.assertEqual(dev.content(name)[:len(self.image_bytes(name))], self.image_bytes(name), name)
        self.assertEqual(dev.content("userdata"), bytes(dev.layout["userdata"]["size"]))
        self.assertEqual(dev.content("misc")[:2048], bytes(2048), "the pending recovery request is gone")
        self.assertEqual(dev.content("misc")[2048:], vendor, "the vendor's part of misc is kept")
        self.assertEqual(dev.reset_count, 1)
        self.assertIn("BookedOS is running", ui.text)

    def test_upgrade_with_a_whole_device_stock_backup_as_the_way_back(self):
        dev = self.ready(mode=B.WHOLE, misc_request=True)
        vendor = dev.content("misc")[2048:]
        ok, ui = self.upgrade(dev)
        self.assertTrue(ok, ui.text)
        self.assertIn("way back to stock", ui.text)
        for name in ("super", "vbmeta_a", "metadata"):
            self.assertEqual(dev.content(name)[:len(self.image_bytes(name))], self.image_bytes(name), name)
        self.assertEqual(dev.content("userdata"), bytes(dev.layout["userdata"]["size"]))
        self.assertEqual(dev.content("misc")[:2048], bytes(2048), "the pending recovery request is gone")
        self.assertEqual(dev.content("misc")[2048:], vendor, "the vendor's part of misc is kept")

    def test_install_backs_up_checks_and_installs_after_one_word(self):
        dev = self.ready(mode=None)            # no backup yet
        ui = Quiet(["INSTALL"])                 # the only answer given
        edl = B.FakeEdl(B.Env(ui, dry_run=True), ui, dev)
        ok = B.Upgrade(edl.env, ui, edl, self.image, self.root, boot_wait=5, one_go=True).run()
        self.assertTrue(ok, ui.text)
        self.assertIn("Step 1 of 3", ui.text)
        self.assertNotIn("Type UPGRADE", ui.text)
        self.assertEqual(len([p for p in B.find_backups([self.root]) if B.load_manifest(p).get("kind") == "whole-device"]), 1)
        self.assertIn("BookedOS is running", ui.text)

    def test_install_without_the_word_does_nothing(self):
        dev = self.ready(mode=None)
        ui = Quiet(["no"])
        edl = B.FakeEdl(B.Env(ui, dry_run=True), ui, dev)
        self.assertFalse(B.Upgrade(edl.env, ui, edl, self.image, self.root, boot_wait=5, one_go=True).run())
        self.assertEqual(edl.waits, 0)
        self.assertEqual(B.find_backups([self.root]), [])

    def test_upgrade_refuses_a_locked_bootloader(self):
        dev = self.ready(unlocked=False)
        ok, ui = self.upgrade(dev)
        self.assertFalse(ok)
        self.assertIn("LOCKED", ui.text)
        self.assertEqual(dev.reset_count, 0)

    def test_upgrade_refuses_the_second_slot(self):
        dev = self.ready(slot="b")
        ok, ui = self.upgrade(dev)
        self.assertFalse(ok)
        self.assertIn("second system slot", ui.text)
        self.assertFalse([c for c in dev.calls[-5:] if "w" in c])

    def test_upgrade_refuses_another_onyx_firmware(self):
        boot = os.urandom(MIB)
        probe = B.FakeDevice(boot_a=boot)   # another known stock build, not the one the image needs
        B.STOCK_BUILDS["another stock build"] = {n: hashlib.sha256(probe.content(n)).hexdigest() for n in B.BOOT_CHAIN}
        try:
            dev = self.ready(boot_a=boot)
            ok, ui = self.upgrade(dev)
        finally:
            del B.STOCK_BUILDS["another stock build"]
        self.assertFalse(ok)
        self.assertIn("different Onyx firmware", ui.text)
        self.assertNotIn("UPGRADE to install", ui.text, "refused before the question")

    def test_a_backup_whose_boot_chain_is_no_known_stock_build_is_not_a_way_back(self):
        # verified boot on is not enough to call it stock (web installer review round 1 finding 4)
        dev = self.ready(mode=None, boot_a=os.urandom(MIB))
        ok, ui = self.upgrade(dev, answers=["3", "UPGRADE"])
        self.assertFalse(ok)
        self.assertIn("does not know as stock", ui.text)
        self.assertFalse([c for c in dev.calls if "w" in c or "e" in c])

    def test_upgrade_without_a_backup_offers_to_take_one_first(self):
        dev = self.ready(mode=None)
        ok, ui = self.upgrade(dev, answers=["3", "UPGRADE"])
        self.assertTrue(ok, ui.text)
        self.assertIn("no backup of this device's stock firmware", ui.text)
        self.assertIn("does NOT hold it", ui.text, "a system-only backup does not keep the personal data")
        self.assertEqual(len(list(self.root.iterdir())), 1)

    def test_upgrade_declined_writes_nothing(self):
        dev = self.ready()
        dev.calls.clear()
        ok, ui = self.upgrade(dev, answers=["no"])
        self.assertFalse(ok)
        self.assertFalse([c for c in dev.calls if "w" in c or "e" in c])

    def test_a_backup_of_another_device_is_not_a_way_back(self):
        dev = self.ready()
        other = B.FakeDevice(emmc_serial=4242)
        ok, ui = self.upgrade(other, answers=["4"])
        self.assertFalse(ok)
        self.assertIn("no backup of this device's stock firmware", ui.text)

    def test_a_backup_of_a_modified_system_is_not_a_way_back_to_stock(self):
        dev = self.ready(stock=False)
        ok, ui = self.upgrade(dev, answers=["4"])
        self.assertFalse(ok)
        self.assertIn("no backup of this device's stock firmware", ui.text)

    def test_upgrade_refuses_a_damaged_image(self):
        dev = self.ready()
        gz = self.image / "vbmeta-disabled.img.gz"
        b = bytearray(gz.read_bytes())
        b[len(b) // 2] ^= 0x55
        gz.write_bytes(bytes(b))
        ok, ui = self.upgrade(dev)
        self.assertFalse(ok)
        self.assertIn("damaged", ui.text)

    def test_upgrade_refuses_an_image_that_does_not_say_what_it_needs(self):
        dev = self.ready()
        m = json.loads((self.image / "manifest.json").read_text())
        del m["requires"]
        (self.image / "manifest.json").write_text(json.dumps(m))
        ok, ui = self.upgrade(dev)
        self.assertFalse(ok)
        self.assertIn("which Onyx firmware", ui.text)

    def test_a_damaged_backup_stops_the_upgrade_before_any_write(self):
        dev = self.ready()
        folder = next(self.root.iterdir())
        (folder / "misc.img.gz").write_bytes(b"broken")
        dev.calls.clear()
        ok, ui = self.upgrade(dev)
        self.assertFalse(ok)
        self.assertFalse([c for c in dev.calls if "w" in c or "e" in c])


# ----------------------------------------------------------------------------- heal
class HealJob(unittest.TestCase):
    def setUp(self):
        self.td = tempfile.TemporaryDirectory()
        self.state = B.STATE
        B.STATE = Path(self.td.name)

    def tearDown(self):
        B.STATE = self.state
        self.td.cleanup()

    def heal(self, answers, runner):
        ui = Quiet(answers)
        h = B.Heal(B.Env(ui, dry_run=True), ui, adb_runner=runner, wait_seconds=4)
        h.removed_file = B.STATE / "heal-removed.txt"
        h.settings_file = B.STATE / "heal-settings.json"
        return h.run(), ui

    def test_heal_removes_the_onyx_packages_sets_the_settings_and_checks_both(self):
        run = B.fake_adb()
        ok, ui = self.heal(["1"], run)
        self.assertTrue(ok, ui.text)
        self.assertIn("heal complete and checked: 15 packages removed", ui.text)
        self.assertNotIn("com.onyx.android.ksync", run(["shell", "pm", "list", "packages"]))
        self.assertEqual(run(["shell", "settings", "get", "global", "private_dns_specifier"]).strip(), "dns.quad9.net")

    def test_heal_refuses_a_bookedos_device(self):
        base = B.fake_adb()

        def booked(args):
            return "a17-20260927\n" if args[-1] == "ro.booxos.build" else base(args)
        ok, ui = self.heal(["1"], booked)
        self.assertFalse(ok)
        self.assertIn("not running the stock Onyx firmware", ui.text)

    def test_heal_never_leaves_the_device_without_a_keyboard(self):
        """Stock 4.3.1 has only Onyx's two keyboards. Until 3.24 Heal refused while one was in use, and nobody with a
        stock device could get past that (a user's log, 2026-12-27)."""
        both = {"com.onyx.latinime", "com.onyx.kime"}
        for told, stay in (("com.onyx.latinime/.LatinIME", {"com.onyx.latinime"}), ("com.onyx.kime/.Kime", {"com.onyx.kime"}),
                           ("null", both), ("", both), ("com.gone.keyboard/.Ime", both),
                           ("com.google.android.inputmethod.latin/.LatinIME", set())):
            with self.subTest(told):
                base = B.fake_adb()
                run = lambda args: told + "\n" if args[-1] == "default_input_method" else base(args)  # noqa: B023,E731
                ok, ui = self.heal(["1"], run)
                self.assertTrue(ok, ui.text)
                left = lambda: both & {x[8:] for x in base(["shell", "pm", "list", "packages"]).split()}  # noqa: B023,E731
                self.assertEqual(left(), stay)
                self.assertIn(f"{15 - len(stay)} packages removed", ui.text)
                self.assertEqual(ui.text.count("still has a keyboard"), len(stay))
                self.assertNotIn("com.onyx.android.ksync", base(["shell", "pm", "list", "packages"]))
                self.assertTrue(self.heal(["2"], run)[0])
                self.assertEqual(left(), both)

    def test_a_setting_that_does_not_take_is_reported(self):
        base = B.fake_adb()

        def stubborn(args):
            if args[-3:] == ["get", "global", "ntp_server"]:
                return "time.onyx.com\n"
            return base(args)
        ok, ui = self.heal(["1"], stubborn)
        self.assertFalse(ok)
        self.assertIn("ntp_server did not take", ui.text)

    def test_undo_puts_the_packages_back(self):
        run = B.fake_adb()
        self.heal(["1"], run)
        ok, ui = self.heal(["2"], run)
        self.assertTrue(ok)
        self.assertIn("com.onyx.android.ksync", run(["shell", "pm", "list", "packages"]))

    def test_undo_puts_back_the_owners_own_settings_and_only_what_heal_removed(self):
        run = B.fake_adb()
        run(["shell", "settings", "put", "global", "private_dns_mode", "hostname"])
        run(["shell", "settings", "put", "global", "private_dns_specifier", "my.own.dns"])
        run(["shell", "pm", "uninstall", "--user", "0", "com.onyx.mail"])        # the owner removed this one long ago
        seen = []
        both = lambda args: (seen.append(args), run(args))[1]
        self.assertTrue(self.heal(["1"], both)[0])
        self.assertTrue(all("-k" in a for a in seen if a[-4:-1] != [] and "uninstall" in a), seen)
        self.assertTrue(self.heal(["1"], both)[0])                               # a second heal must not record healed values
        ok, ui = self.heal(["2"], both)
        self.assertTrue(ok, ui.text)
        self.assertEqual(run(["shell", "settings", "get", "global", "private_dns_specifier"]).strip(), "my.own.dns")
        self.assertEqual(run(["shell", "settings", "get", "global", "ntp_server"]).strip(), "null")
        packages = run(["shell", "pm", "list", "packages"])
        self.assertIn("com.onyx.android.ksync", packages)
        self.assertNotIn("com.onyx.mail", packages)
        self.assertIn("what they were before Heal", ui.text)

    def test_two_readers_healed_from_one_folder_each_get_their_own_state_back(self):
        def reader(serial, dns, gone=None):
            run = B.fake_adb()
            run(["shell", "settings", "put", "global", "private_dns_specifier", dns])
            if gone:
                run(["shell", "pm", "uninstall", "--user", "0", gone])
            return (lambda args: f"List of devices attached\n{serial}\tdevice\n" if args == ["devices"]
                    else run(args[2:] if args[:1] == ["-s"] else args)), run
        one, raw1 = reader("AAA111", "first.dns")
        two, raw2 = reader("BBB222", "second.dns", gone="com.onyx.mail")
        self.assertTrue(self.heal(["1"], one)[0])
        self.assertTrue(self.heal(["1"], two)[0])
        self.assertTrue(self.heal(["2"], two)[0])
        self.assertTrue(self.heal(["2"], one)[0])
        self.assertEqual(raw1(["shell", "settings", "get", "global", "private_dns_specifier"]).strip(), "first.dns")
        self.assertEqual(raw2(["shell", "settings", "get", "global", "private_dns_specifier"]).strip(), "second.dns")
        self.assertIn("com.onyx.mail", raw1(["shell", "pm", "list", "packages"]))
        self.assertNotIn("com.onyx.mail", raw2(["shell", "pm", "list", "packages"]))

    def test_heal_never_picks_an_allowed_device_beside_one_still_asking(self):
        base = B.fake_adb()
        seen = []

        def two(args):
            seen.append(args)
            return "List of devices attached\nOTHER\tdevice\nGO7\tunauthorized\n" if args == ["devices"] else base(args)
        ok, ui = self.heal(["1"], two)
        self.assertFalse(ok)
        self.assertIn("more than one Android device", ui.text)
        self.assertFalse([a for a in seen if "uninstall" in a or "put" in a])

    def test_undo_that_does_not_take_says_so(self):
        run = B.fake_adb()
        self.heal(["1"], run)
        stuck = lambda args: "" if args[-2:-1] == ["install-existing"] else run(args)
        ok, ui = self.heal(["2"], stuck)
        self.assertFalse(ok)
        self.assertIn("did not come back", ui.text)
        self.assertTrue(list(B.STATE.glob("heal-removed*.txt")))

    def test_two_android_devices_are_not_guessed_between(self):
        base = B.fake_adb()

        def two(args):
            return "List of devices attached\nA\tdevice\nB\tdevice\n" if args == ["devices"] else base(args)
        ok, ui = self.heal(["1"], two)
        self.assertFalse(ok)
        self.assertIn("more than one Android device", ui.text)


# ----------------------------------------------------------------------------- the whole thing
class EndToEnd(unittest.TestCase):
    def test_the_dry_run_menu_backs_up_restores_heals_upgrades_and_quits(self):
        answers = iter(["2", "2",            # back up the system and the personal data
                        "3", "1", "RESTORE",  # restore it (nothing differs, so no word is needed; the extra one is unused)
                        "4", "1",            # heal
                        "5", "UPGRADE",      # upgrade, step by step
                        "7"])                # quit (7th now that "Send a note" sits before it)
        out = io.StringIO()
        real_input, real_stdout = builtins.input, sys.stdout

        def fake_input(prompt=""):
            out.write(prompt)
            return next(answers)
        builtins.input, sys.stdout = fake_input, out
        try:
            rc = B.main(["--dry-run", "--no-colour"])
        finally:
            builtins.input, sys.stdout = real_input, real_stdout
        text = out.getvalue()
        self.assertEqual(rc, 0, text[-3000:])
        for want in ("BookedOS", "backup complete", "nothing to write", "heal complete and checked",
                     "BookedOS installed and checked", "BookedOS is running", "Bye."):
            self.assertIn(want, text, want)
        self.assertNotIn("9008", text)

    def test_the_whole_device_comes_back_byte_for_byte(self):
        import wholedisk
        with tempfile.TemporaryDirectory() as td:
            ui = Quiet(["RESTORE"])
            env, dev, edl = make(ui)
            root = Path(td)
            folder = B.Backup(B.Env(ui, dry_run=True), ui, edl, root).run(B.WHOLE)
            self.assertIsNotNone(folder, ui.text)
            m = B.load_manifest(folder)
            self.assertEqual(m["kind"], "whole-device")
            self.assertEqual(m["system"], "stock")
            before = wholedisk.disk_sha(dev, m["disk_bytes"])
            for name in ("super", "userdata", "persist" if "persist" in dev.layout else "metadata"):
                e = dev.layout[name]
                dev.put_span(e["offset"] + 4096, b"\xa5" * 8192)
            self.assertNotEqual(wholedisk.disk_sha(dev, m["disk_bytes"]), before)
            self.assertTrue(B.Restore(B.Env(ui, dry_run=True), ui, edl, root).run(folder), ui.text)
            self.assertEqual(wholedisk.disk_sha(dev, m["disk_bytes"]), before, "every byte is back")
            self.assertIn("restore complete", ui.text)

    def test_a_whole_backup_of_a_tablet_on_its_second_slot_comes_back_and_restarts(self):
        # 2026-12-05: a stock backup that ran on slot B, with a restart note in misc, was written back in full and the
        # tablet then left in flashing mode with "ask for help"
        import wholedisk
        with tempfile.TemporaryDirectory() as td:
            ui = Quiet(["RESTORE"])
            env, dev, edl = make(ui)
            dev.slot = "b"
            for n, e in dev.layout.items():
                if n.endswith(("_a", "_b")):
                    e["active"] = n.endswith("_b")
            misc = bytearray(dev.content("misc"))
            misc[:32] = b"bootonce-bootloader".ljust(32, b"\0")
            dev.data["misc"] = bytes(misc)
            root = Path(td)
            folder = B.Backup(B.Env(ui, dry_run=True), ui, edl, root).run(B.WHOLE)
            self.assertIsNotNone(folder, ui.text)
            m = B.load_manifest(folder)
            self.assertEqual(m["active_slot"], "b")
            e = dev.layout["super"]
            dev.put_span(e["offset"] + 4096, b"\xa5" * 8192)
            resets = dev.reset_count
            self.assertTrue(B.Restore(B.Env(ui, dry_run=True), ui, edl, root).run(folder), ui.text)
            self.assertIn("restore complete", ui.text)
            self.assertEqual(dev.reset_count, resets + 1)
            self.assertEqual(dev.content("super"), wholedisk.extract(folder, m, "super"))
            now = dev.content("misc")
            self.assertFalse(any(now[:2048]), "the waiting command is cleared")
            self.assertEqual(now[2048:], bytes(misc[2048:]), "the rest of misc is the backup's")

    def test_a_whole_backup_already_on_the_device_asks_before_its_one_write(self):
        # nothing differs, but the backup holds a waiting command: clearing it is a write, so it is asked for
        with tempfile.TemporaryDirectory() as td:
            ui = Quiet()
            env, dev, edl = make(ui)
            misc = bytearray(dev.content("misc"))
            misc[:32] = b"bootonce-bootloader".ljust(32, b"\0")
            dev.data["misc"] = bytes(misc)
            root = Path(td)
            folder = B.Backup(B.Env(ui, dry_run=True), ui, edl, root).run(B.WHOLE)
            self.assertIsNotNone(folder, ui.text)
            resets = dev.reset_count
            dev.calls.clear()
            no = Quiet([])                                   # Enter at the question
            self.assertFalse(B.Restore(B.Env(no, dry_run=True), no, B.FakeEdl(B.Env(no, dry_run=True), no, dev), root).run(folder))
            self.assertEqual([c for c in dev.calls if any(v in c for v in ("w", "ws", "e", "reset"))], [], no.text)
            self.assertEqual(dev.content("misc")[:32], bytes(misc[:32]))
            yes = Quiet(["RESTORE"])
            self.assertTrue(B.Restore(B.Env(yes, dry_run=True), yes, B.FakeEdl(B.Env(yes, dry_run=True), yes, dev), root).run(folder), yes.text)
            self.assertFalse(any(dev.content("misc")[:2048]))
            self.assertEqual(dev.reset_count, resets + 1)

    def test_a_restart_that_was_not_answered_is_never_called_confirmed(self):
        # a tablet that restarts before answering, a cable pulled before the command arrived, and dump mode all leave
        # no "Reset succeeded": none is reported as a confirmed restart
        ui = Quiet()
        env, dev, edl = make(ui)
        for seen, left in (({"edl": False, "dump": False}, True), ({"edl": True}, False), ({"edl": False, "dump": True}, False)):
            edl.runner = lambda argv, *a, **k: (1, "main - Mode detected: firehose\nDeviceClass - USBError(19, 'No such device')\n")
            edl.present = lambda seen=seen: seen
            real_sleep, B.time.sleep = B.time.sleep, lambda *_: None
            try:
                self.assertFalse(edl.reset())
            finally:
                B.time.sleep = real_sleep
            self.assertEqual(edl.left_edl, left, seen)

    def test_a_whole_restore_never_restarts_on_another_slot_than_the_backups(self):
        with tempfile.TemporaryDirectory() as td:
            ui = Quiet(["RESTORE"])
            env, dev, edl = make(ui)
            root = Path(td)
            folder = B.Backup(B.Env(ui, dry_run=True), ui, edl, root).run(B.WHOLE)
            m = json.loads((folder / "manifest.json").read_text())
            scratch = root / "probe"
            edl.gpt()
            self.assertIsNone(edl.restart_blocker(scratch, m["active_slot"], clear_command=True))
            self.assertIn("slot the backup ran on", edl.restart_blocker(scratch, "b", clear_command=True))

    def test_recovery_arguments_alone_keep_the_older_restore_from_restarting(self):
        """Round 3: no command, only arguments for the recovery system (a wipe). A partition restore does not restart
        onto them; a whole restore clears them first."""
        for clear in (False, True):
            with tempfile.TemporaryDirectory() as td:
                ui = Quiet()
                env, dev, edl = make(ui)
                misc = bytearray(dev.content("misc"))
                misc[:32] = bytes(32)
                misc[64:84] = b"recovery\n--wipe_data"
                dev.data["misc"] = bytes(misc)
                edl.gpt()
                why = edl.restart_blocker(Path(td) / "probe", None, clear_command=clear)
                if clear:
                    self.assertIsNone(why)
                    self.assertEqual(dev.content("misc")[:2048], bytes(2048))
                else:
                    self.assertIn("recovery command is pending", why or "restart allowed")

    def test_no_restart_when_the_slot_that_would_start_cannot_be_read(self):
        # an older backup that does not say its slot, and a table whose two slots are both marked or both not
        for both in (True, False):
            with tempfile.TemporaryDirectory() as td:
                ui = Quiet()
                env, dev, edl = make(ui)
                for n, e in dev.layout.items():
                    if n.endswith(("_a", "_b")):
                        e["active"] = both
                edl.gpt()
                why = edl.restart_blocker(Path(td) / "probe", None, clear_command=True)
                self.assertIn("cannot be read", why or "restart allowed")

    def test_an_erase_that_reads_back_partly_zeros_partly_ff_counts_as_erased(self):
        with tempfile.TemporaryDirectory() as td:
            ui = Quiet()
            env, dev, edl = make(ui)
            edl.gpt()
            size = edl.table["userdata"]["size"]
            half = (size // 2) // 4096 * 4096
            dev.data["userdata"] = bytes(half) + b"\xff" * (size - half)
            self.assertTrue(edl.verify_erased("userdata", Path(td) / "s"))
            dev.data["userdata"] = bytes(size)
            self.assertTrue(edl.verify_erased("userdata", Path(td) / "s"))
            # one block that is neither: not erased
            dev.data["userdata"] = bytes(half) + b"\xff" * 4096 + b"\x00\x01" + b"\xff" * (size - half - 4098)
            self.assertFalse(edl.verify_erased("userdata", Path(td) / "s"))
            # a block of mixed zero and FF bytes is not an erased block either
            dev.data["userdata"] = b"\x00\xff" * (size // 2)
            self.assertFalse(edl.verify_erased("userdata", Path(td) / "s"))

    def test_the_whole_device_module_proves_itself(self):
        import wholedisk
        ui = Quiet()
        self.assertEqual(wholedisk.self_test(ui, B.Env(ui, dry_run=True)), 0, ui.text)

    def test_the_whole_device_backup_and_restore_run_as_the_starters_run_python(self):
        # -I, as the three starters start it: the installer must find wholedisk.py itself
        here = Path(__file__).resolve().parents[1]
        r = subprocess.run([sys.executable, "-I", "-W", "ignore", str(here / "bookedos.py"), "--dry-run", "--no-colour"],
                           input="1\n1\n2\n1\nRESTORE\n5\n", capture_output=True, text=True, timeout=600, cwd=str(here))
        out = r.stdout + r.stderr
        self.assertEqual(r.returncode, 0, out[-3000:])
        self.assertNotIn("Traceback", out, out[-3000:])
        self.assertIn("the whole storage", out)
        self.assertIn("backup complete", out)
        self.assertIn("the backup is complete and intact", out)

    def test_closed_input_ends_the_menu_instead_of_looping(self):
        out = io.StringIO()
        real_input, real_stdout = builtins.input, sys.stdout

        def eof(prompt=""):
            raise EOFError
        builtins.input, sys.stdout = eof, out
        try:
            rc = B.main(["--dry-run", "--no-colour"])
        finally:
            builtins.input, sys.stdout = real_input, real_stdout
        self.assertEqual(rc, 0)
        self.assertIn("Bye.", out.getvalue())


class Waiting(unittest.TestCase):
    def test_a_device_the_computer_cannot_open_yet_gets_the_driver_steps_then_is_taken_once_it_can(self):
        ui = Quiet()
        e = B.Edl(B.Env(ui, dry_run=True), ui)
        seen = iter([{"edl": False, "dump": False}, {"edl": False, "dump": True},
                     {"edl": True, "edl_access": False, "edl_error": "NotImplementedError: Operation not supported"},
                     {"edl": True, "edl_access": False}, {"edl": True, "edl_access": True}])
        e.present = lambda: next(seen)
        real_sleep, B.time.sleep = B.time.sleep, lambda s: None
        try:
            self.assertTrue(e.wait())
        finally:
            B.time.sleep = real_sleep
        t = ui.text
        self.assertIn("dump mode", t)
        self.assertEqual(t.count("cannot be opened") + t.count("WinUSB") + t.count("may not reach it"), 1, "said once")
        self.assertIn("EDL connection detected", t)
        self.assertNotIn("9008", t)


@unittest.skipUnless((B.SITE / "edlclient").exists(), "the bundled EDL tool is not staged")
class RealTool(unittest.TestCase):
    """The bundled tool and USB stack on this computer, with no device attached."""

    def setUp(self):
        # never compete with a real job: with a Go 7 in EDL these tests would open it (2026-11-11, mid-backup)
        seen = B.Env(Quiet()).usb_probe()
        if seen.get("edl") or seen.get("dump"):
            self.skipTest("a device is in EDL or dump mode on this computer")

    def test_the_usb_stack_loads_from_this_folder(self):
        r = B.Env(Quiet()).usb_probe()
        self.assertNotIn("error", r, r)
        self.assertFalse(r["edl"])

    def test_a_command_with_no_device_is_stopped_and_reported_as_a_lost_connection(self):
        ui = Quiet()
        edl = B.Edl(B.Env(ui), ui)
        edl.workdir = Path(tempfile.mkdtemp())
        t0 = time.time()
        with self.assertRaises(B.TransportDead):
            edl.read("misc", edl.workdir / "x", 1 << 20)
        self.assertLess(time.time() - t0, 60, "the installer does not wait on a missing device")


@unittest.skipUnless(sys.platform == "darwin" and (B.PAYLOAD / "python").exists(), "macOS launcher")
class Launchers(unittest.TestCase):
    def setUp(self):
        # the real launcher needs the loader the kit no longer ships: a copy fetched before, or the maintainer's own
        kept = B.TOOLS / "go7_loader.bin"
        if not kept.exists():
            own = B.HERE.parent / "downloads" / "go7_loader.bin"
            if not own.exists() or B.sha256_file(own) != B.LOADER_SHA:
                self.skipTest("no device loader on this computer (the installer fetches it on first start)")
            B.TOOLS.mkdir(exist_ok=True)
            shutil.copy2(own, kept)

    def run_launcher(self, cmd):
        r = subprocess.run(cmd, input="6\n\n", capture_output=True, text=True, timeout=120, cwd=str(B.ROOT))
        return r.returncode, r.stdout + r.stderr

    def test_the_mac_launcher_starts_on_its_own_python_and_checks_the_folder(self):
        rc, out = self.run_launcher(["bash", "Start on Mac.command", "--no-colour"])
        self.assertIn("installer files complete", out, out[-2000:])
        self.assertIn("USB ready", out)
        self.assertIn("Bye.", out)
        self.assertIn("Python 3.12", (sorted(B.LOGS.glob("session-*.log"))[-1]).read_text())

    def test_the_mac_launcher_takes_the_download_flag_off_read_only_files(self):
        """2026-12-16, a user's Mac: the USB library is read-only in the kit, the flag stayed on it, macOS blocked it.
        Only the launcher's own two lines run here, on plain files: nothing flagged is ever loaded."""
        top = Path(tempfile.mkdtemp())
        lib = top / "installer-files" / "payload" / "runtime" / "macos" / "lib name.dylib"
        lib.parent.mkdir(parents=True)
        (top / "installer-files" / "payload" / "python").mkdir()
        lib.write_bytes(b"x")
        subprocess.run(["xattr", "-w", "com.apple.quarantine", "0081;0;Test;", str(lib)], check=True)
        lib.chmod(0o444)
        text = (B.ROOT / "Start on Mac.command").read_text().splitlines()
        steps = [x for x in text if x.startswith(("chmod -R u+w", "xattr -dr"))]
        self.assertEqual([x.split()[0] for x in steps], ["chmod", "xattr"])
        subprocess.run(["bash", "-c", "\n".join(steps)], env=dict(os.environ, DIR=str(top), SRC=str(top / "installer-files")), check=True)
        flags = subprocess.run(["xattr", str(lib)], capture_output=True, text=True, check=True).stdout
        self.assertNotIn("com.apple.quarantine", flags)
        shutil.rmtree(top)

    def test_the_sh_launcher_works_on_a_mac_too(self):
        rc, out = self.run_launcher(["sh", "start-on-linux.sh", "--no-colour"])
        self.assertIn("USB ready", out, out[-2000:])
        self.assertIn("Bye.", out)


if __name__ == "__main__":
    unittest.main()


class DigestOff(SmallChunks):
    """The default since 2026-11-11: the loader's own checksum is never asked for (a 1 GiB request left a real Go 7's
    loader in Sahara error state); every part is proved by reading it again, and a restore compares by reading."""

    def test_backup_never_asks_the_loader_and_proves_every_part_by_two_reads(self):
        self.assertFalse(B.DEVICE_DIGEST)
        ui = Quiet()
        env, dev, edl = make(ui)
        dest = self.backup(ui, edl)
        self.assertIsNotNone(dest, ui.text)
        m = json.loads((dest / "manifest.json").read_text())
        for name, _ in B.PARTITIONS:
            self.assertEqual(m["partitions"][name]["verified"], "read twice", name)
        self.assertFalse(any("getsha256digest" in " ".join(map(str, c)) for c in dev.calls), "a checksum was asked for")

    def test_device_sha_reads_back_when_the_checksum_is_off(self):
        ui = Quiet()
        env, dev, edl = make(ui)
        self.assertTrue(edl.connect())
        e = edl.table["misc"]
        want = hashlib.sha256(dev.content("misc")[:MIB]).hexdigest()
        self.assertEqual(edl.device_sha(e["offset"], MIB), want)
        self.assertTrue(edl.matches("misc", [want], MIB))
        self.assertFalse(any("getsha256digest" in " ".join(map(str, c)) for c in dev.calls))


class AdbIntoEdl(unittest.TestCase):
    """USB debugging on: the installer restarts the running device into EDL mode; the cable is the fallback."""

    def edl(self, ui, adb_out, states, brand="onyx"):
        calls = []

        def runner(args):
            calls.append(args)
            if args == ["devices"]:
                return adb_out
            if args[-1] == "ro.product.brand":
                return brand + "\n"
            if args[-1] == "ro.booxos.build":
                return "\n"
            return ""
        e = B.Edl(B.Env(ui, dry_run=True), ui, runner=lambda *a: (0, ""), adb_runner=runner)
        seq = iter(states)
        last = [states[-1]]
        e.present = lambda: next(seq, last[0])
        return e, calls

    def test_after_two_android_devices_were_listed_the_one_left_is_not_switched(self):
        """Round 8: two entries, then the first is unplugged and the other is the only one. It is not sent anywhere."""
        ui = Quiet()
        outs = iter(["List of devices attached\nGO7A\tdevice\nGO7B\toffline\n"])
        e, calls = self.edl(ui, "List of devices attached\nGO7B\tdevice\n", [{"adb": ["2207:0006"]}])
        first = [True]
        inner = e.adb_runner

        def runner(args):
            if args == ["devices"] and first[0]:
                first[0] = False
                calls.append(args)
                return next(outs)
            return inner(args)
        e.adb_runner = runner
        ticks = iter([0, 0, 0.01, 0.02, 0.03, 0.04, 0.05, 9, 9, 9, 9, 9, 9, 9])
        real, B.time.sleep = B.time.sleep, lambda *_: None
        try:
            with mock.patch.object(B.time, "time", side_effect=lambda: next(ticks, 9)):
                self.assertFalse(e.wait(timeout=1, cable_after=99))
        finally:
            B.time.sleep = real
        self.assertFalse([c for c in calls if "reboot" in c])

    def test_the_adb_server_is_stopped_once_the_device_is_in_edl_mode(self):
        """3.20 (clean-room install 2026-12-12): the adb server left running asked the freshly written system "Allow USB
        debugging?" at its first start; behind that question Android never started the setup screen, and BookedOS's own
        check said the home screen was not running. The wait stops the server however it ends."""
        ui = Quiet()
        e, calls = self.edl(ui, "List of devices attached\nGO7\tdevice\n",
                            [{"adb": ["2207:0006"]}, {"edl": True, "edl_access": True}])
        ui.log = lambda *_: None
        real, B.time.sleep = B.time.sleep, lambda *_: None
        try:
            self.assertTrue(e.wait(timeout=60, cable_after=99))
        finally:
            B.time.sleep = real
        self.assertTrue([c for c in calls if "reboot" in c])
        self.assertEqual(calls[-1], ["kill-server"])

    def test_the_adb_server_is_stopped_when_the_wait_gives_up(self):
        ui = Quiet()
        e, calls = self.edl(ui, "List of devices attached\nGO7\tunauthorized\n", [{"adb": ["2207:0006"]}])
        ticks = iter([0, 0, 0.01, 0.02, 0.03, 9, 9, 9, 9, 9])
        real, B.time.sleep = B.time.sleep, lambda *_: None
        try:
            with mock.patch.object(B.time, "time", side_effect=lambda: next(ticks, 9)):
                self.assertFalse(e.wait(timeout=1, cable_after=99))
        finally:
            B.time.sleep = real
        self.assertEqual(calls[-1], ["kill-server"])

    def test_an_allowed_device_beside_an_offline_one_is_never_restarted(self):
        """Review 2026-12-09: the Go 7 may be the entry adb lists as offline, and the allowed one another reader."""
        ui = Quiet()
        e, calls = self.edl(ui, "List of devices attached\nOTHER1\tdevice\nGO7\toffline\n", [{"adb": ["2207:0006"]}])
        ui.log = lambda *_: None
        self.assertEqual(e.adb_to_edl(), "many")
        self.assertFalse([c for c in calls if "reboot" in c])

    def test_an_allowed_device_beside_one_still_asking_is_never_restarted(self):
        ui = Quiet()
        e, calls = self.edl(ui, "List of devices attached\nOTHER1\tdevice\nGO7\tunauthorized\n", [{"adb": ["2207:0006"]}])
        logged = []
        ui.log = logged.append
        self.assertEqual(e.adb_to_edl(), "many")
        self.assertFalse([c for c in calls if "reboot" in c])
        self.assertEqual(logged, ["[installer] adb lists 2 devices: device, unauthorized"])   # states, no serial numbers

    def test_a_refused_restart_is_not_reported_as_sent(self):
        ui = Quiet()
        e, calls = self.edl(ui, "List of devices attached\nABC123\tdevice\n", [{"adb": ["2207:0006"]}])
        inner = e._adb
        e._adb = lambda *a, **k: "error: closed\n" if "reboot" in a else inner(*a, **k)
        self.assertEqual(e.adb_to_edl(), "refused")

    def test_a_device_in_edl_mode_beside_another_android_device_is_not_taken(self):
        """Round 3: the Go 7 meant is still in Android; another one is already in EDL mode."""
        ui = Quiet()
        e, calls = self.edl(ui, "List of devices attached\nABC123\tdevice\n",
                            [{"adb": ["2207:0006"], "edl": True, "edl_access": True}])
        real, B.time.sleep = B.time.sleep, lambda *_: None
        try:
            self.assertFalse(e.wait(timeout=0.05, cable_after=0))
        finally:
            B.time.sleep = real
        self.assertNotIn("EDL connection detected (", ui.text)      # the steps on screen quote those words; the result has the time
        self.assertIn("another Android device is connected", ui.text)
        self.assertFalse([c for c in calls if "reboot" in c])

    def test_after_the_switch_was_sent_a_mixed_bus_is_still_not_taken(self):
        """Round 4: the tablet that was told to switch is still an Android device on USB, and ANOTHER one shows up in
        EDL mode."""
        ui = Quiet()
        e, calls = self.edl(ui, "List of devices attached\nABC123\tdevice\n",
                            [{"adb": ["2207:0006"]}, {"adb": ["2207:0006"], "edl": True, "edl_access": True}])
        real, B.time.sleep = B.time.sleep, lambda *_: None
        try:
            self.assertFalse(e.wait(timeout=0.05, cable_after=0))
        finally:
            B.time.sleep = real
        self.assertNotIn("EDL connection detected (", ui.text)

    def test_usb_debugging_reaches_edl_without_the_cable(self):
        ui = Quiet()
        e, calls = self.edl(ui, "List of devices attached\nABC123\tdevice\n",
                            [{"adb": ["2207:0006"]}, {"adb": []}, {"edl": True, "edl_access": True}])
        self.assertTrue(e.wait(timeout=30))
        self.assertIn(["-s", "ABC123", "reboot", "edl"], calls)
        self.assertIn("EDL connection detected", ui.text)
        self.assertNotIn("Press and HOLD the cable", ui.text)

    def test_not_a_boox_is_left_alone(self):
        ui = Quiet()
        e, calls = self.edl(ui, "List of devices attached\nP1\tdevice\n",
                            [{"adb": ["18d1:4ee7"]}, {"edl": True, "edl_access": True}], brand="google")
        self.assertTrue(e.wait(timeout=30))
        self.assertFalse(any(c[-2:] == ["reboot", "edl"] for c in calls))
        self.assertIn("not a Boox", ui.text)

    def test_cable_steps_when_nothing_answers(self):
        ui = Quiet()
        e, _ = self.edl(ui, "List of devices attached\n", [{"adb": []}])
        self.assertFalse(e.wait(timeout=2, cable_after=0))
        self.assertIn("Press and HOLD the cable", ui.text)


class LoaderFetch(unittest.TestCase):
    """The loader is not shipped: fetched once (asked first), kept only with the pinned SHA-256, or picked up from the folder."""

    def setUp(self):
        self.td = Path(tempfile.mkdtemp())
        self.saved = (B.HERE, B.ROOT, B.TOOLS, B.LOADER, B.LOADER_SHA, B.LOADER_URL)
        self.good = b"firehose loader bytes"
        B.HERE = B.ROOT = self.td
        B.TOOLS, B.LOADER = self.td / ".tools", self.td / "payload" / "go7_loader.bin"
        B.LOADER_SHA = hashlib.sha256(self.good).hexdigest()

    def tearDown(self):
        B.HERE, B.ROOT, B.TOOLS, B.LOADER, B.LOADER_SHA, B.LOADER_URL = self.saved
        shutil.rmtree(self.td, ignore_errors=True)

    def serve(self, data):
        f = self.td / "served.bin"
        f.write_bytes(data)
        B.LOADER_URL = f.as_uri()

    def test_fetched_once_and_checked(self):
        self.serve(self.good)
        ui = Quiet(["y"])
        env = B.Env(ui, dry_run=True)
        self.assertTrue(env.ensure_loader())
        self.assertEqual((self.td / ".tools" / "go7_loader.bin").read_bytes(), self.good)
        self.assertIn("--loader=" + str(self.td / ".tools" / "go7_loader.bin"), B.Edl(env, ui).argv("printgpt"))
        ui2 = Quiet([])            # next start: no question, no fetch
        B.LOADER_URL = "http://invalid.invalid/none"
        self.assertTrue(B.Env(ui2, dry_run=True).ensure_loader())
        self.assertNotIn("Fetch it now", ui2.text)

    def test_wrong_file_is_not_kept(self):
        self.serve(b"something else")
        ui = Quiet(["y"])
        self.assertFalse(B.Env(ui, dry_run=True).ensure_loader())
        self.assertFalse((self.td / ".tools" / "go7_loader.bin").exists())
        self.assertIn("SHA-256 differs", ui.text)

    def test_declined_fetch_stops_cleanly(self):
        ui = Quiet(["n"])
        self.assertFalse(B.Env(ui, dry_run=True).ensure_loader())
        self.assertIn("put the file", ui.text)

    def test_a_file_put_in_the_folder_is_used(self):
        (self.td / "prog_firehose.bin").write_bytes(self.good)
        ui = Quiet([])
        self.assertTrue(B.Env(ui, dry_run=True).ensure_loader())
        self.assertNotIn("Fetch it now", ui.text)


class WindowsKit(unittest.TestCase):
    """Windows needs no Python install and no Zadig walkthrough: the launcher prefers the bundled Python, and the
    driver step opens the bundled Zadig. (Checked here as text; a real Windows run is on the release checklist.)"""

    def test_launcher_prefers_the_bundled_python(self):
        bat = (B.ROOT / "Start on Windows.bat").read_text()
        self.assertLess(bat.index("payload\\python\\windows-%ARCH%\\python.exe"), bat.index("py -3"))
        self.assertIn('PROCESSOR_ARCHITECTURE%"=="ARM64"', bat)

    def test_driver_step_opens_the_bundled_zadig(self):
        ui = Quiet()
        e = B.Edl(B.Env(ui, dry_run=True), ui, runner=lambda *a: (0, ""))
        e.windows_edl_driver = lambda: "none"   # the exact 05C6:9008 entry has no driver: the one case Zadig opens for
        opened = []
        saved = (sys.platform, getattr(os, "startfile", None), B.RUNTIME)
        with tempfile.TemporaryDirectory() as td:
            (Path(td) / "windows").mkdir()
            (Path(td) / "windows" / "zadig.exe").write_bytes(b"MZ")
            B.RUNTIME = Path(td)
            sys.platform = "win32"
            os.startfile = lambda path, cwd=None: opened.append((path, cwd))
            try:
                e.access_help("")
            finally:
                sys.platform, B.RUNTIME = saved[0], saved[2]
                if saved[1] is None:
                    del os.startfile
                else:
                    os.startfile = saved[1]
        self.assertEqual(len(opened), 1)
        self.assertTrue(opened[0][0].endswith("zadig.exe"))
        self.assertIn("Install Driver", ui.text)
        self.assertIn("05C6 9008", ui.text)          # the user picks the entry by its USB ID
        self.assertIn("Install WCID Driver", ui.text)  # an empty pick must not be mistaken for the driver step

    def test_staged_zadig_lists_every_device(self):
        """Zadig hides devices that already have a driver; Windows Update often gives 05C6:9008 its Qualcomm one,
        so with list_all off the list is empty and only Install WCID Driver is offered (field report, 2026-12-01)."""
        stage = (Path(__file__).resolve().parents[2] / "tools" / "installer-stage.py")
        if not stage.exists():
            self.skipTest("not in the source tree")
        self.assertRegex(stage.read_text(), r"\[device\]\nlist_all = true\n")


# ----------------------------------------------------------------------------- milestone 0 of the web installer plan
class Milestone0(SmallChunks):
    """docs/specs/WEB-INSTALLER.md milestone 0: rules A to D (section 5a) in the kit, with the review findings that
    named the shipped kit's Restore and handoff bugs."""

    def take(self, mode=B.FULL, **kw):
        ui = Quiet()
        env, dev, edl = make(ui, **kw)
        dest = self.backup(ui, edl, mode)
        self.assertIsNotNone(dest, ui.text)
        return dev, dest

    def restore(self, dev, dest, answers=("RESTORE",), runner=None):
        ui = Quiet(list(answers))
        edl = B.FakeEdl(B.Env(ui, dry_run=True), ui, dev)
        if runner:
            edl.runner = runner(edl)
        ok = B.Restore(edl.env, ui, edl, self.root).run(dest)
        return ok, ui

    @staticmethod
    def changes(dev):
        return [c for c in dev.calls if any(v in c for v in ("w", "ws", "e", "reset"))]

    # unreadable is never "different" (round 1 finding 7, round 2 finding 2)
    def test_an_unreadable_system_comparison_writes_erases_and_restarts_nothing(self):
        for name in ("boot_a", "metadata"):
            for mode in (B.FULL, B.SYSTEM_ONLY):
                dev, dest = self.take(mode)
                dev.data["super"] = bytes(dev.layout["super"]["size"])
                dev.unreadable = {name}
                dev.calls.clear()
                ok, ui = self.restore(dev, dest)
                self.assertFalse(ok, ui.text)
                self.assertIn("could not be read to compare", ui.text)
                self.assertEqual(self.changes(dev), [], (name, mode))
                self.assertEqual(dev.reset_count, 0)
                shutil.rmtree(dest)

    def test_an_unreadable_personal_data_comparison_writes_nothing(self):
        dev, dest = self.take()
        dev.data["super"] = bytes(dev.layout["super"]["size"])
        dev.unreadable = {"userdata"}
        dev.calls.clear()
        ok, ui = self.restore(dev, dest)
        self.assertFalse(ok)
        self.assertEqual(self.changes(dev), [])

    def test_an_unreadable_whole_device_comparison_writes_nothing(self):
        ui = Quiet()
        env, dev, edl = make(ui)
        dest = B.Backup(env, ui, edl, self.root).run(B.WHOLE)
        self.assertIsNotNone(dest, ui.text)
        for name in ("boot_a", "metadata", "userdata"):
            dev.unreadable = {name}
            dev.put_span(dev.layout["super"]["offset"], b"\xa5" * 4096)
            dev.calls.clear()
            ui = Quiet(["RESTORE"])
            edl = B.FakeEdl(B.Env(ui, dry_run=True), ui, dev)
            self.assertFalse(B.Restore(edl.env, ui, edl, self.root).run(dest), name)
            self.assertIn("could not be read to compare", ui.text)
            self.assertEqual(self.changes(dev), [], name)

    # rule B: the pending wipe of a system-only Restore survives an interruption
    def test_a_system_only_restore_interrupted_after_metadata_still_wipes_on_the_next_run(self):
        dev, dest = self.take(B.SYSTEM_ONLY)
        dev.data["metadata"] = os.urandom(dev.layout["metadata"]["size"])
        old = os.urandom(dev.layout["userdata"]["size"])
        dev.data["userdata"] = old

        def stop_at_the_wipe(edl):
            def run(args, timeout, idle, show):
                if "e" in args:
                    raise KeyboardInterrupt
                return dev(args, timeout, idle, show)
            return run
        ok, ui = self.restore(dev, dest, runner=stop_at_the_wipe)
        self.assertFalse(ok)
        self.assertEqual(dev.reset_count, 0)
        self.assertEqual(dev.content("userdata"), old, "interrupted after metadata, before the wipe")
        self.assertEqual(raw_of(dest, "metadata"), dev.content("metadata"))
        # the next run finds every system partition equal, and still wipes before it restarts
        ok, ui = self.restore(dev, dest)
        self.assertTrue(ok, ui.text)
        self.assertEqual(dev.content("userdata"), bytes(len(old)))
        self.assertEqual(dev.reset_count, 1)

    def test_a_wipe_that_does_not_read_back_erased_stops_without_a_restart(self):
        dev, dest = self.take(B.SYSTEM_ONLY)

        def half_erase(edl):
            def run(args, timeout, idle, show):
                rc, out = dev(args, timeout, idle, show)
                if "e" in args:
                    ud = bytearray(dev.content("userdata"))
                    ud[-1] = 7
                    dev.data["userdata"] = bytes(ud)
                return rc, out
            return run
        ok, ui = self.restore(dev, dest, runner=half_erase)
        self.assertFalse(ok)
        self.assertIn("did not read back erased", ui.text)
        self.assertEqual(dev.reset_count, 0)

    # rule C: a Restore that cannot set the slot is refused before its first write
    def test_a_restore_that_cannot_set_slot_a_is_refused_before_any_write(self):
        dev, dest = self.take(B.SYSTEM_ONLY)
        dev.slot = "b"
        for n, e in dev.layout.items():
            if n.endswith(("_a", "_b")):
                e["active"] = n.endswith("_b")
        dev.calls.clear()
        ok, ui = self.restore(dev, dest)
        self.assertFalse(ok)
        self.assertIn("second system slot", ui.text)
        self.assertEqual(self.changes(dev), [])

    def test_a_partition_backup_of_a_slot_b_system_is_refused_before_any_write(self):
        # the device has since switched to slot A: this backup would put a slot B system under a slot A table
        dev, dest = self.take(B.SYSTEM_ONLY)
        mf = dest / "manifest.json"
        m = json.loads(mf.read_text())
        m["active_slot"] = "b"
        mf.write_text(json.dumps(m))
        dev.data["super"] = bytes(dev.layout["super"]["size"])
        dev.calls.clear()
        ok, ui = self.restore(dev, dest)
        self.assertFalse(ok)
        self.assertIn("second system slot", ui.text)
        self.assertEqual(self.changes(dev), [])

    # rule B: never restart into a pending recovery command
    def test_restore_never_restarts_into_a_pending_recovery_command(self):
        ui = Quiet()
        env, dev, edl = make(ui)
        misc = bytearray(dev.content("misc"))
        misc[:32] = b"boot-recovery".ljust(32, b"\0")
        dev.data["misc"] = bytes(misc)                     # the backup holds a pending wipe
        dest = self.backup(ui, edl, B.SYSTEM_ONLY)
        dev.data["super"] = bytes(dev.layout["super"]["size"])
        ok, ui = self.restore(dev, dest)
        self.assertFalse(ok)
        self.assertIn("recovery command is pending", ui.text)
        self.assertEqual(dev.reset_count, 0)

    # rule A: another unit after the preflight, or before the restart, gets nothing
    def test_another_unit_after_the_check_receives_no_write_erase_or_restart(self):
        dev, dest = self.take(B.SYSTEM_ONLY)
        dev.data["super"] = bytes(dev.layout["super"]["size"])
        for when in ("w", "reset"):
            other = B.FakeDevice(emmc_serial=77770000)
            other.sahara = False

            def swap(edl, when=when, other=other):
                state = {"to": dev}

                def run(args, timeout, idle, show):
                    if when in [a for a in args if not a.startswith("--")][:1] or (when == "reset" and "rs" in args
                                                                                   and state["to"] is dev and dev.calls.count(["reset"]) == 0
                                                                                   and any("e" in c for c in dev.calls)):
                        state["to"] = other
                    return state["to"](args, timeout, idle, show)
                return run
            ok, ui = self.restore(dev, dest, runner=swap)
            self.assertFalse(ok, when)
            self.assertEqual([c for c in other.calls if any(v in c for v in ("w", "ws", "e", "reset"))], [], when)
            self.assertGreater(other.refused, 0, when)
            self.assertEqual(other.reset_count, 0)
            self.assertIn("not the one this job started with", ui.text)

    def test_a_device_that_does_not_name_its_storage_is_never_worked_on(self):
        dev, dest = self.take(B.SYSTEM_ONLY)

        def silent(edl):
            def run(args, timeout, idle, show):
                rc, out = dev(args, timeout, idle, show)
                return rc, "\n".join(l for l in out.splitlines() if "serial_num" not in l)
            return run
        dev.calls.clear()
        ok, ui = self.restore(dev, dest, runner=silent)
        self.assertFalse(ok)
        self.assertIn("did not say which unit", ui.text)
        self.assertEqual(self.changes(dev), [])

    def test_every_command_of_an_operation_names_the_unit_it_confirmed(self):
        ui = Quiet()
        env, dev, edl = make(ui)
        seen = []
        edl.runner = lambda args, *a: (seen.append(args), dev(args, *a))[1]
        self.assertTrue(edl.connect())
        edl.erase("userdata")
        self.assertFalse(any(a.startswith(B.EXPECT_OPT) for a in seen[0]), "the first read finds out who it is")
        self.assertIn(B.EXPECT_OPT + "214:11112222", seen[-1])
        self.assertFalse(any(a.startswith(B.MODEL_OPT) for s in seen for a in s), "the model check ships switched off")

    def test_conflicting_identifiers_are_never_the_same_device(self):
        self.assertIs(B.same_device({"emmc": "1:2", "chip": "aa"}, {"emmc": "1:2", "chip": "bb"}), False)
        self.assertIs(B.same_device({"emmc": "1:2"}, {"chip": "bb"}), None)
        self.assertIs(B.same_device({"emmc": "1:2", "chip": "aa"}, {"emmc": "1:2"}), True)

    # rule D: personal data only from a coherent capture
    def test_a_backup_records_whether_it_was_taken_in_one_go(self):
        dev, dest = self.take()
        self.assertEqual(B.load_manifest(dest)["capture"], {"session": "continuous"})

    def test_a_backup_across_a_lost_connection_is_rechecked_against_the_device(self):
        ui = Quiet()
        env, dev, edl = make(ui)
        orig = dev.__call__
        state = {"n": 0}

        def drop_once(args, timeout, idle, show):
            if "rs" in args:
                state["n"] += 1
                if state["n"] == 3:
                    return 1, "Device detected :)\nusb.core.USBError: [Errno 32] Pipe error\n"
            return orig(args, timeout, idle, show)
        edl.runner = drop_once
        edl.usb_reset = lambda: False
        dest = self.backup(ui, edl)
        self.assertIsNotNone(dest, ui.text)
        self.assertEqual(B.load_manifest(dest)["capture"], {"session": "resumed", "rechecked": True})
        self.assertIn("still matches the device", ui.text)

    def test_a_device_that_changed_while_the_connection_was_down_gives_no_backup(self):
        ui = Quiet()
        env, dev, edl = make(ui)
        orig = dev.__call__
        state = {"n": 0}

        def drop_and_change(args, timeout, idle, show):
            if "rs" in args and int(args[args.index("rs") + 1]) * 512 >= dev.layout["userdata"]["offset"]:
                state["n"] += 1   # during the personal data, long after boot_a was stored
                if state["n"] == 3:
                    dev.data["boot_a"] = bytes(dev.layout["boot_a"]["size"])   # it ran in between
                    return 1, "Device detected :)\nusb.core.USBError: [Errno 32] Pipe error\n"
            return orig(args, timeout, idle, show)
        edl.runner = drop_and_change
        edl.usb_reset = lambda: False
        self.assertIsNone(self.backup(ui, edl))
        self.assertIn("changed on the device", ui.text)

    def test_a_legacy_backup_puts_the_system_back_but_never_its_personal_data(self):
        dev, dest = self.take()
        m = B.load_manifest(dest)
        del m["capture"]                                   # as every backup made before milestone 0
        (dest / "manifest.json").write_text(json.dumps(m))
        dev.data["super"] = bytes(dev.layout["super"]["size"])
        dev.data["userdata"] = os.urandom(dev.layout["userdata"]["size"])
        dev.calls.clear()
        ok, ui = self.restore(dev, dest, answers=["2"])    # Back
        self.assertFalse(ok)
        self.assertEqual(self.changes(dev), [])
        ok, ui = self.restore(dev, dest, answers=["1", "RESTORE"])
        self.assertTrue(ok, ui.text)
        self.assertEqual(raw_of(dest, "super"), dev.content("super"))
        self.assertEqual(dev.content("userdata"), bytes(dev.layout["userdata"]["size"]), "wiped, not restored")
        self.assertFalse([c for c in dev.calls if "ws" in c], "no personal data part written")

    def test_a_legacy_whole_device_backup_puts_the_system_back_and_wipes_the_data(self):
        import wholedisk
        ui = Quiet()
        env, dev, edl = make(ui)
        dest = B.Backup(env, ui, edl, self.root).run(B.WHOLE)
        m = B.load_manifest(dest)
        self.assertEqual(m["capture"], {"session": "continuous"})
        del m["capture"]
        (dest / "manifest.json").write_text(json.dumps(m))
        e = dev.layout["super"]
        dev.put_span(e["offset"], b"\xa5" * 4096)
        dev.data["userdata"] = os.urandom(dev.layout["userdata"]["size"])
        ui = Quiet(["1", "RESTORE"])
        edl = B.FakeEdl(B.Env(ui, dry_run=True), ui, dev)
        self.assertTrue(B.Restore(edl.env, ui, edl, self.root).run(dest), ui.text)
        self.assertEqual(dev.content("super"), wholedisk.extract(dest, m, "super"))
        self.assertEqual(dev.content("userdata"), bytes(dev.layout["userdata"]["size"]))
        with self.assertRaises(B.Abort):
            wholedisk.restore(ui, edl, dest, m, "all", yes=True)

    def test_a_resumed_whole_device_backup_is_rechecked_before_it_counts(self):
        import wholedisk
        ui = Quiet()
        env, dev, edl = make(ui)
        edl.connect()
        dest = self.root / "w"
        self.assertEqual(wholedisk.backup(ui, edl, dest, chunk=MIB, stop_after=3), 9)
        edl2 = B.FakeEdl(env, ui, dev)
        edl2.connect()
        self.assertEqual(wholedisk.backup(ui, edl2, dest, chunk=MIB), 0, ui.text)
        self.assertEqual(B.load_manifest(dest)["capture"], {"session": "resumed", "rechecked": True})

    # the manifest's coverage is checked before anything else (round 1 finding 5)
    def test_a_manifest_that_does_not_cover_what_it_claims_is_refused(self):
        dev, dest = self.take()
        good = (dest / "manifest.json").read_text()
        for break_it in (lambda m: m["partitions"]["boot_a"].update(gz_file="../boot_a.img.gz"),
                         lambda m: m["partitions"]["userdata"]["chunks"].pop(1),
                         lambda m: m["partitions"]["userdata"]["chunks"][1].update(offset=7),
                         lambda m: m["partitions"]["misc"].update(gz_file=m["partitions"]["boot_a"]["gz_file"]),
                         lambda m: m["partitions"]["super"].pop("sha256")):
            m = json.loads(good)
            break_it(m)
            (dest / "manifest.json").write_text(json.dumps(m))
            ui = Quiet()
            self.assertIsNone(B.verify_backup(dest, ui))
            self.assertIn("does not hold together", ui.text)

    def test_a_whole_device_manifest_that_does_not_cover_the_storage_is_refused(self):
        import wholedisk
        ui = Quiet()
        env, dev, edl = make(ui)
        edl.connect()
        dest = self.root / "w"
        self.assertEqual(wholedisk.backup(ui, edl, dest, chunk=MIB), 0)
        good = (dest / "manifest.json").read_text()
        for break_it in (lambda m: m["parts"].pop("2"),
                         lambda m: m["parts"]["1"].update(size=5),
                         lambda m: m["parts"]["0"].update(gz_file="/etc/passwd")):
            m = json.loads(good)
            break_it(m)
            (dest / "manifest.json").write_text(json.dumps(m))
            with self.assertRaises(B.Abort):
                wholedisk.check(ui, dest)

    # stock means a known boot chain, not one header field (round 1 finding 4)
    def test_verified_boot_on_over_an_unknown_boot_chain_is_not_stock(self):
        dev, dest = self.take(B.SYSTEM_ONLY, boot_a=os.urandom(MIB))
        m = B.load_manifest(dest)
        self.assertEqual(m["system"], "unknown")
        self.assertIsNone(m["stock_build"])
        self.root = self.root.parent / "second"           # two backups in the same second
        dev, dest = self.take(B.SYSTEM_ONLY)
        self.assertEqual(B.load_manifest(dest)["system"], "stock")
        self.assertTrue(B.backup_stock_build(dest, B.load_manifest(dest)))

    def test_the_known_stock_build_is_the_onyx_42_boot_chain(self):
        build = B.STOCK_BUILDS["Onyx 4.2, 2026-04-21 (Android 13)"]
        manifest = json.loads((B.IMAGE_DIR / "manifest.json").read_text())
        if manifest.get("layout") == "any":
            self.skipTest("the any-firmware payload has no pinned boot chain (admission and the signed profile take its place)")
        image = manifest["requires"]
        self.assertEqual((build["boot_a"], build["dtbo_a"]), (image["boot_a"], image["dtbo_a"]),
                         "the stock build BookedOS is installed over")

    # the model check before any loader byte: shipped off, and it never passes on missing values
    def test_the_model_check_passes_only_on_both_values(self):
        model = "hwid=0013f0e100000000,pkhash=d40eee56f3194665"
        self.assertTrue(B.model_ok("0013F0E100000000", "d40eee56f3194665ffff", model))
        self.assertFalse(B.model_ok("0014d0e100000000", "d40eee56f3194665", model))
        self.assertFalse(B.model_ok(None, "d40eee56f3194665", model))
        self.assertFalse(B.model_ok("0013f0e100000000", None, model))
        self.assertFalse(B.model_ok("0013f0e100000000", "d40eee56f3194665", ""))
        self.assertFalse(B.MODEL_CHECK, "switched on only after milestone 2 qualifies the values")

    # Windows: no Zadig for a busy device, two devices, or an unknown binding (round 3 finding 4)
    def test_windows_opens_zadig_only_for_an_unbound_exact_entry(self):
        self.assertEqual(B.windows_driver_advice(2, "none"), "many")
        self.assertEqual(B.windows_driver_advice(1, "winusb"), "busy")
        self.assertEqual(B.windows_driver_advice(1, None), "ask")
        self.assertEqual(B.windows_driver_advice(1, "none"), "zadig")
        self.assertEqual(B.windows_driver_advice(1, "qcusbser"), "zadig")
        ui = Quiet()
        e = B.Edl(B.Env(ui, dry_run=True), ui, runner=lambda *a: (0, ""))
        e.windows_edl_driver = lambda: "winusb"
        opened = []
        saved = (sys.platform, getattr(os, "startfile", None))
        sys.platform = "win32"
        os.startfile = lambda path, cwd=None: opened.append(path)
        try:
            e.access_help("Access denied")
        finally:
            sys.platform = saved[0]
            if saved[1] is None:
                del os.startfile
            else:
                os.startfile = saved[1]
        self.assertEqual(opened, [])
        self.assertIn("another program may be using it", ui.text)

    def test_two_devices_in_flashing_mode_are_never_chosen_between(self):
        ui = Quiet()
        env, dev, edl = make(ui)
        e = B.Edl(env, ui, runner=dev)
        seen = iter([{"edl": True, "edl_access": True, "edl_count": 2}] * 2 + [{"edl": True, "edl_access": True, "edl_count": 1}])
        e.present = lambda: next(seen)
        sleeps = []
        saved = time.sleep
        time.sleep = lambda s: sleeps.append(s)
        try:
            self.assertTrue(e.wait(timeout=60))
        finally:
            time.sleep = saved
        self.assertIn("more than one device is in EDL mode", ui.text)

    def test_the_tool_itself_refuses_another_unit_before_any_command(self):
        sys.path.insert(0, str(B.SITE))
        from edlclient.Library import firehose_client as fc
        saved = fc.firehose_client.handle_firehose
        ran = []
        fc.firehose_client.handle_firehose = lambda self, cmd, options: ran.append(cmd) or True
        try:
            B._edl_guards("214:31415926", "")

            class Conn:
                def __init__(self, serial):
                    self.serial = serial

                def get_storage_info(self):
                    return {"manufacturer_id": 214, "serial_num": self.serial} if self.serial else False
            out = io.StringIO()
            saved_out, sys.stdout = sys.stdout, out
            try:
                self.assertFalse(fc.firehose_client.handle_firehose(Conn(99), "w", {}))
                self.assertFalse(fc.firehose_client.handle_firehose(Conn(None), "e", {}))
                self.assertTrue(fc.firehose_client.handle_firehose(Conn(31415926), "printgpt", {}))
            finally:
                sys.stdout = saved_out
            self.assertEqual(ran, ["printgpt"])
            self.assertIn("[installer] another unit", out.getvalue())
        finally:
            fc.firehose_client.handle_firehose = saved
