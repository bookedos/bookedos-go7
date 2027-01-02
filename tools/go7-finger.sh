#!/system/bin/sh
# SPDX-License-Identifier: AGPL-3.0-only
# A finger on the Go 7's touch screen, written into onyx_ts_istaric itself (type B multitouch, upright panel axes), so the
# display service sees a real finger: an injected Android event never reaches it. Root only. tools/refresh_try.py uses it.
#   go7-finger.sh swipe X Y0 Y1 [STEPS]     a vertical drag, one report about every 12 ms
exec 3> /dev/input/event5
P=/data/local/tmp/finger.$$; mkfifo $P; exec 4<> $P; rm -f $P   # an empty pipe: waiting on it is a pause without a program
Z='\0000\0000\0000\0000\0000\0000\0000\0000\0000\0000\0000\0000\0000\0000\0000\0000'
b() { o=$(($1 & 255)); O="$O\\0$((o >> 6))$(((o >> 3) & 7))$((o & 7))"; }
s() { O="$O$Z"; b $1; b 0; b $2; b $(($2 >> 8)); b $3; b $(($3 >> 8)); b $(($3 >> 16)); b $(($3 >> 24)); }
go() { s 0 0 0; print -n -u3 "$O"; O=; }
O=
# the kernel drops a coordinate equal to the last one: one pixel off first, then the place itself
down() { s 3 47 0; s 3 57 4242; s 1 330 1; s 3 53 $(($1 ^ 1)); s 3 53 $1; s 3 54 $(($2 ^ 1)); s 3 54 $2; s 3 48 12; s 3 58 60; go; }
up() { s 3 57 -1; s 1 330 0; go; }
t() { read u rest < /proc/uptime; echo "$1 $u"; }
[ "$1" = swipe ] || exit 2
y0=$3; y1=$4; n=${5:-60}
trap 'up' INT TERM HUP
down $2 $y0; t start
i=1; while [ $i -le $n ]; do s 3 54 $((y0 + (y1 - y0) * i / n)); go; read -t 0.012 -u4 x; i=$((i + 1)); done
up; t end
