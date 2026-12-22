#!/bin/bash
# Runs as root for "phone-switch connect": a virtual interface that sends one subnet to a local SOCKS5 proxy.
# Exits and removes the interface as soon as the parent command is gone.
set -euo pipefail
BIN="$1" SUM="$2" NET="$3" PORT="$4" PARENT="$5"
[[ "$NET" =~ ^[0-9.]+/24$ && "$PORT" =~ ^[0-9]+$ && "$PARENT" =~ ^[0-9]+$ ]] || { echo "bad arguments" >&2; exit 1; }
# Copy first, then check the copy: the original sits in a folder that is writable without root.
DIR="$(mktemp -d /var/root/phone-switch.XXXXXX)"
TUN=""
trap '[ -z "$TUN" ] || kill "$TUN" 2>/dev/null || true; rm -rf "$DIR"' EXIT
trap 'exit 0' INT TERM HUP
cp "$BIN" "$DIR/tun2socks"; chmod 700 "$DIR/tun2socks"
[ "$(shasum -a 256 "$DIR/tun2socks" | cut -d' ' -f1)" = "$SUM" ] || { echo "tun2socks checksum mismatch" >&2; exit 1; }

for n in $(seq 120 140); do ifconfig "utun$n" >/dev/null 2>&1 || { DEV="utun$n"; break; }; done
"$DIR/tun2socks" --device "$DEV" --proxy "socks5://127.0.0.1:$PORT" --loglevel warn >/dev/null 2>&1 &
TUN=$!
for _ in $(seq 1 30); do ifconfig "$DEV" >/dev/null 2>&1 && break; kill -0 "$TUN" || exit 1; sleep 0.1; done
ifconfig "$DEV" 198.18.100.1 198.18.100.1 up
route -q -n add -net "$NET" -interface "$DEV" >/dev/null
while kill -0 "$PARENT" 2>/dev/null && kill -0 "$TUN" 2>/dev/null; do sleep 1; done
