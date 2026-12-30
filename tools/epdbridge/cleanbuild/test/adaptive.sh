#!/bin/sh
# SPDX-License-Identifier: AGPL-3.0-only
# Run inside the Linux builder. Compile a temporary daemon with fake display I/O.
set -eu
cd "$(dirname "$0")/.."
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
sed '
  /^static double now(void) {/s/{/{ if (test_time) return test_time;/
  /^static void state_write(void) {/s/{/{ return;/
  /^static int driver_busy(double t) {/s/{/{ return test_busy;/
  /^static int coord_hold(double t) {/s/{/{ return 0;/
  /^static int detect_merge(void) {/s/{/{ return 1;/
  /^static int plot_fb(void) {/s/{/{ return 1;/
  /^static int plane_mostly_dark(.*) {/s/{/{ return test_dark;/
  /^    double ti0 = now();$/s/^/    if (quick_sending) test_time += test_prepare_s; /
  s/int r = ioctl(fd, CMD_UPDATE, u);/int r = mock_update(u);/
' epdbridge.c > "$work/fixture.c"
test "$(grep -c 'int r = mock_update' "$work/fixture.c")" -eq 1
cc -O1 -I. -I"$work" -I/usr/include/libdrm test/adaptive_test.c -lpthread -lm -o "$work/test"
"$work/test"
