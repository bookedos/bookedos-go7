#!/bin/sh
# SPDX-License-Identifier: AGPL-3.0-only
# Install a freshly built epdbridge on the Android 17 reader over adb, keeping the label init expects.
#
#   sh tools/a17-bridge-push.sh                 # tools/epdbridge/epdbridge.new
#   sh tools/a17-bridge-push.sh --rollback      # the binary saved before the push
#
# /system is ext4 on a plain dm-linear device here (vbmeta disabled), so a remount rw works, as it did on the
# LineageOS build (tools/reconnect.sh). The previous on-device binary is saved to tools/epdbridge/epdbridge.rollback.
cd "$(dirname "$0")/.." || exit 1
a() { adb ${BOOKEDOS_SERIAL:+-s "$BOOKEDOS_SERIAL"} "$@"; }
SRC=tools/epdbridge/epdbridge.new; [ "$1" = --rollback ] && SRC=tools/epdbridge/epdbridge.rollback
[ -f "$SRC" ] || { echo "!! $SRC missing"; exit 1; }
[ "$(a shell id -u | tr -d '\r')" = 0 ] || { echo "!! adb is not root"; exit 1; }
LBL=$(a shell "ls -Z /system/bin/epdbridge" | awk '{print $1}' | tr -d '\r')
echo "on-device label: $LBL, current sha $(a exec-out sha256sum /system/bin/epdbridge | cut -c1-16), new sha $(shasum -a 256 $SRC | cut -c1-16)"
[ "$1" = --rollback ] || a exec-out cat /system/bin/epdbridge > tools/epdbridge/epdbridge.rollback
a shell "mount -o remount,rw / && echo remount_rw_ok" | tr -d '\r' | grep -q remount_rw_ok || { echo "!! could not remount / read-write; nothing changed"; exit 1; }
a push "$SRC" /data/local/tmp/epdbridge.push >/dev/null
# the running bridge holds its binary (ETXTBSY on a plain copy): stage next to it, then rename over it
a push tools/epdbridge/epdbridge.rc /data/local/tmp/epdbridge.rc >/dev/null && a shell "cp /data/local/tmp/epdbridge.rc /system/etc/init/epdbridge.rc && chmod 644 /system/etc/init/epdbridge.rc && chcon u:object_r:system_file:s0 /system/etc/init/epdbridge.rc; rm -f /data/local/tmp/epdbridge.rc"   # init reads it at the next boot
a push tools/epdbridge/booxcharger.sh /data/local/tmp/booxcharger.sh >/dev/null && a shell "CL=\$(ls -Z /system/bin/booxcharger.sh | cut -d' ' -f1); cp /data/local/tmp/booxcharger.sh /system/bin/booxcharger.sh.staged && chmod 755 /system/bin/booxcharger.sh.staged && chcon \$CL /system/bin/booxcharger.sh.staged && mv /system/bin/booxcharger.sh.staged /system/bin/booxcharger.sh; rm -f /data/local/tmp/booxcharger.sh"   # off-mode charging (the frame and the charging line), read at the next charger boot
a push tools/epdbridge/powered_off_light.pgm /data/local/tmp/powered_off_light.pgm >/dev/null && a shell "cp /data/local/tmp/powered_off_light.pgm /system/etc/booxos/powered_off_light.pgm.staged && chmod 644 /system/etc/booxos/powered_off_light.pgm.staged && chcon u:object_r:system_file:s0 /system/etc/booxos/powered_off_light.pgm.staged && mv /system/etc/booxos/powered_off_light.pgm.staged /system/etc/booxos/powered_off_light.pgm; rm -f /data/local/tmp/powered_off_light.pgm"   # the powered-off picture with Dark theme off
a push tools/epdbridge/powered_off.pgm /data/local/tmp/powered_off.pgm >/dev/null && a shell "mkdir -p /system/etc/booxos && cp /data/local/tmp/powered_off.pgm /system/etc/booxos/powered_off.pgm && chmod 644 /system/etc/booxos/powered_off.pgm && chcon u:object_r:system_file:s0 /system/etc/booxos/powered_off.pgm; rm -f /data/local/tmp/powered_off.pgm"   # the frame left on the panel after a power off
a shell "cp /data/local/tmp/epdbridge.push /system/bin/epdbridge.staged && chmod 755 /system/bin/epdbridge.staged && chcon $LBL /system/bin/epdbridge.staged && mv /system/bin/epdbridge.staged /system/bin/epdbridge && sync; rm -f /data/local/tmp/epdbridge.push; mount -o remount,ro / 2>/dev/null; ls -Z /system/bin/epdbridge; sha256sum /system/bin/epdbridge | cut -c1-16"
a shell 'stop epdbridge; sleep 1; start epdbridge; sleep 4; echo svc=$(getprop init.svc.epdbridge) pid=$(pidof epdbridge)'
a shell 'dmesg 2>/dev/null | grep "epdbridge:" | tail -4 | cut -c1-160'
sleep 20
. tools/pen-stats-key.sh; pen_stats_on a   # the counters in the next line are written only with this key
a shell 'echo after_20s: svc=$(getprop init.svc.epdbridge) pid=$(pidof epdbridge); ls /data/tombstones 2>/dev/null | tail -2; grep -E "^(drv_busy_holds|stalls|worker)=" /data/user_de/0/com.bookedos.epdsettings/files/pen_stats'
pen_stats_off a
