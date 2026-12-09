#!/bin/sh
# Start the swjtu.club Ktor server locally in the background (detached from the terminal).
# Usage: ./start-local.sh [port]
set -e

cd "$(dirname "$0")"

PORT="${1:-${PORT:-8080}}"
JDK_HOME="${JAVA_HOME:-$HOME/.local/opt/jdk-21/Contents/Home}"
mkdir -p run-logs

if [ ! -x "$JDK_HOME/bin/java" ]; then
  echo "ERROR: JDK 21 not found at $JDK_HOME" >&2
  echo "Install it (e.g. Temurin 21) or export JAVA_HOME to a JDK 21 home before running." >&2
  exit 1
fi

if [ -f run-logs/server.pid ] && kill -0 "$(cat run-logs/server.pid)" 2>/dev/null; then
  echo "Already running (pid $(cat run-logs/server.pid)) on http://localhost:$PORT"
  exit 0
fi

export JAVA_HOME="$JDK_HOME"
export PORT
export DEV_MODE="${DEV_MODE:-true}"
export LIBRETRANSLATE_URL="${LIBRETRANSLATE_URL-http://127.0.0.1:5100}"

TRANSLATION_DIR="$(pwd)/data/translation"
if [ "$LIBRETRANSLATE_URL" = "http://127.0.0.1:5100" ] &&
   [ -x "$TRANSLATION_DIR/bin/libretranslate" ] &&
   ! curl -fsS --max-time 2 "$LIBRETRANSLATE_URL/health" >/dev/null 2>&1; then
  XDG_DATA_HOME="$TRANSLATION_DIR/models-data" XDG_CACHE_HOME="$TRANSLATION_DIR/uv-cache" \
    ARGOS_CHUNK_TYPE=MINISBD nohup "$TRANSLATION_DIR/bin/libretranslate" \
    --host 127.0.0.1 --port 5100 --load-only en,zh > run-logs/translation.log 2>&1 &
fi

nohup ./kotlin run -m server --jvm-args="--enable-native-access=ALL-UNNAMED" \
  > run-logs/server.log 2>&1 &
echo $! > run-logs/server.pid

# Wait for the HTTP port to answer
i=0
while [ $i -lt 90 ]; do
  code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 2 "http://127.0.0.1:$PORT/login" 2>/dev/null || true)
  if [ "$code" = "200" ]; then
    echo "swjtu.club is up: http://localhost:$PORT  (pid $(cat run-logs/server.pid))"
    echo "Log: $(pwd)/run-logs/server.log"
    exit 0
  fi
  if ! kill -0 "$(cat run-logs/server.pid)" 2>/dev/null; then
    echo "Server process exited. Last log lines:" >&2
    tail -30 run-logs/server.log >&2
    exit 1
  fi
  i=$((i + 1))
  sleep 1
done

echo "Timed out waiting for http://localhost:$PORT (see run-logs/server.log)" >&2
exit 1
