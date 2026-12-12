# SPDX-License-Identifier: AGPL-3.0-only
"""Signed device profiles (AGREED.md): data only, no code. A profile lists the exact partition layout, the five
install classes, the pinned AVB keys and the qualified Boox releases: for each, the length and SHA-256 of every image
its update package ships and BookedOS keeps (schema 2, installer 3.11; schema 1 listed whole-partition hashes of one
unit, which refused healthy tablets).

Envelope (JSON): {"profile": "<the profile JSON as a string>", "key": "<sha256 of the signer's DER public key>",
                  "signature": "<base64 DER ECDSA P-256 / SHA-256 signature over the UTF-8 profile string>"}
The signature is verified in pure Python (no openssl on Windows). Public kits pin only the public profile keys; the
maintainer key verifies only in a maintainer run bound to the maintainer's unit.
"""
import base64
import hashlib
import json

# P-256 (secp256r1)
_P = 0xFFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF
_A = _P - 3
_B = 0x5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B
_N = 0xFFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551
_G = (0x6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296,
      0x4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5)

PROFILE_SCHEMA = 3


class ProfileError(Exception):
    pass


def _add(p, q):
    if p is None:
        return q
    if q is None:
        return p
    if p[0] == q[0]:
        if (p[1] + q[1]) % _P == 0:
            return None
        lam = (3 * p[0] * p[0] + _A) * pow(2 * p[1], -1, _P) % _P
    else:
        lam = (q[1] - p[1]) * pow(q[0] - p[0], -1, _P) % _P
    x = (lam * lam - p[0] - q[0]) % _P
    return x, (lam * (p[0] - x) - p[1]) % _P


def _mul(k, p):
    r = None
    while k:
        if k & 1:
            r = _add(r, p)
        p = _add(p, p)
        k >>= 1
    return r


def _on_curve(pt):
    x, y = pt
    return 0 <= x < _P and 0 <= y < _P and (y * y - (x * x * x + _A * x + _B)) % _P == 0


def _der_len(b, i):
    n = b[i]
    i += 1
    if n & 0x80:
        k = n & 0x7F
        if k == 0 or k > 2:
            raise ProfileError("bad DER length")
        n = int.from_bytes(b[i:i + k], "big")
        i += k
    return n, i


def _der_int(b, i):
    if b[i] != 0x02:
        raise ProfileError("bad DER integer")
    n, i = _der_len(b, i + 1)
    return int.from_bytes(b[i:i + n], "big"), i + n


def parse_sig(der: bytes):
    if not der or der[0] != 0x30:
        raise ProfileError("signature is not a DER sequence")
    n, i = _der_len(der, 1)
    if i + n != len(der):
        raise ProfileError("signature has trailing bytes")
    r, i = _der_int(der, i)
    s, i = _der_int(der, i)
    if i != len(der):
        raise ProfileError("signature has extra fields")
    return r, s


def parse_pubkey(der: bytes):
    """SubjectPublicKeyInfo for id-ecPublicKey / prime256v1 with an uncompressed point."""
    ec_oid = bytes.fromhex("06072a8648ce3d0201")
    p256_oid = bytes.fromhex("06082a8648ce3d030107")
    if ec_oid not in der or p256_oid not in der:
        raise ProfileError("public key is not P-256")
    k = der.rfind(b"\x03\x42\x00\x04")
    if k < 0 or k + 4 + 64 != len(der):
        raise ProfileError("public key is not an uncompressed P-256 point")
    pt = (int.from_bytes(der[k + 4:k + 36], "big"), int.from_bytes(der[k + 36:k + 68], "big"))
    if not _on_curve(pt):
        raise ProfileError("public key point is not on the curve")
    return pt


def verify(data: bytes, sig_der: bytes, pub_der: bytes) -> bool:
    try:
        r, s = parse_sig(sig_der)
        q = parse_pubkey(pub_der)
    except (ProfileError, IndexError):
        return False
    if not (1 <= r < _N and 1 <= s < _N):
        return False
    e = int.from_bytes(hashlib.sha256(data).digest(), "big")
    w = pow(s, -1, _N)
    pt = _add(_mul(e * w % _N, _G), _mul(r * w % _N, q))
    return pt is not None and pt[0] % _N == r


def key_id(pub_der: bytes) -> str:
    return hashlib.sha256(pub_der).hexdigest()


def load(envelope_bytes: bytes, public_keys: dict, maintainer_keys: dict = None, unit: dict = None) -> dict:
    """public_keys / maintainer_keys: {key id: DER public key}. A maintainer-signed profile is accepted only when
    maintainer_keys is given (never in a public run) and the profile's "bound_unit" equals `unit`."""
    try:
        env = json.loads(envelope_bytes)
        text, kid, sig = env["profile"], env["key"], base64.b64decode(env["signature"], validate=True)
    except (ValueError, KeyError, TypeError) as e:
        raise ProfileError(f"profile envelope unreadable: {e}")
    maintainer = False
    if kid in public_keys:
        pub = public_keys[kid]
    elif maintainer_keys and kid in maintainer_keys:
        pub, maintainer = maintainer_keys[kid], True
    else:
        raise ProfileError("profile signed by a key this installer does not trust")
    if key_id(pub) != kid:
        raise ProfileError("pinned key does not match its id")
    if not verify(text.encode("utf-8"), sig, pub):
        raise ProfileError("profile signature does not verify")
    prof = json.loads(text)
    if prof.get("schema") != PROFILE_SCHEMA:
        raise ProfileError(f"profile schema {prof.get('schema')} not supported by this installer")
    if maintainer:
        bound = prof.get("bound_unit")
        if not bound or not unit or any(unit.get(k) != v for k, v in bound.items()):
            raise ProfileError("maintainer profile is not bound to this unit")
    elif prof.get("bound_unit"):
        raise ProfileError("a unit-bound profile is signed with a public key")
    prof["_maintainer"] = maintainer
    for need in ("device", "revision", "layout", "classes", "avb_keys", "releases", "payload"):
        if need not in prof:
            raise ProfileError(f"profile lacks {need}")
    for r in prof["releases"]:
        check_release(r)
    return prof


def _pin(x) -> bool:
    return (isinstance(x, list) and len(x) == 2 and isinstance(x[0], int) and not isinstance(x[0], bool) and x[0] > 0
            and isinstance(x[1], str) and len(x[1]) == 64 and all(c in "0123456789abcdef" for c in x[1]))


# The bootloader chain: pinned only as evidence, never as a gate (schema 3, installer 3.19). It is slot-specific and
# varies between units and firmware revisions even when genuine, so an exact hash match refuses healthy tablets; the
# SoC's own secure boot verifies it, and BookedOS never writes it. See admit.match_release.
BOOTLOADER_PARTS = frozenset(("abl", "xbl", "xbl_config"))


def check_release(r):
    """One qualified Boox release: a name, its signed release tag, the slots it was proven on, and [length, sha256]
    for each image. "images" are the parts outside super the install compares byte for byte (at least the kernel and
    the device tree); "logical" vendor and odm; "evidence_images" (optional) the bootloader chain, recorded but never
    compared. The bootloader is never an "image": it would gate the match, which it must not."""
    if not isinstance(r, dict) or not all(isinstance(r.get(k), str) and r[k] for k in ("name", "tag")):
        raise ProfileError("a release lacks its name or tag")
    if not isinstance(r.get("suffixes"), list) or not r["suffixes"] or any(x not in ("_a", "_b") for x in r["suffixes"]):
        raise ProfileError(f"release {r['name']}: bad slot list")
    images, logical = r.get("images"), r.get("logical")
    if not isinstance(images, dict) or not {"boot", "dtbo"} <= set(images) or not all(_pin(v) for v in images.values()):
        raise ProfileError(f"release {r['name']}: bad image list")
    if not isinstance(logical, dict) or set(logical) != {"vendor", "odm"} or not all(_pin(v) for v in logical.values()):
        raise ProfileError(f"release {r['name']}: vendor and odm must be pinned")
    if "vbmeta" in images or set(images) & set(logical) or set(images) & BOOTLOADER_PARTS:
        raise ProfileError(f"release {r['name']}: an image BookedOS replaces, or the bootloader, is pinned as a gate")
    if any(k.endswith(("_a", "_b")) for k in images):
        # images are keyed by base name (no slot suffix): the match reader adds the active suffix. A slot-qualified key
        # would be looked up under a base the device never offers and refuse every tablet (installer 3.19).
        # (evidence_images keys are held to the bare bootloader names just below, so they cannot carry a suffix.)
        raise ProfileError(f"release {r['name']}: a pinned image name carries a slot suffix")
    evid = r.get("evidence_images", {})
    if not isinstance(evid, dict) or set(evid) - BOOTLOADER_PARTS or not all(_pin(v) for v in evid.values()):
        raise ProfileError(f"release {r['name']}: evidence_images may pin only the bootloader chain")
    t = r.get("transform", "none")
    if t != "none":
        ok = (isinstance(t, dict) and isinstance(t.get("blockpatch"), list) and t["blockpatch"]
              and _pin([1, t.get("input_sha256")]) and _pin([1, t.get("output_sha256")])
              and all(isinstance(b, dict) and isinstance(b.get("block"), int) and not isinstance(b["block"], bool)
                      and b["block"] >= 0 and _pin([1, b.get("old_sha256")]) and isinstance(b.get("new"), str)
                      for b in t["blockpatch"]))
        if not ok:
            raise ProfileError(f"release {r['name']}: malformed vendor transform")
        if t["input_sha256"] != logical["vendor"][1]:
            raise ProfileError(f"release {r['name']}: the vendor transform is for another vendor image")


def release_digest(release: dict, suffix: str, payload: str) -> str:
    """One SHA-256 naming what was matched (for the report and the install record): the release's pins, the slot, the
    payload and the vendor transform, in a canonical encoding."""
    canon = json.dumps({"tag": release["tag"], "images": release["images"], "logical": release["logical"],
                        "suffix": suffix, "payload": payload, "transform": release.get("transform", "none")},
                       sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(canon.encode()).hexdigest()
