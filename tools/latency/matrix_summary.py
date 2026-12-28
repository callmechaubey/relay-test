#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 The Teleset authors
# SPDX-License-Identifier: Apache-2.0
"""One summary row for one run of the app-open scenario (see matrix.sh).

Usage: matrix_summary.py <run directory> "<knobs>"

Reads analysis.txt (from control_latency.py) and the two scenario logs in the run directory, and
prints one markdown table row. Taps 0-9 are the app opens, taps 11-50 the keypad digits.
"""

import re
import statistics
import sys
from pathlib import Path

ROW = re.compile(r"^\s*(\d+)\s+([\d.]+)\s+([\d.]+)\s*$")
LOST = re.compile(r"lost=(\d+)")


def percentile(values, p):
    ordered = sorted(values)
    return ordered[min(len(ordered) - 1, round(p / 100 * (len(ordered) - 1)))]


def fmt(values, how):
    if not values:
        return "none"
    return f"{how(values):.1f}"


def main():
    run = Path(sys.argv[1])
    knobs = sys.argv[2]
    visible = {}
    for line in (run / "analysis.txt").read_text(errors="replace").splitlines():
        m = ROW.match(line)
        if m:
            visible[int(m.group(1))] = float(m.group(3))
    opens = [v for k, v in visible.items() if k <= 9]
    keypad = [v for k, v in visible.items() if 11 <= k <= 50]

    ctrl = (run / "taps_ctrl_taps.log").read_text(errors="replace")
    ctld = (run / "taps_ctld_taps.log").read_text(errors="replace")
    lost = [int(x) for x in LOST.findall(ctrl)]
    frames_lost = lost[-1] - lost[0] if len(lost) >= 2 else 0

    print(
        f"| `{knobs}` | {fmt(opens, statistics.median)} | {fmt(keypad, statistics.median)} | "
        f"{fmt(keypad, lambda v: percentile(v, 90))} | {frames_lost} | "
        f"{ctld.count('a queued frame was dropped')} | {ctld.count('the receiver lost a frame')} | "
        f"{ctrl.count('this phone lost a frame')} | {ctld.count('still keyframe')} |"
    )


if __name__ == "__main__":
    main()
