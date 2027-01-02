// SPDX-License-Identifier: AGPL-3.0-only
/* Host tests for the daemon rules of 2026-10-02: the daemon's own functions (extracted.h, lifted from epdbridge.c by
   run.sh) against the cases the rules were written for. */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stddef.h>
#include "extracted.h"

static int fails = 0, cases = 0;
#define CHECK(name, cond) do { cases++; if (!(cond)) { fails++; printf("FAIL  %s\n", name); } else printf("ok    %s\n", name); } while (0)

#define W 1264u
#define H 1680u
static unsigned char *shot, *ref;
static void grey_page(void) {   /* a white page with a few lines of "text": the screenshot and the kept picture alike */
    memset(shot, 255, (size_t)W * H * 4); memset(ref, 255, (size_t)W * H);
    for (unsigned y = 200; y < 1500; y += 60) for (unsigned x = 100; x < 1100; x++) for (unsigned k = 0; k < 20; k++) {
        unsigned char *p = shot + ((size_t)(y + k) * W + x) * 4; unsigned char v = (x / 7) % 2 ? 0 : 40;
        p[0] = p[1] = p[2] = v; ref[(size_t)(y + k) * W + x] = (unsigned char)((v * 77 + v * 151 + v * 28) >> 8);
    }
}
static void paint(unsigned l, unsigned t, unsigned w, unsigned h, unsigned char v) {   /* into the screenshot only */
    for (unsigned y = t; y < t + h; y++) for (unsigned x = l; x < l + w; x++) { unsigned char *p = shot + ((size_t)y * W + x) * 4; p[0] = p[1] = p[2] = v; }
}

int main(void) {
    shot = malloc((size_t)W * H * 4); ref = malloc((size_t)W * H);
    unsigned bl = 9, bt = 9, br = 9, bb = 9; long n;

    /* page_narrow: the screenshot against the picture the app's update put on the panel */
    grey_page();
    n = luma_diff_box(shot, ref, W, H, &bl, &bt, &br, &bb);
    CHECK("the same page: nothing differs, nothing is painted", n == 0);

    grey_page(); paint(1048, 8, 25, 25, 0);   /* an icon in the status bar, as traced 2026-10-01: 625 px in 1048,8 32x32 */
    n = luma_diff_box(shot, ref, W, H, &bl, &bt, &br, &bb);
    CHECK("an icon that came or went is found, all 625 pixels of it", n == 625);
    CHECK("and its box is the icon alone, 8 px aligned (1048,8 32x32), not the page", bl == 1048 && bt == 8 && br == 1080 && bb == 40);

    grey_page(); paint(600, 900, 4, 5, 0);    /* 20 pixels */
    n = luma_diff_box(shot, ref, W, H, &bl, &bt, &br, &bb);
    CHECK("under 24 pixels is not a change", n == 0);

    grey_page(); for (size_t i = 0; i < (size_t)W * H; i++) { unsigned char *p = shot + i * 4; if (p[0] == 255) p[0] = p[1] = p[2] = 244; }   /* 11 below white everywhere */
    n = luma_diff_box(shot, ref, W, H, &bl, &bt, &br, &bb);
    CHECK("less than a grey step everywhere is not a change", n == 0);

    grey_page(); paint(1250, 1670, 14, 10, 0);   /* in the last corner */
    n = luma_diff_box(shot, ref, W, H, &bl, &bt, &br, &bb);
    CHECK("a change in the last corner keeps its box inside the screen", n == 140 && bl == 1248 && bt == 1664 && br == W && bb == H);

    grey_page(); paint(48, 0, 40, 48, 0); paint(500, 1600, 200, 40, 0);   /* the minute and a status line together */
    n = luma_diff_box(shot, ref, W, H, &bl, &bt, &br, &bb);
    CHECK("two changes: one box round both", n == 40 * 48 + 200 * 40 && bl == 48 && bt == 0 && br == 704 && bb == 1640);

    /* phantom_skip: flips of our own update against a settle of real frames */
    CHECK("26 flips from 0.08 to 0.63 s after our send, hands off: the drive's own, no screenshot", phantom_settle(26, 100.0, 100.08, 100.63, 99.0, 0.0, 0.0, 0, 0, 192, 192) == 1);
    CHECK("three flips after a send are frames, not a drive", phantom_settle(3, 100.0, 100.08, 100.30, 99.0, 0.0, 0.0, 0, 0, 192, 192) == 0);
    CHECK("a burst that began before the send holds the app's own frames", phantom_settle(26, 100.0, 99.95, 100.63, 99.0, 0.0, 0.0, 0, 0, 192, 192) == 0);
    CHECK("flips that run on past 0.8 s are more than the drive", phantom_settle(26, 100.0, 100.08, 100.90, 99.0, 0.0, 0.0, 0, 0, 192, 192) == 0);
    CHECK("a tap since the send means frames are coming", phantom_settle(26, 100.0, 100.08, 100.63, 100.20, 0.0, 0.0, 0, 0, 192, 192) == 0);
    CHECK("a side button since the send, the same", phantom_settle(26, 100.0, 100.08, 100.63, 99.0, 100.10, 0.0, 0, 0, 192, 192) == 0);
    CHECK("the pen since the send, the same", phantom_settle(26, 100.0, 100.08, 100.63, 99.0, 0.0, 100.40, 0, 0, 192, 192) == 0);
    CHECK("a finger still down, the same", phantom_settle(26, 100.0, 100.08, 100.63, 99.0, 0.0, 0.0, 1, 0, 192, 192) == 0);
    CHECK("nothing sent yet: every flip is a frame", phantom_settle(26, 0.0, 0.08, 0.63, 0.0, 0.0, 0.0, 0, 0, 192, 192) == 0);

    CHECK("the plane on another buffer than at our send: a real frame came in among the flips, looked at", phantom_settle(27, 100.0, 100.08, 100.63, 99.0, 0.0, 0.0, 0, 0, 192, 193) == 0);
    CHECK("no buffer known at the send: looked at", phantom_settle(26, 100.0, 100.08, 100.63, 99.0, 0.0, 0.0, 0, 0, 0, 0) == 0);

    /* phantom_skip, the daemon's own SurfaceFlinger call: its one frame is not a change */
    CHECK("one frame 0.03 s after our own call ended, hands off: ours, no screenshot", own_call_settle(1, 200.00, 200.03, 200.06, 200.06, 150.0, 0.0, 0.0, 0, 0) == 1);
    CHECK("two frames inside half a second of it: still ours", own_call_settle(2, 200.00, 200.03, 200.02, 200.40, 150.0, 0.0, 0.0, 0, 0) == 1);
    CHECK("a frame a second after the call is somebody else's", own_call_settle(1, 200.00, 200.03, 201.10, 201.10, 150.0, 0.0, 0.0, 0, 0) == 0);
    CHECK("a frame from before the call began is somebody else's", own_call_settle(2, 200.00, 200.03, 199.90, 200.10, 150.0, 0.0, 0.0, 0, 0) == 0);
    CHECK("a burst of ten frames is an app drawing, call or no call", own_call_settle(10, 200.00, 200.03, 200.05, 200.40, 150.0, 0.0, 0.0, 0, 0) == 0);
    CHECK("a tap since the call began: frames are coming", own_call_settle(1, 200.00, 200.03, 200.06, 200.06, 200.01, 0.0, 0.0, 0, 0) == 0);
    CHECK("no call yet: every frame is a frame", own_call_settle(1, 0.0, 0.0, 0.06, 0.06, 0.0, 0.0, 0.0, 0, 0) == 0);

    /* idle_ms: how long the loop waits */
    CHECK("something going on: 12 ms, as ever", idle_wait_ms(0, 0, 1, 100, 12) == 12);
    CHECK("display off: 120 ms, as ever", idle_wait_ms(1, 1, 1, 100, 12) == 120);
    CHECK("idle and nobody has touched it for 2 s, the key at 60: 60 ms", idle_wait_ms(1, 0, 1, 60, 12) == 60);
    CHECK("idle within 2 s of a touch: 40 ms, as it was", idle_wait_ms(1, 0, 0, 60, 12) == 40);
    CHECK("idle_ms=40, the default, is the loop as it was, hands quiet or not", idle_wait_ms(1, 0, 1, 40, 12) == 40 && idle_wait_ms(1, 0, 0, 40, 12) == 40);
    CHECK("a shorter idle_ms is taken as given, never under the busy pace", idle_wait_ms(1, 0, 0, 20, 12) == 20 && idle_wait_ms(1, 0, 1, 12, 12) == 12);

    /* the tick count under the long idle wait: no job's turn is stepped over, none runs twice */
    { int ok1 = 1, ok3 = 1, runs1 = 0, runs3 = 0, runs40 = 0;
      for (int k = 0; k < 800; k++) { int due = tick_due(k, k + 1, 8, 0); if (due != ((k + 1) % 8 == 0)) ok1 = 0; runs1 += due; }
      for (int k = 0; k < 800; ) { int step = (k / 7) % 2 ? 3 : 2; runs3 += tick_due(k, k + step, 8, 0); runs40 += tick_due(k, k + step, 80, 40); k += step; }
      if (runs3 < 99 || runs3 > 100) ok3 = 0;
      CHECK("one tick a pass: a job is due exactly when the count is its multiple", ok1 && runs1 == 100);
      CHECK("two or three ticks a pass: an every-8-ticks job still runs once per 8 ticks", ok3);
      CHECK("and the job at 40 past each 80 runs once per 80", runs40 == 10);
    }

    /* probe_slow: our own pages and the lock screen */
    CHECK("7 s of nothing: one look a second", probe_interval(1, 0, 0, 7, 7, 7, 7, 7) == 1.0);
    CHECK("a touch 2 s ago: four a second", probe_interval(1, 0, 0, 2, 7, 7, 7, 7) == 0.25);
    CHECK("a key 3 s ago: four a second", probe_interval(1, 0, 0, 7, 3, 7, 7, 7) == 0.25);
    CHECK("a setting changed 1 s ago: four a second", probe_interval(1, 0, 0, 7, 7, 1, 7, 7) == 0.25);
    CHECK("a window event 5 s ago: four a second", probe_interval(1, 0, 0, 7, 7, 7, 5, 7) == 0.25);
    CHECK("a frame seen 1 s ago: four a second", probe_interval(1, 0, 0, 7, 7, 7, 7, 1) == 0.25);
    CHECK("a finger resting on the glass: four a second", probe_interval(1, 1, 0, 7, 7, 7, 7, 7) == 0.25);
    CHECK("probe_slow=0: four a second whatever", probe_interval(0, 0, 0, 7, 7, 7, 7, 7) == 0.25);

    /* the sleep timers (2026-10-04): off at t = 1000 s on the sleep clock */
    CHECK("deep sleep 30 min, no turn-off: due 30 min after the display went off", sleep_deadline(1000, 1800, 0, 1000, 0) == 1000 + 1800);
    CHECK("deep sleep 30 min and turn-off 4 h: the deep sleep first", sleep_deadline(1000, 1800, 0, 1000, 240) == 1000 + 1800);
    CHECK("deep sleep begun: the turn-off is next", sleep_deadline(1000, 1800, 1, 1000, 240) == 1000 + 14400);
    CHECK("turn-off before deep sleep: the turn-off first", sleep_deadline(1000, 28800, 0, 1000, 60) == 1000 + 3600);
    CHECK("both off: nothing to wake for", sleep_deadline(1000, 0, 0, 1000, 0) == 0);
    CHECK("display on (both 0): nothing to wake for", sleep_deadline(0, 1800, 0, 0, 240) == 0);
    CHECK("turn-off started (off_since 0): only deep sleep is left", sleep_deadline(1000, 1800, 0, 0, 240) == 1000 + 1800);
    CHECK("turn-off due exactly at its time", off_due(1000 + 14400, 1000, 240, 0));
    CHECK("not a second before", !off_due(1000 + 14399, 1000, 240, 0));
    CHECK("not when it is off (0 min)", !off_due(1e9, 1000, 0, 0));
    CHECK("not with the display on (off_since 0)", !off_due(1e9, 0, 240, 0));
    CHECK("not while a restart or power-off of its own is on its way", !off_due(1e9, 1000, 240, 3));

    /* the alarm's wake lock after a pass of the sleep timers (audit 2026-10-09): 1 hold, 0 let go, -1 none held */
    CHECK("the alarm rang, nothing to wake the display for: let go after the pass, as before", sleep_hold_after(1, 0, 0) == 0);
    CHECK("the alarm started the turn-off's wake: held until the display is on", sleep_hold_after(1, 1, 0) == 1);
    CHECK("still waking the display on a later pass: still held", sleep_hold_after(0, 1, 1) == 1);
    CHECK("the display came on (or the turn-off gave up): let go", sleep_hold_after(0, 0, 1) == 0);
    CHECK("no ring, nothing held: nothing to do, as before", sleep_hold_after(0, 0, 0) == -1);
    CHECK("no ring and nothing held, even mid-bounce: nothing to let go", sleep_hold_after(0, 1, 0) == -1);
    /* 2026-12-27: the system's own answers (DeviceIdleController), and the waits after an ask that could not go in */
    CHECK("deep idle: forced", doze_answer("Now forced in to deep idle mode") == 1);
    CHECK("deep idle: Doze off in this system", doze_answer("Unable to go deep idle; not enabled") == 0);
    CHECK("deep idle: stopped on the way", doze_answer("Unable to go deep idle; stopped at ACTIVE") == -1);
    CHECK("deep idle: light idle is not deep idle", doze_answer("Now forced in to light idle mode") == -1);
    CHECK("deep idle: no answer", doze_answer("") == -1);
    CHECK("on a charger: asked every 5 min, not every 10 s", deep_retry_wait(0, 0, 10) == 300);
    CHECK("on a charger with the 15 min wait: that wait", deep_retry_wait(0, 0, 900) == 900);
    CHECK("not asleep yet: the plain wait for five tries", deep_retry_wait(1, 1, 10) == 10 && deep_retry_wait(1, 5, 10) == 10);
    CHECK("not asleep yet: 15 min from the sixth try on", deep_retry_wait(1, 6, 10) == 900 && deep_retry_wait(1, 60, 10) == 900);
    CHECK("audio still plays: another wait as long, never under 5 min", deep_retry_wait(2, 0, 900) == 900 && deep_retry_wait(2, 0, 60) == 300);
    CHECK("the wake alarm stands at the next ask on a charger", sleep_deadline(1000, deep_retry_wait(0, 0, 10), 0, 0, 0) == 1300);
    CHECK("pen counters: only for E-Ink Settings", pen_stats_wanted(0, "com.bookedos.epdsettings") && !pen_stats_wanted(0, "com.bookedos.inknotes") && !pen_stats_wanted(0, ""));
    CHECK("pen counters: with the key, whatever is in front", pen_stats_wanted(1, "com.bookedos.inknotes") && pen_stats_wanted(1, ""));

    /* the events file read 255 bytes at a time (audit 2026-10-09): whole, still being written, too long */
    {
        char b[256];
        CHECK("a line with its end is whole", event_line_kind("1696000000000 WINDOW com.x8bit.bitwarden com.x8bit.bitwarden.MainActivity keyguard=0\n", sizeof b) == 0);
        CHECK("a short line with no end yet is still being written", event_line_kind("1696000000000 WIND", sizeof b) == 1);
        memset(b, 'x', 255); b[255] = 0;
        CHECK("255 bytes and no end: a line longer than the buffer", event_line_kind(b, sizeof b) == 2);
        b[254] = '\n';
        CHECK("254 bytes and its end, the longest that fits: whole", event_line_kind(b, sizeof b) == 0);
        b[254] = 0;
        CHECK("254 bytes and no end: still being written", event_line_kind(b, sizeof b) == 1);
    }

    /* the boot logo's guard (2026-10-07): a white screen 64 px wide, the band at rows 640..839 */
    {
        enum { LW = 64, LH = 1680, LP = 64 * 4 };
        static unsigned char fb[LH * LP], ref[(LH / 8 + 1) * (LW / 8 + 1)]; int ref_n = 0;
        memset(fb, 255, sizeof fb);
        CHECK("the logo's picture is kept", logo_samples(fb, LP, LW, LH, ref, &ref_n, 1) == 0 && ref_n == (LH - LOGO_BAND_H) / 8 * (LW / 8));
        CHECK("the same picture: nothing differs", logo_samples(fb, LP, LW, LH, ref, &ref_n, 0) == 0);
        for (int y = LOGO_BAND_T; y < LOGO_BAND_T + LOGO_BAND_H; y++) memset(fb + (size_t)y * LP, 0, LP);   /* the blink: the band only */
        CHECK("a change inside the band (the blink) is not another screen", logo_samples(fb, LP, LW, LH, ref, &ref_n, 0) == 0);
        for (int y = 1400; y < 1464; y++) memset(fb + (size_t)y * LP, 40, LP);   /* the dock's icons: 8 sample rows */
        CHECK("a change outside the band is another screen", logo_samples(fb, LP, LW, LH, ref, &ref_n, 0) >= LOGO_GONE_SAMPLES);
        memset(fb, 255, sizeof fb);
        for (int y = 0; y < 64; y++) memset(fb + (size_t)y * LP, 200, LP);   /* a pale tint: under a quarter of the range */
        CHECK("a faint change is not counted", logo_samples(fb, LP, LW, LH, ref, &ref_n, 0) == 0);
        CHECK("a buffer of another size: no verdict", logo_samples(fb, LP, LW, LH - 400, ref, &ref_n, 0) == -1);
    }

    /* secure_guard (2026-10-08): the window manager's flags line, as `dumpsys window visible` prints it */
    CHECK("a window with SECURE among its flags is secure",
          secure_flags_line("      fl=LAYOUT_IN_SCREEN LAYOUT_INSET_DECOR SECURE SPLIT_TOUCH HARDWARE_ACCELERATED DRAWS_SYSTEM_BAR_BACKGROUNDS\n"));
    CHECK("one without it is not", !secure_flags_line("      fl=LAYOUT_IN_SCREEN LAYOUT_INSET_DECOR SPLIT_TOUCH HARDWARE_ACCELERATED\n"));
    CHECK("the private flags line is not the flags", !secure_flags_line("      pfl=NO_MOVE_ANIMATION SECURE FORCE_DRAW_STATUS_BAR_BACKGROUND\n"));
    CHECK("SECURE first after fl= on the mAttrs line", secure_flags_line("    mAttrs={(0,0)(fillxfill) ty=BASE_APPLICATION fmt=TRANSPARENT fl=SECURE HARDWARE_ACCELERATED pfl=USE_BLAST}"));
    CHECK("SECURE only among the private flags on the same line is not secure", !secure_flags_line("    mAttrs={(0,0)(fillxfill) ty=BASE_APPLICATION fl=HARDWARE_ACCELERATED pfl=USE_BLAST SECURE}"));
    CHECK("SECURE last, before the closing brace", secure_flags_line("      fl=LAYOUT_IN_SCREEN SECURE}"));
    CHECK("SECURE at the very end of the line, no newline", secure_flags_line("      fl=LAYOUT_IN_SCREEN SECURE"));
    CHECK("a longer flag name with SECURE inside it is not the flag", !secure_flags_line("      fl=LAYOUT_IN_SCREEN NOT_SECURE_HINT SECUREX\n"));
    CHECK("a line with no flags at all", !secure_flags_line("    mOwnerUid=10234 showForAllUsers=false package=com.x8bit.bitwarden appop=NONE\n"));

    /* type_live (2026-10-08): where a keyboard is, the panel 1264 x 1680, for each way the reader is held */
    CHECK("upright: a key near the bottom is low", touch_low(0, 600, 1500, 1264, 1680));
    CHECK("upright: the text field near the top is not", !touch_low(0, 600, 200, 1264, 1680));
    CHECK("upright: 45 % down is the line (756 low, 755 not)", touch_low(0, 10, 756, 1264, 1680) && !touch_low(0, 10, 755, 1264, 1680));
    CHECK("upside down: the panel's top is the user's bottom", touch_low(2, 600, 100, 1264, 1680) && !touch_low(2, 600, 1500, 1264, 1680));
    CHECK("landscape 90: the panel's left is the user's bottom", touch_low(1, 100, 800, 1264, 1680) && !touch_low(1, 1200, 800, 1264, 1680));
    CHECK("landscape 270: the panel's right is the user's bottom", touch_low(3, 1200, 800, 1264, 1680) && !touch_low(3, 100, 800, 1264, 1680));
    CHECK("a rotation past 3 wraps as the daemon's does (4 = upright)", touch_low(4, 600, 1500, 1264, 1680));

    /* reader_turn_plain: only a page turn the reader announced is painted without the clean */
    CHECK("an announced dark turn in the reader is painted only", dark_turn_plain(1, 0, 1, 0, 1) == 1);
    CHECK("no turn announced (a menu, a sheet, the shelf): cleaned", dark_turn_plain(1, 0, 1, 0, 0) == 0);
    CHECK("key off: cleaned, as before", dark_turn_plain(0, 0, 1, 0, 1) == 0);
    CHECK("another app in Dark theme: cleaned", dark_turn_plain(1, 1, 0, 0, 1) == 0);
    CHECK("an app that does not own its refresh: cleaned", dark_turn_plain(1, 0, 0, 0, 1) == 0);
    CHECK("a clean already on its way stays a clean", dark_turn_plain(1, 0, 1, 1, 1) == 0);
    /* the announcement holds for every look at the turn's change (the owner's 18:3x turns: a second settle 0.5 s after the
       first cleaned the same turn), until a finger lands after it or it is old */
    CHECK("the first look at a turn: the turn", turn_hint_holds(100.0, 100.4, 99.9, 2.0));
    CHECK("a second look 0.5 s later: still the turn", turn_hint_holds(100.0, 100.9, 99.9, 2.0));
    CHECK("the tap that turned the page landed before its announcement: the turn", turn_hint_holds(100.0, 100.4, 99.95, 2.0));
    CHECK("a finger landed after it (a menu tap): not the turn", !turn_hint_holds(100.0, 100.9, 100.5, 2.0));
    CHECK("older than the window: not the turn", !turn_hint_holds(100.0, 102.0, 99.9, 2.0));
    CHECK("no announcement: not a turn", !turn_hint_holds(0.0, 100.4, 0.0, 2.0));
    /* only an empty slot with bit 3 announces a turn; BookedNotes' SCRUB (bits 0 and 3 on a real box) is a paint */
    CHECK("the reader's announcement: an empty slot, flag 8", ring_turn_hint(0, 0, 8));
    CHECK("BookedNotes' SCRUB (flag 9 on a box) is not an announcement", !ring_turn_hint(200, 120, 9));
    CHECK("flag 8 on a real box is not an announcement", !ring_turn_hint(200, 120, 8));
    CHECK("an empty slot with flag 9 is not an announcement", !ring_turn_hint(0, 0, 9));
    CHECK("an empty slot with no flags is not an announcement", !ring_turn_hint(0, 0, 0));
    /* --charging: the words for the battery, and the line drawn centred in its cell */
    CHECK("charging at 47 %: CHARGING", charge_word("Charging", 1, 47) == 0);
    CHECK("full: CHARGED", charge_word("Full", 1, 100) == 1);
    CHECK("100 % still charging: CHARGED", charge_word("Charging", 1, 100) == 1);
    CHECK("on a charger, not charging (too warm): PLUGGED IN", charge_word("Not charging", 1, 80) == 2);
    CHECK("on battery: no line, the plain picture", charge_word("Discharging", 0, 47) == -1);
    CHECK("unplugged while full: no line", charge_word("Full", 0, 100) == -1);
    {
        static unsigned char cell[CHARGE_W * CHARGE_GLYPH_H];
        int w = charge_compose(cell, CHARGE_W, 0, 47);
        int expect = charge_glyphs[0].w + charge_glyph_for('4')->w + charge_glyph_for('7')->w + charge_glyph_for('%')->w;
        CHECK("CHARGING 47%: the word, two digits and the sign", w == expect);
        int x0 = CHARGE_W, x1 = -1; for (int y = 0; y < CHARGE_GLYPH_H; y++) for (int x = 0; x < CHARGE_W; x++) if (cell[y * CHARGE_W + x] > 128) { if (x < x0) x0 = x; if (x > x1) x1 = x; }
        CHECK("centred in the band (ink within 6 px of centre)", x1 > x0 && abs((x0 + x1) / 2 - CHARGE_W / 2) <= 6);
        CHECK("nothing at all for no line", charge_compose(cell, CHARGE_W, -1, 47) == 0 && cell[CHARGE_GLYPH_H / 2 * CHARGE_W + CHARGE_W / 2] == 0);
        CHECK("a charge it cannot read: the word alone", charge_compose(cell, CHARGE_W, 0, -1) == charge_glyphs[0].w);
        CHECK("over 100 reads as 100", charge_compose(cell, CHARGE_W, 1, 140) == charge_compose(cell, CHARGE_W, 1, 100));
        CHECK("the band lies between the illustration (to 1483) and the caption (from 1590)", CHARGE_Y > 1483 && CHARGE_Y + CHARGE_H < 1590 && CHARGE_X % 8 == 0 && CHARGE_W % 8 == 0 && CHARGE_Y % 8 == 0 && CHARGE_H % 8 == 0);
        /* the light picture (Dark theme off at the power off): black letters, the picture's own black kept */
        CHECK("dark picture: white letters over black", charge_ink(0, 255, 0) == 255 && charge_ink(0, 0, 0) == 0);
        CHECK("light picture: black letters over white", charge_ink(255, 255, 1) == 0 && charge_ink(255, 0, 1) == 255);
        CHECK("light picture: a letter's soft edge is grey", charge_ink(255, 128, 1) == 127);
        CHECK("light picture: ink under a letter stays black", charge_ink(0, 0, 1) == 0);
        { static unsigned char b[64]; memset(b, 0, sizeof b); CHECK("a black band is the dark picture", !charge_band_light(b, 64)); memset(b, 255, sizeof b); CHECK("a white band is the light picture", charge_band_light(b, 64)); }
        /* mock-ups on the real picture when asked (CHARGE_MOCK_DIR): the panel's 16 greys are what the PGM shows */
        const char *dir = getenv("CHARGE_MOCK_DIR"), *pic = getenv("CHARGE_PICTURE");
        if (dir && pic) {
            FILE *f = fopen(pic, "rb"); static unsigned char img[W * H]; unsigned pw, ph, mx;
            if (f && fscanf(f, "P5 %u %u %u", &pw, &ph, &mx) == 3 && pw == W && ph == H && fgetc(f) >= 0 && fread(img, 1, sizeof img, f) == sizeof img) {
                int band_black = 1; for (int y = 0; y < CHARGE_H; y++) for (int x = 0; x < CHARGE_W; x++) if (img[(CHARGE_Y + y) * W + CHARGE_X + x] > 8) band_black = 0;
                CHECK("the picture is black under the whole band", band_black);
                const int words[4] = { 0, 1, 2, 0 }, caps[4] = { 47, 100, 99, 47 };
                for (int k = 0; k < 4; k++) {
                    const int light = k == 3;   /* the fourth: the light picture */
                    static unsigned char out[W * H]; memcpy(out, img, sizeof out); if (light) for (size_t i = 0; i < sizeof out; i++) out[i] = 255 - out[i];
                    charge_compose(cell, CHARGE_W, words[k], caps[k]);
                    for (int y = 0; y < CHARGE_GLYPH_H; y++) for (int x = 0; x < CHARGE_W; x++) { unsigned char *o = &out[(CHARGE_Y + CHARGE_CELL_Y + y) * W + CHARGE_X + x]; *o = charge_ink(*o, cell[y * CHARGE_W + x], light); }
                    for (size_t i = 0; i < sizeof out; i++) out[i] = (unsigned char)((out[i] >> 4) * 17);   /* the panel's 16 levels */
                    char path[512]; snprintf(path, sizeof path, "%s/charge-%d.pgm", dir, k); FILE *o = fopen(path, "wb");
                    if (o) { fprintf(o, "P5\n%u %u\n255\n", W, H); fwrite(out, 1, sizeof out, o); fclose(o); }
                }
            }
            if (f) fclose(f);
        }
    }
    /* the user's powered-off picture (2026-10-11): its tone as the app judges it, and when it is shown inverted */
    {
        static unsigned char pic[W * H]; memset(pic, 0, sizeof pic);
        CHECK("an all-black picture is dark", !pic_light(pic, W, H));
        memset(pic, 255, sizeof pic); CHECK("an all-white picture is light", pic_light(pic, W, H));
        memset(pic, 128, sizeof pic); CHECK("grey 128 is light (above 127, as the app)", pic_light(pic, W, H));
        memset(pic, 127, sizeof pic); CHECK("grey 127 is dark", !pic_light(pic, W, H));
        CHECK("following, Dark theme, a light picture: inverted", off_invert(1, 1, 1));
        CHECK("following, Dark theme, a dark picture: as it is", !off_invert(1, 1, 0));
        CHECK("following, light theme, a dark picture (the built-in one): inverted", off_invert(1, 0, 0));
        CHECK("following, light theme, a light picture: as it is", !off_invert(1, 0, 1));
        CHECK("not following: never inverted", !off_invert(0, 0, 0) && !off_invert(0, 1, 1));
    }
    /* light_sys (2026-10-12): which screens clean on a big change with Dark theme off, and what is big */
    CHECK("the launcher (home, drawer) is a system screen", light_sys_pkg("com.android.launcher3"));
    CHECK("the Pixel launcher (QPR2 home, drawer) is too", light_sys_pkg("com.google.android.apps.nexuslauncher"));
    CHECK("Settings' search (QPR2) is too", light_sys_pkg("com.google.android.settings.intelligence"));
    CHECK("Settings and E-Ink Settings are", light_sys_pkg("com.android.settings") && light_sys_pkg("com.bookedos.epdsettings"));
    CHECK("SystemUI (shade, quick settings) is", light_sys_pkg("com.android.systemui"));
    CHECK("the reader and the notes app are not (they own their refresh)", !light_sys_pkg("com.bookedos.reader") && !light_sys_pkg("com.bookedos.inknotes"));
    CHECK("a browser is not (a clean on every scroll)", !light_sys_pkg("com.brave.browser") && !light_sys_pkg("com.android.chrome"));
    /* ring_dilate_v: the row walk gives exactly the column walk's mask (random masks, several radii and sizes) */
    { static unsigned char in[120 * 90], o1[120 * 90], o2[120 * 90]; static unsigned char cnt[120]; unsigned seed = 12345; int same = 1;
      const unsigned ws[] = { 120, 7, 1, 33 }, hs[] = { 90, 5, 40, 1 }; const int rs[] = { 3, 6, 1, 0, 12 };
      for (int wi = 0; wi < 4 && same; wi++) for (int ri = 0; ri < 5 && same; ri++) for (int rep = 0; rep < 3 && same; rep++) {
        unsigned w = ws[wi], h = hs[wi]; int R = rs[ri];
        for (unsigned i = 0; i < w * h; i++) { seed = seed * 1103515245u + 12345u; in[i] = (seed >> 16) % 7 == 0; }
        ring_dilate_v(in, o1, cnt, w, h, R); ring_dilate_v_ref(in, o2, w, h, R);
        if (memcmp(o1, o2, (size_t)w * h) != 0) same = 0; }
      CHECK("the row-by-row dilation equals the column walk on 60 random masks", same);
      memset(in, 0, sizeof in); ring_dilate_v(in, o1, cnt, 120, 90, 4); int any = 0; for (unsigned i = 0; i < 120 * 90; i++) any |= o1[i];
      CHECK("an empty mask dilates to nothing", !any);
      memset(in, 0, sizeof in); in[45 * 120 + 60] = 1; ring_dilate_v(in, o1, cnt, 120, 90, 4); int n = 0; for (unsigned i = 0; i < 120 * 90; i++) n += o1[i];
      CHECK("one seed reaches 2R+1 rows of its column", n == 9 && o1[41 * 120 + 60] && o1[49 * 120 + 60] && !o1[40 * 120 + 60] && !o1[45 * 120 + 61]); }
    CHECK("the whole screen is big", light_big(W, H, W, H));
    CHECK("the drawer or the shade, most of the screen, is big", light_big(W, 1300, W, H));
    CHECK("a third of the screen is big", light_big(W, H / 3 + 1, W, H));
    CHECK("the clock in the status bar is small", !light_big(120, 40, W, H));
    CHECK("a switch flipping is small", !light_big(200, 120, W, H));
    /* edge_gesture: where a finger lands decides whether its big change waits for the clean (home, back, the Quick Panel) */
    CHECK("upright: a finger landing on the status bar is a gesture (the Quick Panel's swipe)", edge_gesture(0, 600, 30, W, H));
    CHECK("upright: the bottom 48dp is (home and recents)", edge_gesture(0, 600, H - 50, W, H) && edge_gesture(0, 600, H - 102, W, H));
    CHECK("upright: just above the bottom zone is not", !edge_gesture(0, 600, H - 103, W, H));
    CHECK("upright: the left and right sides are (back)", edge_gesture(0, 20, 800, W, H) && edge_gesture(0, W - 20, 800, W, H));
    CHECK("upright: the middle of a list is not (a scroll stays live)", !edge_gesture(0, 600, 800, W, H));
    CHECK("upright: the drawer's swipe from the middle is not", !edge_gesture(0, 632, 1450, W, H));
    CHECK("upright: the top strip ends at 36dp (76 px)", edge_gesture(0, 600, 75, W, H) && !edge_gesture(0, 600, 76, W, H));
    CHECK("upside down: the panel's last rows are the user's top", edge_gesture(2, 600, H - 30, W, H) && !edge_gesture(2, 600, 800, W, H));
    CHECK("landscape 90: the panel's right side is the user's top", edge_gesture(1, W - 30, 800, W, H) && !edge_gesture(1, 640, 800, W, H));
    CHECK("landscape 90: the panel's left side is the user's bottom (home)", edge_gesture(1, 50, 800, W, H));
    CHECK("landscape 270: the panel's left side is the user's top", edge_gesture(3, 30, 800, W, H) && !edge_gesture(3, 640, 800, W, H));
    CHECK("the zone is named: the top 1, the bottom 2, a side 3", edge_gesture(0, 600, 30, W, H) == 1 && edge_gesture(0, 600, H - 50, W, H) == 2 && edge_gesture(0, 20, 800, W, H) == 3 && edge_gesture(0, W - 20, 800, W, H) == 3);
    CHECK("a bottom corner is the bottom (home), not a side", edge_gesture(0, 20, H - 20, W, H) == 2);
    /* ring_pic_header_ok: the app's picture file is taken only when it is the box the request named, whole */
    { unsigned char hd[16] = {'E','P','D','P', 1,0,0,0, 0,0, 84,0, 0xF0,0x04, 0x3C,0x06};   /* x 0, y 84, w 1264, h 1596 */
      size_t full = 16 + (size_t)1264 * 1596 * 4;
      CHECK("a picture of the request's box, with every row, is taken", ring_pic_header_ok(hd, full, 0, 84, 1264, 1596, W, H));
      CHECK("a file short of its last row is not", !ring_pic_header_ok(hd, full - 1, 0, 84, 1264, 1596, W, H));
      CHECK("a picture of another box is not", !ring_pic_header_ok(hd, full, 0, 0, 1264, 1680, W, H));
      hd[4] = 2; CHECK("another version is not", !ring_pic_header_ok(hd, full, 0, 84, 1264, 1596, W, H)); hd[4] = 1;
      hd[0] = 'X'; CHECK("another magic is not", !ring_pic_header_ok(hd, full, 0, 84, 1264, 1596, W, H)); hd[0] = 'E';
      unsigned char hd2[16] = {'E','P','D','P', 1,0,0,0, 0,0, 0,0, 0xF0,0x04, 0x90,0x06};   /* 1264 x 1680 at 0,0 */
      CHECK("the whole panel is taken", ring_pic_header_ok(hd2, 16 + (size_t)W * H * 4, 0, 0, W, H, W, H));
      unsigned char hd3[16] = {'E','P','D','P', 1,0,0,0, 100,0, 0,0, 0xF0,0x04, 0x90,0x06};   /* 1264 wide at x 100: past the panel */
      CHECK("a box past the panel's edge is not", !ring_pic_header_ok(hd3, 16 + (size_t)W * H * 4, 100, 0, W, H, W, H)); }
    /* page_hold (2026-12-04): a page turned with a button in a reader that leaves its painting to the daemon (KOReader): the
       press at 100.0, the hold to 100.3, the new page's one frame at 100.12 */
    CHECK("the new page's settle waits for the hold, which would refuse it", page_hold_waits(100.23, 100.3, 0));
    CHECK("and runs as the hold ends", !page_hold_waits(100.3, 100.3, 0));
    CHECK("an app that paints its own pages keeps its settles as they were", !page_hold_waits(100.23, 100.3, 1));
    CHECK("no page turn, no wait", !page_hold_waits(100.0, 0, 0));
    CHECK("a page that reached the glass gets no second look", !page_unseen(101.0, 100.0, 0.3, 100.31));
    CHECK("a press that sent nothing is looked at 0.5 s after its hold", page_unseen(100.81, 100.0, 0.3, 99.0) && !page_unseen(100.7, 100.0, 0.3, 99.0));
    CHECK("no press, no look, however long since the last update", !page_unseen(500.0, 0, 0.3, 99.0));
    /* Manual refresh only (2026-12-04) */
    CHECK("manual: no counted clean, our own pages included", clean_every(1, 0, -1, 1) == 0 && clean_every(1, 1, -1, 1) == 0);
    CHECK("manual is its own state: an interval read later does not bring the cleans back", clean_every(1, 0, 10, 1) == 0 && clean_every(1, 1, 0, 1) == 0);
    CHECK("not manual: our own pages every 8, also over a pinned -1, as before", clean_every(0, 1, 0, 1) == 8 && clean_every(0, 1, -1, 0) == 8);
    CHECK("not manual: never, a set interval, automatic 10 or none, as before", clean_every(0, 0, -1, 1) == 0 && clean_every(0, 0, 25, 0) == 25 && clean_every(0, 0, 0, 1) == 10 && clean_every(0, 0, 0, 0) == 0);
    CHECK("manual: a rotation's repaint is a partial", repaint_soft(1, 0, 0));
    CHECK("manual: a wake's, and one asked for or owed, is a full one", !repaint_soft(1, 1, 0) && !repaint_soft(1, 0, 1));
    CHECK("not manual: every whole-screen repaint is a full one, as before", !repaint_soft(0, 0, 0) && !repaint_soft(0, 1, 1));

    /* the stock refresh profile (2026-12-12): Boox 4.3.1's Regal / HD / Speed */
    { enum { HD = 0, REGAL = 1, SPEED = 2, UNSET = -1 };
      CHECK("stock: a system app with no rule runs HD, another app Speed, as 4.3.1", stock_resolve(STOCK_CLASS_SYSTEM, UNSET, HD, SPEED) == HD && stock_resolve(STOCK_CLASS_OTHER, UNSET, HD, SPEED) == SPEED);
      CHECK("stock: an app not classified yet runs HD, never Speed, whatever its rule says", stock_resolve(STOCK_CLASS_UNKNOWN, UNSET, HD, SPEED) == HD && stock_resolve(STOCK_CLASS_UNKNOWN, SPEED, HD, SPEED) == HD && stock_resolve(STOCK_CLASS_UNKNOWN, UNSET, SPEED, SPEED) == HD);
      CHECK("stock: Regal is honoured for other and system apps, not before the class is known", stock_resolve(STOCK_CLASS_OTHER, REGAL, HD, SPEED) == REGAL && stock_resolve(STOCK_CLASS_SYSTEM, REGAL, HD, SPEED) == REGAL && stock_resolve(STOCK_CLASS_UNKNOWN, REGAL, HD, SPEED) == HD);
      CHECK("stock: a system default of Regal is used", stock_resolve(STOCK_CLASS_SYSTEM, UNSET, REGAL, SPEED) == REGAL);
      CHECK("stock: an app's own HD or Speed rule wins over its class", stock_resolve(STOCK_CLASS_OTHER, HD, HD, SPEED) == HD && stock_resolve(STOCK_CLASS_SYSTEM, SPEED, HD, SPEED) == SPEED);
      int c = 0, m = 0, i;
      for (i = 1; i < 20; i++) m = stock_release(&c, m, 20, HD);
      CHECK("stock HD: 19 releases, no clean yet and no Regal mark", m == 0 && c == 19);
      m = stock_release(&c, m, 20, HD);
      CHECK("stock HD: the 20th release makes the next settle a GC16 full and starts the count again", m == STOCK_NEXT_GC16 && c == 0);
      struct stock_send r = stock_send_rec(HD, m, 1, 0, 0, 255);
      CHECK("stock: the tap clean is GC16, full, the whole screen, flag 0x1000, temperature 20, spent when accepted", r.wave == 2 && r.full == 1 && r.whole && r.flags == 0x1000 && r.temp == 20 && r.consumes);
      c = 0; m = stock_release(&c, 0, 20, REGAL);
      r = stock_send_rec(REGAL, m, 1, 0, 0, 255);
      CHECK("stock Regal: a release marks the next settle waveform 16, partial, temperature 20 (the ioctl went at the release)", m == STOCK_NEXT_REGAL && r.wave == 16 && !r.full && !r.flags && r.temp == 20 && r.consumes && !r.whole);
      r = stock_send_rec(REGAL, m, 0, 0, 0, 255);
      CHECK("stock Regal: with 16 not cleared, waveform 5", r.wave == 5);
      c = 0; m = stock_release(&c, 0, 20, REGAL); m = stock_release(&c, m, 20, REGAL);
      CHECK("stock Regal: two releases before a settle: counted twice, one mark for the next settle", c == 2 && m == STOCK_NEXT_REGAL);
      c = 0; m = 0; for (i = 0; i < 40; i++) m = stock_release(&c, m, 1, SPEED);
      CHECK("stock Speed: releases are not counted and never arm a clean (4.3.1 gives Speed no release action)", c == 0 && m == 0);
      c = 18; m = stock_release(&c, STOCK_NEXT_REGAL, 20, REGAL); m = stock_release(&c, m, 20, REGAL);
      CHECK("stock Regal: on the 20th release the full clean wins over the Regal mark", m == STOCK_NEXT_GC16 && stock_send_rec(REGAL, m, 1, 0, 0, 255).wave == 2);
      c = 0; m = 0; for (i = 0; i < 60; i++) m = stock_release(&c, m, 0, HD);
      CHECK("stock: gc_taps 0 never cleans", m == 0);
      c = 0; m = stock_release(&c, 0, 1, HD);
      CHECK("stock: gc_taps 1 cleans on every release", m == STOCK_NEXT_GC16 && c == 0);
      r = stock_send_rec(HD, 0, 1, 0, 0, 2);
      CHECK("stock HD: an ordinary settle is waveform 255 whatever the caller asked, partial, no flags, temperature 20, nothing spent", r.wave == 255 && !r.full && !r.flags && r.temp == 20 && !r.consumes);
      r = stock_send_rec(REGAL, 0, 1, 0, 0, 255);
      CHECK("stock Regal: a settle with no release behind it is 255 like HD", r.wave == 255);
      r = stock_send_rec(SPEED, 0, 1, 1, 0, 255);
      CHECK("stock Speed: live is A2 with the dither flag, partial, temperature 20", r.wave == 4 && r.flags == 0x2000 && !r.full && r.temp == 20);
      r = stock_send_rec(SPEED, 0, 1, 0, 0, 255);
      CHECK("stock Speed: its settle (the stream's last frame) is A2 with the dither flag too", r.wave == 4 && r.flags == 0x2000 && !r.full);
      r = stock_send_rec(HD, STOCK_NEXT_GC16, 1, 1, 0, 4);
      CHECK("stock HD: a live drag frame never carries or spends the tap clean", r.wave == 4 && !r.full && !r.consumes);
      r = stock_send_rec(REGAL, STOCK_NEXT_REGAL, 1, 0, 1, 2);
      CHECK("stock: a full clean the caller asked for keeps its waveform and spends a pending mark", r.wave == 2 && r.full && r.consumes && !r.flags);
      r = stock_send_rec(HD, STOCK_NEXT_GC16, 1, 0, 1, 2);
      CHECK("stock: a requested full clean that lands on the tap count is the tap clean: GC16, whole screen, 0x1000, spent", r.wave == 2 && r.full && r.whole && r.flags == 0x1000 && r.consumes);
      r = stock_send_rec(HD, STOCK_NEXT_GC16, 1, 0, 1, 255);
      CHECK("stock HD: a requested full in waveform 255 on the tap count still goes out as the GC16 tap clean", r.wave == 2 && r.whole && r.flags == 0x1000);
      r = stock_send_rec(HD, 0, 1, 0, 1, 2);
      CHECK("stock: a requested full clean with nothing pending spends nothing", r.full && !r.consumes && r.temp == 20);
      CHECK("stock: nothing pending, no settle", !stock_settle_due(1000, 0, 0));
      CHECK("stock: a settle 20 ms after the last change, not before", !stock_settle_due(1019, 1000, 1000) && stock_settle_due(1020, 1000, 1000));
      CHECK("stock: content that never goes quiet still goes out 400 ms after its first change", !stock_settle_due(1399, 1000, 1390) && stock_settle_due(1400, 1000, 1390));
      CHECK("stock Speed: always live", stock_live(SPEED, 0, 0, 5000, 0));
      CHECK("stock HD: live while dragging and until 1 s after the last drag frame", stock_live(HD, 1, 1, 5000, 0) && stock_live(HD, 1, 0, 5999, 5000) && !stock_live(HD, 1, 0, 6000, 5000));
      CHECK("stock HD: no drag, no live; the switch off, never live", !stock_live(HD, 1, 0, 5000, 0) && !stock_live(REGAL, 0, 1, 5000, 4999));
      /* our Fast and Auto beside them, and a mode picked for now (2026-12-15) */
      { enum { FAST = 3, AUTO = 4 };
        CHECK("stock: Fast and Auto are honoured as a rule and as a default, not before the class is known", stock_resolve(STOCK_CLASS_OTHER, FAST, REGAL, REGAL) == FAST && stock_resolve(STOCK_CLASS_SYSTEM, UNSET, AUTO, REGAL) == AUTO && stock_resolve(STOCK_CLASS_UNKNOWN, AUTO, REGAL, REGAL) == HD);
        CHECK("picked for now: holds in its app while the saved mode stays", stock_temp_holds(1, 0, REGAL, REGAL));
        CHECK("picked for now: a newly saved mode for the app ends it", !stock_temp_holds(1, 0, REGAL, FAST));
        CHECK("picked for now: waits under our panel, the shade or the lock screen", stock_temp_holds(0, 1, REGAL, HD));
        CHECK("picked for now: another app in front ends it", !stock_temp_holds(0, 0, REGAL, REGAL)); }
    }
    /* sound playing or not, from two real reports of a Go 7 (2026-12-27): nothing playing, and a video with sound */
    { static const char *const rep[2] = { "audio-idle.txt", "audio-play.txt" }; int busy[2] = { -1, -1 };
      for (int k = 0; k < 2; k++) {
          char path[512], l[256]; snprintf(path, sizeof path, "%s/%s", HERE, rep[k]); FILE *f = fopen(path, "r"); int out = 0;
          if (!f) continue;
          for (busy[k] = 0; fgets(l, sizeof l, f);) busy[k] += audio_out_busy(l, &out);
          fclose(f);
      }
      CHECK("nothing plays: closed threads logged as out of standby are not sound", busy[0] == 0);
      { int out = 0, n = 0; static const char *const cut[] = { "Output thread 0xb4000077e829c790, name AudioOut_D, tid 2418, type 0 (MIXER):\n", "  Standby: yes\n",
            "Historical Thread Log 12-27 21:04:47.288 - \n", "- Output thread 0xb4000075f24cf820, name AudioOut_25, tid 2428, type 4 (OFFLOAD):\n", "-   Standby: no\n" };
        for (unsigned i = 0; i < sizeof cut / sizeof *cut; i++) n += audio_out_busy(cut[i], &out);
        CHECK("headphones that dropped mid-song: the closed output is not sound", n == 0); }
      CHECK("a video with sound plays: an output is out of standby", busy[1] > 0); }
    /* the moving frames (2026-12-31): Dark's scroll, our Auto */
    { enum { HD = 0, REGAL = 1, SPEED = 2, FAST = 3, AUTO = 4 };
      CHECK("moving: a tap's wobble is no scroll, a travelled finger is", !mv_is_scroll(4, -20, 0, 1) && mv_is_scroll(0, -25, 0, 1) && mv_is_scroll(25, 0, 0, 0));
      CHECK("moving: a swipe from an edge is a gesture, a list scrolled from the strip is not", !mv_is_scroll(0, 90, 1, 1) && !mv_is_scroll(90, 0, 3, 0) && mv_is_scroll(0, 90, 3, 1));
      CHECK("moving: a scroll is painted as it moves in every mode", mv_live(HD, 1, 1, 1, 0) && mv_live(REGAL, 1, 1, 1, 0) && mv_live(SPEED, 1, 1, 1, 0) && mv_live(FAST, 1, 1, 1, 0) && mv_live(AUTO, 1, 1, 1, 0));
      CHECK("moving: HD and Regal keep their drag switch, Auto has none", !mv_live(HD, 0, 1, 1, 0) && !mv_live(REGAL, 0, 1, 1, 0) && mv_live(AUTO, 0, 1, 1, 0));
      CHECK("moving: with no finger only Speed and Fast, from the second frame, never typing", mv_live(SPEED, 1, 0, 2, 0) && mv_live(FAST, 1, 0, 2, 0) && !mv_live(SPEED, 1, 0, 1, 0) && !mv_live(SPEED, 1, 0, 9, 1) && !mv_live(REGAL, 1, 0, 9, 0) && !mv_live(AUTO, 1, 0, 9, 0));
      CHECK("moving: the fling is the same scroll for 3 s after the lift", auto_scrolling(1, 1, 9000, 0) && auto_scrolling(1, 0, 9000, 6001) && !auto_scrolling(1, 0, 9000, 6000) && !auto_scrolling(1, 0, 9000, 0) && !auto_scrolling(0, 1, 9000, 0));
      CHECK("moving: at rest a second after the lift and still, not before", auto_rested(0, 150, 1000, 1000) && !auto_rested(0, 149, 5000, 1000) && !auto_rested(0, 900, 999, 1000));
      CHECK("moving: a finger held still waits half as long again", !auto_rested(1, 1499, 0, 1000) && auto_rested(1, 1500, 0, 1000));
      CHECK("moving: the counted clean at ten, left alone, never at 0", auto_clean_due(10, 10, 5000, 5000) && !auto_clean_due(9, 10, 5000, 5000) && !auto_clean_due(10, 10, 4999, 5000) && !auto_clean_due(99, 0, 9000, 5000)); }
    printf("%d cases, %d failed\n", cases, fails);
    return fails ? 1 : 0;
}
