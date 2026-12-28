#!/bin/bash
# SPDX-FileCopyrightText: 2026 The Teleset authors
# SPDX-License-Identifier: Apache-2.0
#
# Runs a Headscale coordination server on this laptop for testing the embedded tailnet on the
# local Wi-Fi. Data (database, keys) stays in tools/tailnet/data/, which git ignores.
#
#   tools/tailnet/headscale.sh serve   build Headscale if needed, write the config, run it
#   tools/tailnet/headscale.sh key     print a reusable 24-hour pre-auth key for the phones
#   tools/tailnet/headscale.sh nodes   list the phones that joined
#
# The phones reach it at http://<this laptop's Wi-Fi address>:8080. Your firewall must allow
# TCP 8080 on the Wi-Fi network (Fedora: sudo firewall-cmd --add-port=8080/tcp).

set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
DATA="$HERE/data"
BIN="$HERE/.bin"
HEADSCALE_VERSION="${HEADSCALE_VERSION:-latest}"
USER_NAME="teleset"
mkdir -p "$DATA" "$BIN"

headscale() { "$BIN/headscale" -c "$DATA/headscale.yaml" "$@"; }

ensure_binary() {
  [ -x "$BIN/headscale" ] && return
  command -v go >/dev/null || { echo "Go is not installed (Fedora: sudo dnf install golang)" >&2; exit 2; }
  GOBIN="$BIN" go install "github.com/juanfont/headscale/cmd/headscale@$HEADSCALE_VERSION"
}

write_config() {
  local ip
  ip="$(ip -4 -o addr show scope global | awk '$2 !~ /^(tailscale|docker|virbr|br-)/ {split($4, a, "/"); print a[1]; exit}')"
  [ -n "$ip" ] || { echo "no Wi-Fi IPv4 address found" >&2; exit 2; }
  sed -e "s|@SERVER_URL@|http://$ip:8080|" -e "s|@DATA@|$DATA|g" "$HERE/headscale.yaml.in" > "$DATA/headscale.yaml"
  echo "server: http://$ip:8080"
}

case "${1:-}" in
  serve)
    ensure_binary
    write_config
    exec "$BIN/headscale" -c "$DATA/headscale.yaml" serve
    ;;
  key)
    headscale users create "$USER_NAME" >/dev/null 2>&1 || true
    # Newer Headscale takes the user's numeric ID, older takes the name.
    user_id="$(headscale users list -o json 2>/dev/null | python3 -I -c 'import json,sys; print(next((str(u["id"]) for u in json.load(sys.stdin) if u.get("name")=="teleset"), ""))' || true)"
    headscale preauthkeys create --user "${user_id:-$USER_NAME}" --reusable --expiration 24h 2>/dev/null \
      || headscale preauthkeys create --user "$USER_NAME" --reusable --expiration 24h
    ;;
  nodes)
    headscale nodes list
    ;;
  *)
    sed -n '5,13p' "$0" | sed 's/^# \{0,1\}//'
    exit 1
    ;;
esac
