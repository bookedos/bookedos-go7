# SPDX-License-Identifier: AGPL-3.0-only
"""Install BookedOS over any qualified Onyx firmware, and put a tablet back from the capture taken for it
(the any-firmware design).

One owned EDL session from the first read to the restart: admission (zero writes unless all pass), a fresh
whole-device capture (the way back), the capture checked against the live device, super assembled on this computer
for the slot the tablet runs from with the tablet's own vendor and odm, then the writes in order, each read back,
the final verification through the device's own new table, the restart, and the first-start check with three
outcomes (verified, user-confirmed, not observed). Nothing here restarts the tablet after a failed write.

bookedos.py calls Install (menu "Install BookedOS") and Recover (menu "Restore", for captures this module made).
"""
import errno
import gzip
import hashlib
import json
import os
import re
import stat
import subprocess
import sys
import time
import traceback
from pathlib import Path

import admit
import assemble
import capture as capmod
import diag
import devprofile
import devstate
import gptcheck
import install
import lpmeta
import session as sessmod
import takecapture
import txlog

WRITTEN = ("super", "metadata", "misc", "userdata")          # plus vbmeta_<s>
PROFILE_FILE = "go7-profile.json"                              # the signed profile, beside the payload manifest
BOOT_WAIT = 15 * 60
RECHECK_WAIT = 120                                             # for a tablet sent back into EDL mode to show up again


class Stop(Exception):
    """A refusal or failure; the message says what happened and what was (not) written."""


class NoRoom(Stop):
    """This computer's drive is too full: the person can fix that, so their log is not asked for."""


class Declined(Stop):
    """The person chose not to go on."""


def payload(image_dir: Path) -> dict:
    """The any-firmware payload: system, the two placeholders, vbmeta (verification off) and a fresh metadata, each
    gzipped with its SHA-256; manifest layout "any"."""
    m = json.loads((image_dir / "manifest.json").read_text())
    if m.get("layout") != "any":
        raise Stop("this installer folder carries an image for the older layout; download the current kit")
    return m


def _gz_reader(path: Path, size: int, sha: str):
    """A forward reader over a gzipped image (re-opened when asked to go back)."""
    state = {"f": None, "pos": 0}

    def r(off, n):
        if state["f"] is None or off < state["pos"]:
            if state["f"] is not None:
                state["f"].close()
            state["f"], state["pos"] = gzip.open(path, "rb"), 0
        f = state["f"]
        while state["pos"] < off:
            skip = f.read(min(64 << 20, off - state["pos"]))
            if not skip:
                raise Stop(f"{path.name} ended early")
            state["pos"] += len(skip)
        data = f.read(n)
        state["pos"] += len(data)
        return data
    r.size = size
    return r


def _profile(image_dir: Path, keys: dict, maintainer_keys: dict = None, unit: str = "") -> dict:
    p = image_dir / PROFILE_FILE
    if not p.is_file():
        raise Stop("this installer folder has no firmware profile; download the kit again")
    try:
        return devprofile.load(p.read_bytes(), keys, maintainer_keys or None, unit={"emmc": unit})
    except devprofile.ProfileError as e:
        raise Stop(f"the firmware profile cannot be used: {e}")


def first_start(ui, probe, nonce: bytes, build: str, suffix: str, wait=BOOT_WAIT, sleep=time.sleep, clock=time.time,
                adb_server=diag.adb_server):
    """The three outcomes after the restart. Returns "verified" (the code BookedOS showed proves a healthy start),
    "started" (BookedOS ran but its own health check failed), or "not observed". Never success by default."""
    ui.say("\n  The first start takes a few minutes; the screen shows the start picture meanwhile.")
    ui.info("watching for BookedOS over USB ...")
    ui.log("adb server on this computer after the restart: " + adb_server())
    t0, up = clock(), False
    try:
        while clock() - t0 < wait:
            seen = probe()
            if seen.get("adb"):
                up = True
                ui.ok(f"an Android device answers over USB ({int(clock() - t0)} s)")
                break
            if seen.get("dump"):
                ui.bad("a device in dump mode is on USB: if it is this tablet, it stopped while starting")
                break
            sleep(3)
    except KeyboardInterrupt:
        ui.say("")
        ui.info("stopped watching USB")
    if not up:
        ui.warn("BookedOS did not show up over USB (USB may simply be off on it)")
    ui.say("\n  If the device asks \"Allow USB debugging?\", answer it first (Allow or Cancel, both are fine): setup opens after it.")
    ui.say("  The first setup screen on the device shows a check code within about a minute (\"Let's set you up\").")
    ui.say("  Already past it? Go back to that screen, or press Enter to skip this check.")
    for _ in range(3):
        try:
            typed = ui.ask("Type the 6-digit check code (or press Enter if the tablet shows none)", "")
        except KeyboardInterrupt:
            typed = ""
        if not (typed or "").strip():
            break
        got = install.check_code(typed, nonce, build, suffix)
        if got == "healthy":
            ui.ok("the code proves BookedOS started well on this tablet")
            return "verified"
        if got == "started":
            why = install.code_reason(typed, nonce, build, suffix)
            ui.log("adb server on this computer now: " + adb_server())
            ui.bad("the code says BookedOS started but its own health check failed" + (f": {why}" if why else ""))
            ui.info("If the tablet shows BookedOS and works, it can be used as it is; sending this log helps find the cause.")
            return "started"
        ui.bad("that code does not match; check it and type it again")
    ui.warn("the first start was not confirmed")
    ui.info("If the tablet shows BookedOS, all is well. If it shows 'Can't load Android system' or keeps restarting,")
    ui.info("restore the backup this installer just made (menu: Restore a backup).")
    return "not observed"


EXPECTED = (Stop, sessmod.SessionLost, sessmod.SessionError, txlog.DurabilityError, takecapture.CaptureError,
            assemble.AssembleError, install.InstallError, gptcheck.GptError)


def full(e) -> bool:
    return isinstance(e, OSError) and (e.errno in (errno.ENOSPC, getattr(errno, "EDQUOT", -1)) or getattr(e, "winerror", None) == 112)


def explain(ui, e: Exception):
    """One line for the person; anything unforeseen also leaves its details in the session's log."""
    if isinstance(e, Declined):
        ui.info(str(e))
    elif isinstance(e, NoRoom) or full(e):
        ui.bad(str(e) if isinstance(e, NoRoom) else "this computer's drive is full. Free some space, delete any unfinished backup, then start again")
        ui.trouble = []            # nothing for BookedOS to fix
    elif isinstance(e, EXPECTED):
        ui.bad(str(e))
    elif isinstance(e, OSError):
        ui.bad(f"this computer could not read or write a file ({e})")
    else:
        ui.bad(f"unexpected error ({type(e).__name__}: {e}); please send this session's log")
    if not isinstance(e, EXPECTED):
        ui.log("".join(traceback.format_exception(type(e), e, e.__traceback__)))


HARMLESS = ("bootonce-bootloader",)     # what the profile calls harmless in misc, for the jobs that load no profile


def mark_unfinished(folder: Path, unit: str):
    """The mark that says this unit is partly written, in its backup's folder as before. It names the unit itself
    (3.18); the manifest beside it still counts as well."""
    p = Path(folder) / Recover.UNFINISHED
    if not p.exists():
        put_mark(p, Recover.NOTE + (f"unit: {unit}\n".encode() if unit else b""))


def put_mark(p: Path, text: bytes):
    """Make a mark that was not there. When saving it fails part way (the folder's flush on Windows raises after the file
    is already in place), the half-made mark is taken away again before the failure goes on: the caller writes nothing to
    the tablet on a failed mark, and a mark left behind would hold a whole tablet for good (review 2026-12-25)."""
    try:
        txlog.publish(p, text)
    except BaseException:
        try:
            p.unlink(missing_ok=True)
        except OSError:
            pass
        raise


def backup_id(folder) -> str:
    """One name for a backup wherever it is kept: the sha256 of its manifest, so a copy of the backup has the same one.
    Its resolved place when the manifest cannot be read."""
    try:
        return hashlib.sha256((Path(folder) / "manifest.json").read_bytes()).hexdigest()
    except OSError:
        return hashlib.sha256(os.fsencode(str(Path(folder).resolve()))).hexdigest()


def kit_marker(kit, unit: str, folder) -> Path:
    """The folder in the kit's own backups that says "a Restore of this tablet from a backup kept ELSEWHERE did not
    finish". One per tablet and backup, at a place worked out from the two alone, so that any later Restore of that
    backup onto that tablet finds and removes it, whichever run made it. The name holds no serial number (it is shown
    on the screen and lands in the log)."""
    return Path(kit) / ("restore-unfinished-" + hashlib.sha256(f"{unit}|{backup_id(folder)}".encode()).hexdigest()[:12])


def mark_place(p) -> str:
    """For a kit marker (kit_marker): where the backup it stands for is kept. "" for a backup's own folder."""
    try:
        with open(Path(p) / Recover.UNFINISHED, "rb") as fh:
            head = fh.read(4096)
    except OSError:
        return ""
    for line in head.decode("utf-8", "replace").splitlines():
        if line.startswith("backup: ") and line[8:].strip():
            return line[8:].strip()
    return ""


def mark_shown(p) -> str:
    """What a marked folder is called on the screen: the backup's folder name, or for a kit marker the place of the
    backup it stands for (the marker itself is no backup and is not in Restore's list)."""
    return mark_place(p) or Path(p).name


def outstanding(backups_root, unit: str, sure: bool = False):
    """The backup folder that says this unit is partly written (an install or a restore stopped before it finished), or
    None. While it exists no menu choice may restart the tablet: until 3.14, choosing Install or Back up again on such
    a tablet ended with a normal restart of a system that cannot start. backups_root: one folder of backups or several.
    A mark whose unit cannot be told (no unit line, manifest unreadable or without one) counts for every unit: never
    a restart on doubt. sure=True leaves those out: only marks known to be this unit's (for removing them)."""
    roots = [backups_root] if isinstance(backups_root, (str, Path)) else list(backups_root)
    found = outstanding_all(roots, unit, sure)
    return found[-1] if found else None


def outstanding_all(roots, unit: str, sure: bool = False) -> list:
    """Every such folder, oldest first. A mark counts for the unit when its own unit line OR the manifest beside it
    names the unit (3.17 went by the manifest alone and must not be undone by a damaged or copied mark, review round
    5), and, unless sure, when neither names any unit. A mark that exists but may not be looked at raises OSError: the
    caller holds the tablet."""
    if not unit:
        return []
    return [p for _, p, names in marks(roots, unit) if unit in names or (not names and not sure)]


def marked_in_android(roots, serial: str) -> bool:
    """Does a mark say the tablet that shows this serial over adb is partly written, or can that not be ruled out? With the
    modified bootloader on it such a tablet still starts Android, so it can meet a job there (review 2026-12-29). The job
    then does nothing in Android and goes on into EDL mode, where the mark is read as always and names the Restore."""
    try:
        for _, _, names in marks([roots] if isinstance(roots, (str, Path)) else list(roots)):
            if not names or any(board_serial(n) in ("", serial) for n in names):
                return True
    except OSError:
        return True
    return False


def marks(roots, unit="") -> list:
    """(when its backup was made, folder, the units it names) for every mark, oldest first. unit: once the manifest names it, the mark's
    own text is not needed and not read."""
    found, seen = [], set()
    for root in roots:
        root = Path(root)
        try:                                     # not is_dir(): newer Pythons answer False when the folder may not be
            if not stat.S_ISDIR(os.stat(root).st_mode):      # looked at, and a mark in it would be passed over
                continue
        except (FileNotFoundError, NotADirectoryError):
            continue
        for p in root.iterdir():
            mark = p / Recover.UNFINISHED
            if str(p) in seen:                   # by the exact name: Path equality ignores letter case on Windows, where
                continue                         # a folder may still hold "Capture" and "capture" (review round 10)
            try:
                mark.stat()                      # not exists(): that answers False when the folder may not be searched
            except (FileNotFoundError, NotADirectoryError):
                continue
            seen.add(str(p))
            names, made = set(), ""
            try:                                 # the manifest first, as 3.17 read it: nothing new comes before it
                m = json.loads((p / "manifest.json").read_text())
                if isinstance(m, dict):
                    made = str(m.get("created_utc", ""))
                    dev = m.get("device_id")
                    named = dev.get("emmc") if isinstance(dev, dict) else None
                    if isinstance(named, str) and named.strip():
                        names.add(named.strip())
            except (OSError, ValueError):
                pass
            if unit not in names:
                # a mark that is there and cannot be read is not passed over: OSError goes to the caller, who holds
                with open(mark, "rb") as fh:
                    head = fh.read(4096)             # the mark is a few lines; a huge file under its name is not read whole
                for line in head.decode("utf-8", "replace").splitlines():
                    if line.startswith("unit: ") and line[6:].strip():
                        names.add(line[6:].strip())
            found.append((made, p, names))
    return sorted(found, key=lambda x: (x[0], str(x[1])))


def any_mark(root) -> bool:
    """Does any backup here say some tablet is partly written, or can that not be told? For when no tablet could be
    asked who it is, so none may be told to start."""
    try:
        folders = list(Path(root).iterdir())
    except (FileNotFoundError, NotADirectoryError):
        return False
    except OSError:
        return True
    for p in folders:
        try:
            os.stat(p / Recover.UNFINISHED)
            return True
        except (FileNotFoundError, NotADirectoryError):
            continue
        except OSError:
            return True
    return False


def command_waiting(s, harmless=HARMLESS):
    """True when a command for the recovery system waits in misc (a factory reset, say): a normal restart would run it.
    False when misc was read and holds none. None when it could not be read: the caller does not restart on doubt."""
    try:
        gpt = gptcheck.read_gpt(s.read, s.disk)
        e = gpt["by_name"]["misc"]
        return bool(devstate.bcb_verdict(devstate.decode_misc(s.read(e["offset"], e["size"])), list(harmless)))
    except (sessmod.SessionLost, sessmod.SessionError, gptcheck.GptError, devstate.StateError, KeyError, OSError):
        return None           # only what a tablet that cannot be read raises: a mistake in this code must not hide here


def not_restarted(ui, waiting):
    """waiting: True (a command was read in misc) or None (misc could not be read, so none can be ruled out)."""
    if waiting:
        ui.warn("The tablet was NOT restarted: a command for its recovery system is waiting on it (a factory reset,")
        ui.warn("for example) and runs at its next start. It was there before this installer; nothing was changed.")
    else:
        ui.warn("The tablet was NOT restarted: its storage could not be read to rule out a waiting recovery command")
        ui.warn("(a factory reset, for example), which would run at its next start. Nothing was changed.")
    ui.info("To start the tablet anyway, hold its POWER button about 20 seconds.")


def after_a_lost_connection(ui, folder_name: str = ""):
    """What to do when the tablet left USB while it was partly written (2026-12-05, a user's tablet left twice, hours in:
    "try another port" was all the installer said)."""
    ui.say("")
    ui.say("  What to do now:")
    ui.say("   1. Keep the backup folder" + (f" ({folder_name})" if folder_name else "") + ". It is complete and nothing in it changed.")
    ui.say("   2. Plug the cable straight into another USB port of this computer (no hub, no front-panel or dock port);")
    ui.say("      use another cable if you have one. Keep the computer awake and the cable still.")
    ui.say("   3. If the tablet was connected for hours, or it drops off again within a minute: unplug it and leave it on")
    ui.say("      a wall charger for two hours. In this mode it may run its battery down, and an empty one cuts out.")
    ui.say("   4. Choose Restore a backup and pick that backup. It writes only what still differs, so it can be run")
    ui.say("      again as often as needed. Do not try to start the tablet before Restore has finished.")
    ui.say("   5. If it stops again, send the log (the next question) with a way to reach you.")


def after_a_loss_unwritten(ui):
    """The tablet left USB before anything was written (2026-12-16, a user's tablet left twice, 16 and 18 minutes in: the
    installer said only which read had failed)."""
    ui.say("")
    ui.say("  The connection to the tablet was lost. Nothing on the tablet was changed. What to do now:")
    ui.say("   1. Plug the cable straight into another USB port of this computer (no hub, no front-panel or dock port),")
    ui.say("      and use another cable if you have one. Lay the tablet down and do not move the cable.")
    ui.say("   2. Charge the tablet to 80% or more on a wall charger, and keep the computer awake.")
    ui.say("   3. Hold the tablet's POWER button about 20 seconds until it restarts, then start again. The backup is made")
    ui.say(f"      from the start: a folder in backups that holds {takecapture.MARKER} can be deleted.")


def note_loss(ui, env, s, opened, e):
    """Evidence for a connection that went away, in the log only: how long it had been open and what is on the bus now."""
    if not isinstance(e, sessmod.SessionLost):
        return
    try:
        mins = f"{(time.time() - opened) / 60:.0f} min after it opened" if opened else "at an unknown time"
        ui.log(f"connection lost {mins}, after {getattr(s, 'ops', '?')} commands; on USB now: {env.usb_probe()}")
    except Exception:  # noqa: BLE001 evidence only
        pass


def hold(job):
    """Send the job's tablet back to EDL mode with the connection taken out of the job FIRST, so that nothing after
    this, and no stop inside it, can end in a restart."""
    s_, job.s = job.s, None
    try:
        return park(s_)
    except BaseException:  # noqa: BLE001 a stop while parking: the connection is dropped, not reset
        try:
            s_.close()
        except Exception:  # noqa: BLE001
            pass
        return False


def park(s) -> bool:
    """A partly written tablet goes back into EDL mode, where Restore finds it: it must not start, and a loader that is
    already running is never taken over. True when the loader said it would; after a lost command it is asked once."""
    if s is None:
        return False
    if s.lost:
        getattr(s, "last_reset_to_edl", lambda: False)()
        return False
    back = s.reset(to_edl=True)
    s.close()
    return back


class Install:
    """Menu "Install BookedOS" on a tablet the profile qualifies."""

    look_lock = True      # ask Android about the bootloader's lock before EDL mode (not right after an unlock)
    locked = False        # stopped because the bootloader is locked: the menu offers the unlock
    locked_by_android = False   # and that is what Android said; devinfo was not read

    def __init__(self, env, ui, edl, image_dir: Path, backups_root: Path, keys: dict, site: Path, loader_sha: str,
                 vid: int, pid: int, tool: str, session_factory=None, confirmed=False, maintainer_keys=None, mark_roots=None):
        self.env, self.ui, self.edl = env, ui, edl
        self.image_dir, self.backups_root, self.keys = Path(image_dir), Path(backups_root), keys
        self.site, self.loader_sha, self.vid, self.pid, self.tool = site, loader_sha, vid, pid, tool
        # where to look for a partly-written mark when the tablet cannot say who it is (a busy loader): the kit's own
        # backups by default, but every relevant root for Restore, whose chosen backup may be on another drive while a
        # sibling in the kit holds the mark (review round 5, finding 4)
        self.mark_roots = [Path(r) for r in mark_roots] if mark_roots else [Path(backups_root)]
        self.session_factory = session_factory
        self.confirmed = confirmed
        self.maintainer_keys = maintainer_keys or {}
        self.s = None
        self.wrote = False         # partly written: it must not start
        self.left = None           # the backup folder of an operation that stopped on this unit before this run
        self.opened = None         # when this run's connection opened
        self.done = False          # BookedOS is complete on it
        self.checking = False      # the writes are finished and read back; only the final check is left
        self.harmless = HARMLESS   # what may wait in misc without harm; the profile's own list once it is loaded
        self.saw_command = False   # a waiting recovery command was read in this run
        self.held = False          # it could not be told whether the tablet is partly written: no restart
        self.swapped = False       # not the tablet Android was told to switch: sent back to wait in EDL mode, untouched
        self.cleared = False       # the look for this unit's unfinished mark ended and found none. Until then the
        #                            tablet is never restarted by this job, whatever stops it and wherever (round 12)

    # ------------------------------------------------------------------ the session
    def _count(self):
        seen = self.env.usb_probe()
        return seen.get("edl_count", 1 if seen.get("edl") else 0)

    def _open(self, unit=""):
        if self.session_factory:
            return self.session_factory(unit)
        s = sessmod.Session(self.site, Path(self.env.loader), self.loader_sha, self.vid, self.pid, unit=unit,
                            log=self.ui.log)
        import bookedos
        s.digest_mark = bookedos.STATE / "no-tablet-checksum"
        try:
            return s.open(self._count)
        except sessmod.SessionError as e:
            if ("did not start" in str(e) or "already running" in str(e)) and any(any_mark(r) for r in self.mark_roots):
                raise Stop(f"{e}. A backup on this computer says a tablet is partly written. If it is this one, do NOT let "
                           "it start: put it into EDL mode with the cable, then choose Restore and pick that backup. "
                           + bookedos.CABLE_STEPS)
            if "did not start" in str(e) or "already running" in str(e):
                raise Stop(f"{e}. Hold the tablet's POWER button about 20 seconds until it restarts, then start again")
            raise Stop(str(e))

    def _end(self, restart: bool):
        if self.s is None:
            return
        if restart and not self.cleared and not self.done:
            s_, self.s = self.s, None      # first: nothing after this can restart it
            self.ui.bad("The tablet was NOT restarted: this run stopped before it was known whether the tablet is partly")
            self.ui.bad("written. Start again.")
            try:
                park(s_)
            except BaseException:  # noqa: BLE001 a stop while parking: the connection is dropped, not reset
                try:
                    s_.close()
                except Exception:  # noqa: BLE001
                    pass
            return
        waiting = False if (self.done or self.s.lost or not restart) else command_waiting(self.s, self.harmless)
        if waiting is False and self.saw_command and not self.done:
            waiting = True          # seen earlier in this run: one later read that says otherwise does not undo it
        if waiting is not False:
            # 3.18 (review 2026-12-09): every stop on an untouched tablet used to end in a normal restart, which runs
            # a waiting command. Here for Install, for a locked tablet and for Back up alike.
            not_restarted(self.ui, waiting)
            self.s.close()
        elif restart and not self.s.lost:
            self.ui.info("restarting the tablet" + ("" if self.wrote or self.done else " (nothing was written)"))
            self.s.reset()
        else:
            self.s.close()
        self.s = None

    # ------------------------------------------------------------------ the job
    def run(self) -> str:
        """"verified", "started", "not observed", or "" when nothing was installed."""
        ui = self.ui
        try:
            return self._run()
        except KeyboardInterrupt:
            ui.say("")
            if self.wrote:
                ui.bad("stopped in the middle of writing")
            else:
                ui.info("stopped")
        except Exception as e:  # noqa: BLE001 whatever went wrong, the tablet is never left in a running loader
            explain(ui, e)
            note_loss(ui, self.env, self.s, self.opened, e)
        if self.wrote:
            hold(self)
            if self.checking:
                ui.bad("BookedOS was written and every write was read back, but the final check did not finish, so the")
                ui.bad("tablet is kept from starting. It counts as partly written until a check passes.")
            ui.bad("The tablet is partly written and cannot start like this. Choose Restore a backup (menu) and pick the")
            ui.bad("backup " + (mark_shown(self.left) if self.left else "this installer just made") + ": it puts everything back.")
            after_a_lost_connection(ui, mark_shown(self.left) if self.left else "")
        elif self.swapped:
            if not hold(self):
                ui.bad(SWAPPED_NOT_PARKED)
        elif self.held:
            hold(self)
            ui.bad("The tablet was NOT restarted and nothing was written: the backups folder was not read to the end, so it")
            ui.bad("is not known whether this tablet is partly written. Start again.")
        else:
            ui.info("BookedOS is written and complete" if self.done else "nothing was written to the tablet")
            dropped = self.s is not None and self.s.lost and not self.done
            self._end(restart=True)
            if dropped:
                after_a_loss_unwritten(ui)
        return ""

    def _final_check(self, w, expected, protected):
        """The last check only reads. When the tablet stops answering in it (2026-12-06, five tablets: one read went
        unanswered minutes after the wipe, and each loader still took a restart command right after), the loader is
        sent back into EDL mode and the whole check runs once more on a new connection. Nothing is written for it. A
        tablet that does not come back, or a check that finds a difference, ends as before: it must not start."""
        try:
            return w.verify(expected, protected)
        except sessmod.SessionLost as e:
            self.ui.log(f"final check stopped: {e}")
            note_loss(self.ui, self.env, self.s, self.opened, e)
        ui, unit = self.ui, self.s.unit
        ui.info("the tablet stopped answering during the final check; reconnecting to run the check again ...")
        park(self.s)
        self.s = None
        wait = getattr(self.env, "recheck_wait", RECHECK_WAIT)
        seen = lambda: bool(self.env.usb_probe().get("edl"))  # noqa: E731
        end = time.time() + min(wait, 20)
        while seen() and time.time() < end:                 # the old connection leaves the bus first
            time.sleep(1)
        end = time.time() + wait
        while not seen():
            if time.time() >= end:
                raise Stop("the tablet did not come back on USB for the final check")
            time.sleep(1)
        self.s = self._open(unit)
        self.opened = time.time()
        ui.ok("connected again; running the final check from the start")
        return install.Writer(self.s, w.gpt, w.plan, w.log, w.suffix).verify(expected, protected)

    def _stop_locked(self):
        self.locked = True               # the menu then offers the unlock (bookedos.install_job)
        for line in locked_help():
            self.ui.info(line)
        raise Stop("this tablet's bootloader is locked: BookedOS cannot be installed on it")

    def _lock_look(self, serial):
        """A locked tablet is told so while Android still runs: until 3.25 it was sent into EDL mode first, which on Windows
        has its owner install a driver, only to be turned away there (a user's Go 7, 2026-12-29). Only when Android says it
        in all three places; anything else goes on, and devinfo, read in EDL mode, decides as before."""
        if marked_in_android(self.backups_root, serial):
            return True                  # perhaps partly written: EDL mode, where that is told and Restore is named
        said = [self.edl._adb("-s", serial, "shell", "getprop", name).strip()
                for name in ("ro.boot.flash.locked", "ro.boot.vbmeta.device_state", "ro.boot.verifiedbootstate")]
        self.ui.log("lock state, as Android tells it: " + ", ".join(x[:40] or "not told" for x in said))
        if said == ["1", "locked", "green"]:
            self.locked_by_android = True
            self._stop_locked()
        return True

    def _run(self) -> str:
        ui = self.ui
        man = payload(self.image_dir)
        ui.head(f"Install {man.get('display', 'BookedOS')}")
        storage_ready(self.backups_root)   # before the tablet is asked for, not an hour into it
        ui.say("  1. The tablet is checked: only firmware this installer knows is changed.")
        ui.say("  2. The whole tablet is copied to this computer and checked: about 15 minutes for a nearly empty tablet, about an")
        ui.say("     hour for a full one (more on a tablet that cannot check its own storage). The copy takes 4 GB for a nearly")
        ui.say("     empty tablet, up to about 55 GB for a full one.")
        ui.say("  3. BookedOS is written, every write read back, and checked once more before the restart.")
        ui.say("  Your personal data is wiped from the tablet; the backup holds it.")
        ui.say("  Step 3 takes about 25 minutes, all of it about 50 minutes for a nearly empty tablet. Charge the tablet to 80% or more first, plug")
        ui.say("  the cable straight into this computer and leave it alone, and keep the computer awake.")
        self.edl.before_switch = self._lock_look if self.look_lock else None
        try:
            connected = self.edl.wait()
        finally:
            self.edl.before_switch = None        # the other jobs share this connection object
        if not connected:
            raise Stop("no EDL connection")
        self.s = self._open()
        self.opened = time.time()
        ui.ok(f"connected (unit {diag.scrub(self.s.unit)})")
        try:
            left = outstanding(self.backups_root, self.s.unit)      # before any read of the tablet, as in 3.17
        except OSError as e:
            self.held = True
            raise Stop(f"the backups folder {self.backups_root} could not be read ({e}), so it cannot be told whether this "
                       "tablet is partly written")
        except BaseException:
            self.held = True      # a stop or any failure while looking: it is not known that the tablet is whole, so it
            raise                 # is not restarted (review rounds 7 and 8)
        if left is not None:
            self.wrote, self.left = True, left      # it must not start, whatever happens from here on
            raise Stop(f"this tablet is partly written: an install or a restore stopped before it finished (backup {mark_shown(left)})")
        self.cleared = True       # only here: the look ended and this unit has no unfinished mark
        if sent_mismatch(self.edl, self.s.unit):
            # not the tablet Android was told to switch (review round 5, finding 2): it is not written and not restarted.
            # It is sent back to wait in EDL mode, as Unlock does, so the owner's next try uses it as it is; until
            # 2026-12-25 the loader was left running on it and every next try ended in "hold POWER" and the same refusal.
            self.swapped = True
            raise Stop(swapped_words("Install"))
        prof = _profile(self.image_dir, self.keys, self.maintainer_keys, self.s.unit)
        self.harmless = tuple(prof.get("misc_harmless", [])) or HARMLESS
        if prof.get("_maintainer"):
            ui.warn("using a maintainer profile bound to this tablet (qualification run)")
        if prof.get("payload") != man["payload_id"]:
            # the profile says which firmware THIS image was proven on: one from another kit proves nothing about it
            raise Stop("this installer folder's firmware profile belongs to another BookedOS image; download the kit again")
        disk = self.s.disk   # the size this tablet reports: chips differ (2026-12-03, a user's SCA64G is 8 MiB smaller)
        if not disk:
            raise Stop("the tablet did not report its storage size")
        gpt = gptcheck.read_gpt(self.s.read, disk)
        dv = gpt["by_name"].get("devinfo")
        blob = self.s.read(dv["offset"], 4096) if dv else b""
        unlocked = devinfo_unlocked(blob)
        ui.log(f"lock state: devinfo starts with {blob[:20].hex()} ({lock_words(blob)})")
        if unlocked is None:       # not the same thing as locked: the log must say which (2026-12-03, a user's report)
            raise Stop("this tablet's bootloader lock state could not be read (devinfo starts with "
                       f"{blob[:16].hex() or 'nothing'}); nothing was changed")
        if not unlocked:
            self._stop_locked()
        ui.ok("bootloader unlocked")

        # admission, zero writes unless all pass
        payload_id = man["payload_id"]
        ui.info("checking the firmware (signatures, slots, update state) ...")
        def saw(what, value):       # told at once, so a stop inside the check does not lose it (review rounds 4 to 6)
            if what == "pending_command" and value:
                self.saw_command = True
        a = admit.run(self.s.read, disk, prof, payload_id, progress=lambda m: ui.info(m), note=saw)
        report = self.backups_root.parent / "logs" / f"firmware-identity-{time.strftime('%Y%m%d-%H%M%S')}.json"
        saved = False
        try:
            report.parent.mkdir(parents=True, exist_ok=True)
            report.write_text(json.dumps({"refusals": a.refusals, "facts": a.facts, "suffix": a.suffix,
                                          "identity": a.identity, "components": a.components}, indent=1))
            saved = True
        except OSError:
            pass
        self.saw_command = self.saw_command or bool(a.facts.get("pending_command"))
        if not a.admitted:
            # the reason itself is the last word: until 3.10 every stop here ended with "firmware not known", also for a
            # waiting update or an unreadable partition, and named a report file even when it could not be saved
            for why in a.refusals[1:]:
                ui.bad(why)
            raise Stop((a.refusals[0] if a.refusals else "this tablet was not accepted; nothing was changed")
                       + (f" (details saved to {report.name})" if saved else ""))
        ident = a.matched
        name, slot_word = ident.get("name", a.facts.get("release_tag", "")), f"slot {a.suffix[1:].upper()}"
        ui.ok(f"firmware known: {name}" + ("" if name.endswith(slot_word) else f", {slot_word}"))
        if a.facts.get("over_bookedos"):
            ui.say("\n  This tablet already runs BookedOS. The backup made now is of BookedOS as it is today: keep your earlier")
            ui.say("  backup too, it is the way back to Boox's own system.")
        room_for_backup(ui, self.s, disk, self.backups_root)
        if not self.confirmed and not ui.confirm_word("INSTALL", "back up the tablet, then install BookedOS"):
            raise Declined("not confirmed")

        # the fresh capture: the way back, and the source of the tablet's own vendor and odm
        dest = self.backups_root / time.strftime("%Y-%m-%d_%H%M%S-go7-whole")
        ui.info(f"backing up the whole tablet to {dest} ...")
        t0 = time.time()
        takecapture.take(self.s, dest, disk, self.tool,
                         progress=lambda i, n, left: ui.progress(f"backup: part {i} of {n}, about {left} min left"))
        ui.progress_end()
        ui.ok(f"backup complete and checked ({int((time.time() - t0) / 60)} min)")
        cap = capmod.Capture(dest)
        b = admit.run(cap.read, disk, prof, payload_id)
        if b.components != a.components or not b.admitted:
            raise Stop("the backup does not show the same firmware as the live tablet; nothing was written")
        # devinfo is this unit's own, so it is in no release's identity: the lock state is compared by itself. One read
        # saying unlocked and the copy saying otherwise must stop here, before the first write (review 2026-12-09).
        if b.hashes != a.hashes:
            differ = sorted(n for n in set(a.hashes) | set(b.hashes) if a.hashes.get(n) != b.hashes.get(n))
            ui.log("read differently live and in the backup: " + ", ".join(differ))
            raise Stop("the tablet did not read the same twice (" + ", ".join(differ[:4]) + "); nothing was written")
        kept = cap.read(dv["offset"], 4096)
        if kept != blob or devinfo_unlocked(kept) is not True:
            ui.log(f"lock state in the backup: devinfo starts with {kept[:20].hex()} ({lock_words(kept)})")
            raise Stop("the bootloader's lock state did not read the same twice (at the start and in the backup); nothing was written")

        # assembly on this computer
        suffix, slot = a.suffix, {"_a": 0, "_b": 1}[a.suffix]
        so = cap.m["gpt"]["super"]["offset"]
        rep = lpmeta.parse_and_validate(cap.read(so, 1 << 20))
        stock = {n: admit.logical_reader(cap.read, so, lpmeta.extents_of(rep, slot, n + suffix)) for n in ("vendor", "odm")}
        transform = ident.get("transform", "none")
        vendor = assemble.apply_transform(stock["vendor"], stock["vendor"].size, transform)
        vsha = transform["output_sha256"] if isinstance(transform, dict) else a.components["vendor"]
        if isinstance(transform, dict) and assemble.sha_reader(vendor, stock["vendor"].size) != vsha:
            raise Stop("the vendor image did not come out as qualified; nothing was written")     # before the first write
        imgs = man["images"]

        def src(name):
            e = imgs[name]
            return (_gz_reader(self.image_dir / e["gz_file"], e["size"], e["sha256"]), e["size"], e["sha256"])
        plan = assemble.build(suffix, slot, src("system"), src("product"), src("system_ext"),
                              (vendor, stock["vendor"].size, vsha), (stock["odm"], stock["odm"].size, a.components["odm"]))
        expected = {n: plan.sources[n][2] for n in assemble.order(suffix)}
        small = {n: gzip.open(self.image_dir / imgs[n]["gz_file"], "rb").read() for n in ("vbmeta", "metadata")}
        for n, data in small.items():
            if hashlib.sha256(data).hexdigest() != imgs[n]["sha256"]:
                raise Stop(f"the installer's {n} image does not match its record; download the kit again")

        # the writes
        misc_e = gpt["by_name"]["misc"]
        nonce = install.new_nonce(man["build"], suffix)
        misc_now = self.s.read(misc_e["offset"], misc_e["size"])
        if misc_now != cap.read(misc_e["offset"], misc_e["size"]):
            try:        # a read that showed a waiting command is kept, so the stop below does not end in a restart
                if devstate.bcb_verdict(devstate.decode_misc(misc_now), list(self.harmless)):
                    self.saw_command = True
            except devstate.StateError:
                self.saw_command = True
            # what is written to misc is built from this read: it must be the one that was checked (review 2026-12-09)
            raise Stop("misc did not read the same as in the backup; nothing was written")
        misc_new = install.compose_misc(misc_now, nonce, man["build"], suffix)
        protected = {n: h for n, h in a.hashes.items() if n not in WRITTEN + (f"vbmeta{suffix}",)}
        log = txlog.Log(dest / f"install-{time.strftime('%Y%m%d-%H%M%S')}.log")
        txlog.publish(dest / "install-plan.json", json.dumps({"payload": payload_id, "build": man["build"], "suffix": suffix,
                                                               "expected": expected, "nonce": nonce.hex()}, indent=1).encode())
        w = install.Writer(self.s, gpt, plan, log, suffix)
        mark_unfinished(dest, self.s.unit)                 # until the install is verified: Restore is the way back
        self.wrote = True
        ui.info("writing BookedOS (every write is read back) ...")
        w.write_super(progress=lambda n: ui.progress(f"written: {n}"))
        ui.progress_end()
        w.write_partition(f"vbmeta{suffix}", small["vbmeta"])
        w.write_partition("metadata", small["metadata"])
        ui.info("wiping the personal data and checking the wipe ...")
        w.erase_verified("userdata", progress=ui.progress)
        ui.progress_end()
        w.write_partition("misc", misc_new)
        ui.info("final check through the tablet's own new table ...")
        self.checking = True                               # every write is on the tablet and was read back
        self._final_check(w, expected, protected)
        log.close()
        self.wrote, self.done = False, True                # complete: from here on it may start
        txlog.remove(dest / Recover.UNFINISHED)
        ui.ok("BookedOS written and checked")
        self._end(restart=True)
        return first_start(ui, self.env.usb_probe, nonce, man["build"], suffix)


class BackupJob:
    """Menu "Back up the tablet": the whole tablet through one owned session, every piece proved (the same capture Install
    takes first), then the restart. Recover puts it back on the same unit, from either slot."""

    def __init__(self, env, ui, edl, backups_root: Path, site: Path, loader_sha: str, vid: int, pid: int, tool: str,
                 session_factory=None):
        self.inst = Install(env, ui, edl, backups_root, backups_root, {}, site, loader_sha, vid, pid, tool,
                            session_factory=session_factory)
        self.ui, self.edl, self.backups_root, self.tool = ui, edl, Path(backups_root), tool

    def run(self):
        ui, inst = self.ui, self.inst
        ui.head("Back up the tablet")
        ui.say("  Every byte of the tablet is copied to this computer and checked: about 15 minutes for a nearly empty tablet,")
        ui.say("  about an hour for a full one (more on a tablet that cannot check its own storage).")
        ui.say("  The copy takes 4 GB for a nearly empty tablet, up to about 55 GB for a full one.")
        try:
            storage_ready(self.backups_root)
        except (Stop, txlog.DurabilityError) as e:
            explain(ui, e)
            return None
        if not self.edl.wait():
            return None
        opened = time.time()
        try:
            inst.s = inst._open()
            ui.ok(f"connected (unit {diag.scrub(inst.s.unit)})")
            try:
                left = outstanding(self.backups_root, inst.s.unit)
            except BaseException as e:  # noqa: BLE001 any failure while looking: not known to be whole, so no restart
                s_, inst.s = inst.s, None      # first: whatever interrupts from here on, no later step can restart it
                try:
                    park(s_)
                except BaseException:  # noqa: BLE001 a second stop while parking: the connection is dropped, not reset
                    try:
                        s_.close()
                    except Exception:  # noqa: BLE001
                        pass
                ui.bad(f"the backups folder {self.backups_root} could not be read ({str(e) or type(e).__name__}), so it cannot be told whether this")
                ui.bad("tablet is partly written. It was not backed up and not restarted.")
                return None
            if left is not None:
                s_, inst.s = inst.s, None      # first, as below: no later step of this job can restart it (round 11)
                try:
                    park(s_)
                except BaseException:  # noqa: BLE001 a stop while parking: the connection is dropped, not reset
                    try:
                        s_.close()
                    except Exception:  # noqa: BLE001
                        pass
                ui.bad(f"this tablet is partly written: an install or a restore stopped before it finished (backup {mark_shown(left)}).")
                ui.bad("It was not backed up and not restarted. Choose Restore a backup and pick that backup.")
                return None
            if sent_mismatch(self.edl, inst.s.unit):
                # not the tablet Android was told to switch (review round 5, finding 2): not backed up, not restarted,
                # sent back to wait in EDL mode (see Install)
                ui.bad(swapped_words("Back up"))
                if not hold(inst):
                    ui.bad(SWAPPED_NOT_PARKED)
                return None
            inst.cleared = True       # only here: the look ended and this unit has no unfinished mark
            disk = inst.s.disk
            if not disk:
                raise Stop("the tablet did not report its storage size")
            room_for_backup(ui, inst.s, disk, self.backups_root)
            dest = self.backups_root / time.strftime("%Y-%m-%d_%H%M%S-go7-whole")
            t0 = time.time()
            takecapture.take(inst.s, dest, disk, self.tool,
                             progress=lambda i, n, left: ui.progress(f"backup: part {i} of {n}, about {left} min left"))
            ui.progress_end()
            ui.ok(f"backup complete and checked: {dest} ({int((time.time() - t0) / 60)} min)")
            inst._end(restart=True)
            return dest
        except KeyboardInterrupt:
            ui.say("")
            ui.info("stopped; nothing was written to the tablet (the unfinished backup folder is marked as such)")
            inst._end(restart=True)
            return None
        except Exception as e:  # noqa: BLE001 whatever went wrong, the tablet is not left in the loader
            explain(ui, e)
            note_loss(ui, inst.env, inst.s, opened, e)
            ui.info("nothing was written to the tablet")
            dropped = inst.s is not None and inst.s.lost
            inst._end(restart=True)
            if dropped:
                after_a_loss_unwritten(ui)
            return None


class Recover:
    """Put a tablet back exactly as a capture this module made: every part of the storage is compared with the capture
    and rewritten where it differs, the partition table (which holds the slot the tablet starts from) last, then the
    restart. Until installer 3.7 only the five partitions Install writes were put back, so a tablet that had taken a
    Boox update or changed slots since its backup stopped at the end, not restarted (2026-12-03)."""

    FIRST = ("super", "metadata", "userdata", "misc")
    UNFINISHED = "restore-unfinished.txt"       # in the backup's folder while the tablet is partly written (by Install or Restore)
    NOTE = b"The tablet is partly written. Choose Restore a backup and pick this one to put everything back.\n"
    POINTER = (b"The tablet is partly written: a Restore from the backup named below did not finish. This folder is not a\n"
               b"backup. Choose Restore a backup and give that backup's folder to put everything back.\n")

    def __init__(self, env, ui, edl, folder: Path, site: Path, loader_sha: str, vid: int, pid: int, session_factory=None,
                 roots=()):
        self.env, self.ui, self.edl, self.folder = env, ui, edl, Path(folder)
        # every place this unit's unfinished mark can be: beside the chosen backup, and the kit's own backups when the
        # chosen one is somewhere else (another drive)
        self.saw_command = False
        self.kit_roots = [Path(r) for r in roots]          # the kit's own backups folder(s), passed by bookedos.Restore
        self.roots, self.unit = [Path(folder).parent] + [Path(r) for r in roots if Path(r) != Path(folder).parent], ""
        self.kit_marks = []                                # marker folders this run placed in the kit root (finding 3)
        self.site, self.loader_sha, self.vid, self.pid = site, loader_sha, vid, pid
        self.session_factory = session_factory

    def _mark(self):
        """Mark the tablet partly written before the first restore write: in the chosen backup's folder as before, and
        ALSO in the kit's own backups when the chosen backup is on another drive, so that Install, Back up and Unlock in
        this kit (which look only in the kit) still hold the tablet until the restore finishes (review round 5, finding 3)."""
        mark_unfinished(self.folder, self.unit)
        here = self._real(self.folder.parent)
        for kit in self.kit_roots:
            if self._real(kit) == here:
                continue                                   # the chosen backup already sits under this kit root
            d = kit_marker(kit, self.unit, self.folder)
            if d in self.kit_marks:
                continue
            try:
                d.mkdir(parents=True, exist_ok=True)
                if not (d / self.UNFINISHED).exists():
                    put_mark(d / self.UNFINISHED, self.POINTER + f"unit: {self.unit}\nbackup: {self._real(self.folder)}\n".encode())
                self.kit_marks.append(d)
            except (OSError, txlog.DurabilityError):
                pass                                       # a read-only kit drive: the chosen backup's own mark still stands

    @staticmethod
    def _real(p) -> Path:
        try:
            return Path(p).resolve()
        except OSError:
            return Path(p)

    def _clear_kit_marks(self):
        """The tablet equals this backup: the kit's marker for this tablet and THIS backup goes, whichever run put it
        there. Until 2026-12-25 only the markers this very run had made were removed, so a Restore that was cut off after
        its last write, then run again with nothing left to write, left the marker behind and Install, Back up and Unlock
        refused a whole tablet for good. One exact path per kit root; nothing else is looked for or removed."""
        for kit in self.kit_roots:
            d = kit_marker(kit, self.unit, self.folder)
            try:
                if not mark_place(d):                      # not there, or not a marker of ours
                    continue
                txlog.remove(d / self.UNFINISHED)
                d.rmdir()
            except Exception as e:  # noqa: BLE001 the tablet is whole all the same: say it, and go on to the restart
                self.ui.warn(f"could not remove the kit's note about this restore ({e}). The tablet is restored; delete the "
                             f"folder {d} by hand, or Install and Back up will still take this tablet for partly written.")
        self.kit_marks = []

    @staticmethod
    def regions(live: dict, disk: int) -> list:
        """(name, offset, size) for everything the capture holds that the tablet uses, the partition table last."""
        order = [n for n in Recover.FIRST if n in live] + sorted((n for n in live if n not in Recover.FIRST), key=lambda n: live[n][0])
        if "devinfo" in order:                  # the bootloader's lock state only once the images it checks are back
            order.append(order.pop(order.index("devinfo")))
        out = [(n, *live[n]) for n in order]
        spans = sorted(live.values())
        gaps = [("space between partitions", o + z, o2 - o - z) for (o, z), (o2, _) in zip(spans, spans[1:]) if o2 > o + z]
        head, tail = spans[0][0], max(o + z for o, z in spans)
        return gaps + out + [("partition table (copy)", tail, disk - tail), ("partition table", 0, head)]

    def put_back(self, s, cap, log, name: str, off: int, size: int, step=16 << 20) -> int:
        """Compare one region with the capture and rewrite what differs, each write read back. Returns bytes written."""
        changed = 0
        for pos in range(0, size, step):
            k = min(step, size - pos)
            data = cap.read(off + pos, k)
            said = getattr(s, "digest", lambda *_: None)(off + pos, k)      # the tablet's own checksum, when it has one
            if said != hashlib.sha256(data).hexdigest() if said else s.read(off + pos, k) != data:
                log.add(op=f"{name}@{pos}", phase="intent", length=k, sha256=hashlib.sha256(data).hexdigest())
                self._mark()
                self.wrote = True
                s.program(off + pos, data)
                if s.read(off + pos, k) != data:
                    raise Stop(f"{name} did not read back as written")
                log.add(op=f"{name}@{pos}", phase="verified")
                changed += k
            if size > 64 << 20:
                self.ui.progress(f"{name}: {(pos + k) >> 20} of {size >> 20} MB checked")
        if size > 64 << 20:
            self.ui.progress_end()
        return changed

    def run(self) -> bool:
        ui = self.ui
        cap = capmod.Capture(self.folder)
        m = cap.m
        if (m.get("capture") or {}).get("coherence") != 2:
            ui.bad("this backup was not made by the one-connection installer; use the regular Restore")
            return False
        unit = (m.get("device_id") or {}).get("emmc", "")
        if not unit:
            ui.bad("this backup does not say which tablet it came from; nothing was written")
            return False
        ui.info("checking the backup's files (a few minutes) ...")
        try:
            takecapture.reopen_check(self.folder, progress=lambda k, n: ui.progress(f"backup file {k} of {n}"))
        except Exception as e:  # noqa: BLE001 any unreadable file means this backup is not written
            ui.progress_end()
            ui.bad(f"this backup is damaged and cannot be put back ({e}); nothing was written")
            return False
        ui.progress_end()
        ui.ok("the backup is complete and undamaged")
        ui.say("  The whole device comes back exactly as it was then: system, firmware and personal data. This takes about")
        ui.say("  15 minutes for a nearly empty tablet, up to two hours for a full one. What is on the device now is replaced.")
        if not ui.confirm_word("RESTORE", "write this backup onto the device"):
            ui.info("nothing was written")
            return False
        if not self.edl.wait():
            return False
        # an earlier run stopped halfway: its mark may be in ANOTHER backup's folder of this unit (review 2026-12-09:
        # picking an older backup and cancelling restarted a partly written tablet)
        self.unit = unit
        self.other = outstanding(self.roots, unit)
        self.wrote = (self.folder / self.UNFINISHED).exists() or self.other is not None

        self.at = ""
        inst = Install(self.env, ui, self.edl, self.folder, self.folder, {}, self.site, self.loader_sha, self.vid, self.pid,
                       "", session_factory=self.session_factory, mark_roots=self.roots)
        try:
            s = inst._open(unit)
        except (Stop, sessmod.SessionLost, sessmod.SessionError) as e:
            # a partly restored tablet must not start: never the shared advice to restart it with POWER
            ui.bad("the tablet is partly restored and Restore cannot connect to it" if self.wrote else str(e))
            ui.log(str(e))
            self.by_cable()
            return False
        opened = time.time()
        try:
            live = self.layout(s, m)
            log = txlog.Log(self.folder / f"restore-{time.strftime('%Y%m%d-%H%M%S')}.log")
            others = 0
            for name, off, size in self.regions(live, m["disk_bytes"]):
                self.at = name
                changed = self.put_back(s, cap, log, name, off, size)
                if name in self.FIRST:
                    ui.ok(f"{name}: equal to the backup ({changed >> 20} MB rewritten)")
                elif changed:
                    others += 1
                    ui.ok(f"{name}: put back")
            log.close()
            ui.ok("the tablet equals the backup" + (f" ({others} other parts put back)" if others else ""))
            self.at = "misc"
            self.no_pending_command(s, live, cap)
        except KeyboardInterrupt:
            ui.say("")
            ui.bad("stopped")
            self.leave(s)
            return False
        except Exception as e:  # noqa: BLE001 whatever went wrong, the tablet is left where Restore can finish
            ui.bad((f"{self.at}: " if self.at else "") + (str(e) or type(e).__name__))
            note_loss(ui, self.env, s, opened, e)
            self.leave(s)
            if isinstance(e, sessmod.SessionLost):
                after_a_lost_connection(ui, self.folder.name)
            return False
        # The tablet equals this backup now. Only this backup's own mark is removed, and the kit's note about it, as
        # before 3.18. A mark in ANOTHER backup's folder stays: equal to this backup does not prove the tablet is the one
        # that folder's stopped job would give back (review round 4), so Install and Back up go on asking for that Restore.
        try:
            if (self.folder / self.UNFINISHED).exists():
                txlog.remove(self.folder / self.UNFINISHED)          # the chosen backup's own mark, as before 3.18
        except OSError as e:
            # the tablet is whole all the same; only the stale note is left (a read-only drive, say)
            ui.warn(f"could not remove {self.folder / self.UNFINISHED} ({e}). The tablet is restored; delete that file by hand,")
            ui.warn("or Install and Back up will still take this tablet for partly written.")
        self._clear_kit_marks()              # this restore's own kit-side marks are gone now that the tablet is whole
        still = outstanding(self.roots, unit)
        if still is not None and mark_place(still):
            # a kit marker for a Restore from ANOTHER backup kept elsewhere: it stays (see above), but that backup may be
            # gone for good, so the owner is told the one way past it
            ui.warn(f"The kit still holds a note that a Restore from another backup did not finish: {mark_shown(still)}.")
            ui.warn("Install and Back up will ask for a Restore from that backup first. This Restore finished and the tablet")
            ui.warn(f"equals the backup you chose: if that other backup is not wanted any more, delete the folder {still} by hand.")
        elif still is not None:
            ui.warn(f"Another backup's folder still says a job on this tablet did not finish: {still.name}.")
            ui.warn("Install and Back up will ask for Restore from that backup first.")
        if s.reset():
            ui.ok("restarting the tablet")
        else:
            ui.info("if the tablet does not restart by itself, hold its POWER button about 20 seconds")
        return True

    def no_pending_command(self, s, live: dict, cap=None):
        """A command for the recovery system that was waiting when the backup was made (a factory reset, say) would run at
        the restart and wipe what was just restored: it is cleared, the rest of misc stays as backed up."""
        import bookedos
        if "misc" not in live:
            return
        off = live["misc"][0]
        was = s.read(off, 4096)
        if cap is not None and was != cap.read(off, 4096):
            # just compared equal to the backup: a read that now differs decides nothing, and nothing restarts on it
            self.wrote = True
            raise Stop("misc did not read the same twice")
        now = bookedos.clear_bcb(was)
        if now != was:
            # a write like any other: recorded before it is sent, so a stop here leaves a tablet that Restore finishes
            # and that is never restarted with the command still in place
            self._mark()
            self.wrote = True
            s.program(off, now)
            if s.read(off, 4096) != now:
                raise Stop("misc did not read back as written")
            self.ui.info("a recovery command was waiting in the backup (such as a factory reset); it was not run")

    def layout(self, s, m: dict) -> dict:
        """Where every partition is. A table that cannot be read (a restore stopped while writing it) is replaced by the
        backup's own: the storage is the same one, by its serial and its size."""
        want = {n: (x["offset"], x["size"]) for n, x in m["gpt"].items()}
        disk = getattr(s, "disk", 0)                       # 0 when the storage did not say
        if disk and disk != m["disk_bytes"]:
            raise Stop("the tablet's storage is not the size the backup says; nothing was written")
        try:
            gpt = gptcheck.read_gpt(s.read, m["disk_bytes"])
        except gptcheck.GptError as e:
            if not disk:
                raise Stop(f"the tablet's partition table is damaged ({e}) and its storage does not say its size")
            self.ui.info(f"the tablet's partition table is damaged ({e}); the backup's is put back")
            self.wrote = True
            return want
        if {e["name"]: (e["offset"], e["size"]) for e in gpt["entries"]} != want:
            raise Stop("the tablet's partition table differs from the backup's; nothing was written")
        return want

    def leave(self, s):
        """After a stop: untouched, the tablet restarts normally; partly written (now or by an earlier run), it goes back
        into EDL mode, where the next Restore finds it: a half-written tablet must not start, and a running loader is
        never taken over."""
        if not self.wrote:
            waiting = False if s.lost else (True if self.saw_command else command_waiting(s))
            if waiting is not False:        # the tablet may equal a backup that holds a waiting factory reset (round 3)
                not_restarted(self.ui, waiting)
                s.close()
            elif s.lost or not s.reset():
                s.close()
                self.ui.info("nothing was written. If the tablet does not restart by itself, hold its POWER button about 20 seconds")
            return
        back = park(s)
        self.ui.bad("the tablet is partly restored: run Restore again, it writes only what still differs")
        if not back:
            self.by_cable()

    def by_cable(self):
        if self.wrote:
            import bookedos
            self.ui.say("  Put the tablet into EDL mode with the cable, then run Restore again:")
            self.ui.say(bookedos.CABLE_STEPS)


UNLOCK_INTRO = (
    "  This is an advanced step for a Go 7 that ships LOCKED and will not take the ordinary unlock command. It is NOT",
    "  needed on a tablet that is already unlocked or that unlocks with 'fastboot flashing unlock' on its own.",
    "",
    "  First it checks that this computer can see the tablet in fastboot mode: the tablet restarts twice for that and",
    "  nothing on it is changed.",
    "",
    "  What it does then, following a method a Go 7 owner published (xevxx):",
    "    1. Backs up the whole tablet to this computer (the way back if anything goes wrong).",
    "    2. Writes a modified bootloader, checked against a fixed checksum, to both bootloader slots over the cable.",
    "    3. Restarts the tablet, then over fastboot unlocks the bootloader and ERASES all personal data.",
    "    4. Offers to put the original bootloader back afterwards.",
    "",
    "  The modified bootloader was built for a different Boox model and is not made by BookedOS. Flashing a bootloader",
    "  can BRICK the tablet, and this wipes it. It is not guaranteed to work on your unit. You do this AT YOUR OWN RISK.",
    "  Having a Qualcomm 9008 EDL recovery cable to hand is strongly recommended; even then, recovery is not certain.",
    "",
    "  TWO SWITCHES ON THE TABLET MUST BE ON FIRST:",
    "    - USB debug mode must be on BEFORE you type the word: on the tablet open Apps, the menu with three lines,",
    "      App Management. Allow this computer when the tablet asks. Without it the tablet cannot be sent into",
    "      fastboot in step 3.",
    "    - OEM unlocking: a separate switch, on Android's own Developer options page. While it is off the bootloader",
    "      refuses every unlock command. You do not have to look for it: after you type the word, this installer opens",
    "      its page on the tablet. You turn the switch on there. Nothing is backed up or written until it is on.",
    "",
    "  This computer must also be able to see the tablet in FASTBOOT mode for step 3. Windows often needs a fastboot",
    "  driver for that (this installer shows how); Linux needs USB permission for it (or the installer started with",
    "  sudo). Have a second cable or a USB 2 hub to hand, and change nothing about the connection once it was seen. If",
    "  it is not seen again after step 2, the tablet needs a full Restore from the backup (15 minutes for a nearly",
    "  empty tablet, up to two hours for a full one) before anything else.",
    "",
)
FASTBOOT_UNSEEN = ("If the tablet is plugged in with a blank screen, this computer may not be able to see devices in fastboot "
                   "mode (Windows: no fastboot driver for it; Linux: no USB permission for it; any computer: a USB port or "
                   "cable that does not work with it). To start the tablet, hold its POWER button about 20 seconds")
FASTBOOT_AGAIN = (
    "  This computer does not see the tablet in fastboot mode. Its screen may be blank or stand still: that is normal,",
    "  and it can wait like that. Leave its buttons alone and change how it is connected:",
    "",
    "     1. Pull the cable out of the computer and wait 10 seconds.",
    "     2. Plug it in another way: through a USB 2 hub or a USB-A port or adapter if you have one (here a hub is fine),",
    "        else another port of the computer. Try another data cable too.",
    "     3. Wait 10 seconds, then answer y to look again.",
    "",
)
FASTBOOT_DRIVER = (          # Windows only: its own Zadig step is for EDL mode, and the fastboot tool wants Google's driver
    "  Windows often needs Google's USB driver for this one step. Leave the tablet plugged in as it is, then:",
    "",
    "     1. Download 'Google USB Driver' from https://developer.android.com/studio/run/win-usb and unpack the zip.",
    "     2. Right-click the Start button > Device Manager. Find the tablet: 'Android' or 'Fastboot', often with a",
    "        yellow mark, or 'Android Bootloader Interface' if the driver is already in. Pick nothing else.",
    "     3. Right-click it > Update driver > Browse my computer > Let me pick from a list > Show All Devices > Have",
    "        Disk, and choose android_winusb.inf in the unpacked folder.",
    "     4. Pick 'Android Bootloader Interface' and accept Windows' warning. Then answer y to look again.",
    "",
)
REHEARSAL = (
    "  The unlock needs this computer to see the tablet in fastboot mode, so that is tried now, before anything is backed",
    "  up or written. The tablet restarts into fastboot mode (its screen may stay blank or stand still), and then back",
    "  into Android. Leave its buttons and the cable alone.",
    "",
)
FASTBOOT_LEAVE = ("Nothing was changed on the tablet. If its screen stays blank or stands still, hold its POWER button about 20 "
                  "seconds: it then starts as before")
UNLOCK_ADB_HINT = ("if the tablet has started and nothing happens here, turn on its USB debug mode (Apps, the menu with three "
                   "lines, App Management) and keep the cable in")


SWITCH_STEPS = (
    "  OEM unlocking is off on this tablet, and its bootloader refuses to unlock while it is. This installer opens the",
    "  page with that switch on the tablet for you. Turning it on is yours to do:",
    "",
    "     1. The tablet must be awake and past its lock screen, with the cable in. It shows an 'About' page for a",
    "        moment, then 'Developer options'.",
    "     2. Scroll down a little to 'OEM unlocking'. It is above the heading 'Debugging'. Turn it on. If the tablet has",
    "        a screen lock, it asks for that first; then tap Enable. Leave the switch at the top of the page on, and do",
    "        not touch 'USB debugging'.",
    "     3. Leave the cable in. This screen sees the switch and goes on by itself.",
    "",
    "  If the page is gone from the tablet: pull the cable out, wait 30 seconds, plug it in, and it opens again.",
    "  If the switch is gray or not there: press Ctrl+C to go back, and tell us with 'Send a note'.",
    "",
)
SWITCH_TAPS = ("Developer options are off on this tablet, and turning them on is yours to do. On the 'About' page it shows, scroll to "
               "the bottom and tap 'Build number' 7 times, until it says 'You are now a developer!'. If the tablet has a screen "
               "lock, it asks for that. The next page then opens by itself")
SWITCH_ASLEEP = ("the page has not opened yet: wake the tablet, unlock its screen, and leave the 'About' page open")
SWITCH_LEFT = ("Nothing was backed up or written. If you turned OEM unlocking on, turn it off again: Android's own protection against "
               "theft does not work while it is on. Developer options may still be on: the switch at the top of that page turns "
               "them off, and USB debugging with them")
SWITCH_OFF = ("OEM unlocking is off on this tablet, and its bootloader refuses to unlock while it is. Nothing was backed up or written. Let the "
              "tablet start, turn on its USB debug mode (Apps, the menu with three lines, App Management), allow this computer, "
              "and choose Unlock again WITHOUT putting the tablet into EDL mode yourself: this installer then opens the page "
              "with the OEM unlocking switch on the tablet and waits for it")


def board_serial(unit: str) -> str:
    """The serial number a Go 7 shows in Android and in fastboot, from its EDL unit ("maker:serial" of its storage chip):
    the chip's serial in lowercase hex. One function of the stock 4.3.1 bootloader makes it for Android's
    androidboot.serialno, fastboot's USB serial and `getvar serialno` (read in its code 2026-12-22), and a real Go 7's adb
    serial is exactly this. "" when the unit does not say."""
    m = re.fullmatch(r"[^:]*:(\d+)", unit or "")
    return f"{int(m.group(1)):x}" if m else ""


def swapped_words(job: str) -> str:
    """For the owner when sent_mismatch says so. Two things give it and the installer cannot tell them apart: a second
    tablet, or ONE tablet whose Android serial number is not the one its storage chip gives (checked for the stock 4.3.1
    bootloader only; the modified bootloader Unlock writes was never read). So it never says a second tablet is there,
    and it names the way on: the tablet waits in EDL mode, and a tablet found waiting there was not sent by this run."""
    return ("the tablet in EDL mode has a storage serial number that does not fit the Android serial number of the tablet "
            "that was sent there. Either another tablet is connected, or this tablet shows another serial number in Android "
            "(a modified bootloader can do that). Nothing was changed and it was not restarted: it waits in EDL mode. Make "
            f"sure the Go 7 you mean is the ONLY device plugged into this computer, then choose {job} again: a tablet "
            "already waiting in EDL mode is used as it is. To start the waiting tablet instead, hold its POWER button "
            "about 20 seconds")


SWAPPED_NOT_PARKED = ("That tablet did not confirm going back to wait in EDL mode. Hold its POWER button about 20 seconds to "
                      "start it; nothing was written to it.")


def sent_mismatch(edl, unit) -> bool:
    """True when this EDL connection was reached by sending a specific tablet over from Android (adb reboot edl) and the
    tablet now in EDL mode is a DIFFERENT one: its storage serial does not give the adb serial that was sent. A "" sent
    serial (the tablet entered EDL by the cable, or none was sent) is never a mismatch. Install and Back up open whatever
    is in EDL mode, so they must check this; Unlock makes the same check (review round 5, findings 1 and 2)."""
    sent = getattr(edl, "sent_serial", "")
    return bool(sent) and sent != board_serial(unit)


class Unlock:
    """Menu "Unlock the bootloader" (installer 3.23): the advanced, device-erasing step for a Go 7 that ships LOCKED and
    will not take `fastboot flashing unlock` on its stock bootloader. It follows xevxx's method (bookedos.UNLOCK_ABL_*):
    back up the whole tablet over EDL, write a pinned, checksum-verified modified abl to both slots, reboot, unlock over
    fastboot and erase userdata, then offer to put the original abl back from the backup. Nothing is written until the
    owner types UNLOCK and the modified bootloader has matched its checksum.

    It goes through the installer's existing guards, the same way Install and Restore do. On the EDL connection the unit
    is confirmed; an outstanding "partly written" mark, or a backups folder that cannot be read, stops it and the tablet
    is held in EDL (never restarted), also when the run is stopped before that look has ended; the partition table must be
    a Go 7's, exactly as the kit's signed profile has it; a recovery command waiting in misc stops it before any write; its
    own writes are marked unfinished, and that mark stays until the tablet is whole again. No other device may be visible
    to adb or fastboot when the writing starts, so what comes up afterwards is this tablet; it must be a Go 7, and its
    serial must be the one its storage chip gives (`board_serial`, known before anything is written), or the owner is asked.
    Fastboot must show that serial or the one it had in Android. Both documented unlock flags must read true before userdata is erased, and
    a restart is only ever reported as asked for. The optional restore verifies the backup's files, reopens the SAME unit,
    confirms the whole live partition table equals the backup's and that no recovery command waits, and writes the original
    abl back at the backed-up offsets. If anything after the write leaves the tablet
    unbootable, the whole-tablet EDL backup this step made is the way back (Restore), and the unfinished mark keeps other
    jobs from restarting it.

    No release gate was run on a real locked device (the owner has none); the owner's instruction is to ship it with the
    at-your-own-risk warning. The fastboot phase cannot run in the simulator, so the tests drive injected adb and
    fastboot runners (each returning (ok, output)) and prove the checksum gate, the typed-confirm gate, the unit,
    single-device and Go-7 guards, honest outcome reporting, the marker lifecycle and the capture-based restore."""

    ADB_WAIT = 300
    FASTBOOT_WAIT = 90      # for one look: a Go 7 was there after 9 seconds (2026-12-27)
    FASTBOOT_LOOKS = 6      # with another port, hub or cable in between
    EDL_RETURN_WAIT = 600   # for a tablet this run just sent from adb back into EDL mode (the general wait is 30 minutes)

    def __init__(self, env, ui, edl, image_dir, backups_root, site, loader_sha, vid, pid, tool,
                 session_factory=None, adb_runner=None, fastboot_runner=None, fetch=None, sleep=time.sleep, keys=None,
                 maintainer_keys=None):
        self.env, self.ui, self.edl = env, ui, edl
        self.image_dir, self.backups_root = Path(image_dir), Path(backups_root)
        self.keys, self.maintainer_keys = keys or {}, maintainer_keys or {}
        self.site, self.loader_sha, self.vid, self.pid, self.tool = site, loader_sha, vid, pid, tool
        self.adb_runner, self.fastboot_runner, self.fetch, self.sleep = adb_runner, fastboot_runner, fetch, sleep
        self.inst = Install(env, ui, edl, image_dir, backups_root, {}, site, loader_sha, vid, pid, tool,
                            session_factory=session_factory)
        self.done = []          # reason keys reached, for the log and the closing message
        self.backup = None      # the whole-tablet backup folder, once made
        self.unit = ""          # the Go 7's EDL unit, held so the restore reopens the same tablet
        self.wrote = False      # a bootloader write is in flight: a failure now leaves the tablet in EDL
        self.held = False       # it is not known the tablet is whole (outstanding mark, or the folder could not be read)
        self.swapped = False    # not the tablet Android was told to switch: held in EDL, untouched
        self.misc_unsure = False  # misc read two ways, or not at all, right before the write: no restart on that doubt
        self.saw_command = False  # a recovery command was read waiting in misc this run
        self.marked = False     # the backup's unfinished mark is in place (cleared only when the tablet is bootable again)
        self.wiped_ok = False   # the unlock was confirmed and userdata erased
        self.restore_failed = False   # the original bootloader's writing began and is not finished
        self.cleared = False    # the look for this unit's unfinished mark ended with none (as in Install): until then the
        #                         tablet is never restarted, whatever stops the run and wherever
        self.in_android = False  # the last look for fastboot mode ended because the tablet was back in Android
        self.serials = set()    # what this Go 7 may be called: by its storage chip (known in EDL), and by Android once started
        self.switch_page = ""   # the settings page this run opened on the tablet: "", "about", "developer"; "on" when done
        self.switch_taps = False  # the owner was asked to tap Build number, because Developer options stayed off
        self.switch_opens = 0   # how often the pages were opened (again after the cable was out, 4 times at most)
        self.switch_since = 0.0 # when the About page was last opened
        self.switch_slow = False  # the owner was told to wake the tablet, because the next page stayed closed
        self.backup_bad = False # the backup was found unusable: no message may promise a Restore from it
        self.rehearsed = False  # fastboot mode was tried before the first write (seen, or the owner goes on without it)
        self.rehearsing = False # that try is on: nothing is written yet, and the words say so

    # ---- adb / fastboot. The runners return (ok, output); the real ones read the exit code (injected in tests). ----
    def _adb(self, *args, timeout=60):
        if self.adb_runner is not None:
            return self.adb_runner(list(args))
        p = self.env.adb() or self.env.fetch_adb()
        if not p:
            return (False, "")
        try:
            r = subprocess.run([str(p)] + list(args), capture_output=True, text=True, timeout=timeout)
        except (OSError, subprocess.TimeoutExpired):
            return (False, "")
        return (r.returncode == 0, (r.stdout + r.stderr).replace("\r", ""))

    def _fastboot(self, *args, timeout=120):
        if self.fastboot_runner is not None:
            return self.fastboot_runner(list(args))
        p = self.env.fastboot()
        if p is None:
            return (False, "")
        try:
            r = subprocess.run([str(p)] + list(args), capture_output=True, text=True, timeout=timeout)
        except (OSError, subprocess.TimeoutExpired):
            return (False, "")
        return (r.returncode == 0, (r.stdout + r.stderr).replace("\r", ""))

    def _one_device(self, lister, label):
        """The single device's serial, or "" when none yet, or raise Stop when more than one is present (a destructive
        command must never land on the wrong device). `lister` returns (ready serials, total entries seen)."""
        ready, total = lister()
        if total > 1 or (ready and total > len(ready)):
            raise Stop(f"more than one device is connected in {label} mode, so none was touched; unplug every device "
                       "except the Go 7")
        return ready[0] if len(ready) == 1 else ""

    def _adb_list(self):
        ok, out = self._adb("devices")
        if not ok:
            return [], 0
        lines = [l for l in out.splitlines()[1:] if l.strip() and not l.startswith("*")]
        return [l.split("\t")[0] for l in lines if l.endswith("\tdevice")], len(lines)

    def _fastboot_list(self):
        ok, out = self._fastboot("devices")
        if not ok:
            return [], 0
        lines = [l for l in out.splitlines() if l.strip()]
        return [l.split("\t")[0] for l in lines if l.split("\t")[-1].strip() == "fastboot"], len(lines)

    def _nothing_else_connected(self):
        """While the Go 7 is in EDL mode neither adb nor fastboot can see it, so whatever they list now is some other
        device. Asked before the first write: with nothing else there, the device that comes up afterwards is this one."""
        for run, args, skip, label in ((self._adb, ("devices",), 1, "adb"), (self._fastboot, ("devices",), 0, "fastboot")):
            ok, out = run(*args)
            if not ok:
                raise Stop(f"{label} could not list the connected devices; nothing was changed")
            if [l for l in out.splitlines()[skip:] if l.strip() and not l.startswith("*")]:
                raise Stop(f"another device is connected to this computer ({label} lists it). Unplug every phone and tablet "
                           "except the Go 7, close Android emulators, and run Unlock again; nothing was changed")

    def _wait_adb_serial(self):
        self.ui.info(UNLOCK_ADB_HINT)
        end = time.time() + self.ADB_WAIT
        warned = False
        while time.time() < end:
            serial = self._one_device(self._adb_list, "adb")
            if serial:
                return serial
            if not warned and self._adb_list()[1]:
                self.ui.info("the tablet is asking to allow this computer: tap Allow (and 'Always allow') on the tablet")
                warned = True
            self.sleep(3)
        return ""

    def _reach_fastboot(self, serial):
        """The tablet's serial in fastboot mode, or "". When a look ends without it, the owner can plug it in another way
        and look again: until 3.24 one silent look of 3 minutes ended the run, and the way on was a full Restore (a user's
        Go 7 straight on a Mac's USB 3 port, 2026-12-28; the one Go 7 that was seen went through a USB 2 hub). A tablet that
        started Android instead is sent to fastboot mode again. Only looking and that restart happen here."""
        ui = self.ui
        for left in range(self.FASTBOOT_LOOKS - 1, -1, -1):
            fb = self._wait_fastboot_serial(serial)
            if fb:
                return fb
            self._log_usb("no fastboot")
            if not left or getattr(ui, "eof", False):
                break
            if self.in_android:
                ui.warn("the tablet started Android instead of fastboot mode")
                if not ui.yes("Send it to fastboot mode again?", default="y"):
                    break
                self._adb("-s", serial, "reboot", "bootloader")
            else:
                for line in FASTBOOT_AGAIN + (FASTBOOT_DRIVER if getattr(self.env, "os", "") == "win32" else ()):
                    ui.say(line)
                if not ui.yes("Look for it again? (n = stop; " + ("nothing was changed)" if self.rehearsing else
                              "the tablet then needs a full Restore)"), default="y"):
                    break
            ui.info("waiting for fastboot mode ...")
        return ""

    def _log_usb(self, when):
        """How the tablet is connected, for the log only: seen on USB by the computer is not seen by the fastboot tool."""
        try:
            seen = self.env.usb_probe()
            words = [f"{k} {diag.usb_words(seen[k + '_usb'])}" for k in ("fastboot", "adb", "edl") if seen.get(k + "_usb")]
            self.ui.log(f"USB ({when}): " + ("; ".join(words) or f"no Android device{' (' + str(seen['error']) + ')' if seen.get('error') else ''}"))
        except Exception:  # noqa: BLE001 only a note in the log
            pass

    def _wait_fastboot_serial(self, android=""):
        """The one device in fastboot, and only with a serial that is this tablet's: the one its storage chip gives, or the
        one it had in Android. Any other serial is another device, and it is never unlocked or erased. `android`: its
        serial over adb; in_android then tells that it left USB and came back running Android."""
        began = time.time()
        end = began + self.FASTBOOT_WAIT
        gone = self.in_android = told = False
        while self.serials and time.time() < end:
            ready, total = self._fastboot_list()
            if total > 1:
                raise Stop("more than one device is in fastboot mode; nothing was unlocked or erased. Unplug every device "
                           "except the Go 7")
            if len(ready) == 1:
                if ready[0] in self.serials:
                    return ready[0]
                if "permission" in ready[0].lower():     # Linux lists a device it may not open as "no permissions; see ..."
                    raise Stop("a device is in fastboot mode, but this computer is not allowed to use it (USB permission, "
                               "Linux); nothing was unlocked or erased. Allow it, or start the installer with sudo, next time")
                raise Stop("the device in fastboot mode does not have this tablet's serial number, so it is not taken for "
                           "the Go 7; nothing was unlocked or erased")
            if android:
                here = android in self._adb_list()[0]
                gone = gone or not here
                if gone and not here and not told and self._adb("devices")[1].rstrip().endswith("\tunauthorized"):       # back in Android, and it asks about this computer again
                    told = True
                    self.ui.info("the tablet is asking to allow this computer: tap Allow (and 'Always allow') on the tablet")
                if here and (gone or time.time() - began > 30):      # right after the command adb may still list it
                    self.in_android = True
                    return ""
            self.sleep(3)
        return ""

    def _model(self, serial):
        """The brand and model in the tablet's vendor part, letters and digits only; "" for a query that failed."""
        def prop(name):
            ok, out = self._adb("-s", serial, "shell", "getprop", name)
            return "".join(c for c in out.lower() if c.isalnum()) if ok else ""
        return prop("ro.product.vendor.brand"), prop("ro.product.vendor.model")

    def _is_go7(self, serial):
        """A Boox Go 7, by the brand and model in its vendor part (Boox's own, kept under BookedOS too): exactly "Onyx" and
        "Go7", as the firmware has them. Another Boox model is not one, and a query that failed is no identity."""
        return self._model(serial) == ("onyx", "go7")

    def _switch_on(self, serial):
        """May this tablet leave Android for EDL mode? Not while its OEM unlocking switch is off: the bootloader, the
        modified one too, reads the switch and refuses `flashing unlock` (a user's Go 7, 2026-12-27: whole backup, both
        slots written, then "Flashing Unlock is not allowed"). Android tells the switch in sys.oem_unlock_allowed. While
        it is "0" on a locked tablet this opens the pages for it and answers False; Edl.wait asks again until it is on.
        The owner flips the switch and answers Android's own questions: nothing here sets it, taps it or writes its byte.
        A tablet that never tells goes on: the byte itself is read in EDL mode before anything is written
        (`_switch_byte`), and that decides. But once the owner is on the page only a clear "on" goes on: one failed
        answer must not restart the tablet under their hands (review 2026-12-27)."""
        def prop(name):
            ok, out = self._adb("-s", serial, "shell", "getprop", name)
            return out.strip() if ok else ""
        allowed, asked = prop("sys.oem_unlock_allowed"), self.switch_page in ("about", "developer")
        if allowed == "1" or prop("ro.boot.flash.locked") == "0":
            if asked:
                self.ui.ok("OEM unlocking is on" if allowed == "1" else "the bootloader is unlocked")
                self.switch_page = "on"
            self.ui.log(f"OEM unlocking switch, as Android tells it: {allowed or 'not told'}")
            return True
        if allowed != "0":
            if asked or prop("sys.boot_completed") != "1":     # a call that failed, or Android is still starting: ask again
                return False
            self.ui.log("OEM unlocking switch, as Android tells it: not told")
            return True
        gone, self.edl.android_gone = getattr(self.edl, "android_gone", False), False
        if not asked:
            brand, model = self._model(serial)
            if not brand or not model:
                return False
            if (brand, model) != ("onyx", "go7"):
                raise Stop("this is not a Boox Go 7; nothing was changed")
            self.ui.head("Turn on OEM unlocking")
            for line in SWITCH_STEPS:
                self.ui.say(line)
        if not asked or (gone and self.switch_opens < 4):      # the first look, or the cable was out: from the first page
            self.switch_page = "about"
            self.switch_opens += 1
            self.switch_since = time.time()
            self._developer_options(serial)
            self._open_page(serial, "android.settings.DEVICE_INFO_SETTINGS")
        elif self.switch_page == "about":
            ok, dev = self._adb("-s", serial, "shell", "settings", "get", "global", "development_settings_enabled")
            page = "android.settings.APPLICATION_DEVELOPMENT_SETTINGS"
            if ok and dev.strip() == "1":
                # A disabled activity until a settings page has been open with them on: that is why About comes first.
                if "DisabledActivity" not in self._adb("-s", serial, "shell", "cmd", "package", "resolve-activity", "--brief", "-a", page)[1] \
                        and self._open_page(serial, page):
                    self.switch_page = "developer"
                    self.ui.info("the tablet shows Developer options: turn on 'OEM unlocking' and tap Enable")
                elif not self.switch_slow and time.time() - self.switch_since > 15:
                    self.switch_slow = True
                    self.ui.info(SWITCH_ASLEEP)
            elif ok:
                self._ask_taps()
        return False

    def _before_edl(self, serial):
        """Edl.before_switch for Unlock: the switch first, then fastboot mode is tried once. False keeps the tablet in
        Android; after the try it comes back there and the next look sends it on."""
        if marked_in_android(self.backups_root, serial):
            return True                      # perhaps partly written: EDL mode, where that is told and Restore is named
        if not self._switch_on(serial):
            return False
        if self.rehearsed or self._adb("-s", serial, "shell", "getprop", "ro.boot.flash.locked")[1].strip() == "0":
            return True                      # tried, or there is nothing to unlock
        brand, model = self._model(serial)
        if not brand or not model:
            return False
        if (brand, model) != ("onyx", "go7"):
            raise Stop("this is not a Boox Go 7; nothing was changed")
        self._rehearse(serial)
        return False

    def _rehearse(self, serial):
        """The way into fastboot mode and back, before a single byte is written. Whether a computer sees the tablet there
        could not be known until after both bootloader slots were written, and one that never did ended in a full Restore
        (a user's Go 7 on a Mac, 2026-12-28; Windows needs a driver). Only looks and restarts: no unlock, no erase. Not
        known: whether the stock bootloader of every Go 7 takes `reboot bootloader`, so the owner may go on without it."""
        ui = self.ui
        ui.head("Try fastboot mode")
        for line in REHEARSAL:
            ui.say(line)
        self.serials, self.rehearsing = {serial}, True
        try:
            if not self._adb("-s", serial, "reboot", "bootloader")[0]:
                ui.warn("the tablet did not confirm the command to enter fastboot mode; it may still have done so")
            ui.info("waiting for fastboot mode ...")
            fb = self._reach_fastboot(serial)
            if fb:
                for args in (("oem", "device-info"), ("flashing", "get_unlock_ability")):       # they only read
                    ui.log(f"fastboot {' '.join(args)} (before): " + " ".join(self._fastboot("-s", fb, *args)[1].split())[:300])
                ui.ok("this computer sees the tablet in fastboot mode")
                asked = self._fb_reboot(fb)
                if "no_restart" in self.done:
                    self.done.remove("no_restart")       # that word is for the end of a run
                    ui.info(asked)
                else:
                    ui.info(asked + " It starts Android now; if it asks, allow this computer again.")
            elif getattr(ui, "eof", False) or not ui.yes(
                    "This computer never saw the tablet in fastboot mode. Go on anyway? If it is not seen after the bootloader "
                    "was written either, the tablet needs a full Restore", default="n"):
                raise Stop("this computer does not see the tablet in fastboot mode, so the unlock was not started")
            else:
                ui.info("Going on without that proof. If the tablet is not in Android now, hold its POWER button about 20 seconds")
        except BaseException:                # a stop of any kind: another device there, no USB permission, Ctrl+C
            self._tell_safe(FASTBOOT_LEAVE, bad=False)
            raise
        finally:
            self.rehearsing, self.serials = False, set()
        self.rehearsed = True
        self.edl.held_for = "waiting for the device to start Android again ..."

    def _developer_options(self, serial):
        """Developer options on for the owner, but only on a tablet without a screen lock: with one, Android asks for the
        PIN at the 7th tap on Build number, and that question is the owner's to answer (review 2026-12-27). Without one
        this is all the 7 taps do. Not known counts as a lock. What the lock report says is never logged."""
        ok, dev = self._adb("-s", serial, "shell", "settings", "get", "global", "development_settings_enabled")
        if not ok or dev.strip() == "1":
            return
        ok, out = self._adb("-s", serial, "shell", "dumpsys", "lock_settings")
        locks = re.findall(r"(?mi)^\s*CredentialType:\s*(\S+)\s*$", out) if ok else []
        if locks and all(x.lower() == "none" for x in locks):
            self._adb("-s", serial, "shell", "settings", "put", "global", "development_settings_enabled", "1")
        else:
            self._ask_taps()

    def _ask_taps(self):
        if not self.switch_taps:
            self.switch_taps = True
            self.ui.info(SWITCH_TAPS)

    def _open_page(self, serial, action):
        ok, out = self._adb("-s", serial, "shell", "am", "start", "-a", action)
        ok = ok and "error" not in out.lower()       # am answers 0 also when it opened nothing
        self.ui.log(f"opened {action} on the tablet: {'ok' if ok else 'FAILED'} {' '.join(out.split())[:200]}")
        return ok

    def _switch_byte(self, s, gpt):
        """The OEM unlocking switch as the bootloader reads it: the lowest bit of the last byte of `frp` (read in the
        modified bootloader's code, and what Boox's Android 13 writes when the switch is flipped, both 2026-12-27; 1 in
        every whole-tablet backup of an unlocked Go 7 kept here, 0 on one taken while it was off)."""
        e = gpt["by_name"].get("frp")
        if not e:
            raise Stop("this tablet's partition table has no frp; nothing was changed")
        last = s.read(e["offset"] + e["size"] - 512, 512)[-1]
        self.ui.log(f"OEM unlocking switch, as the bootloader reads it: {last}")
        return bool(last & 1)

    def _fb_confirm(self, fb):
        """fastboot says BOTH documented locks are open: each flag exactly once, and true. A call that failed, a flag
        that is missing, repeated or anything else is not a confirmed unlock, and userdata is not erased on it."""
        ok, info = self._fastboot("-s", fb, "oem", "device-info")
        self.ui.log("fastboot device-info:\n" + info)
        said = {"": [], "critical ": []}
        for line in info.lower().splitlines():
            m = re.fullmatch(r"\s*(?:\(bootloader\))?\s*device (critical )?unlocked:\s*(.*?)\s*", line)
            if m:
                said[m.group(1) or ""].append(m.group(2))
        return ok and all(v == ["true"] for v in said.values())

    def _fb_reboot(self, fb):
        """Ask for a restart, and the words for what is known of it: that it was asked for, never that it happened. A
        command that failed may still have been taken (the tablet leaves USB as it restarts)."""
        if self._fastboot("-s", fb, "reboot")[0]:
            return "The tablet was sent the restart command."
        self.done.append("no_restart")
        return ("The tablet did not confirm the restart command: if it does not start by itself, hold its POWER button about "
                "20 seconds.")

    def _preflight_tools(self):
        """adb and fastboot are both present AND actually run before a single byte is written, so a computer with a
        stale, non-executable or dependency-broken tool cannot flash the bootloader and then fail to finish the unlock."""
        import bookedos
        if self.adb_runner is None and (self.env.adb() or self.env.fetch_adb()) is None:
            raise bookedos.Abort("adb is needed to unlock the tablet and is not available; nothing was changed")
        if self.fastboot_runner is None and self.env.fastboot() is None:
            raise bookedos.Abort("fastboot is needed to unlock the tablet and is not available; nothing was changed")
        if not self._adb("version")[0]:
            raise bookedos.Abort("adb is present but could not run; nothing was changed")
        if not self._fastboot("--version")[0]:
            raise bookedos.Abort("fastboot is present but could not run (it may lack permission or a dependency); "
                                 "nothing was changed")

    def _tell_safe(self, msg, bad=True):
        """Say one line even if the screen's own logging is what failed: the backup recovery pointer must reach the
        owner on a plain path (stderr) when the UI raises."""
        try:
            (self.ui.bad if bad else self.ui.info)(msg)
        except Exception:  # noqa: BLE001
            try:
                print("[installer] " + msg, file=sys.stderr)
            except Exception:  # noqa: BLE001
                pass

    # ---- the job ----
    def run(self):
        import bookedos
        try:
            self._run()
        except bookedos.Abort as e:          # a clean stop before or without writing
            self._tell_safe(str(e))
        except KeyboardInterrupt:
            self._tell_safe("stopped in the middle of writing the bootloader" if self.wrote else "stopped")
        except (Stop, sessmod.SessionLost, sessmod.SessionError) as e:
            self._tell_safe(str(e) or type(e).__name__)
            try:
                note_loss(self.ui, self.env, self.inst.s, getattr(self, "opened", None), e)
            except Exception:  # noqa: BLE001
                pass
        except Exception as e:  # noqa: BLE001 whatever went wrong, the tablet is not left in a running loader
            try:
                explain(self.ui, e)
                note_loss(self.ui, self.env, self.inst.s, getattr(self, "opened", None), e)
            except Exception:  # noqa: BLE001
                self._tell_safe(f"unlock stopped: {e}")
        finally:
            try:
                self._close_session()
            except Exception as e:  # noqa: BLE001
                self._tell_safe(f"the connection did not close cleanly ({e})")
            finally:
                self._wrapup()               # whatever happened while closing, the owner is told the way back
        return "unlocked" if (self.wiped_ok and not self.restore_failed) else ""

    def _close_session(self):
        if self.inst.s is None:
            return
        if self.wrote or self.held or not self.cleared:    # must not start: partly written, or not known to be whole
            if not hold(self.inst):
                self._tell_safe("the tablet was not restarted and may still be in flashing mode. Do not start it: put it "
                                "back into EDL mode with the cable before the next step")
            elif not self.wrote and not self.swapped:    # the swapped tablet's own words already say where it waits
                self._tell_safe("The tablet was NOT restarted: it is not known whether it is partly written. Start again.")
            return
        s, self.inst.s = self.inst.s, None
        waiting = False if s.lost else command_waiting(s, HARMLESS)
        if waiting is False and self.saw_command:
            waiting = True                   # seen earlier this run: one later read that says otherwise does not undo it
        if waiting is False and self.misc_unsure:
            waiting = None                   # misc read two ways earlier this run: a command cannot be ruled out
        if waiting is not False:             # a recovery command would run at a normal restart: do not restart
            if "flashed" in self.done:
                self._tell_safe("The tablet was NOT restarted: a command for its recovery system is waiting (a factory reset, "
                                "for example), or that could not be ruled out, and it runs at the next start. To start the "
                                "tablet anyway, hold its POWER button about 20 seconds.")
            else:
                try:
                    not_restarted(self.ui, waiting)
                except Exception:  # noqa: BLE001
                    self._tell_safe("the tablet was not restarted; hold its POWER button about 20 seconds to start it", bad=False)
            s.close()
        elif s.lost or not s.reset():
            s.close()
            self._tell_safe("If the tablet does not restart by itself, hold its POWER button about 20 seconds.", bad=False)

    def _run(self):
        import bookedos
        ui = self.ui
        ui.head("Unlock the bootloader (advanced)")
        for line in UNLOCK_INTRO:
            ui.say(line)
        # The modified bootloader is checked BEFORE the tablet is touched: a missing or wrong image strands nothing.
        img = bookedos.resolve_unlock_abl(ui, self.image_dir, fetch=self.fetch)
        self._preflight_tools()
        if not ui.confirm_word("UNLOCK", "erase this tablet and try to unlock its bootloader"):
            ui.info("nothing was changed")
            return

        # Phase 1 (EDL): confirm the unit, refuse a partly-written tablet or a waiting command, back up, then write.
        self.edl.before_switch = self._before_edl    # in Android first: the OEM unlocking switch, then the fastboot try
        try:
            connected = self.edl.wait()
        except BaseException:                        # Ctrl+C, or the fastboot try ended it
            if self.switch_page:
                self._tell_safe(SWITCH_LEFT, bad=False)
            raise
        finally:
            self.edl.before_switch, self.edl.held_for = None, ""     # Install, Back up and Restore share this object
        if not connected:
            raise Stop("OEM unlocking was not turned on. " + SWITCH_LEFT if self.switch_page in ("about", "developer")
                       else "no EDL connection" + (". " + SWITCH_LEFT if self.switch_page else ""))
        self.inst.s = self.inst._open()
        self.opened = time.time()
        s = self.inst.s
        self.unit = s.unit
        ui.ok(f"connected (unit {diag.scrub(s.unit)})")
        try:
            left = outstanding(self.backups_root, s.unit)
        except OSError as e:
            self.held = True                 # cannot tell if whole: hold in EDL, never restart
            raise Stop(f"the backups folder {self.backups_root} could not be read ({e}); it is not known whether this "
                       "tablet is partly written, so it was held in EDL. Start again")
        except BaseException:
            self.held = True                 # a stop or any failure while looking, as in Install
            raise
        if left is not None:
            self.wrote = True                # must not start, whatever happens from here on: hold in EDL
            raise Stop(f"this tablet is partly written (backup {mark_shown(left)}); choose Restore and pick that backup before "
                       "unlocking")
        self.cleared = True                  # only here: the look ended and this unit has no unfinished mark
        if sent_mismatch(self.edl, s.unit):
            self.held = True                 # a different tablet arrived: hold it in EDL, never restart it (round 5,
            #                                  finding 1: with cleared already true, the stop otherwise restarted it)
            self.swapped = True
            raise Stop(swapped_words("Unlock"))
        disk = s.disk
        if not disk:
            raise Stop("the tablet did not report its storage size")
        gpt = gptcheck.read_gpt(s.read, disk)
        # The modified bootloader is for a Go 7 only. The kit's signed profile holds its exact partition table, the one
        # Install checks too: any other device stops here.
        try:
            gptcheck.check_layout(gpt, _profile(self.image_dir, self.keys, self.maintainer_keys, s.unit)["layout"])
        except gptcheck.GptError as e:
            raise Stop(f"this does not look like a Boox Go 7 ({e}); nothing was changed")
        dv = gpt["by_name"].get("devinfo")
        blob = s.read(dv["offset"], 4096) if dv else b""
        ui.log(f"lock state: devinfo starts with {blob[:20].hex()} ({lock_words(blob)})")
        state = devinfo_unlocked(blob)
        if state is None:
            raise Stop("this tablet's bootloader lock state could not be read (devinfo starts with "
                       f"{blob[:16].hex() or 'nothing'}); nothing was changed")
        if state is True:
            self.done.append("already")
            ui.ok("this tablet's bootloader is already unlocked; there is nothing to unlock")
            return                           # _close_session restarts it (or not, if a command waits)
        waiting = command_waiting(s, HARMLESS)
        if waiting is not False:             # True or None: a restart into Android for fastboot could run it
            self.saw_command = True
            raise Stop("a command for the tablet's recovery system is waiting on it (a factory reset, for example), or "
                       "its misc could not be read; nothing was changed. Clear it from the tablet, then run Unlock again")
        if not self._switch_byte(s, gpt):    # before the backup: nothing is worth doing while it is off
            self.done.append("switch_off")
            raise Stop(SWITCH_OFF)
        if not self.rehearsed:               # it came by the EDL cable: Android was never asked
            ui.warn("this computer was not seen to reach the tablet in fastboot mode, because it was already in EDL mode. If it "
                    "cannot, the tablet needs a full Restore afterwards. To have that tried first, stop now (Ctrl+C), let the "
                    "tablet start, and choose Unlock again with USB debug mode on")
        self._nothing_else_connected()       # before the long backup, and again right before the first write
        slots = {}
        for name in bookedos.UNLOCK_ABL_NAMES:
            e = gpt["by_name"].get(name)
            if not e:
                raise Stop(f"this tablet's partition table has no {name}; nothing was changed")
            if e["size"] < len(img):
                raise Stop(f"{name} is smaller than the modified bootloader; nothing was changed")
            slots[name] = (e["offset"], e["size"])
        room_for_backup(ui, s, disk, self.backups_root)
        dest = self.backups_root / time.strftime("%Y-%m-%d_%H%M%S-go7-whole-unlock")
        ui.info("backing up the whole tablet first (the way back if anything goes wrong) ...")
        t0 = time.time()
        takecapture.take(s, dest, disk, self.tool,
                         progress=lambda i, n, left: ui.progress(f"backup: part {i} of {n}, about {left} min left"))
        ui.progress_end()
        self.backup = dest
        ui.ok(f"backup complete and checked: {dest} ({int((time.time() - t0) / 60)} min)")
        try:                                 # the backup is unverified until it reopens: a backup that cannot even be
            cap = capmod.Capture(dest)       # reopened here is never named as the way back (review round 5, finding 7)
            kept = cap.read(dv["offset"], 4096)
        except Exception as e:  # noqa: BLE001
            self.backup_bad = True
            raise Stop(f"the backup just made could not be reopened to check it ({e}); nothing was written")
        if kept != blob:                     # one of the two reads is wrong: neither the lock state nor the backup is sure
            self.backup_bad = True           # first: a failing log must not leave this backup recommended
            ui.log(f"lock state in the backup: devinfo starts with {kept[:20].hex()} ({lock_words(kept)})")
            raise Stop("the bootloader's lock state did not read the same twice (at the start and in the backup); nothing "
                       "was written")
        # After the long backup, look at misc once more right before the first write: a recovery command may have been
        # set since the first look, and the captured misc must match the live one, as Install checks (round 5, finding 5).
        misc_e = gpt["by_name"].get("misc")
        if misc_e:
            try:                             # the backup's side on its own: a backup that cannot be read here is never
                kept_misc = cap.read(misc_e["offset"], misc_e["size"])     # named as the way back (review 2026-12-25)
            except Exception as e:  # noqa: BLE001
                self.backup_bad = True
                raise Stop(f"the backup just made could not be read to check it ({e}); nothing was written")
            if s.read(misc_e["offset"], misc_e["size"]) != kept_misc:
                # one of the two reads is wrong: the backup is not sure, and a command cannot be ruled out on the tablet,
                # so it is not restarted. No command was SEEN, and the closing words do not say one was.
                self.backup_bad = self.misc_unsure = True
                raise Stop("misc did not read the same as in the backup; nothing was written")
            now = command_waiting(s, HARMLESS)
            if now is not False:
                self.saw_command, self.misc_unsure = now is True, now is None
                raise Stop("a command for the tablet's recovery system is now waiting (a factory reset, for example), or "
                           "its misc could not be read; nothing was written. Clear it from the tablet, then run Unlock again")
        self._nothing_else_connected()
        for name, (off, size) in slots.items():
            ui.info(f"writing the modified bootloader to {name} ...")
            if not self.marked:              # the mark goes right before the first byte, after the fallible screen call,
                mark_unfinished(dest, s.unit)  # so a console failure before any write leaves nothing marked (finding 6)
                self.marked = True
            self.wrote = True
            s.program(off, img)
            if s.read(off, len(img)) != img:
                raise Stop(f"{name} did not read back as written; choose Restore and pick {dest.name} to put it back")
            ui.ok(f"{name}: written and read back")
        self.done.append("flashed")
        ui.info("restarting the tablet out of EDL so it can be unlocked over fastboot ...")
        self.inst.s, self.wrote = None, False   # the write is done and read back; the tablet now drives itself
        if not s.reset():
            ui.warn("the tablet did not confirm the restart command: if it does not start by itself, hold its POWER button "
                    "about 20 seconds")

        # Phase 2 (adb): exactly one device, it must be a Go 7, and the reboot command must be accepted.
        ui.info("waiting for the tablet to start so it can be told to enter the bootloader ...")
        serial = self._wait_adb_serial()
        if not serial:
            self.done.append("no_adb")
            raise Stop("the tablet did not come back on USB after the bootloader was written (is USB debug mode on?)")
        if not self._is_go7(serial):
            self.done.append("no_adb")
            raise Stop("the one device on USB is not a Boox Go 7; nothing more was done. Unplug other devices")
        own = board_serial(self.unit)
        if serial != own and not ui.yes("The Go 7 that started does not show the serial number expected of the tablet that was "
                                        "just written. Is it the ONLY device connected, and the same tablet? It will be ERASED",
                                        default="n"):
            self.done.append("no_adb")
            raise Stop("nothing more was done to the Go 7 on USB. Unplug other devices")
        self.serials = {serial, own} - {""}
        self._log_usb("before fastboot")
        okr, _ = self._adb("-s", serial, "reboot", "bootloader")
        if not okr:
            # a lost or refused acknowledgement is not proof the command did nothing: the tablet may leave USB as it
            # enters the bootloader. Say it is unconfirmed and wait for fastboot anyway (review round 5, finding 9).
            ui.warn("the tablet did not confirm the command to enter the bootloader; it may still have done so. Waiting "
                    "for fastboot mode ...")

        # Phase 3 (fastboot): this tablet, by serial; every result checked.
        ui.info("waiting for fastboot mode (the tablet's screen may stay blank) ...")
        fb = self._reach_fastboot(serial)
        if not fb:
            self.done.append("no_fastboot")
            raise Stop("the tablet did not reach fastboot mode" + ("" if okr else " (the command to enter it was not "
                       "confirmed, so whether the tablet tried is not known)")
                       + (": it started Android instead" if self.in_android else ". " + FASTBOOT_UNSEEN))
        ui.info("unlocking over fastboot ...")
        self.ui.log("fastboot get_unlock_ability: " + " ".join(self._fastboot("-s", fb, "flashing", "get_unlock_ability")[1].split())[:200])
        said = ""
        for what in ("unlock", "unlock_critical"):
            # logged, not decisive: it also fails on a lock that is already open. device-info decides, right below.
            ok, out = self._fastboot("-s", fb, "flashing", what)
            ui.log(f"fastboot flashing {what}: {'ok' if ok else 'FAILED'} {out.strip()}")
            said += out.lower()
        if not self._fb_confirm(fb):
            self.done.append("unlock_refused")
            raise Stop("fastboot did not confirm the bootloader unlocked (both the ordinary and the critical lock) after "
                       f"the unlock command, so this installer did not erase personal data. Whether the locks opened, and "
                       f"whether the tablet erased itself with them, is not known. {self._fb_reboot(fb)}"
                       + (" The bootloader answered that unlocking is not allowed, which is its answer while OEM unlocking is "
                          "off, though the switch was on when this run began: after the Restore, look at it again."
                          if "unlock is not allowed" in said else ""))
        self.done.append("unlocked")
        ui.ok("fastboot reports the bootloader unlocked")
        ui.info("erasing personal data (the unlock requires it) ...")
        # Unlocked and wiped, the tablet is whole, with the modified bootloader too: its unfinished mark goes at once, and
        # goes however the rest ends (a stop, a failing screen, a refusal, another tablet, a lost connection), unless
        # writing the original bootloader back BEGAN and did not finish.
        try:
            erased, _ = self._fastboot("-s", fb, "erase", "userdata")
            if not erased:
                raise Stop("the bootloader was unlocked but erasing personal data was not confirmed. " + self._fb_reboot(fb))
            self.wiped_ok = True
            self.done.append("wiped")
            self._clear_mark()
            ui.ok(f"unlock complete. {self._fb_reboot(fb)} If its screen stays blank, hold its POWER button about 20 seconds")

            # Phase 4 (optional): put the original bootloader back from the verified backup, same tablet only.
            ui.info("Next you can put the original bootloader back. Erasing the tablet normally turns USB debug mode off, so for "
                    "this: let the tablet start, go through its first setup, turn USB debug mode on again (Apps, the menu "
                    "with three lines, App Management) and allow this computer. Answer y only when that is done, or n to "
                    "leave the modified bootloader in place.")
            if ui.yes("Put the original bootloader back now from the backup (USB debug mode is on again)?", default="n"):
                self._restore_abl()
        finally:
            if self.wiped_ok and not self.restore_failed:
                self._clear_mark()

    def _clear_mark(self):
        if self.marked and self.backup is not None:
            try:
                txlog.remove(Path(self.backup) / Recover.UNFINISHED)      # one that is not there is fine
                self.marked = False
            except txlog.DurabilityError:    # Windows: the file is gone, only its folder's flush was refused. Until
                self.marked = False          # 2026-12-25 this went past the restart command that follows the clearing
            except OSError as e:
                self.ui.warn(f"could not clear the partly-written mark on {self.backup} ({e}); delete it by hand or "
                             "Install and Back up will ask for a Restore")

    def _restore_abl(self):
        """True when the original bootloader is back and read back. False when nothing was written for it."""
        import bookedos
        ui = self.ui
        stays = "The original bootloader was not put back; the tablet stays unlocked with the modified one."
        if self.backup is None:
            return False
        ui.info("checking the backup's files before restoring the bootloader ...")
        try:
            cap = capmod.Capture(self.backup)
            m = cap.m
            if (m.get("capture") or {}).get("coherence") != 2 or (m.get("device_id") or {}).get("emmc", "") != self.unit:
                raise Stop("it is not a finished backup of this tablet")
            want = {n: (x["offset"], x["size"]) for n, x in m["gpt"].items()}
            takecapture.reopen_check(self.backup, progress=lambda k, n: ui.progress(f"backup file {k} of {n}"))
            data = {n: cap.read(*want[n]) for n in bookedos.UNLOCK_ABL_NAMES}    # both whole partitions, before any write
        except Exception as e:  # noqa: BLE001 whatever is wrong with it, this backup is not written back
            self.backup_bad = True
            ui.progress_end()
            ui.bad(f"the backup {self.backup} cannot be used ({e}). {stays} Do not count on this backup: make a new one.")
            return False
        ui.progress_end()
        ui.info("waiting for the tablet to start so it can be sent back into EDL ...")
        serial = self._wait_adb_serial()
        if not serial:
            ui.warn(f"the tablet did not come back on USB (is USB debug mode on?). {stays}")
            return False
        if serial not in self.serials:
            ui.warn(f"the device on USB does not have this tablet's serial number. {stays}")
            return False
        if not self._adb("-s", serial, "reboot", "edl")[0]:
            # a lost or refused acknowledgement is not proof it did nothing; wait for EDL mode anyway (round 5, finding 9)
            ui.warn("the tablet did not confirm the command to enter EDL mode; it may still have done so.")
        if not self.edl.wait(timeout=self.EDL_RETURN_WAIT, switch=False):    # this tablet was sent: no other is sent after it
            ui.warn(f"the tablet did not return in EDL mode. {stays}")
            return False
        s = self.inst.s = self.inst._open(self.unit)     # the SAME tablet only; a different unit is refused
        self.opened = time.time()
        if s.disk != m["disk_bytes"]:
            self.backup_bad = True                   # Restore refuses it for the same reason
            ui.warn(f"the tablet's storage is not the size the backup says. {stays}")
            return False
        live = {e["name"]: (e["offset"], e["size"]) for e in gptcheck.read_gpt(s.read, m["disk_bytes"])["entries"]}
        if live != want:                             # the whole table, as Restore asks for (and it refuses it too)
            self.backup_bad = True
            ui.warn(f"the tablet's partition table differs from the backup's. {stays}")
            return False
        if command_waiting(s, HARMLESS) is not False:      # set since the unlock: the restart below would run it
            self.saw_command = True
            ui.warn(f"a command for the tablet's recovery system is waiting, or that could not be ruled out. {stays}")
            return False
        self.marked = True                           # first: a stop right after the mark is made still clears it
        mark_unfinished(self.backup, self.unit)      # the unlock's own was cleared after the wipe
        self.restore_failed = True                   # true until every slot is back and read back
        for name in bookedos.UNLOCK_ABL_NAMES:
            self.wrote = True
            s.program(want[name][0], data[name])
            if s.read(want[name][0], len(data[name])) != data[name]:
                raise Stop(f"{name} did not read back as the original")
            ui.ok(f"{name}: original put back and read back")
        self.restore_failed = False
        self.done.append("restored")
        self.inst.s, self.wrote = None, False
        if s.reset():
            ui.ok("the original bootloader is back; the tablet was sent the restart command")
        else:
            self.done.append("no_restart")
            ui.warn("the original bootloader is back, but the tablet did not confirm the restart command: if it does "
                    "not start by itself, hold its POWER button about 20 seconds")
        return True

    @property
    def ready_to_install(self):
        """The bootloader is open and the tablet whole, with no mark left that would send Install to a Restore."""
        return ("already" in self.done or self.wiped_ok) and not (self.restore_failed or self.marked or self.held or self.wrote)

    def _wrapup(self):
        """The last words, each on its own so that a failing screen or log cannot take the way back with it. They say
        the same as the unfinished mark: while it is set only Restore is offered, once it is gone Install is."""
        import bookedos
        if self.done:
            self._tell_safe("what this run did: " + "; ".join(bookedos.UNLOCK_REASONS.get(k, k) for k in self.done), bad=False)
        if self.marked:
            if self.restore_failed:          # the original bootloader's writing began and did not finish: genuinely part way
                self._tell_safe("The original bootloader may be only partly written. Do NOT start the tablet.")
                if self.backup_bad:
                    self._tell_safe(f"The backup {self.backup} cannot be used for a Restore; this tablet may need an EDL recovery cable.")
                elif self.backup:
                    self._tell_safe(f"Choose Restore and pick {self.backup}: it puts the whole tablet back as it was before "
                                    "this run, which also locks the bootloader again.")
                return
            if self.backup_bad:              # nothing is half written then: only the mark could not be removed
                self._tell_safe(f"The backup {self.backup} still says the tablet is partly written, and it cannot be used for a "
                                f"Restore. Delete the file {Recover.UNFINISHED} in it by hand, and make a new backup.")
                return
            if self.wiped_ok:                # unlocked and whole; only a stale mark could not be removed. A Restore now
                #                              would put the original LOCKED bootloader back, undoing the unlock (round 5, finding 8)
                self._tell_safe(f"The tablet is unlocked and complete. A leftover {Recover.UNFINISHED} file in {self.backup} could "
                                "not be removed; delete it by hand so Install and Back up do not offer a Restore. Do NOT choose "
                                "Restore: it would lock the bootloader again and bring the old data back.", bad=False)
                return
            back = (f"Choose Restore and pick {self.backup}: it puts the whole tablet back as it was before this run (the "
                    "original bootloader, its lock and the personal data)")
            if "unlocked" in self.done:      # the locks are open, the erase is not confirmed (review 2026-12-25)
                self._tell_safe("The bootloader was unlocked, but the erase of personal data was not confirmed, so this tablet "
                                "counts as partly written: Install, Back up and Unlock ask for a Restore first. "
                                f"{back}. That LOCKS the bootloader again; run Unlock again after it.")
            elif "flashed" in self.done:     # the modified bootloader is on it, whole otherwise
                self._tell_safe("The modified bootloader is on this tablet and the unlock did not finish, so it counts as "
                                "partly written: Install, Back up and Unlock ask for a Restore first, whether or not the tablet "
                                f"starts. {back}. Then run Unlock again.")
            else:
                self._tell_safe(f"This tablet is partly written. Do not start it. {back}.")
            return
        if self.wiped_ok:
            self._tell_safe("When the tablet has started, run Install to put BookedOS on it.", bad=False)
        if self.backup and not self.backup_bad:
            self._tell_safe(f"The whole-tablet backup is {self.backup}. If the tablet does not start, choose Restore and pick it.",
                            bad=False)

# helpers that live in bookedos.py; imported lazily so this module stays importable on its own in tests
def devinfo_unlocked(blob: bytes):
    import bookedos
    return bookedos.devinfo_unlocked(blob)


def lock_words(blob: bytes) -> str:
    import bookedos
    return bookedos.lock_words(blob)


def locked_help():
    import bookedos
    return bookedos.LOCKED_HELP


SMALLEST = 3 << 30           # no Go 7 backup fits in less (the smallest seen is 3.6 GB); what a device really needs is
                             # measured once it is connected


def storage_ready(backups_root: Path):
    """The backup folder's drive, checked before the tablet is asked for (2026-12-03, a Linux user: the file system and
    the free space were only refused after connecting, "jebaited a handful of times"): a file system the backup can
    rely on, and room for the smallest backup. Until installer 3.9 it wanted 59 GB, for backups of 4 to 8 GB."""
    root = Path(backups_root)
    probe = root
    while not probe.exists() and probe != probe.parent:
        probe = probe.parent
    txlog.require_qualified(probe, "the backup folder")
    test = probe / "bookedos-write-test.tmp"       # the same saving the backup does, before an hour goes into it
    try:
        txlog.publish(test, b"test")
        txlog.flush_existing(test)
        txlog.remove(test)
    except OSError as e:
        if full(e):
            raise
        raise Stop(f"this computer cannot save files reliably in {probe} ({e}). Move this installer folder to another place "
                   "on the computer's own drive, then start again")
    free = free_space(root)
    if free is not None and free < SMALLEST:
        raise no_room(root, SMALLEST, free)


def no_room(root, need, free):
    return NoRoom(f"the backup needs about {-(-need >> 30)} GB free on the drive of {root} (it has {free >> 30} GB). "
                  "Free some space or move this folder to a bigger drive, then start again")


def room_for_backup(ui, s, disk: int, root: Path):
    """Is there room for this tablet's backup? Measured on the tablet itself when the drive cannot hold it uncompressed."""
    free = free_space(root)
    if free is None or free >= disk + (1 << 30):
        return
    ui.info("checking how much space the backup needs ...")
    size = takecapture.estimate(s, disk)
    need = size * 115 // 100 + (1 << 30)
    ui.log(f"backup estimated at {size / 1e9:.1f} GB, {free / 1e9:.1f} GB free")
    if free < need:
        raise no_room(root, need, free)
    ui.ok(f"room for the backup (about {-(-size >> 30)} GB)")


def free_space(path: Path):
    import bookedos
    try:
        return bookedos.free_bytes(path)
    except OSError:
        return None
