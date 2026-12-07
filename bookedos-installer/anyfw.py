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
import time
import traceback
from pathlib import Path

import admit
import assemble
import capture as capmod
import diag
import devprofile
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


def first_start(ui, probe, nonce: bytes, build: str, suffix: str, wait=BOOT_WAIT, sleep=time.sleep, clock=time.time):
    """The three outcomes after the restart. Returns "verified" (the code BookedOS showed proves a healthy start),
    "started" (BookedOS ran but its own health check failed), or "not observed". Never success by default."""
    ui.say("\n  The first start takes a few minutes; the screen shows the start picture meanwhile.")
    ui.info("watching for BookedOS over USB ...")
    t0, up = clock(), False
    try:
        while clock() - t0 < wait:
            seen = probe()
            if seen.get("adb"):
                up = True
                ui.ok(f"BookedOS answers over USB ({int(clock() - t0)} s)")
                break
            if seen.get("dump"):
                ui.bad("the tablet stopped while starting (it shows up in dump mode)")
                return "not observed"
            sleep(3)
    except KeyboardInterrupt:
        ui.say("")
        ui.info("stopped watching USB")
    if not up:
        ui.warn("BookedOS did not show up over USB (USB may simply be off on it)")
    ui.say("\n  The first setup screen on the device shows a check code within about a minute (\"Let's set you up\").")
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
            ui.bad("the code says BookedOS started but its own health check failed")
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


def outstanding(backups_root: Path, unit: str):
    """The backup folder that says this unit is partly written (an install or a restore stopped before it finished), or
    None. While it exists no menu choice may restart the tablet: until 3.14, choosing Install or Back up again on such
    a tablet ended with a normal restart of a system that cannot start."""
    root = Path(backups_root)
    if not unit or not root.is_dir():
        return None
    found = []
    for p in root.iterdir():
        if not (p / Recover.UNFINISHED).exists():
            continue
        try:
            m = json.loads((p / "manifest.json").read_text())
        except (OSError, ValueError):
            continue
        if ((m.get("device_id") or {}).get("emmc") or "") == unit:
            found.append((m.get("created_utc", ""), p))
    return max(found)[1] if found else None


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


def note_loss(ui, env, s, opened, e):
    """Evidence for a connection that went away, in the log only: how long it had been open and what is on the bus now."""
    if not isinstance(e, sessmod.SessionLost):
        return
    try:
        mins = f"{(time.time() - opened) / 60:.0f} min after it opened" if opened else "at an unknown time"
        ui.log(f"connection lost {mins}, after {getattr(s, 'ops', '?')} commands; on USB now: {env.usb_probe()}")
    except Exception:  # noqa: BLE001 evidence only
        pass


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

    def __init__(self, env, ui, edl, image_dir: Path, backups_root: Path, keys: dict, site: Path, loader_sha: str,
                 vid: int, pid: int, tool: str, session_factory=None, confirmed=False, maintainer_keys=None):
        self.env, self.ui, self.edl = env, ui, edl
        self.image_dir, self.backups_root, self.keys = Path(image_dir), Path(backups_root), keys
        self.site, self.loader_sha, self.vid, self.pid, self.tool = site, loader_sha, vid, pid, tool
        self.session_factory = session_factory
        self.confirmed = confirmed
        self.maintainer_keys = maintainer_keys or {}
        self.s = None
        self.wrote = False         # partly written: it must not start
        self.left = None           # the backup folder of an operation that stopped on this unit before this run
        self.opened = None         # when this run's connection opened
        self.done = False          # BookedOS is complete on it
        self.checking = False      # the writes are finished and read back; only the final check is left

    # ------------------------------------------------------------------ the session
    def _count(self):
        seen = self.env.usb_probe()
        return seen.get("edl_count", 1 if seen.get("edl") else 0)

    def _open(self, unit=""):
        if self.session_factory:
            return self.session_factory(unit)
        s = sessmod.Session(self.site, Path(self.env.loader), self.loader_sha, self.vid, self.pid, unit=unit,
                            log=self.ui.log)
        try:
            return s.open(self._count)
        except sessmod.SessionError as e:
            if "did not start" in str(e) or "already running" in str(e):
                raise Stop(f"{e}. Hold the tablet's POWER button about 20 seconds until it restarts, then start again")
            raise Stop(str(e))

    def _end(self, restart: bool):
        if self.s is None:
            return
        if restart and not self.s.lost:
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
            park(self.s)
            self.s = None
            if self.checking:
                ui.bad("BookedOS was written and every write was read back, but the final check did not finish, so the")
                ui.bad("tablet is kept from starting. It counts as partly written until a check passes.")
            ui.bad("The tablet is partly written and cannot start like this. Choose Restore a backup (menu) and pick the")
            ui.bad("backup " + (self.left.name if self.left else "this installer just made") + ": it puts everything back.")
            after_a_lost_connection(ui, self.left.name if self.left else "")
        else:
            ui.info("BookedOS is written and complete" if self.done else "nothing was written to the tablet")
            self._end(restart=True)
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

    def _run(self) -> str:
        ui = self.ui
        man = payload(self.image_dir)
        ui.head(f"Install {man.get('display', 'BookedOS')}")
        storage_ready(self.backups_root)   # before the tablet is asked for, not an hour into it
        ui.say("  1. The tablet is checked: only firmware this installer knows is changed.")
        ui.say("  2. The whole tablet is copied to this computer and read twice: 1 hour 15 minutes to 2 hours 15 minutes. The copy takes")
        ui.say("     4 GB for a nearly empty tablet, up to about 55 GB for a full one.")
        ui.say("  3. BookedOS is written, every write read back, and checked once more before the restart.")
        ui.say("  Your personal data is wiped from the tablet; the backup holds it.")
        ui.say("  Step 3 takes about 25 minutes, all of it 2 to 3 and a half hours. Charge the tablet to 80% or more first, plug")
        ui.say("  the cable straight into this computer and leave it alone, and keep the computer awake.")
        if not self.edl.wait():
            raise Stop("no EDL connection")
        self.s = self._open()
        self.opened = time.time()
        ui.ok(f"connected (unit {diag.scrub(self.s.unit)})")
        left = outstanding(self.backups_root, self.s.unit)
        if left is not None:
            self.wrote, self.left = True, left      # it must not start, whatever happens from here on
            raise Stop(f"this tablet is partly written: an install or a restore stopped before it finished (backup {left.name})")
        prof = _profile(self.image_dir, self.keys, self.maintainer_keys, self.s.unit)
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
        ui.log(f"lock state: devinfo starts with {blob[:20].hex()}")
        if unlocked is None:       # not the same thing as locked: the log must say which (2026-12-03, a user's report)
            raise Stop("this tablet's bootloader lock state could not be read (devinfo starts with "
                       f"{blob[:16].hex() or 'nothing'}); nothing was changed")
        if not unlocked:
            raise Stop("this tablet's bootloader is locked: BookedOS cannot be installed on it")
        ui.ok("bootloader unlocked")

        # admission, zero writes unless all pass
        payload_id = man["payload_id"]
        ui.info("checking the firmware (signatures, slots, update state) ...")
        a = admit.run(self.s.read, disk, prof, payload_id, progress=lambda m: ui.info(m))
        report = self.backups_root.parent / "logs" / f"firmware-identity-{time.strftime('%Y%m%d-%H%M%S')}.json"
        saved = False
        try:
            report.parent.mkdir(parents=True, exist_ok=True)
            report.write_text(json.dumps({"refusals": a.refusals, "facts": a.facts, "suffix": a.suffix,
                                          "identity": a.identity, "components": a.components}, indent=1))
            saved = True
        except OSError:
            pass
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
        nonce = install.new_nonce()
        misc_new = install.compose_misc(self.s.read(misc_e["offset"], misc_e["size"]), nonce, man["build"], suffix)
        protected = {n: h for n, h in a.hashes.items() if n not in WRITTEN + (f"vbmeta{suffix}",)}
        log = txlog.Log(dest / f"install-{time.strftime('%Y%m%d-%H%M%S')}.log")
        txlog.publish(dest / "install-plan.json", json.dumps({"payload": payload_id, "build": man["build"], "suffix": suffix,
                                                               "expected": expected, "nonce": nonce.hex()}, indent=1).encode())
        w = install.Writer(self.s, gpt, plan, log, suffix)
        txlog.publish(dest / Recover.UNFINISHED, Recover.NOTE)      # until the install is verified: Restore is the way back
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
    """Menu "Back up the tablet": the whole tablet through one owned session, read twice (the same capture Install
    takes first), then the restart. Recover puts it back on the same unit, from either slot."""

    def __init__(self, env, ui, edl, backups_root: Path, site: Path, loader_sha: str, vid: int, pid: int, tool: str,
                 session_factory=None):
        self.inst = Install(env, ui, edl, backups_root, backups_root, {}, site, loader_sha, vid, pid, tool,
                            session_factory=session_factory)
        self.ui, self.edl, self.backups_root, self.tool = ui, edl, Path(backups_root), tool

    def run(self):
        ui, inst = self.ui, self.inst
        ui.head("Back up the tablet")
        ui.say("  Every byte of the tablet is copied to this computer and read twice: 1 hour 15 minutes to 2 hours 15 minutes.")
        ui.say("  The copy takes 4 GB for a nearly empty tablet, up to about 55 GB for a full one.")
        try:
            storage_ready(self.backups_root)
        except (Stop, txlog.DurabilityError) as e:
            explain(ui, e)
            return None
        if not self.edl.wait():
            return None
        try:
            inst.s = inst._open()
            ui.ok(f"connected (unit {diag.scrub(inst.s.unit)})")
            left = outstanding(self.backups_root, inst.s.unit)
            if left is not None:
                park(inst.s)
                inst.s = None
                ui.bad(f"this tablet is partly written: an install or a restore stopped before it finished (backup {left.name}).")
                ui.bad("It was not backed up and not restarted. Choose Restore a backup and pick that backup.")
                return None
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
            ui.info("nothing was written to the tablet")
            inst._end(restart=True)
            return None


class Recover:
    """Put a tablet back exactly as a capture this module made: every part of the storage is compared with the capture
    and rewritten where it differs, the partition table (which holds the slot the tablet starts from) last, then the
    restart. Until installer 3.7 only the five partitions Install writes were put back, so a tablet that had taken a
    Boox update or changed slots since its backup stopped at the end, not restarted (2026-12-03)."""

    FIRST = ("super", "metadata", "userdata", "misc")
    UNFINISHED = "restore-unfinished.txt"       # in the backup's folder while the tablet is partly written (by Install or Restore)
    NOTE = b"The tablet is partly written. Choose Restore a backup and pick this one to put everything back.\n"

    def __init__(self, env, ui, edl, folder: Path, site: Path, loader_sha: str, vid: int, pid: int, session_factory=None):
        self.env, self.ui, self.edl, self.folder = env, ui, edl, Path(folder)
        self.site, self.loader_sha, self.vid, self.pid = site, loader_sha, vid, pid
        self.session_factory = session_factory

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
            if s.read(off + pos, k) != data:
                log.add(op=f"{name}@{pos}", phase="intent", length=k, sha256=hashlib.sha256(data).hexdigest())
                if not (self.folder / self.UNFINISHED).exists():
                    txlog.publish(self.folder / self.UNFINISHED, self.NOTE)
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
        ui.say("  two hours. What is on the device now is replaced.")
        if not ui.confirm_word("RESTORE", "write this backup onto the device"):
            ui.info("nothing was written")
            return False
        if not self.edl.wait():
            return False
        self.wrote = (self.folder / self.UNFINISHED).exists()        # an earlier run stopped halfway
        self.at = ""
        inst = Install(self.env, ui, self.edl, self.folder, self.folder, {}, self.site, self.loader_sha, self.vid, self.pid,
                       "", session_factory=self.session_factory)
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
            self.no_pending_command(s, live)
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
        txlog.remove(self.folder / self.UNFINISHED)
        if s.reset():
            ui.ok("restarting the tablet")
        else:
            ui.info("if the tablet does not restart by itself, hold its POWER button about 20 seconds")
        return True

    def no_pending_command(self, s, live: dict):
        """A command for the recovery system that was waiting when the backup was made (a factory reset, say) would run at
        the restart and wipe what was just restored: it is cleared, the rest of misc stays as backed up."""
        import bookedos
        if "misc" not in live:
            return
        off = live["misc"][0]
        was = s.read(off, 4096)
        now = bookedos.clear_bcb(was)
        if now != was:
            # a write like any other: recorded before it is sent, so a stop here leaves a tablet that Restore finishes
            # and that is never restarted with the command still in place
            if not (self.folder / self.UNFINISHED).exists():
                txlog.publish(self.folder / self.UNFINISHED, self.NOTE)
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
            if s.lost or not s.reset():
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


# helpers that live in bookedos.py; imported lazily so this module stays importable on its own in tests
def devinfo_unlocked(blob: bytes):
    import bookedos
    return bookedos.devinfo_unlocked(blob)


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
