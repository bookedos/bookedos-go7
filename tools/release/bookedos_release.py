#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""
BookedOS release tool: turns a tested set of files into a signed update the devices can take
(docs/specs/UPDATES.md). Python 3 standard library plus the openssl command; nothing else. Whole-system payloads are
compressed with the standard library's zstd (Python 3.14 and later) or, failing that, the zstd command.

A channel folder holds the private work and, under site/, exactly what is public (the R2 bucket behind
ota.bookedos.dev mirrors site/ object for object):

    <channel-dir>/releases/<build>/<device_id>-bookedos-<version>-patch.zip | -system.img.zst   the payload, named
                                                                 from the identity (tools/release/release_names.py)
    <channel-dir>/releases/<build>/notes.md                      what the update says about itself
    <channel-dir>/releases/<build>/record.json                   how it was built, the approval, the device test
    <channel-dir>/site.json                                      the root public key(s); whether this is a test site
    <channel-dir>/site/v2/keys.json                              the key list (root-signed envelope)
    <channel-dir>/site/v2/keys/<serial>.json                     every key list by serial (never changed)
    <channel-dir>/site/v2/<device_id>/<variant>/<feed>.json      a feed (release-signed envelope), such as go7-lineage-stable
    <channel-dir>/site/v2/<device_id>/<variant>/feeds/<feed>.<serial>.json    every feed by serial (never changed)
    <channel-dir>/site/v2/<device_id>/<variant>/releases/<build>/...          payloads and notes, never changed

The permanent release ledger (tools/release/ledger.json, private) records every build number and payload hash ever
finalized. It survives withdraw and prune: a number is never used again and other bytes are never published under it.

One release:

    build-patch   make the bundle from a staged tree (tree/system/...) and a file-metadata spec; the installed v2
                  identity is carried forward, only name and build change
    build-system  or: a whole system from an ext4 image, checked raw, then compressed (zstd, window at most 8 MiB)
    draft-notes   list what changed since the previous release, for the notes to be written from
    approve       record the approval of those notes, in the approver's own words
    stage-test    put the candidate on a test site, signed with a test key, for the test device (serve, adb reverse)
    record-test   record that this exact payload was installed on the test device and passed (or that the owner waived it)
    finalize      add it to a feed: refuses without an approval of the notes as they are now, a passing test of the
                  payload as it is now, or a build number the ledger already holds for other bytes

Feeds and keys:

    keys-init     the first key list: root signs, naming release-1
    keys-add      rotation step 1: root signs a key list with a new release key active beside the old
    resign        rotation step 2: every feed re-signed with the new key (and checked)
    keys-retire   rotation step 3: root signs a key list retiring the old key (refused while a feed still needs it)
    init-feed     a signed empty feed
    renew         the same releases, new issued/expires, serial + 1 (run it at least every few weeks)
    withdraw      an offer removed, serial + 1; its payload stays while anything references it
    prune         payloads no live feed references are deleted from site/ (the ledger keeps them)

Out:

    publish       site/ to the store in a safe order: payloads (never overwritten, read back by hash), the
                  serial-named envelopes, then each fixed name by one conditional overwrite (ETag precondition)
    verify        check site/ as it is here (signatures, roles, payloads); with --remote <url>, the public host:
                  exact bytes, GET/HEAD, ranges, a resumed download, cache and robots headers
    serve         site/ over HTTP for the rehearsal (from the device: adb reverse), with the production headers
    keygen-test   a TEST key pair, only in a test fixtures folder or a temp folder
    make-fixture  a small signed site for the Kotlin engine's cross-test

No private key is ever created or kept by this tool (but the test ones): each command that signs is handed its path.
"""
import argparse, base64, datetime, hashlib, hmac, http.server, io, json, os, re, shutil, subprocess, sys, tempfile, urllib.error, urllib.parse, urllib.request, zipfile
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import release_names   # noqa: E402  every release file's name, from the identity (go7-bookedos-1.0.2-patch.zip)

DEBUGFS = "/usr/local/opt/e2fsprogs/sbin/debugfs"

# Each file format has its own version: they change at different times.
BUNDLE_SCHEMA = 1      # bundle.json inside a patch (PatchBundle.SCHEMA on the device)
FEED_SCHEMA = 2        # a feed's signed bytes (Feed.SCHEMA)
KEYS_SCHEMA = 1        # the key list's signed bytes (KeyDoc.SCHEMA)
ENVELOPE = 1           # the envelope around both (Envelope.VERSION)
VERSION_SCHEMA = 2     # /system/etc/bookedos/version.json, the v2 identity
RECORD_SCHEMA = 2      # releases/<build>/record.json
LEDGER_SCHEMA = 1
SITE_SCHEMA = 1
COMPONENTS_SCHEMA = 1

DEVICE = "Go7"
HOST = "https://ota.bookedos.dev"
FEED_DAYS = 45
FEED_WARN = 512 << 10
FEED_MAX = 900 << 10
ZSTD_WINDOW_MAX = 8 << 20          # the device's decoder refuses a larger window
OWN_DIR = "/system/.bookedos"
STAGED = ".bookedos-new"
VERSION_FILE = "/system/etc/bookedos/version.json"
LEDGER = os.path.join(os.path.dirname(os.path.abspath(__file__)), "ledger.json")
SEGMENT = re.compile(r"[A-Za-z0-9._+@=,-]+\Z")
LABEL = re.compile(r"u:object_r:[a-z0-9_]+:s0\Z")
MODE = re.compile(r"0[0-7]{3}\Z")
NAME = re.compile(r"[0-9A-Za-z][0-9A-Za-z._-]{0,39}\Z")
ID = re.compile(r"[a-z0-9][a-z0-9-]{0,31}\Z")
FEED_NAME = re.compile(r"[a-z0-9][a-z0-9-]{0,63}\Z")
KEY_ID = re.compile(r"[a-z0-9][a-z0-9._-]{0,39}\Z")
PACKAGE = re.compile(r"[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+\Z")
DEFAULTS = {"mode": "0644", "uid": 0, "gid": 0, "label": "u:object_r:system_file:s0"}
EM_DASH = "\u2014"
IMMUTABLE = "public, max-age=31536000, immutable"
MUTABLE = "no-cache"
ROBOTS = "noindex, nofollow, noarchive, nosnippet, noimageindex"


# Plan 8.2: Google's own tethering module never reaches a BookedOS device through our channel. Our tethering is the
# project-built one (tools/gsi/build-tethering.py), signed with our APEX key; identity is read from inside the APEX
# (apex_manifest.pb name, apex_pubkey), never from a file name.
TETHER_MODULE = "com.android.tethering"
PROJECT_TETHER_KEY_SHA1 = "123da96d3b7899505f8808fde9b79e58bc117208"
APEX_FILE = re.compile(r"\.c?apex$")


def apex_identity(data):
    """(module name, SHA-1 of apex_pubkey) of an .apex or .capex given as bytes"""
    try:
        z = zipfile.ZipFile(io.BytesIO(data))
        if "original_apex" in z.namelist():
            z = zipfile.ZipFile(io.BytesIO(z.read("original_apex")))
        mf, key = z.read("apex_manifest.pb"), z.read("apex_pubkey")
    except (zipfile.BadZipFile, KeyError) as e:
        raise Refused(f"not a readable APEX ({e})")
    i, name = 0, None
    while i < len(mf):                                  # protobuf: field 1 = name
        tag = mf[i]; i += 1
        if tag & 7 == 2:
            n = s = 0
            while True:
                c = mf[i]; i += 1; n |= (c & 0x7f) << s; s += 7
                if c < 0x80:
                    break
            if tag >> 3 == 1:
                name = mf[i:i + n].decode(errors="replace")
                break
            i += n
        elif tag & 7 == 0:
            while mf[i] & 0x80:
                i += 1
            i += 1
        else:
            break
    if not name:
        raise Refused("APEX manifest has no module name")
    return name, hashlib.sha1(key).hexdigest()


def check_module(path, data):
    """Refuses a tethering module that is not ours, whatever the file is called."""
    name, key = apex_identity(data)
    if name == TETHER_MODULE and key != PROJECT_TETHER_KEY_SHA1:
        raise Refused(f"{path}: a tethering module signed with key {key[:12]}, not the project key: refused (plan 8.2)")
    return name, key


class Refused(Exception):
    """The tool will not do this; the message says why."""


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def utcnow(now=None):
    return (now or datetime.datetime.now(datetime.timezone.utc)).replace(microsecond=0)


def stamp(t):
    return t.astimezone(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def now():
    return stamp(utcnow())


def parse_time(s):
    return datetime.datetime.strptime(s, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=datetime.timezone.utc)


def write_atomic(path, data):
    os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
    tmp = path + ".tmp"
    with open(tmp, "wb") as f:
        f.write(data)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)


def dump(obj):
    return (json.dumps(obj, indent=1, ensure_ascii=False) + "\n").encode("utf-8")


def strict_json(data):
    """JSON with a key given twice refused, as the device's reader does."""
    def pairs(items):
        d = {}
        for k, v in items:
            if k in d:
                raise Refused(f"key {k!r} given twice")
            d[k] = v
        return d
    try:
        return json.loads(data, object_pairs_hook=pairs)
    except ValueError as e:
        raise Refused(f"not JSON ({e})")


def release_dir(channel_dir, build):
    return os.path.join(channel_dir, "releases", str(build))


def load_record(channel_dir, build):
    p = os.path.join(release_dir(channel_dir, build), "record.json")
    if not os.path.isfile(p):
        raise Refused(f"build {build} has no record: run build-patch first")
    with open(p) as f:
        return json.load(f)


def save_record(channel_dir, build, record):
    write_atomic(os.path.join(release_dir(channel_dir, build), "record.json"), (json.dumps(record, indent=1) + "\n").encode())


def check_path(path):
    """The same rules the device applies (PatchBundle.checkPath): a plain file path under /system."""
    if len(path) > 512 or not path.startswith("/system/"):
        raise Refused(f"{path!r} is not a path under /system")
    for part in path[1:].split("/"):
        if part in (".", "..") or not SEGMENT.match(part):
            raise Refused(f"{path!r} has a part that is not allowed")
    if path == OWN_DIR or path.startswith(OWN_DIR + "/") or path.endswith(STAGED):
        raise Refused(f"{path!r} is kept for the update engine")


# ---------------------------------------------------------------- keys and signatures (openssl)

def openssl(*args, data=None):
    r = subprocess.run(["openssl", *args], input=data, capture_output=True)
    if r.returncode != 0:
        raise Refused("openssl " + " ".join(args[:2]) + " failed: " + r.stderr.decode(errors="replace").strip())
    return r.stdout


def public_pem(key_path):
    return openssl("ec", "-in", key_path, "-pubout")


def pub_der(pub_pem):
    return openssl("pkey", "-pubin", "-outform", "DER", data=pub_pem)


def pem_from_der(der):
    b = base64.b64encode(der).decode()
    return ("-----BEGIN PUBLIC KEY-----\n" + "\n".join(b[i:i + 64] for i in range(0, len(b), 64)) + "\n-----END PUBLIC KEY-----\n").encode()


def fingerprint(pub_pem):
    """SHA-256 of the SubjectPublicKeyInfo, as the device names a key (Verifier.fingerprint)."""
    return hashlib.sha256(pub_der(pub_pem)).hexdigest()


def signature_ok(data, sig, pub_pem):
    with tempfile.TemporaryDirectory() as tmp:
        paths = {}
        for name, b in (("d", data), ("s", sig), ("p", pub_pem)):
            paths[name] = os.path.join(tmp, name)
            with open(paths[name], "wb") as f:
                f.write(b)
        r = subprocess.run(["openssl", "dgst", "-sha256", "-verify", paths["p"], "-signature", paths["s"], paths["d"]], capture_output=True)
        return r.returncode == 0 and b"Verified OK" in r.stdout


def sign(data, key_path):
    with tempfile.TemporaryDirectory() as tmp:
        m, s = os.path.join(tmp, "m"), os.path.join(tmp, "s")
        with open(m, "wb") as f:
            f.write(data)
        openssl("dgst", "-sha256", "-sign", key_path, "-out", s, m)
        with open(s, "rb") as f:
            return f.read()


def envelope(doc, key_path):
    """The one file a feed or key list travels in. The signature is checked here before anything is written."""
    data = dump(doc)
    sig = sign(data, key_path)
    pub = public_pem(key_path)
    if not signature_ok(data, sig, pub):
        raise Refused("the new signature did not verify; nothing was written")
    env = {"envelope": ENVELOPE, "key": fingerprint(pub), "signed": base64.b64encode(data).decode(), "sig": base64.b64encode(sig).decode()}
    return (json.dumps(env, indent=1) + "\n").encode()


def open_envelope(data, trusted):
    """(fingerprint, signed bytes, parsed doc) of an envelope signed by one of [trusted] (fingerprint -> PEM)."""
    env = strict_json(data)
    if not isinstance(env, dict) or env.get("envelope") != ENVELOPE:
        raise Refused("not an envelope this tool understands")
    fp = env.get("key")
    if fp not in trusted:
        raise Refused(f"signed by key {str(fp)[:16]}, which is not trusted for this file")
    try:
        signed, sig = base64.b64decode(env["signed"], validate=True), base64.b64decode(env["sig"], validate=True)
    except (KeyError, ValueError, TypeError):
        raise Refused("the envelope is malformed")
    if not signature_ok(signed, sig, trusted[fp]):
        raise Refused("the signature does not verify")
    return fp, signed, strict_json(signed)


def check_keys_doc(doc):
    if not isinstance(doc, dict) or doc.get("schema") != KEYS_SCHEMA or doc.get("kind") != "keys":
        raise Refused("not a key list")
    if not isinstance(doc.get("serial"), int) or doc["serial"] < 1:
        raise Refused("key list: bad serial")
    active = {}
    for k in doc.get("release_keys", []):
        pem = pem_from_der(base64.b64decode(k["key"]))
        fp = fingerprint(pem)
        if k.get("fingerprint", fp) != fp or not KEY_ID.match(k.get("id", "")):
            raise Refused("key list: a release key entry is wrong")
        active[fp] = pem
    if not active or set(active) & set(doc.get("retired", [])):
        raise Refused("key list: no active key, or a key both active and retired")
    return active


def key_ids(doc):
    return {k["id"]: fingerprint(pem_from_der(base64.b64decode(k["key"]))) for k in doc["release_keys"]}


# ---------------------------------------------------------------- the v2 identity

IDENTITY = ("device_id", "variant", "channel_family")


def check_identity(v, where="version.json"):
    """The v2 identity contract: schema 2, name, build, base, device, device_id, variant, channel_family."""
    if not isinstance(v, dict) or v.get("schema") != VERSION_SCHEMA:
        raise Refused(f"{where} is not a v2 identity (schema {VERSION_SCHEMA} with device_id, variant, channel_family): an image from before 1.0.1 cannot be the base of a release")
    for k in ("name", "base", "device"):
        if not isinstance(v.get(k), str) or not NAME.match(v[k]):
            raise Refused(f"{where}: bad {k}")
    if not isinstance(v.get("build"), int) or v["build"] < 1:
        raise Refused(f"{where}: bad build")
    for k in IDENTITY:
        if not isinstance(v.get(k), str) or not ID.match(v[k]):
            raise Refused(f"{where}: bad or missing {k}")
    return v


# ---------------------------------------------------------------- the release ledger

def load_ledger(path=None):
    path = path or LEDGER
    if not os.path.isfile(path):
        return {"schema": LEDGER_SCHEMA, "builds": {}}
    with open(path) as f:
        led = json.load(f)
    if led.get("schema") != LEDGER_SCHEMA:
        raise Refused(f"{path}: not a release ledger this tool understands")
    return led


def save_ledger(path, led):
    write_atomic(path or LEDGER, (json.dumps(led, indent=1, sort_keys=True) + "\n").encode())


def ledger_check(led, build, sha256):
    """Refuses a build number the ledger holds for other bytes."""
    e = led["builds"].get(str(build))
    if e and e["sha256"] != sha256:
        raise Refused(f"build {build} was finalized before with other bytes ({e['sha256'][:12]}): a build number is never used again")
    return e


def ledger_max_in_feed(led, feed):
    return max([int(b) for b, e in led["builds"].items() if feed in e.get("feeds", {})] or [0])


# ---------------------------------------------------------------- build-patch

def build_patch(channel_dir, build, name, tree, spec_path, identity=None, repo=None, base=None, ledger=None):
    """
    A patch bundle. Its version.json is the installed v2 identity carried forward with only name and build changed
    (base stays the image's: patches are cumulative since the base image). The identity comes from the tree's own
    system/etc/bookedos/version.json (copied from the base image), or from [identity] (a path to one).
    """
    if build < 1:
        raise Refused("build must be 1 or more")
    if not NAME.match(name):
        raise Refused(f"bad name: {name!r}")
    if ledger and str(build) in load_ledger(ledger)["builds"]:
        raise Refused(f"build {build} is in the release ledger already: a change needs a new build number")
    spec = {}
    if spec_path:
        with open(spec_path) as f:
            spec = json.load(f)
    unknown = set(spec) - {"defaults", "files", "delete", "compile"}
    if unknown:
        raise Refused(f"spec: unknown field(s) {sorted(unknown)}")
    defaults = {**DEFAULTS, **spec.get("defaults", {})}
    per_file = spec.get("files", {})
    deletes = spec.get("delete", [])
    compile_list = spec.get("compile", [])
    for p in compile_list:
        if not PACKAGE.match(p):
            raise Refused(f"spec: {p!r} is not a package name")

    rdir = release_dir(channel_dir, build)
    earlier = load_record(channel_dir, build) if os.path.isfile(os.path.join(rdir, "record.json")) else {}
    if earlier.get("finalized"):
        raise Refused(f"build {build} is already released; a change needs a new build number")

    if not os.path.isdir(os.path.join(tree, "system")):
        raise Refused(f"{tree} has no system/ folder: stage files as <tree>/system/...")
    content = {}                                    # device path -> file on this Mac, or bytes
    for folder, dirs, files in os.walk(os.path.join(tree, "system")):
        dirs.sort()
        for fn in sorted(files):
            if fn == ".DS_Store":
                continue
            full = os.path.join(folder, fn)
            if os.path.islink(full) or not os.path.isfile(full):
                raise Refused(f"{full} is not a plain file (links are not supported in a patch)")
            content["/" + os.path.relpath(full, tree).replace(os.sep, "/")] = full
    # the installed identity, carried forward
    if VERSION_FILE in content:
        with open(content[VERSION_FILE], "rb") as f:
            installed = check_identity(strict_json(f.read()), "the tree's version.json")
    elif identity:
        with open(identity, "rb") as f:
            installed = check_identity(strict_json(f.read()), identity)
    else:
        raise Refused(f"no installed identity: put the base image's version.json at tree{VERSION_FILE}, or pass --identity")
    if base is not None and base != installed["base"]:
        raise Refused(f"the base given ({base}) is not the installed image's base ({installed['base']})")
    if build <= installed["build"]:
        raise Refused(f"build {build} is not above the base image's build {installed['build']}")
    version = {**installed, "name": name, "build": build}
    content[VERSION_FILE] = (json.dumps(version, indent=1) + "\n").encode()
    for p in per_file:
        if p not in content:
            raise Refused(f"spec: {p} is not in the tree")
    for p in deletes:
        if p in content:
            raise Refused(f"spec: {p} is both in the tree and in delete")

    entries = []
    for path in sorted(set(content) | set(deletes)):
        check_path(path)
        if path in deletes:
            entries.append({"path": path, "op": "delete"})
            continue
        meta = {**defaults, **per_file.get(path, {})}
        unknown = set(meta) - {"mode", "uid", "gid", "label", "op"}
        if unknown:
            raise Refused(f"spec: {path}: unknown field(s) {sorted(unknown)}")
        op = meta.get("op", "replace")
        if op not in ("add", "replace"):
            raise Refused(f"spec: {path}: op must be add or replace")
        if not MODE.match(str(meta["mode"])):
            raise Refused(f"spec: {path}: mode must look like 0644 (no setuid bits)")
        if not LABEL.match(meta["label"]):
            raise Refused(f"spec: {path}: bad SELinux label")
        for k in ("uid", "gid"):
            if not isinstance(meta[k], int) or not 0 <= meta[k] <= 99999:
                raise Refused(f"spec: {path}: bad {k}")
        src = content[path]
        if isinstance(src, bytes):
            data = src
        else:
            with open(src, "rb") as f:
                data = f.read()
        if APEX_FILE.search(path):
            check_module(path, data)
        entries.append({"path": path, "op": op, "mode": meta["mode"], "uid": meta["uid"], "gid": meta["gid"], "label": meta["label"],
                        "sha256": hashlib.sha256(data).hexdigest(), "size": len(data), "_data": data})
    # a path that is also a folder of another path cannot be applied
    paths = {e["path"] for e in entries}
    for p in paths:
        d = p.rsplit("/", 1)[0]
        while len(d) > len("/system"):
            if d in paths:
                raise Refused(f"{d} is listed as a file and is also a folder of {p}")
            d = d.rsplit("/", 1)[0]

    listing = {"schema": BUNDLE_SCHEMA, "kind": "patch", "build": build, "base": installed["base"],
               "files": [{k: v for k, v in e.items() if k != "_data"} for e in entries]}
    if compile_list:
        listing["compile"] = compile_list
    os.makedirs(rdir, exist_ok=True)
    payload_file = file_name(version, name, "patch")
    bundle = os.path.join(rdir, payload_file)
    buf = io.BytesIO()
    # fixed order, dates and attributes: the same input always gives the same bytes
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as z:
        def add(arc, data):
            info = zipfile.ZipInfo(arc, date_time=(1980, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = 0o644 << 16
            z.writestr(info, data)
        add("bundle.json", json.dumps(listing, indent=1).encode())
        for n, e in enumerate(entries):
            if e["op"] != "delete":
                add(f"files/{n}", e["_data"])
    write_atomic(bundle, buf.getvalue())

    record = {"schema": RECORD_SCHEMA, "kind": "patch", "name": name, "build": build, "base": installed["base"], "device": installed["device"],
              "identity": {k: version[k] for k in IDENTITY}, "payload_file": payload_file,
              "bundle": {"sha256": sha256_file(bundle), "size": os.path.getsize(bundle)},
              "files": [{"path": e["path"], "op": e["op"], "sha256": e.get("sha256", "")} for e in entries],
              "built_at": now(), "git": git_head(repo)}
    # A rebuild keeps what was recorded before. Each stays honest by itself: the approval is tied to the notes' hash,
    # the device test to the bundle's hash, so a test of other bytes no longer counts at finalize.
    for kept in ("approval", "test"):
        if kept in earlier:
            record[kept] = earlier[kept]
    save_record(channel_dir, build, record)
    return record


def file_name(identity, version, kind):
    """a release file's name from its identity (release_names.release_file), refused rather than guessed"""
    try:
        return release_names.release_file(identity, version, kind)
    except (ValueError, KeyError) as e:
        raise Refused(f"no release file name for {version!r}: {e}")


def payload_name(rec):
    """the payload's file name in releases/<build>/, named from the identity: go7-bookedos-1.0.2-patch.zip for a patch,
    go7-bookedos-1.0.1-system.img.zst for a whole system (records made before 2026-11-19 say bundle.zip)"""
    return rec.get("payload_file", "bundle.zip")


SPARE_BYTES = 2700 * 1048576   # the M3 spare (docs/specs/UPDATES.md)


def check_image_modules(image):
    """Every APEX in a system image's module folders passes check_module; the image must carry a tethering module."""
    found = False
    with tempfile.TemporaryDirectory() as work:
        for d in ("/system/apex", "/system/system_ext/apex", "/system/product/apex"):
            r = subprocess.run([DEBUGFS, "-R", f'ls -p "{d}"', image], capture_output=True, text=True)
            for line in r.stdout.splitlines():
                parts = line.strip("/").split("/")
                if len(parts) < 5 or not APEX_FILE.search(parts[4]):
                    continue
                local = os.path.join(work, "m")
                subprocess.run([DEBUGFS, "-R", f'dump "{d}/{parts[4]}" "{local}"', image], capture_output=True)
                with open(local, "rb") as f:
                    name, _ = check_module(f"{d}/{parts[4]}", f.read())
                found |= name == TETHER_MODULE
    if not found:
        raise Refused("the image has no tethering module")


def zstd_window(frame_start):
    """The window a zstd frame asks for (bytes), from its header; None when it is not a zstd frame."""
    if len(frame_start) < 6 or frame_start[:4] != b"\x28\xb5\x2f\xfd":
        return None
    fhd = frame_start[4]
    if fhd & 0x20:                                   # single segment: the window is the whole content
        fcs = {0: 1, 1: 2, 2: 4, 3: 8}[fhd >> 6]
        did = {0: 0, 1: 1, 2: 2, 3: 4}[fhd & 3]
        raw = frame_start[5 + did:5 + did + fcs]
        size = int.from_bytes(raw, "little") + (256 if fcs == 2 else 0)
        return size
    w = frame_start[5]
    base = 1 << (10 + (w >> 3))
    return base + (base // 8) * (w & 7)


FIELD_DECODER = os.path.join(os.path.dirname(os.path.abspath(__file__)), "field-decoder")
ZSTD_LEVELS = (19, 18, 17, 16, 15)   # tried in turn until the decoder in the field unpacks the result


def _java_home():
    """A JDK to run the field decoder with (javac and java), or None."""
    homes = [os.environ.get("JAVA_HOME"), "/Applications/Android Studio.app/Contents/jbr/Contents/Home"]
    on_path = shutil.which("javac")
    if on_path and not on_path.startswith("/usr/bin/"):      # macOS keeps a stub there that only asks for a download
        homes.append(os.path.dirname(os.path.dirname(os.path.realpath(on_path))))
    elif on_path and sys.platform != "darwin":
        homes.append(os.path.dirname(os.path.dirname(os.path.realpath(on_path))))
    for h in homes:
        if h and os.path.isfile(os.path.join(h, "bin", "javac")) and os.path.isfile(os.path.join(h, "bin", "java")):
            return h
    return None


_field_classes = None


def field_unpack(zst):
    """
    Unpacks a payload with the zstd decoder exactly as devices in the field carry it (tools/release/field-decoder, the
    copy shipped up to 1.1.7), read as the engine reads it. Returns (size, sha256). That decoder cannot read a frame
    whose block header falls on the last three bytes of its full input buffer (2026-12-05, the first 1.1.8: "The new
    system cannot be unpacked" on the device), and a device can only take the fixed decoder through an update it
    can unpack, so every system payload is tried here before it is recorded.
    """
    global _field_classes
    home = _java_home()
    if home is None:
        raise Refused("no Java to try the payload on the field decoder with: set JAVA_HOME to a JDK")
    if _field_classes is None:
        d = tempfile.mkdtemp(prefix="field-decoder-")
        srcs = [os.path.join(r, f) for r, _, fs in os.walk(FIELD_DECODER) for f in fs if f.endswith(".java")]
        r = subprocess.run([os.path.join(home, "bin", "javac"), "-nowarn", "-d", d] + srcs, capture_output=True)
        if r.returncode != 0:
            raise Refused("the field decoder does not compile: " + r.stderr.decode(errors="replace").strip()[-400:])
        _field_classes = d
    r = subprocess.run([os.path.join(home, "bin", "java"), "-cp", _field_classes, "FieldUnpack", zst], capture_output=True)
    words = r.stdout.decode(errors="replace").strip().split(None, 2)
    if r.returncode != 0 or len(words) != 3 or words[0] != "OK":
        raise Refused("the decoder in the field cannot unpack this payload: " + " ".join(words[1:])[:300])
    return int(words[1]), words[2]


def compress_system(image, out):
    """
    The raw image as one zstd frame (window 8 MiB, checksum), read back by the decoder devices in the field carry
    (field_unpack). Level 19 first; when that decoder cannot read the result, the next level down gives other block
    boundaries. Returns (size, sha256, unpacked_size, unpacked_sha256).
    """
    last = None
    for level in ZSTD_LEVELS:
        got = _compress_system(image, out, level)
        try:
            back = field_unpack(out)
        except Refused as e:
            if "cannot unpack" not in str(e):
                os.remove(out)
                raise
            last = e
            print(f"level {level}: {e}; trying the next level")
            os.remove(out)
            continue
        if back != (got[2], got[3]):
            os.remove(out)
            raise Refused("the decoder in the field unpacks this payload to other bytes")
        return got
    raise last


def _compress_system(image, out, level=19):
    """One zstd frame at [level], streamed, then read back: the window is checked and the unpacked bytes hashed again."""
    raw_size, raw_sha = os.path.getsize(image), sha256_file(image)
    tmp = out + ".tmp"
    try:
        from compression import zstd as z            # Python 3.14+
    except ImportError:
        z = None
    if z is not None:
        P = z.CompressionParameter
        c = z.ZstdCompressor(options={P.compression_level: level, P.window_log: 23, P.checksum_flag: 1})
        with open(image, "rb") as src, open(tmp, "wb") as dst:
            for block in iter(lambda: src.read(1 << 20), b""):
                dst.write(c.compress(block))
            dst.write(c.flush())
        d = z.ZstdDecompressor()
        h, n = hashlib.sha256(), 0
        with open(tmp, "rb") as f:
            for block in iter(lambda: f.read(1 << 20), b""):
                piece = d.decompress(block)
                h.update(piece); n += len(piece)
        back = (n, h.hexdigest())
    else:
        r = subprocess.run(["zstd", "-q", "-f", f"-{level}", "--zstd=wlog=23", "--no-content-size", "-o", tmp, image], capture_output=True)
        if r.returncode != 0:
            raise Refused("zstd failed: " + r.stderr.decode(errors="replace").strip())
        p = subprocess.Popen(["zstd", "-q", "-d", "-c", tmp], stdout=subprocess.PIPE)
        h, n = hashlib.sha256(), 0
        for block in iter(lambda: p.stdout.read(1 << 20), b""):
            h.update(block); n += len(block)
        p.wait()
        back = (n, h.hexdigest())
    if back != (raw_size, raw_sha):
        os.remove(tmp)
        raise Refused("the compressed image does not unpack to the same bytes")
    with open(tmp, "rb") as f:
        window = zstd_window(f.read(32))
    if window is None or window > ZSTD_WINDOW_MAX:
        os.remove(tmp)
        raise Refused(f"the compressed image asks for a window of {window} bytes; the device reads at most {ZSTD_WINDOW_MAX}")
    os.replace(tmp, out)
    return os.path.getsize(out), sha256_file(out), raw_size, raw_sha


def build_system(channel_dir, build, image, device=DEVICE, repo=None, ledger=None):
    """
    A whole-system release from an ext4 image. The raw image is checked first (whole sectors, at most the spare, ext4,
    its own v2 identity, the APEX inputs), then compressed into releases/<build>/<name>-system.img.zst; the record keeps the
    compressed size and hash and the raw (unpacked) size and hash the device checks before it arms the boot guard.
    """
    size = os.path.getsize(image)
    if size > SPARE_BYTES or size % 512:
        raise Refused(f"the image is {size} bytes; a system release is whole sectors and at most {SPARE_BYTES}")
    with open(image, "rb") as f:
        f.seek(1080)
        if f.read(2) != b"\x53\xef":
            raise Refused("the image is not ext4")
    if ledger and str(build) in load_ledger(ledger)["builds"]:
        raise Refused(f"build {build} is in the release ledger already: a change needs a new build number")
    r = subprocess.run([DEBUGFS, "-R", f"cat {VERSION_FILE}", image], capture_output=True)
    try:
        v = check_identity(strict_json(r.stdout), f"the image's {VERSION_FILE}")
    except Refused as e:
        raise Refused(f"the image has no readable v2 identity: {e}")
    if v["build"] != build:
        raise Refused(f"the image's version.json says build {v['build']}, not {build}")
    if v["device"] != device:
        raise Refused(f"the image is for {v['device']}, not {device}")
    check_image_modules(image)
    earlier = {}
    try:
        earlier = load_record(channel_dir, build)
    except Refused:
        pass
    if earlier.get("finalized"):
        raise Refused(f"build {build} is already released; a change needs a new build number")
    rdir = release_dir(channel_dir, build)
    os.makedirs(rdir, exist_ok=True)
    payload_file = file_name(v, v["name"], "system")
    zsize, zsha, usize, usha = compress_system(image, os.path.join(rdir, payload_file))
    record = {"schema": RECORD_SCHEMA, "kind": "system", "name": v["name"], "build": build, "base": v["base"], "device": device,
              "identity": {k: v[k] for k in IDENTITY}, "payload_file": payload_file,
              "bundle": {"sha256": zsha, "size": zsize}, "unpacked": {"sha256": usha, "size": usize},
              "source": os.path.abspath(image), "built_at": now(), "git": git_head(repo)}
    for kept in ("approval", "test"):
        if kept in earlier and earlier.get("bundle", {}).get("sha256") == record["bundle"]["sha256"]:
            record[kept] = earlier[kept]
    save_record(channel_dir, build, record)
    return record


def git_head(repo):
    if not repo:
        return None
    r = subprocess.run(["git", "-C", repo, "rev-parse", "HEAD"], capture_output=True, text=True)
    return r.stdout.strip() if r.returncode == 0 else None


# ---------------------------------------------------------------- draft-notes

def previous_record(channel_dir, build, device):
    best = None
    root = os.path.join(channel_dir, "releases")
    for d in os.listdir(root) if os.path.isdir(root) else []:
        if not d.isdigit() or int(d) >= build:
            continue
        try:
            r = load_record(channel_dir, int(d))
        except Refused:
            continue
        if r.get("finalized") and r.get("device") == device and (best is None or r["build"] > best["build"]):
            best = r
    return best


def draft_notes(channel_dir, build, repo=None):
    """What changed since the previous released build, as text for the notes to be written from."""
    rec = load_record(channel_dir, build)
    prev = previous_record(channel_dir, build, rec["device"])
    out = [f"Changes in {rec['name']} (build {build}, base {rec['base']})"]
    now_files = {f["path"]: f for f in rec.get("files", [])}
    if rec.get("kind") == "system":
        out.append(f"A whole system image ({rec['bundle']['size']} bytes): written into the spare, swapped in at the restart. "
                   "Not compared file by file; describe what the new system brings.")
        before = {}
    elif prev is None:
        out.append("No earlier release in this channel: everything in the bundle is new to the devices.")
        before = {}
    elif prev["base"] != rec["base"]:
        out.append(f"The previous release ({prev['name']}, build {prev['build']}) was for base {prev['base']}: not compared file by file.")
        before = {}
    else:
        out.append(f"Compared with {prev['name']} (build {prev['build']}).")
        before = {f["path"]: f for f in prev.get("files", [])}
    added = sorted(p for p in now_files if p not in before and now_files[p]["op"] != "delete")
    changed = sorted(p for p in now_files if p in before and now_files[p]["sha256"] != before[p]["sha256"] and now_files[p]["op"] != "delete")
    removed = sorted(p for p in now_files if now_files[p]["op"] == "delete" and (p not in before or before[p]["op"] != "delete"))
    same = sorted(p for p in now_files if p in before and now_files[p]["sha256"] == before[p]["sha256"])
    for title, items in (("New in this bundle", added), ("Changed", changed), ("Removed from the device", removed)):
        out.append(f"\n{title}: {len(items)}")
        out += [f"  {p}" for p in items]
    out.append(f"\nCarried over unchanged: {len(same)}")
    if repo and prev and prev.get("git") and rec.get("git"):
        r = subprocess.run(["git", "-C", repo, "log", "--no-merges", "--format=%h %s", f"{prev['git']}..{rec['git']}"], capture_output=True, text=True)
        if r.returncode == 0:
            lines = r.stdout.strip().splitlines()
            out.append(f"\nCommits since the previous release: {len(lines)}")
            out += [f"  {l}" for l in lines]
    out.append(f"\nWrite the notes in {os.path.join(release_dir(channel_dir, build), 'notes.md')}: what a reader will notice, in plain words.")
    text = "\n".join(out) + "\n"
    write_atomic(os.path.join(release_dir(channel_dir, build), "changes.txt"), text.encode())
    return text


# ---------------------------------------------------------------- approve, record-test

def read_notes(channel_dir, build):
    p = os.path.join(release_dir(channel_dir, build), "notes.md")
    if not os.path.isfile(p):
        raise Refused(f"no notes yet: write {p}")
    with open(p, encoding="utf-8") as f:
        notes = f.read().strip()
    if not notes:
        raise Refused("the notes are empty")
    if EM_DASH in notes:
        raise Refused("the notes contain an em dash; use a comma, a colon or a new sentence")
    return notes


def approve(channel_dir, build, text, by="owner"):
    rec = load_record(channel_dir, build)
    if rec.get("finalized"):
        raise Refused(f"build {build} is already released")
    if not text or not text.strip():
        raise Refused("the approval needs the approver's own words")
    notes = read_notes(channel_dir, build)
    rec["approval"] = {"text": text.strip(), "by": by, "at": now(), "notes_sha256": hashlib.sha256(notes.encode()).hexdigest()}
    save_record(channel_dir, build, rec)
    return rec


def record_test(channel_dir, build, device, result, detail=""):
    rec = load_record(channel_dir, build)
    if rec.get("finalized"):
        raise Refused(f"build {build} is already released")
    if result not in ("pass", "fail", "waived"):
        raise Refused("result must be pass, fail or waived")
    if result == "waived" and not detail.strip():
        raise Refused("a waived test needs the owner's own words in --detail")
    bundle = os.path.join(release_dir(channel_dir, build), payload_name(rec))
    rec["test"] = {"device": device, "result": result, "detail": detail, "at": now(), "bundle_sha256": sha256_file(bundle)}
    save_record(channel_dir, build, rec)
    return rec


# ---------------------------------------------------------------- the site: key list, feeds

def site_dir(channel_dir):
    return os.path.join(channel_dir, "site")


def site_info(channel_dir):
    p = os.path.join(channel_dir, "site.json")
    if not os.path.isfile(p):
        raise Refused(f"{channel_dir} has no site.json: run keys-init first")
    with open(p) as f:
        info = json.load(f)
    if info.get("schema") != SITE_SCHEMA:
        raise Refused("site.json is not understood")
    return info


def roots(info):
    return {fingerprint(p.encode()): p.encode() for p in info["roots"]}


KEYS_OBJ = "v2/keys.json"


def keys_serial_obj(serial):
    return f"v2/keys/{serial}.json"


def feed_obj(device_id, variant, feed):
    return f"v2/{device_id}/{variant}/{feed}.json"


def feed_serial_obj(device_id, variant, feed, serial):
    return f"v2/{device_id}/{variant}/feeds/{feed}.{serial}.json"


def site_path(channel_dir, obj):
    return os.path.join(site_dir(channel_dir), *obj.split("/"))


def read_obj(channel_dir, obj):
    p = site_path(channel_dir, obj)
    if not os.path.isfile(p):
        return None
    with open(p, "rb") as f:
        return f.read()


def write_immutable(channel_dir, obj, data):
    """A serial-named object: written once; the same name never gets other bytes."""
    have = read_obj(channel_dir, obj)
    if have is not None and have != data:
        raise Refused(f"{obj} exists with other bytes: a serial is never reused")
    if have is None:
        write_atomic(site_path(channel_dir, obj), data)


def current_keys(channel_dir):
    """(doc, active {fp: pem}, envelope bytes) of the key list on site/, checked against the root key(s)."""
    data = read_obj(channel_dir, KEYS_OBJ)
    if data is None:
        raise Refused("no key list yet: run keys-init")
    _, _, doc = open_envelope(data, roots(site_info(channel_dir)))
    return doc, check_keys_doc(doc), data


def check_test_key(channel_dir, key, what):
    test_key = os.path.basename(key).startswith("test-")
    test_site = site_info(channel_dir).get("test", False) if os.path.isfile(os.path.join(channel_dir, "site.json")) else test_key
    if test_key and not test_site:
        raise Refused(f"a test key signs only in a test site ({what})")


def write_keys(channel_dir, doc, root_key):
    info = site_info(channel_dir)
    pub = public_pem(root_key)
    if fingerprint(pub) not in roots(info):
        raise Refused("this is not the site's root key: a key list is signed by the root key only")
    check_keys_doc(doc)
    env = envelope(doc, root_key)
    write_immutable(channel_dir, keys_serial_obj(doc["serial"]), env)
    write_atomic(site_path(channel_dir, KEYS_OBJ), env)
    return doc


def keys_doc(serial, keys, retired, t, expires_days=None):
    doc = {"schema": KEYS_SCHEMA, "kind": "keys", "serial": serial, "issued": stamp(t)}
    if expires_days:
        doc["expires"] = stamp(t + datetime.timedelta(days=expires_days))
    doc["release_keys"] = [{"id": i, "fingerprint": fingerprint(pem), "key": base64.b64encode(pub_der(pem)).decode()} for i, pem in keys]
    doc["retired"] = sorted(retired)
    return doc


def keys_init(channel_dir, root_key, release_pub, release_id="release-1", now_t=None):
    """The first key list: root signs, release-1 active. Also writes site.json with the root's public key."""
    if read_obj(channel_dir, KEYS_OBJ) is not None or os.path.isfile(os.path.join(channel_dir, "site.json")):
        raise Refused("this channel folder has a key list already: rotate with keys-add, resign, keys-retire")
    if not KEY_ID.match(release_id):
        raise Refused("bad key id")
    test = os.path.basename(root_key).startswith("test-")
    os.makedirs(channel_dir, exist_ok=True)
    write_atomic(os.path.join(channel_dir, "site.json"), dump({"schema": SITE_SCHEMA, "roots": [public_pem(root_key).decode()], "test": test}))
    with open(release_pub, "rb") as f:
        pem = f.read()
    return write_keys(channel_dir, keys_doc(1, [(release_id, pem)], [], utcnow(now_t)), root_key)


def keys_add(channel_dir, root_key, release_pub, release_id, now_t=None):
    """Rotation step 1: the new release key active beside the old ones. No feed changes, so every feed stays readable."""
    doc, active, _ = current_keys(channel_dir)
    with open(release_pub, "rb") as f:
        pem = f.read()
    if fingerprint(pem) in active or fingerprint(pem) in doc["retired"]:
        raise Refused("that key is already in the key list")
    if release_id in key_ids(doc) or not KEY_ID.match(release_id):
        raise Refused(f"bad or used key id {release_id!r}")
    keys = [(k["id"], pem_from_der(base64.b64decode(k["key"]))) for k in doc["release_keys"]] + [(release_id, pem)]
    return write_keys(channel_dir, keys_doc(doc["serial"] + 1, keys, doc["retired"], utcnow(now_t)), root_key)


def keys_retire(channel_dir, root_key, release_id, now_t=None):
    """
    Rotation step 3: [release_id] retired. Refused while any feed on site/ is still signed by it, so the key list never
    gets ahead of the feeds (after any stopped step every feed is still readable).
    """
    doc, active, _ = current_keys(channel_dir)
    ids = key_ids(doc)
    if release_id not in ids:
        raise Refused(f"{release_id} is not an active key")
    fp = ids[release_id]
    if len(ids) < 2:
        raise Refused("that is the only active key: add its successor and re-sign the feeds first")
    for obj in site_feeds(channel_dir):
        signer, _, _ = open_envelope(read_obj(channel_dir, obj), active)
        if signer == fp:
            raise Refused(f"{obj} is still signed by {release_id}: run resign with the new key first")
    keys = [(k["id"], pem_from_der(base64.b64decode(k["key"]))) for k in doc["release_keys"] if k["id"] != release_id]
    return write_keys(channel_dir, keys_doc(doc["serial"] + 1, keys, set(doc["retired"]) | {fp}, utcnow(now_t)), root_key)


def site_feeds(channel_dir):
    """The fixed feed objects on site/: v2/<device_id>/<variant>/<feed>.json."""
    out = []
    v2 = os.path.join(site_dir(channel_dir), "v2")
    for dev in sorted(os.listdir(v2)) if os.path.isdir(v2) else []:
        if not os.path.isdir(os.path.join(v2, dev)) or dev == "keys":
            continue
        for var in sorted(os.listdir(os.path.join(v2, dev))):
            d = os.path.join(v2, dev, var)
            if not os.path.isdir(d):
                continue
            for fn in sorted(os.listdir(d)):
                if fn.endswith(".json") and FEED_NAME.match(fn[:-5]):
                    out.append(f"v2/{dev}/{var}/{fn}")
    return out


def find_feed(channel_dir, feed):
    found = [o for o in site_feeds(channel_dir) if o.endswith(f"/{feed}.json")]
    if not found:
        raise Refused(f"no feed {feed} yet: run init-feed")
    if len(found) > 1:
        raise Refused(f"feed {feed} exists for more than one device")
    return found[0]


def read_feed(channel_dir, obj, active=None):
    """(signer, feed dict) of a feed on site/, checked against the current key list's active keys."""
    if active is None:
        _, active, _ = current_keys(channel_dir)
    signer, _, doc = open_envelope(read_obj(channel_dir, obj), active)
    if doc.get("schema") != FEED_SCHEMA:
        raise Refused(f"{obj}: not a schema {FEED_SCHEMA} feed")
    return signer, doc


def write_feed(channel_dir, doc, key, now_t=None, out=None):
    """
    Signs a feed with [key] (an active release key), with new issued/expires, and writes the serial-named copy, then
    the fixed name. A feed above 900 KiB is refused (the device reads at most 1 MiB); above 512 KiB a warning.
    """
    check_test_key(channel_dir, key, "feeds")
    _, active, _ = current_keys(channel_dir)
    if fingerprint(public_pem(key)) not in active:
        raise Refused("this key is not an active release key in the key list")
    t = utcnow(now_t)
    doc = {**doc, "issued": stamp(t), "expires": stamp(t + datetime.timedelta(days=FEED_DAYS))}
    env = envelope(doc, key)
    if len(env) > FEED_MAX:
        raise Refused(f"the feed would be {len(env) >> 10} KiB; the limit is {FEED_MAX >> 10} KiB: withdraw old releases or shorten the notes")
    if len(env) > FEED_WARN:
        print(f"warning: the feed is {len(env) >> 10} KiB (warn at {FEED_WARN >> 10} KiB, refused above {FEED_MAX >> 10} KiB)", file=out or sys.stderr)
    write_immutable(channel_dir, feed_serial_obj(doc["device_id"], doc["variant"], doc["feed"], doc["serial"]), env)
    write_atomic(site_path(channel_dir, feed_obj(doc["device_id"], doc["variant"], doc["feed"])), env)
    return doc


def init_feed(channel_dir, feed, key, device_id="go7", variant="lineage", family=None, now_t=None):
    """A signed empty feed, serial 1. The feed's name must belong to the channel family (go7-lineage-...)."""
    family = family or f"{device_id}-{variant}"
    if not FEED_NAME.match(feed) or not feed.startswith(family + "-"):
        raise Refused(f"a feed's name starts with its channel family ({family}-)")
    if not ID.match(device_id) or not ID.match(variant):
        raise Refused("bad device_id or variant")
    if read_obj(channel_dir, feed_obj(device_id, variant, feed)) is not None:
        raise Refused(f"feed {feed} exists already")
    return write_feed(channel_dir, {"schema": FEED_SCHEMA, "feed": feed, "device_id": device_id, "variant": variant, "serial": 1, "releases": []}, key, now_t)


def release_entry(rec, notes, date, min_build=0):
    b = rec["build"]
    e = {"kind": rec["kind"], "name": rec["name"], "build": b, "base": rec["base"],
         "payload": f"releases/{b}/{payload_name(rec)}", "size": rec["bundle"]["size"], "sha256": rec["bundle"]["sha256"],
         "date": date, "notes": notes, "notes_path": f"releases/{b}/notes.md"}
    if min_build:
        e["min_build"] = min_build
    if rec["kind"] == "system":
        e.update({"compression": "zstd", "unpacked_size": rec["unpacked"]["size"], "unpacked_sha256": rec["unpacked"]["sha256"]})
    return e


def place_payload(channel_dir, doc, rec, notes):
    """Copies the payload and its notes into site/ beside the feed (a hard link where it can)."""
    base = f"v2/{doc['device_id']}/{doc['variant']}/releases/{rec['build']}"
    src = os.path.join(release_dir(channel_dir, rec["build"]), payload_name(rec))
    dst = site_path(channel_dir, f"{base}/{payload_name(rec)}")
    if os.path.isfile(dst):
        if sha256_file(dst) != rec["bundle"]["sha256"]:
            raise Refused(f"{dst} exists with other bytes")
    else:
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        try:
            os.link(src, dst)
        except OSError:
            shutil.copyfile(src, dst)
    write_immutable(channel_dir, f"{base}/notes.md", (notes + "\n").encode("utf-8"))


def finalize(channel_dir, build, key, feed, date=None, ledger=None, min_build=0, now_t=None):
    """
    Adds a release to a feed. The gates: notes approved as they are now, a passing device test of the payload as it
    is now, a build number the ledger does not hold for other bytes and above every build ever in this feed, and the
    release's identity matching the feed. The same build (same bytes) may later be added to another feed (promotion).
    """
    rec = load_record(channel_dir, build)
    obj = find_feed(channel_dir, feed)
    signer, doc = read_feed(channel_dir, obj)
    bundle = os.path.join(release_dir(channel_dir, build), payload_name(rec))
    have = sha256_file(bundle)
    if have != rec["bundle"]["sha256"]:
        raise Refused("the bundle is not the one build-patch recorded: build it again")
    notes = read_notes(channel_dir, build)
    approval = rec.get("approval")
    if not approval:
        raise Refused("the notes are not approved: run approve with the approver's words")
    if approval["notes_sha256"] != hashlib.sha256(notes.encode()).hexdigest():
        raise Refused("the notes changed after they were approved: they need approval again")
    test = rec.get("test")
    if not test:
        raise Refused("no device test is recorded: install this bundle on the test device, then run record-test")
    # waived (2027-01-01): never run on a device, and released so on the owner's own word, which the record keeps
    if test["result"] != "pass" and not (test["result"] == "waived" and (test.get("detail") or "").strip()):
        raise Refused("the recorded device test did not pass")
    if test["bundle_sha256"] != have:
        raise Refused("the bundle changed after the device test: test this bundle, then record-test again")
    ident = rec.get("identity") or {}
    if ident.get("device_id") != doc["device_id"] or ident.get("variant") != doc["variant"] or not feed.startswith(ident.get("channel_family", "?") + "-"):
        raise Refused(f"build {build} is for {ident.get('device_id')}/{ident.get('variant')}, not this feed's {doc['device_id']}/{doc['variant']}")
    led = load_ledger(ledger)
    ledger_check(led, build, have)
    if any(r["build"] == build for r in doc["releases"]):
        raise Refused(f"build {build} is already in {feed}")
    top = max([ledger_max_in_feed(led, feed)] + [r["build"] for r in doc["releases"]])
    if build <= top:
        raise Refused(f"build {build} is not above the newest build ever released in {feed} ({top}): a fix needs a higher build")
    place_payload(channel_dir, doc, rec, notes)
    new = {**doc, "serial": doc["serial"] + 1, "releases": doc["releases"] + [release_entry(rec, notes, date or datetime.date.today().isoformat(), min_build)]}
    written = write_feed(channel_dir, new, key, now_t)
    t = now()
    e = led["builds"].setdefault(str(build), {"kind": rec["kind"], "name": rec["name"], "device_id": doc["device_id"], "variant": doc["variant"],
                                               "base": rec["base"], "payload": payload_name(rec), "sha256": have, "size": rec["bundle"]["size"],
                                               "first_finalized": t, "feeds": {}})
    if rec["kind"] == "system":
        e["unpacked_sha256"] = rec["unpacked"]["sha256"]
    e["feeds"][feed] = t
    save_ledger(ledger, led)
    fin = rec.get("finalized") or {"at": t, "feeds": {}}
    fin["feeds"][feed] = written["serial"]
    rec["finalized"] = fin
    save_record(channel_dir, build, rec)
    return written


def renew(channel_dir, feed, key, now_t=None):
    """The same releases with new issued/expires and serial + 1: a quiet period never lets a feed expire."""
    _, doc = read_feed(channel_dir, find_feed(channel_dir, feed))
    return write_feed(channel_dir, {**doc, "serial": doc["serial"] + 1}, key, now_t)


def withdraw(channel_dir, feed, build, key, ledger=None, now_t=None):
    """The offer of [build] removed, serial + 1. Its payload stays on site/ until prune finds nothing referencing it."""
    _, doc = read_feed(channel_dir, find_feed(channel_dir, feed))
    if not any(r["build"] == build for r in doc["releases"]):
        raise Refused(f"build {build} is not in {feed}")
    written = write_feed(channel_dir, {**doc, "serial": doc["serial"] + 1, "releases": [r for r in doc["releases"] if r["build"] != build]}, key, now_t)
    led = load_ledger(ledger)
    if str(build) in led["builds"]:
        led["builds"][str(build)].setdefault("withdrawn", {})[feed] = now()
        save_ledger(ledger, led)
    return written


def resign(channel_dir, key, now_t=None):
    """Rotation step 2: every feed re-signed with [key] (serial + 1, same releases), each checked after."""
    done = []
    for obj in site_feeds(channel_dir):
        _, doc = read_feed(channel_dir, obj)
        done.append(write_feed(channel_dir, {**doc, "serial": doc["serial"] + 1}, key, now_t))
    _, active, _ = current_keys(channel_dir)
    want = fingerprint(public_pem(key))
    for obj in site_feeds(channel_dir):
        signer, _ = read_feed(channel_dir, obj, active)
        if signer != want:
            raise Refused(f"{obj} did not come out signed by the new key")
    return done


def referenced(channel_dir):
    """Every object a live feed on site/ points at: payloads and notes."""
    refs = set()
    for obj in site_feeds(channel_dir):
        _, doc = read_feed(channel_dir, obj)
        folder = obj.rsplit("/", 1)[0]
        for r in doc["releases"]:
            refs.add(f"{folder}/{r['payload']}")
            if r.get("notes_path"):
                refs.add(f"{folder}/{r['notes_path']}")
    return refs


def prune(channel_dir, dry_run=False):
    """Deletes from site/ the release folders no live feed references. The ledger and the private records stay."""
    refs = referenced(channel_dir)
    gone = []
    for obj in site_feeds(channel_dir):
        rel = site_path(channel_dir, obj.rsplit("/", 1)[0] + "/releases")
        for b in sorted(os.listdir(rel)) if os.path.isdir(rel) else []:
            prefix = obj.rsplit("/", 1)[0] + f"/releases/{b}/"
            if any(r.startswith(prefix) for r in refs):
                continue
            gone.append(prefix)
            if not dry_run:
                shutil.rmtree(os.path.join(rel, b))
    return sorted(set(gone))


# ---------------------------------------------------------------- stage-test

def stage_test(channel_dir, build, key, feed=None, date=None, now_t=None):
    """
    The candidate on a TEST site (<channel-dir>/test-site, own key list), signed with a test key that is both its
    root and its release key, for the test device to install from before record-test. Nothing is released: the
    record is not marked, the notes need no approval yet, and only a key whose file name starts with test- is taken.
    The device trusts that key only through the development override, written by hand as root, and only while
    rooted debugging is on.
    """
    rec = load_record(channel_dir, build)
    if not os.path.basename(key).startswith("test-"):
        raise Refused("stage-test signs with a test key only (a file whose name starts with test-)")
    bundle = os.path.join(release_dir(channel_dir, build), payload_name(rec))
    if sha256_file(bundle) != rec["bundle"]["sha256"]:
        raise Refused("the bundle is not the one build-patch recorded: build it again")
    notes = read_notes(channel_dir, build)
    ident = rec.get("identity") or {}
    feed = feed or f"{ident.get('channel_family')}-test"
    test = os.path.join(channel_dir, "test-site")
    if not os.path.isfile(os.path.join(test, "site.json")):
        with tempfile.TemporaryDirectory() as tmp:
            pub = os.path.join(tmp, "test-pub.pem")
            write_atomic(pub, public_pem(key))
            keys_init(test, key, pub, "test-1", now_t)
    obj = feed_obj(ident["device_id"], ident["variant"], feed)
    if read_obj(test, obj) is None:
        init_feed(test, feed, key, ident["device_id"], ident["variant"], ident["channel_family"], now_t)
    _, doc = read_feed(test, obj)
    os.makedirs(release_dir(test, build), exist_ok=True)
    for fn in (payload_name(rec), "notes.md"):
        shutil.copyfile(os.path.join(release_dir(channel_dir, build), fn), os.path.join(release_dir(test, build), fn))
    place_payload(test, doc, rec, notes)
    return write_feed(test, {**doc, "serial": doc["serial"] + 1, "releases": [release_entry(rec, notes, date or datetime.date.today().isoformat())]}, key, now_t)


# ---------------------------------------------------------------- verify (here)

def verify(channel_dir, require_payloads=False):
    """The site as it is here: key list by the root, every feed by an active key, every payload's size and hash."""
    doc, active, _ = current_keys(channel_dir)
    feeds, checked = [], 0
    for obj in site_feeds(channel_dir):
        _, f = read_feed(channel_dir, obj, active)
        feeds.append(f)
        folder = obj.rsplit("/", 1)[0]
        for r in f["releases"]:
            p = site_path(channel_dir, f"{folder}/{r['payload']}")
            if not os.path.isfile(p):
                if require_payloads:
                    raise Refused(f"{folder}/{r['payload']} is missing")
                continue
            if os.path.getsize(p) != r["size"] or sha256_file(p) != r["sha256"]:
                raise Refused(f"{folder}/{r['payload']} does not match the feed")
            checked += 1
    return doc, feeds, checked


# ---------------------------------------------------------------- the promotion gate

def promotion_gate(payload, expected_sha, kind, components_path):
    """
    Every file inside a patch must be classified in the component ledger (licence, notices, privacy-clean) for the
    exact bytes being promoted; a whole image needs an audit entry for its exact hash. Anything unclassified blocks.

    components: {"schema":1, "files":[{"path","sha256","licence","notices","privacy_clean":true}],
                 "artifacts":{"<sha256>":{"audited":true, "by", "at", "note"}}}
    """
    with open(components_path) as f:
        comp = json.load(f)
    if comp.get("schema") != COMPONENTS_SCHEMA:
        raise Refused(f"{components_path}: not a component ledger this tool understands")
    if sha256_file(payload) != expected_sha:
        raise Refused(f"{payload} is not the artifact the feed names")
    if kind == "system":
        a = comp.get("artifacts", {}).get(expected_sha)
        if not a or a.get("audited") is not True:
            raise Refused(f"the system image {expected_sha[:12]} has no audit entry in the component ledger")
        return []
    known = {(e.get("path"), e.get("sha256")): e for e in comp.get("files", [])}
    with zipfile.ZipFile(payload) as z:
        listing = json.loads(z.read("bundle.json"))
    missing = []
    for e in listing["files"]:
        if e["op"] == "delete":
            continue
        c = known.get((e["path"], e["sha256"]))
        if not c or not c.get("licence") or c.get("privacy_clean") is not True or "notices" not in c:
            missing.append(e["path"])
    if missing:
        raise Refused("not classified in the component ledger (licence, notices, privacy_clean) for these exact bytes: " + ", ".join(missing))
    return [e["path"] for e in listing["files"] if e["op"] != "delete"]


# ---------------------------------------------------------------- stores

class PreconditionFailed(Exception):
    """Someone else changed the object since it was read."""


class LocalStore:
    """
    A folder standing for the bucket (tests and rehearsals). ETags are quoted MD5s as S3 gives them, and the
    conditional writes behave as R2's do. [fail_after]: the test hook that stops the publisher after that many writes.
    """
    production = False

    def __init__(self, root, fail_after=None):
        self.root, self.fail_after, self.writes = root, fail_after, 0

    def _p(self, key):
        return os.path.join(self.root, *key.split("/"))

    def get(self, key):
        p = self._p(key)
        if not os.path.isfile(p):
            return None
        with open(p, "rb") as f:
            data = f.read()
        return data, '"' + hashlib.md5(data).hexdigest() + '"'

    def head(self, key):
        got = self.get(key)
        return None if got is None else {"size": len(got[0]), "etag": got[1]}

    def digest(self, key):
        p = self._p(key)
        return sha256_file(p) if os.path.isfile(p) else None

    def put(self, key, data, content_type, cache_control, if_match=None, if_none_match=False):
        if self.fail_after is not None and self.writes >= self.fail_after:
            raise InterruptedError("stopped (test)")
        cur = self.get(key)
        if if_none_match and cur is not None:
            raise PreconditionFailed(key)
        if if_match is not None and (cur is None or cur[1] != if_match):
            raise PreconditionFailed(key)
        if not isinstance(data, bytes):
            with open(data, "rb") as f:
                data = f.read()
        write_atomic(self._p(key), data)
        meta = self._p(key) + ".meta"
        write_atomic(meta, dump({"content_type": content_type, "cache_control": cache_control}))
        self.writes += 1


def keychain_secret(service, account):
    """A secret from the macOS keychain (never from a file): security find-generic-password -s ... -a ... -w"""
    r = subprocess.run(["security", "find-generic-password", "-s", service, "-a", account, "-w"], capture_output=True, text=True)
    if r.returncode != 0 or not r.stdout.strip():
        raise Refused(f"no keychain item {service}/{account}: add it with security add-generic-password -s {service} -a {account} -w")
    return r.stdout.strip()


def sigv4(method, host, path, query, headers, payload_hash, amz_date, access_key, secret_key, region="auto", service="s3"):
    """An AWS Signature Version 4 Authorization header (the S3 API that R2 speaks). [headers]: those to sign."""
    hs = {k.lower(): " ".join(str(v).strip().split()) for k, v in headers.items()}
    hs["host"] = host
    hs["x-amz-date"] = amz_date
    hs["x-amz-content-sha256"] = payload_hash
    names = sorted(hs)
    canonical_headers = "".join(f"{k}:{hs[k]}\n" for k in names)
    signed = ";".join(names)
    q = "&".join(f"{urllib.parse.quote(k, safe='-_.~')}={urllib.parse.quote(v, safe='-_.~')}" for k, v in sorted(query.items()))
    canonical = "\n".join([method, urllib.parse.quote(path, safe="/-_.~"), q, canonical_headers, signed, payload_hash])
    day = amz_date[:8]
    scope = f"{day}/{region}/{service}/aws4_request"
    to_sign = "\n".join(["AWS4-HMAC-SHA256", amz_date, scope, hashlib.sha256(canonical.encode()).hexdigest()])
    k = hmac.new(("AWS4" + secret_key).encode(), day.encode(), hashlib.sha256).digest()
    for part in (region, service, "aws4_request"):
        k = hmac.new(k, part.encode(), hashlib.sha256).digest()
    sig = hmac.new(k, to_sign.encode(), hashlib.sha256).hexdigest()
    return f"AWS4-HMAC-SHA256 Credential={access_key}/{scope},SignedHeaders={signed},Signature={sig}"


class S3Store:
    """
    An S3-compatible bucket: Cloudflare R2 at https://<account>.r2.cloudflarestorage.com, path-style, region auto.
    The access key id and secret come from the macOS keychain (service bookedos-r2, accounts access_key_id and
    secret_access_key), never from a file or the command line.
    """
    production = True

    def __init__(self, bucket, endpoint, credentials=None, keychain_service="bookedos-r2"):
        self.bucket = bucket
        self.endpoint = endpoint.rstrip("/")
        self.creds = credentials or (keychain_secret(keychain_service, "access_key_id"), keychain_secret(keychain_service, "secret_access_key"))

    def _request(self, method, key, body=None, headers=None, length=None):
        u = urllib.parse.urlsplit(self.endpoint)
        path = f"/{self.bucket}/{key}"
        if isinstance(body, str):                     # a file: hashed first, then streamed
            payload_hash, length = sha256_file(body), os.path.getsize(body)
        else:
            payload_hash = hashlib.sha256(body or b"").hexdigest()
            length = len(body or b"")
        headers = dict(headers or {})
        amz = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
        auth = sigv4(method, u.netloc, path, {}, headers, payload_hash, amz, *self.creds)
        req_headers = {**headers, "Host": u.netloc, "x-amz-date": amz, "x-amz-content-sha256": payload_hash, "Authorization": auth}
        if method == "PUT":
            req_headers["Content-Length"] = str(length)
        f = open(body, "rb") if isinstance(body, str) else None
        try:
            req = urllib.request.Request(self.endpoint + urllib.parse.quote(path, safe="/-_.~"), data=f or body, method=method, headers=req_headers)
            try:
                with urllib.request.urlopen(req, timeout=120) as r:
                    return r.status, r.headers, r.read() if method == "GET" else b""
            except urllib.error.HTTPError as e:
                with e:
                    return e.code, e.headers, e.read()
        finally:
            if f:
                f.close()

    def get(self, key):
        status, h, body = self._request("GET", key)
        if status == 404:
            return None
        if status != 200:
            raise Refused(f"GET {key}: {status} {body[:200]!r}")
        return body, h.get("ETag")

    def digest(self, key):
        """The SHA-256 of the object as the store holds it, streamed (payloads can be gigabytes)."""
        u = urllib.parse.urlsplit(self.endpoint)
        path = f"/{self.bucket}/{key}"
        amz = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
        empty = hashlib.sha256(b"").hexdigest()
        auth = sigv4("GET", u.netloc, path, {}, {}, empty, amz, *self.creds)
        req = urllib.request.Request(self.endpoint + urllib.parse.quote(path, safe="/-_.~"), method="GET",
                                     headers={"Host": u.netloc, "x-amz-date": amz, "x-amz-content-sha256": empty, "Authorization": auth})
        try:
            with urllib.request.urlopen(req, timeout=120) as r:
                h = hashlib.sha256()
                for block in iter(lambda: r.read(1 << 20), b""):
                    h.update(block)
                return h.hexdigest()
        except urllib.error.HTTPError as e:
            e.close()
            if e.code == 404:
                return None
            raise Refused(f"GET {key}: {e.code}")

    def head(self, key):
        status, h, _ = self._request("HEAD", key)
        if status == 404:
            return None
        if status != 200:
            raise Refused(f"HEAD {key}: {status}")
        return {"size": int(h.get("Content-Length", -1)), "etag": h.get("ETag")}

    def put(self, key, data, content_type, cache_control, if_match=None, if_none_match=False):
        headers = {"Content-Type": content_type, "Cache-Control": cache_control}
        if if_match is not None:
            headers["If-Match"] = if_match
        if if_none_match:
            headers["If-None-Match"] = "*"
        status, _, body = self._request("PUT", key, data, headers)
        if status == 412:
            raise PreconditionFailed(key)
        if status not in (200, 201):
            raise Refused(f"PUT {key}: {status} {body[:200]!r}")


def content_type(obj):
    return {".json": "application/json", ".zip": "application/zip", ".zst": "application/zstd", ".md": "text/markdown; charset=utf-8"}.get(os.path.splitext(obj)[1], "application/octet-stream")


def is_fixed(obj):
    """The two kinds of object that change: the key list and each feed under its fixed name. Everything else never does."""
    return obj == KEYS_OBJ or (obj.count("/") == 3 and obj.endswith(".json") and not obj.startswith("v2/keys/"))


# ---------------------------------------------------------------- publish

def publish(channel_dir, store, components, ledger=None, out=None):
    """
    site/ to the store, in the order that leaves the public host whole after any stop (old or new, never broken):
      1. payloads and notes: never overwritten (an object already there must hold the same bytes), each read back by hash;
      2. the serial-named envelopes (keys/<serial>.json, feeds/<feed>.<serial>.json), the same rule;
      3. the fixed names, one conditional overwrite each (If-Match the ETag of the previous serial, or If-None-Match
         for a new one): a second publisher gets 412 and stops cleanly. The key list goes first when every feed now
         public stays valid under it (keys added), the feeds first when they are valid under the public key list
         (keys retired); otherwise publish is refused: take one rotation step at a time.
    Every payload passes the promotion gate (component ledger) and the release ledger first.
    """
    out = out or (lambda s: None)
    info = site_info(channel_dir)
    if info.get("test") and store.production:
        raise Refused("this is a test site (test keys): it is never published to the production store")
    doc, active, keys_env = current_keys(channel_dir)
    led = load_ledger(ledger)
    feeds = {}
    payloads = []
    for obj in site_feeds(channel_dir):
        signer, f = read_feed(channel_dir, obj, active)
        feeds[obj] = (read_obj(channel_dir, obj), f)
        folder = obj.rsplit("/", 1)[0]
        for r in f["releases"]:
            p = site_path(channel_dir, f"{folder}/{r['payload']}")
            if not os.path.isfile(p) or os.path.getsize(p) != r["size"] or sha256_file(p) != r["sha256"]:
                raise Refused(f"{folder}/{r['payload']} is missing here or does not match the feed")
            e = led["builds"].get(str(r["build"]))
            if not e or e["sha256"] != r["sha256"]:
                raise Refused(f"build {r['build']} is not in the release ledger with these bytes")
            promotion_gate(p, r["sha256"], r["kind"], components)
            payloads.append(f"{folder}/{r['payload']}")
            if r.get("notes_path"):
                payloads.append(f"{folder}/{r['notes_path']}")

    def immutable(obj):
        path = site_path(channel_dir, obj)
        want = sha256_file(path)
        if store.head(obj) is not None:
            if store.digest(obj) != want:
                raise Refused(f"{obj} is on the store with other bytes: it is never overwritten")
            out(f"  already there: {obj}")
            return
        large = obj.endswith((".zip", ".zst"))
        store.put(obj, path if large else read_obj(channel_dir, obj), content_type(obj), IMMUTABLE, if_none_match=True)
        if store.digest(obj) != want:
            raise Refused(f"{obj} did not read back as written")
        out(f"  wrote: {obj}")

    for obj in sorted(set(payloads)):
        immutable(obj)
    immutable(keys_serial_obj(doc["serial"]))
    for obj, (env, f) in feeds.items():
        immutable(feed_serial_obj(f["device_id"], f["variant"], f["feed"], f["serial"]))

    # 3. the fixed names: which first?
    r_keys = store.get(KEYS_OBJ)
    r_active = None
    if r_keys is not None:
        _, _, r_doc = open_envelope(r_keys[0], roots(info))
        r_active = check_keys_doc(r_doc)
    remote_feeds = {obj: store.get(obj) for obj in feeds}
    new_ok_for_remote_feeds = all(open_envelope(rf[0], {**active, **(r_active or {})})[0] in active for rf in remote_feeds.values() if rf is not None)
    feeds_ok_under_remote_keys = r_active is not None and all(json.loads(env)["key"] in r_active for env, _ in feeds.values())
    if r_keys is None or new_ok_for_remote_feeds:
        order = [KEYS_OBJ] + list(feeds)
    elif feeds_ok_under_remote_keys:
        order = list(feeds) + [KEYS_OBJ]
    else:
        raise Refused("neither order keeps every feed readable: publish after each rotation step (keys-add, resign, keys-retire)")

    def fixed(obj, data, serial_of):
        cur = store.get(obj)
        if cur is not None:
            if cur[0] == data:
                out(f"  unchanged: {obj}")
                return
            cur_serial = serial_of(cur[0])
            if cur_serial >= serial_of(data):
                raise Refused(f"{obj} on the store has serial {cur_serial}, not below this one: someone published after this site was made")
        try:
            store.put(obj, data, "application/json", MUTABLE, if_match=cur[1] if cur else None, if_none_match=cur is None)
        except PreconditionFailed:
            raise Refused(f"{obj} changed on the store while publishing (another publisher?): nothing more was written")
        out(f"  live: {obj}")

    def serial_any(data):
        env = json.loads(data)
        return json.loads(base64.b64decode(env["signed"]))["serial"]

    for obj in order:
        fixed(obj, keys_env if obj == KEYS_OBJ else feeds[obj][0], serial_any)
    return order


# ---------------------------------------------------------------- verify --remote

def http_call(method, url, headers=None):
    # the public address refuses Python's own client name (403, 2026-12-05); devices send Android's
    req = urllib.request.Request(url, method=method, headers={"Accept-Encoding": "identity", "User-Agent": "bookedos-release-check/1", **(headers or {})})
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return r.status, r.headers, r.read()
    except urllib.error.HTTPError as e:
        with e:
            return e.code, e.headers, e.read()


def verify_remote(base, root_pems, feeds, device_id="go7", variant="lineage", payloads=True):
    """
    The public host as a device and the web updater see it: the key list by the root, each feed by an active key,
    exact bytes, GET and HEAD, ranges (206 with Content-Range, 416 past the end), a download resumed half way,
    Cache-Control (no-cache on the fixed names, immutable on payloads) and X-Robots-Tag noindex on every response.
    Returns a list of lines; raises Refused at the first problem.
    """
    base = base.rstrip("/")
    lines = []
    trusted = {fingerprint(p): p for p in root_pems}

    def get_checked(url, cache):
        status, h, body = http_call("GET", url)
        if status != 200:
            raise Refused(f"GET {url}: {status}")
        if cache not in (h.get("Cache-Control") or ""):
            raise Refused(f"GET {url}: Cache-Control is {h.get('Cache-Control')!r}, wants {cache}")
        if "noindex" not in (h.get("X-Robots-Tag") or ""):
            raise Refused(f"GET {url}: no X-Robots-Tag noindex")
        hs, hh, hb = http_call("HEAD", url)
        if hs != 200 or int(hh.get("Content-Length", -1)) != len(body) or hb:
            raise Refused(f"HEAD {url}: {hs}, length {hh.get('Content-Length')} for {len(body)} bytes")
        return body

    keys = get_checked(f"{base}/v2/keys.json", MUTABLE)
    _, _, doc = open_envelope(keys, trusted)
    active = check_keys_doc(doc)
    lines.append(f"keys.json: serial {doc['serial']}, {len(active)} active key(s)")
    for feed in feeds:
        url = f"{base}/v2/{device_id}/{variant}/{feed}.json"
        _, _, f = open_envelope(get_checked(url, MUTABLE), active)
        if f.get("feed") != feed or f.get("device_id") != device_id or f.get("variant") != variant:
            raise Refused(f"{url} is not the feed it is named for")
        lines.append(f"{feed}: serial {f['serial']}, {len(f['releases'])} release(s), expires {f['expires']}")
        if not payloads:
            continue
        for r in f["releases"]:
            url = f"{base}/v2/{device_id}/{variant}/{r['payload']}"
            hs, hh, _ = http_call("HEAD", url)
            if hs != 200 or int(hh.get("Content-Length", -1)) != r["size"]:
                raise Refused(f"HEAD {url}: {hs}, length {hh.get('Content-Length')}, wants {r['size']}")
            if "immutable" not in (hh.get("Cache-Control") or "") or "noindex" not in (hh.get("X-Robots-Tag") or ""):
                raise Refused(f"HEAD {url}: Cache-Control {hh.get('Cache-Control')!r}, X-Robots-Tag {hh.get('X-Robots-Tag')!r}")
            n = min(16, r["size"])
            s, h, b = http_call("GET", url, {"Range": f"bytes=0-{n - 1}"})
            if s != 206 or h.get("Content-Range") != f"bytes 0-{n - 1}/{r['size']}" or len(b) != n:
                raise Refused(f"GET {url} with a range: {s}, {h.get('Content-Range')}")
            s, h, _ = http_call("GET", url, {"Range": f"bytes={r['size']}-"})
            if s != 416:
                raise Refused(f"GET {url} past the end: {s}, wants 416")
            half = r["size"] // 2
            s1, _, first = http_call("GET", url, {"Range": f"bytes=0-{half - 1}"}) if half else (206, None, b"")
            s2, h2, rest = http_call("GET", url, {"Range": f"bytes={half}-"})
            if s2 != 206 or h2.get("Content-Range") != f"bytes {half}-{r['size'] - 1}/{r['size']}":
                raise Refused(f"GET {url} resumed at {half}: {s2}, {h2.get('Content-Range')}")
            if hashlib.sha256(first + rest).hexdigest() != r["sha256"]:
                raise Refused(f"{url}: the resumed download does not match the feed's hash")
            lines.append(f"  {r['payload']}: {r['size']} bytes, ranges and resume ok, hash ok")
            if r.get("notes_path"):
                get_checked(f"{base}/v2/{device_id}/{variant}/{r['notes_path']}", "immutable")
    return lines


# ---------------------------------------------------------------- keygen-test, make-fixture

def keygen_test(out, name="test-release"):
    real = os.path.realpath(out)
    tmp = os.path.realpath(tempfile.gettempdir())
    if "fixtures" not in real.split(os.sep) and not (real == tmp or real.startswith(tmp + os.sep)):
        raise Refused("keygen-test writes only into a fixtures folder or a temp folder; the release key is made elsewhere, on purpose")
    if not name.startswith("test-"):
        raise Refused("a test key's name starts with test-")
    os.makedirs(real, exist_ok=True)
    key = os.path.join(real, f"{name}.key.pem")
    openssl("ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", key)
    os.chmod(key, 0o600)
    with open(os.path.join(real, f"{name}.pub.pem"), "wb") as f:
        f.write(public_pem(key))
    return key


FIXTURE_IDENTITY = {"schema": 2, "name": "1.0.1", "build": 2026111901, "base": "lineage-1.0.1", "device": "Go7",
                    "device_id": "go7", "variant": "lineage", "channel_family": "go7-lineage"}
FIXTURE_TIME = datetime.datetime(2026, 11, 20, 12, 0, 0, tzinfo=datetime.timezone.utc)


def make_fixture(out):
    """
    A small signed site for the Kotlin engine's cross-test: a key list signed by a test root naming a test release
    key, the stable feed with one patch for the fixture's v2 identity, the bundle and its notes. The private keys stay
    in a temp folder; only the public halves are written.
    """
    with tempfile.TemporaryDirectory() as tmp:
        root = keygen_test(os.path.join(tmp, "key"), "test-root")
        rel = keygen_test(os.path.join(tmp, "key"), "test-release")
        tree = os.path.join(tmp, "tree")
        for path, text in (("system/bin/sample-tool", "#!/system/bin/sh\necho sample\n"), ("system/etc/bookedos/sample.conf", "light=1\n"),
                           ("system/etc/bookedos/version.json", json.dumps(FIXTURE_IDENTITY, indent=1) + "\n")):
            os.makedirs(os.path.dirname(os.path.join(tree, path)), exist_ok=True)
            with open(os.path.join(tree, path), "w") as f:
                f.write(text)
        spec = os.path.join(tmp, "spec.json")
        with open(spec, "w") as f:
            json.dump({"files": {"/system/bin/sample-tool": {"mode": "0755", "gid": 2000}}, "delete": ["/system/app/Retired/Retired.apk"],
                       "compile": ["com.bookedos.sample"]}, f)
        chan = os.path.join(tmp, "channel")
        build = 2026112001
        build_patch(chan, build, "1.0.2", tree, spec)
        with open(os.path.join(release_dir(chan, build), "notes.md"), "w", encoding="utf-8") as f:
            f.write("Test release.\n\n- A sample tool, for the engine's own tests.\n- Café check: accents survive.\n")
        approve(chan, build, "fixture: approved by the test suite", by="test")
        record_test(chan, build, "fixture", "pass", "not a device: generated for the cross-test")
        keys_init(chan, root, os.path.join(tmp, "key", "test-release.pub.pem"), "release-1", FIXTURE_TIME)
        init_feed(chan, "go7-lineage-stable", rel, now_t=FIXTURE_TIME)
        finalize(chan, build, rel, "go7-lineage-stable", date="2026-11-20", ledger=os.path.join(tmp, "ledger.json"), now_t=FIXTURE_TIME)
        if os.path.isdir(out):
            shutil.rmtree(out)
        shutil.copytree(site_dir(chan), out)
        for fn in ("test-root.pub.pem", "test-release.pub.pem"):
            shutil.copyfile(os.path.join(tmp, "key", fn), os.path.join(out, fn))
        write_atomic(os.path.join(out, "version.json"), (json.dumps(FIXTURE_IDENTITY, indent=1) + "\n").encode())
        write_atomic(os.path.join(out, "channel.json"), dump({"schema": 2, "url": "https://ota.bookedos.dev/v2",
                                                               "feeds": ["go7-lineage-stable", "go7-lineage-beta"], "default": "go7-lineage-stable"}))
    return out


# ---------------------------------------------------------------- serve

class SiteHandler(http.server.SimpleHTTPRequestHandler):
    """
    Serves site/ the way the public host does: single byte ranges (an interrupted download goes on), HEAD,
    Cache-Control no-cache on the key list and the feeds, immutable on everything else, X-Robots-Tag on all.
    """

    def send_head(self):
        rng = self.headers.get("Range")
        path = self.translate_path(self.path)
        m = re.match(r"bytes=(\d*)-(\d*)\Z", rng or "")
        if not m or not os.path.isfile(path) or (not m.group(1) and not m.group(2)):
            return super().send_head()
        size = os.path.getsize(path)
        if m.group(1):
            start = int(m.group(1))
            end = min(int(m.group(2)), size - 1) if m.group(2) else size - 1
        else:
            start, end = max(0, size - int(m.group(2))), size - 1
        if start > end or start >= size:
            self.send_response(416)
            self.send_header("Content-Range", f"bytes */{size}")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return None
        f = open(path, "rb")
        f.seek(start)
        self.send_response(206)
        self.send_header("Content-Type", self.guess_type(path))
        self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.send_header("Content-Length", str(end - start + 1))
        self.send_header("Accept-Ranges", "bytes")
        self.end_headers()
        return io.BytesIO(f.read(end - start + 1)) if end - start + 1 <= (64 << 20) else _Limited(f, end - start + 1)

    def end_headers(self):
        obj = urllib.parse.urlsplit(self.path).path.lstrip("/")
        self.send_header("Cache-Control", MUTABLE if is_fixed(obj) else IMMUTABLE)
        self.send_header("X-Robots-Tag", ROBOTS)
        super().end_headers()

    def log_message(self, fmt, *args):
        pass


class _Limited:
    """A file that ends after n bytes."""
    def __init__(self, f, n):
        self.f, self.n = f, n

    def read(self, size=-1):
        if self.n <= 0:
            return b""
        data = self.f.read(self.n if size < 0 else min(size, self.n))
        self.n -= len(data)
        return data

    def close(self):
        self.f.close()


def make_server(site, port=8765, bind="127.0.0.1"):
    def handler(*a, **k):
        return SiteHandler(*a, directory=site, **k)
    return http.server.ThreadingHTTPServer((bind, port), handler)


# ---------------------------------------------------------------- command line

def make_store(spec):
    """dir:<folder> (a local folder standing for the bucket) or r2:<account id>/<bucket>"""
    if spec.startswith("dir:"):
        return LocalStore(spec[4:])
    if spec.startswith("r2:") and "/" in spec[3:]:
        account, bucket = spec[3:].split("/", 1)
        return S3Store(bucket, f"https://{account}.r2.cloudflarestorage.com")
    raise Refused("--store is dir:<folder> or r2:<account id>/<bucket>")


def main(argv=None):
    p = argparse.ArgumentParser(description="BookedOS release tool (docs/specs/UPDATES.md)")
    sub = p.add_subparsers(dest="cmd", required=True)

    def common(s, build=True):
        s.add_argument("--channel-dir", required=True)
        if build:
            s.add_argument("--build", type=int, required=True)
        return s

    s = common(sub.add_parser("build-patch"))
    s.add_argument("--name", required=True); s.add_argument("--tree", required=True); s.add_argument("--spec")
    s.add_argument("--identity", help="the base image's version.json, when the tree has none"); s.add_argument("--base"); s.add_argument("--repo")
    s.add_argument("--ledger", default=LEDGER)
    s = common(sub.add_parser("build-system")); s.add_argument("--image", required=True); s.add_argument("--device", default=DEVICE); s.add_argument("--repo")
    s.add_argument("--ledger", default=LEDGER)
    s = common(sub.add_parser("draft-notes")); s.add_argument("--repo")
    s = common(sub.add_parser("approve")); s.add_argument("--text", required=True); s.add_argument("--by", default="owner")
    s = common(sub.add_parser("record-test")); s.add_argument("--device", required=True)
    s.add_argument("--result", required=True, choices=["pass", "fail", "waived"]); s.add_argument("--detail", default="")
    s = common(sub.add_parser("finalize")); s.add_argument("--key", required=True); s.add_argument("--feed", required=True); s.add_argument("--date")
    s.add_argument("--min-build", type=int, default=0); s.add_argument("--ledger", default=LEDGER)
    s = common(sub.add_parser("stage-test")); s.add_argument("--key", required=True); s.add_argument("--feed"); s.add_argument("--date")
    s = common(sub.add_parser("keys-init"), build=False); s.add_argument("--root-key", required=True); s.add_argument("--release-pub", required=True)
    s.add_argument("--release-id", default="release-1")
    s = common(sub.add_parser("keys-add"), build=False); s.add_argument("--root-key", required=True); s.add_argument("--release-pub", required=True)
    s.add_argument("--release-id", required=True)
    s = common(sub.add_parser("resign"), build=False); s.add_argument("--key", required=True)
    s = common(sub.add_parser("keys-retire"), build=False); s.add_argument("--root-key", required=True); s.add_argument("--release-id", required=True)
    s = common(sub.add_parser("init-feed"), build=False); s.add_argument("--feed", required=True); s.add_argument("--key", required=True)
    s.add_argument("--device-id", default="go7"); s.add_argument("--variant", default="lineage")
    s = common(sub.add_parser("renew"), build=False); s.add_argument("--feed", required=True); s.add_argument("--key", required=True)
    s = common(sub.add_parser("withdraw")); s.add_argument("--feed", required=True); s.add_argument("--key", required=True); s.add_argument("--ledger", default=LEDGER)
    s = common(sub.add_parser("prune"), build=False); s.add_argument("--dry-run", action="store_true")
    s = common(sub.add_parser("publish"), build=False); s.add_argument("--store", required=True)
    s.add_argument("--component-ledger", required=True, help="the component ledger JSON every promoted file must be classified in")
    s.add_argument("--ledger", default=LEDGER)
    s = sub.add_parser("verify"); s.add_argument("--channel-dir", help="the channel folder (its site/; and the root key for --remote)")
    s.add_argument("--require-payloads", action="store_true")
    s.add_argument("--remote", nargs="?", const=HOST, help=f"check the public host instead (default {HOST})")
    s.add_argument("--root-pub", help="the root public key, instead of --channel-dir"); s.add_argument("--feed", action="append")
    s.add_argument("--device-id", default="go7"); s.add_argument("--variant", default="lineage"); s.add_argument("--no-payloads", action="store_true")
    s = sub.add_parser("serve"); s.add_argument("--channel-dir"); s.add_argument("--site", help="a site folder (default: <channel-dir>/site)")
    s.add_argument("--port", type=int, default=8765); s.add_argument("--bind", default="127.0.0.1")
    s = sub.add_parser("keygen-test"); s.add_argument("--out", required=True); s.add_argument("--name", default="test-release")
    s = sub.add_parser("make-fixture"); s.add_argument("--out", required=True)
    a = p.parse_args(argv)
    try:
        if a.cmd == "build-patch":
            r = build_patch(a.channel_dir, a.build, a.name, a.tree, a.spec, a.identity, a.repo, a.base, a.ledger)
            print(f"bundle for {r['name']} (build {r['build']}, base {r['base']}): {len(r['files'])} files, {r['bundle']['size']:,} bytes, sha256 {r['bundle']['sha256']}")
        elif a.cmd == "build-system":
            rec = build_system(a.channel_dir, a.build, a.image, a.device, a.repo, a.ledger)
            print(f"system release {rec['name']} build {a.build}: {rec['bundle']['size']:,} bytes compressed (sha256 {rec['bundle']['sha256']}), "
                  f"{rec['unpacked']['size']:,} unpacked (sha256 {rec['unpacked']['sha256']})")
        elif a.cmd == "draft-notes":
            print(draft_notes(a.channel_dir, a.build, a.repo), end="")
        elif a.cmd == "approve":
            r = approve(a.channel_dir, a.build, a.text, a.by)
            print(f"notes approved by {r['approval']['by']} at {r['approval']['at']}")
        elif a.cmd == "record-test":
            r = record_test(a.channel_dir, a.build, a.device, a.result, a.detail)
            print(f"device test recorded: {r['test']['result']} on {r['test']['device']}")
        elif a.cmd == "finalize":
            f = finalize(a.channel_dir, a.build, a.key, a.feed, a.date, a.ledger, a.min_build)
            print(f"{a.feed} signed: serial {f['serial']}, {len(f['releases'])} release(s). Staged in {site_dir(a.channel_dir)}; "
                  "nothing is public until publish (then verify --remote).")
        elif a.cmd == "stage-test":
            f = stage_test(a.channel_dir, a.build, a.key, a.feed, a.date)
            print(f"{f['feed']} on the test site, signed with the test key: serial {f['serial']}, build {a.build} only. Not a release. "
                  f"Serve it: serve --site {os.path.join(a.channel_dir, 'test-site', 'site')}")
        elif a.cmd == "keys-init":
            d = keys_init(a.channel_dir, a.root_key, a.release_pub, a.release_id)
            print(f"key list serial {d['serial']}: {a.release_id} active")
        elif a.cmd == "keys-add":
            d = keys_add(a.channel_dir, a.root_key, a.release_pub, a.release_id)
            print(f"key list serial {d['serial']}: {', '.join(k['id'] for k in d['release_keys'])} active. Next: publish, then resign with {a.release_id}.")
        elif a.cmd == "resign":
            done = resign(a.channel_dir, a.key)
            print(f"{len(done)} feed(s) re-signed and checked. Next: publish, then keys-retire the old key.")
        elif a.cmd == "keys-retire":
            d = keys_retire(a.channel_dir, a.root_key, a.release_id)
            print(f"key list serial {d['serial']}: {a.release_id} retired. Next: publish.")
        elif a.cmd == "init-feed":
            f = init_feed(a.channel_dir, a.feed, a.key, a.device_id, a.variant)
            print(f"{a.feed}: empty feed, serial {f['serial']}")
        elif a.cmd == "renew":
            f = renew(a.channel_dir, a.feed, a.key)
            print(f"{a.feed}: serial {f['serial']}, expires {f['expires']}")
        elif a.cmd == "withdraw":
            f = withdraw(a.channel_dir, a.feed, a.build, a.key, a.ledger)
            print(f"{a.feed}: build {a.build} withdrawn, serial {f['serial']}")
        elif a.cmd == "prune":
            gone = prune(a.channel_dir, a.dry_run)
            print(("would delete" if a.dry_run else "deleted") + f" {len(gone)} release folder(s)" + "".join(f"\n  {g}" for g in gone))
        elif a.cmd == "publish":
            publish(a.channel_dir, make_store(a.store), a.component_ledger, a.ledger, out=print)
            print("published. Check it: verify --remote")
        elif a.cmd == "verify" and not a.remote:
            if not a.channel_dir:
                raise Refused("give --channel-dir")
            d, feeds, checked = verify(a.channel_dir, a.require_payloads)
            print(f"key list serial {d['serial']}; " + "; ".join(f"{f['feed']} serial {f['serial']} ({len(f['releases'])} release(s))" for f in feeds) + f"; {checked} payload(s) checked")
        elif a.cmd == "verify":
            if not a.feed:
                raise Refused("give each feed to check with --feed")
            if a.root_pub:
                with open(a.root_pub, "rb") as f:
                    pems = [f.read()]
            elif a.channel_dir:
                pems = [p.encode() for p in site_info(a.channel_dir)["roots"]]
            else:
                raise Refused("give --channel-dir or --root-pub")
            for line in verify_remote(a.remote, pems, a.feed, a.device_id, a.variant, not a.no_payloads):
                print(line)
        elif a.cmd == "serve":
            site = a.site or (site_dir(a.channel_dir) if a.channel_dir else None)
            if not site:
                raise Refused("give --site or --channel-dir")
            srv = make_server(site, a.port, a.bind)
            print(f"serving {site} at http://{a.bind}:{srv.server_address[1]}/ (from the device: adb reverse tcp:{srv.server_address[1]} tcp:{srv.server_address[1]}; "
                  f"the development override's url is http://127.0.0.1:{srv.server_address[1]}/v2)")
            srv.serve_forever()
        elif a.cmd == "keygen-test":
            print(f"test key pair in {os.path.dirname(keygen_test(a.out, a.name))}")
        elif a.cmd == "make-fixture":
            print(f"fixture written to {make_fixture(a.out)}")
    except Refused as e:
        print(f"refused: {e}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
