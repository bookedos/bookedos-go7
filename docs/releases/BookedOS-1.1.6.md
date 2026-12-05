# BookedOS 1.1.6 for the Boox Go 7

Build 2026120303, LineageOS 24 base (Android 17), no Google. Installer 3.8. Built 2026-12-03.

Kit: `go7-bookedos-1.1.6-installer.zip`, 1,188,691,019 bytes,
sha256 `0fa3c0475bb6c9062278f3c9dd40678eac4421c546e0ff40a5d42a82cb4063d4` (ota.bookedos.dev/installer/go7/1.1.6/3.8/).

## Which devices

The installer installs over **Boox firmware 4.3.1**, from either system slot. Devices on **Boox
firmware 4.2** need the 1.0.1 kit (installer 3.3), which is not available for download right now.

## New

- The installer's check code shows on the first setup screen. Before, it was only a notification, and notifications
  cannot be pulled down until the setup is finished (E-Ink Settings 0.1.15, System update 1.4.3).

## Fixed

- Installer 3.8:
  - Installs on a Go 7 running Boox firmware 4.3.1 from its first system slot (slot A). Before, those devices stopped at
    "this Boox firmware has not been qualified for BookedOS yet"; only slot B was qualified.
  - Restore puts back the whole device, also when it took a Boox update or changed system slots after the backup.
    Before, it stopped at the end without restarting the device.
  - Restore asks you to type `RESTORE` before it writes anything.
  - A Restore that is stopped partway puts the device back into EDL mode, so you can run Restore again to finish.
  - A locked bootloader and a lock state that cannot be read are now two different messages.

Everything else is as in [BookedOS 1.1.5](BookedOS-1.1.5.md).
