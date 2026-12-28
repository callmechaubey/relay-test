#!/bin/bash
# SPDX-FileCopyrightText: 2026 The Teleset authors
# SPDX-License-Identifier: Apache-2.0
#
# Gets both phones into a live session: starts the receiver on the controlled phone if it is
# not listening yet, then opens the session from the controller to the paired controlled phone.
#
# Usage: tools/dev/session.sh [name of the paired phone as shown on the controller, e.g. "REDMI 8"]

. "$(dirname "$0")/common.sh"
require_device TELESET_CONTROLLER
require_device TELESET_CONTROLLED
peer_label="${1:-${TELESET_PEER_LABEL:-REDMI 8}}"
tap="$TELESET_ROOT/tools/dev/tap.sh"

screen_has() {  # screen_has <serial> <text>: true if the text is on screen now
  "$ADB" -s "$1" shell uiautomator dump /sdcard/teleset_session.xml >/dev/null 2>&1 || true
  "$ADB" -s "$1" shell cat /sdcard/teleset_session.xml 2>/dev/null | tr -d '\r' | grep -q "$2"
}

"$ADB" -s "$TELESET_CONTROLLED" shell am start -n "$APP_ID/.MainActivity" >/dev/null 2>&1 || true
sleep 3
if ! screen_has "$TELESET_CONTROLLED" "STOP RECEIVER"; then
  if ! screen_has "$TELESET_CONTROLLED" "START RECEIVER"; then
    # Not on the receiving station. Do not tap the lever here: a tap on it switches the phone's role
    # (it turned the controlled phone into a controller once). Put the lever on CONTROLLED by hand.
    echo "the controlled phone is not on its receiving station: set its lever to CONTROLLED, then run again" >&2
    exit 2
  fi
  "$tap" "$TELESET_CONTROLLED" "START RECEIVER" >/dev/null || true
  sleep 3
fi
echo "controlled phone: $(screen_has "$TELESET_CONTROLLED" "LISTENING" && echo listening || echo NOT listening)"

"$ADB" -s "$TELESET_CONTROLLER" shell am start -n "$APP_ID/.MainActivity" >/dev/null 2>&1 || true
sleep 3
"$tap" "$TELESET_CONTROLLER" "BACK TO THE REGISTER" >/dev/null 2>&1 || true
sleep 2
"$tap" "$TELESET_CONTROLLER" "$peer_label" || { echo "no paired row labelled '$peer_label' on the controller" >&2; exit 1; }
sleep 8
if screen_has "$TELESET_CONTROLLER" "NO ANSWER"; then
  echo "the session did not connect: the controlled phone did not answer" >&2
  exit 1
fi
echo "session: $("$ADB" -s "$TELESET_CONTROLLER" shell uiautomator dump /sdcard/teleset_session.xml >/dev/null 2>&1; "$ADB" -s "$TELESET_CONTROLLER" shell cat /sdcard/teleset_session.xml | tr -d '\r' | grep -o -E 'text="LINE[^"]*"' | head -1)"
