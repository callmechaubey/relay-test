#!/bin/bash
# SPDX-FileCopyrightText: 2026 The Teleset authors
# SPDX-License-Identifier: Apache-2.0
#
# Shared settings for the developer scripts in this folder. Source it; do not run it.
# Device addresses live in tools/dev/devices.env, which is git-ignored (see devices.env.example).

set -euo pipefail

TELESET_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TELESET_ENV="${TELESET_ENV:-$TELESET_ROOT/tools/dev/devices.env}"
if [ -f "$TELESET_ENV" ]; then
  # shellcheck disable=SC1090
  . "$TELESET_ENV"
fi

ADB="${TELESET_ADB:-$(command -v adb || echo "${ANDROID_HOME:-$HOME/Android/Sdk}/platform-tools/adb")}"
APP_ID="org.teleset.app"
APK="$TELESET_ROOT/app/build/outputs/apk/debug/app-debug.apk"

require_device() {  # require_device <name of variable holding the serial>
  local var="$1"
  if [ -z "${!var:-}" ]; then
    echo "set $var in $TELESET_ENV (see tools/dev/devices.env.example)" >&2
    exit 2
  fi
}
