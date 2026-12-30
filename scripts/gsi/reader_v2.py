# SPDX-License-Identifier: AGPL-3.0-only
"""Verify a signed V2 replacement before it occupies the existing Reader slot."""
import hashlib
from pathlib import Path
import re
import subprocess


def checked_reader(apk, digest, previous, aapt2):
    path = Path(apk).resolve()
    if not digest or hashlib.sha256(path.read_bytes()).hexdigest() != digest.lower():
        raise ValueError("Reader V2 needs the exact SHA-256 of the signed artifact")
    signer = Path(aapt2).with_name("apksigner")

    def certificates(file):
        out = subprocess.check_output([signer, "verify", "--print-certs", file], text=True)
        return set(re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$", out, re.M))

    current = certificates(path)
    if not current or current != certificates(previous):
        raise ValueError("Reader V2 must use the installed Reader signing certificate")
    info = subprocess.check_output([aapt2, "dump", "badging", path], text=True)
    package = re.search(r"^package: name='com\.bookedos\.reader' versionCode='(\d+)' versionName='2\.", info, re.M)
    if not package or int(package[1]) <= 4 or "application-debuggable" in info:
        raise ValueError("Use the non-debuggable Reader V2 upgrade APK, without an ID suffix")
    if not re.search(r"^launchable-activity: name='com\.bookedos\.reader\.ui\.LibraryActivity'", info, re.M):
        raise ValueError("Reader V2 must keep the existing Home activity")
    return str(path)
