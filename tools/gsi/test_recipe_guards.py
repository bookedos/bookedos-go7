#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Milestone 5c: the recipe's guards refuse what they must (plan section 6, "meaningful recipe tests").
Each test feeds a real input from the June or CP4A build, then a damaged copy, and expects the guard to say no.

    python3 -I tools/gsi/test_recipe_guards.py
"""
import importlib.util, io, os, shutil, struct, subprocess, sys, tempfile, unittest, zipfile

BASE = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))   # the repository root
DFS = "/usr/local/opt/e2fsprogs/sbin/debugfs"
JUNE = f"{BASE}/downloads/gsi/a17/system.img"
CP4A = f"{BASE}/downloads/gsi/m5/cp4a-assembled.img"
TETHER_STOCK = f"{BASE}/downloads/gsi/m5/stock/com.google.android.tethering-cp4a.capex"


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    m = importlib.util.module_from_spec(spec); spec.loader.exec_module(m)
    return m


R = load("recipe", f"{BASE}/scripts/gsi/patch-aosp17.py")
T = load("tether", f"{BASE}/tools/gsi/build-tethering.py")
W = tempfile.mkdtemp(prefix="guards-")


def dump(img, path):
    local = os.path.join(W, path.strip("/").replace("/", "_") + "-" + os.path.basename(img))
    if not os.path.exists(local):
        subprocess.run([DFS, "-R", f"dump {path} {local}", img], capture_output=True)
    return local


def tool(name, apk, check=True):
    r = subprocess.run([sys.executable, "-I", f"{BASE}/tools/{name}", apk] + (["--check"] if check else []), capture_output=True, text=True)
    return r.returncode, r.stdout + r.stderr


class Memevents(unittest.TestCase):
    def test_both_builds_found(self):
        for img, vaddr in ((JUNE, 0x40ec), (CP4A, 0x4110)):
            f = R.memevents_ctor(open(dump(img, "/system/lib64/libmemevents.so"), "rb").read())
            self.assertIsNotNone(f); self.assertEqual(f[0], vaddr)

    def test_unknown_build_refused(self):
        d = bytearray(open(dump(CP4A, "/system/lib64/libmemevents.so"), "rb").read())
        # move the constructor's init_array entry somewhere unread
        e_shoff = struct.unpack_from("<Q", d, 0x28)[0]; es, n = struct.unpack_from("<HH", d, 0x3a)
        for i in range(n):
            sh = e_shoff + i * es
            if struct.unpack_from("<I", d, sh + 4)[0] == 14:
                off, size = struct.unpack_from("<QQ", d, sh + 24)
                for k in range(0, size, 8):
                    if struct.unpack_from("<Q", d, off + k)[0] == 0x4110:
                        struct.pack_into("<Q", d, off + k, 0x4114)
        self.assertIsNone(R.memevents_ctor(bytes(d)))


class ServicesJar(unittest.TestCase):
    def test_both_builds_found(self):
        self.assertEqual(R.services_getter_offset(dump(JUNE, "/system/framework/services.jar")), 0x372aac)
        self.assertEqual(R.services_getter_offset(dump(CP4A, "/system/framework/services.jar")), 0x2dfe38)

    def test_changed_getter_refused(self):
        src = dump(CP4A, "/system/framework/services.jar")
        z = zipfile.ZipFile(src); dex = bytearray(z.read("classes.dex"))
        dex[0x2dfe38] = 0x56   # iget-wide instead of iget-boolean: not the shape we read
        out = os.path.join(W, "services-bad.jar")
        with zipfile.ZipFile(out, "w") as o:
            for i in z.infolist():
                o.writestr(i, bytes(dex) if i.filename == "classes.dex" else z.read(i.filename))
        self.assertIsNone(R.services_getter_offset(out))


class PlatformUi(unittest.TestCase):
    def test_tools_accept_both_launchers_and_systemuis(self):
        for name, apk in (("patch-launcher-rotation.py", f"{BASE}/reports/Launcher3QuickStep-orig-device.apk"),
                          ("patch-launcher-drawer.py", f"{BASE}/reports/Launcher3QuickStep-patched-rotation.apk"),
                          ("patch-systemui-battery.py", f"{BASE}/reports/SystemUI-orig-device.apk"),
                          ("patch-launcher-rotation.py", dump(CP4A, R.PIXEL_LAUNCHER)),
                          ("patch-launcher-drawer.py", dump(CP4A, R.PIXEL_LAUNCHER)),
                          ("patch-systemui-battery.py", dump(CP4A, R.PIXEL_SYSTEMUI))):
            rc, out = tool(name, apk)
            self.assertEqual(rc, 0, f"{name} {os.path.basename(apk)}: {out}")

    def test_unknown_shape_refused(self):
        bad = os.path.join(W, "nexus-bad.apk")
        shutil.copyfile(dump(CP4A, R.PIXEL_LAUNCHER), bad)
        b = bytearray(open(bad, "rb").read())
        # break the inlined pull sites: no EdgeEffect.onPull + invalidate pair left in onDrag
        i = b.find(bytes.fromhex("6e30871790096e10011b0800"))
        self.assertGreater(i, 0)
        b[i:i + 2] = bytes.fromhex("6e20")
        open(bad, "wb").write(b)
        rc, out = tool("patch-launcher-drawer.py", bad)
        self.assertEqual(rc, 2, out)


class Tethering(unittest.TestCase):
    def jar(self):
        z = zipfile.ZipFile(TETHER_STOCK)
        inner = zipfile.ZipFile(io.BytesIO(z.read("original_apex")))
        fs = os.path.join(W, "teth-payload.img")
        open(fs, "wb").write(inner.read("apex_payload.img"))
        return open(dump(fs, "/javalib/service-connectivity.jar"), "rb").read()

    def test_stock_patches(self):
        new, log = T.patch_jar(self.jar())
        self.assertEqual(len([l for l in log if "->" in l]), 2)
        self.assertTrue(all("already patched" in l for l in T.patch_jar(new)[1]))

    def test_changed_method_refused(self):
        j = bytearray(self.jar())
        i = j.find(bytes.fromhex("7100581800000e00"))   # initLoopbackEventConsumer's body
        self.assertGreater(i, 0)
        j[i + 6:i + 8] = bytes.fromhex("0f00")            # no longer ends in return-void
        with self.assertRaises(SystemExit):
            T.patch_jar(bytes(j))


class Pins(unittest.TestCase):
    def test_pinned_inputs_match(self):
        import hashlib
        h = lambda p: hashlib.sha256(open(p, "rb").read()).hexdigest()
        self.assertTrue(h(R.TETHER_CAPEX_CP4A).startswith(R.TETHER_CAPEX_CP4A_SHA))
        for d, apk, _ in R.OVERLAYS_CP4A:
            if apk in R.CP4A_OVERLAY_PINS:
                d = R.CP4A_OVERLAY_DIRS.get(apk, d)
                self.assertTrue(h(f"{BASE}/overlays/{d}/build/{apk}").startswith(R.CP4A_OVERLAY_PINS[apk]), apk)
        for d, apk, _ in R.OVERLAYS_LINEAGE:
            if apk in R.LINEAGE_OVERLAY_PINS:
                d = R.LINEAGE_OVERLAY_DIRS.get(apk, d)
                self.assertTrue(h(f"{BASE}/overlays/{d}/build/{apk}").startswith(R.LINEAGE_OVERLAY_PINS[apk]), apk)
        for name, want in R.PINNED.items():
            self.assertTrue(h(f"{R.REBAKE}/{name}").startswith(want), name)
        for name, want in R.CP4A_INPUT_PINS.items():
            self.assertTrue(h(f"{R.CP4A_INPUTS}/{name}").startswith(want), name)
        self.assertTrue(h(R.UPDATER_APK).startswith(R.UPDATER_PIN), "updater")
        self.assertTrue(h(R.NOTES_APK_LINEAGE).startswith(R.NOTES_LINEAGE_PIN), "notes")
        self.assertTrue(h(R.LINEAGE_CLOCK_APK).startswith(R.LINEAGE_CLOCK_PIN), "clock")
        for apk, name, pin in R.LINEAGE_NEW_APPS:
            self.assertTrue(h(apk).startswith(pin), name)

    def test_overlay_packages_match_their_names(self):
        """every overlay the image bakes carries the package name the overlay config enables (the 2026-11-19 rename)"""
        aapt2 = R.AAPT2
        for overlays, pins, dirs in ((R.OVERLAYS_CP4A, R.CP4A_OVERLAY_PINS, R.CP4A_OVERLAY_DIRS),
                                     (R.OVERLAYS_LINEAGE, R.LINEAGE_OVERLAY_PINS, R.LINEAGE_OVERLAY_DIRS)):
            for d, apk, pkg in overlays:
                src = f"{BASE}/overlays/{dirs.get(apk, d)}/build/{apk}" if apk in pins else f"{R.REBAKE}/{apk}"
                got = subprocess.run([aapt2, "dump", "packagename", src], capture_output=True, text=True).stdout.strip()
                self.assertEqual(got, pkg, src)

    def test_overlay_configs_agree(self):
        import re
        for overlays, cfg in ((R.OVERLAYS, R.OVERLAY_CONFIG), (R.OVERLAYS_CP4A, R.OVERLAY_CONFIG_CP4A),
                              (R.OVERLAYS_LINEAGE, R.OVERLAY_CONFIG_LINEAGE)):
            named = set(re.findall(r'<overlay package="(com\.bookedos\.[^"]+)"', open(cfg).read()))
            self.assertEqual(named, {p for _d, _a, p in overlays}, cfg)


class NoGoogleTrim(unittest.TestCase):
    """The OS review of 1.1.12 (2026-12-27): what the no-Google image leaves out or keeps off, and what it must never touch."""
    NEVER = ("com.android.devicelockcontroller", "com.android.phone", "com.android.providers.telephony", "com.android.server.telecom",
             "com.android.cellbroadcastservice", "com.android.networkstack", "com.android.webview", "com.android.documentsui",
             "com.android.providers.media.module", "com.android.permissioncontroller", "com.android.systemui", "com.android.settings",
             "org.lineageos.setupwizard", "org.lineageos.lineagesettings")

    def names(self):
        return [l.split(None, 1)[1].strip() for l in open(R.DISABLED_LIST_LINEAGE).read().splitlines()
                if l.strip() and not l.lstrip().startswith("#")]

    def test_keep_off_list_names_only_known_kinds_once(self):
        lines = [l for l in open(R.DISABLED_LIST_LINEAGE).read().splitlines() if l.strip() and not l.lstrip().startswith("#")]
        self.assertTrue(all(l.split()[0] in ("package", "component") and len(l.split()) == 2 for l in lines), lines)
        self.assertEqual(len(lines), len(set(lines)))
        self.assertFalse([l for l in lines if "com.google." in l or "gms" in l], "a Google build's name")

    def test_keep_off_list_spares_what_android_needs(self):
        self.assertFalse([n for n in self.names() if n.split("/")[0] in self.NEVER])

    def test_no_module_is_removed(self):
        self.assertFalse([p for p in R.LINEAGE_REMOVE_DIRS + R.LINEAGE_REMOVE_FILES if "/apex/" in p])

    def test_removals_are_exact_and_once(self):
        paths = R.LINEAGE_REMOVE_DIRS + R.LINEAGE_REMOVE_FILES
        self.assertEqual(len(paths), len(set(paths)))
        self.assertFalse([p for p in paths if not p.startswith("/system/") or p.count("/") < 3 or "*" in p or ".." in p])

    def test_user_types_overlay_names_only_aosp_profiles(self):
        """an unknown name or base type in this file stops Android's start (UserTypeFactory)"""
        import xml.etree.ElementTree as ET
        root = ET.parse(f"{BASE}/overlays/booxos-lineage-framework/res/xml/config_user_types.xml").getroot()
        self.assertEqual(root.tag, "user-types")
        self.assertEqual([(e.tag, dict(e.attrib)) for e in root],
                         [("profile-type", {"name": f"android.os.usertype.profile.{n}", "enabled": "0"}) for n in ("MANAGED", "PRIVATE")])

    def test_doze_is_on(self):
        out = subprocess.run([R.AAPT2, "dump", "resources", f"{BASE}/overlays/booxos-lineage-framework/build/BooxOsLineageFrameworkOverlay.apk"],
                             capture_output=True, text=True).stdout.splitlines()
        val = lambda n: next(out[i + 1].split()[-1] for i, l in enumerate(out) if l.endswith(n))
        self.assertEqual((val("bool/config_enableAutoPowerModes"), val("bool/config_enableMultiUserUI"),
                          val("integer/config_multiuserMaximumUsers")), ("true", "false", "1"))


class UpdateChannel(unittest.TestCase):
    """image 1.0.1: the v2 identity, the baked channel, the update keys (plan 1.1, 1.2, 1.5)"""
    FIX = f"{BASE}/apps/updater/core/src/test/resources/release-fixture"

    def test_identity(self):
        v = R.version_doc("1.0.1", "2026112001", "a17-20261120-0800", True)
        self.assertEqual(v, {"schema": 2, "name": "1.0.1", "build": 2026112001, "base": "a17-20261120-0800", "device": "Go7",
                             "device_id": "go7", "variant": "lineage", "channel_family": "go7-lineage"})
        self.assertEqual(R.version_doc("17.2.0", 2026111440, "a17-x", False), {"name": "17.2.0", "build": 2026111440, "base": "a17-x", "device": "Go7"})
        with self.assertRaises(Exception):
            R.version_doc("1.0.1", 2026112001, "bad base with spaces", True)

    def test_channel_is_what_the_updater_reads(self):
        c = R.channel_doc()
        self.assertEqual(c, {"schema": 2, "url": "https://ota.bookedos.dev/v2", "feeds": ["go7-lineage-stable", "go7-lineage-beta"],
                             "default": "go7-lineage-stable"})
        self.assertEqual(R.check_channel(c, R.IDENTITY_LINEAGE), [])
        # the updater's own fixture channel (written by the release tool) is the same file
        import json
        self.assertEqual(json.load(open(f"{self.FIX}/channel.json")), c)
        self.assertTrue(R.check_channel(dict(c, feeds=["go7-google-stable"], default="go7-google-stable"), R.IDENTITY_LINEAGE))
        self.assertTrue(R.check_channel(dict(c, url="http://ota.bookedos.dev/v2"), R.IDENTITY_LINEAGE))
        self.assertTrue(R.check_channel(dict(c, default="go7-lineage-nightly"), R.IDENTITY_LINEAGE))

    def keys(self, tmp, root_name="root-1"):
        rel = R.release_tool()
        key = os.path.join(tmp, f"{root_name}.key.pem")
        subprocess.run(["openssl", "ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", key], check=True, capture_output=True)
        pub = os.path.join(tmp, f"{root_name}.pub.pem"); open(pub, "wb").write(rel.public_pem(key))
        rkey = os.path.join(tmp, "release-1.key.pem")
        subprocess.run(["openssl", "ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", rkey], check=True, capture_output=True)
        rpub = os.path.join(tmp, "release-1.pub.pem"); open(rpub, "wb").write(rel.public_pem(rkey))
        chan = os.path.join(tmp, "channel")
        rel.keys_init(chan, key, rpub)
        return key, pub, rel.site_path(chan, rel.KEYS_OBJ)

    def test_real_keys_pass_a_release(self):
        with tempfile.TemporaryDirectory() as tmp:
            _key, pub, kj = self.keys(tmp)
            pem, data, summary = R.check_update_keys(pub, kj, True)
            self.assertIn(b"PUBLIC KEY", pem); self.assertEqual(data, open(kj, "rb").read()); self.assertIn("serial 1", summary)

    def test_test_keys_refused_in_a_release(self):
        root, kj = f"{self.FIX}/test-root.pub.pem", f"{self.FIX}/v2/keys.json"
        R.check_update_keys(root, kj, False)                       # a development image may trust them
        with self.assertRaises(Exception):
            R.check_update_keys(root, kj, True)
        with tempfile.TemporaryDirectory() as tmp:                # the same test key under another file name
            renamed = os.path.join(tmp, "root-1.pub.pem"); shutil.copyfile(root, renamed)
            with self.assertRaisesRegex(Exception, "test key"):
                R.check_update_keys(renamed, kj, True)

    def test_wrong_root_and_private_key_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            key, pub, kj = self.keys(tmp)
            with self.assertRaises(Exception):                    # the fixture's list is not signed by this root
                R.check_update_keys(pub, f"{self.FIX}/v2/keys.json", False)
            with self.assertRaisesRegex(Exception, "private key"):
                R.check_update_keys(key, kj, False)

    def test_release_image_named_from_identity(self):
        self.assertEqual(os.path.relpath(R.release_image_path("1.0.1"), BASE),
                         "downloads/gsi/release/go7-bookedos-1.0.1/go7-bookedos-1.0.1-system.img")


if __name__ == "__main__":
    unittest.main(verbosity=2)
