# BookedOS 1.1.15 for the Boox Go 7

Build 2027010101, LineageOS 24 base (Android 17), no Google. Installer 3.26. Also an update over the air on Stable.

Installer 3.26 is installer 3.25 with this version inside; nothing else in it changed.
This kit passed its automatic tests, but has not been installed on a real Go 7 itself. Installer 3.25 was, and this
version went onto a Go 7 over the air.

## Updates

- From the next update on, an update no longer stops when the screen goes off. Wi-Fi stays on and the device stays awake
  from the start of the download to the end of the install, also when you leave the page, press the power button or
  close the cover.
- The screen stays on while System update shows an update going in.

Over the air, this update is still installed by the version before it, so keep the device plugged in for it. Tested on a Go 7
with the update's hold on and the device running as if on battery; a whole update with the screen off has not been run yet.

Coming from 1.1.12 or older, read the notes of [1.1.13](BookedOS-1.1.13.md) first: second users, Private Space, work
profiles and Seedvault are gone since then.

## Scrolling

- A page follows your finger faster, in Light and in Dark theme, and at an even pace. It is cleaned once when it comes
  to rest.
- Auto shows a new screen once it is ready, and does a full clean after ten scrolls or app changes.
