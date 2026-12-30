# Installing BookedOS on a Boox Go 7

Read this page to the end before you start. Installing replaces the device's software and erases what is on it.
The installer backs up the whole device first, so you can always go back.

## What you need

- A Boox Go 7 (the 7-inch Go 7, second generation). The installer reads the bootloader's lock state before
  it writes anything. Go 7s have shipped both unlocked and locked; on a locked one Install stops and changes nothing.
  The installer has a separate, advanced menu choice that tries to unlock a locked one: see
  [A locked Go 7](#a-locked-go-7).
- A USB-C cable. An EDL cable (a USB-C cable with a small button or switch) is only needed if the device does
  not start or USB debugging cannot be turned on.
- A computer with macOS, Windows or Linux, plugged in, with room for the backup: usually 5 to 10 GB, more on a full device. Keep the
  installer folder on the computer's own drive, not on a USB stick (sticks formatted FAT cannot hold files over
  4 GB).
- An internet connection the first time. The installer fetches two tools it may not ship itself, and asks first:
  the Go 7's Firehose loader (it belongs to the chip maker; it comes from a public loader collection on GitHub and is
  used only if its checksum matches) and Google's adb tool.
- The BookedOS installer, from the [install page](https://bookedos.dev/install/go-7/).
  Each installer names the Boox firmware it installs over: BookedOS 1.1.9 and later are for Boox firmware 4.3.1,
  BookedOS 1.0.1 for 4.2. The firmware version is on the device information page of Boox's own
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

1. backs up the whole device to the computer, byte for byte, each part checked against the
   device's own checksum or read twice (15 minutes to about 2 hours; usually 5 to 10 GB);
2. checks the backup again, then checks the BookedOS image, the unlocked bootloader and the device's firmware
   version;
3. builds the install from your own device's backup and the BookedOS system, writes it, checks every write and
   watches BookedOS start.

Your personal data is erased from the device; the backup keeps it. Keep the backup somewhere safe: it is your way
back, stock firmware and factory calibration included. (The menu also has each step on its own: Back up the device,
then Upgrade to BookedOS, step by step.)

## A locked Go 7

Only for a Go 7 whose bootloader is locked and refuses the ordinary `fastboot flashing unlock`. The menu's **Unlock the
bootloader (advanced, erases the tablet)** follows a method a Go 7 owner published. It backs up the whole device, writes
a modified bootloader over the cable, unlocks over fastboot and erases all personal data, then offers to put the
original bootloader back.

Install offers this step by itself when it meets a locked device, and goes on with the install afterwards.

**Two switches must be on before it starts.** Leave the device running, with the USB cable in. Do not put it into EDL
mode yourself: the installer does that when both are on.

1. **USB debug mode.** On the device: Apps, the menu with three lines, App Management, USB debug mode. Allow the
   computer when the device asks.
2. **OEM unlocking.** While it is off, the bootloader answers "Flashing Unlock is not allowed" to every unlock command.
   Only you can turn it on, but the installer takes you there:
   - Choose Unlock in the installer and type UNLOCK. The device opens Android's Developer options by itself. If it has
     a screen lock and Developer options are still off, it opens the About page first: tap **Build number** 7 times and
     enter your screen lock, and the next page opens.
   - Scroll down a little to **OEM unlocking**, above the heading Debugging, and turn it on. If the device has a screen
     lock, it asks for that first. Then tap Enable. Leave the switch at the top of the page on.
   - The installer sees the switch and goes on by itself. Nothing is backed up or written before that.
   - If the page does not open, wake and unlock the device. If the switch is gray or missing, stop with Ctrl+C and
     send us a note from the menu.
   - If you stop here, turn OEM unlocking off again, then turn off Developer options with the switch at the top of the
     page. A finished unlock erases the device, Developer options included.

Did an earlier try stop with "Flashing Unlock is not allowed"? Choose Restore and pick the backup that try made, let the
device start, then choose Unlock again. The backup puts the switch back as it was, so turn it on when the installer asks.

- **No locked Go 7 has been unlocked with this installer yet.** One owner's device got as far as the unlock command with
  installer 3.23 and was refused, most likely because OEM unlocking was off. You do it at your own risk: writing a bootloader can
  leave a device that does not start.
- The modified bootloader was made by someone else, for another Boox model. It is not in the installer: you are asked
  before it is fetched, and it is used only if its checksum matches.
- The computer must be able to see the device in fastboot mode. The installer tries that first: the device restarts twice
  and nothing is changed. Windows often needs Google's USB driver for it, and the installer says how. If the computer does
  not see it, the installer waits while you plug the cable in another way, then looks again: through a USB 2 hub or a USB-A
  port or adapter (here a hub is fine), another port, or another data cable. The device can wait with a blank screen.
  If it is never seen, the installer stops there and the device stays as it was. If it was seen in that try but not after
  the bootloader was written, the way back is a full Restore of the backup.
- Restoring the backup later locks the bootloader again.

## 4. First start

If the device asks "Allow USB debugging?", answer that first: setup opens after it. Allow and Cancel are both fine.

The first setup screen ("Let's set you up") shows a 6-digit check code within about a minute. Type it into the
installer when it asks, so it can confirm the install finished as intended. Already past that screen? Go back to it, or
press Enter in the installer to skip the check.

The setup screens ask for language, Wi-Fi and a screen lock. Updates then arrive by themselves; see UPDATES.md.

## If something goes wrong

If the cable is bumped or the computer sleeps, connect the device again (the cable steps, if it no longer
starts): the installer carries on where it stopped
after checking it is the same device. Ctrl+C stops a job, and the installer says what state the device is in.

To go back to the stock software at any time, choose **Restore a backup** and type `RESTORE` when asked. It replaces
everything on the device with the backup, also when the device was updated since, and takes 15 minutes
for a nearly empty one, up to two hours for a full one. If it stops
partway, the device goes back into EDL mode: run Restore again to finish. See RECOVERY.md.
