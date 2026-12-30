// SPDX-License-Identifier: AGPL-3.0-only
#include <assert.h>
struct ebc_update;
static int test_busy, test_dark;
static double test_time, test_prepare_s;
static int mock_update(struct ebc_update *u);
static int calls, refuse;
#define HOME_LAUNCHER "com.android.launcher3"
#define main unused_daemon_main
#include "fixture.c"
#undef main

/* Exercise the display path with a recording controller. */
static struct ebc_update record[8];
static int mock_update(struct ebc_update *u) {
    assert(calls < 8);
    record[calls++] = *u;
    return refuse ? -1 : 0;
}

static void parse_settings(const char *text) {
    char path[] = "/tmp/adaptive-rule-XXXXXX";
    int fd = mkstemp(path);
    assert(fd >= 0 && write(fd, text, strlen(text)) == (ssize_t)strlen(text));
    close(fd);
    cfg_adaptive_mode = stock_forced = 0;
    n_stock_rules = 0;
    cfg_refresh_experimental = 0;
    parse_conf(path);
    unlink(path);
    adaptive_configure();
}
/* Exercise real stock resolution, refresh_rect and controller records.
   Test timestamps are synthetic, not measurements of the glass. */
static void switch_to(const char *pkg) {
    if (quick_enabled && strcmp(fg_pkg, pkg)) quick_focus(pkg);
    strcpy(fg_pkg, pkg);
    stock_refresh_fg();
}
static void switch_input(double t, int edge) {
    test_time = t;
    touch_down_at = t-.21;
    t_last_ev = t-.09;
    t_edge = edge ? 2 : 0;
    busy_until = stock_gate_floor = 0;
    dirty = pending = 1;
    rw = SCREEN_W; rh = SCREEN_H;
    last_frame = edge ? t-.049 : t;
    assert(!quick_active());
}
static void replay_switch_flash(void) {
    calls = refuse = 0;
    test_time = 500;
    strcpy(fg_pkg, "org.example.reader");
    parse_settings("adaptive_mode=0\n");
    assert(!quick_enabled);
    parse_settings("adaptive_mode=1\nstock_app=org.example.reader:regal\nstock_app=" HOME_LAUNCHER ":auto\n");
    assert(quick_enabled);
    stock_refresh_fg();
    switch_input(501, 1);
    assert(quick_nav_hold(501) && quick_nav_hold(501.08) && !quick_nav_hold(501.18));
    dark_early_until = 502;
    light_early_try(501);
    assert(!calls);
    want_clean = scrolled_since_clean = 1;
    light_retry_at = 501.8;
    switch_to(HOME_LAUNCHER);
    assert(quick_active() && !quick.spent && stock_cur == STOCK_AUTO);
    quick_tick(now(), 0);
    assert(!calls && !quick.spent && pending);
    last_frame = test_time += .018;
    quick_tick(now(), 0);
    assert(calls == 1 && !pending && !dirty && quick.spent);
    assert(!want_clean && !scrolled_since_clean && !light_retry_at && !light_second_at && !light_check_at);
    assert(record[0].width == 1264 && record[0].height == 1680);
    assert(record[0].waveform_mode == WAVE_GC16 && record[0].update_mode == UPD_FULL);
    /* Repeated focus, splash, late redraw and idle cannot buy another pass. */
    switch_to(HOME_LAUNCHER);
    test_time = 501.6;
    switch_to("org.example.splash");
    switch_to(HOME_LAUNCHER);
    busy_until = 0;
    for (int i=0; i<6; i++) {
        last_frame = test_time++;
        dirty = pending = 1;
        dark_early_until = test_time+1;
        light_early_try(now());
        quick_tick(now(), 0);
        assert(quick_active() && !light_sys_wants(now(), 0, rw, rh) && calls == 1);
    }
    /* Home -> Kindle. No flash on the old frame or on a small icon. */
    switch_input(510, 0);
    switch_to("org.example.reader");
    assert(stock_cur == STOCK_REGAL);
    last_frame -= .29;
    quick_tick(now(), 0);
    last_frame = test_time += .01;
    rw = rh = 48;
    quick_tick(now(), 0);
    rw = SCREEN_W; rh = SCREEN_H;
    last_frame = test_time += .03;
    test_busy = 1;
    quick_tick(now(), 0);
    assert(calls == 1 && pending);
    test_busy = 0;
    test_time += .04;
    quick_tick(now(), 0);
    assert(calls == 1 && quick.spent && dirty && pending);
    last_frame = test_time += .01;
    quick_tick(now(), 0);
    assert(calls == 1); /* no retry after the busy frame */
    settled_send = 1;
    assert(!refresh_rect(WAVE_GC16, 0, 0, 0, rw, rh));
    settled_send = 0;
    assert(calls == 2 && !record[1].update_mode);
    /* A previous broad partial can itself flash. No extra full. */
    switch_input(512, 1);
    assert(!refresh_rect(WAVE_A2_REAL, 0, 0, 0, rw, rh));
    test_time += .02;
    switch_to(HOME_LAUNCHER);
    quick_tick(now(), 0);
    assert(calls == 3 && !record[2].update_mode && quick.spent);
    /* A refusal leaves the normal partial paint pending, no full retry. */
    switch_input(514, 0);
    switch_to("org.example.first");
    last_frame = test_time += .01;
    refuse = 1;
    quick_tick(now(), 0);
    refuse = 0;
    test_time += .1;
    quick_tick(now(), 0);
    assert(calls == 4 && pending && dirty && quick.spent && !light_retry_at);
    switch_input(516, 0);
    switch_to("org.example.second");
    last_frame = test_time += .101;
    quick_tick(now(), 0);
    assert(calls == 4 && pending && quick.spent);
    switch_input(518, 0);
    switch_to("org.example.second");
    assert(!quick_active());
    switch_to("com.android.systemui");
    assert(!quick_active());
    switch_to(HOME_LAUNCHER);
    assert(!quick_active());
    switch_input(520, 0);
    switch_to("org.example.first");
    secure_now = 1;
    quick_tick(now(), 0);
    secure_now = 0;
    assert(!quick_active() && calls == 4);
    switch_input(522, 0);
    light_second_at = 522.3;
    switch_to(HOME_LAUNCHER);
    quick_tick(now(), 0);
    assert(!light_second_at && quick.spent && calls == 4);
    assert(light_sys_send(now(), rw, rh, 0) == 0);
    assert(calls == 5 && !record[4].update_mode && !light_second_at);
    test_time += 5.0;
    switch_to("org.example.slowlaunch");
    quick_tick(now(), 0);
    assert(quick.spent && calls == 5);
    switch_input(528, 0);
    switch_to("org.example.other");
    last_frame = test_time += .01;
    quick_tick(now(), 0);
    assert(calls == 6 && record[5].update_mode == UPD_FULL);
    key_last_at = test_time += 1.0;
    assert(!quick_active());
    /* Preparation can overrun the deadline after the initial checks. */
    switch_input(531, 0);
    switch_to("org.example.browser");
    last_frame = test_time += .012;
    test_prepare_s = .095;
    quick_tick(now(), 1);
    test_prepare_s = 0;
    assert(calls == 6 && quick.spent && pending && dirty);
    puts("Single-flash switch replay passed.");
}
static void replay_redraw_guard(void) {
    /* Full-screen AUTO settles measured on the Go 7. The middle repeat
       arrived as one request for eight horizontal strips. */
    static const double first[] = {.070030, .055927, .061651};
    static const double again[] = {.566298, .820303, .509528};
    int old_bands = bands, old_ring = cfg_dark_ring;

    test_time = 550;
    parse_settings("adaptive_mode=1\nstock_other=regal\nstock_app=" HOME_LAUNCHER ":auto\n");
    cfg_dark_ring = 0;
    rx = ry = 0;
    have_prev = 1;
    for (int i = 0; i < 3; i++) {
        double start = 551 + 4*i;
        calls = 0;
        strcpy(fg_pkg, HOME_LAUNCHER);
        switch_input(start, 0);
        switch_to("org.example.reader");
        settled_send = 1;
        bands = 1;
        test_time = start + first[i];
        assert(!refresh(WAVE_GC16, 0) && calls == 1 && !record[0].update_mode);
        double sent = test_time;
        assert(quick.redraw_at == sent);
        test_time = start + again[i];
        switch_to("org.example.reader");  /* same app, new window */
        bands = i == 1 ? 8 : 1;
        busy_until = test_time + .2;  /* the duplicate cannot become a retry */
        assert(!refresh(WAVE_GC16, 0) && calls == 1);
        busy_until = 0;
        assert(!refresh(WAVE_GC16, 0) && calls == 1 && !busy_until);
        assert(!refresh_rect(WAVE_GC16, 0, 504, 1640, 256, 32) && calls == 2);
        test_time = sent + 1.999;
        assert(!refresh_rect(WAVE_GC16, 1, 0, 0, rw, rh) && calls == 2);
        test_time = sent + 2;
        quick_tick(now(), 0);
        assert(calls == 2 && quick.redraw_at == sent);
        assert(!refresh_rect(WAVE_GC16, 0, 0, 0, rw, rh) && calls == 3);
        settled_send = 0;
    }
    calls = 0;
    switch_input(564, 1);
    switch_to(HOME_LAUNCHER);
    last_frame = test_time += .012;
    quick_tick(now(), 1);
    assert(calls == 1 && record[0].update_mode && quick.redraw_at == now());
    settled_send = 1;
    test_time += .423;
    assert(!refresh_rect(WAVE_GC16, 0, 88, 0, 1128, 1672) && calls == 1);
    test_time += .003;
    assert(!refresh_rect(WAVE_GC16, 0, 8, 0, 1208, 1672) && calls == 1);
    test_time += .034;
    rx = 56; ry = 120; rw = 1104; rh = 1552;
    assert(!refresh(WAVE_GC16, 0) && calls == 1);
    rx = ry = 0; rw = SCREEN_W; rh = SCREEN_H;
    assert(!refresh(WAVE_GC16, 0) && calls == 1);
    /* Two different images can have the same damage rectangle. Preserve
       the final image with one partial confined to changed blocks. */
    cur_blk[40 * BW + 20] ^= 64;
    cur_blk[70 * BW + 36] ^= 32;
    busy_until = 0;   /* mock the first pass completing */
    bands = 8;
    assert(!refresh(WAVE_GC16, 0) && calls == 2 && !record[1].update_mode);
    assert(record[1].left == 160 && record[1].top == 320 &&
           record[1].width == 136 && record[1].height == 248);
    assert(!refresh(WAVE_GC16, 0) && calls == 2);
    bands = 1;
    key_last_at = test_time += .01;
    assert(!refresh_rect(WAVE_GC16, 0, 0, 0, rw, rh) && calls == 3);
    switch_input(565, 0);
    switch_to("org.example.app");
    refuse = 1;
    assert(refresh_rect(WAVE_GC16, 0, 0, 0, rw, rh) < 0 && !quick.redraw_at);
    refuse = 0;
    test_time += .04;
    assert(!refresh_rect(WAVE_GC16, 0, 0, 0, rw, rh) && calls == 5);
    assert(quick.redraw_at == now());
    vfy_attempt = 1;
    assert(!refresh_rect(WAVE_GC16, 0, 0, 0, rw, rh) && calls == 6);
    vfy_attempt = 0;
    clean_manual = 1;
    assert(!refresh_rect(WAVE_GC16, 1, 0, 0, rw, rh) && calls == 7);
    clean_manual = 0;
    settled_send = 0;
    parse_settings("adaptive_mode=0\n");
    cfg_dark_ring = old_ring;
    bands = old_bands;

    puts("Two-second switch redraw guard replay passed.");
}
static void replay_switch_ring(void) {
    struct ering ring = {0};
    struct ering_slot reset = {.wave = WAVE_GC16, .flags = 33, .w = SCREEN_W, .h = SCREEN_H};
    const char *destinations[] = {"com.bookedos.reader", "org.example.unknown"};
    test_time = 570;

    parse_settings("adaptive_mode=1\nstock_other=regal\n");
    for (int i = 0; i < 2; i++) {
        calls = 0;
        strcpy(fg_pkg, HOME_LAUNCHER);
        switch_input(571+i*3, 0);
        dark_early_until = test_time+.9;
        switch_to(destinations[i]);
        assert(quick_active() && !dark_early_until);
        last_frame = test_time += .03;
        quick_tick(now(), 1);
        assert(calls == 1 && record[0].update_mode && quick.redraw_at == now());
        ering = &ring;
        strcpy(ering_owner, fg_pkg);
        ering_tail = 0;
        ring.slot[0] = reset;
        ring.head = 1;
        test_time += .30;
        ering_tick();
        assert(ering_tail == 1 && qreq_l < 0 && !app2_at && !dirty && calls == 1);
        /* Manual clean and RESET in one batch. Only the clean survives. */
        ring.slot[1] = ring.slot[2] = reset;
        ring.slot[1].flags = 1;
        ring.head = 3;
        ering_tick();
        assert(ering_tail == 3 && qreq_l == 0 && qreq_full && !qreq_reset);
        qreq_l = -1;
        ering = NULL;
        ering_owner[0] = 0;
        ering_tail = 0;
        struct ering_slot page = reset;
        page.flags = 0;
        assert(!quick_launch_reset(&page));
        page.flags = 33 | 16;
        assert(!quick_launch_reset(&page));
        page.flags = 4;
        assert(!quick_launch_reset(&page));
        page = reset; page.h--;
        assert(!quick_launch_reset(&page));
        key_last_at = test_time += .1;
        assert(!quick_launch_reset(&reset));
    }
    switch_input(578, 1);
    switch_to(HOME_LAUNCHER);
    test_time += .31;
    pending = dirty = 0;
    rw = rh = 16;
    assert(quick_launch_reset(&reset) && pending && dirty && rw == SCREEN_W && rh == SCREEN_H);
    test_time += 2;
    assert(!quick_launch_reset(&reset));
    switch_input(581, 0);
    switch_to("com.bookedos.inknotes");
    assert(!quick_active() && !quick_launch_reset(&reset));
    parse_settings("adaptive_mode=0\n");

    puts("App-independent switch ring replay passed.");
}
static void replay_handoff(void) {
    have_prev = 1;
    parse_settings("adaptive_mode=1\nstock_other=regal\n");
    calls = 0;
    strcpy(fg_pkg, HOME_LAUNCHER);
    switch_input(665, 0);
    memset(prev_blk, 3*17, sizeof prev_blk);
    memset(cur_blk, 255, sizeof cur_blk);
    quick_source(touch_down_at);
    switch_to("org.example.other");
    last_frame = test_time-.027;
    quick_tick(now(), 1);
    assert(calls == 1 && record[0].update_mode && record[0].waveform_mode == WAVE_GC16);
    test_time += .51;
    settled_send = 1;
    memset(cur_blk, 3*17, sizeof cur_blk);
    assert(!refresh_rect(WAVE_GC16, 0, 0, 0, SCREEN_W, SCREEN_H));
    memset(cur_blk, 255, sizeof cur_blk);
    assert(!refresh_rect(WAVE_GC16, 0, 0, 0, SCREEN_W, SCREEN_H));
    assert(calls == 3 && !record[1].update_mode && !record[2].update_mode &&
           record[2].waveform_mode == WAVE_GLR16NM);
    settled_send = 0;
    switch_input(668, 1);
    t_vert = t_moved = t_down = 1;
    switch_to(HOME_LAUNCHER);
    last_frame = test_time += .06;
    quick_tick(now(), 1);
    assert(quick.wait_lift && !quick.spent && calls == 3);
    t_down = 0;
    scroll_up = test_time += .09;
    quick_tick(now(), 1);
    assert(!quick.spent && calls == 3);
    last_frame = test_time += .028;
    quick_tick(now(), 1);
    assert(calls == 4 && record[3].update_mode && record[3].waveform_mode == WAVE_GC16);
    t_vert = t_moved = 0;
    switch_input(671, 0);
    memset(prev_blk, 255, sizeof prev_blk);
    quick_source(touch_down_at);
    switch_to("org.example.other");
    last_frame = test_time-.026;
    quick_tick(now(), 1);
    assert(calls == 4 && !quick.spent);
    assert(quick_hold_settle(test_time+.05) && !quick_hold_settle(test_time+.101));
    last_frame = test_time += .101;
    quick_tick(now(), 1);
    assert(calls == 4 && quick.spent);
    strcpy(fg_pkg, HOME_LAUNCHER);
    switch_input(674, 0);
    memset(prev_blk, 255, sizeof prev_blk);
    memset(cur_blk, 90, sizeof cur_blk);
    quick_source(touch_down_at);
    switch_to("org.example.other");
    last_frame = test_time-.35;
    dirty = pending = 0;
    quick_tick(now(), 0);
    assert(calls == 5 && record[4].update_mode && record[4].waveform_mode == WAVE_GC16);
    strcpy(fg_pkg, HOME_LAUNCHER);
    switch_input(677, 0);
    quick_source(touch_down_at);
    switch_to("org.example.other");
    test_dark = 1;
    quick_tick(now(), 1);
    assert(!quick.spent && calls == 5);
    assert(quick_hold_settle(now()));
    test_dark = 0;
    quick_tick(now(), 1);
    assert(calls == 5);
    last_frame = test_time += .043;
    quick_tick(now(), 1);
    assert(calls == 6 && quick.spent && record[5].update_mode);
    assert(!quick_hold_settle(now()));
}
static void replay_adaptive_scroll(void) {
    test_time = 700;
    calls = 0;
    strcpy(fg_pkg, "org.example.covers");
    strcpy(scroll_pkg, fg_pkg);
    parse_settings("adaptive_mode=1\nstock_other=regal\nstock_drag_speed=1\n");
    stock_refresh_fg();
    switch_input(701, 0);
    ld_far = t_moved = t_vert = t_down = stock_in_drag = 1;
    have_prev = 1;
    rx = 0; ry = 160; rw = SCREEN_W; rh = 1200;
    memset(cur_blk, 255, sizeof cur_blk);
    for (int y = 0; y < BH; y+=3) memset(cur_blk + y*BW, 96, BW);
    assert(adaptive_scroll_scope() && !scroll_shaded(rx, ry, rw, rh));
    assert(!refresh_rect(WAVE_A2_REAL, 0, rx, ry, rw, rh));
    assert(record[0].waveform_mode == WAVE_A2_REAL && record[0].flags & STOCK_FLAG_DITHER);
    memset(cur_blk, 140, sizeof cur_blk);
    assert(scroll_shaded(rx, ry, rw, rh));
    assert(!refresh_rect(WAVE_A2_REAL, 0, rx, ry, rw, rh));
    assert(record[1].waveform_mode == WAVE_REGAL && !record[1].update_mode &&
           !(record[1].flags & STOCK_FLAG_DITHER));
    ld_far = 0; assert(!adaptive_scroll_scope()); ld_far = 1;
    scroll_pkg[0] = 0; assert(!adaptive_scroll_scope()); strcpy(scroll_pkg, fg_pkg);
    t_edge = 2; assert(!adaptive_scroll_scope()); t_edge = 0;
    secure_now = 1; assert(!adaptive_scroll_scope()); secure_now = 0;
    t_vert = 0; assert(!adaptive_scroll_scope()); t_vert = 1;
    stock_union_full = 1; assert(!adaptive_scroll_scope()); stock_union_full = 0;
    stock_drag_frame_at = test_time;
    t_down = 0;
    stock_lift_at = scroll_up = test_time;
    stock_taps = cfg_stock_gc_taps - 1;
    stock_marks = 0;
    stock_on_release("touch up");
    assert(!stock_marks && stock_taps == cfg_stock_gc_taps-1);
    assert(stock_window_open(701.119) && !stock_window_open(701.121));
    test_time += .125;
    settled_send = 1;
    refuse = 1;
    assert(stock_union_send(test_time) < 0 && ux0 >= 0 && adaptive_finished_up != scroll_up);
    refuse = 0;
    test_time += .06;
    assert(!stock_union_send(test_time));
    assert(calls == 4 && record[3].waveform_mode == WAVE_GLR16NM &&
           !record[3].update_mode && !(record[3].flags & STOCK_FLAG_DITHER) &&
           !a2_dirty && ux0 < 0 && adaptive_finished_up == scroll_up);
    assert(!stock_union_send(test_time) && calls == 4);
    test_time += .6;
    assert(!refresh_rect(wave_small, 0, rx, ry, rw, rh));
    assert(calls == 5 && record[4].waveform_mode == STOCK_WAVE_AUTO);
    settled_send = 0;
    key_last_at = test_time;
    assert(!adaptive_scroll_lift());
    parse_settings("adaptive_mode=0\nstock_other=regal\n");
    assert(stock_window_open(701.999) && !stock_window_open(702));
    stock_on_release("page key up");
    assert(stock_marks & STOCK_NEXT_GC16);
    ld_far = stock_marks = stock_in_drag = t_vert = t_moved = 0;
    parse_settings("adaptive_mode=0\n");

    puts("Adaptive scroll replay passed for shaded areas, text, lift, exclusions and tap counts.");
}

int main(void) {
    parse_settings("refresh_profile=experimental\nadaptive_mode=1\n");
    assert(quick_enabled && stock_forced && !cfg_refresh_experimental);
    parse_settings("refresh_profile=experimental\nadaptive_mode=0\n");
    assert(!quick_enabled && cfg_refresh_experimental && !stock_forced);
    cfg_secure_guard = 0;
    parse_settings("refresh_profile=experimental\nadaptive_mode=1\n");
    assert(!quick_enabled && cfg_refresh_experimental && !stock_forced);
    cfg_secure_guard = 1;
    dev = DEV_PALMA1;
    parse_settings("refresh_profile=experimental\nadaptive_mode=1\n");
    assert(!quick_enabled && cfg_refresh_experimental && !stock_forced);
    dev = DEV_GO7;
    cfg_dark_early_cut = 0;
    stock_list = "\n" HOME_LAUNCHER "\n";
    regions = 2;
    replay_switch_flash();
    replay_redraw_guard();
    replay_switch_ring();
    replay_handoff();
    replay_adaptive_scroll();
    puts("Adaptive refresh replay passed.");
}
