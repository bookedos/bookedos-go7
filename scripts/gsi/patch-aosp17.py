#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""
Bake this reader's needs into Google's OFFICIAL Android 17 GSI (gsi_gms_arm64, a user build
with no phh/TrebleDroid machinery). Works on a COPY of the image; nothing here touches the
device. patch-los.py (the LineageOS 23.2 profile) is left untouched and remains the recipe
for the fallback build in downloads/gsi/fallback-los-23.2/.

    python3 scripts/gsi/patch-aosp17.py [src system.img] [out img]

Defaults: src downloads/gsi/a17/system.img, out downloads/gsi/a17/a17-booxos.img.

The no-Google release (image 1.0.1 and later, the one enrolled in updates):

    python3 scripts/gsi/patch-aosp17.py <lineage system.img> --version 1.0.1 --build N --release \
        --root-key-pub <root-1.pub.pem> --keys-json <the first key list, from bookedos_release.py keys-init>

writes the v2 identity (version.json), channel.json (the one update list, at https://ota.bookedos.dev/v2/go7/lineage),
keys/root-1.pem and keys.json into /system/etc/bookedos, refuses test keys, and names the output from the identity:
downloads/gsi/release/go7-bookedos-1.0.1/go7-bookedos-1.0.1-system.img (tools/release/release_names.py).

What the official image lacks for THIS vendor (Onyx Go 7, Android 11 vendor, VNDK 30, kernel
4.19.157), each verified on 2026-09-11 by reading the image and the vendor, and fixed here:
  A. Networking on a 4.19 kernel. Google's BPF loader and netd's libnetd_updatable refuse any
     "25Q2+" platform on a kernel older than 5.4 (flash-4, read over adb); Android 15 is the
     last level that allows 4.19, and the BPF objects still ship 4.19 program variants. So:
     tools/fakeuname/libfakeuname.so (no libc) is preloaded into ONLY the loader and netd and
     presents ro.build.version.sdk/sdk_full as 35/35.0; netbpfload.rc's header line (which the
     loader parses and cross-checks against sdk_full) claims the same; the loader runs as our
     own service bpfloader_boox (no reboot_on_failure), bpf.progs_loaded is set regardless, and
     netd1shot loses its reboot flag so any failure stays readable over adb. Two policy rules
     (NET_POLICY_RULES) grant init noatsecure to the bpfloader and netd domains, without which
     AT_SECURE makes the linker ignore the preload. Verified live: shim maps into netd, 39
     netd_shared + 8 net_shared + 22 tethering programs pinned, netd one-shot exit 0.
  B. VNDK 30 apex and the 30.0 SELinux mapping are absent (Android 17 ships 31 to 34 only).
     Without mapping/30.0.cil init cannot compile policy and the device never boots.
     Both are transplanted from the LineageOS 23.2 image (downloads/gsi/a17/transplant/).
  C. Framework compatibility matrix level 5 (Android 11 vendors) is absent; transplanted.
  D. User build: no permissive su, no adbd->su transition, adb off by default. Fixed in
     plat_sepolicy.cil (three appended lines) and /system/build.prop. ro.debuggable stays 0 so
     Play certification holds; the bridge lifts it only while it restarts adbd as root (the
     Rooted debugging toggle in E-Ink Settings, on by default).
  G. Play certification: /system/bin/booxboot.sh (init exec at post-fs-data, su domain) applies
     the Pixel profile /system/etc/booxos/pif.env (override: /data/local/onyx/pif.env) and the
     locked, verified boot state with the resetprop binary from the LineageOS image.
  E. Vendor build.prop values that phh used to override at runtime are overridden from
     /system/product/etc/build.prop, which init loads after /vendor/build.prop.
  I. /dev/ion (and /dev/ppp) lost their platform file_contexts labels after Android 11; with
     /dev/ion labelled plain device, keymaster cannot open ION and init waits at late-fs
     forever (flash-2 boot record). The two labels are appended to plat_file_contexts.
  H. /vendor/ueventd.rc (legacy path) is imported so the vendor's device-node ownerships apply.
  J. /system/lib64/libmemevents.so aborts in its static initializer on a 25Q2+ platform / old
     kernel, taking down lmkd and system_server; its aborting ctor is patched to `ret` (the lib is
     optional and lmkd falls back to PSI).
  R. The image root as on June: /system_ext and /product are links into /system (a Pixel image has them as empty
     mountpoints for separate partitions; with skip_mount.cfg they stayed empty, so everything in system_ext and
     product, the VNDK v30 APEX among it, was invisible: QPR2 17.1.4 "/system_ext/apex does not exist"), plus the
     vendor's /dsp, /firmware, /persist links and a real /cache directory. Each entry is checked after.
  M. /system/lib64/libprocessgroup_setup.so (QPR2) mounts the cgroup v2 tree with the option
     memory_recursiveprot (kernel 5.7+) and, unlike June's build, never retries without it. On this
     4.19 kernel that mount fails (EINVAL, proven on the device 2026-11-12), no cgroup v2 tree exists,
     and init can start no service at all (the QPR2 boot loops: guard-failed, bootstrap-apexd-failed).
     The option string is emptied (one byte), which is exactly June's retry. Pinned to Google's build.
  F. Google's bundled apps that are bloat on a reader are removed ("no bloat apps");
     Play services, Play Store, GSF and the setup wizard stay.
Plus everything patch-los.py bakes: adb key, epdbridge + rc, bootdump, sleep image, Kindle
icon blobs, booxtheme.sh, E-Ink Settings priv-app + permission XMLs, BookedClock priv-app + its three XMLs, the panel waveform,
four overlays + config.xml (the Lineage version-label overlay has no target here), boot
animation. Requires e2fsprogs 1.47+ (Homebrew, /usr/local/opt/e2fsprogs/sbin).
"""
import hashlib
import json
import os, re, shutil, struct, subprocess, sys, tempfile, datetime

BASE = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))   # the repository root
E2 = "/usr/local/opt/e2fsprogs/sbin"
DEBUGFS = f"{E2}/debugfs"
AAPT2 = os.path.expanduser("~/Library/Android/sdk/build-tools/36.1.0/aapt2")   # overlay package names (checks)
SRC_DEFAULT = f"{BASE}/downloads/gsi/a17/system.img"
OUT_DEFAULT = f"{BASE}/downloads/gsi/a17/a17-booxos.img"
TRANSPLANT = f"{BASE}/downloads/gsi/a17/transplant"
FS_SIZE_M = 4400          # fits the super group with all five logical partitions (max 4491 MiB), see GSI-STATE.md

# Rebuilt tethering capex: stock compressed apex with libnetworkstats' aborting ctor patched to ret,
# re-AVB-signed, capexmetadata.originalApexDigest = the patched payload's AVB hashtree root digest,
# payload page-aligned. Offline-verified in downloads/gsi/apexbuild/. Replaces the stock capex.
TETHER_CAPEX = f"{BASE}/downloads/gsi/apexbuild-api35c/boox-tethering-api35c.capex"   # 2026-09-13 api35c: api35 native stubs PLUS three dex patches in service-connectivity.jar (see step K)
TETHER_APEX_PATH = "/system/apex/com.google.android.tethering.apex"
TETHER_CAPEX_DIGEST = "a54d2dc054d03db66be9edf616e7efd32c9ea24c7bb6b469a96ec3dbe4238fe2"   # AVB root of the api35c payload (api35b abc50a16.., api35 51d3f8a2.., 07:54 build 1781e41c..)
# CP4A (QPR2, module 373040320): tools/gsi/build-tethering.py from the image's own stock capex; native stubs as June,
# getLocalNetEventListener -> null, initLoopbackEventConsumer -> return (June's loopback gate no longer exists)
TETHER_CAPEX_CP4A = f"{BASE}/downloads/gsi/apexbuild-cp4a/boox-tethering-cp4a.capex"
TETHER_CAPEX_CP4A_DIGEST = "4d85cf32b4b44558bd65b3e45c665e70b85add98e694ba51c85e0f6f593102a3"
TETHER_CAPEX_CP4A_SHA = "1538b1aa923bb20f"

# Milestone 4 (docs/A17-REBAKE-INVENTORY.md, 2026-11-11): every component the running Go 7 carries, frozen byte for byte
# from the device into one folder and pinned here, so an image reproduces the device and a drifted input stops the build.
REBAKE = f"{BASE}/downloads/gsi/rebake-inputs-20261111"
PINNED = {
    "epdbridge": "1d27aa1c9296",   # SHA-256 prefixes; checked at the start of main()
}
BRIDGE_BIN = f"{REBAKE}/epdbridge"   # 1d27aa1c: tools/epdbridge/cleanbuild, the dark-page picture retry (0832128)
BPFMAPMK_BIN = f"{BASE}/tools/bpfmapmk/bpfmapmk"   # creates the nine API-gated netd BPF maps the level-3500 loader skips (2026-09-13)
FAKEUNAME_SO = f"{BASE}/tools/fakeuname/libfakeuname.so"   # network shim: presents Android 15 to the BPF loader + netd only
BRIDGE_RC = f"{BASE}/tools/epdbridge/epdbridge.rc"
THEME_SH = f"{BASE}/tools/epdbridge/booxtheme.sh"
READING_SH = f"{BASE}/tools/epdbridge/booxreading.sh"   # the reading mode's location, Battery Saver and browsers (epdbridge reading_location)
DISABLED_LIST = f"{BASE}/tools/disabled-2026-11-13.txt"   # applied once on the first boot by booxtheme.sh
# No-Google build (2026-12-27, the OS review): its own list. The one above names the Google build's packages, of which two
# exist here, so the parts meant to be off started at every boot and 45 lines failed each time.
DISABLED_LIST_LINEAGE = f"{BASE}/tools/disabled-lineage.txt"
STANDBY_XML = f"{BASE}/tools/epdbridge/sysconfig-bookedos-standby.xml"   # no-Google build: Feeds and Reader outside App Standby
UNAVAILABLE_XML = f"{BASE}/tools/epdbridge/bookedos.unavailable-features.xml"   # no-Google build: printing, work profiles
SETTINGS_APK = f"{REBAKE}/EpdSettings.apk"   # 0a9db3ac, as installed (was eink-settings-2026-10-09.apk)
_OLD_SETTINGS_APK = f"{BASE}/apps/epdsettings/dist/eink-settings-2026-10-09.apk"   # 73231261, as installed 2026-10-09 (audit)
PRIVAPP_XML = f"{BASE}/tools/epdbridge/privapp-permissions-epdsettings.xml"
# BookedClock (2026-09-23): the ROM's own clock, in priv-app so the ring screen can start over whatever is in front.
# The sysconfig file keeps it out of A17's "stopped" state for new system apps (a stopped app gets no boot broadcast,
# so its alarms would not come back after a restart until someone opened it); default-permissions turns its
# notifications on from the first boot.
CLOCK_APK = f"{REBAKE}/BookedClock.apk"   # eb47b6b8, as installed (was bookedclock-2026-10-02.apk)
_OLD_CLOCK_APK = f"{BASE}/apps/clock/dist/bookedclock-2026-10-02.apk"   # 6d0a2a7c, as installed
CLOCK_PRIVAPP_XML = f"{BASE}/apps/clock/system/privapp-permissions-bookedclock.xml"
CLOCK_SYSCONFIG_XML = f"{BASE}/apps/clock/system/sysconfig-bookedclock.xml"
CLOCK_DEFPERM_XML = f"{BASE}/apps/clock/system/default-permissions-bookedclock.xml"
# BookedReader and BookedNotes (2026-09-27: "the booked apps" in the image): product apps, the builds the
# device ran that day (reader 27f on its own engine, no native library, Contents at the current chapter, Delete on the shelf; notes 26j 1ebc631d); updatable over them by a newer install.
READER_APK = f"{REBAKE}/BookedReader.apk"   # 3ac3beac, the device's /data copy (captions fix of 2026-11-11)
_OLD_READER_APK = f"{BASE}/apps/reader/dist/reader-2026-10-09.apk"   # 6d09496c, as installed 2026-10-09 (audit)
NOTES_APK = f"{REBAKE}/BookedNotes.apk"   # d459216a, the device's /data copy
_OLD_NOTES_APK = f"{BASE}/apps/inknotes/dist/bookednotes-2026-10-02.apk"   # e69976c0, as installed
KEYBOARD_APK = f"{REBAKE}/BookedKeyboard.apk"   # 208e633d, com.bookedos.keyboard, until now only in /data
BOOKED_APPS = ((READER_APK, "BookedReader"), (NOTES_APK, "BookedNotes"), (KEYBOARD_APK, "BookedKeyboard"))
# the updater (apps/updater, docs/specs/UPDATES.md): app, boot guard, engine, init, permissions, Google OS updater list
# 1.3.0 (2026-11-16): the System update page redesigned in the house style with the system pages' back arrow, History
# and Release notes pages, an install or restart in flight kept in pending.json (the agreed
# redesign); engine and protocol unchanged
# 1.4.0 (2026-11-19): the v2 protocol (signed envelope feeds, root-signed key list, per-feed serial floors, zstd system
# images, USB staging), reproduced from source by assembleDebug; was 1.3.1 0c8a4089ea51 (About), 1.3.0 86b5e5df03cc
# 1.4.1 (2026-12-01): whole-system updates swap the table of the slot the device starts from (_a or _b: a tablet Onyx
# updated to 4.3 runs from _b), and the engine answers the installer's first-start check in misc (build, slot, health,
# a 6-digit code the app shows); was 1.4.0 edfd9919396b
# 1.4.2 (2026-12-02): the check code (and an update's result) is also told at Android's own boot signal, since the
# engine's word at a start comes before the app may start and was dropped; was 1.4.1 800c2bea8464
# 1.4.3 (2026-12-03): answers E-Ink Settings with the check code for the first setup screen; was 1.4.2 28465b0f7f72
# 1.4.4 (2026-12-04): no check code notification, the setup screen shows it; was 1.4.3 d0b7173b89c3
# 1.4.5 (2026-12-05): the zstd decoder reads a block header in the last three bytes of its input buffer (the first
# 1.1.8 could not be unpacked), and the page waits 90 minutes for an install, not 15; was 1.4.4 001383681725
# 1.4.6 (2026-12-09): a start that is not well says why: the reason's number in the installer's check code, and the
# Updates page names it after an update is undone; was 1.4.5 b2fffb37f6c3
# 1.4.7 (2026-12-27): the daily Google step only where Play services is built in, the check waits for a battery that is
# not low; was 1.4.6 f9d73a6d1b29
# 1.4.8 (2026-12-27, the owner: "no status at all, time remaining"): the page says how far an install is and about how
# long is left (the engine leaves progress.json for it); was 1.4.7 74c51a4f4a39
# 1.4.9 (2026-12-28): the check after a fresh install waits for setup behind "Allow USB debugging?" (Health firstStart).
# 1.4.10 (2027-01-01): an update goes on with the screen off (KeepGoing, Awake); was 1.4.9 8f9e19c2f86a
# 1.4.11 (2027-01-02): the status says "confirming" from the start of the check after a restart; was 1.4.10 952b17b0ff80
# 1.4.12 (2027-01-02, the owner: "a visual hot mess", "no more betas, stables"): the new System update page, one list for
# everybody; was 1.4.11 b6ba28082aed (in no release)
UPDATER_APK = f"{BASE}/apps/updater/dist/bookedupdater-1.4.12.apk"
# 1.2.0 was 5da143b8: (system updates, module guard,
# Settings' Google Play system update row), on the unit since 17.0.10; the 1.0 the June rebake had (d068f88e) is
# superseded (2026-11-11); the frozen 1.0 in the rebake folder keeps its own pin in PINNED
UPDATER_PIN = "7f20cfcfa806"
UPDATER_SYS = f"{BASE}/apps/updater/system"
EARLYGUARD = f"{UPDATER_SYS}/earlyguard/bookedos-earlyguard"     # static, built by tools/gsi/build-earlyguard.sh
BOOXCHARGER_SH = f"{BASE}/tools/epdbridge/booxcharger.sh"            # off-mode charging frame, called by booxboot.rc
POWERED_OFF_LIGHT = f"{BASE}/tools/epdbridge/powered_off_light.pgm"  # the powered-off frame with Dark theme off
# the patched platform apps the device runs (pushed, never baked before): Launcher3QuickStep (drawer/rotation) and
# SystemUI (battery bolt). Their stock oat files stay beside them, exactly as on the device since 2026-09-21 / 10-12.
LAUNCHER_PATCHED = f"{REBAKE}/Launcher3QuickStep.apk"   # f45a58c5 = reports/Launcher3QuickStep-patched-drawer.apk
SYSTEMUI_PATCHED = f"{REBAKE}/SystemUI.apk"              # c88c0af2 = reports/SystemUI-patched6-bolt.apk
# The OS version this image declares to the updater (/system/etc/bookedos/version.json). The unit ran 17.0.4 (build
# 2026110504) from pushed test updates; an image carrying all of it is the next release, with its own base id.
OS_VERSION_NAME = "17.0.5"
PINNED.update({
    "EpdSettings.apk": "0a9db3ac42c6", "BookedClock.apk": "eb47b6b87483", "BookedUpdater.apk": "d068f88e876f",
    "BookedReader.apk": "3ac3beac593b", "BookedNotes.apk": "d459216a5929", "BookedKeyboard.apk": "208e633df4d2",
    "Launcher3QuickStep.apk": "f45a58c5573a", "SystemUI.apk": "c88c0af27d71",
    # 2026-11-19 package rename (com.bookedos.overlay.*): the device copies with only their package name changed by
    # tools/apk-rename-package.py (every resource byte kept; the originals beside them as <apk>.<old pin>). Were
    # framework 802fcbe07022, launcher 5bdb281df1f7, rotation 2fd26b9f1924, settings fa7bbee49edc, systemui 3ace0090b9d9.
    "BooxOsFrameworkOverlay.apk": "5f95b1706daa", "BooxOsLauncherOverlay.apk": "32dbea1e7dba",
    "BooxOsRotationOverlay.apk": "5cafabc3a450", "BooxOsSettingsOverlay.apk": "aa699b4bbf05",
    "BooxOsSystemUiOverlay.apk": "426290347ebb",
})
LIVEWP_XML = f"{BASE}/tools/epdbridge/android.software.live_wallpaper.xml"
WAVEFORM = f"{BASE}/tools/waveform/eink_waveform_greyclean_mid.wbf"   # ba732739: the dark-mode table the device runs (the stock d98557e8 until api35n)
# The display service's settings as the device runs them (7d31ca3e: the dark pages' refresh, the reader's page buttons, the
# notes' drag rule, the big clean waveform); booxboot.sh copies it to /data/local/onyx/epd.override when there is none.
OVERRIDE_DEFAULT = f"{BASE}/tools/epdbridge/epd.override.default"
CONF_DEFAULT = f"{BASE}/tools/epdbridge/epd.conf.default"   # the tuned epd.conf without user-installed apps' rules (2026-11-14)
SLEEP_IMAGE = f"{BASE}/downloads/screen_off.gray"
KINDLE_ICON = f"{BASE}/tools/epdbridge/icons/kindle.png"
KINDLE_MONO = f"{BASE}/tools/epdbridge/icons/kindle.mono"
# real app icons for the launcher's "Search on ..." rows of apps that are not installed (2026-11-14, read by
# com.bookedos.launcher.SearchFix in the patched launcher: tools/patch-launcher-searchicons.py)
SEARCH_ICONS = [f"{BASE}/tools/epdbridge/icons/search/{p}.png" for p in ("com.google.android.googlequicksearchbox",
                "com.google.android.youtube", "com.google.android.apps.maps", "com.google.android.contacts")]
BOOTANIM = f"{BASE}/downloads/bootanim/bookedos-blink-bootanimation.zip"   # the owner's loading.gif: BookedOS, eyes open 2 s, 0.5 s blink, 2 fps (2026-09-13); the one-frame zip stays as booxos-bootanimation.zip
BOOXBOOT_SH = f"{BASE}/tools/epdbridge/booxboot.sh"       # Play identity + locked boot state, before zygote
BOOXBOOT_RC = f"{BASE}/tools/epdbridge/booxboot.rc"
RESETPROP = f"{TRANSPLANT}/resetprop_phh"                   # Magisk resetprop as shipped by phh (libc, libc++, libm, libdl only)
PIF_ENV = f"{BASE}/tools/onyx-profile.env"                  # the reader's own stock identity (2026-09-15, replaces pixel-profile.env)
PIF_ALT = f"{BASE}/tools/pixel-profile-a17-beta.env"        # untested candidate, see the file
OVERLAYS = [("booxos-framework", "BooxOsFrameworkOverlay.apk", "com.bookedos.overlay.framework"),
            ("booxos-settings", "BooxOsSettingsOverlay.apk", "com.bookedos.overlay.settings"),
            ("booxos-systemui", "BooxOsSystemUiOverlay.apk", "com.bookedos.overlay.systemui"),
            ("booxos-launcher", "BooxOsLauncherOverlay.apk", "com.bookedos.overlay.launcher"),
            # static framework values read once at boot: rotation/app-compat bools (09-22), alarm volume minimum 0 (09-23)
            ("booxos-rotation", "BooxOsRotationOverlay.apk", "com.bookedos.overlay.rotation")]
# The overlay config is the one the live device runs, kept in the repo (2026-09-23). It used to be generated here with
# every overlay static, which had drifted from the device: the framework overlay is MUTABLE since 09-21 (so its palette
# can be raised above the theme engine's with set-priority) and the rotation overlay came on 09-22.
OVERLAY_CONFIG = f"{BASE}/overlays/config/config.a17.xml"
# CP4A (QPR2, Pixel UI layer): the launcher overlay re-aimed at the Pixel launcher, plus the Pixel framework values;
# built by tools/a17-overlay-build.sh into overlays/<dir>/build/ and pinned here (they are new, not device copies).
OVERLAYS_CP4A = [o for o in OVERLAYS if o[0] != "booxos-launcher"] + [
    ("booxos-nexuslauncher", "BooxOsNexusLauncherOverlay.apk", "com.bookedos.overlay.nexuslauncher"),
    ("booxos-pixel", "BooxOsPixelOverlay.apk", "com.bookedos.overlay.pixel"),
    ("booxos-setupwizard", "BooxOsSetupWizardOverlay.apk", "com.bookedos.overlay.setupwizard")]
OVERLAY_CONFIG_CP4A = f"{BASE}/overlays/config/config.cp4a.xml"
# LineageOS base: config.a17.xml without Google's two GSI overlays, which this base lacks (2026-11-15: zygote died in
# preload on the first boot, "overlay android.gsi.overlay not present").
OVERLAY_CONFIG_LINEAGE = f"{BASE}/overlays/config/config.lineage.xml"
# LineageOS base only (2026-11-15: "it needs to say Welcome to BookedOS and our color and style treatments"): the
# setup app's BookedOS words, wordmark (tools/gen-lineage-welcome-logo.py) and black-and-white roles, and the framework
# defaults that hold before setup is done (monochrome palette, Dark theme). Built by tools/a17-overlay-build.sh, pinned.
OVERLAYS_LINEAGE = OVERLAYS + [
    ("booxos-lineage-setupwizard", "BooxOsLineageSetupWizardOverlay.apk", "com.bookedos.overlay.lineagesetupwizard"),
    # setup's welcome page with the rolling wordmark at the Go 7's size (2026-11-22; tools/setup-welcome, the Palma's own frames
    # go in by its image layer), static over the setup overlay above
    ("booxos-lineage-setupwizard-welcome", "BooxOsLineageSetupWizardWelcome.apk", "com.bookedos.overlay.lineagesetupwizard.welcome"),
    # setup's round back button in Settings' pages (the Wi-Fi page): white with a black ring, not light grey (2026-11-23);
    # static over the Settings overlay, linked against the base's Settings (both devices' Settings give it the same ids)
    ("booxos-lineage-settings-back", "BooxOsLineageSettingsBackButton.apk", "com.bookedos.overlay.settings.backbutton"),
    ("booxos-lineage-framework", "BooxOsLineageFrameworkOverlay.apk", "com.bookedos.overlay.lineageframework"),
    ("booxos-lineage-systemui", "BooxOsLineageSystemUiOverlay.apk", "com.bookedos.overlay.lineagesystemui"),
    ("booxos-lineage-platform", "BooxOsLineagePlatformOverlay.apk", "com.bookedos.overlay.lineageplatform"),
    # system apps' icons in the Booked look (tools/icons/make_system_icons.py, 2026-11-15)
    ("booxos-lineage-jelly", "BooxOsLineageJellyOverlay.apk", "com.bookedos.overlay.lineagejelly"),
    ("booxos-lineage-documentsui", "BooxOsLineageDocumentsUiOverlay.apk", "com.bookedos.overlay.lineagedocumentsui"),
    ("booxos-lineage-cellbroadcast", "BooxOsLineageCellBroadcastOverlay.apk", "com.bookedos.overlay.lineagecellbroadcast"),
    ("booxos-lineage-launcher", "BooxOsLineageLauncherOverlay.apk", "com.bookedos.overlay.lineagelauncher"),
    ("booxos-lineage-a11ymenu", "BooxOsLineageA11yMenuOverlay.apk", "com.bookedos.overlay.lineagea11ymenu"),
    # LineageParts: Trust onboarding shield and button in ink, not LineageOS teal (2026-11-16)
    ("booxos-lineage-lineageparts", "BooxOsLineagePartsOverlay.apk", "com.bookedos.overlay.lineageparts")]
# 2026-11-19: the framework overlay starts in the light theme (config_defaultNightMode 1; was 93dd084f8c0a)
# 2026-11-22: the setup overlay carries the page order without restore, diagnostics and theme (lineage_wizard_script*.xml,
# from the Palma's setup, the owner 2026-11-21; was c5947ef71332)
# 2026-11-20: the SystemUI overlay gains material_dynamic_primary90 (black by day, white at night) for the lock screen
# status bar and padlock, with tools/patch-systemui-keyguardbar.py, and a 0dp lock screen profile picture (was feae30db70c0)
# 2026-11-19 package rename: the Settings overlay rebuilt as com.bookedos.overlay.settings (was 609fd7dd251e; the same
# source gave those bytes under the old name)
# 2026-11-23: setup's Wi-Fi page footer white (sud_system_surface_container_high_light/_dark; was 3976fdc94206)
# 2026-11-24: the launcher overlay is built from its source on this line (was the frozen device copy in REBAKE, 32dbea1e7dba,
# whose resources are the source's): the long-press menu gets the search pill's 2dp black outline (white at night) and no shadow
# (drawable/popup_background, deep_shortcuts_elevation 0, popup_arrow_vertical_offset 3dp); also carries launcher_scrim_color
# (white by day, black at night), written 2026-11-13 for the Pixel launcher
# 2026-12-02: BooxOsLineageJellyOverlay 660d9a263336 (versionCode 2): the Browser's icon is a globe (was Jelly's sparkle, 385fa9cdcfeb).
# 2026-12-27 (OS review): framework overlay 2 turns on Doze and App Standby and takes out users, work profiles and Private
# Space; SystemUI's 2 offers no casting, NFC, mobile or profile tiles; Settings' and the launcher's "Wallpaper" open E-Ink
# Settings > Pictures. Were b8527abcb32a, 486ca07ddc7b, 3fb1e911b5d6, 2ee36c938fa1.
LINEAGE_OVERLAY_PINS = {"BooxOsLineageSetupWizardOverlay.apk": "b9b2e50cc394", "BooxOsLineageFrameworkOverlay.apk": "d01ea7943fb1",
                        "BooxOsLineageSystemUiOverlay.apk": "d0be6d8430b5", "BooxOsLineagePlatformOverlay.apk": "e2ace6333161",
                        "BooxOsSettingsOverlay.apk": "25e9b3f05b99", "BooxOsLineageJellyOverlay.apk": "660d9a263336",
                        "BooxOsLineageDocumentsUiOverlay.apk": "dc6c40b269b3", "BooxOsLineageCellBroadcastOverlay.apk": "5b72145d0612",
                        "BooxOsLineageLauncherOverlay.apk": "25de89bfe9df", "BooxOsLineageA11yMenuOverlay.apk": "900d19eaa06c",
                        "BooxOsLineagePartsOverlay.apk": "bbb7ce93ef89",
                        "BooxOsLineageSetupWizardWelcome.apk": "c43c7ecf4353", "BooxOsLineageSettingsBackButton.apk": "8562ddfb4d78",
                        "BooxOsLauncherOverlay.apk": "2256b2fff9ca"}   # 2026-12-02: overlay 13, the fresh-install dock: Feeds, Reader, Browser (was ccfc396f1631)
# BooxOsLauncherOverlay 12 (2026-12-02): the Widgets sheet in paper and ink (values/widget_picker_colors.xml); 11 was bea4eec0d4aa
# BooxOsLauncherOverlay 11 (2026-12-02): the "Item removed / Undo" bar and the widget error card in the long-press menu's outlined box, no shadow; 10 was 95c7b2502dac
# BooxOsLauncherOverlay 10 (2026-11-25): the drag mode's page card plain (cell_layout_bg_color white, black at night); 9 was cd6ecfccc152
# built from another overlay's source plus its own few values: the Settings overlay with the setup screen lock's
# dialog-button colour and "device" wording for LineageOS's Settings (2026-11-15)
LINEAGE_OVERLAY_DIRS = {"BooxOsSettingsOverlay.apk": "booxos-settings-lineage"}
# 2026-11-12: com.google.android.virt is no longer removed but rebuilt (tools/gsi/build-virt.py): QPR2's framework.jar
# calls VirtualizationFrameworkInitializer.registerServiceWrappers() unconditionally, so without the module's
# framework-virtualization.jar zygote dies in preload (the 17.1.6 move). Google's payload is EROFS (4.19 cannot mount
# it); ours is ext4 with QPR2's own files in June's no-VM layout, signed with our key.
CP4A_REMOVE_FILES = []
VIRT_APEX_PATH = "/system/apex/com.google.android.virt.apex"
VIRT_APEX_CP4A = f"{BASE}/downloads/gsi/apexbuild-cp4a/com.google.android.virt.apex"
VIRT_APEX_CP4A_SHA = "2fea355506e63632"
# CP4A only (2026-11-13: the refresh customizations did not carry over to QPR2): the daemon names the Pixel
# launcher and Settings' search as system screens, and E-Ink Settings tells the bridge when QPR2's notification shade
# opens and closes (QPR2's shade sends no window event of its own). Same signing key as the June app. June keeps REBAKE's.
# 2026-11-14 (everything fixed on the device must be in the final image): the files the Go 7 runs, pulled from it
# after each was checked on the glass. epdbridge equals tools/epdbridge/epdbridge.new; the three Pixel apps carry every
# patch tool's change plus the dock height (tools/patch-launcher-hotseat.py), the lock screen date and status line
# (tools/patch-systemui-indication.py) and the real patch date in Settings (tools/patch-settings-securitypatch.py),
# and are baked whole (CP4A_PIXEL_WHOLE); the keyboard has the number pad with Backspace and Enter beside 0.
# 2026-12-27: a folder of its own for the OS review's build; the Palma's builds still read cp4a-inputs-20261114 by hash
# 2026-12-28c: the ten fixes of 1.1.14 (daemon poller retry, E-Ink Settings 0.1.25, Reader 0.1.6)
# 2027-01-01: 1.1.15, the display service with faster scrolling and the hold for updates
# 2027-01-01b: 1.1.16, the browser switch is read with USB debugging off too (/data/local/chrome-command-line)
# 2027-01-02: 1.1.18, E-Ink Settings 0.1.26: the Quick Panel forgets the updater's line at a restart
CP4A_INPUTS = f"{BASE}/downloads/gsi/cp4a-inputs-20270102"
# 2026-11-18 (the owner's notes, all four checked on the Go 7): epdbridge 2cda039e95ce (kb_live: a key's press outline goes
# out while a finger rests on the keys and without waiting for a pause in typing; was 2518ef40b3ca), E-Ink Settings
# bc0efa91b987 (the E-Ink tile opens the app under the panel; was 99d56b7bb80b), BookedKeyboard ec90a1f1e481 (Key click;
# was b0551a836a69), BookedReader 8a77bd760627 (Status Line Options rebuilt; was 4300cc186578). Old files kept beside them.
# 2026-11-19 (an About in every app; "Booked" dropped from Reader, Notes and Keyboard; the Quick Panel default is
# his own panel): E-Ink Settings a61cbcebf2d8 (was bc0efa91b987), BookedKeyboard 66033a20157d named Keyboard (was
# ec90a1f1e481), BookedReader 489c72e02997 named Reader (was 8a77bd760627). Old files kept beside them.
# 2026-11-19 package rename (the four apps now under com.bookedos.*, built on the Mac, not yet on the Go 7): epdbridge
# da9f8a68457c from tools/epdbridge/cleanbuild (package names and paths under com.bookedos.epdsettings, no old-path
# fallback; was 2cda039e95ce), E-Ink Settings c417220d7a53 = apps/epdsettings/dist/eink-settings-0.1.2.apk (was
# a61cbcebf2d8), Reader 242de7a055fb = apps/reader/dist/reader-0.1.2.apk (was 489c72e02997). Old files kept beside them.
# BookedNotes and BookedClock below stay the Google builds' old-package files (ML Kit notes: source gone).
# Same day, later: epdbridge 1c326bb1a741, the charging line lettered in Inter Bold (OFL; charge_glyphs.h re-rendered by
# tools/epdbridge/cleanbuild/make_charge_glyphs.py; was da9f8a68457c), and Reader 0.1.3 9004003255e5 with the upstream
# Merriweather and Source Serif 4 releases, unmodified (tools/reader/reading_fonts.py; was 242de7a055fb).
# 2026-11-22 (the owner: "send all of the fixes for setup to go 7"): epdbridge feeda2fcc1af and E-Ink Settings 36c3babf8506 from
# the shared line (the Palma's palma-profile merged with this branch, f8d381e): the device profile (go7 the default), setup's
# welcome roll (ANIM_BOX driven per frame in DU) and its first-boot fixes (state on request, held events from apps behind
# setup), setup's time zone (detected, searchable list, TZ_SET), setup page changes cleaned. Built on the Mac, not run on a
# Go 7 yet (the Go 7 runs the old package ids); the same two files run on the Palma's test system. Was 1c326bb1a741 and
# c417220d7a53, kept beside them.
# 2026-11-23 (the owner: "a screen clean with each setup page in an efficient manner, as the sleeping graphic ghosts on it"):
# epdbridge d7dc644fbeec, each new setup page one whole-screen deep clean on its first settled paint, with skip_swipe
# (6e7e838). Run by hand on the Palma's test system 22. Was feeda2fcc1af, kept beside it.
# 2026-11-23 (the owner on the Palma: "the wifi password field, typing feels slower there, time zone search, etc."): epdbridge
# 152d9246d548, the keys' split in the user's rows (ui_rows: on the Palma's quarter-turned panel the typed line went across
# the wrong axis and waited for the pause; the Go 7 upright is unchanged) and setup's time zone list painted as an app's page,
# not one of ours; E-Ink Settings 0.1.3 79728310bbbd, the time zone list filtered after the letter draws and a black (white
# at night) text handle. Run on the Palma's test system 22. Was d7dc644fbeec and 36c3babf8506, kept beside them.
# 2026-11-24 (Palma speed and battery plan, step 1, agreed 2026-11-24): epdbridge
# 141577a78c6a tells E-Ink Settings at display off whether the cover caused the sleep (cover_sleep armed|off, Palma only;
# /data/local/onyx/cover_sleep_keep keeps the old behaviour for a baseline) and (step 6) starts the extreme-sleep and turn-off
# waits at an unplug; E-Ink Settings 0.1.4 6828574f6fbe keeps no sensor after a sleep the cover did not cause, only the
# wake-up proximity, batched 0.5 s, after a cover sleep, and reports POWER plugged=0|1. Was 152d9246d548 and 79728310bbbd,
# kept beside them.
# 2026-11-24b (Palma touch dead after an unplugged sleep): epdbridge ed98b790b296 sets the Onyx kernel's sleep state back to on at
# each wake and display on (tp_wake, Palma only): a real suspend powers the Palma's touch chip off and only that state brings
# it back. Was 141577a78c6a, kept beside it.
# 2026-11-24c (launcher icon drags shown as they move): epdbridge aff34c6552da paints a launcher drag (a finger held through the
# long press, then moved) as it goes in the fast two-tone waveform, and keeps it from setting off home_shade_fix (launcher_drag,
# rollback launcher_drag=0). Was ed98b790b296, kept beside it.
# 2026-11-29 (image 1.0.1, the owner: "make this the official image"): epdbridge 4bc5c514643f, launcher drags painted only near the
# finger (ld_clip) and in Regal (ld_regal), both confirmed on the Go 7 glass 2026-11-28. Was aff34c6552da, kept beside it.
# 2026-12-02 (4.3.1 kernel scrolling, checked by eye on the device): epdbridge a6f8aadbe500, a list scroll finished by one
# regional Regal clean ~0.12 s after the last frame (scroll_finish_ms, scroll_finish_wave, scroll_finish_cap: the screenshot
# guard checks after the send instead of before), plus cut_live (off) and wave_dither=2 (off). Was 4bc5c514643f, kept beside it.
# 2026-12-02b: epdbridge 07611b32e411, the scroll clean may also use GLR16NM (15) or GLR16PLUS (16), and switch_clean_wave picks the
# app-switch clean's waveform (2 GC16, the owner's pick, default). Was a6f8aadbe500.
# 2026-12-02c: epdbridge 7d0bfc88b099, setup_deep=1: only the first setup page gets the deep whole-screen clean, later pages one GC16
# full of the changed box (the owner: "way too aggressive"). Was 07611b32e411.
# 2026-12-02d: epdbridge b64e609df65f, setup_quiet=1: after the first page every setup page (Settings' Wi-Fi and screen lock pages
# while setup runs too) is one plain GC16 partial: no DU preview, no GC16 full, no rest pass. Was 7d0bfc88b099.
# 2026-12-02e: epdbridge 11c3d0d750b3, wake_wave=12: one whole-screen DEEP_GC16 clean as the woken screen draws (~0.45 s after the
# press), its picture the glass reference, so the two switch-clean flashes that followed are gone. Was b64e609df65f.
# 2026-12-02f: epdbridge 051ca144e0ef, scroll_finish_pan=1: a drag in any direction away from the edges (the Weather map's pan) gets
# the scroll finish, one regional Regal clean ~0.15 s after the last frame, instead of a GC16 flash a second later; also carries
# d34dbc3's button slots (power still sleeps and wakes the Go 7). Was 11c3d0d750b3.
# 2026-12-02g: epdbridge c0e2a2d5d45f, wake_wave2=2: a second whole-screen pass (GC16) right after the wake's deep pass; the sleep
# picture, held for hours, still ghosted through one (the owner). 12 = deep again, 0 = one pass as before. Was 051ca144e0ef.
# 2026-12-02h: EpdSettings 615ccc99932e (0.1.7): the home wallpaper is plain paper unless a picture is chosen (the book artwork gone;
# "Remove picture" goes back to none); carries 0.1.5-0.1.6 (Buttons page). Was 6828574f6fbe (0.1.4).
# 2026-12-02i: epdbridge 996d39ee6a84, EpdSettings 2762b5d200fe (0.1.8): the Palma's left and power button slots taken out (revert of d34dbc3;
# the Palma keeps them in its own daemon patch 01 and pinned E-Ink Settings). Were c0e2a2d5d45f, 615ccc99932e.
# 2026-12-02j: EpdSettings bec76a077b9e (0.1.9): the built-in home wallpaper is the BookedOS robot as a light grey wireframe on white
# (tools/illustrations/wallpaper-robot); a fresh install starts with it. Was 2762b5d200fe (0.1.8).
# 2026-12-02k: epdbridge d64f1acce05c, EpdSettings d65ee481a0ea (0.1.10): the home wallpaper's robot makes one eased full turn 2.4 s after the
# home screen shows, drawn as plain ink lines and sent by the daemon as fast updates of its box ("ANIM_BOX l t r b <pkg>", lapses
# after 8 s), then the grey picture again with a quality pass. E-Ink Settings > Wallpaper > Animated wallpaper turns it off.
# 2026-12-02l: EpdSettings 4028c42d1568 (0.1.11): in Dark theme the built-in robot rests as its own picture (res/raw/wallpaper_dark.png, mid greys on black) in place of the light one inverted, which was too faint. Was d65ee481a0ea (0.1.10).
# 2026-12-02m: EpdSettings dc8e7eb5787e (0.1.12): the robot turns only after the screen wakes (within 15 s) and on the first home
# screen after a boot (kept by boot count), not every time home shows. Was 4028c42d1568 (0.1.11).
# 2026-12-02n: epdbridge a2432bdca856: booked_pages, the Booked apps' page changes (tabs) go out as one Regal partial and their taps get
# no clean_tiers full; Clock left the light_sys list (4.2-era). Was d64f1acce05c.
# 2026-12-03: EpdSettings 6ac0dba86267 (0.1.13): the wallpaper's preferences in device-protected storage; 0.1.12 read them at boot
# before the unlock and crashed E-Ink Settings at every start (side pull-downs and display rules gone). Was dc8e7eb5787e.
# 2026-12-03: epdbridge b6451297d16e: tier_one 40000 -> 1000000, one GC16 full per ordinary app switch instead of the deep pass
# and a GC16 full (a 1.1.4 user: full-screen refreshes "twice thrice in a row"). Was a2432bdca856.
# 2026-12-03b: epdbridge 250a634a41c9: Reader and Notes keep their own line (app_tier_one 40000); only the system apps' switch
# clean uses tier_one 1000000. EpdSettings 2bf7d106c7a9 (0.1.14): old wallpaper values are merged key by key after the unlock.
# 2026-12-03c: EpdSettings ea59c9158d22 (0.1.15): the installer's check code on setup's first screen (asks updater 1.4.3).
# 2026-12-04: epdbridge f5ebc87d92da: button page turns always reach the glass, Manual refresh only is respected. Was 250a634a41c9.
# 2026-12-04: EpdSettings b1492a5ca975 (0.1.16): a tap on the top edge strip goes to the app under it. Was ea59c9158d22.
# 2026-12-04b: EpdSettings 6d5df7c550c8 (0.1.17): the top-edge tap is repeated until it reaches the app. Was b1492a5ca975.
# 2026-12-09: EpdSettings c8e22bc6f4b8 (0.1.18): answers a gallery pick with the photo picker (PickPictureActivity; Wallpaper & style
# stopped at Choose a photo). Was 6d5df7c550c8.
# 2026-12-12: epdbridge 844866f5260a, EpdSettings 7610aaa7cf8b (0.1.19): the stock 4.3.1 refresh modes (Regal / HD / Speed) are the
# default, the earlier refreshes behind Settings > Refresh > Experimental refreshes (design notes kept privately,
# checked on the Go 7). Were f5ebc87d92da, c8e22bc6f4b8.
# 2026-12-14: epdbridge 2fdd49c2f6b7: keeps Chromium's command-line switch for Java renderers in place
# (/data/local/tmp/chrome-command-line plus debug_app); Brave 1.101 ignored the cached pref and showed blank pages. Was 844866f5260a.
# 2026-12-14b: epdbridge bdfa196af783: every volume button press and hold is a step on our panel (am start VolumeActivity
# --ei dir); no raw volume key reaches Android, which drew its own dialog when our panel closed on its timer as a press
# arrived. Was 2fdd49c2f6b7.
# 2026-12-14c: epdbridge 6bfb8b943a5d, EpdSettings 77578215cca6 (0.1.20): Regal offered to system apps too (the owner:
# "give all three"; stock 4.3.1 gave them HD and Speed only). Were bdfa196af783, 7610aaa7cf8b.
# 2026-12-15: epdbridge c1fea5f9bd58, EpdSettings ec826fb9438c (0.1.21): our Fast and Auto beside Regal, HD and Speed; on the Quick
# Panel a tap picks a mode until the app is left, a hold saves it as the app's default; a fresh install starts in Regal
# (stock_system / stock_other in epd.conf.default). Were 6bfb8b943a5d, 77578215cca6.
# 2026-12-27: EpdSettings f8089f0255f9 (0.1.22): "Wallpaper" on the home screen and in Settings opens Pictures. Was ec826fb9438c.
# Same day: epdbridge 7884c5dbe2d0 (cleanbuild/epdbridge.new.7884c5db: 523ec0dd4cf2, which was in build 2026122702 only, plus the sound
# check counting live outputs, not the closed threads in the report's log: found on the Go 7, extreme sleep was never entered): deep idle checked, audio never cut by sleep or turn-off, fewer
# charger and pen counter reads, location and Bluetooth off on a new install; was c1fea5f9bd58), and Reader 0.1.4.
# 2026-12-28 (after 1.1.13, in no image yet): EpdSettings b82cc61e82dc (0.1.23): setup asks bookedos.dev/api/tz for the time zone once
# Wi-Fi is on, and guesses nothing from the language. Was f8089f0255f9. The other inputs are unchanged copies of -20261227.
# Same day: EpdSettings d8533c6c5e99 (0.1.24): the Quick Panel's refresh heading names the app or "all apps", and over the home
# screen a pick is every app's. Was b82cc61e82dc.
CP4A_INPUT_PINS = {"epdbridge": "1cb3f0305089", "EpdSettings.apk": "a107665ee41d", "BookedKeyboard.apk": "66033a20157d",
                   "BookedReader.apk": "4567a906b0e0",   # 0.1.6 (2026-12-28): the names index only when asked for; was 700ee71440b0. 0.1.5 (2026-12-28): the theme follows the system until one is chosen; was 0e93ec4c2a9b. 0.1.4 (2026-12-27): the Libby job only while linked, on Wi-Fi; was 9004003255e5. 2026-11-18: Status Line Options rebuilt (was 4300cc186578).   # 2026-11-17b: the contents show a bookmark on the chapter holding it, Libby and local books (was d5370cc315f7). 2026-11-17: Libby contents list the chapters inside a file (The Curious Incident), chapter numbers told from numbered lists by their markup (was 2a1a57f86316). 2026-11-16: Libby covers fetched after linking, Jump to bookmark from the first look (was bd3e202a75fc). 2026-11-14: Libby footnotes, menu X, Text sheet X, menu paint then clean, shelf return + open end on the dark table, covers deep-cleaned row by row
                   "BookedNotes.apk": "459d75fd1129",   # 2026-11-14: dark notes, finished-stroke picture, undo/erase pictures; lasso pen-down fast update, dotted lasso icon
                   "BookedClock.apk": "d030a415f399",   # 2026-11-14: the themed (dock) icon without its box, as are E-Ink Settings, reader and notes
                   "NexusLauncherRelease.apk": "031b76e9544c", "SystemUITitan.apk": "5e7f0c9513ee",
                   "SettingsGoogle.apk": "3d7d3d910e96"}
# 2026-11-14: every CP4A overlay as the device runs it (themed icons, Security & privacy, lock screen, setup reminder colour)
# 2026-11-19 package rename (com.bookedos.overlay.*): pixel, settings, framework and systemui rebuilt from the source that
# gave the old pins (was 943ea3e9099e, 90725c0ad0a9, b8d78b72c2bc, 0081fb839291); the Nexus launcher overlay's source
# has moved on since its pin, so its pinned bytes were renamed by tools/apk-rename-package.py (was 10814d5df1ba)
CP4A_OVERLAY_PINS = {"BooxOsNexusLauncherOverlay.apk": "58b3ea45e9eb", "BooxOsPixelOverlay.apk": "e9dfb37846e5",
                     "BooxOsSettingsOverlay.apk": "319aec81a6ce", "BooxOsSetupWizardOverlay.apk": "e4eff4797f2c",
                     # 2026-11-13: QPR2 builds of two shared overlays, CP4A only (June keeps REBAKE's). The framework
                     # overlay linked against CP4A's framework-res (its private references carried June's IDs; Dark theme
                     # crash-looped SystemUI) plus the surface-effect colours; SystemUI's with the QPR2 notification card.
                     "BooxOsFrameworkOverlay.apk": "5e4644af20ad", "BooxOsSystemUiOverlay.apk": "0a797e14e42f"}
CP4A_OVERLAY_DIRS = {"BooxOsFrameworkOverlay.apk": "booxos-framework-cp4a", "BooxOsSettingsOverlay.apk": "booxos-settings-cp4a",
                     "BooxOsSystemUiOverlay.apk": "booxos-systemui-cp4a"}   # built from another overlay's source   # built from another overlay's source

# Google-bundled apps that are bloat on a reader. Play services, Play Store, GSF, the setup
# wizard pieces, WebView + Trichrome library, keyboard and TTS stay. The AOSP clock goes (2026-09-23): BookedClock
# (apps/clock) is the ROM's clock; DeskClock was disabled since the debloat and nothing on the image depends on it
# (its only mentions are two sysconfig lists, app-lock-exempt and preinstalled-packages, both fine with it absent).
REMOVE_DIRS = [
    # Chrome stays (2026-09-27: "the core apps, the booked apps, chrome, and system apps"): the GSI ships it as
    # Chrome.apk.gz next to Chrome-Stub, and Android unpacks it at the first boot.
    # Wi-Fi-only reader, no camera (2026-09-27): telephony, carrier, messaging, printing add-ons, camera, MIDI and the
    # odd helpers go. The print spooler itself stays: Settings' printing page binds it. Removed with the device check
    # tools/a17-post-flash-check.sh after the flash.
    "/system/product/app/Drive", "/system/product/app/Maps", "/system/product/app/Photos",
    "/system/product/app/PrebuiltGmail", "/system/product/app/Videos",
    "/system/product/app/YouTube", "/system/product/app/YouTubeMusicPrebuilt",
    "/system/product/app/Calendar", "/system/product/app/GoogleCalendarSyncAdapter",
    "/system/product/app/GoogleContacts", "/system/product/app/LocationHistoryPrebuilt",
    "/system/product/app/Camera2",
    "/system/product/priv-app/Velvet",                 # the Google app (assistant, search)
    "/system/product/priv-app/GoogleDialer", "/system/product/priv-app/PrebuiltBugle",
    "/system/product/priv-app/WellbeingPrebuilt", "/system/product/priv-app/AndroidAutoStubPrebuilt",
    "/system/product/priv-app/ImsServiceEntitlement",
    "/system/app/BasicDreams", "/system/app/EasterEgg",
    "/system/priv-app/DeviceAsWebcam", "/system/priv-app/MusicFX",
    "/system/system_ext/priv-app/EmergencyInfo", "/system/system_ext/priv-app/GoogleFeedback",
]
# No-Google build (LineageOS 24) only: LineageOS's own apps that the Google build's list above leaves out because Google
# ships them under other names (2026-11-15: "Remove the camera icon and see what other camera and other non
# essentials need to be removed like we did with the others"). Same policy: a Wi-Fi-only reader with no camera keeps
# the core apps, the Booked apps, a browser (Jelly, in place of Chrome), Files, Calculator and the system apps.
LINEAGE_REMOVE_DIRS = [
    "/system/product/app/Aperture", "/system/product/app/ApertureLensLauncher",   # camera (the Go 7 has none)
    "/system/app/CameraExtensionsProxy",
    "/system/product/app/Glimpse", "/system/product/app/Canvas",                 # gallery, photo editor (Photos)
    "/system/product/app/Twelve", "/system/system_ext/priv-app/AudioFX",          # music, sound effects (YouTube Music, MusicFX)
    "/system/product/app/Recorder",                                              # voice recorder
    "/system/product/app/Etar",                                                  # calendar (Calendar)
    "/system/product/app/Camelot",                                               # PDF viewer: BookedReader opens PDFs
    "/system/product/app/Backgrounds",                                           # wallpapers: ours is E-Ink Settings' BooxWallpaper
    "/system/product/app/LatinIME",                                              # AOSP keyboard, drew nothing here; BookedKeyboard
    "/system/product/app/ExactCalculator",                                       # AOSP calculator: BookedCalculator replaces it (2026-11-15)
    "/system/app/Stk",                                                           # SIM Toolkit: the Go 7 has no SIM or modem (2026-11-15)
    # 2026-12-27, the OS review of 1.1.12 (reports/os-review-2026-12-27, the owner approved each)
    "/system/system_ext/priv-app/Seedvault", "/system/system_ext/app/LocalContactsBackup",   # the backup app; its setup page was already gone
    "/system/system_ext/priv-app/ThemePicker",                                   # Wallpaper & style: E-Ink Settings > Pictures (WallpaperActivity) answers
    "/system/priv-app/ONS", "/system/app/CarrierDefaultApp", "/system/app/SimAppDialog",      # SIM only
    "/system/priv-app/CellBroadcastLegacyApp", "/system/priv-app/CallLogBackup",
    "/system/product/etc/ambient",                                               # 54 MB song database of the Pixel's Now Playing: nothing reads it
    "/system/system_ext/usr/share/vim", "/system/system_ext/etc/nano", "/system/product/etc/ssh",
]
# Single files, same rule: one missing from the base stops the build. LargeScreenConfigOverlay stays (its letterbox rules);
# its users and switcher are overruled (SYSTEM_PROPS fw.*). bash and sqlite3 stay.
LINEAGE_REMOVE_FILES = [
    "/system/system_ext/etc/default-permissions/default-permissions_com.stevesoltys.seedvault.xml",
    "/system/system_ext/etc/default-permissions/default-permissions_org.calyxos.backup.contacts.xml",
    "/system/system_ext/etc/permissions/permissions_com.stevesoltys.seedvault.xml",
    "/system/system_ext/etc/sysconfig/allowlist_com.stevesoltys.seedvault.xml",
    "/system/system_ext/etc/permissions/android.software.theme_picker.xml",
    "/system/product/overlay/Launcher3Overlay.apk",              # its one value sent "Wallpaper" to the removed app
    # the Pixel Tablet's hub mode, face unlock text, a Pixel label, and defaults that point at the removed camera and gallery
    "/system/product/overlay/GlanceableHubConfigOverlay.apk", "/system/product/overlay/GlanceableHubSettingsConfigOverlay.apk",
    "/system/product/overlay/GlanceableHubSettingsConfigOverlay2022.apk", "/system/product/overlay/GlanceableHubSysuiConfigOverlay.apk",
    "/system/product/overlay/GazeOverlay.apk", "/system/product/overlay/SettingsOverlayGTU8P.apk",
    "/system/product/overlay/ApertureFrameworksBaseOverlay.apk", "/system/product/overlay/GlimpseFrameworksBaseOverlay.apk",
    "/system/product/etc/firmware/music_detector.descriptor", "/system/product/etc/firmware/music_detector.sound_model",
    "/system/product/etc/firmware/music_detector.sound_model_2", "/system/product/etc/firmware/music_detector.sound_model_tflite",
    # typing tools for a shell over USB
    "/system/product/bin/scp", "/system/product/bin/sftp", "/system/product/bin/ssh", "/system/product/bin/ssh-keygen",
    "/system/product/bin/sshd", "/system/product/bin/start-ssh", "/system/product/etc/init/init.openssh.rc",
    "/system/system_ext/bin/vim", "/system/system_ext/etc/vimrc", "/system/system_ext/bin/nano",
    "/system/system_ext/bin/htop", "/system/system_ext/bin/rsync",
]
# The 2026-09-27 app trim ("the core apps, the booked apps, chrome, and system apps"): these 21 apps go only
# with --trim. Never flashed with them gone, so the M3 baseline image keeps them, exactly as the running device has them
# (2026-11-11, option A); the trim belongs to the QPR2 rebase, where the Pixel allowlist decides and it is tested.
TRIM_0927 = [
    "/system/app/Stk",
    "/system/app/SimAppDialog",
    "/system/app/CarrierDefaultApp",
    "/system/system_ext/priv-app/CarrierConfig",
    "/system/priv-app/ONS",
    "/system/priv-app/CellBroadcastLegacyApp",
    "/system/priv-app/MmsService",
    "/system/app/GooglePrintRecommendationService",
    "/system/priv-app/BuiltInPrintService",
    "/system/app/CameraExtensionsProxy",
    "/system/app/BluetoothMidiService",
    "/system/system_ext/priv-app/ThemePicker",
    "/system/system_ext/priv-app/AvatarPickerGoogle",
    "/system/app/Traceur",
    "/system/priv-app/DeviceDiagnostics",
    "/system/priv-app/EyeDropper",
    "/system/priv-app/PrivateSpace",
    "/system/priv-app/ManagedProvisioning",
    "/system/priv-app/DynamicSystemInstallationService",
    "/system/app/PartnerBookmarksProvider",
    "/system/product/app/DeskClock",                   # the AOSP clock; BookedClock replaces it
]
# --version NAME --build N: what /system/etc/bookedos/version.json declares. The default build (the build day + "00")
# can be lower than what the unit already runs (2026-11-11: 17.0.11 = 2026111206), and the updater offers only newer
# builds, so a candidate meant for the unit names its own.
def _take(flag):
    if flag in sys.argv:
        i = sys.argv.index(flag)
        v = sys.argv[i + 1]
        del sys.argv[i:i + 2]
        return v
    return None
_VERSION_ARG, _BUILD_ARG = _take("--version"), _take("--build")
# --root-key-pub PEM --keys-json FILE (image 1.0.1, updater 1.4.0, docs/specs/UPDATES.md "Protocol v2"): the update
# channel's root public key, baked as /system/etc/bookedos/keys/root-1.pem, and the first key list (the root-signed
# envelope keys-init writes), baked as /system/etc/bookedos/keys.json. A LineageOS --release build needs both and
# refuses test keys; a development build without them takes no update.
_ROOT_KEY_ARG, _KEYS_JSON_ARG = _take("--root-key-pub"), _take("--keys-json")
# --release (BookedOS 1.0.0, 2026-11-18, docs/RELEASE-1.0.0.md): an image for other people's devices. No adb key of
# ours is trusted (every computer is approved on the device's own screen, as on any Android), the USB gadget is adb
# without Qualcomm's diag port, and the seeded display settings leave rooted debugging off (adb_root=0; E-Ink Settings
# can still turn it on). Without --release the image is the development build: this repo's adb key trusted, diag,adb,
# rooted debugging on.
RELEASE = "--release" in sys.argv
if RELEASE:
    sys.argv.remove("--release")
# --no-update-keys (with --release): every release switch, but no update channel key baked, so the image takes no update
# until a keyed release replaces it (the owner's own test of the installer and restore before the production keys exist,
# 2026-11-29). Never for an image handed to anyone else.
NO_UPDATE_KEYS = "--no-update-keys" in sys.argv
if NO_UPDATE_KEYS:
    sys.argv.remove("--no-update-keys")
if "--trim" in sys.argv:
    sys.argv.remove("--trim")
    REMOVE_DIRS += TRIM_0927
TELEPHONY_XMLS = ["/system/etc/permissions/android.hardware.telephony.gsm.xml",
                  "/system/etc/permissions/android.hardware.telephony.ims.xml"]   # absent on this image; removed if present

# epdbridge runs in the su domain. It is permissive, so nothing below changes what it can do; these rules
# stop the audit record every one of its routine operations produced (about 15 per second live, 128 per
# second at boot on 2026-09-14: enough to rotate the bridge's own kernel-log lines out within 30 minutes).
# Labels read from the reader: /dev/ebc ebc_device, /dev/dri/card0 graphics_device, the panel status node
# sysfs, the backlight vendor_sysfs_graphics, its stdio kmsg_device, the app's files privapp_data_file.
BRIDGE_QUIET_RULES = [
    "(allow su kmsg_device (chr_file (open write append getattr ioctl)))",
    "(allow su ebc_device (chr_file (open read write ioctl getattr)))",
    "(allow su graphics_device (chr_file (open read write ioctl getattr map)))",
    "(allow su graphics_device (dir (search)))",
    "(allow su sysfs (dir (search read open getattr)))",
    "(allow su sysfs (file (open read write getattr)))",
    "(allow su vendor_sysfs_graphics (dir (search read open getattr)))",
    "(allow su vendor_sysfs_graphics (file (open read write getattr)))",
    "(allow su privapp_data_file (dir (search read open getattr write add_name remove_name)))",
    "(allow su privapp_data_file (file (open read write getattr create unlink setattr append)))",
    "(allow su shell_data_file (dir (search read open getattr write add_name remove_name)))",
    "(allow su shell_data_file (file (open read write getattr create unlink setattr)))",
    "(allow su system_data_file (dir (search read open getattr write add_name remove_name)))",
    "(allow su system_data_file (file (open read write getattr create unlink setattr)))",
    "(allow su domain (dir (search getattr read open)))",          # pidof/ps walk every /proc/<pid>
    "(allow su domain (file (read open getattr)))",
    "(allow su domain (binder (call transfer)))",
    "(allow su self (capability (dac_override dac_read_search sys_ptrace sys_admin)))",
    "(allow su kernel (dir (search)))",
]
SU_RULES = ["(typepermissive su)",
            "(allow init su (process (transition siginh rlimitinh)))",   # init starts epdbridge/bootdump with seclabel u:r:su:s0
            "(allow adbd su (process (dyntransition)))",
    # Rooted debugging: cmd/dumpsys/settings/screencap hand the caller's stdio fds to system_server and
    # SurfaceFlinger over binder; those processes are enforcing and were denied `use` of fds owned by the
    # permissive su domain ("Failure calling service settings: Failed transaction", api35c boot 2026-09-13).
    # TrebleDroid's policy grants the same three to its su domain, which is why this worked on LineageOS.
    "(allow domain su (fd (use)))",
    "(allow domain su (fifo_file (read write getattr ioctl)))",
    # cmd/pm/am/wm/input/settings hand system_server the caller's stdin/stdout/stderr, which for an adb
    # shell are unix_stream_sockets owned by adbd in the su domain. Passing an fd over binder makes the
    # kernel check the RECEIVER against the underlying object too (selinux_binder_transfer_file), so
    # system_server needed read/write on a su-labelled socket: "avc: denied { read write } for comm=cmd
    # path=socket:[131584] scontext=system_server tcontext=su tclass=unix_stream_socket permissive=0"
    # (api35e boot, 2026-09-13). dumpsys was never affected because it passes a pipe, not the socket.
    "(allow domain su (unix_stream_socket (read write getattr getopt setopt connectto)))",
    # App domains carry MLS categories (priv_app_36 is s0:c512,c768) and su is plain s0, so the MLS
    # constraint rejected app->su access even where type enforcement allowed it. AOSP's own su.te
    # declares su mlstrustedsubject for exactly this reason.
    "(typeattributeset mlstrustedsubject (su))",
    # cmd/pm/am/wm/input also need system_server to call BACK into the caller over binder
    # (ICommandCallback/ResultReceiver). system_server is enforcing, so that reverse call was denied:
    # "avc: denied { call } scontext=system_server tcontext=su tclass=binder permissive=0" (api35d boot,
    # 2026-09-13). dumpsys worked throughout because it only writes to the fd it is handed, while every
    # cmd-based tool failed with "Failed transaction (2147483646)". This is binder_call(domain, su).
    "(allow domain su (binder (call transfer)))",
    # init execs epdbridge/bootdump with seclabel u:r:su:s0, and the kernel runs a domain transition
    # AT_SECURE unless noatsecure is granted (denied on the same boot, enforcing).
    "(allow init su (process (noatsecure)))",
]                # `adb root` re-labels adbd to su, as on userdebug builds
# The BPF loader and netd run under the network shim (step A). init transitions them into their
# own SELinux domains, which the kernel runs AT_SECURE unless the policy grants noatsecure; AT_SECURE
# makes the linker drop LD_PRELOAD, so the shim would never load (the stock policy only dontaudits
# this, it does not allow it). These two rules let the preload through, as on any development build.
NET_POLICY_RULES = ["(allow init bpfloader (process (noatsecure)))",
                    "(allow init netd (process (noatsecure)))"]

SYSTEM_PROPS = """
# BOOX.os (scripts/gsi/patch-aosp17.py): user build made usable on a rooted reader
# USB debugging asks before it trusts a computer (2026-11-18: the assembled image had no ro.adb.secure, and adbd treats
# a missing value as 0: any computer got a shell without the device asking; found on the first 1.0.0 start)
ro.adb.secure=1
persist.sys.usb.config=adb
# USB from init alone: the vendor's init.qcom.usb.rc copies this into persist.sys.usb.config and
# sets sys.usb.config from it at `on boot`, which starts adbd and binds the gadget seconds after
# late-init, whether or not the framework ever comes up (the vendor script only sets it on
# non-user builds; booxboot.sh keeps a runtime fallback)
persist.vendor.usb.config=diag,adb
debug.sf.no_vsyncs_on_screen_off=false
ro.sys.sdcardfs=0
persist.sys.strictmode.disable=true
persist.wm.enable_remote_keyguard_animation=0
ro.lmk.critical_upgrade=false
ro.lmk.kill_heaviest_task=true
# Two TrebleDroid defaults the working LineageOS build carried (2026-09-13 parity sweep):
# fdsan stays non-fatal for this Android 11 vendor's native blobs (bionic defaults to abort on a
# double-close), and vold/FuseDaemon takes the legacy FUSE path outright on this 4.19 kernel, which
# has no /sys/fs/fuse/features/fuse_bpf (phh-on-boot.sh sets the same when the node is absent).
debug.fdsan=warn_once
persist.sys.fuse.bpf.override=false
"""
if RELEASE:
    SYSTEM_PROPS = SYSTEM_PROPS.replace("persist.vendor.usb.config=diag,adb\n", "persist.vendor.usb.config=adb\nro.booxos.diag=0\n")
# No-Google build only (2026-12-27, the OS review; each checked in the image after the build)
LINEAGE_PROPS = """# one person's device: no user switcher, no second users (win over the base's LargeScreenConfigOverlay)
fw.max_users=1
fw.show_multiuserui=0
"""
# In the product file: the vendor's own values (true and 1M) are read after /system's and before /product's
LINEAGE_PRODUCT_PROPS = """# developer logging: the kernel's log is not copied into the system log, and each log buffer holds 256 KB
ro.logd.kernel=false
ro.logd.size=256K
"""
USB_VENDOR_LINE = "persist.vendor.usb.config=adb" if RELEASE else "persist.vendor.usb.config=diag,adb"

PRODUCT_PROPS = """
# BOOX.os (scripts/gsi/patch-aosp17.py): loaded after /vendor/build.prop, so these win over
# the Android 11 vendor's values (phh's boot script used to force them at runtime)
ro.control_privapp_permissions=log
ro.surface_flinger.use_color_management=false
"""

# Device-node labels Android 11's platform file_contexts carried and Android 17's does not (the only
# two whose types still exist; the other two dropped entries are sockets of daemons that are gone).
# Without the first one /dev/ion is labelled plain "device": keymaster and gatekeeper cannot open it
# ("Cannot open ION device"), crash-loop, init waits for keymaster at late-fs forever, and the reader
# never reaches post-fs-data (no zygote, no USB, blank screen). Read off the flash-2 boot record.
DEV_CONTEXTS = ["/dev/ion\t\tu:object_r:ion_device:s0",
                "/dev/ppp\t\tu:object_r:ppp_device:s0"]

NETBPFLOAD_HEADER = "# 2024 2 35 0 0 # BOOX.os: Android 15 level for the network BPF gate (real platform 37.0; see tools/fakeuname)"
BPFLOADER_BOOX_SERVICE = """service bpfloader_boox /apex/com.android.tethering/bin/netbpfload
    disabled
    capabilities CHOWN SYS_ADMIN NET_ADMIN SYSLOG
    group root graphics network_stack net_admin net_bw_acct net_bw_stats net_raw system
    user root
    file /dev/kmsg w
    rlimit memlock 1073741824 1073741824
    setenv LD_PRELOAD /system/lib64/libfakeuname.so
    oneshot
    updatable

"""

BPFMAPMK_BOOX_SERVICE = """service bpfmapmk_boox /system/bin/bpfmapmk boox-netd-maps
    disabled
    capabilities CHOWN SYS_ADMIN NET_ADMIN SYSLOG
    group root net_bw_acct net_bw_stats
    user root
    file /dev/kmsg w
    oneshot

"""

BOOTDUMP_RC = """service bootdump /system/bin/bootdump.sh
    user root
    group root
    seclabel u:r:su:s0
    disabled
    oneshot

on late-fs
    start bootdump
"""
BOOTDUMP_SH = open(f"{BASE}/tools/epdbridge/bootdump.sh").read()   # boot-state dumps and the USB rescue (tapered 2026-10-09, see the file)
OK, BAD, INFO = "  [ok]  ", "  [!!]  ", "  ..    "


def sh(cmd, ok_codes=(0,)):
    r = subprocess.run(cmd, capture_output=True, text=True)
    if r.returncode not in ok_codes:
        sys.exit(BAD + f"{' '.join(cmd)} -> exit {r.returncode}\n{(r.stdout + r.stderr)[-2000:]}")
    return r


def debugfs(img, script, write=False):
    with tempfile.NamedTemporaryFile("w", suffix=".cmd", delete=False) as f:
        f.write(script + "\n"); path = f.name
    r = subprocess.run([DEBUGFS] + (["-w"] if write else []) + ["-f", path, img], capture_output=True, text=True)
    os.unlink(path)
    return "\n".join(l for l in (r.stdout + r.stderr).splitlines()
                     if not l.startswith("debugfs 1.") and not l.startswith("debugfs: "))


def exists(img, path):
    return "Inode:" in debugfs(img, f"stat {path}")


def label_of(img, path):
    out = debugfs(img, f"ea_list {path}")
    for l in out.splitlines():
        if "security.selinux" in l and "u:object_r:" in l:
            return l.split('"')[1].rstrip("\x00").replace("\\000", "")
    return None


def rm_tree_cmds(img, path):
    """debugfs commands that delete a directory tree (debugfs has no recursive rm)."""
    out = []
    if not exists(img, path):
        return out
    for line in debugfs(img, f"ls -l {path}").splitlines():
        parts = line.split()
        if len(parts) < 9:
            continue
        name = parts[-1]
        if name in (".", ".."):
            continue
        child = f"{path}/{name}"
        if parts[1].startswith("4"):
            out += rm_tree_cmds(img, child)
        else:
            out.append(f"rm {child}")
    out.append(f"rmdir {path}")
    return out


def mkdir_p(img, cmds, path, made, label="u:object_r:system_file:s0"):
    """guard every component: debugfs mkdir on an existing name still allocates a stray inode.
    A directory debugfs creates carries no security.selinux xattr, so it comes up as u:object_r:unlabeled:s0
    and every app domain is denied `search` on it. That is what crashed the E-Ink Settings app on every
    boot through api35e: priv_app_36 denied search on /system/priv-app/EpdSettings, so the app could not
    read its own apk, Resources came back null and ActivityThread died with an NPE in
    updateLocaleListFromAppContext. Label each directory as it is created."""
    cur = ""
    for part in path.strip("/").split("/"):
        cur += "/" + part
        if cur in made or exists(img, cur):
            continue
        cmds += [f"mkdir {cur}",
                 f"set_inode_field {cur} mode 040755", f"set_inode_field {cur} uid 0", f"set_inode_field {cur} gid 0",
                 f"ea_set {cur} security.selinux {label}"]
        made.add(cur)


def put(img, cmds, local, dest, mode, label=None, made=None):
    """(re)place a file, keeping the SELinux label of the file it replaces unless one is given"""
    if not os.path.exists(local):
        sys.exit(BAD + f"missing local file {local}")
    if made is not None:
        mkdir_p(img, cmds, os.path.dirname(dest), made)
    label = label or label_of(img, dest) or "u:object_r:system_file:s0"
    cmds += [f"rm {dest}", f"write {local} {dest}",
             f"set_inode_field {dest} mode {mode}", f"set_inode_field {dest} uid 0", f"set_inode_field {dest} gid 0",
             f"ea_set {dest} security.selinux {label}"]
    return label


# The launcher and SystemUI patches, per base. The June CP2A GSI carries AOSP Launcher3QuickStep and SystemUI: the
# device's own patched files are baked whole (milestone 4 gate). The CP4A Pixel image (Option A, 2026-11-11) carries
# NexusLauncherRelease and SystemUITitan instead: the same patch tools run on them inside the build (they locate every
# site by class and method, read dex 041 containers, and refuse unknown shapes). Rotation follows the sensor, the
# drawer opens in one step with no stretch, the battery is monochrome with white digits, notification cards on the
# lock screen are opaque. The keyguard scrim patches do not apply to QPR2 (no such field): check the lock screen on
# the glass. The launcher's .prof is removed with the patch, since its recorded dex checksums no longer match.
LINEAGE_MARK = "/system/system_ext/priv-app/LineageParts/LineageParts.apk"
NO_GOOGLE_MARK = "/system/etc/booxos/no-google"
LINEAGE_TETHER_PATH = "/system/apex/com.android.tethering.capex"
LINEAGE_VIRT_PATH = "/system/apex/com.android.virt.apex"
TETHER_CAPEX_LINEAGE = f"{BASE}/downloads/gsi/lineage-m3/modules/com.android.tethering.capex"   # tools/gsi/build-tethering.py
# 2026-12-27: rebuilt with its leftover service silenced (build-virt.py step 5); was modules/com.android.virt.apex, 2cd9cb304f97
VIRT_APEX_LINEAGE = f"{BASE}/downloads/gsi/lineage-m3/modules-20261227/com.android.virt.apex"            # tools/gsi/build-virt.py   # booxboot.sh then leaves the boot state as it is (no Play spoof)
# 2026-11-14 ("replace ML Kit with open source"): the no-Google build's BookedNotes reads handwriting with
# PP-OCRv6 medium (Apache-2.0) on ONNX Runtime (MIT), no ML Kit, no libdigitalink.so, nothing downloaded. Same source as
# CP4A_INPUT_PINS' 459d75fd plus the new recogniser; same signing key. The Google builds keep the ML Kit pin.
# 2026-11-18: typed words visible on dark notes, Draw with finger (was bookednotes-2026-11-14-open.apk, 018d3a7db8d6)
# 0.1.1 (2026-11-19): named Notes, About (was bookednotes-2026-11-18-open.apk, 3a0ea7743654)
# 0.1.2 (2026-11-19): package com.bookedos.inknotes after the rename (0.1.1 was c269b95e3d43)
# 0.1.3 (2026-12-27): ONNX Runtime's usage reporting out, no network permission (0.1.2 was e4ecfb24c52b)
# 0.1.4 (2026-12-28): one redraw an erase event, All pages as PNG, preview pictures whole (0.1.3 was 8d68a2b2e791)
NOTES_APK_LINEAGE = f"{BASE}/apps/inknotes/dist/bookednotes-0.1.4-open.apk"
NOTES_LINEAGE_PIN = "6ccf10dbc184"
# No-Google build, 2026-11-15 (docs/specs/BOOKED-APPS-PLAN.md): BookedClock 1.1.0 (the new layout, Dark theme, R2 timer
# and stopwatch state) and the two new apps, BookedCalculator (com.bookedos.calculator) and BookedFiles
# (com.bookedos.files), each checked on the Go 7 before pinning. The Google builds keep their own clock pin.
# 1.2.0 (2026-11-18, the owner's notes): world clock search over 34,246 cities (GeoNames cities15000, CC BY 4.0) with state
# and country, the stopwatch reading as large as its display, the alarm's Name an outlined field; was 8b5236fddbe0
# (1.1.0). Built and screen-tested on the Mac; the device check waits for the Go 7 to be connected.
# 1.2.1 (2026-11-19): About (was 1.2.0, 035352ca6fd9)
# 1.2.2 (2026-11-19): package com.bookedos.clock after the rename (1.2.1 was 5e1a47a720f1)
LINEAGE_CLOCK_APK = f"{BASE}/apps/clock/dist/bookedclock-1.2.3.apk"   # 1.2.3 (2026-12-02): the first page button after a touch pages the list and answers a ring (was 1.2.2 4068307c117a)
LINEAGE_CLOCK_PIN = "fbdb27722a7a"
LINEAGE_NEW_APPS = [# 1.1.0 (2026-11-18, the owner's notes): no tape; a large answer with Copy; Currency with both amounts editable, no
                    # fee, manual rate or tape, "European Central Bank" in words; Units with search, two editable rows and
                    # the slim page bar. Was 52c8adeacd4f (1.0.0). 1.1.1 (same day, the owner's picture of a web search's
                    # converter): "1 US Dollar equals / 0.91 Euro" with a round Swap, amount and currency boxes, and an
                    # ink chart (5D 1M 3M from the 90-day rates file every update fetches; 1Y 5Y Max from the full
                    # history, fetched on that tap). Checked on the Go 7 with real rates (1M and 1Y).
                    # 1.1.2 (same day): touch or drag on the chart for a day: its rate and date in a box above, a ring on the line;
                    # Copy is an icon (two pages, the owner's picture) right of the answer; the currency list searches as you type; Units as in his picture: From and To boxes, Swap units, Clear and a number pad; its unit list searches every kind.
                    # 2026-11-19, every app below: an About section (calculator 1.1.3 was c0e0f52f78de, files 0.1.1 was b39d3f1c4f4e,
                    # blocker 1.0.4 was e2872374b2c1, weather 1.0.3 was 345b2f0c5ac9)
                    (f"{BASE}/apps/calculator/dist/bookedcalculator-1.1.3.apk", "BookedCalculator", "4c042432117b"),
                    # 2026-12-02: Feeds (com.bookedos.feeds), an RSS reader made for e-ink after Unread's free and premium
                    # features (the Feeds design): paged lists and articles laid out by Reader's
                    # engine, webpage text, the daily Edition, Save to Feeds, widgets, read-later, Feedbin / Reader API /
                    # Miniflux / NewsBlur sync. Checked on the Go 7 with real feeds (discovery, refresh, webpage text, paging).
                    # 0.1.1 (same day): widgets that say what they count (2x1 Unread count), real previews, a widget opens its list; the
                    # first page key after a touch turns the page; site sign-in refetches paywalled text; checked on the Go 7 against
                    # real FreshRSS and Miniflux servers (both directions), the Edition alarm, Save/Subscribe shares. Was cf51b2d718db.
                    (f"{BASE}/apps/feeds/dist/bookedfeeds-0.1.2.apk", "BookedFeeds", "46306f4e67db"),
                    # files 0.1.2 (2026-11-19): opens books in com.bookedos.reader after the package rename (was c83d4801db2a)
                    (f"{BASE}/apps/files/dist/bookedfiles-0.1.4.apk", "BookedFiles", "28a849715c28"),   # 0.1.4 (2026-12-04): APKs open in the system installer. 0.1.3 (2026-12-02): the first page key after a touch turns the list page (was 0.1.2 e68c8fbfcaa8)
                    # 2026-11-17 (his ESP32 ad blocker's app, on this device only, no router, no fingerprint):
                    # Blocker (com.bookedos.adblock; named Blocker the same day: it blocks more than ads), an on-device DNS filter (VpnService, DNS only); off until the
                    # person turns it on (Android's own VPN OK), lists downloaded from their publishers on this device.
                    (f"{BASE}/apps/adblock/dist/bookedblocker-1.0.4.apk", "BookedBlocker", "3604eee1be1c"),
                    # 2026-11-18 (an e-ink weather app; design agreed 2026-11-17):
                    # BookedWeather (com.bookedos.weather): Now, Hours, Days, Places, five widgets; Open-Meteo forecast and
                    # search, National Weather Service alerts, ipapi.co only on Find my town. Checked on the Go 7 with a
                    # live ZIP search and forecast.
                    # 1.0.1 (same day): Find my town acts on the tap and says how the town was found; Add a place in the place switcher; ZIP+4; towns round a ZIP; an ink map to tap a town or pin a spot (was 9bbae8778b7b)
                    (f"{BASE}/apps/weather/dist/bookedweather-1.1.9.apk", "BookedWeather", "fd7b07fefa2f")]   # 1.1.9 (2026-12-28): a full storage no longer closes it, a failed map tile is tried again; b102660cf416: 1.1.8 (2026-12-27): widgets refresh on Wi-Fi only; 1.1.7 1c2047bd40a6: 1.1.7 (2026-12-02): no whole-screen Regal pass after each data refresh; 1.1.6 f68d7be142c3 (2026-12-02): the first page key after a touch turns the page; 1.1.5 9d1c143d32e9 (2026-12-02): tab bar plain paper (booked-ui); 1.1.4 39f342f24ca3: the map draws once per zoom or pan, when its tiles are in; 1.1.3 263d7aba3043: picker previews drawn from the real widgets; 1.1.2 51754d6a6be8: widget corners no longer clipped by the launcher; 1.1.1 748462c1a856: the 1.1.0 redesign (five widgets) plus a server's other addresses when the usual one does not answer; was 1.0.3 728561e341d1
# 2026-12-27: libonnxruntime.so (36 MB) was in the image twice, in the APK and beside it. The APK's copy is enough: stored,
# page aligned, and the app's library path ends in its own APK (as WebView's does). The small JNI library stays beside the
# APK: a system app without a lib/arm64 folder is given no ABI, and then nothing in the APK is found either.
NOTES_LIBS_LINEAGE = ("libonnxruntime4j_jni.so",)
NOTES_LIB_IN_APK = "libonnxruntime.so"
# No-Google build, 2026-11-16 (microG or GApps easier to install):
# App stores & microG (com.bookedos.appsetup), Settings > Apps. A priv-app (INSTALL_PACKAGES, DELETE_PACKAGES) that
# downloads microG, Aurora Store and F-Droid from their publishers on the person's tap, checks each against its pinned
# signing key and installs it. Nothing of theirs is in the image. Checked on the Go 7 the same day (install, resume
# after a restart, microG Self-Check, remove).
# 1.0.1 (same day): build review fixes: claims only
# what it introduced, reconciles a crash before recording, clears a finished run, durable journal, F-Droid floors
# only after the APK check, abandons failed sessions, a foreground service while it runs; 1.0.0 was 2b8a7f0f2567
# 1.0.2: re-review fixes; 1.0.1 was f46e648fea38
# 1.0.3: four-part downloads, Wi-Fi high-performance and wake locks while it runs, progress as a percentage; 1.0.2 was d36962ee3508
# 1.1.0 (2026-11-29): no Google or Play wording, the third-party risk line, and a step of first-time setup (SetupStepActivity
# answers org.lineageos.settings.device.SUW_SETTINGS, the setup's device_specific page): install or skip; 1.0.3 was 1e4876ec0e57
LINEAGE_APPSETUP_APK = f"{BASE}/apps/appsetup/dist/bookedappsetup-1.1.0.apk"
LINEAGE_APPSETUP_PIN = "d9d723df2e24"
LINEAGE_APPSETUP_XML = f"{BASE}/apps/appsetup/system/privapp-permissions-bookedappsetup.xml"
# 2026-11-17 ("give Jelly's toolbar our styling"): the browser's address bar and menu in the Booked look (outlined
# address box, ink rule under the bar, outlined menu panels on the bar's black). Made by tools/jelly/style_jelly.py from the
# base image's own Jelly (LINEAGE_JELLY_BASE): only res/layout/url_bar_layout.xml and menu_dialog.xml differ, signed with
# our key (Android keeps the app's data: "System package org.lineageos.jelly signature changed; retaining data").
# Checked on the Go 7: address bar, menu, find in page. A new LineageOS base with another Jelly stops the build here.
# 2026-11-18 ("Too much page around address bar"): the bar 52 dp (was Material's 64), the box 5 dp from its top
# and foot and 8 dp from the left; was 7e2e0f470f34. Device check waits for the Go 7.
LINEAGE_JELLY_APK = f"{BASE}/downloads/gsi/lineage-inputs/Jelly.apk"
LINEAGE_JELLY_PIN = "7382843050cd"
LINEAGE_JELLY_BASE = "7bc7b0e14bcf"
LINEAGE_JELLY_PATH = "/system/product/app/Jelly/Jelly.apk"
AOSP_LAUNCHER = "/system/system_ext/priv-app/Launcher3QuickStep/Launcher3QuickStep.apk"
AOSP_SYSTEMUI = "/system/system_ext/priv-app/SystemUI/SystemUI.apk"
PIXEL_LAUNCHER = "/system/system_ext/priv-app/NexusLauncherRelease/NexusLauncherRelease.apk"
PIXEL_SYSTEMUI = "/system/system_ext/priv-app/SystemUITitan/SystemUITitan.apk"
PIXEL_SETTINGS = "/system/system_ext/priv-app/SettingsGoogle/SettingsGoogle.apk"
CP4A_PIXEL_WHOLE = {PIXEL_LAUNCHER: "NexusLauncherRelease.apk", PIXEL_SYSTEMUI: "SystemUITitan.apk",
                    PIXEL_SETTINGS: "SettingsGoogle.apk"}   # baked whole from CP4A_INPUTS when present
LAUNCHER_TOOLS = ("patch-launcher-rotation.py", "patch-launcher-drawer.py")
# LineageOS's Trebuchet only: a dragged icon is drawn as a 2 dp outline box, not its picture, which trailed on the glass
# (2026-11-25, tools/patch-launcher-dragbox.py)
LAUNCHER_LINEAGE_TOOLS = LAUNCHER_TOOLS + ("patch-launcher-dragbox.py", "patch-launcher-widgetsheet.py", "patch-launcher-noshadow.py")   # widgetsheet 2026-12-02: the Widgets sheet's bar outlined, no shadow; search box outlined
SYSTEMUI_TOOLS = ("patch-systemui-battery.py",)
# LineageOS's SystemUI only: the lock screen status bar in the theme's ink, re-tinted at every Dark theme switch
# (2026-11-20; needs the booxos-lineage-systemui overlay's material_dynamic_primary90)
# 2026-12-02: no "Viewing full screen" notice over BookedOS and preinstalled apps; apps the person installs still get it
# (tools/patch-systemui-immersive.py; build its helper first: sh tools/systemui-immersivefix/build.sh)
SYSTEMUI_LINEAGE_TOOLS = SYSTEMUI_TOOLS + ("patch-systemui-keyguardbar.py", "patch-systemui-immersive.py", "patch-systemui-headsup.py")


def run_patch_tools(local, tools, check=False):
    """run tools/<tool> on local in order; returns the joined output, exits the build on a refusal"""
    out = []
    for t in tools:
        r = subprocess.run([sys.executable, "-I", f"{BASE}/tools/{t}", local] + (["--check"] if check else []),
                           capture_output=True, text=True)
        out.append((r.stdout + r.stderr).strip())
        if r.returncode != 0:
            sys.exit(BAD + f"{t} on {os.path.basename(local)}: " + (out[-1].splitlines() or ["failed"])[-1])
    return "\n".join(out)


def patch_platform_ui(img, cmds, work, in_place=False):
    """bake (CP2A) or patch in place (CP4A; LineageOS with in_place: its own open-source Trebuchet and SystemUI, never
    June's Google-built files) the launcher and SystemUI; returns the image paths it wrote"""
    done = []
    for aosp, whole, pixel, tools, what in ((AOSP_LAUNCHER, LAUNCHER_PATCHED, PIXEL_LAUNCHER, LAUNCHER_TOOLS, "launcher"),
                                            (AOSP_SYSTEMUI, SYSTEMUI_PATCHED, PIXEL_SYSTEMUI, SYSTEMUI_TOOLS, "SystemUI")):
        if in_place and exists(img, aosp):
            local = f"{work}/{os.path.basename(aosp)}"
            debugfs(img, f"dump {aosp} {local}")
            log = run_patch_tools(local, SYSTEMUI_LINEAGE_TOOLS if tools is SYSTEMUI_TOOLS else LAUNCHER_LINEAGE_TOOLS)
            put(img, cmds, local, aosp, "0100644", "u:object_r:system_file:s0")
            if exists(img, aosp + ".prof"):
                cmds.append(f"rm {aosp}.prof")
            n = sum(1 for l in log.splitlines() if " -> " in l or "glyph = " in l)
            print(OK + f"{what}: LineageOS's {os.path.basename(aosp)} patched in place ({n} sites)")
            done.append(aosp)
        elif exists(img, aosp):
            put(img, cmds, whole, aosp, "0100644", "u:object_r:system_file:s0")
            print(OK + f"{what}: the device's patched {os.path.basename(aosp)} baked whole")
            done.append(aosp)
        elif exists(img, pixel) and os.path.exists(f"{CP4A_INPUTS}/{CP4A_PIXEL_WHOLE[pixel]}"):
            put(img, cmds, f"{CP4A_INPUTS}/{CP4A_PIXEL_WHOLE[pixel]}", pixel, "0100644", "u:object_r:system_file:s0")
            if exists(img, pixel + ".prof"):
                cmds.append(f"rm {pixel}.prof")
            print(OK + f"{what}: the device's patched {os.path.basename(pixel)} baked whole (pinned)")
            done.append(pixel)
        elif exists(img, pixel):
            local = f"{work}/{os.path.basename(pixel)}"
            debugfs(img, f"dump {pixel} {local}")
            log = run_patch_tools(local, tools)
            put(img, cmds, local, pixel, "0100644", "u:object_r:system_file:s0")
            if exists(img, pixel + ".prof"):
                cmds.append(f"rm {pixel}.prof")
            n = sum(1 for l in log.splitlines() if " -> " in l or "glyph = " in l)
            print(OK + f"{what}: {os.path.basename(pixel)} patched in place ({n} sites)")
            done.append(pixel)
        else:
            sys.exit(BAD + f"{what}: neither {aosp} nor {pixel} in the image")
    if exists(img, PIXEL_SETTINGS) and os.path.exists(f"{CP4A_INPUTS}/SettingsGoogle.apk"):
        put(img, cmds, f"{CP4A_INPUTS}/SettingsGoogle.apk", PIXEL_SETTINGS, "0100644", "u:object_r:system_file:s0")
        if exists(img, PIXEL_SETTINGS + ".prof"):
            cmds.append(f"rm {PIXEL_SETTINGS}.prof")
        print(OK + "Settings: the device's SettingsGoogle.apk (real patch date) baked whole (pinned)")
        done.append(PIXEL_SETTINGS)
    return done


# services.jar classes.dex offset of HostingRecord's native-service getter (iget-boolean v0, v0,
# mIsNativeService; return v0) per build; the field index differs, so the old bytes differ too.
SJ_PATH, SJ_NEW = "/system/framework/services.jar", "120000000f00"   # const/4 v0, #0 ; nop ; return v0
SERVICES_GETTERS = {0x372aac: ("55007b450f00", "CP2A usesNativeAppZygote"), 0x2dfe38: ("5500fd260f00", "CP4A isNativeService"),
                    0x36baa8: ("55001c450f00", "LineageOS 24.0 CP2A.260605.016 usesNativeAppZygote")}   # dexdump 2026-11-14


def services_getter_offset(jar, patched=False):
    """The offset in SERVICES_GETTERS whose bytes match this services.jar (original or, with patched,
    already patched), or None."""
    import zipfile
    dex = zipfile.ZipFile(jar).read("classes.dex")
    for off, (old, _) in SERVICES_GETTERS.items():
        if dex[off:off + 6].hex() == (SJ_NEW if patched else old):
            return off
    return None


# The aborting constructor of each libmemevents.so build we have read (vaddr -> build). It is the
# second .init_array entry, reads ro.build.type and opens with stp x29, x30, [sp, #-0x60]!.
MEMEVENTS_CTORS = {0x40ec: "CP2A.260605.012 (June 2026 GSI)", 0x4110: "CP4A.261105.040 (Pixel Tablet QPR2)"}
MEMEVENTS_PROLOGUE, ARM64_RET = 0xa9ba7bfd, 0xd65f03c0


def memevents_ctor(data):
    """(vaddr, file offset, build) of the known aborting constructor in this libmemevents.so, found
    through its .init_array, or None. Unknown builds return None so the caller refuses to patch."""
    import struct
    e_shoff = struct.unpack_from("<Q", data, 0x28)[0]
    e_shentsize, e_shnum = struct.unpack_from("<HH", data, 0x3a)
    inits = []
    for i in range(e_shnum):
        sh = e_shoff + i * e_shentsize
        if struct.unpack_from("<I", data, sh + 4)[0] == 14:  # SHT_INIT_ARRAY
            off, size = struct.unpack_from("<QQ", data, sh + 24)
            inits += [struct.unpack_from("<Q", data, off + k)[0] for k in range(0, size, 8)]
    hits = [v for v in inits if v in MEMEVENTS_CTORS]
    if len(hits) != 1:
        return None
    vaddr = hits[0]
    e_phoff = struct.unpack_from("<Q", data, 0x20)[0]
    e_phentsize, e_phnum = struct.unpack_from("<HH", data, 0x36)
    for i in range(e_phnum):
        ph = e_phoff + i * e_phentsize
        if struct.unpack_from("<I", data, ph)[0] != 1:  # PT_LOAD
            continue
        p_offset, p_vaddr = struct.unpack_from("<QQ", data, ph + 8)
        p_filesz = struct.unpack_from("<Q", data, ph + 32)[0]
        if p_vaddr <= vaddr < p_vaddr + p_filesz:
            return vaddr, p_offset + (vaddr - p_vaddr), MEMEVENTS_CTORS[vaddr]
    return None


def patch_memevents_ctor(img, cmds, work):
    """Neutralise the static initializer in /system/lib64/libmemevents.so that aborts on a
    "25Q2+ platform on an old kernel" (it reads ro.build.type + uname + android_get_device_api_level).
    The library is optional (BPF memory-event monitoring; lmkd falls back to PSI) and has a graceful
    not-supported path, and the ctor only fills capability-cache integers, so returning from it early
    degrades cleanly. Both lmkd and system_server crash here otherwise. The constructor is found through
    .init_array against MEMEVENTS_CTORS with a prologue check, so an unread library build fails loudly."""
    import struct
    lib = "/system/lib64/libmemevents.so"
    local = f"{work}/libmemevents.so"
    debugfs(img, f"dump {lib} {local}")
    data = bytearray(open(local, "rb").read())
    found = memevents_ctor(data)
    if found is None:
        sys.exit(BAD + "libmemevents.so: no known aborting ctor in .init_array; refusing to patch an unread build")
    vaddr, off, build = found
    cur = struct.unpack_from("<I", data, off)[0]
    if cur == ARM64_RET:
        print(OK + "libmemevents.so: ctor already neutralised"); return
    if cur != MEMEVENTS_PROLOGUE:
        sys.exit(BAD + f"libmemevents.so: unexpected ctor prologue 0x{cur:08x}; refusing to patch a different build")
    struct.pack_into("<I", data, off, ARM64_RET)
    open(local, "wb").write(data)
    put(img, cmds, local, lib, "0100644", "u:object_r:system_lib_file:s0")
    print(OK + f"libmemevents.so ({build}): aborting ctor at 0x{vaddr:x} (file 0x{off:x}) patched to ret (graceful not-supported)")


# R. The image root as on June (read from the June image 2026-11-12): (path, kind, link target or None, mode, uid, gid, label)
ROOT_LAYOUT = [
    ("/system_ext", "link", "/system/system_ext", 0o120644, 0, 0, "u:object_r:system_file:s0"),
    ("/product", "link", "/system/product", 0o120644, 0, 0, "u:object_r:system_file:s0"),
    ("/dsp", "link", "/vendor/lib/dsp", 0o120644, 0, 0, "u:object_r:rootfs:s0"),
    ("/firmware", "link", "/vendor/firmware_mnt", 0o120644, 0, 0, "u:object_r:firmware_file:s0"),
    ("/persist", "link", "/mnt/vendor/persist", 0o120644, 0, 0, "u:object_r:persist_file:s0"),
    ("/cache", "dir", None, 0o40770, 1000, 2001, "u:object_r:cache_file:s0"),
]


def root_entry(img, path):
    """(kind, target, mode, uid, gid, label) of a root entry as it is in the image, or None."""
    st = debugfs(img, f"stat {path}")
    if "Inode:" not in st:
        return None
    kind = "link" if "Type: symlink" in st else "dir" if "Type: directory" in st else "other"
    target = st.split('Fast link dest: "')[1].split('"')[0] if 'Fast link dest: "' in st else None
    mode = int(st.split("Mode:")[1].split()[0], 8)
    uid = int(st.split("User:")[1].split()[0]); gid = int(st.split("Group:")[1].split()[0])
    full = mode | (0o120000 if kind == "link" else 0o40000 if kind == "dir" else 0)
    return kind, target, full, uid, gid, label_of(img, path)


def fix_root_layout(img, work):
    for path, kind, target, mode, uid, gid, label in ROOT_LAYOUT:
        want = (kind, target, mode, uid, gid, label)
        have = root_entry(img, path)
        if have == want:
            print(OK + f"{path}: already as on June"); continue
        cmds = []
        if have is not None:
            if have[0] == "dir":
                ls = [l for l in debugfs(img, f"ls {path}").split() if l not in (".", "..") and not l.startswith("(")
                      and not l.isdigit()]
                if ls:
                    sys.exit(BAD + f"{path}: a non-empty directory ({ls[:3]}); refusing to replace it")
                cmds.append(f"rmdir {path}")
            else:
                cmds.append(f"rm {path}")
        cmds.append(f"symlink {path} {target}" if kind == "link" else f"mkdir {path}")
        cmds += [f"set_inode_field {path} mode 0{mode:o}", f"set_inode_field {path} uid {uid}",
                 f"set_inode_field {path} gid {gid}"]
        open(f"{work}/rootlabel", "wb").write(label.encode() + b"\0")
        cmds.append(f"ea_set -f {work}/rootlabel {path} security.selinux")
        debugfs(img, "\n".join(cmds), write=True)
        got = root_entry(img, path)
        if got != want:
            sys.exit(BAD + f"{path}: is {got}, wanted {want}")
        print(OK + f"{path}: {'-> ' + target if target else 'directory'} as on June (was {have[0] if have else 'missing'})")


# M. The cgroup v2 mount option this kernel does not know (QPR2's libprocessgroup_setup, no retry without it).
PROCESSGROUP_SETUP = "/system/lib64/libprocessgroup_setup.so"
RECURSIVEPROT = b"\0memory_recursiveprot\0"
PROCESSGROUP_SETUP_SHA = {"b9a8e5a088d1f4eda06bfe55f4f89f8058587015f760b98bd4b628968632991c": "CP4A.261105.040.A1"}
PROCESSGROUP_SETUP_PATCHED = "cd8d943fd4cfda80c07bc87a179b2c98b829307e8d3afbfa4e9915eba916e03d"


def patch_cgroup2_mount(img, cmds, work):
    """Empty the cgroup2 mount option `memory_recursiveprot` in QPR2's libprocessgroup_setup.so. Its CgroupSetup()
    passes the string as mount(2)'s data for the cgroup2 tree (one reference, read 2026-11-12: add x4,#0xd4e right
    before bl mount) and gives up when the mount fails; June's build logs "Mounting memcg with memory_recursiveprot
    failed. Retrying without." and mounts without it. Kernel 4.19 rejects the option (EINVAL), so without this no
    service can start. An empty option string is June's retry. Only Google's pinned build is patched."""
    import hashlib
    local = f"{work}/libprocessgroup_setup.so"
    debugfs(img, f"dump {PROCESSGROUP_SETUP} {local}")
    data = bytearray(open(local, "rb").read())
    if b"Retrying without" in data:
        print(OK + "libprocessgroup_setup.so: retries the cgroup2 mount without memory_recursiveprot by itself (June's build)"); return
    digest = hashlib.sha256(data).hexdigest()
    if digest == PROCESSGROUP_SETUP_PATCHED:
        print(OK + "libprocessgroup_setup.so: memory_recursiveprot already emptied"); return
    if digest not in PROCESSGROUP_SETUP_SHA:
        sys.exit(BAD + f"libprocessgroup_setup.so: unread build {digest[:12]}; refusing to patch")
    if data.count(RECURSIVEPROT) != 1:
        sys.exit(BAD + "libprocessgroup_setup.so: memory_recursiveprot not found exactly once")
    data[data.index(RECURSIVEPROT) + 1] = 0
    if hashlib.sha256(data).hexdigest() != PROCESSGROUP_SETUP_PATCHED:
        sys.exit(BAD + "libprocessgroup_setup.so: the patched bytes are not the expected ones")
    open(local, "wb").write(data)
    put(img, cmds, local, PROCESSGROUP_SETUP, "0100644", "u:object_r:system_lib_file:s0")
    print(OK + f"libprocessgroup_setup.so ({PROCESSGROUP_SETUP_SHA[digest]}): cgroup2 mount option memory_recursiveprot emptied (June's retry)")


def patch_systemui_battery(img, cmds, work):
    """The charging battery's green fill is a hard-coded Compose constant in SystemUI (BatteryColors),
    not a resource, so no overlay can reach it; on a greyscale panel it renders as a washed mid grey.
    tools/patch-systemui-battery.py changes the constant to black in place, keeping the archive
    byte-for-byte otherwise (the dex entries are stored, so only the operands, the dex checksum and
    signature, and the zip CRC change). The APK is not re-signed: system-partition packages are parsed
    with skipVerify, which collects certificates without checking digests.

    The dexpreopt artifacts beside it are dropped as well: their recorded dex checksum no longer
    matches, so the runtime would reject them anyway and a stale pair only invites confusion."""
    import subprocess
    apk = "/system/system_ext/priv-app/SystemUI/SystemUI.apk"
    local = f"{work}/SystemUI.apk"
    debugfs(img, f"dump {apk} {local}")
    r = subprocess.run([sys.executable, f"{BASE}/tools/patch-systemui-battery.py", local],
                       capture_output=True, text=True)
    out = (r.stdout + r.stderr).strip().splitlines()
    if r.returncode != 0:
        sys.exit(BAD + "SystemUI battery colour: " + (out[-1] if out else "patcher failed"))
    if "no charging-colour constant found" in r.stdout:
        print(OK + "SystemUI: charging battery already black"); return
    put(img, cmds, local, apk, "0100644", "u:object_r:system_file:s0")
    for stale in ("/system/system_ext/priv-app/SystemUI/oat/arm64/SystemUI.odex",
                  "/system/system_ext/priv-app/SystemUI/oat/arm64/SystemUI.vdex"):
        if exists(img, stale):
            cmds += [f"rm {stale}"]
    print(OK + "SystemUI: charging battery fill 0xFF18CC47 -> black (" + out[0] + ")")


# ---------------------------------------------------------------- the update channel (image 1.0.1, updater 1.4.0)
# Public release plan 1.1, 1.2 and 1.5 (docs/specs/UPDATES.md, "Protocol v2"). The no-Google build is the enrolled
# one: its version.json carries the v2 identity, channel.json names its one baked feed, and the root key and first
# key list come from the command line. The Google builds keep the 4-field version.json and no channel (no updates).
ETC_BOOKEDOS = "/system/etc/bookedos"
RELEASE_DIR = f"{BASE}/downloads/gsi/release"       # <release name>/ per release: tools/release/release_names.py
_REL, _NAMES = None, None


def release_names():
    """tools/release/release_names.py: every release file's name, made from the identity (never typed by hand)"""
    global _NAMES
    if _NAMES is None:
        import importlib.util
        spec = importlib.util.spec_from_file_location("release_names", f"{BASE}/tools/release/release_names.py")
        _NAMES = importlib.util.module_from_spec(spec); spec.loader.exec_module(_NAMES)
    return _NAMES


IDENTITY_LINEAGE = dict(release_names().GO7_LINEAGE)
CHANNEL_URL = "https://ota.bookedos.dev/v2"                      # <url>/<device_id>/<variant>/<feed>.json
# One list for everybody (owner, 2027-01-02: "No more betas, stables, etc."). Its file keeps the name devices already ask for;
# a device that had picked Beta finds that feed gone and follows this one (Channel.pick)
CHANNEL_FEEDS = ["go7-lineage-stable"]
# where test keys live (tools/release keygen-test, the updater's fixtures): a release refuses any key found here
TEST_KEY_DIRS = (f"{BASE}/tools/release", f"{BASE}/apps/updater/core/src/test/resources")


def release_tool():
    """tools/release/bookedos_release.py, loaded once: the same identity, envelope and key-list checks the release
    tool and the device apply."""
    global _REL
    if _REL is None:
        import importlib.util
        spec = importlib.util.spec_from_file_location("bookedos_release", f"{BASE}/tools/release/bookedos_release.py")
        _REL = importlib.util.module_from_spec(spec); spec.loader.exec_module(_REL)
    return _REL


def version_doc(name, build, base, lineage):
    """/system/etc/bookedos/version.json: the v2 identity on the no-Google build (checked as build-patch checks it),
    the 4-field file on the Google builds."""
    v = {"name": name, "build": int(build), "base": base, "device": "Go7"}
    if not lineage:
        return v
    v = {"schema": 2, **v, **{k: IDENTITY_LINEAGE[k] for k in ("device_id", "variant", "channel_family")}}
    release_tool().check_identity(v, "the image's version.json")
    return v


def channel_doc(identity=IDENTITY_LINEAGE):
    """/system/etc/bookedos/channel.json, the fields updater 1.4.0 reads (core Identity.kt, Channel.parse)."""
    if not all(f.startswith(identity["channel_family"] + "-") for f in CHANNEL_FEEDS):
        raise ValueError("every baked feed must belong to the channel family")
    return {"schema": 2, "url": CHANNEL_URL, "feeds": list(CHANNEL_FEEDS), "default": CHANNEL_FEEDS[0]}


def check_channel(doc, identity):
    """the device's own rules for a baked channel.json (Channel.parse and Channel.fits); returns a list of faults"""
    bad = []
    feeds = doc.get("feeds") if isinstance(doc, dict) else None
    if not isinstance(doc, dict) or doc.get("schema") != 2:
        return ["not schema 2"]
    if not isinstance(doc.get("url"), str) or not doc["url"].startswith("https://"):
        bad.append("the url is not https")
    if not isinstance(feeds, list) or not feeds or len(set(feeds)) != len(feeds):
        bad.append("no feeds, or a feed twice")
    else:
        bad += [f"bad feed name {f}" for f in feeds if not re.fullmatch(r"[a-z0-9][a-z0-9-]{0,63}", str(f))]
        bad += [f"feed {f} outside the family {identity['channel_family']}" for f in feeds if not str(f).startswith(identity["channel_family"] + "-")]
        if doc.get("default") not in feeds:
            bad.append("the default is not one of the feeds")
    return bad


def test_key_fingerprints():
    """fingerprints of every test key in the repository (files named test-*.pem: public, or private with its pair)"""
    R = release_tool()
    out = {}
    for d in TEST_KEY_DIRS:
        for root, _dirs, files in os.walk(d):
            for f in files:
                if f.startswith("test-") and f.endswith(".pem"):
                    p = os.path.join(root, f)
                    try:
                        pem = R.public_pem(p) if "PRIVATE KEY" in open(p).read() else open(p, "rb").read()
                        out[R.fingerprint(pem)] = os.path.relpath(p, BASE)
                    except Exception:
                        continue
    return out


def release_image_path(version, identity=IDENTITY_LINEAGE):
    """where a release build's raw system image goes: downloads/gsi/release/go7-bookedos-1.0.1/go7-bookedos-1.0.1-system.img"""
    n = release_names()
    return f"{RELEASE_DIR}/{n.release_name(identity, version)}/{n.release_file(identity, version, 'image')}"


def check_update_keys(root_pub, keys_json, release):
    """The root public key and the first key list the image bakes. The key list must be an envelope signed by that
    root and a valid key list (as the release tool and the device check it). A release refuses test keys: a file
    named test-*, or a root or release key whose fingerprint is one of the repository's test keys. Returns
    (root PEM bytes, key list bytes, a one-line summary)."""
    R = release_tool()
    pem = open(root_pub, "rb").read()
    if b"PRIVATE KEY" in pem:
        raise R.Refused(f"{root_pub} holds a private key: the image bakes the root's PUBLIC key only")
    root_fp = R.fingerprint(pem)
    data = open(keys_json, "rb").read()
    _fp, _signed, doc = R.open_envelope(data, {root_fp: pem})
    active = R.check_keys_doc(doc)
    if doc.get("expires"):
        t = datetime.datetime.strptime(doc["expires"], "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=datetime.timezone.utc)
        if t < datetime.datetime.now(datetime.timezone.utc):
            raise R.Refused(f"{keys_json} expired on {doc['expires']}")
    if release:
        named = [p for p in (root_pub, keys_json) if os.path.basename(p).startswith("test-")]
        if named:
            raise R.Refused(f"a release bakes no test key: {named}")
        tests = test_key_fingerprints()
        hit = [f"{fp[:16]} ({tests[fp]})" for fp in [root_fp, *active] if fp in tests]
        if hit:
            raise R.Refused(f"a release bakes no test key: {', '.join(hit)}")
    return pem, data, f"root {root_fp[:16]}, key list serial {doc['serial']} with {len(active)} release key(s)"


def main():
    src = os.path.abspath(sys.argv[1]) if len(sys.argv) > 1 else SRC_DEFAULT
    if not os.path.exists(src):
        sys.exit(BAD + f"{src} missing")
    # the no-Google build (docs/LINEAGE-BASE-PROGRESS.md) is the one enrolled in updates; read from the source image so
    # its key and naming checks stop the build before the long copy
    lineage_src = exists(src, LINEAGE_MARK)
    if RELEASE and lineage_src:
        if not _VERSION_ARG or not _BUILD_ARG:
            sys.exit(BAD + "a release names its --version and --build (the identity and the file names come from them)")
        # release files are named from the identity (tools/release/release_names.py), never by hand
        want = release_image_path(_VERSION_ARG)
        img = os.path.abspath(sys.argv[2]) if len(sys.argv) > 2 else want
        if os.path.basename(img) != os.path.basename(want):
            sys.exit(BAD + f"a release image is named {os.path.basename(want)} (from its identity), not {os.path.basename(img)}; leave the output out to get {want}")
        os.makedirs(os.path.dirname(img), exist_ok=True)
    else:
        img = os.path.abspath(sys.argv[2]) if len(sys.argv) > 2 else OUT_DEFAULT
    update_keys = None
    if _ROOT_KEY_ARG or _KEYS_JSON_ARG:
        if not lineage_src:
            sys.exit(BAD + "--root-key-pub and --keys-json are for the no-Google build; the Google builds take no update")
        if not (_ROOT_KEY_ARG and _KEYS_JSON_ARG):
            sys.exit(BAD + "--root-key-pub and --keys-json go together")
        try:
            update_keys = check_update_keys(_ROOT_KEY_ARG, _KEYS_JSON_ARG, RELEASE)
        except Exception as e:
            sys.exit(BAD + f"update keys refused: {e}")
        print(OK + f"update keys: {update_keys[2]}" + (" (no test key)" if RELEASE else ""))
    elif lineage_src and RELEASE and NO_UPDATE_KEYS:
        print(INFO + "release without update keys (--no-update-keys): every release switch, but this image takes no update")
    elif lineage_src and RELEASE:
        sys.exit(BAD + "a release of the no-Google build bakes the update channel's root key and first key list: --root-key-pub PEM --keys-json FILE")
    elif lineage_src:
        print(INFO + "no --root-key-pub/--keys-json: this development image takes no update (no root key baked)")
    for p in (src, DEBUGFS, BRIDGE_BIN, BPFMAPMK_BIN, FAKEUNAME_SO, BRIDGE_RC, SETTINGS_APK, WAVEFORM, TETHER_CAPEX, READER_APK, NOTES_APK, f"{TRANSPLANT}/com.android.vndk.v30.apex",
              f"{TRANSPLANT}/30.0.cil", f"{TRANSPLANT}/30.0.compat.cil", f"{TRANSPLANT}/compatibility_matrix.5.xml"):
        if not os.path.exists(p):
            sys.exit(BAD + f"{p} missing")
    work = tempfile.mkdtemp(prefix="patch-aosp17-")
    # the frozen device artifacts must be exactly the pinned ones (docs/A17-REBAKE-INVENTORY.md)
    for _name, _want in PINNED.items():
        _have = hashlib.sha256(open(f"{REBAKE}/{_name}", "rb").read()).hexdigest()
        if not _have.startswith(_want):
            sys.exit(BAD + f"{REBAKE}/{_name} is {_have[:12]}, the pin says {_want}: refusing to build from a drifted input")
    print(OK + f"rebake inputs: {len(PINNED)} files match their pins")
    if not hashlib.sha256(open(UPDATER_APK, "rb").read()).hexdigest().startswith(UPDATER_PIN):
        sys.exit(BAD + f"{UPDATER_APK} does not match its pin {UPDATER_PIN}: rebuild or re-pin deliberately")
    print(OK + f"updater: {os.path.basename(UPDATER_APK)} matches its pin {UPDATER_PIN}")
    stamp = datetime.datetime.now().strftime("%Y%m%d-%H%M")
    print(f"SOURCE {src}\nOUTPUT {img}\nWORK   {work}")

    # 0. fresh copy (APFS clone when possible), grow, unshare blocks, verify clean
    if os.path.exists(img):
        os.unlink(img)
    if subprocess.run(["cp", "-c", src, img]).returncode != 0:
        shutil.copyfile(src, img)
    shared = "shared_blocks" in debugfs(img, "stats")
    print(INFO + f"copied; filesystem features {'include' if shared else 'do not include'} shared_blocks")
    if shared:
        # e2fsck must not touch a shared_blocks filesystem before unsharing (it would clone or
        # fail on the multiply-claimed blocks); grow first (-f skips the fsck precondition), then unshare
        r = sh([f"{E2}/resize2fs", "-f", img, f"{FS_SIZE_M}M"])
        print(OK + f"resize2fs -f -> {FS_SIZE_M}M: " + (r.stdout + r.stderr).strip().splitlines()[-1])
        r = subprocess.run([f"{E2}/e2fsck", "-f", "-y", "-E", "unshare_blocks", img], capture_output=True, text=True)
        if "shared_blocks" in debugfs(img, "stats"):
            sys.exit(BAD + "unshare_blocks did not clear the feature:\n" + (r.stdout + r.stderr)[-1500:])
        print(OK + "shared blocks unshared (debugfs rm/write would otherwise corrupt sharing peers)")
    else:
        sh([f"{E2}/e2fsck", "-f", "-y", img], ok_codes=(0, 1, 2))
        r = sh([f"{E2}/resize2fs", img, f"{FS_SIZE_M}M"])
        print(OK + f"resize2fs -> {FS_SIZE_M}M: " + (r.stdout + r.stderr).strip().splitlines()[-1])
    r = subprocess.run([f"{E2}/e2fsck", "-f", "-n", img], capture_output=True, text=True)
    if r.returncode != 0:
        sys.exit(BAD + "filesystem not clean before patching:\n" + (r.stdout + r.stderr)[-1500:])
    print(OK + "e2fsck clean before patching")

    cmds, made = [], set()
    # which base: the June CP2A GSI (AOSP Launcher3/SystemUI) or the CP4A assembly (Pixel UI layer, Option A)
    pixel_ui = exists(img, PIXEL_LAUNCHER)
    # the no-Google build (docs/LINEAGE-BASE-PROGRESS.md): LineageOS 24's own build, assembled by tools/gsi/assemble_lineage.py
    lineage = exists(img, LINEAGE_MARK)
    overlays, overlay_config = (OVERLAYS_CP4A, OVERLAY_CONFIG_CP4A) if pixel_ui else (OVERLAYS, OVERLAY_CONFIG)
    if lineage:
        overlays, overlay_config = OVERLAYS_LINEAGE, OVERLAY_CONFIG_LINEAGE
    print(INFO + ("base: CP4A with the Pixel UI layer" if pixel_ui else
                  "base: LineageOS 24 (no Google; AOSP UI: Trebuchet, SystemUI, Settings)" if lineage else "base: June CP2A GSI (AOSP UI)"))
    bridge_bin, settings_apk = BRIDGE_BIN, SETTINGS_APK
    if pixel_ui or lineage:   # our own pinned inputs on both current bases
        bridge_bin, settings_apk = f"{CP4A_INPUTS}/epdbridge", f"{CP4A_INPUTS}/EpdSettings.apk"
        for _name, _want in CP4A_INPUT_PINS.items():
            if hashlib.sha256(open(f"{CP4A_INPUTS}/{_name}", "rb").read()).hexdigest()[:12] != _want:
                sys.exit(BAD + f"{CP4A_INPUTS}/{_name} does not match its pin {_want}; rebuild or re-pin deliberately")
        print(OK + f"CP4A inputs: epdbridge and E-Ink Settings from {CP4A_INPUTS}, both match their pins")
    if lineage:
        # No gallery app in this image (LINEAGE_REMOVE_DIRS), so "pick a picture from the gallery" must have an answer of
        # ours, or an app that asks without checking stops (2026-12-09: Wallpaper & style > Choose a photo, a user's report).
        _tree = subprocess.run([AAPT2, "dump", "xmltree", "--file", "AndroidManifest.xml", settings_apk], capture_output=True, text=True).stdout
        _at = _tree.find("PickPictureActivity")
        _pick = _tree[_at:_tree.find("E: activity", _at + 1) if _tree.find("E: activity", _at + 1) > 0 else len(_tree)] if _at >= 0 else ""
        for _want in ("android.intent.action.PICK", "android.intent.category.DEFAULT", "image/*", "vnd.android.cursor.dir/image"):
            if _want not in _pick:
                sys.exit(BAD + f"E-Ink Settings does not answer a gallery pick ({_want} missing from PickPictureActivity): Wallpaper & style would stop at Choose a photo")
        print(OK + "E-Ink Settings answers a gallery pick of pictures (PickPictureActivity)")
        # Wallpaper & style is not in this image either (2026-12-27): the home screen's and Settings' "Wallpaper" need this
        _at = _tree.find("com.bookedos.epdsettings.WallpaperActivity")
        if _at < 0 or "android.intent.action.SET_WALLPAPER" not in _tree[_at:_at + 1800]:
            sys.exit(BAD + "E-Ink Settings does not answer SET_WALLPAPER (WallpaperActivity): Wallpaper on the home screen would do nothing")
        print(OK + "E-Ink Settings answers the home screen's Wallpaper (WallpaperActivity)")
    if lineage:
        if hashlib.sha256(open(NOTES_APK_LINEAGE, "rb").read()).hexdigest()[:12] != NOTES_LINEAGE_PIN:
            sys.exit(BAD + f"{NOTES_APK_LINEAGE} does not match its pin {NOTES_LINEAGE_PIN}; rebuild or re-pin deliberately")
        _m = subprocess.run([AAPT2, "dump", "xmltree", "--file", "AndroidManifest.xml", NOTES_APK_LINEAGE], capture_output=True, text=True).stdout
        if "com.bookedos.inknotes" not in _m or "Telemetry" in _m or "android.permission.INTERNET" in _m:
            sys.exit(BAD + "Notes carries usage reporting or asks for the internet (apps/inknotes AndroidManifest.xml takes both out)")
        print(OK + "Notes has no usage reporting and no internet permission")
        print(OK + "BookedNotes with the open-source recogniser (no ML Kit) matches its pin")

    # F. removals first, so the space they free is available for what follows
    removed = []
    for d in REMOVE_DIRS:
        c = rm_tree_cmds(img, d)
        if c:
            cmds += c; removed.append(d)
        else:
            print(INFO + f"not in this image, nothing to remove: {d}")
    for d in (LINEAGE_REMOVE_DIRS if lineage else []):
        c = rm_tree_cmds(img, d)
        if not c:
            sys.exit(BAD + f"LineageOS removal {d} is not in this image: the list no longer matches the base")
        cmds += c; removed.append(d)
    for t in (LINEAGE_REMOVE_FILES if lineage else []):
        if not exists(img, t):
            sys.exit(BAD + f"LineageOS removal {t} is not in this image: the list no longer matches the base")
        cmds.append(f"rm {t}"); removed.append(t)
    for t in TELEPHONY_XMLS:
        if exists(img, t):
            cmds.append(f"rm {t}"); removed.append(t)
    # CP4A: nothing is removed here any more (the virt module was, until 2026-11-12; it is rebuilt, see step K).
    if pixel_ui:
        for t in CP4A_REMOVE_FILES:
            if exists(img, t):
                cmds.append(f"rm {t}"); removed.append(t)
    print(OK + f"{len(removed)} removals queued ({sum(1 for c in cmds if c.startswith('rm '))} files)")

    # A. BPF loader. The stock flow is exec_start bpfloader (a /system/bin/false stub that the
    # tethering apex overrides with its netbpfload, both carrying reboot_on_failure) then
    # wait_for_prop bpf.progs_loaded 1, then netd1shot (reboot_on_failure too) and netd. Flash 2
    # skipped the loader and faked the property: netd1shot then found no pinned BPF programs and
    # its reboot_on_failure bootlooped the reader (flash-3 record). Now: run the apex's real loader
    # directly with exec (no service, so no reboot flag; the LineageOS record proves the same
    # kernel loads these programs when the loader is allowed to run), mark loaded regardless so
    # init never stalls, and strip netd1shot's reboot flag so a loader failure is seen over adb.
    rc_path = "/system/etc/init/netbpfload.rc"
    rc_local = f"{work}/netbpfload.rc"
    debugfs(img, f"dump {rc_path} {rc_local}")
    rc = open(rc_local).read()
    l_exec, l_wait = "    exec_start bpfloader\n", "    wait_for_prop bpf.progs_loaded 1\n"
    if rc.count(l_exec) != 1 or rc.count(l_wait) != 1:
        sys.exit(BAD + f"{rc_path}: expected one exec_start bpfloader and one wait_for_prop line, found {rc.count(l_exec)} and {rc.count(l_wait)}")
    rc = rc.replace(l_exec, "    # BOOX.os: Google's loader runs as our own service (no reboot_on_failure) under the shim that\n"
                            "    # presents the platform as Android 15, the last level Google allows on a 4.19 kernel. The\n"
                            "    # property is set regardless so boot continues and a failure is readable over adb.\n"
                            "    exec_start bpfloader_boox\n"
                            "    # BOOX.os: netd.o declares maps whose bpfloader_min_ver is 3600/3700, so a level-3500 loader\n"
                            "    # skips them, but the SDK-37 framework opens them unconditionally (system_server died in\n"
                            "    # BpfNetMaps.getLocalNetAccessMap). This creates exactly those nine, with netd.o's own\n"
                            "    # attributes, in the bpfloader domain so system_server is allowed to open them.\n"
                            "    exec_start bpfmapmk_boox\n"
                            "    setprop bpf.progs_loaded 1\n")
    rc = rc.replace(l_wait, "")
    rc = rc.replace("    reboot_on_failure reboot,netbpfload-missing\n", "")
    rc = rc.replace("service bpfloader /system/bin/false\n", BPFLOADER_BOOX_SERVICE + BPFMAPMK_BOOX_SERVICE + "service bpfloader /system/bin/false\n", 1)
    if rc.count("service bpfloader_boox ") != 1:
        sys.exit(BAD + f"{rc_path}: could not place the bpfloader_boox service")
    if rc.count("service bpfmapmk_boox ") != 1 or rc.count("    exec_start bpfmapmk_boox\n") != 1:
        sys.exit(BAD + f"{rc_path}: could not place the bpfmapmk_boox service")
    # the loader reads its platform level from this file's first line and cross-checks it against
    # ro.build.version.sdk_full (a mismatch aborts before main); the shim fakes the property to match.
    first, rest = rc.split("\n", 1)
    # the platform's own header: CP2A (Android 17) or CP4A (Android 17 QPR2, 37.2); the rc is otherwise the same
    if not (first.startswith("# 2026 2 37 0 0") or first.startswith("# 2026 4 37 2 0")):
        sys.exit(BAD + f"{rc_path}: unexpected header line: {first!r}")
    rc = NETBPFLOAD_HEADER + "\n" + rest
    open(rc_local, "w").write(rc)
    put(img, cmds, rc_local, rc_path, "0100644")
    print(OK + "netbpfload.rc: bpfloader_boox service (shim, no reboot flag), header claims Android 15, bpf.progs_loaded set regardless")
    put(img, cmds, FAKEUNAME_SO, "/system/lib64/libfakeuname.so", "0100644", "u:object_r:system_lib_file:s0")
    print(OK + "libfakeuname.so installed (preloaded only into the BPF loader and netd)")
    # The bpfloader_exec label matters as much as the binary: a pinned BPF object carries its creator's
    # SELinux context, and system_server may only open objects created by the bpfloader domain (a map made
    # from the su domain gives it EACCES on nativeBpfFdGet).
    put(img, cmds, BPFMAPMK_BIN, "/system/bin/bpfmapmk", "0100755", "u:object_r:bpfloader_exec:s0")
    print(OK + "bpfmapmk installed (nine netd maps the level-3500 loader skips; the three ringbufs are impossible on 4.19)")
    nd_path = "/system/etc/init/netd.rc"
    nd_local = f"{work}/netd.rc"
    debugfs(img, f"dump {nd_path} {nd_local}")
    nd = open(nd_local).read()
    l_rb = "    reboot_on_failure reboot,netd1shot-fail\n"
    if nd.count(l_rb) != 1:
        sys.exit(BAD + f"{nd_path}: expected one netd1shot reboot_on_failure line, found {nd.count(l_rb)}")
    nd = nd.replace(l_rb, "    # BOOX.os: the reboot-on-failure line is removed; a failed one-shot must stay diagnosable over adb\n")
    for svc in ("service netd1shot /system/bin/netd oneshot\n", "service netd /system/bin/netd\n"):
        if nd.count(svc) != 1:
            sys.exit(BAD + f"{nd_path}: expected one line {svc.strip()!r}")
        nd = nd.replace(svc, svc + "    setenv LD_PRELOAD /system/lib64/libfakeuname.so\n")
    open(nd_local, "w").write(nd)
    put(img, cmds, nd_local, nd_path, "0100644")
    print(OK + "netd.rc: netd1shot reboot_on_failure removed, both netd services preload the shim")

    # H. ueventd: this Android 11 vendor ships its device-node ownerships at the legacy path
    # /vendor/ueventd.rc; Android 17's ueventd.rc imports only /vendor/etc/ueventd.rc (absent), so
    # /dev/qseecom, /dev/adsprpc, the GPU and display nodes would keep root-only ownership. The
    # LineageOS image imports the legacy file; do the same. (The flash-1 keymaster crash turned out
    # to be the /dev/ion LABEL, step I, not ownership; this import is still needed for the rest.)
    ue_path = "/system/etc/ueventd.rc"
    ue_local = f"{work}/ueventd.rc"
    debugfs(img, f"dump {ue_path} {ue_local}")
    ue = open(ue_local).read()
    if "import /vendor/ueventd.rc\n" not in ue:
        ue = ue.replace("import /vendor/etc/ueventd.rc\n", "import /vendor/etc/ueventd.rc\nimport /vendor/ueventd.rc\n", 1)
        if "import /vendor/ueventd.rc\n" not in ue:
            sys.exit(BAD + f"{ue_path}: could not find the vendor import line to extend")
    open(ue_local, "w").write(ue)
    put(img, cmds, ue_local, ue_path, "0100644")
    print(OK + "ueventd.rc: import /vendor/ueventd.rc added (legacy vendor device-node rules)")

    # The boot guard before apexd-bootstrap, and a bootstrap failure as a normal (counted) restart instead of a stop in
    # the bootloader (tools/gsi/guard_first.py; the first QPR2 start, 2026-11-11, parked in fastboot past the guard).
    sys.path.insert(0, f"{BASE}/tools/gsi")
    import guard_first
    for _p, _edit in (("/system/etc/init/hw/init.rc", guard_first.edit_init_rc), ("/system/etc/init/apexd.rc", guard_first.edit_apexd_rc)):
        _local = f"{work}/{os.path.basename(_p)}"
        debugfs(img, f"dump {_p} {_local}")
        try:
            _txt = _edit(open(_local).read())
        except guard_first.Refused as e:
            sys.exit(BAD + str(e))
        open(_local, "w").write(_txt)
        put(img, cmds, _local, _p, "0100644")
    print(OK + "boot guard runs before apexd-bootstrap; a bootstrap failure restarts instead of stopping in fastboot")

    # I. Device-node labels Android 17 dropped (DEV_CONTEXTS). Appended, so they outrank the generic
    # /dev(/.*)? entry: libselinux takes the last matching file_contexts line, and ueventd relabels
    # nodes that already exist. The file keeps its file_contexts_file label.
    fc_path = "/system/etc/selinux/plat_file_contexts"
    fc_local = f"{work}/plat_file_contexts"
    debugfs(img, f"dump {fc_path} {fc_local}")
    fc = open(fc_local).read()
    if "\n/dev/ion" in fc:
        sys.exit(BAD + f"{fc_path} already labels /dev/ion; review before appending")
    fc = fc.rstrip("\n") + "\n# BOOX.os (scripts/gsi/patch-aosp17.py): labels Android 11 vendors still expect\n" + "\n".join(DEV_CONTEXTS) + "\n"
    open(fc_local, "w").write(fc)
    put(img, cmds, fc_local, fc_path, "0100644", "u:object_r:file_contexts_file:s0")
    print(OK + f"plat_file_contexts: {len(DEV_CONTEXTS)} dropped device labels restored (/dev/ion -> ion_device)")

    # J. libmemevents static-init abort (lmkd + system_server) on a 25Q2+ platform / old kernel.
    patch_memevents_ctor(img, cmds, work)

    # M. cgroup2 mount option memory_recursiveprot (kernel 5.7+) with no retry in QPR2: nothing can start on 4.19.
    patch_cgroup2_mount(img, cmds, work)

    # R. The image root as on June: system_ext/product links into /system, the vendor links, /cache.
    fix_root_layout(img, work)

    # J2. (2026-11-11: the device's patched SystemUI.apk is baked as a whole file below, as it has run since 09-21; this
    # in-image dex patch stays off.) The charging battery colour patch is NOT applied. It worked (the fill went black at the source),
    # but patching SystemUI's dex invalidates its dexpreopt artifacts, and the keyguard is the part that
    # suffers: the reader came up unable to show its PIN pad (2026-09-17). Until that is solved the stock
    # SystemUI ships untouched. tools/patch-systemui-battery.py and tools/a17-systemui-push.sh remain for
    # a deliberate, supervised attempt.

    # K. tethering apex: the stock GSI ships com.google.android.tethering.apex as a COMPRESSED apex
    # (capex: original_apex + capexmetadata) that apexd decompresses and activates at boot. Two of its
    # libraries, libnetworkstats.so and libservice-connectivity.so, are loaded into system_server by
    # NetworkStatsServiceInitializer (System.loadLibrary("service-connectivity")). Every translation unit
    # in them that includes the Connectivity module's BpfUtils.h carries a static initializer
    # (get_api_level_full and its sanity checks) that, when android_get_device_api_level() > 35, parses
    # ro.build.version.sdk_full and the first line of /system/etc/init/netbpfload.rc and abort()s unless
    # that header claims sdk >= 36. Our header deliberately says 35 so the shimmed loader and netd compute
    # level 3500 (Android 15 semantics, the only ones this 4.19 kernel can serve), so system_server hit
    # that abort (2026-09-13 flash, 9 copies of the gate across the two libraries; proven by tombstone +
    # disassembly, see GSI-A17-PROGRESS.md "Root cause: BpfUtils.h header gate").
    # Fix (api35 build): replace the PLT stub of android_get_device_api_level in BOTH libraries with
    # `mov w0, #35 ; ret` (8 bytes each: libnetworkstats 0x82bd0, libservice-connectivity 0x14b40), so every
    # copy of the gate takes Google's own <= 35 branch (level = 3500, matching loader/netd, no header read,
    # no initializer skipped). The earlier `ret` at libnetworkstats 0x20830 is back to stock `paciasp`.
    # Payload otherwise byte-identical to the 07:54 build (20 bytes differ), re-AVB-signed with our key
    # (this vbmeta-disabled build accepts foreign apex keys), capexmetadata.originalApexDigest set to the
    # new payload's AVB hashtree root digest (what apexd's ValidateDecompressedApex compares), payload
    # STORED and page-aligned at 8192.
    # api35b adds two length-preserving dex patches inside the same apex's service-connectivity.jar, because
    # Android 17 connectivity also wants BPF ring buffers (netd.o declares three; BPF_MAP_TYPE_RINGBUF is a
    # Linux 5.8 feature and BPF_MAP_CREATE returns EINVAL on this 4.19 kernel, verified on the device):
    #   - ConnectivityService$Dependencies.getLocalNetEventListener -> return null (dex 0x91dbc, 12 B). The
    #     listener's constructor unconditionally fetches the local_net_note_op ringbuf and abort()s without it;
    #     null is already the supported state (ConnectivityService sets it null when isAtLeastB() is false and
    #     guards its only use with if-eqz).
    #   - SdkUtil.isAtLeast25Q4 -> return false (dex 0x82de4, 26 B). INERT, kept only for consistency: this
    #     class is shaded into framework-connectivity.jar too, and that jar is on BOOTCLASSPATH while
    #     service-connectivity.jar is on SYSTEMSERVERCLASSPATH, so parent-first delegation resolves every
    #     caller to the bootclasspath copy (framework-connectivity dex 0x7642c, a different backing helper)
    #     and this patched copy is never reached. The api35b flash proved it: the loopback abort still fired.
    #   - BpfNetMaps$Dependencies.isLoopbackAccessMetricsEnabled -> return false (dex 0x8c5f8, 10 B). This is
    #     the real gate for the loopback ringbuf, and unlike SdkUtil it is defined ONLY in
    #     service-connectivity.jar (verified across all five jars in the apex), so the patch does take effect.
    #     It guards the single call site of BpfEventPoller.nativeInitLoopbackEventConsumer in
    #     ConnectivityService.systemReadyInternal (0x00d8), which reaches LoopbackEventHandler::Start ->
    #     GetPoller -> BpfRingbuf and abort()s without map_netd_loopback_access_ringbuf.
    #   Lesson recorded because it cost a flash: before patching a method in one of these module jars, check
    #   whether its class is shaded into another jar in the same apex, and which classpath wins.
    # Both keep the method's byte length (padded with nops), so the dex, jar and payload sizes are unchanged;
    # the dex sha1/adler32 and the jar's two CRC32 fields are recomputed. Built + verified in apexbuild-api35b/.
    if pixel_ui:
        if hashlib.sha256(open(TETHER_CAPEX_CP4A, "rb").read()).hexdigest()[:16] != TETHER_CAPEX_CP4A_SHA:
            sys.exit(BAD + f"{TETHER_CAPEX_CP4A} does not match its pin; rebuild with tools/gsi/build-tethering.py or re-pin")
        put(img, cmds, TETHER_CAPEX_CP4A, TETHER_APEX_PATH, "0100644", "u:object_r:system_file:s0")
        print(OK + f"tethering capex swapped in (cp4a: api-level stubs -> 35, local-net listener null, loopback consumer off, originalApexDigest {TETHER_CAPEX_CP4A_DIGEST[:12]}..)")
        if hashlib.sha256(open(VIRT_APEX_CP4A, "rb").read()).hexdigest()[:16] != VIRT_APEX_CP4A_SHA:
            sys.exit(BAD + f"{VIRT_APEX_CP4A} does not match its pin; rebuild with tools/gsi/build-virt.py or re-pin")
        put(img, cmds, VIRT_APEX_CP4A, VIRT_APEX_PATH, "0100644", "u:object_r:system_file:s0")
        print(OK + "virt module swapped in (QPR2's own files, ext4 payload, no-VM layout as June's, our key; framework-virtualization.jar on the boot classpath)")
    elif lineage:
        # LineageOS's own com.android.tethering and com.android.virt, rebuilt for kernel 4.19 (never Google's)
        for f, what in ((TETHER_CAPEX_LINEAGE, "tethering"), (VIRT_APEX_LINEAGE, "virt")):
            if not os.path.exists(f):
                sys.exit(BAD + f"LineageOS {what} module not built yet: {f} (milestone 4c, docs/LINEAGE-BASE-PROGRESS.md)")
        put(img, cmds, TETHER_CAPEX_LINEAGE, LINEAGE_TETHER_PATH, "0100644", "u:object_r:system_file:s0")
        put(img, cmds, VIRT_APEX_LINEAGE, LINEAGE_VIRT_PATH, "0100644", "u:object_r:system_file:s0")
        put(img, cmds, f"{BASE}/tools/epdbridge/no-google", NO_GOOGLE_MARK, "0100644", "u:object_r:system_file:s0", made)
        print(OK + "LineageOS tethering and virt modules swapped in (rebuilt from LineageOS's own); no-Google marker written")
    else:
        put(img, cmds, TETHER_CAPEX, TETHER_APEX_PATH, "0100644", "u:object_r:system_file:s0")
        print(OK + f"tethering capex swapped in (api35c: api-level stub -> 35, three dex ringbuf gates off, originalApexDigest {TETHER_CAPEX_DIGEST[:12]}..)")

    # L. Native app zygote OFF (2026-09-15). Android 17 starts services declared android:nativeService="true"
    # (Chromium/Brave's NativeOnlySandboxedProcessService0/1, chosen over the 40 Java variants on SDK 37)
    # through the new Rust native zygote /system/bin/zygote_next. Its forked child aborts ~30 ms after fork on
    # this 4.19 / Android-13-vendor reader (no log: the child's logd fd is closed; no tombstone: crash_dump
    # cannot exec; SELinux ruled out with the audit limit raised; best guess the per-process cgroup v2 setup,
    # see GSI-A17-PROGRESS.md 2026-09-15), so every renderer fails and Brave dies waiting for its GPU channel.
    # The gate is the aconfig flag android.os.native_app_zygote, READ-ONLY, i.e. compiled into the framework;
    # ActiveServices derives isNativeService from it and stores it in HostingRecord.mIsNativeService, and the
    # ONLY readers are two ProcessList call sites of HostingRecord.usesNativeAppZygote() (makeAppZygoteName,
    # createAppZygoteForProcessIfNeeded -> newAppZygote(.., isNativeService)). Patch that getter to return
    # false: iget-boolean v0,v0,mIsNativeService ; return v0  ->  const/4 v0,#0 ; nop ; return v0 (6 bytes,
    # services.jar classes.dex 0x372aac, stored entry, dex adler32/sha1 + zip CRCs repaired by dex-patch.py).
    # oatdump: the getter has NO CODE in services.odex, but a compiled caller could have INLINED it, and the
    # odex/vdex record the old dex checksum anyway, so the three system artifacts are removed: odrefresh
    # compiles services.jar into /data/misc/apexdata/com.android.art/dalvik-cache at first boot (~1 min once).
    # Under the Java app zygote the nativeService services run as ordinary isolated Java services, which is
    # what every Android <= 16 does with the same Chromium; verified live on the reader before this build.
    # CP4A (QPR2) renamed the getter to HostingRecord.isNativeService() and added readers that only keep
    # records (ProcessRecord, statsd zygote variant, the process_start trace); the native zygote is still
    # reached ONLY through ProcessList.createAppZygoteForProcessIfNeeded -> newAppZygote(.., isNativeService)
    # (checked with dexdump 2026-11-11), so the same 6-byte patch of the getter covers it. QPR2's other
    # native route, the native WebView zygote, is gated by android.webkit.native_webview_zygote, which
    # CP4A's framework.jar compiles in as false (Flags.nativeWebviewZygote: const/4 v0 #0; return v0).
    sj_local = f"{work}/services.jar"
    debugfs(img, f"dump {SJ_PATH} {sj_local}")
    SJ_OFF = services_getter_offset(sj_local)
    if SJ_OFF is None:
        sys.exit(BAD + "services.jar: neither known native-service getter found (unread build); refusing")
    SJ_OLD = SERVICES_GETTERS[SJ_OFF][0]
    r = subprocess.run([sys.executable, f"{BASE}/scripts/gsi/dex-patch.py", sj_local, "classes.dex", hex(SJ_OFF), SJ_OLD, SJ_NEW],
                       capture_output=True, text=True)
    if r.returncode != 0:
        sys.exit(BAD + "services.jar dex patch failed: " + (r.stdout + r.stderr).strip())
    put(img, cmds, sj_local, SJ_PATH, "0100644", "u:object_r:system_file:s0")
    for art in ("services.odex", "services.vdex", "services.art"):
        if exists(img, f"/system/framework/oat/arm64/{art}"):
            cmds.append(f"rm /system/framework/oat/arm64/{art}")
    print(OK + f"services.jar ({SERVICES_GETTERS[SJ_OFF][1]} at 0x{SJ_OFF:x}): native-service getter -> false (native app zygote off for Brave); stale services.odex/vdex/art removed")

    # B. VNDK 30 apex + 30.0 sepolicy mapping, C. FCM level 5, all transplanted from LineageOS 23.2
    put(img, cmds, f"{TRANSPLANT}/com.android.vndk.v30.apex", "/system/system_ext/apex/com.android.vndk.v30.apex",
        "0100644", "u:object_r:system_file:s0", made)
    put(img, cmds, f"{TRANSPLANT}/30.0.cil", "/system/etc/selinux/mapping/30.0.cil", "0100644", "u:object_r:sepolicy_file:s0", made)
    put(img, cmds, f"{TRANSPLANT}/30.0.compat.cil", "/system/etc/selinux/mapping/30.0.compat.cil", "0100644", "u:object_r:sepolicy_file:s0", made)
    # FCM level 5 demands CONFIG_PM_AUTOSLEEP=n of a 4.19 kernel; this vendor kernel sets it =y, so
    # VintfObject::checkCompatibility reported "No compatible kernel requirement found" and
    # ActivityTaskManager raised "There's an internal problem with your device" on every boot (api35d).
    # Relax that one requirement, in the 4.19 base block only, to match the kernel we actually run.
    fcm_local = f"{work}/compatibility_matrix.5.xml"
    fcm = open(f"{TRANSPLANT}/compatibility_matrix.5.xml").read().split("\n")
    _pm = [n for n, l in enumerate(fcm) if "CONFIG_PM_AUTOSLEEP" in l]
    if len(_pm) != 4 or fcm[_pm[2] + 1].strip() != '<value type="tristate">n</value>':
        sys.exit(BAD + "compatibility_matrix.5.xml: unexpected CONFIG_PM_AUTOSLEEP layout (expected 4, the 3rd in the 4.19 block requiring n)")
    fcm[_pm[2] + 1] = fcm[_pm[2] + 1].replace(">n<", ">y<")
    open(fcm_local, "w").write("\n".join(fcm))
    put(img, cmds, fcm_local, "/system/etc/vintf/compatibility_matrix.5.xml", "0100644", "u:object_r:system_file:s0", made)

    # The same check compares the vendor manifest's sepolicy version (30.0) against this framework matrix
    # fragment, which listed only 31.0 and newer: "Sepolicy version 30.0 doesn't satisify the requirements".
    # The 30.0 mapping is transplanted above, so declare that the framework accepts it.
    dcm_path, dcm_local = "/system/etc/vintf/compatibility_matrix.device.xml", f"{work}/compatibility_matrix.device.xml"
    debugfs(img, f"dump {dcm_path} {dcm_local}")
    dcm = open(dcm_local).read()
    _ksv = "        <kernel-sepolicy-version>30</kernel-sepolicy-version>\n"
    if dcm.count(_ksv) != 1 or "<sepolicy-version>30.0<" in dcm:
        sys.exit(BAD + f"{dcm_path}: expected one kernel-sepolicy-version line and no 30.0 entry yet")
    open(dcm_local, "w").write(dcm.replace(_ksv, _ksv + "        <sepolicy-version>30.0</sepolicy-version>\n"))
    put(img, cmds, dcm_local, dcm_path, "0100644", "u:object_r:system_file:s0")

    # ... and the vendor compatibility matrix requires vendor-ndk 30, which this manifest did not declare
    # even though the v30 apex is installed above: "Vndk version 30 is not supported".
    sem_path, sem_local = "/system/system_ext/etc/vintf/manifest.xml", f"{work}/system_ext_manifest.xml"
    debugfs(img, f"dump {sem_path} {sem_local}")
    sem = open(sem_local).read()
    _v31 = "    <vendor-ndk>\n        <version>31</version>\n    </vendor-ndk>\n"
    _v30 = "    <vendor-ndk>\n        <version>30</version>\n    </vendor-ndk>\n"
    # The June GSI declares vendor-ndk 31-34; CP4A (QPR2, VNDK deprecated) declares none at all.
    if _v30 in sem:
        sys.exit(BAD + f"{sem_path}: vendor-ndk 30 already declared")
    if sem.count(_v31) == 1:
        sem = sem.replace(_v31, _v30 + _v31)
    elif "<vendor-ndk>" not in sem and sem.count("</manifest>") == 1:
        sem = sem.replace("</manifest>", _v30 + "</manifest>")
    else:
        sys.exit(BAD + f"{sem_path}: expected one vendor-ndk 31 block (June) or none (CP4A)")
    open(sem_local, "w").write(sem)
    put(img, cmds, sem_local, sem_path, "0100644", "u:object_r:system_file:s0")
    print(OK + "VINTF: sepolicy 30.0 + vendor-ndk 30 accepted, 4.19 PM_AUTOSLEEP relaxed (no 'internal problem' warning at boot)")
    print(OK + "transplants queued: vndk v30 apex, mapping 30.0.cil + compat, compatibility_matrix.5.xml")

    # D. root: permissive su, init -> su, adbd -> su; ro.debuggable=1; adb on by default
    cil_local = f"{work}/plat_sepolicy.cil"
    debugfs(img, f"dump /system/etc/selinux/plat_sepolicy.cil {cil_local}")
    cil = open(cil_local).read()
    for t in ("(type su)", "(type bpfloader)", "(type netd)"):
        if t not in cil:
            sys.exit(BAD + f"plat_sepolicy.cil is missing {t}; the root/network recipe assumes AOSP's declaration")
    added = [r for r in SU_RULES + BRIDGE_QUIET_RULES + NET_POLICY_RULES if r not in cil]
    cil = cil.rstrip("\n") + "\n" + "\n".join(added) + "\n" if added else cil
    open(cil_local, "w").write(cil)
    put(img, cmds, cil_local, "/system/etc/selinux/plat_sepolicy.cil", "0100644", "u:object_r:sepolicy_file:s0")
    print(OK + f"plat_sepolicy.cil: {len(added)} rule(s) appended (su + net noatsecure)")

    bp_local = f"{work}/build.prop"
    debugfs(img, f"dump /system/build.prop {bp_local}")
    bp = open(bp_local).read()
    if "ro.debuggable=0\n" not in bp:
        sys.exit(BAD + "/system/build.prop has no ro.debuggable=0 line (expected on the user build; the bridge lifts it only around the adbd restart)")
    if "persist.sys.usb.config=" in bp:
        sys.exit(BAD + "/system/build.prop already sets persist.sys.usb.config; review before appending")
    if "ro.adb.secure=" in bp:
        sys.exit(BAD + "/system/build.prop already sets ro.adb.secure; review before appending")
    if lineage:   # Android's trace recorder off (it only runs for a developer's trace); the base turns it on
        if bp.count("persist.traced.enable=1\n") != 1:
            sys.exit(BAD + "/system/build.prop: expected exactly one persist.traced.enable=1 line")
        for _p in ("fw.max_users=", "fw.show_multiuserui=", "ro.logd.kernel=", "ro.logd.size="):
            if _p in bp:
                sys.exit(BAD + f"/system/build.prop already sets {_p}; review before appending")
        bp = bp.replace("persist.traced.enable=1\n", "persist.traced.enable=0\n")
    bp = bp.rstrip("\n") + "\n" + SYSTEM_PROPS + (LINEAGE_PROPS if lineage else "") + f"ro.booxos.build=a17-{stamp}\n"
    # The build number in Settings > About (Build.DISPLAY) names the OS (2026-09-27: "ensure it says BookedOS
    # something in the version so they know"). The GSI's own line is replaced, not followed by a second one: init keeps
    # the first value of a ro. property. No other property changes.
    display = f"BookedOS {_VERSION_ARG} (Android 17)" if RELEASE and _VERSION_ARG else f"BookedOS a17-{stamp} (Android 17)"
    bp, n = re.subn(r"^ro\.build\.display\.id=.*$", f"ro.build.display.id={display}", bp, flags=re.M)
    if n != 1:
        sys.exit(BAD + f"/system/build.prop has {n} ro.build.display.id lines (expected exactly one to replace)")
    open(bp_local, "w").write(bp)
    put(img, cmds, bp_local, "/system/build.prop", "0100644")
    print(OK + f"build.prop: ro.debuggable stays 0 (Play), adb on by default, e-paper/phh props ported, ro.booxos.build stamped, build number '{display}'")

    # E. overrides of vendor values, from the product build.prop (loaded last)
    pbp_local = f"{work}/product-build.prop"
    debugfs(img, f"dump /system/product/etc/build.prop {pbp_local}")
    pbp = open(pbp_local).read().rstrip("\n") + "\n" + PRODUCT_PROPS + (LINEAGE_PRODUCT_PROPS if lineage else "")
    # The product build.prop is read after /system's and its ro. values win, so on the LineageOS base its own
    # ro.build.display.id (CP2A...) hid the BookedOS build number in About (2026-11-16). Same BookedOS line here.
    pbp, n = re.subn(r"^ro\.build\.display\.id=.*$", f"ro.build.display.id={display}", pbp, flags=re.M)
    if n > 1:
        sys.exit(BAD + f"/system/product/etc/build.prop has {n} ro.build.display.id lines (expected at most one)")
    if lineage:
        # About's "LineageOS version" row (overlaid to "BookedOS version" in booxos-lineage-platform) reads
        # ro.lineage.version and said "Unknown": this image's own OS version, the name version.json declares
        if "ro.lineage.version=" in pbp:
            sys.exit(BAD + "/system/product/etc/build.prop already sets ro.lineage.version; review before appending")
        pbp += f"ro.lineage.version={_VERSION_ARG or OS_VERSION_NAME}\n"
    open(pbp_local, "w").write(pbp)
    put(img, cmds, pbp_local, "/system/product/etc/build.prop", "0100644")
    print(OK + "product build.prop: control_privapp_permissions=log, use_color_management=false, BookedOS build number"
          + (f", ro.lineage.version={_VERSION_ARG or OS_VERSION_NAME}" if lineage else ""))

    # our own files, as patch-los.py bakes them
    if RELEASE:
        key = None   # a release trusts no computer: each one is approved on the device's screen
    else:
        key = subprocess.run(["adb", "pubkey", os.path.expanduser("~/.android/adbkey")], capture_output=True, text=True).stdout.strip()
        if not key.startswith("QAAA"):
            sys.exit(BAD + "could not read this computer's adb public key (adb pubkey ~/.android/adbkey)")
        keyfile = f"{work}/adb_keys"; open(keyfile, "w").write(key + "\n")
        put(img, cmds, keyfile, "/system/product/etc/security/adb_keys", "0100644", "u:object_r:adb_keys_file:s0", made)
    # init may execute shell_exec files (verified in this policy); system_file has no execute for init
    put(img, cmds, bridge_bin, "/system/bin/epdbridge", "0100755", "u:object_r:shell_exec:s0")
    put(img, cmds, BRIDGE_RC, "/system/etc/init/epdbridge.rc", "0100644", "u:object_r:system_file:s0")
    shfile, rcfile = f"{work}/bootdump.sh", f"{work}/bootdump.rc"
    open(shfile, "w").write(BOOTDUMP_SH); open(rcfile, "w").write(BOOTDUMP_RC)
    put(img, cmds, shfile, "/system/bin/bootdump.sh", "0100755", "u:object_r:shell_exec:s0")
    put(img, cmds, rcfile, "/system/etc/init/bootdump.rc", "0100644", "u:object_r:system_file:s0")
    put(img, cmds, BOOXBOOT_SH, "/system/bin/booxboot.sh", "0100755", "u:object_r:shell_exec:s0")
    put(img, cmds, BOOXBOOT_RC, "/system/etc/init/booxboot.rc", "0100644", "u:object_r:system_file:s0")
    put(img, cmds, RESETPROP, "/system/bin/resetprop", "0100755", "u:object_r:system_file:s0")
    put(img, cmds, f"{BASE}/tools/epdbridge/hosts", "/system/etc/hosts", "0100644", "u:object_r:system_file:s0", made)   # Brave: variations seed hosts blocked (2026-09-16)
    put(img, cmds, PIF_ENV, "/system/etc/booxos/pif.env", "0100644", "u:object_r:system_file:s0", made)
    put(img, cmds, OVERRIDE_DEFAULT, "/system/etc/booxos/epd.override", "0100644", "u:object_r:system_file:s0", made)   # seeded by booxboot.sh (2026-10-07)
    conf_src = CONF_DEFAULT
    if RELEASE:
        _c = open(CONF_DEFAULT).read()
        if _c.count("adb_root=1\n") != 1:
            sys.exit(BAD + f"{CONF_DEFAULT}: expected exactly one adb_root=1 line to turn off for the release")
        conf_src = f"{work}/epd.conf.default"; open(conf_src, "w").write(_c.replace("adb_root=1\n", "adb_root=0\n"))
    put(img, cmds, conf_src, "/system/etc/booxos/epd.conf.default", "0100644", "u:object_r:system_file:s0", made)   # seeded by booxboot.sh, adopted by E-Ink Settings (2026-11-14)
    if not lineage:   # a Pixel beta identity for Play's checks: Google builds only
        put(img, cmds, PIF_ALT, "/system/etc/booxos/pif-a17-beta.env", "0100644", "u:object_r:system_file:s0", made)
    put(img, cmds, SLEEP_IMAGE, "/system/etc/booxos/screen_off.gray", "0100644", "u:object_r:system_file:s0", made)
    # other companies' logos (Kindle's icon, Google's search-row icons for the Pixel launcher's search fix): Google
    # builds only; the no-Google build is shared publicly and carries no third-party logos (2026-11-14)
    if not lineage:
        put(img, cmds, KINDLE_ICON, "/system/etc/booxos/icons/kindle.png", "0100644", "u:object_r:system_file:s0", made)
        put(img, cmds, KINDLE_MONO, "/system/etc/booxos/icons/kindle.mono", "0100644", "u:object_r:system_file:s0", made)
        for _icon in SEARCH_ICONS:
            put(img, cmds, _icon, "/system/etc/booxos/icons/" + os.path.basename(_icon), "0100644", "u:object_r:system_file:s0", made)
    put(img, cmds, THEME_SH, "/system/bin/booxtheme.sh", "0100755", "u:object_r:shell_exec:s0")
    put(img, cmds, READING_SH, "/system/bin/booxreading.sh", "0100755", "u:object_r:shell_exec:s0")
    # packages and Play services components kept off on QPR2 (Wallet, telephony, ads, ...): booxtheme.sh applies the list
    # once per list version on the first boot after a flash (they live in /data, which a flash wipes)
    put(img, cmds, DISABLED_LIST_LINEAGE if lineage else DISABLED_LIST, "/system/etc/booxos/disabled.txt", "0100644", "u:object_r:system_file:s0", made)
    put(img, cmds, settings_apk, "/system/priv-app/EpdSettings/EpdSettings.apk", "0100644", "u:object_r:system_file:s0", made)
    put(img, cmds, PRIVAPP_XML, "/system/etc/permissions/privapp-permissions-epdsettings.xml", "0100644", "u:object_r:system_file:s0")
    if lineage:
        put(img, cmds, UNAVAILABLE_XML, "/system/etc/permissions/bookedos.unavailable-features.xml", "0100644", "u:object_r:system_file:s0")
        put(img, cmds, STANDBY_XML, "/system/etc/sysconfig/bookedos-standby.xml", "0100644", "u:object_r:system_file:s0")
        # compiled code made from the unpatched virtualization service (build-virt.py): never used for the changed jar, out
        _virt = "/system/framework/oat/arm64/apex@com.android.virt@javalib@service-virtualization.jar@classes"
        for _e in ("odex", "odex.fsv_meta", "vdex", "vdex.fsv_meta"):
            if not exists(img, f"{_virt}.{_e}"):
                sys.exit(BAD + f"{_virt}.{_e} is not in this image: the base changed, check the virtualization service again")
            cmds.append(f'rm "{_virt}.{_e}"')
        print(OK + "virtualization service: code compiled from the unpatched jar removed")
    put(img, cmds, LIVEWP_XML, "/system/etc/permissions/android.software.live_wallpaper.xml", "0100644", "u:object_r:system_file:s0")
    clock_apk = LINEAGE_CLOCK_APK if lineage else f"{CP4A_INPUTS}/BookedClock.apk" if pixel_ui else CLOCK_APK
    if lineage and hashlib.sha256(open(clock_apk, "rb").read()).hexdigest()[:12] != LINEAGE_CLOCK_PIN:
        sys.exit(BAD + f"{clock_apk} does not match its pin {LINEAGE_CLOCK_PIN}; rebuild or re-pin deliberately")
    put(img, cmds, clock_apk, "/system/priv-app/BookedClock/BookedClock.apk", "0100644", "u:object_r:system_file:s0", made)
    put(img, cmds, CLOCK_PRIVAPP_XML, "/system/etc/permissions/privapp-permissions-bookedclock.xml", "0100644", "u:object_r:system_file:s0")
    put(img, cmds, CLOCK_SYSCONFIG_XML, "/system/etc/sysconfig/bookedclock.xml", "0100644", "u:object_r:system_file:s0")
    put(img, cmds, CLOCK_DEFPERM_XML, "/system/etc/default-permissions/default-permissions-bookedclock.xml", "0100644", "u:object_r:system_file:s0")
    # the Booked apps: the APK, and its native libraries laid beside it under lib/arm64, which is where the loader
    # looks for a bundled app (both APKs also store them uncompressed, so either path works)
    import zipfile
    for apk, name, pin in (LINEAGE_NEW_APPS if lineage else []):
        if hashlib.sha256(open(apk, "rb").read()).hexdigest()[:12] != pin:
            sys.exit(BAD + f"{apk} does not match its pin {pin}; rebuild or re-pin deliberately")
        with zipfile.ZipFile(apk) as z:
            if any(n.startswith("lib/") for n in z.namelist()):
                sys.exit(BAD + f"{name} carries native libraries; lay them out as the other Booked apps' are")
        put(img, cmds, apk, f"/system/product/app/{name}/{name}.apk", "0100644", "u:object_r:system_file:s0", made)
    if lineage:   # App stores & microG: the APK and its privileged permissions go together (one without the other stops boot)
        if hashlib.sha256(open(LINEAGE_APPSETUP_APK, "rb").read()).hexdigest()[:12] != LINEAGE_APPSETUP_PIN:
            sys.exit(BAD + f"{LINEAGE_APPSETUP_APK} does not match its pin {LINEAGE_APPSETUP_PIN}; rebuild or re-pin deliberately")
        put(img, cmds, LINEAGE_APPSETUP_APK, "/system/priv-app/BookedAppSetup/BookedAppSetup.apk", "0100644", "u:object_r:system_file:s0", made)
        put(img, cmds, LINEAGE_APPSETUP_XML, "/system/etc/permissions/privapp-permissions-bookedappsetup.xml", "0100644", "u:object_r:system_file:s0")
        # the browser in the Booked look, only over the Jelly it was made from
        base_jelly = f"{work}/Jelly-base.apk"
        debugfs(img, f"dump {LINEAGE_JELLY_PATH} {base_jelly}")
        if not os.path.exists(base_jelly) or hashlib.sha256(open(base_jelly, "rb").read()).hexdigest()[:12] != LINEAGE_JELLY_BASE:
            sys.exit(BAD + f"the base's {LINEAGE_JELLY_PATH} is not the Jelly {LINEAGE_JELLY_BASE} the styled one was made from; rerun tools/jelly/style_jelly.py on it and re-pin")
        if hashlib.sha256(open(LINEAGE_JELLY_APK, "rb").read()).hexdigest()[:12] != LINEAGE_JELLY_PIN:
            sys.exit(BAD + f"{LINEAGE_JELLY_APK} does not match its pin {LINEAGE_JELLY_PIN}; rebuild or re-pin deliberately")
        put(img, cmds, LINEAGE_JELLY_APK, LINEAGE_JELLY_PATH, "0100644", "u:object_r:system_file:s0")
    for apk, name in BOOKED_APPS:
        if (pixel_ui or lineage) and name in ("BookedKeyboard", "BookedReader", "BookedNotes"):
            apk = f"{CP4A_INPUTS}/{name}.apk"   # pinned in CP4A_INPUT_PINS
        if lineage and name == "BookedNotes":
            apk = NOTES_APK_LINEAGE             # pinned in NOTES_LINEAGE_PIN: no ML Kit
        put(img, cmds, apk, f"/system/product/app/{name}/{name}.apk", "0100644", "u:object_r:system_file:s0", made)
        with zipfile.ZipFile(apk) as z:
            for n in z.namelist():
                if n.startswith("lib/arm64-v8a/") and n.endswith(".so"):
                    if lineage and name == "BookedNotes" and os.path.basename(n) == NOTES_LIB_IN_APK:
                        _zi = z.getinfo(n)
                        with open(apk, "rb") as _f:
                            _f.seek(_zi.header_offset + 26); _nl, _el = struct.unpack("<HH", _f.read(4))
                        if _zi.compress_type != 0 or (_zi.header_offset + 30 + _nl + _el) % 4096:
                            sys.exit(BAD + f"{apk}: {n} is not stored and page aligned; Android cannot load it from the APK")
                        print(OK + f"BookedNotes: {NOTES_LIB_IN_APK} loads from the APK, no second copy")
                        continue
                    local = f"{work}/{name}-{os.path.basename(n)}"
                    open(local, "wb").write(z.read(n))
                    put(img, cmds, local, f"/system/product/app/{name}/lib/arm64/{os.path.basename(n)}", "0100644", "u:object_r:system_file:s0", made)
    if not exists(img, "/waveform"):
        cmds += ["mkdir /waveform", "set_inode_field /waveform mode 040755", "set_inode_field /waveform uid 0",
                 "set_inode_field /waveform gid 0", "ea_set /waveform security.selinux u:object_r:rootfs:s0"]
        made.add("/waveform")
    put(img, cmds, WAVEFORM, "/waveform/eink_waveform.wbf", "0100644", "u:object_r:rootfs:s0")
    for d, apk, _pkg in overlays:
        if pixel_ui and apk in CP4A_OVERLAY_PINS:   # CP4A: from its build folder, checked against its pin
            src = f"{BASE}/overlays/{CP4A_OVERLAY_DIRS.get(apk, d)}/build/{apk}"
            if hashlib.sha256(open(src, "rb").read()).hexdigest()[:12] != CP4A_OVERLAY_PINS[apk]:
                sys.exit(BAD + f"{src} does not match its pin {CP4A_OVERLAY_PINS[apk]}; rebuild or re-pin deliberately")
        elif lineage and apk in LINEAGE_OVERLAY_PINS:   # LineageOS base: from its build folder, checked against its pin
            src = f"{BASE}/overlays/{LINEAGE_OVERLAY_DIRS.get(apk, d)}/build/{apk}"
            if hashlib.sha256(open(src, "rb").read()).hexdigest()[:12] != LINEAGE_OVERLAY_PINS[apk]:
                sys.exit(BAD + f"{src} does not match its pin {LINEAGE_OVERLAY_PINS[apk]}; rebuild or re-pin deliberately")
        else:
            src = f"{REBAKE}/{apk}"    # as on the device (pinned)
        put(img, cmds, src, f"/system/system_ext/overlay/{apk}", "0100644", "u:object_r:system_file:s0", made)
    if pixel_ui and exists(img, "/system/system_ext/overlay/BooxOsLauncherOverlay.apk"):
        cmds.append("rm /system/system_ext/overlay/BooxOsLauncherOverlay.apk")
    # Every BOOX overlay the config enables must be one this image carries, and every one it carries must be enabled.
    import re as _re
    _cfg = open(overlay_config).read()
    _named = set(_re.findall(r'<overlay package="(com\.bookedos\.[^"]+)"', _cfg))
    _baked = {pkg for _d, _a, pkg in overlays}
    if _named != _baked:
        sys.exit(BAD + f"{overlay_config} and the overlay list disagree: config only {sorted(_named - _baked)}, baked only {sorted(_baked - _named)}")
    cfg_local = overlay_config
    print(OK + f"overlay config: {os.path.basename(overlay_config)} ({len(_named)} BOOX overlays, framework mutable)")
    put(img, cmds, cfg_local, "/system/system_ext/overlay/config/config.xml", "0100644", "u:object_r:system_file:s0", made)
    put(img, cmds, BOOTANIM, "/system/product/media/bootanimation.zip", "0100644", "u:object_r:system_file:s0", made)
    put(img, cmds, f"{BASE}/tools/epdbridge/powered_off.pgm", "/system/etc/booxos/powered_off.pgm", "0100644", "u:object_r:system_file:s0", made)   # the frame the bridge leaves on the panel at the end of a power off
    put(img, cmds, POWERED_OFF_LIGHT, "/system/etc/booxos/powered_off_light.pgm", "0100644", "u:object_r:system_file:s0", made)
    put(img, cmds, BOOXCHARGER_SH, "/system/bin/booxcharger.sh", "0100755", "u:object_r:shell_exec:s0")
    # the updater, laid out as tools/a17-updater-push.sh installs it (labels as on the device, 2026-11-11)
    put(img, cmds, UPDATER_APK, "/system/priv-app/BookedUpdater/BookedUpdater.apk", "0100644", "u:object_r:system_file:s0", made)
    put(img, cmds, f"{UPDATER_SYS}/bookedos-bootguard.sh", "/system/bin/bookedos-bootguard.sh", "0100755", "u:object_r:system_file:s0")
    put(img, cmds, EARLYGUARD, "/system/bin/bookedos-earlyguard", "0100755", "u:object_r:system_file:s0")
    put(img, cmds, f"{UPDATER_SYS}/bookedos-engine.sh", "/system/bin/bookedos-engine.sh", "0100755", "u:object_r:system_file:s0")
    put(img, cmds, f"{UPDATER_SYS}/bookedos-updater.rc", "/system/etc/init/bookedos-updater.rc", "0100644", "u:object_r:system_file:s0")
    put(img, cmds, f"{UPDATER_SYS}/sysconfig-bookedupdater.xml", "/system/etc/sysconfig/bookedupdater.xml", "0100644", "u:object_r:system_file:s0")
    put(img, cmds, f"{UPDATER_SYS}/default-permissions-bookedupdater.xml", "/system/etc/default-permissions/default-permissions-bookedupdater.xml", "0100644", "u:object_r:system_file:s0")
    put(img, cmds, f"{UPDATER_SYS}/google-os-updater.list", "/system/etc/bookedos/google-os-updater.list", "0100644", "u:object_r:system_file:s0", made)
    try:
        _ver = version_doc(_VERSION_ARG or OS_VERSION_NAME, _BUILD_ARG or (stamp[:8] + "00"), f"a17-{stamp}", lineage)
    except Exception as e:
        sys.exit(BAD + f"version.json: {e}")
    open(f"{work}/version.json", "w").write(json.dumps(_ver, indent=1) + "\n")
    put(img, cmds, f"{work}/version.json", f"{ETC_BOOKEDOS}/version.json", "0100644", "u:object_r:system_file:s0", made)
    print(OK + f"version.json: {_ver}")
    # the update channel (no-Google build): the two baked feeds, the root key, the first key list
    if lineage:
        _chan = channel_doc()
        open(f"{work}/channel.json", "w").write(json.dumps(_chan, indent=1) + "\n")
        put(img, cmds, f"{work}/channel.json", f"{ETC_BOOKEDOS}/channel.json", "0100644", "u:object_r:system_file:s0", made)
        print(OK + f"channel.json: {_chan['url']}/{IDENTITY_LINEAGE['device_id']}/{IDENTITY_LINEAGE['variant']}, feeds {', '.join(_chan['feeds'])}")
        if update_keys:
            open(f"{work}/root-1.pem", "wb").write(update_keys[0]); open(f"{work}/keys.json", "wb").write(update_keys[1])
            put(img, cmds, f"{work}/root-1.pem", f"{ETC_BOOKEDOS}/keys/root-1.pem", "0100644", "u:object_r:system_file:s0", made)
            put(img, cmds, f"{work}/keys.json", f"{ETC_BOOKEDOS}/keys.json", "0100644", "u:object_r:system_file:s0", made)
    # the patched platform apps: the device's own files on the June base (their stock oat files are left as they are,
    # as on the device), the same patches applied in place to the Pixel launcher and SystemUI on CP4A
    ui_paths = patch_platform_ui(img, cmds, work, in_place=lineage)

    print(INFO + f"running {len(cmds)} debugfs commands")
    log = debugfs(img, "\n".join(cmds), write=True)
    open(f"{work}/debugfs.log", "w").write(log)
    bad = [l for l in log.splitlines() if any(k in l for k in ("rror", "No such", "ailed", "not found"))
           and "rm: File not found" not in l and "mkdir: Ext2 directory already exists" not in l]
    for l in bad[:15]:
        print(BAD + l)

    print("\nVERIFY")
    ok = not bad
    checks = [("/system/etc/init/netbpfload.rc", "system_file", "0644"), ("/system/etc/init/netd.rc", "system_file", "0644"), ("/system/lib64/libfakeuname.so", "system_lib_file", "0644"),
              ("/system/system_ext/apex/com.android.vndk.v30.apex", "system_file", "0644"),
              ("/system/etc/selinux/mapping/30.0.cil", "sepolicy_file", "0644"),
              ("/system/etc/selinux/mapping/30.0.compat.cil", "sepolicy_file", "0644"),
              ("/system/etc/vintf/compatibility_matrix.5.xml", "system_file", "0644"),
              ("/system/etc/vintf/compatibility_matrix.device.xml", "system_file", "0644"),
              ("/system/system_ext/etc/vintf/manifest.xml", "system_file", "0644"),
              ("/system/etc/selinux/plat_sepolicy.cil", "sepolicy_file", "0644"),
              ("/system/build.prop", "system_file", "0644"),
              ("/system/product/etc/build.prop", "system_file", "0644"),
              *([] if RELEASE else [("/system/product/etc/security/adb_keys", "adb_keys_file", "0644")]),
              ("/system/bin/epdbridge", "shell_exec", "0755"),
              ("/system/bin/bpfmapmk", "bpfloader_exec", "0755"),
              ("/system/etc/init/epdbridge.rc", "system_file", "0644"),
              ("/system/bin/bootdump.sh", "shell_exec", "0755"),
              ("/system/etc/init/bootdump.rc", "system_file", "0644"),
              ("/system/bin/booxboot.sh", "shell_exec", "0755"),
              ("/system/etc/init/booxboot.rc", "system_file", "0644"),
              ("/system/bin/resetprop", "system_file", "0755"),
              ("/system/etc/booxos/pif.env", "system_file", "0644"),
              ("/system/etc/booxos/epd.override", "system_file", "0644"),
              ("/system/etc/booxos/epd.conf.default", "system_file", "0644"),
              ("/system/bin/booxtheme.sh", "shell_exec", "0755"),
              ("/system/bin/booxreading.sh", "shell_exec", "0755"),
              ("/system/etc/booxos/screen_off.gray", "system_file", "0644"),
              ("/system/priv-app/EpdSettings/EpdSettings.apk", "system_file", "0644"),
              ("/system/etc/permissions/privapp-permissions-epdsettings.xml", "system_file", "0644"),
              ("/system/etc/permissions/android.software.live_wallpaper.xml", "system_file", "0644"),
              ("/system/priv-app/BookedClock/BookedClock.apk", "system_file", "0644"),
              ("/system/etc/permissions/privapp-permissions-bookedclock.xml", "system_file", "0644"),
              ("/system/etc/sysconfig/bookedclock.xml", "system_file", "0644"),
              ("/system/etc/default-permissions/default-permissions-bookedclock.xml", "system_file", "0644"),
              ("/system/product/app/BookedReader/BookedReader.apk", "system_file", "0644"),
              ("/system/product/app/BookedNotes/BookedNotes.apk", "system_file", "0644"),
              ("/waveform/eink_waveform.wbf", "rootfs", "0644"),
              ("/system/system_ext/overlay/config/config.xml", "system_file", "0644"),
              ("/system/product/media/bootanimation.zip", "system_file", "0644"),
              ("/system/etc/booxos/powered_off_light.pgm", "system_file", "0644"),
              ("/system/bin/booxcharger.sh", "shell_exec", "0755"),
              ("/system/priv-app/BookedUpdater/BookedUpdater.apk", "system_file", "0644"),
              ("/system/bin/bookedos-bootguard.sh", "system_file", "0755"),
              ("/system/bin/bookedos-earlyguard", "system_file", "0755"),
              ("/system/bin/bookedos-engine.sh", "system_file", "0755"),
              ("/system/etc/init/bookedos-updater.rc", "system_file", "0644"),
              ("/system/etc/sysconfig/bookedupdater.xml", "system_file", "0644"),
              ("/system/etc/default-permissions/default-permissions-bookedupdater.xml", "system_file", "0644"),
              ("/system/etc/bookedos/google-os-updater.list", "system_file", "0644"),
              ("/system/etc/bookedos/version.json", "system_file", "0644"),
              ("/system/product/app/BookedKeyboard/BookedKeyboard.apk", "system_file", "0644"),
              ] + [(p, "system_file", "0644") for p in ui_paths] + \
             [(f"/system/system_ext/overlay/{apk}", "system_file", "0644") for _d, apk, _p in overlays]
    if lineage:
        checks.append(("/system/etc/permissions/bookedos.unavailable-features.xml", "system_file", "0644"))
        checks.append(("/system/etc/sysconfig/bookedos-standby.xml", "system_file", "0644"))
    if not lineage:   # Chrome ships only on the Google bases (2026-09-27); the no-Google build has none
        checks.append(("/system/product/app/Chrome/Chrome.apk.gz", "system_file", "0644"))
    # BookedNotes' native libraries: ML Kit's engine on the Google builds, ONNX Runtime on the no-Google build
    checks += [(f"/system/product/app/BookedNotes/lib/arm64/{_l}", "system_file", "0644")
               for _l in (NOTES_LIBS_LINEAGE if lineage else ("libdigitalink.so",))]
    if lineage:   # the update channel (image 1.0.1): files, labels, modes
        checks += [(f"{ETC_BOOKEDOS}/channel.json", "system_file", "0644")]
        if update_keys:
            checks += [(f"{ETC_BOOKEDOS}/keys", "system_file", "0755"), (f"{ETC_BOOKEDOS}/keys/root-1.pem", "system_file", "0644"),
                       (f"{ETC_BOOKEDOS}/keys.json", "system_file", "0644")]
    # what the updater will read, read back from the image and checked by the same rules the device and the release
    # tool apply: the identity, the channel, the keys byte for byte (and the key list signed by that root)
    _vback = debugfs(img, f"cat {ETC_BOOKEDOS}/version.json")
    try:
        _vdoc = json.loads(_vback)
        if lineage:
            release_tool().check_identity(_vdoc, "version.json in the image")
            _vok = all(_vdoc.get(k) == IDENTITY_LINEAGE[k] for k in IDENTITY_LINEAGE) and _vdoc == _ver
        else:
            _vok = _vdoc == _ver
    except Exception as e:
        print(BAD + f"version.json in the image: {e}"); _vok = False
    print((OK if _vok else BAD) + f"version.json in the image is the {'v2 identity ' + IDENTITY_LINEAGE['channel_family'] if lineage else '4-field file'}: {_vback.strip()[:160]}")
    ok &= _vok
    if lineage:
        try:
            _cdoc = json.loads(debugfs(img, f"cat {ETC_BOOKEDOS}/channel.json"))
            _cbad = check_channel(_cdoc, IDENTITY_LINEAGE) + ([] if _cdoc == channel_doc() else ["not the channel this recipe writes"])
        except Exception as e:
            _cbad = [str(e)]
        print((OK if not _cbad else BAD) + f"channel.json: {'Stable and Beta, ' + CHANNEL_URL if not _cbad else '; '.join(_cbad)}")
        ok &= not _cbad
        if update_keys:
            for _f, _want in (("keys/root-1.pem", update_keys[0]), ("keys.json", update_keys[1])):
                _got = f"{work}/readback-{os.path.basename(_f)}"
                debugfs(img, f"dump {ETC_BOOKEDOS}/{_f} {_got}")
                _same = os.path.exists(_got) and open(_got, "rb").read() == _want
                print((OK if _same else BAD) + f"{ETC_BOOKEDOS}/{_f}: {'the given bytes' if _same else 'DIFFERS from the given file'}")
                ok &= _same
            try:
                check_update_keys(f"{work}/readback-root-1.pem", f"{work}/readback-keys.json", RELEASE)
                print(OK + "the baked key list is signed by the baked root key" + (", no test key" if RELEASE else ""))
            except Exception as e:
                print(BAD + f"the baked keys: {e}"); ok = False
        elif RELEASE and NO_UPDATE_KEYS:
            print(INFO + "release without update keys (--no-update-keys): no root key baked, takes no update")
        elif RELEASE:
            print(BAD + "a release without the update keys"); ok = False
    bp_check = debugfs(img, "cat /system/build.prop")
    if re.search(r"^ro\.build\.display\.id=BookedOS (a17-|\d)", bp_check, flags=re.M) and bp_check.count("ro.build.display.id=") == 1:
        print(OK + "build.prop: one ro.build.display.id line, and it says BookedOS")
    else:
        print(BAD + "build.prop: the BookedOS build number line is missing or doubled"); ok = False
    for dest, want_label, want_mode in checks:
        st = debugfs(img, f"stat {dest}"); ea = debugfs(img, f"ea_list {dest}")
        mode_ok = f"Mode:  {want_mode}" in st; label_ok = f"u:object_r:{want_label}:s0" in ea
        size = next((l.split("Size:")[1].split()[0] for l in st.splitlines() if "Size:" in l), "?")
        print((OK if mode_ok and label_ok else BAD) + f"{dest}: {size} bytes, mode {'ok' if mode_ok else 'WRONG'}, label {'ok' if label_ok else 'WRONG'}")
        ok &= mode_ok and label_ok
    for want, path in [("setprop bpf.progs_loaded 1", "/system/etc/init/netbpfload.rc"), ("exec_start bpfloader_boox", "/system/etc/init/netbpfload.rc"), ("exec_start bpfmapmk_boox", "/system/etc/init/netbpfload.rc"), ("service bpfmapmk_boox /system/bin/bpfmapmk boox-netd-maps", "/system/etc/init/netbpfload.rc"), ("setenv LD_PRELOAD /system/lib64/libfakeuname.so", "/system/etc/init/netbpfload.rc"), ("setenv LD_PRELOAD /system/lib64/libfakeuname.so", "/system/etc/init/netd.rc"), (NETBPFLOAD_HEADER, "/system/etc/init/netbpfload.rc"), ("import /vendor/ueventd.rc", "/system/etc/ueventd.rc"),
                       ("ro.debuggable=0", "/system/build.prop"), ("persist.sys.usb.config=adb", "/system/build.prop"), ("ro.adb.secure=1\n", "/system/build.prop"), (USB_VENDOR_LINE + "\n", "/system/build.prop"), ("debug.fdsan=warn_once", "/system/build.prop"), ("persist.sys.fuse.bpf.override=false", "/system/build.prop"),
                       ("ro.control_privapp_permissions=log", "/system/product/etc/build.prop"),
                       ("<sepolicy-version>30.0</sepolicy-version>", "/system/etc/vintf/compatibility_matrix.device.xml")] + [(r, "/system/etc/selinux/plat_sepolicy.cil") for r in SU_RULES + NET_POLICY_RULES] + [(d, "/system/etc/selinux/plat_file_contexts") for d in DEV_CONTEXTS]:
        got = want in debugfs(img, f"cat {path}")
        print((OK if got else BAD) + f"{path} contains {want}"); ok &= got
    import guard_first
    _gf = guard_first.check(debugfs(img, "cat /system/etc/init/hw/init.rc"), debugfs(img, "cat /system/etc/init/apexd.rc"),
                            debugfs(img, "cat /system/etc/init/bookedos-updater.rc"))
    print((OK if _gf else BAD) + "boot guard before apexd-bootstrap (init.rc), bootstrap failure restarts (apexd.rc), watchdog started there too, neither in bookedos-updater.rc")
    ok &= _gf
    if lineage:
        _got = not exists(img, f"/system/product/app/BookedNotes/lib/arm64/{NOTES_LIB_IN_APK}")
        print((OK if _got else BAD) + f"BookedNotes: one {NOTES_LIB_IN_APK}, in the APK"); ok &= _got
        _got = not exists(img, "/system/product/app/BookedNotes/lib/arm64/libdigitalink.so")
        print((OK if _got else BAD) + "no-Google build: no ML Kit engine in BookedNotes"); ok &= _got
    for _gone in REMOVE_DIRS:
        _got = not exists(img, _gone)
        print((OK if _got else BAD) + f"{_gone} is gone"); ok &= _got
    for _d in ("/system/etc/booxos",) + (() if lineage else ("/system/etc/booxos/icons",)) + ("/system/priv-app/EpdSettings",
               "/system/priv-app/BookedClock", "/system/product/app/BookedReader",
               "/system/product/app/BookedNotes", "/system/product/app/BookedNotes/lib/arm64", "/system/system_ext/overlay/config"):
        _got = "u:object_r:system_file:s0" in debugfs(img, f"ea_list {_d}")
        print((OK if _got else BAD) + f"{_d}/ is labelled system_file (not unlabeled)"); ok &= _got
    _sem = debugfs(img, "cat /system/system_ext/etc/vintf/manifest.xml")
    _got = "<version>30</version>" in _sem.split("<system-sdk>")[0]
    print((OK if _got else BAD) + "system_ext manifest declares vendor-ndk 30"); ok &= _got
    _fcm = debugfs(img, "cat /system/etc/vintf/compatibility_matrix.5.xml")
    _at = [i for i in range(len(_fcm)) if _fcm.startswith("CONFIG_PM_AUTOSLEEP", i)]
    _got = len(_at) == 4 and ">y<" in _fcm[_at[2]:_at[2] + 120]
    print((OK if _got else BAD) + "FCM level 5: the 4.19 block accepts CONFIG_PM_AUTOSLEEP=y"); ok &= _got
    _nbrc = debugfs(img, "cat /system/etc/init/netbpfload.rc")
    absent = "exec_start bpfloader\n" not in _nbrc and "exec_start bpfloader " not in _nbrc  # bpfloader_boox is fine
    print((OK if absent else BAD) + "netbpfload.rc no longer exec_starts the bare bpfloader stub"); ok &= absent
    absent = "reboot_on_failure reboot,netd1shot-fail" not in debugfs(img, "cat /system/etc/init/netd.rc")
    print((OK if absent else BAD) + "netd.rc: netd1shot has no reboot_on_failure"); ok &= absent
    for d in removed:
        gone = not exists(img, d)
        print((OK if gone else BAD) + f"removed {d}"); ok &= gone
    import struct as _st
    _mev = f"{work}/verify_libmemevents.so"
    debugfs(img, f"dump /system/lib64/libmemevents.so {_mev}")
    _d = open(_mev, "rb").read()
    _f = memevents_ctor(_d)
    _ok = _f is not None and _st.unpack_from("<I", _d, _f[1])[0] == ARM64_RET
    print((OK if _ok else BAD) + "libmemevents.so ctor is ret (memory-events abort neutralised)"); ok &= _ok
    for _p, _k, _t, _m, _u, _g, _l in ROOT_LAYOUT:
        _got = root_entry(img, _p)
        _rok = _got == (_k, _t, _m, _u, _g, _l)
        print((OK if _rok else BAD) + f"root {_p} as on June ({_t or 'directory'})"); ok &= _rok
    _pgs = f"{work}/verify_processgroup_setup.so"
    debugfs(img, f"dump {PROCESSGROUP_SETUP} {_pgs}")
    _pd = open(_pgs, "rb").read()
    _pok = b"Retrying without" in _pd or RECURSIVEPROT not in _pd
    print((OK if _pok else BAD) + "libprocessgroup_setup.so mounts cgroup2 without memory_recursiveprot (or retries without it)"); ok &= _pok
    _cap = f"{work}/verify_tether.capex"
    debugfs(img, f"dump {LINEAGE_TETHER_PATH if lineage else TETHER_APEX_PATH} {_cap}")
    import zipfile as _zip
    _cap_ok = False
    try:
        _z = _zip.ZipFile(_cap); _names = set(_z.namelist())
        _mf = _z.read("apex_manifest.pb")
        _want_cap, _want_dig = ((TETHER_CAPEX_CP4A, TETHER_CAPEX_CP4A_DIGEST) if pixel_ui else
                                (TETHER_CAPEX_LINEAGE, None) if lineage else (TETHER_CAPEX, TETHER_CAPEX_DIGEST))
        _cap_ok = ("original_apex" in _names and (_want_dig is None or _want_dig.encode() in _mf)
                   and open(_cap, "rb").read() == open(_want_cap, "rb").read())   # LineageOS: tools/gsi/build-tethering.py checks its digest
    except Exception:
        _cap_ok = False
    if pixel_ui or lineage:
        _va = f"{work}/verify_virt.apex"
        debugfs(img, f"dump {LINEAGE_VIRT_PATH if lineage else VIRT_APEX_PATH} {_va}")
        _vok = os.path.exists(_va) and open(_va, "rb").read() == open(VIRT_APEX_LINEAGE if lineage else VIRT_APEX_CP4A, "rb").read()
        print((OK if _vok else BAD) + "virt module in place (byte-identical to tools/gsi/build-virt.py's output)"); ok &= _vok
    print((OK if _cap_ok else BAD) + f"tethering capex in place ({'cp4a' if pixel_ui else 'lineage' if lineage else 'api35c'}: byte-identical to the build, digest matches)"); ok &= _cap_ok
    # Every overlay the config names must be in the image: Android treats a named immutable overlay that is missing as
    # fatal and zygote dies in preload (the first LineageOS boot, 2026-11-15, android.gsi.overlay). Package names are
    # read from each overlay APK's manifest with aapt2.
    _cfg_pkgs = set(re.findall(r'<overlay package="([^"]+)"', debugfs(img, "cat /system/system_ext/overlay/config/config.xml")))
    _have = set()
    for _od in ("/system/overlay", "/system/product/overlay", "/system/system_ext/overlay"):
        _listing = sh(["/bin/sh", "-c", f"{DEBUGFS} -R 'ls -p {_od}' '{img}' 2>/dev/null"], ok_codes=(0, 1)).stdout
        _todo = [(_od, l.strip("/").split("/")) for l in _listing.splitlines()]
        while _todo:
            _dir, _f = _todo.pop()
            if len(_f) < 5 or _f[4] in (".", "..", ""):
                continue
            _path = f"{_dir}/{_f[4]}"
            if _f[1].startswith("04"):
                _sub = sh(["/bin/sh", "-c", f"{DEBUGFS} -R 'ls -p {_path}' '{img}' 2>/dev/null"], ok_codes=(0, 1)).stdout
                _todo += [(_path, l.strip("/").split("/")) for l in _sub.splitlines()]
            elif _f[4].endswith(".apk"):
                _loc = f"{work}/verify_overlay.apk"
                debugfs(img, f"dump {_path} {_loc}")
                _r = subprocess.run([AAPT2, "dump", "packagename", _loc], capture_output=True, text=True)
                if _r.returncode == 0:
                    _have.add(_r.stdout.strip())
                if os.path.exists(_loc):
                    os.unlink(_loc)
    _missing = sorted(_cfg_pkgs - _have)
    _ov_ok = bool(_cfg_pkgs) and not _missing
    print((OK if _ov_ok else BAD) + f"overlay config: all {len(_cfg_pkgs)} named overlays are in the image" + (f"; MISSING {_missing}" if _missing else "")); ok &= _ov_ok
    _sj = f"{work}/verify_services.jar"
    debugfs(img, f"dump {SJ_PATH} {_sj}")
    _sj_ok = False
    try:
        _zj = _zip.ZipFile(_sj)
        _sj_ok = services_getter_offset(_sj, patched=True) is not None and _zj.testzip() is None
    except Exception:
        _sj_ok = False
    _sj_ok = _sj_ok and not any(exists(img, f"/system/framework/oat/arm64/{a}") for a in ("services.odex", "services.vdex", "services.art"))
    print((OK if _sj_ok else BAD) + "services.jar: native-service getter returns false, jar CRCs valid, system services.odex/vdex/art gone"); ok &= _sj_ok
    for _p, _tools in ((PIXEL_LAUNCHER, LAUNCHER_TOOLS), (PIXEL_SYSTEMUI, SYSTEMUI_TOOLS)):
        if _p not in ui_paths:
            continue
        _l = f"{work}/verify_{os.path.basename(_p)}"
        debugfs(img, f"dump {_p} {_l}")
        _res = []
        for _t in _tools:
            _r = subprocess.run([sys.executable, "-I", f"{BASE}/tools/{_t}", _l, "--check"], capture_output=True, text=True)
            _res.append(_r.returncode == 0 and "already patched" in _r.stdout)
        _ok = all(_res) and not exists(img, _p + ".prof")
        print((OK if _ok else BAD) + f"{os.path.basename(_p)}: every patch tool finds it already patched"); ok &= _ok
    if PIXEL_SETTINGS in ui_paths:
        _l = f"{work}/verify_SettingsGoogle.apk"
        debugfs(img, f"dump {PIXEL_SETTINGS} {_l}")
        import zipfile as _zf
        _ok = b"ro.bookedos.security_patch" in _zf.ZipFile(_l).read("classes2.dex")
        print((OK if _ok else BAD) + "SettingsGoogle.apk: reads the image's own patch date (ro.bookedos.security_patch)"); ok &= _ok
    _dl = debugfs(img, "cat /system/etc/booxos/disabled.txt")
    _dwant = DISABLED_LIST_LINEAGE if lineage else DISABLED_LIST
    _ok = _dl.strip() == open(_dwant).read().strip()
    print((OK if _ok else BAD) + f"first-boot disable list: {len(_dl.splitlines())} lines, as tools/{os.path.basename(_dwant)}"); ok &= _ok
    if lineage:
        for _l in [l for l in LINEAGE_PROPS.splitlines() if l and not l.startswith("#")] + ["persist.traced.enable=0"]:
            _ok = bp_check.count("\n" + _l + "\n") == 1 and bp_check.count("\n" + _l.split("=")[0] + "=") == 1
            print((OK if _ok else BAD) + f"build.prop: {_l}, once"); ok &= _ok
        _pp = "\n" + debugfs(img, "cat /system/product/etc/build.prop") + "\n"
        for _l in [l for l in LINEAGE_PRODUCT_PROPS.splitlines() if l and not l.startswith("#")]:
            _ok = _pp.count("\n" + _l + "\n") == 1 and _pp.count("\n" + _l.split("=")[0] + "=") == 1
            print((OK if _ok else BAD) + f"product build.prop: {_l}, once"); ok &= _ok
        _ok = "service-virtualization" not in debugfs(img, "ls -p /system/framework/oat/arm64")
        print((OK if _ok else BAD) + "virtualization service: no compiled code beside the patched jar"); ok &= _ok
    if RELEASE:
        _st = debugfs(img, "stat /system/product/etc/security/adb_keys")
        _none = "File not found" in _st or "not found" in _st.lower() or "Inode:" not in _st
        print((OK if _none else BAD) + "release: no adb key trusted (/system/product/etc/security/adb_keys absent)"); ok &= _none
        _bp = debugfs(img, "cat /system/build.prop")
        _nodiag = "diag" not in _bp.split("persist.vendor.usb.config=")[1].splitlines()[0]
        print((OK if _nodiag else BAD) + "release: USB gadget is adb only (no Qualcomm diag port)"); ok &= _nodiag
        _cd = debugfs(img, "cat /system/etc/booxos/epd.conf.default")
        _noroot = "adb_root=0\n" in _cd and "adb_root=1" not in _cd
        print((OK if _noroot else BAD) + "release: seeded display settings leave rooted debugging off (adb_root=0)"); ok &= _noroot
    else:
        k2 = debugfs(img, "cat /system/product/etc/security/adb_keys").strip()
        print((OK if k2 == key else BAD) + "adb key matches this computer's key"); ok &= k2 == key
    subprocess.run([f"{E2}/e2fsck", "-f", "-y", img], capture_output=True, text=True)
    fsck = subprocess.run([f"{E2}/e2fsck", "-f", "-n", img], capture_output=True, text=True)
    last = (fsck.stdout + fsck.stderr).strip().splitlines()[-1]
    print((OK if fsck.returncode == 0 else BAD) + f"e2fsck: {last}"); ok &= fsck.returncode == 0
    st = debugfs(img, "stats")
    blocks = int(next(l.split(":")[1] for l in st.splitlines() if l.startswith("Block count")))
    free = int(next(l.split(":")[1] for l in st.splitlines() if l.startswith("Free blocks")))
    print(INFO + f"image {os.path.getsize(img):,} bytes, {blocks * 4096 / 2**20:.0f} MiB filesystem, {free * 4096 / 2**20:.0f} MiB free")
    print(OK + "PATCH COMPLETE" if ok else BAD + "PATCH HAD PROBLEMS, see " + work)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
