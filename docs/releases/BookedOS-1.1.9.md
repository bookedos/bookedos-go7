# BookedOS 1.1.9 for the Boox Go 7

Build 2026120602, LineageOS 24 base (Android 17), no Google. Installer 3.17 (2026-12-07). Built 2026-12-06.

Kit: `go7-bookedos-1.1.9-installer.zip`, 1,188,717,868 bytes,
sha256 `6a36538ba6875f47df3425f025b71f878347e65bb510cd86dcde98d5a0c035e9`. Download it from the
[install page](https://bookedos.dev/install/go-7/).

A device that already runs BookedOS gets 1.1.9 from Settings > System update, on the Stable channel (since 2026-12-07) and on Beta.

## Which devices

The installer installs over **Boox firmware 4.3.1**, from either system slot, and over BookedOS, on a Go 7 with an
unlocked bootloader.

## Fixed

- System update:
  - A download that stops part way carries on by itself.
  - The page no longer says "The install did not finish" while the update is still being installed.
  - After an update the device checks more carefully that the new system runs well before keeping it, and goes back to
    the previous one if it does not.
- Installer 3.17:
  - A read the device is slow to answer is waited for, up to two minutes, where the installer used to give up after
    a few seconds.
  - If the final check loses its connection, the installer reconnects and runs the check once more by itself.
  - When the final check cannot finish, the message says what was written and checked and what was not.
  - The steps name the cable (USB-C at the device, USB-C or USB-A at the computer, no hub) and give measured times
    and backup sizes.
- Installer 3.16:
  - A restart is refused when the device's system slot cannot be read, so a partly written device is never started.
  - Restore accepts storage that reads back blank in either of the two ways these chips report it.
  - Heal keeps its records per device. Undo puts back the settings and the apps exactly as they were, and says so when
    it could not.
  - With two devices connected, one of them not yet allowed, the installer stops and asks.
  - On a Mac the window stays open at the end and reports the installer's result.

Everything else is as in [BookedOS 1.1.7](BookedOS-1.1.7.md).
