#!/bin/bash
# SPDX-FileCopyrightText: 2026 The Teleset authors
# SPDX-License-Identifier: Apache-2.0
#
# Taps the centre of the first on-screen element whose text or description contains LABEL.
# Usage: tools/dev/tap.sh <adb serial> <label>

. "$(dirname "$0")/common.sh"
serial="${1:?serial}"
label="${2:?label}"

# uiautomator writes the dump to a file; /dev/tty does not reach adb's stdout on all devices.
"$ADB" -s "$serial" shell uiautomator dump /sdcard/teleset_ui.xml >/dev/null 2>&1 || true
hit=$("$ADB" -s "$serial" shell cat /sdcard/teleset_ui.xml 2>/dev/null \
  | tr -d '\r' | python3 "$TELESET_ROOT/tools/dev/uidump.py" "$label" | head -1 || true)
if [ -z "$hit" ]; then
  echo "not found on $serial: $label" >&2
  exit 1
fi
read -r x y text <<< "$hit"
"$ADB" -s "$serial" shell input tap "$x" "$y"
echo "tapped '$text' at $x,$y"
