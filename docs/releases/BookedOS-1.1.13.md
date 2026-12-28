# BookedOS 1.1.13 for the Boox Go 7

Build 2026122801, LineageOS 24 base (Android 17), no Google. Installer 3.24.

This kit passed its automatic tests, but has not been installed on a real Go 7 yet.

## Which devices

The installer installs over **Boox firmware 4.3.1**, from either system slot, and over BookedOS, on a Go 7 with an
unlocked bootloader. On a locked device Install stops without changing anything; a separate, advanced choice tries to
unlock it ([A locked Go 7](../INSTALL.md#a-locked-go-7)).

## Battery and background work

- Android's own battery saving for idle devices, Doze and App Standby, is on. It was off in every earlier version, so an
  app you installed could keep working in the background all night. Apps you rarely open now get less background time.
  After the update, open an app once if you count on its background work, such as podcast downloads.
- A leftover system job that tried again and again to reach a missing part no longer runs.
- Parts for hardware the Go 7 does not have, or that an e-reader has no use for, no longer keep running: emergency
  alerts, the secure element, NFC, ad services, Health Connect, device diagnostics, the test system loader and most of the
  phone network parts.
- Feeds refreshes a few times a day instead of every hour, and only once you have added a feed. If you picked an interval
  yourself, it stays.
- Weather, Feeds and Libby use Wi-Fi only in the background, as our battery page says. Libby is checked only while your
  library card is linked.
- Audio keeps playing with the screen off. Wi-Fi and Bluetooth stay on until it stops, not for 15 minutes only, and
  "Power off later" waits for it too.
- Blocker, App stores & microG, Calculator, Feeds, Files and Weather are now prepared for speed after an update, like our
  other apps.

## Updates

- System update shows how far an installation is and about how long is left. You see it from the next update on: the
  update to 1.1.13 itself is still installed by the version you have now.

## Reader

- Reader follows the system's light or dark theme until you choose one in its Settings. It used to start in Light.

## Privacy and security

- The usage reporting inside Notes' handwriting library is switched off, and Notes no longer has permission to use the
  internet. We never saw it send anything.
- USB debugging stays off once you turn it off. In earlier versions it came back on at the next start.

## Removed or turned off

- Removed: Seedvault (backup), Wallpaper & style, SIM-only apps, a song database left over from Pixel phones, and tools
  for typing commands over USB (vim, nano, htop, rsync, ssh). **If you use Seedvault, your apps are no longer backed up
  after this update, and a backup made with it cannot be restored here. Restore or copy what you need first.**
- "Wallpaper" on the home screen and in Settings opens E-Ink Settings > Pictures.
- Turned off: printing (with "Save as PDF" in the print menu), work profiles, Private Space, LineageOS profiles, casting to a TV, more than one user.
  **Before you update, move your files out of any second user, Private Space or work profile.** They are not deleted, but
  you may not be able to open them afterwards.
- On a new install, location and Bluetooth start off. Turn them on in Settings. A device that updates keeps its settings.

## New in installer 3.24

- Unlock the bootloader opens the page with the **OEM unlocking** switch for you. You turn the switch on and tap Enable,
  and the installer goes on by itself. Nothing is backed up or written while the switch is off. Unlock in installer 3.23
  did not ask for this switch, and a device with it off was refused at the very end. **No locked Go 7 has been unlocked
  with this installer yet: use it at your own risk.**
- If the computer does not see the device in fastboot mode, Unlock no longer stops there. It asks you to try another
  port, cable or a USB 2 hub and looks again, without a Restore in between.
- Heal the stock firmware works on a device that only has the Onyx keyboards. It keeps the one in use and removes the
  rest; before, it stopped and asked for another keyboard.
- Restore says what it really takes: about 15 minutes for a nearly empty device, up to two hours for a full one.

Everything else is as in [BookedOS 1.1.12](BookedOS-1.1.12.md).
