#!/system/bin/sh
# SPDX-License-Identifier: AGPL-3.0-only
# Dump boot state into /metadata/bootdump so a failed boot can be read over EDL, and force the USB gadget up with adb
# if nothing else has by 90 s and the boot has not finished (a first start takes about a minute), so a failed boot can also be read over adb (this runs in the su domain, which the baked
# policy makes permissive).
# Until 2026-10-09 it rewrote both logs (about 5 MB) and synced once a second for the whole 180 s of every boot: about
# 0.9 GB written to /metadata per boot, and a logcat -d a second kept logd busy (most of its 24 s of CPU in the first
# 19 minutes after a boot, 2026-10-09 audit). The reader now boots after every half hour asleep (the turn-off).
# A boot that goes well is over by about 20 s (boot_completed, adb up): a snapshot every second is kept for the first
# 20 s (where init_user0, keymaster and vold failures fall), every 5 s after that, and the loop ends with a last
# snapshot once boot_completed is 1. A boot that does not get there keeps the 5 s snapshots to 180 s.
# Until 2026-12-27 the end also waited for adb, so a reader with USB debugging off (every normal user) never got there:
# about 50 snapshots of some 5 MB each boot, and USB turned to diag,adb at 25 s on a healthy boot, kept for good. A finished boot now
# ends it whatever USB is doing, and USB is only touched while the boot is not finished.
mkdir -p /metadata/bootdump
cat /proc/cmdline > /metadata/bootdump/cmdline.txt 2>/dev/null
snap() {
  dmesg > /metadata/bootdump/kmsg.txt 2>/dev/null
  logcat -d > /metadata/bootdump/logcat.txt 2>/dev/null
  cat /proc/mounts > /metadata/bootdump/mounts.txt 2>/dev/null
  ls -laZ /dev/block/mapper /dev/block/by-name /dev/qseecom /dev/ion /dev/kgsl-3d0 /dev/adsprpc-smd /dev/usb-ffs/adb /sys/class/udc > /metadata/bootdump/ls.txt 2>&1
  echo $i > /metadata/bootdump/ticks.txt
  sync
}
i=0
while [ $i -lt 180 ]; do
  if [ $i -lt 20 ] || [ $((i % 5)) -eq 0 ]; then snap; fi
  # getprop opens every property area and, in the su domain, each open is audited: only at a few points
  case $i in 0|2|5|10|20|30|60|120|179) getprop > /metadata/bootdump/props.txt 2>/dev/null ;; esac
  if { [ $i -eq 90 ] || [ $i -eq 150 ]; } && [ "$(getprop sys.boot_completed)" != 1 ]; then
    case "$(getprop sys.usb.state)" in
      *adb*) ;;
      *)
        echo "bootdump: ${i}s usb config=[$(getprop sys.usb.config)] state=[$(getprop sys.usb.state)] configfs=[$(getprop sys.usb.configfs)] controller=[$(getprop sys.usb.controller)]; forcing adb for this start" > /dev/kmsg
        if [ "$(getprop sys.usb.configfs)" != "1" ]; then
          udc=$(ls /sys/class/udc 2>/dev/null | head -1)
          [ -n "$udc" ] && setprop sys.usb.controller "$udc"
          setprop sys.usb.configfs 1
        fi
        setprop sys.usb.config none
        setprop sys.usb.config adb
        start adbd
        ;;
    esac
  fi
  # a normal boot has finished: one last snapshot, and the loop is done
  if [ $i -ge 30 ] && [ "$(getprop sys.boot_completed)" = 1 ]; then
    snap; echo "bootdump: boot completed, last snapshot taken at ${i}s" > /dev/kmsg; exit 0
  fi
  sleep 1; i=$((i+1))
done
