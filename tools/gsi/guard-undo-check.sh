#!/bin/sh
# SPDX-License-Identifier: AGPL-3.0-only
# Can the early guard undo a small update on a system whose device is marked read-only, as init leaves it? In the daemon build image:
#   docker run --rm --privileged -v <folder>:/s boox-bridge-builder:1 sh /s/guard-undo-check.sh
# <folder>: this script, sys.img (a COPY of a system-2700.img, it is written), guard-old, guard-new, SystemUI-new.apk (any changed copy).
# Good (2027-01-02, 1.1.16): old guard undone=NO, new guard undone=yes files-as-before=yes leftovers=0.
set -e; R=/mnt/r; mkdir -p $R; L=$(losetup -f); [ -e $L ] || mknod $L b 7 ${L#/dev/loop}
U=system/.bookedos/rollback; G=system/bin/bookedos-earlyguard; A=system/system_ext/priv-app/SystemUI/SystemUI.apk; V=system/etc/bookedos/version.json
losetup $L /s/sys.img
try() { # name, guard in place at the start
  mount -t ext4 $L $R; mkdir -p $R/$U; W=$(cat $R/$G $R/$A $R/$V | sha256sum)
  : > $R/$U/undo.list; n=0; for f in $G $A $V; do cp -p $R/$f $R/$U/$n; echo "restore $n /$f" >> $R/$U/undo.list; n=$((n+1)); done
  cp -p $R/$G /tmp/guard.keep; cat $2 > $R/$G.t; chmod 755 $R/$G.t; mv $R/$G.t $R/$G; cp /s/SystemUI-new.apk $R/$A.t; mv $R/$A.t $R/$A; echo '{"new":1}' > $R/$V.t; mv $R/$V.t $R/$V
  printf 'staged\ndone\n' > $R/$U/journal; sync; umount $R
  blockdev --setro $L; mount -t ext4 -o ro $L $R; mount -t tmpfs t $R/dev; mount -t proc p $R/proc; mount -t tmpfs m $R/metadata; mkdir $R/metadata/bookedos
  printf 'kind=patch\nbuild=9\nundo=/system/.bookedos/rollback\n' > $R/metadata/bookedos/pending; echo 2 > $R/metadata/bookedos/starts; echo notwell > $R/metadata/bookedos/failed
  BOOTGUARD_NO_KMSG=1 BOOTGUARD_REBOOT_FILE=/metadata/rebooted chroot $R /$G check || true
  echo "== $1: undone=$([ -e $R/metadata/bookedos/rolled-back ] && echo yes || echo NO) still-pending=$([ -e $R/metadata/bookedos/pending ] && echo YES || echo no) files-as-before=$([ "$(cat $R/$G $R/$A $R/$V | sha256sum)" = "$W" ] && echo yes || echo NO) ro-again=$(awk -v r=$R '$2==r{print substr($4,1,2)}' /proc/mounts) leftovers=$(ls -A $R/system/.bookedos 2>/dev/null | wc -l)"
  sed 's/^/   /' $R/metadata/bookedos/log | tail -4
  umount $R/metadata $R/proc $R/dev $R; blockdev --setrw $L
  # put back by hand whatever the guard left, for the next case
  mount -t ext4 $L $R; n=0; for f in $G $A $V; do [ -e $R/$U/$n ] && mv -f $R/$U/$n $R/$f; n=$((n+1)); done; rm -rf $R/$U; rmdir $R/system/.bookedos 2>/dev/null || true; umount $R
}
try "old guard" /s/guard-old; try "new guard" /s/guard-new; losetup -d $L
