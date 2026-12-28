#!/bin/bash
# SPDX-FileCopyrightText: 2026 The Teleset authors
# SPDX-License-Identifier: Apache-2.0
#
# Writes tuning knobs to the controlled phone for its next receiver start. Nothing is installed.
# The app reads the queue limit and the pacing floor from its private files folder (debug builds
# only). The helper reads the still-refresh timing from /data/local/tmp when a capture starts.
#
# Keys: video_queue_limit_ms, pacing_floor_mbps, still_after_ms, still_gap_ms, still_enabled.
# With no keys, the defaults (the values we measured with) are written.
#
# Usage: tools/latency/knobs.sh <controlled adb serial> [key=value ...]
#   e.g. tools/latency/knobs.sh 192.168.1.7:42665 video_queue_limit_ms=300 still_enabled=false

. "$(dirname "$0")/../dev/common.sh"
serial="${1:?controlled serial}"
shift

body=""
for pair in "$@"; do
  key="${pair%%=*}"
  value="${pair#*=}"
  case "$key" in
    video_queue_limit_ms|pacing_floor_mbps|still_after_ms|still_gap_ms)
      [[ "$value" =~ ^[0-9]+$ ]] || { echo "$key needs a whole number" >&2; exit 2; } ;;
    still_enabled)
      [[ "$value" == true || "$value" == false ]] || { echo "$key needs true or false" >&2; exit 2; } ;;
    *) echo "unknown knob: $key" >&2; exit 2 ;;
  esac
  body+="${body:+, }\"$key\": $value"
done
json="{${body}}"

tmp="$(mktemp)"
printf '%s\n' "$json" > "$tmp"
"$ADB" -s "$serial" push "$tmp" /data/local/tmp/teleset-knobs.json > /dev/null
"$ADB" -s "$serial" shell "run-as $APP_ID sh -c 'cat > files/teleset-knobs.json'" < "$tmp"
rm -f "$tmp"
echo "$json"
