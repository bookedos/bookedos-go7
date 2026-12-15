# BookedOS 1.1.11 for the Boox Go 7

Build 2026121401, LineageOS 24 base (Android 17), no Google. Installer 3.21. Built 2026-12-14.

Kit: `go7-bookedos-1.1.11-installer.zip`, 1,188,815,767 bytes,
sha256 `0ba529ffc72271794fb3e8b4b1a0a8e6c9ff3097b74c6b361066083e5d69ba51`. Download it from the
[install page](https://bookedos.dev/install/go-7/).

A device that already runs BookedOS gets 1.1.11 from Settings > System update.

## Which devices

The installer installs over **Boox firmware 4.3.1**, from either system slot, and over BookedOS, on a Go 7 with an
unlocked bootloader. It never unlocks a bootloader, and it stops on a locked device without changing anything.

## New

- Every app can use all three refresh modes, Regal, HD and Speed, built-in apps such as the browser included. Boox's
  own system offers built-in apps only HD and Speed.

## Fixed

- Brave shows web pages again. Brave 1.101 ignored the setting BookedOS used to keep its page renderer working and
  showed blank pages; BookedOS now hands Brave a start-up switch that does the same job.
- The volume buttons only ever show BookedOS's volume panel. A press that landed just as the panel closed could reach
  Android, which drew its own volume panel and changed the volume itself.
- Installer 3.21 checks for a newer installer when it starts. A newer installer made for this kit is downloaded,
  checked against a signed note from BookedOS, and started in place of the old one, which is kept. When a newer kit is
  out, the installer says so and points to bookedos.dev/install/.

Everything else is as in [BookedOS 1.1.10](BookedOS-1.1.10.md).
