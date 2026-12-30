<!-- SPDX-License-Identifier: AGPL-3.0-only -->
# Stock vs Adaptive on the Go 7

On every matched touch transition, Adaptive sent the first large display request earlier. On all 12 swipes Home it sent exactly one full request. Stock sent two on four of those swipes.

| 30 matched touch transitions per mode | Stock | Adaptive |
| --- | ---: | ---: |
| Median first large request | 278.2 ms | **43.3 ms** |
| Median last large request | 336.9 ms | **60.5 ms** |
| Transitions with a late full request | 12/30 | **0/30** |
| Transitions with two full requests | 4/30 | **0/30** |
| Total full requests | 16 | 29 |

**The tradeoff is at launch.** Stock handled all 18 launches with partial updates. Adaptive used a full request on 17 launches, so it used more full requests overall. One browser launch fell back to a partial after 295 ms.

These times measure controller submissions after the bridge detected focus. Only a panel recording can establish visible flashes, ghosting or when a page became readable.

## Where the difference came from

![Median time to the first and last large display requests by gesture. Values are in the table below.](timing.svg)

| Gesture | Trials per mode | First, stock | First, Adaptive | Last, stock | Last, Adaptive |
| --- | ---: | ---: | ---: | ---: | ---: |
| Open browser | 12 | 317.6 ms | 43.0 ms | 317.6 ms | 43.0 ms |
| Swipe Home from browser | 12 | 264.9 ms | 41.1 ms | 603.8 ms | 528.9 ms |
| Open Kindle | 6 | 257.2 ms | 54.8 ms | 257.2 ms | 60.5 ms |

**Home deserves a closer look.** On 11 of 12 swipes, Adaptive followed the early full request with a large partial. That explains why the last request still came about half a second after focus. The next test should check those partials for a visible second pulse or a return of the old screen.

## How to check the comparison

[Download the 72 trial summaries](trials.csv). Each row contains counts and relative times. Pair the rows by `block`, `position` and `gesture`. Filter out `kindle_home_key` for the headline table. Within each configuration, take the medians of `first_ms` and `last_ms`, count rows with `late = 1` and `full > 1`, and sum `full`. The first request was earlier in 30/30 pairs and the last in 28/30.

**Device and workload.** One Boox Go 7, BookedOS 1.1.12, Android 17. An instrumented build of [the Adaptive proposal](https://github.com/bookedos/bookedos-go7/pull/14) at [22e1c58](https://github.com/posabsolute/bookedos-go7/commit/22e1c587908a989830b8d88317fd69b40c93d573) ran both configurations. Stock used BookedOS with Regal app defaults and Auto on Home. Adaptive used the same preferences with the new policy enabled. The stock path can choose Auto. All 18 stock launches used an Auto partial.

We rotated the test order across three blocks. Each mode ran four browser round trips and two Kindle launches per block. We replayed touchscreen events, checked foreground windows before and after each gesture, and waited three seconds after input. Both configurations used the same instrumentation. These are repeated observations on one device.

**Separate Home key check.** A bottom swipe stayed inside the full-screen book during a pilot. We used the Android Home key for six returns per mode and kept them separate. Stock sent a full request on five returns, including one with two. Adaptive sent none on these key returns. They do not establish how a swipe from the book behaves.

**Definitions.** A large request covers at least 30% of the panel by rectangle area. `large_before` and `large_after` count these requests on either side of focus. First and last use only large requests after focus. A full request uses the controller's full update flag. `full` counts all full requests in the trial. `early` and `late` flag trials with a large full request before or from 100 ms after the later of focus and release. Key returns use focus. `accepted` counts successful submissions of any size. The controller accepted all 156 recorded requests across these 72 trials.
