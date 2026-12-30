<!-- SPDX-License-Identifier: AGPL-3.0-only -->
# Adaptive refresh on the Go 7

Open **E-Ink Settings → Device → Refresh** and enable **Adaptive**.
The switch appears when the bridge advertises `adaptive_mode_supported=1`.
It is off by default. Turning it on sets `adaptive_mode=1` and uses the
stock refresh profile in memory. Turning it off resumes the saved profile.
Existing app rules and button mappings stay in the settings file.

## App changes and Home

Adaptive tries to clear the previous image while the next app appears.
It allows one full GC16 submission on an eligible light transition. The
100 ms deadline starts at focus, or at release if Home took focus during
the bottom swipe. The bridge abandons that opportunity after 500 ms of
continued contact. A missed opportunity falls back to normal painting.

A launcher tap may change the display buffer just before focus. Compare
the source and incoming 8 × 8 block averages before accepting an early
frame. A pressed icon alone should never trigger the full pass.

For two seconds after the first large redraw, suppress redundant
automatic redraws. Preserve actual destination changes as partial
updates. A new touch or key ends the guard. Manual requests, repairs,
protected screens and pen input retain their own handling.

For large corrections, score the old and new tones in the grid. The
16 × 16 table in epdbridge contains differences in counts of drive
commands opposing the target direction for the two installed modes at
temperature band 8. Give disappearing dark edges extra weight. Choose
GLR16NM for a positive score and GC16 otherwise. The table estimates
which request to use. It cannot measure the ink left on the panel.

## Scrolling

During eligible vertical drags in light HD or Regal screens, use a
grayscale Regal partial for large shaded areas and keep fast A2 for
thin text. After release, allow the existing settle once changed frames
have been quiet for 120 ms. Use a GLR16NM partial for the first eligible
large settle. This schedules no additional clean. Grayscale scrolling
can trade motion speed for reduced cover residue.

## Go 7 results

In [30 matched touch transitions per mode](adaptive-benchmark/README.md),
Adaptive submitted the first large request earlier in every pair.
Four of 12 stock Home swipes produced two full requests. Adaptive
produced one on each swipe. Opening apps accounts for the tradeoff.
Adaptive sent a full request on 17 of 18 launches where stock used
partials. The measurements cover controller requests. Visible completion
time and residual ink still need a panel recording.

## Verification

Run `./gradlew test` in `apps/epdsettings`. From the repository root run
`sh tools/epdbridge/cleanbuild/test/run.sh`. In the Linux bridge builder
run `sh test/adaptive.sh` from `tools/epdbridge/cleanbuild`. The replay
substitutes a recording controller for the display ioctl.

On the panel, open a reader and a browser, swipe Home and wait three
seconds after each transition. Check for a missing or second flash, the
old image returning, and missing destination content. Compare a slow drag
and a fling on a cover grid and a text list. Check page turns, manual
clean, sleep and wake. Toggle off and confirm the previous profile returns.
Test both switch positions across reboot. A single recorded full request
does not prove a single visible pulse.
