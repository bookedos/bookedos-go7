# BookedOS 1.1.7 for the Boox Go 7

Build 2026120401, LineageOS 24 base (Android 17), no Google. Installer 3.9. Built 2026-12-04.

Kit: `go7-bookedos-1.1.7-installer.zip`, 1,188,677,795 bytes,
sha256 `8e638bfff2142ee0b27a0905f561ec843f697d012bc8c4337e19159af4110020` (ota.bookedos.dev/installer/go7/1.1.7/3.9/).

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
  - Backups are faster: the computer checks each part while it reads the next.
- The check code shows on the first setup screen only. It no longer stays in the notifications.
- Files opens APKs: Android asks once whether Files may install apps.
- Taps at the very top of the screen reach the app, so KOReader's menu opens there too.
- Manual refresh only: no automatic full refreshes, except after waking.
- Fewer full refreshes in KOReader: it starts with the Page by page refresh style.
- Pages turned with the buttons show right away in KOReader and other reading apps.

Everything else is as in [BookedOS 1.1.6](BookedOS-1.1.6.md).
