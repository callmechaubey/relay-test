#!/bin/bash
# SPDX-FileCopyrightText: 2026 The Teleset authors
# SPDX-License-Identifier: Apache-2.0
#
# Builds the debug app, installs it on both phones and opens it.
#
# Usage: tools/dev/deploy.sh [--no-build]

. "$(dirname "$0")/common.sh"
require_device TELESET_CONTROLLER
require_device TELESET_CONTROLLED

if [ "${1:-}" != "--no-build" ]; then
  (cd "$TELESET_ROOT" && ./gradlew --no-daemon --console=plain -q :app:assembleDebug)
fi

for serial in "$TELESET_CONTROLLER" "$TELESET_CONTROLLED"; do
  echo "install on $serial: $("$ADB" -s "$serial" install -r "$APK" 2>&1 | tr -d '\r' | tail -1)"
done

# Assisted mode needs no helper: screen sharing runs inside the app ("Start now" on the phone).
for serial in "$TELESET_CONTROLLER" "$TELESET_CONTROLLED"; do
  "$ADB" -s "$serial" shell am start -n "$APP_ID/.MainActivity" >/dev/null 2>&1 || true
done
