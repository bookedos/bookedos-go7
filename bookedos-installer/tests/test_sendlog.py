# SPDX-License-Identifier: AGPL-3.0-only
"""Sending a log after a failure: only on a typed y, exactly what was shown, and never a new problem of its own."""
import io
import json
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
        self.sent = []

    def offer(self, *answers, send=None):
        def got(data, version):
            self.sent.append(json.loads(data))
            return "BK-TEST22"
        with mock.patch("builtins.input", side_effect=list(answers)):
            sendlog.offer(self.ui, "Install", "BookedOS 9", "9.9", 0, send=send or got)
        return self.ui.out.getvalue()

    def test_yes_sends_the_log_the_problem_and_the_name(self):
        self.ui.bad("erasing failed on unit 223:4240239109")
        (self.logs / "firmware-identity-1.json").write_text('{"refusals": ["not known"]}')
        out = self.offer("y", "someone")
        r = self.sent[0]
        self.assertEqual((r["job"], r["contact"], r["image"]), ("Install", "someone", "BookedOS 9"))
        self.assertIn("erasing failed", r["problem"])
        self.assertIn("not known", r["log"])
        self.assertNotIn("4240239109", json.dumps(r))
        self.assertIn("BK-TEST22", out)
        self.assertEqual(self.ui.trouble, [])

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
        out = self.offer("s", "y", "")
        self.assertIn(self.sent[0]["log"], out)
        self.assertEqual((self.logs / "session-1.log").read_text().count("BookedOS installer 9.9"), 1)

    def test_no_connection_says_where_the_log_is(self):
        def down(*_):
            raise sendlog.NotSent("no internet")
        self.ui.bad("x")
        out = self.offer("y", "", send=down)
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
            def __init__(s, env, ui, *a, **k):
                s.ui = ui

            def run(s):
                for t in trouble:
                    s.ui.bad(t)
                return result
        with mock.patch.object(anyfw, "Install", Job), mock.patch.object(sendlog, "offer") as offer, \
                mock.patch("builtins.input", side_effect=["1", "5"]):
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


if __name__ == "__main__":
    unittest.main()
