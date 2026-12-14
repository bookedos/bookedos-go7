# BookedOS 1.1.10 for the Boox Go 7

Build 2026121201, LineageOS 24 base (Android 17), no Google. Installer 3.20. Built 2026-12-12.

Kit: `go7-bookedos-1.1.10-installer.zip`, 1,188,805,076 bytes,
sha256 `946b35ff00d4dfab0a16deaf8c0ac3f49098f295b4d1afa496836e89727f38cb`. Download it from the
[install page](https://bookedos.dev/install/go-7/).

A device that already runs BookedOS gets 1.1.10 from Settings > System update.

## Which devices

The installer installs over **Boox firmware 4.3.1**, from either system slot, and over BookedOS, on a Go 7 with an
unlocked bootloader. It never unlocks a bootloader. Go 7s have been seen both unlocked and locked as they come out
of the box, and the installer stops on a locked one without changing anything.

## New

- The screen refreshes the way Boox's own 4.3.1 system does, by default: Regal, HD and Speed. System apps use HD or
  Speed, other apps Regal, HD or Speed, with a full refresh every 20 taps and Speed while dragging, as on 4.3.1.
- BookedOS's earlier refresh modes are still there: turn on E-Ink Settings > Refresh > Experimental refreshes. Your earlier
  choices come back as you left them, and turning it off goes back to the Boox modes.

## Fixed

- Wallpaper & style: "Choose a photo" opens the photo picker. It used to stop with "Wallpapers & style keeps
  stopping", because BookedOS has no gallery app and nothing answered the request.
- Any app that asks for a picture or a video from a gallery now gets the photo picker.
- System update: when an update cannot be kept and the device goes back, the page says what the device found.
- Installer 3.20:
  - After switching the device into install mode, the installer stops the USB debugging connection it opened. Left
    running, it asked the new system "Allow USB debugging?" at its first start, the setup screen waited behind that
    question, and the check code said the start was not well.
  - Everything in installer 3.19, below.
- Installer 3.19:
  - A genuine Go 7 is no longer refused for its bootloader files. They can differ between the two system slots and
    between units even when untouched, and BookedOS never writes them, so the installer records them in the log
    instead of comparing them. Boox's signatures on everything it does check are verified exactly as before.
  - A locked device is told plainly that the installer never unlocks and that nothing was changed, that a backup
    still works while it is locked, and that Install needs only the ordinary unlock.
  - When BookedOS starts but judges its own first start as not well, the check code tells the installer why, and
    the installer prints it.
  - The log records both bootloader lock flags. A device unlocked without the "critical" flag installs as before.
  - A device with a recovery command waiting (a factory reset, for example) is refused and no longer restarted into
    that command.
  - Install and Back up restart an untouched device only once they have looked through the backups folder and
    found no sign that the device is partly written. Any stop before that leaves the device in install mode, for
    Restore to find.
  - Restore from another backup knows when the device is partly written and does not restart it on an early stop.
  - Back up and a locked device are no longer restarted into a waiting recovery command either.
  - Two Android devices on USB, one of them offline: no restart into install mode is sent to either, and the
    installer asks you to leave only the Go 7 plugged in.
  - The lock state is read twice, at the start and from the backup, and must agree before anything is written.

Everything else is as in [BookedOS 1.1.9](BookedOS-1.1.9.md).
