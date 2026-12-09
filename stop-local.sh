#!/bin/sh
# Stop the locally running swjtu.club server started by start-local.sh
set -e
cd "$(dirname "$0")"

PID_FILE="run-logs/server.pid"
if [ ! -f "$PID_FILE" ]; then
  echo "No pid file; nothing to stop."
  exit 0
fi

PID=$(cat "$PID_FILE")
if kill -0 "$PID" 2>/dev/null; then
  kill "$PID" 2>/dev/null || true
  # give it a moment to shut down gracefully
  i=0
  while [ $i -lt 15 ] && kill -0 "$PID" 2>/dev/null; do
    sleep 1
    i=$((i + 1))
  done
  kill -9 "$PID" 2>/dev/null || true
  echo "Stopped swjtu.club (pid $PID)."
else
  echo "Process $PID was not running."
fi
rm -f "$PID_FILE"
