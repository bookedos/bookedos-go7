# SPDX-License-Identifier: AGPL-3.0-only
"""Exercise the image builder's Reader slot without an SDK or signing key."""
import hashlib
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from reader_v2 import checked_reader


class ReaderSlotTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.apk = Path(directory.name, "v2.apk").resolve()
        self.apk.write_bytes(b"test apk")
        self.digest = hashlib.sha256(self.apk.read_bytes()).hexdigest()
        self.signer = "Signer #1 certificate SHA-256 digest: " + "a" * 64
        self.info = (
            "package: name='com.bookedos.reader' versionCode='5' versionName='2.0.0'\n"
            "launchable-activity: name='com.bookedos.reader.ui.LibraryActivity' label='Reader'\n"
        )

    def check(self, *, previous=None, info=None):
        outputs = [self.signer, previous if previous is not None else self.signer, info or self.info]
        with patch.object(subprocess, "check_output", side_effect=outputs):
            return checked_reader(self.apk, self.digest, "previous.apk", "sdk/aapt2")

    def test_upgrade(self):
        self.assertEqual(self.check(), str(self.apk))

    def test_changed_artifact(self):
        self.apk.write_bytes(b"other apk")
        with self.assertRaisesRegex(ValueError, "SHA-256"):
            self.check()

    def test_missing_or_different_signer(self):
        for previous in ("", self.signer.replace("a" * 64, "b" * 64)):
            with self.subTest(previous=previous), self.assertRaisesRegex(ValueError, "certificate"):
                self.check(previous=previous)

    def test_wrong_package_version_build_or_home(self):
        for info in (
            self.info.replace("reader'", "reader.v2test'"),
            self.info.replace("'5'", "'4'"),
            self.info.replace("2.0.0", "1.0.0"),
            self.info + "application-debuggable\n",
            self.info.replace("LibraryActivity", "OtherActivity"),
        ):
            with self.subTest(info=info), self.assertRaises(ValueError):
                self.check(info=info)


if __name__ == "__main__":
    unittest.main()
