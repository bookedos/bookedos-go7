<p align="center">
  <img src="branding/wordmark.png" alt="BookedOS" width="420">
</p>
<p align="center"><b>Community Driven Android E-Ink Experience</b></p>
<p align="center">
  <a href="https://bookedos.dev">bookedos.dev</a> &middot;
  <a href="docs/INSTALL.md">Install</a> &middot;
  <a href="docs/UPDATES.md">Updates</a> &middot;
  <a href="https://ko-fi.com/bookedos">Donate</a> &middot;
  <a href="https://github.com/sponsors/bookedos">Sponsor</a>
</p>

BookedOS is a free, open source Android 17 system for e-ink devices, built on LineageOS. **This repository is
BookedOS for the Boox Go 7** (7-inch, monochrome). Each supported device has its own repository under
[github.com/bookedos](https://github.com/bookedos); the Boox Palma follows. It replaces the device's stock software with a display engine that owns every screen refresh, its own Notes,
Reader and Keyboard, and everyday apps drawn for a black and white page. It needs no Google account and updates
itself with signed releases.

## What is inside

| Part | What it does |
|---|---|
| Display engine | Picks the e-ink waveform for every change, app by app: Auto, Fast, Quality, Page by page. Draws the pen's wet line straight into the panel, clears residue when you pause. |
| Notes | Handwriting with a predicted tail ahead of the nib, lasso, typed text, dark pages, and handwriting to text on the device. |
| Reader | Its own EPUB engine, OPDS catalogs and library loans, side-button page turns, a quiet mode while reading. |
| Feeds | An RSS reader laid out in pages like a book: full article text, a daily Edition, widgets, and sync with Feedbin, FreshRSS, Inoreader, Miniflux and others. |
| Keyboard | Redraws only the key you pressed and the letters you typed. Next-word suggestions, optional key click. |
| E-Ink Settings and Quick Panel | Refresh, light, warmth, buttons, pen and sleep, for the device or per app, one swipe from the edge. |
| Clock, Calculator, Files, Weather, Blocker | Everyday apps drawn for e-ink. |
| System updates | Signed updates over Wi-Fi or from a computer, with automatic undo if a new system fails to start. |
| App stores & microG | Installs F-Droid, Aurora Store and microG from their own servers, only if you ask. Nothing of Google's is in the image. |
| Installer | Backs up the whole device first, installs BookedOS, and puts the stock firmware back whenever you want. macOS, Windows, Linux. |

## Screens

Every screen is drawn for a black and white e-ink page: paging instead of scrolling, outlines instead of grey fills,
nothing that moves unless it has to. Most are screenshots from a Go 7 running BookedOS 1.0.1; Feeds, Weather,
Calculator, Clock and Blocker are the apps' own screen renders at the Go 7's size.

<table>
  <tr>
    <td align="center"><img src="docs/images/notes-page.png" width="260" alt="Notes: a handwritten checklist and a sketch"><br><sub>Notes</sub></td>
    <td align="center"><img src="docs/images/reader-page.png" width="260" alt="Reader: a page of Alice’s Adventures in Wonderland"><br><sub>Reader</sub></td>
    <td align="center"><img src="docs/images/reader-library.png" width="260" alt="Reader, Library: two books with covers and progress"><br><sub>Reader, Library</sub></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/images/keyboard.png" width="260" alt="Keyboard: typing into a note, with word suggestions"><br><sub>Keyboard</sub></td>
    <td align="center"><img src="docs/images/eink-settings.png" width="260" alt="E-Ink Settings: brightness, warmth, refresh, buttons and scrolling"><br><sub>E-Ink Settings</sub></td>
    <td align="center"><img src="docs/images/files.png" width="260" alt="Files: storage, folders, Recent, Bookmarks and Trash"><br><sub>Files</sub></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/images/browser.png" width="260" alt="Browser: an outlined address box and an ink rule under the bar"><br><sub>Browser</sub></td>
    <td align="center"><img src="docs/images/app-stores.png" width="260" alt="App stores & microG: choose what to install"><br><sub>App stores & microG</sub></td>
    <td align="center"><img src="docs/images/system-update.png" width="260" alt="System update: up to date, with Check for updates and Past updates"><br><sub>System update</sub></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/images/weather-now.png" width="260" alt="Weather, Now: temperature, conditions, the next hours and details"><br><sub>Weather, Now</sub></td>
    <td align="center"><img src="docs/images/weather-hours.png" width="260" alt="Weather, Hours: a 24-hour temperature chart with chance of rain or snow"><br><sub>Weather, Hours</sub></td>
    <td align="center"><img src="docs/images/weather-days.png" width="260" alt="Weather, Days: ten days with low to high bars"><br><sub>Weather, Days</sub></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/images/calculator-currency.png" width="260" alt="Calculator, Currency: a rate chart drawn in ink"><br><sub>Calculator, Currency</sub></td>
    <td align="center"><img src="docs/images/clock-stopwatch.png" width="260" alt="Clock, Stopwatch with laps"><br><sub>Clock, Stopwatch</sub></td>
    <td align="center"><img src="docs/images/blocker.png" width="260" alt="Blocker: blocked and allowed counts with the names behind them"><br><sub>Blocker</sub></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/images/feeds-home.png" width="260" alt="Feeds, Home: Edition, Unread, Today, Starred and folders"><br><sub>Feeds</sub></td>
    <td align="center"><img src="docs/images/feeds-list.png" width="260" alt="Feeds, Unread: a page of articles with summaries, 1 of 3"><br><sub>Feeds, a list</sub></td>
    <td align="center"><img src="docs/images/feeds-article.png" width="260" alt="Feeds: an article set like a book page"><br><sub>Feeds, an article</sub></td>
  </tr>
</table>

## Supported devices

| Device | Status |
|---|---|
| Boox Go 7 (7-inch, second generation) | Supported |

## Install

Read [docs/INSTALL.md](docs/INSTALL.md) all the way through first. In short: download the newest Go 7 installer from
the [releases page](https://github.com/bookedos/bookedos-go7/releases) and choose Install BookedOS. It backs up the whole device first, then erases it.
The newest release is a test release; downloads on bookedos.dev are paused while testers confirm it. Going back to stock is [docs/RECOVERY.md](docs/RECOVERY.md).

## Updates

Devices check for signed updates once a day on Wi-Fi (Settings > System > System updates). Devices already on
BookedOS can also be updated from a computer: see [docs/UPDATES.md](docs/UPDATES.md).

## Build from source

See [docs/BUILD.md](docs/BUILD.md).

## Contributing

Issues and pull requests are welcome: read [CONTRIBUTING.md](CONTRIBUTING.md). Security problems go to
[SECURITY.md](SECURITY.md), not to issues.

## Support the work

BookedOS is free and has no ads. If you use it and want to help pay for its development, the quickest way is
[a donation on Ko-fi](https://ko-fi.com/bookedos): once or monthly, through PayPal. With a
GitHub account you can also [sponsor on GitHub](https://github.com/sponsors/bookedos).

## Licence

BookedOS is free software: you can redistribute it and modify it under the terms of the GNU Affero General Public
License, version 3 only ([LICENSE](LICENSE)). Third-party components keep their own licences: see
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). The BookedOS name and logo are trademarks: see
[TRADEMARKS.md](TRADEMARKS.md).

BookedOS is an independent project. It is not made by, endorsed by or affiliated with Onyx International (Boox),
Google, or the LineageOS project.
