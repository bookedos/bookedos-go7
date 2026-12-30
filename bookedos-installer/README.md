# BookedOS installer for the Boox Go 7

One folder that backs up your whole Go 7, puts a backup back, heals the stock firmware's privacy,
or installs BookedOS (Android 17). It runs on macOS, Windows and Linux, from wherever this
folder is.

## What BookedOS is

Android 17 for the Go 7, built on LineageOS, with no Google apps or services in it, tuned for
the e-paper screen: its own display engine (refresh modes, fast pen, typing), and its own apps:
Notes (handwriting, convert to text on the device), Reader, Keyboard, Clock, Calculator (with
currency and units), Files, Weather (with widgets), Blocker (ads and trackers), the Browser, and
System updates. microG, F-Droid and Aurora Store are optional: the setup screens offer them (or Skip), and
they can be added any time from Settings > Apps > App stores & microG.

The system is stored twice on the device (a spare copy), so a failed update can fall back.

## What you need

- A Boox Go 7 (the 7-inch Go 7, second generation).
- A USB cable that carries data (USB-C at the device, USB-C or USB-A at the computer; a charge-only
  cable does not work), with USB debugging turned on on the device: the installer switches it to EDL
  mode by itself. An EDL cable (a USB-C cable with a small button or switch) is only needed when
  the device does not start or USB debugging cannot be turned on.
- Free space on the computer:
  - whole-device backup: 4 GB for a nearly empty device, up to about 55 GB for a full one;
  - system-only backup: about 10 GB;
  - backup with your personal data: 10 GB plus what your data takes, compressed (the installer
    keeps an eye on the space as it goes and stops cleanly if it runs short);
  - Upgrade and Restore: about 14 GB next to this folder while an image is unpacked.
- Keep the folder on the computer's own drive (Desktop or Documents), not on a USB stick:
  sticks formatted FAT cannot hold files over 4 GB.
- Laptops: plugged in, lid open. The installer keeps the computer awake while it works.

Nothing is downloaded and nothing is installed on your computer, with two exceptions it asks
about first: Linux needs a one-line USB rule (your password), and Heal fetches Google's adb tool
once (Google does not allow it to be bundled).

## Start it

Open the start file for your computer. Everything else the installer needs is in the
`installer-files` folder; you never open anything in it.

- **macOS:** double-click `Start on Mac.command`. It brings its own Python. The first time, macOS
  may say it cannot check the file: open System Settings > Privacy & Security, scroll down,
  click "Open Anyway", then double-click it again.
- **Windows:** double-click `Start on Windows.bat`. It brings its own Python (python.org's embeddable
  3.12, in installer-files/payload/python). The first time the device is in EDL mode,
  Windows also needs the WinUSB driver for it, once: the installer opens the bundled Zadig
  (installer-files/payload/runtime/windows, GPL-3.0) with WinUSB chosen; allow it when Windows asks, pick
  "QHSUSB_BULK" or the "Qualcomm HS-USB QDLoader" entry in the list (the installer's screen shows its USB ID), and click Install Driver or
  Replace Driver. If the driver is already there but the
  device cannot be opened, another program is using it: the installer says so and does not
  open Zadig.
- **Linux:** open a terminal in this folder and run `sh start-on-linux.sh`. It uses your Python
  (3.10 or newer, already there on current distributions) and asks once to add the USB rule.

At every start it checks that every file of this folder is complete and that USB works, then
shows the menu.

## The menu

0. **Install BookedOS.** One choice and one typed word (`INSTALL`): a whole-device backup
   (skipped when a checked backup of this device is already here), the backup checked, then Upgrade below,
   unattended.
1. **Back up the device.** Three kinds, none of which changes anything on the device:
   - **The whole device, byte for byte** (the safest): every byte of its storage, the system,
     the firmware, its factory calibration and your personal data. About 15 minutes for a nearly
     empty device, about an hour for a full one; it takes 4 GB on the computer for a nearly empty device, up to about 55 GB for a
     full one. A dropped
     cable costs one part: run the same backup again and it carries on.
   - **The system and your personal data** (apps, settings, notes, books).
   - **The system only**: about 7 minutes.
   Every part is checked byte for byte: the device computes a checksum of its own storage and
   every piece copied must match it (where it cannot, every piece is read twice and both reads
   must agree). Pieces the checksum shows to be empty are not copied over the cable. The stored
   copy is checked once more before the backup is called complete.
2. **Restore a backup.** Puts a backup back onto the device it was taken from: a whole-device
   backup brings back every byte, the device exactly as it was. It checks every file of the
   backup first, compares the device with the backup, writes only what differs, and checks
   each write. Type `RESTORE` when asked. If any part cannot be read to compare, nothing is
   written. A system-only Restore always wipes the personal data and reads the whole wipe back
   (about an hour), so the system it brings back starts like new. Personal data comes back only
   from a backup this installer (3.1 or newer) recorded as taken in one go; an older backup still
   brings the system back. The device is restarted only when it is safe to start.
3. **Heal the stock firmware.** Over USB debugging, removes the Onyx cloud, store, updater and
   telemetry apps for your user and points time sync, connectivity checks and DNS at neutral
   services, then checks that it all took. The keyboard in use stays, also when it is Onyx's own. Nothing is
   wiped. Undo is on the same screen.
4. **Upgrade to BookedOS.** Writes BookedOS over the system, turns verified boot off for it,
   gives it fresh metadata and wipes the personal data, checking every step. Before anything
   is written it checks: the BookedOS image is intact; there is a checked backup of this
   device's stock firmware (it offers to take one); the bootloader is unlocked; and the device
   runs the Onyx firmware, from the system slot, that BookedOS was built for. Type `UPGRADE`
   when asked. Afterwards it watches BookedOS start.

Two more choices:

- **Unlock the bootloader (advanced, erases the tablet).** Only for a Go 7 that is locked and refuses the
  ordinary unlock command. It backs up the whole device, writes a modified bootloader made by someone else for
  another Boox model (fetched only after asking, used only if its checksum matches), unlocks over
  fastboot and erases all personal data. Two switches must be on first: USB debug mode, and OEM unlocking. The
  installer opens the page with the OEM unlocking switch on the device and waits; while the switch is off it backs up
  and writes nothing, because the bootloader would refuse. It then tries fastboot mode once, before anything is backed
  up or written. If the computer does not see the device there, it asks you to try another port, cable or a USB 2 hub, and looks again. No locked Go 7 has been unlocked with this installer yet:
  it can leave a device that does not start, and you do it at your own risk.
- **Send a note to BookedOS.** A bug, a question, anything. It sends only what you type and the installer's
  version. Leave a GitHub or Reddit username or an email address if you want an answer.

If the connection drops in the middle of a job (cable bumped, computer asleep), the installer
says so; do the cable steps again and it carries on where it stopped, after checking it is
the same device. Ctrl+C stops a job; the installer says what state the device is in.

## The EDL connection

Back up, Restore and Upgrade need the device in EDL mode. With USB debugging on (on Boox's own system:
Apps > menu (three lines) > App Management > USB debug mode; on BookedOS: Settings > About > tap
Build number 7 times, then Developer options > USB debugging), the installer
restarts the device into EDL mode by itself. Without it (the device does not start), use the
EDL cable; the screen walks you through it:

1. Plug the EDL cable straight into the computer. No hub.
2. Press and hold the cable's EDL button (or switch it on).
3. Hold the device's power button about 20 seconds until its light blinks twice.
4. Let go of power, keep holding the cable button. If the device is not back on in 5 seconds,
   tap power once.
5. Count 3 seconds, release the cable button.

The installer says "EDL connection detected" when it worked. If it says "dump mode", do
steps 2 to 5 again.

## After installing

- The first start shows the BookedOS setup screens (Wi-Fi, app stores or Skip, screen lock, Dark theme).
- USB debugging is on, but no computer is trusted until you approve it: the device asks
  "Allow USB debugging?" on its screen the first time a computer connects.
- Rooted debugging is off; it can be turned on in E-Ink Settings for development.

## Going back to stock

Run the installer, choose Restore, pick the backup of the stock firmware. A backup goes back
only onto the device it was taken from: the personal data is encrypted by the device to itself.

## When something goes wrong

- Every session writes a log to `logs/` (the installer names it when it ends), without serial numbers
  or your user name.
- After a problem the installer asks whether to send that log to BookedOS, so it can be fixed. It can show
  you the log first, and sends nothing unless you type y. You get a report number to mention on GitHub.
  Sent logs are deleted after 90 days.
- A job that stops before it finishes never restarts the device; run the same job again.
- Only one device may be in EDL mode on the computer at a time. Every command checks that it
  still reaches the device the job started with; another one gets nothing.
- "this folder cannot be written to": copy the whole folder to your Desktop or Documents.
- "installer files are missing or damaged": download the folder again.

## Files

- `Start on Mac.command`, `Start on Windows.bat`, `start-on-linux.sh`: the starters for macOS, Windows, Linux.
- `backups/`, `logs/`: your backups and the installer's logs.
- `installer-files/`: everything below.
- `bookedos.py`: the installer. `wholedisk.py`: the whole-device backup and restore it uses
  (it also runs on its own: `python3 wholedisk.py backup <folder>`, `restore <folder>`).
- At start the installer looks for a newer version of itself at ota.bookedos.dev. When one is out for this
  same kit, it fetches the new installer code, checks every file against a note signed with BookedOS's pinned
  key, keeps the old files in `.state/`, and starts the new one. When the newer one needs a newer kit, it
  says so and carries on. No connection changes nothing. `--no-update-check` skips the look.
- The device loader the EDL tool needs is not in the folder: on first start the installer fetches it (asking
  first) from B. Kerler's public loader collection at a fixed commit, keeps it in `.tools/` only if its SHA-256
  matches, or uses a copy with that SHA-256 put in this folder.
- `payload/bookedos-image/`: BookedOS, compressed, with its manifest (hashes, and the
  firmware and slot it needs). LineageOS (lineageos.org) is free software under the Apache 2.0
  licence and others; the notices travel inside the system (Settings > About > Legal).
- `payload/runtime/`: the EDL tool by B. Kerler (github.com/bkerler/edl, GPL-3.0, unmodified),
  pyusb, pyserial, docopt and colorama, libusb for macOS, and their licences in `licenses/`.
- `payload/python/`: Python 3.12 for Apple silicon and Intel Macs (Python Software Foundation
  licence).
- `payload/payload.sha256`: every file above with its checksum.
- `backups/`: one folder per backup, each with a `manifest.json` that records every part's
  size, checksums, how it was checked, and which device it came from.
- `logs/`: one log per session.
- `tests/`: the installer's own tests (`python3 -m unittest discover -s tests`).
