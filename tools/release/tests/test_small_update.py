# SPDX-License-Identifier: AGPL-3.0-only
"""Small updates from two images, on little ext4 images made here. Run: python3 -m unittest discover -s tools/release/tests"""
import contextlib, io, json, os, subprocess, sys, tempfile, unittest

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import bookedos_release as br   # noqa: E402
import small_update as su       # noqa: E402

SBIN = os.path.dirname(br.DEBUGFS)
LABEL = "u:object_r:system_file:s0"


def version(name, build, base):
    return json.dumps({"schema": 2, "name": name, "build": build, "base": base, "device": "Go7", "device_id": "go7", "variant": "lineage", "channel_family": "go7-lineage"})


GUARD = "system/bin/bookedos-earlyguard"
OLD = {GUARD: "guard /dev/.bookedos-root", "system/bin/epdbridge": "daemon v1", "system/etc/a.conf": "same", "system/app/Old/Old.apk": "old", "system/app/Old/readme": "stays",
       "system/lib64/libc.so": "libc", "system/etc/bookedos/version.json": version("1.1.15", 15, "base-15")}
NEW = {**OLD, "system/bin/epdbridge": "daemon v2, longer", "system/etc/bookedos/version.json": version("1.1.16", 16, "base-16")}


class SmallUpdateTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.dir = self.tmp.name
        self.chan = os.path.join(self.dir, "channel")
        self.n = 0

    def image(self, files, extra=(), labels=None):
        self.n += 1
        tree, img = os.path.join(self.dir, f"t{self.n}"), os.path.join(self.dir, f"{self.n}.img")
        for p, text in files.items():
            os.makedirs(os.path.dirname(os.path.join(tree, p)), exist_ok=True)
            with open(os.path.join(tree, p), "w") as f:
                f.write(text)
        subprocess.run([f"{SBIN}/mke2fs", "-q", "-t", "ext4", "-O", "^has_journal,^metadata_csum,^64bit", "-I", "256", "-b", "4096", "-d", tree, img, "8M"], check=True, capture_output=True)
        cmds = []
        for d, ds, fs in os.walk(tree):
            at = d[len(tree):]
            for p in ([at] if at else []) + [f"{at}/{f}" for f in fs]:
                cmds += [f"set_inode_field {p} uid 0", f"set_inode_field {p} gid 0", f"set_inode_field {p} mode {'040755' if os.path.isdir(tree + p) else '0100644'}",
                         f"ea_set {p} security.selinux {(labels or {}).get(p, LABEL)}\\000"]
        r = subprocess.run([br.DEBUGFS, "-w", "-f", "/dev/stdin", img], input="\n".join(cmds + list(extra)) + "\n", capture_output=True, text=True)
        self.assertEqual(r.returncode, 0, r.stderr)
        return img

    def run_tool(self, cmd, old, new, *more):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            rc = su.main([cmd, "--old", old, "--new", new, *more])
        return rc, out.getvalue() + err.getvalue()

    def full(self, build=16, base="base-16"):
        os.makedirs(br.release_dir(self.chan, build), exist_ok=True)
        br.save_record(self.chan, build, {"schema": 2, "kind": "system", "build": build, "base": base, "name": "1.1.16", "bundle": {"size": 800, "sha256": "f" * 64}})

    def make(self, old, new, *more):
        self.full()
        return self.run_tool("make", old, new, "--channel-dir", self.chan, "--ledger", os.path.join(self.dir, "ledger.json"), *more)

    def test_only_what_differs_goes_in_and_the_result_is_the_new_system(self):
        new = {k: v for k, v in NEW.items() if k != "system/app/Old/Old.apk"}
        new["system/app/Fresh/Fresh.apk"] = "fresh"
        old, new = self.image(OLD), self.image(new)
        rc, out = self.make(old, new)
        self.assertEqual(rc, 0, out)
        self.assertIn("PROVED", out)
        rec = br.load_record(self.chan, 17)
        self.assertEqual({f["path"]: f["op"] for f in rec["files"]},
                         {"/system/bin/epdbridge": "replace", "/system/app/Fresh/Fresh.apk": "add", "/system/app/Old/Old.apk": "delete", "/system/etc/bookedos/version.json": "replace"})
        # the same name as the full update, one build higher, and the OLD base: only a device on the old version fits
        self.assertEqual((rec["name"], rec["build"], rec["base"]), ("1.1.16", 17, "base-15"))

    def test_a_label_with_or_without_its_closing_zero_is_the_same_label(self):
        # the real images have none (2027-01-01: the first trial was refused over it)
        bare = ["ea_set /system/etc/a.conf security.selinux " + LABEL]
        rc, out = self.make(self.image(OLD), self.image(NEW, bare))
        self.assertEqual(rc, 0, out)
        self.assertNotIn("a.conf", out)
        self.assertIn("PROVED", out)

    def test_a_changed_label_or_owner_alone_is_a_change(self):
        old = self.image(OLD)
        for new in (self.image(NEW, labels={"/system/etc/a.conf": "u:object_r:shell_exec:s0"}), self.image(NEW, ["set_inode_field /system/etc/a.conf gid 2000"])):
            rc, out = self.run_tool("diff", old, new)
            self.assertEqual(rc, 0, out)
            self.assertIn("changed  /system/etc/a.conf", out)

    def test_what_a_small_update_cannot_do_is_refused_and_writes_nothing(self):
        old = self.image(OLD)
        cases = {
            "running programs share": self.image({**NEW, "system/lib64/libc.so": "libc v2"}),
            "start-up scripts": self.image({**NEW, "system/etc/init/x.rc": "service"}),
            "boot guard itself": self.image({**NEW, "system/bin/bookedos-bootguard.sh": "x"}),
            "is the boot guard itself": self.image({**NEW, GUARD: "guard /dev/.bookedos-root, rewritten"}),
            "cannot undo a small update": self.image({**NEW, GUARD: "guard that never lifts the mark"}),
            "special permission bits": self.image(NEW, ["set_inode_field /system/bin/epdbridge mode 0104755"]),
            "security.capability": self.image(NEW, ["ea_set /system/bin/epdbridge security.capability abc"]),
            "a new symlink": self.image(NEW, ["symlink /system/bin/sh2 sh"]),
            "a dir changed": self.image(NEW, ["set_inode_field /system/etc mode 040700"]),
            "a new empty folder": self.image(NEW, ["mkdir /system/void", "set_inode_field /system/void mode 040755", f"ea_set /system/void security.selinux {LABEL}\\000"]),
            "a dir is gone": self.image({k: v for k, v in NEW.items() if "/Old/" not in k}),
            "not a path under /system": self.image({**NEW, "other.txt": "x"}),
        }
        for why, new in cases.items():
            with self.subTest(why):
                rc, out = self.make(old, new)
                self.assertEqual(rc, 1, out)
                self.assertIn(why, out)
                self.assertFalse(os.path.exists(br.release_dir(self.chan, 17)))

    def test_a_device_with_the_guard_that_cannot_undo_gets_the_mended_one_first(self):
        broken = {GUARD: "guard that never lifts the mark"}
        old = self.image({**OLD, **broken})
        rc, out = self.make(old, self.image(NEW))
        self.assertEqual(rc, 0, out)
        self.assertEqual(br.load_record(self.chan, 17)["files"][0]["path"], "/" + GUARD)
        # left on the old guard, or with a file switched before the mended one: no small update
        for new, why in (({**NEW, **broken}, "cannot undo a small update"), ({**NEW, "system/app/Old/Old.apk": "v2"}, "must be the first file")):
            rc, out = self.run_tool("diff", old, self.image(new))
            self.assertEqual(rc, 1, out)
            self.assertIn(why, out)

    def test_images_a_device_could_not_tell_apart_or_an_older_one_are_refused(self):
        old = self.image(OLD)
        self.assertIn("same base id", self.run_tool("diff", old, self.image({**NEW, "system/etc/bookedos/version.json": version("1.1.16", 16, "base-15")}))[1])
        self.assertIn("is not newer", self.run_tool("diff", self.image(NEW), old)[1])

    def test_its_files_are_listed_only_on_the_full_updates_audit(self):
        self.assertEqual(self.make(self.image(OLD), self.image(NEW))[0], 0)
        comp = os.path.join(self.dir, "components.json")
        rec = br.load_record(self.chan, 17)
        bundle = os.path.join(br.release_dir(self.chan, 17), br.payload_name(rec))

        def classify(artifacts):
            with open(comp, "w") as f:
                json.dump({"schema": 1, "files": [], "artifacts": artifacts}, f)
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                return su.main(["classify", "--channel-dir", self.chan, "--build", "17", "--components", comp])
        self.assertEqual(classify({}), 1)
        with self.assertRaises(br.Refused):
            br.promotion_gate(bundle, rec["bundle"]["sha256"], "patch", comp)
        self.assertEqual(classify({"f" * 64: {"audited": True}}), 0)
        self.assertEqual(br.promotion_gate(bundle, rec["bundle"]["sha256"], "patch", comp), ["/system/bin/epdbridge", "/system/etc/bookedos/version.json"])

    def test_prove_finds_a_bundle_made_from_something_else(self):
        old, new = self.image(OLD), self.image(NEW)
        self.assertEqual(self.make(old, new)[0], 0)
        other = self.image({**NEW, "system/etc/a.conf": "not the same"})
        rc, out = self.run_tool("prove", old, other, "--channel-dir", self.chan, "--build", "17")
        self.assertEqual(rc, 1)
        self.assertIn("/system/etc/a.conf", out)


if __name__ == "__main__":
    unittest.main()
