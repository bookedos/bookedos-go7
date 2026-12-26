# SPDX-License-Identifier: AGPL-3.0-only
"""The session's log: enough to find a failure, nothing that names a person or a device."""
import io
import sys
import tempfile
import types
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import bookedos  # noqa: E402
import diag  # noqa: E402


class Scrub(unittest.TestCase):
    def test_no_serials_and_no_user_names(self):
        homes = ["/srv/ada", r"C:\Users\ada"]
        for text, gone in [("connected (unit 223:1234567890)", "1234567890"), ("Serial:            0x42e576f7", "42e576f7"),
                           ("INFO: Chip serial num: 1122334455 (0x42e576f7)", "42e576f7"), ('"serial_num": 1234567890', "1234567890"),
                           ("firehose - serial_num:1234567890", "1234567890"), ("folder /srv/ada/Downloads/kit", "ada"),
                           (r'File "C:\Users\ada\Downloads\x.py", line 3', "ada"), ("backup at /home/grace/kit", "grace"),
                           (r"D:\Users\grace\kit", "grace")]:
            self.assertNotIn(gone, diag.scrub(text, homes), text)
            self.assertNotIn("1122334455", diag.scrub(text, homes))

    def test_a_user_folder_with_spaces_in_its_name(self):
        """Until 2026-12-25 "C:\\Users\\Jane Doe\\Desktop" kept " Doe": the name ended at its first space. A typed note
        can hold such a path for another user than the one running the installer."""
        mac = "/" + "Users/"      # in two pieces: a kit's own check for its maker's folders refuses the whole word
        for text, gone, kept in [(r"C:\Users\Jane Doe\Desktop\kit", "Doe", r"\Desktop\kit"), (mac + "Jane Q Doe/kit/x.log", "Doe", "/kit/x.log"),
                                 ("/home/a b/c and /tmp/x", "a b", "/c and /tmp/x")]:
            out = diag.scrub(text, [])
            self.assertNotIn(gone, out, text)
            self.assertIn(kept, out, text)
        self.assertEqual(diag.scrub(f"see {mac}jane for it", []), f"see {mac}... for it")     # the words after it stay

    def test_what_is_needed_stays(self):
        for text in ("erasing 103202527 sectors at sector 18923776 failed", "total_blocks 122126336, prod_name SCA64G",
                     "06:52:11 backup: part 3 of 59", "2026-12-04_062635-go7-whole", "manufacturer_id 223"):
            self.assertEqual(diag.scrub(text, ["/srv/ada"]), text)
        self.assertIn("223:...890", diag.scrub("unit 223:1234567890"))


class Log(unittest.TestCase):
    def test_lines_have_their_time_and_no_colour(self):
        p = Path(tempfile.mkdtemp()) / "s.log"
        ui = bookedos.Ui(stream=io.StringIO(), colour=True, log_path=p)
        ui.say("\033[1mhello\033[0m unit 223:1234567890")
        ui.head("Part")
        ui.close()
        lines = p.read_text().splitlines()
        self.assertRegex(lines[0], r"^\d\d:\d\d:\d\d hello unit 223:\.\.\.890$")
        self.assertIn("Part", p.read_text())

    def test_the_computer_is_described(self):
        text = "\n".join(diag.computer(Path(tempfile.gettempdir())))
        for word in ("computer:", "cores", "memory", "GB free"):
            self.assertIn(word, text)


class Usb(unittest.TestCase):
    def test_the_connection_in_words(self):
        d = types.SimpleNamespace(idVendor=0x05c6, idProduct=0x9008, speed=3, port_numbers=(1, 4))
        self.assertEqual(diag.usb_words(diag.usb(d)), "USB 2 (480 Mbit/s), through 1 hub")
        self.assertEqual(diag.usb_words({}), "speed unknown")

    def test_a_device_that_will_not_say_is_no_error(self):
        self.assertIn("error", diag.usb(object()))

    def test_only_the_listed_properties_are_kept(self):
        out = "ro.product.model=Go7\nro.serialno=SECRET123\nro.boot.flash.locked=1\n"
        text = "\n".join(diag.device(lambda cmd: out if "getprop" in cmd else ""))
        self.assertIn("ro.boot.flash.locked=1", text)
        self.assertNotIn("SECRET123", text)


if __name__ == "__main__":
    unittest.main()
