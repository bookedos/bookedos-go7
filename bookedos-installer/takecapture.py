# SPDX-License-Identifier: AGPL-3.0-only
"""A fresh whole-device capture through one owned session (AGREED.md, Admission 3 and 4): the wholedisk.py archive
format, so Restore reads it as before, with version-2 coherence evidence: the session witnessed its own loader start
and stayed unbroken from the first read to the last. Every piece is proved by the tablet's own checksum, or where there
is none by a second read that must agree; a piece the checksum shows to be empty is not sent over the cable. Every part
is compressed, checked by decompression, and published durably; the archive is reopened from disk and checked before it can be bound.
"""
import functools
import gzip
import hashlib
import json
import os
import queue
import threading
import time
import uuid
import zlib
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import gptcheck
import txlog

KIND = "whole-device"
CHUNK = 1 << 30
STEP = 64 << 20
PIECE = 16 << 20           # what one checksum covers
MARKER = "INCOMPLETE-do-not-restore.txt"


class CaptureError(Exception):
    pass


def part_name(i):
    return "disk.%03d.img.gz" % i


@functools.lru_cache(maxsize=2)
def _blank(n) -> dict:
    """What an empty piece of n bytes can be (erased storage reads as all zeros or all ones), by its SHA-256."""
    return {hashlib.sha256(b).hexdigest(): b for b in (bytes(n), b"\xff" * n)}


def _read_part(session, start, length, gz_path, level):
    """Read one part, prove every piece of it and save it compressed. A piece is proved by the tablet's own checksum, or
    read a second time after the rest of the part. The first empty piece of every part is read all the same. The
    computer's work (compressing, saving) runs beside the reading, so the tablet's connection is the only thing waited
    for. Returns (the part's SHA-256, how it was proved, bytes read over the cable)."""
    checksum = getattr(session, "digest", None) or (lambda off, n: None)
    again, sent, proved, blanks = [], 0, 0, 0
    h1, q, failed = hashlib.sha256(), queue.Queue(maxsize=2), []

    def save():
        try:
            with open(gz_path, "wb") as raw:
                with gzip.GzipFile(fileobj=raw, mode="wb", compresslevel=level, mtime=0) as gz:
                    while (data := q.get()) is not None:
                        h1.update(data)
                        gz.write(data)
                raw.flush()
        except BaseException as e:  # noqa: BLE001 raised again on the reading side
            failed.append(e)
            while q.get() is not None:      # the reading side must never wait on a full queue
                pass

    t = threading.Thread(target=save, daemon=True)
    t.start()
    try:
        for pos in range(0, length, PIECE):
            if failed:
                break
            n = min(PIECE, length - pos)
            said = checksum(start + pos, n)
            data = _blank(n).get(said) if said else None
            if data is not None:
                blanks += 1
            if data is None or blanks == 1:
                data = session.read(start + pos, n)
                sent += n
                sha = hashlib.sha256(data).hexdigest()
                if sha != said:
                    if said:
                        session.log(f"backup: the tablet's checksum at {start + pos} differs from the read; reading it again")
                    again.append((pos, n, sha))
            proved += 1
            q.put(data)
        q.put(None)
        for pos, n, sha in again:
            if failed:
                break
            if hashlib.sha256(session.read(start + pos, n)).hexdigest() != sha:
                raise CaptureError("two reads of the same part differ")
            sent += n
    finally:
        if t.is_alive():
            q.put(None)                     # one more end is harmless after the first
        t.join()
    if failed:
        raise failed[0]
    how = "read twice" if len(again) == proved else "tablet checksum" if not again else "tablet checksum, some read twice"
    return h1.hexdigest(), how, sent


def _gz_content_sha(path):
    h = hashlib.sha256()
    with gzip.open(path, "rb") as f:
        for block in iter(lambda: f.read(STEP), b""):
            h.update(block)
    return h.hexdigest()


def _file_sha(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(STEP), b""):
            h.update(block)
    return h.hexdigest()


def estimate(session, disk_bytes, samples=960, size=256 << 10) -> int:
    """About how many bytes a capture will take on the computer: pieces from all over the storage, compressed as the capture
    compresses them. Within 8% of three real backups (2026-12-04); seconds, not the hour the capture takes."""
    step = max(disk_bytes // samples, 4096)
    raw = packed = 0
    for i in range(samples):
        off = i * step // 4096 * 4096
        n = min(size, step, disk_bytes - off)
        if n <= 0:
            break
        data = session.read(off, n)
        raw, packed = raw + len(data), packed + len(zlib.compress(data, 1))
    return packed * disk_bytes // max(raw, 1)


def take(session, dest, disk_bytes, tool, level=1, progress=lambda *_: None, chunk=CHUNK) -> Path:
    """Capture every byte of the device into a new folder dest. Raises on any failure (the folder keeps its marker
    and is never offered as a capture). Returns dest when complete, published and reopened."""
    dest = Path(dest)
    if dest.exists() and any(dest.iterdir()):
        raise CaptureError(f"{dest} is not empty; a capture always starts fresh")
    txlog.make_dir(dest)
    txlog.require_qualified(dest, "the backup folder")
    txlog.publish(dest / MARKER, b"This capture did not finish. Do not restore from it.\n")
    session_id = str(uuid.uuid4())
    first_ops = session.ops
    gpt = gptcheck.read_gpt(session.read, disk_bytes)
    bc = gptcheck.boot_control(gpt)
    manifest = {"tool": tool, "kind": KIND, "device": "Boox Go 7", "disk_bytes": disk_bytes, "chunk": chunk,
                "device_id": {"emmc": session.unit}, "loader_sha256": session.loader_sha,
                "gpt": {e["name"]: {"offset": e["offset"], "size": e["size"],
                                    "active": gptcheck.ab_bits(e["attrs"])["active"]} for e in gpt["entries"]},
                "active_slot": bc["suffix"][1:], "userdata_included": True,
                "created_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
                "created_local": time.strftime("%Y-%m-%d %H:%M"), "parts": {}}
    n = (disk_bytes + chunk - 1) // chunk
    t0 = time.time()
    pool, checking, total = ThreadPoolExecutor(1), [], 0

    def check(i, start, length, gz, raw_sha, how):
        if _gz_content_sha(gz) != raw_sha:
            raise CaptureError(f"part {i}: the archive does not decompress to what was read")
        txlog.flush_existing(gz)
        return {"index": i, "offset": start, "size": length, "sha256": raw_sha, "gz_file": gz.name,
                "gz_size": gz.stat().st_size, "gz_sha256": _file_sha(gz), "verified": how, "entry": session_id}

    def settle(rec):
        manifest["parts"][str(rec["index"])] = rec
        txlog.publish(dest / "manifest.json", json.dumps(manifest, indent=1, sort_keys=True).encode())

    for i in range(n):
        start, length = i * chunk, min(chunk, disk_bytes - i * chunk)
        gz = dest / part_name(i)
        raw_sha, how, sent = _read_part(session, start, length, gz, level)
        total += sent
        checking.append(pool.submit(check, i, start, length, gz, raw_sha, how))     # while the next part is read
        while len(checking) > (1 if i + 1 < n else 0):
            settle(checking.pop(0).result())
        left = n - i - 1
        progress(i + 1, n, round((time.time() - t0) / (i + 1) * left / 60) if left else 0)
    pool.shutdown()
    if session.lost:
        raise CaptureError("the connection was lost during the capture")
    getattr(session, "log", lambda *_: None)(f"backup: {total >> 20} MiB read over the cable for {disk_bytes >> 20} MiB of storage, "
                                             f"{int(time.time() - t0)} s")
    manifest["capture"] = {"coherence": 2, "session": session_id, "sahara_witnessed": session.first_mode == "sahara",
                           "operations": session.ops - first_ops, "unbroken": not session.lost}
    manifest["finished_utc"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    txlog.publish(dest / "manifest.json", json.dumps(manifest, indent=1, sort_keys=True).encode())
    reopen_check(dest, finished=False)                # the marker goes only once the files on disk have been checked
    txlog.remove(dest / MARKER)
    return dest


def reopen_check(dest, finished=True, progress=lambda *_: None) -> dict:
    """A fresh reader from disk: the manifest, every bound file a regular file on this volume, every part's archive
    hash and content hash. Returns the manifest."""
    dest = Path(dest)
    if finished and (dest / MARKER).exists():
        raise CaptureError("the capture is marked unfinished")
    m = json.loads((dest / "manifest.json").read_text())
    if m.get("kind") != KIND or "finished_utc" not in m:
        raise CaptureError("the manifest is not a finished whole-device capture")
    names = ["manifest.json"] + [p["gz_file"] for p in m["parts"].values()]
    txlog.check_bound(dest, names)
    n = (m["disk_bytes"] + m["chunk"] - 1) // m["chunk"]
    if sorted(int(k) for k in m["parts"]) != list(range(n)):
        raise CaptureError("the capture is missing parts")
    for i in range(n):                                # each record belongs to its own place on the disk
        p = m["parts"][str(i)]
        if (p.get("index"), p.get("offset"), p.get("size"), p.get("gz_file")) != (
                i, i * m["chunk"], min(m["chunk"], m["disk_bytes"] - i * m["chunk"]), part_name(i)):
            raise CaptureError(f"the record of part {i} does not fit its place")
    def intact(p):
        f = dest / p["gz_file"]
        return _file_sha(f) == p["gz_sha256"] and _gz_content_sha(f) == p["sha256"]

    with ThreadPoolExecutor(min(4, os.cpu_count() or 1)) as pool:
        for k, (p, good) in enumerate(zip(m["parts"].values(), pool.map(intact, m["parts"].values()))):
            progress(k + 1, len(m["parts"]))
            if not good:
                pool.shutdown(wait=False, cancel_futures=True)
                raise CaptureError(f"{p['gz_file']} does not match its record")
    return m
