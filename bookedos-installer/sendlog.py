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


NOTE_MAX = 4000                     # characters of a typed note
CAPS = {"note": NOTE_MAX, "contact": 200, "problem": 600}


def body(report: dict) -> bytes:
    """The request, with the log shortened until it fits. The typed fields are capped first, so they alone can never
    fill the body: until 2026-12-25 a very long note made this loop run for ever."""
    report = {k: (v[:CAPS[k]] if k in CAPS and isinstance(v, str) else v) for k, v in report.items()}
    data, part = b"", 1.0
    while not data or len(data) > MAX_BODY:
        if part < 0.01:
            raise NotSent("it is too big to send")
        data = json.dumps({**report, "log": trim(report["log"], int(HEAD * part), int(TAIL * part))}, ensure_ascii=False).encode("utf-8", "replace")
        part *= 0.7
    return data


def with_note(note: str, log: str) -> str:
    """The typed note at the END of the log text. The inbox keeps a report's log and a few short fields and nothing
    else, so a note sent as a field of its own was dropped there (review 2026-12-25); in the log it is kept, shown on
    the dashboard and fetched by the maintainer's tool like the rest, and the end of the log is what the owner's email
    quotes. body() keeps a long log's start and end, so the note is not what gets left out."""
    return f"{log.rstrip()}\n\nThe person's note:\n{note}\n" if note else log


def note_log(version: str, note: str) -> str:
    """What a note from the menu sends as its "log": the inbox takes only a text that says it is from the installer."""
    return with_note(note, f"BookedOS installer {version}\nA note sent from the installer's menu. No log goes with it.\n")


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
    sending = False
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
        ui.say("  Thank you for testing BookedOS: every log sent helps fix the installer for the next person.")
        ui.say("  Anything you want to add about what happened? Type it, and finish with an empty line (or just press Enter")
        ui.say("  to skip). Press Enter for a new line whenever you like: a very long single line stops taking letters.")
        extra = diag.scrub(ui.ask_lines("Your note", NOTE_MAX))
        contact = ask_contact(ui)
        ui.info("sending ...")
        data = body({"installer": version, "image": image, "job": job, "contact": contact, "note": extra,
                     "problem": diag.scrub(problem), "log": with_note(extra, text)})
        sending = True
        report = send(data, version)
        sending = False
        ui.ok(f"sent, thank you. Your report number is {report}: mention it if you write about this on GitHub or Reddit.")
    except KeyboardInterrupt:
        ui.say("\n  Stopped while sending: it may or may not have arrived." if sending else "\n  Not sent.")
    except Exception as e:  # noqa: BLE001 a log that cannot be sent never adds a problem of its own
        ui.info(f"the log could not be sent ({e}). It is saved here, and can be attached to a GitHub issue: {ui.log_path}")


CONTACT_PROMPT = "GitHub or Reddit username (say which) or email address, or press Enter to leave it out"


def ask_contact(ui) -> str:
    """How to be reached, for an update: a username or an email, never a name. Used only to answer this report; without
    one there is no way to get back to the person."""
    ui.say("  To get an update (a fix to try, or an answer), leave a GitHub or Reddit username, or an email address. It")
    ui.say("  is used only to reply to you about this, and nothing else. Without one there is no way to reach you.")
    return ui.ask(CONTACT_PROMPT, keep=False).strip()      # never in the session's log: that may be sent or posted later


def note(ui, version: str, send=post):
    """Send a note to the BookedOS team at any time (menu), with an optional way to be reached for an update. Never
    raises, never sends on an empty note or a closed input."""
    if getattr(ui, "eof", False):
        return
    sending = False
    try:
        ui.say("\n  Send a note to the BookedOS team: a bug, a question, something that went well, anything.")
        ui.say("  It holds only what you type here and the installer's version, nothing about the tablet or this computer.")
        ui.say("  Type your note and finish with an empty line (an empty first line cancels). Press Enter for a new line")
        ui.say("  whenever you like: a very long single line stops taking letters.")
        text = diag.scrub(ui.ask_lines("Your note", NOTE_MAX))
        if not text:
            ui.say("  Nothing sent.")
            return
        contact = ask_contact(ui)
        if ui.ask("Send this note now? (y = yes, Enter = no)").strip().lower() not in ("y", "yes"):
            ui.say("  Not sent.")
            return
        ui.info("sending ...")
        first = text.splitlines()[0]
        data = body({"installer": version, "kind": "note", "job": "note", "problem": first, "note": text,
                     "contact": contact, "log": note_log(version, text)})
        sending = True
        report = send(data, version)
        sending = False
        ui.ok(f"sent, thank you. Your note's number is {report}: mention it if you write about this on GitHub or Reddit.")
    except KeyboardInterrupt:
        ui.say("\n  Stopped while sending: it may or may not have arrived." if sending else "\n  Not sent.")
    except Exception as e:  # noqa: BLE001 a note that cannot be sent never becomes a problem of its own
        ui.info(f"the note could not be sent ({e}).")


def show(ui, text: str):
    """On the screen only: shown through ui.say it would land in the log a second time."""
    out = ui.out if ui.out else sys.stdout
    enc = getattr(out, "encoding", None) or "utf-8"
    print("\n" + text.encode(enc, "replace").decode(enc) + "\n", file=out, flush=True)
