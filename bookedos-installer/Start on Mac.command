#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-only
# BookedOS installer for macOS. Double-click this file. The first time, macOS may say it cannot check the
# file: open System Settings > Privacy & Security, scroll down, click "Open Anyway", then double-click again.
DIR="$(cd "$(dirname "$0")" && pwd -P)" || exit 1
# the installer itself is in installer-files (a kit from before 3.2 had it next to this file)
SRC="$DIR/installer-files"; [ -f "$SRC/bookedos.py" ] || SRC="$DIR"
cd "$SRC" || exit 1
# Files that came in a download carry macOS's quarantine flag, which stops this folder's own Python and USB
# library from loading. They are the installer's own files: take the flag off them. macOS does not take it off a
# read-only file, and the USB library was one in kits up to 1.1.11 (a user's log, 2026-12-16): make them writable first.
chmod -R u+w "$SRC/payload/runtime" "$SRC/payload/python" 2>/dev/null
xattr -dr com.apple.quarantine "$DIR" 2>/dev/null
case "$(uname -m)" in
  arm64) BUNDLED="$SRC/payload/python/macos-arm64/bin/python3.12" ;;
  *)     BUNDLED="$SRC/payload/python/macos-x86_64/bin/python3.12" ;;
esac
PY=""
if [ -f "$BUNDLED" ]; then
  [ -x "$BUNDLED" ] || chmod +x "$BUNDLED" 2>/dev/null
  "$BUNDLED" -I -c 'import sys' 2>/dev/null && PY="$BUNDLED"
fi
if [ -z "$PY" ]; then
  for c in python3.14 python3.13 python3.12 python3.11 python3.10 python3; do
    if command -v "$c" >/dev/null 2>&1 && "$c" -c 'import sys; sys.exit(0 if sys.version_info >= (3,10) else 1)' 2>/dev/null; then PY="$c"; break; fi
  done
fi
if [ -z "$PY" ]; then
  echo "This BookedOS folder is incomplete: its Python is missing. Download it again."
  read -r -p "Press Enter to close."
  exit 1
fi
"$PY" -I -W ignore bookedos.py "$@"
RC=$?
echo
# the installer's own result is this file's result: a closing prompt that meets the end of its input is not a failure
read -r -p "Press Enter to close." || true
exit $RC
