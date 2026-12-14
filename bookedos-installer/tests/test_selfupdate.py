# SPDX-License-Identifier: AGPL-3.0-only
"""The installer keeps itself current: only a note a pinned key signed, only for this exact kit, only files that match,
and nothing changes when anything is off (no network, a bad file, an older or a foreign note)."""
import hashlib
import io
import json
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path[:0] = [str(HERE.parent), str(HERE)]

import bookedos  # noqa: E402
import selfupdate as S  # noqa: E402
import simdev  # noqa: E402

KID, PUB = simdev.profile_key()
OTHER = int("2233445566778899AABBCCDDEEFF0011" * 2, 16)
NEW_CODE = b"# the newer installer\nVERSION = '9.10'\n"


def envelope(note: dict, d=None) -> bytes:
    text = json.dumps(note, sort_keys=True)
    env = json.loads(simdev.sign_profile(text) if d is None else simdev.sign_profile(text, d))
    env["update"] = env.pop("profile")
    return json.dumps(env).encode()


class Case(unittest.TestCase):
    def setUp(self):
        td = tempfile.TemporaryDirectory()
        self.addCleanup(td.cleanup)
        root = Path(td.name)
        self.here, self.state = root / "installer-files", root / ".state"
        self.here.mkdir()
        (self.here / "bookedos.py").write_bytes(b"# the installer now\n")
        (self.here / "payload").mkdir()
        self.payload = self.here / "payload"
        (self.payload / "payload.sha256").write_text("abc  tool\n")
        (self.payload / "bookedos-image").mkdir()
        (self.payload / "bookedos-image" / "manifest.json").write_text('{"display": "BookedOS 9"}')
        (self.payload / "bookedos-image" / "go7-profile.json").write_text('{"profile": "p"}')
        self.ui = bookedos.Ui(stream=io.StringIO(), colour=False)
        self.served = {}
        self.fetched = []

    def note(self, version="9.10", kits=None, files=None):
        return {"kind": S.KIND, "schema": S.SCHEMA, "device": S.DEVICE, "version": version,
                "kits": [S.kit_id(self.payload)] if kits is None else kits,
                "files": files or {"bookedos.py": {"sha256": hashlib.sha256(NEW_CODE).hexdigest(), "size": len(NEW_CODE)}},
                "page": "https://bookedos.dev/install/"}

    def serve(self, note, env=None, body=NEW_CODE):
        self.served[S.NOTE_URL] = env if env is not None else envelope(note)
        self.served[f"{S.BASE}/{note['version']}/bookedos.py"] = body

    def get(self, url, limit, agent, timeout=10):
        self.fetched.append(url)
        if url not in self.served:
            raise S.UpdateError("no internet")
        return self.served[url][:limit + 1]

    def run_check(self):
        return S.check(self.ui, "9.9", self.here, self.state, self.payload, {KID: PUB}, get=self.get)

    def code(self):
        return (self.here / "bookedos.py").read_bytes()

    def test_a_newer_installer_for_this_kit_is_put_in_place_and_the_old_one_kept(self):
        self.serve(self.note())
        self.assertTrue(self.run_check())
        self.assertEqual(self.code(), NEW_CODE)
        self.assertEqual((self.state / "installer-9.9" / "bookedos.py").read_bytes(), b"# the installer now\n")
        self.assertFalse((self.state / "update-9.10").exists())
        self.assertIn("installer updated to 9.10", self.ui.out.getvalue())

    def test_no_internet_changes_nothing_and_says_nothing(self):
        self.assertFalse(self.run_check())
        self.assertEqual(self.code(), b"# the installer now\n")
        self.assertEqual(self.ui.out.getvalue(), "")

    def test_the_same_or_an_older_version_changes_nothing(self):
        for v in ("9.9", "9.8", "8.99"):
            self.serve(self.note(version=v))
            self.assertFalse(self.run_check())
        self.assertEqual(self.code(), b"# the installer now\n")
        self.assertEqual(len([u for u in self.fetched if u != S.NOTE_URL]), 0)

    def test_a_kit_with_another_profile_or_image_is_another_kit(self):
        before = S.kit_id(self.payload)
        for rel in S.KIT_FILES:
            f = self.payload / rel
            was = f.read_bytes()
            f.write_bytes(was + b" ")
            self.assertNotEqual(S.kit_id(self.payload), before, rel)
            f.write_bytes(was)
        self.assertEqual(S.kit_id(self.payload), before)

    def test_versions_compare_as_numbers(self):
        self.assertGreater(S.version_key("3.21"), S.version_key("3.3"))
        self.serve(self.note(version="9.10"))
        self.assertTrue(self.run_check())

    def test_a_note_signed_by_another_key_is_refused(self):
        self.serve(self.note(), env=envelope(self.note(), OTHER))
        self.assertFalse(self.run_check())
        self.assertEqual(self.code(), b"# the installer now\n")

    def test_a_changed_note_no_longer_verifies(self):
        signed_for_another_kit = self.note(kits=["0" * 64])
        env = json.loads(envelope(signed_for_another_kit))
        env["update"] = env["update"].replace("0" * 64, S.kit_id(self.payload))
        self.serve(self.note(), env=json.dumps(env).encode())     # the files themselves are there and match
        self.assertFalse(self.run_check())
        self.assertEqual(self.code(), b"# the installer now\n")

    def test_a_signed_firmware_profile_is_not_an_update_note(self):
        prof = simdev.sign_profile({"schema": 3, "device": "go7", "version": "9.10"})
        env = json.loads(prof)
        env["update"] = env.pop("profile")
        self.serve(self.note(), env=json.dumps(env).encode())
        self.assertFalse(self.run_check())

    def test_a_file_that_does_not_match_the_note_changes_nothing(self):
        self.serve(self.note(), body=NEW_CODE.replace(b"9.10", b"6.66"))
        self.assertFalse(self.run_check())
        self.assertEqual(self.code(), b"# the installer now\n")
        self.assertIn("could not update itself", self.ui.out.getvalue())

    def test_a_newer_installer_for_another_kit_is_only_mentioned(self):
        self.serve(self.note(kits=["0" * 64]))
        self.assertFalse(self.run_check())
        self.assertEqual(self.code(), b"# the installer now\n")
        self.assertIn("https://bookedos.dev/install/", self.ui.out.getvalue())
        self.assertEqual(self.fetched, [S.NOTE_URL])

    def test_a_note_cannot_write_outside_the_installer_folder(self):
        for name in ("../bookedos.py", "payload/x.py", "Start on Mac.command", "bookedos.pyc", "x.py/"):
            files = {name: {"sha256": hashlib.sha256(NEW_CODE).hexdigest(), "size": len(NEW_CODE)}}
            self.serve(self.note(files=files))
            self.assertFalse(self.run_check(), name)
        self.assertEqual(self.code(), b"# the installer now\n")

    def test_a_failed_swap_puts_the_kept_files_back(self):
        files = {n: {"sha256": hashlib.sha256(NEW_CODE).hexdigest(), "size": len(NEW_CODE)} for n in ("a.py", "bookedos.py")}
        note = self.note(files=files)
        self.served[S.NOTE_URL] = envelope(note)
        for n in files:
            self.served[f"{S.BASE}/9.10/{n}"] = NEW_CODE
        real = Path.replace

        def flaky(p, target):
            if Path(target).name == "bookedos.py":
                raise OSError("in use")
            return real(p, target)
        Path.replace = flaky
        try:
            self.assertFalse(self.run_check())
        finally:
            Path.replace = real
        self.assertEqual(self.code(), b"# the installer now\n")
        self.assertFalse((self.here / "a.py").exists())


class Start(unittest.TestCase):
    def test_main_starts_the_updated_installer_and_skips_the_check_there(self):
        import subprocess
        from unittest import mock
        calls = []
        with mock.patch.object(bookedos, "SingleInstance") as lock, \
                mock.patch.object(bookedos.Env, "check", return_value=True), \
                mock.patch("selfupdate.check", return_value=True), \
                mock.patch.object(subprocess, "call", side_effect=lambda a, **k: calls.append(a) or 0), \
                mock.patch.object(bookedos, "banner"), \
                mock.patch.object(bookedos.diag, "computer", return_value=[]), \
                tempfile.TemporaryDirectory() as td, mock.patch.object(bookedos, "LOGS", Path(td)):
            lock.return_value.acquire.return_value = True
            self.assertEqual(bookedos.main([]), 0)
        self.assertEqual(calls[0][-1], "--no-update-check")
        self.assertTrue(calls[0][-2].endswith("bookedos.py"))
        lock.return_value.release.assert_called()

    def test_no_update_check_and_dry_run_never_look(self):
        from unittest import mock
        for argv in (["--no-update-check"], ["--dry-run"]):
            with mock.patch.object(bookedos, "SingleInstance") as lock, \
                    mock.patch.object(bookedos.Env, "check", return_value=True), \
                    mock.patch("selfupdate.check") as chk, \
                    mock.patch.object(bookedos, "menu", return_value=0), \
                    mock.patch.object(bookedos, "banner"), \
                    mock.patch.object(bookedos.diag, "computer", return_value=[]), \
                    tempfile.TemporaryDirectory() as td, mock.patch.object(bookedos, "LOGS", Path(td)):
                lock.return_value.acquire.return_value = True
                bookedos.main(argv)
            chk.assert_not_called()


if __name__ == "__main__":
    unittest.main()
