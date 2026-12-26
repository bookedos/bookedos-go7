# SPDX-License-Identifier: AGPL-3.0-only
"""Run the installer's tests in several processes at once: the same tests as one long run, in a fraction of the time.

    python3 tests/parallel.py                          every test
    python3 tests/parallel.py test_diag test_sendlog   these modules only
    python3 tests/parallel.py -j 3 ...                 at most 3 processes (default: the computer's cores, 6 at most)

The tests are listed first, dealt out in small groups, and counted at the end: a test that did not run is a failure."""
import os
import re
import subprocess
import sys
import time
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

HERE = Path(__file__).resolve().parent
GROUP = 4
# these start the whole installer, which lets only one copy run at a time: one process, one after another
TOGETHER = ("test_installer", "test_selfupdate")


def ids(suite):
    for t in suite:
        if isinstance(t, unittest.TestSuite):
            yield from ids(t)
        else:
            yield t.id()


def listed(modules):
    sys.path[:0] = [str(HERE.parent), str(HERE)]
    loader = unittest.TestLoader()
    suite = loader.loadTestsFromNames(modules) if modules else loader.discover(str(HERE))
    if loader.errors:
        sys.exit("\n".join(loader.errors))
    return list(ids(suite))


def run(group):
    env = {**os.environ, "PYTHONPATH": os.pathsep.join([str(HERE.parent), str(HERE)]), "PYTHONIOENCODING": "utf-8"}
    r = subprocess.run([sys.executable, "-m", "unittest", *group], cwd=HERE.parent, env=env, stdin=subprocess.DEVNULL,
                       stdout=subprocess.PIPE, stderr=subprocess.STDOUT, encoding="utf-8", errors="replace")
    ran = re.search(r"^Ran (\d+) tests?", r.stdout, re.M)
    skipped = re.search(r"skipped=(\d+)", r.stdout)
    return group, r.returncode, int(ran[1]) if ran else 0, int(skipped[1]) if skipped else 0, r.stdout


def main():
    args, jobs = sys.argv[1:], min(6, os.cpu_count() or 2)
    if args[:1] == ["-j"]:
        jobs, args = int(args[1]), args[2:]
    tests, began = listed(args), time.time()
    if not tests:
        sys.exit("no tests found")
    together = [t for t in tests if t.split(".")[0] in TOGETHER]
    groups, last = ([together] if together else []), None
    for t in (t for t in tests if t.split(".")[0] not in TOGETHER):      # a group never mixes two classes
        owner = t.rsplit(".", 1)[0]
        if owner != last or len(groups[-1]) >= GROUP:
            groups.append([])
        groups[-1].append(t)
        last = owner
    ran = skipped = 0
    bad = []
    with ThreadPoolExecutor(jobs) as pool:
        for group, code, n, s, out in pool.map(run, groups):
            ran, skipped = ran + n, skipped + s
            if code or n != len(group):
                bad.append(group)
                print(out, flush=True)
    print(f"Ran {ran} of {len(tests)} tests in {time.time() - began:.0f}s, {jobs} at a time")
    if bad or ran != len(tests):
        print("FAILED: " + ", ".join(" ".join(g) for g in bad))
        return 1
    print("OK" + (f" (skipped={skipped})" if skipped else ""))
    return 0


if __name__ == "__main__":
    sys.exit(main())
