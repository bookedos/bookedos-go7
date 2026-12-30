# BookedOS 1.1.14 for the Boox Go 7

Build 2026122803, LineageOS 24 base (Android 17), no Google. Installer 3.25.

## Which devices

The installer installs over **Boox firmware 4.3.1**, from either system slot, and over BookedOS, on a Go 7 with an
unlocked bootloader. On a locked device Install changes nothing and offers an advanced step that tries to unlock it
([A locked Go 7](../INSTALL.md#a-locked-go-7)).

## Setup

- Setup finds your time zone once you are on Wi-Fi. The device asks bookedos.dev, which answers with the zone your
  internet connection is in and keeps no record of it. The zone is no longer guessed from the language. You can change it
  on the same page or later in Settings.
- The check after a fresh install no longer says "health check failed" on a good install. It looked once, about 40
  seconds after the start, and a question such as "Allow USB debugging?" in front of setup made it fail. It now waits
  until setup is open.

## Quick Panel

- The heading over the refresh modes says what a choice is for: "Refresh:" with the app's name, or "Refresh: all apps"
  over the home screen. A mode picked over the home screen is saved for all apps, except those you gave their own mode.

- Dragging the brightness or warmth bar no longer saves the settings at every step. The light still follows your finger.

## Reader

- Opening a book and changing its font or margins no longer reads the whole book to list its names. The list is made the
  first time you open "Ask about the book" or "People and places".

## Notes

- Erasing is lighter work on a page full of ink: the page is drawn again once for each movement, not for every stroke hit.
- Sharing or saving "All pages" as PNG gives you one picture for each page. It gave only the first page.
- A power cut can no longer leave a page's preview picture broken.

## Weather

- Weather no longer closes when the storage is full.
- A spot on the map that could not be downloaded is tried again after a minute. It stayed blank until you moved the map.

## Under the hood

- Other installed apps can no longer change the display settings or scroll the app in front.
- A check that only setup needs now stops when setup is done.
- If the part of the screen software that puts the device to sleep cannot start, it is started again a few seconds later.
  Before, the device could stay awake until it was restarted.

## New in installer 3.25

- Install notices a locked bootloader before it restarts the device, and offers the advanced unlock right there. When the
  unlock is done, it goes on with the install.
- Unlock the bootloader (advanced) first tries whether the computer can see the device in fastboot mode, before anything
  is backed up or written. If it cannot, the device stays as it was. On Windows it says which driver is needed. The unlock
  itself has still never been completed on a locked Go 7 with this installer, and stays at your own risk.
- It tells you to answer "Allow USB debugging?" on the device first when that question comes up. Allow and Cancel are
  both fine.
- The log you can send us says whether another program on the computer is using USB debugging.

Everything else is as in [BookedOS 1.1.13](BookedOS-1.1.13.md).
