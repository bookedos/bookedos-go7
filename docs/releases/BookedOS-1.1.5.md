# BookedOS 1.1.5 for the Boox Go 7

Build 2026120302, LineageOS 24 base (Android 17), no Google. Installer 3.7. Released 2026-12-03 (the first 1.1.5 kit the same day had installer 3.6).

Kit: `go7-bookedos-1.1.5-installer.zip`, 1,188,691,370 bytes,
sha256 `5bfb78c38ffe4407949b8912d4d98b8fef8980b77f914b34cf579c682b7211fa` (no longer available for
download; replaced by 1.1.6).

## Which devices

The installer installs over **Boox firmware 4.3.1**. Devices on **Boox firmware 4.2** use the 1.0.1 kit (installer 3.3).

## Fixed

- The home wallpaper's robot turns once when you wake the device and after a restart, not every time you go home
  (E-Ink Settings 0.1.14). E-Ink Settings keeps running after a restart, with the side pull-downs and the per-app
  display settings.
- Fewer full refreshes when switching apps: an ordinary switch from the system's own screens (Settings, the browser,
  home) gets one full refresh instead of a deep clean followed by a second one. On a test device, six switches went
  from 13 flashes to 9. The two passes stay for changes of about half the screen or more, and right after waking while
  the robot turns. Reader and Notes keep their cleans as they were.
- Installer 3.7:
  - Installs on a Go 7 whose storage chip is a little smaller or larger than the one the firmware profile was made on
    (64 GB chips differ by a few MB between suppliers). Before, the install stopped right after connecting with "primary
    GPT header does not point at itself and the last sector". Only the size of the personal data partition may differ;
    everything else is still checked exactly.
  - Backups go to btrfs and XFS drives on Linux too.
  - The backup drive's file system and free space are checked before the device is asked for, not after it connects.
- Installer 3.6:
  - The install no longer stops at "the flashing connection could not be opened (NoBackendError: No backend available)"
    on a computer with no USB library of its own: it uses the one in its own folder.
  - Windows on ARM (Snapdragon laptops, Windows on a Mac) starts the x64 Python in the folder: the USB library is x64
    only, so the ARM one could never load it.
  - When the USB library does not load, the installer says why and asks for a fresh download only when a file is
    really missing.
  - A failed USB setup inside the installer stops at the start with its reason, instead of a vaguer error later.
  - A USB check that hangs is a message, not a crash.
  - When another program holds the device's flashing connection, the error says so.
  - A device that refuses its serial number no longer stops the connection.
  - Windows: when Device Manager lists the device but the USB library does not, the driver steps (Zadig, in the
    folder) appear instead of the cable steps.
  - Linux: declining the USB rule no longer stops a computer that already has access, a commented-out rule no longer
    counts, the rule is offered again when the device is refused, and a folder name with an apostrophe works.

Everything else is as in [BookedOS 1.1.3](BookedOS-1.1.3.md).
