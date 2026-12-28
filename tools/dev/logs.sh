#!/bin/bash
# SPDX-FileCopyrightText: 2026 The Teleset authors
# SPDX-License-Identifier: Apache-2.0
#
# Prints Teleset's log lines from one device. Filters by tag inside logcat, so the sensor
# spam that floods the default buffer does not push the useful lines out.
#
# Usage: tools/dev/logs.sh <adb serial> [--clear] [extra tag:level ...]

. "$(dirname "$0")/common.sh"
serial="${1:?serial}"
shift

if [ "${1:-}" = "--clear" ]; then
  "$ADB" -s "$serial" logcat -c
  shift
fi

TAGS=(
  teleset-controller:V teleset-decoder:V teleset-listener:V teleset-helper-bridge:V
  teleset-screen-encoder:V teleset-helper:V teleset-core:V AndroidRuntime:E "$@"
)
timeout 60 "$ADB" -s "$serial" logcat -d -v time -s "${TAGS[@]}" 2>/dev/null | tr -d '\r'
