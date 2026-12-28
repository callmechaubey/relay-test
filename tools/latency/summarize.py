#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 The Teleset authors
# SPDX-License-Identifier: Apache-2.0
"""Summarises one latency run written by tools/latency/measure.sh.

Reads line.txt (LINE readouts sampled from the controller screen), controller.txt (the
controller's per-second stats lines) and encoder.txt (the controlled phone's encoder
lines), prints a table, and writes summary.json next to them.
"""

import json
import pathlib
import re
import statistics
import sys

STATS = re.compile(
    r"stats line=(\d+)ms rtt=(\d+)ms (?:offset=-?\d+us )?queue=(\d+)ms loss=([\d.]+)% bitrate=([\d.]+)Mbps "
    r"delivered=(\d+) recovered=(\d+) lost=(\d+)"
)
ENCODER = re.compile(
    r"encoder ([\d.]+) fps, ([\d.]+) KB/frame, (\d+) keyframes \(([\d.]+) KB each\), "
    r"capture-to-output ([\d.]+) ms avg ([\d.]+) ms max"
)


def describe(values: list[float]) -> dict:
    if not values:
        return {"n": 0}
    ordered = sorted(values)
    p95 = ordered[min(len(ordered) - 1, int(0.95 * len(ordered)))]
    return {
        "n": len(values),
        "mean": round(statistics.fmean(values), 1),
        "p50": round(statistics.median(values), 1),
        "p95": round(p95, 1),
        "max": round(max(values), 1),
    }


def main() -> int:
    out = pathlib.Path(sys.argv[1])
    line = [float(v) for v in (out / "line.txt").read_text().split() if v.isdigit()]
    controller = (out / "controller.txt").read_text() if (out / "controller.txt").exists() else ""
    encoder = (out / "encoder.txt").read_text() if (out / "encoder.txt").exists() else ""

    stats = [m.groups() for m in STATS.finditer(controller)]
    rtt = [float(s[1]) for s in stats]
    queue = [float(s[2]) for s in stats]
    loss = [float(s[3]) for s in stats]
    app_line = [float(s[0]) for s in stats]
    first, last = (stats[0], stats[-1]) if stats else (None, None)
    lost = int(last[7]) - int(first[7]) if stats else 0
    recovered = int(last[6]) - int(first[6]) if stats else 0
    delivered = int(last[5]) - int(first[5]) if stats else 0

    enc = [m.groups() for m in ENCODER.finditer(encoder)]
    summary = {
        "line_readout_ms": describe(line),
        "app_line_ms": describe(app_line),
        "rtt_ms": describe(rtt),
        "queue_ms": describe(queue),
        "loss_percent": describe(loss),
        "frames_delivered": delivered,
        "frames_recovered": recovered,
        "frames_lost": lost,
        "encoder_fps": describe([float(e[0]) for e in enc]),
        "encoder_kb_per_frame": describe([float(e[1]) for e in enc]),
        "keyframe_kb": describe([float(e[3]) for e in enc if int(e[2]) > 0]),
        "capture_to_output_ms_avg": describe([float(e[4]) for e in enc]),
        "capture_to_output_ms_max": describe([float(e[5]) for e in enc]),
    }
    (out / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")

    print(f"run: {out.name}")
    for key, value in summary.items():
        if isinstance(value, dict):
            if value.get("n", 0) == 0:
                print(f"  {key:26s} no samples")
            else:
                print(f"  {key:26s} n={value['n']:<4} mean={value['mean']:<8} p50={value['p50']:<8} "
                      f"p95={value['p95']:<8} max={value['max']}")
        else:
            print(f"  {key:26s} {value}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
