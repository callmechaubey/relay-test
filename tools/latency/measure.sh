#!/bin/bash
# SPDX-FileCopyrightText: 2026 The Teleset authors
# SPDX-License-Identifier: Apache-2.0
#
# Runs one latency measurement on a live session. Requires a session already open from
# the controller to the controlled phone (see docs/testing.md).
#
# While the controlled phone's launcher is swiped, it samples the controller's LINE
# readout and collects both phones' stats logs, then prints a summary.
#
# Usage: tools/latency/measure.sh <label> [seconds]
# Output: tools/latency/out/<label>/{line.txt,controller.txt,encoder.txt,summary.json}

. "$(dirname "$0")/../dev/common.sh"
require_device TELESET_CONTROLLER
require_device TELESET_CONTROLLED

label="${1:?label}"
secs="${2:-30}"
out="$TELESET_ROOT/tools/latency/out/$label"
mkdir -p "$out"

"$ADB" -s "$TELESET_CONTROLLER" logcat -c
"$ADB" -s "$TELESET_CONTROLLED" logcat -c

"$TELESET_ROOT/tools/latency/drive.sh" "$TELESET_CONTROLLED" "$secs" &
drive_pid=$!

: > "$out/line.txt"
end=$((SECONDS + secs))
while [ "$SECONDS" -lt "$end" ]; do
  "$ADB" -s "$TELESET_CONTROLLER" shell uiautomator dump /sdcard/teleset_ui.xml >/dev/null 2>&1 || true
  "$ADB" -s "$TELESET_CONTROLLER" shell cat /sdcard/teleset_ui.xml 2>/dev/null | tr -d '\r' \
    | grep -o -E 'text="LINE [0-9]+' | grep -o -E '[0-9]+$' | head -1 >> "$out/line.txt" || true
  sleep 1
done
wait "$drive_pid" || true

timeout 60 "$ADB" -s "$TELESET_CONTROLLER" logcat -d -v time -s teleset-controller:V 2>/dev/null \
  | tr -d '\r' > "$out/controller.txt" || true
timeout 60 "$ADB" -s "$TELESET_CONTROLLED" logcat -d -v time -s teleset-screen-encoder:V 2>/dev/null \
  | tr -d '\r' > "$out/encoder.txt" || true

python3 "$TELESET_ROOT/tools/latency/summarize.py" "$out"
