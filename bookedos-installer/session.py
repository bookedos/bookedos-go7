# SPDX-License-Identifier: AGPL-3.0-only
"""One owned EDL session (AGREED.md, Admission 3): the bundled EDL tool imported in this process, one USB handle
claimed for the whole transaction, opened only on a fresh EDL entry the session itself witnesses (Sahara hello and
the upload of the pinned loader). Any error closes it for good: nothing here reconnects. A device that rebooted
re-enumerates on USB, so every later call on this handle fails and the session reports itself lost.

Reads and writes are in bytes at absolute offsets of the eMMC user area (physical partition 0), sector aligned.
"""
import hashlib
import json
import re
import sys
import time
from pathlib import Path

import diag

SECTOR = 512
MAX_CHUNK = 16 << 20       # bytes per firehose read or program call
ERASE_STEP = 1 << 30       # bytes per erase command
ERASE_WAIT = 180           # seconds the loader has to answer one
READ_WAIT = 120            # seconds the loader has for each answer of a read, and for any pause in its data
READ_TRIES = 4             # times one read is asked for when the loader answers it with a refusal
READ_PAUSE = 1.0           # seconds before a refused read is asked for again, longer each time
DIGEST_WAIT = 60           # seconds the loader has to answer one checksum (16 MiB took 0.13 s on a real Go 7)
DIGEST_MIN, DIGEST_MAX = 1 << 20, 256 << 20      # the sizes proven on one (2026-12-16); other lengths are read
REFUSED = object()         # _read_raw: the loader itself said no, so the line is in step and can take another command


# Interface claims the USB stack refused in this process (newest last). The EDL tool swallows a refused claim and
# reports the device connected, so the failure that follows reads as a vague one; this says why (USB review
# 2026-12-03, item 2).
CLAIM_ERRORS: list = []


def usb_guards() -> None:
    """Two wrappers around the unmodified EDL tool's USB use, installed once per process (it does not change the tool):
    a refused interface claim is remembered so a later failure can name it, and a device that refuses its serial-number
    string no longer aborts the connection when no serial was asked for (a requested serial still has to match, as
    None never does)."""
    import usb.core
    import usb.util
    if getattr(usb.util.claim_interface, "_bookedos", False):
        return
    real_claim = usb.util.claim_interface

    def claim_interface(device, interface):
        try:
            return real_claim(device, interface)
        except Exception as e:  # noqa: BLE001 remembered, then raised as before
            CLAIM_ERRORS.append(f"{type(e).__name__}: {e}"[:200])
            raise

    claim_interface._bookedos = True
    usb.util.claim_interface = claim_interface
    serial = usb.core.Device.serial_number

    def serial_number(self):
        try:
            return serial.fget(self)
        except (usb.core.USBError, ValueError, NotImplementedError):
            return None

    usb.core.Device.serial_number = property(serial_number)


def claim_note() -> str:
    return f"; the device's flashing interface was refused ({CLAIM_ERRORS[-1]}): close other USB tools" if CLAIM_ERRORS else ""


class SessionError(Exception):
    """The session could not be opened as required (nothing was sent to a loader of unknown origin)."""


class SessionLost(Exception):
    """The session's connection is gone or failed; the transaction must reconcile in a new session."""


def parse_storage_info(ret) -> dict:
    """edlclient's cmd_getstorageinfo returns (the loader's 'INFO: {"storage_info": {...}}' line, response), or a
    response alone, or None. Returns the storage_info dict, empty when there is none."""
    line = ret[0] if isinstance(ret, tuple) and ret else ret
    if isinstance(line, dict):
        return line
    if isinstance(line, str) and '"storage_info"' in line:
        try:
            return json.loads(line.split("INFO:", 1)[-1])["storage_info"]
        except (ValueError, KeyError, TypeError):
            return {}
    return {}


class _held_interrupt:
    """Ctrl+C during one loader command waits until the command's reply is in: a reply left in flight leaves the loader
    unable to take the next command (seen 2026-12-01: a restart sent after an interrupted read did nothing). Only the
    main thread can hold signals; elsewhere this does nothing."""

    def __enter__(self):
        import signal
        import threading
        self.got = []
        self.old = None
        if threading.current_thread() is threading.main_thread():
            self.old = signal.signal(signal.SIGINT, lambda *_: self.got.append(1))
        return self.got

    def __exit__(self, *exc):
        import signal
        if self.old is not None:
            signal.signal(signal.SIGINT, self.old)
        return False


class Session:
    digest_ok = None           # the loader's own checksum: None not tried yet, False not to be used, True proven here
    digest_mark = None         # a file that says this computer met a loader that went silent on one

    def __init__(self, site: Path, loader: Path, loader_sha256: str, vid: int, pid: int, unit: str = "",
                 model_ok=None, log=print):
        self.site, self.loader, self.loader_sha = site, loader, loader_sha256
        self.vid, self.pid, self.unit_expected = vid, pid, unit
        self.model_ok, self.log = model_ok, log
        self.api = self.fh = None
        self.first_mode = None
        self.unit = None
        self.disk = 0
        self.lost = False
        self.ops = 0

    # ------------------------------------------------------------------ opening
    def open(self, count_devices) -> "Session":
        if hashlib.sha256(self.loader.read_bytes()).hexdigest() != self.loader_sha:
            raise SessionError("the device loader in this folder does not match its record")
        n = count_devices()
        if n != 1:
            raise SessionError(f"{n} devices in flashing mode; exactly one is required")
        if str(self.site) not in sys.path:
            sys.path.insert(0, str(self.site))
        usb_guards()
        CLAIM_ERRORS.clear()
        # edl.py parses sys.argv when first imported (module-level docopt); give it a command line it accepts
        saved = sys.argv
        sys.argv = [saved[0] if saved else "edl.py", "nop"]
        try:
            # the tool announces optional modules it does without (Capstone, Keystone, Cryptodome: other makers' devices),
            # which read like a broken install on the user's screen (2026-12-02); quiet for the import only
            import contextlib, io
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                from edlclient import edl as edlmod
            diag.listen(self.log)
        finally:
            sys.argv = saved
        from edlclient.Library.api import EDL_ARGS
        from edlclient.Library import sahara as sh

        session = self
        real_doconnect = edlmod.main.doconnect

        def witnessing_doconnect(self_, loop):
            resp = real_doconnect(self_, loop)
            if session.first_mode is None:
                session.first_mode = resp.get("mode")
                if session.first_mode != "sahara":
                    # a loader is already running and we did not start it: send it nothing (AGREED.md R6-03)
                    raise SessionError("the device is already running a flashing loader this installer did not "
                                       "start; restart it into flashing mode again (fresh entry) and retry")
            return resp

        real_upload = sh.sahara.upload_loader

        def checked_upload(self_, *a, **kw):
            if session.model_ok and not session.model_ok(getattr(self_, "hwidstr", None), getattr(self_, "pkhash", None)):
                raise SessionError("this device is not a model this installer supports; no loader was sent")
            return real_upload(self_, *a, **kw)

        # the tool's own usage text gives every option its default (the API's EDL_ARGS lacks some the loader
        # client reads); the command is parsed but not run: an imported tool returns right after connecting
        from docopt import docopt
        args = docopt(edlmod.__doc__, argv=["printgpt", f"--loader={self.loader}", f"--vid=0x{self.vid:04x}",
                                            f"--pid=0x{self.pid:04x}", "--memory=emmc"], help=False, version=None)
        for k, v in EDL_ARGS.items():
            args.setdefault(k, v)
        edlmod.main.doconnect = witnessing_doconnect
        sh.sahara.upload_loader = checked_upload
        try:
            self.api = edlmod.main(args)
            status = self.api.run()
        except SessionError:
            self._release()
            raise
        except Exception as e:  # noqa: BLE001 the tool raises many kinds
            self._release()
            raise SessionError(f"the flashing connection could not be opened ({type(e).__name__}: {e}){claim_note()}")
        finally:
            edlmod.main.doconnect = real_doconnect
            sh.sahara.upload_loader = real_upload
        if status not in (0, None) or getattr(self.api, "fh", None) is None:
            self._drop()
            raise SessionError("the flashing loader did not start" + claim_note())
        self.fh = self.api.fh.firehose
        diag.listen(self.log)                                # parts of the tool imported since set their own again
        self.unit = self._storage_unit()
        if self.unit_expected and self.unit != self.unit_expected:
            self.close()
            raise SessionError(f"another unit: this connection reports {self.unit}, expected {self.unit_expected}")
        return self

    def _storage_unit(self) -> str:
        info = parse_storage_info(self._call(lambda: self.fh.cmd_getstorageinfo()))
        self.log("storage chip: " + ", ".join(f"{k} {v}" for k, v in info.items() if k != "serial_num"))
        if info.get("serial_num") is None:
            raise SessionLost("the storage did not report its serial")
        try:
            self.disk = int(info.get("total_blocks", 0)) * int(info.get("block_size", SECTOR) or SECTOR)
        except (TypeError, ValueError):
            self.disk = 0
        return f"{info.get('manufacturer_id', 0)}:{info.get('serial_num')}"

    # ------------------------------------------------------------------ the guarded call
    def _call(self, fn, good=lambda r: True, what="the command"):
        """One loader command. good(r) says whether the answer is a success: a failed one ends the session before a held
        Ctrl+C is delivered, since its reply may still be on the way and the loader must get nothing more."""
        if self.lost or self.fh is None:
            raise SessionLost("the session is closed")
        with _held_interrupt() as held:
            try:
                r = fn()
            except BaseException as e:  # noqa: BLE001 the tool raises many kinds; an interrupt mid-command loses it
                self.lost = True
                raise SessionLost(f"{what} failed ({type(e).__name__}: {e})")
            if not good(r):
                self.lost = True
                raise SessionLost(f"{what} failed")
        self.ops += 1
        if held:
            raise KeyboardInterrupt      # the command finished cleanly; the session stays usable (reset, close)
        return r

    @staticmethod
    def _span(offset: int, length: int):
        if offset % SECTOR or length % SECTOR or length <= 0:
            raise ValueError("offset and length must be whole sectors")
        return offset // SECTOR, length // SECTOR

    # ------------------------------------------------------------------ operations
    def read(self, offset: int, length: int) -> bytes:
        out = bytearray()
        start, count = self._span(offset, length)
        step = MAX_CHUNK // SECTOR
        while count:
            n = min(step, count)
            data = self._read_patient(start, n)
            out += data
            start += n
            count -= n
        return bytes(out)

    def _read_patient(self, start: int, n: int) -> bytes:
        """One read, asked for again when the loader answers it with a refusal. Now and then a loader
        refuses one read after all its data came, an hour into a job, with the tablet still connected (two users' logs,
        BK-UBFCF8 and BK-3DWQJT, December 2026): one refusal ended a whole install or restore. A read
        changes nothing, and a refusal is a complete answer, so the same connection can take the command again. What a
        refused read sent is thrown away. Silence, or a line that is gone, still ends the session at once."""
        what = f"reading {n} sectors at sector {start}"
        for left in range(READ_TRIES - 1, -1, -1):
            r = self._call(lambda: self._read_raw(start, n),
                           lambda r: (r is REFUSED and left > 0) or (isinstance(r, bytes) and len(r) == n * SECTOR), what)
            if r is not REFUSED:
                if left < READ_TRIES - 1:
                    self.log(f"read at sector {start}: complete on try {READ_TRIES - left}")
                return r
            time.sleep(READ_PAUSE * (READ_TRIES - left))
            self._call(self._settle, what=what)

    def _settle(self):
        """Take in whatever the loader still says, until it is quiet, so it is not read as the next command's answer."""
        end = time.monotonic() + 10
        while self.fh.cdc.read(timeout=None) and time.monotonic() < end:
            pass

    def _answer(self, wait: float, what: str):
        """Read the loader's next <response>, giving it `wait` seconds. The tool's own waits give up after about four
        quiet seconds, and the answer then arrives into the next command. (buf, response dict), or (buf, None) when
        none came in time or the line is gone."""
        fh = self.fh
        buf, end, gone = b"", time.monotonic() + wait, 0
        while time.monotonic() < end and gone < 50:
            t0 = time.monotonic()
            got = fh.cdc.read(timeout=None)
            if got:
                gone = 0
                buf += bytes(got)
                if b"<response value" in buf:
                    r = fh.xml.getresponse(buf)
                    if isinstance(r, dict) and "value" in r:
                        return buf, r
            else:                                        # a quiet line takes about a second to say so, a lost one no time
                gone = gone + 1 if time.monotonic() - t0 < 0.1 else 0
                time.sleep(0.02)
        self.log(f"{what}: no answer from the loader in {wait - max(0.0, end - time.monotonic()):.1f} s"
                 + (" (the line is gone)" if gone >= 50 else "") + f": {buf[:120]!r}")
        return buf, None

    def _read_raw(self, start: int, n: int):
        """One firehose read into memory with large USB transfers. The tool's cmd_read_buffer pulls one 512-byte
        packet per transfer (about 6 MB/s on the Go 7); its file read uses 5 MiB transfers (about 30 MB/s). This is
        the file read's protocol, kept in memory: the read command, the raw data, then the loader's ACK.
        The loader has READ_WAIT seconds for each of its two answers and for any pause in the data: the tool's own
        waits end a read after about four quiet seconds, which ended installs in their final check on a storage chip
        that was briefly busy (2026-12-06, three users' logs: one read failed, the loader then took a restart
        command). Every step that is late or fails is logged with its timing."""
        fh = self.fh
        t0 = time.monotonic()
        fh.cdc.flush()
        fh.cdc.xmlread = True
        fh.cdc.write(bytes(f'<?xml version="1.0" ?><data><read SECTOR_SIZE_IN_BYTES="{fh.cfg.SECTOR_SIZE_IN_BYTES}"'
                           f' num_partition_sectors="{n}" physical_partition_number="0" start_sector="{start}"/>\n</data>',
                           "utf-8"))
        raw, r = self._answer(READ_WAIT, f"read at sector {start}: command")
        ta = time.monotonic() - t0
        if r is None:
            return None
        if r.get("value") != "ACK":
            self.log(f"read at sector {start}: the loader refused the command after {ta:.1f} s: {raw[:200]!r}")
            return REFUSED
        fh.cdc.xmlread = False
        buf = bytearray(); left = n * SECTOR; quiet = None
        try:
            while left > 0:
                t = time.monotonic()
                tmp = fh.cdc.read(min(5 << 20, left))
                if not tmp:
                    quiet = quiet if quiet is not None else t
                    if time.monotonic() - quiet > READ_WAIT or time.monotonic() - t < 0.001 and time.monotonic() - quiet > 5:
                        self.log(f"read at sector {start}: the data stopped at {len(buf)} of {n * SECTOR} bytes, "
                                 f"{time.monotonic() - t0:.1f} s in")
                        return None
                    if time.monotonic() - t < 0.1:
                        time.sleep(0.02)
                    continue
                quiet = None; buf += tmp; left -= len(tmp)
        finally:
            fh.cdc.xmlread = True
        td = time.monotonic() - t0
        raw, r = self._answer(READ_WAIT, f"read at sector {start}: all data in after {td:.1f} s, closing answer")
        took = time.monotonic() - t0
        if r is None:
            return None
        if r.get("value") != "ACK":
            self.log(f"read at sector {start}: all data in after {td:.1f} s, then the loader answered {raw[:300]!r}")
            return REFUSED
        if took > 3:
            self.log(f"read at sector {start}: slow but complete, {took:.1f} s "
                     f"(command {ta:.1f} s, data {td - ta:.1f} s, closing answer {took - td:.1f} s)")
        return bytes(buf)

    # -- the loader's own SHA-256 of a range: it reads its storage at about 127 MiB/s, the cable carries 18 to 40
    def digest(self, offset: int, length: int):
        """The tablet's own SHA-256 of a range (hex), or None when it is not to be relied on: then the range is read.
        Asked for 1 GiB with the tool's four seconds of patience it left a loader dead (2026-11-11); in small pieces
        and given time, 3,751 of 3,751 were answered on a real Go 7, and the 12 compared with a read were right
        (2026-12-16). So it is proven on every connection first, and never asked again after a refusal."""
        if not DIGEST_MIN <= length <= DIGEST_MAX or self.digest_ok is False:
            return None
        if self.digest_ok is None:
            self.digest_ok = False
            known = getattr(self.fh, "supported_functions", None)
            if known and "getsha256digest" not in known:
                self.log("tablet checksum: this loader has none")
            elif self.digest_mark is not None and Path(self.digest_mark).exists():
                self.log("tablet checksum: not used, a tablet went silent on one before")
            else:
                said = self._digest(0, DIGEST_MIN)
                self.digest_ok = said is not None and said == hashlib.sha256(self.read(0, DIGEST_MIN)).hexdigest()
                self.log("tablet checksum: " + ("works" if self.digest_ok else "not used, it does not match a read" if said else "not used"))
            if not self.digest_ok:
                return None
        return self._digest(offset, length)

    def _digest(self, offset: int, length: int):
        start, n = self._span(offset, length)
        r = self._call(lambda: self._digest_raw(start, n), lambda r: r is not None,
                       "asking the tablet for a checksum")
        if r is not REFUSED:
            return r
        self.digest_ok = False
        self._call(self._settle, what="asking the tablet for a checksum")
        return None

    def _digest_raw(self, start: int, n: int):
        """The loader's answer to one checksum: the hex, REFUSED for any complete answer without one, None for silence."""
        fh, t0 = self.fh, time.monotonic()
        fh.cdc.flush()
        fh.cdc.xmlread = True
        fh.cdc.write(bytes(f'<?xml version="1.0" ?><data><getsha256digest SECTOR_SIZE_IN_BYTES="{fh.cfg.SECTOR_SIZE_IN_BYTES}"'
                           f' num_partition_sectors="{n}" physical_partition_number="0" start_sector="{start}"/>\n</data>', "utf-8"))
        raw, r = self._answer(DIGEST_WAIT, f"checksum at sector {start}")
        if r is None:
            if self.digest_mark is not None and time.monotonic() - t0 > DIGEST_WAIT * 0.9:     # silent, not unplugged
                try:
                    Path(self.digest_mark).parent.mkdir(exist_ok=True)
                    Path(self.digest_mark).write_text("A tablet did not answer a checksum; backups read everything twice instead.\n")
                except OSError:
                    pass
            return None
        got = {g.decode().lower() for g in re.findall(rb"Digest\s+([0-9A-Fa-f]{64})(?![0-9A-Fa-f])", raw)}
        if self.digest_ok is not True:                  # the first answer of a connection goes into the log whole
            self.log(f"checksum at sector {start}: the loader answered {raw[:1500]!r}")
        if r.get("value") != "ACK" or len(got) != 1:
            self.log(f"checksum at sector {start}: no single checksum in the answer {raw[:1500]!r}")
            return REFUSED
        return got.pop()

    def program(self, offset: int, data: bytes):
        start, count = self._span(offset, len(data))
        step = MAX_CHUNK
        pos = 0
        while pos < len(data):
            chunk = data[pos:pos + step]
            self._call(lambda: self.fh.cmd_program_buffer(0, start + pos // SECTOR, chunk, display=False), bool,
                       f"writing {len(chunk) // SECTOR} sectors at sector {start + pos // SECTOR}")
            pos += len(chunk)

    def erase(self, offset: int, length: int, progress=lambda *_: None):
        """Erase a range, ERASE_STEP at a time. The tool's own erase command gives the loader about 4 seconds to answer
        and reads no answer at all as success (2026-12-04, a user's wipe failed on a tablet with another storage chip):
        here the loader has ERASE_WAIT for each piece, and only its own ACK counts. A piece the loader refuses is
        overwritten with zeros instead; a piece it never answers ends the session."""
        start, count = self._span(offset, length)
        done, step, refused, t0 = 0, ERASE_STEP // SECTOR, False, time.monotonic()
        while done < count:
            at = start + done
            n = min(step - at % step, count - done)      # whole pieces of the storage, so a piece never straddles two
            if not refused:
                ans = self._call(lambda: self._erase_raw(at, n), lambda r: r is not None,
                                 f"erasing {n} sectors at sector {at} (no answer in {ERASE_WAIT} s)")
                if ans != "ACK":
                    refused = True
                    self.log(f"erase refused at sector {at}: {ans}; writing zeros instead")
            if refused:
                zeros = bytes(MAX_CHUNK)
                for pos in range(0, n * SECTOR, MAX_CHUNK):
                    self.program(at * SECTOR + pos, zeros[:min(MAX_CHUNK, n * SECTOR - pos)])
            done += n
            progress(done * SECTOR, count * SECTOR)
        self.log(f"erased {count} sectors at sector {start} in {time.monotonic() - t0:.1f} s" + (", partly with zeros" if refused else ""))

    def _erase_raw(self, start: int, n: int):
        """The loader's answer to one erase command ("ACK", or its refusal as text), None when it never answers."""
        fh = self.fh
        extra = fh.modules.addprogram() if getattr(fh, "modules", None) is not None else ""
        fh.cdc.flush()
        fh.cdc.xmlread = True
        fh.cdc.write(bytes(f'<?xml version="1.0" ?><data>\n<erase SECTOR_SIZE_IN_BYTES="{fh.cfg.SECTOR_SIZE_IN_BYTES}"'
                           f' num_partition_sectors="{n}" physical_partition_number="0" start_sector="{start}" {extra}/>\n</data>', "utf-8"))
        buf, end, gone = b"", time.monotonic() + ERASE_WAIT, 0
        while time.monotonic() < end and gone < 50:
            t0 = time.monotonic()
            got = fh.cdc.read(timeout=None)
            if got:
                buf += bytes(got)
                r = fh.xml.getresponse(buf)
                if "value" in r:
                    return "ACK" if r["value"] in ("ACK", "true") else "; ".join(fh.xml.getlog(buf)[-3:] + [str(r["value"])])
            else:                                        # a quiet line takes about a second to say so, a lost one no time
                gone = gone + 1 if time.monotonic() - t0 < 0.1 else 0
                time.sleep(0.02)
        return None

    def alive(self) -> bool:
        try:
            self._call(lambda: self.fh.cmd_nop())
            return True
        except SessionLost:
            return False

    # ------------------------------------------------------------------ closing
    def reset(self, to_edl=False) -> bool:
        """Restart out of EDL, or with to_edl back into it: a later run only talks to a fresh EDL entry, never to a
        loader that is already running. Only on a session this installer opened."""
        try:
            return self._call(lambda: self.fh.cmd_reset("reset_to_edl" if to_edl else "reset")) is not False
        except SessionLost:
            return False
        finally:
            self.close()

    def last_reset_to_edl(self) -> bool:
        """After a lost command on a tablet that is partly written: wait for whatever the loader still says, then ask it
        once to restart into EDL mode. Whether it did is seen on USB, not here. Anything it takes for data lands in the
        range it was already writing, which Restore rewrites."""
        fh = self.fh
        if fh is None:
            return False
        try:
            quiet, end = 0, time.monotonic() + 60
            while quiet < 3 and time.monotonic() < end:
                quiet = 0 if fh.cdc.read(timeout=None) else quiet + 1
            fh.cmd_reset("reset_to_edl")
            return True
        except Exception:  # noqa: BLE001 the connection may be gone
            return False
        finally:
            self.close()

    def close(self):
        if self.api is not None:
            try:
                self.api.exit(cdc_close=True)
            except Exception:  # noqa: BLE001
                pass
        self._drop()

    def _release(self):
        """Free the USB handle after a failed open, sending nothing to the device."""
        cdc = getattr(self.api, "cdc", None)
        if cdc is not None:
            try:
                cdc.close()
            except Exception:  # noqa: BLE001
                pass
        self._drop()

    def _drop(self):
        self.lost = True
        self.api = self.fh = None
