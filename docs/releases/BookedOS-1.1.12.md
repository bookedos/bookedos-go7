# BookedOS 1.1.12 for the Boox Go 7

Build 2026121601, LineageOS 24 base (Android 17), no Google. Installer 3.23 (2026-12-25; it first shipped with
installer 3.22 on 2026-12-17). The BookedOS image is the same in both. Built 2026-12-16.

## Which devices

The installer installs over **Boox firmware 4.3.1**, from either system slot, and over BookedOS, on a Go 7 with an
unlocked bootloader. On a locked device Install stops without changing anything; installer 3.23 has a separate, advanced choice
that tries to unlock it (below).

## New in installer 3.23

- Send a note to BookedOS from the menu at any time: a bug, a question, anything. A note can also go with an error log.
  Leave a GitHub or Reddit username or an email address if you want an answer. Notes and contacts are never written to
  the log on your computer.
- Unlock the bootloader (advanced), for a Go 7 that is locked and refuses the ordinary unlock. It erases the device and
  writes a modified bootloader made by someone else for another Boox model. **It has not been tested on a locked Go 7,
  only on simulated ones: use it at your own risk.** Read [A locked Go 7](../INSTALL.md#a-locked-go-7) first.
- Install and Back up check that the device that arrives in EDL mode is the one that was sent there.
- After a Restore that did not finish, Install and Back up ask for a Restore first, also when the backup is on another
  drive.

## New

- Two more refresh modes for every app, Fast and Auto, beside Regal, HD and Speed.
- In the Quick Panel, tap a refresh mode to use it until you leave the app. Hold it to save it as the app's default.
- A new install starts with Regal for every app. A device that updates keeps the modes it has.

- The installer's backup is several times faster: about 15 minutes instead of 1 to 2 hours on a nearly empty device.
  The device checks its own storage, empty space is no longer copied over the cable, and every piece copied is checked
  against the device's checksum. A device that cannot give a checksum is read twice, as before.

## Fixed

- The installer starts on Macs that blocked its USB library as a downloaded file ("this computer's USB library could
  not be loaded by the installer").
- A backup, install or restore no longer ends when the device refuses a single read. The installer asks for that read
  again, up to three more times.
- When the device drops off USB before anything is written, the installer says what to do next.

Everything else is as in [BookedOS 1.1.11](BookedOS-1.1.11.md).
