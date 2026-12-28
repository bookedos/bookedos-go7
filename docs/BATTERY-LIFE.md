# How BookedOS makes the Go 7's battery last

A plain-language summary of what BookedOS does to save battery, checked against the code on 2026-12-27.
The numbers come from measurements on a Go 7 running BookedOS.

## The short version

Most of a tablet's battery goes in two ways: the screen and its light while you use it, and small wake-ups while
it sits in a bag. E-ink already makes the first cheap. BookedOS goes after the second: when the tablet sleeps, it
really sleeps. Radios turn off, nothing in the background is allowed to keep waking it, and the things that used to
wake it by accident (the touch screen, the volume buttons) are told to stay quiet.

On one measured charge, the tablet went **four days of normal use on 23% of its battery**, averaging about
**3.5 mA while asleep**. Before this work, the same tablet used about 9 mA asleep.

## 1. Extreme sleep (the "ultra deep sleep")

When the tablet goes to sleep (closing the cover, the power button or the Sleep tile):

- **The front light goes off at once.** Both light colors drop to zero the moment sleep is asked for.
- **About 10 seconds later, Wi-Fi and Bluetooth turn off,** and Android is pushed straight into its deepest idle
  state instead of drifting there over an hour or more.
- **Waking up puts back only what was on before.** If Wi-Fi was on, it comes back on. If Bluetooth was off, it
  stays off.
- **It steps aside when it should:** on a charger there is nothing to save, so it skips this. If music or an
  audiobook is playing, Wi-Fi and Bluetooth stay on until it stops, then go off within about 15 minutes.
- **Sleep timers keep counting while the tablet is asleep,** so a timer set for 15 minutes really fires after 15
  minutes, not 15 minutes of awake time.

## 2. Stopping accidental wake-ups

These were found by measuring what woke the tablet overnight, then fixed one by one:

- **The touch screen no longer keeps the tablet awake.** Before the fix it held the chip awake for about 31
  minutes over 12 hours of sleep.
- **The volume buttons no longer wake it in a bag.** Five accidental presses had lit the screen for its full
  timeout each time, about 50 minutes of screen-on, some 13% of a four-day charge. Now the volume buttons are
  ignored while asleep. The power button and the cover still wake it, as you'd expect.
- **Closing the cover puts it to sleep.**

## 3. Things removed or switched off

**Removed from the system entirely** (they can't run because they aren't there):

- Camera app (the Go 7 has no camera)
- SIM Toolkit (no SIM or cellular modem)
- Gallery and photo editor, music player, sound effects, voice recorder, calendar, PDF viewer, wallpaper picker,
  the stock keyboard and the stock calculator (BookedOS has its own calculator and keyboard)

**Switched off on every start:**

- NFC (the Go 7 has no NFC chip; the Android part can't be removed from the system, so it's disabled)
- Android's live wallpaper picker, so moving wallpapers can't be chosen. BookedOS's own home screen picture is drawn
  only while you can see it, plus once just after the tablet wakes.
- Wi-Fi scanning and Bluetooth scanning (Android normally keeps hunting for networks and devices even with Wi-Fi
  and Bluetooth off; BookedOS stops that from the first start)

**Not there at all, because BookedOS replaces the whole system:**

- Google Play services and every Google background service
- Boox's own cloud sync, app store, firmware updater, AI assistant and usage reporting, which all check in with
  Boox's servers in the background on stock Boox OS

## 4. Background internet kept on a short leash

What BookedOS's own apps fetch by themselves in the background is rare, and it waits for Wi-Fi. (To Android, "Wi-Fi"
here means a network without a data limit, so a phone's hotspot usually doesn't count.) What isn't set up doesn't run at all:

- **System updates:** checked once a day, only on Wi-Fi and only when the battery isn't low.
- **Ad and tracker blocker lists:** refreshed once a day, only on Wi-Fi, and only when the battery isn't low. The
  blocker is off until you turn it on.
- **Feeds:** does nothing in the background until you add a feed or an account, and stops when you remove the last one.
  After that it looks for new articles every 6 hours, only on Wi-Fi and only when the battery isn't low. You can choose
  anything from every 30 minutes to only by hand, or turn off "Only on Wi-Fi". The daily Edition is one short wake-up
  a day at the time you set (6:30 AM to start with), and it follows the same Wi-Fi setting. If the tablet is asleep
  with Wi-Fi off, the fetching waits until you use it.
- **Library books from Libby:** only while a Libby account is linked, the reader looks once a day, on Wi-Fi, whether the
  link needs renewing. Most days it doesn't, and nothing is sent.
- **Weather:** the background update only runs while a weather widget is on the home screen, every hour or every 3 hours
  as you choose (or never), and only on Wi-Fi. When you open the app, it fetches if the forecast is over 30 minutes
  old, on whatever network you're on.
- **Currency rates:** at most once a day, only on Wi-Fi, only when you open the converter.
- **Notes:** never goes online. Handwriting is read on the tablet, and the app has no permission to use the internet.

## 5. A screen that doesn't work harder than it needs to

- **No blinking cursor.** A blinking cursor made the screen redraw about 31 times a second while a text box was
  open. The cursor now stays still.
- **No automatic full-screen flashes.** The screen is only fully refreshed when it needs to be.
- **Nothing is redrawn while the screen is off.** The display service refuses drawing until you wake the tablet. It
  still looks around a few times a second whenever the tablet is awake with the screen off, but it never wakes the
  tablet to do it.
- **Animations and window blur effects are off.** This was done to suit e-ink, and it also means less work.

## 6. Quiet while reading (optional, a trial)

In the reader, "Quiet while reading" (off by default) adds three things while a book is open:

- location turns off;
- Android's Battery Saver turns on;
- web browsers can't run in the background.

All three are undone a few seconds after you leave the book, and only what it changed itself is put back. This
part is still a trial: no measurement of how much it saves exists yet.

## Compared with stock Boox OS

Read from Boox's own 4.3.1 code and the stock tablet's app list on 2026-12-01. Not measured side by side yet.

**What stock Boox OS already does well:**

- It has its own deep sleep. When the screen goes off, Boox's power manager waits about 3 seconds, then suspends
  Wi-Fi, Bluetooth, audio and the front light, and tells the kernel to fall asleep on its own whenever nothing
  holds it awake. That's quicker than BookedOS's 10 seconds.
- It checks which apps hold the tablet awake while it's on battery, and it can freeze background apps.

**Where BookedOS differs:**

- **Far less running in the first place.** Stock 4.3.1 ships 136 packages, including Google Play services, the
  Google services framework, location history, Google calendar sync, and about 20 Boox apps. Several of those
  Boox apps talk to Boox's servers: cloud sync, the AI assistant, the app market, the store, the firmware updater,
  mail and the send-to-device transfer. Each of these can wake the tablet to sync or check in. BookedOS has none of
  them.
- **Specific wake-ups fixed by measuring:** the touch chip and the volume buttons, which stock does not handle.
- **Background internet that is rare and waits for Wi-Fi** in BookedOS's own apps: once a day for updates and blocker
  lists, every 6 hours for Feeds if you use it, and every hour or every 3 hours for a weather widget if you place one.

**Play services in particular:** Play services is the biggest background service on most Android devices. It
syncs accounts, checks location, scans for nearby devices and runs Google's update checks. On stock Boox OS it's
installed and runs from the start. BookedOS doesn't include it at all.

**Honest bottom line:** both systems put the radios to sleep. BookedOS's advantage is that there's much less left
running to wake the tablet up, plus fixes for the touch chip and volume buttons. How much longer that makes the
battery last than stock hasn't been measured, so no "X times longer" claim yet.

## What we measured

| | Result |
|---|---|
| Asleep, before the sleep work | about 9 mA |
| Asleep, after it | about 3.5 mA average over four days |
| Four days of normal use (2 h 21 min screen on) | 23% of the battery |
| Share of the night truly asleep | about 98% |
| Screen on, sitting idle | about 80 mA |

There is **no side-by-side measurement against stock Boox OS** on record, so any claim of "X times longer than
Boox OS" can't be made yet. That would take a few days on each system.

## Still to check before claiming more

- Measure stock Boox OS the same way, for a fair comparison.
- The website says "Battery Saver turns on while the device is unplugged." The code turns it on while you read a
  book with Quiet on; it has no unplugged check of its own, and that wording hasn't been tested on the tablet. It
  should say "while you read, with Quiet while reading on" until it's measured.
- Power off after a set time exists but ships switched off.
