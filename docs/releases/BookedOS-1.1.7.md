# BookedOS 1.1.7 for the Boox Go 7

Build 2026120402, LineageOS 24 base (Android 17), no Google. Installer 3.9. Built 2026-12-04.

Kit: `go7-bookedos-1.1.7-installer.zip`, 1,188,685,173 bytes,
sha256 `ef83792afa3c85f86dc897ca06c5e4a639f93ea675bf280eb0f8badacb63726b` (ota.bookedos.dev/installer/go7/1.1.7/3.9/).

## Which devices

The installer installs over **Boox firmware 4.3.1**, from either system slot, and over BookedOS, on a Go 7 with an
unlocked bootloader.

## Fixed

- Installer 3.9:
  - Windows: the backup no longer stops with "Bad file descriptor".
  - Wiping the personal data no longer fails on devices that take longer to answer. If the device refuses the quick wipe,
    the installer overwrites the data instead.
  - If an install stops partway, the device goes back into EDL mode, so Restore can connect and put everything back.
  - The computer stays awake during the whole install.
  - Installing works on a device that already runs BookedOS.
  - The log now includes the details needed to find a problem: the computer, the drive, the USB connection and the
    device's state. Serial numbers and user names are left out.
  - After a problem, the installer asks whether to send its log to BookedOS. It can show the log first, and sends nothing
    unless you type y.
- The check code shows on the first setup screen only. It no longer stays in the notifications.
- Files opens APKs: Android asks once whether Files may install apps.
- Taps at the very top of the screen reach the app, so KOReader's menu opens there too.
- Manual refresh only: no automatic full refreshes, except after waking.
- Fewer full refreshes in KOReader: it starts with the Page by page refresh style.
- Pages turned with the buttons show right away in KOReader and other reading apps.

Everything else is as in [BookedOS 1.1.6](BookedOS-1.1.6.md).
