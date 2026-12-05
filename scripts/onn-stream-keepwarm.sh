#!/usr/bin/env bash
# Quiet host-side stream keep-warm for ONN gateway (no UI). Keeps master-bind cache hot
# until an APK with built-in lite prewarm ships. Usage:
#   DEV=192.168.1.167:5555 ./scripts/onn-stream-keepwarm.sh
#   INTERVAL_SEC=180 ./scripts/onn-stream-keepwarm.sh
set -euo pipefail
DEV="${DEV:-192.168.1.167:5555}"
FORWARD_PORT="${FORWARD_PORT:-13000}"
INTERVAL_SEC="${INTERVAL_SEC:-180}"
CHS="${CHS:-51 1 333 689 794 70 100}"
adb connect "$DEV" >/dev/null 2>&1 || true
adb -s "$DEV" forward "tcp:${FORWARD_PORT}" tcp:3000 >/dev/null
BASE="http://127.0.0.1:${FORWARD_PORT}"
echo "keepwarm device=$DEV interval=${INTERVAL_SEC}s channels=$CHS"
while true; do
  for ch in $CHS; do
    code=$(curl -s -m 35 -o /dev/null -w "%{http_code}:%{time_total}" "$BASE/tivimate-stream/${ch}.m3u8" || echo "000:0")
    echo "$(date -Is) ch=$ch $code"
    sleep 0.5
  done
  sleep "$INTERVAL_SEC"
done
