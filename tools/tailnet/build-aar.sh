#!/bin/bash
# SPDX-FileCopyrightText: 2026 The Teleset authors
# SPDX-License-Identifier: Apache-2.0
#
# Builds the embedded-tailnet library (Go, tailnet/) into app/libs/tailnet.aar with gomobile.
# Needs Go on PATH and the Android SDK + NDK the app already uses. The first run downloads
# gomobile and the Go modules (Tailscale's tsnet) into Go's module cache.
#
# Usage: tools/tailnet/build-aar.sh

set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
command -v go >/dev/null || { echo "Go is not installed (Fedora: sudo dnf install golang)" >&2; exit 2; }

export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
ndk_version="$(sed -n 's/^ndk *= *"\(.*\)"/\1/p' "$ROOT/gradle/libs.versions.toml")"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/$ndk_version}"
[ -d "$ANDROID_NDK_HOME" ] || { echo "no NDK at $ANDROID_NDK_HOME" >&2; exit 2; }

# gomobile and gobind live in a project-local bin, not in the system.
export GOBIN="$ROOT/tools/tailnet/.bin"
export PATH="$GOBIN:$PATH"
if [ ! -x "$GOBIN/gomobile" ] || [ ! -x "$GOBIN/gobind" ]; then
  go install golang.org/x/mobile/cmd/gomobile@latest golang.org/x/mobile/cmd/gobind@latest
fi

cd "$ROOT/tailnet"
if ! grep -q '^require tailscale.com\|^\s*tailscale.com ' go.mod; then
  # First build: pick the newest tsnet and pin it in go.mod/go.sum.
  go get tailscale.com@latest
fi
if ! grep -q 'golang.org/x/mobile/cmd/gobind' go.mod; then
  # gomobile bind needs golang.org/x/mobile in this module; a tool directive keeps it there.
  go get -tool golang.org/x/mobile/cmd/gobind@latest
fi
go mod tidy

min_sdk="$(sed -n 's/^minSdk *= *"\(.*\)"/\1/p' "$ROOT/gradle/libs.versions.toml")"
mkdir -p "$ROOT/app/libs"
# arm64 only while testing: both test phones are arm64, and each ABI adds ~20 MB.
gomobile bind -target=android/arm64 -androidapi "$min_sdk" -javapkg org.teleset \
  -trimpath -ldflags="-s -w" -o "$ROOT/app/libs/tailnet.aar" .
ls -la "$ROOT/app/libs/tailnet.aar"
