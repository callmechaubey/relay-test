#!/bin/bash
# SPDX-FileCopyrightText: 2026 The Teleset authors
# SPDX-License-Identifier: Apache-2.0
#
# Creates repeatable motion on a phone so a latency run measures a changing picture. It opens
# Settings (a long list) and scrolls it up and down. A page swipe on the launcher was tried
# first, but a single-page launcher barely changes between swipes, so it measures nothing.
#
# Usage: tools/latency/drive.sh <adb serial> <seconds>

. "$(dirname "$0")/../dev/common.sh"
serial="${1:?serial}"
secs="${2:?seconds}"

"$ADB" -s "$serial" shell am start -n com.android.settings/.Settings >/dev/null 2>&1 || true
sleep 2
end=$((SECONDS + secs))
while [ "$SECONDS" -lt "$end" ]; do
  "$ADB" -s "$serial" shell input swipe 360 1300 360 500 300
  sleep 0.4
  "$ADB" -s "$serial" shell input swipe 360 500 360 1300 300
  sleep 0.4
done
