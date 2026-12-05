# SPDX-License-Identifier: AGPL-3.0-only
"""After something went wrong, the person is asked whether to send this session's log to BookedOS. Nothing is sent without
a typed y, and what is sent is exactly what "show" shows. The log itself never holds a serial number or the name of the
computer's user (diag.scrub)."""
import json
import ssl
import subprocess
import sys
import urllib.error
import urllib.request

import diag

URL = "https://logs.bookedos.dev/v1/log"
HEAD, TAIL = 60_000, 200_000        # characters kept of a very long log: its start and its end
MAX_BODY = 390_000                  # bytes the inbox takes


class NotSent(Exception):
    pass


def collect(log_path, since: float) -> str:
    """The session's log, and the firmware report the installer saved beside it when the firmware was checked."""
    text = log_path.read_text(encoding="utf-8", errors="replace")
    for f in sorted(log_path.parent.glob("firmware-identity-*.json")):
        if f.stat().st_mtime >= since:
            text += f"\n--- {f.name}\n{f.read_text(encoding='utf-8', errors='replace')}\n"
    return trim(diag.scrub(text))


def trim(text: str, head=HEAD, tail=TAIL) -> str:
    if len(text) <= head + tail:
        return text
    return text[:head] + f"\n[... {len(text) - head - tail} characters left out ...]\n" + text[-tail:]


def body(report: dict) -> bytes:
    data, part = b"", 1.0
    while not data or len(data) > MAX_BODY:
        data = json.dumps({**report, "log": trim(report["log"], int(HEAD * part), int(TAIL * part))}, ensure_ascii=False).encode("utf-8", "replace")
        part *= 0.7
    return data


def post(data: bytes, version: str) -> str:
    """Send it; the report's number comes back. A computer whose Python does not know the website's certificate authority
    (Windows adds those only when its own tools ask) sends it with its own curl."""
    agent = f"BookedOS-Installer/{version}"
    try:
        req = urllib.request.Request(URL, data, {"Content-Type": "application/json", "User-Agent": agent})
        with urllib.request.urlopen(req, timeout=45) as r:
            answer = r.read(4096)
    except urllib.error.HTTPError as e:
        answer = e.read(4096)
    except (OSError, ValueError) as first:
        if not isinstance(getattr(first, "reason", first), ssl.SSLError):      # anything else may have arrived: never twice
            raise NotSent(str(getattr(first, "reason", first))) from first
        try:
            answer = subprocess.run(["curl", "-sS", "-m", "45", "-A", agent, "-H", "Content-Type: application/json", "--data-binary", "@-", URL],
                                    input=data, capture_output=True, timeout=60, check=True).stdout
        except (OSError, subprocess.SubprocessError):
            raise NotSent(str(getattr(first, "reason", first))) from first
    try:
        got = json.loads(answer)
        report = got.get("report")
    except (ValueError, AttributeError):
        raise NotSent("the website's answer made no sense") from None
    if not report:
        raise NotSent(str(got.get("error") or "the website did not take it"))
    return str(report)


def offer(ui, job: str, image: str, version: str, since: float, send=post):
    """Ask, show, send. Never raises, never sends on an empty or closed input."""
    problem = ui.trouble[0] if ui.trouble else ""
    ui.trouble.clear()
    if not ui.log_path or ui.eof:
        return
    try:
        ui.say("\n  Something went wrong. Would you like to send this session's log to BookedOS, so it can be fixed?")
        ui.say("  It holds what this window showed and details of the device, its USB connection and this computer.")
        ui.say("  It holds no serial numbers, no personal files and not your user name.")
        text = None
        while True:
            said = ui.ask("Send it? (y = yes, s = show it first, Enter = no)").strip().lower()
            if text is None:
                text = collect(ui.log_path, since)
            if said not in ("s", "show"):
                break
            show(ui, text)
        if said not in ("y", "yes"):
            ui.say("  Not sent.")
            return
        contact = ui.ask("Your GitHub name, if you would like an answer (or press Enter)")
        ui.info("sending ...")
        report = send(body({"installer": version, "image": image, "job": job, "contact": contact, "problem": diag.scrub(problem),
                            "log": text}), version)
        ui.ok(f"sent, thank you. Your report number is {report}: mention it if you write about this on GitHub.")
    except KeyboardInterrupt:
        ui.say("\n  Not sent.")
    except Exception as e:  # noqa: BLE001 a log that cannot be sent never adds a problem of its own
        ui.info(f"the log could not be sent ({e}). It is saved here, and can be attached to a GitHub issue: {ui.log_path}")


def show(ui, text: str):
    """On the screen only: shown through ui.say it would land in the log a second time."""
    out = ui.out if ui.out else sys.stdout
    enc = getattr(out, "encoding", None) or "utf-8"
    print("\n" + text.encode(enc, "replace").decode(enc) + "\n", file=out, flush=True)
