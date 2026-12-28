#!/bin/bash
# SPDX-FileCopyrightText: 2026 The Teleset authors
# SPDX-License-Identifier: Apache-2.0
#
# The app-open scenario. Taps are sent from the controller's mirror, so they take the real touch
# path. HOME presses go straight to the controlled phone and are not measured.
#   taps 0-9:   three rounds of Chrome, Messages and Phone from the launcher dock, each closed with HOME
#   tap 10:     the Phone app's Keypad tab
#   taps 11-50: forty digit taps on the dialer keypad
#
# The coordinates are for the pair Nord CE 2 Lite (controller) and Nord CE4 (controlled). On the
# controller the mirror is [57,0][1024,2173], so a controlled point (cx, cy) is tapped at
# x = 57 + cx*967/1080 and y = cy*2173/2412.
#
# Usage: tools/latency/app_open_scenario.sh <output prefix>
#   writes <prefix>_ctrl_taps.log and <prefix>_ctld_taps.log

. "$(dirname "$0")/../dev/common.sh"
require_device TELESET_CONTROLLER
require_device TELESET_CONTROLLED
prefix="${1:?output prefix}"

tap() { "$ADB" -s "$TELESET_CONTROLLER" shell input tap "$1" "$2"; }
home() { "$ADB" -s "$TELESET_CONTROLLED" shell input keyevent KEYCODE_HOME; }

# Keep per-frame GL timestamps off by default; enable them only for this diagnostic run.
old_gl_log_level="$("$ADB" -s "$TELESET_CONTROLLED" shell getprop log.tag.teleset-gl | tr -d '\r')"
"$ADB" -s "$TELESET_CONTROLLED" shell setprop log.tag.teleset-gl DEBUG
restore_gl_log_level() {
  local level="${old_gl_log_level:-INFO}"
  "$ADB" -s "$TELESET_CONTROLLED" shell setprop log.tag.teleset-gl "$level" >/dev/null 2>&1 || true
}
trap restore_gl_log_level EXIT

"$ADB" -s "$TELESET_CONTROLLER" logcat -c
"$ADB" -s "$TELESET_CONTROLLED" logcat -c
home
sleep 2

for round in 1 2 3; do
  tap 651 1997; sleep 3; home; sleep 2
  tap 430 1997; sleep 3; home; sleep 2
  tap 210 1997; sleep 3; home; sleep 2
done

tap 210 1997
sleep 3
tap 766 2087
sleep 2
keys=("224 1068" "540 1073" "855 1073" "224 1270" "540 1270" "855 1270" "224 1468" "540 1468" "855 1468" "540 1665")
for i in $(seq 1 40); do
  set -- ${keys[$((i % 10))]}
  tap "$1" "$2"
  sleep 0.5
done
sleep 1
home
sleep 1

"$ADB" -s "$TELESET_CONTROLLER" logcat -d -v time -s teleset-touch:I teleset-controller:I teleset-core:I \
  | tr -d '\r' > "${prefix}_ctrl_taps.log"
"$ADB" -s "$TELESET_CONTROLLED" logcat -d -v time -s teleset-input-injector:I teleset-gl:D \
  teleset-screen-encoder:I teleset-core:I | tr -d '\r' > "${prefix}_ctld_taps.log"
echo "scenario logs: ${prefix}_ctrl_taps.log ${prefix}_ctld_taps.log"
