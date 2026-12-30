#!/system/bin/sh
# SPDX-License-Identifier: AGPL-3.0-only
# BOOX.os boot identity. init runs this at post-fs-data (before zygote, so every app and Google
# Play services read these values from the start), as root in the su domain (booxboot.rc).
#  1. Play certification: the reader presents its own stock, Google-certified identity (tools/onyx-profile.env). The profile is
#     /system/etc/booxos/pif.env, overridable by /data/local/onyx/pif.env without a reflash.
#  2. A locked, verified boot state, exactly what phh's securize gave the LineageOS build.
#  3. ro.debuggable stays 0 for the whole system (Play reads it). Root for adb comes from the
#     bridge, which lifts it only while it restarts adbd as root (adbd reads it once, at start).
RPBIN=/system/bin/resetprop
[ -x "$RPBIN" ] || RPBIN=/system/bin/resetprop_phh
# A value of PROP_VALUE_MAX (92) bytes or more is a long property: bionic keeps it outside the prop_info and points to it.
# resetprop overwriting one in place leaves that pointer bad, and every later walk of the property area (getprop with no
# arguments, zygote64 at start) dies with SIGSEGV in prop_area::foreach_property (issue #16). On the Go Color 7 Gen II
# the stock vendor, odm and bootimage fingerprints are 94 bytes ("GoColor7_2" is longer than the Go 7's model name), so
# replacing them corrupted the area. Deleting such a property first and adding it fresh avoids it.
rp() {
  f=; [ "$1" = "-n" ] && { f=-n; shift; }
  v=$(getprop "$1")
  [ ${#v} -ge 92 ] && "$RPBIN" --delete "$1"
  "$RPBIN" $f "$1" "$2"
}
RP=rp
P=/system/etc/booxos/pif.env
[ -f /data/local/onyx/pif.env ] && P=/data/local/onyx/pif.env
[ -f "$P" ] && . "$P"

# The image's own security patch date, kept before the identity below replaces it: Settings' Software updates and
# Android security update rows read this one (patched SettingsGoogle, tools/patch-settings-securitypatch.py), Play the
# identity's. Read from build.prop, so a repeat run cannot copy the replaced value.
$RP -n ro.bookedos.security_patch "$(grep -m1 '^ro.build.version.security_patch=' /system/build.prop | cut -d= -f2)"

if [ -n "$PIF_FP" ]; then
  for p in ro.build.fingerprint ro.system.build.fingerprint ro.vendor.build.fingerprint \
           ro.product.build.fingerprint ro.system_ext.build.fingerprint ro.odm.build.fingerprint \
           ro.bootimage.build.fingerprint; do $RP -n $p "$PIF_FP"; done
  $RP -n ro.product.brand "$PIF_BRAND"
  $RP -n ro.product.manufacturer "$PIF_MANUFACTURER"
  $RP -n ro.product.model "$PIF_MODEL"
  $RP -n ro.product.name "$PIF_NAME"
  $RP -n ro.product.device "$PIF_DEVICE"
  $RP -n ro.product.system.brand "${PIF_SYS_BRAND:-$PIF_BRAND}"
  $RP -n ro.product.system.manufacturer "${PIF_SYS_MANUFACTURER:-$PIF_MANUFACTURER}"
  $RP -n ro.product.system.model "${PIF_SYS_MODEL:-$PIF_MODEL}"
  $RP -n ro.product.system.name "${PIF_SYS_NAME:-$PIF_NAME}"
  $RP -n ro.product.system.device "${PIF_SYS_DEVICE:-$PIF_DEVICE}"
  $RP -n ro.build.product "$PIF_DEVICE"
  $RP -n ro.build.id "$PIF_ID"
  $RP -n ro.build.version.incremental "$PIF_INCREMENTAL"
  $RP -n ro.build.version.security_patch "$PIF_SECURITY_PATCH"
  [ -n "$PIF_RELEASE" ] && $RP -n ro.build.version.release "$PIF_RELEASE"
  $RP -n ro.build.type user
  $RP -n ro.build.tags release-keys
  $RP -n ro.build.description "$PIF_NAME-user ${PIF_RELEASE:-$(getprop ro.build.version.release)} $PIF_ID $PIF_INCREMENTAL release-keys"
fi

# The package manager treats a start as an upgrade only when its digest of the partition fingerprints changes, and
# every one of them is the identity above, so a new system was never noticed (2026-11-11: a new app version kept its
# old cached parse; Android's upgrade steps never ran). ro.oem.build.fingerprint is one more input of that digest,
# unset on this tablet (no oem partition) and not the fingerprint Play reads, so it carries the BookedOS build:
# every BookedOS system and patch changes it. The owner's choice, 2026-11-11.
BOOKEDOS_BUILD=$(sed -n 's/.*"build": *\([0-9][0-9]*\).*/\1/p' /system/etc/bookedos/version.json 2>/dev/null)
[ -n "$BOOKEDOS_BUILD" ] && $RP -n ro.oem.build.fingerprint "BookedOS/Go7/$BOOKEDOS_BUILD"

# Android 17 fixes proven live on 2026-09-14 (GSI-A17-PROGRESS.md), lost with /data on every flash
# until baked here. Set BEFORE zygote so the package manager and every process see them from the start:
#  - ro.dalvik.vm.isa.arm=arm: an identity mapping that takes 32-bit ARM out of Android 17's
#    multiArch force-match list, so Google's arm64-only WebView installs and the first-boot stub
#    unpack can succeed. Without it Play services' sign-in web page has no WebView and setup loops.
#  - qemu.hw.mainkeys=0: config_showNavigationBar resolves false on this framework, so this is the
#    only thing that gives 3-button navigation a bar.
#  - ro.product.model="Boox Go 7": About > Model, set after the Pixel profile above so the
#    fingerprint, brand, device and name that Play certification reads stay Pixel 6.
$RP -n ro.dalvik.vm.isa.arm arm
$RP -n qemu.hw.mainkeys 0
$RP -n ro.product.model "Boox Go 7"

# boot state as a locked, verified production device (the live LineageOS values, 2026-09-11). Only for Google Play's
# checks: the no-Google build (marker /system/etc/booxos/no-google, written by its recipe) reports the real boot state.
if [ ! -f /system/etc/booxos/no-google ]; then
$RP -n ro.boot.flash.locked 1
$RP -n ro.boot.vbmeta.device_state locked
$RP -n ro.boot.verifiedbootstate green
$RP -n ro.boot.veritymode enforcing
$RP -n ro.boot.warranty_bit 0
$RP -n ro.warranty_bit 0
$RP -n vendor.boot.verifiedbootstate green
$RP -n vendor.boot.vbmeta.device_state locked
$RP -n sys.oem_unlock_allowed 0
fi
$RP -n ro.secure 1
$RP -n ro.debuggable 0

# USB: the vendor's init.qcom.usb.sh only picks a USB configuration with adb on non-user builds
# (ro.build.type != user). This build is a user build from the first second, so it would leave
# the configuration empty and the reader never appears on the bus. Preset the value the
# LineageOS build ended up with; the vendor script keeps a non-empty value as it is.
[ -z "$(getprop persist.vendor.usb.config)" ] && setprop persist.vendor.usb.config diag,adb

# Lock screen rotation (2026-09-21, reports/rotation-investigation.md A3): SystemUI keeps the keyguard and PIN pad in
# portrait unless config_enableLockScreenRotation (true only at 600 dp and up; this panel is 595 dp) or this property
# says otherwise, so the PIN pad snapped to portrait and back: two extra whole-screen repaints per unlock.
setprop lockscreen.rot_override true

# The display service's settings (2026-10-07): the keys this reader is tuned with (the dark pages' refresh, the reader's page
# buttons, the notes' drag rule, the big clean waveform), as on the device they were tuned on. Seeded once, when there is
# none; from then on the file is the device's own (tools/daemon-rules.sh writes it) and a flash that keeps /data keeps it.
if [ ! -f /data/local/onyx/epd.override ] && [ -f /system/etc/booxos/epd.override ]; then
  mkdir -p /data/local/onyx && chmod 700 /data/local/onyx
  cp /system/etc/booxos/epd.override /data/local/onyx/epd.override && chmod 644 /data/local/onyx/epd.override
  restorecon -R /data/local/onyx 2>/dev/null
  echo "booxboot: display service settings seeded from /system/etc/booxos/epd.override" > /dev/kmsg
fi
# The file seeded up to 1.1.12 had the display service's trace on (measurement only). Off once on a device that updates; a
# trace turned on by hand after that stays.
if [ -f /data/local/onyx/epd.override ] && [ ! -f /data/local/onyx/.trace-off ]; then
  if grep -qx 'trace=1' /data/local/onyx/epd.override; then
    cp -p /data/local/onyx/epd.override /data/local/onyx/epd.override.tmp && sed 's/^trace=1$/trace=0/' /data/local/onyx/epd.override > /data/local/onyx/epd.override.tmp \
      && mv /data/local/onyx/epd.override.tmp /data/local/onyx/epd.override
    restorecon /data/local/onyx/epd.override 2>/dev/null
  fi
  : > /data/local/onyx/.trace-off
fi

# The display settings (2026-11-14, the official image): with no config at all (a fresh /data), the display service's
# fallback file gets the tuned defaults, so pen, settle, engine and sleep behave as on the device they were tuned on until
# E-Ink Settings writes its own (it starts from the same file). Never over an existing config.
APPCONF=/data/user_de/0/com.bookedos.epdsettings/files/epd.conf
if [ ! -f "$APPCONF" ] && [ ! -f /data/local/onyx/epd.conf ] && [ -f /system/etc/booxos/epd.conf.default ]; then
  mkdir -p /data/local/onyx && chmod 700 /data/local/onyx
  cp /system/etc/booxos/epd.conf.default /data/local/onyx/epd.conf && chmod 644 /data/local/onyx/epd.conf
  restorecon -R /data/local/onyx 2>/dev/null
  echo "booxboot: display settings seeded from /system/etc/booxos/epd.conf.default" > /dev/kmsg
fi

# Qualcomm blobs that still look for /persist (phh's boot script used to bind it)
[ -d /mnt/vendor/persist ] && [ -d /persist ] && mount -o bind /mnt/vendor/persist /persist 2>/dev/null

echo "booxboot: identity $(getprop ro.build.fingerprint) from $P; boot state locked/green; debuggable $(getprop ro.debuggable)" > /dev/kmsg
exit 0
