# Installing BookedOS on a Boox Go 7

Read this page to the end before you start. Installing replaces the device's software and erases what is on it.
The installer backs up the whole device first, so you can always go back.

## What you need

- A Boox Go 7 (the 7-inch Go 7, second generation). There is nothing to unlock by hand: the installer reads the
  bootloader's lock state before it writes anything. Go 7s have shipped both unlocked and locked; on a locked one it
  stops and changes nothing.
- A USB-C cable. An EDL cable (a USB-C cable with a small button or switch) is only needed if the device does
  not start or USB debugging cannot be turned on.
- A computer with macOS, Windows or Linux, plugged in, with about 60 GB free (backup plus working space). Keep the
  installer folder on the computer's own drive, not on a USB stick (sticks formatted FAT cannot hold files over
  4 GB).
- An internet connection the first time. The installer fetches two tools it may not ship itself, and asks first:
  the Go 7's Firehose loader (it belongs to the chip maker; it comes from a public loader collection on GitHub and is
  used only if its checksum matches) and Google's adb tool.
- The BookedOS installer for your release, from bookedos.dev/install/ (choose Boox Go 7). Downloads there are paused while
  contributors confirm the newest fixes.
  Each installer names the Boox firmware it installs over: BookedOS 1.1.6 (installer 3.8) is for Boox firmware
  4.3.1, BookedOS 1.0.1 (installer 3.3) for 4.2. The 1.1.6 kit is `go7-bookedos-1.1.6-installer.zip`, 1,188,691,019
  bytes, sha256 `0fa3c0475bb6c9062278f3c9dd40678eac4421c546e0ff40a5d42a82cb4063d4`. The firmware version is on the device information page of Boox's own
  Settings. An installer that does not know the device's firmware stops before it writes anything.

## 1. Start the installer

- **macOS:** double-click `Start on Mac.command`. The first time, macOS may say it cannot check the file: open System
  Settings > Privacy & Security, click "Open Anyway", then double-click it again.
- **Windows:** double-click `Start on Windows.bat`. It brings its own Python. The first time the device is in EDL mode,
  Windows needs a USB driver for it, once: the installer opens Zadig with the right driver chosen. Allow it when
  Windows asks, pick QHSUSB_BULK or the Qualcomm HS-USB QDLoader entry in the list (the installer's
  screen shows its USB ID), then click Install Driver or Replace Driver.
- **Linux:** open a terminal in the installer folder and run `sh start-on-linux.sh`. It asks once to add a USB rule.

At every start it checks that every file is complete and that USB works, then shows the menu.

## 2. Connect the device

1. Plug the device straight into the computer (no hub).
2. On the device, turn on USB debugging. On Boox's own system: open Apps, tap the menu (three lines) > App
   Management, and turn on USB debug mode. On BookedOS USB debugging is already on: pull down the notifications,
   tap "Charging this device via USB" and choose File transfer.
3. When the device asks to allow USB debugging from this computer, allow it. If it does not ask, pull down its
   notifications, tap "Charging this device via USB" and choose File transfer; the question then appears.

The installer then restarts the device into EDL mode, the mode it uses to read and write the storage, and says
"EDL connection detected". The screen goes blank: that is expected. The first time, the installer fetches Google's
adb tool (about 15 MB) to talk to the device; it asks first.

### If the device does not start, or USB debugging cannot be turned on

Use the EDL cable:

1. Plug the EDL cable straight into the computer (no hub).
2. Press and hold the cable's button (or switch it on).
3. Hold the device's power button about 20 seconds, until its light blinks twice. The screen does not change.
4. Let go of power, keep holding the cable button. If the device has not come back on within 5 seconds, tap power
   once.
5. Count 3 seconds, then release the cable button.

## 3. Install

Choose **Install BookedOS** and type `INSTALL`. That is the last question. It then, on its own:

1. backs up the whole device to the computer, byte for byte, every part read twice (about an hour, 7 GB to 40 GB);
2. checks the backup again, then checks the BookedOS image, the unlocked bootloader and the device's firmware
   version;
3. builds the install from your own device's backup and the BookedOS system, writes it, checks every write and
   watches BookedOS start.

Your personal data is erased from the device; the backup keeps it. Keep the backup somewhere safe: it is your way
back, stock firmware and factory calibration included. (The menu also has each step on its own: Back up the device,
then Upgrade to BookedOS, step by step.)

## 4. First start

The first setup screen ("Let's set you up") shows a 6-digit check code within about a minute. Type it into the
installer when it asks, so it can confirm the install finished as intended. Already past that screen? Go back to it, or
press Enter in the installer to skip the check.

The setup screens ask for language, Wi-Fi and a screen lock. Updates then arrive by themselves; see UPDATES.md.

## If something goes wrong

If the cable is bumped or the computer sleeps, connect the device again (the cable steps, if it no longer
starts): the installer carries on where it stopped
after checking it is the same device. Ctrl+C stops a job, and the installer says what state the device is in.

To go back to the stock software at any time, choose **Restore a backup** and type `RESTORE` when asked. It replaces
everything on the device with the backup, also when the device was updated since, and takes about two hours. If it stops
partway, the device goes back into EDL mode: run Restore again to finish. See RECOVERY.md.
