# SPDX-License-Identifier: AGPL-3.0-only
"""session: the shapes edlclient's cmd_getstorageinfo returns; a read waits for a loader that answers late and
ends on one that refuses, stops sending or is gone (fast, shipped)."""
import re
import sys
import time
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import session as S  # noqa: E402

LINE = 'INFO: {"storage_info": {"total_blocks":122142720, "manufacturer_id":214, "serial_num":135792468}}'


class StorageInfo(unittest.TestCase):
    def test_tuple_from_the_tool(self):
        si = S.parse_storage_info((LINE, object()))
        self.assertEqual((si["manufacturer_id"], si["serial_num"]), (214, 135792468))

    def test_nothing_usable(self):
        for ret in (None, (None, object()), "INFO: no", 'INFO: {"storage_info": ', ()):
            self.assertEqual(S.parse_storage_info(ret), {})


class SectorReader(unittest.TestCase):
    def test_unaligned_ranges_through_whole_sectors(self):
        import admit
        disk = bytes(range(256)) * 64
        calls = []

        def read(off, n):
            calls.append((off, n))
            self.assertEqual((off % 512, n % 512), (0, 0))
            return disk[off:off + n]
        r = admit.sector_reader(read)
        for off, n in ((0, 1), (511, 2), (1000, 3000), (4096, 512), (5, 0)):
            self.assertEqual(r(off, n), disk[off:off + n])

    def test_cache_turns_small_reads_into_few_blocks_and_stops_at_the_end(self):
        import admit
        disk = bytes((i * 7) & 255 for i in range(3 * 8192 + 1024))
        calls = []

        def read(off, n):
            calls.append((off, n))
            self.assertEqual((off % 512, n % 512), (0, 0))
            self.assertLessEqual(off + n, len(disk))
            return disk[off:off + n]
        r = admit.sector_reader(read, block=8192, keep=2, limit=len(disk))
        for off in range(0, len(disk) - 100, 100):
            self.assertEqual(r(off, 100), disk[off:off + 100])
        self.assertEqual(len(calls), 4)                    # every block once, the last one short
        self.assertEqual(r(len(disk) - 10, 10), disk[-10:])
        self.assertEqual(r(0, 20000), disk[:20000])        # large reads go straight through


ACK_RAW = b'<?xml version="1.0" encoding="UTF-8" ?><data><response value="ACK" rawmode="true" /></data>'
ACK_END = b'<?xml version="1.0" encoding="UTF-8" ?><data><response value="ACK" rawmode="false" /></data>'
NAK = b'<?xml version="1.0" encoding="UTF-8" ?><data><log value="ERROR: read failed" /></data>' \
      b'<?xml version="1.0" encoding="UTF-8" ?><data><response value="NAK" rawmode="false" /></data>'


class _Line:
    """The loader's side of the USB line: bytes it sends, ("quiet", seconds) for a read that times out with
    nothing, "gone" for a line that answers every read at once with nothing."""
    def __init__(self, script):
        self.script, self.sent, self.xmlread = list(script), [], True

    def flush(self):
        pass

    def write(self, data):
        self.sent.append(bytes(data))

    def read(self, length=None, timeout=-1):
        if not self.script or self.script[0] == "gone":
            return b""
        item = self.script.pop(0)
        if isinstance(item, tuple):
            time.sleep(item[1])
            return b""
        if length is not None and len(item) > length:
            self.script.insert(0, item[length:])
            item = item[:length]
        return item


class _Xml:
    @staticmethod
    def getresponse(buf):
        m = re.search(rb'<response value="(\w+)"', bytes(buf))
        return {"value": m.group(1).decode()} if m else {}


class _Fh:
    def __init__(self, script):
        self.cdc, self.xml = _Line(script), _Xml()
        self.cfg = type("Cfg", (), {"SECTOR_SIZE_IN_BYTES": 512})()


def _session(script):
    lines = []
    s = S.Session(Path("."), Path("loader"), "", 0x05C6, 0x9008, log=lines.append)
    s.fh = _Fh(script)
    return s, lines


class PatientRead(unittest.TestCase):
    """2026-12-06: three installs ended in their final check on one read the tool gave up on after about four
    seconds, while the loader was still there (it took the restart command right after)."""
    DATA = bytes(range(256)) * 16          # 8 sectors

    def setUp(self):
        self.wait = S.READ_WAIT

    def tearDown(self):
        S.READ_WAIT = self.wait

    def test_plain_read(self):
        s, lines = _session([ACK_RAW, self.DATA, ACK_END])
        self.assertEqual(s.read(4096, len(self.DATA)), self.DATA)
        self.assertIn(b'start_sector="8"', s.fh.cdc.sent[0])
        self.assertIn(b'num_partition_sectors="8"', s.fh.cdc.sent[0])
        self.assertEqual((lines, s.lost, s.ops), ([], False, 1))

    def test_every_answer_late_and_the_data_pausing_still_reads(self):
        q = ("quiet", 0.25)
        s, lines = _session([q] * 6 + [ACK_RAW, q, q, self.DATA[:1024], q, q, q, self.DATA[1024:]] + [q] * 6 + [ACK_END])
        t0 = time.monotonic()
        self.assertEqual(s.read(0, len(self.DATA)), self.DATA)
        self.assertGreater(time.monotonic() - t0, 3.5)       # longer than the tool's own four quiet reads would allow
        self.assertFalse(s.lost)
        self.assertEqual(len(lines), 1)
        self.assertIn("slow but complete", lines[0])

    def test_answer_split_over_two_transfers(self):
        s, _ = _session([ACK_RAW[:40], ACK_RAW[40:], self.DATA, ACK_END[:30], ACK_END[30:]])
        self.assertEqual(s.read(0, len(self.DATA)), self.DATA)

    def test_refused_command_ends_the_session_and_says_so(self):
        s, lines = _session([NAK])
        with self.assertRaises(S.SessionLost):
            s.read(0, len(self.DATA))
        self.assertTrue(s.lost)
        self.assertIn("refused the command", lines[-1])

    def test_no_command_answer_in_time(self):
        S.READ_WAIT = 0.6
        s, lines = _session([("quiet", 0.25)] * 10)
        with self.assertRaises(S.SessionLost):
            s.read(0, len(self.DATA))
        self.assertIn("no answer from the loader", lines[-1])
        self.assertNotIn("line is gone", lines[-1])

    def test_data_that_stops(self):
        S.READ_WAIT = 0.6
        s, lines = _session([ACK_RAW, self.DATA[:512]] + [("quiet", 0.25)] * 10)
        with self.assertRaises(S.SessionLost):
            s.read(0, len(self.DATA))
        self.assertIn("the data stopped at 512 of 4096 bytes", lines[-1])

    def test_no_closing_answer(self):
        S.READ_WAIT = 0.6
        s, lines = _session([ACK_RAW, self.DATA] + [("quiet", 0.25)] * 10)
        with self.assertRaises(S.SessionLost):
            s.read(0, len(self.DATA))
        self.assertIn("all data in", lines[-1])
        self.assertIn("no answer from the loader", lines[-1])

    def test_bad_closing_answer(self):
        s, lines = _session([ACK_RAW, self.DATA, NAK])
        with self.assertRaises(S.SessionLost):
            s.read(0, len(self.DATA))
        self.assertIn("then the loader answered", lines[-1])

    def test_a_line_that_is_gone_ends_quickly(self):
        for script in (["gone"], [ACK_RAW, "gone"], [ACK_RAW, self.DATA, "gone"]):
            s, lines = _session(script)
            t0 = time.monotonic()
            with self.assertRaises(S.SessionLost):
                s.read(0, len(self.DATA))
            self.assertLess(time.monotonic() - t0, 8)
            self.assertTrue(lines)


if __name__ == "__main__":
    unittest.main()
