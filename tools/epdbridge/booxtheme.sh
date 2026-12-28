#!/system/bin/sh
# SPDX-License-Identifier: AGPL-3.0-only
# Black-and-white palette, launcher housekeeping and app-compat gates for the BOOX.os reader. The bridge runs
# this once after every boot (boot_completed + storage unlocked + 4 s) and again whenever its overlay lookup
# shows the theme engine's colour on top.
# HISTORY. 2026-09-17: every fabricate+enable is a configuration change (CONFIG_ASSETS_PATHS), the launcher
# relaunched on each. 2026-09-21: the sixty colours used to be shell-fabricated overlays written here on every
# boot (fabricated overlays owned by the shell are dropped at each reboot); three instances of this script ran
# during the boot, ~240 config changes, WindowManager waited 30 s for a window that never settled ("BOOT
# TIMEOUT") and boot_completed came at 48 s instead of 18 s. The colours now live in the framework RRO
# (overlays/booxos-framework/res/values/colors.xml, mutable) and precedence over the theme engine's own
# palette overlays is ONE "cmd overlay set-priority ... highest" (one config change), only when it has been lost.
# The lock has to survive a reboot without blocking one (2026-09-23): it used to hold a bare pid, the
# file outlived the boot that wrote it, and after the next boot that number belonged to some unrelated
# process, so kill -0 succeeded and EVERY later run bailed with "another run is in progress". The
# palette then stayed the theme engine's for good, which is what kept undoing the lock screen fixes.
# A lock counts only when it names this boot, a living pid, and a pid that is actually this script.
# --compile (2026-11-14): the once-per-build compile, started detached by the end of this script (see there).
if [ "$1" = --compile ]; then
  CB=$(getprop ro.booxos.build); CM=/data/local/onyx/.compiled-$CB; L=/data/local/onyx/.compiling-$(cat /proc/sys/kernel/random/boot_id)
  [ -n "$CB" ] && [ ! -f "$CM" ] || exit 0
  mkdir "$L" 2>/dev/null || exit 0   # another run of this boot has it
  sleep 20
  OK=1
  for p in com.bookedos.epdsettings com.bookedos.clock com.bookedos.reader com.bookedos.inknotes com.bookedos.keyboard \
           com.bookedos.updater com.bookedos.adblock com.bookedos.appsetup com.bookedos.calculator com.bookedos.feeds \
           com.bookedos.files com.bookedos.weather com.google.android.apps.nexuslauncher com.android.launcher3 com.android.systemui com.android.settings; do
    pm path "$p" >/dev/null 2>&1 || continue
    cmd package compile -m speed -f "$p" 2>/dev/null | grep -q Success || OK=0
  done
  [ "$OK" = 1 ] && { rm -f /data/local/onyx/.compiled-*; touch "$CM"; echo "booxtheme: BookedOS apps compiled (speed) for $CB" > /dev/kmsg; }
  rmdir "$L" 2>/dev/null; rm -rf /data/local/onyx/.compiling-* 2>/dev/null
  exit 0
fi

L=/data/local/onyx/.theme-lock
BOOT=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null)
if [ -f "$L" ]; then
  read LB LP < "$L" 2>/dev/null
  if [ "$LB" = "$BOOT" ] && [ -n "$LP" ] && kill -0 "$LP" 2>/dev/null && grep -qs booxtheme /proc/$LP/cmdline; then
    echo "booxtheme: another run is in progress"; exit 0
  fi
  rm -f "$L"
fi
mkdir -p /data/local/onyx; echo "$BOOT $$" > "$L"
trap 'rm -f "$L"' EXIT
LIST=$(cmd overlay list --user 0 2>/dev/null)
case "$LIST" in *android*) ;; *) echo "booxtheme: overlay service not ready, nothing done"; exit 0;; esac
OV=com.bookedos.overlay.framework
# 2026-09-20: the wallpaper palette in its MONOCHROMATIC style is grey-only, so the roles in the RRO are the
# whole difference between it and black-on-white. Assert once; re-writing it is a palette rebuild.
TS='{"android.theme.customization.color_source":"home_wallpaper","android.theme.customization.theme_style":"MONOCHROMATIC","android.theme.customization.color_both":"0"}'
case "$(settings get secure theme_customization_overlay_packages 2>/dev/null)" in *MONOCHROMATIC*) ;; *) settings put secure theme_customization_overlay_packages "$TS";; esac
# Precedence: the theme engine re-creates its palette overlays after a wallpaper or style change, and a
# re-created overlay sits AFTER ours in the enabled list, where the last one wins. Four sentinel roles say
# whether ours still win; when one has lost, the RRO is moved to the top of the list (one config change).
REORDERED=0; LOST=0
for c in system_surface_light:#ffffffff system_surface_dim_light:#ffffffff system_surface_container_light:#ffffffff system_on_surface_light:#ff000000; do
    got=$(cmd overlay lookup --user 0 android android:color/${c%%:*} 2>/dev/null); got=${got##* }   # a reference prints as "@id -> #colour": keep the colour
    [ "$got" = "${c##*:}" ] || { LOST=1; echo "palette: ${c%%:*} is ${got:-unanswered}, want ${c##*:}"; }
done
if [ "$LOST" = 1 ]; then
    case "$LIST" in *"[x] $OV"*) ;; *) cmd overlay enable --user 0 $OV >/dev/null 2>&1;; esac
    cmd overlay set-priority --user 0 $OV highest >/dev/null 2>&1 && REORDERED=1
fi
# The home screen's package: June's AOSP launcher or, on Android 17 QPR2, the Pixel launcher (2026-11-13). Both keep the
# Launcher3 prefs file name; only the data folder and the package to restart differ.
HP=com.android.launcher3
[ -d /data/data/com.google.android.apps.nexuslauncher ] && pm path com.google.android.apps.nexuslauncher >/dev/null 2>&1 && HP=com.google.android.apps.nexuslauncher
# While setup runs (a first boot), the launcher steps below wait for its end: run behind setup's welcome page, their
# force-stops and the home screen started for the search bar made the launcher the front app for a moment, which stopped
# the page's roll and flashed the screen (2026-11-21, Palma test system 20). The home package is then a name that matches
# nothing, so every launcher step skips, and the whole pass runs again once setup is done.
if [ "$(settings get secure user_setup_complete 2>/dev/null)" != 1 ]; then
    HP=setup.running.launcher.later
    ( while [ "$(settings get secure user_setup_complete 2>/dev/null)" != 1 ]; do sleep 10; done; sh /system/bin/booxtheme.sh ) </dev/null >/dev/null 2>&1 &
    echo "booxtheme: setup is running, the launcher steps run when it is done"
fi
# First boot only: themed icons in the launcher (pref key of this Launcher3 generation).
LP=/data/data/$HP/shared_prefs/com.android.launcher3.prefs.xml
# 2026-09-17: this Launcher3 generation drops the themed_icons key on every rewrite of its prefs, so the
# "first boot only" test was true on EVERY run and the launcher was force-stopped at each first unlock
# (black home screen, cold launcher). A marker file remembers that it has been done.
TM=/data/local/onyx/.themed-icons-applied
[ "$HP" = com.android.launcher3 ] || TM=$TM.$HP   # its own marker: a unit moved from June has the AOSP launcher's, not the Pixel launcher's
if [ -f "$LP" ] && [ ! -f "$TM" ]; then
    mkdir -p /data/local/onyx; touch "$TM"
    sed -i 's#</map>#    <boolean name="themed_icons" value="true" />\n    <boolean name="pref_allapps_themed_icons" value="true" />\n    <boolean name="pref_allowRotation" value="true" />\n</map>#' "$LP"
    am force-stop $HP
fi
# Every boot: home-screen rotation on. The launcher overlay sets config_allowRotation=true
# (without it Launcher3 forces this pref back to false on every launch, phone layout).
if [ -f "$LP" ] && grep -q 'name="pref_allowRotation" value="false"' "$LP"; then
    am force-stop $HP
    sed -i 's#<boolean name="pref_allowRotation" value="false" />#<boolean name="pref_allowRotation" value="true" />#' "$LP"
fi
# Every boot: no window blurs (2026-11-13: "app drawer still needs the plain color bg"). Android 17 QPR2's Pixel
# launcher fades its drawer sheet over a blurred home screen whenever blurs are allowed, so the wallpaper showed through
# it in grey; e-paper has no use for blur. Android's own switch (Developer options, "Allow window-level blurs"), written
# only when it is not already off.
[ "$(settings get global disable_window_blurs 2>/dev/null)" = 1 ] || settings put global disable_window_blurs 1
echo "booxtheme applied (palette lost: $LOST, re-ordered: $REORDERED)"

# First boot only: put the dark Google search bar on the home screen at full width. The
# launcher database exists only after the launcher has run, which is why this lives here
# (20 s after boot) and not in the bridge's earlier first-boot step. The row is a pending
# widget (appWidgetId -1, restored 1); the launcher binds it on its next load.
M=/data/local/onyx/.home-applied
if [ ! -f "$M" ]; then
  for DB in /data/data/$HP/databases/launcher_*.db; do
    [ -f "$DB" ] || continue
    if sqlite3 "$DB" "select count(*) from favorites" >/dev/null 2>&1; then
      n=$(sqlite3 "$DB" "select count(*) from favorites where appWidgetProvider like '%GoogleSearchWidgetProvider%'")
      if [ "$n" = "0" ]; then
        am force-stop $HP
        sqlite3 "$DB" "insert into favorites (container,screen,cellX,cellY,spanX,spanY,itemType,appWidgetId,appWidgetProvider,restored,profileId,modified) values (-100,0,0,1,5,1,4,-1,'com.google.android.googlequicksearchbox/com.google.android.apps.gsa.staticplugins.searchwidget.GoogleSearchWidgetProvider',1,0,0);"
        am start -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null 2>&1
      fi
      mkdir -p /data/local/onyx; touch "$M"
    fi
  done
fi

# Every boot: keep the Kindle launcher icon as the silhouette (drawer + dock). The stock
# launcher has no icon packs, so the icon cache rows are rewritten directly. A Kindle update
# from Play makes the launcher re-cache Amazon's own icon; this puts ours back on the next
# boot. Blobs are the exact cache formats: 119x119 RGB PNG + raw 119x119 alpha bytes.
IC=/data/data/$HP/databases/app_icons.db
if [ -f "$IC" ] && [ -f /system/etc/booxos/icons/kindle.png ]; then
  n=$(sqlite3 "$IC" "select count(*) from icons where componentName like 'com.amazon.kindle/%' and (icon is null or length(icon)!=length(readfile('/system/etc/booxos/icons/kindle.png')))" 2>/dev/null)
  if [ -n "$n" ] && [ "$n" != "0" ]; then
    sqlite3 "$IC" "update icons set icon=readfile('/system/etc/booxos/icons/kindle.png'), mono_icon=readfile('/system/etc/booxos/icons/kindle.mono') where componentName like 'com.amazon.kindle/%'"
    am force-stop $HP
    echo "kindle icon restored ($n rows)"
  fi
fi

# Every boot: portrait-only app screens (Kindle's library) follow the screen rotation instead of
# being letterboxed. Needs the framework overlay gate config_letterboxIsPolicyForIgnoringRequested
# OrientationEnabled=true plus the display-level setting, then the per-app override makes each app
# relayout for landscape rather than get black bars. Applied to every third-party app (idempotent).
# (display-level ignore-orientation is applied by the bridge after the home screen is up, not here)
# (2026-09-21: two "am compat" calls per app is ~6 s of shell work; the overrides persist, so this runs only when
# the set of third-party packages has changed since the last pass.)
PK=$(pm list packages -3 2>/dev/null | sed 's/^package://' | sort)
CM=/data/local/onyx/.compat-applied
if [ "$(printf '%s\n' "$PK" | md5sum)" != "$(cat "$CM" 2>/dev/null)" ]; then
  for p in $PK; do
    am compat enable OVERRIDE_ANY_ORIENTATION_TO_USER "$p" >/dev/null 2>&1
    am compat enable OVERRIDE_ANY_ORIENTATION "$p" >/dev/null 2>&1
  done
  printf '%s\n' "$PK" | md5sum > "$CM"
fi
# Android 17 note (2026-09-22): the two compat grants above only act at 600 dp and up; this panel is 595 dp, so Kindle's
# portrait library was letterboxed in landscape. What works below 600 dp is the per-app "Full screen" aspect ratio
# (Settings > Apps > Kindle > Aspect ratio; stored per app, survives reboots: `service call package 202 s16 <pkg> i32 0`
# returns 6). The two window-manager switches that let that choice apply are NOT persistent: set them every boot.
# (Kindle opts out of the system-wide ignore-orientation rule with PROPERTY_COMPAT_ALLOW_RESTRICTED_RESIZABILITY.)
cmd window set-letterbox-style --isUserAppAspectRatioSettingsEnabled true --isUserAppAspectRatioFullscreenEnabled true >/dev/null 2>&1
# Pixel setup's "App updates are ready / Connect to a network to continue" reminder (Android 17 QPR2): it shows at every
# start until Wi-Fi is connected (setup was finished offline, so the setup app waits for a network). The owner 2026-11-14:
# keep it, fix its colour. Its card colour is the setup app's own setup_notification_bg_color, now white by day and
# black at night in overlays/booxos-setupwizard, so Android draws black / white text on our cards. Nothing to do here:
# the 60 s force-stop that used to sit here hid it late and cancelled the job that ends the wait once Wi-Fi is on.

# Every boot (2026-11-14): what is kept off on QPR2 (tools/disabled-2026-11-13.txt, or tools/disabled-lineage.txt on the
# LineageOS base, shipped as /system/etc/booxos/disabled.txt): telephony, NFC, ads and Health Connect packages and Play services' Wallet parts. They
# live in /data, so a fresh flash starts with them on, and a Play services update turns its components back on (13 of
# the 45 Wallet parts were back on 2026-11-14). Only what is on again is touched: two package listings, one dump of each
# installed package with listed components; a listed package that is not on this system costs nothing. To keep something on, take it out of the list (and rebuild the image).
DL=/system/etc/booxos/disabled.txt
[ -f /data/local/onyx/disabled-2026-11-13.txt ] && [ ! -f "$DL" ] && DL=/data/local/onyx/disabled-2026-11-13.txt
if [ -f "$DL" ] && [ "$(cat /data/local/onyx/.disabled-boot 2>/dev/null)" != "$BOOT" ]; then
  echo "$BOOT" > /data/local/onyx/.disabled-boot
  ALL=$(pm list packages --user 0 2>/dev/null); OFF=$(pm list packages -d --user 0 2>/dev/null)
  has() { printf '%s\n' "$1" | grep -qxF "package:$2"; }   # a whole line: one package's name can begin another's
  N=0
  for p in $(grep '^package ' "$DL" | cut -d' ' -f2); do
    has "$ALL" "$p" && ! has "$OFF" "$p" && pm disable-user --user 0 "$p" >/dev/null 2>&1 && N=$((N+1))
  done
  for pkg in $(grep '^component ' "$DL" | cut -d' ' -f2 | cut -d/ -f1 | sort -u); do
    has "$ALL" "$pkg" || continue
    DIS=$(dumpsys package "$pkg" 2>/dev/null | sed -n '/disabledComponents:/,/enabledComponents:/p')
    for c in $(grep "^component $pkg/" "$DL" | cut -d' ' -f2); do
      cls=${c#*/}; case $cls in .*) cls=$pkg$cls;; esac
      printf '%s\n' "$DIS" | grep -q "^ *$cls\$" || { pm disable "$c" >/dev/null 2>&1 && N=$((N+1)); }
    done
  done
  echo "kept off: $N turned off again ($DL)"
fi

# Printing off on the no-Google build (2026-12-27): the image says there is none, and this is Android's own rule for it.
# Without the rule, the Printing page stops Settings when it is reached from Settings' search; with it, the page is empty.
# Kept by Android, so set once per /data. Printing back: "pm set-user-restriction --user 0 no_printing 0" and a rebuild
# without the feature line in bookedos.unavailable-features.xml.
if [ -f /system/etc/permissions/bookedos.unavailable-features.xml ] && [ ! -f /data/local/onyx/.no-printing ]; then
  pm set-user-restriction --user 0 no_printing 1 >/dev/null 2>&1 && touch /data/local/onyx/.no-printing
fi

# App Standby is on since 1.1.13 and was off before: on a device that updates, no app has a history of use, and Android
# runs no background work at all for an app it takes as never used, until it is opened. The apps the person installed
# start as rarely used instead (some background work each day); from there Android goes by use. Once per /data.
if [ ! -f /data/local/onyx/.standby-start ]; then
  N=0
  for p in $(pm list packages -3 --user 0 2>/dev/null | cut -d: -f2); do
    [ "$(am get-standby-bucket --user 0 "$p" 2>/dev/null)" = 50 ] && am set-standby-bucket --user 0 "$p" rare >/dev/null 2>&1 && N=$((N+1))
  done
  touch /data/local/onyx/.standby-start
  echo "app standby: $N installed apps start as rarely used"
fi

# A fresh flash starts in the light theme (2026-11-19: "initial boot of rom would be in light mode"): the
# daemon's first-boot defaults set it and nothing here turns Dark theme on (until then this block did, once per /data).

# Once per /data (2026-11-16: the battery percentage "inside of the battery icon"): on the LineageOS base, its
# status bar shows the percentage only from its own setting (0 hidden, 1 inside the icon, 2 beside it), which has no
# default. Only when the marker is missing, so a later choice in Status bar > Battery indicator stays.
if [ ! -f /data/local/onyx/.battery-percent-default ] && pm path org.lineageos.lineagesettings >/dev/null 2>&1; then
  content insert --uri content://lineagesettings/system --bind name:s:status_bar_show_battery_percent --bind value:s:1 >/dev/null 2>&1 \
    && touch /data/local/onyx/.battery-percent-default
fi

# Once per /data (2026-11-15, the owner on the no-Google build's Wi-Fi page: "Keyboard not working"): BookedKeyboard is the
# keyboard. A fresh /data picked the base's own (AOSP LatinIME on LineageOS), which was up but drew nothing on the glass.
# Only when the marker is missing, so a later choice of another keyboard stays.
BK=com.bookedos.keyboard/.ime.KeyboardService
# Developer options shown from the first start (the owner, 2026-12-02: USB debugging is on by default anyway, so hiding the
# menu protects nothing); once per /data, so switching them off in Settings stays off
if [ ! -f /data/local/onyx/.devopts-default ]; then
  settings put global development_settings_enabled 1 >/dev/null 2>&1 && touch /data/local/onyx/.devopts-default
fi
if [ ! -f /data/local/onyx/.ime-default ] && pm path com.bookedos.keyboard >/dev/null 2>&1; then
  ime enable $BK >/dev/null 2>&1 && ime set $BK >/dev/null 2>&1 && touch /data/local/onyx/.ime-default
fi

# BookedFiles (com.bookedos.files, docs/specs/BOOKED-APPS-PLAN.md R1a, 2026-11-15): All files access once per /data.
# The marker is its own and is written only after the grant reads back as allow, so a failed grant is retried at the next
# boot and a later revocation in Settings stands (no regrant while the marker exists). Its job notice is allowed at the
# same time, so no permission prompt appears over a file operation. Nothing happens on an image without BookedFiles.
BF=com.bookedos.files
if [ ! -f /data/local/onyx/.files-access ] && pm path $BF >/dev/null 2>&1; then
  appops set --user 0 $BF MANAGE_EXTERNAL_STORAGE allow >/dev/null 2>&1
  pm grant $BF android.permission.POST_NOTIFICATIONS >/dev/null 2>&1
  case "$(appops get --user 0 $BF MANAGE_EXTERNAL_STORAGE 2>/dev/null)" in
    *"MANAGE_EXTERNAL_STORAGE: allow"*) touch /data/local/onyx/.files-access ;;
  esac
fi
# BookedFiles replaces the stock Files icon; DocumentsUI itself stays (other apps' open and save pickers need it). Once per
# /data, only where BookedFiles is installed.
if [ ! -f /data/local/onyx/.docsui-icon-off ] && pm path $BF >/dev/null 2>&1; then
  pm disable --user 0 com.android.documentsui/.LauncherActivity >/dev/null 2>&1 && touch /data/local/onyx/.docsui-icon-off
fi
# The no-Google build (2026-11-15): BookedKeyboard's drawer entry off, its settings stay under Settings > System > Keyboard.
# The entry is the .Launcher alias, so the settings screen itself is untouched. Once per /data; the Google build keeps it.
if [ -n "$(getprop ro.lineage.device)" ] && [ ! -f /data/local/onyx/.keyboard-icon-off ] && pm path com.bookedos.keyboard >/dev/null 2>&1; then
  pm disable --user 0 com.bookedos.keyboard/.Launcher >/dev/null 2>&1 && touch /data/local/onyx/.keyboard-icon-off
fi

# Every boot (2026-11-14): the steady text cursor. The display daemon sets accessibility_text_cursor_blink_interval_ms
# once per install; units set up before 2026-11-14 hold 0, which on Android 17 QPR2 makes a focused text field redraw
# about 31 times a second (Editor's Blink re-posts itself every 0 ms: slow typing, Wi-Fi password field). The largest
# int keeps the cursor shown without that loop (epdbridge.c first_boot_defaults has the measurements). Only 0 is
# changed, so any other value someone picks stays.
if [ "$(settings get secure accessibility_text_cursor_blink_interval_ms 2>/dev/null)" = 0 ]; then
  settings put secure accessibility_text_cursor_blink_interval_ms 2147483647 >/dev/null 2>&1 && echo "cursor: steady (was 0)"
fi

# Once per build (2026-11-14, the official image: "fully compiled"): every app BookedOS ships or patches is compiled with the
# speed filter. A fresh flash, or a system update, otherwise leaves them at the first-boot filter (verify) until Android's idle
# maintenance gets to them, and a remount install never compiles at all (BookedNotes and BookedKeyboard ran interpreted for
# days on QPR2). It runs as its own session (setsid: init kills this script's process group when its exec service ends, and
# the display service runs this script too), once per boot at most (a lock named by the boot id), and the marker names the
# build and is written only when every package reports Success, so an interrupted run goes again at the next boot.
CB=$(getprop ro.booxos.build)
if [ -n "$CB" ] && [ ! -f /data/local/onyx/.compiled-$CB ]; then
  setsid /system/bin/sh /system/bin/booxtheme.sh --compile >/dev/null 2>&1 < /dev/null &
fi
