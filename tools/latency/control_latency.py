# SPDX-FileCopyrightText: 2026 The Teleset authors
# SPDX-License-Identifier: Apache-2.0
#
# Control latency: from a touch on the controller to the first frame that shows its result.
#
# Two kinds of touch are measured. A tap is its DOWN; a swipe or drag is its first MOVE, which is
# when the picture starts to follow the finger. The controller logs each one it sends and the
# controlled phone logs each one it injects. Touches travel on the reliable input channel, so
# none go missing, and they are matched in order. The controlled clock is mapped onto the
# controller's with the clock offset from the stats log. For each touch, the visible latency is
# the first frame captured after its injection, from the touch to that frame being shown. The
# app's own reaction time is included only if it delays that frame.
#
# Usage: tools/latency/control_latency.py <controller logcat> <controlled logcat>

import bisect
import re
import statistics
import sys

TOUCH = re.compile(r"touch action=(\d+) at_us=(\d+)")
INJECT = re.compile(r"inject action=(\d+) at_us=(\d+)")
FRAME = re.compile(r"frame cap_us=(\d+) rendered_us=(\d+)")
OFFSET = re.compile(r"offset=(-?\d+)us")
DOWN, MOVE = 0, 2


def percentile(values, p):
    ordered = sorted(values)
    return ordered[min(len(ordered) - 1, round(p / 100 * (len(ordered) - 1)))]


def report(name, values):
    if not values:
        print(f"  {name:<22} none")
        return
    print(f"  {name:<22} n={len(values):<4} median={statistics.median(values):7.1f} ms  "
          f"p90={percentile(values, 90):7.1f} ms  max={max(values):7.1f} ms")


def measure(label, touches, injected, frames, captures, offset):
    """Matches each touch to its injection, then to the first frame captured after it."""
    input_ms, visible_ms = [], []
    print(f"{label}")
    print(f"{'#':>4} {'input ms':>9} {'visible ms':>11}")
    for k, (touch, inject) in enumerate(zip(touches, injected)):
        inject_on_controller = inject - offset
        i = bisect.bisect_left(captures, inject_on_controller)
        if i >= len(frames):
            print(f"{k:>4}  no frame captured after this touch yet")
            continue
        input_ms.append((inject_on_controller - touch) / 1000)
        visible_ms.append((frames[i][1] - touch) / 1000)
        print(f"{k:>4} {input_ms[-1]:9.1f} {visible_ms[-1]:11.1f}")
    return input_ms, visible_ms


def main(controller_path, controlled_path):
    with open(controller_path, errors="replace") as f:
        controller = f.read()
    with open(controlled_path, errors="replace") as f:
        controlled = f.read()

    def times(text, pattern, action):
        return [int(m.group(2)) for m in pattern.finditer(text) if int(m.group(1)) == action]

    frames = sorted((int(m.group(1)), int(m.group(2))) for m in FRAME.finditer(controller))
    offsets = [int(m.group(1)) for m in OFFSET.finditer(controller)]
    if not (frames and offsets):
        sys.exit("need frames and clock offsets in the controller log")
    offset = int(statistics.median(offsets))
    captures = [cap for cap, _ in frames]
    print(f"clock offset {offset} us (controlled minus controller)")

    results = {}
    for label, action, touch_pattern, inject_pattern in (
        ("taps (DOWN)", DOWN, TOUCH, INJECT),
        ("swipes and drags (first MOVE)", MOVE, TOUCH, INJECT),
    ):
        touches = times(controller, touch_pattern, action)
        injected = times(controlled, inject_pattern, action)
        if len(touches) != len(injected):
            print(f"warning: {label}: {len(touches)} sent, {len(injected)} injected; "
                  f"matching the first {min(len(touches), len(injected))}")
        if touches and injected:
            results[label] = measure(label, touches, injected, frames, captures, offset)
        else:
            print(f"{label}: none in the logs")

    if not results:
        sys.exit("no touch could be matched to a frame")
    print("summary")
    for label, (input_ms, visible_ms) in results.items():
        print(f" {label}")
        report("touch to injection", input_ms)
        report("touch to frame shown", visible_ms)


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit(__doc__.strip().splitlines()[-1])
    main(sys.argv[1], sys.argv[2])
