#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Try a freshly built display service on a Go 7 with Rooted debugging, without installing it, and time a scroll.

  python3 tools/refresh_try.py on FILE        run FILE instead of the built-in service (gone after a restart; if it stops, the built-in one starts)
  python3 tools/refresh_try.py off            back to the built-in service, every line this tool added taken out
  python3 tools/refresh_try.py measure NAME   three drags over Android's Settings list: how often the glass is repainted, and when it rests
  python3 tools/refresh_try.py key K=V ...    a line in the service's override (move_cut=0, dark_move=0 ...); K= takes it out
  python3 tools/refresh_try.py status

Run "off" BEFORE Rooted debugging is switched off. The switch restarts adb, and everything started through it goes too: the
test service and the fallback with it, so NO display service runs and the glass stands still until a restart (2027-01-01).

Nothing is tapped and no app but Android's Settings is opened; the mode and theme stay as the device has them.
"""
import os, re, subprocess, sys, tempfile, time
SER = os.environ.get("BOOKEDOS_SERIAL") or sys.exit("name the device first: BOOKEDOS_SERIAL=<serial from adb devices>"); HERE = os.path.dirname(os.path.abspath(__file__))
TRY, OVR, KEEP, TRACE, F = "/data/local/tmp/epdbridge.try", "/data/local/onyx/epd.override", "/data/local/tmp/refresh-try.override", "/data/local/tmp/epd-sends.log", "/data/local/tmp/go7-finger.sh"
OUT = os.environ.get("REFRESH_TRY_OUT") or os.path.join(tempfile.gettempdir(), "refresh-try")

def adb(*a, **k): return subprocess.run(["adb", "-s", SER, *a], capture_output=True, text=True, stdin=subprocess.DEVNULL, timeout=k.get("timeout", 60))
def sh(c, **k): return adb("shell", c, **k).stdout.replace("\r", "")
def need_root():
    if sh("id -u").strip() != "0": sys.exit("the Go 7 is not connected, or Rooted debugging is off")
def keep(): sh(f"[ -f {KEEP} ] || cp -p {OVR} {KEEP} 2>/dev/null || : > {KEEP}")
def setkeys(kv):
    """Lines in the override, in place (same file, owner and label); the service compares the file's time in whole seconds."""
    keep(); names = "|".join(re.escape(k) for k, _ in kv)
    add = "".join(f"echo {k}={v} >> {OVR}; " for k, v in kv if v != "")
    sh(f"touch {OVR}; grep -vE '^({names})=' {OVR} > {KEEP}.new; cat {KEEP}.new > {OVR}; rm -f {KEEP}.new; {add} sleep 1.1; touch {OVR}; sleep 3.5")
def running():
    t, b = bool(sh("pidof epdbridge.try").strip()), bool(sh("pidof epdbridge").strip())   # a killed try's own wrapper starts the built-in one again
    return "BOTH" if t and b else "test" if t else "built-in" if b else "NONE"

def on(path):
    need_root(); keep()
    if "installing" in sh("ls /metadata/bookedos 2>/dev/null; ls /data/misc/bookedos 2>/dev/null") or sh("pgrep -f EngineMain").strip(): sys.exit("an update is being installed: try again when it is done")
    adb("push", path, TRY + ".new")
    sh(f"kill $(pidof epdbridge.try) 2>/dev/null; sleep 1.5; stop epdbridge; sleep 1.5; mv {TRY}.new {TRY}; chmod 755 {TRY}; (setsid sh -c '{TRY}; start epdbridge' </dev/null >/dev/kmsg 2>&1 &); sleep 6")
    print("running:", running(), sh(f"sha256sum {TRY}")[:16])
def off():
    need_root()
    sh(f"kill $(pidof epdbridge.try) 2>/dev/null; sleep 2; start epdbridge; [ -f {KEEP} ] && cat {KEEP} > {OVR} && touch {OVR}; rm -f {KEEP} {TRY} {F} {TRACE}; sleep 3")
    print("running:", running(), "| left over:", sh(f"ls {KEEP} {TRY} {F} {TRACE} 2>/dev/null").split() or "nothing")

def measure(name):
    need_root(); adb("push", f"{HERE}/go7-finger.sh", F)
    if running() not in ("test", "built-in"): sys.exit(f"{running()} running: two services paint over each other, or none paints; nothing measured")
    had = "send_trace=1" in sh(f"cat {OVR}"); setkeys([("send_trace", "1")]) if not had else None
    sh("input keyevent KEYCODE_WAKEUP; am start -S -a android.settings.SETTINGS >/dev/null 2>&1; sleep 4")
    if "com.android.settings" not in sh("dumpsys window | grep mCurrentFocus"): sys.exit("Android's Settings is not in front (locked?): nothing was touched")
    sh(f": > {TRACE}"); rows = []
    for y0, y1 in ((1300, 500), (1300, 500), (500, 1300)):
        o = sh(f"sh {F} swipe 632 {y0} {y1} 80; sleep 4"); m = re.findall(r"(start|end) ([\d.]+)", o); rows.append((float(m[0][1]), float(m[1][1])))
    log = sh(f"cat {TRACE}"); os.makedirs(OUT, exist_ok=True); open(f"{OUT}/sends-{name}.log", "w").write(log + "".join(f"# drag {a} {b}\n" for a, b in rows))
    S = [l.split() for l in log.splitlines() if re.match(r"[\d.]+ \d+ \w+ \d+ \d", l)]
    S = [(float(s[0]), s[2], int(s[3]), int(s[4])) for s in S if s[9] == "0"]
    print(f"{name}: {running()}, {sh('cmd uimode night').strip()}")
    for a, b in rows:
        d = [s for s in S if a <= s[0] <= b]; af = [s for s in S if b < s[0] < b + 4]; gaps = [round((y[0] - x[0]) * 1000) for x, y in zip(d, d[1:])]
        print(f"  drag {b - a:.1f} s: {len(d)} paints, {len(d) / (b - a):.1f} a second, first after {1000 * (d[0][0] - a):.0f} ms, longest gap {max(gaps or [0])} ms, waveforms {sorted(set(s[2] for s in d))}" if d else f"  drag {b - a:.1f} s: no paint at all")
        print("    after the lift: " + (", ".join(f"+{1000 * (s[0] - b):.0f} ms {s[1]} wave {s[2]}{' full' if s[3] else ''}" for s in af) or "nothing"))
    if not had: setkeys([("send_trace", "")])

a = sys.argv[1:]
if a[:1] == ["on"] and len(a) == 2: on(a[1])
elif a == ["off"]: off()
elif a[:1] == ["measure"] and len(a) == 2: measure(re.sub(r"[^\w.-]", "", a[1]))
elif a[:1] == ["key"] and len(a) > 1 and all(re.fullmatch(r"[a-z0-9_]+=[a-z0-9]*", x) for x in a[1:]): need_root(); setkeys([x.split("=", 1) for x in a[1:]]); print("set")
elif a == ["status"]: need_root(); print("running:", running()); print(sh(f"cat {OVR}"))
else: sys.exit(__doc__)
