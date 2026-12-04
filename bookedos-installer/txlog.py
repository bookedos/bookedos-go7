# SPDX-License-Identifier: AGPL-3.0-only
"""Durable files and the install transaction log (AGREED.md R2-06, R3-06, R4-04, R5-03, R6-02).

- publish(): write a file so it survives power loss: temp file, flush to the medium, rename, flush the folder.
- make_dir(): create a folder and flush its parent so the new name survives too.
- volume_kind(): the filesystem a path lives on; destructive work needs APFS, ext4 or NTFS.
- check_bound(): every file of an archive is a regular file (no link or reparse point) on the archive's volume.
- Log: an append-only record of intents and verifications, flushed after every line; a torn last line is ignored.
"""
import ctypes
import json
import os
import stat
import sys
import time
from pathlib import Path

QUALIFIED = {"apfs", "ext4", "btrfs", "xfs", "ntfs"}   # btrfs and XFS: Linux defaults (CachyOS, Fedora, openSUSE), 2026-12-03


class DurabilityError(Exception):
    pass


# ------------------------------------------------------------------ flushing
def _flush_file(fd):
    if sys.platform == "darwin":
        import fcntl
        try:
            fcntl.fcntl(fd, fcntl.F_FULLFSYNC)       # past the drive's own cache
            return
        except OSError:
            pass
    os.fsync(fd)                                     # on Windows this is FlushFileBuffers


def _flush_dir(path: Path):
    if sys.platform == "win32":
        k32 = ctypes.WinDLL("kernel32", use_last_error=True)
        k32.CreateFileW.restype = ctypes.c_void_p
        h = k32.CreateFileW(str(path), 0x40000000, 0x7, None, 3, 0x02000000, None)  # GENERIC_WRITE, BACKUP_SEMANTICS
        if h in (None, ctypes.c_void_p(-1).value):
            raise DurabilityError(f"cannot open folder {path} to flush it")
        try:
            if not k32.FlushFileBuffers(ctypes.c_void_p(h)):
                raise DurabilityError(f"cannot flush folder {path}")
        finally:
            k32.CloseHandle(ctypes.c_void_p(h))
        return
    fd = os.open(str(path), os.O_RDONLY)
    try:
        _flush_file(fd)
    finally:
        os.close(fd)


def patient(fn, tries=20, wait=0.25, sleep=time.sleep):
    """fn(), tried again while Windows says the file is in use: virus scanners and the search indexer open new files for
    a moment, and a rename or removal in that moment is refused. Elsewhere a refusal is final."""
    for left in range(tries - 1, -1, -1):
        try:
            return fn()
        except PermissionError:
            if sys.platform != "win32" or not left:
                raise
            sleep(wait)


def _rename(src: Path, dst: Path):
    if sys.platform == "win32":
        k32 = ctypes.WinDLL("kernel32", use_last_error=True)

        def move():
            if not k32.MoveFileExW(str(src), str(dst), 0x1 | 0x8):     # REPLACE_EXISTING | WRITE_THROUGH
                err = ctypes.get_last_error()
                if err in (5, 32, 33):                                 # ACCESS_DENIED, SHARING_VIOLATION, LOCK_VIOLATION
                    raise PermissionError(err, f"cannot rename {src.name}")
                raise DurabilityError(f"cannot rename {src.name} (error {err})")
        try:
            patient(move)
        except PermissionError as e:
            raise DurabilityError(f"cannot rename {src.name}: another program keeps it open (error {e.errno})")
        return
    os.replace(src, dst)


def remove(path):
    """Remove a file and flush its folder entry."""
    path = Path(path)
    patient(lambda: path.unlink(missing_ok=True))
    _flush_dir(path.parent)


def publish(path, data: bytes):
    path = Path(path)
    tmp = path.with_name(path.name + ".tmp")
    fd = os.open(str(tmp), os.O_WRONLY | os.O_CREAT | os.O_TRUNC | getattr(os, "O_BINARY", 0), 0o644)
    try:
        view = memoryview(data)
        while view:
            n = os.write(fd, view)
            view = view[n:]
        _flush_file(fd)
    finally:
        os.close(fd)
    _rename(tmp, path)
    _flush_dir(path.parent)


def flush_existing(path):
    """Flush a file written elsewhere (a part written in a stream) and its folder entry."""
    path = Path(path)
    # Windows only flushes through a handle that may write (2026-12-04: every backup on Windows stopped here); no O_TRUNC
    how = os.O_RDWR if sys.platform == "win32" else os.O_RDONLY
    fd = patient(lambda: os.open(str(path), how | getattr(os, "O_BINARY", 0)))
    try:
        _flush_file(fd)
    finally:
        os.close(fd)
    _flush_dir(path.parent)


def make_dir(path):
    """Create every missing folder of path, flushing each one's parent so the new names survive."""
    path = Path(path)
    missing = []
    p = path
    while not p.exists():
        missing.append(p)
        p = p.parent
    for d in reversed(missing):
        d.mkdir()
        _flush_dir(d.parent)
    return path


# ------------------------------------------------------------------ the volume
def volume_kind(path) -> str:
    path = Path(path).resolve()
    if sys.platform == "darwin":
        class Statfs(ctypes.Structure):
            _fields_ = [("f_bsize", ctypes.c_uint32), ("f_iosize", ctypes.c_int32), ("f_blocks", ctypes.c_uint64),
                        ("f_bfree", ctypes.c_uint64), ("f_bavail", ctypes.c_uint64), ("f_files", ctypes.c_uint64),
                        ("f_ffree", ctypes.c_uint64), ("f_fsid", ctypes.c_int32 * 2), ("f_owner", ctypes.c_uint32),
                        ("f_type", ctypes.c_uint32), ("f_flags", ctypes.c_uint32), ("f_fssubtype", ctypes.c_uint32),
                        ("f_fstypename", ctypes.c_char * 16), ("f_mntonname", ctypes.c_char * 1024),
                        ("f_mntfromname", ctypes.c_char * 1024), ("f_flags_ext", ctypes.c_uint32),
                        ("f_reserved", ctypes.c_uint32 * 7)]
        libc = ctypes.CDLL(None, use_errno=True)
        fn = getattr(libc, "statfs$INODE64", None) or libc.statfs
        st = Statfs()
        if fn(str(path).encode(), ctypes.byref(st)) != 0:
            return "unknown"
        return st.f_fstypename.decode(errors="replace").lower()
    if sys.platform.startswith("linux"):
        best, kind = "", "unknown"
        try:
            for line in open("/proc/mounts"):
                parts = line.split()
                mnt = parts[1].replace("\\040", " ")
                if (str(path) == mnt or str(path).startswith(mnt.rstrip("/") + "/")) and len(mnt) >= len(best):
                    best, kind = mnt, parts[2].lower()
        except OSError:
            pass
        return kind
    if sys.platform == "win32":
        k32 = ctypes.WinDLL("kernel32", use_last_error=True)
        root = ctypes.create_unicode_buffer(260)
        if not k32.GetVolumePathNameW(str(path), root, 260):
            return "unknown"
        name = ctypes.create_unicode_buffer(64)
        if not k32.GetVolumeInformationW(root, None, 0, None, None, None, name, 64):
            return "unknown"
        return name.value.lower()
    return "unknown"


def require_qualified(path, what):
    kind = volume_kind(path)
    if kind not in QUALIFIED:
        raise DurabilityError(f"{what} is on a {kind} drive; installing or restoring needs the computer's own drive "
                              "(APFS on a Mac, ext4, btrfs or XFS on Linux, NTFS on Windows). Copy the backup there first")
    return kind


# ------------------------------------------------------------------ binding an archive's files
def check_bound(folder, names):
    """Every named file is a regular file (not a link or reparse point) on the same volume as the folder."""
    folder = Path(folder)
    dev = os.stat(folder).st_dev
    for n in names:
        if os.sep in n or "/" in n or n in ("", ".", ".."):
            raise DurabilityError(f"{n!r} is not a plain file name")
        st = os.lstat(folder / n)
        if stat.S_ISLNK(st.st_mode) or not stat.S_ISREG(st.st_mode):
            raise DurabilityError(f"{n} is not a regular file")
        if getattr(st, "st_file_attributes", 0) & 0x400:          # FILE_ATTRIBUTE_REPARSE_POINT
            raise DurabilityError(f"{n} is a reparse point")
        if st.st_dev != dev:
            raise DurabilityError(f"{n} lives on another drive")


# ------------------------------------------------------------------ the transaction log
class Log:
    """Append-only JSON lines. Every line is flushed to the medium before the operation it announces runs."""

    def __init__(self, path):
        self.path = Path(path)
        new = not self.path.exists()
        self.fd = os.open(str(self.path), os.O_WRONLY | os.O_CREAT | os.O_APPEND | getattr(os, "O_BINARY", 0), 0o644)
        if new:
            _flush_dir(self.path.parent)

    def add(self, **rec):
        line = (json.dumps(rec, sort_keys=True, separators=(",", ":")) + "\n").encode()
        os.write(self.fd, line)
        _flush_file(self.fd)

    def close(self):
        os.close(self.fd)

    @staticmethod
    def load(path) -> list:
        out = []
        try:
            data = Path(path).read_bytes()
        except FileNotFoundError:
            return out
        for raw in data.split(b"\n"):
            if not raw.strip():
                continue
            try:
                out.append(json.loads(raw))
            except ValueError:
                break          # a torn last line: everything after it is unknown
        return out

    @staticmethod
    def state(records) -> dict:
        """op id -> "intent" or "verified" (the last word for each)."""
        st = {}
        for r in records:
            if "op" in r and r.get("phase") in ("intent", "verified"):
                st[r["op"]] = r["phase"]
        return st
