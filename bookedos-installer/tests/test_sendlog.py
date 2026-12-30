# SPDX-License-Identifier: AGPL-3.0-only
"""Sending a log after a failure: only on a typed y, exactly what was shown, and never a new problem of its own."""
import io
import json
import re
import ssl
import subprocess
import sys
import tempfile
import types
import unittest
import urllib.error
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parent
sys.path[:0] = [str(HERE.parent)]

import anyfw  # noqa: E402
import bookedos  # noqa: E402
import sendlog  # noqa: E402


class Case(unittest.TestCase):
    def setUp(self):
        self.td = tempfile.TemporaryDirectory()
        self.addCleanup(self.td.cleanup)
        self.logs = Path(self.td.name) / "logs"
        self.ui = bookedos.Ui(stream=io.StringIO(), colour=False, log_path=self.logs / "session-1.log")
        self.addCleanup(self.ui.close)
        self.ui.say("BookedOS installer 9.9")
        self.ui.input_waiting = lambda: False          # nothing pasted ahead, unless a test says so
        self.sent = []

    def offer(self, *answers, send=None):
        def got(data, version):
            self.sent.append(json.loads(data))
            return "BK-TEST22"
        with mock.patch("builtins.input", side_effect=list(answers)):
            sendlog.offer(self.ui, "Install", "BookedOS 9", "9.9", 0, send=send or got)
        return self.ui.out.getvalue()

    def send_note(self, *answers, send=None):
        def got(data, version):
            self.sent.append(json.loads(data))
            return "BK-NOTE9"
        with mock.patch("builtins.input", side_effect=list(answers)):
            sendlog.note(self.ui, "9.9", send=send or got)
        return self.ui.out.getvalue()

    def test_yes_sends_the_log_the_problem_the_note_and_the_contact(self):
        self.ui.bad("erasing failed on unit 223:4240239109")
        (self.logs / "firmware-identity-1.json").write_text('{"refusals": ["not known"]}')
        out = self.offer("y", "it stopped at 50%", "", "someone")       # send?, note, its closing empty line, contact
        r = self.sent[0]
        self.assertEqual((r["job"], r["contact"], r["image"]), ("Install", "someone", "BookedOS 9"))
        self.assertEqual(r["note"], "it stopped at 50%")
        self.assertIn("erasing failed", r["problem"])
        self.assertIn("not known", r["log"])
        self.assertNotIn("4240239109", json.dumps(r))
        self.assertIn("BK-TEST22", out)
        self.assertEqual(self.ui.trouble, [])

    def test_the_note_after_a_problem_rides_in_the_log_and_is_scrubbed(self):
        """The inbox keeps the log and a few short fields: a note sent only as a field of its own is stored nowhere."""
        self.ui.bad("x")
        self.offer("y", "it showed 223:4240239109", "then it stopped", "", "")
        log = self.sent[0]["log"]
        self.assertTrue(log.endswith("The person's note:\nit showed 223:...109\nthen it stopped\n"), log[-200:])
        self.assertIn("BookedOS installer", log)
        self.assertNotIn("4240239109", json.dumps(self.sent[0]))

    def test_a_note_is_sent_with_a_contact(self):
        out = self.send_note("found a small typo in the menu", "", "me@example.com", "y")
        r = self.sent[0]
        self.assertEqual((r["kind"], r["note"], r["contact"]), ("note", "found a small typo in the menu", "me@example.com"))
        self.assertIn("BK-NOTE9", out)

    def test_a_note_holds_what_was_typed_and_the_version_and_nothing_else(self):
        self.send_note("the menu is clear", "thank you", "", "u/reader", "y")
        r = self.sent[0]
        self.assertEqual(r, {"installer": "9.9", "kind": "note", "job": "note", "problem": "the menu is clear",
                             "note": "the menu is clear\nthank you", "contact": "u/reader",
                             "log": sendlog.note_log("9.9", "the menu is clear\nthank you")})
        self.assertNotIn("session-1", r["log"])

    def test_the_inbox_takes_a_note(self):
        """The inbox's rule (bookedos-dash logs/worker.js, clean): the log says it is from the installer and the version
        starts with a number. A note sent with an empty log was refused there with "This is not an installer log."."""
        self.send_note("hello", "", "", "y")
        r = self.sent[0]
        self.assertIn("BookedOS installer", r["log"])
        self.assertRegex(r["installer"], r"^\d+\.\d+")
        self.assertTrue(r["log"].rstrip().endswith("hello"))          # the owner's email quotes the end of the log

    def test_a_pasted_note_of_several_lines_stays_one_note(self):
        self.send_note("line one", "line two", "line three", "", "u/me", "y")
        self.assertEqual((self.sent[0]["note"], self.sent[0]["contact"]), ("line one\nline two\nline three", "u/me"))

    def test_an_empty_line_inside_a_paste_does_not_end_the_note(self):
        waiting = iter([True, False])            # after the first empty line more is waiting; after the second, nothing
        self.ui.input_waiting = lambda: next(waiting)
        self.send_note("first part", "", "second part", "", "u/me", "y")
        self.assertEqual((self.sent[0]["note"], self.sent[0]["contact"]), ("first part\n\nsecond part", "u/me"))

    def test_an_empty_note_sends_nothing(self):
        # the answers after the empty note would send it if the note were not looked at
        self.send_note("", "u/me", "y")
        self.send_note("   ", "u/me", "y")      # whitespace only is still empty: it cancels
        self.assertEqual(self.sent, [])
        self.assertIn("Nothing sent.", self.ui.out.getvalue())

    def test_a_note_needs_a_typed_yes(self):
        self.send_note("a bug", "", "", "")       # Enter at the send prompt
        self.send_note("a bug", "", "", "nope")
        self.assertEqual(self.sent, [])

    def test_a_note_that_cannot_be_sent_says_so_and_never_becomes_a_problem(self):
        def down(*_):
            raise sendlog.NotSent("no internet")
        out = self.send_note("a bug", "", "", "y", send=down)
        self.assertIn("the note could not be sent (no internet)", out)
        self.assertEqual(self.ui.trouble, [])

    def test_a_note_keeps_no_serial_number(self):
        self.send_note("it showed 223:4240239109 on screen", "", "", "y")
        self.assertNotIn("4240239109", json.dumps(self.sent[0]))

    def test_the_note_and_the_contact_stay_out_of_the_session_log(self):
        """The log can be sent later or attached to a public issue: an address typed for one note must not go with it."""
        self.send_note("my private remark", "", "jane.doe@example.com", "y")
        self.ui.bad("x")
        self.offer("y", "another remark", "", "second@example.com")
        kept = (self.logs / "session-1.log").read_text()
        for word in ("jane.doe", "second@", "private remark", "another remark"):
            self.assertNotIn(word, kept)
        self.assertNotIn("jane.doe", self.sent[1]["log"])       # the later log send does not carry the earlier contact
        self.assertNotIn("private remark", self.sent[1]["log"])

    def test_a_note_stopped_or_closed_at_any_prompt_sends_nothing(self):
        for answers in ((KeyboardInterrupt(),), ("a bug", KeyboardInterrupt()), ("a bug", "", KeyboardInterrupt()),
                        ("a bug", "", "u/me", KeyboardInterrupt()), (EOFError(),), ("a bug", EOFError(), EOFError(), EOFError())):
            self.ui.eof = False
            self.send_note(*answers)            # and it does not raise
        self.assertEqual(self.sent, [])
        self.assertIn("Not sent.", self.ui.out.getvalue())

    def test_a_note_stopped_while_sending_is_not_called_unsent(self):
        def stopped(*_):
            raise KeyboardInterrupt()
        out = self.send_note("a bug", "", "", "y", send=stopped)
        self.assertIn("may or may not have arrived", out)
        self.assertNotIn("Not sent.", out)

    def test_a_very_long_note_is_cut_and_still_fits(self):
        self.send_note("x" * 9000, "", "", "y")
        self.assertEqual(len(self.sent[0]["note"]), sendlog.NOTE_MAX)
        data = sendlog.body({"installer": "9.9", "note": "y" * 500_000, "contact": "c" * 9000, "log": "BookedOS installer"})
        self.assertLessEqual(len(data), sendlog.MAX_BODY)       # and this returned at all: it used to run for ever

    def test_a_note_survives_a_huge_log(self):
        text = sendlog.with_note("the note", "BookedOS installer 9.9\n" + "é\n" * 900_000)
        self.assertTrue(json.loads(sendlog.body({"installer": "9.9", "log": text}))["log"].endswith("the note\n"))

    def test_nobody_is_asked_for_a_name(self):
        out = self.send_note("a bug", "", "u/me", "y")
        self.ui.bad("x")
        out += self.offer("y", "", "")
        out += (self.logs / "session-1.log").read_text()          # the questions themselves: they go to the prompt, not the screen text
        self.assertIn("GitHub or Reddit username", out)
        self.assertIsNone(re.search(r"\bname\b", out.lower().replace("not your user name", "")), out)
        self.assertIn("username", out)

    def test_only_a_typed_yes_sends(self):
        for a in ("", "n", "what"):
            self.ui.bad("x")
            self.offer(a)
        self.ui.bad("x")
        self.offer(EOFError())                # the input closed under it
        self.ui.bad("x")
        self.offer(KeyboardInterrupt())
        self.assertEqual(self.sent, [])

    def test_shown_first_is_what_is_sent_and_not_logged_again(self):
        self.ui.bad("x")
        out = self.offer("s", "y", "", "")      # show, send?, no note, no contact
        self.assertIn(self.sent[0]["log"], out)
        self.assertEqual((self.logs / "session-1.log").read_text().count("BookedOS installer 9.9"), 1)

    def test_no_connection_says_where_the_log_is(self):
        def down(*_):
            raise sendlog.NotSent("no internet")
        self.ui.bad("x")
        out = self.offer("y", "", "", send=down)    # send?, no note, no contact
        self.assertIn("session-1.log", out)

    def test_a_huge_log_fits_the_inbox_and_keeps_both_ends(self):
        data = sendlog.body({"installer": "9.9", "log": "START" + "é\n\"" * 900_000 + "END"})
        log = json.loads(data)["log"]
        self.assertLessEqual(len(data), sendlog.MAX_BODY)
        self.assertTrue(log.startswith("START") and log.endswith("END"))

    def test_curl_only_when_the_certificate_is_the_problem(self):
        ran = types.SimpleNamespace(stdout=b'{"report": "BK-CURL22"}')
        with mock.patch("urllib.request.urlopen", side_effect=urllib.error.URLError(ssl.SSLCertVerificationError("unknown"))), \
                mock.patch.object(subprocess, "run", return_value=ran):
            self.assertEqual(sendlog.post(b"{}", "9.9"), "BK-CURL22")
        with mock.patch("urllib.request.urlopen", side_effect=urllib.error.URLError(TimeoutError("slow"))), \
                mock.patch.object(subprocess, "run") as run:
            self.assertRaises(sendlog.NotSent, sendlog.post, b"{}", "9.9")
            run.assert_not_called()

    def menu(self, result, trouble, dry=False):
        """Choose Install, whose job says `trouble` and returns `result`, then quit; was the log offered?"""
        image = Path(self.td.name) / "image"
        image.mkdir(exist_ok=True)
        (image / "manifest.json").write_text('{"layout": "any", "display": "BookedOS 9"}')

        class Job:
            locked = False

            def __init__(s, env, ui, *a, **k):
                s.ui = ui

            def run(s):
                for t in trouble:
                    s.ui.bad(t)
                return result
        with mock.patch.object(anyfw, "Install", Job), mock.patch.object(sendlog, "offer") as offer, \
                mock.patch("builtins.input", side_effect=["1", "7"]):      # Install, then Quit (7th since the note item)
            bookedos.menu(self.ui, types.SimpleNamespace(dry_run=dry), None, image, image)
        return offer.called

    def test_when_the_menu_asks(self):
        self.assertTrue(self.menu("", ["it broke"]))
        self.assertTrue(self.menu("started", ["health check failed"]))
        self.assertFalse(self.menu("verified", ["that code does not match"]))      # got past it
        self.assertFalse(self.menu("", []))                                        # the person went back
        self.assertFalse(self.menu("", ["it broke"], dry=True))

    def test_choosing_not_to_go_on_is_not_a_problem(self):
        anyfw.explain(self.ui, anyfw.Declined("not confirmed"))
        self.assertEqual(self.ui.trouble, [])
        anyfw.explain(self.ui, anyfw.Stop("no EDL connection"))
        self.assertEqual(self.ui.trouble, ["no EDL connection"])

    def note_from_the_menu(self, layout, dry=False):
        image = Path(self.td.name) / f"image-note-{layout}-{dry}"
        image.mkdir()
        (image / "manifest.json").write_text(json.dumps({"layout": layout, "display": "BookedOS 9"}))
        ran = []
        jobs = {n: mock.patch.object(anyfw, n, side_effect=lambda *a, _n=n, **k: ran.append(_n)) for n in ("Install", "Unlock", "BackupJob")}
        # the "Send a note to BookedOS" item is the 6th in both menus, Quit the 7th
        with mock.patch.object(sendlog, "note") as note, mock.patch("builtins.input", side_effect=["6", "7"]), \
                jobs["Install"], jobs["Unlock"], jobs["BackupJob"], mock.patch.object(bookedos, "Upgrade", side_effect=lambda *a, **k: ran.append("Upgrade")):
            bookedos.menu(self.ui, types.SimpleNamespace(dry_run=dry), None, image, image)
        self.assertEqual(ran, [], "the note item started another job")
        return note

    def test_the_menu_can_send_a_note(self):
        note = self.note_from_the_menu("any")
        self.assertTrue(note.called)
        self.assertEqual(note.call_args.args[1], bookedos.VERSION)

    def test_the_other_menu_can_send_a_note_too(self):
        self.assertTrue(self.note_from_the_menu("m3").called)

    def test_a_dry_run_sends_no_note(self):
        for layout in ("any", "m3"):
            self.assertFalse(self.note_from_the_menu(layout, dry=True).called)
        self.assertIn("dry run: a note is not sent", self.ui.out.getvalue())


if __name__ == "__main__":
    unittest.main()
