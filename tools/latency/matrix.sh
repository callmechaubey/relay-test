#!/bin/bash
# SPDX-FileCopyrightText: 2026 The Teleset authors
# SPDX-License-Identifier: Apache-2.0
#
# Runs the app-open scenario once per tuning configuration, back to back, on the live pair. Nothing
# is installed: each configuration is written to the phones (knobs.sh), the controlled receiver is
# restarted so it reads them, the session is opened from the controller, and the scenario runs.
#
# Output: tools/latency/out/<label>/summary.md (one row per configuration), and a folder per run.
# Set TELESET_PEER_LABEL to the paired row's name on the controller (default: ONEPLUS NORD CE4).
#
# Usage: tools/latency/matrix.sh <label> "<knobs>" ["<knobs>" ...]
#   e.g. tools/latency/matrix.sh queue_limit "video_queue_limit_ms=80" "video_queue_limit_ms=300"

. "$(dirname "$0")/../dev/common.sh"
require_device TELESET_CONTROLLER
require_device TELESET_CONTROLLED

label="${1:?label}"
shift
[ "$#" -gt 0 ] || { echo "give at least one knob configuration" >&2; exit 2; }
out="$TELESET_ROOT/tools/latency/out/$label"
mkdir -p "$out"
peer="${TELESET_PEER_LABEL:-ONEPLUS NORD CE4}"
{
  echo "| knobs | app-open median ms (taps 0-9) | keypad median ms (taps 11-50) | keypad p90 ms | frames lost | dropped-frame keyframes | receiver-loss keyframes | controller-loss keyframes | still keyframes |"
  echo "|---|---|---|---|---|---|---|---|---|"
} > "$out/summary.md"

n=0
for config in "$@"; do
  n=$((n + 1))
  run="$out/run$n"
  mkdir -p "$run"
  echo "run $n: $config"
  # shellcheck disable=SC2086
  if ! "$TELESET_ROOT/tools/latency/knobs.sh" "$TELESET_CONTROLLED" $config > "$run/knobs.txt"; then
    echo "bad knobs in run $n: $config" >&2
    exit 2
  fi
  "$ADB" -s "$TELESET_CONTROLLED" shell am force-stop "$APP_ID"
  sleep 2
  if ! "$TELESET_ROOT/tools/dev/session.sh" "$peer" > "$run/session.txt" 2>&1; then
    echo "the session did not open in run $n (see $run/session.txt)" >&2
    continue
  fi
  "$TELESET_ROOT/tools/latency/app_open_scenario.sh" "$run/taps" > "$run/scenario.txt" 2>&1 || true
  python3 "$TELESET_ROOT/tools/latency/control_latency.py" "$run/taps_ctrl_taps.log" \
    "$run/taps_ctld_taps.log" > "$run/analysis.txt" 2>&1 || true
  python3 "$TELESET_ROOT/tools/latency/matrix_summary.py" "$run" "$config" >> "$out/summary.md" || true
done

echo "summary: $out/summary.md"
cat "$out/summary.md"
