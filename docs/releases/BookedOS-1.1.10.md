# BookedOS 1.1.10 for the Boox Go 7

Build 2026120901, LineageOS 24 base (Android 17), no Google. Installer 3.18. Built 2026-12-09.

Kit: `go7-bookedos-1.1.10-installer.zip`, KIT_SIZE bytes,
sha256 `KIT_SHA`. Download it from the
[install page](https://bookedos.dev/install/go-7/).

A device that already runs BookedOS gets 1.1.10 from Settings > System update.

## Which devices

The installer installs over **Boox firmware 4.3.1**, from either system slot, and over BookedOS, on a Go 7 with an
unlocked bootloader. It never unlocks a bootloader. Go 7s leave the factory either unlocked or locked, and the
installer stops on a locked one without changing anything.

## Fixed

- Wallpaper & style: "Choose a photo" opens the photo picker. It used to stop with "Wallpapers & style keeps
  stopping", because BookedOS has no gallery app and nothing answered the request.
- Any app that asks for a picture or a video from a gallery now gets the photo picker.
- System update: when an update cannot be kept and the device goes back, the page says what the device found.
- Installer 3.18:
  - When BookedOS starts but judges its own first start as not well, the check code tells the installer why, and
    the installer prints it.
  - The log records both bootloader lock flags. A device unlocked without the "critical" flag installs as before.
  - A locked device is told plainly that the installer never unlocks and that nothing was changed.
  - A device whose bootloader files are not the ones the Boox release ships is still refused. The message now names
    the slot and says what kind of copy would put it right.
  - A device with a recovery command waiting (a factory reset, for example) is refused and no longer restarted into
    that command.
  - Restore from another backup knows when the device is partly written and does
    not restart it on an early stop.
  - Back up and a locked device are no longer restarted into a waiting recovery command either.
  - Two Android devices on USB, one of them offline: no restart into install mode is sent to either.
  - The lock state is read twice, at the start and from the backup, and must agree before anything is written.

Everything else is as in [BookedOS 1.1.9](BookedOS-1.1.9.md).
