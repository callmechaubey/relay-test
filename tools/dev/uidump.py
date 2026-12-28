#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 The Teleset authors
# SPDX-License-Identifier: Apache-2.0
"""Finds on-screen elements in a uiautomator XML dump.

    adb shell uiautomator dump /dev/tty | python3 tools/dev/uidump.py "REDMI 8"

Prints one line per match: "<centre x> <centre y> <text or description>". Matching is
case-insensitive and checks both the visible text and the content description.
"""

import re
import sys
import xml.etree.ElementTree as ET

BOUNDS = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")


def main() -> int:
    if len(sys.argv) != 2:
        print(__doc__, file=sys.stderr)
        return 2
    needle = sys.argv[1].lower()
    raw = sys.stdin.read()
    start = raw.find("<?xml")
    if start < 0:
        start = raw.find("<hierarchy")
    if start < 0:
        print("no uiautomator XML on stdin", file=sys.stderr)
        return 1
    root = ET.fromstring(raw[start:].strip())
    found = 0
    for node in root.iter("node"):
        label = node.get("text") or node.get("content-desc") or ""
        if needle not in label.lower():
            continue
        match = BOUNDS.search(node.get("bounds", ""))
        if not match:
            continue
        x1, y1, x2, y2 = (int(v) for v in match.groups())
        print(f"{(x1 + x2) // 2} {(y1 + y2) // 2} {label}")
        found += 1
    return 0 if found else 1


if __name__ == "__main__":
    sys.exit(main())
