# epdbridge refresh inventory (read-only survey by a subagent, 2026-10-25)


**Source:** `tools/epdbridge/cleanbuild/epdbridge.c`. It is 10,564 lines and 917 KB, dated 25 Oct 15:30, the same time as `cleanbuild/epdbridge.new`. All `file:line` references point into this file unless another file is named.

**Other files read:**
- `tools/epdbridge/epdbridge.rc`
- `tools/epdbridge/epd.override.default`
- `tools/epdbridge/test/{run.sh,dark_host_test.c}`
- `tools/epdbridge/probe/*`
- `tools/epdbridge/build.sh`

Nothing was modified.

---

## 0. Things to know before designing on top

These are behaviours an adaptive layer would trip over. Each one is cited again in the sections below.

1. **The `wave_big` variable is always GC16 after `apply_mode`.**
   - `apply_mode` sets `wave_big = cfg_wave_big` (5448), then unconditionally runs `wave_big = WAVE_GC16;` (5462).
   - Code that wants the configured deep clean reads `cfg_wave_big` directly, with the pattern `cfg_wave_big > 0 ? cfg_wave_big : WAVE_DEEP_GC`. This is documented at 6614-6617 and used at 2493, 2507, 6487, 6617, 7516, 8355 and 8685.
   - `refresh(wave_big,1)`, which is used by the periodic clean, `want_full`, the sleep picture and the verify repair, therefore sends **GC16**.
   - A `--wave-big` value given on the command line (9423) is likewise overridden the first time `apply_mode` runs.

2. **Two configuration fields per key, but no defaults reset for many keys.**
   - `load_conf` puts back only a listed subset of keys before re-parsing (3731-3758).
   - Every other key keeps whatever value it was last given until the daemon restarts. Section 5 marks which keys are which.

3. **Most of the dark-theme machinery is off in the compiled defaults.** It is gated on:
   - `cfg_dark_ring` (default 0, 1405)
   - `cfg_dark_gld` (0, 905)
   - `cfg_dark_sys` (0, 931)
   - `gld16_loaded()` (8100: checks the waveform file `/waveform/eink_waveform.wbf`)

   The repo template `epd.override.default` turns `dark_gld`/`dark_ring`/`dark_req`/… on. Whether the device's real `/data/local/onyx/epd.override` matches that template, and which keys the E-Ink Settings app writes, cannot be told from the code.

4. **`lock_page_start` calls itself.**
   - 2934: `static void lock_page_start(void) { if (cfg_lock_page) lock_page_start(); }`
   - It is infinite self-recursion when `cfg_lock_page=1`, which is the default.
   - Older copies show that every `system("... am start ... .LockActivity ...")` was replaced by `lock_page_start()`, including inside the new function. Compare `epdbridge.c.before-press:1456` with `epdbridge.c.bak-buttons:1334`.
   - What the compiled binary actually does here (a loop, or the call optimised away) is not visible from the source. It may be harmless in practice, but it is unverified.

5. **Dead code.**
   - `upd_start` (5559) and `guard_start` (5769) are never called.
   - The update worker and the scheme guard therefore never run. `cfg_worker` only feeds a stats field.
   - `pool_start` runs only when `ink_drive=1` or during stress tests (1963, 6051).

---

## 1. Main loop (`main`, 9406-10564)

### Startup (9406-9459)

1. `ra_ini_mount()` (9408).
2. Command-line flags (9413-9425).
3. Log redirection: stderr is pointed at `/dev/kmsg`, with `printk_devkmsg=on` (9428-9430).
4. `open_all()` retries once a second until it succeeds (9431).
5. Watchdog `alarm(45)` (9432).
6. `boot_hold` is set when `sys.boot_completed` is not yet 1 (9433).
7. DRM plane and CRTC enumeration (9436-9446).
8. `CMD_SCHEME` is set to `scheme` (9451). The default is `scheme = 1` (198). The comment there says "level 2", but the value is 1, which is `SCHEME_QUEUE`.
9. Touch enable is written (9452).
10. `load_conf(); vblank_tick(); deep_state_restore(); gms_doze_tick(); apply_mode(mode_default); keys_open(); uinput_open(); state_write();` (9453).
11. The `night_probe` and `state_poller` threads start (9456-9457).
12. `refresh(wave_big,1)` (9459).

### Cadence

| Item | Value | Where |
|---|---|---|
| Busy pass | `poll_ms` = 12 ms (CLI `--poll` only) | 199, `idle_wait_ms` 1286 |
| Idle, display on | 40 ms; `idle_ms` key (12..60) only lengthens it once hands have been quiet for 2 s and `idle_ms > 40` | 1286-1291, 10525-10531 |
| Display off | 120 ms | 1288 |
| Idle condition | `!dirty && (!pending ‖ dark_quiet) && !t_down && !pen_down && !pen_hover && t-last_frame>2.0 && t>=busy_until && !STROKING` | 10525 |
| Waiting | `poll()` on pen, touch and key fds. Input wakes the loop at once and drains touch/pen without re-running the DRM scan | 10505-10560 |
| Ticks | One tick per pass. A long idle wait is converted into 40 ms-equivalent ticks; `TICK_DUE(n,off)` | 9460-9466, 10325-10327, `tick_due` 1295 |
| `TICK_DUE(8)` (~0.1 s) | `boot_completed`, `frontlight_tick`, `charger_tick`, `sf_overlays_tick`, `fb_dump` | 10328 |
| `TICK_DUE(80)` (~1 s busy, ~3.2 s idle) | Watchdog re-arm; `load_conf`; `vblank_tick`; `gms_doze_tick`; `foreground_tick`/`screen_state_tick` (only when the event feed has been silent for more than 3 s); `health_tick`; `first_boot_defaults`; `anim_off_tick`; `theme_tick`; `services_tick`; `pen_stats_tick`; measure/stress | 10352-10372 |
| `TICK_DUE(80,40)` | `text_settings_tick` | 10373 |
| `TICK_DUE(40)` | `trigger_tick` (the Clean tile's file) | 10497 |
| `TICK_DUE(2400)` | Re-open `/dev/kmsg` | 10353 |

### Order of work in one pass

1. **DRM scan (9475-9482).** `DRM_IOCTL_MODE_GETPLANE` on every plane and `GETCRTC` on every CRTC. `changed = 1` when any `fb_id` differs from the stored `pfb[]`/`cfb[]`.
2. **Pen drain:** `pen_tick` → `apply_mode` (9488).
3. **Content probe on the keyguard and our own pages (9501-9516).** These pages recompose into the same buffer, so the code hashes every 8th pixel of the plane instead. Interval is `probe_interval` (1298): 0.25 s, or 1 s after 6 s with nothing happening.
4. **Screencap probe on our own pages (9522-9527):** at most every 0.5 s, only around a touch or a config change.
5. `gate_tick`, `pad_rect_tick`, `cut_set(cfg_cut_normal)`, `touch_tick`, `plot_flush`, `pen_tick` (9528-9553).
6. **Frame path (9555-9708)**, when `changed && !first`:
   - Blink filter (9565-9580): a small rectangle whose hash returns to the state of two frames ago is a cursor blink and is ignored.
   - Otherwise `dirty=1; burst++; last_frame=t; burst_t0` is set on the first frame (9582-9583).
   - Then `pre_wipe_try`, `dark_early_try`/`light_early_try`, `pen_pump`, `plot_flush`, and the `qreq_frame`/`dry_frame`/`want_full 2→1` updates (9584-9587).
   - Then the live-paint decision (section 2).
7. Pen-up passes: `pen_pause_full` (9731), dry stroke (9740), stroke cleanup (9754).
8. Deferred jobs: `app_second` (9869), ink-reset step 2 (9875), `pre_wipe` second half (9893), `light_second` (9922), `box_flash` rest (9942), held tap partial (9952), `dark_early` clean (9960), `light_early` clean (9977), `dark_check` (9988), `light_check` (10006), `light_retry` (10021), `late_full_at` repaint (10026), `settle_retry` (10037), hold expiry (10043), unlock hold (10044-10059).
9. `verify_tick` (5682), `sc_tick` (8593), `secure_tick`, `dark_clean_tick` (8210), `tapcheck_tick` (8527) (10060-10064).
10. `secure_look_at` and `sc_recheck_at` turn a settle with no frames into a settle (10076-10083).
11. **Settle (10084-10324).** See section 2.
12. Housekeeping by tick (above); `events_tick`, `keys_tick`, `buttons_tick`, `cover_tick` (10348); enhancement invert (10351); `sleep_tick`/`shutdown_tick` (10374); wake retries (10377-10381); boot-logo pushes (10389-10426).
13. **Whole-screen clean block (10427-10491):** `want_full`, `want_clean`, `a2_due`, `idle_clean_due`, `wf_overdue`, `wake_now`.
14. `cut_restore_at` (10492); `home_shade_fix` (10493).

### State variables that drive it

| Variable | Line | Meaning |
|---|---|---|
| `dirty` | 157 | Frames arrived since the last settle |
| `burst`, `burst_t0` | 157, 162 | Frame count and start time of the current burst |
| `last_frame` | 157 | Time of the last plane flip |
| `pending`, `rx`/`ry`/`rw`/`rh` | 7115, 190 | A detected but undrawn change rectangle (`detect_merge` 7116) |
| `busy_until` | 140 | Software gate; set from `wave_gate` and opened early by `gate_tick` |
| `last_live`, `last_sent`, `last_sent_fr`, `last_sent_fb` | 9468, 162, 572, 1233 | Last live paint and last send (time, frame counter, buffer) |
| `settles`, `paint_settles` | 9468 | Settle counters; `paint_settles` drives the periodic clean |
| `want_full` | 486 | 1 = whole-screen repaint due; 2 = wait for a frame first |
| `want_clean`, `switch_full_next`, `late_full_at`, `wake_flash` | 485, 607, 259 | Pending cleans and repaints |
| `hold_until`, `hold_paint_on_expiry`, `bar_hold_until`, `switch_quiet_until`, `switch_hold_until`, `unlock_hold_cap` | various | Holds |
| `settle_ms` (180), `burst_ms` (150), `burst_full` (60), `anim_frames` (10), `dark_settle_ms()` (6509), `light_quiet()` (6510), `burst_gap_quiet()` (563) | — | Timing inputs |

---

## 2. Change detection and the update decision

### Frame detection

- **Plane flips:** `GETPLANE`/`GETCRTC` `fb_id` changes (9475-9482). The plane id comparison is the only per-frame signal.
- **`fb_open` (7007-7076).**
  - Finds the plane with a full-size 32-bpp framebuffer, calls `GETFB`, then `PRIME_HANDLE_TO_FD`, then `mmap`.
  - Keeps up to 4 mappings in `fbc[]`.
  - `fb_keep=1` keeps the GEM handle open and identifies a buffer by its GEM name (7027-7043, 7055). The reason is in the comment at 1021-1027: a reused handle number makes PRIME return the previous dma-buf.
- **`detect_region_fb` (7079-7113).**
  - Computes 8×8 block luma means of the plane into `cur_blk`. With `fb_inval`, the cache is cleaned and invalidated for each row first (`cache_flush_inval`).
  - Compares against `prev_blk` with a threshold of more than 6.
  - Writes the bounding box into `rx..rh`.
- **`detect_region` (6799):**
  - With `regions=2` (the default) it uses the plane.
  - With `force_sc` it uses a screencap, via `screencap_grid2` (6685, `popen("/system/bin/screencap")`, rotation-aware). This also keeps the picture in `sc_pix`.
- **`detect_merge` (7116):** unions a new change with the pending one.
- **Asynchronous screencap `qcap_*` (2155-2194):** a thread fills `qcap_pix` (`qcap_state` 0/1/2/-1). It is used by:
  - ring requests (2339)
  - `early_cap` (10129-10137)
  - `dark_fast` (7546)
  - the `light_fast` and `ink_fast` captures
- **`plane_trusted()` (6378):** `plane_trust && fb_keep && !in_keyguard && !own_ui && !secure && !screen_off && !sleeping`.
  - When trusted, the settle's screencap cross-check runs once every `sc_trust_s` (30 s) instead of once a second (10267).
  - The dark clean also stops waiting for a capture (8317, 8322).
- **Cross-checks:**
  - Settle screencap cross-check (10227-10314).
  - Tap check, for the reader only: references at 0.6 s and 1.5 s after a finger lands (2666, 8527-8591).
  - `sc_recheck` (10080).
  - `page_narrow` against `page_ref` (10268-10275).
  - `phantom_settle` (1268) and `own_call_settle` (1278) suppress screenshots for flips that the daemon's own drive or its own SurfaceFlinger call caused.

### Live (in-motion) paint (9595-9706)

**When it can fire.**
- `live_now = live_updates ‖ (anim_assist && burst>=anim_frames && …) ‖ !booted` (9595).
- Our own pages paint live under the finger (9604-9610).
- `switch_quiet_until` suppresses it (9606).

**Pace.**
- `t-last_live > live_every`, where `live_every` is `burst_ms`, or `web_gate_ms` in web mode (9609).
- Also requires `t>=busy_until && !driver_busy(t)` (9627).

**Waveform choice.**
- `wave = small ? wave_small : (live_updates ? wave_live : wave_small)` (9647). "Small" means under 1/50 of the screen.
- Two-tone is downgraded to `wave_small` when no finger is moving (9657).

**Held for the settle instead (9668-9684):**
- `light_hold`: the launcher, or an edge gesture, on a light screen.
- Launcher, not small.
- Wide (at least 1/3 of the screen), finger off, burst under 1 s.

**Send:** `refresh(wave,0)` (9687).

**Never-settling apps:** an `a2_full` mid-burst cleanup after 4 s of two-tone painting (9619).

### Settle (10142-10324)

**Entry condition.**
- `dirty && !STROKING && !dc_stage && !own_scroll_hold && !writing_now`
- and (`t-last_frame > dark_settle_ms()`, which is 100 ms on the keyguard) ‖ `never_settles` (more than 1.2 s of frames with hands off, 10084) ‖ `typing_due` (10094-10100)
- and `t>=busy_until && !driver_busy(t)`
- and not waiting on `early_cap` (10142-10143).

**`dark_settle_ms()` (6509):** `cfg_dark_settle_ms` (60) on a dark-theme screen with `dark_fast` on, otherwise `settle_ms`. It is shortened by `smart_wait`, which uses 2.5 × the burst's own frame gap, with a 35 ms floor (`burst_gap_quiet` 563).

**Branch order:**
1. The app's own ring request is waiting (whole page, or `app_box_waiting`): stand aside (10180).
2. `cleanup_due` while hands are still on: `a2_deferred++` (10183).
3. `cleanup_due` or the periodic `paint_settles % clean_period == 0`: `refresh_union_full(cleanup_due)` (10190, function at 8923).
4. `a2_dirty` with a union: `wave_small` partial of the union (10191-10197).
5. Keyguard: whole-screen `wave_small` partial (10204).
6. Reader `ring_picture` covers the change: skip and restore `page_ref` (10205-10212).
7. Plane diff found a change (10213-10225), sub-branches in order:
   - `light_sys_wants` → `light_sys_send` (6601)
   - `switch_full_next` → `light_sys_send`, or `refresh(wave_big,1)`
   - `ink_window` → `ink_reset_start`
   - `dark_overlay_try` (7534)
   - otherwise `refresh(wave_small,0)`
8. No plane change: screencap cross-check, with phantom / own-call / secure / trust / recheck handling, paint-in via `sc_paint_box`, then the same light/ink/tap-band/dark/`refresh` choices (10227-10314).

**After the send:** `dirty=0; burst=0; last_live=0; switch_quiet_until=0` (10316-10323).

### The send functions

**`refresh(wave, full)` (6313-6367).**
- Returns -2 when `t<busy_until`.
- A non-full, whole-screen send goes out as `bands` (8) horizontal strips (6316-6364). On a dark page or a dark-theme screen it first paints the compositor's picture in. A switch from a dark page to a light screen becomes one GC16 full instead.
- Sets `busy_until = now()+wave_gate(wave)` after the strips.

**`refresh_rect(wave, full, l,t,w,h)` (8668-8917).** This is the single funnel for almost every update. In order:

| Step | Lines |
|---|---|
| `panel_final` → -3 | 8669 |
| Tap-band hold | 8679 |
| `switch_one` hold of partials for 1.5 s after a dark-theme switch; schedules the one deep clean | 8680-8689 |
| Notes-app follow-up after its flash-clean goes out full mode (`rc_l`) | 8693-8698 |
| GC16 → REGAL for darkened text pages | 8699 |
| `update_mode = full`; `temp` = 0x1000 (ambient) for wide boxes, else 40; `marker++`; 0x8000 for REGAL; dither flag 0x2000 | 8700-8706 |
| Darkness / mono pixel edits (`dark_rect` / `mono_rect`) | 8727-8732 |
| Refusal (-3) when `screen_off`/`sleeping`/`hold_until`/`boot_hold` | 8713 |
| Status-bar strip hold | 8720 |
| All-white frame over a dark page held back | 8737-8740 |
| **Dark ring block** (only with `cfg_dark_ring && gld16_loaded()`): decides `dark_now` from the plane, the ring overlap or a fresh `qcap`; converts stock sends over dark content to request 8 (8798); app whole-page request upgraded to `dark_clean_req`/`dark_up_req` (8810-8829); `ring_paint` | 8743-8836 |
| `deep_cut` for the daemon's own DEEP_GC (`light_sending`) | 8837-8839 |
| **`ioctl(ebc, CMD_UPDATE, &u)`** | 8840 |
| Afterwards: `glass_from_plane` (8841), `ring_restore`/`mono_restore` (8843-8844), `ring_note`/`dark_page_mode` (8847-8851), source classification `src` (8852), `ebc_frames`, `send_trace` (8854) | — |
| On success: `last_sent*`; dark-clean scheduling for the reader (8866-8900); `gate_arm` (8902); `vfy_*` (8903); supply-cut `sc_register` (8905); residue bookkeeping — full clears `a2_dirty`/`ux0`/`gx0`/`a2_ghost`, partial `union_add`s, two-tone partial sets `a2_dirty`/`a2_ghost` and `box_add(gx…)` (8907-8908) | — |
| Gate: `wave_gate`, ×0.5 for partials under 1/4 of the screen, 1.3 s for a whole-screen full (0.7 for GLD16); `busy_until` set only when there is no explicit rectangle | 8911-8914 |

**`wave_gate` (6279-6300).**

| Wave | Gate |
|---|---|
| Pen wave while the pen is down | `max(pen_gate_ms, wave_ms)` |
| DU (1) | 0.24 s (`web_gate_ms` in web mode) |
| A2 (4) | 0.16 s |
| REGAL | 0.34 s |
| GC16 | 0.48 s |
| Everything else | 0.75 s |

**Pacing helpers.**
- `wave_ms` (822): measured milliseconds per mode.
- `frames_for` (5681): DEEP_GC = `deep_frames()` (45 minus the cut), A2 = 8, DU = 16, REGAL = 23, otherwise 29.
- `gate_tick` (5732-5756): opens `busy_until` early once the frame counter has advanced by the expected count. A cut cleanup is re-booked.
- `driver_busy` (5657): `epdctask_status==11`.
- `verify_tick` (5682-5714): a settled partial that was cut by a landing frame is re-sent; the second miss goes out full mode with `wave_big`.

**Other `CMD_UPDATE` sites:**

| Line | Purpose |
|---|---|
| 1592 | `plot_ioctl`, pen tiles |
| 2998 | `final_update`, power-off |
| 5522 | `upd_worker`, dead |
| 5765 | guard, dead |
| 6055, 6122 | stress / measure |
| 7154 | `draw_sleep_image` |
| 7249, 7256 | `src_probe` |
| 8080 | `dc_pass`, dark clean passes |
| 8153 | `dark_wipe` |
| 8229 | greys pass, request 15 |
| 8257 | settling push, request 8 |
| 8363 | dark clean, one update |
| 9225 | charge screen |

### Waveform / request numbers

`wave_ok` (126) accepts 1..12 and 255 for the `wave_*` keys. `dark_req` accepts {2,5,7,8,15}, anything else becomes 6 (3509). `dark_clean_req` accepts {2,6,7,8,12}, anything else becomes 0 (3515). `dark_up_req` accepts {2,6,7,8}, anything else becomes 0 (3535).

| Req | Name in code | Meaning and measured cost |
|---|---|---|
| 0 | (INIT) | Panel reset: B/W/B/W ending white, 75 frames, 0.93 s. Used by `light_clean=3` (6619) and `app_reset` (2494) |
| 1 | `WAVE_A2` (really **DU**) | Two-tone, 16 frames / 184 ms (13 frames / 149 ms at cut 3). The live waveform, `dark_early`/`light_early` (8189, 8205), ink-reset step 1 (6548), logo band (10410) |
| 2 | `WAVE_GC16` | 29 frames / 335 ms. Default `wave_small`, `light_sys` second pass, `box_flash` rest |
| 3 | `WAVE_GC4` | 330 ms (not used by default) |
| 4 | `WAVE_A2_REAL` | Real A2, about 8 frames / 103 ms at cut 3, 31.5 frames / 405 ms at cut 0. Pen default (656), `fling_wave=4` (7479) |
| 5 | `WAVE_REGAL` | 23 frames / 266 ms, with flag 0x8000 (8702) |
| 6 | `WAVE_REAGL` / `WAVE_GLD16` | Dark-mode table in slot 5 through the kernel's regal path when the modified waveform file is loaded; a GC16 fallback otherwise. `dark_req` default 6 (1407) |
| 7 | (slot 3 under v0x19) | The "uniform" dark clean table; `dark_clean_req=7` in the template |
| 8 | `WAVE_DU4` / dark slot 7 | Quiet dark table, plain 4-bit path. Stock sends over dark content become 8 (8798); settling push (8256); `dark_every` alternation (2487) |
| 9, 10, 11 | REAGL_PLUS, (10), GCC16 | Exposed, about 350 ms. A comment says DEEP_GC is "file mode 10" (1063) |
| 12 | `WAVE_DEEP_GC` | 45 frames / 533 ms, trimmed by `deep_cut` (839, 1126). The "stock deep clean": `cfg_wave_big` on the device, `light_sys`, `pre_wipe`, app CLEANs, `dark_switch_deep`, `switch_one` |
| 15 | (GLR16NM, slot 9) | Greys-only pass: greys driven, black and white silent (8228) |
| 255 | `WAVE_AUTO` | Resolves to GC16 |

**Defaults by role:**
- `wave_live`, `wave_small`, `wave_big` (3241): `WAVE_A2`, `WAVE_GC16`, `WAVE_GC16`.
- Overridden per mode in `apply_mode`.
- `pen_wave()` is `cfg_wave_pen`, or A2_REAL.

**The "full" flag** is `update_mode` 1 (`UPD_FULL`): every pixel in the box is driven, which is the flash. A partial (0) drives only pixels the driver believes have changed.

**`cut_frame_num`** (`/sys/class/sepdc/debug/cut_frame_num`, `cut_set` 2651):
- `cut_normal` (0) at rest.
- `cut_stroke` (5) while plotting.
- 3 for the early, fling and `dark_early` paints.
- `deep_cut` for the daemon's own DEEP_GC passes.

---

## 3. Implicit activity classification that exists today

### Per-app modes (3274-3297, `apply_mode` 5379-5463)

| Mode | `live_updates` | `wave_live` | `wave_small` |
|---|---|---|---|
| quality (default, `mode_default`) | 1 | GC16 | GC16 |
| fast | 1 | DU | GC16 |
| a2 | 1 | DU | DU |
| regal | 0 | REGAL | REGAL |
| web (`web_mode`, gate `web_gate_ms`) | 1 | DU | GC16 |
| reading | 0 | GC16 | GC16 |

**Overlays applied in `apply_mode`, in order:**
1. `live=0` turns live off. `live=1` cannot force it on (5408).
2. A `drag=<pkg>:settle` rule, or the owned (notes) app, turns live off (5409-5411).
3. Keyguard: live off, `wave_small = DU` (5415).
4. Our own pages: live off, `wave_small = GC16` (5427).
5. `STROKING`: `live_updates = !PLOTTER_OWNS`. Without `ink`, both waves become `pen_wave()` (5432-5445).
6. The `cfg_wave_*` keys override (5446-5448).

**Which mode an app gets** (`handle_event` WINDOW, 4144-4147):
- A matching `app=<pkg>:<mode>` rule; otherwise `mode_default`.
- No rule and `browser_pkg` (chromium or gecko data directories, 3238, 4867-4905): web.
- No rule and the reader: reading (3290).
- The owned app always gets fast.
- `foreground_tick` is the polled fallback.

### Hard-coded package roles

| Role | Packages | Where |
|---|---|---|
| `owned_pkgs` (pins its own refresh, writing, wave settings) | `com.bookedos.inknotes` | 3659; `owned_apply` 3671-3703, pinned values 3685-3689 |
| `selfclean_pkgs` (no periodic clean; its own ring cleans) | `com.bookedos.reader` | 3663, 10175 |
| `tapcheck_pkg` | reader | 598 |
| `reading_pkg` | reader | 3290 |
| `light_sys_pkg` | launcher3, settings, epdsettings, clock, systemui, android, permissioncontroller, packageinstaller, intentresolver, documentsui | 1342-1350 |
| "launcher" | `strstr(fg_pkg,"launcher")` | 9672 |
| Keyboard | name contains inputmethod / .ime / keyboard and class is not an Activity | 4100 |
| Our own UI | `com.bookedos.epdsettings` | 5421 |

### Typing (`type_live`/`type_ms`, 10085-10100)

- `kb_up = ime_was_up && type_down_low`.
- `typing_due` forces a settle once `type_ms` has passed in the burst, given two keys in a typing rhythm.
- While `keys_now`: no dark paint-and-clean, and no count toward the periodic clean (10148, 10323).
- Closing the IME → `clean_after_ime` (4104-4106).

### Fling / web

- `fling_du` (1041-1043, 7469-7484): only in `MODE_WEB` on a dark page. While the page keeps moving it sends A2 or DU paints at most every `fling_du_ms`, then the clean it is owed (`fling_owed`, 8211-8217).
- `finger_motion()` (2731): down and moved, or moved within the last second.
- Edge gestures (`t_edge`, `edge_gesture` 1368).

### Pen / ink

- `STROKING` (1566) and `PLOTTER_OWNS` (1570).
- Plotter: `plot_flush` (1949), tiles `TILE` (32), `plot_ioctl` (1581).
- `pen_tick` (2733); pen-up stroke cleanup (9754-9867), with `pen_quiet` coming from `ink_settle_s`/`ink_hover_s`.
- Dry stroke (`dry_*`, 2135, 9740).
- `pen_pause_full` union `pz_*` (1518, 9731).
- Notes app's flash-clean follow-up `rc_*` (2363, 8693).
- `writing_now` hold on the settle (10124).

### Dark theme

| Path | What it does | Where |
|---|---|---|
| `night_theme` | From the NIGHT event (4033) and `night_probe` (9383) | — |
| `sys_dark_on` | `dark_sys && night_theme` | 7691 |
| `sys_dark()` / `sys_dark_clean` | Whole-screen grey clean instead of a flash | 7695-7705 |
| `dark_page_mode` / `dark_fg` | Set by whole-page dark sends | 8851, 8381 |
| `dark_overlay_now2` | Row-band count (at least 9 bands means a new screen); `dark_tiers` (white leaving under `tier_quiet` = ordinary partial, else boxed dark clean); smart-wait tap hold; fling; `dark_switch_deep`; `leave_clean`; `reader_turn_plain` via `turn_hint` | 7441-7530 |
| `dark_overlay_try` | Plane path; `dark_fast` | 7534-7557 |
| `dark_clean_tick` | One update, or 4 passes when `dark_gld` is off; greys pass (15); settling push (8); `fling_du` clean | 8210-8519 |
| `dark_early` / `light_early` | First big frame after a tap or switch sent in DU | 8178-8209; armed at 4154; cleaned at 9960/9977 |
| `dark_wipe` | Off by default | 8133-8162 |
| `switch_one` | Hold partials 1.5 s after a switch, send one deep clean | 8680 |
| `dark_switch_deep` | — | 7515, 8354 |
| Greys pass: `dark_greys`, `app_greys`, `sys_greys` | — | 8387 |

### Light theme (by day)

| Path | What it does | Where |
|---|---|---|
| `light_sys` | Clean on big changes in system screens, the shade, or `light_app()` | `light_sys_wants` 6406, `light_scope_now` 3282, `light_app` 3276 |
| `light_all` | Tap within 3 s, or switch | `light_tap_at` 2667, `light_fg_at` |
| `clean_tiers` | Dark-to-light pixel count vs. glass: < `tier_quiet` = GC16 partial; < `tier_one` = one GC16 full; else the two passes | 6621-6645 |
| `box_flash` | Flash only the changed box, rest painted later | 1130, rest 9942 |
| `light_clean` 1/2/3 | Deep / deep + GC16 / INIT + GC16 | 6617-6662 |
| `light_one_deep` | — | 6407 |
| `second_fast` | — | 9923 |
| `light_fast` | — | 6607 |
| `pre_wipe` | Only when `light_early` is off | 6476-6498 |
| `flash_changed`=2 ink reset | — | 6520-6599 |
| `light_check` / `light_retry` | — | 10006, 10021 |
| `app_light` | Reader/notes CLEANs sized to the change | 2506-2519 |
| `app_second` | GC16 full after an app's deep clean | 2539, 9869 |
| `app_reset` | — | 2494 |

### Launcher / gesture / shade rules

- Launcher and gesture live holds (9668-9684).
- Shade leaving → `switch_full_next` (4135).
- `home_shade_fix` (10493).
- Arriving on our pages → `switch_full_next`; leaving them → `late_full_at` (4150-4151).
- Our Quick Panel draw (4131).

### Keyguard / lock page

- `in_keyguard` → content-hash probe; 100 ms settle; whole-screen `wave_small` (DU) partial every settle (10204).
- `keyguard_mono`/`mono_cut` thresholding (8727).
- Unlock hold until the home screen has drawn (10044-10059).
- `boot_hold` with logo pushes (10389-10426).
- `lock_page` (692) — see item 4 in section 0.

### Sleep / wake

- `begin_sleep_for` (4270): purpose 1 sleep / 2 restart / 3 power-off / 4 shutdown / 5 timeout bounce. Starts SleepActivity.
- `sleep_tick` (4284): `refresh(wave_big,1)` (so GC16); `sleep_twice`; `sleep_note`.
- `begin_wake` (4180), `wake_release` (4202, sets `want_full=2`).
- `wake_clean` / `wake_flash` (10468).
- Extreme sleep: `deep_sleep_tick` (396), `sleep_fast` (403), `deep_leave` (383).
- Turn-off: `off_tick` (425).
- Wake alarm thread (337).

### Update-ring protocol (2070-2545)

**Location.** File `/data/user_de/0/<fg_pkg>/files/epd_ring`.
- Magic `0x52445045` ("EPDR"), 256 slots.
- Slot struct `{u16 x,y,w,h; u8 wave,flags; u16 seq}`.
- The app writes `head`; the daemon persists `tail_seen` in the file.
- The ring is attached for the foreground app only (`ering_attach` 2260) and drained in `pen_pump` (2918).

**Flag bits:**

| Bit | Value | Meaning |
|---|---|---|
| 0 | 1 | Flash-clean (full) when `wave==GC16` → `qreq_full`, sent with `cfg_wave_big` (DEEP_GC). The app's "CLEAN" (2345, 2493) |
| 1 | 2 | Dry stroke box → pen-up pass (2327) |
| 2 | 4 | Dark clean box → `dc_*`, run by `dark_clean_tick` (2313) |
| 3 | 8 | With bit 0: SCRUB (erase / lasso) → `rc_*` follow-up. With an empty box and no bit 0: page-turn announcement → `turn_hint_at` (`ring_turn_hint` 1340) |
| 4 | 16 | Picture supplied in `epd_page` (16-byte "EPDP" header + RGBA); painted into the plane, then the file is unlinked (`ring_pic_paint` 2368) |
| 5 | 32 | Reset (INIT) on light pages (`app_reset`) |

**Wave byte:**
- 0, `A2_REAL`, or the pen's two-tone wave → tile path (`tile_eager`).
- Anything else → quality request (`qreq_*`); the "better" wave wins (2344). Wave 6 is the dark turn (2487).
- Sent by `ering_quality_tick` (2388-2545): it waits for the plane to change, the picture to arrive, or 1.5 s.
- No literal "TEXT" or "FLASH" constants exist in the C. "TEXT" appears only in comments (2115, 2477: a GC16 picture request stays partial).

---

## 4. Ghosting control as it exists

**Residue boxes.**
- `ux0..` (145): union of partials since the last full pass.
- `gx0..`, `a2_ghost` (146): box drawn two-tone.
- `a2_dirty`, `a2_first_at` (141).
- Maintained in `refresh_rect` (8907-8908) and the plotter (2060).
- Cleared by full sends, `refresh_union_full` (8940) and `sys_dark_clean` (7704).

**`refresh_union_full(only_two_tone)` (8921-8942).**
- Paints the compositor's picture in first.
- Sends `wave_big` (GC16) full over the union; the whole screen once it covers 95% or more.

**Periodic clean (10173-10190).**
- `clean_period` is 8 on our own pages.
- Otherwise `full_every` when it is above 0; 0 when it is below 0.
- Otherwise 10 when neither the live nor the small wave is two-tone, or the page is darkened (`cur_dark>0`).
- Otherwise 0.
- The reader gets 0.
- Counted in `paint_settles`; typing settles do not count.

**`cleanup_due`** = `a2_dirty && (a2_full ‖ burst>=burst_full) && !ink_recent`, deferred while hands are on (10164, 10183).

**Idle / switch cleans (10427-10491):**
- `want_clean` from `clean_on_switch` (4149), dropped when there is no residue (10437).
- `idle_clean_s` after a scroll (10445).
- `a2_due`, `want_full` (overdue after 1.5 s), `wake_now`.
- Dark theme → `sys_dark_clean`.

**Dark ring** (`ring_paint` 7569 onward; `ring_note`, `ring_prev`, `ink_seen` 1399-1405; `ring_restore` 7559):
- Ring radius R comes from `dark_ring`, or `dark_clean_ring` for cleans (`ring_seed_all`).
- `ring_marks=0` (the default since 2026-10-18) forces R to 0, so nothing is painted (7572).
- `ring_marked` (8847).

**Dark clean.**
- One update with `dark_clean_req`, or `dc_req`, or `dark_req`; whole screen when `dark_clean_whole` (8292-8388).
- The 4-pass DU/A2/GC16/GC16 variant runs when `dark_gld` is off (7880-7936, `dc_pass` 8041).
- Settling push (918, 8243).
- `clean_sent_at` de-duplication (8334).

**Other controls:**
- `deep_cut` (1121-1126, 8837): trims DEEP_GC frames on the daemon's own passes.
- `leave_clean` (1160-1164, 7519): reader dark page → system screen gets the reader's clean plus the greys pass (1), or the deep clean (2).
- Ink-risk ledger `ink_risk` (1107-1112, `glass_from_plane` 6446).
- `verify_tick` repair escalates to full when `a2_ghost` (5710).
- `gate_tick` re-books a cut cleanup (5748).
- Supply-cut guard re-sends (`sc_*` 7838-7880, `sc_tick` 8593; `km_parse` reads driver kmsg lines 4235).

---

## 5. Configuration

### Loading

- **Files, in order** (`load_conf` 3705-3789):
  1. `APP_CONF` = `/data/user_de/0/com.bookedos.epdsettings/files/epd.conf`; fallback `APP_CONF_OLD` (`/data/media/0/Android/data/.../epd.conf`); then `CONF_FILE` `/data/local/onyx/epd.conf` (3245-3247).
  2. `OVR_FILE` `/data/local/onyx/epd.override` is layered on top (3649, 3746).
- **Change detection:** mtime (seconds and nanoseconds) and size of both files (3723-3725). A change in the override also resets the measurement rings (3729).
- **Cadence:** `TICK_DUE(80)`, about 1 s busy and 3.2 s idle (10355).
- **After every reload:** `owned_apply()` re-pins the notes app's settings; `apply_mode(fg_mode)` (3785-3788); `sleep_alarm_start/arm`, `enh_resolve`, nib tables.
- **Format:** one `key=value` per line, `#` comments, 256-character lines, unknown keys ignored (3402-3408).
- **Removed-key rule.** Only the keys reset at 3731-3744 (and the `sleep_keys_seen` set, restored after parsing at 3750-3758) go back to their defaults when a line is removed.
  - Every other key keeps its last value until restart. These are marked **S** (sticky) below; reset keys are marked **R**.
  - `ra_ini` is read separately, only at start, from the override (9398-9405).
- **The daemon writes the app's `epd.conf` itself:** `conf_set("cold"/"warm")` from the buttons (4473, 4604, 4607). The `warm` key also writes `/data/local/onyx/warm` (3632).

### Refresh core

| Key | Default | R/S | Meaning |
|---|---|---|---|
| `mode` | quality | S | Device default mode |
| `app` | — | R | `pkg:mode` rule |
| `settle_ms` | 180 | S | Quiet before a settle |
| `burst_ms` | 150 | S | Live paint pace |
| `full_every` | 0 | S | Periodic clean period; -1 = never; capped at 50 |
| `a2_full` | 0 | S | Two-tone residue cleanup goes out as a full flash |
| `idle_clean_s` | 0 | S | Clean N s after a scroll |
| `clean_on_switch` | 1 | S | 0 off / 1 if residue / 2 always |
| `switch_quiet_ms` | 1000 | R | No live paint after a switch |
| `live` | -1 | S | 0 turns live off |
| `animate` | 1 | S | Animation assist |
| `wave_live`, `wave_small`, `wave_big` | -1 | S | Waveform overrides; `wave_big` is read via `cfg_wave_big` |
| `wave_dither` | 0 | R | Flag 0x2000 |
| `regions` | 2 | S | 0 off / 1 screencap / 2 plane |
| `bands` | 8 | S | Strips for whole-screen partials |
| `rect_w`, `rect_h` | 1264, 1680 | S | Test rectangle |
| `web_gate_ms` | 200 | S | Web-mode gate (60..500) |
| `drag` | — | R | `pkg:settle` |
| `keyguard` | quality | S | Keyguard mode |
| `keyguard_mono` | 0 | S | Threshold the keyguard frame |
| `mono_cut` | 196 | S | Threshold level |
| `own_ui` | 1 | S | Settle-only rule for our own pages |
| `lock_page` | 1 | S | Our lock page |
| `idle_ms` | 40 | R | Idle look interval (12..60) |
| `probe_slow` | 1 | R | Slow probe after 6 s |
| `status_share` | 1 | R | One status read per pass |
| `cut_normal` | 0 | S | `cut_frame_num` at rest |
| `deep_cut` | 0 | R | Trim of DEEP_GC (0..8) |
| `smart_wait` | 1 | R | Rhythm-based quiet |

### Detection / cross-check

| Key | Default | R/S | Meaning |
|---|---|---|---|
| `fb_inval` | 1 | S | Cache invalidation on reads |
| `fb_keep` | 1 | S | Keep GEM handles |
| `plane_trust` | 1 | S | Trust the plane |
| `sc_trust_s` | 30 | S | Cross-check period when trusted |
| `own_cap` | 1 | S | Skip own-call settles |
| `early_cap` | 1 | R | Overlap the capture with the quiet |
| `page_narrow` | 1 | R | — |
| `phantom_skip` | 1 | R | — |
| `sc_recheck` | 1 | R | — |
| `ring_ready` | 1 | R | — |
| `ring_pick` | 0 | S | Old buffer selection |
| `secure_guard` | 1 | R* | — |
| `type_live` | 1 | R* | — |
| `type_ms` | 300 | R | 150..1000 |
| `drag_live` | 1 | R* | — |

(*restored after parsing through `sleep_keys_seen`)

### Light theme

| Key | Default | R/S |
|---|---|---|
| `light_sys` | 1 | R |
| `light_clean` | 1 (1..3) | R |
| `light_one_deep` | 1 | R |
| `light_all` | 1 | R |
| `clean_tiers` | 1 | R |
| `tier_quiet` | 4000 | R |
| `tier_one` | 40000 | R |
| `wipe_min` | 20000 | R |
| `pre_wipe` | 1 | R |
| `box_flash` | 1 | R |
| `flash_changed` | 0 | R |
| `ink_fast` | 1 | R |
| `light_fast` | 1 | R |
| `light_early` | 1 | R |
| `cut_full` | 1 | R |
| `second_fast` | 1 | R |
| `full_absorb` | 1 | R |
| `app_light` | 1 | R |
| `app_second` | 1 | R |
| `app_reset` | 1 | R |
| `home_shade_fix` | 1 | R |

### Dark theme

| Key | Default | R/S |
|---|---|---|
| `dark_sys` | 0 | R |
| `dark_greys` | 0 (0..2) | R |
| `dark_clean` | 1 | R |
| `dark_gld` | 0 | S |
| `dark_req` | 6 | S |
| `dark_full` | 1 | S |
| `dark_every` | 1 | S |
| `dark_ring` | 0 | S |
| `dark_push` | 0 | S |
| `dark_clean_ring` | 4 | S |
| `dark_clean_req` | 0 | S |
| `dark_clean_whole` | 0 | S |
| `dark_settle_push` | 900 ms | S |
| `dc_full` | 0 | S |
| `dark_tiers` | 1 | R |
| `dark_fast` | 1 | R |
| `dark_wipe` | 0 | R |
| `dark_gate` | 1 | R |
| `dark_early` | 1 | R |
| `dark_early_cut` | 3 | R |
| `dark_tail` | 1 | R |
| `dark_settle_ms` | 60 | R |
| `dark_dirty_ms` | 350 | R |
| `dark_switch_deep` | 1 | S |
| `switch_one` | 1 | S |
| `ring_marks` | 0 | S |
| `dark_up_req` | 2 | S |
| `fling_du` | 1 | S |
| `fling_du_ms` | 400 | S |
| `fling_wave` | 4 | S |
| `sys_greys` | 1 | S |
| `app_greys` | 1 | R |
| `leave_clean` | 1 | R |
| `reader_turn_plain` | 1 | R |
| `dc_rebase` | 1 | R |
| `pic_hold` | 1 | R |
| `box_aside` | 1 | R |
| `box_ink` | 1 | R |
| `clean_ink` | 1 | R |
| `ring_picture` | 1 | R |

### Pen / ink

| Key | Default | R/S |
|---|---|---|
| `pen` | 1 | S |
| `ink` | 1 | S |
| `wave_pen` | -1 (A2) | S |
| `pen_gate_ms` | 140 | S |
| `cut_stroke` | 5 | S |
| `ink_w` | 3 | S |
| `ink_tile` | 96 (legacy) | S |
| `plot_tile` | 32 | S |
| `nib_round` | 1 | S |
| `ink_aa` | 1 | S |
| `wet_tone` | 1 | R |
| `ink_press` | 1 | S |
| `pen_tap_px` | 0 | S |
| `hover_warm` | 1 | S |
| `ink_min_ms` | 11 | S |
| `ink_flight_ms` | -1 | S |
| `settle_pen_ms` | 350 | S |
| `ink_settle_s` | 2.5 | S |
| `ink_hover_s` | 1.5 | S |
| `plot_passes` | 2 | S |
| `ink_threads` | 8 | S |
| `ink_drive` | 0 | S |
| `ink_luts` | 64 | S |
| `finger` | 0 | S |
| `pad_finger` | 0 | S |
| `draw_app` | — | R |
| `ink_check` | 1 | S |
| `dry_full` | 0 | R |
| `dry_ms` | 300 | R |
| `pen_clean` | 0 | R |
| `pen_pause_full` | 1 | R |

### Sleep / power

| Key | Default | R/S |
|---|---|---|
| `deep_sleep_min` | 30 | R* |
| `off_after_min` | 0 | R* |
| `sleep_alarm` | 1 | R* |
| `wake_clean` | 1 | R* |
| `chip_hold` | 1 | R* |
| `logo_guard` | 1 | R* |
| `sleep_fast` | 0 | S |
| `sleep_fast_s` | 10 | S |
| `touch_sleep` | 1 | S |
| `vol_wake` | 0 | S |
| `vol_asleep` | 0 | S |
| `gms_doze` | 1 | S |
| `vblank_on` | 1 | S |
| `sleep_twice` | 1 | R |
| `sleep_note` | 1 | R |
| `off_quick` | 1 | R |
| `off_pics_theme` | 1 | R |
| `cover_close` | 1 | R |
| `cover_open` | 1 | R |
| `cover_delay_ms` | 0 | R |
| `cover_skip_lock` | 0 | R |
| `cover_app` | "" | R |
| `power_app` | "" | R |
| `charger_path` | "" | R |
| `ra_ini` | 1 | start only |

### UI / buttons / enhancement / system

| Key | Default | R/S |
|---|---|---|
| `btn` (rules) | — | R |
| `btn_hold_ms` | 600 | R |
| `btn_repeat_delay_ms` | 500 | R |
| `btn_repeat_ms` | 250 | R |
| `btn_reverse` | 0 | R |
| `btn_follow_rotation` | 1 | R |
| `btn_guard_ms` | 0 | R |
| `btn_double` | 0 | R |
| `btn_double_ms` | 250 | R |
| `btn_min_gap_ms` | 350 | **S** (not in the reset list) |
| `clean_after_ime` | 1 | R |
| `volume_panel` | 1 | R |
| `volume_keys` (`<pkg>[:app\|panel]`) | built-in readers (Kindle, Mihon, Tachiyomi forks, KOReader, Moon+, ReadEra, Librera, Kobo) | R |
| `page_key` | — | R |
| `page_hold_ms` | 300 | R |
| `reader_btn_pref` | 1 | R |
| `enh`, `enh_default`, `enh_dark`, `enh_invert` | — | R |
| `enh_gray_pct` | 12 | R |
| `enh_trial` | — | S |
| `bold_text` | -1 | S |
| `high_contrast` | -1 | S |
| `adb_root` | 1 | R |
| `java_renderers` | auto | R |
| `icon_refresh` | 1 | R |
| `icon_refresh_keep` | 1 | R |
| `cold` | -1 | S |
| `warm` | writes a file | — |

### Diagnostics

| Key | Default | R/S |
|---|---|---|
| `verbose` | 0 | S |
| `send_trace` | 0 | R |
| `supply_guard` | 1 | R |
| `live_trace` | 0 | R |
| `trace` | 0 | S |
| `planes_log` | 0 | S |
| `src_probe` | 0 | S |
| `fb_dump` | 0 | S |
| `fb_dump_all` | 0 | S |
| `dump_mask` | 0 | S |
| `measure` | 0 | S |
| `stress_wave`, `stress_n`, `stress_threads`, `stress_px`, `stress_full`, `stress_temp`, `stress_cut`, `stress_flags` | — | S |
| `worker` | 0 | S |

**Command-line only:** `-v`, `--scheme`, `--poll`, `--settle`, `--burst`, `--burst-full`, `--full-every`, `--wave-live`, `--wave-small`, `--wave-big` (9413-9425). `rc` passes none.

---

## 6. Persisted and retained state

### `/data/local/onyx`

| File | Use |
|---|---|
| `epd.conf` | Fallback config (read) |
| `epd.override` | Read |
| `warm` | Read and written |
| `.extreme_sleep` | Radios switched off by extreme sleep; read and deleted at start (`deep_state_restore` 313) |
| `.defaults-applied` | First-boot marker (5102) |
| `.theme-boot` | Boot id of the theme pass (5116) |
| `shutdown.log` | Power-off steps, fsync'd (2943) |
| `off_as_reboot` | Test switch (436) |
| `WCNSS_qcom_cfg.ini` | Bind-mounted at start (9396) |

### App directory (`APP_DIR`, 2927)

| File | Direction / use |
|---|---|
| `epd.conf` | Read; `cold`/`warm` written by the daemon |
| `events` | Event feed, tailed |
| `refresh` | Clean tile trigger, read |
| `state` | Written: fg, class, touch_lock, cold, warm, adjust, uinput (4337) |
| `btn_log` | Appended, truncated at 60 KB (4332) |
| `statusbar` | Written |
| `pen_stats` | Written by the poller (4792, 5020) |
| `wave_times` | Written when `measure=1` |
| `powered_off_user` | Referenced at 3024 |

### Per-app files

- `/data/user_de/0/<pkg>/files/epd_ring`: its `tail_seen` survives a daemon restart and is replayed up to 32 slots (2284-2292).
- `epd_page`: read, then unlinked.
- `pad_rect`: read.

### `/metadata`

- `/metadata/booxos/off_theme`, `/metadata/booxos/off.pgm`.
- `/metadata/bootdump/charge.log`, `charge_dump`, `charge_band.pgm`.

### `/data/local/tmp`

- `epd-sends.log`, `fb.pgm`, `fb_%u.pgm`, `ink_mask.pgm`, `ink_fb.pgm`, `icon_refresh.pending`, `.win` (the window dump).

### Kernel and system state the daemon sets (it outlives a daemon restart)

- `cut_frame_num` (re-applied at start through `cut_now=-1`).
- `night_mode` invert.
- `drm.vblankoffdelay`.
- Touch `stylus_enable` and wakeup; gpio-keys wakeup.
- `CMD_SCHEME` (re-asserted at start).
- `deviceidle` whitelist; Android settings (`first_boot_defaults` 5251, `anim_off_tick`, font weight and contrast).

### Lost on restart

All in-memory state:
- `dark_page_mode`, `ring_prev`, `ink_seen`
- Glass reference `light_ref`/`glass_rgba`/`ink_risk`
- `paint_settles`, the residue boxes, `fg_mode`
- Counters
- `sc[]` and `vfy` records

The ring tail and the extreme-sleep file are the only refresh-related things restored.

### Stats dump

- Built by `pen_stats_tick` (5911) at most every 2 s, only while the display is on and a pen device exists.
- Written by the poller to `pen_stats` (about every 0.7 s if new).
- Macros: `PS_L`/`PS_D`/`PS_F`/`PS_0` (5935-5939).

Counter names:
- **Pen:** strokes, events, stroke_updates, dbg_frames, dbg_notlive, dbg_paced, dbg_busy, dbg_noregion, ink_updates, ink_coalesced, ink_discarded, plot_tiles, plot_waits, plot_capped, plot_worst_ms, plot_threads, finger, pad_finger, touch_strokes, cut, tile, pad.
- **Section timings:** sec_drm, sec_frame, sec_conf, sec_fg, sec_scr, sec_svc, sec_health, sec_theme, sec_services, sec_stats.
- **Latency:** first_n/p50/p90/max, hover_warm, fast_wake, dbg_syn, dbg_sent, syn_dropped, loop_p50/p90/max, lat_n, age_*, proc_*, sub_*, total_*.
- **Frame buffer and gates:** fb_stale, fb_remaps, fb_hits, live_holds, live_held_max, gate_early, gate_saved_s, a2_deferred, gate_cuts.
- **Ring:** ering_reqs, ering_bad, ering_quality, ering_quality_sent, ering_quality_dropped.
- **Plotter and pen diagnostics:** plot_held, ink_min_ms, plot_ioctl_err/errno, settle_pen_holds, settle_pen_ms, wet_tone, wet_k, pad_tone_lo/hi, nib_round, ink_aa, ink_press, trace, first_mark_flushes, syn_seen, no_ink, no_xy, not_moved, not_allowed, is_eraser, side_button, dry_passes, dry_ms.
- **Dark clean:** dark_clean, dark_sys, dark_greys, night_theme, dark_cleans, dark_clean_aborts, dark_clean_pixels.
- **Segments and frame buffer:** seg_calls, seg_painted, seg_nofb, seg_nomask, fb_writable, fb_id, flight_ms.
- **Worker and verify:** worker, worker_updates/merged/dropped, last_ms, worst_ms, drv_busy_holds, vfy_cuts, vfy_repairs.
- **Supply guard and tap check:** sc_sends, sc_tailcuts, tapchecks, tapcheck_hits, tapcheck_covered, sc_flagged, sc_noop, sc_cuts, sc_resends, sc_resend_cut, sc_dropped, sc_driven_full.
- **Light cleans:** full_absorbs, second_reuses, tier0, tier1, tier2, pre_wipes, box_flashes, changed_flashes, ink_resets, ink_late, ink_fasts, light_fasts, deep_cuts, shade_fixes, app_tier0/1/2.
- **Dark cleans:** dark_tier0, dark_tier2, dark_boxed, dark_fasts, dark_checks, dark_wipes, dark_gates.
- **Smart wait and early paints:** smart_shorts/passes/defers/drops, inval_skips, rsync_skips, early_joins, dark_earlies, dark_early_cleans, dark_early_flips, light_earlies, light_early_cleans, dark_tails, light_capped, ink_capped, ink_risk_px, stalls.
- **Skips and pictures:** page_skips, page_narrow_paints, phantom_skips, early_caps, early_used, early_waits, dc_rebases, leave_cleans, pic_hold_throughs, ring_pics, ring_pic_bad, ring_pic_covered, own_call_skips, sc_rechecks, status_shared, ring_ready_sends, idle_ms.
- **Screencaps and keys:** screencaps, sc_paints, sc_paint_px, qcap_used, qcap_paints, fb_inval, own_cap, fb_keep, fb_keeps, plane_trust, trust_skips, dark_switch_deep(s), ring_pick, fling_du, fling_du_ms, fling_wave, switch_one, sys_greys, sys_grey_passes, vblank_on, vblank_writes.
- **Sleep:** sleep_fast, sleep_fast_s, fast_entries, fast_audio_holds, touch_sleep, touch_sleeps, vol_wake, vol_sleeps, vol_asleep, vol_asleep_drops, gms_doze.
- **Misc:** ring_marks, switch_holds, dark_up_req, fling_dus, fling_cleans, fast, nib, gate_ms, wave.

---

## 7. Telemetry and tracing

**Logging.**
- Every `fprintf(stderr,"epdbridge: …")` goes to `/dev/kmsg` (`dup2` at 9430; `printk_devkmsg=on` lifts the rate limit, 9429). It shows in dmesg.
- Prose style, one event per line.
- `verbose` adds per-send `refresh wave= full= rect=` lines (8915) and many decision lines.

**`send_trace=1`** writes `/data/local/tmp/epd-sends.log` (7848). Line format: `mono marker src wave full l t w h rc frames`.
- `src` is one of rect, live, settle, clean, lock, sleep, ring, resend, worker, plot, dark, tap (7841).
- `E <time> <verdict>` lines come from the supply guard (`sc_note`).

**Other diagnostic keys:**
- `live_trace`: live decisions every 50 ms (9622).
- `trace`: pen.
- `planes_log` / `src_probe` / `fb_dump` / `fb_dump_all` / `dump_mask`.
- `measure` (`wave_times`); stress.

**Built-in diagnostics:**
- "live held" starvation line (9701).
- `SECT()` and `sect_worst` (559-561).
- `settle_block` / `st_*` stage timings printed with the dark_tiers line (7508).
- `fb_probe_line`.
- `ink check` offsets (9845).

**Host tests:** `test/run.sh` extracts the HOSTTEST blocks rect_inside, app_paint_keep, ag_record_ok, blk_hash, dark_share, sc_map, heal_due into `dark_host_test.c`. A `rules_pure` block exists at 1243 and `type_secure_pure` at 2549, but `run.sh` does not list them.

### Probes in `probe/`

| Probe | Purpose |
|---|---|
| aliasprobe | Do fb 188/192/193 share memory? |
| allfbprobe, allfbprobe2 | Every fb id, its dma-buf size, which buffer receives each frame |
| capprobe | Timing of a screencap's stages |
| clockprobe 1-4 | Which buffer receives the status-bar clock change, and when |
| clocks | BOOTTIME minus MONOTONIC (time suspended) |
| costprobe | Cost of a block-mean read, plain vs. `dc civac` |
| diffprobe, diffprobe2 | Daemon-style read vs. cache-invalidated read of the clock box |
| drvprobe, drvprobe2 | Which memory or buffer the driver copies at an update |
| fencepoll | Implicit fences on the exported dma-bufs |
| fenceprobe | Read the compositor's input fence through /proc |
| fling.c | Synthetic finger drag |
| flipprobe, flipprobe2, flipprobe2b | Flip vs. GPU-content-complete timing |
| markerprobe | Does compositor output land in a painted buffer? |
| planeprobe | Plane fb/crtc change log |
| primeprobe | PRIME export with reused handles (the reason for `fb_keep`) |
| sizeprobe, sizeprobe2 | fb dma-buf sizes and slices |
| sleepuntil | Boottime alarm plus wakelock |
| mon.sh | Passive battery and CPU monitor |
| pwlog.sh | 1 Hz fuel-gauge log |
| pwrun.sh | A/B workload blocks |
| pwanalyze.py | Per-block consumption |
| sleepcheck.sh, sleepval.sh, sleepnight.sh, standby.sh | Sleep/standby validation |
| vbab.sh | `vblank_on` A/B |
| mkbook.py | Test EPUB |

---

## 8. Threads and processes

| Thread | Start | What it owns |
|---|---|---|
| main | — | Everything in section 1; all refresh sends except those listed below |
| `state_poller` | 9457, 4934 | Every 0.7 s: `java_renderers_tick`, `sleep_timers_tick` (deep sleep, turn-off, alarm arming), `dumpsys window` / `display` fallbacks (only when the feed has been silent for 120 s, or on request), theme overlay lookup, wallpaper / accessibility self-heal queries, `adb_root_tick`, `icon_refresh_retry`, writing `pen_stats` |
| `night_probe` | 9456, 9383 | One `dumpsys uimode` at start → `night_theme` |
| `alarm_main` | 365, 337 | Epoll on the `CLOCK_BOOTTIME_ALARM` timerfd; takes a wakelock and sets `alarm_rang` |
| `charger_thread` | 6213, 6197 | Polls usb/dc online every 200 ms; paused while dark |
| `plot_worker` × `ink_threads` | 1620 | Only with `ink_drive=1` or stress; blocking pen-tile ioctls |
| `qcap_thread` | 2192 | One async screencap at a time → `qcap_pix` |
| `tap_cap_thread` | 6755 | The tap check's reference screencap |
| `secure_thread` | 3866 | `dumpsys window visible` → `secure_now` |
| `close_all_thread` | 4093 | CLOSE_ALL event |
| `sb_thread` | 4410 | Status-bar icons → statusbar file |
| `qs_click_thread` | 4467 | Quick-settings tile click |
| `upd_worker` | 5562 | Never started (dead) |
| Guard child (fork) | 5772 | Never started (dead) |
| Theme script child (fork) | 5133 | — |
| Other forks | 6174, 9343 | — |

---

## 9. Documented hazards and reverted attempts (one line each)

1. **1-6:** Flag-sweep probes are removed for good. Unknown high flag bits latch a driver mode that only a reboot clears.
2. **119-125, 126:** Unknown waveform numbers are refused (the panel had been wedged three times in a day). Widened to 1..12 on 2026-09-17.
3. **5382-5388:** Waveform 4 under the old naming ("X") locked the controller every time. Any in-motion update can eventually lock it; settle-only never did.
4. **5391-5399:** Regal's live drag painted in DU because `live=1` forced live on. Now `live` can only take live away.
5. **8721-8725:** The update worker was taken out of the general path; it degraded scrolling text.
6. **5860-5875:** The old `health_tick` treated status 11 as stuck and reset an active panel. Now it needs 11 with no frame progress.
7. **1215-1221 / 10526-10529:** `idle_ms=100` was tried on 2026-10-02 and taken back the same day (a quick panel opening missed one time in three); capped at 60.
8. **1193-1197:** 2026-10-16: a deep clean on leaving the reader still left residue → `leave_clean=1` (the reader's own clean plus greys).
9. **990-992:** `dark_skip_same` (first round, 2026-10-16) is gone; its test never fired.
10. **901:** `pen_clean` back to 0 since 2026-09-27 (the driver never ran the dark-clean passes on stroke-sized boxes).
11. **900:** `dry_full` default 0 since the 2026-09-26 evening.
12. **574:** `dark_wipe` off on 2026-10-18 ("looks rough").
13. **1054-1059:** `ring_marks` set to 0 on the 2026-10-18 evening.
14. **1037-1040:** `ring_pick` old buffer selection off (it picked the previous page after `fb_keep`).
15. **1095-1099:** `flash_changed` is an experiment, off by default.
16. **6548:** A2 for ink-reset step 1 was tried and drove 32 frames; DU used instead (2026-10-17).
17. **945-946, 951-952:** `reader_turn_plain` first build changed too much; the next let the first look use the hint up. Both reworked (2026-10-09).
18. **1338-1339:** The first turn-hint build dropped notes SCRUB requests (2026-10-09).
19. **8289, 8299-8301, 7926-7933:** Earlier dark clean builds: pass 1 dropped on a flip; a clean painted the new page and blanked turns; pass 2 was sent too early.
20. **8930-8935:** The cleanup escalated to a whole-screen flash at 70% coverage (36.8% of updates); raised to 95%.
21. **6139-6143:** In-daemon waveform measurement does not block, so nothing is published; left off.
22. **8684:** `dc_now=1` for the `switch_one` clean went out on the first frame and doubled the clean (2026-10-18).
23. **3641-3648:** The app rewrites `epd.conf` from memory and silently reverts adb edits; this is the reason for the override.
24. **3719-3722:** The override was compared by whole-second mtime only, so stale keys survived (2026-10-02).
25. **5014-5017:** A stats copy overflowed the poller's stack and deadlocked it (2026-10-07).
26. **5926-5931:** The stats buffer overflowed and the daemon died with SIGSEGV (2026-09-22).
27. **7029-7030:** SIGSEGV from unmapping under a pointer still in use when remaps began (2026-10-18).
28. **`epdbridge.rc` 19-22:** The 2026-09-25 stale-glass Android-side switches (`latch_unsignaled`, composer flags, `disable_client_composition_cache`, GPU clock and cache) were all reverted; none helped.
29. **`epdbridge.rc` 24-30 / 9389-9395:** `init`'s own bind mount for the RA ini did nothing; the daemon mounts it instead.
30. **1063-1066, 1160-1164:** DEEP_GC does not drive white pixels that stay white (needs a GC16 full after it); GC16 after reader dark pages left ghosting.
31. **Superseded-default annotations:** `clean_on_switch` 2→1 (484); `wet_tone` comment says default 0 but the code is 1 (1484-1490).
32. **Not dated in the code, but observed:** `lock_page_start` self-recursion (2934); `wave_big` overwritten to GC16 (5462); `upd_start`/`guard_start` dead (5559, 5769).

Backup and "rejected" binaries sit in `tools/epdbridge/` (for example `epdbridge.light-7fc4f47c-rejected`, `*.before-*`). They were not analysed.
