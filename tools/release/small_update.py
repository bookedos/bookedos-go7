#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""A small update from two finished system images: only the files that differ, as a patch for build-patch.

    python3 tools/release/small_update.py diff --old <1.1.x image> --new <1.1.y image>
    python3 tools/release/small_update.py make --old <image> --new <image> --channel-dir CH [--compile <package>]...
    python3 tools/release/small_update.py classify --channel-dir CH --build <small build> --components <components.json>
    python3 tools/release/small_update.py prove --old <image> --new <image> --channel-dir CH --build <small build>

The full update stays what everybody else gets: release it first as build N, then the small one as N + 1 with the same
name. A device on exactly the old version takes N + 1 (the updater picks the newest build that fits, and a small
update fits by its base only); every other device takes N. A device that took the full one has another base, so it is
never offered the small one afterwards.

Every entry of both images is compared: kind, mode, owner, every extended attribute, link target and content. What a
small update cannot reproduce exactly, or what must not change under a running system, is refused with the reason:
that release goes out as a full update only.
"""
import argparse, json, os, re, shutil, stat, struct, sys, tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.join(HERE, "..", "..", "bookedos-installer"))
import bookedos_release as rel   # noqa: E402
import ext4ro                    # noqa: E402

SELINUX = "security.selinux"
DIR_META = (0o755, 0, 0, {SELINUX: b"u:object_r:system_file:s0"})     # what the device gives a folder it makes
PREFIX = {1: "user.", 2: "system.posix_acl_access", 3: "system.posix_acl_default", 4: "trusted.", 6: "security.", 7: "system."}

# Never by a small update: what starts before the boot guard can undo anything, or what running programs share, so that
# old and new parts would meet before the restart.
FULL_ONLY = [(re.compile(p), why) for p, why in (
    (r"/system/bin/(init|linker|linker64|bootstrap/.*|linkerconfig|apexd|vold|servicemanager|hwservicemanager)$", "it starts before the boot guard can undo an update"),
    (r"/system/etc/(selinux|init)/", "the security rules and start-up scripts are read before the boot guard runs"),
    (r"/system/(system_ext|product)/etc/(selinux|init)/", "the security rules and start-up scripts are read before the boot guard runs"),
    (r"/system/lib(64)?/", "running programs share these libraries"),
    (r"/system/(system_ext/)?apex/", "a module belongs to a whole system"),
    (r"/system/(system_ext/|product/)?framework/", "every running app shares the framework"),
    (r".*(bootguard|earlyguard).*", "it is the boot guard itself"),
)]
# The one exception. Until 1.1.16 the early guard could not undo a small update at all: it never took the read-only mark off
# the system's device (found 2027-01-01, shown on a 1.1.16 image 2027-01-02). The guard that runs at the restart is the one
# the small update put there, so the update carries the mended one, switched before every other file. A small update that
# would leave a device with the old guard is refused: a start that fails would restart for ever.
GUARD, MENDED = "/system/bin/bookedos-earlyguard", b"/dev/.bookedos-root"


def xattrs(fs, node):
    """{name: bytes} of an inode, from the inode's own space and its attribute block"""
    out = {}

    def entries(buf, p, base, end):
        while p + 16 <= end and struct.unpack_from("<I", buf, p)[0]:
            nlen, idx, off, inum, size = struct.unpack_from("<BBHII", buf, p)
            if inum or base + off + size > len(buf):
                raise rel.Refused(f"inode {node.ino}: an extended attribute this tool cannot read")
            if idx not in PREFIX:
                raise rel.Refused(f"inode {node.ino}: an extended attribute of unknown kind {idx}")
            out[PREFIX[idx] + buf[p + 16:p + 16 + nlen].decode()] = bytes(buf[base + off:base + off + size])
            p += (nlen + 16 + 3) & ~3

    if fs.inode_size > 128:
        start = 128 + struct.unpack_from("<H", node.raw, 0x80)[0]
        if start + 4 <= fs.inode_size and struct.unpack_from("<I", node.raw, start)[0] == 0xEA020000:
            entries(node.raw, start + 4, start + 4, fs.inode_size)
    if node.file_acl:
        block = fs.read_block(node.file_acl)
        if struct.unpack_from("<I", block, 0)[0] != 0xEA020000:
            raise rel.Refused(f"inode {node.ino}: its attribute block is damaged")
        entries(block, 32, 0, len(block))
    return out


class Image:
    def __init__(self, path):
        self.src = ext4ro.FileSource(path)
        self.fs = ext4ro.Ext4(self.src.read)
        self.nodes = {"/": self.fs.inode(ext4ro.ROOT_INO)}
        for p, ino, _ in self.fs.walk("/"):
            self.nodes[p] = self.fs.inode(ino)

    def meta(self, p):
        n = self.nodes[p]
        xa = xattrs(self.fs, n)
        if SELINUX in xa:
            xa[SELINUX] = xa[SELINUX].rstrip(b"\0")      # the closing zero is optional on disk: the kernel reads both alike
        return stat.S_IMODE(n.mode), n.uid, n.gid, xa

    def read(self, p):
        return self.fs.read_inode(self.nodes[p])

    def same_content(self, other, p):
        a, b = self.nodes[p], other.nodes[p]
        if a.size != b.size:
            return False
        # the same size: piece by piece, in equal pieces whatever the two files' layouts on disk are
        return all(x == y for x, y in zip(pieces(self.fs, a), pieces(other.fs, b)))


def pieces(fs, node, n=4 << 20):
    buf = bytearray()
    for c in fs.iter_data(node):
        buf += c
        while len(buf) >= n:
            yield bytes(buf[:n])
            del buf[:n]
    yield bytes(buf)


def compare(old, new):
    """(changed files, added files, deleted files, added folders, [(path, why it cannot go in a small update)])"""
    changed, added, deleted, folders, no = [], [], [], [], []
    for p in sorted(set(old.nodes) | set(new.nodes)):
        a, b = old.nodes.get(p), new.nodes.get(p)
        kind = (b or a).kind
        if p == "/lost+found" or p.startswith("/lost+found/"):
            continue
        if a is None:
            if kind == "file":
                added.append(p)
            elif kind == "dir" and new.meta(p) == DIR_META:
                folders.append(p)
            else:
                no.append((p, f"a new {kind} the device cannot make the same way"))
        elif b is None:
            if kind == "file":
                deleted.append(p)
            else:
                no.append((p, f"a {kind} is gone, which a small update cannot do"))
        elif a.kind != b.kind:
            no.append((p, f"a {a.kind} became a {b.kind}"))
        elif kind == "file":
            if old.meta(p) != new.meta(p) or not old.same_content(new, p):
                changed.append(p)
        elif old.meta(p) != new.meta(p) or (kind == "symlink" and old.read(p) != new.read(p)):
            no.append((p, f"a {kind} changed, which a small update cannot do"))
    # a new folder exists on the device only through a file in it
    for d in folders:
        if not any(f.startswith(d + "/") for f in added):
            no.append((d, "a new empty folder"))
    for p in changed + added + deleted:
        why = next((w for r, w in FULL_ONLY if r.match(p)), None)
        if p == GUARD and p in changed and MENDED in new.read(p) and MENDED not in old.read(p):
            why = None
        if why:
            no.append((p, why))
        try:
            rel.check_path(p)
        except rel.Refused as e:
            no.append((p, str(e)))
    if GUARD not in new.nodes or MENDED not in new.read(GUARD):
        no.append((GUARD, "the new system's boot guard cannot undo a small update"))
    elif GUARD in changed and min(changed + added) != GUARD:
        no.append((GUARD, "the boot guard must be the first file a small update switches"))
    for p in changed + added:
        mode, _, _, xa = new.meta(p)
        if mode & 0o7000:
            no.append((p, f"special permission bits ({mode:04o})"))
        if set(xa) != {SELINUX}:
            no.append((p, f"extended attributes a small update does not carry ({', '.join(sorted(set(xa) - {SELINUX})) or 'no label'})"))
    for p in changed:
        if new.nodes[p].links != 1 or old.nodes[p].links != 1:
            no.append((p, "a file with a second name"))
    return changed, added, deleted, folders, no


def identity(img, what):
    return rel.check_identity(rel.strict_json(img.read(rel.VERSION_FILE)), what)


def checked(a):
    old, new = Image(a.old), Image(a.new)
    vo, vn = identity(old, "the old image"), identity(new, "the new image")
    if any(vo[k] != vn[k] for k in (*rel.IDENTITY, "device")):
        raise rel.Refused("the two images are not for the same device")
    if vn["build"] <= vo["build"]:
        raise rel.Refused(f"the new image (build {vn['build']}) is not newer than the old one ({vo['build']})")
    if vo["base"] == vn["base"]:
        raise rel.Refused("both images carry the same base id: a device could not tell them apart")
    changed, added, deleted, folders, no = compare(old, new)
    print(f"{vo['name']} ({vo['build']}) to {vn['name']} ({vn['build']}): {len(changed)} changed, {len(added)} new, {len(deleted)} removed, {len(old.nodes)} entries compared")
    for word, ps in (("changed", changed), ("new", added), ("removed", deleted)):
        for p in ps:
            print(f"  {word:8} {p}" + (f"  {new.nodes[p].size:,} bytes" if p in new.nodes else ""))
    if no:
        raise rel.Refused("this release needs the full update only:\n" + "\n".join(f"  {p}: {w}" for p, w in no))
    return old, new, vo, vn, changed, added, deleted


def make(a):
    old, new, vo, vn, changed, added, deleted = checked(a)
    full = rel.load_record(a.channel_dir, vn["build"])
    if full["kind"] != "system" or full["base"] != vn["base"]:
        raise rel.Refused(f"build {vn['build']} in the channel folder is not the full update made from the new image")
    spec = {"files": {}, "delete": deleted, "compile": a.compile or []}
    with tempfile.TemporaryDirectory(dir=a.channel_dir) as tree:
        for p in sorted(set(changed + added) | {rel.VERSION_FILE}):
            mode, uid, gid, xa = new.meta(p)
            # the old identity goes in: build-patch carries its base forward and sets the new name and build
            data = (old if p == rel.VERSION_FILE else new).read(p)
            dst = tree + p
            if os.path.exists(dst):
                raise rel.Refused(f"{p}: this Mac cannot tell two names apart")
            os.makedirs(os.path.dirname(dst), exist_ok=True)
            with open(dst, "wb") as f:
                f.write(data)
            spec["files"][p] = {"mode": f"{mode:04o}", "uid": uid, "gid": gid, "label": xa[SELINUX].decode(), "op": "add" if p in added else "replace"}
        sp = os.path.join(tree, "spec.json")
        with open(sp, "w") as f:
            json.dump(spec, f)
        rec = rel.build_patch(a.channel_dir, vn["build"] + 1, vn["name"], tree, sp, base=vo["base"], ledger=a.ledger, repo=a.repo)
    rec["full_update"] = full["bundle"]["sha256"]
    rel.save_record(a.channel_dir, rec["build"], rec)
    apks = [p for p in changed + added if p.endswith(".apk") and "/overlay/" not in p]
    for p in apks:
        if not any(q.startswith(os.path.dirname(p) + "/oat/") for q in new.nodes) and not a.compile:
            print(f"  note: {p} has no compiled code beside it; name its package with --compile so it is fast at once")
    print(f"small update: build {rec['build']}, {rec['bundle']['size']:,} bytes (the full one is {full['bundle']['size']:,}), for devices on {vo['name']} only")
    prove(argparse.Namespace(old=a.old, new=a.new, channel_dir=a.channel_dir, build=rec["build"]), (old, new, vo, vn))


def prove(a, opened=None):
    """The old image's entries with the finished bundle applied must be the new image's, entry by entry, but the identity."""
    import hashlib, zipfile
    if opened is None:
        old, new = Image(a.old), Image(a.new)
        vo, vn = identity(old, "the old image"), identity(new, "the new image")
    else:
        old, new, vo, vn = opened
    rec = rel.load_record(a.channel_dir, a.build)
    path = os.path.join(rel.release_dir(a.channel_dir, a.build), rel.payload_name(rec))
    if rel.sha256_file(path) != rec["bundle"]["sha256"]:
        raise rel.Refused("the small update is not the one recorded")
    with zipfile.ZipFile(path) as z:
        listing = json.loads(z.read("bundle.json"))
        files = {e["path"]: (n, e) for n, e in enumerate(listing["files"])}
        if listing["base"] != vo["base"] or listing["build"] != a.build:
            raise rel.Refused("the small update is not for the old image")
        bad = []
        for p in sorted((set(old.nodes) | set(new.nodes) | set(files)) - {"/lost+found"}):
            n, e = files.get(p, (None, None))
            want = new.nodes.get(p)
            if e is None:
                if want is None or p not in old.nodes:
                    if want is None or want.kind != "dir" or new.meta(p) != DIR_META:
                        bad.append(p)
                elif want.kind != old.nodes[p].kind or new.meta(p) != old.meta(p) or (want.kind == "file" and not old.same_content(new, p)) or \
                        (want.kind == "symlink" and old.read(p) != new.read(p)):
                    bad.append(p)
            elif e["op"] == "delete":
                if want is not None:
                    bad.append(p)
            else:
                data = z.read(f"files/{n}")
                if hashlib.sha256(data).hexdigest() != e["sha256"] or len(data) != e["size"]:
                    bad.append(p)
                elif want is None or new.meta(p) != (int(e["mode"], 8), e["uid"], e["gid"], {SELINUX: e["label"].encode()}):
                    bad.append(p)
                elif p == rel.VERSION_FILE:
                    if json.loads(data) != {**json.loads(old.read(p)), "name": vn["name"], "build": a.build}:
                        bad.append(p)
                elif data != new.read(p):
                    bad.append(p)
    if bad:
        raise rel.Refused("the old system with the small update is NOT the new system:\n" + "\n".join("  " + p for p in bad[:40]))
    print(f"PROVED: {vo['name']} with the small update is {vn['name']}, {len(new.nodes)} entries alike; only the version file keeps its own base and build")


def classify(a):
    """The small update's files in the component ledger, on the strength of the full update's audit: every byte of them is
    a byte of that system (make proved it), but the version file, which is the old one with the new name and build."""
    small, full = rel.load_record(a.channel_dir, a.build), rel.load_record(a.channel_dir, a.build - 1)
    sha = full["bundle"]["sha256"]
    if small["kind"] != "patch" or full["kind"] != "system" or small["name"] != full["name"] or small.get("full_update") != sha:
        raise rel.Refused(f"build {a.build} is not the small update made from build {a.build - 1}")
    with open(a.components, encoding="utf-8") as f:
        comp = json.load(f)
    if comp.get("artifacts", {}).get(sha, {}).get("audited") is not True:
        raise rel.Refused(f"the full update {sha[:12]} has no audit entry yet: that one first")
    have = {(e.get("path"), e.get("sha256")) for e in comp.setdefault("files", [])}
    new = [{"path": e["path"], "sha256": e["sha256"], "licence": f"as in the audited system update {sha[:12]}", "notices": "in the system",
            "privacy_clean": True} for e in small["files"] if e["op"] != "delete" and (e["path"], e["sha256"]) not in have]
    comp["files"] += new
    rel.write_atomic(a.components, (json.dumps(comp, indent=1, ensure_ascii=False) + "\n").encode())
    print(f"{len(new)} file(s) of build {a.build} listed, from the audit of the full update {sha[:12]}")


def main(argv=None):
    ap = argparse.ArgumentParser(description="A small update from two finished system images")
    sub = ap.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("classify")
    s.add_argument("--channel-dir", required=True); s.add_argument("--build", type=int, required=True); s.add_argument("--components", required=True)
    for name in ("diff", "make", "prove"):
        s = sub.add_parser(name)
        s.add_argument("--old", required=True); s.add_argument("--new", required=True)
        if name != "diff":
            s.add_argument("--channel-dir", required=True)
        if name == "make":
            s.add_argument("--compile", action="append"); s.add_argument("--ledger", default=rel.LEDGER); s.add_argument("--repo")
        if name == "prove":
            s.add_argument("--build", type=int, required=True)
    a = ap.parse_args(argv)
    try:
        {"diff": checked, "make": make, "prove": prove, "classify": classify}[a.cmd](a)
    except (rel.Refused, ext4ro.Ext4Error) as e:
        print(f"refused: {e}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
